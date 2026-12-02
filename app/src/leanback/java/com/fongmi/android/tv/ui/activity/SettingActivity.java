package com.fongmi.android.tv.ui.activity;

import com.fongmi.android.tv.setting.LowSpec;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;

import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.Updater;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.cast.CastMenu;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.databinding.ActivitySettingBinding;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.event.ConfigEvent;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.impl.ConfigListener;
import com.fongmi.android.tv.impl.LiveListener;
import com.fongmi.android.tv.impl.SiteListener;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.setting.BingeSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.moontv.MoonSetting;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.dialog.ConfigDialog;
import com.fongmi.android.tv.ui.dialog.ClearDialog;
import com.fongmi.android.tv.ui.dialog.DohDialog;
import com.fongmi.android.tv.ui.dialog.HistoryDialog;
import com.fongmi.android.tv.ui.dialog.LiveDialog;
import com.fongmi.android.tv.ui.dialog.RouteDialog;
import com.fongmi.android.tv.ui.dialog.ScreenDisplayDialog;
import com.fongmi.android.tv.ui.dialog.SiteDialog;
import com.fongmi.android.tv.ui.dialog.PushDialog;
import com.fongmi.android.tv.ui.dialog.WebDavDialog;
import com.fongmi.android.tv.ui.dialog.MoonDialog;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PermissionUtil;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.webdav.WebDavSetting;
import android.text.format.DateFormat;
import com.github.catvod.bean.Doh;
import com.github.catvod.net.OkHttp;

import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

public class SettingActivity extends BaseActivity implements ConfigListener, SiteListener, LiveListener, DohDialog.Listener {

    private ActivitySettingBinding mBinding;
    private String[] size;

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, SettingActivity.class));
    }

    private int getDohIndex() {
        return Math.max(0, VodConfig.get().getDoh().indexOf(Doh.objectFrom(Setting.getDoh())));
    }

    private String[] getDohList() {
        List<String> list = new ArrayList<>();
        for (Doh item : VodConfig.get().getDoh()) list.add(item.getName());
        return list.toArray(new String[0]);
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivitySettingBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        mBinding.vod.requestFocus();
        mBinding.vodUrl.setText(VodConfig.getDesc());
        mBinding.liveUrl.setText(LiveConfig.getDesc());
        mBinding.wallUrl.setText(WallConfig.getDesc());
        mBinding.versionText.setText(com.fongmi.android.tv.utils.Version.summary());
        setCacheText();
        setOtherText();
        applyLowSpec();
    }

    private void setOtherText() {
        mBinding.dohText.setText(getDohList()[getDohIndex()]);
        mBinding.bingeText.setText(Setting.getSwitch(BingeSetting.isEnabled()));
        mBinding.aiText.setText(Setting.getSwitch(AiSetting.isEnabled()));
        mBinding.aiModelText.setText(aiModelText());
        mBinding.incognitoText.setText(Setting.getSwitch(Setting.isIncognito()));
        mBinding.debugText.setText(Setting.getSwitch(DebugLog.isEnabled()));
        mBinding.sizeText.setText((size = ResUtil.getStringArray(R.array.select_size))[PlayerSetting.getSize()]);
        mBinding.webdavText.setText(getWebDavText());
        mBinding.moontvText.setText(getMoonTVText());
        mBinding.routeText.setText(RouteDialog.text());
    }

    /** 低配置：按三个分项分别隐藏入口；主开关关掉时整组恢复显示，播放相关一个不动 */
    private void applyLowSpec() {
        int chat = LowSpec.chat() ? View.VISIBLE : View.GONE;
        int sync = LowSpec.sync() ? View.VISIBLE : View.GONE;
        int ai = LowSpec.ai() ? View.VISIBLE : View.GONE;
        mBinding.chatSetting.setVisibility(chat);
        mBinding.shareSetting.setVisibility(chat);
        mBinding.webdav.setVisibility(sync);
        mBinding.moontv.setVisibility(sync);
        mBinding.lanPush.setVisibility(sync);
        mBinding.ai.setVisibility(ai);
        mBinding.aiModel.setVisibility(ai);
    }

    private String getWebDavText() {
        long time = WebDavSetting.getLast();
        return time == 0 ? getString(R.string.webdav_off) : getString(R.string.webdav_last, DateFormat.format("yyyy-MM-dd HH:mm", new Date(time)));
    }

    private String getMoonTVText() {
        if (!MoonSetting.isValid()) return getString(R.string.moontv_off);
        if (!MoonSetting.isEnabled()) return getString(R.string.moontv_ready, MoonSetting.getUrl());
        long time = MoonSetting.getLast();
        return time == 0 ? MoonSetting.getUrl() : getString(R.string.moontv_last, DateFormat.format("yyyy-MM-dd HH:mm", new Date(time)));
    }

    private void setCacheText() {
        FileUtil.getCacheSize(new Callback() {
            @Override
            public void success(String result) {
                mBinding.cacheText.setText(result);
            }
        });
    }

    @Override
    protected void initEvent() {
        mBinding.vod.setOnClickListener(this::onVod);
        mBinding.doh.setOnClickListener(this::setDoh);
        mBinding.live.setOnClickListener(this::onLive);
        mBinding.wall.setOnClickListener(this::onWall);
        mBinding.size.setOnClickListener(this::setSize);
        mBinding.cache.setOnClickListener(this::onCache);
        mBinding.player.setOnClickListener(this::onPlayer);
        mBinding.display.setOnClickListener(this::onDisplay);
        mBinding.danmaku.setOnClickListener(this::onDanmaku);
        mBinding.webdav.setOnClickListener(this::onWebDav);
        mBinding.moontv.setOnClickListener(this::onMoonTV);
        mBinding.route.setOnClickListener(this::onRoute);
        mBinding.lanPush.setOnClickListener(this::onPush);
        mBinding.cast.setOnClickListener(view -> CastMenu.show(this));
        mBinding.version.setOnClickListener(this::onVersion);
        mBinding.reinstall.setOnClickListener(this::onReinstall);
        mBinding.chatSetting.setOnClickListener(v -> com.fongmi.android.tv.chat.ChatSettingActivity.start(this));
        mBinding.shareSetting.setOnClickListener(v -> com.fongmi.android.tv.share.ShareActivity.start(this));
        mBinding.clear.setOnClickListener(this::onClear);
        mBinding.vod.setOnLongClickListener(this::onVodEdit);
        mBinding.vodRefresh.setOnClickListener(this::onVodRefresh);
        mBinding.vodHome.setOnClickListener(this::onVodHome);
        mBinding.live.setOnLongClickListener(this::onLiveEdit);
        mBinding.liveHome.setOnClickListener(this::onLiveHome);
        mBinding.wall.setOnLongClickListener(this::onWallEdit);
        mBinding.binge.setOnClickListener(this::setBinge);
        mBinding.ai.setOnClickListener(this::setAi);
        mBinding.aiModel.setOnClickListener(this::onAiModel);
        mBinding.incognito.setOnClickListener(this::setIncognito);
        mBinding.debug.setOnClickListener(this::setDebug);
        mBinding.vodHistory.setOnClickListener(this::onVodHistory);
        mBinding.liveHistory.setOnClickListener(this::onLiveHistory);
        mBinding.wallDefault.setOnClickListener(this::setWallDefault);
        mBinding.wallRefresh.setOnClickListener(this::setWallRefresh);
        mBinding.wallRefresh.setOnLongClickListener(this::onWallHistory);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyLowSpec(); // 从播放设置返回时，分项开关可能刚改过
    }

    @Override
    public void setConfig(Config config) {
        if (config.getUrl().startsWith("file")) {
            PermissionUtil.requestFile(this, allGranted -> load(config));
        } else {
            load(config);
        }
    }

    private void load(Config config) {
        switch (config.getType()) {
            case 0:
                VodConfig.load(config, getCallback());
                break;
            case 1:
                LiveConfig.load(config, getCallback());
                break;
            case 2:
                Setting.putWall(0);
                WallConfig.load(config, getCallback());
                break;
        }
    }

    private Callback getCallback() {
        return new Callback() {
            @Override
            public void start() {
                Notify.progress(getActivity());
            }

            @Override
            public void success() {
                Notify.dismiss();
                setCacheText();
            }

            @Override
            public void error(String msg) {
                Notify.dismiss();
                Notify.show(msg);
            }
        };
    }

    @Override
    public void setSite(Site item) {
        VodConfig.get().setHome(item);
    }

    @Override
    public void setLive(Live item) {
        LiveConfig.get().setHome(item);
    }

    private void onVod(View view) {
        ConfigDialog.create().vod().show(this);
    }

    private void onLive(View view) {
        ConfigDialog.create().live().show(this);
    }

    private void onWall(View view) {
        ConfigDialog.create().wall().show(this);
    }

    private boolean onVodEdit(View view) {
        ConfigDialog.create().vod().edit().show(this);
        return true;
    }

    private boolean onLiveEdit(View view) {
        ConfigDialog.create().live().edit().show(this);
        return true;
    }

    private boolean onWallEdit(View view) {
        ConfigDialog.create().wall().edit().show(this);
        return true;
    }

    private void onVodRefresh(View view) {
        VodConfig.refresh(new Callback() {
            @Override
            public void start() {
                Notify.progress(getActivity());
            }

            @Override
            public void success() {
                Notify.dismiss();
                Notify.show(R.string.vod_refresh_success);
            }

            @Override
            public void error(String msg) {
                Notify.dismiss();
                Notify.show(R.string.vod_refresh_fail);
            }
        });
    }

    private void onVodHome(View view) {
        SiteDialog.create().action().show(this);
    }

    private void onLiveHome(View view) {
        LiveDialog.create().action().show(this);
    }

    private void onVodHistory(View view) {
        HistoryDialog.create().vod().show(this);
    }

    private void onLiveHistory(View view) {
        HistoryDialog.create().live().show(this);
    }

    private void onPlayer(View view) {
        SettingPlayerActivity.start(this);
    }

    /** 显示设置：全屏播放时画面上要露哪些东西（剧名、时间、底部进度线），各自一个开关 */
    private void onDisplay(View view) {
        ScreenDisplayDialog.show(this);
    }

    private void onDanmaku(View view) {
        SettingDanmakuActivity.start(this);
    }

    private void onVersion(View view) {
        Updater.create().force().start(this);
    }

    /** 版本号旁边那个「重新安装」：不看版本，直接把最新安装包拉到系统下载目录再装 */
    private void onReinstall(View view) {
        Updater.reinstall(this);
    }

    /** 设置页最下面那个红色按钮：挑要清哪部分数据，二次确认后动手 */
    private void onClear(View view) {
        ClearDialog.show(this);
    }

    private void setWallDefault(View view) {
        Setting.putWall(Setting.getWall() == 4 ? 1 : Setting.getWall() + 1);
        Setting.putWallType(0);
        ConfigEvent.wall();
    }

    private void setWallRefresh(View view) {
        Setting.putWall(0);
        WallConfig.get().load(getCallback());
    }

    private boolean onWallHistory(View view) {
        HistoryDialog.create().wall().show(this);
        return true;
    }

    private void setBinge(View view) {
        BingeSetting.putEnabled(!BingeSetting.isEnabled());
        mBinding.bingeText.setText(Setting.getSwitch(BingeSetting.isEnabled()));
    }

    private void onAiModel(View view) {
        if (!LowSpec.ai()) { LowSpec.block(this); return; }
        com.fongmi.android.tv.ui.dialog.AiModelDialog.show(this);
    }

    private void setAi(View view) {
        if (!LowSpec.ai()) { LowSpec.block(this); return; }
        AiSetting.putEnabled(!AiSetting.isEnabled());
        mBinding.aiText.setText(Setting.getSwitch(AiSetting.isEnabled()));
        mBinding.aiModelText.setText(aiModelText()); // 总开关一关，配了几条都不问了，副标题跟着变
    }

    /** 「大模型」那行右边写什么：关着写「关」，开着但一条都没有写「未配置」，有就写条数 */
    private String aiModelText() {
        if (!AiSetting.isEnabled()) return getString(R.string.ai_model_off);
        int size = AiSetting.channels().size();
        return size == 0 ? getString(R.string.ai_model_none) : String.valueOf(size);
    }

    private void setIncognito(View view) {
        Setting.putIncognito(!Setting.isIncognito());
        mBinding.incognitoText.setText(Setting.getSwitch(Setting.isIncognito()));
    }

    private void setDebug(View view) {
        DebugLog.setEnabled(!DebugLog.isEnabled());
        mBinding.debugText.setText(Setting.getSwitch(DebugLog.isEnabled()));
        Notify.show(DebugLog.isEnabled() ? R.string.debug_on : R.string.debug_off);
    }

    private void setSize(View view) {
        int index = (PlayerSetting.getSize() + 1) % size.length;
        mBinding.sizeText.setText(size[index]);
        PlayerSetting.putSize(index);
        RefreshEvent.size();
    }

    private void setDoh(View view) {
        DohDialog.create().index(getDohIndex()).show(this);
    }

    @Override
    public void setDoh(Doh doh) {
        OkHttp.dns().setDoh(doh);
        Setting.putDoh(doh.toString());
        mBinding.dohText.setText(doh.getName());
    }

    private void onWebDav(View view) {
        if (!LowSpec.sync()) { LowSpec.block(this); return; }
        WebDavDialog.create().show(getActivity());
    }

    private void onMoonTV(View view) {
        if (!LowSpec.sync()) { LowSpec.block(this); return; }
        MoonDialog.create().show(getActivity());
    }

    private void onRoute(View view) {
        RouteDialog.show(this, () -> mBinding.routeText.setText(RouteDialog.text()));
    }

    private void onPush(View view) {
        if (!LowSpec.sync()) { LowSpec.block(this); return; }
        PushDialog.create().show(getActivity());
    }

    private void onCache(View view) {
        FileUtil.clearCache(new Callback() {
            @Override
            public void success() {
                setCacheText();
            }
        });
    }

    private void initConfig() {
        VodConfig.get().init().load(getCallback());
        LiveConfig.get().init().load();
        WallConfig.get().init().load();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onConfigEvent(ConfigEvent event) {
        if (event.type() != ConfigEvent.Type.COMMON) return;
        mBinding.vodUrl.setText(VodConfig.getDesc());
        mBinding.liveUrl.setText(LiveConfig.getDesc());
        mBinding.wallUrl.setText(WallConfig.getDesc());
    }

}
