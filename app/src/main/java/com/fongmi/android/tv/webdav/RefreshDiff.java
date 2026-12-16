package com.fongmi.android.tv.webdav;

import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Star;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.utils.DebugLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 同步后的「动态刷新 / 差量刷新」（马先生 2026-12-16：刷新太生硬，做不到无感，
 * 变动的内容刷出来而不是整体页面刷新）。
 *
 * 项目本来就有差量基础设施：RecyclerView 侧 {@code BaseDiffAdapter}(AsyncListDiffer)、
 * Leanback 侧 {@code BaseDiffCallback}(DiffCallback)，**列表项本身已经是差量分发**。
 * 生硬感来自事件层：同步收尾无条件连发 history()/keep()/star()，哪怕一条没变，
 * 三个页面也各跑一遍重查 + 外层布局状态切换。
 *
 * 所以这里在**事件源头**做域级增量判定：对每个域用「条目身份 + 内容」算一份指纹，
 * 与上次发出的快照比，只有真变了的域才发对应 RefreshEvent。页面不再被无谓惊动，
 * 滚动位置 / 当前 tab / TV 焦点自然保留；变化的那几条由 AsyncListDiffer 自己淡入淡出。
 *
 * 只服务 WebDAV / 影视站同步（notifyDataChanged(false)）；局域网推送的
 * notifyDataChanged(true) 照旧完整刷新，不受本类影响。
 */
public final class RefreshDiff {

    private static final Object LOCK = new Object();
    /** 上次发给页面时各域的指纹；null 表示还没发过（首次一律全发） */
    private static String lastHistory;
    private static String lastKeep;
    private static String lastStar;

    private RefreshDiff() {
    }

    /** 同步收尾调用：只把真变了的域刷出去 */
    public static void notifyIfChanged() {
        String h = fingerprintHistory();
        String k = fingerprintKeep();
        String s = fingerprintStar();
        List<Runnable> events = new ArrayList<>();
        synchronized (LOCK) {
            if (lastHistory == null || !lastHistory.equals(h)) events.add(RefreshEvent::history);
            if (lastKeep == null || !lastKeep.equals(k)) events.add(RefreshEvent::keep);
            if (lastStar == null || !lastStar.equals(s)) events.add(RefreshEvent::star);
            lastHistory = h;
            lastKeep = k;
            lastStar = s;
        }
        if (events.isEmpty()) {
            DebugLog.d("Sync", "动态刷新：三域无变化，不发刷新事件");
            return;
        }
        // 与既有口径一致：刷新事件统一 post 到主线程
        com.fongmi.android.tv.App.post(() -> {
            for (Runnable r : events) r.run();
            DebugLog.d("Sync", "动态刷新：只发变化的 " + events.size() + " 个域");
        });
    }

    /**
     * 整批替换（云端覆盖本机 / 换同步标识）：三域一律全发，并让首页 getHistory(true)
     * 走整行重建，保住 2026-10-20「换同步标识后首页不刷新」的能力。
     * 与 notifyIfChanged 的区别：不比对快照，绕过差量判定。
     */
    public static void notifyBatchReplace() {
        // 把快照对齐到"当前已整批换好的库"，下一轮 notifyIfChanged 才有正确基准；
        // 不能用 reset()（置 null 会让下一轮又三域全发一次，多余刷新）
        syncSnapshot();
        com.fongmi.android.tv.App.post(() -> {
            RefreshEvent.historyRenew(); // leanback 首页整行重建，保住 10-20 换同步标识的能力
            RefreshEvent.history();      // 手机端历史页 / 其它订阅 HISTORY 的页面也要跟着刷
            RefreshEvent.keep();
            RefreshEvent.star();
            DebugLog.d("Sync", "动态刷新：整批替换，三域全发");
        });
    }

    /** 把快照同步成当前库的指纹（不 diff、不发事件） */
    private static void syncSnapshot() {
        String h = fingerprintHistory();
        String k = fingerprintKeep();
        String s = fingerprintStar();
        synchronized (LOCK) {
            lastHistory = h;
            lastKeep = k;
            lastStar = s;
        }
    }

    /**
     * 换同步标识 / 整批替换：数据可能整批不同，强制下一轮三域全发。
     */
    public static void reset() {
        synchronized (LOCK) {
            lastHistory = null;
            lastKeep = null;
            lastStar = null;
        }
    }

    /** 指纹 = 各条目「身份 + 内容」判据拼串；顺序按库返回顺序，顺序变了也算变化（列表本来有序） */
    private static String fingerprintHistory() {
        try {
            List<History> items = History.get();
            if (items == null) items = Collections.emptyList();
            StringBuilder sb = new StringBuilder();
            for (History it : items) sb.append(it.getKey()).append('|').append(it.getCid()).append('|')
                    .append(it.getVodName()).append('|').append(it.getVodPic()).append('|')
                    .append(it.getCreateTime()).append('|').append(it.getOpening()).append('|')
                    // 播放进度 / 集数 / 片尾这些同步确会写入（SyncManager.newerHistory 按 position 取胜），
                    // 漏了就会"同 key 仅进度变"却判无变化，页面不刷（审查 P1）
                    .append(it.getPosition()).append('|').append(it.getDuration()).append('|')
                    .append(it.getVodFlag()).append('|').append(it.getVodRemarks()).append('|')
                    .append(it.getEpisodeUrl()).append('|').append(it.getEnding()).append('\n');
            return sb.toString();
        } catch (Throwable ignored) {
            return "err";
        }
    }

    private static String fingerprintKeep() {
        try {
            List<Keep> items = Keep.getVod();
            if (items == null) items = Collections.emptyList();
            StringBuilder sb = new StringBuilder();
            for (Keep it : items) sb.append(it.getKey()).append('|').append(it.getCid()).append('|')
                    .append(it.getVodName()).append('|').append(it.getVodPic()).append('\n');
            return sb.toString();
        } catch (Throwable ignored) {
            return "err";
        }
    }

    private static String fingerprintStar() {
        try {
            List<Star> items = Star.getAll();
            if (items == null) items = Collections.emptyList();
            StringBuilder sb = new StringBuilder();
            for (Star it : items) sb.append(it.getName()).append('|').append(it.getDeleted()).append('|')
                    .append(it.getUpdateTime()).append('\n');
            return sb.toString();
        } catch (Throwable ignored) {
            return "err";
        }
    }
}
