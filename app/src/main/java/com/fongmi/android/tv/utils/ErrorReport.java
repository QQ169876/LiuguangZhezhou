package com.fongmi.android.tv.utils;

import android.content.Context;
import android.os.Build;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.BuildConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 运行报错自动采集（马先生 2026-12-04，所有客户端 / 所有 flavor 共用）。
 *
 * 背景：以前「APP 运行报错但没崩」的日志只走 DebugLog.d()，而调试模式默认关、
 * 且只在开启当天有效，普通设备用户手机上一条都留不下来；网盘上能收到的只有
 * 未捕获异常（CrashGuard 落盘）和自家人手动开调试模式传的流水账。
 * 设备品牌 / 系统版本一多（小米不报错、VIVO / 华为报错），光靠这两种根本看不出来。
 *
 * 所以这里单独开一条**不依赖调试开关**的通道：
 *   ① DebugLog.d() 每次调用都会把 msg 交给 record() 过一遍；命中错误特征才留下，
 *      正常流程日志（心跳、生命周期、跳过播放之类）一律不记，避免把网盘刷满。
 *      现有 380 处调用点一行都不用改，以后新加的日志也自动覆盖。
 *   ② 明确排除「点播源远程 jar 报错」：那些是服务端下发的第三方 spider jar 自己抛的，
 *      我们改不了、量又大，用户明确说不要（CrashGuard 的 swallow:main / swallow:thread 同款）。
 *   ③ 按小时一个文件，同小时内所有错误追加在同一份里，避免一次报错一份文件；
 *      文件头写全设备指纹（品牌 / 型号 / Android 版本 / ROM / 鸿蒙 / ABI / flavor），
 *      文件名也带品牌和系统版本，网盘上一眼就能按品牌分组，方便针对某品牌单独优化。
 *   ④ 落盘后延迟合并触发一次上传，也搭 CrashReporter.tick() 页面恢复的车；
 *      上传走同一个 WebDAV 错误日志目录，成功不删本地（要继续追加），按长度变化覆盖重传。
 *   ⑤ 本地与云端都只留 3 天，沿用 CrashReporter 的清理口径。
 *
 * 隐私：只收系统诊断文本，单行、限长；不收聊天正文、昵称、频道名、附件内容。
 * 任何一步失败都静默——采集功能自己绝不能把 APP 带崩。
 */
public final class ErrorReport {

    private static final String DIR = "errors";
    private static final long MAX_FILE = 256 * 1024L;      // 单份小时文件上限，防止异常循环刷爆存储
    private static final long KEEP = 3 * 24 * 60 * 60 * 1000L;
    private static final long UPLOAD_DELAY = 8000L;        // 8 秒内多条错误合并成一次上传
    private static final long DEDUP_WINDOW = 10 * 60 * 1000L; // 同一条报错 10 分钟内只记一次，防刷屏
    private static final long FORCE_UPLOAD_AFTER = 60 * 1000L; // 持续报错时最多拖 60 秒也必须传一次
    /** 进程内去重表：规范化后的报错签名 -> 上次落盘时间 */
    private static final ConcurrentMap<String, Long> SEEN = new ConcurrentHashMap<>();
    private static volatile long firstPendingAt;
    private static final SimpleDateFormat STAMP = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private static final SimpleDateFormat HOUR = new SimpleDateFormat("yyyyMMdd-HH", Locale.US);

    /** 命中即视为「运行报错」。都是明确的失败/异常用词，正常分支日志不含这些。 */
    private static final String[] ERROR_WORDS = {
            "失败", "异常", "错误", "超时", "拒绝", "拦截", "崩溃", "不通", "未生效", "报错",
            "Exception", "Error", "failed", "timeout", "refused", "denied", "crash", "Throwable"
    };

    /**
     * 点播源远程 jar / 蜘蛛 jar 的报错，明确不收。
     * 注意别写「swallow:main」这种子串：自家代码被兜住时 tag 是 swallow:main-app，
     * 那个恰恰是我们要收集的 APP 自身报错，不能被误伤；第三方标记在 record() 里精确判断。
     */
    private static final String[] JAR_WORDS = {
            "com.github.catvod.spider", "JarLoader", "csp_", ";md5;", "DexClassLoader",
            "mergeguard", "ftyguard", "spider jar", "Drop main", "Drop thread"
    };

    private static final Runnable UPLOAD = () -> {
        try {
            com.fongmi.android.tv.utils.CrashReporter.flush();
        } catch (Throwable ignored) {
        }
    };

    private ErrorReport() {
    }

    /**
     * DebugLog.d() / DebugLog.e() 的统一入口：只做字符串判断，命中才丢后台落盘，
     * 不碰 IO、不碰网络，热路径上几乎零开销。
     */
    public static void record(String tag, String msg) {
        try {
            if (tag == null || msg == null || msg.isEmpty()) return;
            // 崩溃（含被 CrashGuard 兜住的）走 crash_*.txt 独立链路，已有自动上传，
            // 这里不重复采集，否则同一次崩溃在网盘上出现两份、巡检统计会翻倍。
            if ("Crash".equals(tag)) return;
            if (isJar(msg)) return;
            if (!isError(msg)) return;
            submit(tag, msg);
        } catch (Throwable ignored) {
        }
    }

    /** 显式报错入口：新代码里明确知道「这就是个错误」时用，不靠关键词猜。 */
    public static void report(String tag, String msg) {
        try {
            if (tag == null || msg == null || msg.isEmpty()) return;
            if (isJar(msg)) return;
            submit(tag, msg);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 去重放在提交任务之前：报错风暴（重连失败、同步冷却失败）时不能把成百上千个
     * 重复任务塞进 5 线程的固定池，否则会拖住别的后台活儿。同一签名 10 分钟只留一份。
     */
    private static void submit(String tag, String msg) {
        long now = System.currentTimeMillis();
        String sig = tag + "|" + normalize(msg);
        Long last = SEEN.get(sig);
        if (last != null && now - last < DEDUP_WINDOW) return;
        SEEN.put(sig, now);
        if (SEEN.size() > 200) SEEN.clear(); // 防表无限长，异常签名的种类上限
        Task.execute(() -> write(tag, msg));
    }

    private static boolean isError(String msg) {
        for (String w : ERROR_WORDS) if (msg.contains(w)) return true;
        return false;
    }

    /** 第三方 spider jar / 远程点播源的报错一律不收（用户明确要求排除） */
    private static boolean isJar(String msg) {
        for (String w : JAR_WORDS) if (msg.contains(w)) return true;
        // CrashGuard 的第三方标记：swallow:main / swallow:thread 是 foreign jar；
        // swallow:main-app 是自家代码被兜住，不能拦（精确带空格/结尾判断，避免子串误伤）。
        return msg.startsWith("swallow:main ") || msg.startsWith("swallow:thread ")
                || msg.contains("swallow:main\n") || msg.contains("swallow:thread\n");
    }

    /** 启动时清掉超龄的小时文件；由 CrashReporter.schedule() 带着跑，不用单独改 App。 */
    public static void prune(Context context) {
        try {
            File[] files = files(context);
            if (files == null) return;
            long now = System.currentTimeMillis();
            for (File f : files) if (now - f.lastModified() > KEEP) f.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 待上传的错误日志文件（CrashReporter.uploadErrors 用） */
    public static File[] files(Context context) {
        try {
            File base = context.getExternalFilesDir(null);
            if (base == null) base = context.getFilesDir();
            File dir = new File(base, DIR);
            if (!dir.isDirectory()) return null;
            return dir.listFiles((d, name) -> name.startsWith("err_") && name.endsWith(".txt"));
        } catch (Throwable e) {
            return null;
        }
    }

    private static synchronized void write(String tag, String msg) {
        try {
            long now = System.currentTimeMillis();
            Context ctx = App.get();
            if (ctx == null) return;
            File base = ctx.getExternalFilesDir(null);
            if (base == null) base = ctx.getFilesDir();
            File dir = new File(base, DIR);
            if (!dir.exists() && !dir.mkdirs()) return;
            File f = new File(dir, fileName());
            if (f.length() > MAX_FILE) return;
            boolean fresh = !f.exists() || f.length() == 0;
            PrintWriter pw = new PrintWriter(new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8));
            if (fresh) header(pw);
            pw.println("----");
            pw.println("time: " + STAMP.format(new Date()));
            pw.println("page: " + page());
            pw.println("tag: " + oneLine(tag, 60));
            pw.println("msg: " + oneLine(msg, 1000));
            pw.flush();
            pw.close();

            // 8 秒合并窗口；但若错误一直不断（重连风暴），延迟会被反复取消导致永不上传，
            // 所以首条待传超过 60 秒就强制立即传一次，并把计时归零重新开窗。
            if (firstPendingAt == 0) firstPendingAt = now;
            if (now - firstPendingAt > FORCE_UPLOAD_AFTER) {
                firstPendingAt = 0;
                App.post(UPLOAD, 0); // 也用带 removeCallbacks 的重载，清掉排队中的延迟任务，别执行两次
            } else {
                App.post(UPLOAD, UPLOAD_DELAY);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 把报错里的数字 / id / 路径差去掉，让「WS 失败 x」「WS 失败 y」算同一条 */
    private static String normalize(String msg) {
        return msg.replaceAll("[0-9a-fA-F]{8,}", "#")
                .replaceAll("\\d+", "#")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** 上传成功后重置合并计时，避免每轮都走强制分支 */
    public static void markUploaded() {
        firstPendingAt = 0;
    }

    /** 设备指纹：品牌、型号、Android 版本、ROM 增量版本、鸿蒙、ABI、端类型、APP 版本。 */
    private static void header(PrintWriter pw) {
        pw.println("kind: runtime-error");   // 巡检脚本只认这个 kind + err_ 前缀
        pw.println("app: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
        pw.println("flavor: " + BuildConfig.FLAVOR_mode + " abi=" + BuildConfig.FLAVOR_abi
                + " legacy=" + BuildConfig.LEGACY);
        pw.println("brand: " + safe(Build.BRAND));
        pw.println("manufacturer: " + safe(Build.MANUFACTURER));
        pw.println("model: " + safe(Build.MODEL));
        pw.println("device: " + safe(Build.DEVICE));
        pw.println("android: " + safe(Build.VERSION.RELEASE) + " (api " + Build.VERSION.SDK_INT + ")");
        pw.println("rom: display=" + safe(Build.DISPLAY) + " incremental=" + safe(Build.VERSION.INCREMENTAL));
        pw.println("harmony: " + Version.isHarmony());
        String abi = Build.CPU_ABI;
        try {
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                abi = Arrays.toString(Build.SUPPORTED_ABIS);
        } catch (Throwable ignored) {
        }
        pw.println("abi: " + abi);
        pw.println("---- 以下为按时间追加的运行报错（非点播源远程 jar 报错）----");
    }

    /** 文件名带品牌 + 系统版本 + 端类型，网盘上直接按品牌/系统筛 */
    private static String fileName() {
        String brand = safe(Build.MANUFACTURER).replaceAll("[^0-9A-Za-z\\u4e00-\\u9fa5_-]", "_");
        String model = safe(Build.MODEL).replaceAll("[^0-9A-Za-z\\u4e00-\\u9fa5_-]", "_");
        String rel = safe(Build.VERSION.RELEASE).replaceAll("[^0-9A-Za-z._-]", "_");
        if (brand.length() > 16) brand = brand.substring(0, 16);
        if (model.length() > 20) model = model.substring(0, 20);
        return "err_" + BuildConfig.VERSION_NAME + "_" + brand + "_" + model
                + "_Android" + rel + "_api" + Build.VERSION.SDK_INT
                + "_" + BuildConfig.FLAVOR_mode + "_" + HOUR.format(new Date()) + ".txt";
    }

    private static String page() {
        try {
            android.app.Activity act = App.activity();
            return act == null ? "none" : act.getClass().getSimpleName();
        } catch (Throwable e) {
            return "unknown";
        }
    }

    /** 只收单行诊断文本：换行压平、限长，避免把堆栈里的大段内容或聊天正文带上去 */
    private static String oneLine(String s, int max) {
        if (s == null) return "";
        String v = s.replace('\n', ' ').replace('\r', ' ').trim();
        return v.length() > max ? v.substring(0, max) + "…" : v;
    }

    private static String safe(String s) {
        return s == null ? "" : oneLine(s, 80);
    }
}
