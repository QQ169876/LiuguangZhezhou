package com.fongmi.android.tv.bean;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.utils.CookieStore;
import com.fongmi.android.tv.webdav.WebDavData;
import com.fongmi.android.tv.utils.SpiderVault;
import com.github.catvod.utils.Prefers;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Backup {

    @SerializedName("site")
    private List<Site> site;
    @SerializedName("live")
    private List<Live> live;
    @SerializedName("keep")
    private List<Keep> keep;
    @SerializedName("config")
    private List<Config> config;
    @SerializedName("history")
    private List<History> history;
    @SerializedName("star")
    private List<Star> star;
    @SerializedName("prefers")
    private Map<String, ?> prefers;
    @SerializedName("cookies")
    private Map<String, String> cookies;
    /** 点播源 jar 自己存的登录态（files/TV 下的 cookie 文件、spUtils、404 prefs 等），见 SpiderVault */
    @SerializedName("spider")
    private Map<String, String> spider;

    public static Backup create() {
        Backup backup = new Backup();
        backup.setPrefers(Prefers.getPrefers().getAll());
        backup.setCookies(CookieStore.all());
        backup.setSpider(SpiderVault.collect());
        backup.setSite(AppDatabase.get().getSiteDao().findAll());
        backup.setLive(AppDatabase.get().getLiveDao().findAll());
        backup.setKeep(AppDatabase.get().getKeepDao().findAll());
        backup.setConfig(Backup.withoutSources(AppDatabase.get().getConfigDao().findAll()));
        backup.setHistory(AppDatabase.get().getHistoryDao().findAll());
        backup.setStar(Star.getAllRaw());
        return backup;
    }

    public static Backup objectFrom(String json) {
        try {
            Gson gson = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LAZILY_PARSED_NUMBER).create();
            Backup backup = gson.fromJson(json, Backup.class);
            return backup == null ? new Backup() : backup;
        } catch (Exception e) {
            return new Backup();
        }
    }

    public void restore() {
        AppDatabase.get().clearAllTables();
        AppDatabase.get().getSiteDao().insertOrUpdate(getSite());
        AppDatabase.get().getLiveDao().insertOrUpdate(getLive());
        AppDatabase.get().getKeepDao().insertOrUpdate(getKeep());
        // 本地备份恢复是用户自己的操作：连源一起还原（源只是「不参与多机同步」，不是「不许备份」）
        AppDatabase.get().getConfigDao().insertOrUpdate(getConfig());
        AppDatabase.get().getHistoryDao().insertOrUpdate(getHistory());
        Star.merge(getStar());
        for (Map.Entry<String, ?> entry : getPrefers().entrySet()) {
            String k = entry.getKey();
            if (k == null) continue;
            if (WebDavData.localOnly(k)) continue; // 只有同步账号/代理这些本机独有的不套用别人的
            Prefers.put(k, entry.getValue());
        }
        CookieStore.apply(getCookies());
        SpiderVault.apply(getSpider());
        // 本地备份恢复也可能带回交流服务器/频道设置：让聊天连接对齐（幂等）
        com.fongmi.android.tv.chat.ChatClient.get().checkSettings();
    }

    public List<Site> getSite() {
        return site == null ? Collections.emptyList() : site;
    }

    public void setSite(List<Site> site) {
        this.site = site;
    }

    public List<Live> getLive() {
        return live == null ? Collections.emptyList() : live;
    }

    public void setLive(List<Live> live) {
        this.live = live;
    }

    public List<Keep> getKeep() {
        return keep == null ? Collections.emptyList() : keep;
    }

    public void setKeep(List<Keep> keep) {
        this.keep = keep;
    }

    public List<Star> getStar() {
        return star == null ? Collections.emptyList() : star;
    }

    public void setStar(List<Star> star) {
        this.star = star;
    }

    public List<Config> getConfig() {
        return config == null ? Collections.emptyList() : config;
    }

    /**
     * 滤掉源地址类配置（点播源 / 直播源 / 壁纸）：这类不参与多机同步，见 {@link Config#isSource()}。
     * 既不往上推，也不从云端拉回来覆盖本机 —— 每台设备配自己的源是本分。
     * 局域网推送是另一回事：那是对方特意勾选推过来的，点播/直播源照收，见 {@link #pushable(List)}。
     */
    public static List<Config> withoutSources(List<Config> items) {
        List<Config> result = new ArrayList<>();
        if (items == null) return result;
        for (Config item : items) if (item != null && !item.isSource()) result.add(item);
        return result;
    }

    /**
     * 局域网推送收包用：点播源(0) / 直播源(1) 是对方勾选了才推过来的，跟普通配置一起收下；
     * 壁纸(2) 不在推送可选项里，照旧不收。多机同步依旧走 {@link #withoutSources(List)}，源一律不参与。
     * （马先生 2026-11-09：「三项不参与同步」说的是同步，局域网推送不受这条限制。）
     */
    public static List<Config> pushable(List<Config> items) {
        List<Config> result = new ArrayList<>();
        if (items == null) return result;
        for (Config item : items) if (item != null && (item.getType() == 0 || item.getType() == 1 || !item.isSource())) result.add(item);
        return result;
    }

    public void setConfig(List<Config> config) {
        this.config = config;
    }

    public List<History> getHistory() {
        return history == null ? Collections.emptyList() : history;
    }

    public void setHistory(List<History> history) {
        this.history = history;
    }

    public Map<String, ?> getPrefers() {
        return prefers == null ? new HashMap<>() : prefers;
    }

    public void setPrefers(Map<String, ?> prefers) {
        this.prefers = prefers;
    }

    public Map<String, String> getCookies() {
        return cookies == null ? new HashMap<>() : cookies;
    }

    public void setCookies(Map<String, String> cookies) {
        this.cookies = cookies;
    }

    public Map<String, String> getSpider() {
        return spider == null ? new HashMap<>() : spider;
    }

    public void setSpider(Map<String, String> spider) {
        this.spider = spider;
    }

    @NonNull
    @Override
    public String toString() {
        return App.gson().toJson(this);
    }
}
