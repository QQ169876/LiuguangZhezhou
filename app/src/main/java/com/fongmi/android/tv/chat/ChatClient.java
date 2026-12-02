package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.ui.activity.PlaybackActivity;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

import org.greenrobot.eventbus.EventBus;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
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
    /** 后台补拉标记：服务端 history 不回显请求游标，客户端按房间记一下本次是否为补拉 */
    private final Map<String, Boolean> syncPulls = new HashMap<>();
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
        if (running && ws != null) return;
        running = true;
        connect();
    }

    /**
     * 页面回到前台 / 网络恢复时调用：断连中立即重连（不等退避计时），
     * 已连接则只检查设置是否变化（幂等，不会反复断线）。
     */
    public void ensureConnected() {
        if (!running) running = true;
        if (ws == null) {
            main.removeCallbacks(reconnect);
            connect();
        } else {
            checkSettings();
        }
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

    /** 当前应订阅的频道：当前频道 + 已加入列表，去重。设置同步只带 chat_channel 时也能 join。 */
    public static List<String> joinedChannels() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        String cur = ChatConfig.channel();
        if (!TextUtils.isEmpty(cur)) set.add(cur);
        for (String ch : ChatConfig.channels()) if (!TextUtils.isEmpty(ch)) set.add(ch);
        return new ArrayList<>(set);
    }

    /** 当前应连接的设置签名：服务器地址 + 应订阅频道 */
    private static String currentSig() {
        StringBuilder sb = new StringBuilder(ChatConfig.wsUrl());
        for (String ch : joinedChannels()) sb.append('|').append(ch);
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
        DebugLog.d("Chat", "WS 连接 " + target);
        Request req = new Request.Builder().url(target).build();
        ws = http.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                retry = 0;
                ChatEvent.connected();
                DebugLog.d("Chat", "WS 已连接，频道数=" + joinedChannels().size());
                joinRooms();
                // 断连/进程被杀期间服务端不会重播消息，连上后主动补拉每个频道最新一页
                refreshAll();
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                handle(text);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                DebugLog.d("Chat", "WS 已关闭 code=" + code + " " + reason);
                scheduleReconnect();
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                DebugLog.d("Chat", "WS 失败 " + t);
                scheduleReconnect();
            }
        });
    }

    /**
     * 连接恢复后补拉各频道最新一页：服务端只广播在线消息，不重播历史，
     * 这一步补齐断连期间漏掉的记录（落库 REPLACE 去重，页面在前台会同步刷新）。
     */
    public void refreshAll() {
        for (String ch : joinedChannels()) pull(ch, 0, true);
    }

    private void scheduleReconnect() {
        ws = null;
        ChatEvent.disconnected();
        if (!running) return;
        main.removeCallbacks(reconnect);
        long delay = Math.min(30000L, 1000L << Math.min(retry++, 5));
        DebugLog.d("Chat", "WS 将在 " + delay + "ms 后重连");
        main.postDelayed(reconnect, delay);
    }

    private void joinRooms() {
        try {
            List<String> chs = joinedChannels();
            if (chs.isEmpty()) return;
            JSONObject o = new JSONObject();
            o.put("t", "join");
            JSONArray rooms = new JSONArray();
            for (String ch : chs) rooms.put(ChatCrypto.room(ch));
            o.put("rooms", rooms);
            send(o);
            DebugLog.d("Chat", "WS join 房间数=" + chs.size());
        } catch (Exception e) {
            DebugLog.d("Chat", "WS join 异常 " + e);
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
        pull(channel, before, false);
    }

    private void pull(String channel, long before, boolean sync) {
        try {
            String room = ChatCrypto.room(channel);
            if (sync) synchronized (syncPulls) {
                syncPulls.put(room, Boolean.TRUE);
            }
            JSONObject o = new JSONObject();
            o.put("t", "pull");
            o.put("room", room);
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
        if (channel == null) {
            DebugLog.d("Chat", "丢弃实时消息：房间不在本机频道列表 room=" + room);
            return;
        }
        ChatConfig.addChannel(channel); // 频道由同步/分享带过来时顺手补进已加入列表
        ChatMessage m = toMessage(j, channel);
        ChatDatabase.get().dao().insert(m);
        DebugLog.d("Chat", "实时消息到达 id=" + m.id + " kind=" + m.kind + " ch=" + channel);
        ChatEvent.message(m);
        // 全局即时提醒：不依赖任何页面订阅 EventBus，像微信一样在任何界面都能看到
        App.post(() -> notifyGlobal(m));
        // 自动播放语音分场景：平时（交流页 / 首页等）用原开关，全屏播放画面用「全屏播放时」开关。
        // 两个开关相互独立、默认都关，老用户升级后行为不变；手动点开语音不受限制。
        boolean full = inFullscreenPlayback();
        boolean allow = full ? ChatConfig.autoPlayVoiceFullscreen() : ChatConfig.autoPlayVoice();
        if (allow && "voice".equals(m.kind)) {
            DebugLog.d("Chat", "自动播放语音（" + (full ? "全屏播放" : "平时") + "）id=" + m.id);
            ChatVoicePlayer.get().play(m);
        }
    }

    /**
     * 是否正处于「全屏播放画面」：前台必须是播放页（PlaybackActivity 子类，TV/手机的点播、直播、投屏都算），
     * 且窗口处于全屏。TV 端 Util.isFullscreen 恒为 true（电视本来就是全屏看片）；
     * 手机端只有播放器真正进全屏（hideSystemUI 加了 FLAG_FULLSCREEN）才算，竖屏详情页仍归「平时」。
     */
    private static boolean inFullscreenPlayback() {
        Activity top = App.activity();
        return top instanceof PlaybackActivity && Util.isFullscreen(top);
    }

    /**
     * 微信式提醒：交流页在前台时完全静默（不响铃、不弹通知、不弹浮层、不计未读）；
     * 交流页在后台或压根没打开时，才响提示音 + 弹系统通知。
     * 另有「全屏播放时新消息静音」（默认开）：看片全屏时只静掉提示音，通知横幅 / 浮层 / 未读角标照常，
     * 既不打断观影也不漏消息。新消息在任何页面即时可见；交流页本身会实时追加列表，不再重复弹浮层打扰。
     */
    private void notifyGlobal(ChatMessage m) {
        try {
            Activity top = App.activity();
            // 交流页和交流设置页都算「交流界面在前台」，一律静默
            if (top instanceof ChatActivity || top instanceof ChatSettingActivity) return;
            // 首页交流图标未读角标：只要不在交流页，收到实时消息就累计（与浮层/通知开关无关，
            // 仅作提醒，不要求逐条已读）。自己发的消息服务端不回传，不会误计。
            ChatConfig.addUnread();
            ChatEvent.unread();
            String summary = summary(m);
            ChatOverlay.get().show((m.channel == null ? "" : m.channel + "：") + summary);
            boolean muted = inFullscreenPlayback() && ChatConfig.muteFullscreen();
            if (ChatConfig.msgTone() && !muted) Notify.playChatTone();
            else if (muted) DebugLog.d("Chat", "全屏播放中，新消息提示音已静音 id=" + m.id);
            if (ChatConfig.notifyOnPlay()) Notify.showChat("交流 · " + m.channel, summary);
        } catch (Throwable t) {
            DebugLog.d("Chat", "全局提醒异常 " + t);
        }
    }

    /** 通知/浮层只放摘要，不放附件内容 */
    private static String summary(ChatMessage m) {
        try {
            JSONObject j = new JSONObject(m.getPlain());
            String title = j.optString("title");
            if (!TextUtils.isEmpty(title)) return "[分享] " + title;
            String text = j.optString("text");
            if (!TextUtils.isEmpty(text)) return text;
        } catch (Exception ignored) {
        }
        if ("voice".equals(m.kind)) return "[语音]";
        if ("file".equals(m.kind)) return "[附件] " + (m.fileName == null ? "" : m.fileName);
        return "[新消息]";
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
        boolean sync;
        synchronized (syncPulls) {
            sync = syncPulls.remove(room) != null;
        }
        ChatEvent.history(room, list, o.optBoolean("hasMore"), sync);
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
        for (String ch : joinedChannels()) {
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
                if (!r.isSuccessful() || r.body() == null) {
                    String code = "";
                    try {
                        if (r.body() != null) code = new JSONObject(r.body().string()).optString("code");
                    } catch (Exception ignored) {
                    }
                    DebugLog.d("Chat", "附件下载失败 http=" + r.code() + " code=" + code + " id=" + fileId);
                    return false;
                }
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
            DebugLog.d("Chat", "附件下载异常 " + e + " id=" + fileId);
            if (dest.exists()) dest.delete(); // 不留半截文件，避免下次误判为有效缓存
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
                if (r.body() == null) {
                    com.fongmi.android.tv.utils.DebugLog.d("Chat", "上传 HTTP=" + r.code() + " 空响应体");
                    return result;
                }
                JSONObject j = new JSONObject(r.body().string());
                result.ok = j.optBoolean("ok");
                result.code = j.optString("code");
                result.limit = j.optLong("limit");
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "上传 HTTP=" + r.code() + " ok=" + result.ok + " code=" + result.code);
            }
        } catch (Exception e) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "上传异常：" + e);
            // 异常不能吞成 code=null，否则 UI 会误报「可能超过限额」（2026-12-02 语音失败根因）
            result.code = "EXCEPTION";
        }
        return result;
    }
}
