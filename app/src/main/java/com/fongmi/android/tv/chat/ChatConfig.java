package com.fongmi.android.tv.chat;

import com.github.catvod.utils.Prefers;

import org.json.JSONObject;

import java.util.Iterator;

/**
 * 交流功能配置。pepper 与房间号派生用；服务器地址可从设置页修改。
 * 所有键集中在此，避免散落。
 *
 * 同步范围：本类除「设备唯一 ID」「昵称」「首页未读计数」以外的设置
 * （服务器/频道/浮层/消息通知/提示音/全屏播放静音/自动播放语音/全屏播放时自动播放语音/未读提醒开关）
 * 都存在 Prefers。局域网推送里「交流设置」是独立勾选项（Push.CHAT → /action?do=chat），
 * WebDAV 同步走全量 Prefers；两条路径都不带昵称 —— 昵称是每台设备自己的身份，同步过去会多台顶同一个名字、
 * 消息分不清谁发的。改一台的服务器/频道能同步到别的设备（ChatClient.checkSettings 负责落地后重连生效）。
 * 未读计数是每台设备各自的提醒状态，不参与同步。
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
    private static final String KEY_AUTO_PLAY_VOICE_FULLSCREEN = "chat_auto_play_voice_fullscreen";
    private static final String KEY_TONE = "chat_msg_tone";
    private static final String KEY_MUTE_FULLSCREEN = "chat_mute_fullscreen";
    private static final String KEY_BADGE = "chat_unread_badge";
    private static final String KEY_UNREAD = "chat_unread";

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

    /** 新消息通知：默认开。交流页前台完全静默，其余场景（含后台）弹系统通知，与微信一致。 */
    public static boolean notifyOnPlay() {
        return Prefers.getBoolean(KEY_NOTIFY, true);
    }

    public static void notifyOnPlay(boolean value) {
        Prefers.put(KEY_NOTIFY, value);
    }

    /** 平时（非全屏播放画面）自动播放语音：默认关。开时浏览界面收到别人的新语音自动播放。属交流设置，参与同步。 */
    public static boolean autoPlayVoice() {
        return Prefers.getBoolean(KEY_AUTO_PLAY_VOICE, false);
    }

    public static void autoPlayVoice(boolean value) {
        Prefers.put(KEY_AUTO_PLAY_VOICE, value);
    }

    /**
     * 全屏播放时自动播放语音：默认关，与 autoPlayVoice 相互独立，分别控制「看片全屏时」和「平时」两个场景。
     * 两个都关时全场景都不自动播，避免语音突然打断观影；手动点开语音消息不受这两个开关限制。
     * 属交流设置，参与同步。
     */
    public static boolean autoPlayVoiceFullscreen() {
        return Prefers.getBoolean(KEY_AUTO_PLAY_VOICE_FULLSCREEN, false);
    }

    public static void autoPlayVoiceFullscreen(boolean value) {
        Prefers.put(KEY_AUTO_PLAY_VOICE_FULLSCREEN, value);
    }

    /**
     * 新消息提示音：默认开。只在交流页没显示时才响（ChatClient.notifyGlobal 控制），
     * 交流页打开时自动静音。音源是本地合成的「光光」短电子音，不依赖系统提示音。参与同步。
     */
    public static boolean msgTone() {
        return Prefers.getBoolean(KEY_TONE, true);
    }

    public static void msgTone(boolean value) {
        Prefers.put(KEY_TONE, value);
    }

    /**
     * 全屏播放时新消息静音：默认开。看片全屏收到新消息时不响「光光」提示音，
     * 但不影响通知横幅 / 浮层 / 未读角标，也不影响手动点开语音或「全屏播放时自动播放语音」开关。
     * 与 msgTone 是两层：总开关关了全场景都不响；总开关开时，全屏播放再由这一项单独静音。参与同步。
     */
    public static boolean muteFullscreen() {
        return Prefers.getBoolean(KEY_MUTE_FULLSCREEN, true);
    }

    public static void muteFullscreen(boolean value) {
        Prefers.put(KEY_MUTE_FULLSCREEN, value);
    }

    /** 首页交流图标未读提醒开关，默认开。属交流功能设置，参与同步 */
    public static boolean badgeEnabled() {
        return Prefers.getBoolean(KEY_BADGE, true);
    }

    public static void badgeEnabled(boolean value) {
        Prefers.put(KEY_BADGE, value);
    }

    /** 首页交流图标的未读提醒计数：仅作提示，打开交流页即清零，不需要逐条已读 */
    public static int unread() {
        return Prefers.getInt(KEY_UNREAD, 0);
    }

    /** 收到一条新消息（且当前不在交流页）时累计，封顶避免无限增长 */
    public static void addUnread() {
        Prefers.put(KEY_UNREAD, Math.min(unread() + 1, 9999));
    }

    public static void clearUnread() {
        Prefers.put(KEY_UNREAD, 0);
    }

    /**
     * 本机独有的三类键，绝不参与任何跨设备同步（局域网推送 / WebDAV / 本地备份还原）：
     * ① chat_device 设备唯一 ID：每台设备各自生成，同步了会多台共用同一身份（消息归属串号）；
     * ② chat_nick 昵称：每台设备各自显示的名字，同步了会多台顶同一个名字、消息分不清谁发的；
     * ③ chat_unread 首页未读提醒：每台设备各自收到消息、各自查看，同步会互相清掉对方的红点。
     * WebDavData.localOnly、Push.prefers、Backup.restore 据此排除。
     */
    public static boolean isLocalOnlyKey(String key) {
        return KEY_DEVICE.equals(key) || KEY_NICK.equals(key) || KEY_UNREAD.equals(key);
    }

    /**
     * 「交流设置」专项同步导出：服务器 / 当前频道 / 频道列表 / 各开关，按当前生效值逐项写出
     * （没改过的项也带上默认值，这样推过去是完整对齐，而不是「只推存过的键」）。
     * 昵称 / 设备 ID / 未读计数由 isLocalOnlyKey 排除，任何情况下都不进同步包。
     * 局域网推送与后面的「设置分享码」共用这一份。
     */
    public static String syncPrefersJson() {
        JSONObject object = new JSONObject();
        try {
            object.put(KEY_SERVER, server());
            object.put(KEY_CHANNEL, channel());
            object.put(KEY_CHANNELS, Prefers.getString(KEY_CHANNELS, ""));
            object.put(KEY_OVERLAY, overlayOnPlay());
            object.put(KEY_NOTIFY, notifyOnPlay());
            object.put(KEY_AUTO_PLAY_VOICE, autoPlayVoice());
            object.put(KEY_AUTO_PLAY_VOICE_FULLSCREEN, autoPlayVoiceFullscreen());
            object.put(KEY_TONE, msgTone());
            object.put(KEY_MUTE_FULLSCREEN, muteFullscreen());
            object.put(KEY_BADGE, badgeEnabled());
        } catch (Exception ignored) {
        }
        return object.toString();
    }

    /**
     * 「交流设置」专项同步落地：只认 chat_ 前缀、且非本机独有的键，按原始类型写回。
     * 哪怕对端是老版本、或分享码里被人塞了 chat_nick，也一律不收，保证昵称永远留在本机。
     */
    public static void applySyncPrefers(String json) {
        if (json == null || json.isEmpty()) return;
        try {
            JSONObject object = new JSONObject(json);
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key == null || !key.startsWith("chat_") || isLocalOnlyKey(key)) continue;
                Object value = object.get(key);
                if (value instanceof String || value instanceof Boolean || value instanceof Number) Prefers.put(key, value);
            }
        } catch (Exception ignored) {
        }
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
