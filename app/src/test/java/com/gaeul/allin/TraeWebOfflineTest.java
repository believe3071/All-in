package com.gaeul.allin;

import java.io.*;
import java.nio.charset.StandardCharsets;
import com.gaeul.allin.json.*;

public class TraeWebOfflineTest {
    static InputStream input(String s) { return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)); }
    static void ok(boolean v) { if (!v) throw new AssertionError(); }
    static String readAll(InputStream in) throws Exception {
        try (InputStream x = in; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096]; int n; while ((n = x.read(buf)) >= 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static void main(String[] args) throws Exception {
        JSONObject account = new JSONObject().put("uid", "1445196805709309").put("deviceId", "d-1").put("token", "T");
        JSONObject payload = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "user").put("content", "再回复一个字：好")));

        JSONObject body = TraeWeb.createBody(payload, account);
        ok("code".equals(body.getString("mode")) && "remote".equals(body.getString("env")) && "web".equals(body.getString("origin")));
        ok(body.getBoolean("__hit_shared_artifact_and_workroom") && body.getBoolean("__hit_my_space"));
        JSONObject initial = body.getJSONObject("initial_message");
        ok("".equals(initial.getString("chat_session_id")) && "solo_agent_remote".equals(initial.getString("agent_type"))
                && "solo_agent_remote".equals(initial.getString("agent_id")) && "auto".equals(initial.getString("model_selection_strategy"))
                && "".equals(initial.getString("model_name")) && initial.getJSONArray("content").length() == 0);
        JSONArray qa = new JSONArray(initial.getString("query"));
        ok(qa.length() == 1 && "text".equals(qa.getJSONObject(0).getString("type"))
                && "再回复一个字：好".equals(qa.getJSONObject(0).getJSONObject("data").getString("content")));
        JSONObject cp = new JSONObject(initial.getString("common_params"));
        ok("marscode".equals(cp.getString("tenant")) && "CN".equals(cp.getString("region"))
                && "1.0.0.784".equals(cp.getString("app_version")) && "code".equals(cp.getString("solo_chat_mode"))
                && "1445196805709309".equals(cp.getString("biz_user_id"))
                && "1445196805709309".equals(cp.getString("user_unique_id"))
                && "1445196805709309".equals(cp.getString("new_uid"))
                && cp.getString("web_id").matches("[0-9]+") && cp.getString("web_id").length() > 0);
        // Multi-turn payload still becomes a single query string.
        JSONObject multi = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", "sys"))
                .put(new JSONObject().put("role", "user").put("content", "hi")));
        String q = TraeWeb.createBody(multi, account).getJSONObject("initial_message").getString("query");
        ok(q.contains("sys") && q.contains("hi"));

        String sse = "event: metadata\ndata: {\"message_id\":\"m1\"}\n\n"
                + "event: plan_item\ndata: {\"id\":\"pi_1\",\"thought\":\"好\",\"reasoning_content\":\"\"}\n\n"
                + "event: plan_item\ndata: {\"id\":\"pi_1\",\"thought\":\"好\",\"reasoning_content\":\"\"}\n\n"
                + "event: token_usage\ndata: {\"prompt_tokens\":17532,\"completion_tokens\":2,\"total_tokens\":17534}\n\n"
                + "event: done\ndata: {\"status\":\"completed\"}\n\n";
        final JSONObject[] usage = {null};
        JSONObject r = TraeStream.aggregate(new TraeWeb.EventStream(input(sse)), null, "deepseek-v4.1-flash", null, u -> usage[0] = u);
        JSONObject choice = r.getJSONArray("choices").getJSONObject(0);
        ok("好".equals(choice.getJSONObject("message").getString("content")));
        ok("stop".equals(choice.getString("finish_reason")));
        ok(r.getJSONObject("usage").getInt("prompt_tokens") == 17532 && r.getJSONObject("usage").getInt("completion_tokens") == 2);
        String streamed = readAll(new TraeStream(new TraeWeb.EventStream(input(sse)), null, "m", null, null));
        ok(streamed.contains("好") && streamed.contains("[DONE]"));

        // A second plan item's thought is appended (id changes).
        String two = "event: plan_item\ndata: {\"id\":\"pi_1\",\"thought\":\"第一段\"}\n\n"
                + "event: plan_item\ndata: {\"id\":\"pi_2\",\"thought\":\"第二段\"}\n\n"
                + "event: done\ndata: {}\n\n";
        JSONObject r2 = TraeStream.aggregate(new TraeWeb.EventStream(input(two)), null, "m", null, null);
        ok("第一段第二段".equals(r2.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")));

        // EOF without a done frame still terminalises the turn.
        String noDone = "event: plan_item\ndata: {\"id\":\"pi_1\",\"thought\":\"hi\"}\n\n";
        JSONObject r3 = TraeStream.aggregate(new TraeWeb.EventStream(input(noDone)), null, "m", null, null);
        ok("hi".equals(r3.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")));

        System.out.println("TraeWebOfflineTest OK");
    }
}
