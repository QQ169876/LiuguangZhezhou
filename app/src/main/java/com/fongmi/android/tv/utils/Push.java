package com.fongmi.android.tv.utils;
import java.util.Arrays;
import java.util.Collections;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Backup;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Star;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.moontv.MoonSetting;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.webdav.WebDavSetting;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Prefers;

import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 局域网推送配置：把本机配置或文件直接 POST 给另一台设备内置的服务（端口 9978-9998）。
 * 支持按需勾选：点播 / 直播 / 系统设置 / 大模型 / WebDAV / 网盘登录态 / 影视站 / 历史 / 收藏 /
 * 演员关注 / 交流设置，也可以全选。交流设置单列一项、不含昵称（见 ChatConfig.syncPrefersJson）。
 */
public class Push {

    public static final String VOD = "vod";
    public static final String LIVE = "live";
    public static final String PREF = "pref";
    public static final String AI = "ai";
    public static final String WEBDAV = "webdav";
    public static final String COOKIE = "cookie";
    public static final String HISTORY = "history";
    public static final String KEEP = "keep";
    public static final String STAR = "star";
    public static final String MOON = "moon";
    public static final String CHAT = "chat";
    public static final String APK = "apk";
    public static final String FILE = "file";

    /** 走 Backup 合并包的项；CHAT 与 AI/WEBDAV/COOKIE/MOON 一样是独立 action，不进这里 */
    private static final List<String> DATA = new ArrayList<>(Arrays.asList(VOD, LIVE, PREF, HISTORY, KEEP, STAR));
    private static final long TIMEOUT = Constant.TIMEOUT_VOD;
    private static final long TIMEOUT_FILE = Constant.TIMEOUT_VOD * 20;
    private static final int MAX_SIZE = 2 * 1024 * 1024;
    private static final String HOST = "push_host";

    public static String getHost() {
        return Prefers.getString(HOST);
    }

    public static void putHost(String host) {
        Prefers.put(HOST, host == null ? "" : host.trim());
    }

    public static String fix(String host) {
        String text = host == null ? "" : host.trim();
        if (text.isEmpty()) return "";
        if (!text.startsWith("http")) text = "http://" + text;
        while (text.endsWith("/")) text = text.substring(0, text.length() - 1);
        int index = text.indexOf("?", 8);
        return index > 0 ? text.substring(0, index) : text;
    }

    /** 可勾选的推送项：只放配置数据，文件/安装包走单独的「文件推送」菜单 */
    public static List<String> keys(boolean tv) {
        List<String> items = new ArrayList<>();
        items.add(VOD);
        items.add(LIVE);
        items.add(PREF);
        items.add(AI);
        items.add(WEBDAV);
        items.add(COOKIE);
        items.add(HISTORY);
        items.add(KEEP);
        items.add(STAR);
        items.add(MOON);
        items.add(CHAT);
        return items;
    }

    public static int label(String key) {
        return switch (key) {
            case VOD -> R.string.push_item_vod;
            case LIVE -> R.string.push_item_live;
            case AI -> R.string.push_item_ai;
            case PREF -> R.string.push_item_setting;
            case WEBDAV -> R.string.push_item_webdav;
            case COOKIE -> R.string.push_item_cookie;
            case HISTORY -> R.string.push_item_history;
            case KEEP -> R.string.push_item_keep;
            case STAR -> R.string.push_item_star;
            case MOON -> R.string.push_item_moon;
            case CHAT -> R.string.push_item_chat;
            case APK -> R.string.push_item_apk;
            default -> R.string.push_item_file;
        };
    }

    /** 按勾选的内容逐项推送，某一项失败不影响其它项 */
    public static void run(String host, List<String> keys) throws Exception {
        if (!LowSpec.sync()) throw new Exception("Low-spec mode: sync disabled");
        List<String> data = new ArrayList<>();
        Throwable error = null;
        int count = 0;
        if (keys.contains(AI)) {
            try {
                if (ai(host)) count++;
            } catch (Throwable e) {
                error = e;
            }
        }
        if (keys.contains(WEBDAV)) {
            try {
                if (webdav(host)) count++;
            } catch (Throwable e) {
                error = e;
            }
        }
        if (keys.contains(COOKIE)) {
            try {
                if (cookie(host)) count++;
            } catch (Throwable e) {
                error = e;
            }
        }
        if (keys.contains(MOON)) {
            try {
                if (moontv(host)) count++;
            } catch (Throwable e) {
                error = e;
            }
        }
        if (keys.contains(CHAT)) {
            try {
                if (chat(host)) count++;
            } catch (Throwable e) {
                error = e;
            }
        }
        for (String key : keys) if (DATA.contains(key)) data.add(key);
        if (!data.isEmpty()) {
            try {
                data(host, data);
                count++;
            } catch (Throwable e) {
                error = e;
            }
        }
        if (count == 0) throw new Exception("empty");
        if (error != null) throw new Exception(error.getMessage());
    }

    public static boolean webdav(String host) throws Exception {
        if (TextUtils.isEmpty(WebDavSetting.getUrl())) return false;
        FormBody.Builder body = new FormBody.Builder();
        body.add("url", WebDavSetting.getUrl());
        body.add("user", WebDavSetting.getUser());
        body.add("pass", WebDavSetting.getPass());
        // 「同步标识」(folder) 不推：哪几台设备互相同步是每台设备自己的身份，
        // 推过去会让对面跟我们落到同一分组，两边的记录、收藏混在一起（马先生 2026-12-02）。
        // 接收端也不再接受这个字段，网页辅助录入页本机自己填的才生效。
        // 登录方式也得一起推：对面是老包会忽略这个参数；是新包就能原样还原
        // 「密钥 / 用户名密码 / 无需登录」，否则推过去还按密钥登录处理。
        body.add("authMode", String.valueOf(WebDavSetting.getAuthMode()));
        post(host, "webdav", body.build());
        return true;
    }

    /**
     * 网盘 / 影视站 / B 站的扫码登录状态一并推过去，对面就不用再扫一次。
     * 两条都推：cookie 是系统 WebView 里那套（老路），spider 是点播源 jar 自己存的
     * 那套（files/TV、spUtils、404 prefs，见 SpiderVault）——现在大多数源的登录态
     * 都在后者，只推前者对面收到的就是空。
     */
    public static boolean cookie(String host) throws Exception {
        boolean sent = false;
        Map<String, String> cookies = CookieStore.snapshot();
        if (!cookies.isEmpty()) {
            post(host, "cookie", new FormBody.Builder().add("data", App.gson().toJson(cookies)).build());
            sent = true;
        }
        Map<String, String> spider = SpiderVault.collect();
        if (!spider.isEmpty()) {
            post(host, "spider", new FormBody.Builder().add("data", App.gson().toJson(spider)).build());
            sent = true;
        }
        return sent;
    }

    public static boolean moontv(String host) throws Exception {
        if (TextUtils.isEmpty(MoonSetting.getUrl())) return false;
        FormBody.Builder body = new FormBody.Builder();
        // 影视站只推网址：账号决定「谁的数据」，推过去两台设备会顶同一个账号、数据混在一起。
        // 接收端保留本机已填的账号，确认后再手动启用同步。
        body.add("url", MoonSetting.getUrl());
        post(host, "moontv", body.build());
        return true;
    }

    /**
     * 大模型配置（马先生 2026-11-09）：自建模型列表（含删除墓碑）+ 总开关推过去。
     * 接收端按条合并：增、改、删都带 utime，谁改得晚听谁的，不会整块覆盖。
     * 内部标记（快捷码自己人）不推：内置通道只认本机自己的标记，推给谁也不能把内置白送出去。
     */
    public static boolean ai(String host) throws Exception {
        org.json.JSONObject object = new org.json.JSONObject();
        object.put(AiSetting.KEY_MODELS, Prefers.getString(AiSetting.KEY_MODELS, ""));
        object.put("ai_judge", AiSetting.isEnabled());
        post(host, "aimodels", new FormBody.Builder().add("data", object.toString()).build());
        return true;
    }

    /**
     * 交流设置专项推送（马先生 2026-12-02）：在局域网同步清单里单列一个「交流设置」勾选项，
     * 内容是服务器地址 + 各功能开关，含默认值；**不带当前频道与频道列表**
     * （马先生 2026-12-15：只推地址，频道推送另外做，别让对方拿到我所有频道）。
     * 昵称、设备 ID、未读计数一律不带。对话记录与附件不在 Prefers 里，天然不带。
     * 接收端 onChat 逐键落地并让聊天连接对齐新设置。
     */
    public static boolean chat(String host) throws Exception {
        post(host, "chat", new FormBody.Builder().add("data", com.fongmi.android.tv.chat.ChatConfig.syncPrefersJson()).build());
        return true;
    }

    /** 配置 / 历史 / 收藏 / 系统设置打包成一个 Backup 一次性推送 */
    public static void data(String host, List<String> keys) throws Exception {
        Backup backup = new Backup();
        if (keys.contains(VOD) || keys.contains(LIVE)) {
            List<Config> configs = new ArrayList<>();
            if (keys.contains(VOD)) configs.addAll(Config.getAll(0));
            if (keys.contains(LIVE)) configs.addAll(Config.getAll(1));
            backup.setConfig(configs);
        }
        if (keys.contains(HISTORY)) backup.setHistory(AppDatabase.get().getHistoryDao().findAll());
        if (keys.contains(KEEP)) backup.setKeep(AppDatabase.get().getKeepDao().findAll());
        if (keys.contains(STAR)) backup.setStar(Star.getAllRaw()); // 含墓碑，取消关注也能推过去
        if (keys.contains(PREF)) backup.setPrefers(prefers());
        String json = App.gson().toJson(backup);
        if (json.length() > MAX_SIZE) {
            for (Config item : backup.getConfig()) item.setJson("");
            json = App.gson().toJson(backup);
        }
        post(host, "merge", new FormBody.Builder().add("data", json).build());
    }

    private static Map<String, Object> prefers() {
        Map<String, Object> result = new HashMap<>();
        for (Map.Entry<String, ?> entry : Prefers.getPrefers().getAll().entrySet()) {
            String key = entry.getKey();
            // ai_ 系列只走上面的「大模型」专项推送（按条合并）：塞在系统设置里会整块覆盖对面的增删改
            if (key == null || key.startsWith("webdav_") || key.startsWith("moontv_") || key.startsWith("ai_")) continue;
            if (key.startsWith("low_spec")) continue; // 低配置主开关与分项都是本机性能设置，不推给别人
            if (key.equals("incognito")) continue; // 无痕模式是本机隐私开关，推过去会让对面也悄悄不记播放记录
            if (key.startsWith("hwdec_")) continue; // 本机最后一次软 / 硬解（及硬解自保标记）：各设备解码能力不同，不推给别人
            if (key.equals(HOST)) continue;
            // 交流设置（chat_*）已拆成独立的「交流设置」勾选项，走 chat(host) 专项 action，
            // 不再夹带在「系统设置」里 —— 否则勾系统设置就会把昵称一起推过去，且两边重复推。
            // 对话记录在独立库、附件是本地文件，从不进这里，不参与同步。
            if (key.startsWith("chat_")) continue;
            result.put(key, entry.getValue());
        }
        return result;
    }

    /**
     * 推文件：把文件名挂在网址后面，对面收到请求就能直接显示「正在接收 xxx」，
     * 不用等到请求体解析完才知道是谁。
     */
    public static void file(String host, File file) throws Exception {
        MultipartBody.Builder builder = new MultipartBody.Builder().setType(MultipartBody.FORM);
        builder.addFormDataPart("path", "");
        builder.addFormDataPart("push", file.getName(), RequestBody.create(file, MediaType.parse("application/octet-stream")));
        execute(fix(host).concat("/upload?name=").concat(URLEncoder.encode(file.getName(), "UTF-8")), builder.build(), TIMEOUT_FILE);
    }

    private static void post(String host, String action, RequestBody body) throws Exception {
        execute(fix(host).concat("/action?do=").concat(action), body, TIMEOUT);
    }

    private static void execute(String url, RequestBody body, long timeout) throws Exception {
        try (Response response = OkHttp.newCall(OkHttp.client(timeout), url, body).execute()) {
            if (!response.isSuccessful()) throw new Exception("HTTP " + response.code());
        }
    }
}
