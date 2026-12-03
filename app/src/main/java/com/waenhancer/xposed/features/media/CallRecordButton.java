package com.waenhancer.xposed.features.media;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.lang.ref.WeakReference;
import java.util.Locale;

/**
 * The record control laid over WhatsApp's call screen. It is drawn to match WhatsApp's own call
 * controls (translucent round buttons with a small label underneath), or as a slim pill or a
 * small dot. It is added on top of the screen's content, so WhatsApp's own layout is never changed.
 */
@SuppressLint("ViewConstructor")
final class CallRecordButton extends View {

    interface Listener { void onToggle(); }

    /** What the user picked in WAEX; read once per call screen. */
    static final class Config {
        String style = "native";      // native | pill | dot
        String position = "top_end";  // top_end | top_start | top_center | bottom_end | bottom_start
        float scale = 1f;
        float alpha = 1f;
        boolean draggable = true;
        boolean haptics = true;
        boolean holdToStop = false;
        boolean showTimer = true;
        String resetToken = "";
    }

    private static final String TAG_OVERLAY = "waex_call_record_button";
    /** Where the button was dragged to; kept in WhatsApp's own storage, never in WAEX settings. */
    private static final String POSITION_PREFS = "waex_call_record_button";
    private static final int RED = 0xFFF15C6D;
    private static final int RED_DEEP = 0xFFE53935;

    private final Config config;
    private final Listener listener;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final boolean slovak;
    private boolean recording;
    private long recordingSince;
    private boolean pressed;

    // Touch handling: tap toggles, dragging moves, holding stops when "hold to stop" is on.
    private float downRawX, downRawY, downX, downY;
    private boolean dragging;
    private boolean longPressFired;
    private final int touchSlop;
    private final Runnable longPress = this::onLongPress;

    private void onLongPress() {
        longPressFired = true;
        if (recording && config.holdToStop) fire();
    }

    private CallRecordButton(Context context, Config config, Listener listener) {
        super(context);
        this.config = config;
        this.listener = listener;
        this.slovak = "sk".equals(Locale.getDefault().getLanguage()) || "cs".equals(Locale.getDefault().getLanguage());
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        stroke.setStyle(Paint.Style.STROKE);
        label.setTextAlign(Paint.Align.CENTER);
        label.setColor(Color.WHITE);
        label.setTextSize(dp(12));
        setAlpha(config.alpha);
        setClickable(true);
        setFocusable(true);
        setContentDescription(word("record"));
        setElevation(dp(2));
    }

    /** Shows the button on this Activity (once) and returns it; null if the screen has no content view. */
    @Nullable
    static CallRecordButton attach(@NonNull Activity activity, @NonNull Config config, @NonNull Listener listener) {
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null) return null;
        View existing = content.findViewWithTag(TAG_OVERLAY);
        if (existing instanceof CallRecordButton) {
            CallRecordButton old = (CallRecordButton) existing;
            if (old.config.style.equals(config.style) && old.config.scale == config.scale
                    && old.config.position.equals(config.position)) return old;
            content.removeView(old); // Settings changed since it was added.
        }
        CallRecordButton button = new CallRecordButton(activity, config, listener);
        button.setTag(TAG_OVERLAY);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, gravityFor(config.position));
        float density = activity.getResources().getDisplayMetrics().density;
        int side = (int) (16 * density);
        boolean bottom = config.position.startsWith("bottom");
        params.leftMargin = side;
        params.rightMargin = side;
        // Top: below WhatsApp's name and call timer. Bottom: above the row of call controls.
        if (bottom) params.bottomMargin = (int) (210 * density); else params.topMargin = (int) (104 * density);
        SharedPreferences saved = button.positions();
        if (!config.resetToken.equals(saved.getString("reset", ""))) {
            // "Reset position" was tapped in WAEX since the last call.
            saved.edit().clear().putString("reset", config.resetToken).apply();
        }
        content.addView(button, params);
        if (config.draggable) content.post(button::restoreDraggedPosition);
        return button;
    }

    private static int gravityFor(String position) {
        switch (position) {
            case "top_start": return Gravity.TOP | Gravity.START;
            case "top_center": return Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            case "bottom_end": return Gravity.BOTTOM | Gravity.END;
            case "bottom_start": return Gravity.BOTTOM | Gravity.START;
            default: return Gravity.TOP | Gravity.END;
        }
    }

    /** Call screens by Activity name; the call list and call history are excluded. */
    static boolean isCallScreenName(@NonNull String simpleName) {
        String name = simpleName.toLowerCase(Locale.ROOT);
        if (name.contains("calllog") || name.contains("callslist") || name.contains("callhistory")) return false;
        return name.contains("voip") || name.endsWith("callactivity") || name.contains("callscreen")
                || name.contains("incall") || name.contains("ongoingcall");
    }

    static void detach(@Nullable WeakReference<CallRecordButton> reference) {
        CallRecordButton button = reference == null ? null : reference.get();
        if (button != null && button.getParent() instanceof ViewGroup) {
            ((ViewGroup) button.getParent()).removeView(button);
        }
    }

    void setRecording(boolean value) {
        if (recording == value) return;
        recording = value;
        recordingSince = SystemClock.elapsedRealtime();
        setContentDescription(word(value ? "stop" : "record"));
        requestLayout(); // The pill changes width.
        invalidate();
    }

    // ─── Size ───────────────────────────────────────────────────────────

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w, h;
        switch (config.style) {
            case "pill":
                label.setTextSize(dp(13));
                w = (int) (dp(12 + 10 + 8 + 12) + label.measureText(pillText(true)));
                h = (int) dp(34);
                break;
            case "dot":
                label.setTextSize(dp(11));
                w = (int) dp(config.showTimer ? 64 : 30);
                h = (int) dp(30);
                break;
            default:
                label.setTextSize(dp(12));
                w = (int) dp(76);
                h = (int) dp(56 + 24);
        }
        setMeasuredDimension(w, h);
    }

    // ─── Drawing ────────────────────────────────────────────────────────

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        switch (config.style) {
            case "pill": drawPill(canvas); break;
            case "dot": drawDot(canvas); break;
            default: drawNative(canvas);
        }
        if (recording) postInvalidateDelayed(500); // Timer and blinking dot.
    }

    /** Like WhatsApp's own call buttons: a round control and a short label below it. */
    private void drawNative(Canvas canvas) {
        float cx = getWidth() / 2f;
        float radius = dp(28);
        float cy = radius;
        stroke.setStrokeWidth(dp(2));
        if (recording) {
            // Active controls in WhatsApp turn solid white with a dark glyph.
            fill.setColor(pressed ? 0xFFDDDDDD : Color.WHITE);
            canvas.drawCircle(cx, cy, radius, fill);
            float half = dp(8.5f);
            rect.set(cx - half, cy - half, cx + half, cy + half);
            mark.setColor(RED_DEEP);
            canvas.drawRoundRect(rect, dp(3), dp(3), mark);
        } else {
            fill.setColor(pressed ? 0x55FFFFFF : 0x33FFFFFF);
            canvas.drawCircle(cx, cy, radius, fill);
            stroke.setColor(Color.WHITE);
            canvas.drawCircle(cx, cy, dp(11), stroke);
            mark.setColor(RED);
            canvas.drawCircle(cx, cy, dp(6), mark);
        }
        label.setTextSize(dp(12));
        label.setFakeBoldText(false);
        float baseline = radius * 2 + dp(17);
        if (recording && config.showTimer) {
            String time = elapsed();
            float textWidth = label.measureText(time);
            mark.setColor(RED);
            if (blinkOn()) canvas.drawCircle(cx - textWidth / 2f - dp(7), baseline - dp(4), dp(3.5f), mark);
            label.setShadowLayer(dp(2), 0, 0, 0x66000000);
            canvas.drawText(time, cx + dp(2), baseline, label);
        } else {
            label.setShadowLayer(dp(2), 0, 0, 0x66000000);
            canvas.drawText(word(recording ? "stop" : "record"), cx, baseline, label);
        }
    }

    /** A slim pill, like the "recording" chips of phone dialers. */
    private void drawPill(Canvas canvas) {
        float h = getHeight();
        rect.set(0, 0, getWidth(), h);
        fill.setColor(recording ? (pressed ? 0xFFC62828 : 0xEEE53935) : (pressed ? 0x88000000 : 0x66000000));
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill);
        float dotX = dp(12 + 5);
        mark.setColor(recording ? Color.WHITE : RED);
        if (!recording || blinkOn()) canvas.drawCircle(dotX, h / 2f, dp(5), mark);
        label.setTextSize(dp(13));
        label.setFakeBoldText(true);
        label.setShadowLayer(0, 0, 0, 0);
        label.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics metrics = label.getFontMetrics();
        canvas.drawText(pillText(false), dp(12 + 10 + 8), h / 2f - (metrics.ascent + metrics.descent) / 2f, label);
        label.setTextAlign(Paint.Align.CENTER);
    }

    /** As little as possible: a ring when idle, a blinking red dot (and time) while recording. */
    private void drawDot(Canvas canvas) {
        float r = dp(9);
        float cx = dp(15), cy = getHeight() / 2f;
        if (recording) {
            mark.setColor(RED_DEEP);
            if (blinkOn()) canvas.drawCircle(cx, cy, r * 0.75f, mark);
            if (config.showTimer) {
                label.setTextSize(dp(11));
                label.setFakeBoldText(true);
                label.setTextAlign(Paint.Align.LEFT);
                label.setShadowLayer(dp(2), 0, 0, 0x99000000);
                Paint.FontMetrics metrics = label.getFontMetrics();
                canvas.drawText(elapsed(), cx + r + dp(4), cy - (metrics.ascent + metrics.descent) / 2f, label);
                label.setTextAlign(Paint.Align.CENTER);
            }
        } else {
            fill.setColor(0x44000000);
            canvas.drawCircle(cx, cy, r + dp(3), fill);
            stroke.setStrokeWidth(dp(1.5f));
            stroke.setColor(0xCCFFFFFF);
            canvas.drawCircle(cx, cy, r, stroke);
            mark.setColor(RED);
            canvas.drawCircle(cx, cy, r * 0.45f, mark);
        }
    }

    private String pillText(boolean widest) {
        if (widest) {
            String timed = config.showTimer ? word("rec") + " 0:00:00" : word("rec");
            return label.measureText(timed) > label.measureText(word("record")) ? timed : word("record");
        }
        if (!recording) return word("record");
        return config.showTimer ? word("rec") + " " + elapsed() : word("rec");
    }

    private boolean blinkOn() {
        return ((SystemClock.elapsedRealtime() - recordingSince) / 500) % 2 == 0;
    }

    private String elapsed() {
        long seconds = (SystemClock.elapsedRealtime() - recordingSince) / 1000;
        if (seconds >= 3600) return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private String word(String key) {
        switch (key) {
            case "record": return slovak ? "Nahrávať" : "Record";
            case "stop": return slovak ? "Zastaviť" : "Stop";
            case "rec": return slovak ? "NAHR" : "REC";
            case "hold": return slovak ? "Podrž pre zastavenie nahrávania" : "Hold to stop recording";
            default: return key;
        }
    }

    // ─── Touch ──────────────────────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                downX = getX();
                downY = getY();
                dragging = false;
                longPressFired = false;
                pressed = true;
                invalidate();
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - downRawX, dy = event.getRawY() - downRawY;
                if (!dragging && config.draggable && !longPressFired && Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                    removeCallbacks(longPress);
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                if (dragging) moveTo(downX + dx, downY + dy);
                return true;
            }
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                pressed = false;
                invalidate();
                if (dragging) {
                    saveDraggedPosition();
                } else if (!longPressFired) {
                    if (recording && config.holdToStop) {
                        Toast.makeText(getContext(), word("hold"), Toast.LENGTH_SHORT).show();
                    } else {
                        fire();
                    }
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                pressed = false;
                if (dragging) saveDraggedPosition();
                invalidate();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        fire();
        return true;
    }

    private void fire() {
        if (config.haptics) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        listener.onToggle();
    }

    private void moveTo(float x, float y) {
        View parent = (View) getParent();
        if (parent == null) return;
        setX(Math.max(0, Math.min(parent.getWidth() - getWidth(), x)));
        setY(Math.max(0, Math.min(parent.getHeight() - getHeight(), y)));
    }

    private void saveDraggedPosition() {
        View parent = (View) getParent();
        if (parent == null || parent.getWidth() <= getWidth() || parent.getHeight() <= getHeight()) return;
        float fx = getX() / (parent.getWidth() - getWidth());
        float fy = getY() / (parent.getHeight() - getHeight());
        positions().edit().putFloat(config.style + "_x", fx).putFloat(config.style + "_y", fy).apply();
    }

    private void restoreDraggedPosition() {
        SharedPreferences saved = positions();
        if (!saved.contains(config.style + "_x")) return;
        View parent = (View) getParent();
        if (parent == null || parent.getWidth() == 0) return;
        moveTo(saved.getFloat(config.style + "_x", 1f) * (parent.getWidth() - getWidth()),
                saved.getFloat(config.style + "_y", 0.2f) * (parent.getHeight() - getHeight()));
    }

    private SharedPreferences positions() {
        return getContext().getApplicationContext().getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE);
    }

    private float dp(float value) {
        return config.scale * TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }
}
