package com.fongmi.android.tv.ui.activity;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.os.IBinder;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.view.ViewGroup;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.media3.common.C;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;
import androidx.media3.ui.PlayerSeekView;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.TimeBar;
import androidx.media3.ui.danmaku.DanmakuConfig;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.chat.ChatEvent;
import com.fongmi.android.tv.databinding.ViewPlayerOsdBinding;
import com.fongmi.android.tv.playback.PlaybackIntent;
import com.fongmi.android.tv.playback.vod.VodPlaybackHost;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.ui.PlayerRotate;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.setting.BufferBoost;
import com.fongmi.android.tv.setting.DanmakuSetting;
import com.fongmi.android.tv.setting.ScreenSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PlayWatchdog;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.net.OkHttp;
import com.google.common.util.concurrent.ListenableFuture;

import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public abstract class PlaybackActivity extends BaseActivity implements MediaController.Listener, Player.Listener, ServiceConnection {

    private final List<ServiceReadyObserver<?>> serviceReadyObservers = new ArrayList<>();
    private final List<Runnable> foreverObserverRemovers = new ArrayList<>();
    private ListenableFuture<MediaController> mControllerFuture;
    private MediaController mController;
    private PlaybackService mService;
    private boolean initialized;
    private boolean audioOnly;
    private boolean scrubbing;
    private boolean redirect;
    private boolean bound;
    private boolean stop;
    private boolean lock;
    private boolean leaving;   // 页面正在退出：这之后的播放错误一律不当事故处理
    private int appliedRotate = -1; // 画面旋转上一次真正套上去的角度（-1 = 还没套过），用来判断要不要动缩放
    private long uiBusyUntil;  // 刚动过播放器视图（进出全屏/卸载）的抖动窗口

    /** 播放页左右键是快进/换台/调进度，不做边界焦点循环（含 Video/Live/Cast/横屏手机播放页） */
    @Override
    protected boolean focusLoopEnabled() {
        return false;
    }

    protected MediaController controller() {
        return mController;
    }

    protected PlaybackService service() {
        return mService;
    }

    protected PlayerManager player() {
        return mService.player();
    }

    protected boolean isRedirect() {
        return redirect;
    }

    protected void setRedirect(boolean redirect) {
        this.redirect = redirect;
        if (mService != null) mService.setNavigationCallback(redirect ? null : getNavigationCallback(), getPlaybackKey());
    }

    protected void updateNavigationKey() {
        updateNavigationKey(getPlaybackKey());
    }

    protected void updateNavigationKey(String key) {
        if (mService != null) mService.setNavigationCallback(getNavigationCallback(), key);
    }

    protected boolean isAudioOnly() {
        return audioOnly;
    }

    protected void setAudioOnly(boolean audioOnly) {
        this.audioOnly = audioOnly;
    }

    protected boolean isStop() {
        return stop;
    }

    protected void setStop(boolean stop) {
        this.stop = stop;
    }

    protected boolean isLock() {
        return lock;
    }

    protected void setLock(boolean lock) {
        this.lock = lock;
    }

    protected abstract PlaybackService.NavigationCallback getNavigationCallback();

    protected abstract PlayerSeekView getSeekView();

    protected abstract PlayerView getPlayerView();

    protected abstract String getPlaybackKey();

    protected boolean isOwner() {
        String key = getPlaybackKey();
        return key == null || (mService != null && key.equals(player().getKey()));
    }

    /** 播放页「显示设置」那一层（OSD）：画面上所有能开关的信息都在这一层里，这里每秒统一刷一次 */
    private ViewPlayerOsdBinding osd;
    private boolean osdNameHidden; // 手机版控制条拉出来时，左上角那份剧名让位，免得跟控制条顶上那份重影
    private java.time.format.DateTimeFormatter dateFormat;
    private java.time.format.DateTimeFormatter clockFormat;

    private final Runnable miniProgressTask = new Runnable() {

        @Override
        public void run() {
            updateScreenOsd();
            App.post(this, 1000);
        }
    };

    /** 各端在 initView 里把画面层里那层 OSD 交上来（widget.osd） */
    protected void setScreenOsd(@Nullable ViewPlayerOsdBinding binding) {
        osd = binding;
        updateScreenOsd();
    }

    /** 手机版专用：控制条出来的时候把左上角那份名字收起来 */
    protected void setOsdNameHidden(boolean hidden) {
        osdNameHidden = hidden;
        updateScreenOsd();
    }

    /**
     * 画面上露什么全由「显示设置」说了算：每条信息一个开关，各占一行并列排着，打开哪个就多露哪个。
     * 播放时长类的（已播 / 剩余 / 进度条）要等播放器真的在播才算得出来；日期和当前时间跟系统走，一直都在。
     */
    protected void updateScreenOsd() {
        ViewPlayerOsdBinding view = osd;
        if (view == null) return;
        boolean playing = hasPlaybackSource();
        long duration = 0;
        long position = 0;
        if (playing) {
            try {
                duration = player().getDuration();
                position = Math.max(0, player().getPosition());
            } catch (Exception ignored) {
                // 播放器还没起来（服务没绑上、刚切了源），这一秒跳过就是了
            }
        }
        // 马先生 2026-11-09：这一层原先也叫 @+id/name，跟播放页详情区的剧名控件撞名，
        // ViewBinding 按布局顺序先绑到画面这层，详情区那个就再也拿不到片名（只显示备注「全集/HD中字」）。
        // OSD 改用 osdName，两边各归各的。
        setOsdText(view.osdName, osdNameHidden ? "" : ScreenSetting.title(metadata()));
        setOsdText(view.size, ScreenSetting.isShowSize() && playing ? sizeText() : "");
        setOsdText(view.date, ScreenSetting.isShowDate() ? java.time.LocalDate.now().format(dateFormat()) : "");
        setOsdText(view.clock, ScreenSetting.isShowClock() ? java.time.LocalTime.now().format(clockFormat()) : "");
        setOsdText(view.played, ScreenSetting.isShowPlayed() && playing ? ResUtil.getString(R.string.screen_played_value, Util.timeMs(position)) : "");
        setOsdText(view.left, ScreenSetting.isShowLeft() && playing && duration > 0 ? ResUtil.getString(R.string.screen_left_value, Util.timeMs(Math.max(0, duration - position))) : "");
        int style = ScreenSetting.getProgressStyle();
        boolean progress = style != ScreenSetting.PROGRESS_OFF && playing && duration > 0;
        setOsdProgress(view.mini, style == ScreenSetting.PROGRESS_MINI && progress, position, duration);
        setOsdProgress(view.full, style == ScreenSetting.PROGRESS_FULL && progress, position, duration);
        updateChatBadge(view);
    }

    /**
     * 全屏观影时画面左上角的「交流未读」角标：跟首页交流图标上那个红点同源
     * （1 条纯红点、2~99 显示条数、超过 99 显示 99+），只作提醒，不要求逐条已读。
     * 显示条件：真的处于全屏播放 + 控制条收起（手机版控制条拉出来时顶部被返回键/标题占着，照 OSD 剧名让位）
     * + 用户开着「首页交流图标显示未读提醒」。打开交流页清零、关掉开关、退出全屏后下一次刷新自动收起。
     * OSD 本来就每秒刷一次，另外 ChatEvent.UNREAD 到达时即时重画，不用等下一秒。
     * 全屏判定沿用项目统一口径：点播页用 isFullscreenForPlayback()（TV 端是「进了全屏播放」才算），
     * 直播 / 投屏页退回 Util.isFullscreen()（TV 本来就是全屏看片）。代码全在 main 包，手机 / TV / 兼容版三端通用。
     */
    private void updateChatBadge(ViewPlayerOsdBinding view) {
        try {
            boolean full = this instanceof VodPlaybackHost
                    ? ((VodPlaybackHost) this).isFullscreenForPlayback()
                    : Util.isFullscreen(this);
            int n = full && !osdNameHidden && ChatConfig.badgeEnabled() ? ChatConfig.unread() : 0;
            if (n <= 0) {
                view.chatBadge.setVisibility(View.GONE);
            } else {
                view.chatBadge.setVisibility(View.VISIBLE);
                view.chatBadge.setText(n == 1 ? "" : (n > 99 ? "99+" : String.valueOf(n)));
            }
        } catch (Throwable ignored) {
        }
    }

    /** 交流未读变化（收到新消息 / 打开交流页清零 / 提醒开关改动）：立即重画左上角角标 */
    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onChatEvent(ChatEvent event) {
        if (event.getType() == ChatEvent.Type.UNREAD && osd != null) updateChatBadge(osd);
        if (event.getType() == ChatEvent.Type.VOICE_ASSIST_START) voiceAssistStart();
        else if (event.getType() == ChatEvent.Type.VOICE_ASSIST_END) voiceAssistEnd();
    }

    /* ---------- 自动播放语音的辅助避让（马先生 2026-12-14） ----------
     * 全屏观影时语音和影片声音会重合、哪个也听不清。交流模块在「自动播放语音」开始/结束
     * 时发 ChatEvent，播放页按 ChatConfig.voiceAssistMode() 二选一：
     *   0 暂停视频：播语音期间暂停视频，播完恢复；
     *   1 压制声音：播语音期间把视频音量降一档，播完恢复原有音量。
     * 只在自动播放链路生效（手动点开语音不发事件）；保存原状态，异常/退页都能兜回来。
     */
    private boolean voiceAssistActive;
    private boolean voiceAssistWasPlaying;
    private float voiceAssistOldVolume = -1f;

    private void voiceAssistStart() {
        if (voiceAssistActive) return; // 已经在避让中，别叠加
        int mode = ChatConfig.voiceAssistMode();
        Player p = null;
        try {
            if (mService != null) p = player().getPlayer();
        } catch (Throwable ignored) {
        }
        if (p == null) return;
        voiceAssistActive = true;
        if (mode == ChatConfig.VOICE_ASSIST_DUCK) {
            // 压制声音：记下原音量，降到原音量的一定比例；不支持音量命令的设备退化为暂停
            if (p.isCommandAvailable(Player.COMMAND_GET_VOLUME) && p.isCommandAvailable(Player.COMMAND_SET_VOLUME)) {
                voiceAssistOldVolume = p.getVolume();
                p.setVolume(voiceAssistOldVolume * ChatConfig.VOICE_ASSIST_DUCK_RATIO);
                DebugLog.d("Chat", "语音辅助：压制视频音量 " + voiceAssistOldVolume + " → " + voiceAssistOldVolume * ChatConfig.VOICE_ASSIST_DUCK_RATIO);
                return;
            }
            // 拿不到音量就退回暂停模式，别静默什么都不做
        }
        // 只有「本来在播、被我们暂停」的情况才在语音播完恢复；
        // 用户本来就手动暂停着（isPlaying=false）→ 播完保持暂停，绝不擅自替用户按播放。
        voiceAssistWasPlaying = p.isPlaying();
        if (voiceAssistWasPlaying) pausePlayback(); // 本来就没在播（用户手动暂停中）：不碰播放状态
        DebugLog.d("Chat", "语音辅助：暂停视频（播完恢复=" + voiceAssistWasPlaying + "）");
    }

    private void voiceAssistEnd() {
        if (!voiceAssistActive) return;
        voiceAssistActive = false;
        if (voiceAssistOldVolume >= 0) {
            try {
                Player p = mService == null ? null : player().getPlayer();
                if (p != null && p.isCommandAvailable(Player.COMMAND_SET_VOLUME)) p.setVolume(voiceAssistOldVolume);
                DebugLog.d("Chat", "语音辅助：恢复视频音量 " + voiceAssistOldVolume);
            } catch (Throwable ignored) {
            }
            voiceAssistOldVolume = -1f;
            return;
        }
        if (voiceAssistWasPlaying) {
            try {
                Player p = mService == null ? null : player().getPlayer();
                // 语音播完时再看一眼：用户在我们自动暂停期间自己按了播放（想边听边看），
                // 此刻已经在播，就别再 play() 一次，更不许把他的意图顶回去。
                // 只有「本来在播 → 被我们暂停 → 用户没动过」才恢复。
                boolean alreadyPlaying = p != null && p.isPlaying();
                if (!alreadyPlaying) {
                    if (mController != null) mController.play();
                    else if (mService != null) player().play();
                    DebugLog.d("Chat", "语音辅助：恢复视频播放");
                } else {
                    DebugLog.d("Chat", "语音辅助：用户已自行恢复播放，不再干预");
                }
            } catch (Throwable ignored) {
            }
        }
        voiceAssistWasPlaying = false;
    }

    private static void setOsdText(TextView view, CharSequence text) {
        view.setText(text);
        view.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }

    private static void setOsdProgress(ProgressBar bar, boolean show, long position, long duration) {
        bar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) bar.setProgress(duration > 0 ? (int) Math.min(1000L, position * 1000L / duration) : 0);
    }

    private java.time.format.DateTimeFormatter dateFormat() {
        if (dateFormat == null) dateFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd", java.util.Locale.getDefault());
        return dateFormat;
    }

    private java.time.format.DateTimeFormatter clockFormat() {
        if (clockFormat == null) clockFormat = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss", java.util.Locale.getDefault());
        return clockFormat;
    }

    @Nullable
    private MediaMetadata metadata() {
        try {
            return player().getMetadata();
        } catch (Exception ignored) {
            return null;
        }
    }

    private String sizeText() {
        try {
            return player().getSizeText();
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 动过播放器视图之后 2 秒内：忽略播放器报的错，别把视图抖动当成播放失败去换源 */
    protected void markUiBusy() {
        uiBusyUntil = System.currentTimeMillis() + 2000;
    }

    protected boolean isUiBusy() {
        return System.currentTimeMillis() < uiBusyUntil;
    }

    protected boolean isBindingOwner() {
        return mService != null && mService.ownsBinding(getNavigationCallback());
    }

    protected boolean hasPlaybackSource() {
        return mService != null && isOwner() && !player().isEmpty();
    }

    protected <T> void observeForever(LiveData<T> liveData, Observer<T> observer) {
        liveData.observeForever(observer);
        foreverObserverRemovers.add(() -> liveData.removeObserver(observer));
    }

    protected <T> void observeWhenServiceReady(LiveData<T> liveData, Observer<T> observer) {
        ServiceReadyObserver<T> serviceObserver = new ServiceReadyObserver<>(observer);
        serviceReadyObservers.add(serviceObserver);
        observeForever(liveData, serviceObserver);
    }

    public void toggleDebugView() {
        getPlayerView().toggleDebugView();
        PlayerSetting.putDebug(getPlayerView().isDebugViewVisible());
    }

    public void onChoose() {
        if (!hasPlaybackSource()) return;
        PlayerManager player = player();
        PlaybackIntent.choose(this, player.getUrl(), player.getHeaders(), player.isVod(), player.getPosition(), player.getMediaTitle());
        setRedirect(true);
    }

    public void onShare(CharSequence title, String url, Map<String, String> headers) {
        PlaybackIntent.share(this, url, headers, title);
        setRedirect(true);
    }

    protected void setSeekNextFocusDown(int id) {
        View timeBar = getSeekView().findViewById(androidx.media3.ui.R.id.exo_progress);
        if (timeBar != null) timeBar.setNextFocusDownId(id);
    }

    protected void setActionFocusBoundary(View view) {
        if (view == null) return;
        if (view.isFocusable() && view.getId() != View.NO_ID) view.setNextFocusDownId(view.getId());
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) setActionFocusBoundary(group.getChildAt(i));
    }

    protected boolean isIdle() {
        return isPlaybackState(Player.STATE_IDLE);
    }

    protected boolean isEnded() {
        return isPlaybackState(Player.STATE_ENDED);
    }

    protected boolean isBuffering() {
        return isPlaybackState(Player.STATE_BUFFERING);
    }

    protected boolean isPaused() {
        return mController != null && !isBuffering() && !isIdle();
    }

    private boolean isPlaybackState(int state) {
        return mController != null && mController.getPlaybackState() == state;
    }

    protected void onServiceConnected() {
    }

    protected void onPrepare() {
    }

    protected void onTracksChanged() {
    }

    protected void onDecodeChanged() {
    }

    protected void onMediaOptionsChanged() {
    }

    protected void onError(String msg) {
    }

    protected void onPlayingChanged(boolean isPlaying) {
    }

    protected void onStateChanged(int state) {
    }

    protected void onSizeChanged(VideoSize size) {
    }

    protected void onReclaim() {
    }

    protected long startPositionMs() {
        return C.TIME_UNSET;
    }

    protected boolean seekTo(long deltaMs) {
        PlayerManager player = player();
        long targetMs = Math.max(0, player.getPosition() + deltaMs);
        long durationMs = player.getDuration();
        boolean seekToEnd = durationMs > 0 && targetMs >= durationMs;
        mController.seekTo(seekToEnd ? durationMs : targetMs);
        if (!seekToEnd) mController.play();
        return seekToEnd;
    }

    protected void startPlayer(String key, Result result, boolean useParse, long timeout, MediaMetadata metadata) {
        startPlayer(key, result, useParse, timeout, startPositionMs(), metadata);
    }

    protected void startPlayer(String key, Result result, boolean useParse, long timeout, long startPositionMs, MediaMetadata metadata) {
        String error = getPlaybackError(result);
        if (error != null) onError(error);
        else startPlayerInternal(key, result, useParse, timeout, startPositionMs, metadata);
    }

    @Nullable
    private String getPlaybackError(Result result) {
        if (result.hasMsg()) return result.getMsg();
        if (result.getRealUrl().isEmpty()) return ResUtil.getString(R.string.error_play_url);
        if (result.getDrm() != null && !FrameworkMediaDrm.isCryptoSchemeSupported(result.getDrm().getUUID())) return ResUtil.getString(R.string.error_play_drm);
        return null;
    }

    private void startPlayerInternal(String key, Result result, boolean useParse, long timeout, long startPositionMs, MediaMetadata metadata) {
        DebugLog.d("Play", "起播 key=" + key + " parse=" + (result.needParse() || useParse) + " url=" + result.getRealUrl());
        attachPlayerView();
        updateNavigationKey(key);
        if (result.needParse() || useParse) player().parse(key, result, useParse, metadata, startPositionMs);
        else player().start(PlaySpec.from(result, key, metadata), timeout, startPositionMs);
    }

    private void bindPlaybackService() {
        startService(new Intent(this, PlaybackService.class));
        bindService(new Intent(this, PlaybackService.class).setAction(PlaybackService.LOCAL_BIND_ACTION), this, BIND_AUTO_CREATE);
        buildControllerAsync();
        bound = true;
    }

    private void buildControllerAsync() {
        SessionToken token = new SessionToken(this, new ComponentName(this, PlaybackService.class));
        mControllerFuture = new MediaController.Builder(this, token).setListener(this).buildAsync();
        mControllerFuture.addListener(this::onControllerConnected, ContextCompat.getMainExecutor(this));
    }

    private void onControllerConnected() {
        try {
            mController = mControllerFuture.get();
            getSeekView().setPlayer(mController);
            mController.addListener(this);
            updateKeyIncrement();
        } catch (Exception ignored) {
        }
    }

    private void addSeekListener() {
        getSeekView().getTimeBar().addListener(new TimeBar.OnScrubListener() {
            @Override
            public void onScrubStart(@NonNull TimeBar timeBar, long position) {
                PlaybackActivity.this.setScrubbing(true);
            }

            @Override
            public void onScrubMove(@NonNull TimeBar timeBar, long position) {
                PlaybackActivity.this.setScrubbing(true);
            }

            @Override
            public void onScrubStop(@NonNull TimeBar timeBar, long position, boolean canceled) {
                PlaybackActivity.this.onScrubStop(canceled);
            }
        });
    }

    protected boolean isScrubbing() {
        return scrubbing;
    }

    protected void onScrubStop(boolean canceled) {
        if (!canceled && mController != null && mController.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) mController.play();
        setScrubbing(false);
    }

    private void setScrubbing(boolean scrubbing) {
        if (this.scrubbing == scrubbing) return;
        this.scrubbing = scrubbing;
        onScrubbingChanged(scrubbing);
    }

    protected void onScrubbingChanged(boolean scrubbing) {
    }

    private void updateKeyIncrement() {
        long durationMs = mController == null ? C.TIME_UNSET : mController.getDuration();
        long incrementMs = getKeyTimeIncrementMs(durationMs);
        TimeBar timeBar = getSeekView().getTimeBar();
        timeBar.setKeyTimeIncrement(incrementMs);
    }

    private long getKeyTimeIncrementMs(long durationMs) {
        if (durationMs > TimeUnit.HOURS.toMillis(3)) {
            return TimeUnit.MINUTES.toMillis(5);
        } else if (durationMs > TimeUnit.MINUTES.toMillis(30)) {
            return TimeUnit.MINUTES.toMillis(1);
        } else if (durationMs > TimeUnit.MINUTES.toMillis(15)) {
            return TimeUnit.SECONDS.toMillis(30);
        } else if (durationMs > TimeUnit.MINUTES.toMillis(10)) {
            return TimeUnit.SECONDS.toMillis(15);
        } else {
            return TimeUnit.SECONDS.toMillis(10);
        }
    }

    private PendingIntent buildSessionIntent() {
        Intent intent = new Intent(this, getClass()).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private boolean shouldReclaim() {
        return mService != null && !isOwner();
    }

    private void resumePlayback() {
        if (shouldReclaim()) reclaimPlayback();
        else attachPlayerView();
    }

    private void reclaimPlayback() {
        detachPlayerView();
        onReclaim();
    }

    private void claimBinding() {
        if (mService == null) return;
        mService.claimBinding(getNavigationCallback(), this::closePiP);
        mService.setSessionActivity(buildSessionIntent());
    }

    private boolean canActivate() {
        return mService != null && !isFinishing() && getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED);
    }

    private boolean canDispatch() {
        return !isFinishing() && isBindingOwner();
    }

    private void activateService() {
        if (!canActivate()) return;
        claimBinding();
        if (!isRedirect()) updateNavigationKey();
        dispatchPendingObservers();
        initService();
    }

    private void initService() {
        if (initialized) return;
        initialized = true;
        onServiceConnected();
    }

    /** Activity.isInPictureInPictureMode() 是 API 24 才有的，Android 6 上直接调会 NoSuchMethodError */
    private boolean inPipMode() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode();
    }

    private void closePiP() {
        if (!inPipMode()) return;
        detach();
        finish();
    }

    private void attachPlayerView() {
        if (mService != null) syncPlayerView(player().getPlayer());
    }

    private void detachPlayerView() {
        markUiBusy(); // 卸载视图时播放器容易报一次错，那是卸它的动静，不是播放失败
        getPlayerView().setPlayer(null);
    }

    private void syncPlayerView(Player player) {
        getPlayerView().setPlayer(player);
        syncDanmakuSource();
    }

    private void configurePlayerView() {
        PlayerView playerView = getPlayerView();
        applyRender(playerView);
        playerView.setDanmakuOkHttpClient(OkHttp.player());
        playerView.setDanmakuEnabled(DanmakuSetting.isShow());
        playerView.setDanmakuConfig(DanmakuSetting.getConfig());
        SubtitleSetting.applyStyle(this, playerView.getSubtitleView());
        // 画面旋转的角度要跟着播放窗口大小重算（进出全屏、分屏都会变），尺寸一变就套一次
        playerView.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> applyVideoRotate());
        // 片源比例出来得晚（尤其是直播、广播那一类），那一刻画面那一层的尺寸才变 ——
        // 只盯 PlayerView 自己就漏了，见 PlayerRotate.watch
        PlayerRotate.watch(playerView, PlayerSetting::getVideoRotate);
        applyVideoRotate();
    }

    /**
     * 画面旋转期间必须把渲染层换成 TextureView（SurfaceView 只跟缩放、不跟旋转，转了只会看到画面被压扁），
     * 角度回正后换回用户自己选的渲染方式。切换是实时的，不用重开播放。
     * 跟广播接收页共用 `PlayerRotate` 那一套，省得两边各写一份、各错各的。
     */
    private void applyRender(PlayerView playerView) {
        if (playerView == null) return;
        Player player = null;
        try {
            player = player().getPlayer();
        } catch (Exception ignored) {
        }
        PlayerRotate.applyRender(playerView, player);
    }

    /**
     * 画面旋转：只转画面本身，不动屏幕方向 —— 电视、盒子锁死横屏转不动屏幕，画面照样能转。
     * <p>
     * ⭐ 缩放要按**画面在窗口里的实际大小**算，不能拿窗口尺寸算：竖屏片源在横屏窗口里只占中间一条
     * （720×1280 的短剧在 1600×900 的窗口里只有 506×900），拿窗口尺寸算出来的系数只有 0.56，
     * 转完就成巴掌大一小块（马先生 2026-10-14 实测："转了但比例没放成全屏"）。
     * 正确做法：旋转前先取画面实际尺寸 (vw,vh)，转 90°/270° 后画面变成 (vh,vw)，
     * 再取"能把它整体塞进窗口的最大等比系数" min(窗口宽/vh, 窗口高/vw) —— 竖屏源转完正好满屏。
     * <p>
     * ⚠️ 缩放这块得让着手机版的手势缩放（双指放大，见 `CustomKeyDown`）：它也是写 `scaleX/scaleY`，
     * 而且会把 pivot 挪到手指的位置。所以这里只在"角度真的要变/窗口尺寸变了"时才动缩放，
     * **正着看（0°）时绝不插手**，否则用户一放大、进出个全屏就被我们清回原样了。
     */
    protected void applyVideoRotate() {
        PlayerView playerView = getPlayerView();
        if (playerView == null) return;
        int degree = PlayerSetting.getVideoRotate();
        playerView.setRotation(degree);
        if (degree == 0) {
            if (appliedRotate == 0) return; // 已经正着：缩放归手势管，别抢
            appliedRotate = 0;
            PlayerRotate.scale(playerView, 0);
            return;
        }
        if (playerView.getWidth() <= 0 || playerView.getHeight() <= 0) return;
        PlayerRotate.scale(playerView, degree); // 缩放按画面实际尺寸算，逻辑跟接收页共用
        appliedRotate = degree;
    }

    /** 按一次 +90°，0 → 90 → 180 → 270 → 回正；记在本机上，下次进播放页还是这个角度 */
    protected void onVideoRotate() {
        int degree = (PlayerSetting.getVideoRotate() + 90) % 360;
        PlayerSetting.putVideoRotate(degree);
        PlayerView playerView = getPlayerView();
        applyRender(playerView); // 转画面得先换成 TextureView，SurfaceView 转不动
        applyVideoRotate();
        // 刚换过渲染层时新 surface 还没量出尺寸，等布局完按真实画面尺寸再算一次
        if (playerView != null) playerView.postDelayed(this::applyVideoRotate, 250);
        Notify.show(degree == 0 ? ResUtil.getString(R.string.play_video_rotate_reset) : ResUtil.getString(R.string.play_video_rotate_to, degree));
    }

    private void syncDanmakuSource() {
        if (mService == null || !isOwner()) return;
        getPlayerView().setDanmakuSource(player().getSelectedDanmakuUri());
    }

    private void releasePlaybackService() {
        if (mService != null) releaseService(isOwner());
        detach();
    }

    private void releaseService(boolean playbackOwner) {
        mService.removePlayerCallback(mPlayerCallback);
        if (!mService.releaseBinding(getNavigationCallback())) return;
        if (shouldKeepServiceAlive()) keepServiceAlive(playbackOwner);
        else mService.shutdown();
    }

    private boolean shouldKeepServiceAlive() {
        return mService.hasMediaClient() || mService.hasPlayerCallback();
    }

    private void keepServiceAlive(boolean playbackOwner) {
        if (playbackOwner) mService.suspend();
        mService.resetSessionActivity();
    }

    private void detach() {
        releaseController();
        releaseBinding();
    }

    private void pausePlayback() {
        if (mController != null) mController.pause();
        else if (mService != null) player().pause();
    }

    private void releaseController() {
        if (mControllerFuture != null) MediaController.releaseFuture(mControllerFuture);
        if (mController != null) mController.removeListener(this);
        if (mController != null) getSeekView().setPlayer(null);
        mControllerFuture = null;
        mController = null;
    }

    private void releaseBinding() {
        if (!bound) return;
        bound = false;
        if (mService != null) mService.removePlayerCallback(mPlayerCallback);
        unbindService(this);
        mService = null;
    }

    private void clearObservers() {
        foreverObserverRemovers.forEach(Runnable::run);
        foreverObserverRemovers.clear();
        serviceReadyObservers.clear();
    }

    private void dispatchPendingObservers() {
        if (!canDispatch()) return;
        serviceReadyObservers.forEach(ServiceReadyObserver::dispatch);
    }

    private final PlaybackService.PlayerCallback mPlayerCallback = new PlaybackService.PlayerCallback() {

        @Override
        public void onPrepare() {
            if (isOwner()) PlaybackActivity.this.onPrepare();
        }

        @Override
        public void onTracksChanged() {
            if (isOwner()) PlaybackActivity.this.onTracksChanged();
            if (PlayerSetting.isDebug() && !getPlayerView().isDebugViewVisible()) getPlayerView().toggleDebugView();
        }

        @Override
        public void onDecodeChanged() {
            if (isOwner()) PlaybackActivity.this.onDecodeChanged();
        }

        @Override
        public void onMediaOptionsChanged() {
            if (isOwner()) PlaybackActivity.this.onMediaOptionsChanged();
        }

        @Override
        public void onError(String msg) {
            DebugLog.d("Play", "播放错误 " + msg + "（leaving=" + leaving + " uiBusy=" + isUiBusy() + "）");
            // 页面已经在退出（返回键）或者刚换过视图（退出全屏/卸载播放器），
            // 这时候冒出来的「错误」多半是播放器被我们主动收掉时的抖动，
            // 再交给业务层就会被当成播放失败去自动换源——返回一次换一次源就是这么来的。
            if (isOwner() && !leaving && !isUiBusy()) PlaybackActivity.this.onError(msg);
        }

        @Override
        public void onPlayerRebuild(Player player) {
            if (isOwner()) syncPlayerView(player);
        }

        @Override
        public void onDanmakuSourceChanged(Uri uri) {
            if (isOwner()) getPlayerView().setDanmakuSource(uri);
        }

        @Override
        public void onDanmakuConfigChanged(DanmakuConfig config) {
            if (isOwner()) getPlayerView().setDanmakuConfig(config);
        }

        @Override
        public void onDanmakuEnabledChanged(boolean enabled) {
            if (isOwner()) getPlayerView().setDanmakuEnabled(enabled);
        }

        @Override
        public void onDanmakuSent(String text) {
            if (isOwner()) getPlayerView().sendDanmaku(text);
        }
    };

    @Override
    protected void initView(Bundle savedInstanceState) {
        super.initView(savedInstanceState);
        configurePlayerView();
        bindPlaybackService();
        addSeekListener();
    }

    @Override
    public void onEvents(@NonNull Player player, @NonNull Player.Events events) {
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_AVAILABLE_COMMANDS_CHANGED)) updateKeyIncrement();
    }

    private int lastPlaybackState = Player.STATE_IDLE; // 自动缓冲：READY → BUFFERING 才算一次真卡顿

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        if (!isOwner()) return;
        DebugLog.d("Play", "播放状态 playing=" + isPlaying);
        PlayWatchdog.setPlaying(isPlaying); // 只有真在播才刷看门狗时间戳
        if (isPlaying) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else if (!isBuffering()) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        onPlayingChanged(isPlaying);
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        DebugLog.d("Play", "状态 " + stateName(state));
        if (isOwner()) {
            onStateChanged(state);
            // 自动缓冲：播着播着又进缓冲才算卡顿（起播/换集的第一次缓冲不算）；
            // 累计 2 次就用更大缓冲重建当前播放会话，用户设的缓冲时间保持不变。
            if (state == Player.STATE_BUFFERING && lastPlaybackState == Player.STATE_READY && BufferBoost.onStall()) {
                PlayerManager pm = mService == null ? null : player();
                if (pm != null) pm.rebuildForBuffer();
            }
        }
        lastPlaybackState = state;
    }

    private static String stateName(int state) {
        return switch (state) {
            case Player.STATE_IDLE -> "IDLE";
            case Player.STATE_BUFFERING -> "BUFFERING";
            case Player.STATE_READY -> "READY";
            case Player.STATE_ENDED -> "ENDED";
            default -> String.valueOf(state);
        };
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize size) {
        if (isOwner()) onSizeChanged(size);
        // 换了片源/切了集，画面比例可能变了 —— 旋转的缩放系数要跟着重算（等布局完再算才准）
        PlayerView playerView = getPlayerView();
        if (playerView != null) playerView.post(this::applyVideoRotate);
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        mService = ((PlaybackService.LocalBinder) binder).getService();
        mService.addPlayerCallback(mPlayerCallback);
        activateService();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        initialized = false;
        mService = null;
    }

    @Override
    protected void onStart() {
        super.onStart();
        leaving = false;
        activateService();
        App.post(miniProgressTask, 500);
    }

    @Override
    protected void onResume() {
        super.onResume();
        claimBinding();
        setRedirect(false);
        dispatchPendingObservers();
        resumePlayback();
        updateScreenOsd(); // 从设置页回来时立刻按新开关刷一遍，别等下一秒
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isRedirect()) pausePlayback();
    }

    @Override
    protected void onStop() {
        super.onStop();
        App.removeCallbacks(miniProgressTask);
        leaving = isFinishing();
        if (leaving) markUiBusy();
        if (isOwner() && (isFinishing() || PlayerSetting.isBackgroundOff())) pausePlayback();
        if (!inPipMode()) detachPlayerView();
    }

    @Override
    protected void onDestroy() {
        voiceAssistEnd(); // 页面没了也要把暂停/降下来的音量恢复，别留半套状态
        clearObservers();
        detachPlayerView();
        PlayWatchdog.stop(); // 正常离开播放页：撤掉看门狗标记，别把自己记成崩溃
        BufferBoost.reset(); // 自动缓冲的临时增益只属于这部片子，退了就清掉
        super.onDestroy();
        releasePlaybackService();
    }

    private final class ServiceReadyObserver<T> implements Observer<T> {

        private final Observer<T> observer;
        private T pendingValue;
        private boolean pending;

        private ServiceReadyObserver(Observer<T> observer) {
            this.observer = observer;
        }

        @Override
        public void onChanged(T value) {
            if (!canDispatch()) {
                pendingValue = value;
                pending = true;
            } else {
                deliver(value);
            }
        }

        private void deliver(T value) {
            pendingValue = null;
            pending = false;
            observer.onChanged(value);
        }

        private void dispatch() {
            if (pending) deliver(pendingValue);
        }
    }
}
