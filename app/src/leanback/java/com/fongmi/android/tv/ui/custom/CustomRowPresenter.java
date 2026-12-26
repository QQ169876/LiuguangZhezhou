package com.fongmi.android.tv.ui.custom;

import android.annotation.SuppressLint;
import android.view.KeyEvent;

import androidx.leanback.widget.FocusHighlight;
import androidx.leanback.widget.HorizontalGridView;
import androidx.leanback.widget.ListRowPresenter;
import androidx.leanback.widget.RowPresenter;

import com.fongmi.android.tv.utils.ResUtil;

public class CustomRowPresenter extends ListRowPresenter {

    private final int spacing;
    private final int strategy;
    private final boolean circular;

    public CustomRowPresenter(int spacing) {
        this(spacing, FocusHighlight.ZOOM_FACTOR_SMALL);
    }

    @SuppressLint("RestrictedApi")
    public CustomRowPresenter(int spacing, int focusZoomFactor) {
        this(spacing, focusZoomFactor, HorizontalGridView.FOCUS_SCROLL_ITEM);
    }

    public CustomRowPresenter(int spacing, int focusZoomFactor, int strategy) {
        this(spacing, focusZoomFactor, strategy, false);
    }

    /**
     * circular=true：横向焦点到头/尾时环绕到另一头（左到头 → 最右，右到头 → 最左）。
     * 默认 false，其它行行为完全不变，只有最近观看那一行显式开启。
     */
    public CustomRowPresenter(int spacing, int focusZoomFactor, int strategy, boolean circular) {
        super(focusZoomFactor);
        this.spacing = spacing;
        this.strategy = strategy;
        this.circular = circular;
        setShadowEnabled(false);
        setSelectEffectEnabled(false);
        setKeepChildForeground(false);
    }

    @Override
    @SuppressLint("RestrictedApi")
    protected void initializeRowViewHolder(RowPresenter.ViewHolder holder) {
        super.initializeRowViewHolder(holder);
        ViewHolder vh = (ViewHolder) holder;
        vh.getGridView().setFocusScrollStrategy(strategy);
        vh.getGridView().setHorizontalSpacing(ResUtil.dp2px(spacing));
        if (circular) wrapFocus(vh.getGridView());
    }

    /**
     * 焦点环绕：只在焦点已落在首/末项时，把「左/右」方向键消费掉并跳转到另一头。
     * 不做任何普通情况下的拦截，不影响 Leanback 默认的焦点移动与滚动动画。
     */
    private void wrapFocus(HorizontalGridView grid) {
        grid.setOnKeyInterceptListener(event -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (grid.getChildCount() == 0) return false;
            int pos = grid.getSelectedPosition();
            if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT && pos == 0) {
                grid.setSelectedPosition(grid.getAdapter().getItemCount() - 1);
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT && pos == grid.getAdapter().getItemCount() - 1) {
                grid.setSelectedPosition(0);
                return true;
            }
            return false;
        });
    }
}