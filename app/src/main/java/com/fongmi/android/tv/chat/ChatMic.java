package com.fongmi.android.tv.chat;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.DebugLog;

/**
 * 麦克风可用性判断（马先生 2026-12-14：电视接蓝牙耳机后可能有蓝牙麦克风）。
 *
 * 电视 / 盒子常年没有内置麦克风，但接上带麦克风的蓝牙耳机（蓝牙 SCO 耳机）、USB 麦克风、
 * 有线耳麦后就能录音发语音。这里只做「有没有可用的音频输入设备」的轻量判断：
 *  - API 23+ 用 AudioManager.getDevices(GET_DEVICES_INPUTS)，认内置麦克风 / 蓝牙 SCO /
 *    有线耳麦 / USB / 其它可录音输入设备；
 *  - 拿不到（老系统 / 服务异常）退回 PackageManager.hasSystemFeature(FEATURE_MICROPHONE)；
 *  - 再不行一律按「可能有」处理 —— **宁可给按钮、点下去由 ChatRecorder 兜底失败提示，
 *    也不因为检测不出就把功能藏掉**，更不许因为检测本身抛异常让 APP 崩。
 *
 * 检测结果不缓存：蓝牙耳机随时可能连上 / 断开，每次进页面或点按钮时重新查一次。
 */
public final class ChatMic {

    private static final String TAG = "Chat";

    private ChatMic() {
    }

    /** 这台设备当前有没有可能用来录音的输入设备（宽松判断，见类注释） */
    public static boolean available() {
        try {
            Context ctx = App.get();
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
                if (devices != null) {
                    for (AudioDeviceInfo d : devices) {
                        if (d == null || !d.isSource()) continue;
                        if (isMicType(d.getType())) {
                            DebugLog.d(TAG, "检测到音频输入设备：" + typeName(d.getType()) + " " + safeName(d));
                            return true;
                        }
                    }
                    // 明确列出了输入设备但都不像麦克风：仍给一次机会（蓝牙耳机可能只在连接中）
                    if (devices.length > 0) {
                        DebugLog.d(TAG, "有 " + devices.length + " 个输入设备但未识别为麦克风，仍按可用处理");
                        return true;
                    }
                }
            }
            // 拿不到设备列表：退回系统特性声明
            PackageManager pm = ctx.getPackageManager();
            boolean feature = pm != null && pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
            DebugLog.d(TAG, "输入设备列表不可用，FEATURE_MICROPHONE=" + feature + "，按可用处理");
            return true; // 宽松：检测失败不藏功能，点下去由 ChatRecorder 兜底
        } catch (Throwable e) {
            DebugLog.d(TAG, "麦克风检测异常，按可用处理：" + e);
            return true;
        }
    }

    /** 有没有明确检测到「蓝牙耳机 / 蓝牙麦克风」这类输入设备（仅用于给用户的提示文案） */
    public static boolean hasBluetoothMic() {
        try {
            AudioManager am = (AudioManager) App.get().getSystemService(Context.AUDIO_SERVICE);
            if (am == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
            AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            if (devices == null) return false;
            for (AudioDeviceInfo d : devices) {
                if (d == null || !d.isSource()) continue;
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLE_HEARING_AID) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isMicType(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_AUX_LINE:
            case AudioDeviceInfo.TYPE_IP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_HEARING_AID:
                return true;
            default:
                // FM tuner 之类明确不是麦克风的才排除；未知新型号一律放行
                return type != AudioDeviceInfo.TYPE_FM_TUNER && type != AudioDeviceInfo.TYPE_UNKNOWN;
        }
    }

    private static String typeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "内置麦克风";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "蓝牙 SCO 麦克风";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "有线耳麦";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB 音频设备";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB 耳麦";
            default: return "输入设备(" + type + ")";
        }
    }

    private static String safeName(AudioDeviceInfo d) {
        try {
            CharSequence n = d.getProductName();
            return n == null ? "" : n.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
