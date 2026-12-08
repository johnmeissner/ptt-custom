/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import me.radiomesh.ptt.R;

/** The big round push-to-talk button. Draws itself; reports press/release. */
public class PttButtonView extends View {
    public enum Mode {OFFLINE, IDLE, TRANSMIT, RECEIVE}

    public interface Listener {
        void onPttDown();

        void onPttUp();
    }

    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Drawable mMic;
    private final ValueAnimator mPulse;
    private Mode mMode = Mode.OFFLINE;
    private boolean mPressed;
    private float mPulseValue;
    private Listener mListener;
    private String mLabelText = "";
    private int mLastColor;
    private float mLastRadius;

    public PttButtonView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mRing.setStyle(Paint.Style.STROKE);
        mHalo.setStyle(Paint.Style.STROKE);
        mLabel.setColor(Color.WHITE);
        mLabel.setTextAlign(Paint.Align.CENTER);
        mLabel.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        mLabel.setLetterSpacing(0.12f);
        mMic = ContextCompat.getDrawable(context, R.drawable.ic_mic).mutate();
        mMic.setTint(Color.WHITE);
        mPulse = ValueAnimator.ofFloat(0f, 1f);
        mPulse.setDuration(1100);
        mPulse.setRepeatCount(ValueAnimator.INFINITE);
        mPulse.setInterpolator(new LinearInterpolator());
        mPulse.addUpdateListener(a -> {
            mPulseValue = (float) a.getAnimatedValue();
            invalidate();
        });
        setClickable(true);
        setFocusable(true);
        setHapticFeedbackEnabled(true);
        setMode(Mode.OFFLINE);
    }

    public void setListener(Listener l) {
        mListener = l;
    }

    public void setMode(Mode mode) {
        mMode = mode;
        switch (mode) {
            case TRANSMIT:
                mLabelText = getContext().getString(R.string.pttTalking);
                break;
            case RECEIVE:
                mLabelText = getContext().getString(R.string.pttReceiving);
                break;
            case IDLE:
                mLabelText = getContext().getString(R.string.pttHold);
                break;
            default:
                mLabelText = getContext().getString(R.string.pttOffline);
        }
        setContentDescription(mLabelText);
        boolean animate = mode == Mode.TRANSMIT || mode == Mode.RECEIVE;
        if (animate && !mPulse.isStarted()) mPulse.start();
        if (!animate && mPulse.isStarted()) {
            mPulse.cancel();
            mPulseValue = 0;
        }
        mLastColor = 0; // force shader rebuild
        invalidate();
    }

    private int baseColor() {
        switch (mMode) {
            case TRANSMIT:
                return ContextCompat.getColor(getContext(), R.color.tx);
            case RECEIVE:
                return ContextCompat.getColor(getContext(), R.color.rx);
            case IDLE:
                return ContextCompat.getColor(getContext(), R.color.accent);
            default:
                return ContextCompat.getColor(getContext(), R.color.offline);
        }
    }

    private static int shade(int color, float f) {
        int r = Math.min(255, (int) (Color.red(color) * f));
        int g = Math.min(255, (int) (Color.green(color) * f));
        int b = Math.min(255, (int) (Color.blue(color) * f));
        return Color.rgb(r, g, b);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int size = Math.min(w, h);
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) size = w;
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) size = h;
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float outer = Math.min(cx, cy);
        float radius = outer * 0.86f * (mPressed ? 0.97f : 1f);
        int color = baseColor();

        // Pulsing halo while on the air.
        if (mMode == Mode.TRANSMIT || mMode == Mode.RECEIVE) {
            float haloR = radius + (outer - radius) * mPulseValue;
            mHalo.setColor(color);
            mHalo.setAlpha((int) (160 * (1 - mPulseValue)));
            mHalo.setStrokeWidth(outer * 0.05f);
            canvas.drawCircle(cx, cy, haloR, mHalo);
        }

        // Outer bezel
        mRing.setColor(shade(color, 0.45f));
        mRing.setStrokeWidth(outer * 0.06f);
        canvas.drawCircle(cx, cy, radius, mRing);

        // Body with a soft radial gradient
        if (color != mLastColor || radius != mLastRadius) {
            mFill.setShader(new RadialGradient(cx, cy - radius * 0.35f, radius * 1.25f,
                    shade(color, 1.25f), shade(color, 0.75f), Shader.TileMode.CLAMP));
            mLastColor = color;
            mLastRadius = radius;
        }
        canvas.drawCircle(cx, cy, radius - outer * 0.03f, mFill);

        // Inner highlight ring
        mRing.setColor(Color.argb(60, 255, 255, 255));
        mRing.setStrokeWidth(outer * 0.012f);
        canvas.drawCircle(cx, cy, radius * 0.80f, mRing);

        // Mic icon + label
        int icon = (int) (radius * 0.62f);
        int left = (int) (cx - icon / 2f), top = (int) (cy - icon * 0.70f);
        mMic.setBounds(left, top, left + icon, top + icon);
        mMic.setAlpha(mMode == Mode.OFFLINE ? 140 : 255);
        mMic.draw(canvas);
        mLabel.setTextSize(Math.max(12f, radius * 0.13f));
        mLabel.setAlpha(mMode == Mode.OFFLINE ? 160 : 255);
        canvas.drawText(mLabelText, cx, cy + radius * 0.52f, mLabel);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                float dx = e.getX() - getWidth() / 2f, dy = e.getY() - getHeight() / 2f;
                float r = Math.min(getWidth(), getHeight()) / 2f;
                if (dx * dx + dy * dy > r * r) return false; // outside the circle
                mPressed = true;
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                invalidate();
                if (mListener != null) mListener.onPttDown();
                return true;
            case MotionEvent.ACTION_UP:
                performClick();
                // fall through
            case MotionEvent.ACTION_CANCEL:
                if (mPressed) {
                    mPressed = false;
                    invalidate();
                    if (mListener != null) mListener.onPttUp();
                }
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    protected void onDetachedFromWindow() {
        mPulse.cancel();
        if (mPressed && mListener != null) {
            mPressed = false;
            mListener.onPttUp();
        }
        super.onDetachedFromWindow();
    }
}
