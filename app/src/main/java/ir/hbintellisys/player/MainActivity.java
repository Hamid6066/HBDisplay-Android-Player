package ir.hbintellisys.player;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final String TAG = "HBDisplayPlayer";
    private static final String PREFS = "hbdisplay_player";
    private static final String KEY_URL = "display_url";
    private static final String KEY_SITE = "site_code";
    private static final String KEY_MONITOR = "monitor_id";
    private static final String KEY_DEVICE_KEY = "device_key";
    private static final String DEVICE_KEY_HEADER = "X-HBDisplay-Device-Key";
    private static final long HEALTH_INTERVAL_MS = 15_000L;
    private static final long RETRY_DELAY_MS = 10_000L;
    private static final int CONNECT_TIMEOUT_MS = 4_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final long SCREENSHOT_INTERVAL_MS = 300_000L;
    private static final int SCREENSHOT_JPEG_QUALITY = 82;
    private static final int SIGNAGE_BASE_DPI = 160;

    private WebView webView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    // Isolated OTA staging; never scheduled automatically in the development build.
    private final OtaBackgroundWorker otaWorker = new OtaBackgroundWorker();
    private final AtomicBoolean probeRunning = new AtomicBoolean(false);
    private final AtomicBoolean screenshotRunning = new AtomicBoolean(false);
    private long lastScreenshotAttemptMs = 0L;
    private boolean offline = false;
    private boolean pageShown = false;
    // WebView uses a stable logical HTTPS origin; native requests select the live route.
    private String displayUrl;
    private ConnectionManager transport;
    private String legacyCacheOrigin;
    private boolean authScreenShown;
    private String previousRoute;
    private static final String MONITOR_HEADER = "X-HBDisplay-Monitor-Id";
    private String siteCode;
    private String monitorId;
    private String deviceKey;
    private File offlineCacheDir;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private long lastReconnectRequestMs = 0L;
    private long lastUpdateCheckAttemptMs = 0L;
    private static final long RECONNECT_THROTTLE_MS = 30_000L;
    private static final long UPDATE_CHECK_INTERVAL_MS = 900_000L;

    private final Runnable healthLoop = new Runnable() {
        @Override public void run() { probeServer(); handler.postDelayed(this, HEALTH_INTERVAL_MS); }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyImmersiveMode();
        loadConfiguration(getIntent());
        monitorId = resolveMonitorId();
        Log.i(TAG, "Monitor identity=" + monitorId);
        if (!validIdentity()) {
            showRegistrationRequired();
            return;
        }
        transport = new ConnectionManager(siteCode);
        displayUrl = transport.primary() + "/";
        legacyCacheOrigin = findLegacyCacheOrigin();

        offlineCacheDir = new File(getFilesDir(), "offline_cache");
        if (!offlineCacheDir.exists() && !offlineCacheDir.mkdirs()) Log.w(TAG, "Could not create offline cache directory");
        requestTailscaleRecovery();
        WatchdogReceiver.schedule(this);
        registerConnectivityCallback();
        createWebView();
        if (hasCachedUrl(displayUrl)) webView.loadUrl(displayUrl);
        else showOfflinePage();
        handler.post(healthLoop);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Existing device identity is deliberately not writable via exported launcher intents.
        requestTailscaleRecovery();
        WatchdogReceiver.schedule(this);
    }

    @Override protected void onResume() { super.onResume(); applyImmersiveMode(); requestTailscaleRecovery(); WatchdogReceiver.schedule(this); }
    @Override protected void onStop() { WatchdogReceiver.schedule(this); super.onStop(); }
    @Override protected void onDestroy() { if(connectivityManager!=null&&networkCallback!=null){try{connectivityManager.unregisterNetworkCallback(networkCallback);}catch(Exception ignored){}} handler.removeCallbacksAndMessages(null); executor.shutdownNow(); otaWorker.shutdown(); if(webView!=null){webView.stopLoading();webView.destroy();} super.onDestroy(); }

    private void requestTailscaleRecovery(){long now=android.os.SystemClock.elapsedRealtime();if(lastReconnectRequestMs!=0L&&now-lastReconnectRequestMs<RECONNECT_THROTTLE_MS)return;lastReconnectRequestMs=now;BootReceiver.requestTailscaleConnect(this);}

    private void registerConnectivityCallback(){
        connectivityManager=(ConnectivityManager)getSystemService(Context.CONNECTIVITY_SERVICE);
        if(connectivityManager==null)return;
        networkCallback=new ConnectivityManager.NetworkCallback(){
            @Override public void onAvailable(Network network){handler.post(()->{if(!isFinishing()&&!isDestroyed()){Log.i(TAG,"Network available: checking server immediately");probeServer();}});}
            @Override public void onLost(Network network){handler.post(()->{if(!isFinishing()&&!isDestroyed())requestTailscaleRecovery();});}
        };
        try{connectivityManager.registerDefaultNetworkCallback(networkCallback);}catch(Exception e){Log.w(TAG,"Network callback unavailable: "+e.getMessage());networkCallback=null;}
    }

    private void loadConfiguration(Intent intent) {
        SharedPreferences prefs=getSharedPreferences(PREFS,MODE_PRIVATE);
        siteCode=prefs.getString(KEY_SITE,BuildConfig.DEFAULT_SITE_CODE);
        deviceKey=prefs.getString(KEY_DEVICE_KEY,"");
        // Preserve the saved legacy URL for cache lookup, never use it for network I/O.
        if (deviceKey.isEmpty() && intent != null) {
            String site=intent.getStringExtra(KEY_SITE);
            String monitor=intent.getStringExtra(KEY_MONITOR);
            String key=intent.getStringExtra(KEY_DEVICE_KEY);
            if (knownSite(site) && monitor!=null
                    && monitor.matches("[a-z0-9][a-z0-9_-]{0,63}")
                    && key!=null && key.matches("[A-Za-z0-9_-]{32,128}")) {
                siteCode=site; deviceKey=key;
                prefs.edit().putString(KEY_SITE,site).putString(KEY_MONITOR,monitor)
                     .putString(KEY_DEVICE_KEY,key).apply();
            }
        }
    }

    private boolean knownSite(String site) { return "aftab".equals(site)||"setareh".equals(site); }

    private boolean validIdentity() {
        return knownSite(siteCode) && monitorId!=null
            && monitorId.matches("[a-z0-9][a-z0-9_-]{0,63}")
            && deviceKey!=null && deviceKey.matches("[A-Za-z0-9_-]{32,128}");
    }

    private String findLegacyCacheOrigin() {
        String saved = getSharedPreferences(PREFS,MODE_PRIVATE)
            .getString(KEY_URL,BuildConfig.DEFAULT_DISPLAY_URL);
        try {
            URL url=new URL(saved);
            int expected = "aftab".equals(siteCode) ? 18091 : 18092;
            if ("http".equals(url.getProtocol()) && "100.98.243.107".equals(url.getHost())
                && effectivePort(url)==expected && url.getUserInfo()==null
                && (url.getPath().isEmpty()||"/".equals(url.getPath()))
                && url.getQuery()==null && url.getRef()==null)
                return "http://100.98.243.107:"+expected;
        } catch (Exception ignored) {}
        return null;
    }

    private void showRegistrationRequired() {
        android.widget.TextView message = new android.widget.TextView(this);
        message.setText("HBDisplay — device configuration required");
        message.setGravity(android.view.Gravity.CENTER);
        message.setTextColor(0xFFFFFFFF);
        message.setBackgroundColor(0xFF000000);
        setContentView(message);
    }

    private String resolveMonitorId() {
        SharedPreferences prefs=getSharedPreferences(PREFS,MODE_PRIVATE);
        String saved=sanitizeMonitorId(prefs.getString(KEY_MONITOR,""));
        if(!saved.isEmpty()&&!"localhost".equals(saved)) return saved;
        String value="";
        try(FileInputStream in=new FileInputStream("/proc/sys/kernel/hostname")){
            value=sanitizeMonitorId(new String(readFully(in),StandardCharsets.UTF_8).trim());
        }catch(Exception e){Log.w(TAG,"Could not read device hostname: "+e.getMessage());}
        if(value.isEmpty()||"localhost".equals(value)) value=sanitizeMonitorId(android.os.Build.MODEL);
        if(value.isEmpty()) value="hbdisplay-monitor";
        prefs.edit().putString(KEY_MONITOR,value).apply();
        return value;
    }

    private String sanitizeMonitorId(String value){ if(value==null)return ""; String v=value.trim().toLowerCase(Locale.US); StringBuilder out=new StringBuilder(); for(int i=0;i<v.length()&&out.length()<80;i++){char c=v.charAt(i);if((c>='a'&&c<='z')||(c>='0'&&c<='9')||c=='-'||c=='_'||c=='.')out.append(c);} return out.toString(); }

    private void createWebView(){
        webView=new WebView(this); webView.setBackgroundColor(0xFF000000); setContentView(webView); WebSettings settings=webView.getSettings();
        settings.setJavaScriptEnabled(true); settings.setDomStorageEnabled(true); settings.setDatabaseEnabled(true); settings.setMediaPlaybackRequiresUserGesture(false); settings.setLoadsImagesAutomatically(true); settings.setUseWideViewPort(true); settings.setLoadWithOverviewMode(false); settings.setSupportZoom(false); settings.setBuiltInZoomControls(false); settings.setDisplayZoomControls(false); settings.setTextZoom(100); settings.setCacheMode(WebSettings.LOAD_NO_CACHE); settings.setAllowFileAccess(false); settings.setAllowContentAccess(false); settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        int scalePercent=getSignageScalePercent(); webView.setInitialScale(scalePercent); Log.i(TAG,"WebView initial scale="+scalePercent+"%");
        webView.setWebViewClient(new WebViewClient(){
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                if(request==null||request.getUrl()==null)return errorResponse(403,"Forbidden","text/plain");
                String url=request.getUrl().toString();
                if ("data".equals(request.getUrl().getScheme())||"blob".equals(request.getUrl().getScheme()))
                    return super.shouldInterceptRequest(view,request);
                if(!"GET".equalsIgnoreCase(request.getMethod())||!isCacheableUrl(url))
                    return errorResponse(403,"Forbidden","text/plain");
                return fetchOrReadCached(url);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request) {
                return request==null || !isCacheableUrl(request.getUrl().toString());
            }

            @Override public void onPageStarted(WebView view,String url,Bitmap favicon){super.onPageStarted(view,url,favicon);Log.d(TAG,"Loading display resource");}
            @Override public void onPageFinished(WebView view,String url){super.onPageFinished(view,url);if(url!=null&&isCacheableUrl(url)&&!transport.isRejected()){pageShown=true;applySignageViewport(view);}applyImmersiveMode();}
            @Override public void onReceivedError(WebView view,WebResourceRequest request,WebResourceError error){super.onReceivedError(view,request,error);if(request!=null&&request.isForMainFrame()){Log.w(TAG,"Main page load failed: "+error);if(!hasCachedUrl(displayUrl))showOfflinePage();scheduleRetry();}}
        });
    }

    private boolean isCacheableUrl(String value) {
        if (transport==null || !ConnectionManager.sameOrigin(transport.primary(),value)) return false;
        try {
            java.net.URI u=java.net.URI.create(value);
            String path=u.getPath();
            if (path==null || path.isEmpty()) path="/";
            if(path.contains("..") || path.contains("\\") || path.indexOf('%')>=0) return false;
            return "/".equals(path)||"/site/logo".equals(path)||"/favicon.ico".equals(path)
                ||"/api/data".equals(path)||"/api/maintenance-status".equals(path)
                ||"/api/weather".equals(path)||"/api/health".equals(path)
                ||path.startsWith("/static/")||path.startsWith("/media/");
        } catch(Exception e) { return false; }
    }
    private int effectivePort(URL url){if(url.getPort()>0)return url.getPort();return "https".equalsIgnoreCase(url.getProtocol())?443:80;}

    private HttpURLConnection authenticated(String origin,String endpoint,String method) throws Exception {
        if (!transport.isAllowedOrigin(endpoint) || !ConnectionManager.sameOrigin(origin,endpoint))
            throw new SecurityException("Untrusted device endpoint");
        HttpURLConnection c=(HttpURLConnection)new URL(endpoint).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent","HBDisplay-Player/"+BuildConfig.VERSION_NAME);
        c.setRequestProperty(DEVICE_KEY_HEADER,deviceKey);
        c.setRequestProperty(MONITOR_HEADER,monitorId);
        return c;
    }

    private WebResourceResponse errorResponse(int status,String reason,String mime) {
        return new WebResourceResponse(mime,"UTF-8",status,reason,
            java.util.Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
    }

    private void denyAccess(String origin) {
        transport.reject(origin);
        handler.post(this::showAuthorizationRequired);
    }

    private void showAuthorizationRequired() {
        if (isFinishing()||isDestroyed()||webView==null||!transport.isRejected()||authScreenShown)return;
        authScreenShown=true; offline=true; pageShown=false;
        webView.stopLoading();
        webView.loadDataWithBaseURL(null,
            "<html><body style='background:#000;color:white;text-align:center;padding-top:20vh'>HBDisplay — Authorization required</body></html>",
            "text/html","UTF-8",null);
    }

    private WebResourceResponse fetchOrReadCached(String value) {
        if(transport.isRejected())return errorResponse(403,"Forbidden",guessMime(value));
        String origin=transport.active();
        HttpURLConnection connection=null;
        if(origin!=null)try {
            connection=authenticated(origin,transport.requestUrl(value,origin),"GET");
            connection.setRequestProperty("Accept-Encoding","identity");
            int status=connection.getResponseCode();
            if(status==401||status==403){
                denyAccess(origin);
                return errorResponse(status,status==401?"Unauthorized":"Forbidden",guessMime(value));
            }
            if(status==200 && !transport.isRejected()){
                byte[] body=readFully(connection.getInputStream());
                if(transport.isRejected())return errorResponse(403,"Forbidden",guessMime(value));
                CacheMeta meta=parseContentType(connection.getContentType(),value);
                writeCache(value,body,meta.mime,meta.encoding);
                return new WebResourceResponse(meta.mime,meta.encoding,new ByteArrayInputStream(body));
            }
            if((status==404||status==410)&&!transport.isRejected()){
                deleteCache(value);
                return errorResponse(status,status==404?"Not Found":"Gone",guessMime(value));
            }
            // Never follow redirects, never cache partial content or an error response.
        }catch(Exception e){Log.d(TAG,"Content unavailable: "+e.getClass().getSimpleName());}
        finally{if(connection!=null)connection.disconnect();}
        if(transport.isRejected())return errorResponse(403,"Forbidden",guessMime(value));
        WebResourceResponse cached=readCache(value);
        return cached!=null?cached:errorResponse(503,"Unavailable",guessMime(value));
    }

    private byte[] readFully(InputStream input)throws Exception{try(BufferedInputStream in=new BufferedInputStream(input);ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] buffer=new byte[16*1024];int n;while((n=in.read(buffer))>=0)out.write(buffer,0,n);return out.toByteArray();}}
    private CacheMeta parseContentType(String contentType,String value){String mime=null;String encoding="UTF-8";if(contentType!=null){String[] parts=contentType.split(";");if(parts.length>0)mime=parts[0].trim();for(String part:parts){String p=part.trim().toLowerCase(Locale.US);if(p.startsWith("charset="))encoding=part.substring(part.indexOf('=')+1).trim();}}if(mime==null||mime.isEmpty())mime=guessMime(value);return new CacheMeta(mime,encoding);}
    private String guessMime(String value){String u=value.toLowerCase(Locale.US);if(u.contains("/api/")||u.endsWith(".json"))return "application/json";if(u.endsWith(".css"))return "text/css";if(u.endsWith(".js"))return "application/javascript";if(u.endsWith(".png"))return "image/png";if(u.endsWith(".jpg")||u.endsWith(".jpeg"))return "image/jpeg";if(u.endsWith(".webp"))return "image/webp";if(u.endsWith(".svg"))return "image/svg+xml";if(u.endsWith(".mp4"))return "video/mp4";if(u.endsWith(".woff2"))return "font/woff2";if(u.endsWith(".woff"))return "font/woff";if(u.endsWith(".ttf"))return "font/ttf";return "text/html";}

    private synchronized void writeCache(String value,byte[] body,String mime,String encoding){try{String canonical=canonicalCacheUrl(value);String key=sha256(canonical);File bodyTmp=new File(offlineCacheDir,key+".body.tmp");File metaTmp=new File(offlineCacheDir,key+".meta.tmp");File bodyFile=new File(offlineCacheDir,key+".body");File metaFile=new File(offlineCacheDir,key+".meta");try(FileOutputStream out=new FileOutputStream(bodyTmp)){out.write(body);out.getFD().sync();}Properties props=new Properties();props.setProperty("url",value);props.setProperty("canonical_url",canonical);props.setProperty("mime",mime==null?"application/octet-stream":mime);props.setProperty("encoding",encoding==null?"UTF-8":encoding);props.setProperty("saved_at",Long.toString(System.currentTimeMillis()));try(FileOutputStream out=new FileOutputStream(metaTmp)){props.store(out,"HBDisplay persistent offline cache");out.getFD().sync();}if(bodyFile.exists()&&!bodyFile.delete())Log.w(TAG,"Could not replace cached body");if(metaFile.exists()&&!metaFile.delete())Log.w(TAG,"Could not replace cached metadata");if(!bodyTmp.renameTo(bodyFile))throw new Exception("body rename failed");if(!metaTmp.renameTo(metaFile))throw new Exception("meta rename failed");Log.d(TAG,"Cached "+value+" as "+canonical+" bytes="+body.length);}catch(Exception e){Log.w(TAG,"Cache write failed for "+value+": "+e.getMessage());}}
    private synchronized void deleteCache(String value){try{String key=sha256(canonicalCacheUrl(value));File bodyFile=new File(offlineCacheDir,key+".body");File metaFile=new File(offlineCacheDir,key+".meta");if(bodyFile.exists()&&!bodyFile.delete())Log.w(TAG,"Could not delete stale cached body for "+value);if(metaFile.exists()&&!metaFile.delete())Log.w(TAG,"Could not delete stale cached metadata for "+value);}catch(Exception e){Log.w(TAG,"Cache invalidation failed for "+value+": "+e.getMessage());}}
    private WebResourceResponse emptyResponse(String value){CacheMeta meta=parseContentType(null,value);return new WebResourceResponse(meta.mime,meta.encoding,new ByteArrayInputStream(new byte[0]));}
    private synchronized WebResourceResponse readCache(String value){try{String canonical=canonicalCacheUrl(value);String key=sha256(canonical);File bodyFile=new File(offlineCacheDir,key+".body");File metaFile=new File(offlineCacheDir,key+".meta");if(!bodyFile.isFile()||!metaFile.isFile())return null;Properties props=new Properties();try(FileInputStream in=new FileInputStream(metaFile)){props.load(in);}String mime=props.getProperty("mime",guessMime(value));String encoding=props.getProperty("encoding","UTF-8");Log.i(TAG,"OFFLINE CACHE HIT: "+value+" via "+canonical);return new WebResourceResponse(mime,encoding,new FileInputStream(bodyFile));}catch(Exception e){Log.w(TAG,"Cache read failed for "+value+": "+e.getMessage());return null;}}
    private synchronized boolean hasCachedUrl(String value){try{String key=sha256(canonicalCacheUrl(value));return new File(offlineCacheDir,key+".body").isFile()&&new File(offlineCacheDir,key+".meta").isFile();}catch(Exception e){return false;}}
    private String canonicalCacheUrl(String value){
        if(value==null)return "";
        if(legacyCacheOrigin!=null&&transport!=null&&ConnectionManager.sameOrigin(transport.primary(),value))
            value=transport.requestUrl(value,transport.primary()).replaceFirst(
                java.util.regex.Pattern.quote(transport.primary()),java.util.regex.Matcher.quoteReplacement(legacyCacheOrigin));
        try{URL url=new URL(value);String query=url.getQuery();if(query==null||query.isEmpty())return value;StringBuilder kept=new StringBuilder();for(String part:query.split("&")){if(part==null||part.isEmpty())continue;int eq=part.indexOf('=');String name=eq>=0?part.substring(0,eq):part;if("_".equals(name))continue;if(kept.length()>0)kept.append('&');kept.append(part);}StringBuilder out=new StringBuilder();out.append(url.getProtocol()).append("://").append(url.getAuthority());String path=url.getPath();if(path!=null&&!path.isEmpty())out.append(path);else out.append('/');if(kept.length()>0)out.append('?').append(kept);return out.toString();}catch(Exception e){return value;}}
    private String sha256(String value)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");byte[] hash=digest.digest(value.getBytes(StandardCharsets.UTF_8));StringBuilder sb=new StringBuilder(hash.length*2);for(byte b:hash)sb.append(String.format(Locale.US,"%02x",b&0xff));return sb.toString();}
    private int getSignageScalePercent(){DisplayMetrics dm=getResources().getDisplayMetrics();int densityDpi=dm.densityDpi>0?dm.densityDpi:SIGNAGE_BASE_DPI;int percent=Math.round((SIGNAGE_BASE_DPI*100f)/densityDpi);return Math.max(50,Math.min(100,percent));}

    private void applySignageViewport(WebView view){DisplayMetrics dm=getResources().getDisplayMetrics();int densityDpi=dm.densityDpi>0?dm.densityDpi:SIGNAGE_BASE_DPI;float scale=Math.min(1f,(float)SIGNAGE_BASE_DPI/(float)densityDpi);int physicalWidth=dm.widthPixels>0?dm.widthPixels:1280;String js=String.format(Locale.US,"(function(){var m=document.querySelector('meta[name=viewport]');if(!m){m=document.createElement('meta');m.name='viewport';document.head.appendChild(m);}m.setAttribute('content','width=%d, initial-scale=%.4f, minimum-scale=%.4f, maximum-scale=%.4f, user-scalable=no');document.documentElement.style.overflowX='hidden';document.body.style.margin='0';return {innerWidth:window.innerWidth,scrollWidth:document.documentElement.scrollWidth,scale:%.4f};})()",physicalWidth,scale,scale,scale,scale);view.evaluateJavascript(js,result->Log.i(TAG,"Viewport="+result));}
    private void showOfflinePage(){if(offline||webView==null||pageShown||hasCachedUrl(displayUrl))return;offline=true;String html="<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body{margin:0;width:100%;height:100%;background:#000;color:#fff;font-family:sans-serif;}.c{height:100%;display:flex;align-items:center;justify-content:center;flex-direction:column;}h1{font-size:38px;margin:0 0 12px}p{font-size:20px;opacity:.7}</style></head><body><div class='c'><h1>HBDisplay</h1><p>Connecting to server...</p></div></body></html>";webView.loadDataWithBaseURL(null,html,"text/html","UTF-8",null);}
    private void scheduleRetry(){handler.postDelayed(()->{requestTailscaleRecovery();probeServer();},RETRY_DELAY_MS);}

    private ConnectionManager.Result probeRoute(String origin) {
        HttpURLConnection c=null;
        try {
            c=authenticated(origin,origin+"/api/player/connection-check","GET");
            c.setReadTimeout(5000);
            int status=c.getResponseCode();
            if(status==204)return ConnectionManager.Result.OK;
            if(status==401||status==403)return ConnectionManager.Result.REJECTED;
            return ConnectionManager.Result.UNAVAILABLE;
        } catch(Exception e) { return ConnectionManager.Result.UNAVAILABLE; }
        finally { if(c!=null)c.disconnect(); }
    }

    private void probeServer(){
        if(transport==null||!probeRunning.compareAndSet(false,true))return;
        executor.execute(()->{
            try {
                transport.tick(this::probeRoute,android.os.SystemClock.elapsedRealtime());
                String origin=transport.active();
                String route=transport.isRejected()?"REJECTED":origin==null?"OFFLINE":
                    origin.equals(transport.primary())?"INTERNET":"TAILSCALE";
                if(!route.equals(previousRoute)){
                    Log.i(TAG,"CONNECTION_ROUTE="+route);
                    previousRoute=route;
                }
                if(origin!=null&&!transport.isRejected()){
                    uploadHeartbeat();
                    if(transport.primary().equals(transport.active()))checkApprovedUpdateReadOnly();
                }
            }finally{
                probeRunning.set(false);
                handler.post(()->{
                    if(isFinishing()||isDestroyed()||webView==null)return;
                    if(transport.isRejected()){showAuthorizationRequired();return;}
                    if(transport.active()!=null){
                        boolean reload=offline||authScreenShown||!pageShown;
                        offline=false; authScreenShown=false;
                        if(reload){pageShown=false; webView.loadUrl(displayUrl);}
                        maybeCaptureAndUploadScreenshot();
                    }else{
                        requestTailscaleRecovery();
                        if(!pageShown&&!hasCachedUrl(displayUrl))showOfflinePage();
                        offline=true;
                    }
                });
            }
        });
    }

    // Read-only OTA discovery. No download or installation is permitted in this stage.
    // The server must authenticate the device and return only approved releases.
    private void checkApprovedUpdateReadOnly(){
        if(deviceKey==null||deviceKey.isEmpty())return;
        long now=android.os.SystemClock.elapsedRealtime();
        if(lastUpdateCheckAttemptMs!=0L&&now-lastUpdateCheckAttemptMs<UPDATE_CHECK_INTERVAL_MS)return;
        lastUpdateCheckAttemptMs=now;
        HttpURLConnection connection=null;
        try{
            if(!transport.primary().equals(transport.active())||transport.isRejected())return;
            URL base=new URL(transport.primary());
            // OTA metadata and APKs must use HTTPS, even if the legacy display uses HTTP.
            if(!"https".equalsIgnoreCase(base.getProtocol()))return;
            String query="site_code="+URLEncoder.encode(siteCode,"UTF-8")
                +"&monitor_id="+URLEncoder.encode(monitorId,"UTF-8")
                +"&version_code="+BuildConfig.VERSION_CODE;
            URL endpoint=new URL(base.getProtocol()+"://"+base.getAuthority()+"/api/player-updates/check?"+query);
            connection=authenticated(transport.primary(),endpoint.toString(),"GET");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty(DEVICE_KEY_HEADER,deviceKey);
            int status=connection.getResponseCode();
            if(status==200){
                try(InputStream in=connection.getInputStream()){
                    ByteArrayOutputStream limited = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int count;
                    while ((count = in.read(chunk)) != -1) {
                        if (limited.size() + count > 16384)
                            throw new IllegalStateException("OTA response too large");
                        limited.write(chunk, 0, count);
                    }
                    byte[] bytes = limited.toByteArray();
                    org.json.JSONObject response=new org.json.JSONObject(new String(bytes,StandardCharsets.UTF_8));
                    String state=response.optString("status","");
                    if("up_to_date".equals(state)){
                        Log.d(TAG,"OTA check: up to date");
                    }else if("update_available".equals(state)){
                        try {
                            OtaReleaseContract.Approved approved = OtaReleaseContract.validate(
                                state, response.optString("rollout",""),
                                BuildConfig.VERSION_CODE, response.optInt("version_code",-1),
                                response.optString("release_id",""),
                                response.optString("apk_url",""),
                                response.optString("sha256",""),
                                response.optLong("size_bytes",-1L));
                            Log.i(TAG,"OTA metadata validated (check-only); target code="+approved.versionCode);
                            // Deliberately do NOT schedule staging or installation here.
                        } catch (IllegalArgumentException invalid) {
                            Log.w(TAG,"OTA metadata rejected: "+invalid.getMessage());
                        }
                    }else Log.w(TAG,"OTA check: unknown response state");
                }
            }else if(status==404||status==501){
                Log.d(TAG,"OTA endpoint not available yet; existing playback unchanged");
            }else Log.w(TAG,"OTA check HTTP "+status);
        }catch(Exception e){Log.d(TAG,"OTA check unavailable: "+e.getClass().getSimpleName());}
        finally{if(connection!=null)connection.disconnect();}
    }

    private void uploadHeartbeat(){HttpURLConnection connection=null;try{String origin=transport.active();if(origin==null||transport.isRejected())return;URL base=new URL(origin);URL endpoint=new URL(base.getProtocol()+"://"+base.getAuthority()+"/api/live/heartbeat");String body="site_code="+URLEncoder.encode(siteCode,"UTF-8")+"&monitor_id="+URLEncoder.encode(monitorId,"UTF-8")+"&player_version="+URLEncoder.encode(BuildConfig.VERSION_NAME,"UTF-8");byte[] payload=body.getBytes(StandardCharsets.UTF_8);connection=authenticated(origin,endpoint.toString(),"POST");connection.setConnectTimeout(CONNECT_TIMEOUT_MS);connection.setReadTimeout(READ_TIMEOUT_MS);connection.setDoOutput(true);connection.setUseCaches(false);connection.setRequestProperty("User-Agent","HBDisplay-Player/0.5 site/"+siteCode+" monitor/"+monitorId);connection.setRequestProperty("Content-Type","application/x-www-form-urlencoded; charset=UTF-8");if(deviceKey!=null&&!deviceKey.isEmpty())connection.setRequestProperty(DEVICE_KEY_HEADER,deviceKey);connection.setFixedLengthStreamingMode(payload.length);try(OutputStream out=connection.getOutputStream()){out.write(payload);out.flush();}int status=connection.getResponseCode();if(status==401||status==403)denyAccess(origin);if(status>=200&&status<300)Log.d(TAG,"Monitor heartbeat uploaded status="+status+" monitor="+monitorId);else Log.d(TAG,"Monitor heartbeat endpoint HTTP "+status+" monitor="+monitorId);}catch(Exception e){Log.d(TAG,"Monitor heartbeat upload failed: "+e.getMessage());}finally{if(connection!=null)connection.disconnect();}}

    private void maybeCaptureAndUploadScreenshot(){if(webView==null||!pageShown||offline||screenshotRunning.get())return;long now=System.currentTimeMillis();if(now-lastScreenshotAttemptMs<SCREENSHOT_INTERVAL_MS)return;lastScreenshotAttemptMs=now;if(!screenshotRunning.compareAndSet(false,true))return;webView.post(()->{try{if(isFinishing()||isDestroyed()||webView==null||offline||!pageShown){screenshotRunning.set(false);return;}int width=webView.getWidth();int height=webView.getHeight();if(width<=0||height<=0){Log.w(TAG,"Live screenshot skipped: WebView size="+width+"x"+height);screenshotRunning.set(false);return;}Bitmap bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(bitmap);webView.draw(canvas);ByteArrayOutputStream jpeg=new ByteArrayOutputStream();boolean compressed=bitmap.compress(Bitmap.CompressFormat.JPEG,SCREENSHOT_JPEG_QUALITY,jpeg);bitmap.recycle();if(!compressed){Log.w(TAG,"Live screenshot JPEG compression failed");screenshotRunning.set(false);return;}byte[] payload=jpeg.toByteArray();executor.execute(()->uploadLiveScreenshot(payload));}catch(Exception e){screenshotRunning.set(false);Log.w(TAG,"Live screenshot capture failed: "+e.getMessage());}});}

    private void uploadLiveScreenshot(byte[] jpeg){HttpURLConnection connection=null;try{String origin=transport.active();if(origin==null||transport.isRejected())return;URL base=new URL(origin);URL endpoint=new URL(base.getProtocol()+"://"+base.getAuthority()+"/api/live/screenshot");String boundary="----HBDisplay"+System.currentTimeMillis();String head="--"+boundary+"\r\n"+"Content-Disposition: form-data; name=\"site_code\"\r\n\r\n"+siteCode+"\r\n"+"--"+boundary+"\r\n"+"Content-Disposition: form-data; name=\"monitor_id\"\r\n\r\n"+monitorId+"\r\n"+"--"+boundary+"\r\n"+"Content-Disposition: form-data; name=\"file\"; filename=\""+monitorId+"-live.jpg\"\r\n"+"Content-Type: image/jpeg\r\n\r\n";String tail="\r\n--"+boundary+"--\r\n";byte[] headBytes=head.getBytes(StandardCharsets.UTF_8);byte[] tailBytes=tail.getBytes(StandardCharsets.UTF_8);connection=authenticated(origin,endpoint.toString(),"POST");connection.setConnectTimeout(CONNECT_TIMEOUT_MS);connection.setReadTimeout(READ_TIMEOUT_MS);connection.setDoOutput(true);connection.setUseCaches(false);connection.setRequestProperty("User-Agent","HBDisplay-Player/0.5 site/"+siteCode+" monitor/"+monitorId);connection.setRequestProperty("Content-Type","multipart/form-data; boundary="+boundary);if(deviceKey!=null&&!deviceKey.isEmpty())connection.setRequestProperty(DEVICE_KEY_HEADER,deviceKey);connection.setFixedLengthStreamingMode(headBytes.length+jpeg.length+tailBytes.length);try(OutputStream out=connection.getOutputStream()){out.write(headBytes);out.write(jpeg);out.write(tailBytes);out.flush();}int status=connection.getResponseCode();if(status==401||status==403)denyAccess(origin);if(status>=200&&status<300)Log.i(TAG,"Live screenshot uploaded status="+status+" monitor="+monitorId+" bytes="+jpeg.length);else Log.w(TAG,"Live screenshot upload HTTP "+status+" monitor="+monitorId);}catch(Exception e){Log.w(TAG,"Live screenshot upload failed: "+e.getMessage());}finally{if(connection!=null)connection.disconnect();screenshotRunning.set(false);}}

    private void applyImmersiveMode(){getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_STABLE);}
    private static class CacheMeta{final String mime;final String encoding;CacheMeta(String mime,String encoding){this.mime=mime;this.encoding=encoding;}}
}
