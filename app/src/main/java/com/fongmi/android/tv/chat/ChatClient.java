package com.fongmi.android.tv.chat;

import android.os.Handler;
import android.os.Looper;

import org.greenrobot.eventbus.EventBus;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;


import org.json.JSONArray;
import org.json.JSONObject;

/** WSS 中继客户端：连接、重连、收发、分页、附件。 */
public class ChatClient {

    private static final ChatClient INSTANCE = new ChatClient();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .build();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Integer> limits = new HashMap<>();
    private long maxBytes = 1L << 30;
    private WebSocket ws;
    private String url;
    private boolean running;
    private int retry;
    /** 当前连接所依据的交流设置签名（服务器地址 + 已加入频道），用于同步落地后判断是否要重连 */
    private volatile String settingSig = "";
    private final Runnable reconnect = () -> {
        if (running) connect();
    };

    public static ChatClient get() {
        return INSTANCE;
    }

    public Map<String, Integer> limits() {
        return limits;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public boolean connected() {
        return ws != null;
    }

    public void start() {
        running = true;
        connect();
    }

    public void stop() {
        running = false;
        main.removeCallbacks(reconnect);
        if (ws != null) {
            ws.close(1000, "bye");
            ws = null;
        }
    }

    public void restart() {
        stop();
        start();
    }

    /** 当前应连接的设置签名：服务器地址 + 已加入频道列表 */
    private static String currentSig() {
        StringBuilder sb = new StringBuilder(ChatConfig.wsUrl());
        for (String ch : ChatConfig.channels()) sb.append('|').append(ch);
        return sb.toString();
    }

    /**
     * 交流设置经局域网推送 / WebDAV 同步落地后调用：若服务器地址或频道相对当前连接变了，
     * 才重连一次；没变则什么都不做（幂等，播放同步每半分钟触发也不会反复断线）。
     * 频道列表变化也要重连 —— joinRooms 只在 onOpen 时执行。
     */
    public void checkSettings() {
        String now = currentSig();
        if (!running || now.equals(settingSig)) return;
        restart();
    }

    private void connect() {
        String target = ChatConfig.wsUrl();
        if (target.isEmpty()) return;
        url = target;
        settingSig = currentSig();
        Request req = new Request.Builder().url(target).build();
        ws = http.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                retry = 0;
                ChatEvent.connected();
                joinRooms();
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                handle(text);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                scheduleReconnect();
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                scheduleReconnect();
            }
        });
    }

    private void scheduleReconnect() {
        ws = null;
        ChatEvent.disconnected();
        if (!running) return;
        main.removeCallbacks(reconnect);
        long delay = Math.min(30000L, 1000L << Math.min(retry++, 5));
        main.postDelayed(reconnect, delay);
    }

    private void joinRooms() {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "join");
            JSONArray rooms = new JSONArray();
            for (String ch : ChatConfig.channels()) rooms.put(ChatCrypto.room(ch));
            o.put("rooms", rooms);
            send(o);
        } catch (Exception ignored) {
        }
    }

    public void join(String channel) {
        ChatConfig.addChannel(channel);
        try {
            JSONObject o = new JSONObject();
            o.put("t", "join");
            JSONArray rooms = new JSONArray();
            rooms.put(ChatCrypto.room(channel));
            o.put("rooms", rooms);
            send(o);
        } catch (Exception ignored) {
        }
    }

    public void leave(String channel) {
        ChatConfig.removeChannel(channel);
        try {
            JSONObject o = new JSONObject();
            o.put("t", "leave");
            o.put("room", ChatCrypto.room(channel));
            send(o);
        } catch (Exception ignored) {
        }
    }

    /** 拉取某频道历史（每页20条），before = 上一页最小 seq */
    public void pull(String channel, long before) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "pull");
            o.put("room", ChatCrypto.room(channel));
            o.put("before", before);
            o.put("limit", 20);
            send(o);
        } catch (Exception ignored) {
        }
    }

    /** 发送文字/分享卡片。payload 为 JSON 字符串，整体加密 */
    public void sendMessage(String channel, String kind, String payload, ChatLimits.FileInfo file) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "msg");
            o.put("room", ChatCrypto.room(channel));
            o.put("id", UUID.randomUUID().toString().replace("-", ""));
            o.put("kind", kind);
            o.put("ct", ChatCrypto.encrypt(channel, payload));
            if (file != null) {
                JSONObject f = new JSONObject();
                f.put("id", file.id);
                f.put("name", file.name);
                f.put("cat", file.cat);
                f.put("size", file.size);
                o.put("file", f);
            }
            send(o);
        } catch (Exception ignored) {
        }
    }

    private synchronized void send(JSONObject o) {
        if (ws != null) ws.send(o.toString());
    }

    private void handle(String text) {
        try {
            JSONObject o = new JSONObject(text);
            String t = o.optString("t");
            if ("config".equals(t)) {
                JSONObject l = o.optJSONObject("limits");
                if (l != null) {
                    limits.clear();
                    java.util.Iterator<String> keys = l.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        limits.put(k, l.getInt(k));
                    }
                }
                maxBytes = o.optLong("maxBytes", maxBytes);
                ChatEvent.config();
            } else if ("msg".equals(t)) {
                onRemote(o.optJSONObject("msg"));
            } else if ("ack".equals(t)) {
                ChatEvent.ack(o.optString("id"));
            } else if ("history".equals(t)) {
                onHistory(o);
            } else if ("error".equals(t)) {
                ChatEvent.error(o.optString("code"), o.optString("msg"));
            }
        } catch (Exception ignored) {
        }
    }

    private void onRemote(JSONObject j) {
        if (j == null) return;
        String room = j.optString("room");
        String channel = channelOfRoom(room);
        if (channel == null) return;
        ChatMessage m = toMessage(j, channel);
        ChatDatabase.get().dao().insert(m);
        ChatEvent.message(m);
        // 自动播放语音：开关打开时，任何页面收到别人的新语音都自动播（含播放页浮层）
        if (ChatConfig.autoPlayVoice() && "voice".equals(m.kind)) ChatVoicePlayer.get().play(m);
    }

    private void onHistory(JSONObject o) {
        String room = o.optString("room");
        String channel = channelOfRoom(room);
        if (channel == null) return;
        JSONArray items = o.optJSONArray("items");
        List<ChatMessage> list = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject j = items.optJSONObject(i);
                if (j != null) list.add(toMessage(j, channel));
            }
        }
        if (!list.isEmpty()) ChatDatabase.get().dao().insert(list);
        ChatEvent.history(room, list, o.optBoolean("hasMore"));
    }

    private ChatMessage toMessage(JSONObject j, String channel) {
        ChatMessage m = ChatMessage.create();
        m.id = j.optString("id");
        m.room = j.optString("room");
        m.channel = channel;
        m.seq = j.optLong("seq");
        m.ts = j.optLong("ts");
        m.kind = j.optString("kind", "text");
        m.cipher = j.optString("ct");
        m.mine = false;
        JSONObject f = j.optJSONObject("file");
        if (f != null) {
            m.fileId = f.optString("id");
            m.fileName = f.optString("name");
            m.fileCat = f.optString("cat");
            m.fileSize = f.optLong("size");
        }
        return m;
    }

    private String channelOfRoom(String room) {
        for (String ch : ChatConfig.channels()) {
            if (ChatCrypto.room(ch).equals(room)) return ch;
        }
        return null;
    }

    // ---------- 附件 ----------

    /** 上传前的分类限额（字节），未连接时用默认值 */
    public int limitOf(String cat) {
        Integer v = limits.get(cat);
        if (v == null) {
            switch (cat) {
                case "media": return 20 * 1024 * 1024;
                case "doc": return 5 * 1024 * 1024;
                case "apk": return 120 * 1024 * 1024;
                case "zip": return 20 * 1024 * 1024;
                default: return 10 * 1024 * 1024;
            }
        }
        return v;
    }

    /** 下载附件到指定文件，返回是否成功 */
    public boolean download(final String channel, final String fileId, final File dest) {
        try {
            String u = ChatConfig.httpBase() + "/down?room=" + ChatCrypto.room(channel) + "&id=" + fileId;
            Request req = new Request.Builder().url(u).build();
            try (Response r = http.newCall(req).execute()) {
                if (!r.isSuccessful() || r.body() == null) return false;
                InputStream in = r.body().byteStream();
                FileOutputStream out = new FileOutputStream(dest);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.close();
                in.close();
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    public static class UploadResult {
        public boolean ok;
        public String code;
        public long limit;
    }

    public UploadResult uploadChecked(final String channel, final ChatLimits.FileInfo file, final byte[] cipherBytes) {
        UploadResult result = new UploadResult();
        try {
            String u = ChatConfig.httpBase() + "/up?room=" + ChatCrypto.room(channel)
                    + "&id=" + file.id + "&name=" + java.net.URLEncoder.encode(file.name, "UTF-8")
                    + "&cat=" + file.cat + "&size=" + cipherBytes.length + "&magic=" + file.magic;
            Request req = new Request.Builder().url(u)
                    .post(RequestBody.create(cipherBytes, MediaType.parse("application/octet-stream"))).build();
            try (Response r = http.newCall(req).execute()) {
                if (r.body() == null) return result;
                JSONObject j = new JSONObject(r.body().string());
                result.ok = j.optBoolean("ok");
                result.code = j.optString("code");
                result.limit = j.optLong("limit");
            }
        } catch (Exception ignored) {
        }
        return result;
    }
}
