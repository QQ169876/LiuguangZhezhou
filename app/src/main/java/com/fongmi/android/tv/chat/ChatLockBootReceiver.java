package com.fongmi.android.tv.chat;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Util;

/**
 * 开机后恢复锁屏语音键的「后台常驻服务」（仅手机端在 AndroidManifest 注册，且默认禁用）。
 *
 * 这个组件只在用户同时打开「后台常驻服务」和「开机自动启动」时才会被 setEnabled() 启用；
 * 默认状态下系统在开机阶段根本不会拉起本 APP，符合「大部分人不需要开机启动」。
 * BOOT_COMPLETED 属于安卓允许启动前台服务的豁免场景，所以启用后能真正把服务恢复起来。
 */
public class ChatLockBootReceiver extends BroadcastReceiver {

    private static final String TAG = "ChatLock";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!Util.isMobile()) return;
        // 双保险：组件被动态禁用时系统本就不该拉起这里；万一 ROM 忽略组件状态、或用户在系统里
        // 手动启用过，再按开关判一次，绝不在用户没同意的情况下起后台服务。
        if (!ChatConfig.lockBoot() || !ChatConfig.lockForeground()
                || !ChatConfig.lockVoice() || !ChatConfig.autoPlayVoice() || !LowSpec.chat()) {
            DebugLog.d(TAG, "开机广播忽略：开关未开启");
            return;
        }
        ChatLockService.sync(context); // 内部按开关与手机端判断，幂等
    }

    /**
     * 按开关启用 / 禁用开机接收器组件。清单里默认 android:enabled="false"，
     * 用户没打开「开机自动启动」时，系统在开机阶段完全不会拉起本 APP。
     * 用 getBaseContext() 绕开 App 对 getPackageManager() 的 hook 重写，拿到系统真实 PackageManager。
     */
    public static void setEnabled(Context context, boolean on) {
        try {
            Context base = context instanceof android.content.ContextWrapper
                    ? ((android.content.ContextWrapper) context).getBaseContext() : context;
            PackageManager pm = base.getPackageManager();
            ComponentName cn = new ComponentName(base, ChatLockBootReceiver.class);
            int state = on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            // 已经是目标状态就不反复写，避免每次冷启动都去动系统组件表
            if (pm.getComponentEnabledSetting(cn) != state) {
                pm.setComponentEnabledSetting(cn, state, PackageManager.DONT_KILL_APP);
                DebugLog.d(TAG, "开机启动组件=" + (on ? "启用" : "禁用"));
            }
        } catch (Throwable e) {
            DebugLog.d(TAG, "开机启动组件设置失败 " + e);
        }
    }
}
