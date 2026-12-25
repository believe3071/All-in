package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class DoubaoWorkCheckinOfflineTest {
    static void ok(boolean value) { if (!value) throw new AssertionError(); }

    static String detail(boolean checked) {
        return "{\"code\":0,\"data\":{\"campaign_code\":\"pc_incentive_task_mvp_v3\",\"tasks\":["
                + "{\"campaign_code\":\"c2b_guide\",\"task_status\":0},"
                + "{\"campaign_code\":\"daily_signin\",\"campaign_group_code\":\"pc_incentive_task_mvp_v3\",\"task_status\":"
                + (checked ? 3 : 1) + ",\"task_kind\":\"daily_signin\",\"title\":\"每日签到\",\"reward_mode\":2,"
                + "\"daily_checkin\":{\"checked_in_today\":" + checked + ",\"continuous_days\":" + (checked ? 5 : 4)
                + ",\"reward\":{\"reward_amount\":200,\"reward_type\":\"quota_grant\"}}},"
                + "{\"campaign_code\":\"select_work_fields\",\"task_status\":1}]}}";
    }

    public static void main(String[] args) throws Exception {
        // 1) 解析：从 tasks 里找 daily_checkin（没有污染时前面的任务没带 daily_checkin 不算）
        DoubaoWorkCheckin.Daily parsed = DoubaoWorkCheckin.parseDaily(new JSONObject(detail(false)));
        ok(parsed != null && !parsed.checked && parsed.points == 200 && parsed.streak == 4 && "daily_signin".equals(parsed.code));
        parsed = DoubaoWorkCheckin.parseDaily(new JSONObject(detail(true)));
        ok(parsed != null && parsed.checked && parsed.streak == 5);
        // 2) 没有 daily_checkin 的活动 → inactive
        ok(DoubaoWorkCheckin.parseDaily(new JSONObject("{\"data\":{\"tasks\":[{\"campaign_code\":\"x\",\"task_status\":1}]}}")) == null);
        // 3) 嵌套 campaign_group / milestones 里的 daily_checkin 也能找到
        JSONObject nested = new JSONObject("{\"data\":{\"campaign_group\":{\"tasks\":[{\"campaign_code\":\"sub\",\"campaign_group_code\":\"g2\","
                + "\"daily_checkin\":{\"checked_in_today\":true,\"continuous_days\":2,\"reward\":{\"reward_amount\":400}}}]}}}");
        parsed = DoubaoWorkCheckin.parseDaily(nested);
        ok(parsed != null && parsed.checked && parsed.points == 400 && "g2".equals(parsed.group));

        // 4) status / claim 走本地假上游
        AtomicBoolean checked = new AtomicBoolean(false);
        AtomicInteger detailCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/alice/ug/campaign/v3/detail/")) {
                detailCalls.incrementAndGet();
                body = detail(checked.get());
            } else if (path.endsWith("/alice/ug/campaign/landing/checkin")) {
                body = "{\"code\":0,\"data\":{\"checked_in\":true}}";
            } else {
                body = "{\"code\":404,\"message\":\"not found\"}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        DoubaoWorkAuth.ConnectionFactory factory = url -> (HttpURLConnection) new URL(url).openConnection();
        JSONObject account = new JSONObject().put("id", "acc_test").put("cookie", "sessionid=x; sessionid_ss=y").put("deviceId", "1").put("webId", "1").put("token", "sessionid=x");
        try {
            JSONObject st = DoubaoWorkCheckin.status(account, factory, origin, null);
            ok("not_checked".equals(st.optString("outcome")) && st.optBoolean("verified") && st.optInt("credit") == 200);
            ok(st.optInt("streak") == 4);
            // claim：context 为 null（离线）且未签 → 可重试失败，不发任何领取请求
            JSONObject noContext = DoubaoWorkCheckin.claim(account, null, factory, origin, null);
            ok("failed".equals(noContext.optString("outcome")) && noContext.optBoolean("safeToRetry") && noContext.optBoolean("claimPossible"));
            // 已签时 claim 直接 done，不需要任何浏览器
            checked.set(true);
            JSONObject already = DoubaoWorkCheckin.claim(account, null, factory, origin, null);
            ok("done".equals(already.optString("outcome")) && already.optBoolean("verified") && already.optInt("credit") == 200);
            JSONObject st2 = DoubaoWorkCheckin.status(account, factory, origin, null);
            ok("done".equals(st2.optString("outcome")) && st2.optBoolean("verified"));
            // 活动未投放
            server.stop(0);
            HttpServer empty = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            empty.createContext("/", exchange -> {
                byte[] bytes = "{\"code\":0,\"data\":{\"campaign_code\":\"pc_incentive_task_mvp_v3\",\"tasks\":[]}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
            });
            empty.start();
            try {
                JSONObject inactive = DoubaoWorkCheckin.status(account, factory, "http://127.0.0.1:" + empty.getAddress().getPort(), null);
                ok("inactive".equals(inactive.optString("outcome")));
            } finally { empty.stop(0); }
            // 会话失效（401）：status 应转成 auth_required，不抛
            HttpServer expired = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            expired.createContext("/", exchange -> {
                byte[] bytes = "{\"code\":710012001,\"message\":\"not logged in\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
            });
            expired.start();
            try {
                JSONObject auth = DoubaoWorkCheckin.status(account, factory, "http://127.0.0.1:" + expired.getAddress().getPort(), null);
                ok("auth_required".equals(auth.optString("outcome")) && !auth.optBoolean("verified"));
            } finally { expired.stop(0); }
        } finally {
            server.stop(0);
        }
        // 5) 接入 CheckinCenter：doubao-work 必须算支持、凭据是 cookie
        ok(CheckinCenter.SUPPORTED.contains("doubao-work"));
        ok(CheckinCenter.eligible("doubao-work", account));
        ok(!CheckinCenter.eligible("doubao-work", new JSONObject().put("id", "x")));
        ok(!CheckinCenter.eligible("doubao-work", new JSONObject().put("id", "x").put("type", "api").put("token", "sessionid=x")));
        System.out.println("DoubaoWorkCheckinOfflineTest PASS");
    }
}
