package com.fongmi.android.tv.chat;

import android.content.Context;
import android.media.MediaPlayer;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.widget.Toast;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.DebugLog;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 语音播放器（全局单例，App 级 context，不依赖任何 Activity）。
 *
 * 三处共用这一份播放逻辑：
 *  ① 交流页点击语音消息手动播放 —— 永远可播，不受任何自动播放开关限制；
 *  ② 自动播放语音：ChatClient 只调 ChatConfig.shouldAutoPlayVoice() 一个入口，由
 *     「自动播放语音消息」总开关（任何状态都播）与「全屏观影时不自动播放语音消息」例外共同决定；
 *  ③ 微信式连播：点击一条「其他人发的」语音后，按列表顺序自动向下续播后面其他人发的语音。
 *     自己发的语音不播（跳过、不打断续播），文字 / 图片 / 附件跳过；再点当前这条即停止。
 *  ④ 启麦间隔音：只有「自动播放」的语音才在开播前先响一声短促的启麦音（res/raw/chat_ptt.wav，
 *     取自真实对讲机「FS1200(建伍)」启麦音效，不是合成的纯音「滴」），响完直接播语音；
 *     连播时它就成了两条语音之间的分隔。手动点开的单条不响，连播第一条（手动点开）也不响。
 *     新消息提示音（一声「光」）是另一套，由 Notify.playChatTone() 控制：会自动播放的语音
 *     在 ChatClient.notifyGlobal 里不再响「光」，一条消息只出一声，不再「咣」完又「滴」。
 *
 * 语音附件是端到端密文：本地已缓存就直接用（本地缓存统一 7 天过期，到期由 ChatLimits.cleanExpired 删除，
 * 播放时不重复做时间判断）；本地没有才走 ChatClient.download 向服务端拉取。
 * 服务端语音按 TTL 只保留有限时长，过期且本地无缓存时给出提示。
 * 文件 IO 全在后台线程，MediaPlayer 只在主线程操作。同一时刻只播一条，新播放会顶掉旧的。
 */
public class ChatVoicePlayer {

    /** 连播每开始播一条回调一次，供交流页把列表滚到当前条；弱引用避免单例持有 Activity */
    public interface ChainListener {
        void onChainItem(ChatMessage m);

        /** 当前正在播的语音 id（null = 播完 / 停掉 / 连播结束），供交流页给气泡加播放动画 */
        default void onPlaying(String id) {
        }
    }

    private static final int MAX_CHAIN = 100;
    /** 响度归一化基准：目标 RMS 电平（dBFS），对应需求里「70dB = 100% 音量」的数字电平约定。
     *  70dB 是物理声压级，APP 无法测量/设定；改用可测的数字电平，语义一致且可实机验证。 */
    private static final float TARGET_RMS_DB = -20f;
    /** 单条语音最大正向补偿量（dB），防止把底噪/极安静的片段拉爆削波 */
    private static final float MAX_BOOST_DB = 12f;
    /** 最大衰减量（dB）：离麦克风太近、震耳欲聋的语音压下来，与声音小的拉到同一水准 */
    private static final float MAX_CUT_DB = 12f;
    private static final ChatVoicePlayer INSTANCE = new ChatVoicePlayer();
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    /** >100% 增益用的响度增强器，附着在 MediaPlayer 的 audioSession 上；随 release() 一起释放 */
    private LoudnessEnhancer enhancer;
    /** 人声降噪器：过滤杂波/杂音、保留主要人声，附着在 audioSession 上（先于增益创建） */
    private android.media.audiofx.NoiseSuppressor suppressor;
    /** 每次发起播放自增：后台下载/解码回来时用它判断这趟是否已被新的点击或 stop 顶掉 */
    private final AtomicLong token = new AtomicLong();
    private final List<ChatMessage> chain = new ArrayList<>();
    private volatile int chainIndex = -1;
    private volatile boolean chaining;
    /** 有正在进行的播放意图（含下载 / 解码中）且尚未结束，供「再点一次就停」判断 */
    private volatile boolean active;
    /** 当前这一串是不是「收到新消息自动播放」发起的（辅助开关只在自动播放链路避让影片声音） */
    /** 全局媒体压制：申请 AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK 期间，系统会让其它 App 自动降音 */
    private volatile boolean autoAssisting;
    /** 已申请过音频焦点且尚未 abandon：与 autoAssisting 分开，LOSS_TRANSIENT 后仍能正确释放 */
    private volatile boolean focusRequested;
    /** 这一趟是不是自动播放语音（sep=true）：手动点开的不做全局压制 */
    private volatile boolean assistWanted;
    private android.media.AudioManager audioManager;
    private android.media.AudioManager.OnAudioFocusChangeListener focusListener;
    private int failStreak;
    private volatile ChatMessage current;
    private volatile WeakReference<ChainListener> chainListener;

    public static ChatVoicePlayer get() {
        return INSTANCE;
    }

    private ChatVoicePlayer() {
    }

    /** 由交流页注册；页面销毁时置 null。调用方需自己持有强引用，否则弱引用会立刻被回收 */
    public void setChainListener(ChainListener l) {
        chainListener = l == null ? null : new WeakReference<>(l);
    }

    /** 当前真正在播的语音 id（供交流页重建 / 复用时重放播放态）；没在播返回 null */
    public String playingId() {
        MediaPlayer p = player;
        if (!active || current == null || p == null) return null;
        try {
            return p.isPlaying() ? current.id : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 只有注册者还是自己时才清空，避免旧页 onDestroy 抹掉新页刚注册的 listener */
    public void clearChainListener(ChainListener l) {
        ChainListener cur = chainListener == null ? null : chainListener.get();
        if (cur == l) chainListener = null;
    }

    /** 播放状态变化统一从主线程通知出去，交流页据此局部重绘气泡动画 */
    private void notifyPlaying(String id) {
        ChainListener l = chainListener == null ? null : chainListener.get();
        if (l != null) main.post(() -> l.onPlaying(id));
    }

    /** 手动单条播放：点击自己发的语音、或用户主动点开走这里，一律清掉可能存在的连播队列。
     *  手动播放不加启麦间隔音，这一声只给自动播放（见 play(m, sep)）。 */
    public void play(ChatMessage m) {
        play(m, false);
    }

    /** sep=true 表示这条是自动播放的：开播前先响一声启麦音，再直接播语音 */
    private void play(ChatMessage m, boolean sep) {
        // sep=true 是 playAuto 发起的自动播放这一串；sep=false（手动点单条）不压别的 App。
        // 标志在这里定一次，连播续播沿用，不能被 playInternal 的 sep（启麦音标志）覆盖。
        if (!sep) endAutoAssist();
        assistWanted = sep;
        token.incrementAndGet();
        resetChain();
        playInternal(m, sep);
    }

    /**
     * 新消息自动播放：正在手动连播时不打断这一串，把「其他人发的」新语音接到队列尾，
     * 播到那儿自然接着念；自己设备发的语音按约定不参与连播，也不打断。
     * 之前自动播放直接走 play()，会 resetChain() 清空队列，听到一半被一条新消息截断。
     */
    public void playAuto(ChatMessage m, boolean mine) {
        if (m == null) return;
        boolean chainingNow;
        synchronized (chain) {
            chainingNow = chaining;
            if (chainingNow) {
                if (!mine && "voice".equals(m.kind)
                        && !TextUtils.isEmpty(m.fileId) && !TextUtils.isEmpty(m.channel)
                        && chain.size() < MAX_CHAIN) {
                    chain.add(m);
                    DebugLog.d("Chat", "连播中追加新语音 队列=" + chain.size());
                } else {
                    DebugLog.d("Chat", "连播中跳过新语音（自己设备 / 附件无效 / 队列已满）");
                }
            }
        }
        // play() 内部会再次取 chain 锁，所以必须放在锁外调用，避免与其它播放入口互相等待
        if (!chainingNow) {
            play(m, true);     // 自动播放：先响一声启麦音，再直接播语音
        }
    }

    /**
     * 全局媒体压制（马先生 2026-12-15）：申请 AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK，
     * 系统会把**其它 App** 的媒体音量自动 duck 到约 20%（QQ 音乐、B站、本 APP 自己的影片流都算），
     * 播完 abandon 自动恢复，不用手动记/还原系统音量（崩溃也不会把用户音量锁死在 20%）。
     *
     * 关键：语音自己走的是本播放器这条 audio session，是焦点持有者、不会被 duck，
     * 所以「全局压到 20% 再按语音增益播放」才成立；这正是旧的 player.setVolume() 做不到的
     * （那只压 APP 内播放器音量，碰不到 QQ 音乐）。
     *
     * 时机：只在**真正出声前**（onPrepared）申请，别在下载/解密时就把别人压下去。
     */
    private boolean beginAutoAssist() {
        if (!ChatConfig.voiceAssist() || !assistWanted) return false;
        if (autoAssisting) return true; // 整串连播期间已持有焦点，续播不重复申请
        try {
            if (audioManager == null)
                audioManager = (android.media.AudioManager) App.get().getSystemService(android.content.Context.AUDIO_SERVICE);
            if (audioManager == null) return false;
            if (focusListener == null) focusListener = focusChange -> {
                // 焦点被抢（LOSS / LOSS_TRANSIENT）：压制暂时失效，但焦点请求仍在系统栈里，
                // 不能因此跳过 abandon（否则其它 App 会被一直 duck）。GAIN 时恢复压制态。
                if (focusChange == android.media.AudioManager.AUDIOFOCUS_GAIN) autoAssisting = true;
                else if (focusChange == android.media.AudioManager.AUDIOFOCUS_LOSS
                        || focusChange == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) autoAssisting = false;
            };
            int r = audioManager.requestAudioFocus(focusListener, android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            if (r != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                DebugLog.d("Chat", "语音辅助：音频焦点申请未获批准 r=" + r + "，这趟不压制");
                return false;
            }
            focusRequested = true;
            autoAssisting = true;
            DebugLog.d("Chat", "语音辅助：全局媒体压制（其它 App duck），语音按增益播放");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 自动播放结束：无论成功/失败/被 stop / 焦点被抢，都要 abandon，保证别的 App 音量一定能恢复 */
    private void endAutoAssist() {
        assistWanted = false;
        autoAssisting = false;
        if (!focusRequested) return;
        focusRequested = false;
        try {
            if (audioManager != null && focusListener != null) audioManager.abandonAudioFocus(focusListener);
        } catch (Throwable ignored) {
        }
    }

    /** 只停手动连播，不动「自动播放语音」的单条播放：切后台时全局自动播放仍按开关继续 */
    public void stopChain() {
        if (!chaining) return;
        stop();
    }

    /**
     * 微信式连播：传入「已按界面归属过滤好的队列」，第一条就是用户点的那条，按顺序自动向下播。
     * 归属过滤放在交流页（ChatAdapter.isMine，与左右分栏一致），避免历史拉回的自己消息
     * 因 mine 字段没落库而被误当成别人的语音播出来。播完自动收尾，再点当前这条即停止。
     */
    public void playChain(List<ChatMessage> queue) {
        endAutoAssist(); // 手动连播顶掉自动播放，先恢复其它 App 的音量
        assistWanted = false; // 手动连播不做全局压制（与"手动点开语音不受影响"一致）
        token.incrementAndGet();
        ChatMessage first;
        // 清空 + 填充 + 置 chaining 必须在同一个同步块内完成：
        // 否则中间 chaining 会短暂为 false，自动播放的 playAuto 可能恰好插进来走 play() 顶掉刚点开的连播。
        synchronized (chain) {
            resetChain(); // synchronized 可重入
            if (queue == null || queue.isEmpty()) return;
            // 交流页已按界面归属过滤好；这里只做类型 / 附件完整性兜底，
            // 不再用 m.mine 判断（历史拉回的自己消息该字段是 false，归属以交流页 isMine 为准）
            for (ChatMessage m : queue) {
                if (m == null || !"voice".equals(m.kind)) continue;
                if (TextUtils.isEmpty(m.fileId) || TextUtils.isEmpty(m.channel)) continue;
                if (chain.size() >= MAX_CHAIN) break;
                chain.add(m);
            }
            if (chain.isEmpty()) return;
            chaining = true;
            chainIndex = 0;
            failStreak = 0;
            first = chain.get(0);
            DebugLog.d("Chat", "语音连播开始 条数=" + chain.size());
        }
        // 起播放放到锁外：playInternal 会启动后台线程，不宜在持锁时做
        playInternal(first);
    }

    public boolean isChaining() {
        return chaining;
    }

    /**
     * 当前是否正在播这条（再点一次就停，和微信一致）。
     * 不能依赖 player != null：下载 / 解码期间 player 还没创建，那时再点会误判成「没在播」而重启连播。
     */
    /** 是否正处于一次语音播放意图中（含下载/解密/prepareAsync，出声前也算）。
     *  供录音入口判断「正在播放语音消息时不能说话」，避免声音串。 */
    public boolean isBusy() {
        return active;
    }

    public boolean isPlaying(ChatMessage m) {
        if (m == null || !active || current == null) return false;
        return m == current || (m.id != null && m.id.equals(current.id));
    }

    /** 当前这条语音还剩多少毫秒（毫秒级倒计时用）；拿不到进度时返回 -1 */
    public int playingRemainMs() {
        MediaPlayer p = player;
        if (p == null || !active || current == null) return -1;
        try {
            if (!p.isPlaying()) return -1;
            int dur = p.getDuration();
            int pos = p.getCurrentPosition();
            if (dur <= 0 || pos < 0) return -1;
            return Math.max(0, dur - pos);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void resetChain() {
        synchronized (chain) {
            chaining = false;
            active = false;
            chain.clear();
            chainIndex = -1;
            failStreak = 0;
            current = null;
        }
    }

    /** 真正发起一条语音的下载 / 解码 / 播放；token 保证异步回来时不会串到已被顶掉的那一趟 */
    private void playInternal(ChatMessage m) {
        playInternal(m, false);
    }

    /**
     * sep=true：这条语音是自动播放的，开播前先响一声启麦音（建伍 FS1200），响完直接播语音。
     * 连播切到下一条时由 onItemEnded 传 true，这一声正好落在两条语音中间当分隔；
     * 手动点开的单条与连播第一条传 false，保持原来的干净点播体验。
     */
    private void playInternal(ChatMessage m, boolean sep) {
        if (m == null || TextUtils.isEmpty(m.fileId) || TextUtils.isEmpty(m.channel)) {
            onItemEnded(false);
            return;
        }
        active = true;
        current = m;
        // 不在这里改 assistWanted：sep 只是「连播续播要响启麦音」，与「是否自动播放」不是一回事
        // 不在下载/解密前发通知：动画与聚焦只绑「真正出声」那一刻（start().onPrepared），
        // 见下方注释（马先生 2026-12-15）
        final long myToken = token.incrementAndGet();
        final String channel = m.channel;
        final String fileId = m.fileId;
        if (chaining) {
            ChainListener l = chainListener == null ? null : chainListener.get();
            if (l != null) main.post(() -> {
                if (myToken == token.get()) l.onChainItem(m);
            });
        }
        // 新的一条开始就停掉旧声音，不等下载完成（避免两条语音叠着播）
        main.post(this::release);
        // 不在这里播启麦音：下载 / 解密可能失败或很慢，这一声要等到真正开播那一刻才响，
        // 见 loadAndPlay 里 start() 之前的判断。
        loadAndPlay(channel, fileId, myToken, sep);
    }

    /** 后台线程下载 / 解密语音，回主线程交给 MediaPlayer */
    private void loadAndPlay(String channel, String fileId, long myToken, boolean sep) {
        new Thread(() -> {
            File cipher = ChatLimits.file(fileId);
            // 客户端本地缓存统一 7 天过期，播放时不重复做时间判断：有文件就直接播，
            // 到期被清理 / 新设备 / 清过缓存才去服务端取（服务端语音另有 24 小时 TTL）。
            if (!cipher.exists() || cipher.length() == 0) {
                DebugLog.d("Chat", "语音本地无缓存，尝试下载 fileId=" + fileId);
                long t0 = System.currentTimeMillis();
                // 用带原因码的版本：失败是「已过期清理」还是真·网络异常随本次调用返回，
                // 不用全局标志，避免语音下载期间的并发缩略图下载把原因串掉
                int reason = ChatClient.get().downloadWithReason(channel, fileId, cipher);
                boolean ok = reason == ChatClient.DOWN_OK;
                final boolean gone = reason == ChatClient.DOWN_GONE;
                DebugLog.d("Chat", "语音下载" + (ok ? "完成" : "失败") + (gone ? "(服务端已无此附件)" : "")
                        + " 耗时=" + (System.currentTimeMillis() - t0) + "ms fileId=" + fileId);
                if (!ok) {
                    main.post(() -> {
                        if (myToken != token.get()) return;
                        // 马先生 2026-12-15：本地试旧语音报「网络错误」，其实是过期消息已被清理，
                        // 提示要说清楚，别让用户以为是网络坏了。
                        Toast.makeText(App.get(),
                                gone ? "这条语音已超过保留期被清理，无法播放"
                                     : "语音暂时无法播放，请检查网络或稍后重试",
                                Toast.LENGTH_SHORT).show();
                        onItemEnded(false);
                    });
                    return;
                }
            }
            String path = decode(channel, fileId, cipher);
            // 后台线程顺手测这条语音的数字电平（dBFS RMS），供响度归一化用；测不出返回 NaN 走原增益
            final float rmsDb = path == null ? Float.NaN : measureRmsDb(path);
            main.post(() -> {
                if (myToken != token.get()) return;
                if (path == null) {
                    Toast.makeText(App.get(), "语音解码失败", Toast.LENGTH_SHORT).show();
                    onItemEnded(false);
                } else if (sep) {
                    // 只有真正要开播了才响启麦音：下载 / 解码失败不会白响一声。
                    // 启麦音 0.113 秒（有效音约 0.09 秒），稍等它响完再交给 MediaPlayer，
                    // 连播两条之间有清晰分隔，又不拖出明显空档 —— 响一下就直接拨语音。
                    // stop() 会自增 token 作废这个回调；等待与音频时长对齐，不空等、不重叠。
                    com.fongmi.android.tv.utils.Notify.playVoiceSep();
                    main.postDelayed(() -> {
                        if (myToken == token.get()) start(path, myToken, rmsDb);
                    }, 115);
                } else {
                    start(path, myToken, rmsDb);
                }
            });
        }, "chat-voice").start();
    }

    /** 后台线程：读密文 → 解密 → 写 .m4a 临时文件，返回可播放路径 */
    private String decode(String channel, String fileId, File cipher) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            FileInputStream fis = new FileInputStream(cipher);
            byte[] buf = new byte[8192];
            int k;
            while ((k = fis.read(buf)) != -1) bos.write(buf, 0, k);
            fis.close();
            byte[] plain = ChatCrypto.decryptBytes(channel, bos.toByteArray());
            if (plain == null || plain.length == 0) return null;
            File out = new File(App.get().getCacheDir(), fileId + ".m4a");
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(plain);
            fos.close();
            return out.getAbsolutePath();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 后台线程：离线解码 AAC 取 PCM16 算 RMS 电平（dBFS），供响度归一化判断"够不够响"。
     * 只读前若干帧采样即可代表整条语音的平均响度，避免整条解码拖慢播放；
     * 任何一步不支持 / 失败都返回 NaN，调用方退回原有增益，绝不影响这条语音正常播。
     */
    private float measureRmsDb(String path) {
        android.media.MediaExtractor ex = null;
        android.media.MediaCodec codec = null;
        try {
            ex = new android.media.MediaExtractor();
            ex.setDataSource(path);
            int track = -1;
            String mime = "";
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(android.media.MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { track = i; mime = m; break; }
            }
            if (track < 0) return Float.NaN;
            ex.selectTrack(track);
            android.media.MediaFormat format = ex.getTrackFormat(track);
            codec = android.media.MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();
            android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
            long sum = 0;
            long count = 0;
            boolean inputDone = false;
            int frames = 0;
            // 最多处理 64 个输出缓冲（约几秒音频），够估平均响度
            while (frames++ < 64) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(2000);
                    if (in >= 0) {
                        java.nio.ByteBuffer buf = codec.getInputBuffer(in);
                        int n = buf == null ? -1 : ex.readSampleData(buf, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 2000);
                if (out >= 0) {
                    java.nio.ByteBuffer pcm = codec.getOutputBuffer(out);
                    if (pcm != null && info.size > 0) {
                        pcm.position(info.offset);
                        pcm.limit(info.offset + info.size);
                        java.nio.ShortBuffer sb = pcm.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer();
                        int remain = sb.remaining();
                        for (int i = 0; i < remain; i++) {
                            float v = sb.get(i) / 32768f;
                            sum += (long) (v * v * 1e8f);
                            count++;
                        }
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            if (count == 0) return Float.NaN;
            double rms = Math.sqrt((double) sum / count / 1e8);
            if (rms <= 0) return Float.NaN;
            float db = (float) (20 * Math.log10(rms));
            DebugLog.d("Chat", "语音响度测量 RMS=" + db + "dBFS");
            return db;
        } catch (Throwable ignored) {
            return Float.NaN;
        } finally {
            // stop 抛异常也要把 codec.release() 走到，别让一个 effect 漏掉等 GC
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) { }
                try { codec.release(); } catch (Throwable ignored) { }
            }
            try { if (ex != null) ex.release(); } catch (Throwable ignored) { }
        }
    }

    /** 系统媒体音量比例（0~1）：读 STREAM_MUSIC 当前/最大档位，读不到按 1 处理 */
    /** 系统媒体音量比例：原响度归一化算法用；12-16 起归一化暂不启用，方法保留以便以后恢复 */
    private float systemVolumeRatio() {
        try {
            android.media.AudioManager am = (android.media.AudioManager) App.get().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return 1f;
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            if (max <= 0) return 1f;
            return Math.max(0f, Math.min(1f, cur / (float) max));
        } catch (Throwable ignored) {
            return 1f;
        }
    }

    /** 主线程：MediaPlayer 只在这里创建/播放。播完或出错都会驱动连播接下一条 */
    private void start(String path, final long myToken, float rmsDb) {
        release();
        try {
            player = new MediaPlayer();
            applyNoiseSuppressor(); // 先降噪（滤杂波杂音、留人声），再做响度归一化增益
            applyVoiceGain(rmsDb); // 响度归一化补偿 × 用户语音增益：只作用于这一条语音
            player.setDataSource(path);
            player.setOnCompletionListener(mp -> {
                if (player != mp) return;
                // 真正播完才算「已听」：中途停止 / 下载失败 / 播放报错都保持未播色，
                // 气泡继续提醒这条还没听。current 此刻仍是刚播完的这一条（连播下一条要等 onItemEnded）。
                ChatMessage done = current;
                if (done != null) ChatConfig.markVoicePlayed(done.channel, done.id);
                release();
                if (myToken == token.get()) onItemEnded(true);
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (player == mp) {
                    release();
                    if (myToken == token.get()) onItemEnded(false);
                }
                return true;
            });
            player.setOnPreparedListener(mp -> {
                if (player != mp || myToken != token.get()) return; // 旧 player / 已被顶掉的一趟
                // 先申请音频焦点：让其它 App 的媒体音量 duck 下去，**之后**才让语音出声
                // （需求是"全局压到 20% 之后再播放语音"，顺序不能反）
                boolean ducked = beginAutoAssist();
                try {
                    mp.start();
                } catch (Throwable ignored) {
                    if (myToken == token.get()) onItemEnded(false); // 别把 active/焦点卡住
                    return;
                }
                if (ducked) DebugLog.d("Chat", "语音辅助：已压制其它 App 音量，本条语音按增益播放");
                // 真正出声的这一刻才驱动气泡动画与列表聚焦（马先生 2026-12-15）：
                // 只认「能播放出声音」，不问服务端过期 / 本地缓存清理 —— 本地有缓存时
                // 即使服务端标记过期也照常播，那就该有倒计时和聚焦。
                ChatMessage playing = current;
                if (playing != null) notifyPlaying(playing.id);
            });
            player.prepareAsync();
        } catch (Exception e) {
            release();
            if (myToken == token.get()) onItemEnded(false);
        }
    }

    /**
     * 语音消息音量：当前只按用户语音增益（50~500%、默认 120%）播放（马先生 12-16 定，
     * 响度归一化整套暂不启用、代码保留在系统内，见方法内注释）。
     * 与「间隔提示音音量」完全分开：那只管「滋」那声启麦音，这里只管语音消息本身。
     *
     * MediaPlayer.setVolume 只能衰减（0~1，>1 会被 clamp），所以分两段：
     *  - factor < 1：setVolume(factor, factor) 衰减；
     *  - factor > 1：LoudnessEnhancer 附着到 player 的 audioSession 做正增益（mB），
     *    换算 20*log10(倍率) dB → *100 得 mB；
     *  设备不支持时静默退回原始音量，绝不让播放崩。
     */
    private void applyVoiceGain(float rmsDb) {
        if (player == null) return;
        /*
         * 响度归一化（马先生 2026-12-15 最终目的）：
         * 把「离麦克风远、声音小」和「离麦克风近、震耳欲聋」都拉到恒定输出水准，
         * 且**不能突破系统主音量**——系统 10% 时绝不能补出 80% 的效果。
         *
         * ① 目标电平随系统音量缩放：targetDb = TARGET_RMS_DB + 20*log10(系统音量比例)。
         *    系统 100% → 目标 -20dBFS（"70dB = 100%"）；系统 50% → 约 -26dBFS（"35dB"）。
         *    系统主音量是播放链路末端的衰减器，数字增益在它之前；把目标按系统比例缩放，
         *    补偿量就不会抵消系统音量——系统 10% 时绝不会补出 80% 的效果。
         * ② 双向归一化：normDb = clamp(targetDb - 实测电平, -MAX_CUT_DB, +MAX_BOOST_DB)。
         *    声音小的加、声音大的减，所有语音对齐同一恒定水准（对应"70dB 基准"）。
         * ③ 叠乘用户语音增益（50~500%，默认 120%），用户仍可手动微调。
         */
        /*
         * 12-16 马先生：视频声音够大（系统音量按视频调的），但语音消息特别小，
         * 增益拉到 200% 也"有效果但不明显"。根因是归一化把语音主动压到 ×0.25~0.49，
         * 用户增益只是乘在这个被压过的值上，绝对量仍小。
         *
         * ⚠️ 马先生 12-16 定：**归一化这套先不用，但代码保留在系统内，以后要用了再说**；
         * 不要加开关。所以原算法整体留在下方注释里（一段不改），当前 normDb 恒为 0，
         * 语音只按用户语音增益播放 → 50~500% 的调节幅度才明显。
         * 以后要恢复，把下面这段取消注释、并删掉 normDb=0 这行即可。
         *
         * 原响度归一化算法（12-15，暂不启用，保留备查）：
         *   float ratio = systemVolumeRatio();
         *   float targetDb = TARGET_RMS_DB + (ratio > 0 ? (float) (20 * Math.log10(ratio)) : -MAX_BOOST_DB);
         *   normDb = Math.max(-MAX_CUT_DB, Math.min(MAX_BOOST_DB, targetDb - rmsDb));
         */
        float normDb = 0f;
        float factor = (float) Math.pow(10, normDb / 20f) * (ChatConfig.voiceGain() / 100f);
        if (Math.abs(factor - 1f) < 0.01f) return;
        LoudnessEnhancer le = null;
        try {
            if (factor < 1f) {
                player.setVolume(factor, factor);
                DebugLog.d("Chat", "语音按用户增益衰减 ×" + factor + "（增益=" + ChatConfig.voiceGain() + "%）");
            } else {
                int sid = player.getAudioSessionId();
                if (sid == 0) return; // 0 是全局 output mix，需要额外权限；别动它，按原始音量播
                int mb = (int) (2000 * Math.log10(factor)); // dB*100 = mB
                le = new LoudnessEnhancer(sid);
                le.setTargetGain(mb);
                le.setEnabled(true);
                enhancer = le;
                DebugLog.d("Chat", "语音用户增益 " + ChatConfig.voiceGain() + "% → +" + mb + "mB");
            }
        } catch (Throwable ignored) {
            // 部分盒子 / 老系统没有响度增强效果：退回原始音量，不影响这条语音正常播。
            if (le != null) {
                try {
                    le.release();
                } catch (Throwable ignored2) {
                }
            }
            releaseEnhancer();
            // 日志别带异常类名，否则会被「运行报错上报」误判成崩溃，周期性生成误报
            DebugLog.d("Chat", "语音增益不可用，按原始音量播放");
        }
    }

    /**
     * 数字降噪（马先生 2026-12-15）：用系统内置 NoiseSuppressor 过滤语音里的杂波 / 环境杂音、
     * 保留主要人声，附着到本条语音的 audioSession，并在响度增益之前创建（effect 链按创建顺序，
     * 先降噪再增益才不会把底噪一起放大）。
     * 说明：NS 本质是采集端预处理 effect，部分设备的 audio HAL 只允许挂在 AudioRecord 上，
     * 播放 session 上 create 会返回 null —— 这类设备静默按原音播放，不影响语音正常播。
     * 任何异常都兜住，绝不让降噪把播放搞崩。
     */
    private void applyNoiseSuppressor() {
        if (player == null) return;
        android.media.audiofx.NoiseSuppressor ns = null;
        try {
            int sid = player.getAudioSessionId();
            if (sid == 0) return; // 全局 output mix 需要额外权限，别动它
            ns = android.media.audiofx.NoiseSuppressor.create(sid);
            if (ns == null) return; // 设备/会话不支持：静默按原音播放，别每条刷日志
            ns.setEnabled(true);
            suppressor = ns;
            ns = null; // 已托管给字段，别在 finally 里误释放
            DebugLog.d("Chat", "语音降噪：已启用人声降噪");
        } catch (Throwable ignored) {
            // 日志别带异常类名，避免被「运行报错上报」误判成崩溃
        } finally {
            // create 成功但 setEnabled 失败时，局部变量还没交给字段，这里收掉别漏
            if (ns != null) {
                try { ns.release(); } catch (Throwable ignored) { }
            }
        }
    }

    private void releaseSuppressor() {
        if (suppressor != null) {
            try {
                suppressor.release();
            } catch (Throwable ignored) {
            }
            suppressor = null;
        }
    }

    private void releaseEnhancer() {
        if (enhancer != null) {
            try {
                enhancer.release();
            } catch (Throwable ignored) {
            }
            enhancer = null;
        }
    }

    /** 一条播完 / 失败：连播自动接下一条；失败也不卡住整串，但连续失败多次就收尾 */
    private void onItemEnded(boolean ok) {
        synchronized (chain) {
            if (!chaining) {
                // 单条播放结束：清掉状态，下次点同一条能正常重播，不会被误当作「再点一次就停」
                active = false;
                current = null;
                notifyPlaying(null); // 倒计时结束，气泡恢复时长
                endAutoAssist(); // 自动播放那一条播完了，播放页恢复影片
                return;
            }
            failStreak = ok ? 0 : failStreak + 1;
            if (failStreak >= 3) {
                DebugLog.d("Chat", "语音连播连续失败，结束");
                finishChain();
                return;
            }
            chainIndex++;
            if (chainIndex >= chain.size()) {
                DebugLog.d("Chat", "语音连播结束 共=" + chain.size());
                finishChain();
                return;
            }
            playInternal(chain.get(chainIndex), true); // 连播续播的下一条：先响启麦音再播，形成两条之间的间隔
        }
    }

    /** 仅在持有 chain 锁时调用 */
    private void finishChain() {
        endAutoAssist(); // 连播整串结束，务必把其它 App 的音量还回去（不能只靠单条结束分支）
        chaining = false;
        active = false;
        chain.clear();
        chainIndex = -1;
        current = null;
        notifyPlaying(null); // 连播结束，气泡恢复时长
        ChainListener l = chainListener == null ? null : chainListener.get();
        if (l != null) main.post(() -> l.onChainItem(null)); // null = 连播结束
    }

    /** 停止并释放当前播放，同时终止连播、作废在途的下载/解码回调 */
    public void stop() {
        token.incrementAndGet();
        resetChain();
        notifyPlaying(null); // 手动停掉，气泡恢复时长
        endAutoAssist(); // 中途被停掉也要恢复影片，别让视频一直暂停 / 低音量
        main.post(this::release);
    }

    /**
     * 手动「清除交流模块缓存」：先停掉正在播的语音，再删掉解密出来的 .m4a 明文临时文件。
     * 语音密文在 ChatLimits.dir() 由 ChatManager.clearCache() 统一删，这里只管 cacheDir 下
     * 「32 位 fileId + .m4a」这类明文，避免误删其它模块放在 cacheDir 的音频。返回删除数量。
     */
    public static int clearDecoded(Context ctx) {
        get().stop();
        return deleteDecodedFiles(ctx, null);
    }

    /** 按频道清理：只删该频道引用到的语音明文临时文件，其它频道正在听的不动 */
    public static int deleteDecoded(Context ctx, java.util.Collection<String> ids) {
        return deleteDecodedFiles(ctx, ids);
    }

    /** ids 为 null 表示全部删除 */
    private static int deleteDecodedFiles(Context ctx, java.util.Collection<String> ids) {
        File[] files = ctx.getApplicationContext().getCacheDir().listFiles();
        if (files == null) return 0;
        java.util.Set<String> idSet = ids == null ? null : new java.util.HashSet<>(ids);
        int n = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.length() != 36 || !name.endsWith(".m4a")) continue;
            String id = name.substring(0, 32);
            if (!id.matches("[0-9a-fA-F]{32}")) continue;
            if (idSet != null && !idSet.contains(id)) continue;
            if (f.delete()) n++;
        }
        return n;
    }

    private void release() {
        releaseEnhancer(); // 先撤掉附着在旧 audioSession 上的增益器，别串到下一条 / 别的播放
        releaseSuppressor(); // 降噪器同理，跟着这一条语音一起释放
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }
}
