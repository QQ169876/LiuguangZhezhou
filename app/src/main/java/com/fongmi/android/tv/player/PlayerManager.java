package com.fongmi.android.tv.player;
import java.util.Collections;

import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaChapter;
import androidx.media3.common.MediaEdition;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.CueGroup;
import androidx.media3.ui.danmaku.DanmakuConfig;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Danmaku;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.player.effect.PlayerEffectManager;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.engine.PlayerEngineFactory;
import com.fongmi.android.tv.player.exo.ExoMediaSourceFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.player.parse.ParseJob;
import com.fongmi.android.tv.player.sync.SubtitleAutoSync;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.setting.DanmakuSetting;
import com.fongmi.android.tv.setting.DecodeSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.SpeedSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PlayWatchdog;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;
import com.google.common.net.HttpHeaders;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class PlayerManager implements ParseCallback {

    private final PlayerEffectManager effects;
    private final Runnable runnable;
    private final Callback callback;
    private PendingPreload pendingPreload;
    private PlayerEngine engine;
    private VideoSize videoSize;
    private ParseJob parseJob;
    private PlaySpec spec;
    private Player player;

    private DanmakuConfig danmakuConfig;
    private long pendingStartPositionMs;
    private boolean danmakuEnabled;
    private boolean initTrack;
    private int sourceRetry;
    private int decode;
    private long lastStop; // 上次停播时间：换源/切线后的下一次起播要和它拉开距离

    public PlayerManager(Callback callback) {
        this.callback = callback;
        // 沿用本机最后一次手动选的软 / 硬解（马先生 2026-12-04）：不再每部剧都回到硬解重切一次。
        // 从没切过的设备读到默认硬解，行为不变；这个值只存本机，不参与任何同步（见 DecodeSetting）。
        // 仍然只认播放页的手动选择，不会根据解码失败 / 丢帧自动改。
        this.decode = DecodeSetting.getLastDecode();
        DebugLog.d("Player", "沿用本机上次解码方式=" + (decode == PlayerEngine.SOFT ? "软解" : "硬解") + "（只在本机记，不参与同步）");
        this.runnable = this::onPlayTimeout;
        this.pendingStartPositionMs = C.TIME_UNSET;
        this.engine = PlayerEngineFactory.create(decode, listener);
        this.effects = new PlayerEffectManager(() -> engine);
        this.danmakuConfig = DanmakuSetting.getConfig();
        this.danmakuEnabled = DanmakuSetting.isShow();
        this.player = engine.getPlayer();
    }

    public void release() {
        App.removeCallbacks(runnable);
        PlayWatchdog.stop();
        SubtitleAutoSync.get().stop();
        if (player != null) player.removeListener(listener);
        if (engine != null) engine.release();
        engine = null;
        player = null;
    }

    public Player getPlayer() {
        return player;
    }

    private void setPlayer(Player player) {
        this.player = player;
        callback.onPlayerRebuild(player);
    }

    public Tracks getCurrentTracks() {
        return player.getCurrentTracks();
    }

    public int getAudioChannelCount() {
        return engine == null ? Format.NO_VALUE : engine.getAudioChannelCount();
    }

    public List<MediaChapter> getCurrentMediaChapters() {
        return player.getCurrentMediaChapters();
    }

    public List<MediaEdition> getCurrentMediaEditions() {
        return player.getCurrentMediaEditions();
    }

    public MediaItem getCurrentMediaItem() {
        return player.getCurrentMediaItem();
    }

    public int getPlaybackState() {
        return player.getPlaybackState();
    }

    public boolean isPlaying() {
        return player.isPlaying();
    }

    public boolean isReleased() {
        return player == null;
    }

    public String getUrl() {
        return spec != null ? spec.getUrl() : null;
    }

    public String getKey() {
        return spec != null ? spec.getKey() : null;
    }

    public List<Danmaku> getDanmakus() {
        return spec != null ? spec.getDanmakus() : Collections.emptyList();
    }

    /** 外挂字幕清单：多机同步要把它一并带给接收端，那边才有得挂 */
    public List<Sub> getSubs() {
        List<Sub> subs = spec == null ? null : spec.getSubs();
        return subs == null ? Collections.emptyList() : subs;
    }

    private void notifyDanmakuSourceChanged() {
        callback.onDanmakuSourceChanged(getSelectedDanmakuUri());
    }

    public MediaMetadata getMetadata() {
        return spec != null ? spec.getMetadata() : null;
    }

    public String getMediaTitle() {
        MediaMetadata metadata = getMetadata();
        if (metadata == null) return "";
        CharSequence title = !TextUtils.isEmpty(metadata.displayTitle) ? metadata.displayTitle : metadata.title;
        if (TextUtils.isEmpty(title)) title = metadata.artist;
        return TextUtils.isEmpty(title) ? "" : title.toString();
    }

    public void setMetadata(@NonNull MediaMetadata metadata) {
        if (spec == null || metadata.equals(spec.getMetadata())) return;
        spec.setMetadata(metadata);
        if (TextUtils.isEmpty(spec.getUrl())) return;
        MediaItem current = player.getCurrentMediaItem();
        if (current != null) player.replaceMediaItem(player.getCurrentMediaItemIndex(), current.buildUpon().setMediaMetadata(metadata).build());
    }

    public Map<String, String> getHeaders() {
        return spec == null || spec.getHeaders() == null ? new HashMap<>() : spec.getHeaders();
    }

    public float getSpeed() {
        return player.getPlaybackParameters().speed;
    }

    public boolean isEmpty() {
        return spec == null || TextUtils.isEmpty(spec.getUrl());
    }

    public boolean hasPlaySpec() {
        return spec != null;
    }

    /**
     * 能不能提前把下一集的**流数据**取下来：只有 Exo 那套有这个能力（DefaultPreloadManager），
     * MPV/IJK 做不到。注意这里不看「预加载」总开关——那个管的是整片往磁盘缓存，
     * 跟「下一集预读」是两码事，别再捆在一起。
     */
    public boolean canPreloadNext() {
        return canPrefetchNext() && engine != null && engine.getType() == PlayerEngine.Type.EXO;
    }

    /**
     * 能不能提前把下一集的**播放地址**问出来。不管用哪个内核都行：问地址只是多一趟站点请求，
     * 切集时就能省掉那两三秒的解析等待，这是最划算的一步。
     */
    public boolean canPrefetchNext() {
        return PreloadSetting.isNextEpisodeEnabled() && !isLive();
    }

    public boolean isPortrait() {
        return getVideoHeight() > getVideoWidth();
    }

    public boolean isLandscape() {
        return getVideoWidth() > getVideoHeight();
    }

    public boolean isLive() {
        return player.getCurrentMediaItem() != null && player.isCurrentMediaItemLive();
    }

    public boolean isVod() {
        return player.getCurrentMediaItem() != null && !player.isCurrentMediaItemLive();
    }

    public boolean haveTrack(int type) {
        return TrackUtil.count(getCurrentTracks(), type) > 0;
    }

    public boolean haveEdition() {
        return !getCurrentMediaEditions().isEmpty();
    }

    public boolean haveChapter() {
        return !getCurrentMediaChapters().isEmpty();
    }

    public boolean haveDanmaku() {
        return spec != null && spec.getSelectedDanmaku() != null;
    }

    public boolean canSetOpening(long position, long duration) {
        return position > 0 && duration > 0 && position <= Constant.getOpEdLimit(duration);
    }

    public boolean canSetEnding(long position, long duration) {
        return position > 0 && duration > 0 && duration - position <= Constant.getOpEdLimit(duration);
    }

    public int getVideoWidth() {
        return videoSize == null ? 0 : videoSize.width;
    }

    public int getVideoHeight() {
        return videoSize == null ? 0 : videoSize.height;
    }

    public long getPosition() {
        return player.getCurrentPosition();
    }

    public String getSizeText() {
        return (getVideoWidth() == 0 && getVideoHeight() == 0) ? "" : getVideoWidth() + " x " + getVideoHeight();
    }

    public String getDecodeText() {
        return ResUtil.getStringArray(R.array.select_decode)[decode];
    }

    public boolean canSetAudioSetting() {
        return effects.canSetAudioSetting();
    }

    public AudioEffectBands getAudioSettingBands() {
        return effects.getAudioSettingBands();
    }

    public int getAudioSettingError() {
        return effects.getAudioSettingError();
    }

    public boolean canSetVideoSetting() {
        return effects.canSetVideoSetting();
    }

    public int getVideoSettingError() {
        return effects.getVideoSettingError();
    }

    public boolean supportsVideoSharpness() {
        return effects.supportsVideoSharpness();
    }

    public int getEngine() {
        return isMpvEngine() ? PlayerSetting.ENGINE_MPV : PlayerSetting.ENGINE_EXO;
    }

    public void setEngine(int targetEngine) {
        PlayerSetting.putEngine(targetEngine);
        if (isEmpty() || PlayerEngineFactory.matches(engine, spec)) return;
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(player);
        startCurrent(snapshot.positionMs());
        snapshot.restore(player);
    }

    /**
     * 自动缓冲：卡顿达标后只针对当前视频提升缓冲（马先生 2026-11-09）。
     * LoadControl 在播放器构建时就固定了，运行中改不了，所以照 setEngine 那条成熟路径
     * 用新的缓冲倍率重建一次播放会话，再从原位置续播；用户设置里的值一个字都不动。
     */
    public void rebuildForBuffer() {
        if (spec == null || engine == null || player == null) return;
        long position = getPosition();
        boolean playing = player.getPlayWhenReady();
        PlayerEngine old = engine;
        player.removeListener(listener);
        engine = PlayerEngineFactory.create(decode, spec, listener);
        setPlayer(engine.getPlayer());
        if (old != null) old.release();
        startCurrent(position);
        if (!playing && player != null) player.pause();
        DebugLog.d("Player", "自动缓冲：已用更大缓冲重建播放会话，续播 " + position + "ms");
    }

    public String getPositionTime(long delta) {
        return Util.timeMs(Math.clamp(getPosition() + delta, 0, Math.max(0, getDuration())));
    }

    public long getDuration() {
        return player.getDuration();
    }

    public String getDurationTime() {
        return Util.timeMs(Math.max(0, getDuration()));
    }

    public void setSub(Sub sub) {
        if (sub == null || sub.isEmpty()) return;
        if (spec != null) spec.setSub(sub);
        if (engine.addSubtitle(sub)) {
            play();
            prepareSubtitleAutoSync(); // 换了字幕就重新对一次时间轴，外挂字幕最常错的就是这个
        } else {
            startCurrent();
        }
    }

    public void setFormat(String format) {
        if (spec != null) spec.setFormat(format);
        startCurrent();
    }

    public void selectChapter(MediaChapter chapter) {
        player.selectChapter(chapter);
    }

    public void selectEdition(MediaEdition edition) {
        player.selectEdition(edition);
    }

    public void setDanmakuConfig(DanmakuConfig config) {
        danmakuConfig = config;
        callback.onDanmakuConfigChanged(danmakuConfig);
    }

    public void setDanmakuEnabled(boolean enabled) {
        if (danmakuEnabled == enabled) return;
        danmakuEnabled = enabled;
        callback.onDanmakuEnabledChanged(danmakuEnabled);
    }

    public void setSubtitleSettingStyle() {
        if (engine != null) engine.setSubtitleStyle();
    }

    public void sendDanmaku(String text) {
        callback.onDanmakuSent(text);
    }

    public float setSpeed(float speed) {
        if (!player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return getSpeed();
        player.setPlaybackParameters(player.getPlaybackParameters().withSpeed(SpeedSetting.clamp(speed)));
        return getSpeed();
    }

    public float toggleSpeed() {
        return setSpeed(getSpeed() == 1 ? SpeedSetting.getLongPress() : 1);
    }

    public boolean supportsSkipSilence() {
        return effects.supportsSkipSilence();
    }

    public boolean isSkipSilence() {
        return effects.isSkipSilence();
    }

    public void setSkipSilenceEnabled(boolean enabled) {
        effects.setSkipSilenceEnabled(enabled);
    }

    public void setTrack(List<Track> tracks) {
        if (!tracks.isEmpty()) TrackUtil.setTrackSelection(player, tracks);
    }

    public void setVideoSetting(int preset) {
        effects.setVideoSetting(preset);
    }

    public void refreshVideoSetting() {
        effects.refreshVideoSetting();
    }

    public void previewVideoSetting(boolean original) {
        effects.previewVideoSetting(original);
    }

    public void setAudioSetting(int preset) {
        effects.setAudioSetting(preset);
    }

    public void refreshAudioSetting() {
        effects.refreshAudioSetting();
    }

    public void previewAudioSetting(boolean original) {
        effects.previewAudioSetting(original);
    }

    private boolean isMpvEngine() {
        return engine != null && engine.getType() == PlayerEngine.Type.MPV;
    }

    public void play() {
        player.play();
    }

    public void pause() {
        player.pause();
    }

    public void stop() {
        App.removeCallbacks(runnable); // 起播超时必须一起取消，否则退出后计时一到照样报「播放超时」去自动换源
        // 这里不能撤看门狗标记：换线路/换源都会走 stop，撤了就认不出「播着播着没了」
        lastStop = System.currentTimeMillis();
        SubtitleAutoSync.get().stop();
        engine.stop();
        stopParse();
    }

    public void clearMediaItems() {
        player.clearMediaItems();
    }

    public boolean isRepeatOne() {
        return player.getRepeatMode() == Player.REPEAT_MODE_ONE;
    }

    public void setRepeatOne(boolean repeat) {
        player.setRepeatMode(repeat ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
    }

    public void replay(long positionMs) {
        if (positionMs == C.TIME_UNSET) player.seekToDefaultPosition();
        else player.seekTo(positionMs);
        player.play();
    }

    public void seekTo(long time) {
        player.seekTo(time);
    }

    public long getTextOffsetMs() {
        return player.isCommandAvailable(Player.COMMAND_GET_TEXT_OFFSET) ? player.getTextOffsetMs() : 0;
    }

    public void setTextOffsetMs(long offsetMs) {
        if (player.isCommandAvailable(Player.COMMAND_SET_TEXT_OFFSET)) player.setTextOffsetMs(offsetMs);
    }

    /** 起播/换集时把这部片子记下来的字幕时间轴偏移套回去 */
    public void applySubtitleOffset() {
        if (player == null || !player.isCommandAvailable(Player.COMMAND_SET_TEXT_OFFSET)) return;
        player.setTextOffsetMs(SubtitleSetting.getOffsetMs(getKey()));
    }

    /**
     * 字幕时间轴自动校准：开一轮音频采样，听着听着就能算出字幕差了多少。
     * 直播没有时间轴可对、本地文件没有稳定片名，这两种直接跳过。
     */
    private void prepareSubtitleAutoSync() {
        if (isLive()) {
            SubtitleAutoSync.get().stop();
            return;
        }
        SubtitleAutoSync.get().start(player, getSyncKey(), SubtitleSetting.getOffsetMs(getKey()));
    }

    /**
     * 自动校准的"记得住"用的键：挂了外挂字幕就把字幕地址也算进去。
     * 换一条字幕等于换一份时间轴，当然得重新对一次，不能拿上一条字幕的结论糊过去。
     */
    private String getSyncKey() {
        String key = getKey();
        List<Sub> subs = spec == null ? null : spec.getSubs();
        String url = (subs == null || subs.isEmpty()) ? null : subs.get(0).getUrl();
        if (TextUtils.isEmpty(key) || TextUtils.isEmpty(url)) return key;
        return key + "##" + url;
    }

    public long getAudioOffsetMs() {
        return player.isCommandAvailable(Player.COMMAND_GET_AUDIO_OFFSET) ? player.getAudioOffsetMs() : 0;
    }

    public void setAudioOffsetMs(long offsetMs) {
        if (player.isCommandAvailable(Player.COMMAND_SET_AUDIO_OFFSET)) player.setAudioOffsetMs(offsetMs);
    }

    public void reset() {
        App.removeCallbacks(runnable);
        sourceRetry = 0;
    }

    public void clear() {
        spec = null;
    }

    public boolean preload(PlaySpec spec, long startPositionMs) {
        if (!canPreloadNext() || spec == null || !PlayerEngineFactory.matches(engine, spec)) return false;
        pendingPreload = new PendingPreload(spec.checkUa(), Math.max(0, startPositionMs));
        startPreloadIfReady();
        return true;
    }

    public void clearPreload() {
        pendingPreload = null;
        if (engine != null) engine.clearPreload();
    }

    public void resetTrack() {
        TrackUtil.reset(player);
    }

    public void toggleDecode() {
        int next = isHard() ? PlayerEngine.SOFT : PlayerEngine.HARD;
        setDecode(next);
    }

    /** Bad HTTP Status：清缓存后按当前进度重新请求一次；只自动重试一次，避免死循环。 */
    private void handleRetrySource(PlaybackException e) {
        if (spec == null || ++sourceRetry > 1) {
            callback.onError(engine.getErrorMessage(e));
            return;
        }
        DebugLog.d("Player", "Bad HTTP，清缓存重连 " + spec.getUrl());
        ExoMediaSourceFactory.clearCache();
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(player);
        startCurrent(snapshot.positionMs());
        snapshot.restore(player);
    }

    private void setDecode(int decode) {
        this.decode = decode;
        DecodeSetting.putLastDecode(decode); // 手动切一次就记住，之后所有剧集 / 重启都沿用
        if (engine != null) {
            // EXO 的 RenderersFactory 在 player 创建时就固定了，软硬解要真正生效必须重建 engine
            if (engine.getType() == PlayerEngine.Type.EXO && spec != null) rebuildExoForDecode();
            else engine.setDecode(decode);
        }
        callback.onDecodeChanged();
    }

    private void rebuildExoForDecode() {
        PlaybackSnapshot snapshot = PlaybackSnapshot.capture(player);
        if (player != null) player.removeListener(listener);
        PlayerEngine old = engine;
        engine = PlayerEngineFactory.create(decode, PlayerEngine.Type.EXO, listener); // 明确锁 EXO，别被全局引擎设置带跑
        setPlayer(engine.getPlayer());
        old.release();
        startCurrent(snapshot.positionMs());
        snapshot.restore(player);
    }

    private boolean isHard() {
        return decode == PlayerEngine.HARD;
    }

    /**
     * 把播放异常里的解码器信息挖出来：哪个 codec、什么格式、OMX 诊断码。
     * 老盒子（MStar 这类）的 OMX 崩起来不看这个就是在猜。
     */
    private static String codecDiag(PlaybackException e) {
        StringBuilder sb = new StringBuilder(e.getErrorCodeName());
        try {
            Throwable t = e;
            while (t != null) {
                if ("MediaCodecRendererException".equals(t.getClass().getSimpleName())) {
                    sb.append(" codec=").append(field(t, "codecInfo")); // 包私有类，只能反射挖
                    sb.append(" mime=").append(field(t, "mimeType"));
                    sb.append(" diag=").append(field(t, "diagnosticInfo"));
                } else if (t instanceof android.media.MediaCodec.CodecException ce) {
                    sb.append(" codecErr=0x").append(Integer.toHexString(ce.getErrorCode()));
                    if (ce.getDiagnosticInfo() != null) sb.append(" diag=").append(ce.getDiagnosticInfo());
                }
                t = t.getCause();
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /** 反射读字段：codecInfo 再往里挖一层 name，别的直接 toString */
    private static Object field(Object o, String name) {
        try {
            java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            Object v = f.get(o);
            if (v == null) return "?";
            if ("codecInfo".equals(name)) {
                try {
                    java.lang.reflect.Field nf = v.getClass().getDeclaredField("name");
                    nf.setAccessible(true);
                    return nf.get(v);
                } catch (Throwable ignored) {
                }
            }
            return v;
        } catch (Throwable e) {
            return "?";
        }
    }

    private void onPlayTimeout() {
        DebugLog.d("Player", "起播超时");
        callback.onError(ResUtil.getString(R.string.error_play_timeout));
        stop();
    }

    private void ensureEngine(PlaySpec spec) {
        if (PlayerEngineFactory.matches(engine, spec)) return;
        PlayerEngine old = engine;
        // 判空防崩（2026-11-03 华为 TV 的崩溃）：起播前 400ms 的缓一缓重入在播放器已释放后才回来，
        // 这时 player/engine 都是 null，直接 removeListener 就空指针了
        if (player != null) player.removeListener(listener);
        engine = PlayerEngineFactory.create(decode, spec, listener);
        setPlayer(engine.getPlayer());
        if (old != null) old.release();
    }

    public void browse(PlaySpec spec, long startPositionMs) {
        reset();
        clear();
        stopParse();
        start(spec, Constant.TIMEOUT_PLAY, startPositionMs);
    }

    public void start(PlaySpec spec, long timeout) {
        start(spec, timeout, C.TIME_UNSET);
    }

    public void start(PlaySpec spec, long timeout, long startPositionMs) {
        this.spec = spec;
        sourceRetry = 0; // 新起播/换集重新给一次自动重连额度
        com.fongmi.android.tv.setting.BufferBoost.begin(spec == null ? null : spec.getUrl()); // 换了视频才清零；同一视频重建不清
        setMediaItem(timeout, startPositionMs);
    }

    public void parse(String key, Result result, boolean useParse, MediaMetadata metadata) {
        parse(key, result, useParse, metadata, C.TIME_UNSET);
    }

    public void parse(String key, Result result, boolean useParse, MediaMetadata metadata, long startPositionMs) {
        stopParse();
        pendingStartPositionMs = startPositionMs;
        spec = PlaySpec.fromParse(result, key, metadata);
        parseJob = ParseJob.create(this).start(result, useParse);
    }

    private void stopParse() {
        if (parseJob != null) parseJob.stop();
        parseJob = null;
        pendingStartPositionMs = C.TIME_UNSET;
    }

    private void setMediaItem(long timeout, long startPositionMs) {
        if (spec == null || spec.getUrl() == null) return;
        if (engine == null) return; // 已释放（页面退了）：迟到的重入别再起播，release 里的 removeCallbacks 拦不到 400ms 那个
        long delta = System.currentTimeMillis() - lastStop;
        if (delta < 400) { // 刚停过：老 codec 的 release 还在路上，缓一缓再压下一个
            DebugLog.d("Player", "距上次停播 " + delta + "ms，缓到 400ms 再起播");
            App.post(() -> setMediaItem(timeout, startPositionMs), 400 - delta);
            return;
        }
        ensureEngine(spec.checkUa());
        pendingPreload = null;
        initTrack = false;
        engine.start(spec, startPositionMs);
        applySubtitleOffset(); // 这部片子以前调过字幕时间轴就先套上，别让人每集重调一遍
        prepareSubtitleAutoSync(); // 没校准过的片子，顺手听一段音频把字幕时间轴对一下
        notifyDanmakuSourceChanged();
        PlayWatchdog.start(engine.getType().name(), spec.getUrl()); // 播放留下痕迹，native 崩也能事后认出来
        DebugLog.d("Player", "起播 engine=" + engine.getType().name() + " url=" + spec.getUrl());
        App.post(runnable, timeout);
        callback.onPrepare();
    }

    private void startCurrent() {
        startCurrent(getPosition());
    }

    private void startCurrent(long startPositionMs) {
        setMediaItem(Constant.TIMEOUT_PLAY, startPositionMs);
    }

    private void startPreloadIfReady() {
        PendingPreload preload = pendingPreload;
        if (preload == null || player.getPlaybackState() != Player.STATE_READY) return;
        pendingPreload = null;
        engine.preload(preload.spec(), preload.startPositionMs());
    }

    @Nullable
    public Uri getSelectedDanmakuUri() {
        Danmaku item = spec != null ? spec.getSelectedDanmaku() : null;
        return item == null ? null : item.getUri();
    }

    public void setDanmaku(Danmaku item) {
        if (spec == null) return;
        spec.selectDanmaku(item);
        notifyDanmakuSourceChanged();
    }

    public void toggleDanmaku(Danmaku item) {
        if (spec == null) return;
        spec.toggleDanmaku(item);
        notifyDanmakuSourceChanged();
    }

    public void addDanmaku(Danmaku item) {
        if (spec != null) spec.addDanmaku(item);
    }

    @Override
    public void onParseSuccess(Map<String, String> headers, String url, String from) {
        if (!TextUtils.isEmpty(from)) Notify.show(ResUtil.getString(R.string.parse_from, from));
        if (headers != null) headers.remove(HttpHeaders.RANGE);
        if (spec != null) spec.setHeaders(headers);
        if (spec != null) spec.setUrl(url);
        startCurrent(pendingStartPositionMs);
        pendingStartPositionMs = C.TIME_UNSET;
    }

    @Override
    public void onParseError() {
        pendingStartPositionMs = C.TIME_UNSET;
        callback.onError(ResUtil.getString(R.string.error_play_parse));
    }

    public interface Callback {

        void onPrepare();

        void onTracksChanged();

        void onDecodeChanged();

        void onMediaOptionsChanged();

        void onError(String msg);

        void onPlayerRebuild(Player newPlayer);

        void onDanmakuSourceChanged(Uri uri);

        void onDanmakuConfigChanged(DanmakuConfig config);

        void onDanmakuEnabledChanged(boolean enabled);

        void onDanmakuSent(String text);
    }

    private record PendingPreload(PlaySpec spec, long startPositionMs) {
    }

    private record PlaybackSnapshot(long positionMs, boolean playWhenReady, PlaybackParameters playbackParameters, int repeatMode, float volume, long audioOffsetMs, long textOffsetMs) {

        private static PlaybackSnapshot capture(Player player) {
            float volume = player.isCommandAvailable(Player.COMMAND_GET_VOLUME) ? player.getVolume() : Float.NaN;
            long audioOffsetMs = player.isCommandAvailable(Player.COMMAND_GET_AUDIO_OFFSET) ? player.getAudioOffsetMs() : C.TIME_UNSET;
            long textOffsetMs = player.isCommandAvailable(Player.COMMAND_GET_TEXT_OFFSET) ? player.getTextOffsetMs() : C.TIME_UNSET;
            return new PlaybackSnapshot(player.getCurrentPosition(), player.getPlayWhenReady(), player.getPlaybackParameters(), player.getRepeatMode(), volume, audioOffsetMs, textOffsetMs);
        }

        private void restore(Player player) {
            if (player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) player.setPlaybackParameters(playbackParameters);
            if (player.isCommandAvailable(Player.COMMAND_SET_REPEAT_MODE)) player.setRepeatMode(repeatMode);
            if (!Float.isNaN(volume) && player.isCommandAvailable(Player.COMMAND_SET_VOLUME)) player.setVolume(volume);
            if (audioOffsetMs != C.TIME_UNSET && player.isCommandAvailable(Player.COMMAND_SET_AUDIO_OFFSET)) player.setAudioOffsetMs(audioOffsetMs);
            if (textOffsetMs != C.TIME_UNSET && player.isCommandAvailable(Player.COMMAND_SET_TEXT_OFFSET)) player.setTextOffsetMs(textOffsetMs);
            if (player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) player.setPlayWhenReady(playWhenReady);
        }
    }

    private final Player.Listener listener = new Player.Listener() {

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY || state == Player.STATE_ENDED) App.removeCallbacks(runnable);
            if (state == Player.STATE_READY) startPreloadIfReady();
        }

        @Override
        public void onVideoSizeChanged(@NonNull VideoSize size) {
            videoSize = size;
        }

        @Override
        public void onTracksChanged(@NonNull Tracks tracks) {
            if (tracks.isEmpty() || initTrack) return;
            setTrack(Track.find(getKey()));
            applySubtitleOffset(); // 外挂字幕是后挂上来的，等轨道出来再套一次才稳
            callback.onTracksChanged();
            initTrack = true;
        }

        @Override
        public void onCues(@NonNull CueGroup cueGroup) {
            SubtitleAutoSync.get().onCues(cueGroup);
        }

        @Override
        public void onMediaChaptersChanged(@NonNull List<MediaChapter> chapters) {
            callback.onMediaOptionsChanged();
        }

        @Override
        public void onMediaEditionsChanged(@NonNull List<MediaEdition> editions) {
            callback.onMediaOptionsChanged();
        }

        @Override
        public void onPlayerError(@NonNull PlaybackException e) {
            if (spec == null) return;
            DebugLog.d("Player", "播放异常 " + codecDiag(e));
            PlayerEngine.ErrorAction action = engine.handleError(e);
            if (action != PlayerEngine.ErrorAction.RECOVERED) App.removeCallbacks(runnable);
            switch (action) {
                case RETRY_SOURCE -> handleRetrySource(e);
                case RECOVERED -> notifyDanmakuSourceChanged();
                case FATAL -> callback.onError(engine.getErrorMessage(e));
            }
        }
    };
}
