package com.fongmi.android.tv;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Process;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.impl.UpdateListener;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.SelfHost;
import com.fongmi.android.tv.ui.dialog.UpdateDialog;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Gitee;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.Download;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.GhRoute;
import com.fongmi.android.tv.utils.Github;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UpdateChannel;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.CacheControl;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 版本检测与下载。
 * 安装包的通道优先级（马先生 2026-10-31 定）：
 *   1. Gitee 发行仓（主，默认）：公开的仓库里只放版本文件和打好包的安装包，
 *      国内直连、下载快，不再依赖 115 网盘的登录额度。
 *   2. 自建网盘（备）：版本文件里带本机型包的完整地址，也是直连，gitee 取不到包时接着走它。
 *   3. GitHub Release（兜底）：前面两条都不通时才走，过公益加速代理，慢还可能撞上旧缓存。
 * 三个源的探测并发，版本文件都只读 json，谁给的版本新算谁的。
 */
public class Updater implements Download.Callback, UpdateListener {

    private static final int PROBE_TIMEOUT = 6000;
    /** 自建源的备用域名（12356.cool，走 CDN）首连慢，探测给它多一倍时间 */
    private static final int SELF_ALT_TIMEOUT = 12000;
    /** 测速线路上限：多了既费流量又拖慢老设备 */
    private static final int SPEED_LIMIT = 3;
    private static final int SPEED_TIMEOUT = 8000;
    private static final int SPEED_BYTES = 384 * 1024;
    /** 启动那轮探到的结果在这段时间内可以直接拿来用 */
    private static final long WARM_TTL = 3 * 60 * 1000;
    /** 探测总时限：线路有十条左右，不能让一条半死不活的把整体拖到十几秒 */
    private static final int PROBE_DEADLINE = 8000;
    /** 上一轮检查超过这么久还没收工，就当它卡死了，放行新一轮 */
    private static final long BUSY_TIMEOUT = 60 * 1000;
    /** 手动点「检查更新」时只挡这么久：上一轮多半是进首页的自动检查，用户等不了也该让他重来 */
    private static final long BUSY_TOL_FORCED = 3 * 1000;
    /** 启动那轮还在跑时，首页的检查最多等它这么久，等到了就不用自己再探一遍 */
    private static final long WARM_WAIT = 3 * 1000;
    /** 自建源亲口确认过「没有新版本」，这段时间内自动检查别反复去问 */
    private static final long WARM_NONE_TTL = 5 * 60 * 1000;
    /** 只有 GitHub 那几条说「没新版」（可能是代理攥着旧缓存），短时间别重复问就行 */
    private static final long WARM_NONE_SOFT_TTL = 30 * 1000;
    /** 网络一恢复就补探，但别被网络抖动反复触发 */
    private static final long WARM_RETRY_GAP = 30 * 1000;
    /** 弹框后给用户挑线路的最长等待：这段时间里每 1 秒看一眼好没好 */
    private static final int PREPARE_RETRY = 10;
    /** 自动检查走「临时开放仓库」那条绝路的间隔；手动点「检查更新」随时可以走 */
    private static final long RESCUE_GAP = 6 * 60 * 60 * 1000;

    private static final Object LOCK = new Object();

    private static volatile List<Probe> warm; // 启动时预热探到的线路结果
    private static volatile long warmAt;
    private static volatile long warmNone; // 自建源上次确认「没有新版本」的时刻
    private static volatile long warmNoneSoft; // 只有 GitHub 说没新版的时刻（可能是代理旧缓存）
    private static volatile long warmTry;
    private static volatile boolean warming; // 启动那轮是不是还在跑：首页撞上了就等它，别自己再探一遍
    private static volatile boolean watched;
    private static volatile boolean busy;    // 正在检查标记：连点不会叠好几轮
    private static volatile long busyAt;
    private static volatile boolean hourlyScheduled; // 整点调度只挂一次
    private static volatile boolean silentBusy;      // 整点静默下载没跑完前，不叠下一轮

    private final List<Probe> backup = new ArrayList<>();

    private Download download;
    private UpdateDialog dialog;
    private boolean forced;
    private boolean retried;
    private Probe route;
    private String apk;
    private String tag;
    private long size;
    /** 后台下载完成前先把弹框内容存着，下完才弹（马先生 2026-12-15） */
    private String pendingName;
    private String pendingDesc;
    private java.lang.ref.WeakReference<FragmentActivity> pendingActivity;
    /** 按 tag 判重：10 分钟一轮可能新建 Updater 实例，别每轮叠一层更新框 */
    private static volatile String shownTag;
    /** 手动点版本号时的下载进度框：只在 forced 那一轮显示，自动检查与后台预下载一律不弹 */
    private UpdateDialog progressDialog;
    private boolean progressShown;

    private Updater() {
    }

    public static Updater create() {
        return new Updater();
    }

    private File getFile() {
        return Path.cache("update.apk");
    }

    private static String getJson() {
        return Github.getJson(BuildConfig.FLAVOR_mode);
    }

    /**
     * 版本文件带个时间戳再取：公益代理会缓存 raw 内容，
     * 不带这个参数改了更新说明可能还拿到旧的。
     */
    private static String getJsonUrl() {
        String url = getJson();
        return url + (url.contains("?") ? "&" : "?") + "_t=" + System.currentTimeMillis();
    }

    /**
     * 版本检测提前：App 一启动就**把整个检查跑完**（走独立线程，不跟首页的请求排队），
     * 等首页要检查更新时直接拿这份结果弹框，用户不用对着首页干等网络。
     *
     * 以前这里只探 GitHub 那几条线路，而且探到旧版本就记一笔「已知最新」，
     * 把后面首页的自动检查**直接憋掉五分钟**——可 GitHub 那几条走的是公益加速代理，
     * 代理攥着旧缓存是常态，于是"明明发了新版，打开 App 却一点反应都没有，
     * 非得手动点一下版本号"。现在这轮跟真正的检查一样：自建源（自己的网盘，没有缓存）
     * 和 GitHub 各条线路一起并发探，谁给的版本新算谁的；只有自建源亲口说"你就是最新"，
     * 才敢长时间不去问。
     */
    /**
     * 后台静默检测（马先生 2026-12-15 改为每 10 分钟一次，原为整点每小时）：
     * APP 运行期间每 10 分钟查一次版本，有新版就在后台把包下到 update.apk。
     * 下载完成后才弹更新提示，由 showPending() 负责；这里只管检测 + 后台下载，不弹框。
     * 绝不自动安装；下载走独立后台线程并复用 createDownload 的断点/大小/zip 头校验，
     * 跟用户手动点更新写的是同一个文件、同一份标记。
     */
    public static void scheduleHourly() {
        if (hourlyScheduled) return;
        hourlyScheduled = true;
        final long period = TimeUnit.MINUTES.toMillis(10);
        try {
            Task.scheduler().scheduleAtFixedRate(Updater::silentCheck, period, period, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            hourlyScheduled = false;
        }
    }

    private static void silentCheck() {
        try {
            if (!Setting.getUpdate()) return;
            if (silentBusy || busy) return; // 别和用户手动点的那轮检查抢同一个文件
            silentBusy = true;
            new Thread(() -> {
                boolean started = false;
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    Found found = probeBoth(true, false);
                    Probe best = pick(found.probes, found.self);
                    if (best == null || best.code <= BuildConfig.VERSION_CODE) return;
                    JSONObject object = new JSONObject(best.body);
                    final String tag = object.optString("tag");
                    if (tag.isEmpty() || tag.equals(Setting.getUpdateSkip())) return;
                    // 这版已下好：别重复下，但借这轮检测补一次弹提示
                    //（上一轮下完时可能正在全屏播放被按住，showPending 会等退出全屏再弹）
                    if (prefetched(tag)) {
                        Updater ready = create();
                        ready.tag = tag;
                        ready.pendingName = object.optString("name", "");
                        ready.pendingDesc = ready.wrap(object.optString("desc"));
                        App.post(ready::showPending);
                        return;
                    }
                    String url = best.apk == null || best.apk.isEmpty()
                            ? (Gitee.is(best.route) ? Gitee.apk(tag) : create().getApk(tag)) : best.apk;
                    if (url.isEmpty()) return;
                    Updater u = create();
                    u.tag = tag;
                    u.apk = url;
                    u.route = best;
                    u.download = u.createDownload(best.route);
                    if (u.download == null) return;
                    started = true;
                    u.download.start(new Download.Callback() {
                        @Override
                        public void progress(int progress) {
                        }

                        @Override
                        public void error(String msg) {
                            silentBusy = false;
                            DebugLog.d("Update", "整点预下载失败，下个整点再试：" + msg);
                        }

                        @Override
                        public void success(File file) {
                            if (file != null && file.exists()) {
                                Prefers.put("update_size", file.length());
                                Prefers.put("update_tag", tag);
                                Prefers.put("update_prefetched", true);
                                DebugLog.d("Update", "后台下载完成 tag=" + tag + " size=" + file.length());
                                // 下完才弹提示（马先生 2026-12-15）；全屏播放时 showPending 会按住不弹
                                Updater u = create();
                                u.tag = tag;
                                u.apk = url;
                                u.pendingName = object.optString("name", "");
                                u.pendingDesc = u.wrap(object.optString("desc"));
                                App.post(u::showPending);
                            }
                            silentBusy = false;
                        }
                    });
                } catch (Throwable ignored) {
                } finally {
                    if (!started) silentBusy = false;
                }
            }, "update-hourly").start();
        } catch (Throwable ignored) {
            silentBusy = false; // 调度器不能因为一次异常就永久停摆
        }
    }

    /** 这一版的整包已经在后台下好，且确实是个能装的 APK */
    private static boolean prefetched(String tag) {
        if (tag == null || !tag.equals(Prefers.getString("update_tag"))) return false;
        long size = Prefers.getLong("update_size");
        File file = Path.cache("update.apk");
        return size > 0 && file.exists() && file.length() >= size && isInstallable(file);
    }

    public static void prewarm() {
        if (!Setting.getUpdate()) return;
        if (warm != null && System.currentTimeMillis() - warmAt < WARM_TTL) return;
        if (warming) return;
        warming = true;
        new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); // 别跟首页抢
                // 上回走绝路把仓库翻成公开、还没来得及翻回去（多半是下完包就装、进程被杀了）：补一次
                if (Setting.isGithubPublic()) Github.restore();
                Found found = probeBoth(true, false); // 先问网盘，网盘没搭理才去试 GitHub 那几条
                List<Probe> probes = found.probes;
                Probe self = found.self;
                Probe best = pick(probes, self);
                if (best == null) return; // 一条都没通，下次再试
                if (best.code <= BuildConfig.VERSION_CODE) {
                    // 自建源的话可信（自己的网盘不经代理，没有缓存）；只有 GitHub 说旧，
                    // 那多半是代理缓存，短暂歇一会儿就得了，别把自动更新憋死
                    if (self != null) warmNone = System.currentTimeMillis();
                    else warmNoneSoft = System.currentTimeMillis();
                    return;
                }
                List<Probe> all = new ArrayList<>(probes);
                if (self != null) all.add(self);
                warm = all;
                warmAt = System.currentTimeMillis();
            } catch (Throwable ignored) {
            } finally {
                warming = false;
                synchronized (LOCK) {
                    LOCK.notifyAll();
                }
            }
        }, "update-warm").start();
    }

    /**
     * 启动那轮还在跑就等它一会儿。首页刚起来就自己再探一遍，等于同样的网络请求发两趟，
     * 老盒子上还会互相抢带宽，两边都变慢——不如等这一轮出结果。
     */
    private static void awaitWarm(long wait) {
        if (!warming) return;
        long deadline = System.currentTimeMillis() + wait;
        synchronized (LOCK) {
            while (warming && System.currentTimeMillis() < deadline) {
                try {
                    LOCK.wait(Math.max(1, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /**
     * 从所有探测结果里挑版本号最新的那份。
     *
     * 关键：各条加速代理的缓存新旧不一，刚发版那一阵有的给新版、有的还攥着旧版。
     * 以前只看耗时最短的那条，它要是恰好缓存了旧版本，就判定"已是最新"——
     * 表现出来就是要点很多次，哪次最快那条是新鲜的才弹框。现在任何一条拿到新版都算数。
     */
    private static Probe newest(List<Probe> probes) {
        Probe best = null;
        if (probes == null) return null;
        for (Probe item : probes) {
            if (item == null || item.code <= 0) continue;
            if (best == null || item.code > best.code) best = item;
        }
        return best;
    }

    /**
     * 定用哪份：默认顺序 码云 → 网盘 → GitHub，比版本号谁新用谁；版本一样新按这个顺序取靠前的。
     * 用户手动锁定了某条通道时那条排在最前，它取不到（或网盘上没有本机型的包）才往后退 ——
     * 手动指定是「优先走它」，不是「只许走它」，锁错通道不至于就更新不了。
     */
    private static Probe pick(List<Probe> probes, Probe self) {
        List<Probe> order = new ArrayList<>();
        String fixed = UpdateChannel.fixed(); // null = 自动
        if (Gitee.is(fixed)) addUsable(order, giteeOf(probes));
        else if (SelfHost.is(fixed)) addUsable(order, self);
        else if (Github.is(fixed)) addUsable(order, githubOf(probes));
        addUsable(order, giteeOf(probes));
        addUsable(order, self);
        addUsable(order, githubOf(probes));
        Probe best = null;
        for (Probe item : order) if (best == null || item.code > best.code) best = item;
        return best;
    }

    private static void addUsable(List<Probe> order, Probe probe) {
        if (!usable(probe) || order.contains(probe)) return;
        order.add(probe);
    }

    /** 这份真能拿来更新：有版本号，而且网盘那份必须带本机型的包地址 */
    private static boolean usable(Probe probe) {
        if (probe == null || probe.code <= 0) return false;
        if (SelfHost.is(probe.route) && (probe.apk == null || probe.apk.isEmpty())) return false;
        return true;
    }

    /** GitHub 那几条线路里版本最新的那份（码云和网盘不算在内） */
    private static Probe githubOf(List<Probe> probes) {
        Probe best = null;
        if (probes == null) return null;
        for (Probe item : probes) {
            if (item == null || Gitee.is(item.route) || SelfHost.is(item.route)) continue;
            if (best == null || item.code > best.code) best = item;
        }
        return best;
    }

    /** 自建源和 Gitee 都是直连自己的东西：地址本来就是完整的，不能往前面拼加速前缀 */
    private static boolean straight(String route) {
        return SelfHost.is(route) || Gitee.is(route);
    }

    /** 预热结果里已经含 Gitee 那份的话，就不用再问一遍了 */
    private static Probe giteeOf(List<Probe> probes) {
        if (probes == null) return null;
        for (Probe item : probes) if (Gitee.is(item.route)) return item;
        return null;
    }

    /**
     * 问 Gitee 发行仓要版本文件（默认主通道）。
     * 走的不是 GhRoute 那几条线路 —— 国内直连，不用代理，也不用任何认证。
     */
    private static Probe giteeProbe() {
        long start = System.currentTimeMillis();
        Request request = new Request.Builder().url(Gitee.jsonUrl())
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .get().build();
        try (Response res = OkHttp.client(PROBE_TIMEOUT).newCall(request).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            String body = res.body().string();
            int code = new JSONObject(body).optInt("code");
            if (code <= 0) return null;
            DebugLog.d("Update", "Gitee 返回 code=" + code + " 用时 " + (System.currentTimeMillis() - start) + "ms");
            return new Probe(Gitee.ROUTE, System.currentTimeMillis() - start, body, code);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 最后一招（马先生 2026-11-01 定）：码云和网盘都彻底取不到、GitHub 那几条代理也全撞墙时，
     * **把仓库临时转成公开**，取完再转回私有。
     *
     * 为什么非得这样：仓库是私有的，私有仓库的 raw 和 release 附件匿名取一律 404（有的还先给 403），
     * 前面那堆加速代理再快也只是把 404 更快地送回来。所以这一步的触发条件就是「前两条都完全没法更新」
     * —— 码云和网盘一份都拿不到（超时 / 403 / 404 都算），GitHub 那几条也全军覆没。
     *
     * 取到版本文件后并不立刻转回私有：包还没下呢。标记留在 {@link Setting#isGithubPublic()}，
     * 下完包（见 {@link #dismiss()}）或下次启动（见 {@link #prewarm()}）一定转回去。
     * 另外自动检查最多六小时走一次这条绝路，免得网络一抽就把仓库反复翻成公开；手动点不受此限。
     */
    private static Probe rescue(Probe gitee, Probe self, boolean forced) {
        if (usable(gitee) || usable(self)) return null; // 前两条还有一条能更新，轮不到这一步
        if (!Github.hasToken()) return null;
        if (!forced && System.currentTimeMillis() - Setting.getRescueAt() < RESCUE_GAP) return null;
        if (!Github.open()) return null;
        try {
            Probe best = newest(probeAll(getRoutes(true), getJsonUrl(), 0));
            if (best == null) {
                Github.restore(); // 白翻一次，赶紧转回私有
                return null;
            }
            DebugLog.d("Update", "最后一招：仓库临时转公开，GitHub 拿到 code=" + best.code);
            App.post(() -> Notify.show(R.string.update_rescue));
            return best;
        } catch (Throwable e) {
            Github.restore();
            return null;
        }
    }

    /**
     * 问自建网盘要版本文件。这一步不走 GhRoute 的任何线路，直连自己的服务器；
     * 两个域名一一试（169876.xyz 主、12356.cool 备），哪个通就用哪个，都不通返回 null，
     * 后面完全按 GitHub 的老路走。
     */
    private static Probe selfProbe() {
        int count = SelfHost.count();
        if (count <= 1) return selfProbe(0);
        // 两个域名**同时**发，谁先回来用谁。以前是串着试：主域名先耗满 6 秒超时，
        // 再拿备用域名重新握手（走 CDN，冷启动实测要 3~9 秒），加起来十几秒就没了——
        // 这也是"打开 App 要等半天才出更新提示"的一大半时间。
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            AtomicBoolean claimed = new AtomicBoolean();
            ExecutorCompletionService<Probe> service = new ExecutorCompletionService<>(pool);
            for (int i = 0; i < count; i++) {
                int at = (SelfHost.index() + i) % count; // 从上次通的那个先发，先到先得
                service.submit(() -> claim(selfProbe(at), at, claimed));
            }
            long deadline = System.currentTimeMillis() + SELF_ALT_TIMEOUT + 1000;
            for (int i = 0; i < count; i++) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                Future<Probe> future = service.poll(left, TimeUnit.MILLISECONDS);
                if (future == null) break;
                Probe probe = future.get();
                if (probe != null) return probe;
            }
        } catch (Exception ignored) {
        } finally {
            pool.shutdownNow();
        }
        return null;
    }

    /** 谁先探通就用哪个域名（后面回来的那个别抢） */
    private static Probe claim(Probe probe, int at, AtomicBoolean claimed) {
        if (probe != null && claimed.compareAndSet(false, true)) SelfHost.use(at);
        return probe;
    }

    private static Probe selfProbe(int at) {
        try {
            // 备用域名走 CDN，冷启动握手实测要 3~9 秒，6 秒的默认超时不够用，给它放宽
            long timeout = at == 0 ? PROBE_TIMEOUT : SELF_ALT_TIMEOUT;
            Request request = new Request.Builder().url(SelfHost.json(at))
                    .header("Authorization", SelfHost.auth())
                    .header("Cache-Control", "no-cache")
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .get().build();
            try (Response res = OkHttp.client(timeout).newCall(request).execute()) {
                if (!res.isSuccessful() || res.body() == null) return null;
                String body = res.body().string();
                JSONObject json = new JSONObject(body);
                int code = json.optInt("code");
                if (code <= 0) return null;
                JSONObject map = json.optJSONObject("apk");
                // 版本文件里写的是主域名，备用域名探通时得换成备用域名，不然下载还会去撞墙
                String apk = map == null ? "" : SelfHost.rewrite(map.optString(SelfHost.key()));
                DebugLog.d("Update", "自建源 " + SelfHost.host(at) + " code=" + code + (apk.isEmpty() ? "（本机型的包不在网盘上，走 GitHub）" : " 有包"));
                return new Probe(SelfHost.ROUTE, 0, body, code, apk);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** 两轮探测的结果合到一起（按线路去重，后一轮的为准） */
    private static List<Probe> merge(List<Probe> first, List<Probe> second) {
        List<Probe> all = new ArrayList<>();
        if (first != null) all.addAll(first);
        if (second == null) return all;
        for (Probe item : second) {
            if (item == null) continue;
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i) != null && all.get(i).route.equals(item.route)) all.remove(i--);
            }
            all.add(item);
        }
        return all;
    }

    /**
     * 网络恢复补探：刚开机那一刻 Wi-Fi 常常还没连上，App 启动时那次预热就是白跑的，
     * 结果只能等到进首页才查。这里盯着网络，一通上来就补探一次。
     * 注册完一直挂着，跟进程同寿，不用注销。
     */
    public static void watch() {
        if (watched) return;
        watched = true;
        try {
            ConnectivityManager manager = (ConnectivityManager) App.get().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return;
            NetworkRequest request = new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
            manager.registerNetworkCallback(request, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    retryWarm();
                }

                @Override
                public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities capabilities) {
                    if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) retryWarm();
                }
            });
        } catch (Throwable ignored) {
            // 个别设备上这一步会甩 SecurityException，注册不上就还按老样子走，不值当崩
        }
    }

    private static void retryWarm() {
        if (!Setting.getUpdate()) return;
        long now = System.currentTimeMillis();
        if (now - warmTry < WARM_RETRY_GAP) return;
        warmTry = now;
        prewarm();
    }

    /** 启动那轮的结果还新鲜就拿过来用，省掉一次探测 */
    private static List<Probe> fresh() {
        if (warm == null) return null;
        if (System.currentTimeMillis() - warmAt > WARM_TTL) return null;
        return warm.isEmpty() ? null : warm;
    }

    /** 预热结果里已经含自建源那份的话，就不用再问一遍网盘了 */
    private static Probe selfOf(List<Probe> probes) {
        if (probes == null) return null;
        for (Probe item : probes) if (SelfHost.is(item.route)) return item;
        return null;
    }

    /**
     * 是不是刚确认过「没有新版本」。
     * 自建源说的最新才真算数（自己的网盘没有缓存）；只有 GitHub 那几条说最新，
     * 很可能是代理攥着旧版本，歇一小会儿就得再问，不能把自动更新憋死。
     */
    private static boolean recentlyNone() {
        long now = System.currentTimeMillis();
        if (now - warmNone < WARM_NONE_TTL) return true;
        return now - warmNoneSoft < WARM_NONE_SOFT_TTL;
    }

    private String getApk(String tag) {
        if (tag == null || tag.isEmpty()) return "";
        return Github.getApk(tag, BuildConfig.FLAVOR_mode + "-" + BuildConfig.FLAVOR_abi);
    }

    public Updater force() {
        forced = true;
        warm = null; // 手动点的「检查更新」必须真去问一次，不能用启动时那份
        shownTag = null; // 手动查一次就允许这一版的提示再弹，别被判重憋住
        Setting.putUpdateSkip(""); // 手动点就是要看最新的，以前跳过的不算数
        Notify.show(R.string.update_check);
        Setting.putUpdate(true); // 手动查过一次，自动检查也顺手恢复
        return this;
    }

    public void start(FragmentActivity activity) {
        if (!Setting.getUpdate()) return;
        if (!enter()) {
            // 上一轮还没跑完。手动点的时候说一声，别让人以为没点到又连着点
            if (forced) App.post(() -> Notify.show(R.string.update_checking));
            return;
        }
        // 走自己的线程：Task 那个池子首页也在用，挤上去可能排队排到几十秒后
        new Thread(() -> {
            try {
                doInBackground(activity);
            } finally {
                busy = false;
            }
        }, "update-check").start();
    }

    /** 一次只跑一轮检查；上一轮真卡死了也别把更新功能憋死。手动点只挡三秒，别让人干等 */
    private boolean enter() {
        long now = System.currentTimeMillis();
        long tolerate = forced ? BUSY_TOL_FORCED : BUSY_TIMEOUT;
        if (busy && now - busyAt < tolerate) return false;
        busy = true;
        busyAt = now;
        return true;
    }

    private void doInBackground(FragmentActivity activity) {
        try {
            List<Probe> probes = fresh(); // 启动那轮探到的结果还新鲜就直接用
            if (probes == null) {
                // 启动那轮多半还在跑（首页比它快），等它一会儿，拿到了就省掉一趟重复探测
                awaitWarm(WARM_WAIT);
                probes = fresh();
            }
            // 刚确认过没有新版本，自动检查就别反复去问了（手动点不受此限）
            if (probes == null && !forced && recentlyNone()) return;
            Probe self = selfOf(probes);
            // Gitee 是默认主通道：预热那份里没有它就还得补问一次
            if (probes == null || self == null || giteeOf(probes) == null) {
                Found found = probeBoth(probes == null, forced); // GitHub 那份已经有了就只补探 Gitee 和自建源
                if (found.probes != null && !found.probes.isEmpty()) probes = merge(probes, found.probes);
                if (self == null) self = found.self;
            }
            // 手动点的，探测全挂就自动再试一轮，别让用户干等着以为没点到
            if (forced && (probes == null || probes.isEmpty())) {
                Found again = probeBoth(true, true);
                if (again.probes != null && !again.probes.isEmpty()) probes = merge(probes, again.probes);
                if (self == null) self = again.self;
            }
            Probe best = pick(probes, self);
            // 全都拿不到时，先把 GitHub 那几条（直连 → 代理）按老规矩试一遍，
            // 真的一条都不通才轮到「临时开放仓库」那条绝路
            if (best == null) {
                List<Probe> github = probeAll(getRoutes(forced), getJsonUrl(), 0);
                if (github != null && !github.isEmpty()) {
                    probes = merge(probes, github);
                    best = pick(probes, self);
                }
            }
            if (best == null) {
                Probe rescue = rescue(giteeOf(probes), self, forced);
                if (rescue != null) {
                    if (probes == null) probes = new ArrayList<>();
                    probes.add(rescue);
                    best = rescue;
                }
            }
            // 手动点：第一轮拿到的可能全是代理的旧缓存，换个时间戳再问一轮，哪条新用哪条
            if (forced && best != null && best.code <= BuildConfig.VERSION_CODE) {
                List<Probe> again = probeAll(getRoutes(true), getJsonUrl(), 0);
                if (again != null && !again.isEmpty()) {
                    probes = merge(probes, again);
                    best = pick(probes, self);
                }
            }
            if (best == null) {
                fail(R.string.update_check_fail);
                return;
            }
            JSONObject object = new JSONObject(best.body);
            String name = object.optString("name");
            String desc = wrap(object.optString("desc"));
            tag = object.optString("tag");
            int code = object.optInt("code");
            // 这一版用户点过「取消」：不再反复弹他不想装的那一版，出新版本照旧提醒
            if (!forced && !tag.isEmpty() && tag.equals(Setting.getUpdateSkip())) return;
            if (code <= BuildConfig.VERSION_CODE) {
                if (code > 0) {
                    // 只有直连那两家（自建网盘 / Gitee）亲口说「你就是最新」才敢长时间不去问；
                    // 要是这句话来自 GitHub，很可能是代理攥着旧缓存，歇一小会儿就得再问
                    // （否则就是"发新版了检测不到"）
                    if (straight(best.route)) warmNone = System.currentTimeMillis();
                    else warmNoneSoft = System.currentTimeMillis();
                }
                if (forced) App.post(() -> Notify.show(R.string.update_latest));
                return;
            }
            // 自建源的版本文件里带着本机型的包地址；Gitee / GitHub 上没有，按 tag 拼
            String url = best.apk == null || best.apk.isEmpty() ? (Gitee.is(best.route) ? Gitee.apk(tag) : getApk(tag)) : best.apk;
            if (url.isEmpty()) {
                fail(R.string.update_check_fail);
                return;
            }
            apk = url;
            // 整点已把这一版下好：弹框里说明点确定就直接装，不用再等下载
            final String text = prefetched(tag) ? desc + "\n\n" + App.get().getString(R.string.update_prefetched) : desc;
            // 马先生 2026-12-15：检测到更新后**后台下载安装包，下载完成才弹更新提示**。
            // 先把弹框内容存起来，等 success() 里 showPending() 再弹；这里只启动下载。
            pendingName = name;
            pendingDesc = text;
            pendingActivity = new java.lang.ref.WeakReference<>(activity);
            // 手动点「检查更新」给一句反馈，别让人点了没反应（自动检查保持安静）
            if (forced) App.post(() -> Notify.show(R.string.update_check));
            if (prefetched(tag)) {
                // 这一版已经下好了（整点预下载），不用再下，也不用显示进度，等合适时机直接弹
                App.post(this::showPending);
                return;
            }
            // 手动点版本号：下载期间给一个带百分比的进度框（马先生 2026-12-23）。
            // 自动更新、后台静默预下载、重新安装都不走这里，行为完全保持现状。
            if (forced) App.post(this::showProgress);
            if (straight(best.route)) {
                // 自建源和 Gitee 都是直连，就这一条路，不用再挑线路测速。
                // 但别的源还是要留在备用名单里 —— 万一这一条下载中途挂了，还能自动换下家，
                // 不能说「默认通道连不上就更新不了」（2026-10-31 马先生：通道要能退得回来）。
                route = best;
                backupProbes(probes, best);
                download = createDownload(best.route);
            } else {
                // 挑哪条线路下、整包多大，同步做完就开下（用户此刻没有任何框要等）
                prepare(probes);
            }
            // 后台开下：下完由 success() 弹提示，失败由 error()/next() 换线路重试
            if (download != null) download.start(this);
            else fail(R.string.update_download_fail);
        } catch (Exception e) {
            e.printStackTrace();
            fail(R.string.update_check_fail);
        }
    }

    /**
     * 手动点版本号后的「正在下载安装包」进度框：按钮上显示百分比，取消按钮掐下载。
     * 只影响手动那一轮的交互反馈，下载通道、断点续传、换线路重试与自动更新一概不变。
     * 用 WeakReference 拿住的页面可能已经切走，状态不对就退化成原来的一句话提示，绝不崩。
     */
    private void showProgress() {
        if (progressShown || !forced) return;
        FragmentActivity activity = pendingActivity == null ? null : pendingActivity.get();
        if (activity == null || activity.isDestroyed() || activity.isFinishing()
                || activity.getSupportFragmentManager().isStateSaved()) {
            Notify.show(R.string.update_download);
            return;
        }
        try {
            progressShown = true;
            progressDialog = UpdateDialog.create()
                    .title(ResUtil.getString(R.string.update_download))
                    .desc(ResUtil.getString(R.string.update_download_desc))
                    .listener(new UpdateListener() {
                        @Override
                        public void onCancel(View view) {
                            if (download != null) download.cancel();
                            dismissProgress();
                            Notify.show(R.string.update_skip);
                        }

                        @Override
                        public void onConfirm(View view) { // 下载中按钮就是进度条，点了没动作
                        }
                    })
                    .show(activity);
        } catch (Exception ignored) {
            progressDialog = null;
            Notify.show(R.string.update_download);
        }
    }

    private void dismissProgress() {
        try {
            if (progressDialog != null) progressDialog.dismiss();
        } catch (Exception ignored) {
        }
        progressDialog = null;
    }

    /** 手动检查失败了一定要出声，以前是静悄悄返回，只能再点一次碰运气 */
    private void fail(int resId) {
        App.post(() -> dismissProgress());
        if (!forced) return;
        App.post(() -> Notify.show(resId));
    }

    /** 弹框之后才做的活：选最快线路 + 量整包大小，做好了就把 download 挂上 */
    private void prepare(List<Probe> probes) {
        try {
            Probe pick = choose(probes, apk);
            if (pick == null) return;
            route = pick;
            download = createDownload(pick.route);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 更新说明的换行：json 里写成 \n（真换行）或 \\n（字面反斜杠 n）都能正常分行
     */
    private String wrap(String desc) {
        if (desc == null) return "";
        return desc.replace("\\n", "\n").replace("<br>", "\n").replace("<br/>", "\n");
    }

    /**
     * 参与探测的 GitHub 线路：**默认直连**，直连不通再自动过代理 —— 这个顺序是 GhRoute 里定好的，
     * 用户不再在设置里挑代理（挑了也没用，代理哪天通哪天不通用户判断不了）。
     * 日常自动检查只带最快的三条（外加直连），手动点「检查更新」才把整张表拿出来。
     */
    private static List<String> getRoutes() {
        return GhRoute.candidates();
    }

    private static List<String> getRoutes(boolean all) {
        return all ? GhRoute.candidatesAll() : GhRoute.candidates();
    }

    /**
     * 换版本就丢掉上一版的半成品；同一个包记住大小，下次能接着下
     */
    private Download createDownload(String route) {
        if (!tag.equals(Prefers.getString("update_tag"))) {
            Path.clear(getFile());
            Prefers.put("update_tag", tag);
            Prefers.put("update_size", 0L);
            size = 0;
        }
        if (size <= 0) size = Prefers.getLong("update_size");
        if (size <= 0) size = probeSize(route);
        if (size > 0) Prefers.put("update_size", size);
        // 校验：装之前确认这是个真 APK（>20MB 且 zip 头），别把代理的报错页丢给安装器
        Download download = Download.create(url(route, apk), getFile()).expect(size).verify(20L * 1024 * 1024);
        // 自建源是直连自己的网盘：不走加速线路，但要带上认证
        if (SelfHost.is(route)) return download.header("Authorization", SelfHost.auth()).client(OkHttp.client(TimeUnit.SECONDS.toMillis(60)));
        // Gitee 也是直连，同样不能往地址前面拼加速前缀
        return download.client(Gitee.is(route) ? OkHttp.client(TimeUnit.SECONDS.toMillis(60)) : GhRoute.stream(route));
    }

    /** 自建源、Gitee 的包地址本来就是完整的，不能再往前面拼加速前缀 */
    private static String url(String route, String apk) {
        return straight(route) ? apk : GhRoute.wrap(route, apk);
    }

    /**
     * 只取 1 个字节，从 Content-Range 里拿到整包大小
     */
    private long probeSize(String route) {
        Request request = new Request.Builder().url(url(route, apk)).header("Range", "bytes=0-0").get().build();
        if (SelfHost.is(route)) request = request.newBuilder().header("Authorization", SelfHost.auth()).build();
        try (Response res = GhRoute.probe(route, 10000).newCall(request).execute()) {
            String range = res.header("Content-Range");
            if (range != null && range.contains("/")) return Long.parseLong(range.substring(range.lastIndexOf('/') + 1).trim());
            String length = res.header("Content-Length");
            return res.code() == 200 && length != null ? Long.parseLong(length) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 一轮探测的两份结果：GitHub 各条线路 + 自建源 */
    private static class Found {
        List<Probe> probes;
        Probe self;
    }

    /**
     * Gitee / 自建源 / GitHub 线路的探测。
     *
     * 顺序（2026-10-31 起）：**先问 Gitee**（默认主通道，国内直连最快），它给了版本就算数；
     * Gitee 没搭理再补问自建网盘（网盘上有这台机型的包才够），两条都没说法才去试 GitHub
     * 那几条代理线路 —— 走代理还要一趟趟握手，日常能不试就不试。
     * 手动点「检查更新」时不省这几趟：三个源一起探，慢一点也要查准。
     */
    private static Found probeBoth(boolean github, boolean forced) {
        Found found = new Found();
        if (!github) {
            Found quiet = probeQuiet();
            found.probes = quiet.probes;
            found.self = quiet.self;
            return found;
        }
        // 显式写成 Callable：方法引用既能当 Callable 又能当 Runnable（返回值丢掉），不写清楚编译器分不出来
        Callable<Probe> giteeTask = Updater::giteeProbe;
        Callable<Probe> selfTask = Updater::selfProbe;
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<Probe> gitee = pool.submit(giteeTask);
            Future<Probe> self = pool.submit(selfTask);
            boolean askGithub = forced;
            // 两个请求是同时在跑的，所以按「同一个总时限的剩余时间」去等，
            // 别让 Gitee 磨蹭掉自建网盘的时间（以前两趟串着等最坏要二十二秒）
            long deadline = System.currentTimeMillis() + SELF_ALT_TIMEOUT + 2000;
            Probe gp = await(gitee, Math.max(1, deadline - System.currentTimeMillis()));
            if (gp != null) {
                found.probes = new ArrayList<>();
                found.probes.add(gp);
            }
            if (!forced) {
                found.self = await(self, Math.max(1, deadline - System.currentTimeMillis()));
                // Gitee 有结论就收工，连 GitHub 都不用问；Gitee 没搭理才看网盘上有没有本机型的包
                askGithub = gp == null && (found.self == null || found.self.apk == null || found.self.apk.isEmpty());
            }
            if (askGithub) {
                Callable<List<Probe>> probeTask = () -> probeAll(getRoutes(forced), getJsonUrl(), BuildConfig.VERSION_CODE);
                Future<List<Probe>> probes = pool.submit(probeTask);
                List<Probe> result = null;
                try {
                    result = probes.get(PROBE_DEADLINE + PROBE_TIMEOUT + 2000, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
                if (result != null && !result.isEmpty()) {
                    if (found.probes == null) found.probes = result;
                    else found.probes.addAll(result);
                }
            }
            if (found.self == null) found.self = await(self, SELF_ALT_TIMEOUT + 2000);
        } finally {
            pool.shutdownNow();
        }
        return found;
    }

    /** GitHub 那份已经探到了，这里只补探 Gitee 和自建网盘 */
    private static Found probeQuiet() {
        Found found = new Found();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Probe> gitee = pool.submit((Callable<Probe>) Updater::giteeProbe);
            Future<Probe> self = pool.submit((Callable<Probe>) Updater::selfProbe);
            Probe gp = await(gitee, PROBE_TIMEOUT + 2000);
            if (gp != null) {
                found.probes = new ArrayList<>();
                found.probes.add(gp);
            }
            found.self = await(self, SELF_ALT_TIMEOUT + 2000);
        } finally {
            pool.shutdownNow();
        }
        return found;
    }

    /** 等到它出结果，超时或出错就算没探到 */
    private static Probe await(Future<Probe> future, long timeout) {
        try {
            return future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 并发探测各条线路能不能取到版本文件，按耗时排序。
     *
     * @param stopAbove 大于 0 时，任何一条线路拿到比它更新的版本就**立刻收工**
     *                  （剩下的慢线路不等了）：检测的目的是知道有没有新版，
     *                  不是把十条线路的耗时都量一遍。
     */
    private static List<Probe> probeAll(List<String> routes, String url, int stopAbove) {
        List<Probe> result = new ArrayList<>();
        if (routes.isEmpty()) return result;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(routes.size(), 8));
        try {
            ExecutorCompletionService<Probe> service = new ExecutorCompletionService<>(pool);
            for (String route : routes) service.submit(() -> probe(route, url));
            // 整体设个 deadline：快的线路基本都在前几秒回来，剩下的慢的直接不等
            long deadline = System.currentTimeMillis() + PROBE_DEADLINE;
            for (int i = 0; i < routes.size(); i++) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                Future<Probe> future = service.poll(Math.min(left, PROBE_TIMEOUT), TimeUnit.MILLISECONDS);
                if (future == null) break;
                Probe item = future.get();
                if (item == null) continue;
                result.add(item);
                if (stopAbove > 0 && item.code > stopAbove) break; // 已经有新版了，收工
            }
        } catch (Exception ignored) {
        } finally {
            pool.shutdownNow();
        }
        result.sort((a, b) -> Long.compare(a.cost, b.cost));
        return result;
    }

    private static Probe probe(String route, String url) {
        long start = System.currentTimeMillis();
        // 版本文件绝不能拿缓存的：时间戳参数（getJsonUrl）只挡得住按 URL 缓存的代理，
        // 这里再补两个 no-cache 头 + 强制走网络，挡住忽略查询串、只按路径缓存的那种代理
        Request request = new Request.Builder().url(GhRoute.wrap(route, url))
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .get().build();
        try (Response res = GhRoute.probe(route, PROBE_TIMEOUT).newCall(request).execute()) {
            if (!res.isSuccessful() || res.body() == null) {
                // 留痕：私有仓库匿名取一律 404（有的先给 403），"代理全都通、就是拿不到版本"多半就是这个
                DebugLog.d("Update", host(route) + " HTTP " + res.code() + " 用时 " + (System.currentTimeMillis() - start) + "ms");
                return null;
            }
            String body = res.body().string();
            // 校验拿到的确实是版本文件，避免某些代理返回网页却给了 200
            int code = new JSONObject(body).optInt("code");
            if (code <= 0) return null;
            // 留痕：日后看点几十次才弹出这种事，一眼就能看出是哪条线路攥着旧缓存
            DebugLog.d("Update", host(route) + " 返回 code=" + code + " 用时 " + (System.currentTimeMillis() - start) + "ms");
            return new Probe(route, System.currentTimeMillis() - start, body, code);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 挑出真正下载用的线路：直连优先，别的线路明显更快才换过去
     */
    private Probe choose(List<Probe> probes, String apk) {
        Probe direct = null;
        List<Probe> others = new ArrayList<>();
        for (Probe item : probes) {
            // 自建源和 Gitee 是另一条路：能走到这说明挑中的不是它们，
            // 别拿它们去测速（量不出速度还白下一截）
            if (item == null || straight(item.route)) continue;
            if (GhRoute.isDirect(item.route)) direct = item;
            else others.add(item);
        }
        if (direct != null) measure(others, apk);
        direct = measure(direct == null ? null : direct, apk);
        Probe best = null;
        for (Probe item : others) {
            if (best == null || item.speed > best.speed) best = item;
        }
        if (direct == null) return keep(probes, best);
        if (best != null && best.speed > direct.speed * 2) return keep(probes, best);
        return keep(probes, direct);
    }

    private Probe keep(List<Probe> probes, Probe pick) {
        backup.clear();
        if (pick == null) return null;
        for (Probe item : probes) {
            if (item != pick) backup.add(item);
        }
        return pick;
    }

    /**
     * 并发测速：取整包前 384KB 的下载速度
     */
    private void measure(List<Probe> probes, String apk) {
        if (probes.isEmpty()) return;
        // 线路多了就只给探测最快的几条做测速，别让老盒子为十几条线路各下 384KB
        while (probes.size() > SPEED_LIMIT) probes.remove(probes.size() - 1);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(probes.size(), 6));
        List<Future<?>> futures = new ArrayList<>();
        for (Probe item : probes) futures.add(pool.submit(() -> item.speed = speed(item.route, apk)));
        for (Future<?> future : futures) {
            try {
                future.get(SPEED_TIMEOUT + 2000, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
    }

    private Probe measure(Probe probe, String apk) {
        if (probe != null) probe.speed = speed(probe.route, apk);
        return probe;
    }

    private long speed(String route, String url) {
        long start = System.currentTimeMillis();
        long total = 0;
        try (Response res = GhRoute.probe(route, SPEED_TIMEOUT).newCall(new Request.Builder().url(url(route, url)).header("Range", "bytes=0-" + SPEED_BYTES).get().build()).execute()) {
            if (!res.isSuccessful() || res.body() == null) return 0;
            try (InputStream is = res.body().byteStream()) {
                byte[] buffer = new byte[16384];
                while (total < SPEED_BYTES && System.currentTimeMillis() - start < SPEED_TIMEOUT) {
                    int len = is.read(buffer);
                    if (len <= 0) break;
                    total += len;
                }
            }
            long cost = Math.max(1, System.currentTimeMillis() - start);
            return total * 1000 / cost;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 安装包后台下完才调这里：把之前存下的更新说明弹出来。
     * 马先生 2026-12-15：**全屏播放状态下不弹更新提示** —— 正在看片时先按住，
     * 每 10 分钟的检测周期里等下一轮 showPending 再试，退出全屏自然就弹出来了。
     */
    private void showPending() {
        if (tag == null || tag.isEmpty() || tag.equals(shownTag)) return; // 这一版已弹过就不再叠
        String name = pendingName == null || pendingName.isEmpty() ? tag : pendingName;
        FragmentActivity activity = pendingActivity == null ? null : pendingActivity.get();
        if (activity == null || activity.isDestroyed() || activity.isFinishing()) {
            // 页面没了：改挂当前顶层页面，别把这一版的提示丢了
            android.app.Activity top = App.activity();
            if (top instanceof FragmentActivity) activity = (FragmentActivity) top;
        }
        if (inFullscreenPlayback()) return; // 全屏看片，按住不弹，下轮再试
        if (activity == null || activity.isDestroyed() || activity.isFinishing()) return;
        if (activity.getSupportFragmentManager().isStateSaved()) return; // 页面状态没稳，下轮再试
        shownTag = tag;
        show(activity, name, pendingDesc == null ? "" : pendingDesc);
    }

    /** 全屏播放判定沿用项目统一口径（ChatClient.inFullscreenPlayback 同款） */
    private static boolean inFullscreenPlayback() {
        android.app.Activity top = App.activity();
        return top instanceof com.fongmi.android.tv.ui.activity.PlaybackActivity
                && com.fongmi.android.tv.utils.Util.isFullscreen(top);
    }

    /**
     * 弹更新框。探测是异步的，回来时页面可能已经切走甚至正在重建，
     * 这时候 show 会崩，所以状态不对就缓一下再弹，实在不行这次就不弹。
     */
    private void show(FragmentActivity activity, String version, String desc) {
        dismiss();
        if (activity == null || activity.isDestroyed() || activity.isFinishing()) return;
        if (activity.getSupportFragmentManager().isStateSaved()) {
            if (!retried) {
                retried = true;
                App.post(() -> show(activity, version, desc), 1500);
            }
            return;
        }
        try {
            dialog = UpdateDialog.create().title(ResUtil.getString(R.string.update_version, version)).desc(desc).listener(this).show(activity);
        } catch (Exception ignored) {
            dialog = null;
        }
    }

    @Override
    public void onConfirm(View view) {
        view.setEnabled(false);
        waitReady(view, 0); // 走检查时挑好的那条线路下
    }

    /**
     * 重新安装（设置页那个按钮）：不管外面有没有新版本，都把**当前这个版本**重新下一次再装一遍。
     * 就这一件事 —— 不检测更新、不比较版本号、不弹更新框。
     * 下好了在**系统下载目录**留一份，再交给系统安装器。
     * 进度沿用更新那个框（按钮上显示百分比，取消按钮掐下载），不再让人黑箱干等。
     */
    public static void reinstall(FragmentActivity activity) {
        Notify.show(R.string.update_reinstall_fetch);
        Task.execute(() -> {
            String tag = currentTag();
            String url = probeApkUrl(Gitee.apk(tag));
            if (url.isEmpty()) { // 当前版本压根没发过（开发版之类），退到通道里最新版
                String latest = latestTag();
                if (!latest.isEmpty()) {
                    String alt = probeApkUrl(Gitee.apk(latest));
                    if (!alt.isEmpty()) {
                        url = alt;
                        tag = latest;
                    }
                }
            }
            final String target = url;
            final String name = "流光褶皱-" + tag + ".apk";
            if (target.isEmpty()) {
                App.post(() -> Notify.show(R.string.update_reinstall_fail));
                return;
            }
            App.post(() -> reinstallWithProgress(activity, target, name));
        });
    }

    /** 重装专用句柄：静态方法要用，拿住才能在进度回调里刷 UI、在取消时掐下载 */
    private static UpdateDialog reinstallDialog;
    private static Download reinstallDownload;

    /**
     * 重装包单独放一个文件，不跟更新的那份共用：
     * 共用的话，一次重装就会把更新下好的半成品/整包冲掉，之后点更新还得从头再来。
     */
    private static File reinstallFile() {
        return Path.cache("reinstall.apk");
    }

    /** 带进度地重下：复用 UpdateDialog（取消按钮掐下载），下完照旧存下载目录 + 调系统安装器 */
    private static void reinstallWithProgress(FragmentActivity activity, String url, String name) {
        if (activity == null) { // 拿不到页面（极端情况）：退回老路，无进度地静静下
            Task.execute(() -> finishReinstall(fetchReinstall(url), name, activity));
            return;
        }
        reinstallDialog = UpdateDialog.create()
                .title(ResUtil.getString(R.string.update_reinstall))
                .desc(ResUtil.getString(R.string.update_reinstall_desc))
                .listener(new UpdateListener() {
                    @Override
                    public void onCancel(View view) {
                        if (reinstallDownload != null) reinstallDownload.cancel();
                        dismissReinstall();
                    }

                    @Override
                    public void onConfirm(View view) { // 下载中按钮就是进度条，点了没动作
                    }
                })
                .show(activity);
        Path.clear(reinstallFile()); // 每次重装都从零下一次，别拿上回那份顶数
        reinstallDownload = Download.create(url, reinstallFile()).verify(20L * 1024 * 1024).client(OkHttp.client(TimeUnit.SECONDS.toMillis(60)));
        reinstallDownload.start(new Download.Callback() {
            @Override
            public void progress(int progress) {
                if (reinstallDialog != null) reinstallDialog.setProgress(progress);
            }

            @Override
            public void error(String msg) {
                dismissReinstall();
                Notify.show(R.string.update_reinstall_fail);
            }

            @Override
            public void success(File file) {
                dismissReinstall();
                finishReinstall(file, name, activity);
            }
        });
    }

    private static void dismissReinstall() {
        try {
            if (reinstallDialog != null) reinstallDialog.dismiss();
        } catch (Exception ignored) {
        }
        reinstallDialog = null;
        reinstallDownload = null;
    }

    /** 重装包落地：能用就在系统下载目录留一份，交给系统安装器；不能用就明说，不偷偷转去走更新 */
    private static void finishReinstall(File file, String name, FragmentActivity activity) {
        boolean usable = isInstallable(file);
        if (usable) FileUtil.saveToDownload(file, name);
        App.post(() -> {
            if (!usable) {
                Notify.show(R.string.update_reinstall_fail);
                return;
            }
            FileUtil.installApkAsync(file, name, result -> {
                if (result == null) return; // 系统弹了安装界面，没我们的事了
                if (FileUtil.installNotify(file, name)) return;
                DebugLog.d("Install", "重装包没能交给系统安装器：" + name);
            });
        });
    }

    /**
     * 探一下这个包地址能不能用：发 HEAD 只看响应头，不拖 body。
     * 之前用 GET，虽然不读 body 但服务端照样开始吐整包，白费几十 MB 流量和一轮往返。
     */
    private static String probeApkUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            Request request = new Request.Builder().url(url).head().build();
            try (Response res = OkHttp.client(PROBE_TIMEOUT).newCall(request).execute()) {
                if (res.isSuccessful()) return url;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 直接从 Gitee 一次性把包拉下来（它的 CDN 不认 Range，走不了断点续传）；每次都从零下，不留上回的 */
    private static File fetchReinstall(String url) {
        try {
            Path.clear(reinstallFile());
            return Download.create(url, reinstallFile()).verify(20L * 1024 * 1024).client(OkHttp.client(TimeUnit.SECONDS.toMillis(60))).get();
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 当前正在跑的这个版本在通道里的 tag，跟发版脚本打出去的 tag 必须一致：
     *   mobile → v{版本}-mobile    tv 主线 → v{版本}-liuguang    兼容版 → v{版本}-legacy
     * 兼容版的 VERSION_NAME 本身就带 -legacy，所以不用再补后缀。
     */
    private static String currentTag() {
        String name = BuildConfig.VERSION_NAME;
        if (BuildConfig.LEGACY) return "v" + name;
        if ("mobile".equals(BuildConfig.FLAVOR_mode)) return "v" + name + "-mobile";
        return "v" + name + "-liuguang";
    }

    /** 问 Gitee 要最新版本文件的 tag，用来拼安装包地址 */
    private static String latestTag() {
        Request request = new Request.Builder().url(Gitee.jsonUrl())
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .get().build();
        try (Response res = OkHttp.client(PROBE_TIMEOUT).newCall(request).execute()) {
            if (!res.isSuccessful() || res.body() == null) return "";
            return new JSONObject(res.body().string()).optString("tag");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 更新框弹得早，线路可能还没挑完。最多等十秒，期间每秒看一眼好没好；
     * 好了直接开下，实在没准备好就把按钮还给人家再点一次，总好过点了没反应。
     */
    private void waitReady(View view, int retry) {
        // 包已后台下完（下完才弹的框）：直接装，别再等 download 或重下一遍
        if (readyToInstall()) {
            install(getFile());
            dismiss();
            return;
        }
        if (download != null) {
            download.start(this);
            return;
        }
        if (retry >= PREPARE_RETRY) {
            view.setEnabled(true);
            Notify.show(R.string.update_prepare_fail);
            return;
        }
        App.post(() -> waitReady(view, retry + 1), 1000);
    }

    /**
     * 取消 = 这一版先不装。
     * 以前这里是「关掉自动检查更新」，一下就把以后所有版本的提醒都关了 ——
     * 表现就是「除非手动点版本号，否则 App 根本不检查更新」。现在只跳过这一版。
     */
    @Override
    public void onCancel(View view) {
        Setting.putUpdateSkip(tag);
        dismissProgress();
        Notify.show(R.string.update_skip);
        if (download != null) download.cancel();
        dismiss();
    }

    @Override
    public void error(String msg) {
        if (!next()) {
            // 手动那一轮的进度框到此收摊，换成明确的失败提示，别留个 0% 的框挂着
            if (forced) {
                App.post(this::dismissProgress);
                Notify.show(R.string.update_download_fail);
            } else {
                Notify.show(msg);
            }
            dismiss();
        }
    }

    /** 除了中意的那条，其余拿得到新版本的都排进备用名单，下载失败时挨个替上来 */
    private void backupProbes(List<Probe> probes, Probe pick) {
        backup.clear();
        if (probes == null || pick == null) return;
        for (Probe item : probes) {
            if (item == null || item == pick || item.code <= 0) continue;
            if (backup.contains(item)) continue;
            backup.add(item);
        }
    }

    /**
     * 下载失败自动换下一条线路重来。
     * 注意每条线路的包地址不一定相同（自建网盘给的是完整地址，Gitee / GitHub 要按 tag 拼），
     * 换的时候必须按新线路重新算，不然会拿着 A 的地址去走 B 的路，照样下不动。
     */
    private boolean next() {
        if (backup.isEmpty()) return false;
        Probe item = backup.remove(0);
        route = item;
        size = 0; // 换线路重新量一次大小：记住的那个可能是上一条线路瞎报的
        Prefers.put("update_size", 0L);
        if (item.apk != null && !item.apk.isEmpty()) apk = item.apk;
        else if (Gitee.is(item.route)) apk = Gitee.apk(tag);
        else apk = getApk(tag);
        if (apk == null || apk.isEmpty()) return next();
        download = createDownload(item.route);
        download.start(this);
        return true;
    }

    private void dismiss() {
        dismissProgress();
        try {
            if (dialog != null) dialog.dismiss();
        } catch (Exception ignored) {
        }
        // 走到这一步说明这一轮收摊了：不管下没下完、装没装成，仓库都得先转回私有
        if (Setting.isGithubPublic()) Task.execute(Github::restore);
    }

    @Override
    public void progress(int progress) {
        if (dialog != null) dialog.setProgress(progress);
        if (progressDialog != null) progressDialog.setProgress(progress);
    }

    @Override
    public void success(File file) {
        // 马先生 2026-12-15：检测到新版先**后台把包下完**，下完才弹更新提示。
        // 包已落地，用户点「确定」时 waitReady() 会命中 readyToInstall() 直接交给系统安装器，
        // 不用再等下载；取消则记下这一版跳过（onCancel 原有逻辑不变）。
        // probeSize 可能拿不到 Content-Length 而返回 0，这里按实际文件大小补写标记，
        // 否则 readyToInstall 的 size 兜底也取不到值，点确定会重下一遍。
        if (file != null && file.exists()) {
            Prefers.put("update_size", file.length());
            Prefers.put("update_tag", tag);
            Prefers.put("update_prefetched", true);
        }
        App.post(this::dismissProgress);
        App.post(() -> showPending());
    }

    /**
     * 更新包下好了就交给系统安装器，别的什么都不做 —— 下完 → 调系统安装程序 → 完事。
     *
     * 2026-10-22 按马先生的话彻底简化：不在装之前自己猜「有没有授权」「包能不能装」，
     * 那些判断只会把请求拦在自己手里（有的电视连设置页都没有，点完更新就真的一点反应都没有）。
     * 系统接了就弹安装界面（返回 null），我们撒手不管；系统没接（返回非 null）才补一句提示，
     * 顺手带人去开「允许安装未知应用」，这是兜底不是前置条件。
     */
    private void install(File file) {
        if (file == null || !file.exists() || file.length() <= 0) {
            Notify.show(R.string.update_bad_package);
            return;
        }
        FileUtil.installApkAsync(file, apkName(), result -> {
            if (result == null) return; // 安装界面已经弹出来了，后面没我们的事了
            // 系统没接：挂一条通知，用户点它就是「在文件管理器里点这个 APK」，装不装让系统自己定
            if (FileUtil.installNotify(file, apkName())) return;
            // 连通知都发不出去：只记一笔。能不能装、要不要授权，一律交给操作系统甄别，
            // 我们不去开「允许安装未知应用」的设置页 —— 有些电视压根没有那个设置页，
            // 跳过去就是「点完更新一点反应都没有」（2026-10-24 马先生：不要自己加戏）。
            DebugLog.d("Install", "更新包没能交给系统安装器：" + apkName());
        });
    }

    /** 这个包已经下完整了（上次多半是没授权没装成），再点一次更新就没必要重下一遍 */
    private boolean readyToInstall() {
        File file = getFile();
        // size 可能没随后台下载写进本实例（静默下载的回调在另一个 Updater 上），
        // 从落盘标记兜底取，保证「下完才弹」的框点确定能直接装
        long expect = size > 0 ? size : Prefers.getLong("update_size");
        return expect > 0 && file.exists() && file.length() >= expect && isInstallable(file);
    }

    /** 下载目录里那份的名字带上版本号，一眼能认出是哪一版 */
    private String apkName() {
        String version = tag == null || tag.isEmpty() ? BuildConfig.VERSION_NAME : tag;
        return "流光褶皱-" + version + ".apk";
    }

    /**
     * 交给安装器之前，先用系统把包解析一遍：下到一半的、被代理替换过的、压根不是 APK 的，
     * 这里就会返回 false。以前什么都不查直接开装，才会出现「安装包是空的」。
     */
    private static boolean isInstallable(File file) {
        if (file == null || !file.exists() || file.length() <= 0) return false;
        try {
            PackageInfo info = App.get().getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), 0);
            return info != null && info.packageName != null;
        } catch (Exception e) {
            return false;
        }
    }


    private static class Probe {

        final String route;
        final long cost;
        final String body;
        final int code; // 这条线路拿到的版本号
        final String apk; // 自建源给的安装包地址；GitHub 那份没有，为空
        long speed;

        Probe(String route, long cost, String body, int code) {
            this(route, cost, body, code, "");
        }

        Probe(String route, long cost, String body, int code, String apk) {
            this.route = route;
            this.cost = cost;
            this.body = body;
            this.code = code;
            this.apk = apk == null ? "" : apk;
        }
    }

    private static String host(String route) {
        try {
            return GhRoute.host(route).isEmpty() ? "直连" : GhRoute.host(route);
        } catch (Exception e) {
            return route == null ? "" : route;
        }
    }
}
