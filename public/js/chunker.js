/**
 * ShareBoxZen - Turbo Chunker Engine v2
 * Engineered for Multi-GB & High-Speed Large MB Transfers with:
 * - Zero-delay instant upload start (no blocking pre-scan before chunk 0)
 * - Adaptive 1MB–6MB proxy/mobile-safe chunk sizing
 * - 8x parallel worker pool saturation
 * - Real-time XHR byte-level progress across all 8 parallel streams
 * - Per-chunk hardware SHA-256 verification (X-Chunk-Hash)
 * - Resilient auto-pause on network drop & seamless resume
 */

class ZenChunker {
  constructor(options = {}) {
    this.file = null;
    this.options = options;
    this.chunkSize = options.chunkSize || null;
    this.concurrency = options.concurrency || 8; // 8 parallel streams saturate uplink without proxy stalls
    this.transferId = null;
    this.totalChunks = 0;
    this.uploadedChunks = new Set();
    this.inFlightChunks = new Set();
    this.inFlightBytes = new Map(); // chunkIndex -> bytes sent so far for silky live speed/progress
    this.activeXhrs = new Map(); // chunkIndex -> XMLHttpRequest
    this.chunkRetries = new Map(); // chunkIndex -> retry count
    this.state = 'IDLE'; // IDLE, UPLOADING, PAUSED, COMPLETED, ERROR
    this.isSimulatingOffline = false;

    // Callbacks
    this.onProgress = options.onProgress || (() => {});
    this.onChunkStatus = options.onChunkStatus || (() => {});
    this.onStateChange = options.onStateChange || (() => {});
    this.onComplete = options.onComplete || (() => {});
    this.onError = options.onError || (() => {});

    // Metrics & Speed Smoothing
    this.completedBytes = 0;
    this.lastSpeedCheckTime = Date.now();
    this.lastSpeedCheckBytes = 0;
    this.currentSpeed = 0;
    this.speedSamples = [];
    this.speedTimer = null;

    this.setupNetworkListeners();
  }

  calculateOptimalChunkSize(fileSize) {
    if (fileSize >= 1024 * 1024 * 1024) {
      // 1GB+: 16 MB chunks for ultra-low HTTP overhead on multi-GB transfers
      return 16 * 1024 * 1024;
    } else if (fileSize >= 200 * 1024 * 1024) {
      // 200MB - 1GB: 4 MB chunks
      return 4 * 1024 * 1024;
    } else if (fileSize >= 20 * 1024 * 1024) {
      // 20MB - 200MB: 2 MB chunks (rapid parallel pipeline + instant resume)
      return 2 * 1024 * 1024;
    }
    // Under 20MB: 1 MB chunks
    return 1024 * 1024;
  }

  setupNetworkListeners() {
    window.addEventListener('offline', () => {
      if (this.state === 'UPLOADING') {
        this.pause('Internet connection lost. Auto-paused.');
      }
    });

    window.addEventListener('online', () => {
      if (this.state === 'PAUSED' && !this.isSimulatingOffline) {
        this.resume();
      }
    });
  }

  setState(newState, reason = '') {
    this.state = newState;
    this.onStateChange(this.state, reason);
  }

  async sha256Hex(arrayBuffer) {
    try {
      const digest = await crypto.subtle.digest('SHA-256', arrayBuffer);
      return Array.from(new Uint8Array(digest))
        .map(b => b.toString(16).padStart(2, '0'))
        .join('');
    } catch (e) {
      return '';
    }
  }

  getTotalUploadedBytes() {
    let inflight = 0;
    for (const val of this.inFlightBytes.values()) inflight += val;
    const total = this.completedBytes + inflight;
    return this.file ? Math.min(this.file.size, total) : total;
  }

  // Client-side authenticated AES-GCM encryption
  static async deriveKeyFromPassword(password, saltString = 'ShareBoxZenSalt') {
    const enc = new TextEncoder();
    const pwKey = await crypto.subtle.importKey(
      'raw',
      enc.encode(password),
      { name: 'PBKDF2' },
      false,
      ['deriveKey']
    );
    return await crypto.subtle.deriveKey(
      {
        name: 'PBKDF2',
        salt: enc.encode(saltString),
        iterations: 100000,
        hash: 'SHA-256'
      },
      pwKey,
      { name: 'AES-GCM', length: 256 },
      true,
      ['encrypt', 'decrypt']
    );
  }

  static async generateKey() {
    const raw = crypto.getRandomValues(new Uint8Array(32));
    const cryptoKey = await crypto.subtle.importKey('raw', raw, { name: 'AES-GCM' }, true, ['encrypt', 'decrypt']);
    const keyHex = Array.from(raw).map(b => b.toString(16).padStart(2, '0')).join('');
    return { cryptoKey, keyHex, raw };
  }

  static async importKey(keyInput) {
    const cleaned = String(keyInput || '').trim();
    if (/^[0-9a-fA-F]{64}$/.test(cleaned)) {
      const bytes = new Uint8Array(cleaned.match(/.{1,2}/g).map(byte => parseInt(byte, 16)));
      return await crypto.subtle.importKey('raw', bytes, { name: 'AES-GCM' }, true, ['encrypt', 'decrypt']);
    }
    return await ZenChunker.deriveKeyFromPassword(cleaned);
  }

  static async encryptChunk(buffer, key) {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, buffer);
    const totalLen = 12 + ciphertext.byteLength;
    const frame = new Uint8Array(4 + totalLen);
    const view = new DataView(frame.buffer);
    view.setUint32(0, totalLen, false); // big-endian
    frame.set(iv, 4);
    frame.set(new Uint8Array(ciphertext), 16);
    return frame;
  }

  static async decryptFramedStream(combinedBuffer, key, onChunk = null) {
    const data = new Uint8Array(combinedBuffer);
    const view = new DataView(data.buffer, data.byteOffset, data.byteLength);
    const decryptedChunks = [];
    let offset = 0;

    if (data.length >= 28) {
      const firstLen = view.getUint32(0, false);
      if (firstLen > 12 && firstLen <= data.length - 4) {
        let validFrames = true;
        let testOffset = 0;
        while (testOffset + 4 <= data.length) {
          const flen = view.getUint32(testOffset, false);
          if (flen <= 12 || testOffset + 4 + flen > data.length) {
            validFrames = false;
            break;
          }
          testOffset += 4 + flen;
        }

        if (validFrames && testOffset === data.length) {
          while (offset + 4 <= data.length) {
            const frameLen = view.getUint32(offset, false);
            offset += 4;
            const iv = data.subarray(offset, offset + 12);
            const cipher = data.subarray(offset + 12, offset + frameLen);
            const plain = new Uint8Array(await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, cipher));
            if (onChunk) {
              await onChunk(plain);
            } else {
              decryptedChunks.push(plain);
            }
            offset += frameLen;
          }
          return decryptedChunks;
        }
      }
    }

    const iv = data.subarray(0, 12);
    const cipher = data.subarray(12);
    const plain = new Uint8Array(await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, cipher));
    if (onChunk) {
      await onChunk(plain);
      return [];
    }
    return [plain];
  }

  static async encryptBuffer(buffer, key) {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, buffer);
    const combined = new Uint8Array(12 + ciphertext.byteLength);
    combined.set(iv, 0);
    combined.set(new Uint8Array(ciphertext), 12);
    return combined;
  }

  static async decryptBuffer(combinedBuffer, key) {
    const chunks = await ZenChunker.decryptFramedStream(combinedBuffer, key);
    let totalLen = 0;
    for (const c of chunks) totalLen += c.length;
    const merged = new Uint8Array(totalLen);
    let pos = 0;
    for (const c of chunks) {
      merged.set(c, pos);
      pos += c.length;
    }
    return merged.buffer;
  }

  async initiate(file, metadata = {}) {
    this.file = file;
    this.chunkSize = this.options.chunkSize || this.calculateOptimalChunkSize(file.size);
    this.concurrency = this.options.concurrency || (file.size >= 20 * 1024 * 1024 ? 8 : 6);
    this.totalChunks = Math.max(1, Math.ceil(file.size / this.chunkSize));
    this.uploadedChunks.clear();
    this.inFlightChunks.clear();
    this.inFlightBytes.clear();
    this.activeXhrs.clear();
    this.chunkRetries.clear();
    this.completedBytes = 0;
    this.lastSpeedCheckBytes = 0;
    this.lastSpeedCheckTime = Date.now();
    this.speedSamples = [];

    // Client-side AES-GCM-256 encryption key generation if requested
    this.isEncrypted = Boolean(metadata.e2ee);
    if (this.isEncrypted) {
      if (metadata.password) {
        this.encryptionKey = await ZenChunker.deriveKeyFromPassword(metadata.password);
        this.encryptionKeyHex = null;
      } else {
        const { cryptoKey, keyHex } = await ZenChunker.generateKey();
        this.encryptionKey = cryptoKey;
        this.encryptionKeyHex = keyHex;
      }
    } else {
      this.encryptionKey = null;
      this.encryptionKeyHex = null;
    }

    // Immediate session initialization (0ms blocking pre-hash delay)
    const payload = {
      fileName: file.name,
      fileSize: file.size,
      chunkSize: this.chunkSize,
      totalChunks: this.totalChunks,
      fileHash: null, // Verified chunk-by-chunk in real time via X-Chunk-Hash
      isEncrypted: this.isEncrypted,
      senderId: metadata.senderId,
      recipientId: metadata.recipientId,
      isPublic: metadata.isPublic !== undefined ? metadata.isPublic : true,
      password: metadata.password || null
    };

    const res = await fetch('/api/transfer/init', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    });

    if (!res.ok) {
      throw new Error('Failed to initiate transfer session.');
    }

    const data = await res.json();
    this.transferId = data.transferId;
    this.shareToken = data.shareToken;
    this.shareUrl = data.shareUrl;

    this.startSpeedTracker();
    this.setState('UPLOADING');
    this.startWorkerPool();

    return data;
  }

  startSpeedTracker() {
    if (this.speedTimer) clearInterval(this.speedTimer);
    this.speedTimer = setInterval(() => {
      if (this.state !== 'UPLOADING') {
        this.currentSpeed = 0;
        return;
      }
      const now = Date.now();
      const timeDelta = (now - this.lastSpeedCheckTime) / 1000;
      const totalSent = this.getTotalUploadedBytes();
      if (timeDelta >= 0.2) {
        const bytesDelta = Math.max(0, totalSent - this.lastSpeedCheckBytes);
        const instantSpeed = bytesDelta / timeDelta;

        this.speedSamples.push(instantSpeed);
        if (this.speedSamples.length > 5) this.speedSamples.shift();
        const avgSpeed = this.speedSamples.reduce((a, b) => a + b, 0) / this.speedSamples.length;

        this.currentSpeed = avgSpeed;
        this.lastSpeedCheckBytes = totalSent;
        this.lastSpeedCheckTime = now;
        this.emitProgress();
      }
    }, 300);
  }

  async checkServerStatus() {
    if (!this.transferId) return null;
    const res = await fetch(`/api/transfer/${this.transferId}/status`);
    if (!res.ok) throw new Error('Status check failed.');
    const data = await res.json();

    data.uploadedChunks.forEach(idx => this.uploadedChunks.add(idx));
    let completed = 0;
    for (const idx of this.uploadedChunks) {
      const start = idx * this.chunkSize;
      const end = Math.min(start + this.chunkSize, this.file.size);
      completed += (end - start);
    }
    this.completedBytes = completed;
    return data;
  }

  startWorkerPool() {
    const remaining = this.totalChunks - this.uploadedChunks.size;
    const workersToStart = Math.min(this.concurrency, Math.max(1, remaining));
    for (let i = 0; i < workersToStart; i++) {
      this.runNextChunkWorker();
    }
  }

  async runNextChunkWorker() {
    if (this.state !== 'UPLOADING') return;

    let nextIndex = -1;
    for (let i = 0; i < this.totalChunks; i++) {
      if (!this.uploadedChunks.has(i) && !this.inFlightChunks.has(i)) {
        nextIndex = i;
        break;
      }
    }

    if (nextIndex === -1) {
      if (this.uploadedChunks.size === this.totalChunks && this.inFlightChunks.size === 0) {
        this.finalizeTransfer();
      }
      return;
    }

    this.inFlightChunks.add(nextIndex);
    this.inFlightBytes.set(nextIndex, 0);
    this.onChunkStatus(nextIndex, 'uploading');

    try {
      const chunkLen = await this.uploadChunk(nextIndex);
      this.inFlightChunks.delete(nextIndex);
      this.inFlightBytes.delete(nextIndex);
      this.activeXhrs.delete(nextIndex);

      if (!this.uploadedChunks.has(nextIndex)) {
        this.uploadedChunks.add(nextIndex);
        this.completedBytes += chunkLen;
      }
      this.onChunkStatus(nextIndex, 'done');
      this.emitProgress();

      this.runNextChunkWorker();
    } catch (err) {
      this.inFlightChunks.delete(nextIndex);
      this.inFlightBytes.delete(nextIndex);
      this.activeXhrs.delete(nextIndex);
      this.onChunkStatus(nextIndex, 'error');

      if (this.state !== 'UPLOADING') return;

      console.warn(`Chunk ${nextIndex} upload error:`, err.message);
      if (this.isSimulatingOffline || !navigator.onLine) {
        this.pause('Connection dropped. Transfer safely paused.');
        return;
      }

      const retries = (this.chunkRetries.get(nextIndex) || 0) + 1;
      this.chunkRetries.set(nextIndex, retries);
      if (retries > 6) {
        this.setState('ERROR', `Upload failed after retries on chunk ${nextIndex}: ${err.message}`);
        if (this.speedTimer) clearInterval(this.speedTimer);
        this.onError(`Upload failed: ${err.message}`);
        return;
      }

      const delay = Math.min(4000, 400 * Math.pow(1.6, retries - 1));
      setTimeout(() => this.runNextChunkWorker(), delay);
    }
  }

  async uploadChunk(index) {
    if (this.isSimulatingOffline) {
      throw new Error('SIMULATED_OFFLINE: Network disconnected');
    }

    const start = index * this.chunkSize;
    const end = Math.min(start + this.chunkSize, this.file.size);
    const rawLen = end - start;
    const slice = this.file.slice(start, end);

    let payloadBlob = slice;
    let payloadBuffer = null;

    if (this.isEncrypted && this.encryptionKey) {
      const rawBuffer = await slice.arrayBuffer();
      const encryptedBytes = await ZenChunker.encryptChunk(rawBuffer, this.encryptionKey);
      payloadBuffer = encryptedBytes.buffer;
      payloadBlob = new Blob([encryptedBytes], { type: 'application/octet-stream' });
    } else if (rawLen <= 16 * 1024 * 1024) {
      payloadBuffer = await slice.arrayBuffer();
    }

    const chunkHash = payloadBuffer ? await this.sha256Hex(payloadBuffer) : '';

    await new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      this.activeXhrs.set(index, xhr);

      const apiHost = (typeof getActiveServerHost === 'function') ? getActiveServerHost() : '';
      xhr.open('POST', `${apiHost}/api/transfer/${this.transferId}/chunk/${index}`, true);
      xhr.timeout = 45000; // 45s per chunk prevents stalled sockets
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.setRequestHeader('X-Chunk-Index', index.toString());
      if (chunkHash) {
        xhr.setRequestHeader('X-Chunk-Hash', chunkHash);
      }

      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && this.state === 'UPLOADING') {
          const ratio = ev.total > 0 ? Math.min(1, ev.loaded / ev.total) : 0;
          this.inFlightBytes.set(index, Math.round(rawLen * ratio));
        }
      };

      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) {
          resolve();
        } else {
          reject(new Error(`Server status ${xhr.status}`));
        }
      };

      xhr.onerror = () => reject(new Error('Network transport error'));
      xhr.ontimeout = () => reject(new Error('Chunk upload timeout'));
      xhr.onabort = () => reject(new Error('Aborted'));

      xhr.send(payloadBuffer || payloadBlob);
    });

    return rawLen;
  }

  emitProgress() {
    const uploadedCount = this.uploadedChunks.size;
    const totalBytesSent = this.getTotalUploadedBytes();
    const percentage = this.file && this.file.size > 0
      ? Math.min(100, Math.round((totalBytesSent / this.file.size) * 100))
      : 100;

    let etaSeconds = 0;
    if (this.currentSpeed > 0 && this.file) {
      const remainingBytes = Math.max(0, this.file.size - totalBytesSent);
      etaSeconds = Math.max(0, Math.round(remainingBytes / this.currentSpeed));
    }

    this.onProgress({
      uploadedCount,
      totalChunks: this.totalChunks,
      percentage,
      speedBytesPerSec: this.currentSpeed,
      speedFormatted: this.formatSpeed(this.currentSpeed),
      etaSeconds,
      etaFormatted: this.formatETA(etaSeconds),
      bytesUploaded: totalBytesSent,
      totalBytes: this.file ? this.file.size : 0
    });
  }

  pause(reason = 'Paused by user') {
    if (this.state === 'PAUSED') return;
    this.setState('PAUSED', reason);
    for (const xhr of this.activeXhrs.values()) {
      try { xhr.abort(); } catch (e) {}
    }
    this.activeXhrs.clear();
    this.inFlightChunks.clear();
    this.inFlightBytes.clear();
  }

  async resume() {
    if (this.state !== 'PAUSED') return;
    this.setState('UPLOADING', 'Resuming transfer...');

    try {
      await this.checkServerStatus();
      this.lastSpeedCheckBytes = this.getTotalUploadedBytes();
      this.lastSpeedCheckTime = Date.now();
      this.emitProgress();
      this.startWorkerPool();
    } catch (err) {
      console.error('Failed to query status during resume:', err);
      this.setState('PAUSED', 'Waiting for connection to re-establish...');
    }
  }

  toggleSimulateOffline() {
    this.isSimulatingOffline = !this.isSimulatingOffline;
    if (this.isSimulatingOffline) {
      this.pause('SIMULATED DISCONNECT: Internet disconnected! Chunks paused.');
    } else {
      this.resume();
    }
    return this.isSimulatingOffline;
  }

  async finalizeTransfer() {
    if (this.state === 'COMPLETED') return;
    this.setState('COMPLETED', 'All chunks sent. Assembling file...');
    if (this.speedTimer) clearInterval(this.speedTimer);

    try {
      const res = await fetch(`/api/transfer/${this.transferId}/complete`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({})
      });
      const data = await res.json();

      if (data.success) {
        this.onComplete({
          transferId: this.transferId,
          sha256: data.sha256,
          integrityVerified: data.integrityVerified,
          downloadUrl: data.downloadUrl,
          shareToken: this.shareToken,
          isEncrypted: this.isEncrypted,
          encryptionKeyHex: this.encryptionKeyHex
        });
      } else {
        this.setState('ERROR', data.error);
        this.onError(data.error);
      }
    } catch (err) {
      this.setState('ERROR', 'File assembly request failed.');
      this.onError(err.message);
    }
  }

  formatSpeed(bytesPerSec) {
    if (!bytesPerSec || bytesPerSec <= 0) return '0 KB/s';
    if (bytesPerSec >= 1024 * 1024 * 1024) {
      return `${(bytesPerSec / (1024 * 1024 * 1024)).toFixed(2)} GB/s`;
    }
    if (bytesPerSec >= 1024 * 1024) {
      return `${(bytesPerSec / (1024 * 1024)).toFixed(2)} MB/s`;
    }
    return `${(bytesPerSec / 1024).toFixed(1)} KB/s`;
  }

  formatETA(seconds) {
    if (!seconds || seconds <= 0) return '0s';
    if (seconds < 60) return `${seconds}s`;
    const mins = Math.floor(seconds / 60);
    const secs = seconds % 60;
    return `${mins}m ${secs}s`;
  }
}

window.ZenChunker = ZenChunker;
