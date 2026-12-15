package com.fongmi.android.tv.server.process;

import android.content.Intent;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.AiModel;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Backup;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.event.CastEvent;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.event.ServerEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.moontv.MoonApi;
import com.fongmi.android.tv.moontv.MoonSetting;
import com.fongmi.android.tv.music.LxSync;
import com.fongmi.android.tv.music.MusicSetting;
import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.ui.activity.MusicActivity;
import com.fongmi.android.tv.server.impl.Process;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.CookieStore;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.GhRoute;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.SpiderVault;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.webdav.SyncManager;
import com.fongmi.android.tv.webdav.WebDavSetting;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.gson.reflect.TypeToken;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import okhttp3.FormBody;

public class Action implements Process {

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return url.startsWith("/action");
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        Map<String, String> params = session.getParms();
        String param = params.get("do");
        if (!TextUtils.isEmpty(param)) doJob(param, params);
        return Nano.ok();
    }

    private void doJob(String param, Map<String, String> params) {
        if (blocked(param)) return; // 低配置：按「同步 / 交流 / 大模型」分项拒收推送
        switch (param) {
            case "file" -> onFile(params);
            case "push" -> onPush(params);
            case "cast" -> onCast(params);
            case "sync" -> onSync(params);
            case "webdav" -> onWebDav(params);
            case "cookie" -> onCookie(params);
            case "spider" -> onSpider(params);
            case "moontv" -> onMoonTV(params);
            case "music" -> onMusic(params);
            case "ai" -> onAi(params);
            case "aimodels" -> onAiModels(params);
            case "random" -> onRandom();
            case "socks" -> onSocks(params);
            case "merge" -> onMerge(params);
            case "chat" -> onChat(params);
            case "sharecode" -> onShareCode(params);
            case "search" -> onSearch(params);
            case "setting" -> onSetting(params);
            case "refresh" -> onRefresh(params);
            case "control" -> onControl(params);
            case "danmaku" -> onDanmaku(params);
        }
    }

    /** 低配置模式下按分项拒收：同步类归数据同步、chat 归交流、ai 归大模型；投屏 / 播放控制不受影响 */
    private static boolean blocked(String param) {
        if (!LowSpec.isOn()) return false;
        return switch (param) {
            case "sync", "webdav", "cookie", "spider", "moontv", "merge", "sharecode" -> !LowSpec.sync();
            case "chat" -> !LowSpec.chat();
            case "ai", "aimodels" -> !LowSpec.sync() || !LowSpec.ai();
            default -> false;
        };
    }

    private void onFile(Map<String, String> params) {
        String path = params.get("path");
        if (TextUtils.isEmpty(path)) return;
        if (path.endsWith(".apk")) FileUtil.openFile(Path.local(path));
        else if (path.endsWith(".srt") || path.endsWith(".ssa") || path.endsWith(".ass")) RefreshEvent.subtitle(path);
        else ServerEvent.setting(path);
    }

    private void onPush(Map<String, String> params) {
        String url = params.get("url");
        if (TextUtils.isEmpty(url)) return;
        ServerEvent.push(url);
    }

    private void onSearch(Map<String, String> params) {
        String word = params.get("word");
        if (TextUtils.isEmpty(word)) return;
        ServerEvent.search(word);
    }

    /**
     * 局域网 / 网页提交的 WebDAV 参数只落盘，不启用也不自动同步，
     * 确认地址、目录、账号无误后由本机「启用同步」开关手动开跑，避免一提交就把两边数据合并污染。
     * 「同步标识」是本机分组身份：局域网推送不带它，只有网页辅助录入本机自己填的才落地；
     * 字段缺失时绝不能 putFolder(null)，否则会把本机标识清空、同步变成不设防。
     */
    private void onWebDav(Map<String, String> params) {
        String url = params.get("url");
        if (TextUtils.isEmpty(url)) return;
        WebDavSetting.putUrl(url);
        if (params.containsKey("user")) WebDavSetting.putUser(params.get("user"));
        if (params.containsKey("pass")) WebDavSetting.putPass(params.get("pass"));
        if (params.containsKey("folder")) WebDavSetting.putFolder(params.get("folder"));
        // 网页传了登录方式才改；老页面没这个字段时保留本机原来的设置
        String authMode = params.get("authMode");
        if (authMode != null && !authMode.trim().isEmpty()) {
            try {
                WebDavSetting.putAuthMode(Integer.parseInt(authMode.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        WebDavSetting.putEnabled(false);
        SyncManager.resetBase();
        App.post(() -> Notify.show(R.string.webdav_lan_saved));
    }

    /**
     * 局域网 / 网页提交过来的影视站配置只落盘，不启用也不同步。
     * 账号密码不外带：局域网推送只给站点网址，本机账号原样保留（字段存在才落地，网页自己填的仍然能改）；
     * 确认无误后再由「启用同步」开关手动开跑。
     */
    private void onMoonTV(Map<String, String> params) {
        String url = params.get("url");
        if (TextUtils.isEmpty(url)) return;
        MoonSetting.putUrl(url);
        if (params.containsKey("user")) MoonSetting.putUser(params.get("user"));
        if (params.containsKey("pass")) MoonSetting.putPass(params.get("pass"));
        MoonSetting.putEnabled(false);
        MoonApi.reset();
        App.post(() -> Notify.show(R.string.moontv_lan_saved));
    }

    /**
     * 网页 / 局域网提交的音乐同步设置：地址、密码、音质、解析服务、音源脚本
     */
    private void onMusic(Map<String, String> params) {
        MusicSetting.putUrl(params.get("url"));
        MusicSetting.putPass(params.get("pass"));
        MusicSetting.putJx(params.get("jx"));
        MusicSetting.putScript(params.get("script"));
        String quality = params.get("quality");
        if (!TextUtils.isEmpty(quality)) MusicSetting.putQuality(quality);
        String lyric = params.get("lyric");
        if (!TextUtils.isEmpty(lyric)) MusicSetting.putLyric("1".equals(lyric));
        App.post(() -> Notify.show(R.string.music_sync_ok));
        // 网页/推送改完地址密码，顺手把歌单拉下来
        if (MusicSetting.isValid()) LxSync.sync((ok, message) -> App.post(() -> Notify.show(ok ? message : App.get().getString(R.string.music_sync_fail) + "：" + message)));
    }

    /**
     * 网页点「随便听听」：不用登录、不用填服务器，直接让设备随机播内置列表
     */
    private void onRandom() {
        App.post(() -> MusicActivity.startRandom(App.get()));
    }

    /**
     * 对面推过来的网盘 / 影视站扫码登录状态：直接灌进本机 WebView，之后不用再扫一次码
     */
    private void onCookie(Map<String, String> params) {
        String json = params.get("data");
        if (TextUtils.isEmpty(json)) return;
        Task.execute(() -> {
            CookieStore.merge(App.gson().fromJson(json, new TypeToken<LinkedHashMap<String, String>>() {
            }.getType()));
            App.post(() -> Notify.show(R.string.push_cookie_done));
        });
    }

    /**
     * 对面推过来的点播源 jar 登录态（files/TV 的 cookie 文件、spUtils、404 prefs 等），
     * 按 key 前缀写回原位。现在大多数源的登录态都在这套里。
     */
    private void onSpider(Map<String, String> params) {
        String json = params.get("data");
        if (TextUtils.isEmpty(json)) return;
        Task.execute(() -> {
            Map<String, String> data = App.gson().fromJson(json, new TypeToken<LinkedHashMap<String, String>>() {
            }.getType());
            SpiderVault.apply(data);
            SyncManager.reloadInPlace(); // 马先生 2026-11-09：写进来就原地重载，不再提示「重启 App 后生效」
            App.post(() -> Notify.show(data == null || data.isEmpty() ? R.string.push_cookie_done : R.string.push_cookie_restart));
        });
    }

    /**
     * 网页 / 局域网提交的 SOCKS5：地址、端口、账号分开传，账号可空
     */
    private void onSocks(Map<String, String> params) {
        String host = params.get("host");
        String port = params.get("port");
        if (TextUtils.isEmpty(host) || TextUtils.isEmpty(port)) return;
        String socks = GhRoute.socks(host, port, params.get("user"), params.get("pass"));
        if (!GhRoute.validSocks(socks)) return;
        Setting.putSocks(socks);
        Setting.putRoute("");
        Setting.putRouteAuto(false);
        App.post(() -> Notify.show(R.string.route_saved));
    }

    private void onMerge(Map<String, String> params) {
        String json = params.get("data");
        if (TextUtils.isEmpty(json)) return;
        Task.execute(() -> {
            SyncManager.applyPush(Backup.objectFrom(json));
            App.post(() -> Notify.show(R.string.push_merged));
        });
    }

    private void onSetting(Map<String, String> params) {
        String text = params.get("text");
        String name = params.get("name");
        if (TextUtils.isEmpty(text)) return;
        ServerEvent.setting(text, name);
    }

    private void onRefresh(Map<String, String> params) {
        String type = params.get("type");
        String path = params.get("path");
        String json = params.get("json");
        if (TextUtils.isEmpty(type)) return;
        switch (type) {
            case "live" -> RefreshEvent.live();
            case "detail" -> RefreshEvent.detail();
            case "player" -> RefreshEvent.player();
            case "category" -> RefreshEvent.category();
            case "danmaku" -> RefreshEvent.danmaku(path);
            case "subtitle" -> RefreshEvent.subtitle(path);
            case "vod" -> RefreshEvent.vod(Vod.objectFrom(json));
        }
    }

    private void onControl(Map<String, String> params) {
        String type = params.get("type");
        PlaybackService service = Server.get().getService();
        if (service == null || TextUtils.isEmpty(type)) return;
        switch (type) {
            case "play" -> App.post(() -> service.player().play());
            case "pause" -> App.post(() -> service.player().pause());
            case "stop" -> App.post(service::dispatchStop);
            case "prev" -> App.post(service::dispatchPrev);
            case "next" -> App.post(service::dispatchNext);
            case "repeat" -> App.post(service::dispatchRepeat);
            case "replay" -> App.post(service::dispatchReplay);
        }
    }

    private void onDanmaku(Map<String, String> params) {
        String text = params.get("text");
        PlaybackService service = Server.get().getService();
        if (service == null || TextUtils.isEmpty(text)) return;
        App.post(() -> service.player().sendDanmaku(text));
    }

    private void onCast(Map<String, String> params) {
        Config config = Config.objectFrom(params.get("config"));
        Device device = Device.objectFrom(params.get("device"));
        History history = History.objectFrom(params.get("history"));
        CastEvent.post(Config.find(config), device, history);
    }

    private void onSync(Map<String, String> params) {
        String type = params.get("type");
        boolean force = Objects.equals(params.get("force"), "true");
        String mode = Objects.requireNonNullElse(params.get("mode"), "0");
        if (params.get("device") != null && (mode.equals("0") || mode.equals("2"))) {
            Device device = Device.objectFrom(params.get("device"));
            if ("history".equals(type)) sendHistory(device, params);
            else if ("keep".equals(type)) sendKeep(device);
        }
        if (mode.equals("0") || mode.equals("1")) {
            if ("history".equals(type)) syncHistory(params, force);
            else if ("keep".equals(type)) syncKeep(params, force);
        }
    }

    private void post(Device device, String type, FormBody.Builder body) {
        try {
            OkHttp.newCall(OkHttp.client(Constant.TIMEOUT_SYNC), device.getIp().concat("/action?do=sync&mode=0&type=" + type), body.build()).execute();
        } catch (Exception e) {
            App.post(() -> Notify.show(e.getMessage()));
        }
    }

    private void sendHistory(Device device, Map<String, String> params) {
        try {
            Config config = Config.find(Config.objectFrom(params.get("config")));
            if (config.getUrl() == null) config = Config.vod();
            FormBody.Builder body = new FormBody.Builder();
            body.add("config", config.toString());
            body.add("targets", App.gson().toJson(History.get(config.getId())));
            post(device, "history", body);
        } catch (Exception e) {
            App.post(() -> Notify.show(e.getMessage()));
        }
    }

    private void sendKeep(Device device) {
        try {
            FormBody.Builder body = new FormBody.Builder();
            body.add("targets", App.gson().toJson(Keep.getVod()));
            body.add("configs", App.gson().toJson(Config.findUrls()));
            post(device, "keep", body);
        } catch (Exception e) {
            App.post(() -> Notify.show(e.getMessage()));
        }
    }

    public void syncHistory(Map<String, String> params, boolean force) {
        Config config = Config.find(Config.objectFrom(params.get("config")));
        List<History> targets = History.arrayFrom(params.get("targets"));
        if (config.getUrl() == null) return;
        if (config.getUrl().equals(VodConfig.getUrl())) {
            if (force) History.delete(config.getId());
            History.sync(targets);
            RefreshEvent.history();
        } else {
            VodConfig.load(config, getCallback(targets, force, config.getId()));
        }
    }

    private Callback getCallback(List<History> targets, boolean force, int cid) {
        return new Callback() {
            @Override
            public void success() {
                if (force) History.delete(cid);
                History.sync(targets);
                RefreshEvent.history();
            }

            @Override
            public void error(String msg) {
                Notify.show(msg);
            }
        };
    }

    private void syncKeep(Map<String, String> params, boolean force) {
        List<Keep> targets = Keep.arrayFrom(params.get("targets"));
        List<Config> configs = Config.arrayFrom(params.get("configs"));
        if (TextUtils.isEmpty(VodConfig.getUrl()) && !configs.isEmpty()) {
            VodConfig.load(Config.find(configs.get(0)), getCallback(configs, targets, force));
        } else {
            if (force) Keep.deleteAll();
            Keep.sync(configs, targets);
            RefreshEvent.keep();
        }
    }

    private Callback getCallback(List<Config> configs, List<Keep> targets, boolean force) {
        return new Callback() {
            @Override
            public void success() {
                if (force) Keep.deleteAll();
                Keep.sync(configs, targets);
                RefreshEvent.keep();
            }

            @Override
            public void error(String msg) {
                Notify.show(msg);
            }
        };
    }

    /**
     * 网页 / 局域网提交的大模型参数：直接进本机模型列表（马先生 2026-11-03：扫码录入就是干这个的）。
     * 地址/Key/模型名缺一样就不写，免得存一条用不了的进去。
     */
    private void onAi(Map<String, String> params) {
        String endpoint = params.get("endpoint");
        String key = params.get("key");
        String model = params.get("model");
        if (TextUtils.isEmpty(endpoint) || TextUtils.isEmpty(key) || TextUtils.isEmpty(model)) return;
        AiModel item = AiModel.create();
        item.setName(params.get("name") == null ? "" : params.get("name"));
        item.setEndpoint(endpoint.trim());
        item.setKey(key.trim());
        item.setModel(model.trim());
        AiSetting.save(item);
        App.post(() -> Notify.show(R.string.ai_model_saved));
    }

    /**
     * 局域网推送的大模型配置（马先生 2026-11-09）：自建模型列表按条合进本机——
     * 增、改、删都带 utime，谁改得晚听谁的，删除靠墓碑标记传过去；总开关一并同步。
     * 内部标记（快捷码自己人）不走推送：内置通道只认本机自己录出来的那份，
     * 推给谁的设备也不能把内置豆包/千问白送出去。
     */
    private void onAiModels(Map<String, String> params) {
        String data = params.get("data");
        if (TextUtils.isEmpty(data)) return;
        Task.execute(() -> {
            SyncManager.applyAiPush(data);
            App.post(() -> Notify.show(R.string.push_merged));
        });
    }

    /**
     * 局域网推送过来的「交流设置」（马先生 2026-12-15 定）：只落地服务器地址 + 各功能开关，
     * 含默认值完整对齐；**当前频道与频道列表一律不收**（频道推送另外做，别让对方拿到整份频道）。
     * 昵称、设备 ID、未读计数也不收（ChatConfig.applySyncPrefers 已挡），对面每台设备保留自己的名字。
     * 落地后让聊天连接按新服务器对齐（幂等，没变不重连）。
     */
    private void onChat(Map<String, String> params) {
        String data = params.get("data");
        if (TextUtils.isEmpty(data)) return;
        Task.execute(() -> {
            com.fongmi.android.tv.chat.ChatConfig.applySyncPrefers(data);
            App.post(() -> {
                com.fongmi.android.tv.chat.ChatClient.get().checkSettings();
                Notify.show(R.string.push_merged);
            });
        });
    }

    /**
     * 浏览器辅助录入页提交的设置分享码（马先生 2026-12-02）：
     * 这里只负责把码交给导入端，解密校验、风险确认、合并/覆盖选择全在本机 APP 页面上做，
     * 网页拿不到也改不了任何设置。
     */
    private void onShareCode(Map<String, String> params) {
        String code = params.get("code");
        if (TextUtils.isEmpty(code)) return;
        final String value = code.trim();
        // 先存一份待导入码：网页提交时 APP 多半在后台，后台启动 Activity 可能被系统拦，
        // 有了这份兜底，用户回到「设置 → 设置分享码」页面也能继续确认导入。
        Prefers.put("share_pending_code", value);
        App.post(() -> {
            try {
                Intent intent = new Intent(App.get(), com.fongmi.android.tv.share.ShareActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("share_code", value);
                App.get().startActivity(intent);
            } catch (Throwable ignored) {
                Notify.show("已收到分享码，请回到 APP「设置 → 设置分享码」完成导入");
            }
        });
    }
}
