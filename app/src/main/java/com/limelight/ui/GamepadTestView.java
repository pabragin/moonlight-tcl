package com.limelight.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.limelight.nvstream.input.ControllerPacket;

/**
 * The gamepad test screen's picture of a pad: every button lights while it is held, the sticks show where they
 * are (and light when clicked), the triggers fill up. State in Moonlight's own terms (ControllerPacket flags,
 * sticks -1..1 with positive Y down as Android reports it, triggers 0..1), whatever the pad's driver.
 */
public class GamepadTestView extends View {
    private static final int IDLE = 0xFF3A3A40;
    private static final int OUTLINE = 0xFF5C5C63;
    private static final int ACCENT = 0xFF4C8DFF;
    private static final int LABEL = 0xFFFFFFFF;
    private static final int LABEL_DIM = 0xFFB8B8BC;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private int buttons;
    private boolean showPaddles;
    private float lsx, lsy, rsx, rsy, lt, rt;

    public GamepadTestView(Context context) {
        super(context);
        init();
    }

    public GamepadTestView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(OUTLINE);
        text.setTextAlign(Paint.Align.CENTER);
        setFocusable(false);
    }

    public void setState(int buttonFlags, float leftStickX, float leftStickY, float rightStickX, float rightStickY,
                         float leftTrigger, float rightTrigger) {
        buttons = buttonFlags;
        lsx = clamp(leftStickX, -1, 1);
        lsy = clamp(leftStickY, -1, 1);
        rsx = clamp(rightStickX, -1, 1);
        rsy = clamp(rightStickY, -1, 1);
        lt = clamp(leftTrigger, 0, 1);
        rt = clamp(rightTrigger, 0, 1);
        invalidate();
    }

    /** Back paddles (P1-P4) only for pads that have them */
    public void setShowPaddles(boolean show) {
        if (show != showPaddles) {
            showPaddles = show;
            invalidate();
        }
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private boolean on(int flag) {
        return (buttons & flag) != 0;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        float u = Math.min(w / 16f, h / 9f); // one unit of a 16:9 grid
        float ox = (w - 16 * u) / 2, oy = (h - 9 * u) / 2;
        float density = getResources().getDisplayMetrics().density;
        stroke.setStrokeWidth(1.5f * density);
        text.setTextSize(0.42f * u);

        // Triggers: bars that fill with the travel, the value under them
        bar(canvas, ox + 1.2f * u, oy + 0.3f * u, 3.4f * u, 0.55f * u, lt, "LT " + Math.round(lt * 100) + "%");
        bar(canvas, ox + 11.4f * u, oy + 0.3f * u, 3.4f * u, 0.55f * u, rt, "RT " + Math.round(rt * 100) + "%");
        // Bumpers
        pill(canvas, ox + 1.2f * u, oy + 1.5f * u, 3.4f * u, 0.7f * u, on(ControllerPacket.LB_FLAG), "LB");
        pill(canvas, ox + 11.4f * u, oy + 1.5f * u, 3.4f * u, 0.7f * u, on(ControllerPacket.RB_FLAG), "RB");

        // Centre: View (Back), Guide, Menu (Start), Share
        dot(canvas, ox + 6.6f * u, oy + 3.6f * u, 0.38f * u, on(ControllerPacket.BACK_FLAG), "−");
        dot(canvas, ox + 8f * u, oy + 2.7f * u, 0.5f * u, on(ControllerPacket.SPECIAL_BUTTON_FLAG), "⌂");
        dot(canvas, ox + 9.4f * u, oy + 3.6f * u, 0.38f * u, on(ControllerPacket.PLAY_FLAG), "+");
        dot(canvas, ox + 8f * u, oy + 4.3f * u, 0.3f * u, on(ControllerPacket.MISC_FLAG), "");

        // Left stick, D-pad, right stick, face buttons
        stick(canvas, ox + 3f * u, oy + 4f * u, 1.3f * u, lsx, lsy, on(ControllerPacket.LS_CLK_FLAG), "L");
        dpad(canvas, ox + 5.6f * u, oy + 6.8f * u, 0.55f * u);
        stick(canvas, ox + 10.4f * u, oy + 6.8f * u, 1.3f * u, rsx, rsy, on(ControllerPacket.RS_CLK_FLAG), "R");
        float fx = ox + 13f * u, fy = oy + 4f * u, d = 0.95f * u, r = 0.46f * u;
        dot(canvas, fx, fy - d, r, on(ControllerPacket.Y_FLAG), "Y");
        dot(canvas, fx - d, fy, r, on(ControllerPacket.X_FLAG), "X");
        dot(canvas, fx + d, fy, r, on(ControllerPacket.B_FLAG), "B");
        dot(canvas, fx, fy + d, r, on(ControllerPacket.A_FLAG), "A");

        // Paddles, when the pad has them: top centre, between the trigger bars, clear of the sticks' values
        if (!showPaddles) {
            return;
        }
        float py = oy + 0.32f * u;
        pill(canvas, ox + 5.4f * u, py, 1.1f * u, 0.5f * u, on(ControllerPacket.PADDLE1_FLAG), "P1");
        pill(canvas, ox + 6.7f * u, py, 1.1f * u, 0.5f * u, on(ControllerPacket.PADDLE2_FLAG), "P2");
        pill(canvas, ox + 8.2f * u, py, 1.1f * u, 0.5f * u, on(ControllerPacket.PADDLE3_FLAG), "P3");
        pill(canvas, ox + 9.5f * u, py, 1.1f * u, 0.5f * u, on(ControllerPacket.PADDLE4_FLAG), "P4");
    }

    private void label(Canvas canvas, String s, float cx, float cy, boolean lit) {
        text.setColor(lit ? LABEL : LABEL_DIM);
        canvas.drawText(s, cx, cy - (text.descent() + text.ascent()) / 2, text);
    }

    private void dot(Canvas canvas, float cx, float cy, float r, boolean lit, String s) {
        fill.setColor(lit ? ACCENT : IDLE);
        canvas.drawCircle(cx, cy, r, fill);
        canvas.drawCircle(cx, cy, r, stroke);
        if (!s.isEmpty()) {
            label(canvas, s, cx, cy, lit);
        }
    }

    private void pill(Canvas canvas, float x, float y, float w, float h, boolean lit, String s) {
        rect.set(x, y, x + w, y + h);
        fill.setColor(lit ? ACCENT : IDLE);
        canvas.drawRoundRect(rect, h / 2, h / 2, fill);
        canvas.drawRoundRect(rect, h / 2, h / 2, stroke);
        label(canvas, s, rect.centerX(), rect.centerY(), lit);
    }

    private void bar(Canvas canvas, float x, float y, float w, float h, float value, String s) {
        rect.set(x, y, x + w, y + h);
        fill.setColor(IDLE);
        canvas.drawRoundRect(rect, h / 2, h / 2, fill);
        if (value > 0) {
            rect.set(x, y, x + Math.max(h, w * value), y + h);
            fill.setColor(ACCENT);
            canvas.drawRoundRect(rect, h / 2, h / 2, fill);
        }
        rect.set(x, y, x + w, y + h);
        canvas.drawRoundRect(rect, h / 2, h / 2, stroke);
        label(canvas, s, rect.centerX(), rect.centerY(), value > 0);
    }

    private void stick(Canvas canvas, float cx, float cy, float r, float x, float y, boolean clicked, String s) {
        fill.setColor(clicked ? 0xFF24406E : IDLE);
        canvas.drawCircle(cx, cy, r, fill);
        canvas.drawCircle(cx, cy, r, stroke);
        // Cross hair and the stick's position
        canvas.drawLine(cx - r, cy, cx + r, cy, stroke);
        canvas.drawLine(cx, cy - r, cx, cy + r, stroke);
        float px = cx + x * r, py = cy + y * r;
        fill.setColor(clicked ? LABEL : ACCENT);
        canvas.drawCircle(px, py, 0.28f * r, fill);
        // Value under the stick, up positive as a player reads it
        float size = text.getTextSize();
        text.setTextSize(0.3f * r);
        label(canvas, String.format(java.util.Locale.ROOT, "%s %+.2f %+.2f", s, x, -y), cx, cy + r + 0.32f * r, clicked);
        text.setTextSize(size);
    }

    private void dpad(Canvas canvas, float cx, float cy, float s) {
        square(canvas, cx, cy - s * 1.05f, s, on(ControllerPacket.UP_FLAG));
        square(canvas, cx, cy + s * 1.05f, s, on(ControllerPacket.DOWN_FLAG));
        square(canvas, cx - s * 1.05f, cy, s, on(ControllerPacket.LEFT_FLAG));
        square(canvas, cx + s * 1.05f, cy, s, on(ControllerPacket.RIGHT_FLAG));
    }

    private void square(Canvas canvas, float cx, float cy, float s, boolean lit) {
        rect.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2);
        fill.setColor(lit ? ACCENT : IDLE);
        canvas.drawRoundRect(rect, s / 5, s / 5, fill);
        canvas.drawRoundRect(rect, s / 5, s / 5, stroke);
    }
}
