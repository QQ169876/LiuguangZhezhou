package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Intent;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.fragment.app.Fragment;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.databinding.DialogConfigBinding;
import com.fongmi.android.tv.impl.ConfigListener;
import com.fongmi.android.tv.ui.custom.CustomTextListener;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.Shortcut;
import com.github.catvod.utils.Path;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class ConfigDialog extends BaseAlertDialog {

    private DialogConfigBinding binding;
    private boolean append = true;
    private boolean edit;
    private String ori;
    private int type;

    public static ConfigDialog create() {
        return new ConfigDialog();
    }

    public ConfigDialog vod() {
        type = 0;
        return this;
    }

    public ConfigDialog live() {
        type = 1;
        return this;
    }

    public ConfigDialog wall() {
        type = 2;
        return this;
    }

    public ConfigDialog edit() {
        edit = true;
        return this;
    }

    public void show(Fragment fragment) {
        show(fragment.getChildFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = DialogConfigBinding.inflate(getLayoutInflater());
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return builder().setTitle(type == 0 ? R.string.setting_vod : type == 1 ? R.string.setting_live : R.string.setting_wall).setView(getBinding().getRoot()).setPositiveButton(edit ? R.string.dialog_edit : R.string.dialog_positive, this::onPositive).setNegativeButton(R.string.dialog_negative, null);
    }

    @Override
    protected void initView() {
        binding.name.setText(getConfig().getName());
        binding.url.setText(ori = getUrl());
        binding.input.setVisibility(edit ? View.VISIBLE : View.GONE);
        binding.url.setSelection(TextUtils.isEmpty(ori) ? 0 : ori.length());
    }

    @Override
    protected void initEvent() {
        binding.choose.setEndIconOnClickListener(this::onChoose);
        binding.url.addTextChangedListener(new CustomTextListener() {
            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                detect(s.toString());
            }
        });
        binding.url.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) onPositive(null, 0);
            return true;
        });
    }

    private Config getConfig() {
        return switch (type) {
            case 0 -> VodConfig.get().getConfig();
            case 1 -> LiveConfig.get().getConfig();
            case 2 -> WallConfig.get().getConfig();
            default -> null;
        };
    }

    /** 快捷码：520 / 521 / 6669，点播按子站分，直播统一给直接源 */
    private String shortcut(String text) {
        return Shortcut.parse(type, text);
    }

    private String getUrl() {
        String url = getConfig() == null ? "" : getConfig().getUrl();
        if (url == null) url = ""; // 新装的机器还没落库，url 是 null，别把它显示成 "null"
        return url;
    }

    private void onChoose(View view) {
        FileChooser.from(launcher).show();
    }

    private void detect(String s) {
        if (append && "h".equalsIgnoreCase(s)) {
            append = false;
            binding.url.append("ttp://");
        } else if (append && "f".equalsIgnoreCase(s)) {
            append = false;
            binding.url.append("ile://");
        } else if (append && "a".equalsIgnoreCase(s)) {
            append = false;
            binding.url.append("ssets://");
        } else if (s.length() > 1) {
            append = false;
        } else if (s.isEmpty()) {
            append = true;
        }
    }

    private void onPositive(DialogInterface dialog, int which) {
        String raw = binding.url.getText().toString().trim();
        String url = shortcut(raw);
        String name = binding.name.getText().toString().trim();
        Shortcut.moon(raw); // 快捷码顺带把影视站网址带上
        carryChat(raw); // 快捷码对应的交流服务器地址（远端 kuaijie.json 的 chat 字段）
        markInsider(raw); // 快捷码录进来的算自己人：内置大模型放行，并把智能识别打开
        if (edit) Config.find(ori, type).url(url).name(name).update();
        if (url.isEmpty()) Config.delete(ori, type);
        ((ConfigListener) requireParentFragment()).setConfig(Config.find(url, type));
        carryLive(raw);
        dismiss();
    }

    /**
     * 快捷码本来是「一键把这台机器配好」用的：影视站网址捎带上了，直播源也捎带成直接源。
     * 源列表里旧的那份还在，随时能切回去，所以这里一律覆盖，不看直播源原来是空的还是有别的。
     */
    private void carryLive(String raw) {
        if (type == 1 || !Shortcut.isCode(raw)) return;
        Fragment parent = getParentFragment();
        if (!(parent instanceof ConfigListener) || !parent.isAdded()) return;
        ((ConfigListener) parent).setConfig(Config.find(Shortcut.live(raw), 1)); // 直播源按远程配置走，不再写死 DIRECT
    }

    /**
     * 交流服务器地址只在录入快捷码时从远端配置匹配填入（马先生 2026-12-14）：
     * APP 默认安装交流模块地址为空，普通用户不填快捷码就不会连交流服务器。
     * 远端没配 chat 就不动用户已设的。
     */
    private void carryChat(String raw) {
        String address = Shortcut.chat(raw);
        if (!address.isEmpty()) ChatConfig.server(address);
    }

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) return;
        ((ConfigListener) requireParentFragment()).setConfig(Config.find("file:/" + FileChooser.getPathFromUri(result.getData().getData()).replace(Path.rootPath(), ""), type));
        dismiss();
    });

    /**
     * 快捷码录进来的：这是自己人（马先生 2026-11-03 定）—— 内置那两条大模型放行，
     * 并**顺手把智能识别打开**（新装的默认是关的）。标记走账号同步，别的设备同步到它也能用内置的。
     * ⚠️ 520 除外（马先生 2026-12-14 定）：520 不再自动匹配那两条内置大模型，
     * 只有 521 / 6669 才按自己人处理。520 的点播源、直播源、影视站网址照旧带，不受影响。
     */
    private void markInsider(String raw) {
        if (!Shortcut.isCode(raw)) return;
        if ("520".equals(raw == null ? "" : raw.trim())) return;
        AiSetting.putInsider(true);
        AiSetting.putEnabled(true);
    }
}