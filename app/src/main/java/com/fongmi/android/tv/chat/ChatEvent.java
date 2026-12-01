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

    public enum Type { CONNECTED, DISCONNECTED, CONFIG, MESSAGE, HISTORY, ACK, ERROR }

    private ChatEvent(Type type) {
        this.type = type;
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

    public static void history(String room, List<ChatMessage> items, boolean more) {
        ChatEvent e = new ChatEvent(Type.HISTORY);
        e.room = room;
        e.items = items;
        e.more = more;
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
}
