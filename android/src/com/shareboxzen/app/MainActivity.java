package com.shareboxzen.app;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class MainActivity extends Activity implements DownloadListener {

    public static final int PERMISSION_REQUEST_CODE = 1001;
    public static final int FILE_CHOOSER_REQUEST_CODE = 2002;
    public static final int OFFLINE_P2P_PICKER_CODE = 2003;

    public static final String REMOTE_APP_URL = "https://shareboxzen.onrender.com";
    public static final String LOCAL_APP_HOST = "local.shareboxzen.app";
    public static final String LOCAL_APP_URL = "https://local.shareboxzen.app/index.html";

    public WebView webView;
    public ValueCallback<Uri[]> fileUploadCallback;
    public OfflineNearbyEngine offlineEngine;
    private String pendingOfflinePeerTarget = null;

    // -------------------------------------------------------------------------
    // Hardened WebViewClient (Virtual HTTPS Offline Origin - Zero UniversalFileAccess)
    // -------------------------------------------------------------------------
    public static class AppWebViewClient extends WebViewClient {
        private final MainActivity activity;

        public AppWebViewClient(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && request != null && request.getUrl() != null) {
                Uri uri = request.getUrl();
                String host = uri.getHost();
                String path = uri.getPath() != null ? uri.getPath() : "";
                if ("shareboxzen.onrender.com".equalsIgnoreCase(host)
                        && !path.startsWith("/api/")
                        && !path.startsWith("/d/")
                        && !path.endsWith(".apk")) {
                    view.loadUrl(MainActivity.mapUriToLocalAppUrl(uri));
                    return true;
                }
            }
            return false;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (activity == null || request == null) return super.shouldInterceptRequest(view, request);

            Uri url = request.getUrl();
            if (url != null && LOCAL_APP_HOST.equalsIgnoreCase(url.getHost())) {
                String path = url.getPath();
                if (path == null || path.isEmpty() || "/".equals(path)) {
                    path = "index.html";
                }
                while (path.startsWith("/")) path = path.substring(1);
                if (path.isEmpty()) path = "index.html";

                WebResourceResponse resp = tryLoadAsset(activity, "www/" + path);
                if (resp != null) return resp;

                // Fallback to index.html for SPA hashes/routes
                if (!path.contains(".")) {
                    resp = tryLoadAsset(activity, "www/index.html");
                    if (resp != null) return resp;
                }
            }
            return super.shouldInterceptRequest(view, request);
        }

        private static WebResourceResponse tryLoadAsset(Activity act, String path) {
            try {
                InputStream is = act.getAssets().open(path);
                String mime = "text/plain";
                if (path.endsWith(".html") || path.endsWith(".htm")) mime = "text/html";
                else if (path.endsWith(".css")) mime = "text/css";
                else if (path.endsWith(".js")) mime = "application/javascript";
                else if (path.endsWith(".png")) mime = "image/png";
                else if (path.endsWith(".jpg") || path.endsWith(".jpeg")) mime = "image/jpeg";
                else if (path.endsWith(".svg")) mime = "image/svg+xml";
                else if (path.endsWith(".json")) mime = "application/json";
                else if (path.endsWith(".ico")) mime = "image/x-icon";

                WebResourceResponse response = new WebResourceResponse(mime, "UTF-8", is);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Access-Control-Allow-Origin", "*");
                    headers.put("Cache-Control", "no-cache");
                    response.setResponseHeaders(headers);
                }
                return response;
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request != null && request.isForMainFrame()) {
                Uri uri = request.getUrl();
                if (uri != null && "shareboxzen.onrender.com".equalsIgnoreCase(uri.getHost())) {
                    view.loadUrl(LOCAL_APP_URL);
                    return;
                }
            }
            super.onReceivedError(view, request, error);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M && failingUrl != null && failingUrl.contains("shareboxzen.onrender.com")) {
                view.loadUrl(LOCAL_APP_URL);
            } else {
                super.onReceivedError(view, errorCode, description, failingUrl);
            }
        }
    }

    public static class GrantPermissionTask implements Runnable {
        private final PermissionRequest request;

        public GrantPermissionTask(PermissionRequest request) {
            this.request = request;
        }

        @Override
        public void run() {
            if (request != null) {
                request.grant(request.getResources());
            }
        }
    }

    public static class AppWebChromeClient extends WebChromeClient {
        private final MainActivity activity;

        public AppWebChromeClient(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            if (activity != null) {
                activity.runOnUiThread(new GrantPermissionTask(request));
            }
        }

        @Override
        public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
            if (activity == null) return false;

            if (activity.fileUploadCallback != null) {
                activity.fileUploadCallback.onReceiveValue(null);
            }
            activity.fileUploadCallback = filePathCallback;

            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

            try {
                activity.startActivityForResult(Intent.createChooser(intent, "Select Files to Share"), FILE_CHOOSER_REQUEST_CODE);
                return true;
            } catch (Exception e) {
                activity.fileUploadCallback = null;
                Toast.makeText(activity, "Unable to open file chooser: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                return false;
            }
        }
    }

    // -------------------------------------------------------------------------
    // MediaStore & Zero-RAM Native File Writer
    // -------------------------------------------------------------------------
    public static class NativeSaveSession {
        public BufferedOutputStream bos;
        public Uri savedUri;
        public File legacyFile;
        public String fileName;
        public String cleanMime;
        public boolean isImageOrVideo;
    }

    public static NativeSaveSession openMediaStoreSession(MainActivity activity, String fileName, String mimeType) throws Exception {
        String cleanMime = resolveMimeType(fileName, mimeType);
        boolean isImage = cleanMime.startsWith("image/");
        boolean isVideo = cleanMime.startsWith("video/");

        NativeSaveSession session = new NativeSaveSession();
        session.fileName = fileName;
        session.cleanMime = cleanMime;
        session.isImageOrVideo = isImage || isVideo;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = activity.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, cleanMime);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri collectionUri;
            if (isImage) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShareBoxZen");
                collectionUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            } else if (isVideo) {
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ShareBoxZen");
                collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            } else {
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ShareBoxZen");
                collectionUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            }

            Uri savedUri = resolver.insert(collectionUri, values);
            if (savedUri == null) throw new Exception("MediaStore insert failed");
            OutputStream rawOs = resolver.openOutputStream(savedUri);
            if (rawOs == null) throw new Exception("Unable to open destination stream");
            session.savedUri = savedUri;
            session.bos = new BufferedOutputStream(rawOs, 262144);
        } else {
            File targetDir;
            if (isImage) {
                targetDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ShareBoxZen");
            } else if (isVideo) {
                targetDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ShareBoxZen");
            } else {
                targetDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ShareBoxZen");
            }
            if (!targetDir.exists()) targetDir.mkdirs();

            File targetFile = new File(targetDir, fileName);
            session.legacyFile = targetFile;
            session.savedUri = Uri.fromFile(targetFile);
            session.bos = new BufferedOutputStream(new FileOutputStream(targetFile), 262144);
        }
        return session;
    }

    public static void finalizeMediaStoreSession(MainActivity activity, NativeSaveSession session) throws Exception {
        if (session == null) return;
        if (session.bos != null) {
            session.bos.flush();
            session.bos.close();
            session.bos = null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && session.savedUri != null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            activity.getContentResolver().update(session.savedUri, values, null, null);
        } else if (session.legacyFile != null) {
            MediaScannerConnection.scanFile(activity, new String[]{session.legacyFile.getAbsolutePath()}, new String[]{session.cleanMime}, null);
        }
    }

    public static class ToastAndOpenTask implements Runnable {
        private final MainActivity activity;
        private final NativeSaveSession session;

        public ToastAndOpenTask(MainActivity activity, NativeSaveSession session) {
            this.activity = activity;
            this.session = session;
        }

        @Override
        public void run() {
            if (session.savedUri != null) {
                activity.setLastSavedFile(session.savedUri, session.cleanMime, session.fileName);
                activity.openFile(session.savedUri, session.cleanMime, session.fileName);
            }
            if (session.isImageOrVideo) {
                Toast.makeText(activity, "✓ Saved to Albums/Gallery: " + session.fileName, Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(activity, "✓ Saved to My Files / Downloads: " + session.fileName, Toast.LENGTH_LONG).show();
            }
        }
    }

    public static class ToastMessageTask implements Runnable {
        private final MainActivity activity;
        private final String message;

        public ToastMessageTask(MainActivity activity, String message) {
            this.activity = activity;
            this.message = message;
        }

        @Override
        public void run() {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
        }
    }

    public static class EvalJsTask implements Runnable {
        private final WebView webView;
        private final String script;

        public EvalJsTask(WebView webView, String script) {
            this.webView = webView;
            this.script = script;
        }

        @Override
        public void run() {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        }
    }

    public static class SaveFileTask implements Runnable {
        private final MainActivity activity;
        private final String base64Data;
        private final String fileName;
        private final String mimeType;

        public SaveFileTask(MainActivity activity, String base64Data, String fileName, String mimeType) {
            this.activity = activity;
            this.base64Data = base64Data;
            this.fileName = fileName;
            this.mimeType = mimeType;
        }

        @Override
        public void run() {
            try {
                byte[] fileBytes = Base64.decode(base64Data, Base64.DEFAULT);
                NativeSaveSession session = openMediaStoreSession(activity, fileName, mimeType);
                session.bos.write(fileBytes);
                finalizeMediaStoreSession(activity, session);
                activity.runOnUiThread(new ToastAndOpenTask(activity, session));
            } catch (Exception e) {
                activity.runOnUiThread(new ToastMessageTask(activity, "Save failed: " + e.getMessage()));
            }
        }
    }

    public static class BeginSaveTask implements Runnable {
        private final MainActivity activity;
        private final ConcurrentHashMap<String, NativeSaveSession> sessions;
        private final String id;
        private final String fileName;
        private final String mimeType;

        public BeginSaveTask(MainActivity activity, ConcurrentHashMap<String, NativeSaveSession> sessions, String id, String fileName, String mimeType) {
            this.activity = activity;
            this.sessions = sessions;
            this.id = id;
            this.fileName = fileName;
            this.mimeType = mimeType;
        }

        @Override
        public void run() {
            try {
                NativeSaveSession session = openMediaStoreSession(activity, fileName, mimeType);
                sessions.put(id, session);
            } catch (Exception e) {
                activity.runOnUiThread(new ToastMessageTask(activity, "Stream init failed: " + e.getMessage()));
            }
        }
    }

    public static class AppendSaveTask implements Runnable {
        private final ConcurrentHashMap<String, NativeSaveSession> sessions;
        private final String id;
        private final String base64Chunk;

        public AppendSaveTask(ConcurrentHashMap<String, NativeSaveSession> sessions, String id, String base64Chunk) {
            this.sessions = sessions;
            this.id = id;
            this.base64Chunk = base64Chunk;
        }

        @Override
        public void run() {
            NativeSaveSession session = sessions.get(id);
            if (session == null || session.bos == null) return;
            try {
                byte[] bytes = Base64.decode(base64Chunk, Base64.DEFAULT);
                session.bos.write(bytes);
            } catch (Exception e) {
                Log.e("ShareBoxZen", "Chunk write error: " + e.getMessage());
            }
        }
    }

    public static class FinishSaveTask implements Runnable {
        private final MainActivity activity;
        private final ConcurrentHashMap<String, NativeSaveSession> sessions;
        private final String id;

        public FinishSaveTask(MainActivity activity, ConcurrentHashMap<String, NativeSaveSession> sessions, String id) {
            this.activity = activity;
            this.sessions = sessions;
            this.id = id;
        }

        @Override
        public void run() {
            NativeSaveSession session = sessions.remove(id);
            if (session == null) return;
            try {
                finalizeMediaStoreSession(activity, session);
                activity.runOnUiThread(new ToastAndOpenTask(activity, session));
            } catch (Exception e) {
                activity.runOnUiThread(new ToastMessageTask(activity, "Finalize failed: " + e.getMessage()));
            }
        }
    }

    public static class AbortSaveTask implements Runnable {
        private final ConcurrentHashMap<String, NativeSaveSession> sessions;
        private final String id;

        public AbortSaveTask(ConcurrentHashMap<String, NativeSaveSession> sessions, String id) {
            this.sessions = sessions;
            this.id = id;
        }

        @Override
        public void run() {
            NativeSaveSession session = sessions.remove(id);
            if (session != null && session.bos != null) {
                try { session.bos.close(); } catch (Exception ignored) {}
            }
        }
    }

    public static class NativeStreamDownloadTask implements Runnable {
        private final MainActivity activity;
        private final String url;
        private final String fileName;
        private final String mimeType;
        private final String authHeader;

        public NativeStreamDownloadTask(MainActivity activity, String url, String fileName, String mimeType, String authHeader) {
            this.activity = activity;
            this.url = url;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.authHeader = authHeader;
        }

        @Override
        public void run() {
            HttpURLConnection conn = null;
            NativeSaveSession session = null;
            try {
                String currentUrl = url;
                if (currentUrl != null && currentUrl.startsWith("/")) {
                    currentUrl = REMOTE_APP_URL + currentUrl;
                }

                activity.runOnUiThread(new ToastMessageTask(activity, "⚡ High-speed download started: " + fileName));

                for (int hop = 0; hop < 5; hop++) {
                    URL parsedUrl = new URL(currentUrl);
                    conn = (HttpURLConnection) parsedUrl.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(60000);
                    if (authHeader != null && !authHeader.isEmpty() && hop == 0) {
                        conn.setRequestProperty("Authorization", authHeader);
                    }
                    int code = conn.getResponseCode();
                    if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
                            || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null) throw new Exception("Empty redirect location");
                        currentUrl = new URL(parsedUrl, loc).toString();
                        continue;
                    }
                    break;
                }

                if (conn == null) throw new Exception("Connection failed");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new Exception("Server returned HTTP " + code);
                }

                String ctype = conn.getContentType();
                if (ctype != null && ctype.toLowerCase().contains("application/json")) {
                    throw new Exception("Server returned JSON error instead of file");
                }

                session = openMediaStoreSession(activity, fileName, mimeType);
                InputStream in = new BufferedInputStream(conn.getInputStream(), 262144);
                byte[] buf = new byte[262144];
                int read;
                while ((read = in.read(buf)) != -1) {
                    session.bos.write(buf, 0, read);
                }
                in.close();
                finalizeMediaStoreSession(activity, session);
                activity.runOnUiThread(new ToastAndOpenTask(activity, session));
            } catch (Exception e) {
                if (session != null && session.bos != null) {
                    try { session.bos.close(); } catch (Exception ignored) {}
                }
                activity.runOnUiThread(new ToastMessageTask(activity, "Download failed: " + e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    // -------------------------------------------------------------------------
    // True Zero-Internet Native Offline Wi-Fi / Hotspot P2P Engine
    // UDP Discovery (45454) + Direct TCP/HTTP File Transfer Server (45455)
    // -------------------------------------------------------------------------
    public static class OfflinePeer {
        public String id;
        public String name;
        public String deviceType;
        public String ip;
        public int port;
        public long lastSeen;
    }

    public static class OfferResponseWaiter {
        public final CountDownLatch latch = new CountDownLatch(1);
        public volatile boolean accepted = false;
    }

    public static class OfflineNearbyEngine {
        public static final int UDP_PORT = 45454;
        public static final int HTTP_PORT = 45455;

        private final MainActivity activity;
        private final String myId;
        private volatile String myName;
        private volatile boolean running = false;
        private final ConcurrentHashMap<String, OfflinePeer> peers = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, OfferResponseWaiter> pendingOfferWaiters = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, OfflinePeer> incomingOffersFromPeer = new ConcurrentHashMap<>();
        private final ExecutorService executor = Executors.newCachedThreadPool();

        private DatagramSocket udpSocket;
        private ServerSocket httpServer;
        private WifiManager.MulticastLock multicastLock;

        public OfflineNearbyEngine(MainActivity activity) {
            this.activity = activity;
            String model = (Build.MODEL != null && !Build.MODEL.isEmpty()) ? Build.MODEL : "Android";
            String suffix = UUID.randomUUID().toString().substring(0, 4).toUpperCase();
            this.myId = "offline_" + suffix + "_" + Math.abs(model.hashCode() % 9999);
            this.myName = model;
        }

        public void setDeviceName(String name) {
            if (name != null && !name.trim().isEmpty()) {
                this.myName = name.trim();
            }
        }

        public String getMyId() {
            return myId;
        }

        public void start() {
            if (running) return;
            running = true;

            try {
                WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("ShareBoxZenP2PLock");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
            } catch (Exception ignored) {}

            executor.execute(new UdpListenerLoop(this));
            executor.execute(new UdpBeaconLoop(this));
            executor.execute(new HttpServerLoop(this));
        }

        public void stop() {
            running = false;
            try { if (udpSocket != null) udpSocket.close(); } catch (Exception ignored) {}
            try { if (httpServer != null) httpServer.close(); } catch (Exception ignored) {}
            try {
                if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
            } catch (Exception ignored) {}
            executor.shutdownNow();
        }

        public void triggerScanBurst() {
            executor.execute(new UdpSingleBurstTask(this));
        }

        public String getLocalIpv4Address() {
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                String fallbackIp = "";
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface iface = ifaces.nextElement();
                    if (!iface.isUp() || iface.isLoopback()) continue;
                    String ifaceName = (iface.getName() != null) ? iface.getName().toLowerCase() : "";
                    Enumeration<InetAddress> addrs = iface.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            String ip = addr.getHostAddress();
                            if (ifaceName.contains("wlan") || ifaceName.contains("ap") || ifaceName.contains("softap")
                                    || ip.startsWith("192.168.")) {
                                return ip;
                            }
                            if (fallbackIp.isEmpty() && (ip.startsWith("172.") || ip.startsWith("10."))) {
                                fallbackIp = ip;
                            }
                        }
                    }
                }
                return fallbackIp;
            } catch (Exception e) {
                return "";
            }
        }

        public String getLocalOfflineUrl() {
            String ip = getLocalIpv4Address();
            return (ip != null && !ip.isEmpty()) ? ("http://" + ip + ":" + HTTP_PORT) : "";
        }

        public String getPeersJson() {
            long now = System.currentTimeMillis();
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, OfflinePeer> e : peers.entrySet()) {
                OfflinePeer p = e.getValue();
                if (now - p.lastSeen > 8000) {
                    peers.remove(e.getKey());
                    continue;
                }
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("id", p.id);
                    obj.put("name", p.name + " (Wi-Fi / Hotspot Direct)");
                    obj.put("deviceType", p.deviceType != null ? p.deviceType : "mobile");
                    obj.put("ip", p.ip);
                    obj.put("port", p.port);
                    obj.put("offline", true);
                    arr.put(obj);
                } catch (Exception ignored) {}
            }
            return arr.toString();
        }

        private void pushPeersToJs() {
            String json = getPeersJson();
            activity.runOnUiThread(new EvalJsTask(activity.webView,
                    "if(window.onNativeNearbyPeersUpdate) window.onNativeNearbyPeersUpdate(" + json + ");"));
        }

        public void sendUdpBeaconPacket(DatagramSocket sock) {
            try {
                JSONObject beacon = new JSONObject();
                beacon.put("app", "shareboxzen");
                beacon.put("id", myId);
                beacon.put("name", myName);
                beacon.put("deviceType", "mobile");
                beacon.put("port", HTTP_PORT);
                byte[] payload = beacon.toString().getBytes("UTF-8");

                List<InetAddress> targets = new ArrayList<>();
                try { targets.add(InetAddress.getByName("255.255.255.255")); } catch (Exception ignored) {}

                // Add interface broadcast addresses
                try {
                    Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                    while (ifaces != null && ifaces.hasMoreElements()) {
                        NetworkInterface iface = ifaces.nextElement();
                        if (!iface.isUp() || iface.isLoopback()) continue;
                        for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                            InetAddress bcast = ia.getBroadcast();
                            if (bcast != null && !targets.contains(bcast)) targets.add(bcast);
                        }
                    }
                } catch (Exception ignored) {}

                // Add DHCP Gateway IP (CRITICAL for Android Hotspot host discovery across client isolation!)
                try {
                    WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        DhcpInfo dhcp = wm.getDhcpInfo();
                        if (dhcp != null && dhcp.gateway != 0) {
                            int gw = dhcp.gateway;
                            String gwIp = (gw & 0xFF) + "." + ((gw >> 8) & 0xFF) + "." + ((gw >> 16) & 0xFF) + "." + ((gw >> 24) & 0xFF);
                            if (!"0.0.0.0".equals(gwIp)) {
                                InetAddress gwAddr = InetAddress.getByName(gwIp);
                                if (!targets.contains(gwAddr)) targets.add(gwAddr);
                            }
                        }
                    }
                } catch (Exception ignored) {}

                for (InetAddress target : targets) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(payload, payload.length, target, UDP_PORT);
                        sock.send(pkt);
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }

        public void sendPairingRequest(final String peerId) {
            executor.execute(new HttpJsonPostTask(this, peerId, "/p2p/pair-request", false, null, false));
        }

        public void sendPairingAccept(final String peerId, final boolean accepted) {
            executor.execute(new HttpJsonPostTask(this, peerId, "/p2p/pair-accept", accepted, null, false));
        }

        public void respondToFileOffer(final String offerId, final boolean accepted) {
            OfflinePeer peer = incomingOffersFromPeer.remove(offerId);
            if (peer == null) return;
            executor.execute(new HttpOfferResponseTask(this, peer, offerId, accepted));
        }

        public void streamUrisToPeer(final String peerId, final Uri[] uris) {
            final OfflinePeer peer = peers.get(peerId);
            if (peer == null || uris == null || uris.length == 0) {
                activity.runOnUiThread(new ToastMessageTask(activity, "Offline peer disconnected or no file selected."));
                return;
            }
            executor.execute(new StreamFilesToPeerTask(this, peer, uris));
        }

        private void handleIncomingUdpPacket(DatagramPacket pkt) {
            try {
                String raw = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), "UTF-8");
                JSONObject obj = new JSONObject(raw);
                if (!"shareboxzen".equals(obj.optString("app"))) return;
                String id = obj.optString("id");
                if (id.isEmpty() || myId.equals(id)) return;

                String senderIp = pkt.getAddress().getHostAddress();
                boolean isNew = !peers.containsKey(id);
                OfflinePeer p = peers.get(id);
                if (p == null) p = new OfflinePeer();
                p.id = id;
                p.name = obj.optString("name", "Android Device");
                p.deviceType = obj.optString("deviceType", "mobile");
                p.ip = senderIp;
                p.port = obj.optInt("port", HTTP_PORT);
                p.lastSeen = System.currentTimeMillis();
                peers.put(id, p);

                // If newly heard or pinged unicast, immediately reply unicast so hotspot host <-> client pair instantly
                if (isNew && !obj.optBoolean("isReply", false) && udpSocket != null) {
                    try {
                        JSONObject reply = new JSONObject();
                        reply.put("app", "shareboxzen");
                        reply.put("id", myId);
                        reply.put("name", myName);
                        reply.put("deviceType", "mobile");
                        reply.put("port", HTTP_PORT);
                        reply.put("isReply", true);
                        byte[] rb = reply.toString().getBytes("UTF-8");
                        udpSocket.send(new DatagramPacket(rb, rb.length, pkt.getAddress(), UDP_PORT));
                    } catch (Exception ignored) {}
                }

                pushPeersToJs();
            } catch (Exception ignored) {}
        }

        private String httpPostJson(String targetUrl, JSONObject body) throws Exception {
            HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            byte[] bytes = body.toString().getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.close();
            int code = conn.getResponseCode();
            conn.disconnect();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            return "OK";
        }
    }

    public static class UdpListenerLoop implements Runnable {
        private final OfflineNearbyEngine engine;

        public UdpListenerLoop(OfflineNearbyEngine engine) {
            this.engine = engine;
        }

        @Override
        public void run() {
            try {
                engine.udpSocket = new DatagramSocket(null);
                engine.udpSocket.setReuseAddress(true);
                engine.udpSocket.setBroadcast(true);
                engine.udpSocket.bind(new InetSocketAddress(OfflineNearbyEngine.UDP_PORT));

                byte[] buf = new byte[4096];
                while (engine.running) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    engine.udpSocket.receive(pkt);
                    engine.handleIncomingUdpPacket(pkt);
                }
            } catch (Exception e) {
                Log.w("ShareBoxZen", "UDP listener stopped: " + e.getMessage());
            }
        }
    }

    public static class UdpBeaconLoop implements Runnable {
        private final OfflineNearbyEngine engine;

        public UdpBeaconLoop(OfflineNearbyEngine engine) {
            this.engine = engine;
        }

        @Override
        public void run() {
            while (engine.running) {
                try {
                    if (engine.udpSocket != null && !engine.udpSocket.isClosed()) {
                        engine.sendUdpBeaconPacket(engine.udpSocket);
                    }
                    engine.pushPeersToJs();
                    Thread.sleep(1500);
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception ignored) {}
            }
        }
    }

    public static class UdpSingleBurstTask implements Runnable {
        private final OfflineNearbyEngine engine;

        public UdpSingleBurstTask(OfflineNearbyEngine engine) {
            this.engine = engine;
        }

        @Override
        public void run() {
            if (engine.udpSocket != null && !engine.udpSocket.isClosed()) {
                engine.sendUdpBeaconPacket(engine.udpSocket);
            }
            engine.pushPeersToJs();
        }
    }

    public static class HttpJsonPostTask implements Runnable {
        private final OfflineNearbyEngine engine;
        private final String peerId;
        private final String endpoint;
        private final boolean accepted;
        private final String offerId;
        private final boolean includeOffer;

        public HttpJsonPostTask(OfflineNearbyEngine engine, String peerId, String endpoint, boolean accepted, String offerId, boolean includeOffer) {
            this.engine = engine;
            this.peerId = peerId;
            this.endpoint = endpoint;
            this.accepted = accepted;
            this.offerId = offerId;
            this.includeOffer = includeOffer;
        }

        @Override
        public void run() {
            OfflinePeer peer = engine.peers.get(peerId);
            if (peer == null) return;
            try {
                JSONObject payload = new JSONObject();
                payload.put("fromId", engine.myId);
                payload.put("fromName", engine.myName);
                payload.put("fromIp", engine.getLocalIpv4Address());
                payload.put("fromPort", OfflineNearbyEngine.HTTP_PORT);
                payload.put("deviceType", "mobile");
                if ("/p2p/pair-accept".equals(endpoint)) {
                    payload.put("accepted", accepted);
                }
                if (includeOffer) {
                    payload.put("offerId", offerId);
                    payload.put("accepted", accepted);
                }
                engine.httpPostJson("http://" + peer.ip + ":" + peer.port + endpoint, payload);
            } catch (Exception e) {
                engine.activity.runOnUiThread(new ToastMessageTask(engine.activity, "Could not reach peer on Wi-Fi: " + e.getMessage()));
            }
        }
    }

    public static class HttpOfferResponseTask implements Runnable {
        private final OfflineNearbyEngine engine;
        private final OfflinePeer peer;
        private final String offerId;
        private final boolean accepted;

        public HttpOfferResponseTask(OfflineNearbyEngine engine, OfflinePeer peer, String offerId, boolean accepted) {
            this.engine = engine;
            this.peer = peer;
            this.offerId = offerId;
            this.accepted = accepted;
        }

        @Override
        public void run() {
            try {
                JSONObject payload = new JSONObject();
                payload.put("offerId", offerId);
                payload.put("accepted", accepted);
                engine.httpPostJson("http://" + peer.ip + ":" + peer.port + "/p2p/file-response", payload);
            } catch (Exception ignored) {}
        }
    }

    public static class StreamFilesToPeerTask implements Runnable {
        private final OfflineNearbyEngine engine;
        private final OfflinePeer peer;
        private final Uri[] uris;

        public StreamFilesToPeerTask(OfflineNearbyEngine engine, OfflinePeer peer, Uri[] uris) {
            this.engine = engine;
            this.peer = peer;
            this.uris = uris;
        }

        @Override
        public void run() {
            ContentResolver resolver = engine.activity.getContentResolver();
            for (Uri uri : uris) {
                if (uri == null) continue;
                String fileName = "shared_file";
                long fileSize = -1;
                Cursor cursor = null;
                try {
                    cursor = resolver.query(uri, null, null, null, null);
                    if (cursor != null && cursor.moveToFirst()) {
                        int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (nameIdx != -1 && cursor.getString(nameIdx) != null) fileName = cursor.getString(nameIdx);
                        int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                        if (sizeIdx != -1) fileSize = cursor.getLong(sizeIdx);
                    }
                } catch (Exception ignored) {} finally {
                    if (cursor != null) cursor.close();
                }

                String mime = resolveMimeType(fileName, resolver.getType(uri));
                String offerId = "off_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 6);
                OfferResponseWaiter waiter = new OfferResponseWaiter();
                engine.pendingOfferWaiters.put(offerId, waiter);

                try {
                    JSONObject offer = new JSONObject();
                    offer.put("offerId", offerId);
                    offer.put("fromId", engine.myId);
                    offer.put("fromName", engine.myName);
                    offer.put("fromIp", engine.getLocalIpv4Address());
                    offer.put("fromPort", OfflineNearbyEngine.HTTP_PORT);
                    offer.put("name", fileName);
                    offer.put("size", Math.max(0, fileSize));
                    offer.put("mime", mime);

                    engine.httpPostJson("http://" + peer.ip + ":" + peer.port + "/p2p/file-offer", offer);
                    engine.activity.runOnUiThread(new ToastMessageTask(engine.activity, "Waiting for " + peer.name + " to accept " + fileName + "..."));

                    boolean gotReply = waiter.latch.await(60, TimeUnit.SECONDS);
                    engine.pendingOfferWaiters.remove(offerId);
                    if (!gotReply || !waiter.accepted) {
                        engine.activity.runOnUiThread(new ToastMessageTask(engine.activity, "Peer declined or timed out for " + fileName));
                        continue;
                    }

                    // Stream straight from ContentResolver -> peer's HTTP server with 256KB buffer
                    String uploadUrl = "http://" + peer.ip + ":" + peer.port + "/p2p/upload?name="
                            + URLEncoder.encode(fileName, "UTF-8")
                            + "&size=" + Math.max(0, fileSize)
                            + "&mime=" + URLEncoder.encode(mime, "UTF-8");

                    HttpURLConnection conn = (HttpURLConnection) new URL(uploadUrl).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(120000);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/octet-stream");
                    if (fileSize > 0) {
                        conn.setFixedLengthStreamingMode(fileSize);
                    } else {
                        conn.setChunkedStreamingMode(262144);
                    }

                    InputStream in = new BufferedInputStream(resolver.openInputStream(uri), 262144);
                    OutputStream out = new BufferedOutputStream(conn.getOutputStream(), 262144);

                    byte[] buf = new byte[262144];
                    long sent = 0;
                    long startTime = System.currentTimeMillis();
                    long lastUi = 0;
                    int r;
                    while ((r = in.read(buf)) != -1) {
                        out.write(buf, 0, r);
                        sent += r;
                        long now = System.currentTimeMillis();
                        if (now - lastUi >= 200) {
                            lastUi = now;
                            pushProgress(engine.activity, fileName, sent, fileSize, startTime);
                        }
                    }
                    out.flush();
                    out.close();
                    in.close();
                    pushProgress(engine.activity, fileName, sent, Math.max(fileSize, sent), startTime);

                    int code = conn.getResponseCode();
                    conn.disconnect();
                    if (code < 200 || code >= 300) throw new Exception("Upload HTTP " + code);

                    JSONObject done = new JSONObject();
                    done.put("fileName", fileName);
                    done.put("size", sent);
                    done.put("direction", "sent");
                    engine.activity.runOnUiThread(new EvalJsTask(engine.activity.webView,
                            "if(window.onNativeNearbyComplete) window.onNativeNearbyComplete(" + done.toString() + ");"));
                } catch (Exception e) {
                    engine.pendingOfferWaiters.remove(offerId);
                    engine.activity.runOnUiThread(new ToastMessageTask(engine.activity, "Offline send failed: " + e.getMessage()));
                }
            }
        }

        private void pushProgress(MainActivity act, String name, long sent, long total, long startTime) {
            try {
                long elapsedMs = Math.max(1, System.currentTimeMillis() - startTime);
                double speedBps = (sent * 1000.0) / elapsedMs;
                double speedMbps = speedBps / (1024.0 * 1024.0);
                int pct = total > 0 ? Math.min(100, (int) Math.round((sent * 100.0) / total)) : 0;
                long remSec = (total > sent && speedBps > 0) ? (long) Math.ceil((total - sent) / speedBps) : 0;

                JSONObject st = new JSONObject();
                st.put("mode", "⚡ Zero-Internet Wi-Fi Direct");
                st.put("fileName", name);
                st.put("percent", pct);
                st.put("speed", String.format(java.util.Locale.US, "%.1f MB/s", speedMbps));
                st.put("eta", remSec > 0 ? remSec + "s" : "Finishing...");
                st.put("sha256Status", "Direct TCP Stream");
                act.runOnUiThread(new EvalJsTask(act.webView,
                        "if(window.onNativeNearbyProgress) window.onNativeNearbyProgress(" + st.toString() + ");"));
            } catch (Exception ignored) {}
        }
    }

    public static class HttpServerLoop implements Runnable {
        private final OfflineNearbyEngine engine;

        public HttpServerLoop(OfflineNearbyEngine engine) {
            this.engine = engine;
        }

        @Override
        public void run() {
            try {
                engine.httpServer = new ServerSocket();
                engine.httpServer.setReuseAddress(true);
                engine.httpServer.bind(new InetSocketAddress(OfflineNearbyEngine.HTTP_PORT));
                while (engine.running) {
                    Socket client = engine.httpServer.accept();
                    engine.executor.execute(new HttpConnectionHandler(engine, client));
                }
            } catch (Exception e) {
                Log.w("ShareBoxZen", "Offline HTTP server stopped: " + e.getMessage());
            }
        }
    }

    public static class HttpConnectionHandler implements Runnable {
        private final OfflineNearbyEngine engine;
        private final Socket socket;

        public HttpConnectionHandler(OfflineNearbyEngine engine, Socket socket) {
            this.engine = engine;
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                socket.setSoTimeout(60000);
                InputStream rawIn = new BufferedInputStream(socket.getInputStream(), 262144);
                OutputStream rawOut = socket.getOutputStream();

                // Read HTTP headers up to \r\n\r\n
                ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
                int prev4 = 0;
                int b;
                while ((b = rawIn.read()) != -1) {
                    headerBuf.write(b);
                    prev4 = ((prev4 << 8) | (b & 0xFF));
                    if (prev4 == 0x0D0A0D0A) break;
                    if (headerBuf.size() > 32768) return;
                }
                String headerStr = headerBuf.toString("ISO-8859-1");
                String[] lines = headerStr.split("\r\n");
                if (lines.length == 0) return;

                String[] reqParts = lines[0].split(" ");
                if (reqParts.length < 2) return;
                String method = reqParts[0];
                String fullPath = reqParts[1];
                String pathOnly = fullPath.contains("?") ? fullPath.substring(0, fullPath.indexOf("?")) : fullPath;
                String queryStr = fullPath.contains("?") ? fullPath.substring(fullPath.indexOf("?") + 1) : "";

                long contentLength = -1;
                for (int i = 1; i < lines.length; i++) {
                    int colon = lines[i].indexOf(':');
                    if (colon > 0) {
                        String k = lines[i].substring(0, colon).trim().toLowerCase();
                        String v = lines[i].substring(colon + 1).trim();
                        if ("content-length".equals(k)) {
                            try { contentLength = Long.parseLong(v); } catch (Exception ignored) {}
                        }
                    }
                }

                if ("GET".equals(method) && "/".equals(pathOnly)) {
                    String html = "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'><title>ShareBoxZen Offline</title>"
                            + "<style>body{font-family:sans-serif;background:#000;color:#F8FAFC;text-align:center;padding:2rem;}a{display:inline-block;margin-top:1.5rem;padding:1rem 1.8rem;background:#38BDF8;color:#020617;text-decoration:none;border-radius:12px;font-weight:700;}</style></head>"
                            + "<body><h2>⚡ ShareBoxZen Zero-Internet Node</h2><p>Device: <strong>" + engine.myName + "</strong></p>"
                            + "<p>Don't have the app on this phone? Download ShareBoxZen directly over this hotspot with zero mobile data:</p>"
                            + "<a href='/ShareBoxZen.apk'>Download ShareBoxZen App (APK)</a></body></html>";
                    sendHttpResponse(rawOut, 200, "text/html; charset=UTF-8", html.getBytes("UTF-8"));
                    return;
                }

                if ("GET".equals(method) && "/ShareBoxZen.apk".equals(pathOnly)) {
                    File apkFile = new File(engine.activity.getApplicationInfo().sourceDir);
                    if (!apkFile.exists()) {
                        sendHttpResponse(rawOut, 404, "text/plain", "APK unavailable".getBytes("UTF-8"));
                        return;
                    }
                    String hdr = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/vnd.android.package-archive\r\n"
                            + "Content-Disposition: attachment; filename=\"ShareBoxZen.apk\"\r\n"
                            + "Content-Length: " + apkFile.length() + "\r\n"
                            + "Connection: close\r\n\r\n";
                    rawOut.write(hdr.getBytes("ISO-8859-1"));
                    FileInputStream fis = new FileInputStream(apkFile);
                    byte[] fbuf = new byte[131072];
                    int r;
                    while ((r = fis.read(fbuf)) != -1) rawOut.write(fbuf, 0, r);
                    fis.close();
                    rawOut.flush();
                    return;
                }

                if ("GET".equals(method) && "/p2p/ping".equals(pathOnly)) {
                    JSONObject pong = new JSONObject();
                    pong.put("ok", true);
                    pong.put("id", engine.myId);
                    pong.put("name", engine.myName);
                    sendHttpResponse(rawOut, 200, "application/json", pong.toString().getBytes("UTF-8"));
                    return;
                }

                if ("POST".equals(method) && "/p2p/upload".equals(pathOnly)) {
                    Map<String, String> params = parseQueryParams(queryStr);
                    String fileName = params.containsKey("name") ? params.get("name") : ("file_" + System.currentTimeMillis());
                    long totalSize = params.containsKey("size") ? Long.parseLong(params.get("size")) : contentLength;
                    String mime = params.containsKey("mime") ? params.get("mime") : resolveMimeType(fileName, "");

                    NativeSaveSession session = openMediaStoreSession(engine.activity, fileName, mime);
                    byte[] buf = new byte[262144];
                    long received = 0;
                    long startTime = System.currentTimeMillis();
                    long lastUi = 0;
                    long remaining = contentLength;

                    while (remaining != 0) {
                        int toRead = (remaining > 0 && remaining < buf.length) ? (int) remaining : buf.length;
                        int r = rawIn.read(buf, 0, toRead);
                        if (r == -1) break;
                        session.bos.write(buf, 0, r);
                        received += r;
                        if (remaining > 0) remaining -= r;

                        long now = System.currentTimeMillis();
                        if (now - lastUi >= 200) {
                            lastUi = now;
                            long elapsed = Math.max(1, now - startTime);
                            double speedMbps = ((received * 1000.0) / elapsed) / (1024.0 * 1024.0);
                            int pct = totalSize > 0 ? Math.min(100, (int) Math.round((received * 100.0) / totalSize)) : 100;
                            JSONObject st = new JSONObject();
                            st.put("mode", "⚡ Zero-Internet Wi-Fi Direct");
                            st.put("fileName", fileName);
                            st.put("percent", pct);
                            st.put("speed", String.format(java.util.Locale.US, "%.1f MB/s", speedMbps));
                            st.put("eta", "Receiving...");
                            st.put("sha256Status", "Direct Flash Stream");
                            engine.activity.runOnUiThread(new EvalJsTask(engine.activity.webView,
                                    "if(window.onNativeNearbyProgress) window.onNativeNearbyProgress(" + st.toString() + ");"));
                        }
                    }

                    finalizeMediaStoreSession(engine.activity, session);
                    engine.activity.runOnUiThread(new ToastAndOpenTask(engine.activity, session));

                    JSONObject done = new JSONObject();
                    done.put("fileName", fileName);
                    done.put("size", received);
                    done.put("direction", "received");
                    engine.activity.runOnUiThread(new EvalJsTask(engine.activity.webView,
                            "if(window.onNativeNearbyComplete) window.onNativeNearbyComplete(" + done.toString() + ");"));

                    sendHttpResponse(rawOut, 200, "application/json", "{\"success\":true}".getBytes("UTF-8"));
                    return;
                }

                // Read small JSON body for signaling endpoints
                byte[] bodyBytes = new byte[contentLength > 0 && contentLength < 65536 ? (int) contentLength : 0];
                int off = 0;
                while (off < bodyBytes.length) {
                    int r = rawIn.read(bodyBytes, off, bodyBytes.length - off);
                    if (r == -1) break;
                    off += r;
                }
                JSONObject json = bodyBytes.length > 0 ? new JSONObject(new String(bodyBytes, "UTF-8")) : new JSONObject();
                String remoteIp = socket.getInetAddress().getHostAddress();

                if ("POST".equals(method) && "/p2p/pair-request".equals(pathOnly)) {
                    String fid = json.optString("fromId");
                    String fname = json.optString("fromName", "Nearby Phone");
                    int fport = json.optInt("fromPort", OfflineNearbyEngine.HTTP_PORT);
                    String fip = json.optString("fromIp", remoteIp);
                    if (fip.isEmpty()) fip = remoteIp;

                    OfflinePeer p = new OfflinePeer();
                    p.id = fid;
                    p.name = fname;
                    p.deviceType = json.optString("deviceType", "mobile");
                    p.ip = fip;
                    p.port = fport;
                    p.lastSeen = System.currentTimeMillis();
                    engine.peers.put(fid, p);
                    engine.pushPeersToJs();

                    JSONObject ev = new JSONObject();
                    ev.put("id", fid);
                    ev.put("name", fname + " (Wi-Fi / Hotspot Direct)");
                    ev.put("deviceType", p.deviceType);
                    engine.activity.runOnUiThread(new EvalJsTask(engine.activity.webView,
                            "if(window.onNativeNearbyPairRequest) window.onNativeNearbyPairRequest(" + ev.toString() + ");"));
                    sendHttpResponse(rawOut, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
                } else if ("POST".equals(method) && "/p2p/pair-accept".equals(pathOnly)) {
                    String fid = json.optString("fromId");
                    String fname = json.optString("fromName", "Nearby Phone");
                    boolean accepted = json.optBoolean("accepted", true);
                    JSONObject ev = new JSONObject();
                    ev.put("id", fid);
                    ev.put("name", fname + " (Wi-Fi / Hotspot Direct)");
                    ev.put("accepted", accepted);
                    engine.activity.runOnUiThread(new EvalJsTask(engine.activity.webView,
                            "if(window.onNativeNearbyPaired) window.onNativeNearbyPaired(" + ev.toString() + ");"));
                    sendHttpResponse(rawOut, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
                } else if ("POST".equals(method) && "/p2p/file-offer".equals(pathOnly)) {
                    String fid = json.optString("fromId");
                    String offerId = json.optString("offerId");
                    OfflinePeer p = engine.peers.get(fid);
                    if (p == null) {
                        p = new OfflinePeer();
                        p.id = fid;
                        p.name = json.optString("fromName", "Nearby Phone");
                        p.ip = json.optString("fromIp", remoteIp);
                        if (p.ip.isEmpty()) p.ip = remoteIp;
                        p.port = json.optInt("fromPort", OfflineNearbyEngine.HTTP_PORT);
                        p.lastSeen = System.currentTimeMillis();
                        engine.peers.put(fid, p);
                    }
                    engine.incomingOffersFromPeer.put(offerId, p);

                    JSONObject ev = new JSONObject();
                    ev.put("offerId", offerId);
                    ev.put("fromId", fid);
                    ev.put("fromName", json.optString("fromName", "Nearby Phone"));
                    ev.put("name", json.optString("name", "File"));
                    ev.put("size", json.optLong("size", 0));
                    engine.activity.runOnUiThread(new EvalJsTask(engine.activity.webView,
                            "if(window.onNativeNearbyFileOffer) window.onNativeNearbyFileOffer(" + ev.toString() + ");"));
                    sendHttpResponse(rawOut, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
                } else if ("POST".equals(method) && "/p2p/file-response".equals(pathOnly)) {
                    String offerId = json.optString("offerId");
                    OfferResponseWaiter w = engine.pendingOfferWaiters.get(offerId);
                    if (w != null) {
                        w.accepted = json.optBoolean("accepted", false);
                        w.latch.countDown();
                    }
                    sendHttpResponse(rawOut, 200, "application/json", "{\"ok\":true}".getBytes("UTF-8"));
                } else {
                    sendHttpResponse(rawOut, 404, "text/plain", "Not Found".getBytes("UTF-8"));
                }
            } catch (Exception e) {
                Log.w("ShareBoxZen", "P2P handler error: " + e.getMessage());
            } finally {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }

        private Map<String, String> parseQueryParams(String q) {
            Map<String, String> map = new HashMap<>();
            if (q == null || q.isEmpty()) return map;
            for (String pair : q.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    try {
                        map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                                URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                    } catch (Exception ignored) {}
                }
            }
            return map;
        }

        private void sendHttpResponse(OutputStream out, int code, String mime, byte[] body) throws Exception {
            String status = (code == 200) ? "200 OK" : (code == 404 ? "404 Not Found" : "500 Error");
            String hdr = "HTTP/1.1 " + status + "\r\n"
                    + "Content-Type: " + mime + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes("ISO-8859-1"));
            out.write(body);
            out.flush();
        }
    }

    public static class DownloadCompleteReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) {
                long downloadId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                if (downloadId != -1) {
                    try {
                        DownloadManager dm = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
                        if (dm != null) {
                            DownloadManager.Query query = new DownloadManager.Query();
                            query.setFilterById(downloadId);
                            Cursor cursor = dm.query(query);
                            if (cursor != null) {
                                if (cursor.moveToFirst()) {
                                    int statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS);
                                    if (statusIdx != -1 && cursor.getInt(statusIdx) == DownloadManager.STATUS_SUCCESSFUL) {
                                        Uri downloadedUri = dm.getUriForDownloadedFile(downloadId);
                                        String mime = dm.getMimeTypeForDownloadedFile(downloadId);
                                        int titleIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TITLE);
                                        String title = titleIdx != -1 ? cursor.getString(titleIdx) : "File";

                                        if (downloadedUri != null) {
                                            Intent openIntent = new Intent(Intent.ACTION_VIEW);
                                            openIntent.setDataAndType(downloadedUri, mime);
                                            openIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                                            Intent chooser = Intent.createChooser(openIntent, "Open " + title);
                                            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                            try {
                                                context.startActivity(chooser);
                                            } catch (Exception ignored) {}
                                        }
                                    }
                                }
                                cursor.close();
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
    }

    public static class OpenLastFileTask implements Runnable {
        private final MainActivity activity;

        public OpenLastFileTask(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            activity.openLastSavedFile();
        }
    }

    public static class LaunchOfflinePickerTask implements Runnable {
        private final MainActivity activity;
        private final String peerId;

        public LaunchOfflinePickerTask(MainActivity activity, String peerId) {
            this.activity = activity;
            this.peerId = peerId;
        }

        @Override
        public void run() {
            activity.launchOfflineP2PPicker(peerId);
        }
    }

    public static class NativeFileBridge {
        private final MainActivity activity;
        private final ExecutorService writerExecutor = Executors.newSingleThreadExecutor();
        private final ExecutorService downloadExecutor = Executors.newFixedThreadPool(4);
        private final ConcurrentHashMap<String, NativeSaveSession> activeSessions = new ConcurrentHashMap<>();

        public NativeFileBridge(MainActivity activity) {
            this.activity = activity;
        }

        @JavascriptInterface
        public boolean isNativeDownloaderAvailable() {
            return true;
        }

        @JavascriptInterface
        public void saveFileToDevice(String base64Data, String fileName, String mimeType) {
            if (base64Data == null || fileName == null) return;
            writerExecutor.execute(new SaveFileTask(activity, base64Data, fileName, mimeType));
        }

        @JavascriptInterface
        public void beginNativeFileSave(String transferId, String fileName, String mimeType) {
            if (transferId == null || fileName == null) return;
            writerExecutor.execute(new BeginSaveTask(activity, activeSessions, transferId, fileName, mimeType));
        }

        @JavascriptInterface
        public void appendNativeFileChunk(String transferId, String base64Chunk) {
            if (transferId == null || base64Chunk == null) return;
            writerExecutor.execute(new AppendSaveTask(activeSessions, transferId, base64Chunk));
        }

        @JavascriptInterface
        public void finishNativeFileSave(String transferId) {
            if (transferId == null) return;
            writerExecutor.execute(new FinishSaveTask(activity, activeSessions, transferId));
        }

        @JavascriptInterface
        public void abortNativeFileSave(String transferId) {
            if (transferId == null) return;
            writerExecutor.execute(new AbortSaveTask(activeSessions, transferId));
        }

        @JavascriptInterface
        public void downloadFileFromUrl(String url, String fileName, String mimeType, String authHeader) {
            if (url == null) return;
            downloadExecutor.execute(new NativeStreamDownloadTask(activity, url, fileName, mimeType, authHeader));
        }

        @JavascriptInterface
        public void openLastSavedFile() {
            activity.runOnUiThread(new OpenLastFileTask(activity));
        }

        // Offline Zero-Internet Nearby Bridge Methods
        @JavascriptInterface
        public String getOfflineNearbyPeers() {
            return activity.offlineEngine != null ? activity.offlineEngine.getPeersJson() : "[]";
        }

        @JavascriptInterface
        public String getLocalOfflineUrl() {
            return activity.offlineEngine != null ? activity.offlineEngine.getLocalOfflineUrl() : "";
        }

        @JavascriptInterface
        public void setOfflineDeviceName(String name) {
            if (activity.offlineEngine != null) activity.offlineEngine.setDeviceName(name);
        }

        @JavascriptInterface
        public String refreshOfflineScan() {
            if (activity.offlineEngine != null) {
                activity.offlineEngine.triggerScanBurst();
                return activity.offlineEngine.getPeersJson();
            }
            return "[]";
        }

        @JavascriptInterface
        public void requestOfflinePairing(String peerId) {
            if (activity.offlineEngine != null) activity.offlineEngine.sendPairingRequest(peerId);
        }

        @JavascriptInterface
        public void acceptOfflinePairing(String peerId, boolean accepted) {
            if (activity.offlineEngine != null) activity.offlineEngine.sendPairingAccept(peerId, accepted);
        }

        @JavascriptInterface
        public void respondOfflineFileOffer(String offerId, boolean accepted) {
            if (activity.offlineEngine != null) activity.offlineEngine.respondToFileOffer(offerId, accepted);
        }

        @JavascriptInterface
        public void sendFileToOfflinePeer(String peerId) {
            activity.runOnUiThread(new LaunchOfflinePickerTask(activity, peerId));
        }
    }

    public static class NativeSecureStorageBridge {
        private static final String KEY_ALIAS = "ShareBoxZenSecureAuthKey";
        private static final String PREF_NAME = "shareboxzen_keystore_prefs";
        private static final String PREF_TOKEN = "enc_auth_token";
        private static final String PREF_IV = "enc_auth_iv";

        private final MainActivity activity;

        public NativeSecureStorageBridge(MainActivity activity) {
            this.activity = activity;
            ensureKey();
        }

        private void ensureKey() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
                    keyStore.load(null);
                    if (!keyStore.containsAlias(KEY_ALIAS)) {
                        KeyGenerator keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                        keyGenerator.init(new KeyGenParameterSpec.Builder(
                                KEY_ALIAS,
                                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                                .build());
                        keyGenerator.generateKey();
                    }
                }
            } catch (Exception e) {
                Log.w("ShareBoxZen", "Keystore init notice: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void setAuthToken(String token) {
            if (token == null || token.isEmpty()) {
                clearAuthToken();
                return;
            }
            try {
                SharedPreferences prefs = activity.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
                    keyStore.load(null);
                    SecretKey key = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, key);
                    byte[] iv = cipher.getIV();
                    byte[] encrypted = cipher.doFinal(token.getBytes("UTF-8"));
                    prefs.edit()
                            .putString(PREF_TOKEN, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                            .putString(PREF_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                            .apply();
                } else {
                    prefs.edit().putString(PREF_TOKEN, token).apply();
                }
            } catch (Exception e) {
                Log.w("ShareBoxZen", "Token store error: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public String getAuthToken() {
            try {
                SharedPreferences prefs = activity.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
                String encToken = prefs.getString(PREF_TOKEN, null);
                if (encToken == null) return null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    String ivStr = prefs.getString(PREF_IV, null);
                    if (ivStr == null) return null;
                    KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
                    keyStore.load(null);
                    SecretKey key = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    byte[] iv = Base64.decode(ivStr, Base64.NO_WRAP);
                    cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
                    byte[] plainBytes = cipher.doFinal(Base64.decode(encToken, Base64.NO_WRAP));
                    return new String(plainBytes, "UTF-8");
                } else {
                    return encToken;
                }
            } catch (Exception e) {
                return null;
            }
        }

        @JavascriptInterface
        public void clearAuthToken() {
            SharedPreferences prefs = activity.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            prefs.edit().clear().apply();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        );

        webView = new WebView(this);
        setContentView(webView);

        setupWebSettings();
        setupClients();
        requestAppPermissions();

        offlineEngine = new OfflineNearbyEngine(this);
        offlineEngine.start();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(new DownloadCompleteReceiver(), new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(new DownloadCompleteReceiver(), new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE));
            }
        } catch (Exception ignored) {}

        webView.loadUrl(buildLocalUrlFromIntent(getIntent()));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (webView != null && intent != null && intent.getData() != null) {
            webView.loadUrl(buildLocalUrlFromIntent(intent));
        }
    }

    public static String mapUriToLocalAppUrl(Uri data) {
        if (data == null) return LOCAL_APP_URL;
        String path = data.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            path = "/index.html";
        }
        StringBuilder sb = new StringBuilder("https://");
        sb.append(LOCAL_APP_HOST).append(path);
        String query = data.getEncodedQuery();
        if (query != null && !query.isEmpty()) {
            sb.append("?").append(query);
        }
        String frag = data.getEncodedFragment();
        if (frag != null && !frag.isEmpty()) {
            sb.append("#").append(frag);
        }
        return sb.toString();
    }

    private String buildLocalUrlFromIntent(Intent intent) {
        if (intent == null) return LOCAL_APP_URL;
        return mapUriToLocalAppUrl(intent.getData());
    }

    private boolean isInternetLikelyConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network nw = cm.getActiveNetwork();
                if (nw == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(nw);
                return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            } else {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                return ni != null && ni.isConnected();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private void setupWebSettings() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // Hardened: Zero universal file URL access (eliminates Play Protect / iManager AV red flags!)
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
    }

    private void setupClients() {
        webView.setWebViewClient(new AppWebViewClient(this));
        webView.setWebChromeClient(new AppWebChromeClient(this));
        webView.setDownloadListener(this);
        webView.addJavascriptInterface(new NativeFileBridge(this), "ShareBoxAndroid");
        webView.addJavascriptInterface(new NativeSecureStorageBridge(this), "ShareBoxAndroidSecureStorage");
    }

    public void launchOfflineP2PPicker(String peerId) {
        this.pendingOfflinePeerTarget = peerId;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(intent, "Select Files for Wi-Fi / Hotspot Direct Send"), OFFLINE_P2P_PICKER_CODE);
        } catch (Exception e) {
            this.pendingOfflinePeerTarget = null;
            Toast.makeText(this, "Unable to open picker: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
        enqueueDownload(url, userAgent, contentDisposition, mimetype, null);
    }

    private Uri lastSavedUri = null;
    private String lastSavedMime = null;
    private String lastSavedName = null;

    public void setLastSavedFile(Uri uri, String mime, String name) {
        this.lastSavedUri = uri;
        this.lastSavedMime = mime;
        this.lastSavedName = name;
    }

    public void openLastSavedFile() {
        if (lastSavedUri != null && lastSavedMime != null) {
            openFile(lastSavedUri, lastSavedMime, lastSavedName != null ? lastSavedName : "File");
        } else {
            Toast.makeText(this, "No recently saved file to open.", Toast.LENGTH_SHORT).show();
        }
    }

    public void openFile(Uri fileUri, String mimeType, String fileName) {
        if (fileUri == null) return;
        try {
            Intent viewIntent = new Intent(Intent.ACTION_VIEW);
            viewIntent.setDataAndType(fileUri, mimeType);
            viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            Intent chooser = Intent.createChooser(viewIntent, "Open " + (fileName != null ? fileName : "file"));
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(chooser);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "✓ File saved! Open with your file manager: " + fileName, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Log.e("ShareBoxZen", "Failed to launch viewer: " + e.getMessage());
        }
    }

    public static String resolveMimeType(String fileName, String fallback) {
        if (fileName == null) return (fallback != null && !fallback.isEmpty()) ? fallback : "application/octet-stream";
        String lower = fileName.toLowerCase();
        int dotIdx = lower.lastIndexOf('.');
        if (dotIdx != -1) {
            String ext = lower.substring(dotIdx + 1);
            switch (ext) {
                case "pdf": return "application/pdf";
                case "doc": return "application/msword";
                case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                case "xls": return "application/vnd.ms-excel";
                case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                case "ppt": return "application/vnd.ms-powerpoint";
                case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
                case "txt": return "text/plain";
                case "csv": return "text/csv";
                case "jpg":
                case "jpeg": return "image/jpeg";
                case "png": return "image/png";
                case "gif": return "image/gif";
                case "webp": return "image/webp";
                case "svg": return "image/svg+xml";
                case "bmp": return "image/bmp";
                case "mp4": return "video/mp4";
                case "mkv": return "video/x-matroska";
                case "mov": return "video/quicktime";
                case "avi": return "video/x-msvideo";
                case "webm": return "video/webm";
                case "mp3": return "audio/mpeg";
                case "wav": return "audio/wav";
                case "zip": return "application/zip";
                case "rar": return "application/x-rar-compressed";
                case "7z": return "application/x-7z-compressed";
                case "apk": return "application/vnd.android.package-archive";
            }
        }
        return (fallback != null && !fallback.isEmpty()) ? fallback : "application/octet-stream";
    }

    public void enqueueDownload(String url, String userAgent, String contentDisposition, String mimetype, String customFileName) {
        try {
            String fileName = (customFileName != null && !customFileName.isEmpty())
                    ? customFileName
                    : URLUtil.guessFileName(url, contentDisposition, mimetype);

            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            String cleanMime = resolveMimeType(fileName, mimetype);
            request.setMimeType(cleanMime);
            if (userAgent != null && !userAgent.isEmpty()) request.addRequestHeader("User-Agent", userAgent);

            request.setTitle(fileName);
            request.setDescription("ShareBoxZen Downloading...");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                request.allowScanningByMediaScanner();
            }

            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(request);
                Toast.makeText(this, "Downloading to My Files: " + fileName, Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "Download error: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private Uri[] extractResultUris(Intent data) {
        if (data == null) return null;
        ClipData clipData = data.getClipData();
        if (clipData != null) {
            ArrayList<Uri> uris = new ArrayList<>();
            for (int i = 0; i < clipData.getItemCount(); i++) {
                uris.add(clipData.getItemAt(i).getUri());
            }
            return uris.toArray(new Uri[0]);
        } else if (data.getData() != null) {
            return new Uri[]{ data.getData() };
        }
        return null;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQUEST_CODE) {
            if (fileUploadCallback == null) return;
            Uri[] results = (resultCode == Activity.RESULT_OK) ? extractResultUris(data) : null;
            fileUploadCallback.onReceiveValue(results);
            fileUploadCallback = null;
        } else if (requestCode == OFFLINE_P2P_PICKER_CODE) {
            String targetPeer = this.pendingOfflinePeerTarget;
            this.pendingOfflinePeerTarget = null;
            if (resultCode == Activity.RESULT_OK && targetPeer != null && offlineEngine != null) {
                Uri[] uris = extractResultUris(data);
                if (uris != null && uris.length > 0) {
                    offlineEngine.streamUrisToPeer(targetPeer, uris);
                }
            }
        } else {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    private void requestAppPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ArrayList<String> perms = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.CAMERA);
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
                }
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
                }
            } else {
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                    perms.add(Manifest.permission.READ_MEDIA_IMAGES);
                }
                if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                    perms.add(Manifest.permission.READ_MEDIA_VIDEO);
                }
            }
            if (!perms.isEmpty()) {
                requestPermissions(perms.toArray(new String[0]), PERMISSION_REQUEST_CODE);
            }
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        if (offlineEngine != null) {
            offlineEngine.stop();
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
