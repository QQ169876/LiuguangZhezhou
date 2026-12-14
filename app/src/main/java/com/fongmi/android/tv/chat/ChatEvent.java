package com.fongmi.android.tv.chat;

import org.greenrobot.eventbus.EventBus;

import java.util.List;

/** 交流模块事件，复用项目 EventBus。 */
public class ChatEvent {

    private final Type type;
    private String room;
    /** 清理事件作用到的频道名；空 = 全部清理，非空 = 只清该频道 */
    private String channel;
    private String id;
    private String code;
    private String msg;
    private ChatMessage message;
    private List<ChatMessage> items;
    private boolean more;
    private boolean sync;
    /** 本次 history 对应请求发出的 before 游标：0=首屏 / 重连补拉，>0=翻页加载更早，
     *  -1=无法与 pendingPulls 配对（断线清空队列后的过期回包或服务端主动推送），这类只做增量合并、不动分页游标 */
    private long before = -1;
    /** ack 带回的服务端序号 / 时间戳，用于把本地占位消息对齐到服务端时间线 */
    private long seq;
    private long ts;

    public enum Type { CONNECTED, DISCONNECTED, CONFIG, MESSAGE, HISTORY, ACK, ERROR, UNREAD, REMOVE, CLEARED, VOICE_STATE, VOICE_ASSIST_START, VOICE_ASSIST_END }

    private ChatEvent(Type type) {
        this.type = type;
    }

    /** 未读计数变化：通知首页刷新交流图标角标，不携带具体内容 */
    public static void unread() {
        EventBus.getDefault().post(new ChatEvent(Type.UNREAD));
    }

    /** 一条语音播完：交流页据此只重绘这一条气泡的颜色，不整表刷新 */
    public static void voiceState(String id) {
        ChatEvent e = new ChatEvent(Type.VOICE_STATE);
        e.id = id;
        EventBus.getDefault().post(e);
    }

    /**
     * 自动播放语音开始 / 结束（马先生 2026-12-14 的辅助开关用）：
     * 播放页据此按「暂停视频」或「压制声音」避让，结束时恢复。只在自动播放链路发，
     * 手动点开语音不发，免得用户主动听一条语音也被暂停/降音量。
     */
    public static void voiceAssistStart() {
        if (!ChatConfig.voiceAssist()) return;
        EventBus.getDefault().post(new ChatEvent(Type.VOICE_ASSIST_START));
    }

    public static void voiceAssistEnd() {
        // 结束事件无条件发：用户可能播到一半把辅助开关关了，此时也必须让播放页恢复，
        // 否则视频会一直停在暂停 / 低音量。播放页自己看有没有挂起的状态，没有就忽略。
        EventBus.getDefault().post(new ChatEvent(Type.VOICE_ASSIST_END));
    }

    /** 全部清理：交流页据此清屏、游标归零，首页角标一并归零 */
    public static void cleared() {
        cleared(null);
    }

    /** 清理指定频道：只清该频道；交流页当前不在该频道时不动画列表。channel 为空等价于全部清理 */
    public static void cleared(String channel) {
        ChatEvent e = new ChatEvent(Type.CLEARED);
        e.channel = channel;
        EventBus.getDefault().post(e);
    }

    public static void connected() {
        EventBus.getDefault().post(new ChatEvent(Type.CONNECTED));
    }

    public static void disconnected() {
        EventBus.getDefault().post(new ChatEvent(Type.DISCONNECTED));
    }

    public static void config() {
        EventBus.getDefault().post(new ChatEvent(Type.CONFIG));
    }

    public static void message(ChatMessage m) {
        ChatEvent e = new ChatEvent(Type.MESSAGE);
        e.message = m;
        EventBus.getDefault().post(e);
    }

    /** 发送帧投递失败：撤回刚插入的本地占位消息，避免显示一条对方永远收不到的气泡 */
    public static void remove(String id) {
        ChatEvent e = new ChatEvent(Type.REMOVE);
        e.id = id;
        EventBus.getDefault().post(e);
    }

    /** sync=true 表示这是连接恢复后的后台补拉；before 为请求游标，页面据此判断该批数据该合并还是该翻页 */
    public static void history(String room, List<ChatMessage> items, boolean more, boolean sync, long before) {
        ChatEvent e = new ChatEvent(Type.HISTORY);
        e.room = room;
        e.items = items;
        e.more = more;
        e.sync = sync;
        e.before = before;
        EventBus.getDefault().post(e);
    }

    /** ack 带回服务端 seq/ts，页面据此把本地占位消息对齐到服务端时间线（盒子时钟常常不准） */
    public static void ack(String id, long seq, long ts) {
        ChatEvent e = new ChatEvent(Type.ACK);
        e.id = id;
        e.seq = seq;
        e.ts = ts;
        EventBus.getDefault().post(e);
    }

    public static void error(String code, String msg) {
        ChatEvent e = new ChatEvent(Type.ERROR);
        e.code = code;
        e.msg = msg;
        EventBus.getDefault().post(e);
    }

    public Type getType() {
        return type;
    }

    public String getRoom() {
        return room;
    }

    /** 清理事件的目标频道；空表示全部清理 */
    public String getChannel() {
        return channel;
    }

    public String getId() {
        return id;
    }

    public long getSeq() {
        return seq;
    }

    public long getTs() {
        return ts;
    }

    public String getCode() {
        return code;
    }

    public String getMsg() {
        return msg;
    }

    public ChatMessage getMessage() {
        return message;
    }

    public List<ChatMessage> getItems() {
        return items;
    }

    public boolean hasMore() {
        return more;
    }

    public boolean isSync() {
        return sync;
    }

    /** 该批 history 对应的请求游标；-1 表示无法与请求配对（旧响应或服务端主动推送） */
    public long getBefore() {
        return before;
    }
}
