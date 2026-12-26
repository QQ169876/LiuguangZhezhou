package com.fongmi.android.tv.webdav;

import android.os.SystemClock;

import com.fongmi.android.tv.chat.ChatClient;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.moontv.MoonSetting;
import com.fongmi.android.tv.moontv.MoonSync;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;

import org.json.JSONObject;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 同步指令：设备 A 改完收藏/记录后，经交流服务给「同频道、同同步账号」的设备 B 发一个
 * 极简控制信号，B 收到立刻触发一次本地同步，把「数十秒周期巡检」压到秒级。
 *
 * 硬约束（马先生）：
 *  - 只在交流服务「已配置且可用」、且本机开了 WebDAV / 影视站任一同步时才会发；
 *  - 指令不落库、不产生气泡、不计未读，绝不出现在交流消息列表里；
 *  - payload 只带一个同步账号指纹（md5），不传任何记录数据。
 *
 * 通道设计（马先生 2026-12-26 定，一劳永逸）：
 *  服务端预留「指令类」特征 kind=cmd，只做转发、不落库、不参与历史、不渲染；具体指令
 *  类型由端到端加密 payload 里的 op 字段细分。以后新增任何指令类型都走 cmd + 新 op，
 *  服务端不用再改。这里同步指令 = cmd + op="sync"。
 */
public final class SyncNudge {

    /** 外层消息 kind：指令类统一入口（服务端据此识别「只转发不落库」） */
    public static final String WIRE_KIND = "cmd";
    /** 内层 payload 的 op 字段：同步指令的子类型 */
    public static final String OP = "sync";

    private static final long SEND_DEBOUNCE = 2000L;   // 发送侧：2 秒内只发一次
    private static final long RECV_DEBOUNCE = 2000L;   // 接收侧：2 秒内只响应一次
    private static volatile long lastSend;
    private static volatile long lastRecv;

    private SyncNudge() {
    }

    /** 判断一条已解密的 payload 是不是同步指令（供 ChatClient 在落库前拦截） */
    public static boolean isSyncCommand(String plainPayload) {
        if (plainPayload == null || plainPayload.isEmpty()) return false;
        try {
            return OP.equals(new JSONObject(plainPayload).optString("op", ""));
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 发送侧：记录落库（Keep/History 的 save/delete）时已经 touch()，这里追加一条广播。
     * 由 SyncManager.touch() 与 MoonSync.touch() 在置脏后调用。
     */
    public static void push() {
        try {
            if (!LowSpec.chat()) return;
            if (!ChatClient.get().connected()) return;
            String channel = ChatConfig.channel();
            if (channel.isEmpty()) return;
            // 只有开了任一同步才值得广播；没开同步的设备不响应，发了也是空转
            if (!WebDavSetting.isSyncable() && !MoonSetting.isSyncable()) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastSend < SEND_DEBOUNCE) return;
            lastSend = now;
            JSONObject payload = new JSONObject();
            payload.put("op", OP);
            payload.put("scope", scopeFingerprint());
            ChatClient.get().sendMessage(channel, WIRE_KIND, payload.toString(), null,
                    UUID.randomUUID().toString().replace("-", ""));
            DebugLog.d("Sync", "同步指令已广播 ch=" + channel);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 接收侧：ChatClient.onRemote 识别到 sync_cmd 时调用（调用前已确认不进消息落库链路）。
     * 校验本机也开了同步 + 同步账号指纹匹配，才触发本地同步。
     */
    public static void receive(String payload) {
        try {
            if (!LowSpec.sync()) return;
            if (!WebDavSetting.isSyncable() && !MoonSetting.isSyncable()) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastRecv < RECV_DEBOUNCE) return;
            // 指纹匹配：只有同一同步账号的设备才算「同一拨数据」，避免同频道不同账号互相串
            String fp = scopeFingerprint();
            if (payload != null && !payload.isEmpty()) {
                try {
                    String remote = new JSONObject(payload).optString("scope", "");
                    if (!remote.isEmpty() && !remote.equals(fp)) {
                        DebugLog.d("Sync", "同步指令账号不匹配，忽略");
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
            lastRecv = now;
            // 分别触发两条同步，各自的 silent() 内部会再校验开关，不会误触发
            if (WebDavSetting.isSyncable()) SyncManager.nudge();
            if (MoonSetting.isSyncable()) MoonSync.nudge();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 同步账号指纹：WebDAV 用 url|user，影视站用 base|user，取非空的那条做 md5。
     * 两台设备同一个账号，指纹一致；不同账号（哪怕同频道）指纹不同，天然隔离。
     */
    private static String scopeFingerprint() {
        String scope = "";
        if (WebDavSetting.isSyncable()) scope = WebDavSetting.getScope();
        if (scope.isEmpty() && MoonSetting.isSyncable()) scope = MoonSetting.getScope();
        if (scope.isEmpty()) return "";
        return md5(scope);
    }

    private static String md5(String s) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] data = digest.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(data.length * 2);
            for (byte item : data) sb.append(String.format("%02x", item));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
