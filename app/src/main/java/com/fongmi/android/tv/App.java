package com.fongmi.android.tv;

import com.fongmi.android.tv.setting.LowSpec;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.os.HandlerCompat;

import com.fongmi.android.tv.utils.AliveBeat;
import com.fongmi.android.tv.utils.BingeWords;
import com.fongmi.android.tv.utils.CrashReporter;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PlayWatchdog;
import com.fongmi.android.tv.utils.ShortcutConfig;
import com.fongmi.android.tv.utils.SyncStatus;
import com.fongmi.hook.Hook;
import com.fongmi.android.tv.exception.CrashGuard;
import com.fongmi.android.tv.moontv.MoonSync;
import com.fongmi.android.tv.webdav.SyncManager;
import com.github.catvod.Init;
import com.google.gson.Gson;

public class App extends Application implements Application.ActivityLifecycleCallbacks {

    private static volatile App instance;

    private final Handler handler;
    private final Gson gson;
    private final long time;

    private Activity activity;
    private Hook hook;
    private int foreground;

    public App() {
        instance = this;
        gson = new Gson();
        time = System.currentTimeMillis();
        handler = HandlerCompat.createAsync(Looper.getMainLooper());
    }

    public static App get() {
        return instance;
    }

    public static Gson gson() {
        return get().gson;
    }

    public static long time() {
        return get().time;
    }

    public static Activity activity() {
        return get().activity;
    }

    public static void post(Runnable runnable) {
        get().handler.post(runnable);
    }

    public static void post(Runnable runnable, long delayMillis) {
        get().handler.removeCallbacks(runnable);
        if (delayMillis >= 0) get().handler.postDelayed(runnable, delayMillis);
    }

    public static void removeCallbacks(Runnable runnable) {
        get().handler.removeCallbacks(runnable);
    }

    public static void removeCallbacks(Runnable... runnable) {
        for (Runnable r : runnable) get().handler.removeCallbacks(r);
    }

    public void setHook(Hook hook) {
        this.hook = hook;
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        Init.set(base);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Notify.createChannel();
        // 锁屏语音键（仅手机端）：按本机三个开关对齐监听形态，默认「仅 APP 运行期间有效」，
        // 不启任何 Service、不自启；只有用户开过「后台常驻服务」才恢复常驻前台服务。
        // sync 内部先判 Util.isMobile()，TV 端直接返回；再判 LowSpec.chat()，低配模式关掉交流时不监听。
        // 后台启动前台服务若被系统限制（安卓 12+），sync 里已兜住异常，下次进设置页或开机广播会补上。
        com.fongmi.android.tv.chat.ChatLockService.sync(this);
        // 锁屏媒体卡片（仅手机端、默认开）：与上面的全屏锁屏页是两条独立路子。
        // 稍等一会再挂卡片，避开冷启动那一段 Room / 通知渠道初始化的争用；sync 内部还会再判
        // Util.isMobile() / LowSpec.chat() / 通知权限，TV 端与未授权时零开销。
        if (com.fongmi.android.tv.utils.Util.isMobile())
            App.post(() -> com.fongmi.android.tv.chat.ChatMediaCard.get().sync(), 2000);
        registerActivityLifecycleCallbacks(this);
        SyncStatus.install(this); // 同步状态浮层要跟着页面走，先挂上生命周期
        Updater.prewarm(); // 版本检测提前：先悄悄探一次版本文件，等进首页要检查更新时直接出结果
        Updater.watch();   // 刚开机网络常常还没通，那次预热是白跑的；盯着网络，一通上来就补探一次
        Updater.scheduleHourly(); // 运行期间每 10 分钟查一次并后台静默下载；启动那次检查仍由首页 start() 发起
        CrashGuard.install();
        watchMemory(); // 系统内存吃紧/回收时留一条带堆大小的记录，用来分辨是被系统杀还是 native 崩
        PlayWatchdog.check(); // 上次是不是「播着播着就没了」：是的话留一份日志并（MPV 时）自动降级
        CrashReporter.schedule(this); // 上次的崩溃日志后台回传归档网盘，传完即删
        AliveBeat.start(); // 存活心跳：进程无声消失时，日志里最后一行就是死亡时刻
        if (LowSpec.sync()) { SyncManager.boot(); MoonSync.boot(); }
        if (LowSpec.chat()) com.fongmi.android.tv.chat.ChatManager.get().init(); // 交流模块：连接中继、清理过期附件
        // 交流服务器启动测速：三个平替域名并发探 /health，按当前网络挑最快入口（只影响本机，不进同步）。
        // 放这里是因为 ChatManager 已起完连接；测速在后台线程、结果延迟落地，不阻塞冷启动。
        com.fongmi.android.tv.chat.ChatServerProbe.boot();
        ShortcutConfig.boot(); // 服务器上的快捷码配置：后台拉一次，取到就覆盖内置默认值（不用发版）
        BingeWords.boot();     // 刷剧题材提示词：启动先让本地缓存生效，再后台拉共享文档（拉不到用内置默认）
    }

    /**
     * 内存体检：Android 6 这种小内存盒子，被系统杀（LMK）之前一定会先收到 trim/lowMemory。
     * 记下来，就能把「内存不够被杀」和「解码器 native 崩」区分开——两者表现都是直接重启、没堆栈。
     */
    private void watchMemory() {
        registerComponentCallbacks(new android.content.ComponentCallbacks2() {
            @Override
            public void onTrimMemory(int level) {
                DebugLog.d("Mem", "系统要回收内存 level=" + level + " " + PlayWatchdog.mem());
            }

            @Override
            public void onLowMemory() {
                DebugLog.d("Mem", "系统内存告急 " + PlayWatchdog.mem());
            }

            @Override
            public void onConfigurationChanged(android.content.res.Configuration config) {
            }
        });
    }

    @Override
    public PackageManager getPackageManager() {
        return hook != null ? hook : getBaseContext().getPackageManager();
    }

    @Override
    public String getPackageName() {
        return hook != null ? hook.getPackageName() : getBaseContext().getPackageName();
    }

    @Override
    public void onActivityResumed(@NonNull Activity activity) {
        CrashGuard.reassert(); // 加固壳可能在任意时刻抢走默认兜底，见 CrashGuard.reassert 注释
        CrashReporter.tick(this); // 有些崩溃不重启进程，借页面恢复把日志补传出去
        if (activity != activity()) this.activity = activity;
        // 交流：任何页面都挂上全局新消息浮层；顺手确保 WS 在线（断连时立即重连，不等退避）
        if (LowSpec.chat()) {
            com.fongmi.android.tv.chat.ChatOverlay.get().attach(activity);
            com.fongmi.android.tv.chat.ChatClient.get().ensureConnected();
        }
        // ③ 进首页/收藏/历史/分类页时立刻补探一次云端版本，别等巡检周期（12-16 同步提效）
        com.fongmi.android.tv.webdav.SyncManager.onPageEnter(activity);
        DebugLog.d("Lifecycle", name(activity) + " onResume");
    }

    @Override
    public void onActivityPaused(@NonNull Activity activity) {
        if (activity == activity()) this.activity = null;
        DebugLog.d("Lifecycle", name(activity) + " onPause");
    }

    @Override
    public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
        DebugLog.d("Lifecycle", name(activity) + " onCreate");
    }

    @Override
    public void onActivityDestroyed(@NonNull Activity activity) {
        DebugLog.d("Lifecycle", name(activity) + " onDestroy");
    }

    @Override
    public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
    }

    @Override
    public void onActivityStarted(@NonNull Activity activity) {
        ++foreground;
        DebugLog.d("Lifecycle", name(activity) + " onStart");
    }

    @Override
    public void onActivityStopped(@NonNull Activity activity) {
        DebugLog.d("Lifecycle", name(activity) + " onStop");
        if (--foreground > 0) return;
        if (LowSpec.sync()) MoonSync.exit(); // 退到后台时补一次同步
    }

    private static String name(Activity activity) {
        return activity == null ? "null" : activity.getClass().getSimpleName();
    }
}