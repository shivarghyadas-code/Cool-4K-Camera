package com.shivarghya.cool4k;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.SurfaceView;
import android.view.View;
import android.widget.TextView;

/** Small custom views and helpers (no libraries). */
final class Views {

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    static TextView chip(Context c, String text, float sizeSp) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(sizeSp);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        int ph = dp(c, 12), pv = dp(c, 6);
        t.setPadding(ph, pv, ph, pv);
        t.setBackground(round(0x99000000, dp(c, 16)));
        return t;
    }

    /**
     * SurfaceView keeps the shape of the preview. A SurfaceView (not TextureView) is used on purpose:
     * the display hardware shows it directly, without an extra GPU copy of every frame.
     */
    static final class AspectSurfaceView extends SurfaceView {
        private int aw = 9, ah = 16;

        AspectSurfaceView(Context c) {
            super(c);
        }

        void setAspect(int w, int h) {
            if (w <= 0 || h <= 0 || (w == aw && h == ah)) return;
            aw = w;
            ah = h;
            requestLayout();
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
            if (w == 0 || h == 0) {
                super.onMeasure(wSpec, hSpec);
                return;
            }
            if ((long) w * ah > (long) h * aw) w = h * aw / ah;
            else h = w * ah / aw;
            setMeasuredDimension(w, h);
        }
    }

    /** The big record button: red circle when idle, red square while recording. */
    static final class RecordButton extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private boolean recording;

        RecordButton(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setColor(0xFFFFFFFF);
            ring.setStrokeWidth(dp(c, 4));
            fill.setColor(0xFFE53935);
            setContentDescription("Record");
        }

        void setRecording(boolean r) {
            recording = r;
            setContentDescription(r ? "Stop recording" : "Record");
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - ring.getStrokeWidth();
            c.drawCircle(cx, cy, r, ring);
            if (recording) {
                float s = r * 0.48f;
                box.set(cx - s, cy - s, cx + s, cy + s);
                c.drawRoundRect(box, s * 0.25f, s * 0.25f, fill);
            } else {
                c.drawCircle(cx, cy, r * 0.82f, fill);
            }
        }
    }

    /** Yellow square shown where you tap to focus. */
    static final class FocusRing extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float x, y;
        private boolean on;
        private final Runnable hide = () -> {
            on = false;
            invalidate();
        };

        FocusRing(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(c, 2));
            p.setColor(0xFFFFD54F);
        }

        void show(float px, float py) {
            x = px;
            y = py;
            on = true;
            invalidate();
            removeCallbacks(hide);
            postDelayed(hide, 1500);
        }

        void clear() {
            removeCallbacks(hide);
            hide.run();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (!on) return;
            float r = dp(getContext(), 34);
            c.drawRect(x - r, y - r, x + r, y + r, p);
        }
    }

    private Views() {
    }
}
