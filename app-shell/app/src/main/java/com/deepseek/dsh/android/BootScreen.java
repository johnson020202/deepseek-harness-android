package com.deepseek.dsh.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/** The four milestones are engine/service events, not an elapsed-time estimate. */
final class BootScreen extends ScrollView {
    static final int NIGHT = 0xff060a16;
    private static final int ICE = 0xff55f6ed, PINK = 0xffff78d9, INK = 0xffecf5ff, MUTED = 0xffaabbd8;
    private static final int CAPTION = 14, BODY = 16, TITLE = 30;
    private final LinearLayout stack;
    private final TextView stage, detail, hint;
    private final Button retry;
    private final ProgressBar progress;
    private final Core core;
    private int last;
    private boolean alternate;

    BootScreen(Context context, Runnable restart) {
        super(context);
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff0a2132, NIGHT, 0xff190d2c}));
        stack = new LinearLayout(context);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setGravity(Gravity.CENTER);
        stack.setPadding(dp(28), dp(20), dp(28), dp(20));
        addView(stack, new ScrollView.LayoutParams(-1, -2));
        label("D S H    /    L O C A L    0 1", CAPTION, ICE, 0);
        core = new Core(context);
        core.setContentDescription("切换核心配色");
        stack.addView(core, new LinearLayout.LayoutParams(-1, dp(210)));
        label("DeepSeek Harness", TITLE, INK, 0).setTypeface(Typeface.DEFAULT_BOLD);
        stage = label("", BODY, INK, 24);
        progress = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(4);
        progress.setProgressTintList(ColorStateList.valueOf(ICE));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(0xff303e56));
        LinearLayout.LayoutParams track = new LinearLayout.LayoutParams(-1, dp(10));
        track.topMargin = dp(16);
        stack.addView(progress, track);
        hint = label("轻触核心切换频段", CAPTION, MUTED, 14);
        core.setOnClickListener(v -> {
            alternate = !alternate;
            int color = alternate ? PINK : ICE;
            progress.setProgressTintList(ColorStateList.valueOf(color));
            hint.setText(alternate ? "02   //   霓虹脉冲" : "01   //   极光脉冲");
            hint.setTextColor(color);
            core.invalidate();
        });
        retry = new Button(context);
        retry.setText("重新启动");
        retry.setMinHeight(dp(48));
        retry.setOnClickListener(v -> { reset(); restart.run(); });
        stack.addView(retry);
        detail = label("", CAPTION, PINK, 10);
        reset();
    }

    private TextView label(String value, int size, int color, int gap) {
        TextView text = new TextView(getContext());
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(size);
        text.setText(value);
        text.setTextColor(color);
        text.setGravity(Gravity.CENTER);
        text.setPadding(0, dp(gap), 0, 0);
        stack.addView(text);
        return text;
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    void reset() {
        last = 0;
        scrollTo(0, 0);
        detail.setVisibility(GONE);
        retry.setVisibility(GONE);
        core.setVisibility(VISIBLE);
        hint.setVisibility(VISIBLE);
        progress.setVisibility(VISIBLE);
        advance(1);
    }

    void advance(int n) {
        if (n <= last || failed()) return;
        last = n;
        String[] steps = {"", "准备本地运行环境", "启动推理服务", "连接工作区", "工作区已就绪"};
        stage.setText("0" + n + " / 04    " + steps[n]);
        progress.setProgress(n, n < 4 && ValueAnimator.areAnimatorsEnabled());
    }

    boolean failed() { return retry.getVisibility() == VISIBLE; }

    void fail(String message) {
        stage.setText("启动失败");
        core.setVisibility(GONE);
        hint.setVisibility(GONE);
        progress.setVisibility(GONE);
        retry.setVisibility(VISIBLE);
        detail.setText(message);
        detail.setVisibility(VISIBLE);
    }

    private final class Core extends View {
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path hex = new Path();
        Core(Context c) {
            super(c);
            for (int i = 0; i < 6; i++) {
                double a = i * Math.PI / 3;
                float x = 46 * (float)Math.sin(a), y = 46 * (float)Math.cos(a);
                if (i == 0) hex.moveTo(x, y); else hex.lineTo(x, y);
            }
            hex.close();
        }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            boolean animate = isShown() && hasWindowFocus() && ValueAnimator.areAnimatorsEnabled();
            float phase = animate ? (SystemClock.uptimeMillis() % 12000) * .03f : 0;
            float scale = Math.min(getWidth(), getHeight()) / 216f;
            c.translate(getWidth() / 2f, getHeight() / 2f);
            c.scale(scale, scale);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(1);
            pen.setColor(0xff254156);
            for (int i = -5; i <= 5; i++) {
                c.drawLine(i*16, -80, i*16, 80, pen);
                c.drawLine(-80, i*16, 80, i*16, pen);
            }
            int primary = alternate ? PINK : ICE;
            pen.setColor(primary);
            for (int i = 0; i < 60; i++) {
                c.drawLine(0, 86, 0, i % 5 == 0 ? 94 : 89, pen);
                c.rotate(6);
            }
            pen.setStrokeWidth(3);
            for (int i = 0; i < 3; i++)
                c.drawArc(-74, -74, 74, 74, phase + 120*i, 67, false, pen);
            pen.setColor(alternate ? ICE : PINK);
            c.drawArc(-64, -64, 64, 64, -phase*2, 122, false, pen);
            c.drawArc(-64, -64, 64, 64, 180-phase*2, 122, false, pen);
            c.rotate(phase);
            pen.setColor(primary);
            c.drawPath(hex, pen);
            c.rotate(-phase*2);
            c.scale(.72f, .72f);
            c.drawPath(hex, pen);
            pen.setStyle(Paint.Style.FILL);
            c.drawCircle(0, 0, 10 + 3*(float)Math.sin(phase*.10472), pen);
            if (animate) postInvalidateDelayed(33);
        }
        @Override public void onWindowFocusChanged(boolean focus) {
            super.onWindowFocusChanged(focus);
            if (focus) invalidate();
        }
    }
}
