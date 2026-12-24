package com.gaeul.allin;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小浣熊每日积分自动领取。
 *
 * 小浣熊自 2026-12-09 起把每日积分改成「手动领取 + 阿里云验证码 2.0（无痕/滑块）」：
 * prepare -> 官方页面内加载 captcha SDK 拿到 captcha_param -> 同回调立即 daily-claim。
 * captcha_param 与官方页面会话绑定，脱离页面单独请求一直 1000201，因此这里用隐藏 WebView
 * 打开 https://xiaohuanxiong.com/work/home，注入 raccoon_claim.js 走同一流程。
 * 逻辑移植自 kupakupar/kupa-raccoon-plugin 的 claim-worker.mjs（MIT）。
 */
final class RaccoonDailyClaim {
    static final String ORIGIN = "https://xiaohuanxiong.com";
    static final String HOME_URL = ORIGIN + "/work/home";
    static final String ASSET = "raccoon_claim.js";
    static final long PAGE_TIMEOUT_MS = 45_000L;
    static final long TOTAL_TIMEOUT_MS = 150_000L;
    private static final Pattern CHROME_VERSION = Pattern.compile("Chrome/([0-9]+(?:\\.[0-9]+)*)");
    private static final Pattern SAFE_COOKIE = Pattern.compile("^[A-Za-z0-9._~+/=-]{1,4096}$");
    private static final Object ASSET_LOCK = new Object();
    private static String scriptCache;

    private RaccoonDailyClaim() { }

    static JSONObject claim(Context context, String access, String refresh) {
        String token = cleanToken(access);
        String refreshToken = cleanToken(refresh);
        if (context == null) return failure("缺少上下文");
        if (token.isEmpty() || !SAFE_COOKIE.matcher(token).matches()) return failure("小浣熊凭据不可用于网页领取");
        if (!refreshToken.isEmpty() && !SAFE_COOKIE.matcher(refreshToken).matches()) refreshToken = "";
        if (Looper.getMainLooper() == null) return failure("主线程不可用");
        Context app = context.getApplicationContext();
        return new Session(app != null ? app : context, token, refreshToken).run();
    }

    static String cleanToken(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        if (value.regionMatches(true, 0, "Bearer ", 0, 7)) value = value.substring(7).trim();
        return value;
    }

    /** 把 WebView 默认的 Android UA（含 "; wv"、Mobile）换成桌面 Chrome UA，降低风控命中率。 */
    static String desktopUserAgent(String defaultUa) {
        String version = "124.0.0.0";
        Matcher matcher = CHROME_VERSION.matcher(defaultUa == null ? "" : defaultUa);
        if (matcher.find()) version = matcher.group(1);
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + version + " Safari/537.36";
    }

    static JSONObject failure(String message) { return failure("failed", message, null); }

    static JSONObject failure(String outcome, String message, Object code) {
        JSONObject out = new JSONObject().put("outcome", outcome).put("message", message == null ? "" : message);
        if (code != null) out.put("code", code);
        return out;
    }

    /** 只把允许的字段带回网关，避免页面脚本注入额外内容。 */
    static JSONObject sanitize(JSONObject raw) {
        if (raw == null) return failure("自动领取未返回结果");
        String outcome = raw.optString("outcome", "failed");
        if (!"claimed".equals(outcome) && !"done".equals(outcome) && !"captcha".equals(outcome)
                && !"inactive".equals(outcome) && !"failed".equals(outcome)) outcome = "failed";
        String message = raw.optString("message", "");
        message = message.replaceAll("[\\x00-\\x1f\\x7f]", " ");
        if (message.length() > 240) message = message.substring(0, 240);
        JSONObject out = new JSONObject().put("outcome", outcome).put("message", message);
        Object code = raw.opt("code");
        if (code instanceof Number) {
            double n = ((Number) code).doubleValue();
            if (Double.isFinite(n) && n == Math.rint(n)) out.put("code", (long) n);
        } else if (code instanceof String && ((String) code).matches("[A-Za-z0-9_]{1,40}")) {
            out.put("code", code);
        }
        Object granted = raw.opt("grantedPoints");
        if (granted instanceof Number) {
            double n = ((Number) granted).doubleValue();
            if (Double.isFinite(n) && n >= 0 && n < 1e12) out.put("grantedPoints", granted);
        }
        Object available = raw.opt("availablePoints");
        if (available instanceof Number) {
            double n = ((Number) available).doubleValue();
            if (Double.isFinite(n) && n >= 0 && n < 1e12) out.put("availablePoints", available);
        }
        String manual = raw.optString("manualAction", "");
        if (!manual.isEmpty() && manual.matches("[a-z_]{1,24}")) out.put("manualAction", manual);
        String businessDate = raw.optString("businessDate", "");
        if (businessDate.matches("[0-9-]{1,10}")) out.put("businessDate", businessDate);
        return out;
    }

    private static final class Bridge {
        private final Object lock;
        volatile String state = "";
        private final StringBuilder log = new StringBuilder();

        Bridge(Object lock) { this.lock = lock; }

        @JavascriptInterface
        public void state(String json) {
            synchronized (lock) {
                state = json == null ? "" : json;
                lock.notifyAll();
            }
        }

        @JavascriptInterface
        public void log(String line) {
            synchronized (lock) {
                if (log.length() < 2000) log.append(line).append('\n');
            }
        }

        String logs() { synchronized (lock) { return log.toString(); } }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private static final class Session {
        final Context context;
        final String access, refresh;
        final Object lock = new Object();
        final Handler main;
        final Bridge bridge = new Bridge(lock);
        final Random random = new Random();
        volatile WebView webView;
        WindowManager windowManager;
        boolean overlay;
        volatile boolean loaded, failed;
        volatile String error = "";
        volatile String loadedUrl = "";
        final java.util.concurrent.atomic.AtomicBoolean dragging = new java.util.concurrent.atomic.AtomicBoolean();

        Session(Context context, String access, String refresh) {
            this.context = context;
            this.access = access;
            this.refresh = refresh;
            this.main = new Handler(Looper.getMainLooper());
        }

        JSONObject run() {
            try {
                final boolean[] created = {false};
                postAndWait(new Runnable() {
                    @Override public void run() { created[0] = create(); }
                });
                if (!created[0] || webView == null) return failure("WebView 初始化失败");

                long pageDeadline = System.currentTimeMillis() + PAGE_TIMEOUT_MS;
                while (!loaded && !failed && System.currentTimeMillis() < pageDeadline) waitLock(150);
                if (failed) return failure("小浣熊页面加载失败：" + error);
                if (!loaded) return failure("小浣熊页面加载超时");

                sleep(900);
                final String script = asset(context);
                if (script.isEmpty()) return failure("领取脚本缺失");
                final WebView view = webView;
                postAndWait(new Runnable() {
                    @Override public void run() {
                        try { view.evaluateJavascript(script, null); } catch (Throwable ignored) { }
                    }
                });
                sleep(200);
                final String start = "window.__allinStartClaim && window.__allinStartClaim(" + JSONObject.quote(access) + ");";
                postAndWait(new Runnable() {
                    @Override public void run() {
                        try { view.evaluateJavascript(start, null); } catch (Throwable ignored) { }
                    }
                });

                long handledDrag = 0;
                long deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS;
                while (System.currentTimeMillis() < deadline) {
                    String json = bridge.state;
                    if (json != null && !json.isEmpty()) {
                        JSONObject state = null;
                        try { state = new JSONObject(json); } catch (Throwable ignored) { }
                        if (state != null) {
                            JSONObject result = state.optJSONObject("result");
                            if (result != null) return sanitize(result);
                            JSONObject drag = state.optJSONObject("drag");
                            if (drag != null) {
                                long id = drag.optLong("id", 0);
                                if (id > handledDrag && dragging.compareAndSet(false, true)) {
                                    handledDrag = id;
                                    performDrag(drag, id);
                                    dragging.set(false);
                                }
                            }
                        }
                    }
                    if (failed) break;
                    waitLock(120);
                }
                if (failed) return failure("小浣熊页面出错：" + error);
                return failure("自动领取超时，稍后重试");
            } catch (Throwable t) {
                return failure("自动领取出错：" + t.getClass().getSimpleName());
            } finally {
                cleanup();
            }
        }

        private void waitLock(long ms) {
            synchronized (lock) {
                try { lock.wait(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }

        private static void sleep(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        private boolean postAndWait(final Runnable action) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                try { action.run(); return true; } catch (Throwable t) { error = t.getClass().getSimpleName(); return false; }
            }
            final CountDownLatch latch = new CountDownLatch(1);
            boolean posted = main.post(new Runnable() {
                @Override public void run() {
                    try { action.run(); } catch (Throwable t) { error = t.getClass().getSimpleName(); }
                    finally { latch.countDown(); }
                }
            });
            if (!posted) return false;
            try { latch.await(6, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return true;
        }

        private boolean create() {
            try {
                WebView view = new WebView(context);
                WebSettings settings = view.getSettings();
                settings.setJavaScriptEnabled(true);
                settings.setDomStorageEnabled(true);
                settings.setDatabaseEnabled(true);
                settings.setAllowFileAccess(false);
                settings.setAllowContentAccess(false);
                settings.setJavaScriptCanOpenWindowsAutomatically(true);
                settings.setSupportMultipleWindows(false);
                settings.setMediaPlaybackRequiresUserGesture(false);
                settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
                settings.setUserAgentString(desktopUserAgent(settings.getUserAgentString()));
                view.setBackgroundColor(Color.TRANSPARENT);
                view.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView v, String url) {
                        String target = url == null ? "" : url;
                        loadedUrl = target;
                        if (target.startsWith(ORIGIN) && target.contains("/login")) {
                            failed = true;
                            error = "小浣熊登录态失效";
                            return;
                        }
                        if (target.startsWith(ORIGIN)) {
                            loaded = true;
                            synchronized (lock) { lock.notifyAll(); }
                        }
                    }

                    @Override public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError err) {
                        if (request != null && request.isForMainFrame()) {
                            failed = true;
                            error = "网络错误";
                            synchronized (lock) { lock.notifyAll(); }
                        }
                    }

                    @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        String url = request == null || request.getUrl() == null ? "" : request.getUrl().toString();
                        return !(url.startsWith("http://") || url.startsWith("https://"));
                    }

                    @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                        failed = true;
                        error = "WebView 进程退出";
                        synchronized (lock) { lock.notifyAll(); }
                        return true;
                    }
                });
                view.addJavascriptInterface(bridge, "AllInClaim");

                CookieManager cookies = CookieManager.getInstance();
                cookies.setAcceptCookie(true);
                cookies.setAcceptThirdPartyCookies(view, true);
                cookies.setCookie(ORIGIN, "raccoon_token=" + access + "; Domain=.xiaohuanxiong.com; Path=/; Secure; SameSite=Lax");
                if (!refresh.isEmpty()) {
                    cookies.setCookie(ORIGIN, "raccoon_refresh_token=" + refresh + "; Domain=.xiaohuanxiong.com; Path=/; Secure; SameSite=Lax");
                }
                cookies.flush();

                try {
                    if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(context)) {
                        throw new SecurityException("overlay permission unavailable");
                    }
                    windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                    DisplayMetrics metrics = context.getResources().getDisplayMetrics();
                    int width = metrics.widthPixels > 0 ? metrics.widthPixels : 1080;
                    int height = Math.max(480, Math.min(metrics.heightPixels > 0 ? metrics.heightPixels : 960, 960));
                    WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                            width, height,
                            Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE,
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                            PixelFormat.TRANSLUCENT);
                    params.gravity = Gravity.TOP | Gravity.START;
                    params.alpha = 0.02f;
                    windowManager.addView(view, params);
                    view.setFocusable(true);
                    view.requestFocus();
                    view.requestFocusFromTouch();
                    overlay = true;
                } catch (Throwable ignored) {
                    // 无悬浮窗权限时仍尝试让未附着的 WebView 运行；页面可见性变 hidden 时验证码可能拒绝。
                    overlay = false;
                }

                webView = view;
                view.loadUrl(HOME_URL);
                return true;
            } catch (Throwable t) {
                failed = true;
                error = "WebView 不可用";
                return false;
            }
        }

        private void performDrag(JSONObject drag, long id) {
            final float dpr = (float) drag.optDouble("dpr", 1);
            if (!(dpr > 0) || dpr > 8) return;
            final float sx = (float) (drag.optDouble("sx", 0) * dpr);
            final float sy = (float) (drag.optDouble("sy", 0) * dpr);
            final float ex = (float) (drag.optDouble("ex", 0) * dpr);
            final float ey = (float) (drag.optDouble("ey", 0) * dpr);
            if (!(sx >= 0) || !(sy >= 0) || !(ex > sx)) return;
            final CountDownLatch finished = new CountDownLatch(1);
            final boolean[] accepted = {false};
            boolean posted = main.post(new Runnable() {
                @Override public void run() {
                    try {
                        Drag dragRun = new Drag(sx, sy, ex, ey, dpr, finished, accepted);
                        dragRun.start();
                    } catch (Throwable t) {
                        finished.countDown();
                    }
                }
            });
            if (posted) {
                try { finished.await(14, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            final boolean ok = accepted[0];
            postAndWait(new Runnable() {
                @Override public void run() {
                    WebView view = webView;
                    if (view == null) return;
                    try {
                        view.evaluateJavascript("window.__allinClaimDragAck && window.__allinClaimDragAck(" + id + "," + (ok ? "true" : "false") + ");", null);
                    } catch (Throwable ignored) { }
                }
            });
        }

        /** 在主线程上依次派发真实触摸事件，模拟人手拖动滑块。 */
        private final class Drag implements Runnable {
            final float sx, sy, ex, ey, dpr;
            final CountDownLatch finished;
            final boolean[] accepted;
            final long downTime = SystemClock.uptimeMillis();
            final float[] points = buildTrajectory();
            int step = 0;

            /** 慢逼近(→22%) → 加速(→70%) → 犹豫(→92%) → 静止帧×2 → 末端甩鞭(→100%)。 */
            private float[] buildTrajectory() {
                java.util.ArrayList<Float> list = new java.util.ArrayList<>();
                float p = 0f;
                while (p < 0.92f) {
                    float r = random.nextFloat();
                    p += p < 0.22f ? 0.010f + r * 0.010f : p < 0.70f ? 0.030f + r * 0.025f : 0.012f + r * 0.016f;
                    list.add(Math.min(p, 0.92f));
                }
                list.add(0.92f); list.add(0.92f);
                list.add(0.955f); list.add(0.978f); list.add(0.994f); list.add(1.0f);
                float[] out = new float[list.size()];
                for (int i = 0; i < out.length; i++) out[i] = list.get(i);
                return out;
            }

            Drag(float sx, float sy, float ex, float ey, float dpr, CountDownLatch finished, boolean[] accepted) {
                this.sx = sx; this.sy = sy; this.ex = ex; this.ey = ey; this.dpr = dpr;
                this.finished = finished; this.accepted = accepted;
            }

            void start() {
                send(MotionEvent.ACTION_DOWN, sx, sy);
                main.postDelayed(this, 50 + random.nextInt(20));
            }

            @Override public void run() {
                try {
                    if (step < points.length) {
                        float progress = points[step];
                        float x = sx + (ex - sx) * progress;
                        float y = sy + progress * 3.4f * dpr + (random.nextFloat() - 0.5f) * 1.8f * dpr;
                        send(MotionEvent.ACTION_MOVE, x, y);
                        boolean hold = step >= points.length - 6 && progress <= 0.921f;
                        long delay = hold ? 30 + random.nextInt(25)
                                : progress < 0.7f ? 8 + random.nextInt(12) : 14 + random.nextInt(16);
                        step++;
                        if (step == points.length) delay += 45;
                        main.postDelayed(this, delay);
                    } else {
                        send(MotionEvent.ACTION_UP, ex, sy + 3.4f * dpr);
                        accepted[0] = true;
                        finished.countDown();
                    }
                } catch (Throwable t) {
                    try { send(MotionEvent.ACTION_UP, ex, ey); } catch (Throwable ignored) { }
                    finished.countDown();
                }
            }

            void send(int action, float x, float y) {
                WebView view = webView;
                if (view == null) return;
                MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
                try { event.setSource(InputDevice.SOURCE_TOUCHSCREEN); } catch (Throwable ignored) { }
                try { view.dispatchTouchEvent(event); } finally { event.recycle(); }
            }
        }

        private void cleanup() {
            final WebView view = webView;
            if (view == null) return;
            postAndWait(new Runnable() {
                @Override public void run() {
                    try { view.stopLoading(); } catch (Throwable ignored) { }
                    if (overlay && windowManager != null) {
                        try { windowManager.removeViewImmediate(view); } catch (Throwable ignored) { }
                    }
                    try { view.removeJavascriptInterface("AllInClaim"); } catch (Throwable ignored) { }
                    try { view.destroy(); } catch (Throwable ignored) { }
                }
            });
            webView = null;
        }

        private static String asset(Context context) {
            synchronized (ASSET_LOCK) {
                if (scriptCache != null) return scriptCache;
                InputStream in = null;
                try {
                    in = context.getAssets().open(ASSET);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                        if (out.size() > 512 * 1024) break;
                    }
                    scriptCache = new String(out.toByteArray(), StandardCharsets.UTF_8);
                    return scriptCache;
                } catch (Throwable t) {
                    return "";
                } finally {
                    if (in != null) try { in.close(); } catch (Throwable ignored) { }
                }
            }
        }
    }
}
