package com.fongmi.android.tv.chat;

import com.github.catvod.utils.Prefers;

/**
 * 交流功能配置。pepper 与房间号派生用；服务器地址可从设置页修改。
 * 所有键集中在此，避免散落。
 *
 * 同步范围：本类除「设备唯一 ID」以外的设置（服务器/昵称/频道/浮层/通知/自动播放语音）
 * 都存在 Prefers，随局域网推送「系统设置」与 WebDAV 全量 Prefers 一起同步 —— 服务器地址允许更改，
 * 改一台能同步到别的设备（ChatClient.checkSettings 负责同步落地后重连生效）。
 * 对话记录在独立 chat.db、附件在 cache/chat 文件，二者从不进 Prefers/Backup，永不参与同步。
 */
public class ChatConfig {

    // 内置 pepper：与客户端绑定，不上传服务端。换掉会导致所有旧频道失效。
    private static final String PEPPER = "liuguang-zhezhou-chat-2026";

    private static final String KEY_SERVER = "chat_server";
    private static final String KEY_NICK = "chat_nick";
    private static final String KEY_CHANNEL = "chat_channel";
    private static final String KEY_CHANNELS = "chat_channels";
    private static final String KEY_DEVICE = "chat_device";
    private static final String KEY_OVERLAY = "chat_overlay_on_play";
    private static final String KEY_NOTIFY = "chat_notify_on_play";
    private static final String KEY_AUTO_PLAY_VOICE = "chat_auto_play_voice";

    public static String pepper() {
        return PEPPER;
    }

    public static String server() {
        return Prefers.getString(KEY_SERVER, "43.165.3.81:50007");
    }

    public static void server(String value) {
        Prefers.put(KEY_SERVER, value == null ? "" : value.trim());
    }

    public static String nick() {
        return Prefers.getString(KEY_NICK, "");
    }

    public static void nick(String value) {
        Prefers.put(KEY_NICK, value == null ? "" : value.trim());
    }

    public static String channel() {
        return Prefers.getString(KEY_CHANNEL, "");
    }

    public static void channel(String value) {
        String v = value == null ? "" : value.trim();
        Prefers.put(KEY_CHANNEL, v);
        if (!v.isEmpty()) addChannel(v);
    }

    /** 已加入频道列表，逗号分隔（频道名本身不含逗号，规则已限制） */
    public static String[] channels() {
        String raw = Prefers.getString(KEY_CHANNELS, "");
        if (raw.isEmpty()) return new String[0];
        return raw.split(",");
    }

    public static void addChannel(String name) {
        if (name == null || !ChatCrypto.validChannel(name)) return;
        StringBuilder sb = new StringBuilder();
        sb.append(name);
        for (String c : channels()) {
            if (!c.equals(name) && sb.indexOf(c) < 0) sb.append(',').append(c);
        }
        Prefers.put(KEY_CHANNELS, sb.toString());
    }

    public static void removeChannel(String name) {
        StringBuilder sb = new StringBuilder();
        for (String c : channels()) {
            if (!c.equals(name)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(c);
            }
        }
        Prefers.put(KEY_CHANNELS, sb.toString());
        if (name != null && name.equals(channel())) channel("");
    }

    public static String deviceId() {
        String id = Prefers.getString(KEY_DEVICE, "");
        if (id.isEmpty()) {
            id = java.util.UUID.randomUUID().toString().replace("-", "");
            Prefers.put(KEY_DEVICE, id);
        }
        return id;
    }

    public static boolean overlayOnPlay() {
        return Prefers.getBoolean(KEY_OVERLAY, true);
    }

    public static void overlayOnPlay(boolean value) {
        Prefers.put(KEY_OVERLAY, value);
    }

    public static boolean notifyOnPlay() {
        return Prefers.getBoolean(KEY_NOTIFY, false);
    }

    public static void notifyOnPlay(boolean value) {
        Prefers.put(KEY_NOTIFY, value);
    }

    /** 自动播放语音：默认关。开时交流页收到别人的新语音自动播放。属交流设置，参与同步。 */
    public static boolean autoPlayVoice() {
        return Prefers.getBoolean(KEY_AUTO_PLAY_VOICE, false);
    }

    public static void autoPlayVoice(boolean value) {
        Prefers.put(KEY_AUTO_PLAY_VOICE, value);
    }

    /**
     * 设备唯一 ID 是「本机身份」，不是设置：每台设备各自生成，绝不参与任何同步。
     * 同步了会让多台设备共用同一 ID，消息归属 / 昵称 / 服务端按设备计数都会串。
     * WebDavData.localOnly 与 Push.prefers 据此把它排除。
     */
    public static boolean isLocalOnlyKey(String key) {
        return KEY_DEVICE.equals(key);
    }

    public static String wsUrl() {
        String s = server();
        if (s.startsWith("ws://") || s.startsWith("wss://")) return s;
        return "ws://" + s + "/ws";
    }

    public static String httpBase() {
        String s = server();
        if (s.startsWith("ws://")) return "http://" + s.substring(5);
        if (s.startsWith("wss://")) return "https://" + s.substring(6);
        return "http://" + s;
    }
}
