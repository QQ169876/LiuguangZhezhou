package com.fongmi.android.tv.utils;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.app.NotificationChannelCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.databinding.ViewProgressBinding;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class Notify {

    public static final String DEFAULT = "default";
    /** 换过 id：旧 "chat" 渠道声音创建后不可改，新版提示音由 ChatTone 自己播，渠道必须静音避免双响 */
    public static final String CHAT = "chat_v2";
    public static final int ID = 9527;
    public static final int CHAT_ID = 9528;
    /** 锁屏语音键（仅手机端）：常驻前台服务用低重要性静默渠道，亮屏拉起锁屏页用高重要性静默渠道 */
    public static final String CHAT_LOCK_FG = "chat_lock_fg";
    public static final String CHAT_LOCK_WAKE = "chat_lock_wake";
    public static final int CHAT_LOCK_FG_ID = 9529;
    public static final int CHAT_LOCK_WAKE_ID = 9530;
    /** 锁屏媒体控制卡片（仅手机端）：普通通知渠道，静音不震动，由 ChatMediaCard 就地刷新 */
    public static final String CHAT_MEDIA_CARD = "chat_media_card";
    public static final int CHAT_MEDIA_CARD_ID = 9531;
    private AlertDialog mDialog;
    private Toast mToast;
    /** 每种文案各自的「上次弹出时刻」：同一条错误被多个同步任务接连回调时，别刷屏。
     *  按文案分开设窗口，是为了不被中间夹进来的另一条提示（比如 auto_stop）打断去重
     *  （马先生 2026-12-03 TV 网盘日志：7 秒内同一句「云端同步文件损坏」弹了 4 次）。 */
    private final Map<String, Long> lastToastAt = new ConcurrentHashMap<>();
    private static final long DEDUP_MS = 5000;

    private static class Loader {
        static volatile Notify INSTANCE = new Notify();
    }

    private static Notify get() {
        return Loader.INSTANCE;
    }

    public static void createChannel() {
        NotificationManagerCompat notifyMgr = NotificationManagerCompat.from(App.get());
        notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(DEFAULT, NotificationManagerCompat.IMPORTANCE_LOW).setName("TV").build());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) App.get().getSystemService(Context.NOTIFICATION_SERVICE);
            nm.deleteNotificationChannel("chat"); // 清掉旧渠道，避免设置里出现两个「交流」
            NotificationChannel ch = new NotificationChannel(CHAT, "交流消息",
                    Util.isMobile() ? NotificationManager.IMPORTANCE_HIGH : NotificationManager.IMPORTANCE_DEFAULT);
            ch.setSound(null, null);   // 提示音由 ChatTone 控制，渠道静音，避免与系统默认音双响
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
            // 锁屏语音键（仅手机端）：常驻前台服务的通知尽量不打扰（LOW + 静音）；
            // 亮屏拉起锁屏页那条必须 HIGH 才能以全屏 Intent 在锁屏上弹出，但同样静音、不震动。
            // TV 端没有这个功能，连渠道都不创建，免得系统通知设置里多出两条永远用不到的项。
            if (Util.isMobile()) {
                NotificationChannel fg = new NotificationChannel(CHAT_LOCK_FG, "锁屏语音键（后台）", NotificationManager.IMPORTANCE_LOW);
                fg.setSound(null, null);
                fg.enableVibration(false);
                fg.setDescription("仅在交流设置里打开「后台常驻服务」后才会出现，用于保持亮屏监听；可随时关闭");
                nm.createNotificationChannel(fg);
                NotificationChannel wake = new NotificationChannel(CHAT_LOCK_WAKE, "锁屏语音键（亮屏）", NotificationManager.IMPORTANCE_HIGH);
                wake.setSound(null, null);
                wake.enableVibration(false);
                wake.setDescription("锁屏状态下点亮屏幕时显示语音按键");
                nm.createNotificationChannel(wake);
                // 媒体卡片是普通通知（不是全屏 Intent）：DEFAULT 就能在锁屏显示，但静音、不震动、不横幅打扰。
                NotificationChannel card = new NotificationChannel(CHAT_MEDIA_CARD, "锁屏媒体卡片", NotificationManager.IMPORTANCE_DEFAULT);
                card.setSound(null, null);
                card.enableVibration(false);
                card.setDescription("锁屏上显示最后一条消息、切换频道与两段式录音；可在交流设置里关闭");
                card.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(card);
            }
        } else {
            notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(CHAT, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("交流消息").build());
            if (Util.isMobile()) {
                notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(CHAT_LOCK_FG, NotificationManagerCompat.IMPORTANCE_LOW).setName("锁屏语音键（后台）").build());
                notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(CHAT_LOCK_WAKE, NotificationManagerCompat.IMPORTANCE_HIGH).setName("锁屏语音键（亮屏）").build());
                notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(CHAT_MEDIA_CARD, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("锁屏媒体卡片").build());
            }
        }
        // 冷启动就把两个内置提示音装进 SoundPool：load 是异步的，等第一条消息来再初始化会漏掉第一声
        prewarmChatTone();
    }

    /**
     * 消息通知（微信式）：同一条通知不断刷新，点击进交流页；手机端渠道为 IMPORTANCE_HIGH 会横幅弹出。
     * 声音统一交给 ChatTone（交流页前台不响、其余场景才响），所以这里显式静音，避免和渠道默认音双响。
     * content 只放摘要，不放附件。
     */
    public static void showChat(String title, String text) {
        if (!granted()) return;
        try {
            android.content.Intent open = new android.content.Intent(App.get(), com.fongmi.android.tv.chat.ChatActivity.class);
            // 与交流页图标 / 浮层同一套规则：把已有页面提到前台复用，不再叠一个旧列表出来
            open.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(App.get(), CHAT_ID,
                    open,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            androidx.core.app.NotificationCompat.Builder b = new androidx.core.app.NotificationCompat.Builder(App.get(), CHAT)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setCategory(androidx.core.app.NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                    .setSound(null)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            NotificationManagerCompat.from(App.get()).notify(CHAT_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 撤销通知栏里挂着的交流消息：和微信点进会话一样，打开交流页就算「已经看到了」。
     * 系统通知和提示音目的一致，都只在用户不在交流界面时用于提醒看新消息，
     * 人已经在交流页了，旧提醒就没有继续占着通知栏的必要。只清交流这一条，不动其它通知。
     */
    public static void cancelChat() {
        try {
            NotificationManagerCompat.from(App.get()).cancel(CHAT_ID);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 新消息提示音：两个内置音源都由这里用 SoundPool 自己播，而不是塞进通知渠道
     * （渠道声音创建后不可改，且会和这里双响）。都用 22050Hz / 单声道 / 16bit PCM WAV，
     * 不依赖系统提示音（盒子/电视上系统提示音常常是静音或没有），也不引入 AAC 解码差异。
     *
     * ① 「一声光」chat_guangguang.wav：默认音。原音频是 0.65 秒两声「咣咣」，按马先生
     *    2026-12-03 要求裁成一声（0.33 秒，保留原音色与电平，只取第一个音节）。文件名 /
     *    TONE_GUANGGUANG 值沿用不改，老设置与同步包里的 "guangguang" 依旧有效。
     * ② 「奶声猫叫」chat_meow.wav：备选音，约 0.38 秒，取 v3 无损源 WAV。
     *
 * 另外加载了第三个短音 chat_ptt.wav（启麦间隔音，取自真实对讲机「FS1200(建伍)」启麦音效，
 * 0.113 秒 / 有效音约 0.09 秒，不是合成的纯音「滴」），它不是新消息提示音，
 * 由 playVoiceSep() 供 ChatVoicePlayer 在自动播放 / 连播语音之间使用。
     * 因此 SoundPool 的 maxStreams 提到 2，提示音与间隔音先后响起时不会互相顶掉。
     *
     * 选哪个提示音由 ChatConfig.tone() 决定；响不响完全由 ChatClient.notifyGlobal 判断
     * （交流页前台不调用 = 自动静音，全屏播放静音另算）。
     */
    private static class Tone {
        static final Tone INSTANCE = new Tone();
        final SoundPool pool;
        final int guangguang;
        final int meow;
        final int sep;
        /** SoundPool.load 是异步的，按 sampleId 分别记录，未加载完就跳过播放而不是哑掉后报错 */
        final Map<Integer, Boolean> loaded = new ConcurrentHashMap<>();

        Tone() {
            SoundPool p = null;
            int g = 0;
            int m = 0;
            int s = 0;
            try {
                p = new SoundPool.Builder().setMaxStreams(2)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .build();
                p.setOnLoadCompleteListener((sp, sampleId, status) -> loaded.put(sampleId, status == 0));
                g = p.load(App.get(), R.raw.chat_guangguang, 1);
                m = p.load(App.get(), R.raw.chat_meow, 1);
                s = p.load(App.get(), R.raw.chat_ptt, 1);
            } catch (Throwable t) {
                DebugLog.d("Notify", "提示音初始化失败 " + t);
            }
            pool = p;
            guangguang = g;
            meow = m;
            sep = s;
        }
    }

    /** 提前把内置短音装进 SoundPool：避免第一条新消息 / 第一次试听 / 第一声启麦音赶上异步加载未完而不响 */
    public static void prewarmChatTone() {
        try {
            Tone t = Tone.INSTANCE;
            DebugLog.d("Notify", "提示音已预载 " + (t.pool != null));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 新消息提示音「一声光」的默认/最响音量（马先生 2026-12-16：消息提示音默认到 120%，
     * 即「咣」那一声最响档）。SoundPool.play 的音量上限就是 1.0，>1 会被 clamp，
     * 所以这里取满幅 1.0 —— 相对 100% 基准 0.83 相当于 120% 的听感，且不会再往上溢。
     * 注意：这与「滋」启麦间隔音（playVoiceSep / ChatConfig.sepVolume）是两套独立的东西，互不影响。
     */
    private static final float CHAT_TONE_VOLUME = 1f;

    /** 按当前设置的音源播放（新消息来时走这里） */
    public static void playChatTone() {
        playChatTone(ChatConfig.tone());
    }

    /**
     * 指定音源播放：交流设置页试听用，哪怕还没保存也能先听。
     * 猫叫源 RMS 约为「一声光」的 3.8 倍，播放增益相应下调，切换音源时不会突然变吵、
     * 也不会盖过影片声音；「一声光」保持原电平不变。
     */
    public static void playChatTone(String kind) {
        try {
            Tone t = Tone.INSTANCE;
            if (t.pool == null) return;
            boolean meow = ChatConfig.TONE_MEOW.equals(kind);
            int id = meow ? t.meow : t.guangguang;
            if (!Boolean.TRUE.equals(t.loaded.get(id))) return;
            float vol = meow ? 0.35f : CHAT_TONE_VOLUME;
            t.pool.play(id, vol, vol, 1, 0, 1f);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 自动播放 / 连播语音的「启麦间隔音」：短促一声，取自真实对讲机「FS1200(建伍)」启麦音效
     * （马先生 2026-12-03 录屏指定；约 0.09 秒有效音，1200~1800Hz 的 FSK 数据突发，
     * 有质感、不刺耳，替换掉原来合成的 1kHz 纯音「滴」）。
     * 由 ChatVoicePlayer 在自动播放的语音开播前、以及连播切到下一条之前调用，响完直接播语音；
     * 手动点开的语音不调用。它与新消息提示音（一声「光」/ 猫叫）是两套独立的东西：
     * 不受 ChatConfig.msgTone() / tone() 开关控制，也不参与交流设置的同步。
     * 会自动播放的语音消息在 ChatClient.notifyGlobal 里不再响「光」，一条消息只出这一声，
     * 不会再出现「光」完又「滴」的重复；文字 / 图片消息仍照常响「光」。
     *
     * 音量（马先生 2026-12-04）：反馈这一声太响，改为「交流设置 → 消息通知设置」里的
     * 「间隔提示音音量大小」（默认 50%，0~100 可调，本机独有、不参与同步）。
     * 100% = 原来的 0.85f 电平，50% 即原来的一半，0% 静音但仍保留语音之间的分隔节奏。
     * 设置页试听走 playVoiceSep(int)，用尚未保存的选项值，方便边调边听。
     */
    public static void playVoiceSep() {
        playVoiceSep(ChatConfig.sepVolume());
    }

    /** 指定音量播放：设置页按未保存的候选值试听用；0% 只静音，不打断后续语音播放 */
    public static void playVoiceSep(int percent) {
        int p = percent < 0 ? 0 : (percent > 100 ? 100 : percent);
        if (p == 0) return;
        try {
            Tone t = Tone.INSTANCE;
            if (t.pool == null) return;
            if (!Boolean.TRUE.equals(t.loaded.get(t.sep))) return;
            float vol = ChatConfig.SEP_VOLUME_BASE * p / 100f;
            t.pool.play(t.sep, vol, vol, 1, 0, 1f);
        } catch (Throwable ignored) {
        }
    }

    public static String getError(int resId, Throwable e) {
        if (TextUtils.isEmpty(e.getMessage())) return ResUtil.getString(resId);
        return ResUtil.getString(resId) + "\n" + e.getMessage();
    }

    /** 通知发不发得出去（安卓 13 起要单独授权）；发不出去的兜底得让调用方知道，好换别的路 */
    public static boolean granted() {
        return ContextCompat.checkSelfPermission(App.get(), Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    public static void show(Notification notification) {
        if (!granted()) return;
        NotificationManagerCompat.from(App.get()).notify(ID, notification);
    }

    public static void show(int resId) {
        if (resId != 0) show(ResUtil.getString(resId));
    }

    public static void show(String text) {
        if (!TextUtils.isEmpty(text)) get().makeText(text);
    }

    public static void progress(Context context) {
        dismiss();
        get().create(context);
    }

    /**
     * Fragment 版：异步回调、二级对话框的点击都常常落在 Fragment 已经分离之后，
     * 这时候 requireActivity() 自己就会抛异常把 App 带崩，所以这里先看还挂不挂得上。
     */
    public static void progress(Fragment fragment) {
        if (fragment == null || !fragment.isAdded()) return;
        FragmentActivity activity = fragment.getActivity();
        if (activity == null) return;
        progress(activity);
    }

    public static void dismiss() {
        try {
            if (get().mDialog != null) {
                DebugLog.d("Notify", "转圈框关闭");
                get().mDialog.dismiss();
                DebugLog.d("Notify", "转圈框已关");
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 转圈提示框：异步回调常常落在页面已经切走之后，
     * 这时候再 show 会抛 BadTokenException 直接崩，所以状态不对就不弹。
     */
    private void create(Context context) {
        if (!alive(context)) return;
        try {
            ViewProgressBinding binding = ViewProgressBinding.inflate(LayoutInflater.from(context));
            mDialog = new MaterialAlertDialogBuilder(context).setView(binding.getRoot()).create();
            if (mDialog.getWindow() != null) mDialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            mDialog.show();
        } catch (Exception ignored) {
            mDialog = null;
        }
    }

    private boolean alive(Context context) {
        if (context == null) return false;
        if (context instanceof android.app.Activity) {
            android.app.Activity activity = (android.app.Activity) context;
            if (activity.isFinishing() || activity.isDestroyed()) return false;
        }
        return true;
    }

    private synchronized void makeText(String text) {
        long now = SystemClock.elapsedRealtime();
        // 顺手清掉过期记录，别让这张表一直长（文案种类很少，但保险一点）
        if (lastToastAt.size() > 32) {
            for (Map.Entry<String, Long> e : lastToastAt.entrySet()) {
                if (now - e.getValue() >= DEDUP_MS) lastToastAt.remove(e.getKey());
            }
        }
        // 同一文案 5 秒内重复就合并。窗口按文案各自记，中间夹进来的另一条提示不会打断去重。
        // 日志里 TV 设置页 7 秒内把「同步失败 云端同步文件损坏」弹了 4 次，就是多个同步任务
        // 接连回调、这里每次都 cancel 再 show 造成的刷屏。不同文案、间隔够久都不受影响。
        Long last = lastToastAt.get(text);
        if (last != null && now - last < DEDUP_MS) {
            DebugLog.d("Notify", "Toast 合并重复 " + text);
            return;
        }
        lastToastAt.put(text, now);
        if (mToast != null) mToast.cancel();
        mToast = Toast.makeText(App.get(), text, Toast.LENGTH_LONG);
        DebugLog.d("Notify", "Toast 弹出 " + text);
        mToast.show();
        DebugLog.d("Notify", "Toast 已弹");
    }
}
