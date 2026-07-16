package com.statusled.island;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 将 StatusState 渲染为系统级悬浮窗；它只消费显示模型，不关心状态来自局域网还是云端。
 */
final class OverlayController {
    private static final int COMPACT_WIDTH_DP = 82;
    private static final int COMPACT_HEIGHT_DP = 28;
    private static final int EXPANDED_HEIGHT_DP = 38;
    private static final int COMPACT_Y_DP = 4;
    private static final int EXPANDED_GAP_DP = 0;
    private static final long NORMAL_HOLD_MS = 4000L;
    private static final long IMPORTANT_HOLD_MS = 6500L;
    private static final int COMPACT_TOUCH_WIDTH_DP = 112;
    private static final int COMPACT_TOUCH_HEIGHT_DP = 48;
    private static final int COMPACT_TOUCH_OVERLAP_DP = 2;

    private final Context context;
    private final WindowManager windowManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable collapseTask = () -> setExpanded(false, true);

    private LinearLayout pill;
    private View dot;
    private View cameraGap;
    //private View compactAccent;
    private TextView text;
    private WindowManager.LayoutParams params;
    private ObjectAnimator pulse;
    private ValueAnimator sizeAnimator;
    private StatusState current;
    private String lastStateName;
    private boolean expanded;
    private View compactTouchZone;
    private WindowManager.LayoutParams compactTouchParams;
    private final Runnable showCompactTouchZoneTask = this::showCompactTouchZone;

    OverlayController(Context context) {
        this.context = context;
        this.windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    boolean canShow() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context);
    }

    void update(StatusState state) {
        // StatusService 每次收到状态都会调用这里。先更新模型，再按 visible/权限决定
        // 是否创建或移除 WindowManager 视图，避免网络层直接处理 UI 生命周期。
        boolean firstState = current == null;
        boolean stateChanged = lastStateName == null || !lastStateName.equals(state.name);
        current = state;
        lastStateName = state.name;

        if (!state.visible) {
            hide();
            return;
        }
        if (!canShow()) return;
        if (pill == null) createView();

        applyState();
        if (pill.getParent() == null) windowManager.addView(pill, params);

        // The initial idle connection should stay unobtrusive. Every real state
        // transition expands briefly, then returns to the camera-sized capsule.
        if (stateChanged && !(firstState && "idle".equals(state.name))) {
            expandTemporarily();
        } else if (!expanded) {
            setExpanded(false, false);
        }
    }

    void hide() {
        main.removeCallbacks(showCompactTouchZoneTask);
        hideCompactTouchZone();
        main.removeCallbacks(collapseTask);
        stopPulse();
        cancelSizeAnimation();
        if (pill != null && pill.getParent() != null) windowManager.removeView(pill);
    }

    void destroy() {
        hide();
        pill = null;
    }

    private void createView() {
        // 视图只创建一次，后续状态更新只替换颜色、文案和动画状态，减少悬浮窗反复
        // add/remove 带来的闪烁和 WindowManager 时序问题。
        pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(0, 0, 0, 0);
        pill.setElevation(dp(12));

        dot = new View(context);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(7), dp(7));
        pill.addView(dot, dotParams);

        // Keep a clean dark area behind the physical camera while showing the
        // current Codex colour on both sides of it.
        cameraGap = new View(context);
        LinearLayout.LayoutParams cameraGapParams = new LinearLayout.LayoutParams(dp(28), dp(1));
        cameraGapParams.leftMargin = dp(7);
        cameraGapParams.rightMargin = dp(7);
        pill.addView(cameraGap, cameraGapParams);

        //compactAccent = new View(context);
        //pill.addView(compactAccent, new LinearLayout.LayoutParams(dp(7), dp(7)));

        text = new TextView(context);
        text.setTextColor(Color.WHITE);
        text.setTextSize(12);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        text.setMarqueeRepeatLimit(-1);
        text.setHorizontallyScrolling(true);
        text.setSelected(true);
        text.setMaxWidth(dp(220));
        pill.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        text.setVisibility(View.GONE);

        params = new WindowManager.LayoutParams(
                dp(COMPACT_WIDTH_DP),
                dp(COMPACT_HEIGHT_DP),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
        );

            // 收起态胶囊很窄，额外透明层仅扩大可点击区域；其尺寸与位置参数保持不变。
            compactTouchZone = new View(context);
            compactTouchZone.setBackgroundColor(Color.TRANSPARENT);
            compactTouchZone.setClickable(true);
            compactTouchZone.setOnClickListener(view -> toggleExpanded());

            compactTouchParams = new WindowManager.LayoutParams(
                    dp(COMPACT_TOUCH_WIDTH_DP),
                    dp(COMPACT_TOUCH_HEIGHT_DP),
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
            );
            compactTouchParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;

        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = compactY();

        pill.setOnTouchListener(new DragListener());
    }

    private void toggleExpanded() {
        if (current == null || text == null) return;

        // 以实际显示状态为准，避免 expanded 变量与界面动画不同步。
        if (text.getVisibility() == View.VISIBLE) {
            setExpanded(false, true);
        } else {
            text.setText(current.label);
            expandTemporarily();
        }
    }

    private void applyState() {
        if (current == null) return;
        text.setText(current.label);
        text.setSelected(true);
        pill.setBackground(pillBackground(current.color));
        dot.setBackground(circle(current.color));
        //compactAccent.setBackground(circle(current.color));
        restartPulse();

        pill.setScaleX(0.97f);
        pill.setScaleY(0.97f);
        pill.animate().scaleX(1f).scaleY(1f).setDuration(170).start();
    }

    private void expandTemporarily() {
        setExpanded(true, true);
        scheduleCollapse();
    }

    private void scheduleCollapse() {
        main.removeCallbacks(collapseTask);
        long delay = current != null && ("permission".equals(current.name) || "blocked".equals(current.name))
                ? IMPORTANT_HOLD_MS : NORMAL_HOLD_MS;
        main.postDelayed(collapseTask, delay);
    }

    private void setExpanded(boolean value, boolean animate) {
        if (pill == null || params == null) return;
        expanded = value;
        // 展开时移除透明点击层，避免它盖住文字区域；收起动画结束后再加回，确保
        // 点击始终由当前可见形态接收。
        if (value) {
            main.removeCallbacks(showCompactTouchZoneTask);
            hideCompactTouchZone();
        }
        main.removeCallbacks(collapseTask);

        if (value) {
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(dp(12), dp(5), dp(12), dp(5));
            dot.setVisibility(View.VISIBLE);
            LinearLayout.LayoutParams dotParams = (LinearLayout.LayoutParams) dot.getLayoutParams();
            dotParams.rightMargin = dp(8);
            dot.setLayoutParams(dotParams);
            cameraGap.setVisibility(View.GONE);
            //compactAccent.setVisibility(View.GONE);
            text.setVisibility(View.VISIBLE);
            text.setAlpha(1f);
            restartPulse();
        } else {
            dot.setVisibility(View.VISIBLE);
            LinearLayout.LayoutParams dotParams = (LinearLayout.LayoutParams) dot.getLayoutParams();
            dotParams.rightMargin = 0;
            dot.setLayoutParams(dotParams);
            cameraGap.setVisibility(View.VISIBLE);
            //compactAccent.setVisibility(View.VISIBLE);
            text.setVisibility(View.GONE);
            pill.setPadding(0, 0, 0, 0);
            pill.setGravity(Gravity.CENTER);
            restartPulse();
        }

        int targetWidth = value ? expandedWidth() : dp(COMPACT_WIDTH_DP);
        int targetHeight = dp(value ? EXPANDED_HEIGHT_DP : COMPACT_HEIGHT_DP);
        int targetY = value ? expandedY() : compactY();
        if (animate && pill.getParent() != null) {
            animateLayout(targetWidth, targetHeight, targetY);
        } else {
            params.width = targetWidth;
            params.height = targetHeight;
            params.y = targetY;
            if (pill.getParent() != null) windowManager.updateViewLayout(pill, params);
        }
        if (!value) {
            main.removeCallbacks(showCompactTouchZoneTask);
            main.postDelayed(showCompactTouchZoneTask, animate ? 230L : 0L);
        }
    }

    private void animateLayout(int targetWidth, int targetHeight, int targetY) {
        // 同一份 LayoutParams 同时驱动宽、高、纵向位置，保证 WindowManager 中的
        // 胶囊在整个过渡期间保持一致，而不是由多个动画互相覆盖。
        cancelSizeAnimation();
        final int startWidth = params.width;
        final int startHeight = params.height;
        final int startY = params.y;
        sizeAnimator = ValueAnimator.ofFloat(0f, 1f);
        sizeAnimator.setDuration(240L);
        sizeAnimator.setInterpolator(new DecelerateInterpolator());
        sizeAnimator.addUpdateListener(animation -> {
            float fraction = (float) animation.getAnimatedValue();
            params.width = startWidth + Math.round((targetWidth - startWidth) * fraction);
            params.height = startHeight + Math.round((targetHeight - startHeight) * fraction);
            params.y = startY + Math.round((targetY - startY) * fraction);
            if (pill != null && pill.getParent() != null) {
                windowManager.updateViewLayout(pill, params);
            }
        });
        sizeAnimator.start();
    }

    private void cancelSizeAnimation() {
        if (sizeAnimator != null) sizeAnimator.cancel();
        sizeAnimator = null;
    }

    private int expandedWidth() {
        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        int contentWidth = (int) Math.ceil(text.getPaint().measureText(current == null ? "Codex" : current.label));
        return Math.min(screenWidth - dp(32), Math.max(dp(148), contentWidth + dp(52)));
    }

    private int compactY() {
        return dp(COMPACT_Y_DP);
    }

    private int expandedY() {
        return compactY() + dp(28);
    }

    private void restartPulse() {
        stopPulse();
        if (current == null || !current.pulse) return;
        pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f, 1f);
        pulse.setDuration("permission".equals(current.name) || "blocked".equals(current.name) ? 650 : 1300);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.start();
    }

    private void stopPulse() {
        if (pulse != null) pulse.cancel();
        pulse = null;
        if (dot != null) dot.setAlpha(1f);
    }

    private GradientDrawable pillBackground(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(Color.argb(247, 13, 15, 20));
        drawable.setCornerRadius(dp(20));
        drawable.setStroke(dp(1), color);
        return drawable;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private final class DragListener implements View.OnTouchListener {
        private float downX;
        private float downY;
        private int startX;
        private int startY;
        private boolean dragged;

        @Override public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    startX = params.x;
                    startY = params.y;
                    dragged = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    if (Math.abs(dx) + Math.abs(dy) > dp(6)) dragged = true;
                    if (dragged) {
                        params.x = startX + Math.round(dx);
                        params.y = Math.max(0, startY + Math.round(dy));
                        if (pill.getParent() != null) windowManager.updateViewLayout(pill, params);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    // 用移动阈值区分拖动和点击：拖动只调整悬浮窗位置，点击才切换展开。
                    if (!dragged) toggleExpanded();
                    return true;
                default:
                    return false;
            }
        }
    }
    private void showCompactTouchZone() {
        if (compactTouchZone == null || compactTouchParams == null
                || expanded || pill == null || pill.getParent() == null) {
            return;
        }

        compactTouchParams.x = params.x;
        // 透明层覆盖整个收起态岛，并向下多延伸一小段。
        compactTouchParams.y = params.y - dp(COMPACT_TOUCH_OVERLAP_DP);

        if (compactTouchZone.getParent() == null) {
            windowManager.addView(compactTouchZone, compactTouchParams);
        } else {
            windowManager.updateViewLayout(compactTouchZone, compactTouchParams);
        }
    }

    private void hideCompactTouchZone() {
        if (compactTouchZone != null && compactTouchZone.getParent() != null) {
            windowManager.removeView(compactTouchZone);
        }
    }
}
