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
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 豆包工作每日签到：隐藏 WebView 打开官方活动页点击「每日签到」。
 *
 * 服务端给 landing/checkin 的 710010702 与 item/reward/claim 的「领取结果确认中」都说明
 * 纯 HTTP 领不了 —— 需要活动页 JS 自己生成的 biz_params/AgwCommonParam。活动页还要求
 * navigator.userAgent 带 SamanthaDoubao（否则提示「仅支持在豆包电脑版」）。
 * 页面判据参考 peiniwan/doubao-work-checkin：卡片 [data-reward-code="daily_signin"]，
 * 未签有 button、已签 button 消失。
 */
final class DoubaoWorkClaim {
    static final String ACTIVITY_URL = "https://www.doubao.com/pc/agent-explore";
    static final String ASSET = "doubao_claim.js";
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 SamanthaDoubao/2.33.5";
    static final long PAGE_TIMEOUT_MS = 45_000L;
    static final long TOTAL_TIMEOUT_MS = 110_000L;
    private static final Object ASSET_LOCK = new Object();
    private static String scriptCache;

    private DoubaoWorkClaim() { }

    /** 返回 {outcome: claimed|done|failed, code?, message}；只来自页面状态，最终仍以后端回读为准。 */
    static JSONObject claim(Context context, JSONObject account) {
        if (context == null) return failure("缺少上下文");
        if (Looper.getMainLooper() == null) return failure("主线程不可用");
        String cookie = DoubaoWorkAuth.accountCookie(account);
        if (cookie.isEmpty()) return failure("豆包工作缺少 Cookie");
        Context app = context.getApplicationContext();
        return new Session(app != null ? app : context, cookie, account).run();
    }

    static JSONObject failure(String message) { return failure("failed", "", message); }

    static JSONObject failure(String outcome, String code, String message) {
        JSONObject out = new JSONObject().put("outcome", outcome == null || outcome.isEmpty() ? "failed" : outcome)
                .put("message", message == null ? "" : message);
        if (code != null && !code.isEmpty()) out.put("code", code);
        return out;
    }

    static JSONObject sanitize(JSONObject raw) {
        if (raw == null) return failure("自动签到未返回结果");
        String outcome = raw.optString("outcome", "failed");
        if (!"claimed".equals(outcome) && !"done".equals(outcome)) outcome = "failed";
        String code = raw.optString("code", "");
        if (!code.matches("[a-z_]{1,32}")) code = "";
        String message = raw.optString("message", "");
        message = message.replaceAll("[\\x00-\\x1f\\x7f]", " ");
        if (message.length() > 200) message = message.substring(0, 200);
        return failure(outcome, code, message);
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
            try { android.util.Log.d("AllInDoubao", String.valueOf(line)); } catch (Throwable ignored) { }
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private static final class Session {
        final Context context;
        final String cookie;
        final JSONObject account;
        final Object lock = new Object();
        final Handler main;
        final Bridge bridge = new Bridge(lock);
        volatile WebView webView;
        WindowManager windowManager;
        boolean overlay;
        volatile boolean loaded, failed;
        volatile String error = "";

        Session(Context context, String cookie, JSONObject account) {
            this.context = context;
            this.cookie = cookie;
            this.account = account;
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
                if (failed) return failure("豆包活动页加载失败：" + error);
                if (!loaded) return failure("豆包活动页加载超时");

                sleep(4500);
                final String script = asset(context);
                if (script.isEmpty()) return failure("签到脚本缺失");
                final WebView view = webView;
                postAndWait(new Runnable() {
                    @Override public void run() {
                        try { view.evaluateJavascript(script, null); } catch (Throwable ignored) { }
                    }
                });
                sleep(200);
                postAndWait(new Runnable() {
                    @Override public void run() {
                        try { view.evaluateJavascript("window.__allinDoubaoStart && window.__allinDoubaoStart();", null); } catch (Throwable ignored) { }
                    }
                });

                long deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS;
                long handledTap = 0;
                while (System.currentTimeMillis() < deadline) {
                    String json = bridge.state;
                    if (json != null && !json.isEmpty()) {
                        try {
                            JSONObject state = new JSONObject(json);
                            JSONObject result = state.optJSONObject("result");
                            if (result != null) return sanitize(result);
                            JSONObject tap = state.optJSONObject("tap");
                            if (tap != null) {
                                long id = tap.optLong("id", 0);
                                if (id > handledTap) {
                                    handledTap = id;
                                    performTap(tap, id);
                                }
                            }
                        } catch (Throwable ignored) { }
                    }
                    if (failed) break;
                    waitLock(150);
                }
                if (failed) return failure("豆包活动页出错：" + error);
                return failure("页面签到超时，稍后重试");
            } catch (Throwable t) {
                return failure("页面签到出错：" + t.getClass().getSimpleName());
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
                settings.setUserAgentString(UA);
                // 活动页是桌面页：用宽布局视口渲染出和电脑版接近的页面结构。
                settings.setUseWideViewPort(true);
                settings.setLoadWithOverviewMode(true);
                view.setBackgroundColor(Color.TRANSPARENT);
                view.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView v, String url) {
                        String target = url == null ? "" : url;
                        if (target.startsWith("https://www.doubao.com")) {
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
                Map<String, String> pairs = DoubaoWorkAuth.parseCookieHeader(cookie);
                for (Map.Entry<String, String> entry : pairs.entrySet()) {
                    String name = entry.getKey(), value = entry.getValue();
                    if (name.isEmpty() || name.indexOf('\n') >= 0 || name.indexOf('\r') >= 0 || name.indexOf(';') >= 0) continue;
                    if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) continue;
                    cookies.setCookie("https://www.doubao.com", name + "=" + value + "; Domain=.doubao.com; Path=/; Secure");
                }
                // 活动页的 AgwCommonParam 会从 Cookie 读设备标识：账号里存了但 Cookie 里没有的补上。
                String deviceId = account.optString("deviceId", ""), webId = account.optString("webId", "");
                if (!deviceId.isEmpty() && !pairs.containsKey("device_id"))
                    cookies.setCookie("https://www.doubao.com", "device_id=" + deviceId + "; Domain=.doubao.com; Path=/; Secure");
                if (!webId.isEmpty() && !pairs.containsKey("web_id"))
                    cookies.setCookie("https://www.doubao.com", "web_id=" + webId + "; Domain=.doubao.com; Path=/; Secure");
                if (!webId.isEmpty() && !pairs.containsKey("tea_uuid"))
                    cookies.setCookie("https://www.doubao.com", "tea_uuid=" + webId + "; Domain=.doubao.com; Path=/; Secure");
                String fingerprint = account.optString("fingerprint", "");
                if (!fingerprint.isEmpty() && !pairs.containsKey("s_v_web_id"))
                    cookies.setCookie("https://www.doubao.com", "s_v_web_id=" + fingerprint + "; Domain=.doubao.com; Path=/; Secure");
                cookies.flush();

                try {
                    if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(context)) {
                        throw new SecurityException("overlay permission unavailable");
                    }
                    windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                    DisplayMetrics metrics = context.getResources().getDisplayMetrics();
                    int width = metrics.widthPixels > 0 ? metrics.widthPixels : 1080;
                    int height = Math.max(480, Math.min(metrics.heightPixels > 0 ? metrics.heightPixels : 960, 1200));
                    WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                            width, height,
                            Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                            PixelFormat.TRANSLUCENT);
                    params.gravity = Gravity.TOP | Gravity.START;
                    params.alpha = 0.01f;
                    windowManager.addView(view, params);
                    overlay = true;
                } catch (Throwable ignored) {
                    overlay = false;
                }

                webView = view;
                view.loadUrl(ACTIVITY_URL);
                return true;
            } catch (Throwable t) {
                failed = true;
                error = "WebView 不可用";
                return false;
            }
        }

        /**
         * 用真实触摸事件（isTrusted）在按钮坐标点一下。
         * 注意：JS 传来的 rect 是 CSS 像素（相对可视视口），WebView 的 View 坐标要用
         * view.getScale()（宽视口下不等于 devicePixelRatio）换算并减去滚动偏移；
         * DOWN 与 UP 必须留出真实时间间隔，否则手势识别器会丢弃这次点击。
         */
        private void performTap(JSONObject tap, long id) {
            final double cssX = tap.optDouble("x", -1);
            final double cssY = tap.optDouble("y", -1);
            if (!(cssX >= 0) || !(cssY >= 0) || cssX > 20000 || cssY > 50000) { ackTap(id); return; }
            final float[] xy = new float[2];
            final long[] downAt = {0L};
            final boolean[] ok = {false, false};
            postAndWait(new Runnable() {
                @Override public void run() {
                    WebView view = webView;
                    if (view == null) return;
                    float scale = view.getScale();
                    if (!(scale > 0) || scale > 8) scale = (float) tap.optDouble("dpr", 1);
                    if (!(scale > 0) || scale > 8) scale = 1f;
                    float x = (float) (cssX * scale) - view.getScrollX();
                    float y = (float) (cssY * scale) - view.getScrollY();
                    xy[0] = x; xy[1] = y;
                    downAt[0] = SystemClock.uptimeMillis();
                    // 桌面活动风控（bdms 采集 moveList/clickList）期望鼠标轨迹而非触摸屏点击：
                    // 先派发鼠标移动序列，再用鼠标按键按下。
                    long t0 = downAt[0];
                    dispatchMouse(view, MotionEvent.ACTION_HOVER_MOVE, x - 60, y - 30, t0 - 60, t0 - 60);
                    dispatchMouse(view, MotionEvent.ACTION_HOVER_MOVE, x - 25, y - 12, t0 - 40, t0 - 40);
                    dispatchMouse(view, MotionEvent.ACTION_HOVER_MOVE, x, y, t0 - 20, t0 - 20);
                    ok[0] = dispatchMouse(view, MotionEvent.ACTION_DOWN, x, y, t0, t0);
                    try {
                        android.util.Log.d("AllInDoubao", "tap down id=" + id + " scale=" + scale
                                + " view=" + view.getWidth() + "x" + view.getHeight()
                                + " xy=" + x + "," + y + " ok=" + ok[0]);
                    } catch (Throwable ignored) { }
                }
            });
            sleep(130);
            postAndWait(new Runnable() {
                @Override public void run() {
                    WebView view = webView;
                    if (view == null) return;
                    long now = SystemClock.uptimeMillis();
                    long dt = downAt[0] > 0 ? downAt[0] : now - 120;
                    ok[1] = dispatchMouse(view, MotionEvent.ACTION_UP, xy[0], xy[1], dt, now);
                    try { android.util.Log.d("AllInDoubao", "tap up id=" + id + " ok=" + ok[1]); } catch (Throwable ignored) { }
                }
            });
            ackTap(id);
        }

        private boolean dispatchMouse(WebView view, int action, float x, float y, long downTime, long eventTime) {
            android.view.MotionEvent.PointerProperties[] props = new android.view.MotionEvent.PointerProperties[1];
            props[0] = new android.view.MotionEvent.PointerProperties();
            props[0].id = 0;
            props[0].toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE;
            android.view.MotionEvent.PointerCoords[] coords = new android.view.MotionEvent.PointerCoords[1];
            coords[0] = new android.view.MotionEvent.PointerCoords();
            coords[0].x = x; coords[0].y = y; coords[0].pressure = 1f; coords[0].size = 1f;
            boolean isDown = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP;
            MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, 1, props, coords, 0,
                    isDown ? MotionEvent.BUTTON_PRIMARY : 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            try {
                return action == MotionEvent.ACTION_HOVER_MOVE ? view.dispatchGenericMotionEvent(ev) : view.dispatchTouchEvent(ev);
            } catch (Throwable ignored) { return false; } finally { ev.recycle(); }
        }

        private void ackTap(final long id) {
            postAndWait(new Runnable() {
                @Override public void run() {
                    WebView view = webView;
                    if (view == null) return;
                    try { view.evaluateJavascript("window.__allinDoubaoAck && window.__allinDoubaoAck(" + id + ");", null); } catch (Throwable ignored) { }
                }
            });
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
