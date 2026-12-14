package com.fongmi.android.tv.webdav;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Backup;
import com.fongmi.android.tv.utils.ConfigCache;
import com.fongmi.android.tv.utils.DebugLog;
import com.github.catvod.utils.Prefers;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import com.google.gson.annotations.SerializedName;

import java.util.HashMap;
import java.util.Map;

public class WebDavData {

    @SerializedName("version")
    private int version;
    @SerializedName("time")
    private long time;
    @SerializedName("device")
    private String device;
    @SerializedName("data")
    private Backup data;
    @SerializedName("cache")
    private Map<String, String> cache;

    /** 这份是 salvage 从半截文件里抢救出来的（丢了尾部），不参与 toJson、只作为「读到的远端」用 */
    private transient boolean salvaged;

    public static WebDavData create() {
        WebDavData item = new WebDavData();
        item.version = 1;
        item.time = System.currentTimeMillis();
        item.device = WebDavSetting.getDevice();
        item.data = Backup.create();
        // ConfigCache 不上传：源缓存跟本机当前源绑定，别台的缓存对本机无用
        item.setPrefers(Prefers.getPrefers().getAll());
        return item;
    }

    public static WebDavData empty() {
        WebDavData item = new WebDavData();
        item.version = 1;
        item.time = 0;
        item.device = "";
        item.data = new Backup();
        return item;
    }

    /**
     * 解析云端同步文件。
     *
     * 服务器覆盖写不截断时，文件会变成「一份合法 JSON + 上一版的尾巴」，
     * Gson 整串解会抛异常返回 null，上层就把它当成「文件不存在」，
     * 于是「云端覆盖本机」整库清空、或普通同步悄悄回退成空数据（2026-11-11 TV 丢记录那次）。
     * 这里做兜底：整串解不了就截到第一个完整 JSON 对象再解，只采信主内容，
     * 尾部那截是旧版本，不参与合并；同时留一行日志方便核对。
     */
    public static WebDavData from(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        if (json.startsWith("\uFEFF")) json = json.substring(1); // 服务器加了 BOM 也照解
        WebDavData item = parse(json);
        if (item != null) return item;
        String head = firstObject(json);
        // 用 json.length() 比，别用 trim()：文件前有空白/BOM 时 head 也含前缀，
        // 拿 trim 后的长度比会误判成「没有尾巴」，兜底就不生效了。
        if (head != null && head.length() < json.length()) {
            item = parse(head);
            if (item != null) {
                DebugLog.d("Sync", "云端同步文件带旧尾巴，截断 " + (json.length() - head.length()) + " 字符后解析成功");
                return item;
            }
        }
        // 整串解不了、也截不出第一个完整对象：多半是 PUT 写到一半断了，文件末尾卡在
        // 一个没闭合的字符串里（2026-12-13 云端那份 32 万字符的 sync.json 就是这个形态）。
        // 直接报「损坏」会让同步一直冷却重试，本机有数据也用不上；这里退到最后一个完整的
        // 字段边界、补齐括号再解，救回截断前的绝大部分数据，尾部那截不要了。
        WebDavData salvaged = salvage(json);
        if (salvaged != null) return salvaged;
        // 解析不出来时留一行「形态」线索，方便从网盘日志判断是服务器回了 HTML/登录页、
        // JSON 缺 data 字段、还是带尾巴但截断仍失败。同步文件里有观看记录和收藏，
        // 这里绝不写入任何内容片段、也不写首字符原文，只记长度与类别。
        String t = json.trim();
        String shape = t.startsWith("<") ? "HTML/XML" : t.startsWith("{") ? "JSON对象" : t.startsWith("[") ? "JSON数组" : "其它";
        DebugLog.d("Sync", "云端同步文件解析失败：长度=" + json.length() + " 形态=" + shape
                + " BOM=" + json.startsWith("\uFEFF") + " 可截出首个对象=" + (head != null)
                + " 截断后长度=" + (head == null ? 0 : head.length()));
        return null;
    }

    /**
     * 读回来的东西是不是「网页」而不是同步文件：地址填错、登录态失效、反代拦截页时，
     * WebDAV 常常回 HTTP 200 + 一段 HTML，旧逻辑一律当成「云端文件损坏，已中止保护本机数据」，
     * 既吓人又让用户无从下手。这里只判形态，绝不记录内容（里面有账号相关的页面文本）。
     */
    public static boolean looksLikeWebPage(String json) {
        if (json == null) return false;
        String t = json.trim();
        if (t.startsWith("\uFEFF")) t = t.substring(1).trim();
        if (t.isEmpty()) return false;
        String low = t.substring(0, Math.min(t.length(), 256)).toLowerCase(java.util.Locale.US);
        return low.startsWith("<!doctype") || low.startsWith("<html") || low.startsWith("<?xml")
                || (low.startsWith("<") && (low.contains("<html") || low.contains("<head") || low.contains("<body")));
    }

    private static WebDavData parse(String json) {
        try {
            GsonBuilder builder = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LAZILY_PARSED_NUMBER);
            WebDavData item = builder.create().fromJson(json, WebDavData.class);
            return item == null || item.getData() == null ? null : item;
        } catch (Exception e) {
            return null;
        }
    }

    /** 第一个完整 JSON 对象/数组的结束位置：跳过字符串里的括号和转义符 */
    private static String firstObject(String json) {
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escape) escape = false;
                else if (c == '\\') escape = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') {
                if (--depth == 0) return json.substring(0, i + 1);
            }
        }
        return null;
    }

    /**
     * 半截 JSON 抢救：从末尾往前退到最后一个完整的字段边界，补齐未闭合的括号再解一次。
     * 只用于「整串解析失败 + firstObject 也截不出对象」这一种形态——服务器 PUT 写到一半断了，
     * 文件末尾停在一个没闭合的字符串里，前面绝大部分数据其实是完好的。
     * 截断一般就在尾部，所以只往前找 4096 字符、最多试 24 个边界，别为一份坏文件拖住同步线程。
     */
    private static WebDavData salvage(String json) {
        int floor = Math.max(0, json.length() - 4096);
        int tries = 0;
        for (int i = json.length() - 1; i > floor && tries < 24; i--) {
            if (json.charAt(i) != ',') continue;
            tries++;
            String head = json.substring(0, i);
            String tail = closing(head);
            if (tail == null || tail.isEmpty()) continue;
            WebDavData item = parse(head.concat(tail));
            if (item == null) continue;
            DebugLog.d("Sync", "云端同步文件被截断，抢救 " + head.length() + " 字符，丢弃尾部 "
                    + (json.length() - head.length()) + " 字符后解析成功");
            item.salvaged = true;
            return item;
        }
        return null;
    }

    /** 补齐 head 里未闭合的括号；head 自身停在字符串里、或括号不配对时返回 null */
    private static String closing(String head) {
        StringBuilder stack = new StringBuilder();
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < head.length(); i++) {
            char c = head.charAt(i);
            if (inString) {
                if (escape) escape = false;
                else if (c == '\\') escape = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{' || c == '[') stack.append(c);
            else if (c == '}' || c == ']') {
                if (stack.length() == 0) return null;
                char open = stack.charAt(stack.length() - 1);
                if ((c == '}' && open != '{') || (c == ']' && open != '[')) return null;
                stack.deleteCharAt(stack.length() - 1);
            }
        }
        if (inString || stack.length() == 0 || stack.length() > 8) return null;
        StringBuilder out = new StringBuilder();
        for (int i = stack.length() - 1; i >= 0; i--) out.append(stack.charAt(i) == '{' ? '}' : ']');
        return out.toString();
    }

    /**
     * 严格判断「这是不是一份完整、没有尾巴的同步文件」。只给 WebDav.restore() 用：
     * 回读内容不完整时绝不能放回去，否则把半截文件固化在云端，下次同步又读到它、又报损坏、
     * 又冷却 10 分钟，一直在原地打转。宁可让云端文件不存在，下次同步会当首次同步重新上传。
     */
    public static boolean isComplete(String json) {
        if (json == null) return false;
        String t = json.trim();
        if (t.startsWith("\uFEFF")) t = t.substring(1).trim();
        if (parse(t) == null) return false;
        String head = firstObject(t);
        return head != null && head.length() >= t.length();
    }

    /**
     * 「能不能放回云端」的正确口径（马先生 2026-12-14 定位同步丢记录后定）：
     * 用 {@link #from(String)} 走一遍真正的解析路径 —— 完整文件、带旧尾巴的文件（截首个对象）、
     * 乃至被截断后 salvage 救回的那份，只要能解出带 data 的同步文件就算「主体可用」，可以放回。
     *
     * 不能沿用 isComplete()：这台 WebDAV PUT 覆盖写不截断，回读到的常是「一份合法 JSON +
     * 上一版残留尾巴」，isComplete 会因「有尾巴」判 false，结果 restore() 把数据完整的一份
     * 也拒绝放回，DELETE 之后云端文件直接 404 —— 下一轮以残缺数据重建，播放记录就丢了
     * （2026-12-14 云端 39 条掉到 33 条、真丢 8 条老记录）。带旧尾巴本就是 from() 的设计场景。
     * 只有连 salvage 都救不回（停在字符串里、括号补不齐）才返回 false，那种才该拒放。
     */
    public static boolean canRestore(String json) {
        return from(json) != null;
    }

    /**
     * 云端文件合法，但一条观看记录/收藏都没有：用来挡住「空云端整库覆盖本机」。
     * 只看记录/收藏，不看设置项——设备写空文件时往往还带着一堆偏好，
     * 按「全空」判断会漏，本机记录照样被 clearLocal() 清掉。
     */
    public static boolean noMedia(WebDavData data) {
        if (data == null || data.getData() == null) return true;
        return data.getData().getHistory().isEmpty() && data.getData().getKeep().isEmpty();
    }

    public String toJson() {
        return new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LAZILY_PARSED_NUMBER).create().toJson(this);
    }

    public String plain() {
        return App.gson().toJson(this);
    }

    public int getVersion() {
        return version;
    }

    public long getTime() {
        return time;
    }

    public void setTime(long time) {
        this.time = time;
    }

    public String getDevice() {
        return device == null ? "" : device;
    }

    public Backup getData() {
        return data;
    }

    public void setData(Backup data) {
        this.data = data;
    }

    /** 这份是不是从半截文件抢救出来的（丢了尾部数据，不能当完整版写回云端 / 写基线） */
    public boolean isSalvaged() {
        return salvaged;
    }

    public Map<String, String> getCache() {
        return cache == null ? new HashMap<>() : cache;
    }

    public void setCache(Map<String, String> cache) {
        this.cache = cache;
    }

    public Map<String, ?> getPrefers() {
        return getData().getPrefers();
    }

    /**
     * 只属于你的设备的设置，永远不上云、也不从云上下发给别的设备：
     * webdav_/moontv_ 是同步配置本身（干url、账号、同步标识），别的设备不能直接套用别人的账号；
     * owner_ 是归属账本，「谁的数据」是本机自己的判断；
     * route 系列（route/route_auto/route_socks/route_customs）是 GitHub 加速/代理，
     * 跟本机网络环境强绑定——别的设备（尤其走不同网络的电视）套用了可能全网请求卡死。
     * mpv_blocked：哪台设备用 MPV 内核崩过，是这台设备自己的结论（PlayWatchdog 记的），
     * 不能同步给别人，也不能被别人的「用 MPV」覆盖掉，否则一同步又给它推回崩溃内核。
     * hwdec_ 系列：硬解自保标记与「本机最后一次手动选的软 / 硬解」（DecodeSetting.KEY_LAST_DECODE）。
     * 模拟器、老盒子常年要软解，真机要硬解，每台设备解码能力不同，同步过去等于替别人乱改（马先生 2026-12-04）。
     * 局域网「系统设置」推送不走本方法，已在 Push.prefers 里单独按 hwdec_ 前缀排除。
     * debug_：调试流水账是本机排查用的（debug_up_len 是这台设备流水账传到哪了的标记），别同步到全家设备
     * config_ 系列是本机正在用的源地址（config_0=点播源 config_1=直播源 config_2=壁纸，
     * config_cache_url_0/1 是源内容缓存的 URL 标记）——不传不收不合不落库，每台设备各配各的源。
     * chat_device / chat_nick / chat_unread / chat_channel / chat_input_voice_mode 由 ChatConfig.isLocalOnlyKey 归到本机独有：
     * 设备 ID 与昵称是「这台设备是谁」，同步过去会多台设备共用同一身份、顶同一个名字；未读计数是各自提醒状态；
     * chat_channel 是「这台设备当前停在哪个频道」——马先生 2026-12-02 反馈重新进入交流页不保持最后频道号，
     * 根因就是它随全量 Prefers 同步被云端旧值覆盖，现改为本机独有、不传不收不合不落库。
     * chat_input_voice_mode 是「这台设备底栏停在语音还是文字」——同一天反馈输入框切到语音、返回再进又变回文字，
     * 它同样是本机浏览状态（TV 端没有语音按钮、恒为文字），同步过去会互相顶掉，也归本机独有。
     * 昵称按马先生 2026-12-02 要求也不参与任何同步，局域网里另有独立的「交流设置」勾选项专门推其余设置。
     * chat_auto_play_voice_fullscreen 是已废弃且语义反转的旧键（旧版 true=全屏自动播，
     * 新版 chat_no_auto_voice_fullscreen true=全屏不自动播），由 ChatConfig.isDeprecatedChatKey 归到此类：
     * WebDAV 全量 Prefers / 局域网 Backup 合并包 / 本地备份恢复这几条不走 applySyncPrefers 的路径
     * 一律不传不收，否则同一个 true 会被新旧版本读成完全相反的行为。本机升级迁移单独读旧值，不依赖外部输入。
     * 其余 chat_* 交流设置与 APP 系统设置由 syncExcluded 统一排除出 WebDAV 双向同步
     * （马先生 2026-12-15 定调 B：设备不通用、要个性化，电视 1 / 电视 2 配置本就不同）；
     * chat_server 按 B 口径恢复参与 WebDAV 同步。这些设置仍允许「设置分享码 / 局域网推送」
     * 两条主动路径携带（走 syncPrefersJson 白名单 + applySyncPrefers 落地）。
     * 交流的对话记录在独立 chat.db、附件在 cache/chat，都不进 Prefers/Backup，天然不参与同步。
     */
    public static boolean localOnly(String key) {
        if (key == null) return true;
        if (com.fongmi.android.tv.chat.ChatConfig.isLocalOnlyKey(key)) return true;
        if (com.fongmi.android.tv.chat.ChatConfig.isDeprecatedChatKey(key)) return true; // 废弃且语义反转的旧键，不传不收
        if (key.startsWith("low_spec")) return true; // 低配置主开关与三个分项都是本机性能设置，绝不参与同步
        // 无痕模式：纯粹的「这台设备看片不留痕迹」隐私开关，跟着配置同步过去会把别的设备
        // 也悄悄变成不记播放记录，用户还以为是记录功能坏了（马先生 2026-12-04 小米手机定位）。
        // 只在本机生效，上传、合并落地、云端覆盖本机清库、备份恢复四条路一并排除。
        if ("incognito".equals(key)) return true;
        return key.startsWith("webdav_") || key.startsWith("moontv_") || key.startsWith("owner_") || key.startsWith("route") || key.startsWith("mpv_blocked") || key.startsWith("hwdec_") || key.startsWith("debug_");
    }

    /**
     * WebDAV 双向同步排除（马先生 2026-12-15 定调 B）：除 chat_server 外，所有 chat_ 交流设置
     * 与所有 APP 系统设置（Prefers 里非 chat_ 键）都不进网盘，规则收在
     * ChatConfig.isSyncExcludedKey()。chat_server 按 B 口径恢复参与 WebDAV 同步。
     *
     * 「设置分享码」和「局域网推送 → 交流设置 / 系统设置」两条主动路径不受影响：
     * 它们走 ChatConfig.syncPrefersJson 白名单 + applySyncPrefers 落地，不经本方法。
     * 也刻意不并入 localOnly：本地备份恢复 Backup.restore 用 localOnly 过滤，那是用户自己
     * 的主动恢复动作，理应能把全部设置一起还原回来。
     */
    public static boolean syncExcluded(String key) {
        return com.fongmi.android.tv.chat.ChatConfig.isSyncExcludedKey(key);
    }

    /**
     * 同步时要跳过的「那 3 项设置」本身，只此一家别无分店：
     * config_0=点播源、config_1=直播源、config_2=壁纸，外加跟着源走的缓存标记 config_cache_url_0/1。
     * 除这几个键以外的设置一律照常同步（历史、收藏、站点、直播、Cookie 等等都不在这儿）。
     */
    public static boolean isSourcePref(String key) {
        if (key == null) return false;
        if (key.equals("config_0") || key.equals("config_1") || key.equals("config_2")) return true;
        return key.startsWith("config_cache_url_");
    }

    /**
     * 上传时 Prefers 排除掉本机独有和源地址相关的键：
     * config_ 系列是本机正在用的源地址（config_0=点播源 config_1=直播源 config_2=壁纸，
     * config_cache_url_0/1 是源内容缓存 URL 标记）——不传不收不合，每台设备各配各的。
     */
    public void setPrefers(Map<String, ?> prefers) {
        Map<String, Object> values = new HashMap<>();
        for (Map.Entry<String, ?> entry : prefers.entrySet()) {
            String key = entry.getKey();
            if (localOnly(key)) continue;
            if (syncExcluded(key)) continue; // 按 12-15 定调 B：除 chat_server 外不进网盘双向同步，只走分享码与局域网推送
            if (isSourcePref(key)) continue;
            values.put(key, entry.getValue());
        }
        getData().setPrefers(values);
    }
}
