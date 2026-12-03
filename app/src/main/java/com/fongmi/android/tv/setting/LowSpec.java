package com.fongmi.android.tv.setting;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.chat.ChatClient;
import com.fongmi.android.tv.chat.ChatLockService;
import com.fongmi.android.tv.chat.ChatManager;
import com.fongmi.android.tv.chat.ChatOverlay;
import com.fongmi.android.tv.moontv.MoonSync;
import com.fongmi.android.tv.webdav.SyncManager;
import com.github.catvod.utils.Prefers;

/**
 * 「低配置模式」总开关 + 分项开关（马先生 2026-12-02）：TV 设置 → 播放设置里的一组。
 *
 * 老盒子 / 老电视的内存和 CPU 本来就只够解码，交流模块的 WSS 长连接、心跳、消息落库、
 * 缩略图解码，加上 WebDAV / 影视站同步、局域网推送的定时任务、大模型请求，都会在后台抢资源。
 *
 * 口径（马先生 15:12 补充「可分别设置启用、禁用，灵活设置」）：
 *   · 主开关 {@link #KEY} 默认关：关着的时候三个模块一律照常可用，升级上来行为完全不变；
 *   · 打开主开关后，下面「交流功能 / 数据同步 / 大模型」三项**默认全部禁用**，
 *     但每一项都能单独改回「启用」，互不牵连；
 *   · 子项的值会记住，主开关关掉再打开还是上一次那套组合。
 *
 * 判断请一律走 {@link #chat()} / {@link #sync()} / {@link #ai()}，别直接读 Prefers：
 * 所有闸的口径一致，分项怎么调都不用改调用方。
 *
 * 这是**本机性能设置**，不是要同步给别的设备的偏好：low_spec 前缀的键已列入
 * WebDavData.localOnly()，不进 WebDAV 同步包、不进局域网推送的「系统设置」、
 * 不进设置分享码，云端覆盖本机时也不会被抹掉。
 *
 * 保留范围：点播 / 直播 / 壁纸、播放器与解析、投屏与播放控制、内置 HTTP 服务本身、
 * 版本更新检查、崩溃日志回传、快捷码与题材词配置拉取，这些不属于交流 / 同步 / 大模型。
 */
public final class LowSpec {

    public static final String KEY = "low_spec";
    public static final String KEY_CHAT = "low_spec_chat";
    public static final String KEY_SYNC = "low_spec_sync";
    public static final String KEY_AI = "low_spec_ai";

    private LowSpec() {
    }

    /** 主开关，默认 false（关） */
    public static boolean isOn() {
        return Prefers.getBoolean(KEY);
    }

    /** 子项：主开关打开时 true = 该功能仍启用；默认 false = 禁用 */
    public static boolean chatEnabled() {
        return Prefers.getBoolean(KEY_CHAT);
    }

    public static boolean syncEnabled() {
        return Prefers.getBoolean(KEY_SYNC);
    }

    public static boolean aiEnabled() {
        return Prefers.getBoolean(KEY_AI);
    }

    public static void put(boolean on) {
        Prefers.put(KEY, on);
    }

    public static void putChat(boolean on) {
        Prefers.put(KEY_CHAT, on);
    }

    public static void putSync(boolean on) {
        Prefers.put(KEY_SYNC, on);
    }

    public static void putAi(boolean on) {
        Prefers.put(KEY_AI, on);
    }

    /** 交流功能是否可用：主开关没开一律可用；开了看「交流」子项 */
    public static boolean chat() {
        return !isOn() || chatEnabled();
    }

    /** 数据同步 / 局域网推送 / 设置分享是否可用 */
    public static boolean sync() {
        return !isOn() || syncEnabled();
    }

    /** 大模型是否可用 */
    public static boolean ai() {
        return !isOn() || aiEnabled();
    }

    /** 当前配置签名：首页 / 设置页用它判断开关组合有没有变，变了才重建入口 */
    public static String state() {
        return isOn() + "|" + chatEnabled() + "|" + syncEnabled() + "|" + aiEnabled();
    }

    /** 入口被低配置模式拦下时给一句提示，避免「点了没反应」 */
    public static void block(android.app.Activity activity) {
        if (activity == null) return;
        try {
            android.widget.Toast.makeText(activity, com.fongmi.android.tv.R.string.low_spec_blocked,
                    android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 主开关或任一子项变动后调用：三个模块各自对齐当前状态，立刻生效，不用重启 App。
     * 各模块的 start / boot 都是幂等的；ChatManager.watchNetwork() 也防了重复注册。
     * 大模型没有常驻任务，AiSetting.isEnabled() / ready() 实时读 ai()，无需启停。
     * 即便这里漏了，各模块入口还有一层硬闸，不会有后台任务偷跑。
     */
    public static void apply() {
        try {
            if (chat()) {
                ChatManager.get().init();
            } else {
                ChatClient.get().stop();
                ChatOverlay.get().detach();
            }
            if (sync()) {
                SyncManager.boot();
                MoonSync.boot();
            } else {
                SyncManager.shutdown();
                MoonSync.shutdown();
            }
            // 锁屏语音键也跟着「交流功能」这一项立即启停：低配模式把交流关掉时，
            // 亮屏监听（常驻服务或进程内接收器）要马上停，别留一条没用的通知在栏里（仅手机端，内部会判）。
            ChatLockService.sync(App.get());
        } catch (Throwable ignored) {
        }
    }
}
