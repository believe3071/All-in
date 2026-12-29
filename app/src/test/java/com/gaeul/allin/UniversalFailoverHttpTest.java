package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.List;

import static com.gaeul.allin.WorkBuddyNativeGatewayHttpTest.*;

/**
 * Cross-provider routing guarantees for priority failover:
 * default attempt/window budgets must not strand healthy lower-priority accounts,
 * non-JSON 429s still switch, and explicit user attempt budgets keep their contract.
 */
public final class UniversalFailoverHttpTest {
    private static final String MODEL = "universal-model";
    private static int checks;

    private static void expect(boolean ok, String why) {
        checks++;
        check(ok, why);
    }

    private static JSONObject account(String id, int priority) {
        return new JSONObject().put("id", id).put("type", "api")
                .put("token", "token-" + id).put("priority", priority);
    }

    private static JSONObject poolConfig(String providerId, String baseUrl, int n) {
        JSONArray accounts = new JSONArray();
        for (int i = 0; i < n; i++) accounts.put(account("A" + (i + 1), i + 1));
        JSONObject p = new JSONObject().put("id", providerId).put("enabled", true)
                .put("protocol", "openai").put("baseUrl", baseUrl)
                .put("keys", new JSONArray()).put("accounts", accounts)
                .put("accountRouting", "priority")
                .put("models", new JSONArray().put(MODEL));
        return new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "gateway-fixture"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("providers", new JSONArray().put(p))
                .put("routing", new JSONObject().put("groupsEnabled", true))
                .put("failover", new JSONObject().put("enabled", true).put("maxTargets", Math.max(9, n)));
    }

    private static JSONObject body(boolean stream) {
        return new JSONObject().put("model", MODEL).put("stream", stream).put("max_tokens", 64)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hello")));
    }

    private static Reply okReply() {
        return new Reply(200, "application/json",
                "{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"" + MODEL
                        + "\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"universal ok\"},\"finish_reason\":\"stop\"}]}");
    }

    private static String bearer(WorkBuddyNativeGatewayHttpTest.Request r) {
        for (String k : r.headers.keySet()) {
            if (k.equalsIgnoreCase("Authorization")) return r.headers.get(k);
        }
        return "";
    }

    private static void defaultBudgetCoversAllCandidates() throws Exception {
        JSONObject cfg = poolConfig("pool-openai", "https://pool.example.invalid/v1", 10);
        try (MockUpstream up = new MockUpstream((req, n) -> {
            String auth = bearer(req);
            for (int i = 1; i <= 9; i++) {
                if (auth.equals("Bearer token-A" + i)) {
                    return new Reply(429, "application/json", "{\"error\":{\"message\":\"insufficient_quota\",\"type\":\"insufficient_quota\"}}");
                }
            }
            return okReply();
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            Result r = post(gw.port(), "/v1/chat/completions", body(false), null);
            expect(r.status == 200 && r.body.contains("universal ok"), "10th candidate reached by default: HTTP " + r.status + " " + r.body);
            expect(up.requests.size() == 10, "all 10 candidates tried without default maxAttempts=8 truncation, actual=" + up.requests.size());
        }
    }

    private static void nonJsonWorkBuddy429Switching() throws Exception {
        JSONObject cfg = poolConfig("workbuddy", WorkBuddyAuth.origin("workbuddy") + "/v2", 2);
        try (MockUpstream up = new MockUpstream((req, n) -> {
            if (bearer(req).equals("token-A1") || bearer(req).equals("Bearer token-A1")) {
                return new Reply(429, "application/json", "[14003] too many requests");
            }
            return new Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            Result r1 = post(gw.port(), "/v1/chat/completions", body(false), null);
            expect(r1.status == 200 && r1.body.contains("hello"), "non-JSON 14003 switches to priority 2: HTTP " + r1.status + " " + r1.body);
            expect(up.requests.size() == 2
                    && ("token-A1".equals(bearer(up.requests.get(0))) || "Bearer token-A1".equals(bearer(up.requests.get(0))))
                    && up.requests.get(1) != up.requests.get(0),
                    "A1 tried before A2, sends=" + up.requests.size());
            Result r2 = post(gw.port(), "/v1/chat/completions", body(false), null);
            expect(r2.status == 200, "follow-up request still succeeds");
            expect("Bearer token-A2".equals(bearer(up.requests.get(2))) || "token-A2".equals(bearer(up.requests.get(2))),
                    "follow-up request skips refused A1 and goes straight to A2, got=" + bearer(up.requests.get(2)));
        }
    }

    private static void explicitAttemptBudgetRespected() throws Exception {
        JSONObject cfg = poolConfig("pool-openai", "https://pool.example.invalid/v1", 2);
        cfg.getJSONObject("failover").put("attemptBudgetMs", 1000);
        try (MockUpstream up = new MockUpstream((req, n) -> {
            try { Thread.sleep(1300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return new Reply(429, "application/json", "{\"error\":{\"message\":\"rate_limit\",\"type\":\"rate_limit_error\"}}");
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            Result r = post(gw.port(), "/v1/chat/completions", body(false), null);
            expect(r.status >= 400 && up.requests.size() == 1,
                    "explicit attemptBudgetMs still stops starting new candidates after window, status=" + r.status + " sends=" + up.requests.size());
        }
    }

    private static boolean hasToken(WorkBuddyNativeGatewayHttpTest.Request r, String token) {
        return r.headers.toString().contains(token);
    }

    /**
     * 路由组顺序主备：同一模型（小浣熊）的多个账号先按优先级依次尝试；
     * 400 纯文本额度用尽（1000007）必须切到下一个号并记为账号级 24h 保持；
     * 下一个请求必须直接锁定可用号，不再切回积分用完的号。
     */
    private static void raccoonPriorityCreditFailoverAndLock() throws Exception {
        JSONObject cfg = poolConfig("raccoon", "https://raccoon.example.invalid/v1", 2);
        try (MockUpstream up = new MockUpstream((req, n) -> {
            if (hasToken(req, "token-A1")) return new Reply(400, "text/plain; charset=UTF-8", "[1000007] 积分余额不足，请充值后重试");
            return okReply();
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            Result r1 = post(gw.port(), "/v1/chat/completions", body(false), null);
            expect(r1.status == 200 && r1.body.contains("universal ok"),
                    "raccoon 400/1000007 switches to account A2: HTTP " + r1.status + " " + r1.body);
            expect(up.requests.size() == 2 && hasToken(up.requests.get(0), "token-A1") && hasToken(up.requests.get(1), "token-A2"),
                    "priority order A1 then A2 tried in the same request, sends=" + up.requests.size());
            Result r2 = post(gw.port(), "/v1/chat/completions", body(false), null);
            expect(r2.status == 200, "follow-up request succeeds");
            expect(up.requests.size() == 3 && hasToken(up.requests.get(2), "token-A2"),
                    "exhausted A1 held and skipped; working A2 stays locked, sends=" + up.requests.size());
        }
    }

    /**
     * 路由组 order：第一个模型（小浣熊）两个账号都额度用尽后，必须继续切到第二个模型（另一供应商）并成功；
     * 后续请求因两个坏号仍被账号级保持，直接走第二个模型。
     */
    private static void groupTriesAllAccountsBeforeNextModel() throws Exception {
        JSONObject cfg = poolConfig("raccoon", "https://raccoon-g2.example.invalid/v1", 2);
        JSONArray providers = cfg.getJSONArray("providers");
        providers.put(new JSONObject().put("id", "pool-openai").put("enabled", true)
                .put("protocol", "openai").put("baseUrl", "https://pool-g2.example.invalid/v1")
                .put("keys", new JSONArray())
                .put("accounts", new JSONArray().put(account("B1", 1)))
                .put("accountRouting", "priority")
                .put("models", new JSONArray().put(MODEL)));
        cfg.put("groups", new JSONArray().put(new JSONObject().put("id", "smart").put("strategy", "order")
                .put("targets", new JSONArray().put("raccoon/" + MODEL).put("pool-openai/" + MODEL))));
        try (MockUpstream up = new MockUpstream((req, n) -> {
            if (hasToken(req, "token-A1") || hasToken(req, "token-A2"))
                return new Reply(400, "text/plain; charset=UTF-8", "[1000007] 积分余额不足，请充值后重试");
            return okReply();
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            JSONObject groupBody = body(false).put("model", "group/smart");
            Result r1 = post(gw.port(), "/v1/chat/completions", groupBody, null);
            expect(r1.status == 200 && r1.body.contains("universal ok"),
                    "group falls back after both raccoon accounts fail: HTTP " + r1.status + " " + r1.body);
            expect(up.requests.size() == 3
                            && hasToken(up.requests.get(0), "token-A1")
                            && hasToken(up.requests.get(1), "token-A2")
                            && hasToken(up.requests.get(2), "token-B1"),
                    "first model's two accounts tried before second model, sends=" + up.requests.size());
            Result r2 = post(gw.port(), "/v1/chat/completions", groupBody, null);
            expect(r2.status == 200 && up.requests.size() == 4 && hasToken(up.requests.get(3), "token-B1"),
                    "exhausted accounts held; next request goes directly to second model, sends=" + up.requests.size());
        }
    }

    /**
     * 切模型只发生在路由组内：直连 provider/model 时，即便别的供应商模型可用，
     * 本模型所有账号都失败后也必须原样返回错误，绝不跨模型或跨供应商发包。
     */
    private static void directModelNeverSwitchesModel() throws Exception {
        JSONObject cfg = poolConfig("raccoon", "https://raccoon-g3.example.invalid/v1", 2);
        cfg.getJSONArray("providers").put(new JSONObject().put("id", "pool-openai").put("enabled", true)
                .put("protocol", "openai").put("baseUrl", "https://pool-g3.example.invalid/v1")
                .put("keys", new JSONArray())
                .put("accounts", new JSONArray().put(account("B1", 1)))
                .put("accountRouting", "priority")
                .put("models", new JSONArray().put(MODEL)));
        try (MockUpstream up = new MockUpstream((req, n) -> {
            if (hasToken(req, "token-A1") || hasToken(req, "token-A2"))
                return new Reply(400, "text/plain; charset=UTF-8", "[1000007] 积分余额不足，请充值后重试");
            return okReply();
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            JSONObject directBody = body(false).put("model", "raccoon/" + MODEL);
            Result r = post(gw.port(), "/v1/chat/completions", directBody, null);
            boolean touchedOtherModel = false;
            for (WorkBuddyNativeGatewayHttpTest.Request q : up.requests) if (hasToken(q, "token-B1")) touchedOtherModel = true;
            expect(r.status != 200 && !touchedOtherModel,
                    "direct provider/model never switches to another model/provider, status=" + r.status + " touchedOther=" + touchedOtherModel);
        }
    }

    /**
     * 路由组内「能用就锁定」：第一个模型 A1 没积分时切到同模型的 A2（A2 有积分可用），
     * 必须锁定 A2，不能因为 A1 优先级更高或进入下一个模型 B1。
     */
    private static void groupLocksSecondAccountBeforeNextModel() throws Exception {
        JSONObject cfg = poolConfig("raccoon", "https://raccoon-g4.example.invalid/v1", 2);
        cfg.getJSONArray("providers").put(new JSONObject().put("id", "pool-openai").put("enabled", true)
                .put("protocol", "openai").put("baseUrl", "https://pool-g4.example.invalid/v1")
                .put("keys", new JSONArray())
                .put("accounts", new JSONArray().put(account("B1", 1)))
                .put("accountRouting", "priority")
                .put("models", new JSONArray().put(MODEL)));
        cfg.put("groups", new JSONArray().put(new JSONObject().put("id", "smart").put("strategy", "order")
                .put("targets", new JSONArray().put("raccoon/" + MODEL).put("pool-openai/" + MODEL))));
        try (MockUpstream up = new MockUpstream((req, n) -> {
            if (hasToken(req, "token-A1"))
                return new Reply(400, "text/plain; charset=UTF-8", "[1000007] 积分余额不足，请充值后重试");
            return okReply();
        }); GatewayHarness gw = new GatewayHarness(cfg, up)) {
            JSONObject groupBody = body(false).put("model", "group/smart");
            Result r1 = post(gw.port(), "/v1/chat/completions", groupBody, null);
            expect(r1.status == 200 && up.requests.size() == 2
                            && hasToken(up.requests.get(0), "token-A1") && hasToken(up.requests.get(1), "token-A2"),
                    "group tries A1 then A2 and succeeds without touching model 2, sends=" + up.requests.size());
            for (int round = 0; round < 3; round++) {
                Result r = post(gw.port(), "/v1/chat/completions", groupBody, null);
                int lastIdx = up.requests.size() - 1;
                expect(r.status == 200 && hasToken(up.requests.get(lastIdx), "token-A2"),
                        "locked onto working account A2 across rounds (" + round + "), last=" + up.requests.size());
            }
            for (WorkBuddyNativeGatewayHttpTest.Request q : up.requests)
                expect(!hasToken(q, "token-B1"), "model 2 must never be called while model 1 account 2 is healthy");
        }
    }

    public static void main(String[] args) throws Exception {
        defaultBudgetCoversAllCandidates();
        nonJsonWorkBuddy429Switching();
        explicitAttemptBudgetRespected();
        raccoonPriorityCreditFailoverAndLock();
        groupTriesAllAccountsBeforeNextModel();
        directModelNeverSwitchesModel();
        groupLocksSecondAccountBeforeNextModel();
        System.out.println("UniversalFailoverHttpTest PASS checks=" + checks);
    }
}
