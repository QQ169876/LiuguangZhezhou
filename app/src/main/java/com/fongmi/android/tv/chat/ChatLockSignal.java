package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.utils.Util;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * 锁屏语音页专属的「新消息信号」：每个频道的待查看数 + 最后来消息的频道。
 *
 * 与两套既有计数完全隔离，互不干扰：
 * ① ChatConfig.unread() 是首页交流图标角标，进交流页清零；
 * ② ChatDao.unread(room) 读聊天库 read 字段，而历史消息从未被 markRead 过，不能拿来当锁屏红点。
 * 这套信号只记录「锁屏功能开启期间、实时到达的别人新消息」，由 ChatClient.onRemote 写入，
 * 锁屏页查看 / 手动切到某频道后清零，只存本机 Prefers（chat_lock_unread，isLocalOnlyKey ⑩），
 * 绝不参与局域网 / WebDAV / 备份同步 —— 同步过去会让别的设备莫名自动切到别人的新消息频道。
 *
 * 用途：锁屏页频道条上的红点 / 数字，以及「有新消息时优先自动切换到新消息频道」。
 */
public final class ChatLockSignal {

    private static final String KEY_LAST = "_last";
    private static final Object LOCK = new Object();

    private ChatLockSignal() {
    }

    /**
     * 实时收到别人的新消息时调用（ChatClient.onRemote，WS 线程，已 synchronized 保护读改写）。
     * 必须在 ChatEvent.message 之前调用：EventBus 默认 POSTING 同步派发，订阅 MESSAGE 的锁屏页
     * 拿到事件时信号必须已经写好，否则会读到旧计数、红点少一格。
     */
    public static void onNewMessage(String channel) {
        if (channel == null || channel.isEmpty()) return;
        // 全屏锁屏页与锁屏媒体卡片两条路子共用这一份本机信号：任意一个开着都要记，\n        // 否则只开卡片（默认开）时红点永远是 0；两个都关才零开销。TV 端不记。\n        if (!Util.isMobile() || (!ChatConfig.lockVoice() && !ChatConfig.mediaCard())) return;
        synchronized (LOCK) {
            try {
                JSONObject j = read();
                j.put(channel, Math.min(j.optInt(channel, 0) + 1, 99));
                j.put(KEY_LAST, channel);
                write(j);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 该频道待查看数（0 = 无红点） */
    public static int unread(String channel) {
        if (channel == null || channel.isEmpty()) return 0;
        synchronized (LOCK) {
            return read().optInt(channel, 0);
        }
    }

    /** 所有频道待查看数；只保留仍在已加入频道列表里的项，退出频道后不留幽灵红点 */
    public static Map<String, Integer> unreadMap() {
        synchronized (LOCK) {
            JSONObject j = read();
            Map<String, Integer> map = new HashMap<>();
            for (String ch : ChatConfig.channels()) {
                int n = j.optInt(ch, 0);
                if (n > 0) map.put(ch, n);
            }
            return map;
        }
    }

    public static int total() {
        int n = 0;
        for (int v : unreadMap().values()) n += v;
        return n;
    }

    /** 「优先自动切换到新消息频道」：最后来消息的频道优先，其次按已加入频道顺序取第一个有待查看数的 */
    public static String pendingChannel() {
        synchronized (LOCK) {
            JSONObject j = read();
            String last = j.optString(KEY_LAST, "");
            if (!last.isEmpty() && j.optInt(last, 0) > 0 && inChannels(last)) return last;
            for (String ch : ChatConfig.channels()) if (j.optInt(ch, 0) > 0) return ch;
            return null;
        }
    }

    /** 锁屏页显示 / 手动切到某频道后标记为已查看：清掉该频道红点，并在它就是最后来消息频道时清掉指针 */
    public static void markRead(String channel) {
        if (channel == null || channel.isEmpty()) return;
        synchronized (LOCK) {
            try {
                JSONObject j = read();
                j.remove(channel);
                if (channel.equals(j.optString(KEY_LAST, ""))) j.remove(KEY_LAST);
                write(j);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 清缓存 / 按频道清理后调用：channel 为空表示全部清 */
    public static void clear(String channel) {
        synchronized (LOCK) {
            try {
                if (channel == null || channel.isEmpty()) {
                    write(new JSONObject());
                    return;
                }
                JSONObject j = read();
                j.remove(channel);
                if (channel.equals(j.optString(KEY_LAST, ""))) j.remove(KEY_LAST);
                write(j);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean inChannels(String name) {
        for (String ch : ChatConfig.channels()) if (ch.equals(name)) return true;
        return false;
    }

    private static JSONObject read() {
        try {
            String raw = ChatConfig.lockUnreadRaw();
            if (raw != null && !raw.isEmpty()) return new JSONObject(raw);
        } catch (Throwable ignored) {
        }
        return new JSONObject();
    }

    private static void write(JSONObject j) {
        try {
            ChatConfig.lockUnreadRaw(j.toString());
        } catch (Throwable ignored) {
        }
    }
}
