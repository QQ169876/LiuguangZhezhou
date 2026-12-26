package com.fongmi.android.tv.webdav;

import android.os.SystemClock;
import android.util.Log;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.bean.Backup;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Star;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.moontv.MoonSync;
import com.fongmi.android.tv.sync.Owner;
import com.fongmi.android.tv.sync.SyncGuard;

import com.fongmi.android.tv.utils.ConfigCache;
import com.fongmi.android.tv.utils.CookieStore;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.SpiderVault;
import com.fongmi.android.tv.utils.SyncStatus;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.utils.Prefers;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.json.JSONArray;
import org.json.JSONObject;

public class SyncManager {

    private static final String TAG = SyncManager.class.getSimpleName();
    private static final String BASELINE = "webdav-baseline.json";
    private static final int MAX_SIZE = 6 * 1024 * 1024;

    private static final int PLAY_PERIOD = 30;
    private static final long PLAY_IDLE = 60 * 1000L;
    /** 等用户对「批量删除确认」弹窗表态的最长时间（秒）：超时按误删处理，删除不生效 */
    private static final long ANSWER_TIMEOUT = 60;

    /**
     * 周期巡检：定时器固定每 POLL_TICK 秒跑一次 pollTick，由它按"上次探测 + 当前档位间隔"
     * 决定是否真发 PROPFIND，不用重建定时器、档位切换自然生效（马先生 12-16 觉得延时高）。
     * 档位：前台且能看见同步结果的页面 10 秒、其它前台 20 秒、后台/锁屏 2 分钟（后台不提频）。
     * PROPFIND 只问版本、不下载正文，前台几秒一发的开销可忽略；真正全量同步仍由
     * busy/quietUntil/polling 闸门防重入，不会跟着变频繁。
     */
    private static final int POLL_TICK = 4;
    private static final long POLL_FAST_GAP = 3500L; // 前台可见页面提速（原 9s），必须明显小于 POLL_TICK，否则调度抖动退化成 2 轮
    private static final long POLL_NORMAL_GAP = 20 * 1000L;
    private static final long POLL_BACKGROUND_GAP = 120 * 1000L;
    /** 服务器不给版本属性时的兜底：最多 5 分钟才空跑一次完整同步 */
    private static final long POLL_FALLBACK_GAP = 5 * 60 * 1000L;
    private static final AtomicBoolean polling = new AtomicBoolean(false);
    private static final AtomicLong lastProbe = new AtomicLong();
    private static final AtomicLong lastFallback = new AtomicLong();

    private static final AtomicBoolean busy = new AtomicBoolean(false);
    /** 12-17 防误删瞬时状态闸：连续命中次数。只挡第一轮，第二轮库仍空说明是真清空，放行正常流程 */
    private static final java.util.concurrent.atomic.AtomicInteger emptyLocalGuard = new java.util.concurrent.atomic.AtomicInteger();
    private static final AtomicBoolean dirty = new AtomicBoolean(false);
    private static final AtomicInteger failures = new AtomicInteger();
    private static final AtomicLong playMark = new AtomicLong();
    private static final int MAX_FAIL = 3;
    /** 确定性失败（云端文件读不出来 / 配置没填 / 没选方向）的冷却截止时刻：
     *  这类错误重试一万次结果一样，后台别每 15~30 秒撞一次墙、还反复亮「同步失败」浮层。 */
    private static final AtomicLong quietUntil = new AtomicLong();
    private static final long QUIET_MS = 10 * 60 * 1000L;

    /** 用户改了配置 / 手动同步成功：立刻解除冷却，让自动同步恢复 */
    private static void clearQuiet() {
        quietUntil.set(0);
    }
    /** 老版本留下「旧账号归属标记」的一次性归位，只跑一次，不每次同步都改账本 */
    private static final String KEY_ADOPT = "webdav_owner_adopt_2";
    private static ScheduledFuture<?> future;
    private static ScheduledFuture<?> playTask;
    private static ScheduledFuture<?> pollTask;

    public interface Listener {
        void done(boolean success, String message);
    }

    /**
     * 基线按「同步标识」分开存。
     * 以前全设备共用一个 webdav-baseline.json：换了个同步标识（或换服务器、换目录），
     * 三向合并拿的还是上一个标识的账，本机旧数据就被当成「云端少了」或者「本机多了」，
     * 一同步就把另一个人的记录糊进来。现在一个身份一份基线，各算各的。
     * 老文件（不带身份后缀）升级上来时自动认领为当前身份那份。
     */
    private static File getBaseline() {
        File current = Owner.baseline();
        File legacy = new File(App.get().getFilesDir(), BASELINE.concat(".json"));
        if (!current.exists() && legacy.exists() && legacy.renameTo(current)) {
            Log.i(TAG, "Baseline migrated to current identity");
        }
        return current;
    }

    public static void boot() {
        if (!LowSpec.sync()) return;
        clearQuiet();
        post(15);          // 开机后照旧先来一趟完整同步
        startPoll();       // 之后常驻周期巡检，别的设备改了也能拉过来
    }

    /** 低配置模式：取消排队中的自动同步、播放期同步与周期巡检 */
    public static synchronized void shutdown() {
        clearQuiet();
        cancel();
        stopPlayback();
        stopPoll();
    }

    public static void touch() {
        if (!LowSpec.sync()) return;
        // 没开 WebDAV 同步：本机播放记录完全走原有的、基于点播源的逻辑，
        // 连 dirty 标记都不置（普通用户存/删记录不该惊动同步）。
        if (!WebDavSetting.isSyncable()) return;
        if (MoonSync.isWriting()) return; // 站点同步写库时不反向触发
        dirty.set(true);
        post(20);
        SyncNudge.push();
    }

    /**
     * 播放器每秒调一次：说明还在看着，就开一个 30 秒一轮的后台同步，
     * 让播放进度跟着往前走，别的设备接着看能从这儿续上。
     * 一分钟没再跳时间就当是看完了，自己收摊。
     */
    public static synchronized void playback() {
        if (!LowSpec.sync()) return;
        if (!playable()) return;
        playMark.set(System.currentTimeMillis());
        if (playTask != null && !playTask.isDone()) return;
        playTask = Task.scheduler().scheduleAtFixedRate(SyncManager::playTick, PLAY_PERIOD, PLAY_PERIOD, TimeUnit.SECONDS);
    }

    private static void playTick() {
        if (!playable()) {
            stopPlayback();
            return;
        }
        if (System.currentTimeMillis() - playMark.get() > PLAY_IDLE) {
            stopPlayback();
            return;
        }
        if (!dirty.get()) return; // 这半分钟没动静就别白跑一趟
        silent();
    }

    private static synchronized void stopPlayback() {
        if (playTask != null) playTask.cancel(false);
        playTask = null;
    }

    public static boolean isBusy() {
        return busy.get();
    }

    private static boolean playable() {
        if (!WebDavSetting.isSyncable() || !WebDavSetting.isAuto()) return false;
        return !WebDavSetting.isSwitch(); // 目标换过还没选方向，先不动数据
    }

    private static synchronized void post(long delaySeconds) {
        if (!LowSpec.sync()) { cancel(); return; }
        if (!playable()) return;
        cancel();
        future = Task.scheduler().schedule(SyncManager::silent, delaySeconds, TimeUnit.SECONDS);
    }

    private static synchronized void cancel() {
        if (future != null) future.cancel(false);
        future = null;
    }

    /** 常驻周期巡检：一个进程只挂一条，重复 boot() 不会叠出好几条定时器 */
    private static synchronized void startPoll() {
        if (!LowSpec.sync()) return;
        if (pollTask != null && !pollTask.isDone()) return;
        pollTask = Task.scheduler().scheduleAtFixedRate(SyncManager::pollTick, POLL_TICK, POLL_TICK, TimeUnit.SECONDS);
        DebugLog.d("Sync", "WebDAV 周期巡检已启动：每 " + POLL_TICK + " 秒一轮（前台 4/20 秒、后台 2 分钟分级）");
    }

    private static synchronized void stopPoll() {
        if (pollTask != null) pollTask.cancel(false);
        pollTask = null;
    }

    /**
     * 一轮巡检：只发一个 PROPFIND 问版本，不下载 90KB 正文。
     * 定时任务跑在单线程 scheduler 上，真正干活丢到线程池，别让一次网络等待把
     * 播放期同步、延迟同步这些定时任务全堵住。
     */
    private static void pollTick() {
        try {
            if (!LowSpec.sync()) { stopPoll(); return; }
            if (!playable()) return;
            if (SystemClock.elapsedRealtime() < quietUntil.get()) return;
            if (busy.get() || polling.get()) return;
            long now = System.currentTimeMillis();
            // 分级间隔：后台/锁屏 2 分钟（不提频）；前台能看见同步结果的页面 3.5 秒、其它 20 秒
            long gap = pollGap();
            if (now - lastProbe.get() < gap) return;
            lastProbe.set(now);
            if (!polling.compareAndSet(false, true)) return;
            Task.execute(SyncManager::pollRemote);
        } catch (Throwable ignored) {
            // scheduleAtFixedRate 里抛一次异常，后面所有轮次都会被静默取消，必须兜住
        }
    }

    /**
     * ③ 进入能看见同步结果的页面时补探一次（马先生 12-16）：切到历史/收藏/首页那刻
     * 最容易察觉数据陈旧，不等 10 秒巡检，立刻问一次云端版本。
     * 只发 PROPFIND、真变了才 silent()；2 秒节流避免弹窗/来回切页面反复探。
     */
    public static void onPageEnter(android.app.Activity act) {
        if (act == null || !LowSpec.sync() || !playable()) return;
        if (SystemClock.elapsedRealtime() < quietUntil.get()) return;
        if (!isSyncVisiblePage(act)) return;
        long now = System.currentTimeMillis();
        if (now - lastProbe.get() < 2000L) return;
        lastProbe.set(now);
        if (!polling.compareAndSet(false, true)) return;
        Task.execute(SyncManager::pollRemote);
    }

    /** 当前档位的探测间隔（毫秒）：后台不提频，前台按"能不能看见同步结果"分两档 */
    private static long pollGap() {
        android.app.Activity act = App.activity();
        if (act == null) return POLL_BACKGROUND_GAP;
        return isSyncVisiblePage(act) ? POLL_FAST_GAP : POLL_NORMAL_GAP;
    }

    /**
     * 能看见同步结果的页面：两端首页、收藏、历史、点播分类页。
     * 按类名简单名白名单判断，不用改各页面代码、也不受 flavor 包名差异影响。
     */
    private static boolean isSyncVisiblePage(android.app.Activity act) {
        String name = act.getClass().getSimpleName();
        return "HomeActivity".equals(name) || "KeepActivity".equals(name)
                || "HistoryActivity".equals(name) || "VodActivity".equals(name);
    }

    private static void pollRemote() {
        try {
            if (!LowSpec.sync() || !playable()) return;
            if (SystemClock.elapsedRealtime() < quietUntil.get()) return;
            String url = WebDavSetting.getFileUrl();
            String stamp;
            String mainStamp = "";
            try {
                // 登录态拆到独立 spider.json 后两个文件都得探：只探主文件的话，
                // 别的设备改了登录态而主文件没变，这边 stamp 不变就永远不触发同步。
                // 拼成一个字符串存进原有的单一 stamp 槽，不新增配置键；
                // 老版本存的单个 stamp 天然不等于新组合，会多触发一次同步后自动对齐。
                mainStamp = WebDav.stamp(url);
                String spider = "";
                try {
                    spider = WebDav.stamp(WebDavSetting.getSpiderFileUrl());
                } catch (Throwable ignored) {
                    // spider 文件还没建 / 探测失败：不当成失败，按主文件单独判
                }
                stamp = mainStamp + "|" + spider;
            } catch (Throwable e) {
                // 探测失败（网络抖动 / 服务器不支持 PROPFIND 属性）：不惊动用户，也不算进
                // 「连续失败」把自动同步关掉，等下一轮；真要查有 DebugLog 一行。
                DebugLog.d("Sync", "周期巡检探测跳过：" + describe(e));
                return;
            }
            if (mainStamp.isEmpty()) {
                // 服务器没给 ETag / 修改时间：退化成低频完整同步，别 30 秒白跑一趟
                if (System.currentTimeMillis() - lastFallback.get() < POLL_FALLBACK_GAP) return;
                lastFallback.set(System.currentTimeMillis());
                DebugLog.d("Sync", "周期巡检：服务器未给版本属性，按低频兜底同步");
                silent();
                return;
            }
            String known = WebDavSetting.getStamp();
            if (stamp.equals(known)) return; // 云端没变：整轮跳过，连正文都不下载
            WebDavSetting.putStamp(stamp);
            DebugLog.d("Sync", "周期巡检：云端有更新，触发一次同步");
            silent();
        } catch (Throwable ignored) {
            // 巡检自己绝不能把定时线程带崩
        } finally {
            polling.set(false);
        }
    }

    /**
     * 交流服务「同步指令」触发：别的设备改完记录后经交流频道广播一条 sync_cmd，
     * 本机收到就立刻拉一次，把「数十秒被动巡检」压成秒级。纯客户端触发，同步逻辑不变。
     */
    public static void nudge() {
        if (!LowSpec.sync()) return;
        if (!WebDavSetting.isSyncable()) return;
        silent();
    }

    private static void silent() {
        if (!LowSpec.sync()) return;
        // 冷却中：上一趟撞的是「云端文件损坏 / 配置没填」这种不会自愈的确定性错误，
        // 10 分钟内别再空转重试，也别反复亮失败浮层。用户改配置或手动同步成功会立刻解除。
        if (SystemClock.elapsedRealtime() < quietUntil.get()) return;
        // 定时任务排队时还开着同步，跑起来之前用户可能已经把地址清了/关了开关：再挡一次，
        // 空配置下绝不带着空地址去建连，也不碰本机记录。
        if (!WebDavSetting.isSyncable()) return;
        // 定时任务是在 post()/playTick() 里排的，排队那一刻可能还没换同步目标；
        // 等这 15~20 秒里用户改了地址/账号/标识，触发时 isSwitch 已经变 true。
        // 这里必须再挡一次，否则自动同步会带着旧归属账本把本机记录全判成「别人的」。
        if (WebDavSetting.isSwitch()) return;
        adoptOnce();
        if (!busy.compareAndSet(false, true)) return;
        SyncStatus.begin(R.string.sync_status_webdav); // 让用户在右下角看见这一趟在跑
        try {
            // 周期巡检拉下来的这一趟：本机没有待推改动就只落库、不写回云端。
            // 否则 A 写一次 B 探到变化再写一次，两台设备会永远互刷 ETag。
            doSync(dirty.get());
            failures.set(0);
            dirty.set(false);
            SyncStatus.finish(R.string.sync_status_webdav, true);
        } catch (Throwable e) {
            Log.w(TAG, "Auto sync failed", e);
            if (isConnectFailure(e)) {
                // 网络类失败能自愈：照常累计、亮一次失败浮层，交给 onFail 决定要不要关自动同步
                onFail(e);
                SyncStatus.finish(R.string.sync_status_webdav, false);
            } else {
                // 云端文件损坏 / 配置没填 / 没选方向：不是「连不上」，重试也没用。
                // 只亮这一次浮层，然后冷却 10 分钟；期间 silent() 直接返回，不再撞墙、不再刷提示。
                quietUntil.set(SystemClock.elapsedRealtime() + QUIET_MS);
                DebugLog.d("Sync", "自动同步冷却 10 分钟（确定性失败，非网络问题）：" + describe(e));
                SyncStatus.finish(R.string.sync_status_webdav, false);
            }
        } finally {
            busy.set(false);
        }
    }

    /**
     * 连续连不上就别再闷头重试了：关掉自动同步并提示一声，
     * 让用户自己去设置里核对地址、账号，确认没问题再手动开。
     * ⚠️ 只有「连不上」这一类才算数：云端文件损坏、配置没填、没选同步方向都是
     * 数据/配置问题，重试一万次也一样，把它们当成连不上既会误报「请核对地址账号」，
     * 还会把自动同步直接关掉，本机数据从此冻住（马先生 2026-12-03 TV 网盘日志定位）。
     */
    private static synchronized void onFail(Throwable e) {
        if (!isConnectFailure(e)) return;
        if (failures.incrementAndGet() < MAX_FAIL) return;
        failures.set(0);
        if (!WebDavSetting.isAuto()) return;
        WebDavSetting.putAuto(false);
        cancel();
        stopPlayback();
        App.post(() -> Notify.show(R.string.webdav_auto_stop));
    }

    /**
     * 是不是「连不上 / 服务器没正常响应」。沿整条 cause 链找网络类异常：
     * WebDav 的 GET/PUT 失败、Auth failed、超时、DNS 解析失败等都是 IOException。
     * 云端文件损坏、配置不全、同步方向没选这些抛的是普通 Exception，一律不算连不上。
     * 影视站同步复用同一个判定，两边行为保持一致。
     */
    public static boolean isConnectFailure(Throwable e) {
        for (Throwable t = e; t != null; ) {
            if (t instanceof java.io.IOException) return true;
            Throwable next = t.getCause();
            if (next == t) break; // 防异常链自环
            t = next;
        }
        return false;
    }

    /**
     * 换了同步地址、目录或账号：作废旧基线，
     * 下次同步按本机与云端两边最新的数据重新合并。
     */
    public static void resetBase() {
        clearQuiet(); // 换了地址 / 账号 / 同步标识，旧的错误状态作废，允许自动同步立刻重试
        File file = getBaseline();
        if (file.exists()) file.delete();
    }

    public static void sync(Listener listener) {
        if (!switchConfirmed(listener)) return;
        Task.execute(() -> notify(listener, () -> doSync(true)));
    }

    public static void push(Listener listener) {
        if (!switchConfirmed(listener)) return;
        Task.execute(() -> notify(listener, () -> doPush()));
    }

    public static void pull(Listener listener) {
        if (!switchConfirmed(listener)) return;
        Task.execute(() -> notify(listener, () -> doPull()));
    }

    /**
     * 换过同步地址/账号/标识却还没在设置里选「以哪边为准」时，不许闷头跑同步。
     * 旧行为只在设置对话框点同步时才弹方向确认，别的入口（自动、快捷入口）直接调 sync/push/pull 会绕过；
     * 而 participate() 会把本机原有记录全判成上一个账号的、一条都不带，
     * 一轮下来用户看到的就是「同步完记录没了」（2026-11-11 TV 那次）。
     * 这里拦下来让他去设置里选一次方向：选完 putConfirm()，本闸自动放行，正常同步照旧。
     */
    private static boolean switchConfirmed(Listener listener) {
        if (!LowSpec.sync()) { done(listener, false, ResUtil.getString(R.string.low_spec_blocked)); return false; }
        // 手动同步只认「地址填没填」：配了地址就以网络数据为准，哪怕自动同步开关没开也放行。
        // 空地址直接给一句人话提示收工，别带着空地址去建连（自动同步另有 isSyncable 把关）。
        if (!WebDavSetting.isValid()) {
            // 地址没填和「同步标识被清空」要分开提示，别让后者显示成「请填写地址」
            done(listener, false, ResUtil.getString(WebDavSetting.hasFolder()
                    ? R.string.webdav_empty : R.string.webdav_folder_required));
            return false;
        }
        if (!WebDavSetting.isSwitch()) return true;
        done(listener, false, ResUtil.getString(R.string.webdav_switch_wait));
        return false;
    }

    /**
     * 升级上来的一次性归位：目标已经确认过（isSwitch=false），归属账本却还挂着旧账号的标记，
     * 会让本机记录被 participate() 静默排除、看着像丢了。清一次账本，本机记录全算当前账号的。
     * 还没选方向的（isSwitch=true）不在这儿动，交给设置里的「以哪边为准」确认流程。
     */
    private static void adoptOnce() {
        if (Prefers.getBoolean(KEY_ADOPT, false)) return;
        if (WebDavSetting.isSwitch()) return; // 还没选方向：这次不判、也不把一次性机会用掉，等确认完再归位
        Prefers.put(KEY_ADOPT, true);
        if (!Owner.hasForeign(Owner.DAV)) return;
        Owner.adopt(Owner.DAV);
        DebugLog.d("Sync", "同步目标已确认：本机旧归属记录归位到当前账号");
    }

    private static void notify(Listener listener, Action action) {
        adoptOnce();
        if (!busy.compareAndSet(false, true)) {
            done(listener, false, ResUtil.getString(R.string.webdav_busy));
            return;
        }
        String message;
        try {
            message = action.run();
        } catch (Throwable e) {
            Log.w(TAG, "WebDAV action failed", e);
            String error = ResUtil.getString(R.string.webdav_fail) + " " + describe(e);
            // 手动同步失败只把原因回显给用户，不动「连续失败」计数、更不关自动同步。
            // 用户当场就看见提示、自己会重试；「连不上就关自动同步」是给后台静默重试
            // 准备的防打扰机制，不该被设置页里连点几下触发（2026-12-03 TV 网盘日志）。
            done(listener, false, error);
            return;
        } finally {
            busy.set(false);
        }
        failures.set(0);
        dirty.set(false);
        clearQuiet(); // 手动同步跑通了，云端文件已恢复正常，自动同步不必再冷却
        String result = message;
        done(listener, true, result);
    }


    /**
     * 回调兜一层：拿到结果的那一刻监听器可能已经随页面没了，别让这里把整个 App 带崩。
     *
     * ⚠️ 2026-10-14 线上崩过一次：TV 上关掉同步对话框后弹的「有操作风险 → 从云端覆盖本机」，
     * 同步跑完往回回调时对话框 Fragment 已经分离，回调里 getString() 直接抛
     * IllegalStateException("Fragment not attached to a context")。根因在对话框那边已经修好，
     * 这里再加一道：同步结果的回调永远不许把 App 带崩，最多丢一句提示。
     */
    private static void done(Listener listener, boolean success, String message) {
        if (listener == null) return;
        App.post(() -> {
            try {
                listener.done(success, message);
            } catch (Throwable e) {
                Log.w(TAG, "Sync listener crashed", e);
            }
        });
    }

    private interface Action {
        String run() throws Exception;
    }

    private static String describe(Throwable e) {
        Throwable cause = WebDav.root(e);
        String message = cause.getMessage();
        return message == null || message.isEmpty() ? cause.getClass().getSimpleName() : message;
    }

    /* ---------- actions ---------- */

    /**
     * 本机这份要参与本次同步的数据：只带上「属于当前同步标识」的
     * （没打过归属标记的本机自己看的也算），别的同步标识的一条都不带，
     * 也不让它们出现在后面那个「本机有、云端没有就删掉」的比较里。
     *
     * @param takeover true = 明确的「用本机覆盖云端」，整份搬过去不看旧归属
     */
    private static WebDavData participate(boolean takeover, JSONObject bookRecord, JSONObject bookFavorite) {
        WebDavData data = WebDavData.create();
        Backup backup = data.getData();
        List<History> history = new ArrayList<>();
        int excludedHistory = 0;
        for (History item : backup.getHistory()) {
            String name = Owner.key(item.getKey(), Owner.RECORD);
            if (name == null) {
                history.add(item);
            } else if (takeover || !Owner.foreign(Owner.DAV, bookRecord, name)) {
                history.add(item);
            } else {
                excludedHistory++;
            }
        }
        List<Keep> keep = new ArrayList<>();
        int excludedKeep = 0;
        for (Keep item : backup.getKeep()) {
            String name = Owner.key(item.getKey(), Owner.FAVORITE);
            if (name == null) {
                keep.add(item);
            } else if (takeover || !Owner.foreign(Owner.DAV, bookFavorite, name)) {
                keep.add(item);
            } else {
                excludedKeep++;
            }
        }
        List<History> mergedHistory = accountHistory(history);
        List<Keep> mergedKeep = accountKeep(keep);
        backup.setHistory(mergedHistory);
        backup.setKeep(mergedKeep);
        DebugLog.d("Sync", "本机参与：记录 " + history.size() + " 条收成 " + mergedHistory.size() + " 条，收藏 " + keep.size() + " 条收成 " + mergedKeep.size() + " 条（当前源 cid=" + currentCid() + "）；归属排除 记录 " + excludedHistory + " 条／收藏 " + excludedKeep + " 条");
        // 源地址 Config 不上传：点播源/直播源/壁纸不参与同步，每台设备各配各的
        backup.setConfig(Backup.withoutSources(backup.getConfig()));
        return data;
    }

    /**
     * 观看记录跟着账号走，不跟点播源走（马先生 2026-11-02 的口径）：
     * 本机同一部片可能在几个点播源（cid）底下各留了一条（换源之前留下来的），
     * 这里按「站点 key + 视频 id」收成一条（留最新的那条），并挂到当前源名下——
     * 换源之后记录还是这一条，跟着账号走，不会变成另一条、也不会看不见。
     */
    private static List<History> accountHistory(List<History> items) {
        if (items == null) return new ArrayList<>();
        int cid = currentCid();
        Map<String, History> map = new LinkedHashMap<>();
        for (History item : items) {
            if (item == null) continue;
            if (cid > 0) item.cid(cid);
            String name = key(item);
            History old = map.get(name);
            map.put(name, old == null ? item : newerHistory(old, item));
        }
        return new ArrayList<>(map.values());
    }

    /** 收藏同理：跟着账号走，同一部片只留一条，挂在当前源名下 */
    private static List<Keep> accountKeep(List<Keep> items) {
        if (items == null) return new ArrayList<>();
        int cid = currentCid();
        Map<String, Keep> map = new LinkedHashMap<>();
        for (Keep item : items) {
            if (item == null) continue;
            if (cid > 0 && item.getType() == 0) item.cid(cid); // 直播收藏(type=1)的键不是「站点@@@视频」三段，别动
            String name = key(item);
            Keep old = map.get(name);
            map.put(name, old == null ? item : newerKeep(old, item));
        }
        return new ArrayList<>(map.values());
    }

    /** 当前点播源；配置还没加载出来时是 0，那一刻不动 cid，免得把记录全挂到空源上 */
    private static int currentCid() {
        try {
            return VodConfig.getCid();
        } catch (Throwable e) {
            return 0;
        }
    }


    /** 同步完这批数据都算进了当前同步标识的名下，记一笔 */
    private static void absorb(WebDavData data, JSONObject bookRecord, JSONObject bookFavorite) {
        for (History item : data.getData().getHistory()) {
            String name = Owner.key(item.getKey(), Owner.RECORD);
            if (name != null) Owner.mark(Owner.DAV, bookRecord, name);
        }
        for (Keep item : data.getData().getKeep()) {
            String name = Owner.key(item.getKey(), Owner.FAVORITE);
            if (name != null) Owner.mark(Owner.DAV, bookFavorite, name);
        }
    }

    /**
     * 云端文件在、却解析不出来：先分清是「服务器回了网页 / 登录页」还是「同步文件真损坏」。
     * 前者多半是地址填错或登录态失效，得给一句能照着排查的话；旧逻辑一律报「文件损坏、
     * 已中止同步保护本机数据」，用户看着吓人又不知道该改哪里（2026-12-03 TV 网盘日志）。
     */
    private static Exception unreadable(String remote) {
        int res;
        if (remote == null || remote.trim().isEmpty()) res = R.string.webdav_remote_blank;
        else if (WebDavData.looksLikeWebPage(remote)) res = R.string.webdav_not_json;
        else res = R.string.webdav_corrupt;
        return new Exception(ResUtil.getString(res));
    }

    /**
     * writeBack=false 只用于周期巡检拉下来的那一趟（本机 dirty 为 false）：合并结果只落本机，
     * 不写回云端，否则 A 写一次 B 探到版本变了又写一次，两台设备会永远互刷 ETag。
     * 基线照样更新，保证下次云端真变了时仍以这份合并结果为共同祖先。
     */
    private static String doSync(boolean writeBack) throws Exception {
        check();
        Owner.touch();
        String url = WebDavSetting.getFileUrl();
        JSONObject bookRecord = Owner.load(Owner.DAV, Owner.RECORD);
        JSONObject bookFavorite = Owner.load(Owner.DAV, Owner.FAVORITE);
        String remote = WebDav.get(url);
        WebDavData remoteData = remote == null ? null : WebDavData.from(remote);
        // 文件在、内容却读不出来（多半是服务器覆盖写不截断留下的旧尾巴）：
        // 不能当成「文件不存在」静默回退成空数据，更不能拿空数据去合并、再把空文件写回云端。
        if (remote != null && remoteData == null) throw unreadable(remote);
        // salvage 从半截文件救回的这份丢了尾部数据：只拿它当「读到的远端」参与合并，
        // 绝不把它（或由它主导的 merged）整份写回云端、也不写成本机基线 —— 否则残缺版被
        // 固化成共同祖先，apply() 下一轮会按「云端没了跟着删」把本机记录清掉
        // （2026-12-14 同步后播放记录丢失的根因链路）。本机 local 会由 merge() 把缺的补回来。
        boolean remoteSalvaged = remoteData != null && remoteData.isSalvaged();
        if (remoteSalvaged) DebugLog.d("Sync", "云端文件是抢救出的残缺版：本轮只读不写云端、不写基线");
        // 登录态独立同步：老版主文件里还带 spider 的话先迁到 spider.json，再单独三方合并。
        // 这条链路自己管自己的基线与写回，不参与主文件的 merge / guardLocalLoss。
        // 迁移刚写完 spider.json 与本轮基线，紧接着再跑 sync() 会把「基线里有、本机没有」的
        // 键当成云端删除而清掉（自己抵销自己），所以本轮跳过独立同步，下一轮三方状态自然一致。
        // 抢救出的残缺版不迁。
        boolean legacySpider = remoteData != null && remoteData.getData() != null
                && !remoteData.getData().getSpider().isEmpty();
        int adopt = remoteData != null && !remoteSalvaged
                ? SpiderSync.adoptFrom(remoteData) : SpiderSync.ADOPT_NONE;
        boolean legacySpiderPending = legacySpider && adopt == SpiderSync.ADOPT_RETRY;
        if (adopt == SpiderSync.ADOPT_NONE) SpiderSync.sync(writeBack && !remoteSalvaged);
        WebDavData baseData = readBaseline();
        WebDavData localData = participate(false, bookRecord, bookFavorite);
        if (remoteData == null) remoteData = baseData == null ? WebDavData.empty() : WebDavData.from(baseData.toJson());
        WebDavData merged = merge(baseData, localData, remoteData);
        guardLocalLoss(merged, localData, baseData, bookRecord, bookFavorite, () -> sync(null));
        absorb(merged, bookRecord, bookFavorite); // 拉下来/推上去的都归当前同步标识
        boolean changed = apply(merged, localData);
        merged.setTime(System.currentTimeMillis());
        if (remoteSalvaged) {
            // 残缺版远端：只落本机，不碰云端也不碰基线。下一次云端被别的设备写正常后再正常同步。
            DebugLog.d("Sync", "抢救版远端：跳过写回云端与基线，只落本机");
        } else if (writeBack && !legacySpiderPending) save(url, merged);
        // 老格式迁移没做成（含探测失败）：保住云端那份带 spider 的主文件，
        // 旧版客户端还能读、下轮还能重迁
        else {
            SpiderSync.strip(merged); // 基线也不带 spider（独立文件自己管自己的基线）
            writeBaseline(WebDavData.from(trim(merged))); // 不写云端，但本机基线要跟上
        }
        Owner.save(Owner.DAV, Owner.RECORD, bookRecord);
        Owner.save(Owner.DAV, Owner.FAVORITE, bookFavorite);
        notifyDataChanged();
        if (changed) reload();
        return getSummary(merged);
    }

    private static String doPush() throws Exception {
        check();
        Owner.touch();
        JSONObject bookRecord = Owner.load(Owner.DAV, Owner.RECORD);
        JSONObject bookFavorite = Owner.load(Owner.DAV, Owner.FAVORITE);
        // 手动「上传」= 以账号为基准，把本机这份**整份覆盖**到云端（马先生 2026-11-08）：
        // participate(true) 不看原来归属，本机参与同步的设置/记录/收藏全带；save() 是整份写文件，
        // 云端原来那套（含别的账号留下的）会被整个换掉，不是把本机数据并进去。
        // 三项源照旧不上传（participate 里 withoutSources），本机正在用的源不受影响。
        WebDavData localData = participate(true, bookRecord, bookFavorite);
        // 向下兼容闸门：老版客户端还在往主 sync.json 里写带 spider 的单文件。
        // 无登录态的新版设备直接整份覆盖会把那份老登录态抹掉、再 PUT 一个空 spider.json，
        // 旧设备下轮判「云端删了」就不再回传 → 永久丢失。先读一次云端主文件把老登录态迁走：
        // 迁移成功（或云端本来就是新格式）才照常覆盖；探测瞬断导致没做成时，本轮不写云端，
        // 保住旧版还能读的那份，下轮重来。
        String oldMain = null;
        try {
            oldMain = WebDav.get(WebDavSetting.getFileUrl());
        } catch (Exception ignored) {
            // 读不到云端：不让「上传」被卡死，按下面保守路径（本轮不覆盖云端）处理
        }
        WebDavData oldData = oldMain == null ? null : WebDavData.from(oldMain);
        boolean legacySpider = oldData != null && oldData.getData() != null && !oldData.getData().getSpider().isEmpty();
        int adopt = oldData == null ? SpiderSync.ADOPT_RETRY : SpiderSync.adoptFrom(oldData);
        // 云端主文件读不到、或老格式迁移没做成：都可能还有旧版登录态在云端，本轮不覆盖
        if (adopt == SpiderSync.ADOPT_RETRY || (legacySpider && adopt != SpiderSync.ADOPT_DONE)) {
            DebugLog.d("Sync", "上传：老版主文件里的登录态还没迁成，本轮保留云端不动，下轮再试");
            return "老版登录态迁移中，本次上传已跳过，请稍后重试";
        }
        // 唯一例外：本机比上次基线少了大批记录时先问一句「是不是你删的」，防误删把云端清空；
        // 用户确认（或数量不大）就照常整份覆盖，这条不是合并，是安全确认。
        guardLocalLoss(localData, localData, readBaseline(), bookRecord, bookFavorite, () -> push(null));
        absorb(localData, bookRecord, bookFavorite);
        localData.setTime(System.currentTimeMillis());
        DebugLog.d("Sync", "本机覆盖云端：整份写回，设置 " + localData.getPrefers().size() + " 项、记录 " + localData.getData().getHistory().size() + " 条、收藏 " + localData.getData().getKeep().size() + " 条");
        save(WebDavSetting.getFileUrl(), localData);
        SpiderSync.push(); // 登录态独立整份覆盖
        Owner.save(Owner.DAV, Owner.RECORD, bookRecord);
        Owner.save(Owner.DAV, Owner.FAVORITE, bookFavorite);
        return getSummary(localData);
    }

    /**
     * 用云端覆盖本机 = 以账号为基准整份换一套（马先生 2026-11-08 定）：
     * 先把本机参与同步的设置、观看记录、收藏、关注的演员、Cookie 等**全部清空**，
     * 再把云端那份整份填进来，最后刷新。本机（含别的账号留下）的旧数据一条都不留着合并。
     * 点播源 / 直播源 / 壁纸三项及其偏好键永远不参与：清空前后都原样留在本机。
     */
    private static String doPull() throws Exception {
        check();
        Owner.touch();
        String url = WebDavSetting.getFileUrl();
        String remote = WebDav.get(url);
        if (remote == null) throw new Exception("Remote file not found");
        WebDavData remoteData = WebDavData.from(remote);
        if (remoteData == null) throw unreadable(remote);
        // 「云端覆盖本机」是整库清空再填入：云端文件合法却一条数据都没有时，
        // 十有八九是别的设备写坏/写空的，先把本机数据保住，别让用户点一下就全没了。
        if (WebDavData.noMedia(remoteData) && localHasData()) throw new Exception(ResUtil.getString(R.string.webdav_remote_blank));
        // salvage 救回的是丢了尾部的残缺版：拿它整库清空再填入 = 把本机记录直接换成缺几条的版本，
        // 比 noMedia 更隐蔽。宁可拒绝这次覆盖，等云端被写正常或改用普通同步（三方合并会由基线补齐）。
        if (remoteData.isSalvaged()) throw new Exception(ResUtil.getString(R.string.webdav_corrupt));
        // 老版主文件里带 spider：先迁到独立文件，下面 pull() 才拿得到。
        // 迁移没做成（探测瞬断 / PUT 失败）时，本轮不写回主文件 —— 保留云端那份带 spider 的
        // 老格式，旧版客户端还能读，下一轮也有机会重迁。否则 strip 后老登录态就永久没了。
        boolean legacySpider = remoteData.getData() != null && !remoteData.getData().getSpider().isEmpty();
        int adopt = SpiderSync.adoptFrom(remoteData);
        // 记录/收藏跟着账号走：云端那份先按「站点key+视频id」收成一条，挂到当前源名下
        remoteData.getData().setHistory(accountHistory(remoteData.getData().getHistory()));
        remoteData.getData().setKeep(accountKeep(remoteData.getData().getKeep()));
        JSONObject bookRecord = Owner.load(Owner.DAV, Owner.RECORD);
        JSONObject bookFavorite = Owner.load(Owner.DAV, Owner.FAVORITE);
        List<Config> sources = localSources(); // 三项源：全清之前抄下来，完事原样放回
        clearLocal();                          // 以账号为基准：本机可同步数据整库清空
        insertAll(remoteData);                 // 云端这份整份填进来（不含 spider，登录态走下面独立文件）
        if (adopt != SpiderSync.ADOPT_RETRY) SpiderSync.pull(); // 迁移没做成时别动登录态
        AppDatabase.get().getConfigDao().insertOrUpdate(sources);
        Star.merge(remoteData.getData().getStar()); // 演员表已清空，这里就是整份替换（不是并集）
        // 云端这份里可能还留着旧版本上传的源数据，写回去时顺手清掉，别让它在云端反复来回传
        remoteData.getData().setConfig(Backup.withoutSources(remoteData.getData().getConfig()));
        remoteData.setPrefers(remoteData.getPrefers());
        // ConfigCache 不从云端落盘：源缓存跟本机当前源绑定，别台的缓存对本机无用
        absorb(remoteData, bookRecord, bookFavorite); // 云端这份就是当前同步标识的
        Owner.save(Owner.DAV, Owner.RECORD, bookRecord);
        Owner.save(Owner.DAV, Owner.FAVORITE, bookFavorite);
        SpiderSync.strip(remoteData); // 老版云端主文件里带的 spider 已迁到独立文件，基线别再收
        writeBaseline(remoteData);
        remoteData.setTime(System.currentTimeMillis());
        // 老格式迁移失败就不写回云端主文件：保住旧版客户端还能读的那份带 spider 的数据
        if (!(legacySpider && adopt == SpiderSync.ADOPT_RETRY)) save(url, remoteData);
        // 先静默重载配置，再发事件：事件里首页整行重绑要用新配置的站点名
        reload();
        // 整库清空再填入属整批替换：三域全发 + 首页整行重建，不做差量判定（10-20 口径）
        RefreshDiff.notifyBatchReplace();
        DebugLog.d("Sync", "云端覆盖本机：整库清空再填入，设置 " + remoteData.getPrefers().size() + " 项、记录 " + remoteData.getData().getHistory().size() + " 条、收藏 " + remoteData.getData().getKeep().size() + " 条");
        return getSummary(remoteData);
    }

    /** 本机确实有观看记录/收藏：空云端要覆盖本机时，得先拦下来 */
    private static boolean localHasData() {
        return !AppDatabase.get().getHistoryDao().findAll().isEmpty()
                || !AppDatabase.get().getKeepDao().findAll().isEmpty();
    }

    /** 本机正在用的源地址（点播源 / 直播源 / 壁纸）：doPull 覆盖前先抄下来，完事原样放回去 */
    private static List<Config> localSources() {
        List<Config> result = new ArrayList<>();
        for (Config item : AppDatabase.get().getConfigDao().findAll()) if (item.isSource()) result.add(item);
        return result;
    }

    /**
     * 以账号为基准整库清空（doPull 专用）：本机所有「参与同步」的数据一条不留，等云端那份填进来。
     * 不碰的只有三类：
     *   ① 点播源 / 直播源 / 壁纸三项（Config type 0/1/2 由调用方抄出来放回，config_ 偏好键跳过）；
     *   ② 本机独有键（webdav_/moontv_/owner_/debug_ 等：同步账号、凭据、调试标记，清了就把自己清掉了）；
     *   ③ 点播源 jar 的登录态（SpiderVault，跟本机当前源绑定，属于①的范畴）。
     * 以前这里只删 config/site/live，记录只删「当前账号」那部分、别的账号的原样留着，
     * 演员用 merge、设置键只增不删 —— 结果拉完还是两套房混在一起（马先生 2026-11-08）。
     */
    private static void clearLocal() {
        AppDatabase db = AppDatabase.get();
        db.getHistoryDao().delete();
        db.getTrackDao().delete();
        db.getKeepDao().delete();
        db.getSiteDao().delete();
        db.getLiveDao().delete();
        db.getConfigDao().delete();
        Star.deleteAll();
        // 偏好项：本机独有的、三项源、以及按 12-15 定调 B 被排除的键（除 chat_server 外的
        // 交流设置与全部系统设置）都留下，云端覆盖本机时不能把各设备个性化的设置删掉。
        // chat_server 虽按 B 口径恢复参与 WebDAV，但清库这一步也一并保护：老云端包里
        // 还没有这个键，若在此删掉、insertAll 又补不回来，本机交流地址就空了、交流直接停用。
        // 云端带了该键时由 insertAll 整份填入覆盖，行为不变。
        for (String key : new ArrayList<>(Prefers.getPrefers().getAll().keySet())) {
            if (WebDavData.localOnly(key) || WebDavData.syncExcluded(key) || WebDavData.isSourcePref(key)) continue;
            if (com.fongmi.android.tv.chat.ChatConfig.KEY_SERVER_PUBLIC.equals(key)) continue;
            Prefers.remove(key);
        }
        if (WebDavSetting.isCookie()) CookieStore.clear();
        ConfigCache.clear(0);
        ConfigCache.clear(1);
        DebugLog.d("Sync", "云端覆盖本机：本机可同步数据已整库清空（三项源与本机独有键保留）");
    }

    private static void check() throws Exception {
        if (!LowSpec.sync()) throw new Exception(ResUtil.getString(R.string.low_spec_blocked));
        if (!WebDavSetting.isValid()) throw new Exception(ResUtil.getString(WebDavSetting.hasFolder()
                ? R.string.webdav_empty : R.string.webdav_folder_required));
        // 最后一道闸：不管从哪个入口进来，没选过同步方向就不许动数据
        if (WebDavSetting.isSwitch()) throw new Exception(ResUtil.getString(R.string.webdav_switch_wait));
        WebDav.createFolders();
    }

    private static void save(String url, WebDavData data) throws Exception {
        // 登录态拆到独立 spider.json（马先生 2026-12-14）：主文件不再带这个 82% 体积的大字段。
        // strip 只清内存里这份的 spider 引用，不动本机 SpiderVault 已落盘的登录态。
        SpiderSync.strip(data);
        String json = trim(data);
        WebDav.put(url, json);
        writeBaseline(WebDavData.from(json));
        WebDavSetting.putLast(System.currentTimeMillis());
    }

    private static String trim(WebDavData data) {
        String json = data.toJson();
        if (json.length() <= MAX_SIZE) return json;
        for (Config config : data.getData().getConfig()) config.setJson("");
        json = data.toJson();
        if (json.length() <= MAX_SIZE) return json;
        data.setCache(new HashMap<>());
        return data.toJson();
    }

    private static String getSummary(WebDavData data) {
        Backup backup = data.getData();
        return ResUtil.getString(R.string.webdav_success) + " (" + (backup.getHistory().size() + backup.getKeep().size()) + ")";
    }

    /* ---------- LAN push ---------- */

    /**
     * 只合并对方推送过来的部分（不做删除），没勾选的字段保持本机原样。
     */
    public static void applyPush(Backup data) {
        if (!LowSpec.sync()) return;
        Backup local = Backup.create();
        boolean configChanged = false;
        Map<String, History> localHistory = map(local.getHistory(), SyncManager::key);
        Map<String, Keep> localKeep = map(local.getKeep(), SyncManager::key);
        // 本机配置全量查（含点播/直播源）：推送的源要在已有的那行上原地更新，
        // 不能当新行插入去撞 (url,type) 唯一索引（马先生 2026-11-09）。
        Map<String, Config> localConfig = map(AppDatabase.get().getConfigDao().findAll(), SyncManager::key);
        Star.merge(data.getStar());
        // 记录/收藏跟着账号走：对方推过来的先按「站点key+视频id」收成一条，挂到当前源名下
        List<History> history = accountHistory(data.getHistory());
        List<Keep> keep = accountKeep(data.getKeep());
        dropOtherCidHistory(history);
        dropOtherCidKeep(keep);
        if (!history.isEmpty()) {
            for (History item : history) {
                History old = localHistory.get(key(item));
                if (old != null && same(old, item)) continue;
                if (old != null) {
                    item.setCid(old.getCid());
                    History.keepSkip(old, item);
                    History.keepEpisode(old, item);
                }
                AppDatabase.get().getHistoryDao().insertOrUpdate(item);
            }
        }
        if (!keep.isEmpty()) {
            for (Keep item : keep) {
                Keep old = localKeep.get(key(item));
                if (old != null && same(old, item)) continue;
                if (old != null) {
                    item.setKey(old.getKey());
                    item.setCid(old.getCid());
                } else if (item.getType() == 0) {
                    AppDatabase.get().getKeepDao().delete(item.getCid(), item.getKey());
                }
                AppDatabase.get().getKeepDao().insertOrUpdate(item);
            }
        }
        if (!data.getConfig().isEmpty()) {
            // 局域网推送收下对方勾选推来的点播源(0)/直播源(1)：推送是明确动作，不受「三项不参与同步」限制；
            // 壁纸(2)不在推送可选项里，照旧不收。多机同步路径仍然走 withoutSources，一个源都不走云端。
            for (Config item : Backup.pushable(data.getConfig())) {
                Config old = localConfig.get(key(item));
                if (old != null && same(old, item)) continue;
                if (old != null) {
                    if (item.getId() == 0) item.setId(old.getId());
                    // 推送包超限时发送端会把 json 剥空：本机已有的源内容缓存别被清掉，选中时才按需重拉
                    if (item.getJson() == null || item.getJson().isEmpty()) item.setJson(old.getJson());
                }
                AppDatabase.get().getConfigDao().insertOrUpdate(item);
                configChanged = true;
            }
        }
        // 局域网推送 / 分享码：配置照旧完整落地，不走 WebDAV 的排除规则
        if (!data.getPrefers().isEmpty()) applyPrefers(data.getPrefers(), local.getPrefers(), false);
        if (!data.getCookies().isEmpty()) CookieStore.apply(data.getCookies());
        SpiderVault.apply(data.getSpider());
        // 局域网推送（onMerge）：不是那两项同步，配置照旧完整重载、页面照旧完整刷新
        if (configChanged) reload(false);
        notifyDataChanged(true);
    }

    /**
     * 局域网推送来的大模型配置（马先生 2026-11-09）：自建模型列表按条合进本机
     * （增、改、删都带 utime，谁改得晚听谁的；删除靠墓碑标记传过去，不会「删不掉」），
     * 总开关跟着走；内部标记（快捷码自己人）不推——内置通道只认本机自己的标记。
     */
    public static void applyAiPush(String json) {
        if (!LowSpec.sync()) return;
        try {
            JSONObject object = new JSONObject(json);
            AiSetting.applyRemote(object.optString(AiSetting.KEY_MODELS, ""));
            if (object.has("ai_judge")) AiSetting.putEnabled(object.optBoolean("ai_judge"));
        } catch (Exception ignored) {
        }
    }

    /* ---------- baseline ---------- */

    private static WebDavData readBaseline() {
        File file = getBaseline();
        if (!file.exists()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) file.length()];
            int read = in.read(buffer);
            return WebDavData.from(new String(buffer, 0, Math.max(read, 0), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeBaseline(WebDavData data) {
        try (FileOutputStream out = new FileOutputStream(getBaseline())) {
            out.write(data.toJson().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "Unable to write baseline", e);
        }
    }

    /* ---------- merge ---------- */

    private static Backup backup(WebDavData data) {
        return data == null ? new Backup() : data.getData();
    }

    private static WebDavData merge(WebDavData base, WebDavData local, WebDavData remote) {
        WebDavData merged = WebDavData.empty();
        merged.setData(new Backup());
        // 记录/收藏跟着账号走：三端各自先按「站点key+视频id」收成一条，再合并
        merged.getData().setHistory(mergeList(accountHistory(backup(base).getHistory()), accountHistory(backup(local).getHistory()), accountHistory(backup(remote).getHistory()), SyncManager::key, SyncManager::newerHistory));
        merged.getData().setKeep(mergeList(accountKeep(backup(base).getKeep()), accountKeep(backup(local).getKeep()), accountKeep(backup(remote).getKeep()), SyncManager::key, SyncManager::newerKeep));
        // 关注的演员：三端合并，同一个演员取最后操作的那条（关注/取消关注都以最后一下为准）
        merged.getData().setStar(mergeList(backup(base).getStar(), backup(local).getStar(), backup(remote).getStar(), SyncManager::starKey, SyncManager::newerStar));
        // 源地址 Config 不参与同步：base/local/remote 都滤掉源，只合并非源 Config
        merged.getData().setConfig(mergeList(Backup.withoutSources(backup(base).getConfig()), Backup.withoutSources(backup(local).getConfig()), Backup.withoutSources(backup(remote).getConfig()), SyncManager::key, SyncManager::newerConfig));
        merged.getData().setSite(mergeList(backup(base).getSite(), backup(local).getSite(), backup(remote).getSite(), SyncManager::key, (a, b) -> a));
        merged.getData().setLive(mergeList(backup(base).getLive(), backup(local).getLive(), backup(remote).getLive(), SyncManager::key, (a, b) -> a));
        merged.setPrefers(mergeMap(backup(base).getPrefers(), backup(local).getPrefers(), backup(remote).getPrefers()));
        // 网盘扫码登录态（cookie）按「谁变过听谁的」合并。
        // jar 自存的 spider 已拆到独立 spider.json（SpiderSync，马先生 2026-12-14），不再走主文件三方合并，
        // 免得那个 82% 体积的大字段又把整份主文件拖进「写断 → 抢救丢尾部 → 连累记录」的老链路。
        merged.getData().setCookies(mergeCredential(backup(base).getCookies(), backup(local).getCookies(), backup(remote).getCookies()));
        Map<String, String> remoteCache = remote == null ? null : remote.getCache();
        Map<String, String> localCache = local == null ? null : local.getCache();
        if (remoteCache != null && !remoteCache.isEmpty()) merged.setCache(remoteCache);
        else if (localCache != null && !localCache.isEmpty()) merged.setCache(localCache);
        return merged;
    }

    private static <T> List<T> mergeList(List<T> base, List<T> local, List<T> remote, Function<T, String> key, BiFunction<T, T, T> tie) {
        Map<String, T> baseMap = map(base, key);
        Map<String, T> localMap = map(local, key);
        Map<String, T> remoteMap = map(remote, key);
        Set<String> keys = new HashSet<>(localMap.keySet());
        keys.addAll(remoteMap.keySet());
        keys.addAll(baseMap.keySet());
        List<T> result = new ArrayList<>();
        for (String name : keys) {
            T b = baseMap.get(name);
            T l = localMap.get(name);
            T r = remoteMap.get(name);
            if (l == null && r == null) continue;
            boolean localChanged = l != null && !same(b, l);
            boolean remoteChanged = r != null && !same(b, r);
            if (l == null) {
                if (b == null) result.add(r);
            } else if (r == null) {
                if (b == null) result.add(l);
            } else if (!localChanged && !remoteChanged) {
                result.add(l);
            } else if (localChanged && !remoteChanged) {
                result.add(l);
            } else if (!localChanged && remoteChanged) {
                result.add(r);
            } else {
                result.add(tie.apply(l, r));
            }
        }
        return result;
    }

    private static Map<String, ?> mergeMap(Map<String, ?> base, Map<String, ?> local, Map<String, ?> remote) {
        Set<String> keys = new HashSet<>(local.keySet());
        keys.addAll(remote.keySet());
        keys.addAll(base.keySet());
        Map<String, Object> result = new LinkedHashMap<>();
        for (String name : keys) {
            if (WebDavData.localOnly(name)) continue;
            if (WebDavData.syncExcluded(name)) continue; // 按 12-15 定调 B 排除：除 chat_server 外交流设置与系统设置不进网盘
            if (WebDavData.isSourcePref(name)) continue; // config_ 键不参与同步
            Object b = base.get(name);
            Object l = local.get(name);
            Object r = remote.get(name);
            if (l == null && r == null) continue;
            // 大模型模型列表（ai_models）是一整串 JSON，按字符串比谁新会整块互相盖掉——
            // 得**按每条模型的 id 合**：一边加的、一边删的（删除标记）都要留着，谁改得晚听谁的
            if (AiSetting.KEY_MODELS.equals(name)) {
                JSONArray merged = AiSetting.merge(array(b), array(l), array(r));
                if (merged.length() > 0) result.put(name, merged.toString());
                continue;
            }
            boolean localChanged = l != null && !Objects.equals(l, b);
            boolean remoteChanged = r != null && !Objects.equals(r, b);
            if (l == null) {
                if (b == null) result.put(name, r);
            } else if (r == null) {
                if (b == null) result.put(name, l);
            } else if (remoteChanged && !localChanged) {
                result.put(name, r);
            } else {
                result.put(name, l);
            }
        }
        return result;
    }

    /**
     * 扫码登录态（Cookie 与 jar 自存的 spider 共用）：谁变过就听谁的，两边都变过以本机为准。
     * 本机没扫过码（压根没有这个键/域名）而云端有，就直接拿来用。
     */
    private static Map<String, String> mergeCredential(Map<String, String> base, Map<String, String> local, Map<String, String> remote) {
        Set<String> keys = new HashSet<>(local.keySet());
        keys.addAll(remote.keySet());
        keys.addAll(base.keySet());
        Map<String, String> result = new LinkedHashMap<>();
        for (String name : keys) {
            String b = base.get(name);
            String l = local.get(name);
            String r = remote.get(name);
            if (l == null && r == null) continue;
            boolean localChanged = l != null && !Objects.equals(l, b);
            boolean remoteChanged = r != null && !Objects.equals(r, b);
            if (l == null) {
                if (b == null) result.put(name, r);
            } else if (r == null) {
                if (b == null) result.put(name, l);
            } else if (remoteChanged && !localChanged) {
                result.put(name, r);
            } else {
                result.put(name, l);
            }
        }
        return result;
    }

    private static <T> Map<String, T> map(List<T> items, Function<T, String> key) {
        Map<String, T> result = new LinkedHashMap<>();
        for (T item : items) result.put(key.apply(item), item);
        return result;
    }

    /**
     * 观看记录的合并键 = 站点 key + 视频 id（跟收藏一个口径）：
     * 记录跟着账号走，不看点播源，主键末段那个 cid 不参与比较。
     */
    private static String key(History item) {
        return baseKey(item.getKey());
    }

    private static String key(Keep item) {
        return baseKey(item.getKey());
    }

    private static String key(Config item) {
        return item.getType() + "@" + item.getUrl();
    }

    private static String key(Site item) {
        return item.getKey();
    }

    private static String key(Live item) {
        return item.getName();
    }

    private static String baseKey(String value) {
        if (value == null) return "";
        String[] parts = value.split(AppDatabase.SYMBOL);
        return parts.length >= 2 ? parts[0].concat(AppDatabase.SYMBOL).concat(parts[1]) : value;
    }

    private static History newerHistory(History a, History b) {
        History win;
        if (b.getCreateTime() != a.getCreateTime()) win = b.getCreateTime() > a.getCreateTime() ? b : a;
        else win = Math.max(b.getPosition(), 0) > Math.max(a.getPosition(), 0) ? b : a;
        History.keepSkip(win == a ? b : a, win);
        History.keepEpisode(win == a ? b : a, win);
        return win;
    }

    private static Keep newerKeep(Keep a, Keep b) {
        return b.getCreateTime() > a.getCreateTime() ? b : a;
    }

    /** 关注的演员按名字归一（「张三」和「 张三 」算一个） */
    private static String starKey(Star item) {
        return Star.fix(item.getName());
    }

    /** 同一个演员在几台设备上各操作过：取最后操作的那条（关注、取消关注都算操作） */
    private static Star newerStar(Star a, Star b) {
        return b.getUpdateTime() > a.getUpdateTime() ? b : a;
    }

    private static Config newerConfig(Config a, Config b) {
        return b.getTime() > a.getTime() ? b : a;
    }

    private static boolean same(Object a, Object b) {
        if (a == null || b == null) return false;
        if (a instanceof History o && b instanceof History i) return same(o, i);
        if (a instanceof Keep o && b instanceof Keep i) return same(o, i);
        return json(a).equals(json(b));
    }

    private static boolean same(History a, History b) {
        int cid = b.getCid();
        try {
            b.setCid(a.getCid());
            return json(a).equals(json(b));
        } finally {
            b.setCid(cid);
        }
    }

    private static boolean same(Keep a, Keep b) {
        int cid = b.getCid();
        try {
            b.setCid(a.getCid());
            return json(a).equals(json(b));
        } finally {
            b.setCid(cid);
        }
    }

    private static String json(Object item) {
        return App.gson().toJson(item);
    }

    /* ---------- apply ---------- */

    /**
     * 防的是「App 里误删 → 一同步网盘上的也没了」这一步（见 SyncGuard）。
     *
     * 判据：这个账号上次同步的快照（base）里有、这一趟本机没有了的那些（别的账号的、换了点播源的不算）。
     * 数量算不算「批量」也按这个账号的数据量当分母，不按本机数量（见 SyncGuard）。
     * 数量偏大就在同步的时候问一句，**问的时候这一趟先停下等答案**：
     *   · 说「是我删的」→ 这一轮就按删除走，云端和本机一起删掉；
     *   · 没界面弹 / 不表态 / 超时 / 说「不是」→ 一条都不删，那批救回这一轮的结果里 ——
     *     网盘原样留着，本机刚删的那批也跟着回来了，等于把误删救回来。
     */
    private static void guardLocalLoss(WebDavData merged, WebDavData local, WebDavData base, JSONObject bookRecord, JSONObject bookFavorite, Runnable again) {
        if (!WebDavSetting.isSyncable()) return; // 没设置 WebDAV 同步：整套防误删忽略，连比都不用比
        List<History> lostHistory = lostHistory(base, local, bookRecord);
        List<Keep> lostKeep = lostKeep(base, local, bookFavorite);
        int lost = lostHistory.size() + lostKeep.size();
        // 12-17：调试模式开着时把防误删判定的每个数值都记下来，出「我没删却弹窗」能直接靠日志追查
        DebugLog.d("Sync", "防误删入口：base=" + (base == null ? "null" : "有")
                + " 本机记录=" + local.getData().getHistory().size() + " 本机收藏=" + local.getData().getKeep().size()
                + " 少掉记录=" + lostHistory.size() + " 少掉收藏=" + lostKeep.size()
                + " 当前源cid=" + currentCid() + " 账本记录=" + bookRecord.length() + " 账本收藏=" + bookFavorite.length());
        if (lost == 0) return;
        int localCount = local.getData().getHistory().size() + local.getData().getKeep().size();
        if (localCount > 0) emptyLocalGuard.set(0); // 库恢复正常，闸清零
        else if (emptyLocalGuard.incrementAndGet() == 1 && lost > 0) {
            // 12-17 修「我没删却弹批量删除确认」：两条同步通道共用同一个本机库、互不设锁，
            // 影视站那边整库覆盖/清空时，WebDAV 这边可能读到「库刚好是空的」瞬时状态，
            // 于是 base 里所有条目都被算成"本机少了"→ lost 虚高 → 误弹窗。
            // 只挡**第一轮**：本轮不判不弹、把 lost 救回（一条不删）；下一轮库若仍为空，
            // 说明是用户真的整批清空了，放行正常的批量删除确认流程，给用户「仍然删除」的出口。
            DebugLog.d("Sync", "防误删瞬时状态闸首轮命中：本机库为空但基线有 " + lost + " 条，"
                    + "判定为跨通道覆盖/未加载完的瞬时状态；本轮不弹确认、一条不删，直接救回；"
                    + "下轮库仍空则按真实清空处理（放行确认）");
            restore(merged, lostHistory, lostKeep);
            return;
        }
        // 分母用「这个同步账号的数据量」，不是本机当前剩多少：换号 / 首次拉数 / 云端覆盖后，
        // 本机数量本来就是失真的，拿它算会把正常的账号差异判成批量删除（马先生 2026-11-15）。
        // base 是按账号分开存的上次同步快照（Owner.baseline），lost 全是从它里面少掉的，天然跟着账号走。
        int total = base == null ? lost : base.getData().getHistory().size() + base.getData().getKeep().size();
        DebugLog.d("Sync", "WebDAV 批量删除判定：账号=" + Owner.id(Owner.DAV) + " 账号数据量=" + total + " 本机少=" + lost);
        // 没设同步 / 刚换账号 / 数量没到批量，守卫自己会放行，这里不用再判
        boolean allowed = SyncGuard.allow(lost, total, Owner.DAV);
        DebugLog.d("Sync", "防误删守卫结果：allow=" + allowed + "（true=放行不弹窗，false=本轮要询问）");
        if (allowed) return;
        // 数量大就真等用户答完再往下走：确认 → 这一轮就让删除生效（云端和本机一起删）；
        // 拒绝 / 没界面 / 超时 → 按误删救回。
        // 改动前是「先无条件救回、同步照跑」，本机库当场被填回去，用户再点「仍然删除」重跑一趟
        // 时本机已经是满的、一条不缺 —— 删除永远落不了地，删多少回来多少（2026-11-03 马先生的坑）
        boolean approved = waitAnswer(lostHistory.size(), lostKeep.size(), again);
        DebugLog.d("Sync", "防误删表态：approved=" + approved + "（false=按误删救回 " + lost + " 条，一条不删）");
        if (!approved) restore(merged, lostHistory, lostKeep);
    }

    /**
     * 在后台同步线程上等用户对弹窗表态。等到的答案：
     *   true  = 确认删，调用方按删除继续走；
     *   false = 拒了 / 没弹出来 / 超时没答，按误删处理。
     * 超时后弹窗若还留在屏幕上，用户迟些点「仍然删除」时会补跑一整轮（again），删除不白点。
     * busy 闸保证同一时刻只有一趟 WebDAV 同步，这里阻塞不会跟别的同步打架。
     */
    private static boolean waitAnswer(int historyDel, int keepDel, Runnable again) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean approved = new AtomicBoolean(false);
        AtomicBoolean finished = new AtomicBoolean(false);
        SyncGuard.ask(historyDel, keepDel, () -> {
            approved.set(true);
            latch.countDown();
            if (finished.get()) again.run(); // 这趟已经按「不删」收尾了，迟到的确认补跑一轮
        }, latch::countDown);
        try {
            boolean got = latch.await(ANSWER_TIMEOUT, TimeUnit.SECONDS);
            boolean ok = got && approved.get();
            DebugLog.d("Sync", "防误删等表态：got=" + got + " approved=" + ok
                    + "（时限=" + ANSWER_TIMEOUT + "s，未在时限内表态按不删处理）");
            return ok;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            DebugLog.d("Sync", "防误删等表态：等待被中断，按不删处理");
            return false;
        } finally {
            finished.set(true);
        }
    }

    /**
     * 云端差异删除达到批量规模时，在后台同步线程上等用户表态（马先生 2026-12-14 定）：
     * 同意「仍然删除」→ true，拒绝 / 没界面 / 超时 → false（这趟不删，由调用方把记录救回）。
     * 与 guardLocalLoss 的 waitAnswer 同款，但只问一次、不消费 SyncGuard.allow 的「已批准」标记
     * —— 那一轮在本方法之前已经跑过，重复调会把刚点过的确认吃掉。
     */
    private static boolean waitDeleteAnswer(int historyDel, int keepDel) {
        DebugLog.d("Sync", "云端差异删除询问入口：待删记录=" + historyDel + " 收藏=" + keepDel);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean approved = new AtomicBoolean(false);
        SyncGuard.ask(historyDel, keepDel, () -> {
            approved.set(true);
            latch.countDown();
        }, latch::countDown);
        try {
            boolean got = latch.await(ANSWER_TIMEOUT, TimeUnit.SECONDS);
            boolean ok = got && approved.get();
            DebugLog.d("Sync", "云端差异删除等表态：got=" + got + " approved=" + ok + "（未在时限内表态按不删处理）");
            return ok;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            DebugLog.d("Sync", "云端差异删除等表态：等待被中断，按不删处理");
            return false;
        }
    }

    /** 上次同步时本机有、现在本机没有了的观看记录 */
    /**
     * 上次同步时本机有、现在本机没有了的观看记录。
     * 换点播源不算删：记录的键里带着 cid，另一个源的那批数据照样在本机库里，
     * 被排除在参与名单之外的只有「换了账号」的那部分，不在这儿。
     */
    private static List<History> lostHistory(WebDavData base, WebDavData local, JSONObject book) {
        List<History> lost = new ArrayList<>();
        if (base == null) return lost; // 没同步过，无从比较
        Set<String> keys = keys(local.getData().getHistory(), SyncManager::key);
        for (History item : base.getData().getHistory()) {
            String name = Owner.key(item.getKey(), Owner.RECORD);
            if (name != null && Owner.foreign(Owner.DAV, book, name)) continue; // 别的同步标识的，本来就不在本机
            if (!keys.contains(key(item))) lost.add(item);
        }
        return lost;
    }

    /** 上次同步时本机有、现在本机没有了的收藏（收藏跟账号走，哪个源的都算） */
    private static List<Keep> lostKeep(WebDavData base, WebDavData local, JSONObject book) {
        List<Keep> lost = new ArrayList<>();
        if (base == null) return lost;
        Set<String> keys = keys(local.getData().getKeep(), SyncManager::key);
        for (Keep item : base.getData().getKeep()) {
            String name = Owner.key(item.getKey(), Owner.FAVORITE);
            if (name != null && Owner.foreign(Owner.DAV, book, name)) continue;
            if (!keys.contains(key(item))) lost.add(item);
        }
        return lost;
    }

    /** 把「先不删」的那批补回这次上传的结果：网盘留着，本机也跟着恢复 */
    private static void restore(WebDavData merged, List<History> history, List<Keep> keep) {
        Set<String> historyKeys = keys(merged.getData().getHistory(), SyncManager::key);
        int backHistory = 0, backKeep = 0;
        for (History item : history) if (!historyKeys.contains(key(item))) {
            merged.getData().getHistory().add(item);
            backHistory++;
        }
        Set<String> keepKeys = keys(merged.getData().getKeep(), SyncManager::key);
        for (Keep item : keep) if (!keepKeys.contains(key(item))) {
            merged.getData().getKeep().add(item);
            backKeep++;
        }
        DebugLog.d("Sync", "防误删救回：待补 " + history.size() + " 条记录/" + keep.size() + " 条收藏，"
                + "实际补回 " + backHistory + " 条记录/" + backKeep + " 条收藏（已存在的去重不重复加）");
    }

    private static boolean apply(WebDavData merged, WebDavData local) {
        Backup m = merged.getData();
        Backup o = backup(local);
        boolean configChanged = false;
        Map<String, History> localHistory = map(o.getHistory(), SyncManager::key);
        Map<String, Keep> localKeep = map(o.getKeep(), SyncManager::key);
        Map<String, Config> localConfig = map(o.getConfig(), SyncManager::key);
        Map<String, Site> localSite = map(o.getSite(), SyncManager::key);
        Map<String, Live> localLive = map(o.getLive(), SyncManager::key);
        Set<String> historyKeys = keys(m.getHistory(), SyncManager::key);
        Set<String> keepKeys = keys(m.getKeep(), SyncManager::key);
        Set<String> configKeys = keys(m.getConfig(), SyncManager::key);

        List<History> delHistory = new ArrayList<>();
        for (History item : o.getHistory()) if (!historyKeys.contains(key(item))) delHistory.add(item);
        List<Keep> delKeep = new ArrayList<>();
        for (Keep item : o.getKeep()) if (!keepKeys.contains(key(item))) delKeep.add(item);
        // 云端那份没了 → 本机跟着删，本是同步的正常结果。但 2026-12-14 定位到：云端被写成
        // 半截 / 兜底抢救出残缺版时，这批「云端没了」其实是数据损坏而非用户真删，
        // 旧逻辑「不问」会直接把本机记录清掉。达到批量规模就走 SyncGuard 问一句，
        // 不同意 / 没界面 / 超时一律不删；小批量（真删一两部）照旧直接删，不打扰。
        int delCount = delHistory.size() + delKeep.size();
        boolean approved = delCount == 0 || !SyncGuard.risky(delCount, o.getHistory().size() + o.getKeep().size())
                || waitDeleteAnswer(delHistory.size(), delKeep.size());
        if (!approved) {
            // 没获准删：把这批补回 merged，云端（写回时）与本机都保住，不让它按「云端少了」再删一次
            restore(merged, delHistory, delKeep);
            DebugLog.d("Sync", "云端差异删除被守卫拦下：" + delCount + " 条已救回，不落库删除");
        } else {
            deleteHistoryKeep(delHistory, delKeep); // 小批量或用户已确认，正常删
        }
        DebugLog.d("Sync", "doSync 落库：记录 " + m.getHistory().size() + " 条、收藏 " + m.getKeep().size() + " 条；云端没了跟着删掉 " + (approved ? delCount : 0) + " 条记录/收藏");
        for (Config item : o.getConfig()) {
            if (configKeys.contains(key(item))) continue;
            if (item.isSource()) continue;
            AppDatabase.get().getConfigDao().delete(item.getUrl(), item.getType());
            configChanged = true;
        }

        dropOtherCidHistory(m.getHistory());
        dropOtherCidKeep(m.getKeep());
        // 关注的演员落库：「最后操作为准」，谁后动听谁的（取消关注那条也要落到本机）
        if (!m.getStar().isEmpty()) {
            Star.merge(m.getStar());
            DebugLog.d("Sync", "doSync 落库：关注演员 " + m.getStar().size() + " 条");
        }
        for (History item : m.getHistory()) {
            History old = localHistory.get(key(item));
            if (old != null && same(old, item)) continue;
            if (old != null) {
                item.setCid(old.getCid());
                History.keepSkip(old, item);
                History.keepEpisode(old, item);
            }
            AppDatabase.get().getHistoryDao().insertOrUpdate(item);
        }
        for (Keep item : m.getKeep()) {
            Keep old = localKeep.get(key(item));
            if (old != null && same(old, item)) continue;
            if (old != null) {
                item.setKey(old.getKey());
                item.setCid(old.getCid());
            } else if (item.getType() == 0) {
                AppDatabase.get().getKeepDao().delete(item.getCid(), item.getKey());
            }
            AppDatabase.get().getKeepDao().insertOrUpdate(item);
        }
        for (Config item : m.getConfig()) {
            if (item.isSource()) continue;
            Config old = localConfig.get(key(item));
            if (old != null && same(old, item)) continue;
            if (old != null && item.getId() == 0) item.setId(old.getId());
            AppDatabase.get().getConfigDao().insertOrUpdate(item);
            configChanged = true;
        }
        for (Site item : m.getSite()) {
            Site old = localSite.get(key(item));
            if (old != null && same(old, item)) continue;
            AppDatabase.get().getSiteDao().insertOrUpdate(item);
        }
        for (Live item : m.getLive()) {
            Live old = localLive.get(key(item));
            if (old != null && same(old, item)) continue;
            AppDatabase.get().getLiveDao().insertOrUpdate(item);
        }
        applyPrefers(merged.getPrefers(), backup(local).getPrefers(), true); // WebDAV 落地
        CookieStore.apply(merged.getData().getCookies());
        // jar 登录态（spider）已由 SpiderSync 独立落地，主文件不再带它
        // ConfigCache 不从同步数据落盘：源缓存跟本机当前源绑定，别台的缓存对本机无用
        return configChanged;
    }

    /**
     * 落库前把本机同一部片在别的点播源（cid）底下留的那一份清掉：
     * 记录／收藏跟着账号走，一部片就一条；换源之后旧的那条要是留着，
     * 在当前源里既看不见（列表按当前源取）又占着位子，等于记录丢了。
     */
    private static void dropOtherCidHistory(List<History> items) {
        if (items == null || items.isEmpty()) return;
        // 点播源还没加载出来（cid=0）时这份没归到当前源名下，拿它当尺子会把当前源那份当成「别的源」删掉
        if (currentCid() <= 0) return;
        Set<String> base = new HashSet<>();
        Set<String> hold = new HashSet<>();
        for (History item : items) {
            base.add(key(item));
            hold.add(item.getKey());
        }
        int removed = 0;
        for (History old : AppDatabase.get().getHistoryDao().findAll()) {
            if (!base.contains(key(old)) || hold.contains(old.getKey())) continue;
            AppDatabase.get().getHistoryDao().delete(old.getCid(), old.getKey());
            AppDatabase.get().getTrackDao().delete(old.getKey());
            ++removed;
        }
        if (removed > 0) DebugLog.d("Sync", "跨源归并：清掉别的源底下留的 " + removed + " 条重复记录");
    }

    /** 同上，收藏那份（直播收藏 type=1 的键不是「站点@@@视频」三段，不碰） */
    private static void dropOtherCidKeep(List<Keep> items) {
        if (items == null || items.isEmpty()) return;
        if (currentCid() <= 0) return; // 同上
        Set<String> base = new HashSet<>();
        Set<String> hold = new HashSet<>();
        for (Keep item : items) {
            base.add(key(item));
            hold.add(item.getKey());
        }
        int removed = 0;
        for (Keep old : AppDatabase.get().getKeepDao().findAll()) {
            if (old.getType() != 0) continue;
            if (!base.contains(key(old)) || hold.contains(old.getKey())) continue;
            AppDatabase.get().getKeepDao().delete(old.getCid(), old.getKey());
            ++removed;
        }
        if (removed > 0) DebugLog.d("Sync", "跨源归并：清掉别的源底下留的 " + removed + " 条重复收藏");
    }

    private static void deleteHistoryKeep(List<History> history, List<Keep> keep) {
        if (history.isEmpty() && keep.isEmpty()) return;
        for (History item : history) {
            AppDatabase.get().getHistoryDao().delete(item.getCid(), item.getKey());
            AppDatabase.get().getTrackDao().delete(item.getKey());
        }
        for (Keep item : keep) AppDatabase.get().getKeepDao().delete(item.getCid(), item.getKey());
        notifyDataChanged();
    }

    private static void insertAll(WebDavData data) {
        Backup backup = data.getData();
        AppDatabase.get().getSiteDao().insertOrUpdate(backup.getSite());
        AppDatabase.get().getLiveDao().insertOrUpdate(backup.getLive());
        // 源地址 Config 跳过：每台设备配自己的源，不被云端数据覆盖
        AppDatabase.get().getConfigDao().insertOrUpdate(Backup.withoutSources(backup.getConfig()));
        dropOtherCidKeep(backup.getKeep());
        dropOtherCidHistory(backup.getHistory());
        AppDatabase.get().getKeepDao().insertOrUpdate(backup.getKeep());
        AppDatabase.get().getHistoryDao().insertOrUpdate(backup.getHistory());
        for (Map.Entry<String, ?> entry : backup.getPrefers().entrySet()) {
            if (WebDavData.localOnly(entry.getKey())) continue;
            if (WebDavData.syncExcluded(entry.getKey())) continue; // 按 12-15 定调 B 排除：除 chat_server 外交流设置与系统设置不进网盘
            if (WebDavData.isSourcePref(entry.getKey())) continue;
            Prefers.put(entry.getKey(), entry.getValue());
        }
        CookieStore.apply(backup.getCookies());
        // jar 自存的登录态（spider）已拆到独立 spider.json，由 SpiderSync.pull() 单独落地；
        // 这里主文件的 backup 里已不带 spider，别再动本机 SpiderVault。
        // ConfigCache 仍不落盘：源缓存跟本机当前源绑定，别台的缓存对本机无用
    }

    private static <T> Set<String> keys(List<T> items, Function<T, String> key) {
        return new HashSet<>(map(items, key).keySet());
    }

    /**
     * 落地 Prefers。webdav=true 是网盘双向同步的落地，按 12-15 定调 B 走 syncExcluded
     * （除 chat_server 外交流设置与系统设置都不落）；webdav=false 是局域网推送 / 分享码，
     * 配置照旧完整落地，两套严格分开、不混在一起（马先生 2026-12-15：WebDAV 是同步的功能，
     * 局域网推送和交流模块中发送的配置是一致的，不要混在一起）。
     */
    private static void applyPrefers(Map<String, ?> target, Map<String, ?> current, boolean webdav) {
        if (target.isEmpty()) return;
        Map<String, Object> values = new HashMap<>();
        for (Map.Entry<String, ?> entry : target.entrySet()) {
            String name = entry.getKey();
            if (WebDavData.localOnly(name)) continue;
            if (webdav && WebDavData.syncExcluded(name)) continue;
            if (WebDavData.isSourcePref(name)) continue;
            // 老版本发送端的「系统设置」里还带着 ai_models 整串：按条合并，别整块覆盖掉本机的增删改
            if (AiSetting.KEY_MODELS.equals(name)) {
                AiSetting.applyRemote(entry.getValue() == null ? null : entry.getValue().toString());
                continue;
            }
            if (Objects.equals(current.get(name), entry.getValue())) continue;
            values.put(name, entry.getValue());
        }
        if (values.isEmpty()) return;
        for (Map.Entry<String, Object> entry : values.entrySet()) Prefers.put(entry.getKey(), entry.getValue());
    }

    /**
     * 同步把历史 / 收藏写进数据库后，通知开着的页面立刻重查。
     * 之前只有局域网推送（applyPush）发这个事件，WebDAV 同步（doSync/doPull）写完库就完了，
     * 首页的最近观看和收藏页一直显示旧数据，要重启 App 才变 —— 马先生在小米盒子上踩到（2026-10-05）。
     *
     * 同步收尾：只刷新播放记录，节目单 / 搜索结果这些浏览态页面一律不惊动。
     * 局域网推送走下面的带参版，不受这条约束。
     */
    private static void notifyDataChanged() {
        notifyDataChanged(false);
    }

    /**
     * full=false（WebDAV / 影视站同步）：走 RefreshDiff 动态刷新，只对真变了的域发
     * history / keep / star（12-16 马先生：同步完刷新太生硬，要无感、变动的刷出来）。
     * 11-12 定下的「不发 home()/category()、不整页重建」继续保留。
     *
     * full=true（局域网推送）：照旧发 history/keep/star + home()/category() 完整刷新。
     * 11-12 当场纠正：推送不是那两项同步，该怎么刷就怎么刷，推完点播源/登录态要立刻在首页看到。
     */
    private static void notifyDataChanged(boolean full) {
        if (!LowSpec.sync()) return;
        App.post(() -> {
            if (full) {
                // 局域网推送：照旧完整刷新（11-12 定，不受动态刷新约束）
                RefreshEvent.history();
                RefreshEvent.keep();
                RefreshEvent.star();
                RefreshEvent.home();     // 首页重新拉分类 + 重设标题
                RefreshEvent.category(); // 分类页原地重读
            } else {
                // WebDAV / 影视站同步：只把真变了的域刷出去，别无谓惊动页面（12-16 动态刷新）
                RefreshDiff.notifyIfChanged();
            }
            // 交流设置（服务器地址/频道）经「设置分享码 / 局域网推送 / 本地备份恢复」落地后，
            // 让聊天连接对齐新设置：幂等，仅当地址或频道真的变了才重连。
            // 网盘双向同步与主动推送是两套；这里在两处收尾都调一次，checkSettings 内部幂等。
            com.fongmi.android.tv.chat.ChatClient.get().checkSettings();
            // 同步路径不发 home()/category()/size()：首页分类、节目单、搜索结果都不重拉。
            // 变化的那几条由各 Adapter 的 AsyncListDiffer / BaseDiffCallback 差量分发，页面状态原地保留。
        });
    }

    /** 局域网推送刚把登录态 / 配置写进来：原地重载配置并完整刷新各页面，不重启进程 */
    public static void reloadInPlace() {
        if (!LowSpec.sync()) return;
        reload(false);
        notifyDataChanged(true);
    }

    /** 同步路径：静默重载，不惊动开着的页面 */
    private static void reload() {
        reload(true);
    }

    /**
     * 配置重新解析让变化立即生效。两条路径分开，别再一刀切：
     *
     * silent=true（WebDAV / 影视站同步）：走 loadSilent，不发 ConfigEvent、不弹公告。
     * 否则 VodConfig.load() 会经 ConfigEvent.vod() 让首页再发一轮 home()/history()，
     * 等于绕过 notifyDataChanged() 又整体刷一次，浏览节目单/搜索结果照样被打断。
     *
     * silent=false（局域网推送）：走普通 load()，照旧发 ConfigEvent 完整刷新，
     * 推完立刻看到新内容 —— 马先生 2026-11-12：推送该怎么刷就怎么刷。
     *
     * 关键：用当前内存里已经在用的 Config 重新加载，不调 init() 从数据库重新取——
     * init() 会 findOne(type) 按 time DESC 取一条，如果用户刚改了源但新源还在加载中
     * （config.update() 还没跑到、time 还是 0），findOne 就会返回旧源，
     * 把用户刚选的源给冲掉。源地址已经排除出同步，同步后没理由换源。
     */
    private static void reload(boolean silent) {
        App.post(() -> {
            if (silent) {
                VodConfig.loadSilent(VodConfig.get().getConfig(), homeOnly());
                LiveConfig.loadSilent(LiveConfig.get().getConfig(), noop());
                WallConfig.loadSilent(WallConfig.get().getConfig(), noop());
            } else {
                VodConfig.load(VodConfig.get().getConfig(), noop());
                LiveConfig.load(LiveConfig.get().getConfig(), noop());
                WallConfig.load(WallConfig.get().getConfig(), noop());
            }
        });
    }

    /** 配置重载只关心「有没有生效」，失败也不打扰用户 */
    private static Callback noop() {
        return new Callback() {
            @Override
            public void error(String msg) {
            }
        };
    }

    /**
     * 静默重载解析完成后，只让首页重拉一次推荐：站点刚重新解析过，推荐得按新站点出。
     * 只发 home()，不发 category()、不发 ConfigEvent，用户正在浏览的节目单和搜索结果
     * 不会被整页重建（同步后不打断浏览这条约定不变）。
     */
    private static Callback homeOnly() {
        return new Callback() {
            @Override
            public void success() {
                App.post(RefreshEvent::home);
            }

            @Override
            public void error(String msg) {
            }
        };
    }

    /** 三份里的同一键取出来当 JSON 数组（大模型那串是数组，别的键用不到） */
    private static JSONArray array(Object value) {
        if (!(value instanceof String)) return new JSONArray();
        String text = ((String) value).trim();
        if (text.isEmpty()) return new JSONArray();
        try {
            return new JSONArray(text);
        } catch (Exception e) {
            return new JSONArray();
        }
    }
}
