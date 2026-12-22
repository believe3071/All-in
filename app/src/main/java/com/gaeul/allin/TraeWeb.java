package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Trae CN web (www.trae.cn /api/remote/v1) SOLO agent chat.
 *
 * The web client is NOT the desktop llm_utils_chat contract: it creates a chat
 * session (createSessionAndSendMessage), then streams SSE task events from
 * /chat_sessions/{id}/events?reply_to_message_id=.  This class builds that
 * request and converts the task-event stream into the classic Trae SSE frames
 * the existing TraeStream.Decoder already understands.
 */
public final class TraeWeb {
    static final String ORIGIN = "https://www.trae.cn";
    static final String CLIENT_VERSION = "1.0.0.784";
    private static final String PLUGIN_CONTEXT =
            "{\"version\":1,\"product_name\":\"web\",\"package_type\":\"prod\",\"client_version\":\"" + CLIENT_VERSION + "\"}";

    private TraeWeb() {}

    static Map<String, String> headers(JSONObject account) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Cloud-IDE-JWT " + account.optString("token", ""));
        h.put("X-Trae-Client-Type", "web");
        h.put("X-Trae-User-Timezone", "Asia/Shanghai");
        h.put("X-Preferenced-Language", "en");
        h.put("X-Trae-Plugin-Context", PLUGIN_CONTEXT);
        h.put("Content-Type", "application/json");
        return h;
    }

    /** Last user-visible text of an OpenAI-style content field. */
    static String textOf(Object content) {
        if (content == null || content == JSONObject.NULL) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray a = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                Object p = a.opt(i);
                if (p instanceof JSONObject) {
                    JSONObject o = (JSONObject) p;
                    String t = o.optString("text", "");
                    if (t.isEmpty()) t = o.optString("content", "");
                    if (!t.isEmpty()) { if (sb.length() > 0) sb.append('\n'); sb.append(t); }
                } else if (p instanceof String) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append((String) p);
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    /** The web query is one text blob: a single user turn is passed through unchanged. */
    static String queryText(JSONObject payload) {
        JSONArray msgs = payload.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return "";
        if (msgs.length() == 1) return textOf(msgs.optJSONObject(0) == null ? "" : msgs.optJSONObject(0).opt("content"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String t = textOf(m.opt("content"));
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append('[').append(m.optString("role", "")).append("]\n").append(t);
        }
        return sb.toString();
    }

    private static String webId(JSONObject account) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("trae-cn-web\0" + account.optString("uid", "") + "\0" + account.optString("deviceId", ""))
                    .getBytes(StandardCharsets.UTF_8));
            BigInteger n = new BigInteger(1, d).mod(new BigInteger("10000000000000000000"));
            return n.toString();
        } catch (Exception e) {
            return "0";
        }
    }

    static String commonParams(JSONObject account) {
        String uid = account.optString("uid", "");
        JSONObject c = new JSONObject()
                .put("language", "en-us").put("app_language", "en").put("quality", "stable")
                .put("app_version", CLIENT_VERSION)
                .put("web_id", webId(account))
                .put("biz_user_id", uid).put("user_unique_id", uid)
                .put("scope", "marscode").put("tenant", "marscode")
                .put("region", "CN").put("aiRegion", "CN").put("tenant_name", "")
                .put("old_uid", uid).put("new_uid", uid)
                .put("solo_chat_mode", "code").put("is_privacy_mode", 0).put("privacy_mode", "off")
                .put("user_identity", "Free").put("is_freshman", "1");
        return c.toString();
    }

    /** The body captured from the web client's createSessionAndSendMessage call. */
    static JSONObject createBody(JSONObject payload, JSONObject account) throws Exception {
        JSONObject part = new JSONObject().put("type", "text")
                .put("data", new JSONObject().put("content", queryText(payload)));
        JSONArray query = new JSONArray().put(part);
        JSONObject initial = new JSONObject()
                .put("chat_session_id", "")
                .put("content", new JSONArray())
                .put("query", query.toString())
                .put("model_name", "")
                .put("agent_type", "solo_agent_remote")
                .put("agent_id", "solo_agent_remote")
                .put("model_selection_strategy", "auto")
                .put("common_params", commonParams(account));
        return new JSONObject()
                .put("mode", "code")
                .put("initial_message", initial)
                .put("env", "remote")
                .put("auto_create_project", false)
                .put("origin", "web")
                .put("__hit_shared_artifact_and_workroom", true)
                .put("__hit_my_space", true);
    }

    /**
     * Turns the web task-event SSE into classic Trae frames the existing decoder reads:
     * plan_item.thought (cumulative) -> "output" content deltas; token_usage -> usage;
     * done/message_result -> terminal "done".
     */
    static final class EventStream extends InputStream {
        private final BufferedReader reader;
        private final Map<String, String> thought = new HashMap<>();
        private final Map<String, String> reason = new HashMap<>();
        private JSONObject usage;
        private boolean ended;
        private byte[] buf = new byte[0];
        private int off;
        private boolean sawDone;

        EventStream(InputStream in) {
            this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        private void emitDelta(String text, boolean reasoning) {
            if (text.isEmpty()) return;
            JSONObject d = new JSONObject().put(reasoning ? "reasoning_content" : "content", text);
            byte[] add = ("event: output\ndata: " + d.toString() + "\n\n").getBytes(StandardCharsets.UTF_8);
            if (off < buf.length && buf.length - off > 0) {
                byte[] combined = new byte[buf.length - off + add.length];
                System.arraycopy(buf, off, combined, 0, buf.length - off);
                System.arraycopy(add, 0, combined, buf.length - off, add.length);
                buf = combined; off = 0;
            } else {
                buf = add; off = 0;
            }
        }

        private void emitDone() {
            JSONObject d = new JSONObject().put("finish_reason", "stop");
            if (usage != null) d.put("usage", usage);
            byte[] add = ("event: done\ndata: " + d.toString() + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            byte[] combined = new byte[buf.length - off + add.length];
            System.arraycopy(buf, off, combined, 0, buf.length - off);
            System.arraycopy(add, 0, combined, buf.length - off, add.length);
            buf = combined; off = 0;
        }

        private void fill() throws IOException {
            while (off >= buf.length && !ended) {
                String event = "";
                StringBuilder data = null;
                String line;
                boolean complete = false;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) { complete = true; break; }
                    if (line.startsWith(":")) continue;
                    int c = line.indexOf(':');
                    String key = c < 0 ? line : line.substring(0, c);
                    String value = c < 0 ? "" : line.substring(c + 1);
                    if (value.startsWith(" ")) value = value.substring(1);
                    if ("event".equals(key)) event = value;
                    else if ("data".equals(key)) { if (data == null) data = new StringBuilder(value); else data.append('\n').append(value); }
                }
                if (line == null && !complete) {
                    // EOF without a terminal frame: close out what we have.
                    if (!sawDone) { sawDone = true; emitDone(); }
                    ended = true;
                    break;
                }
                if (data == null) continue;
                String ev = event.replaceAll("[^A-Za-z0-9]+", "_").toLowerCase(Locale.ROOT);
                JSONObject d;
                try { d = new JSONObject(data.toString()); } catch (Exception bad) { continue; }
                if ("plan_item".equals(ev)) {
                    String id = d.optString("id", "");
                    String t = d.optString("thought", "");
                    String prev = thought.containsKey(id) ? thought.get(id) : "";
                    if (t.startsWith(prev)) { emitDelta(t.substring(prev.length()), false); thought.put(id, t); }
                    else if (!t.equals(prev)) { emitDelta(t, false); thought.put(id, t); }
                    String r = d.optString("reasoning_content", "");
                    String prevR = reason.containsKey(id) ? reason.get(id) : "";
                    if (r.startsWith(prevR)) { emitDelta(r.substring(prevR.length()), true); reason.put(id, r); }
                    else if (!r.equals(prevR)) { emitDelta(r, true); reason.put(id, r); }
                } else if ("token_usage".equals(ev)) {
                    JSONObject u = new JSONObject();
                    for (String k : new String[]{"prompt_tokens", "completion_tokens", "total_tokens", "reasoning_tokens"}) {
                        if (d.has(k) && d.opt(k) instanceof Number) u.put(k, d.opt(k));
                    }
                    if (u.has("prompt_tokens") || u.has("completion_tokens")) usage = u;
                } else if ("done".equals(ev)) {
                    if (!sawDone) { sawDone = true; emitDone(); }
                } else if ("message_result".equals(ev)) {
                    String rt = d.optString("result_type", "");
                    if (!rt.isEmpty() && !"completed".equals(rt) && !sawDone) {
                        // Treat a non-completed terminal result as end-of-turn.
                        sawDone = true; emitDone();
                    }
                }
                if (sawDone) ended = true;
            }
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1]; int n = read(one, 0, 1); return n < 0 ? -1 : one[0] & 255;
        }

        @Override public int read(byte[] b, int o, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (o < 0 || len < 0 || o > b.length - len) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;
            fill();
            if (off >= buf.length) return -1;
            int n = Math.min(len, buf.length - off);
            System.arraycopy(buf, off, b, o, n); off += n; return n;
        }

        @Override public void close() throws IOException { reader.close(); }
    }
}
