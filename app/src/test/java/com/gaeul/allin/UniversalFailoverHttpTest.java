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

    public static void main(String[] args) throws Exception {
        defaultBudgetCoversAllCandidates();
        nonJsonWorkBuddy429Switching();
        explicitAttemptBudgetRespected();
        System.out.println("UniversalFailoverHttpTest PASS checks=" + checks);
    }
}
