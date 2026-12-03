package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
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
import android.view.ScaleGestureDetector;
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
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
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

    /**
     * 图片：全屏完整显示，支持双指缩放、单指 / 双指拖动查看细节，双击放大 / 还原，单击关闭。
     * 缩放和平移都走同一份 Matrix，避免「放大了却拖不动」或者拖出屏幕露出大片黑边。
     */
    private void buildImage(FrameLayout root, File file) {
        ZoomImageView image = new ZoomImageView(this, this::finish);
        root.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        try {
            // 按屏幕两倍解码（封顶 3000）：默认只解到屏幕尺寸，放大 2~3 倍看细节会糊
            int maxSide = Math.min(3000, Math.max(getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels) * 2);
            Glide.with(this).load(file).override(maxSide, maxSide).listener(new RequestListener<Drawable>() {
                @Override
                public boolean onLoadFailed(GlideException e, Object model, Target<Drawable> target, boolean isFirstResource) {
                    return false;
                }

                @Override
                public boolean onResourceReady(Drawable resource, Object model, Target<Drawable> target,
                                               DataSource dataSource, boolean isFirstResource) {
                    image.onDrawableReady(resource);
                    return false; // 交给 Glide 正常把图片设置到 ImageView
                }
            }).into(image);
        } catch (Exception ignored) {
        }
    }

    /**
     * 纯代码的可缩放图片视图（手机 / TV / legacy 共用）：
     * 以 FIT_CENTER 的初始矩阵为基准，双击或双指缩放都围绕手势焦点进行，
     * 拖动按「所有手指的中心位移」计算，因此单指和双指都能平移；
     * 每次变换后夹一次边界：图片小于屏幕时居中，大于屏幕时不许拖出黑边。
     */
    private static class ZoomImageView extends ImageView implements View.OnTouchListener,
            ScaleGestureDetector.OnScaleGestureListener {

        private static final float MAX_SCALE = 5f;
        private static final float DOUBLE_TAP_SCALE = 2.5f;
        private final Matrix matrix = new Matrix();
        private final float[] values = new float[9];
        private final RectF rect = new RectF();
        private final GestureDetector tap;
        private final ScaleGestureDetector scale;
        private final Runnable onExit;
        private float baseScale = 1f;
        private int dw, dh;
        private float lastX, lastY;
        private boolean dragging;

        ZoomImageView(Context ctx, Runnable onExit) {
            super(ctx);
            this.onExit = onExit;
            setScaleType(ScaleType.MATRIX);
            setBackgroundColor(Color.BLACK);
            tap = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onDoubleTap(MotionEvent e) {
                    float cur = currentScale();
                    float target = cur > baseScale * 1.05f ? baseScale : baseScale * DOUBLE_TAP_SCALE;
                    zoomTo(target / cur, e.getX(), e.getY());
                    return true;
                }

                @Override
                public boolean onSingleTapConfirmed(MotionEvent e) {
                    // 放大查看细节时轻点一下不该把页面关掉；还原到原始大小后单击才关闭
                    if (currentScale() <= baseScale * 1.02f && onExit != null) onExit.run();
                    return true;
                }
            });
            scale = new ScaleGestureDetector(ctx, this);
            setOnTouchListener(this);
        }

        /** Glide 解码完成后告知图片真实尺寸，等布局稳定再算初始矩阵 */
        void onDrawableReady(Drawable d) {
            if (d == null) return;
            dw = d.getIntrinsicWidth();
            dh = d.getIntrinsicHeight();
            if (dw <= 0 || dh <= 0) {
                // 个别 Drawable 拿不到固有尺寸（-1），这时不能留在 MATRIX（只会画出左上角一小块），
                // 退回系统自适应缩放，手势缩放能力相应不启用，但至少图是完整可见的
                setScaleType(ScaleType.FIT_CENTER);
                return;
            }
            post(this::reset);
        }

        private void reset() {
            if (dw <= 0 || dh <= 0 || getWidth() <= 0 || getHeight() <= 0) return;
            baseScale = Math.min(getWidth() / (float) dw, getHeight() / (float) dh);
            matrix.setScale(baseScale, baseScale);
            matrix.postTranslate((getWidth() - dw * baseScale) / 2f, (getHeight() - dh * baseScale) / 2f);
            setScaleType(ScaleType.MATRIX);
            apply();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w != oldw || h != oldh) reset(); // 旋转 / 分屏后重新贴合
        }

        private float currentScale() {
            matrix.getValues(values);
            return values[Matrix.MSCALE_X];
        }

        private void zoomTo(float factor, float fx, float fy) {
            if (factor <= 0 || Float.isNaN(factor) || Float.isInfinite(factor)) return;
            float cur = currentScale();
            if (cur <= 0) return;
            float want = Math.max(baseScale, Math.min(baseScale * MAX_SCALE, cur * factor));
            matrix.postScale(want / cur, want / cur, fx, fy);
            if (want <= baseScale * 1.001f) reset(); // 缩回原始大小就回到居中
            else apply();
        }

        private void apply() {
            clamp();
            setImageMatrix(matrix);
            invalidate();
        }

        /** 夹边界：小图居中，大图四边不许进到屏幕里露黑边 */
        private void clamp() {
            if (dw <= 0 || dh <= 0) return;
            rect.set(0, 0, dw, dh);
            matrix.mapRect(rect);
            float vw = getWidth(), vh = getHeight();
            float dx = 0, dy = 0;
            if (rect.width() <= vw) dx = (vw - rect.width()) / 2f - rect.left;
            else if (rect.left > 0) dx = -rect.left;
            else if (rect.right < vw) dx = vw - rect.right;
            if (rect.height() <= vh) dy = (vh - rect.height()) / 2f - rect.top;
            else if (rect.top > 0) dy = -rect.top;
            else if (rect.bottom < vh) dy = vh - rect.bottom;
            matrix.postTranslate(dx, dy);
        }

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            tap.onTouchEvent(ev);
            scale.onTouchEvent(ev);
            int action = ev.getActionMasked();
            int count = ev.getPointerCount();
            float cx = 0, cy = 0;
            for (int i = 0; i < count; i++) {
                cx += ev.getX(i);
                cy += ev.getY(i);
            }
            cx /= count;
            cy /= count;
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                lastX = cx;
                lastY = cy;
                dragging = true;
            } else if (action == MotionEvent.ACTION_MOVE && dragging) {
                // 按「所有手指的中心位移」平移：单指拖动、双指拖动都生效。
                // 双指缩放时中心基本不动，位移接近 0；混合手势（一边缩放一边移动）则自然叠加，
                // 焦点由 onScale 负责、整体平移由这里负责，两者不冲突。
                matrix.postTranslate(cx - lastX, cy - lastY);
                lastX = cx;
                lastY = cy;
                apply();
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                // 抬起一根手指后重设中心基准，避免剩余手指导致图片突然跳一下
                int skip = ev.getActionIndex();
                float sx = 0, sy = 0, n = 0;
                for (int i = 0; i < count; i++) {
                    if (i == skip) continue;
                    sx += ev.getX(i);
                    sy += ev.getY(i);
                    n++;
                }
                if (n > 0) {
                    lastX = sx / n;
                    lastY = sy / n;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                dragging = false;
            }
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector d) {
            zoomTo(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
            return true;
        }

        @Override
        public boolean onScaleBegin(ScaleGestureDetector d) {
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector d) {
        }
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
