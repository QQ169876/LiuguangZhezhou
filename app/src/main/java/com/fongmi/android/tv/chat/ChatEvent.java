package com.fongmi.android.tv.chat;

import org.greenrobot.eventbus.EventBus;

import java.util.List;

/** 交流模块事件，复用项目 EventBus。 */
public class ChatEvent {

    private final Type type;
    private String room;
    private String id;
    private String code;
    private String msg;
    private ChatMessage message;
    private List<ChatMessage> items;
    private boolean more;
    private boolean sync;

    public enum Type { CONNECTED, DISCONNECTED, CONFIG, MESSAGE, HISTORY, ACK, ERROR, UNREAD }

    private ChatEvent(Type type) {
        this.type = type;
    }

    /** 未读计数变化：通知首页刷新交流图标角标，不携带具体内容 */
    public static void unread() {
        EventBus.getDefault().post(new ChatEvent(Type.UNREAD));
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

    /** sync=true 表示这是连接恢复后的后台补拉，不是用户手动翻页 */
    public static void history(String room, List<ChatMessage> items, boolean more, boolean sync) {
        ChatEvent e = new ChatEvent(Type.HISTORY);
        e.room = room;
        e.items = items;
        e.more = more;
        e.sync = sync;
        EventBus.getDefault().post(e);
    }

    public static void ack(String id) {
        ChatEvent e = new ChatEvent(Type.ACK);
        e.id = id;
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

    public String getId() {
        return id;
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
}
