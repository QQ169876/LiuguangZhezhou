package com.fongmi.android.tv.chat;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * 锁屏「媒体播放控制卡片」（仅手机端，默认开，2026-12-03 马先生需求）。
 *
 * 和 ChatLockActivity 那个全屏锁屏页是两条独立的路子：开关独立、入口独立、互不跳转，
 * 只共享数据层（ChatDao 最后一条消息 / ChatLockSignal 待查看数 / ChatConfig 当前频道）。
 * 卡片就是一张系统 MediaStyle 通知，系统（含 MIUI/HyperOS）会把它渲染成播放器那种锁屏控制卡片：
 *  · 上半标题区 = 最后一条消息（语音显示时长），副标题 = 当前频道 + 待查看数；
 *  · 左侧封面 = 频道首字生成的色块；
 *  · 三个 compact action：上一频道 / 中间大键 / 下一频道，中间图标做成实心圆，视觉上明显更大；
 *  · 底部进度 = 录音 / 语音时长，纯展示，不可拖。
 *
 * 通知按钮只有「点击」，拿不到按下 / 松手，所以录音是严格的两下、没有第三步（马先生 2026-12-03 定）：
 *  中间键默认就是麦克风 → 点一下开始录音（锁定频道、起临时前台服务保活）；
 *  再点一下停止并「直接发送」，不需要再单独点一次「发送」按钮。
 *  录音中点卡片主体 = 取消；60 秒到点自动结束并发送。
 *  录音期间上 / 下键只记 pendingAutoChannel，发送完再兑现，绝不会把语音发错频道。
 *
 * 不常驻：前台服务只在「开始录音 → 发送完成」这几秒存在，发完立刻 stopSelf；
 * 「后台常驻服务」「开机自动启动」两个开关完全不受影响。开关本机独有、不参与同步。
 * TV 端 Util.isMobile() 为 false，所有入口直接返回，清单里也不注册任何组件。
 *
 * 不抢别人的媒体位（马先生 2026-12-04）：系统里只要有媒体正在出声（音乐 / 播客 / 视频），
 * 就把 MediaSession 置为非 active —— 系统媒体控制列表里不出现我们，位置留给对方。
 * 【重要】让位只动会话活跃状态，绝不动通知本身：卡片永远是同一张完整媒体卡片，
 * MediaStyle 与三个 compact action 一直都在，标题、封面、照常刷新，按钮不用展开就能点。
 * 5.6.214 曾试过「让位时降级成普通通知」，结果卡片整个消失、按钮被折叠要长按才看得到，
 * 已在 5.6.215 改回（马先生 18:01 反馈）。对方停了过几秒自动把会话置回 active；
 * 切歌 / 暂停那点间隙不会来回闪。
 * 只有空闲态让位，用户一旦按下录音键（STARTING / RECORDING / SENDING）就立刻恢复活跃会话，
 * 因为那几秒的前台服务通知和「再点一下发送」必须看得见、点得到，不能中途被抽走。
 * 判断只用系统公开的音频状态，不需要通知使用权、不加权限、不加设置项、不参与同步。
 */
public final class ChatMediaCard {

    private static final String TAG = "ChatMediaCard";
    private static final String PREFIX = "com.fongmi.android.tv.chat.MEDIA_";
    public static final String ACTION_PREV = PREFIX + "PREV";
    public static final String ACTION_NEXT = PREFIX + "NEXT";
    public static final String ACTION_RECORD = PREFIX + "RECORD";
    public static final String ACTION_CONTENT = PREFIX + "CONTENT";
    public static final String ACTION_DISMISS = PREFIX + "DISMISS";
    public static final String ACTION_START_RECORD = PREFIX + "START_RECORD";
    public static final String ACTION_STOP_SERVICE = PREFIX + "STOP_SERVICE";

    /** 让位巡检：只查一次本地音频状态，不联网不申请焦点，前台 3 秒、退到后台或锁屏 5 秒 */
    private static final long WATCH_FIRST_MS = 1000;
    private static final long WATCH_FOREGROUND_MS = 3000;
    private static final long WATCH_BACKGROUND_MS = 5000;
    /** 别的媒体刚停先缓一会儿再恢复，避免切歌 / 暂停那几秒卡片来回闪 */
    private static final long RESUME_GRACE_MS = 4000;

    private static final ChatMediaCard INSTANCE = new ChatMediaCard();

    public static ChatMediaCard get() {
        return INSTANCE;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ChatRecorder recorder = new ChatRecorder();
    private MediaSession session;
    /** 会话当前是否已 active：录音时每秒刷一次卡片，别把同一个值反复广播给系统 */
    private boolean sessionActive;
    private volatile boolean visible;
    /** 当前正给别的媒体让位：只把 MediaSession 置为非 active，卡片与按钮完全不变 */
    private volatile boolean yielding;
    /** 上一次检测到别的媒体的时刻，用于恢复前的宽限 */
    private volatile long lastBusyAt;
    private volatile boolean watching;
    /** IDLE / STARTING / RECORDING / SENDING */
    private volatile String phase = "IDLE";
    /** 临时状态文案，覆盖标题；空则显示最后一条消息 */
    private volatile String status = "";
    /** 按下开始录音瞬间锁定的发送频道 */
    private volatile String recordingChannel;
    /** 录音期间来过别的频道新消息 / 用户按了切频道，发完再兑现 */
    private volatile String pendingAutoChannel;
    private volatile boolean ticking;

    private ChatMediaCard() {
    }

    // ---------- 对外入口 ----------

    /** 冷启动 / 设置保存后对齐开关：开则显示卡片，关则撤掉并释放 MediaSession */
    public void sync() {
        if (!Util.isMobile() || !ChatConfig.mediaCard() || !LowSpec.chat() || !Notify.granted()) {
            hide();
            return;
        }
        main.post(() -> {
            visible = true;
            startMediaWatch();
            refresh();
        });
    }

    /** 实时新消息（ChatClient.onRemote，WS 线程）。卡片与全屏锁屏页共用一份本机信号 */
    public void onNewMessage(String channel) {
        if (!Util.isMobile() || !ChatConfig.mediaCard() || !LowSpec.chat()) return;
        main.post(() -> {
            if ("RECORDING".equals(phase)) pendingAutoChannel = channel;
            else ChatConfig.selectChannel(channel); // 只写当前频道，不重排列表，避免 WS 误重连
            visible = true;
            startMediaWatch();
            refresh();
        });
    }

    /** 只刷新标题（清缓存、人在交流页里收到消息等场景），不切频道、不改红点 */
    public void refreshCard() {
        if (!Util.isMobile() || !visible) return;
        main.post(this::refresh);
    }

    /** 通知 Action / 媒体按键的统一入口（ChatMediaCardReceiver、MediaSession.Callback 调用） */
    public void onAction(Context ctx, String action) {
        if (action == null || !Util.isMobile()) return;
        Context app = ctx == null ? App.get() : ctx.getApplicationContext();
        if (app == null) app = App.get();
        if (ACTION_DISMISS.equals(action)) {
            hide();
            return;
        }
        if (!ChatConfig.mediaCard() || !LowSpec.chat()) return;

        if (ACTION_PREV.equals(action)) {
            step(-1);
        } else if (ACTION_NEXT.equals(action)) {
            step(1);
        } else if (ACTION_RECORD.equals(action)) {
            if ("RECORDING".equals(phase)) {
                // 严格两下：第二下停止并「直接发送」，不再需要单独点一次「发送」
                finishRecord(false, false);
                return;
            }
            if ("STARTING".equals(phase)) {
                // 前台服务还没起来的极短窗口里又点了一下：以前会被静默吞掉，用户觉得「点了没反应、
                // 是不是还要再点一次」。录音其实还没开始，直接取消最不意外。
                phase = "IDLE";
                flash("已取消录音", 2000);
                ChatMediaCardService.stop(app);
                return;
            }
            if (!"IDLE".equals(phase)) return; // SENDING 期间不响应，避免重复发送
            if (TextUtils.isEmpty(ChatConfig.channel())) {
                flash("请先打开 APP 选择频道", 3000);
                return;
            }
            if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                flash("需要录音权限，请打开 APP 到交流设置授权", 4500);
                return;
            }
            phase = "STARTING";
            flash("正在启动录音…", 0);
            // 安卓 14+ 后台用麦克风必须有 microphone 类型的前台服务；通知点击属于允许启动 FGS 的用户操作。
            // 服务起来后由 onStartCommand 调 beginRecord()；被系统拦下就直接在接收器里兜底试一次。
            ChatMediaCardService.start(app, ACTION_START_RECORD);
        } else if (ACTION_CONTENT.equals(action)) {
            if ("RECORDING".equals(phase)) {
                finishRecord(true, false); // 录音中点卡片主体 = 取消
                return;
            }
            ChatMessage m = last();
            if (m != null && "voice".equals(m.kind)) {
                ChatVoicePlayer.get().play(m); // 手动点播，按约定不响启麦间隔音
                flash("正在播放最后一条语音", 1500);
            } else {
                Intent open = new Intent(app, ChatActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                try {
                    app.startActivity(open);
                } catch (Throwable e) {
                    DebugLog.d(TAG, "点卡片打开交流页被系统拦截 " + e);
                }
            }
        }
    }

    // ---------- 让位给别的媒体 ----------

    private final Runnable mediaWatch = new Runnable() {
        @Override
        public void run() {
            if (!cardUsable()) {
                stopMediaWatch();
                return;
            }
            boolean before = yielding;
            updateYield();
            if (before != yielding) {
                // 让位只切会话活跃状态，通知本身一个字节都不用变：
                // 别为了翻转状态去 notify，免得 SystemUI 重排 / 闪烁（5.6.215 回归修正）
                ensureSession(!yielding);
            }
            main.postDelayed(this, App.activity() == null ? WATCH_BACKGROUND_MS : WATCH_FOREGROUND_MS);
        }
    };

    /** 卡片开着才巡检；开关关掉、低配模式关交流、通知权限被收走时自动停，不留常驻定时器 */
    private boolean cardUsable() {
        return Util.isMobile() && visible && ChatConfig.mediaCard() && LowSpec.chat() && Notify.granted();
    }

    private void startMediaWatch() {
        if (watching) return;
        watching = true;
        main.removeCallbacks(mediaWatch);
        main.postDelayed(mediaWatch, WATCH_FIRST_MS);
    }

    private void stopMediaWatch() {
        watching = false;
        main.removeCallbacks(mediaWatch);
    }

    /**
     * 刷新通知前对齐让位状态。这里只改一个布尔，真正生效在 buildNotification()：
     * 让位时不把 MediaSession 置 active、通知不带 MediaStyle，系统就不认为我们是「正在播放的媒体」，
     * 锁屏 / 通知栏那块媒体控制区继续归对方，我们只是一条普通静默通知。
     * 录音 / 发送中一律不让位，前台服务通知和「再点一下发送」不能被抽走。
     */
    private void updateYield() {
        boolean busy = "IDLE".equals(phase) && otherMediaActive();
        long now = SystemClock.elapsedRealtime();
        if (busy) lastBusyAt = now;
        boolean grace = !busy && lastBusyAt > 0 && now - lastBusyAt < RESUME_GRACE_MS;
        boolean next = busy || grace;
        if (next == yielding) return;
        yielding = next;
        DebugLog.d(TAG, next ? "检测到别的媒体在播，让出系统媒体控制位（卡片与按钮不变）"
                : "别的媒体已停，会话恢复 active（卡片与按钮不变）");
    }

    /**
     * 系统当前有没有媒体在出声（马先生 2026-12-04：别去抢那张卡片的位置）。
     *
     * 只用 AudioManager.isMusicActive()：所有版本都有、不需要任何权限、一次轻量查询，
     * 且只认媒体流——通知提示音 / 闹钟 / 通话都不会误触发，也不用去申请通知使用权。
     * 不去区分到底是谁在放：别的 app 放音乐，系统媒体控制位当然留给它的卡片；本 APP 自己在放影片 / 语音，
     * 播放器自己的会话也更该在那儿。让位只置会话 inactive，卡片与按钮一律不动（5.6.215 回归修正）。
     * 拿不到音频服务或查询出错一律按「没有媒体」处理，绝不能因为检测失败把卡片弄丢。
     */
    private boolean otherMediaActive() {
        try {
            AudioManager am = (AudioManager) App.get().getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Throwable e) {
            DebugLog.d(TAG, "其它媒体检测失败，按不让位处理 " + e);
            return false;
        }
    }

    // ---------- 录音状态机 ----------

    /** 由 ChatMediaCardService.onStartCommand 调用：前台服务已起来，可以合法开麦克风了 */
    public void beginRecord() {
        if (!"STARTING".equals(phase)) return;
        recorder.setListener(() -> main.post(() -> finishRecord(false, true))); // 60 秒到点自动结束并发送
        if (!recorder.start(App.get())) {
            phase = "IDLE";
            flash("无法启动录音，请解锁后或关闭其它录音应用再试", 4500);
            ChatMediaCardService.stop(App.get());
            return;
        }
        recordingChannel = ChatConfig.channel();
        phase = "RECORDING";
        status = "";
        ChatLockSignal.markRead(recordingChannel); // 对着这个频道按下说话 = 已查看，清掉本机红点
        startTick();
        DebugLog.d(TAG, "卡片开始录音 频道=" + recordingChannel + " 上限=" + ChatRecorder.maxSec() + "秒");
        refresh();
    }

    /** 前台服务启动被系统拒绝：不等服务，直接试一次录音，失败由 start() 给出解锁提示 */
    public void onServiceStartFailed(Throwable e) {
        DebugLog.d(TAG, "临时前台服务启动被拦 " + e);
        if ("STARTING".equals(phase)) beginRecord();
    }

    /** 服务意外被杀：还在录音就取消，绝不留下一个占着麦克风的孤儿 */
    public void onServiceGone() {
        if ("RECORDING".equals(phase) || "STARTING".equals(phase)) {
            recorder.cancel();
            stopTick();
            phase = "IDLE";
            recordingChannel = null;
            flash("录音已中断，请重试", 3000);
        }
    }

    private void finishRecord(boolean cancel, boolean auto) {
        if (!"RECORDING".equals(phase)) return;
        stopTick();
        File file = recorder.getOutput();
        int seconds = recorder.stop();
        final String ch = TextUtils.isEmpty(recordingChannel) ? ChatConfig.channel() : recordingChannel;
        recordingChannel = null;
        if (cancel || seconds <= 0) {
            if (file != null && file.exists()) file.delete();
            phase = "IDLE";
            flash(cancel ? "已取消录音" : auto ? "录音已满，请重试" : "时间太短，请按久一点再结束", 2500);
            flushPendingAutoChannel();
            ChatMediaCardService.stop(App.get());
            return;
        }
        phase = "SENDING";
        status = "";
        refresh();
        final File voiceFile = file;
        final int voiceSeconds = seconds;
        new Thread(() -> {
            ChatManager.SendResult r = ChatManager.get().sendVoiceFile(ch, voiceFile, voiceSeconds);
            DebugLog.d(TAG, "卡片语音发送 ok=" + r.ok + " code=" + r.code + " 秒数=" + voiceSeconds + " 频道=" + ch);
            if (voiceFile != null && voiceFile.exists()) voiceFile.delete(); // 明文发完即删
            main.post(() -> {
                phase = "IDLE";
                flash(r.ok ? "已发送语音 " + voiceSeconds + " 秒 · " + ch : failText(r), 3500);
                flushPendingAutoChannel();
                ChatMediaCardService.stop(App.get()); // 只在这几秒保活，发完立刻停，不常驻
            });
        }, "chat-media-voice-send").start();
    }

    private void flushPendingAutoChannel() {
        String pending = pendingAutoChannel;
        pendingAutoChannel = null;
        if (TextUtils.isEmpty(pending) || "RECORDING".equals(phase)) return;
        ChatConfig.selectChannel(pending);
        refresh();
    }

    /** 上 / 下切频道：按已加入频道列表循环；录音中只记目标，发送完再切 */
    private void step(int delta) {
        String[] chs = ChatConfig.channels();
        if (chs.length == 0) {
            flash("未加入频道，请先打开 APP 添加", 3000);
            return;
        }
        String cur = ChatConfig.channel();
        int idx = -1;
        for (int i = 0; i < chs.length; i++) if (chs[i].equals(cur)) { idx = i; break; }
        int next = ((idx < 0 ? 0 : idx + delta) % chs.length + chs.length) % chs.length;
        String name = chs[next];
        if ("RECORDING".equals(phase)) {
            pendingAutoChannel = name;
            flash("录音中，发送后切到 " + name, 2000);
            return;
        }
        ChatConfig.selectChannel(name); // 不重排列表 → 不改变 ChatClient.currentSig() → 不触发无谓重连
        flash("已切到频道 " + name, 1500);
        DebugLog.d(TAG, "卡片切频道=" + name);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!"RECORDING".equals(phase)) {
                ticking = false;
                return;
            }
            refresh();
            if (ticking) main.postDelayed(this, 1000);
        }
    };

    private void startTick() {
        if (ticking) return;
        ticking = true;
        main.post(tick);
    }

    private void stopTick() {
        ticking = false;
        main.removeCallbacks(tick);
    }

    /** 临时状态文案，delay>0 时到点自动恢复成「最后一条消息」 */
    private void flash(String text, long delay) {
        status = text == null ? "" : text;
        refresh();
        if (delay > 0) main.postDelayed(() -> {
            if (TextUtils.equals(status, text)) {
                status = "";
                refresh();
            }
        }, delay);
    }

    // ---------- 卡片内容 ----------

    private ChatMessage last() {
        try {
            String ch = ChatConfig.channel();
            if (TextUtils.isEmpty(ch)) return null;
            List<ChatMessage> list = ChatDatabase.get().dao().latest(ChatCrypto.room(ch), 1);
            return list == null || list.isEmpty() ? null : list.get(0);
        } catch (Throwable e) {
            return null;
        }
    }

    private int voiceSec(ChatMessage m) {
        try {
            return new JSONObject(m.getPlain()).optInt("sec", 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private String bodyOf(ChatMessage m) {
        int sec = voiceSec(m);
        if ("voice".equals(m.kind) && sec > 0) return "语音 " + sec + "″";
        return ChatClient.summary(m);
    }

    private String nickOf(ChatMessage m) {
        String nick = "";
        try {
            nick = new JSONObject(m.getPlain()).optString("nick", "").trim();
        } catch (Throwable ignored) {
        }
        if (nick.length() > 12) nick = nick.substring(0, 12) + "…";
        return nick.isEmpty() ? (m.mine ? "我" : "匿名") : nick;
    }

    private String title() {
        if (!TextUtils.isEmpty(status)) return status;
        if ("RECORDING".equals(phase)) return "● 录音中 " + mmss(recorder.elapsedSec()) + " · 再点一下直接发送";
        if ("SENDING".equals(phase)) return "发送中…";
        if ("STARTING".equals(phase)) return "正在启动录音…";
        ChatMessage m = last();
        if (m != null) return nickOf(m) + "：" + bodyOf(m);
        return "暂无消息 · 点中间键说话";
    }

    private String subtitle() {
        String ch = ChatConfig.channel();
        if ("RECORDING".equals(phase)) return "频道 " + ch + " · 点卡片可取消";
        if ("SENDING".equals(phase)) return "频道 " + ch + " · 正在发送";
        int unread = ChatLockSignal.unread(ch);
        return (TextUtils.isEmpty(ch) ? "未选择频道" : "频道 " + ch)
                + (unread > 0 ? " · " + unread + " 条新消息" : "");
    }

    private long durationMs() {
        if ("RECORDING".equals(phase)) return ChatRecorder.maxSec() * 1000L;
        ChatMessage m = last();
        if (m != null && "voice".equals(m.kind)) {
            int sec = voiceSec(m);
            if (sec > 0) return sec * 1000L;
        }
        return 0;
    }

    private static String mmss(int sec) {
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    private String failText(ChatManager.SendResult r) {
        if (r == null) return "发送失败，请检查交流服务器连接后重试";
        if ("OFFLINE".equals(r.code)) return "交流服务器未连接，语音未发送";
        if ("TOO_LARGE".equals(r.code)) return "语音超过服务端限额";
        if ("RATE_LIMIT".equals(r.code)) return "发送太频繁，请稍后再试";
        return "发送失败，请检查网络后重试";
    }

    /** 频道首字色块：不读外部图片，锁屏上稳定显示，也不会把头像带进同步 */
    private Bitmap artwork() {
        int size = 128;
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        String ch = ChatConfig.channel();
        int hue = Math.abs((ch == null ? "交" : ch).hashCode()) % 5;
        int[] colors = {0xFF2B6BEF, 0xFF7B5BEF, 0xFF1FA98B, 0xFFEF7042, 0xFFE34B71};
        bg.setColor(colors[hue]);
        c.drawCircle(size / 2f, size / 2f, size / 2f, bg);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.WHITE);
        text.setTextSize(64);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        String s = TextUtils.isEmpty(ch) ? "交" : ch.substring(0, 1);
        c.drawText(s, size / 2f, size / 2f - (text.ascent() + text.descent()) / 2f, text);
        return b;
    }

    /** active=false 时只把会话置为非活跃，不 release：token 不变，恢复时直接置回来就行 */
    private MediaSession ensureSession(boolean active) {
        if (session == null) {
            session = new MediaSession(App.get(), "ChatMediaCard");
            session.setFlags(MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            session.setCallback(new MediaSession.Callback() {
                @Override
                public void onSkipToPrevious() {
                    onAction(App.get(), ACTION_PREV);
                }

                @Override
                public void onSkipToNext() {
                    onAction(App.get(), ACTION_NEXT);
                }

                @Override
                public void onPlay() {
                    onAction(App.get(), ACTION_RECORD);
                }

                @Override
                public void onPause() {
                    onAction(App.get(), ACTION_RECORD);
                }

                @Override
                public void onStop() {
                    onAction(App.get(), ACTION_DISMISS);
                }
            });
        }
        if (sessionActive != active) {
            session.setActive(active);
            sessionActive = active;
        }
        return session;
    }

    private PendingIntent pi(String action, int req) {
        Intent i = new Intent(App.get(), ChatMediaCardReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(App.get(), req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * 构建卡片：前台服务与通知刷新共用同一份，保证状态与界面永远一致。
     *
     * 5.6.215 回归修正（马先生 18:01「媒体卡片彻底没了，还要长按才会显示出来按钮」）：
     * 让位时【绝不】改通知外观。上一版去掉 MediaStyle 降级成普通通知，卡片样式整个消失、
     * 三个按键被折叠到「展开通知」里，得长按/下拉才看得到。现在无论是否让位，
     * 通知永远是同一张完整媒体卡片：MediaStyle + 三个 compact action、标题封面进度照常刷新；
     * 让位只做一件事 —— MediaSession 不置 active，系统媒体控制列表里不出现我们。
     */
    public Notification buildNotification() {
        Context app = App.get();
        // 录音 / 发送中一律不让位：那几秒必须是活跃会话，前台服务通知和「再点一下发送」不能被抽走
        boolean yieldNow = yielding && "IDLE".equals(phase);
        boolean recording = "RECORDING".equals(phase);
        MediaSession s = ensureSession(!yieldNow);

        long dur = durationMs();
        Bitmap art = artwork(); // 录音时每秒刷新一次，封面只生成一张复用，别每帧建两张 Bitmap
        // metadata / PlaybackState 一律保持正常：部分 ROM 的 MediaStyle 直接拿会话内容渲染卡片，
        // 清空会把卡片画成空白，这正是「卡片好像没了」的另一个诱因。
        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title())
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle())
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        if (dur > 0) md.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
        s.setMetadata(md.build());

        PlaybackState.Builder ps = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_STOP)
                .setState(recording ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        recording ? recorder.elapsedSec() * 1000L : 0, 1f, SystemClock.elapsedRealtime());
        s.setPlaybackState(ps.build());

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(app, Notify.CHAT_MEDIA_CARD)
                : new Notification.Builder(app);
        b.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title())
                .setContentText(subtitle())
                .setLargeIcon(art)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .setAutoCancel(false)
                .setShowWhen(false)
                .setSound(null, null)
                .setVibrate(null)
                .setContentIntent(pi(ACTION_CONTENT, 4))
                .setDeleteIntent(pi(ACTION_DISMISS, 5));

        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(app, R.drawable.ic_media_prev), "上一频道", pi(ACTION_PREV, 1)).build());
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(app, recording ? R.drawable.ic_media_stop : R.drawable.ic_media_rec),
                recording ? "停止并直接发送" : "开始录音", pi(ACTION_RECORD, 2)).build());
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(app, R.drawable.ic_media_next), "下一频道", pi(ACTION_NEXT, 3)).build());
        b.setCategory(Notification.CATEGORY_TRANSPORT);
        b.setStyle(new Notification.MediaStyle()
                .setMediaSession(s.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void refresh() {
        if (!Util.isMobile() || !visible || !ChatConfig.mediaCard()) return;
        updateYield(); // 每次刷新顺带对齐一次让位状态，录音一按下就能立刻恢复完整卡片
        try {
            Notification n = buildNotification();
            NotificationManager nm = (NotificationManager) App.get().getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(Notify.CHAT_MEDIA_CARD_ID, n);
            // 前台服务用的是同一个 id：更新它，避免录音时通知栏里出现两张卡片
            ChatMediaCardService.updateForeground(n);
        } catch (Throwable e) {
            DebugLog.d(TAG, "卡片刷新失败 " + e);
        }
    }

    private void hide() {
        main.post(() -> {
            visible = false;
            stopMediaWatch();
            yielding = false;
            lastBusyAt = 0;
            if ("RECORDING".equals(phase) || "STARTING".equals(phase)) {
                recorder.cancel();
                stopTick();
                phase = "IDLE";
                recordingChannel = null;
                pendingAutoChannel = null;
            }
            try {
                NotificationManager nm = (NotificationManager) App.get().getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(Notify.CHAT_MEDIA_CARD_ID);
            } catch (Throwable ignored) {
            }
            if (session != null) {
                try {
                    session.setActive(false);
                    session.release();
                } catch (Throwable ignored) {
                }
                session = null;
                sessionActive = false;
            }
            if (Util.isMobile()) ChatMediaCardService.stop(App.get());
        });
    }
}
