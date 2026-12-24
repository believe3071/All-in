package com.gaeul.allin;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/**
 * 连接本进程 WebView 的 DevTools socket（需先 setWebContentsDebuggingEnabled(true)），
 * 通过 CDP Input.dispatchMouseEvent 发送内核级真实鼠标事件（pointerType=mouse、isTrusted=true）。
 * 坐标单位为页面 CSS 像素（相对视口），与 getBoundingClientRect() 一致。
 */
final class DoubaoWorkCdp {
    private LocalSocket socket;
    private InputStream in;
    private OutputStream out;
    private int nextId = 1;
    private final Random random = new Random();

    private static void log(String s) {
        try { android.util.Log.d("AllInDoubao", s); } catch (Throwable ignored) { }
    }

    private LocalSocket openSocket(int pid) throws Exception {
        LocalSocket s = new LocalSocket();
        s.connect(new LocalSocketAddress("webview_devtools_remote_" + pid, LocalSocketAddress.Namespace.ABSTRACT));
        return s;
    }

    synchronized boolean ensureConnected(int pid) {
        if (socket != null && socket.isConnected()) return true;
        close();
        LocalSocket probe = null;
        try {
            probe = openSocket(pid);
            probe.setSoTimeout(4000);
            OutputStream po = probe.getOutputStream();
            po.write("GET /json/list HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            po.flush();
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            try {
                while (true) {
                    int n = probe.getInputStream().read(buf);
                    if (n < 0) break;
                    raw.write(buf, 0, n);
                    if (raw.size() > 512 * 1024) break;
                }
            } catch (SocketTimeoutException ignored) { }
            String http = raw.toString("UTF-8");
            int a = http.indexOf('['), b = http.lastIndexOf(']');
            if (a < 0 || b <= a) { log("CDP /json bad resp " + http.length()); return false; }
            JSONArray arr = new JSONArray(http.substring(a, b + 1));
            String wsPath = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || !"page".equals(o.optString("type"))) continue;
                if (!o.optString("url").startsWith("https://www.doubao.com")) continue;
                String ws = o.optString("webSocketDebuggerUrl", "");
                int idx = ws.indexOf("/devtools/");
                wsPath = idx >= 0 ? ws.substring(idx) : ("/devtools/page/" + o.optString("id"));
                break;
            }
            if (wsPath == null) { log("CDP no doubao page target, count=" + arr.length()); return false; }

            socket = openSocket(pid);
            socket.setSoTimeout(10000);
            in = socket.getInputStream();
            out = socket.getOutputStream();
            byte[] keyBytes = new byte[16];
            random.nextBytes(keyBytes);
            String key = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP);
            String req = "GET " + wsPath + " HTTP/1.1\r\nHost: localhost\r\nUpgrade: WebSocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            ByteArrayOutputStream hdr = new ByteArrayOutputStream();
            while (hdr.size() < 8192) {
                int ch = in.read();
                if (ch < 0) break;
                hdr.write(ch);
                if (ch == '\n') {
                    byte[] h = hdr.toByteArray();
                    int n = h.length;
                    if (n >= 4 && h[n - 2] == '\r' && h[n - 3] == '\n' && h[n - 4] == '\r') break;
                }
            }
            String head = hdr.toString("US-ASCII");
            if (!head.contains(" 101")) {
                log("CDP ws upgrade fail: " + head.replaceAll("\\s+", " ").substring(0, Math.min(90, head.replaceAll("\\s+", " ").length())));
                close();
                return false;
            }
            log("CDP connected " + wsPath);
            return true;
        } catch (Throwable t) {
            log("CDP connect err " + t.getClass().getSimpleName() + ": " + t.getMessage());
            close();
            return false;
        } finally {
            if (probe != null) try { probe.close(); } catch (Throwable ignored) { }
        }
    }

    private boolean call(String method, JSONObject params) {
        try {
            int id = nextId++;
            JSONObject req = new JSONObject().put("id", id).put("method", method);
            if (params != null) req.put("params", params);
            sendFrame(1, req.toString().getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 16; i++) {
                String msg = readMessage();
                if (msg == null) { close(); return false; }
                JSONObject obj;
                try { obj = new JSONObject(msg); } catch (Throwable ignored) { continue; }
                if (obj.optInt("id", -1) == id) return true;
            }
            return false;
        } catch (Throwable t) {
            close();
            return false;
        }
    }

    synchronized boolean mouseClick(double cssX, double cssY) {
        if (!(cssX > 0) || !(cssY > 0) || cssX > 5000 || cssY > 20000) return false;
        boolean ok = true;
        double[][] path = {{-48, -22}, {-22, -10}, {0, 0}};
        for (double[] p : path) {
            JSONObject move = new JSONObject().put("type", "mouseMoved").put("x", cssX + p[0]).put("y", cssY + p[1]);
            ok = call("Input.dispatchMouseEvent", move) && ok;
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        JSONObject press = new JSONObject().put("type", "mousePressed").put("x", cssX).put("y", cssY)
                .put("button", "left").put("buttons", 1).put("clickCount", 1);
        ok = call("Input.dispatchMouseEvent", press) && ok;
        try { Thread.sleep(90); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        JSONObject release = new JSONObject().put("type", "mouseReleased").put("x", cssX).put("y", cssY)
                .put("button", "left").put("buttons", 0).put("clickCount", 1);
        ok = call("Input.dispatchMouseEvent", release) && ok;
        log("CDP mouseClick at " + cssX + "," + cssY + " ok=" + ok);
        return ok;
    }

    private void sendFrame(int opcode, byte[] payload) throws Exception {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode);
        int len = payload.length;
        if (len < 126) f.write(0x80 | len);
        else if (len < 65536) { f.write(0x80 | 126); f.write((len >> 8) & 0xff); f.write(len & 0xff); }
        else {
            f.write(0x80 | 127);
            long l = len;
            for (int i = 7; i >= 0; i--) f.write((int) ((l >> (8 * i)) & 0xff));
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        f.write(mask);
        for (int i = 0; i < payload.length; i++) f.write(payload[i] ^ mask[i % 4]);
        out.write(f.toByteArray());
        out.flush();
    }

    private String readMessage() {
        try {
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            boolean fin = false;
            int firstOp = -1;
            while (!fin) {
                int b0 = in.read(), b1 = in.read();
                if (b0 < 0 || b1 < 0) return null;
                fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0f;
                if (firstOp < 0) firstOp = op;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) { int a = in.read(), b = in.read(); if (a < 0 || b < 0) return null; len = (a << 8) | b; }
                else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) { int v = in.read(); if (v < 0) return null; len = (len << 8) | v; } }
                if (len < 0 || len > 8 * 1024 * 1024) return null;
                byte[] m = null;
                if (masked) { m = new byte[4]; readFully(m, 0, 4); }
                byte[] data = new byte[(int) len];
                readFully(data, 0, data.length);
                if (masked) for (int i = 0; i < data.length; i++) data[i] ^= m[i % 4];
                if (op == 8) return null;
                if (op == 9) { sendFrame(10, data); continue; }
                if (op == 10) continue;
                msg.write(data);
            }
            return new String(msg.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private void readFully(byte[] dst, int off, int len) throws Exception {
        int pos = off, end = off + len;
        while (pos < end) { int n = in.read(dst, pos, end - pos); if (n < 0) throw new java.io.EOFException(); pos += n; }
    }

    synchronized void close() {
        if (socket != null) {
            try { socket.close(); } catch (Throwable ignored) { }
            socket = null; in = null; out = null;
        }
    }
}
