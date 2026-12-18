package com.fongmi.android.tv.utils;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.setting.AiSetting;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 智能搜索：把用户的大白话翻译成「找片指令」（马先生 2026-10-17 定的需求）。
 *
 * 模型只做意图识别，不做聊天——输出只能是规定格式的 JSON，App 按 JSON 里的字段走搜索，
 * 模型的自由文本一个字都不会上屏。三道闸：
 *   1. 进门前 AiGuard 过一遍，碰线的问句本地直接拒答，一个字节都不发出去；
 *   2. system prompt 写死「只处理影视找片，其余拒答」；
 *   3. 回来的 JSON 逐字段校验（长度、数量、数值范围、再过一遍 AiGuard），不合规就当没问。
 *
 * 意图五种：
 *   keyword  给了明确片名/题材关键词 → 直接全站搜；
 *   actor    点名演员/导演 → 走 TMDB 拉他的作品表；
 *   similar  「类似《X》这种」→ 模型给同类题材词 + 提名相似作品，逐部回 App 里搜；
 *   discover 「今年新出的/评分高的推荐」→ 走 TMDB 按类型/年份/评分筛选（真实数据，不靠模型记忆）；
 *   refused  与影视无关的请求 → 固定文案拒答。
 *
 * 跟 AiJudge 一样的定位：可有可无。断网、超时、模型说胡话，一律回调 ERROR，调用方提示一句就完事，
 * 绝不影响正常的关键词搜索。同一句话 24 小时内走本地缓存，不重复烧 token。
 */
public class AiSearch {

    /**
     * 推荐清单上限 20 条（马先生 2026-12-18）：10 条是**给模型的产出要求**，不是显示门槛。
     * 别的模型常给 5 部就收工，这里要求尽量给满 10 部、可到 20 部，往丰富了出；
     * 真只有 3 部就列 3 部，绝不因为不够 10 条就显示空；给 15/20 条就全出，不截成 10 条。
     */
    static final int MAX_PICKS = 20;

    // 2026-11-24 马先生定：参照豆包网页版的对话方式——像影视顾问先听懂用户想看什么（人群/情绪/题材/形态），
    // 再给符合的真实片单，别把「适合老人看的漫剧」这类描述性推荐误判成 discover 走 TMDB 热度榜（结果端出《黑镜》）。
    // 问法是对话式的，但回复仍要落成下面这个 JSON，App 才能把片名变成可点、可去片库验货的搜索卡片；
    // picks 的 note 就相当于豆包每部片后面那段理由。
    private static final String SYSTEM = "你是陪用户在电视上找片看的影视顾问，熟悉中外影视，尤其懂国内的短剧和 AI 漫剧。"
            + "用户会用很口语的话讲他想看什么，你先像朋友聊天那样在心里想清楚他到底想要什么样的片子，再翻译成下面这条找片指令。"
            + "只允许处理与电影、电视剧、短剧、漫剧、动画、综艺等影视作品相关的找片或推荐请求；"
            + "其它任何请求（写作、翻译、总结、闲聊、知识问答等）一律拒答。"
            + "只输出 JSON，不要任何解释：\n"
            + "{\"type\":\"keyword|actor|similar|discover|refused\",\"summary\":\"一句话复述理解到的需求，16字以内\","
            + "\"keywords\":[\"直接可搜的关键词\"],\"actor\":\"演员或导演姓名\",\"similar\":[\"用户提到的参照作品名\"],"
            + "\"tags\":[\"同类题材关键词\"],\"picks\":[{\"title\":\"片名\",\"note\":\"推荐理由\"}],"
            + "\"titles\":[],\"notes\":[],"
            + "\"reason\":\"一句话说明这批推荐的共同点，40字以内\",\"form\":\"漫剧|动态漫|动画|真人剧|电影|未知\","
            + "\"genre\":\"类型\","
            + "\"year_min\":0,\"min_rating\":0,\"media\":\"movie|tv|both\"}\n"
            + "规则：\n"
            + "1. 点名了具体片名、或拿一个词直接去搜 → keyword，keywords 给 1~5 个最可能搜到的写法/别名（第一个是主关键词），"
            + "并且照样在 picks 里把你拿得准的片名/别名/副标题都列出来（有几部列几部，可到 20 部），"
            + "让用户自己挑，不要替他断定搜哪个词。"
            + "注意：只是描述想看什么样的人群/情绪/题材/形态（如「适合老人」「温馨」「漫剧」）而不是指名要搜某部，别判 keyword，按规则 3。\n"
            + "点名了某部作品又带「最新/最新一季/最近更新/第几季/第几部/下一部/更新到第几集/续集」这类说法的，"
            + "一律算 keyword：把季数或部数写进关键词（例如「持械入宋最新」→「持械入宋 第十一季」），"
            + "并把站里常见的几种写法都列出来（中文数字、阿拉伯数字、带不带空格、带不带冒号），第一个写你最拿得准的那个；"
            + "**「最新」「最近」「更新」这类词绝不能留在关键词里**——站里没有叫「最新」的片子，那样搜必定空。\n"
            + "2. 点名演员或导演，要找他/她的作品 → actor。\n"
            + "3. similar —— 两类请求都走这条，都要给片单："
            + "①「类似/像《X》这种」，similar 填参照作品名；"
            + "② 没点名具体作品、但对想看的内容有具体描述的推荐，例如「适合70岁老人看的AI漫剧」「温馨治愈的家庭剧」「怀旧年代的亲情漫剧」「不血腥不虐心的」。"
            + "这类描述性推荐是重点，别判成 discover。\n"
            + "先按用户说的想清楚：人群（老人/孩子/情侣）、情绪（温暖/治愈/怀旧/轻松）、题材（亲情/孝道/年代）、形态（AI漫剧/动态漫=漫剧，动漫/动画=动画，真人剧，电影）。"
            + "form 填它的形态（AI漫剧/动态漫/沙雕漫填「漫剧」，动漫/动画/卡通填「动画」，真人出演的剧填「真人剧」，电影填「电影」，拿不准填「未知」）；"
            + "tags 填 3~5 个同类题材词（形态词要保留）；"
            + "picks 是唯一的推荐清单，**尽量给满 10 部、能到 20 部更好**（别像别的模型那样给 5 部就收工），"
            + "往丰富了搜、往丰富了列，每项一个对象："
            + "title 填片名，note 填 20~45 字中文推荐理由，照着用户那句话说清这部为什么合适"
            + "（如「年代乡土温情、善良小人物苦尽甘来，画风柔和，适合老人」），不要复述片名、不要写序号或「推荐」二字、不要编造具体剧情细节；"
            + "用户要漫剧就只推 AI 漫剧，不许跨形态推真人剧，也不许把电影、综艺、解说混进来；"
            + "没把握的不要列，绝不编造不存在的作品。**每部都必须写 note**，片名和理由放进同一个对象里。\n"
            + "titles 和 notes 是给老版本用的兼容字段，填了 picks 就一律留空数组，不要重复填；"
            + "只有完全给不出 picks 时才改用这两个数组，且必须一一对应、条数相同。\n"
            + "reason 用一句话概括这批片子的共同特征（如「怀旧年代、亲情孝道、结局温暖、不血腥不虐心」），不要写成推荐语或客套话。\n"
            + "4. discover —— 只有纯客观条件、对用户想看的内容没有任何具体描述的泛筛选才用（「今年新出的」「评分高的」「最近热门的」），"
            + "这类也照样在 picks 里尽量给满 10 部、可到 20 部的片名和理由。"
            + "genre 填类型（动作/喜剧/爱情/科幻/奇幻/悬疑/恐怖/惊悚/动画/犯罪/战争/历史/家庭/古装/剧情等），"
            + "year_min 按今天日期折算（今年就填今年的年份，近几年就往前推），有评分要求就填 min_rating（比如「评分高」填 7），"
            + "media：电影=movie，剧集/短剧/漫剧=tv，没说=both。"
            + "只要用户对人群/情绪/题材/形态有任何具体描述（哪怕只说了「适合老人」或「漫剧」），就别判 discover，按规则 3 给 picks——"
            + "我们的片库是国内短剧/漫剧，按热度榜筛出来的是欧美剧，对不上用户的需求。"
            + "点名了具体作品（哪怕带「最新」「第几季」）按规则 1 判 keyword。\n"
            + "5. 与影视找片无关 → refused，其它字段留空。\n"
            + "6. summary 始终用中文，拿不准就填用户原话的缩写。";

    /**
     * 同一句话多久内不再重复问。
     * 2026-10-24 从 24 小时缩到 6 小时：模型提名的片名要拿去站里验货，站里有没有是会变的，
     * 记一整天的话，早上问出一坨搜不到的，晚上还是那一坨。
     */
    private static final long TTL = 6 * 60 * 60 * 1000L;
    private static final int MEMO_LIMIT = 200;

    private static final ConcurrentHashMap<String, Entry> MEMO = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> ASKING = new ConcurrentHashMap<>();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);

    private static volatile boolean loaded;

    public interface Callback {

        void onResult(Plan plan);
    }

    /** 一条找片指令：type 决定走哪条路，其余字段按 type 取用 */
    public static class Plan {

        public static final int ERROR = -1;   // 没问成（断网/超时/模型说胡话），不是拒答
        public static final int REFUSED = 0;  // 与影视无关，拒答
        public static final int KEYWORD = 1;
        public static final int ACTOR = 2;
        public static final int SIMILAR = 3;
        public static final int DISCOVER = 4;

        public int type = ERROR;
        public String summary = "";
        public List<String> keywords = new ArrayList<>();
        public String actor = "";
        public List<String> similar = new ArrayList<>();
        public List<String> tags = new ArrayList<>();
        public List<String> titles = new ArrayList<>();
        /** 与 titles 一一对应的推荐理由，片名下面那行小字（马先生 2026-11-08：要能看出为什么推这部） */
        public List<String> notes = new ArrayList<>();
        /** 这批推荐的共同点，显示在列表上方 */
        public String reason = "";
        /** 作品的形态（漫剧/动画/真人剧/电影/未知），similar 用它卡提名，不许跨形态乱推 */
        public String form = "";
        public String genre = "";
        public int yearMin;
        public double minRating;
        public String media = "both";

        static Plan error() {
            return new Plan();
        }

        static Plan refused() {
            Plan plan = new Plan();
            plan.type = REFUSED;
            return plan;
        }
    }

    /** 已经问过并有结论的，直接给；没问过返回 null */
    public static Plan peek(String question) {
        if (!AiSetting.ready()) return null; // 铁律：开关没开，缓存里的模型答案一律不翻
        if (TextUtils.isEmpty(question) || AiGuard.blocked(question)) return null;
        load();
        Entry entry = MEMO.get(key(question));
        if (entry == null) return null;
        if (System.currentTimeMillis() - entry.at > TTL) return null;
        return entry.plan;
    }

    /**
     * 忘掉这一句的答案：验货下来一条都站里没有的时候，别让它继续躺在缓存里占着位置
     * （2026-10-24 马先生：搜出来的结果很差劲，还一整天都是那一坨）。
     */
    public static void drop(String question) {
        String key = key(question);
        if (key.isEmpty()) return;
        MEMO.remove(key);
    }

    /**
     * 问一句「这话想找什么片」。任何异常都回调 ERROR，调用方提示一句就完事。
     * 同一句话正在问的时候重复调用，直接回调 ERROR，别重复烧请求。
     */
    public static void ask(String question, Callback callback) {
        String key = key(question);
        if (key.isEmpty()) {
            reply(callback, Plan.error());
            return;
        }
        // 铁律：涉黄赌毒等违法关键词一律不送模型。
        // 搜索框能写 512 个字了，一句话里夹了个把违禁词不代表他要找那种片子：
        // 抠掉违禁词、把剩下的句子理顺再发（2026-10-24 马先生定的）；整句都是违禁词才本地拒答。
        if (AiGuard.blocked(key)) {
            String clean = AiGuard.scrub(key);
            if (clean.length() < 2) {
                DebugLog.d("AiSearch", "整句都是违禁词，本地拒答不外发");
                reply(callback, Plan.refused());
                return;
            }
            DebugLog.d("AiSearch", "已抠掉违禁词，改用：" + clean);
            key = key(clean);
        }
        // 铁律（2026-10-24 马先生重申）：开关没开，任何数据都不走大模型——
        // 连上次问出来的缓存也不许翻出来用，那也是模型给的答案。
        if (!AiSetting.ready()) {
            reply(callback, Plan.error());
            return;
        }
        load();
        Plan hit = peek(key);
        if (hit != null) {
            reply(callback, hit);
            return;
        }
        final String safe = key; // 发给模型的那句（可能已经抠过违禁词），进 lambda 得是最终的
        if (ASKING.putIfAbsent(safe, Boolean.TRUE) != null) {
            reply(callback, Plan.error());
            return;
        }
        POOL.execute(() -> {
            Plan plan = null; // null＝没问到（断网、超时、报错），不缓存，下次还能再问
            try {
                plan = request(safe);
            } catch (Throwable e) {
                DebugLog.d("AiSearch", "智能搜索模型不可用：" + e);
            }
            ASKING.remove(safe);
            if (plan != null) {
                if (MEMO.size() > MEMO_LIMIT) MEMO.clear();
                MEMO.put(safe, new Entry(plan));
                save();
            }
            Plan result = plan == null ? Plan.error() : plan;
            App.post(() -> reply(callback, result));
        });
    }

    private static void reply(Callback callback, Plan plan) {
        try {
            if (callback != null) callback.onResult(plan);
        } catch (Throwable ignored) {
        }
    }

    private static Plan request(String question) throws Exception {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());

        // 2026-11-24：像豆包那样用对话口吻提问——把用户那句当"随口说的需求"，让他先想清楚想看什么样的，
        // 再按规则落成 JSON。用户原话原样带上，点名片名/季数那几类识别不受影响。
        // 模型链统一从 AiChat 走：豆包优先（限额省钱），千问兜底（按量计费总有答）
        String content = AiChat.chatForSearch(SYSTEM, "今天是" + today + "。用户想找片看，跟我说：" + question
                + "\n先想想他到底想看什么样的，再按规则给出找片指令 JSON。");
        DebugLog.d("AiSearch", "「" + question + "」→ " + content);
        return parse(content);
    }

    /**
     * 模型吐的 JSON 逐字段过闸：类型不认识的当没问，字符串限长+过 AiGuard，数值限范围。
     * 模型只能填字段，填出格的全丢掉。
     */
    static Plan parse(String content) {
        if (content == null) return null;
        String text = content.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JSONObject json = new JSONObject(text.substring(start, end + 1));
            Plan plan = new Plan();
            switch (json.optString("type")) {
                case "refused":
                    return Plan.refused();
                case "keyword":
                    plan.type = Plan.KEYWORD;
                    break;
                case "actor":
                    plan.type = Plan.ACTOR;
                    break;
                case "similar":
                    plan.type = Plan.SIMILAR;
                    break;
                case "discover":
                    plan.type = Plan.DISCOVER;
                    break;
                default:
                    return null; // 模型说了听不懂的话，就当没问
            }
            plan.summary = clean(json.optString("summary"), 24);
            // 12-19 实测：放宽到 MAX_PICKS 后千问一口气给「持械入宋 第一季」…「第十九季」20 个写法，
            // 摆进候选单全是同一个剧名的季数排列。写法/别名只留少量最可能搜到的，别拿它凑数。
            plan.keywords = cleanList(json.optJSONArray("keywords"), 5, 24);
            plan.actor = clean(json.optString("actor"), 24);
            plan.similar = cleanList(json.optJSONArray("similar"), 4, 30);
            plan.tags = cleanList(json.optJSONArray("tags"), 5, 12);
            parsePicks(json, plan);
            plan.reason = clean(json.optString("reason"), 60);
            plan.form = clean(json.optString("form"), 8);
            plan.genre = clean(json.optString("genre"), 8);
            int year = json.optInt("year_min", 0);
            plan.yearMin = year >= 1950 && year <= 2100 ? year : 0; // 离谱的年份（0、99999）就当没限定
            plan.minRating = Math.min(Math.max(json.optDouble("min_rating", 0), 0), 9.5);
            String media = json.optString("media");
            plan.media = "movie".equals(media) || "tv".equals(media) ? media : "both";
            // 掏空了等于没理解：keyword 没关键词、actor 没人名，都当没问
            if (plan.type == Plan.KEYWORD && plan.keywords.isEmpty()) return null;
            if (plan.type == Plan.ACTOR && plan.actor.isEmpty()) return null;
            if (plan.type == Plan.SIMILAR && plan.tags.isEmpty() && plan.titles.isEmpty()) return null;
            return plan;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 推荐清单优先读 picks 对象数组：片名和它那句理由绑在同一个对象里，绝不会串位。
     * 模型偶尔按老格式给 titles + notes 两个数组（或读老缓存）时走兼容分支，
     * 被闸掉的那条留空串占位，保证下标仍然一一对齐。
     */
    private static void parsePicks(JSONObject json, Plan plan) {
        JSONArray picks = json.optJSONArray("picks");
        if (picks != null) {
            for (int i = 0; i < picks.length() && plan.titles.size() < MAX_PICKS; i++) {
                JSONObject item = picks.optJSONObject(i);
                if (item == null) continue;
                String title = clean(item.optString("title"), 30);
                if (!validTitle(title, plan.titles)) continue;
                plan.titles.add(title);
                plan.notes.add(clean(item.optString("note"), 60));
            }
        }
        if (!plan.titles.isEmpty()) return;
        // 旧格式：titles / notes 两个数组按位配对。必须逐项一起读，
        // 不能先 cleanList 过滤 titles 再按下标读 notes —— 被闸掉的那条会把后面的理由串到别的片名下。
        JSONArray titles = json.optJSONArray("titles");
        JSONArray notes = json.optJSONArray("notes");
        if (titles == null) return;
        for (int i = 0; i < titles.length() && plan.titles.size() < MAX_PICKS; i++) {
            String title = clean(titles.optString(i, ""), 30);
            if (!validTitle(title, plan.titles)) continue;
            plan.titles.add(title);
            plan.notes.add(notes == null ? "" : clean(notes.optString(i, ""), 60));
        }
    }

    /** 片名够长、不重复、也不是提示词里的示例占位（模型偶尔会照抄模板里的「片名」二字） */
    private static boolean validTitle(String title, List<String> picked) {
        if (title.length() < 2 || picked.contains(title)) return false;
        return !title.equals("片名") && !title.equals("作品名") && !title.equals("剧名")
                && !title.contains("兼容字段") && !title.contains("用了picks");
    }

    private static String clean(String text, int max) {
        if (text == null) return "";
        String value = text.trim().replaceAll("\\s+", " ");
        if (value.length() > max) value = value.substring(0, max);
        return AiGuard.blocked(value) ? "" : value;
    }

    private static List<String> cleanList(JSONArray array, int size, int max) {
        List<String> list = new ArrayList<>();
        if (array == null) return list;
        for (int i = 0; i < array.length() && list.size() < size; i++) {
            String value = clean(array.optString(i, ""), max);
            if (value.length() < 2 || list.contains(value)) continue;
            list.add(value);
        }
        return list;
    }

    private static String key(String question) {
        return question == null ? "" : question.trim().replaceAll("\\s+", " ");
    }

    private static class Entry {

        private final long at;
        private final Plan plan;

        Entry(Plan plan) {
            this(System.currentTimeMillis(), plan);
        }

        Entry(long at, Plan plan) {
            this.at = at;
            this.plan = plan;
        }
    }

    private static void load() {
        if (loaded) return;
        synchronized (AiSearch.class) {
            if (loaded) return;
            try {
                File file = file();
                if (file.exists()) {
                    byte[] data = new byte[(int) file.length()];
                    try (FileInputStream in = new FileInputStream(file)) {
                        int read = in.read(data);
                        JSONObject json = new JSONObject(new String(data, 0, Math.max(read, 0), StandardCharsets.UTF_8));
                        for (java.util.Iterator<String> it = json.keys(); it.hasNext(); ) {
                            String key = it.next();
                            JSONObject item = new JSONObject(json.optString(key));
                            long at = item.optLong("at", 0);
                            if (System.currentTimeMillis() - at > TTL) continue; // 过期的别再捡回来，不然重启一次就续命一天
                            Plan plan = parse(item.toString());
                            if (plan != null) MEMO.put(key, new Entry(at, plan));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            loaded = true;
        }
    }

    private static synchronized void save() {
        try {
            JSONObject json = new JSONObject();
            for (java.util.Map.Entry<String, Entry> entry : MEMO.entrySet()) {
                Plan plan = entry.getValue().plan;
                JSONObject item = new JSONObject();
                item.put("at", entry.getValue().at); // 问的时间一并存上，重启后 24 小时照样算数
                item.put("type", nameOf(plan.type));
                item.put("summary", plan.summary);
                item.put("keywords", new JSONArray(plan.keywords));
                item.put("actor", plan.actor);
                item.put("similar", new JSONArray(plan.similar));
                item.put("tags", new JSONArray(plan.tags));
                item.put("titles", new JSONArray(plan.titles));
                item.put("notes", new JSONArray(plan.notes));
                item.put("reason", plan.reason);
                item.put("form", plan.form);
                item.put("genre", plan.genre);
                item.put("year_min", plan.yearMin);
                item.put("min_rating", plan.minRating);
                item.put("media", plan.media);
                json.put(entry.getKey(), item.toString());
            }
            try (FileOutputStream out = new FileOutputStream(file())) {
                out.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String nameOf(int type) {
        switch (type) {
            case Plan.REFUSED: return "refused";
            case Plan.KEYWORD: return "keyword";
            case Plan.ACTOR: return "actor";
            case Plan.SIMILAR: return "similar";
            case Plan.DISCOVER: return "discover";
            default: return "";
        }
    }

    private static File file() {
        // 2026-11-24：问法改成对话式（描述性推荐走模型片单、不走 TMDB 热度榜），旧答案必须作废——
        // 否则「适合老人看的AI漫剧」这类已经问过的句子 6 小时内还命中旧缓存，出的还是《黑镜》。换文件名让旧的读不回来。
        return new File(App.get().getFilesDir(), "ai_search_v2.json");
    }
}
