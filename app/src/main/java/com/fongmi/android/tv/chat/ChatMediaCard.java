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

    private static final ChatMediaCard INSTANCE = new ChatMediaCard();

    public static ChatMediaCard get() {
        return INSTANCE;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ChatRecorder recorder = new ChatRecorder();
    private MediaSession session;
    private volatile boolean visible;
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

    private MediaSession ensureSession() {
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
        session.setActive(true);
        return session;
    }

    private PendingIntent pi(String action, int req) {
        Intent i = new Intent(App.get(), ChatMediaCardReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(App.get(), req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 构建卡片：前台服务与通知刷新共用同一份，保证状态与界面永远一致 */
    public Notification buildNotification() {
        Context app = App.get();
        MediaSession s = ensureSession();

        long dur = durationMs();
        Bitmap art = artwork(); // 录音时每秒刷新一次，封面只生成一张复用，别每帧建两张 Bitmap
        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title())
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle())
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        if (dur > 0) md.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
        s.setMetadata(md.build());

        boolean recording = "RECORDING".equals(phase);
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
                .setCategory(Notification.CATEGORY_TRANSPORT)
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
        b.setStyle(new Notification.MediaStyle()
                .setMediaSession(s.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void refresh() {
        if (!Util.isMobile() || !visible || !ChatConfig.mediaCard()) return;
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
            }
            if (Util.isMobile()) ChatMediaCardService.stop(App.get());
        });
    }
}
