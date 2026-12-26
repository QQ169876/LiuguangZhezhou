package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.Updater;
import com.fongmi.android.tv.ui.activity.PlaybackActivity;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;
import com.fongmi.android.tv.setting.LowSpec;

import org.greenrobot.eventbus.EventBus;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

    /**
     * WS 心跳间隔（马先生 12-16：老投影长连接保活差，放宽超时）。
     * API<=23 的老设备（如 MStar VMAI M200 / Android 6.0）网络栈待机回包慢，
     * 25 秒没 pong 就被 OkHttp 判死、频繁重连；放宽到 45 秒。新设备保持 25 秒不变。
     * ⚠️ 必须声明在 INSTANCE 之前：INSTANCE 构造时会初始化 http 并读本值，
     * 放后面会因静态初始化顺序读到默认 0 → OkHttp 不发 ping、心跳全关（审查实证）。
     */
    private static final int PING_SECONDS = android.os.Build.VERSION.SDK_INT <= 23 ? 45 : 25;
    private static final ChatClient INSTANCE = new ChatClient();
    /** WS 专用：长连接不能设读超时，靠 pingInterval 保活 */
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(android.os.Build.VERSION.SDK_INT <= 23 ? 25 : 15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(PING_SECONDS, TimeUnit.SECONDS)
            .build();
    /**
     * 普通 HTTP（附件上传 / 下载）专用，必须与 WS 分开。
     * 以前共用一个 client，readTimeout(0)（无限读）让「服务端半开连接 / 响应体不结束」的下载
     * 永久卡在 in.read()，chat-voice 线程挂死、自动播放语音再也不响，日志只停在「尝试下载」。
     * 这里给有限读超时 + 整调用超时，网络卡住最多等一会儿就失败返回，不会拖死播放链路。
     */
    private final OkHttpClient fileHttp = http.newBuilder()
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build();
    /**
     * 附件上传专用，超时口径必须与下载分开。语音只有 2MB，但普通附件最大 120MB（APK），
     * 慢网络下传完 + 等服务端落盘可能远超 45 秒；若把上传也套进下载的 callTimeout(45s)，
     * 大附件会被硬生生掐断、报成「上传异常」，属于上一轮修下载卡死时带出来的回归。
     * 这里给足总时长，同时保留读超时：服务端彻底不回响应也不会让发送线程永久挂住。
     */
    private final OkHttpClient uploadHttp = http.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(300, TimeUnit.SECONDS)
            .build();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Integer> limits = new HashMap<>();
    private long maxBytes = 1L << 30;
    /** 12-17：服务端要求的交流模块最低客户端版本；低于它交流模块无法正常工作 */
    private static volatile int sMinClientCode = 0;
    private WebSocket ws;
    /** WS 是否已完成握手：newWebSocket() 返回时 ws 就非 null，但此时还没连上，不能算「可发送」 */
    private volatile boolean opened;
    private String url;
    private boolean running;
    private int retry;
    /** 12-17：等服务端 config 帧（含 roomV2 能力）再 join，避免首屏用错房间号格式 */
    private volatile boolean configReady;
    private volatile boolean joinDone;
    /** 当前连接所依据的交流设置签名（服务器地址 + 已加入频道），用于同步落地后判断是否要重连 */
    private volatile String settingSig = "";
    /**
     * 每个房间按发出顺序记录待回包的 pull 请求（WebSocket 单连接保序，服务端顺序处理）。
     * 以前只用一个 boolean 标记「本房间是否有补拉」，多个请求（首屏 / 翻页 / 重连补拉）同时在飞时
     * 会互相顶掉，导致某一批历史被误当成首屏整表替换，看起来就是「对话内容回滚」。
     */
    private static final class PullReq {
        final long before;
        final boolean sync;

        PullReq(long before, boolean sync) {
            this.before = before;
            this.sync = sync;
        }
    }

    private final Map<String, Deque<PullReq>> pendingPulls = new HashMap<>();
    /** 手动清缓存后的短暂屏蔽窗口：在途历史回包不能把刚清空的本地库又填回来 */
    private volatile long dropHistoryUntil = 0;
    /** 按频道清理时只屏蔽该房间的在途回包，别误伤其它频道正在补拉的历史 */
    private final Map<String, Long> dropRoomUntil = new ConcurrentHashMap<>();
    private final Runnable reconnect = () -> {
        if (running) connect();
    };

    /**
     * 配合「清除交流模块缓存」：丢掉所有待配对的历史请求，并在 windowMs 内只屏蔽「配不到请求的旧回包」。
     * 不碰实时消息、不断连接、不改任何设置。清缓存后用户返回交流页会重新 pull，那个请求能配上，
     * 照常返回服务端仍在暂存期内的消息；只有清空前飞出去、已无请求可配的回包才会被丢掉。
     */
    public void dropPendingHistory(long windowMs) {
        synchronized (pendingPulls) {
            pendingPulls.clear();
        }
        dropRoomUntil.clear();
        dropHistoryUntil = SystemClock.elapsedRealtime() + Math.max(0, windowMs);
    }

    /**
     * 按频道清理专用：只丢该房间待配对的历史请求、只屏蔽该房间的在途回包。
     * 其它频道的补拉、实时消息、连接状态都不受影响。
     */
    public void dropPendingHistory(String room, long windowMs) {
        if (TextUtils.isEmpty(room)) return;
        synchronized (pendingPulls) {
            Deque<PullReq> q = pendingPulls.get(room);
            if (q != null) q.clear();
        }
        dropRoomUntil.put(room, SystemClock.elapsedRealtime() + Math.max(0, windowMs));
    }

    public static ChatClient get() {
        return INSTANCE;
    }

    public Map<String, Integer> limits() {
        return limits;
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** 是否真正可以发帧：握手完成且连接还在。断线 / 正在重连时为 false，发送方据此拒绝「假发送」 */
    public boolean connected() {
        return ws != null && opened;
    }

    /**
     * 后台线程专用：语音 / 附件的上传要半秒到一秒，期间很可能正好撞上一次重连窗口。
     * 给连接一点恢复时间，别把已经上传成功的语音当成「未发送」丢掉。
     * 主线程（文字 / 分享）不要调用，会卡 UI。返回等待结束时是否可发。
     */
    public boolean awaitConnected(long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < end) {
            if (connected()) return true;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        boolean ok = connected();
        if (!ok) DebugLog.d("Chat", "等待连接超时，仍未连上");
        return ok;
    }

    public void start() {
        if (!LowSpec.chat()) return;
        if (running && ws != null) return;
        running = true;
        connect();
    }

    /**
     * 页面回到前台 / 网络恢复时调用：断连中立即重连（不等退避计时），
     * 已连接则只检查设置是否变化（幂等，不会反复断线）。
     */
    public void ensureConnected() {
        if (!LowSpec.chat()) return;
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
        synchronized (pendingPulls) {
            pendingPulls.clear();
        }
        opened = false;
        WebSocket cur = ws;
        ws = null; // 先摘掉引用：close 触发的 onClosed 属于「旧连接」，不能再动当前状态
        if (cur != null) {
            try {
                cur.close(1000, "bye");
            } catch (Throwable ignored) {
            }
        }
    }

    public void restart() {
        if (!LowSpec.chat()) { stop(); return; }
        stop();
        start();
    }

    /** 当前应订阅的频道：当前频道 + 已加入列表，去重。频道不随交流设置推送/分享码传递。 */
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
     * 交流设置经「设置分享码 / 局域网推送 / 本地备份恢复」落地后调用：若服务器地址或频道
     * 相对当前连接变了，才重连一次；没变则什么都不做（幂等，播放同步每半分钟触发也不会反复断线）。
     * 按马先生 2026-12-15 定调 B，网盘双向同步只带 chat_server（其余交流设置与系统设置
     * 由 WebDavData.syncExcluded 排除）；chat_server 落地后若地址真变了会在这里重连一次，没变则不动。
     * 频道列表变化也要重连 —— joinRooms 只在 onOpen 时执行。
     */
    public void checkSettings() {
        if (!LowSpec.chat()) return;
        String now = currentSig();
        if (!running || now.equals(settingSig)) return;
        restart();
    }

    /** 证书链类失败：老设备根证书库太旧，不认 WSS 证书（API23 老投影实测），重试一万次结果一样 */
    private static boolean isCertError(Throwable t) {
        if (t == null) return false;
        String s = t.toString();
        return s.contains("CertPathValidatorException") || s.contains("Trust anchor for certification path")
                || (t instanceof javax.net.ssl.SSLHandshakeException && s.contains("certification path"));
    }

    private void connect() {
        if (!LowSpec.chat()) { running = false; return; }
        // 本进程已确认 WSS 证书不被信任：所有入口选择（测速/换地址/退避轮换）都让位给明文兜底，
        // 避免刚切过去又被改回 wss:// 再撞一次墙。
        if (sslUntrusted) {
            int legacy = ChatConfig.legacyServerIndex();
            if (legacy >= 0) ChatConfig.useServer(legacy);
        }
        String target = ChatConfig.wsUrl();
        if (target.isEmpty()) return;
        url = target;
        settingSig = currentSig();
        opened = false; // 握手完成前一律不可发送，避免消息入队后握手失败被悄悄丢掉
        main.removeCallbacks(reconnect); // 已排队的退避重连别再叠一次
        // restart / 网络恢复 / 退避重连可能叠在一起调用 connect()。以前旧连接不摘干净：
        // 它仍会收消息，关闭时又把「当前连接」的 ws/opened 一起清掉，于是刚连上也判成断线——
        // 语音被拦下、历史补拉丢失、页面不刷新（马先生 2026-12-03 网盘日志定位）。
        WebSocket prev = ws;
        ws = null;
        if (prev != null) {
            try { prev.cancel(); } catch (Throwable ignored) { }
        }
        DebugLog.d("Chat", "WS 连接 " + target);
        Request req = new Request.Builder().url(target).build();
        ws = http.newWebSocket(req, new WebSocketListener() {
            /** 只认当前这条连接：旧连接的迟到回调一律忽略，不许改状态、不许再收消息 */
            private boolean stale(WebSocket w) {
                WebSocket cur = ws;
                if (cur != null && cur != w) {
                    DebugLog.d("Chat", "忽略旧连接回调");
                    return true;
                }
                return false;
            }

            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                if (stale(webSocket)) return;
                retry = 0;
                opened = true;
                configReady = false;
                joinDone = false;
                ChatEvent.connected();
                DebugLog.d("Chat", "WS 已连接，频道数=" + joinedChannels().size() + "，等待 config 帧确定房间号格式");
                // 12-17：先等 config 帧（服务端连上即下发，带 roomV2）；老服务端不发 config 时
                // 1.5s 兜底按旧 md5 join，保证兼容不掉线。
                App.post(() -> {
                    if (!opened || joinDone) return;
                    doJoinAfterConfig();
                }, 1500);
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                if (stale(webSocket)) return;
                handle(text);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                DebugLog.d("Chat", "WS 已关闭 code=" + code + " " + reason);
                scheduleReconnect(webSocket, null);
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                DebugLog.d("Chat", "WS 失败 " + t);
                scheduleReconnect(webSocket, t);
            }
        });
    }

    /**
     * 连接恢复后补拉各频道最新一页：服务端只广播在线消息，不重播历史，
     * 这一步补齐断连期间漏掉的记录（落库 REPLACE 去重，页面在前台会同步刷新）。
     */
    public void refreshAll() {
        if (!LowSpec.chat()) return;
        for (String ch : joinedChannels()) pull(ch, 0, true);
    }

    /** 进程内记住「这台设备不信任 WSS 证书链」，后续重连直接走明文兜底，别每次先撞 3 次 WSS 再退避。
     *  只在进程内（不落盘）；明文入口下标由 useServer 落盘，冷启动先沿用不撞墙。
     *  证书修好后的恢复靠 ChatServerProbe 的 https /health 测速：通了才切回 WSS，不永久锁死。 */
    private static volatile boolean sslUntrusted;

    private void scheduleReconnect(WebSocket webSocket, Throwable t) {
        // 主动 stop()（restart / 退出）触发的关闭回调：running 已是 false，绝不能清状态，
        // 否则会把刚建好的新连接一起抹掉，connected() 长时间误报断线。
        if (!running) return;
        WebSocket cur = ws;
        if (cur != null && cur != webSocket) {
            DebugLog.d("Chat", "忽略旧连接断线回调，当前连接保持");
            return;
        }
        // 守卫之后才判证书失败：主动 stop / 旧连接迟到的回调不能把本机误降级
        if (isCertError(t)) {
            sslUntrusted = true;
            int legacy = ChatConfig.legacyServerIndex();
            if (legacy >= 0) {
                ChatConfig.useServer(legacy);
                DebugLog.d("Chat", "证书链不被信任：直接切明文兜底入口，后续重连不再试 WSS");
            }
        }
        ws = null;
        opened = false;
        // 断线期间发出的 pull 永远等不到回包，清掉待配对队列，避免重连后新旧响应错位
        synchronized (pendingPulls) {
            pendingPulls.clear();
        }
        ChatEvent.disconnected();
        main.removeCallbacks(reconnect);
        long delay = Math.min(30000L, 1000L << Math.min(retry++, 5));
        // 连续多次连不上才换入口（偶发断线先按退避重试，不来回跳）：三个平替域名 + 旧直连兜底。
        // rotateServer() 落盘下标，随后 connect() 会重读 wsUrl() 并刷新 settingSig；连上后 onOpen 把 retry 归零。
        if (retry >= 3 && !sslUntrusted) { // 已确认证书不可用就别再轮到 wss 白撞一次
            String next = ChatConfig.rotateServer();
            DebugLog.d("Chat", "连续连不上，切换交流入口 " + next);
        }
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
        if (!LowSpec.chat()) return;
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
        if (!LowSpec.chat()) return;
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
        // 未连接时不入队也不发帧：否则请求会永远等不到回包，占住配对队列把后续响应对错。
        // 连接建立后 onOpen 会 refreshAll() 补拉，本地库首屏也能立即显示，不依赖这一次请求。
        if (!LowSpec.chat() || ws == null) return;
        try {
            String room = ChatCrypto.room(channel);
            // 先记请求再发帧；WS 单连接保序，history 回包按 FIFO 精确还原本次的 before / sync
            synchronized (pendingPulls) {
                Deque<PullReq> q = pendingPulls.get(room);
                if (q == null) {
                    q = new ArrayDeque<>();
                    pendingPulls.put(room, q);
                }
                q.addLast(new PullReq(before, sync));
                // 异常情况下别无限堆积（断线时回调会清空）
                while (q.size() > 16) q.removeFirst();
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

    /**
     * 发送文字/语音/附件/分享卡片。payload 为 JSON 字符串，整体加密；id 与本地占位消息共用，
     * 避免历史回包重复显示。返回是否真正投递：断线时不再让上层误以为发送成功。
     */
    public boolean sendMessage(String channel, String kind, String payload, ChatLimits.FileInfo file, String id) {
        if (!LowSpec.chat()) return false;
        if (!connected()) {
            DebugLog.d("Chat", "消息帧未投递：连接未就绪 kind=" + kind);
            return false;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("t", "msg");
            o.put("room", ChatCrypto.room(channel));
            o.put("id", TextUtils.isEmpty(id) ? UUID.randomUUID().toString().replace("-", "") : id);
            o.put("kind", kind);
            o.put("cv", com.fongmi.android.tv.BuildConfig.VERSION_CODE); // 12-17：服务端观察旧频道活跃度/自动收口用
            o.put("ct", ChatCrypto.encrypt(channel, payload));
            if (file != null) {
                JSONObject f = new JSONObject();
                f.put("id", file.id);
                f.put("name", file.name);
                f.put("cat", file.cat);
                f.put("size", file.size);
                o.put("file", f);
            }
            return send(o);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 返回是否真正投递进 WebSocket 发送队列。
     * 旧版断线时直接静默丢弃，上层却照样插本地气泡、报「已发送」—— 这是发语音时
     * 「自己这边显示发出去了、对方永远收不到」的根因。现在断线 / 队列满明确返回 false。
     *
     * 这里只判 ws != null，不判 opened：握手期间 join / pull / leave 等控制帧仍要走
     * OkHttp 的待发队列（连上后自动发出）；若用 connected() 卡住它们，onOpen 前的 pull
     * 会入队却永远等不到回包，反而把 FIFO 配对队列占住。消息帧的「是否已连上」由
     * ChatManager 在发送前用 connected() 预检，两处职责分开，互不牵连。
     */
    private synchronized boolean send(JSONObject o) {
        WebSocket cur = ws;
        if (cur == null) {
            DebugLog.d("Chat", "控制帧未投递：ws 为空 t=" + o.optString("t"));
            return false;
        }
        return cur.send(o.toString());
    }

    /**
     * 12-17：config 帧到达（或 1.5s 兜底超时）后再 join + 补拉，
     * 保证 join 用的房间号格式与服务端能力一致；只跑一次。
     */
    private void doJoinAfterConfig() {
        if (!opened || joinDone) return;
        joinDone = true;
        DebugLog.d("Chat", "开始 join：configReady=" + configReady + " roomV2=" + ChatCrypto.isRoomV2());
        joinRooms();
        // 断连/进程被杀期间服务端不会重播消息，连上后主动补拉每个频道最新一页
        refreshAll();
    }

    /** 交流页可用：当前客户端版本是否满足服务端最低要求 */
    public static boolean isChatClientTooOld() {
        return sMinClientCode > BuildConfig.VERSION_CODE;
    }

    /** 12-17：本次启动已弹过强制更新提示，重连/再收 config 帧不重复弹 */
    private static volatile boolean sForceUpdateShown;
    private static int sForceRetry;

    /**
     * 12-17 强制更新提示：服务端下发的 minClientCode 高于本机版本时调一次。
     * 关键口径：这是**客户端版本有最低需求**才能匹配交流服务端，不是"服务端不对"。
     *
     * 不直接走 Updater.force().start()：它会先弹「正在检测更新…」把本提示覆盖掉
     * （审查实证），且首页那轮 start() 会跟它抢 busy 闸。这里先弹一个明确的
     * MaterialAlertDialog（标题 + 说明「不更新交流模块无法正常工作」），
     * 用户点「去更新」才触发 Updater 的强制检查，探测/下载/安装框仍由 Updater 负责。
     * 冷启动时 App.activity() 可能还没赋值（WS 连得比首个 Activity 早），
     * 用有限次延迟重试补触发，不依赖"下次还会再发 config 帧"（实际不会）。
     */
    private static void forceUpdateForChat() {
        if (sForceUpdateShown) return;
        App.post(() -> tryShowForceUpdate());
    }

    private static void tryShowForceUpdate() {
        if (sForceUpdateShown) return;
        android.app.Activity top = App.activity();
        if (!(top instanceof androidx.fragment.app.FragmentActivity) || top.isFinishing() || top.isDestroyed()) {
            if (sForceRetry++ < 10) {
                DebugLog.d("Chat", "强制更新提示：顶层页面未就绪，延迟重试 " + sForceRetry);
                App.post(() -> tryShowForceUpdate(), 1000);
            } else {
                DebugLog.d("Chat", "强制更新提示：重试 10 次仍无可用页面，等下次重连再判");
            }
            return;
        }
        androidx.fragment.app.FragmentActivity act = (androidx.fragment.app.FragmentActivity) top;
        try {
            if (act.getSupportFragmentManager().isStateSaved()) {
                if (sForceRetry++ < 10) App.post(() -> tryShowForceUpdate(), 1000);
                return;
            }
            sForceUpdateShown = true;
            DebugLog.d("Chat", "强制更新提示弹出：服务端最低=" + sMinClientCode + " 本机=" + BuildConfig.VERSION_CODE);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(act)
                    .setTitle(com.fongmi.android.tv.R.string.chat_min_version_title)
                    .setMessage(com.fongmi.android.tv.R.string.chat_min_version_msg)
                    .setCancelable(false)
                    .setPositiveButton(com.fongmi.android.tv.R.string.update_confirm, (d, w) -> {
                        DebugLog.d("Chat", "强制更新提示：用户点「去更新」，交给 Updater");
                        try {
                            Updater.create().force().start(act);
                        } catch (Throwable t) {
                            DebugLog.d("Chat", "强制更新提示：触发 Updater 未成功 " + t);
                        }
                    })
                    .show();
        } catch (Throwable t) {
            DebugLog.d("Chat", "强制更新提示弹出未成功 " + t);
        }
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
                // 12-17 马先生：客户端启动时检测服务端最低版本需求，不满足就弹强制更新并提示。
                // 口径澄清：不是"匹配的服务端不对"，而是**客户端版本有最低需求**才能匹配交流服务端。
                // 12-17：服务端声明支持可逆 room 编码时切到新格式；老服务端不带该标志则继续用 md5
                boolean v2 = o.optBoolean("roomV2", false);
                ChatCrypto.setRoomV2(v2);
                DebugLog.d("Chat", "房间号格式：roomV2=" + v2);
                configReady = true;
                doJoinAfterConfig();
                int min = o.optInt("minClientCode", 0);
                sMinClientCode = min;
                DebugLog.d("Chat", "服务端最低客户端版本=" + min + " 本机="
                        + BuildConfig.VERSION_CODE + " 需要更新=" + (min > BuildConfig.VERSION_CODE));
                if (min > BuildConfig.VERSION_CODE) forceUpdateForChat();
                ChatEvent.config();
            } else if ("msg".equals(t)) {
                onRemote(o.optJSONObject("msg"));
            } else if ("ack".equals(t)) {
                String id = o.optString("id");
                long seq = o.optLong("seq");
                long ts = o.optLong("ts");
                DebugLog.d("Chat", "ack id=" + id + " seq=" + seq);
                // 自己发的消息：本地占位落库时没有服务端 seq，收到 ack 补上，
                // 之后历史回包按同 id 合并就不会再多出一条（马先生 2026-12-02 内容回滚修复）
                if (!TextUtils.isEmpty(id) && seq > 0) {
                    try {
                        ChatDatabase.get().dao().bindSeq(id, seq, ts);
                    } catch (Throwable ignored) {
                    }
                }
                ChatEvent.ack(id, seq, ts);
            } else if ("history".equals(t)) {
                onHistory(o);
            } else if ("error".equals(t)) {
                String code = o.optString("code");
                // 12-16 昵称黑名单：服务端拒绝这条消息，带上 id 撤回本地占位，别留"发送无效却挂在屏上"的幽灵气泡
                if ("NICK_FORBIDDEN".equals(code)) com.fongmi.android.tv.chat.ChatManager.rollbackSend(o.optString("id"));
                ChatEvent.error(code, o.optString("msg"));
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
        // 指令类消息（cmd）：服务端只转发不落库，客户端在此直接消费——不落库、不发气泡、
        // 不计未读，绝不出现在消息列表里。具体指令类型由加密 payload 的 op 细分。
        if (com.fongmi.android.tv.webdav.SyncNudge.WIRE_KIND.equals(j.optString("kind"))) {
            try {
                String plain = ChatCrypto.decrypt(channel, j.optString("ct", ""));
                if (com.fongmi.android.tv.webdav.SyncNudge.isSyncCommand(plain)) {
                    com.fongmi.android.tv.webdav.SyncNudge.receive(plain);
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        ChatConfig.addChannel(channel); // 频道由同步/分享带过来时顺手补进已加入列表
        ChatMessage m = toMessage(j, channel);
        ChatDatabase.get().dao().insert(m);
        // 未听语音标记：只给「别人发来的、本机还没播过」的新语音打标，气泡用亮蓝区分。
        // 历史补拉（onHistory）刻意不打标：重连 / 补拉不能把已听过的消息又变回未听，
        // 升级前的老消息也默认按已听处理，不会一升级满屏换色。自己发的语音同样不打标。
        if ("voice".equals(m.kind) && !ChatAdapter.isMine(m, m.getPlain())) {
            ChatConfig.markVoiceUnplayed(channel, m.id);
        }
        DebugLog.d("Chat", "实时消息到达 id=" + m.id + " kind=" + m.kind + " ch=" + channel);
        // 锁屏页的红点/自动切频道信号：必须在 post MESSAGE 之前写好，EventBus 默认 POSTING 同步派发，
        // 订阅者拿到事件时要能读到最新计数。仅手机端且锁屏语音键开启时才记，TV 端 / 未开启时零开销。
        // 用户人就在交流页里看着消息 = 已经查看过，不再往锁屏红点里累加；只有锁屏页 / 首页 /
        // 桌面 / 其它 APP 在前台时才记，否则进过交流页锁屏上还挂着永远清不掉的「N 条新消息」。
        Activity top = App.activity();
        if (!(top instanceof ChatActivity)) {
            ChatLockSignal.onNewMessage(channel);
            // 锁屏媒体卡片与全屏锁屏页共用这份信号，但两条路子各自刷新：卡片自动切到新消息频道。
            ChatMediaCard.get().onNewMessage(channel);
        } else {
            // 人就看着交流页：卡片只更新文案，不自动切频道、不累红点。
            ChatMediaCard.get().refreshCard();
        }
        ChatEvent.message(m);
        // 「光 / 滋」二选一的唯一判定：这条语音会不会自动播放。
        //   会   → 只响开播前那声「滋」（建伍 FS1200 启麦音），notifyGlobal 不再叠「光」；
        //   不会（总开关关 / 全屏观影例外挡下）或根本不是语音 → 照常响「光」。
        // 在这里算一次，同时喂给「自动播放」与「全局提醒」两条链路：两处不再各自调
        // inFullscreenPlayback()，避免 App.post 的异步窗口里全屏状态变化，判出「滋没响、光也没响」。
        boolean full = inFullscreenPlayback();
        final boolean willAutoPlayVoice = "voice".equals(m.kind) && ChatConfig.shouldAutoPlayVoice(full);
        // 全屏静音也用同一份快照：App.post 到真正执行时页面可能已经切走，重新判定会让「光」忽响忽静
        final boolean fullSnapshot = full;
        // 全局即时提醒：不依赖任何页面订阅 EventBus，像微信一样在任何界面都能看到
        App.post(() -> notifyGlobal(m, willAutoPlayVoice, fullSnapshot));
        // 自动播放语音：一个「总闸 + 例外」的两级结构，判定统一收在 ChatConfig.shouldAutoPlayVoice()，
        // 不再在这里按场景二选一，避免两个开关在多个调用点各判各的。
        // 总开关 = 任何状态下都自动播放（交流页前台 / 后台、首页、播放页非全屏、APP 后台都算，
        // 与 notifyGlobal 的前台静默是两条独立链路，不因为「人在交流页」就不播）；
        // 例外开关只在「总开关已开 + 当前确实全屏观影」时把自动播放挡掉，避免语音盖住影片声音。
        // 手动点开语音消息走 ChatActivity.playVoice → ChatVoicePlayer.play，永远不受这两个开关限制。
        if ("voice".equals(m.kind)) {
            if (willAutoPlayVoice) {
                DebugLog.d("Chat", "自动播放语音（" + (full ? "全屏观影但例外未生效" : "非全屏观影") + "）id=" + m.id);
                // 正在手动连播时不打断这一串：别人的新语音接到队尾，自己设备发的按约定跳过
                ChatVoicePlayer.get().playAuto(m, ChatAdapter.isMine(m, m.getPlain()));
            } else {
                DebugLog.d("Chat", "跳过自动播放语音：总开关关" + (full ? " 或全屏观影例外生效" : "") + " id=" + m.id);
            }
        }
    }

    private static volatile boolean lastFull;
    private static volatile long lastFullAt;

    /**
     * 是否正处于「全屏观影」：前台必须是播放页（PlaybackActivity 子类，TV/手机的点播、直播、投屏都算），
     * 且窗口处于全屏。TV 端 Util.isFullscreen 恒为 true（电视本来就是全屏看片）；
     * 手机端只有播放器真正进全屏（hideSystemUI 加了 FLAG_FULLSCREEN）才算，竖屏详情页仍归「非全屏」。
     * 全 APP 只此一处判定，被两条链路共用：① notifyGlobal 的「全屏播放时新消息静音」（只静提示音）；
     * ② shouldAutoPlayVoice 的「全屏观影时不自动播放语音消息」（只挡语音内容自动播）。
     * 共用同一状态，两个设置才不会出现「一个认为在全屏、另一个认为没在」的错位。
     *
     * App.activity() 在 A.onPause → B.onResume 的切页空窗期会短暂为 null，直接返回 false 会把
     * 正在全屏观影误判成「非全屏」，导致语音突然自动播出去打断影片。这里沿用 1.5 秒内最近一次
     * 有效判定；真正退到后台（activity 长期为 null）时自然过期，按「非全屏观影」处理，
     * 符合总开关「任何状态都自动播」的语义 —— 用户不在看片，语音照常自动播。
     */
    private static boolean inFullscreenPlayback() {
        Activity top = App.activity();
        if (top != null) {
            lastFull = top instanceof PlaybackActivity && Util.isFullscreen(top);
            lastFullAt = android.os.SystemClock.elapsedRealtime();
            return lastFull;
        }
        return android.os.SystemClock.elapsedRealtime() - lastFullAt < 1500 && lastFull;
    }

    /**
     * 微信式提醒：交流页在前台时完全静默（不响铃、不弹系统通知、不弹浮层、不计未读）。
     * 系统通知和提示音是同一个目的——只在用户不在交流界面时提醒他看新消息，
     * 所以两者共用这一道前台判断，人已经在这儿了就一个都不发，不做成两套逻辑。
     * 交流页在后台或压根没打开时，才响提示音 + 弹系统通知。
     * 另有「全屏播放时新消息静音」（默认开）：看片全屏时只静掉提示音，通知横幅 / 浮层 / 未读角标照常，
     * 既不打断观影也不漏消息。它只管提示音这一条链路；语音消息内容要不要自动播放，是 onMessage 里
     * ChatConfig.shouldAutoPlayVoice() 另判的（总开关 + 全屏观影例外），两者共用 inFullscreenPlayback()
     * 这个全屏状态，但互不牵连 —— 关掉提示音不等于不自动播语音，打开语音自动播也不等于提示音会响。
     * 新消息在任何页面即时可见；交流页本身会实时追加列表，不再重复弹浮层打扰。
     */
    private void notifyGlobal(ChatMessage m, boolean willAutoPlayVoice, boolean fullSnapshot) {
        try {
            Activity top = App.activity();
            // 交流页 / 交流设置页在前台一律静默。以前只认 App.activity()，页面切换窗口期它为 null，
            // 会漏出提示音和通知；现在优先用前台计数，instanceof 作兜底。
            if (ChatActivity.isChatPageShowing()
                    || top instanceof ChatActivity
                    || top instanceof ChatSettingActivity) return;
            // 首页交流图标未读角标：只要不在交流页，收到实时消息就累计（与浮层/通知开关无关，
            // 仅作提醒，不要求逐条已读）。自己发的消息服务端不回传，不会误计。
            ChatConfig.addUnread();
            ChatEvent.unread();
            String summary = summary(m);
            ChatOverlay.get().show((m.channel == null ? "" : m.channel + "：") + summary);
            boolean muted = fullSnapshot && ChatConfig.muteFullscreen();
            // 「光」与「滋」的分工（马先生 2026-12-03 定稿）：一条新消息只出一声，绝不叠。
            //   语音 + 开了自动播放 → 只响「滋」（建伍 FS1200 启麦音），由 ChatVoicePlayer 在开播前
            //                          调 Notify.playVoiceSep()，这里不响「光」；
            //   语音 + 没开自动播放 → 照常响「光」（新消息提示音），不响「滋」；
            //   文字 / 图片 / 分享 / 附件 → 照常响「光」，与自动播放开关无关。
            // 「滋」同时也是连续语音之间的间隔声：连播切到下一条时由 ChatVoicePlayer 再响一次，
            // 所以连播听感是「滋 → 语音 → 滋 → 语音」，始终一层、不重叠。
            // willAutoPlayVoice 由 onRemote 与自动播放共用同一次判定传入，两处不再各判各的，
            // 避免全屏状态在 App.post 的异步窗口里变化，造成「滋没响、光也没响」的漏提醒。
            // 浮层、系统通知、首页未读角标不受影响，少响一声不会漏消息。
            if (ChatConfig.msgTone() && !muted && !willAutoPlayVoice) Notify.playChatTone();
            else if (muted) DebugLog.d("Chat", "全屏播放中，新消息提示音已静音 id=" + m.id);
            else if (willAutoPlayVoice) DebugLog.d("Chat", "语音自动播放：只响启麦音「滋」，不叠新消息「光」 id=" + m.id);
            if (ChatConfig.notifyOnPlay()) Notify.showChat("交流 · " + m.channel, summary);
        } catch (Throwable t) {
            DebugLog.d("Chat", "全局提醒异常 " + t);
        }
    }

    /** 通知/浮层只放摘要，不放附件内容；锁屏页消息列表也复用这一份口径，故对包内公开 */
    public static String summary(ChatMessage m) {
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
        // 无论房间是否还在本机频道列表，都要消费掉对应请求，避免队列残留把后续回包对错
        PullReq req;
        synchronized (pendingPulls) {
            Deque<PullReq> q = pendingPulls.get(room);
            req = q == null ? null : q.pollFirst();
        }
        // 清缓存时 pendingPulls 被清空：清空前就飞出去的旧回包配不到请求，落库会把刚清干净的
        // 本机记录又填回来，窗口内直接丢弃。清缓存之后主动发起的新 pull 能配上请求，照常处理。
        long now = SystemClock.elapsedRealtime();
        Long roomUntil = dropRoomUntil.get(room);
        if (req == null && (now < dropHistoryUntil || (roomUntil != null && now < roomUntil))) {
            DebugLog.d("Chat", "忽略清缓存前的在途历史回包 room=" + room);
            return;
        }
        String channel = channelOfRoom(room);
        if (channel == null) {
            DebugLog.d("Chat", "历史回包丢弃：房间已不在频道列表 room=" + room);
            return;
        }
        JSONArray items = o.optJSONArray("items");
        List<ChatMessage> list = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject j = items.optJSONObject(i);
                if (j == null) continue;
                // 防御性过滤指令类消息：正常服务端对 cmd 不落库、历史里不会有，这里兜底防旧服务端/异常残留
                if (com.fongmi.android.tv.webdav.SyncNudge.WIRE_KIND.equals(j.optString("kind"))) {
                    continue;
                }
                list.add(toMessage(j, channel));
            }
        }
        if (!list.isEmpty()) ChatDatabase.get().dao().insert(list);
        // 服务端 history 不回显 before，按房间 FIFO 还原请求（WS 单连接保序）。
        // 取不到说明是过期/意外响应，一律当成增量合并，绝不整表替换，避免把当前列表打回旧一页。
        boolean sync = req != null && req.sync;
        long before = req == null ? -1 : req.before;
        DebugLog.d("Chat", "历史回包 条数=" + list.size() + " 配对=" + (req != null)
                + " sync=" + sync + " before=" + before + " hasMore=" + o.optBoolean("hasMore"));
        ChatEvent.history(room, list, o.optBoolean("hasMore"), sync, before);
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
        // 自己刚发的消息被重连补拉 / 重复连接回包带回来时，Room 的 REPLACE 会把「本设备」冲成
        // 「别人」，重进页面后语音跑到左边、看着像内容回滚。库里已有同 id 的自发占位就保留 mine。
        try {
            ChatMessage old = ChatDatabase.get().dao().find(m.id);
            if (old != null && old.mine) m.mine = true;
        } catch (Throwable ignored) {
        }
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
        // 12-17：可逆 room 直接解出频道名（服务端双写期仍可能回旧 md5 哈希）
        String v2 = ChatCrypto.channelFromRoomV2(room);
        if (v2 != null && !v2.isEmpty()) {
            DebugLog.d("Chat", "房间号可逆解出频道名 roomV2=true");
            return v2;
        }
        // 12-17 P0 修：room(ch) 在开 v2 后返回 v2，不能靠它比对旧 md5；
        // 显式比对 v2 别名与 roomV1(旧 md5) 别名，保证双写期服务端回任一格式都能反查到频道。
        for (String ch : joinedChannels()) {
            if (ChatCrypto.roomV2(ch).equals(room) || ChatCrypto.roomV1(ch).equals(room)) return ch;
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

    /** 下载结果原因码：失败时用来把「已过期清理」和「真网络问题」分开说清楚 */
    public static final int DOWN_OK = 0;
    public static final int DOWN_GONE = 1;   // 服务端明确说这个附件不存在/已清理
    public static final int DOWN_FAIL = 2;   // 网络异常 / 服务端故障 / 其它

    /** 下载附件到指定文件，返回是否成功（缩略图、附件等普通调用方用这个） */
    public boolean download(final String channel, final String fileId, final File dest) {
        return downloadWithReason(channel, fileId, dest) == DOWN_OK;
    }

    /**
     * 语音播放专用：把失败原因随本次调用返回，不用全局标志——
     * 语音下载可能耗时数秒，期间缩略图等别的下载会并发跑，全局标志会串。
     */
    public int downloadWithReason(final String channel, final String fileId, final File dest) {
        if (!LowSpec.chat()) return DOWN_FAIL;
        if (ChatConfig.httpBase().isEmpty()) return DOWN_FAIL; // 没配交流地址时别拼相对 URL
        try {
            String u = ChatConfig.httpBase() + "/down?room=" + ChatCrypto.room(channel) + "&id=" + fileId;
            Request req = new Request.Builder().url(u).build();
            try (Response r = fileHttp.newCall(req).execute()) {
                if (!r.isSuccessful() || r.body() == null) {
                    String code = "";
                    try {
                        if (r.body() != null) code = new JSONObject(r.body().string()).optString("code");
                    } catch (Exception ignored) {
                    }
                    // 只有 404（文件没了）/ 410 + VOICE_EXPIRED（服务端标记的语音过期清理）才算「已过期被清理」；
                    // 401/403/500/502/503/504 是网关或服务端故障，不能误导用户以为文件没了。
                    // 服务端 main.go：文件不存在回 404 纯文本，过期标记回 410 + code=VOICE_EXPIRED。
                    int http = r.code();
                    boolean gone = http == 404 || http == 410 || "VOICE_EXPIRED".equals(code)
                            || "not_found".equals(code) || "gone".equals(code);
                    DebugLog.d("Chat", "附件下载失败 http=" + http + " code=" + code + " gone=" + gone + " id=" + fileId);
                    return gone ? DOWN_GONE : DOWN_FAIL;
                }
                long total = 0;
                // 流统一 try-with-resources：中途超时 / 断流也能关掉句柄，配合 catch 里的删除，
                // 不留半截密文被下次误判成「本地已有缓存」而播出一截坏音。
                try (InputStream in = r.body().byteStream();
                     FileOutputStream out = new FileOutputStream(dest)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
                if (total == 0) {
                    DebugLog.d("Chat", "附件下载为空 id=" + fileId);
                    if (dest.exists()) dest.delete();
                    return DOWN_FAIL;
                }
                return DOWN_OK;
            }
        } catch (Exception e) {
            DebugLog.d("Chat", "附件下载异常 " + e + " id=" + fileId);
            if (dest.exists()) dest.delete(); // 不留半截文件，避免下次误判为有效缓存
            return DOWN_FAIL;
        }
    }

    public static class UploadResult {
        public boolean ok;
        public String code;
        public long limit;
    }

    public UploadResult uploadChecked(final String channel, final ChatLimits.FileInfo file, final byte[] cipherBytes) {
        UploadResult result = new UploadResult();
        if (!LowSpec.chat()) { result.ok = false; result.code = "LOW_SPEC"; return result; }
        if (ChatConfig.httpBase().isEmpty()) { result.ok = false; result.code = "NO_SERVER"; return result; }
        try {
            String u = ChatConfig.httpBase() + "/up?room=" + ChatCrypto.room(channel)
                    + "&id=" + file.id + "&name=" + java.net.URLEncoder.encode(file.name, "UTF-8")
                    + "&cat=" + file.cat + "&size=" + cipherBytes.length + "&magic=" + file.magic;
            Request req = new Request.Builder().url(u)
                    .post(RequestBody.create(cipherBytes, MediaType.parse("application/octet-stream"))).build();
            try (Response r = uploadHttp.newCall(req).execute()) {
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
