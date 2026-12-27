package com.vodbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

public class MainActivity extends Activity {

    private static final String NODE_URL = "http://127.0.0.1:3000/";
    private static final String UPDATE_JSON_URL = "https://ttdy.github.io/update-tap.json";
    // 按顺序尝试；某个地址返回的是纯采集源配置（没有 splash）时继续尝试下一个。
    private static final String[] SPLASH_CONFIG_URLS = new String[]{
            "https://ttys.pvf.cc/abc.json",
            "https://ttdy.github.io/abc.json",
            "https://tvgg.de5.net/abc.json"
    };
    private static final String SPLASH_PREFS = "VODBOX_SPLASH_PREFS";
    private static final String SPLASH_CACHE_FILE = "splash_cache.img";
    private static final String SPLASH_TEMP_FILE = "splash_cache.tmp";
    private static final long SPLASH_DURATION_MS = 3000L;
    private static final int MAX_SPLASH_CONFIG_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SPLASH_IMAGE_BYTES = 32 * 1024 * 1024;

    static {
        System.loadLibrary("native-lib");
        System.loadLibrary("node");
    }

    public static boolean _startedNodeAlready = false;

    private WebView webView;
    private FrameLayout loadingView;
    private ImageView splashView;
    private boolean splashActive = false;
    private boolean webReady = false;
    private int loadRetry = 0;
    private static boolean clearedProSession = false;
    // 页面内全屏状态（由网页通过 JS 桥控制），用于返回键退出全屏
    private boolean jsFullscreen = false;
    private AudioManager audioManager = null;
    // 视频播放时保持屏幕常亮
    private boolean videoPlaying = false;
    private static final String SCREEN_KEEP_JS =
            "(function(){if(window.__vbScreenKeep)return;window.__vbScreenKeep=true;" +
            "function k(on){try{window.VodBoxScreen.setKeep(on)}catch(e){}}" +
            "document.addEventListener('play',function(e){if(e.target&&e.target.tagName==='VIDEO')k(true)},true);" +
            "document.addEventListener('playing',function(e){if(e.target&&e.target.tagName==='VIDEO')k(true)},true);" +
            "document.addEventListener('pause',function(e){if(e.target&&e.target.tagName==='VIDEO')k(false)},true);" +
            "document.addEventListener('ended',function(e){if(e.target&&e.target.tagName==='VIDEO')k(false)},true);" +
            "document.addEventListener('emptied',function(e){if(e.target&&e.target.tagName==='VIDEO')k(false)},true);" +
            "})();";

    // 更新检测相关
    private static final String UPDATE_FILE_AUTHORITY = "com.vodbox.app.tap.updatefile";

    public native Integer startNodeWithArguments(String[] arguments);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final FrameLayout root = new FrameLayout(this);

        webView = new WebView(this);
        loadingView = new FrameLayout(this);
        loadingView.setBackgroundColor(Color.WHITE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = android.view.Gravity.CENTER;
        ProgressBar pb = new ProgressBar(this);
        TextView tv = new TextView(this);
        tv.setText("正在启动服务…");
        tv.setTextColor(Color.GRAY);
        tv.setPadding(0, 24, 0, 0);
        box.addView(pb);
        box.addView(tv);
        loadingView.addView(box, lp);

        root.addView(loadingView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        splashView = new ImageView(this);
        splashView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        splashView.setBackgroundColor(Color.BLACK);
        splashView.setVisibility(View.GONE);
        root.addView(splashView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        webView.setVisibility(android.view.View.VISIBLE);

        SharedPreferences splashPrefs = getSharedPreferences(SPLASH_PREFS, Context.MODE_PRIVATE);
        boolean splashEnabled = splashPrefs.getBoolean("enabled", true);
        if (splashEnabled) {
            loadSplashBitmap();
            splashActive = true;
            splashView.setVisibility(View.VISIBLE);
            root.postDelayed(new Runnable() {
                @Override
                public void run() {
                    hideSplash();
                }
            }, SPLASH_DURATION_MS);
        }
        refreshSplashConfig();

        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setUseWideViewPort(true);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        webView.addJavascriptInterface(new ScreenKeepBridge(), "VodBoxScreen");
        webView.addJavascriptInterface(new FullscreenBridge(), "VodBoxFullscreen");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) retryLoadHome();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                view.evaluateJavascript(SCREEN_KEEP_JS, null);
                // 每次进程冷启动只清一次：清除已保存的高级模式密码标记，
                // 使"每次打开 App 后进入高级模式(/aaa)都需重新输入密码"
                if (!clearedProSession) {
                    clearedProSession = true;
                    if (url != null && url.startsWith(NODE_URL)) {
                        view.evaluateJavascript(
                            "try{localStorage.removeItem('vb_pro_ok');localStorage.removeItem('vb_pro_pwd')}catch(e){}",
                            null);
                    }
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request.getUrl().toString();
                if (u.startsWith(NODE_URL)) {
                    return false;
                }
                try {
                    android.content.Intent i = new android.content.Intent(
                            android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u));
                    startActivity(i);
                } catch (Exception ignored) {}
                return true;
            }
        });

        // HTML5 视频全屏：统一重定向到网页的“页面内全屏”。
        // 原生全屏在小尺寸/竖屏视频上会立刻触发 onHideCustomView（表现为闪一下），
        // 因此这里直接取消原生全屏，交给网页用全屏 CSS 接管，手势也才能生效。
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                callback.onCustomViewHidden();
                webView.evaluateJavascript("(window.__vbToggleFs?window.__vbToggleFs():0)", null);
            }
        });

        if (!_startedNodeAlready) {
            _startedNodeAlready = true;
            startNodeThread();
        }
        waitForServerThenLoad();
        checkForUpdates();
    }

    // ==================== 视频播放屏幕常亮 ====================

    private class ScreenKeepBridge {
        @JavascriptInterface
        public void setKeep(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    videoPlaying = on;
                    applyKeepScreenOn(on);
                }
            });
        }
    }

    private void applyKeepScreenOn(boolean on) {
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // ==================== 页面内全屏 & 亮度/音量桥接 ====================

    private class FullscreenBridge {
        /** landscape: 1 横屏, 0 竖屏, -1 未知（保持当前方向） */
        @JavascriptInterface
        public void enter(final double landscape) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    jsFullscreen = true;
                    if (landscape == 1) {
                        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                    } else if (landscape == 0) {
                        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
                    }
                    applyImmersive(true);
                }
            });
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    jsFullscreen = false;
                    applyImmersive(false);
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                    getWindow().setAttributes(lp);
                }
            });
        }

        @JavascriptInterface
        public double getBrightness() {
            float b = getWindow().getAttributes().screenBrightness;
            if (b >= 0) return b;
            try {
                int v = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
                return v / 255.0;
            } catch (Exception e) {
                return 0.5;
            }
        }

        @JavascriptInterface
        public void setBrightness(final double v) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = (float) Math.max(0.01, Math.min(1.0, v));
                    getWindow().setAttributes(lp);
                }
            });
        }

        @JavascriptInterface
        public int getVolume() {
            if (audioManager == null) return 50;
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            return max > 0 ? Math.round(cur * 100f / max) : 0;
        }

        @JavascriptInterface
        public void setVolume(final double percent) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (audioManager == null) return;
                    int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int v = Math.round((float) Math.max(0, Math.min(100, percent)) * max / 100f);
                    try {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
                    } catch (Exception ignored) {}
                }
            });
        }
    }

    private void applyImmersive(boolean on) {
        View decor = getWindow().getDecorView();
        if (on) {
            if (Build.VERSION.SDK_INT >= 30) {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                decor.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
        } else {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
                getWindow().setDecorFitsSystemWindows(true);
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
        }
    }

    // ==================== 启动检查更新 ====================

    private void checkForUpdates() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String json;
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(UPDATE_JSON_URL).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    int code = c.getResponseCode();
                    if (code != 200) { c.disconnect(); return; }
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) bo.write(buf, 0, n);
                    in.close();
                    c.disconnect();
                    json = bo.toString("UTF-8");
                } catch (Exception e) {
                    return;
                }
                try {
                    JSONObject o = new JSONObject(json);
                    final int remoteVersion = o.optInt("versionCode", 0);
                    int localVersion = getAppVersionCode();
                    if (remoteVersion <= localVersion) return;
                    final String apkUrl = pickApkUrl(o);
                    if (apkUrl.isEmpty()) return;
                    final String note = o.optString("note", "发现新版本，是否立即更新？");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("发现新版本 v" + o.optString("versionName", String.valueOf(remoteVersion)))
                                    .setMessage(note)
                                    .setPositiveButton("立即更新", (dialog, which) -> downloadAndInstall(apkUrl))
                                    .setNegativeButton("暂不更新", null)
                                    .show();
                        }
                    });
                } catch (Exception ignored) {}
            }
        }).start();
    }

    private int getAppVersionCode() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) return (int) pi.getLongVersionCode();
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private String pickApkUrl(JSONObject o) {
        String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a";
        String apkUrl = o.optString("apk", "");
        if (abi.contains("arm64")) {
            String v = o.optString("apkArm64", "");
            if (!v.isEmpty()) apkUrl = v;
        } else if (abi.contains("armeabi")) {
            String v = o.optString("apkArm", "");
            if (!v.isEmpty()) apkUrl = v;
        }
        return apkUrl;
    }

    private void downloadAndInstall(final String url) {
        final ProgressDialog pd = new ProgressDialog(this);
        pd.setMessage("正在下载更新包…");
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100);
        pd.setProgress(0);
        pd.setCancelable(false);
        pd.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                File target = null;
                String err = null;
                try {
                    String dlUrl = url;
                    File dir = getExternalFilesDir("update");
                    if (dir == null) dir = getFilesDir();
                    if (!dir.exists()) dir.mkdirs();
                    target = new File(dir, "vodbox-update.apk");
                    HttpURLConnection c = (HttpURLConnection) new URL(dlUrl).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(30000);
                    c.setInstanceFollowRedirects(true);
                    int code = c.getResponseCode();
                    if (code != 200) {
                        err = "下载失败（HTTP " + code + "）";
                    } else {
                        final int total = c.getContentLength();
                        if (total > 0) {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    pd.setMax(total);
                                }
                            });
                        } else {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    pd.setIndeterminate(true);
                                }
                            });
                        }
                        InputStream in = c.getInputStream();
                        OutputStream out = new FileOutputStream(target);
                        byte[] buf = new byte[8192];
                        int n;
                        long done = 0;
                        long lastTick = 0;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            done += n;
                            if (total > 0) {
                                long now = System.currentTimeMillis();
                                if (now - lastTick >= 200) {
                                    lastTick = now;
                                    final int prog = (int) Math.min(done, total);
                                    final int pct = (int) (done * 100 / total);
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            pd.setProgress(prog);
                                            pd.setMessage("正在下载更新包… " + pct + "%");
                                        }
                                    });
                                }
                            }
                        }
                        in.close();
                        out.close();
                        if (total > 0 && done < total) err = "下载不完整，请重试";
                    }
                    c.disconnect();
                } catch (Exception e) {
                    err = "下载失败：" + e.getMessage();
                }
                final File apk = target;
                final String e2 = err;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        pd.dismiss();
                        if (e2 != null) {
                            Toast.makeText(MainActivity.this, e2, Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (apk != null && apk.exists()) {
                            installApk(apk);
                        }
                    }
                });
            }
        }).start();
    }

    private void installApk(File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this)
                    .setTitle("需要安装权限")
                    .setMessage("为保证更新可正常安装，请在系统设置中允许本应用安装未知来源应用。")
                    .setPositiveButton("去设置", (dialog, which) -> {
                        try {
                            Intent it = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(it);
                        } catch (Exception ignored) {}
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        try {
            Uri uri = Uri.parse("content://" + UPDATE_FILE_AUTHORITY + "/" + Uri.encode(apk.getName()));
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(it);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开安装器", Toast.LENGTH_LONG).show();
        }
    }

    private void startNodeThread() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String nodeDir = getApplicationContext().getFilesDir().getAbsolutePath()
                        + "/nodejs-project";
                if (wasAPKUpdated()) {
                    File nodeDirReference = new File(nodeDir);
                    if (nodeDirReference.exists()) {
                        deleteFolderRecursively(nodeDirReference);
                    }
                    copyAssetFolder(getApplicationContext().getAssets(), "nodejs-project", nodeDir);
                    saveLastUpdateTime();
                }
                startNodeWithArguments(new String[]{"node", nodeDir + "/server.js"});
            }
        }).start();
    }

    private void waitForServerThenLoad() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 只等端口监听，最多 180 秒；避免远程配置拉取慢时被误判成启动失败
                int tries = 0;
                while (!isServerUp() && tries < 600) {
                    try { Thread.sleep(300); } catch (InterruptedException e) { break; }
                    tries++;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        webReady = true;
                        loadingView.setVisibility(View.GONE);
                        webView.setVisibility(View.VISIBLE);
                        webView.loadUrl(NODE_URL);
                    }
                });
            }
        }).start();
    }

    // 只探测 127.0.0.1:3000 端口是否已监听，不依赖 /api 接口
    // （/api 首次会等待远程配置拉取，用它判断会把启动误判为失败）
    private boolean isServerUp() {
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 3000), 400);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    // ==================== 启动图（3 秒，后台并行拉取远程配置与图片） ====================

    private void loadSplashBitmap() {
        Bitmap bmp = loadCachedSplashBitmap();
        if (bmp == null) {
            InputStream in = null;
            try {
                in = getAssets().open("splash_builtin.png");
                bmp = BitmapFactory.decodeStream(in);
            } catch (Exception ignored) {
            } finally {
                if (in != null) { try { in.close(); } catch (IOException ignored) {} }
            }
        }
        if (bmp != null && splashView != null) splashView.setImageBitmap(bmp);
    }

    private Bitmap loadCachedSplashBitmap() {
        try {
            File cache = new File(getFilesDir(), SPLASH_CACHE_FILE);
            if (cache.isFile() && cache.length() > 0) {
                return BitmapFactory.decodeFile(cache.getAbsolutePath());
            }
        } catch (Exception ignored) {}
        catch (OutOfMemoryError ignored) {
            // 远程图片异常大时不能拖垮启动流程，回退到 APK 内置图。
        }
        return null;
    }

    // 完整解码一次再立即回收，确认图片没有截断或损坏；校验不通过不能覆盖旧缓存。
    private boolean isDecodableSplashFile(File file) {
        if (file == null || !file.isFile() || file.length() == 0) return false;
        Bitmap probe = null;
        try {
            probe = BitmapFactory.decodeFile(file.getAbsolutePath());
            return probe != null && probe.getWidth() > 0 && probe.getHeight() > 0;
        } catch (Exception ignored) {
            return false;
        } catch (OutOfMemoryError ignored) {
            return false;
        } finally {
            if (probe != null) probe.recycle();
        }
    }

    private void showCachedSplash() {
        final Bitmap bmp = loadCachedSplashBitmap();
        if (bmp == null) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (splashActive && splashView != null) splashView.setImageBitmap(bmp);
            }
        });
    }

    private void hideSplash() {
        if (!splashActive) return;
        splashActive = false;
        if (splashView != null) splashView.setVisibility(View.GONE);
        if (webReady) {
            loadingView.setVisibility(View.GONE);
            webView.setVisibility(View.VISIBLE);
        } else {
            webView.setVisibility(View.GONE);
            loadingView.setVisibility(View.VISIBLE);
        }
    }

    private void refreshSplashConfig() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (String configUrl : SPLASH_CONFIG_URLS) {
                    JSONObject cfg = fetchJson(configUrl);
                    JSONObject sp = cfg == null ? null : cfg.optJSONObject("splash");
                    // 远程 abc.json 同时也是采集源配置，部分节点没有启动图字段，
                    // 不能因为第一个地址解析成功就停止，否则永远不会尝试备用地址。
                    if (sp == null) continue;
                    applySplashConfig(sp);
                    return;
                }
            }
        }).start();
    }

    private void applySplashConfig(JSONObject sp) {
        final boolean enabled = sp.optBoolean("enabled", true);
        String url = sp.optString("url", "").trim();
        SharedPreferences prefs = getSharedPreferences(SPLASH_PREFS, Context.MODE_PRIVATE);
        prefs.edit().putBoolean("enabled", enabled).apply();
        if (!enabled) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    hideSplash();
                }
            });
            return;
        }
        if (url.isEmpty()) return;
        File cache = new File(getFilesDir(), SPLASH_CACHE_FILE);
        String oldUrl = prefs.getString("img_url", "");
        // 缓存文件存在不代表可用：空文件、截断或损坏时必须重新下载。
        if (url.equals(oldUrl) && isDecodableSplashFile(cache)) return;
        if (downloadSplashImage(url, cache)) {
            prefs.edit().putString("img_url", url).apply();
            showCachedSplash();
        }
    }

    private JSONObject fetchJson(String urlStr) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setInstanceFollowRedirects(true);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json,text/plain,*/*");
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                bo.write(buf, 0, n);
                if (bo.size() > MAX_SPLASH_CONFIG_BYTES) return null;
            }
            // 兼容 UTF-8 BOM 与对象/数组末尾多余逗号（远程 JSON 实际出现过）。
            return SplashConfigParser.parseObject(bo.toString("UTF-8"));
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) { try { in.close(); } catch (IOException ignored) {} }
            if (c != null) c.disconnect();
        }
    }

    private boolean downloadSplashImage(String urlStr, File dest) {
        File tmp = new File(dest.getParentFile(), SPLASH_TEMP_FILE);
        HttpURLConnection c = null;
        InputStream in = null;
        OutputStream out = null;
        boolean installed = false;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "image/*,*/*;q=0.8");
            c.setRequestProperty("Accept-Encoding", "identity");
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) return false;
            long expectedLength = c.getContentLengthLong();
            if (expectedLength > MAX_SPLASH_IMAGE_BYTES) return false;
            in = c.getInputStream();
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_SPLASH_IMAGE_BYTES) return false;
                out.write(buf, 0, n);
            }
            // 服务器声明了长度时再核对一次，连接中途断开导致的截断文件直接作废。
            if (expectedLength > 0 && total != expectedLength) return false;
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;
            // 必须先确认下载完整且能被系统解码，再原子替换旧缓存；
            // 下载失败/截断时保留上一张可用图片，而不是删除 dest。
            if (!isDecodableSplashFile(tmp)) return false;
            try {
                Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            installed = true;
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (out != null) { try { out.close(); } catch (IOException ignored) {} }
            if (in != null) { try { in.close(); } catch (IOException ignored) {} }
            if (c != null) c.disconnect();
            if (!installed && tmp.exists()) tmp.delete();
        }
    }

    // 首页加载失败（服务偶发未就绪）时自动重试，避免停在错误页要手动重开
    private void retryLoadHome() {
        if (loadRetry >= 15) return;
        loadRetry++;
        if (webView != null) {
            webView.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (webView != null) webView.loadUrl(NODE_URL);
                }
            }, 1000);
        }
    }

    @Override
    public void onBackPressed() {
        // 页面内全屏时，返回键先退出全屏
        if (jsFullscreen && webView != null) {
            webView.evaluateJavascript("(window.__vbExitFs?window.__vbExitFs():0)", null);
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    private boolean wasAPKUpdated() {
        SharedPreferences prefs = getApplicationContext().getSharedPreferences("NODEJS_MOBILE_PREFS", Context.MODE_PRIVATE);
        long previousLastUpdateTime = prefs.getLong("NODEJS_MOBILE_APK_LastUpdateTime", 0);
        long lastUpdateTime = getApkUpdateTime();
        return lastUpdateTime != previousLastUpdateTime;
    }

    private void saveLastUpdateTime() {
        SharedPreferences prefs = getApplicationContext().getSharedPreferences("NODEJS_MOBILE_PREFS", Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        editor.putLong("NODEJS_MOBILE_APK_LastUpdateTime", getApkUpdateTime());
        editor.commit();
    }

    private long getApkUpdateTime() {
        long t = 1;
        try {
            PackageInfo packageInfo = getApplicationContext().getPackageManager()
                    .getPackageInfo(getApplicationContext().getPackageName(), 0);
            t = packageInfo.lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            e.printStackTrace();
        }
        return t;
    }

    private static boolean deleteFolderRecursively(File file) {
        try {
            boolean res = true;
            File[] children = file.listFiles();
            if (children != null) {
                for (File childFile : children) {
                    if (childFile.isDirectory()) {
                        res &= deleteFolderRecursively(childFile);
                    } else {
                        res &= childFile.delete();
                    }
                }
            }
            res &= file.delete();
            return res;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static boolean copyAssetFolder(AssetManager assetManager, String fromAssetPath, String toPath) {
        try {
            String[] files = assetManager.list(fromAssetPath);
            if (files == null) return false;
            if (files.length == 0) {
                return copyAsset(assetManager, fromAssetPath, toPath);
            } else {
                new File(toPath).mkdirs();
                boolean res = true;
                for (String file : files) {
                    res &= copyAssetFolder(assetManager, fromAssetPath + "/" + file, toPath + "/" + file);
                }
                return res;
            }
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    private static boolean copyAsset(AssetManager assetManager, String fromAssetPath, String toPath) {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = assetManager.open(fromAssetPath);
            new File(toPath).createNewFile();
            out = new FileOutputStream(toPath);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            in.close();
            in = null;
            out.flush();
            out.close();
            out = null;
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        } finally {
            if (in != null) { try { in.close(); } catch (IOException ignored) {} }
            if (out != null) { try { out.close(); } catch (IOException ignored) {} }
        }
    }
}
