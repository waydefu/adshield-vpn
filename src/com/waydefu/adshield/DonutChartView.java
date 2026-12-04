package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.Collections;
import java.util.List;

/**
 * Pure Android Canvas donut ring chart for AMOLED dark mode.
 * Zero third-party libraries, zero animations, zero polling; redraws only on data change.
 */
public final class DonutChartView extends View {

    public interface OnSliceClickListener {
        void onSliceClicked(StatsChartMath.Slice slice);
    }

    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint emptyRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerValPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerSubPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();

    private List<StatsChartMath.Slice> slices = Collections.emptyList();
    private long totalCount = 0L;
    private String selectedKey = null;
    private String chartTitle = "";
    private OnSliceClickListener sliceClickListener;

    public DonutChartView(Context context) {
        super(context);
        float d = getResources().getDisplayMetrics().density;

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeCap(Paint.Cap.BUTT);

        emptyRingPaint.setStyle(Paint.Style.STROKE);
        emptyRingPaint.setColor(0xFF1F2B3E);

        centerValPaint.setColor(0xFFF8FAFC);
        centerValPaint.setTextAlign(Paint.Align.CENTER);
        centerValPaint.setTypeface(Typeface.DEFAULT_BOLD);
        centerValPaint.setTextSize(20f * d);

        centerSubPaint.setColor(0xFF94A3B8);
        centerSubPaint.setTextAlign(Paint.Align.CENTER);
        centerSubPaint.setTextSize(11f * d);

        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    public void setOnSliceClickListener(OnSliceClickListener listener) {
        this.sliceClickListener = listener;
    }

    public void setData(String title, long total, List<StatsChartMath.Slice> newSlices, String activeKey) {
        this.chartTitle = title != null ? title : "";
        this.totalCount = Math.max(0L, total);
        this.slices = (newSlices != null) ? newSlices : Collections.emptyList();
        this.selectedKey = activeKey;
        setContentDescription(StatsChartMath.buildAccessibilitySummary(this.chartTitle, this.totalCount, this.slices));
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desired = Math.round(168f * getResources().getDisplayMetrics().density);
        int w = resolveSize(desired, widthMeasureSpec);
        int h = resolveSize(desired, heightMeasureSpec);
        int side = Math.min(w, h);
        setMeasuredDimension(side, side);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int size = Math.min(getWidth(), getHeight());
        if (size <= 0) return;

        float stroke = size * 0.16f;
        float pad = stroke * 0.7f;
        oval.set(pad, pad, size - pad, size - pad);
        float cx = size * 0.5f;
        float cy = size * 0.5f;

        if (totalCount <= 0L || slices.isEmpty()) {
            emptyRingPaint.setStrokeWidth(stroke);
            canvas.drawArc(oval, 0f, 360f, false, emptyRingPaint);
            canvas.drawText("尚無資料", cx, cy + centerSubPaint.getTextSize() * 0.35f, centerSubPaint);
            return;
        }

        float gap = (slices.size() > 1) ? 1.5f : 0f;
        for (StatsChartMath.Slice s : slices) {
            boolean selected = selectedKey != null && selectedKey.equals(s.key);
            arcPaint.setColor(s.color);
            arcPaint.setStrokeWidth(selected ? stroke * 1.18f : stroke);
            float sweep = Math.max(1f, s.sweepAngle - gap);
            canvas.drawArc(oval, s.startAngle + gap * 0.5f, sweep, false, arcPaint);
        }

        canvas.drawText(String.valueOf(totalCount), cx, cy + centerValPaint.getTextSize() * 0.15f, centerValPaint);
        canvas.drawText("DNS 攔截", cx, cy + centerValPaint.getTextSize() * 0.85f, centerSubPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_UP && sliceClickListener != null && !slices.isEmpty()) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float dx = event.getX() - cx;
            float dy = event.getY() - cy;
            double dist = Math.hypot(dx, dy);
            float r = Math.min(cx, cy);
            if (dist >= r * 0.35f && dist <= r * 1.05f) {
                double deg = Math.toDegrees(Math.atan2(dy, dx));
                // Normalize angle to [-90, 270) matching startAngle=-90
                if (deg < -90.0) deg += 360.0;
                for (StatsChartMath.Slice s : slices) {
                    if (deg >= s.startAngle && deg <= s.startAngle + s.sweepAngle) {
                        performClick();
                        sliceClickListener.onSliceClicked(s);
                        return true;
                    }
                }
            }
        }
        return event.getAction() == MotionEvent.ACTION_DOWN || super.onTouchEvent(event);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
