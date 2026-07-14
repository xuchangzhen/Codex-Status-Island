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

/** A small, auto-collapsing overlay inspired by the iPhone Dynamic Island. */
final class OverlayController {
    private static final int COMPACT_WIDTH_DP = 62;
    private static final int COMPACT_HEIGHT_DP = 24;
    private static final int EXPANDED_HEIGHT_DP = 46;
    private static final long NORMAL_HOLD_MS = 4000L;
    private static final long IMPORTANT_HOLD_MS = 6500L;

    private final Context context;
    private final WindowManager windowManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable collapseTask = () -> setExpanded(false, true);

    private LinearLayout pill;
    private View dot;
    private TextView text;
    private WindowManager.LayoutParams params;
    private ObjectAnimator pulse;
    private ValueAnimator sizeAnimator;
    private StatusState current;
    private String lastStateName;
    private boolean expanded;
    private boolean showingDetail;

    OverlayController(Context context) {
        this.context = context;
        this.windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    boolean canShow() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context);
    }

    void update(StatusState state) {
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

        showingDetail = false;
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
        pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(0, 0, 0, 0);
        pill.setElevation(dp(12));

        dot = new View(context);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotParams.rightMargin = dp(9);
        pill.addView(dot, dotParams);

        text = new TextView(context);
        text.setTextColor(Color.WHITE);
        text.setTextSize(13);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        text.setMarqueeRepeatLimit(-1);
        text.setHorizontallyScrolling(true);
        text.setSelected(true);
        text.setMaxWidth(dp(300));
        pill.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        dot.setVisibility(View.GONE);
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
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(2);

        pill.setOnClickListener(view -> {
            if (current == null) return;
            if (!expanded) {
                showingDetail = false;
                text.setText(current.label);
                expandTemporarily();
                return;
            }
            showingDetail = !showingDetail;
            text.setText(showingDetail ? current.detail : current.label);
            text.setSelected(true);
            scheduleCollapse();
        });
        pill.setOnTouchListener(new DragListener());
    }

    private void applyState() {
        if (current == null) return;
        text.setText(current.label);
        text.setSelected(true);
        pill.setBackground(pillBackground(current.color));
        dot.setBackground(circle(current.color));
        if (expanded) restartPulse();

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
        main.removeCallbacks(collapseTask);

        if (value) {
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(dp(14), dp(7), dp(14), dp(7));
            dot.setVisibility(View.VISIBLE);
            text.setVisibility(View.VISIBLE);
            text.setAlpha(1f);
            restartPulse();
        } else {
            stopPulse();
            showingDetail = false;
            dot.setVisibility(View.GONE);
            text.setVisibility(View.GONE);
            pill.setPadding(0, 0, 0, 0);
            pill.setGravity(Gravity.CENTER);
        }

        int targetWidth = value ? expandedWidth() : dp(COMPACT_WIDTH_DP);
        int targetHeight = dp(value ? EXPANDED_HEIGHT_DP : COMPACT_HEIGHT_DP);
        if (animate && pill.getParent() != null) {
            animateSize(targetWidth, targetHeight);
        } else {
            params.width = targetWidth;
            params.height = targetHeight;
            if (pill.getParent() != null) windowManager.updateViewLayout(pill, params);
        }
    }

    private void animateSize(int targetWidth, int targetHeight) {
        cancelSizeAnimation();
        final int startWidth = params.width;
        final int startHeight = params.height;
        sizeAnimator = ValueAnimator.ofFloat(0f, 1f);
        sizeAnimator.setDuration(240L);
        sizeAnimator.setInterpolator(new DecelerateInterpolator());
        sizeAnimator.addUpdateListener(animation -> {
            float fraction = (float) animation.getAnimatedValue();
            params.width = startWidth + Math.round((targetWidth - startWidth) * fraction);
            params.height = startHeight + Math.round((targetHeight - startHeight) * fraction);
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
        return Math.min(screenWidth - dp(24), dp(360));
    }

    private void restartPulse() {
        stopPulse();
        if (current == null || !current.pulse || !expanded) return;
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
        drawable.setColor(Color.rgb(5, 5, 7));
        drawable.setCornerRadius(dp(24));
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
                    if (!dragged) view.performClick();
                    return true;
                default:
                    return false;
            }
        }
    }
}
