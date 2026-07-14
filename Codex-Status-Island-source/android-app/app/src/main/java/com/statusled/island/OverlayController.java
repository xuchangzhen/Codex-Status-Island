package com.statusled.island;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

final class OverlayController {
    private final Context context;
    private final WindowManager windowManager;
    private LinearLayout pill;
    private View dot;
    private TextView text;
    private WindowManager.LayoutParams params;
    private ObjectAnimator pulse;
    private StatusState current;
    private boolean showingDetail;

    OverlayController(Context context) {
        this.context = context;
        this.windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    boolean canShow() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context);
    }

    void update(StatusState state) {
        current = state;
        if (!state.visible) {
            hide();
            return;
        }
        if (!canShow()) return;
        if (pill == null) createView();
        showingDetail = false;
        applyState();
        if (pill.getParent() == null) windowManager.addView(pill, params);
    }

    void hide() {
        stopPulse();
        if (pill != null && pill.getParent() != null) windowManager.removeView(pill);
    }

    void destroy() {
        hide();
        pill = null;
    }

    private void createView() {
        pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(16), dp(9), dp(16), dp(9));
        pill.setElevation(dp(12));

        dot = new View(context);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotParams.rightMargin = dp(10);
        pill.addView(dot, dotParams);

        text = new TextView(context);
        text.setTextColor(Color.WHITE);
        text.setTextSize(14);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        text.setMarqueeRepeatLimit(-1);
        text.setHorizontallyScrolling(true);
        text.setSelected(true);
        text.setMaxWidth(dp(300));
        pill.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        int maxWidth = Math.min(context.getResources().getDisplayMetrics().widthPixels - dp(24), dp(360));
        params = new WindowManager.LayoutParams(
                maxWidth,
                dp(50),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(8);

        pill.setOnClickListener(view -> {
            if (current == null) return;
            showingDetail = !showingDetail;
            text.setText(showingDetail ? current.detail : current.label);
            text.setSelected(true);
        });
        pill.setOnTouchListener(new DragListener());
    }

    private void applyState() {
        if (current == null) return;
        text.setText(current.label);
        text.setSelected(true);
        pill.setBackground(pillBackground(current.color));
        dot.setBackground(circle(current.color));
        stopPulse();
        if (current.pulse) {
            pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f, 1f);
            pulse.setDuration(current.name.equals("permission") || current.name.equals("blocked") ? 650 : 1300);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.start();
        }
        pill.setScaleX(0.96f);
        pill.setScaleY(0.96f);
        pill.animate().scaleX(1f).scaleY(1f).setDuration(180).setListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) { pill.setScaleX(1f); pill.setScaleY(1f); }
        }).start();
    }

    private void stopPulse() {
        if (pulse != null) pulse.cancel();
        pulse = null;
        if (dot != null) dot.setAlpha(1f);
    }

    private GradientDrawable pillBackground(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(Color.rgb(9, 9, 11));
        drawable.setCornerRadius(dp(25));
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
