package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

import com.bumptech.glide.Glide;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.Util;

import java.io.File;

/**
 * 交流附件的内置查看器（马先生 2026-12-02）：图片全屏看、视频用项目自带 ExoPlayer 播，
 * 不再 ACTION_VIEW 跳系统播放器，也不复用点播播放页 / 详情页。
 *
 * 传入的是 ChatMedia.prepare() 解密好的明文文件路径（应用私有 cacheDir），
 * 生命周期内暂停 / 释放播放器，退出后明文缓存由 ChatMedia.cleanExpired 统一清理。
 * 纯代码构建 UI，手机 / TV / legacy 三端共用一个 main 源集。
 *
 * 【全屏与返回栈】马先生 2026-12-02 追加要求：视频一进来就是全屏，返回直接回交流页，
 * 不要先退到播放详情页。因此：
 * 1) 这里不声明 parentActivityName，也不调用向上导航，BACK / 关闭键一律只 finish()；
 * 2) ChatMediaActivity.start() 不加任何启动 flag，标准栈就是 ChatActivity -> 本页两层；
 * 3) 用 Util.hideSystemUI 隐藏状态栏 / 导航栏，窗口焦点回来后重新应用，保持沉浸全屏；
 * 4) 硬件 BACK / ESCAPE 在 dispatchKeyEvent 里直接吞掉并退出，防止 PlayerView 的控制条
 *    把返回键消费掉（否则要按两次，或跳到别的页面）。
 */
public class ChatMediaActivity extends AppCompatActivity {

    private static final String EXTRA_PATH = "chat_media_path";
    private static final String EXTRA_VIDEO = "chat_media_video";
    private static final String EXTRA_NAME = "chat_media_name";
    private static final long BAR_HIDE_DELAY = 4000;

    public static void start(Activity a, File file, boolean video, String name) {
        Intent i = new Intent(a, ChatMediaActivity.class);
        i.putExtra(EXTRA_PATH, file.getAbsolutePath());
        i.putExtra(EXTRA_VIDEO, video);
        i.putExtra(EXTRA_NAME, name == null ? "" : name);
        // 标准启动：不加 NEW_TASK / CLEAR_TOP / NO_HISTORY，上一层永远是交流页
        a.startActivity(i);
    }

    private ExoPlayer player;
    private PlayerView playerView;
    private float zoom = 1f;
    private boolean videoMode;
    private View topBar;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable hideBar = () -> {
        if (topBar != null) topBar.setVisibility(View.INVISIBLE);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        videoMode = getIntent().getBooleanExtra(EXTRA_VIDEO, false);
        // 主题本身是 Theme.Material3.Dark.NoActionBar，不再 requestWindowFeature，
        // 避免 AppCompat 窗口特性冲突；只用系统栏控制进入沉浸全屏。
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        Util.hideSystemUI(getWindow());
        if (videoMode) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String path = getIntent().getStringExtra(EXTRA_PATH);
        String name = getIntent().getStringExtra(EXTRA_NAME);
        File file = path == null ? null : new File(path);
        if (file == null || !file.exists()) {
            Toast.makeText(this, "附件已失效，请重新打开", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);

        if (videoMode) buildVideo(root, file);
        else buildImage(root, file);
        buildTopBar(root, name);
        if (videoMode) scheduleHideBar();
    }

    /** 视频：media3 ExoPlayer + PlayerView，画面铺满整个窗口，自带进度 / 暂停 / 快进控制条 */
    private void buildVideo(FrameLayout root, File file) {
        playerView = new PlayerView(this);
        playerView.setBackgroundColor(Color.BLACK);
        playerView.setUseController(true);
        playerView.setControllerShowTimeoutMs(4000);
        root.addView(playerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        try {
            player = new ExoPlayer.Builder(this).build();
            playerView.setPlayer(player);
            player.addListener(new Player.Listener() {
                @Override
                public void onPlayerError(PlaybackException error) {
                    Toast.makeText(ChatMediaActivity.this, "视频播放失败，可能格式不受支持", Toast.LENGTH_LONG).show();
                }
            });
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)));
            player.prepare();
            player.setPlayWhenReady(true);
        } catch (Throwable e) {
            Toast.makeText(this, "无法初始化播放器", Toast.LENGTH_SHORT).show();
        }
    }

    /** 图片：全屏完整显示，双击放大 / 还原，单击关闭 */
    private void buildImage(FrameLayout root, File file) {
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        try {
            Glide.with(this).load(file).fitCenter().into(image);
        } catch (Exception ignored) {
        }
        final GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                zoom = zoom > 1f ? 1f : 2.2f;
                image.animate().scaleX(zoom).scaleY(zoom).setDuration(180).start();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                finish();
                return true;
            }
        });
        image.setOnTouchListener((v, ev) -> {
            detector.onTouchEvent(ev);
            return true;
        });
    }

    /** 顶栏：标题 + 关闭键。图片模式常显并默认聚焦；视频模式几秒后自动隐藏，按键再唤出 */
    private void buildTopBar(FrameLayout root, String name) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#99000000"));
        int pad = dp(12);
        bar.setPadding(pad, dp(8), pad, dp(8));

        TextView title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setText((videoMode ? "[视频] " : "[图片] ") + (name == null ? "" : name));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(title);

        Button close = new Button(this);
        close.setText("关闭 ✕");
        close.setTextColor(Color.WHITE);
        close.setTextSize(15);
        close.setPadding(dp(12), dp(4), dp(12), dp(4));
        close.setBackgroundResource(R.drawable.selector_chat_focus);
        close.setFocusable(true);
        close.setOnClickListener(v -> finish());
        bar.addView(close);

        root.addView(bar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        topBar = bar;
        if (!videoMode) close.post(close::requestFocus); // 图片模式 TV 遥控器按一下即可退出
    }

    private void scheduleHideBar() {
        ui.removeCallbacks(hideBar);
        ui.postDelayed(hideBar, BAR_HIDE_DELAY);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /** 视频全屏时按任意键唤回顶栏（关闭键可重新聚焦），随后再次自动隐藏 */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (!videoMode || topBar == null) return;
        if (topBar.getVisibility() != View.VISIBLE) topBar.setVisibility(View.VISIBLE);
        scheduleHideBar();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Util.hideSystemUI(getWindow()); // 从通知栏 / 最近任务回来仍保持沉浸全屏
    }

    /**
     * 硬件返回键：PlayerView 的控制条显示时可能抢 BACK，这里在分发前直接吞掉并退出，
     * 保证「按一次返回 = 直接回交流页」，不会先收控制条、更不会跳播放详情页。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (event.getAction() == KeyEvent.ACTION_UP) finish();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** 手势返回 / 系统返回：不 super，绝不触发向上导航，只结束自己 */
    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (player != null) player.setPlayWhenReady(true);
        if (videoMode) scheduleHideBar();
    }

    @Override
    protected void onPause() {
        if (player != null) player.setPlayWhenReady(false);
        ui.removeCallbacks(hideBar);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(hideBar);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (playerView != null) playerView.setPlayer(null);
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
        super.onDestroy();
    }
}
