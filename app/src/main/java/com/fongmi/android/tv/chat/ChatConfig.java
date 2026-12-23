package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.utils.Util;
import com.github.catvod.utils.Prefers;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 交流功能配置。pepper 与房间号派生用；服务器地址可从设置页修改。
 * 所有键集中在此，避免散落。
 *
 * 两套通道严格分开（马先生 2026-12-15 定调 B）：
 *  - WebDAV 双向同步：只带 chat_server（交流服务器地址），其余交流设置与 APP 系统设置一律不进网盘，
 *    由 isSyncExcludedKey() / WebDavData.syncExcluded() 统一排除；
 *  - 设置分享码 / 局域网推送：走 syncPrefersJson() 白名单 + applySyncPrefers() 落地，
 *    只推服务器地址 + 各功能开关，**不带频道与频道列表**（马先生 2026-12-15：频道推送另外做）；
 *    局域网推送里「交流设置」是独立勾选项（Push.CHAT → /action?do=chat）。
 * 本机独有项（设备 ID、昵称、未读计数、当前频道、输入框模式、锁屏一组、间隔提示音音量、
 * 语音消息增益、服务器迁移标记、未播语音标记等）由 isLocalOnlyKey() 归拢，不参与任何同步与推送。
 * 「当前所在频道」是每台设备各自的浏览状态：曾随全量 Prefers 同步，被云端旧值覆盖后
 * 重新进入交流页就丢掉最后频道（马先生 2026-12-02 反馈），现归入本机独有，
 * 永不上传、永不被同步/推送/备份恢复覆盖；未读计数同理。
 * 「输入框语音/文字模式」也是每台设备各自的浏览状态（TV 端压根没有语音按钮），同样不传不收。
 * 对话记录在独立 chat.db、附件在 cache/chat 文件，二者从不进 Prefers/Backup，永不参与同步。
 */
public class ChatConfig {

    // 内置 pepper：与客户端绑定，不上传服务端。换掉会导致所有旧频道失效。
    private static final String PEPPER = "liuguang-zhezhou-chat-2026";

    private static final String KEY_SERVER = "chat_server";
    /** 供同步链路识别「唯一参与 WebDAV 的交流设置键」，避免各处硬编码字符串 */
    public static final String KEY_SERVER_PUBLIC = KEY_SERVER;
    /**
     * 交流服务器默认入口（马先生 2026-12-03）：由旧直连 IP 改为域名，域名走 https / wss。
     * 三个主域是同一台服务器的不同入口，子域 jl. 与路径原样保留 —— 与 ShortcutConfig.DOMAINS
     * 的「二级域名平替」同一套规则：用户填的值优先，不通依次换另外两个主域，最后兜旧直连。
     */
    public static final String DEFAULT_SERVER = "https://jl.169876.us.kg";
    private static final String[] SERVER_DOMAINS = {"169876.us.kg", "12356.cool", "169876.xyz"};
    /** 旧直连地址（马先生：之前完整的是 http://43.165.3.81:50007）：识别老数据迁移 + 域名全挂时的最后兜底 */
    private static final String LEGACY_HOST = "43.165.3.81";
    private static final String LEGACY_SERVER = "http://43.165.3.81:50007";
    /** 一次性升级标记：把老用户存的旧 IP 迁到新域名；本机独有，不参与同步 */
    private static final String KEY_SERVER_MIGRATED = "chat_server_v2";
    /** 上次测速选中的最快入口下标：本机网络状况，落盘记住，重启不用重测；本机独有 ⑫ */
    private static final String KEY_SERVER_INDEX = "chat_server_index";
    private static final String KEY_NICK = "chat_nick";
    private static final String KEY_CHANNEL = "chat_channel";
    private static final String KEY_CHANNELS = "chat_channels";
    private static final String KEY_DEVICE = "chat_device";
    private static final String KEY_OVERLAY = "chat_overlay_on_play";
    private static final String KEY_NOTIFY = "chat_notify_on_play";
    private static final String KEY_AUTO_PLAY_VOICE = "chat_auto_play_voice";
    /** 全屏观影时不自动播放语音消息：总开关的例外项，默认开。语义为负向，故换新键，见下方迁移说明。 */
    private static final String KEY_NO_AUTO_VOICE_FULLSCREEN = "chat_no_auto_voice_fullscreen";
    /** 自动播放语音的辅助开关（马先生 2026-12-14）：全屏观影时语音与影片声音重合，打开后按模式避让。默认关 */
    private static final String KEY_VOICE_ASSIST = "chat_voice_assist";
    /** 辅助模式：0=暂停视频（播完恢复）、1=压制声音（降低视频音量，播完恢复原音量）。默认 0 */
    private static final String KEY_VOICE_ASSIST_MODE = "chat_voice_assist_mode";
    public static final int VOICE_ASSIST_PAUSE = 0;
    public static final int VOICE_ASSIST_DUCK = 1;
    /** 压制模式下的视频音量（原音量的比例） */
    public static final float VOICE_ASSIST_DUCK_RATIO = 0.2f;

    /** 废弃：旧版「全屏播放时自动播放语音」是正向开关（true=全屏自动播），与本版例外项语义相反。
     *  只用于本机一次性升级迁移；绝不导出到同步包，也绝不接收外部带进来的同名值。 */
    private static final String KEY_LEGACY_AUTO_VOICE_FULLSCREEN = "chat_auto_play_voice_fullscreen";
    private static final String KEY_TONE = "chat_msg_tone";
    /** 提示音音源选择：只存两个固定值，避免同步包/备份带进任意字符串导致找不到资源 */
    private static final String KEY_TONE_KIND = "chat_tone_kind";
    public static final String TONE_GUANGGUANG = "guangguang";
    public static final String TONE_MEOW = "meow";
    private static final String KEY_MUTE_FULLSCREEN = "chat_mute_fullscreen";
    private static final String KEY_BADGE = "chat_unread_badge";
    private static final String KEY_UNREAD = "chat_unread";
    /** 交流页底栏输入框的模式：true=语音（按住说话），false=文字，默认文字。本机独有，见 isLocalOnlyKey() ⑤ */
    private static final String KEY_INPUT_VOICE_MODE = "chat_input_voice_mode";
    /** 锁屏下显示语音键（仅手机端）：true=亮屏时在锁屏上显示大圆形语音键，默认关。本机独有，见 isLocalOnlyKey() ⑥ */
    private static final String KEY_LOCK_VOICE = "chat_lock_voice";
    /** 锁屏语音键·后台常驻服务（仅手机端，默认关）：关时只在 APP 进程存活期间监听亮屏，
     *  不启前台服务、不弹常驻通知、进程被回收即失效。本机独有，见 isLocalOnlyKey() ⑦ */
    private static final String KEY_LOCK_FOREGROUND = "chat_lock_foreground";
    /** 锁屏语音键·开机自动启动（仅手机端，默认关）：依赖上面的常驻服务，重启后自动恢复。
     *  本机独有，见 isLocalOnlyKey() ⑧ */
    private static final String KEY_LOCK_BOOT = "chat_lock_boot";
    /** 锁屏界面显示消息（仅手机端，默认关）：打开后锁屏页上部约 2/3 显示当前频道消息、字体放大。
     *  这是每台设备各自的隐私选择（锁屏上会明文显示聊天内容），本机独有，见 isLocalOnlyKey() ⑨ */
    private static final String KEY_LOCK_SHOW_MESSAGE = "chat_lock_show_message";
    /** 锁屏新消息信号（仅手机端，本机独有，见 isLocalOnlyKey() ⑩）：JSON 存各频道待查看数 + 最后来消息的频道，
     *  供锁屏页做红点/数字与「优先自动切到新消息频道」。与首页角标 chat_unread、聊天库 read 字段完全隔离，
     *  由 ChatLockSignal 读写，绝不进同步包。 */
    private static final String KEY_LOCK_UNREAD = "chat_lock_unread";
    /** 锁屏媒体控制卡片（仅手机端，默认开）：与「锁屏语音键」全屏页是两条独立路子，互不依赖。
     *  本机独有，见 isLocalOnlyKey() ⑪ */
    private static final String KEY_MEDIA_CARD = "chat_media_card";
    /** 间隔提示音「滋」的音量（0~100，默认 50）：只作用于自动播放语音前 / 连续语音之间那一声启麦音，
     *  不改动「光」/ 猫叫的音源与音量。手机与 TV 扬声器差异大，每台设备各自调，本机独有，
     *  见 isLocalOnlyKey() ⑬。马先生 2026-12-04：反馈「滋」太响，改为可设置项，默认 50%（原来的一半）。 */
    private static final String KEY_SEP_VOLUME = "chat_sep_volume";
    /** 间隔提示音的基准电平：100% 时用这个值，50% 正好是原来的一半（约 -6dB），0% 直接不响 */
    public static final float SEP_VOLUME_BASE = 0.85f;
    /** 语音消息播放增益（50~500，默认 120）：只作用于 MediaPlayer 播语音消息本身，
     *  与「间隔提示音音量」是两套。手机与 TV 扬声器 / 功放差异大，每台设备各自调，本机独有，
     *  见 isLocalOnlyKey() ⑮。马先生 2026-12-15：反馈语音消息音量偏小，默认给 120%。 */
    private static final String KEY_VOICE_GAIN = "chat_voice_gain";
    public static final int VOICE_GAIN_MIN = 50;
    /** 马先生 12-16：投影/主线 TV 上语音偏小，增益上限从 200% 提到 500% */
    public static final int VOICE_GAIN_MAX = 500;
    public static final int VOICE_GAIN_DEFAULT = 120;
    /** 未播放的语音消息 id（只记别人发来、本机还没播完的）：气泡用亮一档的蓝区分。
     *  本机独有，不参与任何同步；只存未播的，历史 / 老版本消息默认算已听，升级后不会满屏变色。 */
    private static final String KEY_VOICE_UNPLAYED = "chat_voice_unplayed";
    /** 交流界面风格（本机视觉偏好，默认跟随系统配色）：三个固定值 pink / aurora / light */
    private static final String KEY_STYLE = "chat_style";
    /** 是否跟随系统配色（默认开）：暗色→流光青蓝、亮色→清爽亮色；手动选风格时自动关闭 */
    private static final String KEY_STYLE_FOLLOW = "chat_style_follow";
    /** 交流设置页 UI 风格：true=新 UI（分类导航 + 分组卡片 + 主题配色，默认），false=旧 UI（原线性长列表） */
    private static final String KEY_UI_NEW = "chat_ui_new";
    private static final int MAX_VOICE_UNPLAYED = 500;
    private static final LinkedHashSet<String> VOICE_UNPLAYED = new LinkedHashSet<>();
    private static boolean voiceUnplayedLoaded;

    public static String pepper() {
        return PEPPER;
    }

    /**
     * 当前交流服务器地址（马先生 2026-12-14 定）：**APP 默认安装留空**，
     * 只有录入快捷码时才由远端 kuaijie.json 的 chat 字段（或离线时的内置默认）填入，
     * 也可由用户在设置页自己填。普通用户装完交流模块地址为空，不会连任何交流服务器。
     *
     * ⚠️ 已安装客户端升级上来时**不要把已有的默认地址清掉**（马先生 2026-12-14）：
     * 老版本 server() 会把空值兜回 DEFAULT_SERVER 并落盘，这些设备存的就是默认地址；
     * 若新版本把它当「没设过」清成空，客户一更新交流地址就空了。判据用 KEY_SERVER_MIGRATED
     * （老版跑过 server() 就置过 true）或 chat_server 键本身存在 —— 有其一就算老客户端，
     * 地址原样保留。只有**全新安装**（两个键都不存在）才留空。
     * 旧直连 IP 依旧只迁一次成默认域名。
     */
    public static String server() {
        boolean installed = Prefers.getBoolean(KEY_SERVER_MIGRATED, false)
                || Prefers.getPrefers().contains(KEY_SERVER);
        String v = Prefers.getString(KEY_SERVER, "").trim();
        if (!Prefers.getBoolean(KEY_SERVER_MIGRATED, false)) {
            Prefers.put(KEY_SERVER_MIGRATED, true); // 只迁一次；之后用户主动填什么就保留什么，不再被改回去
            if (!v.isEmpty() && isLegacyHost(stripScheme(v))) {
                v = DEFAULT_SERVER;
                Prefers.put(KEY_SERVER, v);
            }
        }
        // 新装留空；老客户端（含存着默认地址的）原样返回，不清空
        return installed ? v : "";
    }

    /** 录入即规范化后落盘：绝不把用户贴进来的协议头 / 路径原样存下，避免下次再拼一层；允许清空 */
    public static void server(String value) {
        String fixed = normalizeServer(value);
        Prefers.put(KEY_SERVER, fixed);
        Prefers.put(KEY_SERVER_MIGRATED, true); // 用户主动设过，不再迁移
        Prefers.put(KEY_SERVER_INDEX, 0);        // 地址变了，重新从主入口开始试
    }

    public static String nick() {
        return Prefers.getString(KEY_NICK, "");
    }

    public static void nick(String value) {
        Prefers.put(KEY_NICK, value == null ? "" : value.trim());
    }

    public static String channel() {
        return Prefers.getString(KEY_CHANNEL, "");
    }

    public static void channel(String value) {
        String v = value == null ? "" : value.trim();
        Prefers.put(KEY_CHANNEL, v);
        if (!v.isEmpty()) addChannel(v);
    }

    /**
     * 只改「当前所在频道」，不动已加入频道列表顺序（锁屏页切换频道用）。
     * channel(String) 会 addChannel 把频道挪到列表首位，而 ChatClient.currentSig() 按列表顺序拼接，
     * 顺序一变 checkSettings() 就会误判签名变化、触发一次无谓的 WS 重连。锁屏页切的频道本来就已在列表里，
     * 没必要重排；只有真正新加入频道时才走 join()（内部会 addChannel）。
     */
    public static void selectChannel(String value) {
        Prefers.put(KEY_CHANNEL, value == null ? "" : value.trim());
    }

    /** 已加入频道列表，逗号分隔（频道名本身不含逗号，规则已限制） */
    public static String[] channels() {
        String raw = Prefers.getString(KEY_CHANNELS, "");
        if (raw.isEmpty()) return new String[0];
        return raw.split(",");
    }

    public static void addChannel(String name) {
        if (name == null || !ChatCrypto.validChannel(name)) return;
        StringBuilder sb = new StringBuilder();
        sb.append(name);
        for (String c : channels()) {
            if (!c.equals(name) && sb.indexOf(c) < 0) sb.append(',').append(c);
        }
        Prefers.put(KEY_CHANNELS, sb.toString());
    }

    public static void removeChannel(String name) {
        StringBuilder sb = new StringBuilder();
        for (String c : channels()) {
            if (!c.equals(name)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(c);
            }
        }
        Prefers.put(KEY_CHANNELS, sb.toString());
        if (name != null && name.equals(channel())) channel("");
    }

    public static String deviceId() {
        String id = Prefers.getString(KEY_DEVICE, "");
        if (id.isEmpty()) {
            id = java.util.UUID.randomUUID().toString().replace("-", "");
            Prefers.put(KEY_DEVICE, id);
        }
        return id;
    }

    public static boolean overlayOnPlay() {
        return Prefers.getBoolean(KEY_OVERLAY, true);
    }

    public static void overlayOnPlay(boolean value) {
        Prefers.put(KEY_OVERLAY, value);
    }

    /** 新消息通知：默认开。交流页前台完全静默，其余场景（含后台）弹系统通知，与微信一致。 */
    public static boolean notifyOnPlay() {
        return Prefers.getBoolean(KEY_NOTIFY, true);
    }

    public static void notifyOnPlay(boolean value) {
        Prefers.put(KEY_NOTIFY, value);
    }

    /**
     * 「自动播放语音消息」总开关：打开后，在任何状态下收到别人的新语音都自动播放
     * （交流页前台 / 交流页后台 / 首页 / 播放页非全屏 / APP 后台都算，不受「交流页前台静默」那条链路影响）。
     * 默认关，与旧版「平时自动播放语音」默认关一致，升级后行为不突变。手动点开语音消息不受任何开关限制。
     * 这是「总闸」，noAutoVoiceFullscreen() 是它在全屏观影这一个场景上的例外，两者不是并列关系。
     * 属交流设置，参与同步。
     */
    public static boolean autoPlayVoice() {
        return Prefers.getBoolean(KEY_AUTO_PLAY_VOICE, false);
    }

    public static void autoPlayVoice(boolean value) {
        Prefers.put(KEY_AUTO_PLAY_VOICE, value);
    }

    /**
     * 「全屏观影时不自动播放语音消息」：默认开。它是 autoPlayVoice() 总开关的例外，不是第三个并列的场景开关：
     * 只有总开关已打开、且当前确实在全屏观影时，才把自动播放挡掉，避免语音突然盖住影片声音。
     * 总开关关时本项无意义（设置页会置灰）；本项关掉后，总开关就是字面意义的「任何状态都自动播」。
     * 与 muteFullscreen() 各管各的：那个只静新消息提示音，这个决定语音消息内容要不要自动播，
     * 系统通知 / 浮层 / 未读角标也不受这两项影响。手动点开语音消息永远可播。属交流设置，参与同步。
     *
     * 旧版 chat_auto_play_voice_fullscreen 是正向开关（true=全屏自动播），与这里语义完全相反，
     * 不能沿用同一个键，否则老用户和同步包里的旧 true 会被读成反意。首次读取做一次性迁移并写入新键，
     * 之后 contains(新键) 为真，局域网同步 / 设置分享码 / WebDAV 带进来的旧值都不会再覆盖用户设置。
     */
    public static boolean noAutoVoiceFullscreen() {
        migrateNoAutoVoiceFullscreen();
        return Prefers.getBoolean(KEY_NO_AUTO_VOICE_FULLSCREEN, true);
    }

    public static void noAutoVoiceFullscreen(boolean value) {
        Prefers.put(KEY_NO_AUTO_VOICE_FULLSCREEN, value);
    }

    private static void migrateNoAutoVoiceFullscreen() {
        if (Prefers.getPrefers().contains(KEY_NO_AUTO_VOICE_FULLSCREEN)) return;
        // 旧版明确开过「全屏播放时自动播放语音」→ 用户要全屏也播 → 新版应为「不豁免」(false)。
        // 没开过或旧值 false → 默认保护观影 (true)，与旧版默认「全屏不自动播」一致。
        boolean legacyFull = Prefers.getBoolean(KEY_LEGACY_AUTO_VOICE_FULLSCREEN, false);
        Prefers.put(KEY_NO_AUTO_VOICE_FULLSCREEN, !legacyFull);
        // 迁移完就把废弃键从本机删干净：否则 WebDAV「云端整库覆盖」把新键清掉后，
        // 下次读取又会拿残留的旧值重新迁移一遍，把用户后来改过的开关悄悄顶回去。
        Prefers.remove(KEY_LEGACY_AUTO_VOICE_FULLSCREEN);
    }

    /**
     * 收到新语音消息时是否自动播放 —— 全 APP 唯一判定入口，避免两个开关在多处各判各的、越改越打架。
     *
     * 优先级（总闸优先于例外）：
     *   总开关 关                          → 任何状态都不自动播（例外项此时无意义）
     *   总开关 开 + 例外 关                → 任何状态都自动播
     *   总开关 开 + 例外 开 + 全屏观影     → 不自动播
     *   总开关 开 + 例外 开 + 非全屏观影   → 自动播
     *
     * @param inFullscreenPlayback 由 ChatClient.inFullscreenPlayback() 判定后传入，
     *                             与「全屏播放时新消息静音」共用同一套全屏状态，不另起一套判定。
     */
    public static boolean shouldAutoPlayVoice(boolean inFullscreenPlayback) {
        if (!autoPlayVoice()) return false;
        return !(inFullscreenPlayback && noAutoVoiceFullscreen());
    }

    /**
     * 「自动播放语音」的辅助开关（马先生 2026-12-15 改）：语音与其它 App 的媒体声音
     * （QQ 音乐、B站、本 APP 的影片等）会重合、哪个也听不清。打开后，**任何界面**自动播放语音时，
     * 由 ChatVoicePlayer 申请 AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK 让系统把其它 App 音量压到约 20%，
     * 语音自己按增益播放，播完自动恢复。不再局限于播放页 / 全屏观影，也不再压 player 自身音量。
     * 默认关（升级不突变）；处理方式已合并为「压制系统音频」一种，默认即压制。
     * 只在「自动播放」链路生效，手动点开语音不受影响。
     * 属交流设置，参与同步（WebDAV 全量 Prefers / 设置分享码 / 局域网推送）。
     */
    public static boolean voiceAssist() {
        return Prefers.getBoolean(KEY_VOICE_ASSIST, false);
    }

    public static void voiceAssist(boolean value) {
        Prefers.put(KEY_VOICE_ASSIST, value);
    }

    /**
     * 辅助处理方式（马先生 2026-12-15）：合并为「压制系统音频」一种，默认就生效，
     * 不再把「暂停」当默认值。旧值/旧同步包里的 PAUSE 一律读成 DUCK，避免升级后行为突变回暂停。
     * 常量与键保留只为兼容历史数据，设置页不再提供模式选择。
     */
    public static int voiceAssistMode() {
        return VOICE_ASSIST_DUCK;
    }

    public static void voiceAssistMode(int value) {
        Prefers.put(KEY_VOICE_ASSIST_MODE, value == VOICE_ASSIST_DUCK ? VOICE_ASSIST_DUCK : VOICE_ASSIST_PAUSE);
    }

    /**
     * 新消息提示音总开关：默认开。只在交流页没显示时才响（ChatClient.notifyGlobal 控制），
     * 交流页打开时自动静音。响不响由这一项决定，响哪一个音由 tone() 决定，两者互不影响。
     * 提示音都是内置 PCM WAV，不依赖系统提示音。参与同步。
     */
    public static boolean msgTone() {
        return Prefers.getBoolean(KEY_TONE, true);
    }

    public static void msgTone(boolean value) {
        Prefers.put(KEY_TONE, value);
    }

    /**
     * 提示音音源：默认「光光·温柔」（764/765 已上线的内置音，升级后行为不突变）；
     * 备选「奶声猫叫」（马先生 2026-12-03 从 v3 试听版改选「更细更奶」，0.38 秒）。
     * 两者都是内置 PCM WAV，由 SoundPool 播放，不依赖系统提示音、不读外部文件。
     * 只认两个固定值，任何未知/缺失值一律回落到默认音 —— 局域网同步、设置分享码、
     * WebDAV 全量恢复、老版本对端都可能带来没有这个键或值不合法的情况，不能让提示音哑掉。
     * 属交流设置，参与同步。
     *
 * 注意：这里只管「新消息提示音」。自动播放 / 连播语音之间那声「启麦音」（真实对讲机
 * FS1200(建伍) 音效）是另一套，由 ChatVoicePlayer 直接调 Notify.playVoiceSep()，
 * 与本开关、本音源选择都无关。会自动播放的语音消息在 ChatClient.notifyGlobal 里不响本提示音，
 * 避免一条语音叠两声提示（马先生 2026-12-03：「先是咣了一声，接着又滴了一声」）。
     */
    public static String tone() {
        return TONE_MEOW.equals(Prefers.getString(KEY_TONE_KIND, TONE_GUANGGUANG)) ? TONE_MEOW : TONE_GUANGGUANG;
    }

    public static void tone(String value) {
        Prefers.put(KEY_TONE_KIND, TONE_MEOW.equals(value) ? TONE_MEOW : TONE_GUANGGUANG);
    }

    /** 同步落地用的白名单：只接受两个已知音源值 */
    public static boolean isToneKind(String key, Object value) {
        if (!KEY_TONE_KIND.equals(key)) return true;
        return TONE_GUANGGUANG.equals(value) || TONE_MEOW.equals(value);
    }

    /**
     * 「滋」间隔提示音音量：0~100（百分比），默认 50。
     * 只作用于自动播放语音前 / 连续语音之间那一声启麦音，不动「光」/ 猫叫那条新消息提示音。
     * 100% 等于原来的固定电平 0.85f，50% 就是它的一半（约 -6dB），0% 完全静音（但仍保留分隔节奏）。
     * 马先生 12-16：选值往下按 5% 递增补档（0/5/10/15/20/25/50/75/100），方便压到很小声。
     * 手机与 TV 的扬声器 / 功放差异很大，这项是每台设备各自的听感偏好，本机独有、不参与任何同步，
     * 也不进设置分享码与备份还原 —— 同步过去等于把一台设备的音量硬套到另一台上。
     * 读取时钳制到 0~100：老版本同步包、分享码、备份里若混进越界值也不至于让 SoundPool 报错。
     */
    public static int sepVolume() {
        int v = Prefers.getInt(KEY_SEP_VOLUME, 50);
        return v < 0 ? 0 : (v > 100 ? 100 : v);
    }

    public static void sepVolume(int percent) {
        Prefers.put(KEY_SEP_VOLUME, percent < 0 ? 0 : (percent > 100 ? 100 : percent));
    }

    /**
     * 语音消息播放增益：50~500（百分比），默认 120。
     * 100% = 原始音量；<100% 用 MediaPlayer.setVolume 衰减，>100% 用 LoudnessEnhancer 提升。
     * 只作用于语音消息本身，不影响「滋」间隔提示音、也不影响影片 / 提示音的音量。
     * 每台设备扬声器 / 功放不同，属本机听感偏好，本机独有、不参与任何同步与推送。
     * 读取时钳制到 50~500：老版本同步包 / 备份里若混进越界值也不至于让增益器报错。
     */
    public static int voiceGain() {
        int v = Prefers.getInt(KEY_VOICE_GAIN, VOICE_GAIN_DEFAULT);
        return v < VOICE_GAIN_MIN ? VOICE_GAIN_MIN : (v > VOICE_GAIN_MAX ? VOICE_GAIN_MAX : v);
    }

    public static void voiceGain(int percent) {
        Prefers.put(KEY_VOICE_GAIN, percent < VOICE_GAIN_MIN ? VOICE_GAIN_MIN
                : (percent > VOICE_GAIN_MAX ? VOICE_GAIN_MAX : percent));
    }

    /**
     * 交流界面风格是否跟随系统配色（马先生 2026-12-23 定，默认开）：
     * 系统暗色 → 方案 B 流光青蓝；系统亮色 → 方案 C 清爽亮色；
     * 少女粉（方案 A）不参与自动跟随，只由用户手动选择。
     * 每台设备各自的视觉偏好，本机独有、不参与同步（见 isLocalOnlyKey ⑯⑰）。
     */
    public static boolean followSystem() {
        return Prefers.getBoolean(KEY_STYLE_FOLLOW, true);
    }

    public static void followSystem(boolean value) {
        Prefers.put(KEY_STYLE_FOLLOW, value);
    }

    /** 用户手动指定的风格，默认流光青蓝；只认三个固定值，未知值一律回落默认 */
    public static String styleManual() {
        String v = Prefers.getString(KEY_STYLE, ChatStyle.DEFAULT);
        return ChatStyle.STYLE_PINK.equals(v) || ChatStyle.STYLE_LIGHT.equals(v)
                || ChatStyle.STYLE_AURORA.equals(v) ? v : ChatStyle.DEFAULT;
    }

    /** 手动选风格即退出「跟随系统配色」，避免选完又被系统配色覆盖 */
    public static void styleManual(String value) {
        String v = ChatStyle.STYLE_LIGHT.equals(value) ? ChatStyle.STYLE_LIGHT
                : ChatStyle.STYLE_PINK.equals(value) ? ChatStyle.STYLE_PINK : ChatStyle.DEFAULT;
        Prefers.put(KEY_STYLE, v);
        Prefers.put(KEY_STYLE_FOLLOW, false);
    }

    /**
     * 交流设置页是否用新 UI（马先生 2026-12-23 定；12-24 改默认值按端区分）：
     * 新 UI = 分类导航 + 分组卡片 + 三套主题配色；旧 UI = 原来的线性长列表。
     * 手机竖屏再横插一条左侧导航会把右侧内容挤得显示不全，所以手机默认旧 UI；
     * TV 横屏空间足、遥控器也更适合左右分栏，默认新 UI。用户手动选择始终优先。
     * 本机视觉偏好，不参与同步（isLocalOnlyKey ⑱）。
     */
    public static boolean newSettingUI() {
        return Prefers.getBoolean(KEY_UI_NEW, defaultNewSettingUI());
    }

    /** 该端出厂默认：TV 用新 UI，手机用旧 UI；没手动选过时才生效 */
    public static boolean defaultNewSettingUI() {
        return Util.isLeanback();
    }

    public static void newSettingUI(boolean value) {
        Prefers.put(KEY_UI_NEW, value);
    }

    /** 当前实际生效的交流页风格 */
    public static String style() {
        if (followSystem()) return ChatStyle.systemLight() ? ChatStyle.STYLE_LIGHT : ChatStyle.STYLE_AURORA;
        return styleManual();
    }

    /** 同步落地校验：只接受三个已知风格值 */
    public static boolean isStyleKey(String key, Object value) {
        if (!KEY_STYLE.equals(key)) return true;
        return ChatStyle.STYLE_PINK.equals(value)
                || ChatStyle.STYLE_AURORA.equals(value)
                || ChatStyle.STYLE_LIGHT.equals(value);
    }

    /**
     * 全屏播放时新消息静音：默认开。看片全屏收到新消息时不响提示音，
     * 但不影响通知横幅 / 浮层 / 未读角标，也不影响语音消息是否自动播放
     * （那由 autoPlayVoice() + noAutoVoiceFullscreen() 两个开关决定），更不影响手动点开语音。
     * 与 msgTone 是两层：总开关关了全场景都不响；总开关开时，全屏播放再由这一项单独静音。参与同步。
     */
    public static boolean muteFullscreen() {
        return Prefers.getBoolean(KEY_MUTE_FULLSCREEN, true);
    }

    public static void muteFullscreen(boolean value) {
        Prefers.put(KEY_MUTE_FULLSCREEN, value);
    }

    /** 首页交流图标未读提醒开关，默认开。属交流功能设置，参与同步 */
    public static boolean badgeEnabled() {
        return Prefers.getBoolean(KEY_BADGE, true);
    }

    public static void badgeEnabled(boolean value) {
        Prefers.put(KEY_BADGE, value);
    }

    /** 首页交流图标的未读提醒计数：仅作提示，打开交流页即清零，不需要逐条已读 */
    public static int unread() {
        return Prefers.getInt(KEY_UNREAD, 0);
    }

    /** 收到一条新消息（且当前不在交流页）时累计，封顶避免无限增长 */
    public static void addUnread() {
        Prefers.put(KEY_UNREAD, Math.min(unread() + 1, 9999));
    }

    public static void clearUnread() {
        Prefers.put(KEY_UNREAD, 0);
    }

    /**
     * 交流页底栏输入框最后一次的模式：true=语音（按住说话），false=文字，默认文字。
     * 与「当前所在频道」同属每台设备各自的浏览状态：手机停在语音、电视只有文字，同步过去会互相顶掉，
     * 因此归本机独有，不参与局域网推送 / 设置分享码 / WebDAV 全量同步 / 本地备份还原。
     * 每次点左侧切换键即时落盘，重新进入交流页（含进程被杀后重建）按最后一次的状态恢复，
     * 不再一律变回文字模式。TV 端没有语音按钮，不会读写这个键。
     */
    public static boolean inputVoiceMode() {
        return Prefers.getBoolean(KEY_INPUT_VOICE_MODE, false);
    }

    public static void inputVoiceMode(boolean value) {
        Prefers.put(KEY_INPUT_VOICE_MODE, value);
    }

    /**
     * 「锁屏下显示语音键」：仅手机端可开、默认关。打开后在锁屏之上显示一个可按住说话、
     * 可切频道的语音页；监听亮屏有两种形态，由下面的 lockForeground() 决定：
     * 默认「仅 APP 运行期间有效」（进程内动态广播，不常驻、不自启），
     * 用户显式打开「后台常驻服务」后才由 ChatLockService 常驻监听。
     * 依赖「自动播放语音消息（任何状态下）」总开关（设置页勾选时会提示并自动勾选），
     * 这样锁屏页发完语音后对方回的语音能自动播出来。
     *
     * 只手机端有意义、TV 端既没有这个开关也不注册任何组件，且它决定要不要监听亮屏、
     * 关联录音/通知/全屏通知等每台设备各自的授权状态，同步过去只会让别的设备莫名弹权限或起服务，
     * 因此归本机独有（isLocalOnlyKey ⑥）：不进局域网推送 / 设置分享码 / WebDAV 全量同步 / 本地备份还原。
     */
    public static boolean lockVoice() {
        return Prefers.getBoolean(KEY_LOCK_VOICE, false);
    }

    public static void lockVoice(boolean value) {
        Prefers.put(KEY_LOCK_VOICE, value);
    }

    /**
     * 「后台常驻服务」：默认关。本 APP 的交流只是辅助功能，大部分人不需要它在后台常驻一个前台服务。
     * 关 = 只在 APP 进程还活着的时候监听亮屏（无常驻通知、无 Service），进程被系统回收 / 手机重启后
     * 要手动打开一次 APP 才恢复；开 = 由 ChatLockService 常驻，任何时刻点亮屏幕都能弹出语音键，
     * 代价是通知栏有一条低打扰常驻通知。与「自动播放语音消息」一样属本机权限 / 资源选择，不参与同步。
     */
    public static boolean lockForeground() {
        return Prefers.getBoolean(KEY_LOCK_FOREGROUND, false);
    }

    public static void lockForeground(boolean value) {
        Prefers.put(KEY_LOCK_FOREGROUND, value);
    }

    /**
     * 「开机自动启动」：默认关。只有「后台常驻服务」也打开时才有意义 —— 否则开机把进程拉起来
     * 也没有常驻服务可恢复，进程很快被回收。打开后 ChatLockBootReceiver 组件才会被启用，
     * BOOT_COMPLETED 里按开关恢复服务；关掉时系统在开机阶段根本不会拉起这个组件。
     * 国产 ROM 还需用户在系统设置里允许自启动 / 后台运行，设置页有单独引导。不参与同步。
     */
    public static boolean lockBoot() {
        return Prefers.getBoolean(KEY_LOCK_BOOT, false);
    }

    public static void lockBoot(boolean value) {
        Prefers.put(KEY_LOCK_BOOT, value);
    }

    /**
     * 「在锁屏界面显示消息」：仅手机端、默认关。它是「锁屏界面显示语音键」的副选项：
     * 打开后锁屏页上部约 2/3 显示当前频道最近消息（字体略放大），关闭时上半部分只留大字频道选择、
     * 页面最简单。锁屏上会明文显示聊天内容，任何点亮屏幕的人都看得到，属于每台设备各自的隐私取舍，
     * 因此本机独有（isLocalOnlyKey ⑨），绝不参与局域网 / WebDAV / 备份同步。
     */
    public static boolean showLockMessage() {
        return Prefers.getBoolean(KEY_LOCK_SHOW_MESSAGE, false);
    }

    public static void showLockMessage(boolean value) {
        Prefers.put(KEY_LOCK_SHOW_MESSAGE, value);
    }

    /** 锁屏新消息信号的原始 JSON，仅由 ChatLockSignal 读写；格式与语义见该类的说明。
     *  单独留一对读写方法是为了让键仍集中在 ChatConfig，能被 isLocalOnlyKey() 覆盖到。 */
    public static String lockUnreadRaw() {
        return Prefers.getString(KEY_LOCK_UNREAD, "");
    }

    public static void lockUnreadRaw(String value) {
        Prefers.put(KEY_LOCK_UNREAD, value == null ? "" : value);
    }

    /**
     * 「锁屏媒体控制卡片」：仅手机端、默认开。打开后在锁屏通知栏显示一张媒体样式卡片，
     *  显示最后一条消息、上/下切频道、中间大键两段式录音（点一下开始、再点一下结束并后台发送）。
     *  它与「锁屏界面显示语音键」那个全屏页是两条独立的路子：开关独立、入口独立、互不跳转，
     *  只共享数据层（最后一条消息、待查看数、当前频道）。不依赖「自动播放语音消息」总开关，
     *  也不要求常驻服务 / 开机自启 —— 只在录音与发送的那几秒临时拉起前台服务保活。
     *  锁屏上会明文显示最后一条消息，属于每台设备各自的隐私与授权选择，本机独有（isLocalOnlyKey ⑪）。
     */
    public static boolean mediaCard() {
        return Prefers.getBoolean(KEY_MEDIA_CARD, true);
    }

    public static void mediaCard(boolean value) {
        Prefers.put(KEY_MEDIA_CARD, value);
    }

    // ---------- 语音「未播放」状态（本机独有，不参与任何同步） ----------

    /**
     * 未播语音只记「别人发来、本机还没播完」的 id：
     * ① 升级前的老消息与重连补拉的历史都不打标，默认沿用原来的深蓝（已听完），不会一升级满屏变色；
     * ② 自己发的语音不打标，跟微信一样不给自己挂未听提示；
     * ③ 只有播完（MediaPlayer onCompletion）才移除，中途停止 / 下载失败仍保持未播色，提醒接着听；
     * ④ 集合里只装没听过的，通常就几条，最多留 500 条，满了丢最早的。
     * 每台设备各自听没听过，绝不跨设备传播，故归入 isLocalOnlyKey。
     */
    private static synchronized LinkedHashSet<String> voiceUnplayed() {
        if (!voiceUnplayedLoaded) {
            voiceUnplayedLoaded = true;
            try {
                JSONArray a = new JSONArray(Prefers.getString(KEY_VOICE_UNPLAYED, "[]"));
                for (int i = 0; i < a.length(); i++) {
                    String id = a.optString(i, "");
                    if (!id.isEmpty()) VOICE_UNPLAYED.add(id);
                }
            } catch (Exception ignored) {
            }
        }
        return VOICE_UNPLAYED;
    }

    /** 键带上频道：按频道清理时只删该频道的标记，不连累别的频道 */
    private static String voiceKey(String channel, String id) {
        return (channel == null ? "" : channel) + "\u0001" + id;
    }

    public static synchronized boolean isVoiceUnplayed(String channel, String id) {
        return id != null && !id.isEmpty() && voiceUnplayed().contains(voiceKey(channel, id));
    }

    public static synchronized void markVoiceUnplayed(String channel, String id) {
        if (id == null || id.isEmpty()) return;
        LinkedHashSet<String> s = voiceUnplayed();
        if (!s.add(voiceKey(channel, id))) return;
        while (s.size() > MAX_VOICE_UNPLAYED) {
            Iterator<String> it = s.iterator();
            it.next();
            it.remove();
        }
        saveVoiceUnplayed();
    }

    public static synchronized void markVoicePlayed(String channel, String id) {
        if (id == null || id.isEmpty()) return;
        LinkedHashSet<String> s = voiceUnplayed();
        if (!s.remove(voiceKey(channel, id))) {
            // 兜底：个别老消息 / 卡片播放路径拿不到频道名时，按 id 后缀再找一次，
            // 别让气泡永远停在未播色（找不到就说明本来就标成已听，直接返回）。
            String suffix = "\u0001" + id;
            String found = null;
            for (String k : s) if (k.endsWith(suffix)) { found = k; break; }
            if (found == null) return;
            s.remove(found);
        }
        saveVoiceUnplayed();
        ChatEvent.voiceState(id); // 让开着的交流页只重绘这一条气泡
    }

    /** 全部清理：集合清空 = 全部按已听处理，最安全，不会反把已听的标成未听 */
    public static synchronized void clearVoiceUnplayed() {
        voiceUnplayed().clear();
        saveVoiceUnplayed();
    }

    /** 按频道清理：只删这个频道的未播标记，其它频道该提醒的继续提醒 */
    public static synchronized void clearVoiceUnplayed(String channel) {
        String prefix = (channel == null ? "" : channel) + "\u0001";
        Iterator<String> it = voiceUnplayed().iterator();
        boolean changed = false;
        while (it.hasNext()) {
            if (it.next().startsWith(prefix)) { it.remove(); changed = true; }
        }
        if (changed) saveVoiceUnplayed();
    }

    private static void saveVoiceUnplayed() {
        JSONArray a = new JSONArray();
        for (String id : VOICE_UNPLAYED) a.put(id);
        Prefers.put(KEY_VOICE_UNPLAYED, a.toString());
    }

    /**
     * 本机独有的十类键，绝不参与任何跨设备同步（局域网推送 / WebDAV / 本地备份还原）：
     * ① chat_device 设备唯一 ID：每台设备各自生成，同步了会多台共用同一身份（消息归属串号）；
     * ② chat_nick 昵称：每台设备各自显示的名字，同步了会多台顶同一个名字、消息分不清谁发的；
     * ③ chat_unread 首页未读提醒：每台设备各自收到消息、各自查看，同步会互相清掉对方的红点；
     * ④ chat_channel 当前所在频道：每台设备各自的浏览状态（这台手机想待在 A、电视想待在 B）。
     *    曾随全量 Prefers 同步，局域网推送 / 设置分享码 / WebDAV 落地会把云端旧值写回本机，
     *    刚切换的频道被顶回去，重新进入交流页就"不保持最后频道号"（马先生 2026-12-02）。
     *    频道列表 chat_channels 亦不随交流设置推送/分享码带出去（马先生 2026-12-15：只推服务器
     *    地址，频道推送另外做），免得给朋友推一个地址却把整份频道列表交出去。
     * ⑤ chat_input_voice_mode 输入框语音/文字模式：每台设备各自的使用状态，TV 端没有语音按钮、恒为文字。
     *    与 ④ 同理，不传不收，否则手机刚切到语音会被云端旧值或电视的文字模式顶回去（马先生 2026-12-02）。
     * ⑥ chat_lock_voice 锁屏语音键开关：只在手机端有意义，决定本机要不要监听亮屏、要申请哪些本机权限；
     *    TV 端没有该开关也不注册组件，同步过去没有任何作用，反而会让另一台手机/盒子莫名起服务或弹权限。
     * ⑦⑧ chat_lock_foreground / chat_lock_boot 后台常驻服务与开机自动启动：这是每台设备各自的
     *    「愿不愿意让这个辅助功能常驻后台 / 开机自启」的资源与授权选择，同步过去等于替别的设备
     *    擅自开后台服务或注册开机广播，绝不能跨设备传播。
     * ⑨ chat_lock_show_message 锁屏界面显示消息：每台设备各自的隐私选择（锁屏上明文显示聊天内容），
     *    同步过去等于替别的设备擅自把聊天内容暴露到锁屏。
     * ⑩ chat_lock_unread 锁屏新消息信号：纯粹是本机锁屏页的红点/自动切频道状态，跨设备毫无意义，
     *    同步过去还会让另一台设备莫名自动切到别人的新消息频道。
     * ⑪ chat_media_card 锁屏媒体卡片开关：只在手机端存在，决定本机要不要在锁屏上明文显示消息、
     *    要不要按需申请麦克风 / 拉起临时前台服务；同步过去等于替别的设备擅自开一条锁屏入口。
     * ⑫ chat_server_v2 / chat_server_index 服务器迁移标记与测速选中的入口下标：纯粹是本机网络状况
     *    （移动 / 电信 / 联通到三个平替域名的快慢各不相同），同步过去等于把这台设备测出来的
     *    「最快」硬套到另一台网络完全不同的设备上，反而更慢。服务器地址本身 chat_server 仍照常同步。
     * ⑬ chat_sep_volume「滋」间隔提示音音量：手机与 TV 扬声器 / 功放差异大，每台设备各自的听感偏好，
     *    同步过去等于把一台的音量硬套到另一台。
     * ⑭ chat_voice_unplayed 未播语音标记：每台设备各自听没听过，同步过去等于替别的设备擅自把
     *    它还没听的语音标成已听（或反过来），气泡颜色全乱。
     * ⑮ chat_voice_gain 语音消息播放增益：同 ⑬，每台设备扬声器 / 功放不同，音量硬套过去不合适。
     * ⑯ chat_style 交流界面风格：每台设备各自的视觉偏好（且是否跟随系统配色由本机系统决定），
     *    同步过去等于把手机 / 电视的配色硬套到另一台。
     * ⑰ chat_style_follow 跟随系统配色开关：依赖本机系统暗 / 亮模式，同样不参与跨设备同步。
     * ⑱ chat_ui_new 设置页新 / 旧 UI 开关：兼容兜底用，每台设备各自决定，绝不跨设备传播。
     * WebDavData.localOnly、Push.prefers、Backup.restore 据此排除。
     */
    public static boolean isLocalOnlyKey(String key) {
        return KEY_DEVICE.equals(key) || KEY_NICK.equals(key) || KEY_UNREAD.equals(key)
                || KEY_CHANNEL.equals(key) || KEY_INPUT_VOICE_MODE.equals(key)
                || KEY_LOCK_VOICE.equals(key) || KEY_LOCK_FOREGROUND.equals(key)
                || KEY_LOCK_BOOT.equals(key) || KEY_LOCK_SHOW_MESSAGE.equals(key)
                || KEY_LOCK_UNREAD.equals(key) || KEY_MEDIA_CARD.equals(key)
                || KEY_SERVER_MIGRATED.equals(key) || KEY_SERVER_INDEX.equals(key)
                || KEY_SEP_VOLUME.equals(key) || KEY_VOICE_GAIN.equals(key) || KEY_VOICE_UNPLAYED.equals(key)
                || KEY_STYLE.equals(key) || KEY_STYLE_FOLLOW.equals(key) || KEY_UI_NEW.equals(key);
    }

    /**
     * 已废弃且语义反转的键：旧版「全屏播放时自动播放语音」是正向开关（true=全屏自动播），
     * 新版「全屏观影时不自动播放语音」是负向例外（true=全屏不自动播）。同一份 true 会被读成完全相反的行为，
     * 所以旧版同步包 / 设置分享码 / 局域网推送里带进来的旧键一律不收；本机升级迁移单独走
     * migrateNoAutoVoiceFullscreen()，不依赖外部输入。
     */
    /**
     * 不参与 WebDAV 双向同步的键（马先生 2026-12-15 02:27 定调 B，取代 12-04 的「只排三项」）：
     *
     * ① **除 chat_server 之外的所有 chat_ 交流设置**（频道、频道列表、提示音、自动播放语音、
     *    全屏例外、语音辅助开关/模式、全屏静音、消息通知、浮层、角标……）一律不进网盘。
     *    chat_server 按马先生选的 B 口径**恢复参与 WebDAV 同步**（12-04 曾把它排除，现改回）。
     * ② **APP 本身的系统设置（Prefers 里所有非 chat_ 键）整体不参与 WebDAV 同步**。
     *    理由：设备不通用、需要个性化，电视 1 与电视 2 的配置本就不同；若同步具体选项
     *    （播放、解码、弹幕、投屏、AI、音量等）会互相顶掉、产生问题。
     *
     * 但**设置分享码 / 局域网推送仍可推送交流设置（只地址 + 各开关，不带频道）**：那两条走
     * {@link #syncPrefersJson()} 白名单 + {@link #applySyncPrefers(String)} 落地，
     * 不经过本方法。本方法只被 WebDavData.syncExcluded 调用，作用于
     * WebDAV 上传 / 合并 / 覆盖清库 / 整份替换 / applyPrefers 这几处；
     * 本地备份恢复（Backup.restore）用 localOnly 过滤、不调本方法，仍可完整还原本机设置。
     *
     * 注意：这里刻意不放进 isLocalOnlyKey —— 那条会被 applySyncPrefers 用来挡落地，
     * 一旦挡掉，设置分享码和局域网推送就带不过来了。
     *
     * 云端旧包里残留的这些键，在合并 / 覆盖清库 / 整份替换时都不会被写回本机；
     * chat_server 例外，按 B 口径照常合并落地。
     */
    public static boolean isSyncExcludedKey(String key) {
        if (key == null) return true;
        // chat_server 是唯一放行的交流设置（B 口径）
        if (KEY_SERVER.equals(key)) return false;
        // 其余交流设置：全排除
        if (key.startsWith("chat_")) return true;
        // APP 系统设置（Prefers 里所有非 chat_ 键）：整体排除，不随网盘同步
        return true;
    }

    public static boolean isDeprecatedChatKey(String key) {
        return KEY_LEGACY_AUTO_VOICE_FULLSCREEN.equals(key);
    }

    /**
     * 「交流设置」专项同步导出：只推服务器地址 + 各功能开关（马先生 2026-12-15 定）。
     * **不带频道**：
     *  - 不推 KEY_CHANNEL（当前频道），也不推 KEY_CHANNELS（已加入频道列表）——
     *    有时候给朋友推一个地址就够了，不想让对方拿到我所有的频道列表；
     *  - 「频道推送另外做」，本版先不做；麻烦就按只推地址处理。
     *  - 落地侧 applySyncPrefers 也一律拒收这两个键，老版本推来的包带上了也不采纳。
     * 昵称 / 设备 ID / 未读计数 / 输入框语音文字模式 / 锁屏语音键相关六项
     * 都是本机独有，本方法按白名单构建，天生不会带出去。
     * 局域网推送（Push.chat）与「设置分享码」共用这一份；WebDAV 双向同步由
     * isSyncExcludedKey 单独排除（只放行 chat_server），不会走这一份白名单。
     */
    public static String syncPrefersJson() {
        JSONObject object = new JSONObject();
        try {
            object.put(KEY_SERVER, server());
            object.put(KEY_OVERLAY, overlayOnPlay());
            object.put(KEY_NOTIFY, notifyOnPlay());
            object.put(KEY_AUTO_PLAY_VOICE, autoPlayVoice());
            object.put(KEY_NO_AUTO_VOICE_FULLSCREEN, noAutoVoiceFullscreen());
            object.put(KEY_VOICE_ASSIST, voiceAssist());
            object.put(KEY_VOICE_ASSIST_MODE, voiceAssistMode());
            object.put(KEY_TONE, msgTone());
            object.put(KEY_TONE_KIND, tone());
            object.put(KEY_MUTE_FULLSCREEN, muteFullscreen());
            object.put(KEY_BADGE, badgeEnabled());
        } catch (Exception ignored) {
        }
        return object.toString();
    }

    /**
     * 「交流设置」专项同步落地：只认 chat_ 前缀、且非本机独有的键，按原始类型写回。
     * 哪怕对端是老版本、或分享码里被人塞了 chat_nick，也一律不收，保证昵称永远留在本机。
     * 频道（chat_channel / chat_channels）一律不落地：交流设置只推服务器地址，
     * 频道推送另外做（马先生 2026-12-15）。网盘双向同步 WebDAV 侧按定调 B 由
     * isSyncExcludedKey 单独排除（chat_server 除外）；这份白名单是推送/分享码专用，两套不混。
     * chat_input_voice_mode 属本机独有，即使对方版本较老、把该键塞进分享码也一律不收。
     */
    public static void applySyncPrefers(String json) {
        if (json == null || json.isEmpty()) return;
        try {
            JSONObject object = new JSONObject(json);
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key == null || !key.startsWith("chat_")) continue;
                if (isDeprecatedChatKey(key)) continue; // 旧版反向语义的键，一律不收
                // 频道一律不随「交流设置」落地（马先生 2026-12-15）：只推服务器地址，
                // 频道推送另外做。老版本推送包 / 分享码里若还带着这两个键也拒收，
                // 免得对方拿到（或本机被覆盖成）整份已加入频道列表。
                if (KEY_CHANNEL.equals(key) || KEY_CHANNELS.equals(key)) continue;
                Object value = object.get(key);
                if (!(value instanceof String || value instanceof Boolean || value instanceof Number)) continue;
                if (KEY_SERVER.equals(key)) {
                    // 同步 / 分享码带进来的服务器地址同样要归一化：老版可能带 http:// 前缀，
                    // 也可能被贴成 https://https://…，直接 put 会把脏值带进本机再拼一层协议。
                    String fixed = normalizeServer(value.toString());
                    if (!fixed.isEmpty()) server(fixed);
                    continue;
                }
                if (isLocalOnlyKey(key)) continue;
                if (!isToneKind(key, value) || !isStyleKey(key, value)) continue; // 未知提示音 / 风格值不落地
                Prefers.put(key, value);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- 服务器地址：录入校验、协议归一化、同批主域平替、启动测速择优 ----------

    /**
     * 剥掉用户贴进来的协议头与路径，只留 host[:port]。
     * 循环剥离是关键：用户可能粘了 https://https://jl.169876.us.kg 这种重复协议头，
     * 只剥一次会剩下 https:// 被当成路径切断，得到脏值。
     */
    private static String stripScheme(String s) {
        if (s == null) return "";
        String v = s.trim();
        boolean again = true;
        while (again) {
            again = false;
            String low = v.toLowerCase(Locale.ROOT);
            for (String p : new String[]{"https://", "http://", "wss://", "ws://"}) {
                if (low.startsWith(p)) { v = v.substring(p.length()); again = true; break; }
            }
        }
        int cut = v.indexOf('/');
        if (cut >= 0) v = v.substring(0, cut);
        return v.trim();
    }

    /** 裸 IP[:端口]（老直连走明文 http/ws）；域名一律 https/wss */
    private static boolean isIpHost(String host) {
        String h = host.contains(":") ? host.substring(0, host.indexOf(':')) : host;
        return h.matches("[0-9.]+");
    }

    private static boolean isLegacyHost(String host) {
        return host != null && (host.equals(LEGACY_HOST) || host.startsWith(LEGACY_HOST + ":"));
    }

    /**
     * 录入校验 + 归一化：返回可直接落盘 / 回填输入框的完整地址（带协议），非法返回 ""。
     * 协议完全按用户填写自动处理：写了 https:// 或 wss:// → https；写了 http:// 或 ws:// → http；
     * 什么都没写 → 域名默认 https、裸 IP 默认 http（兼容老直连）。
     * 无论用户贴了几层协议、带了 /ws 还是 /health，结果都只有一层协议，绝不会出现 https://https://…
     */
    public static String normalizeServer(String raw) {
        if (raw == null) return "";
        String v = raw.trim();
        if (v.isEmpty()) return "";
        String host = stripScheme(v);
        // 连字符放在字符类末尾是字面量，不必写 \-（Java 字符串里 \- 是非法转义，会直接编译不过）
        if (host.isEmpty() || !host.matches("[0-9A-Za-z.:-]+")) return "";
        String low = v.toLowerCase(Locale.ROOT);
        boolean secure;
        if (low.startsWith("https://") || low.startsWith("wss://")) secure = true;
        else if (low.startsWith("http://") || low.startsWith("ws://")) secure = false;
        else secure = !isIpHost(host);
        return (secure ? "https://" : "http://") + host;
    }

    private static String domainOf(String host) {
        if (host == null) return null;
        String low = host.toLowerCase(Locale.ROOT);
        for (String d : SERVER_DOMAINS) if (low.contains(d)) return d;
        return null;
    }

    /** 是否属于同一批平替服务域名（供启动测速筛掉旧直连 IP，它只作连接兜底不参与择优） */
    public static boolean isServiceDomain(String base) {
        return domainOf(stripScheme(base)) != null;
    }

    /**
     * 同一批主域的候选入口：用户填的原值优先，另外两个主域平替（保留 jl. 子域与协议），
     * 最后兜旧直连。参考 ShortcutConfig.expand 的「原值优先 + 另外两个主域」口径。
     * 用户自建服务器（不含这三个主域）就只有它自己一个候选，绝不把流量导到别处。
     */
    public static List<String> serverCandidates() {
        String base = normalizeServer(server());
        // 交流地址为空（默认安装、没录快捷码）= 交流模块没启用：不给任何候选，别悄悄连默认服务器
        if (base.isEmpty()) return new ArrayList<>();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        out.add(base);
        String host = stripScheme(base);
        String scheme = base.substring(0, base.indexOf("://") + 3);
        String domain = domainOf(host);
        if (domain != null) {
            for (String alt : SERVER_DOMAINS) {
                if (alt.equals(domain)) continue;
                out.add(scheme + host.replace(domain, alt));
            }
        }
        if (domain != null || isLegacyHost(host)) out.add(LEGACY_SERVER);
        return new ArrayList<>(out);
    }

    /** 当前生效入口（测速择优选中的下标，落盘记住）；wsUrl 与 httpBase 共用，保证 WS 和附件走同一台 */
    private static String activeBase() {
        List<String> c = serverCandidates();
        // 交流地址为空（默认安装、没录快捷码，或被同步/清库清空）= 交流模块没启用：
        // 返回空串，别在空列表上 get(0) —— 那会在 HomeActivity.onResume 抛
        // IndexOutOfBoundsException 被 CrashGuard 吞掉，表现就是「更新后开机黑屏，连 M 动画都不显示」
        // （马先生 2026-12-15 手机装 TV 版反馈，网盘 crash_5.6.219 15 份同一栈）。
        // wsUrl() 会把空串转成 ""，connect() 有 target.isEmpty() 早退，链路本来就容得下。
        if (c.isEmpty()) return "";
        int i = Prefers.getInt(KEY_SERVER_INDEX, 0);
        if (i < 0 || i >= c.size()) i = 0;
        return c.get(i);
    }

    /** 启动测速挑中的最快入口，落盘；随后由 ChatServerProbe 触发一次 settings 检查以切过去 */
    public static void useServer(int index) {
        List<String> c = serverCandidates();
        if (index < 0 || index >= c.size()) return;
        Prefers.put(KEY_SERVER_INDEX, index);
    }

    public static int serverIndex() {
        return Prefers.getInt(KEY_SERVER_INDEX, 0);
    }

    /** 连续连不上时切到下一个入口，返回切换后的地址便于打日志；自定义单地址时等于不动 */
    public static String rotateServer() {
        List<String> c = serverCandidates();
        if (c.size() <= 1) return c.isEmpty() ? "" : c.get(0);
        int next = (serverIndex() + 1) % c.size();
        Prefers.put(KEY_SERVER_INDEX, next);
        return c.get(next);
    }

    /**
     * 明文兜底入口（旧直连 http://43.165.3.81:50007）在候选里的下标；没有返回 -1。
     * 给「设备不信任 WSS 证书链」时直接切过去用，别依赖固定下标（候选会随自定义地址变化）。
     */
    public static int legacyServerIndex() {
        List<String> c = serverCandidates();
        for (int i = 0; i < c.size(); i++) if (c.get(i).startsWith("http://")) return i;
        return -1;
    }

    public static String wsUrl() {
        String base = activeBase();
        if (base.startsWith("https://")) return "wss://" + base.substring(8) + "/ws";
        if (base.startsWith("http://")) return "ws://" + base.substring(7) + "/ws";
        return "";
    }

    /** 附件上传 / 下载的基址：已是完整一层协议的地址，不会再拼出 https://https://… */
    public static String httpBase() {
        return activeBase();
    }
}
