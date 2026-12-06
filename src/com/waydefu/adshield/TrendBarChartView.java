package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Pure Android Canvas vertical bar chart for hourly (24h) and daily (7d/30d) DNS trends.
 * Zero third-party libraries, zero animations, redraws only on data change.
 */
public final class TrendBarChartView extends View {

    private final Paint blockedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint allowedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF barRect = new RectF();

    private long[] blocked = new long[0];
    private long[] allowed = new long[0];
    private String[] labels = new String[0];

    public TrendBarChartView(Context context) {
        super(context);
        float d = getResources().getDisplayMetrics().density;

        blockedPaint.setColor(UiPalette.BLOCKED);
        allowedPaint.setColor(UiPalette.ALLOWED);
        gridPaint.setColor(UiPalette.HAIRLINE);
        gridPaint.setStrokeWidth(1f * d);

        axisPaint.setColor(UiPalette.TEXT_MUTED);
        axisPaint.setTextSize(12f * d);
        axisPaint.setTextAlign(Paint.Align.CENTER);

        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    public void setSeries(String title, long[] blockedSeries, long[] allowedSeries, String[] xLabels) {
        this.blocked = (blockedSeries != null) ? blockedSeries : new long[0];
        this.allowed = (allowedSeries != null) ? allowedSeries : new long[0];
        this.labels = (xLabels != null) ? xLabels : new String[0];

        long sumB = 0L;
        long sumA = 0L;
        for (long v : this.blocked) sumB += v;
        for (long v : this.allowed) sumA += v;
        setContentDescription((title != null ? title : "DNS 趨勢圖")
                + "，共 " + this.blocked.length + " 個時段，合計攔截 " + sumB + " 次、放行 " + sumA + " 次");
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int h = Math.round(132f * getResources().getDisplayMetrics().density);
        int w = resolveSize(Math.round(300f * getResources().getDisplayMetrics().density), widthMeasureSpec);
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float d = getResources().getDisplayMetrics().density;
        float topPad = 10f * d;
        float bottomPad = 20f * d;
        float chartH = h - topPad - bottomPad;
        if (chartH <= 4f) return;

        canvas.drawLine(0f, topPad + chartH, w, topPad + chartH, gridPaint);
        canvas.drawLine(0f, topPad + chartH * 0.5f, w, topPad + chartH * 0.5f, gridPaint);

        int n = blocked.length;
        long maxVal = 0L;
        for (int i = 0; i < n; i++) {
            long total = blocked[i] + (i < allowed.length ? allowed[i] : 0L);
            if (total > maxVal) maxVal = total;
        }
        if (n == 0 || maxVal == 0L) {
            canvas.drawText("尚無趨勢資料", w * 0.5f, topPad + chartH * 0.55f, axisPaint);
            return;
        }

        float slotW = (float) w / n;
        float barW = Math.max(2f * d, slotW * 0.62f);
        float radius = Math.min(3f * d, barW * 0.45f);
        int labelStep = (n <= 7) ? 1 : (n <= 24 ? 6 : 7);

        for (int i = 0; i < n; i++) {
            long b = blocked[i];
            long a = (i < allowed.length) ? allowed[i] : 0L;
            long total = b + a;
            float cx = i * slotW + slotW * 0.5f;
            float left = cx - barW * 0.5f;
            float right = cx + barW * 0.5f;
            float base = topPad + chartH;

            if (total > 0L) {
                float totalH = Math.max(2f * d, (float) ((total * chartH) / (double) maxVal));
                barRect.set(left, base - totalH, right, base);
                canvas.drawRoundRect(barRect, radius, radius, allowedPaint);
            }
            if (b > 0L) {
                float bH = Math.max(2f * d, (float) ((b * chartH) / (double) maxVal));
                barRect.set(left, base - bH, right, base);
                canvas.drawRoundRect(barRect, radius, radius, blockedPaint);
            }

            // skip a step label that would sit next to the always-drawn last label (n=30: 28 vs 29)
            boolean stepLabel = i % labelStep == 0 && n - 1 - i >= Math.max(1, labelStep / 2);
            if (i < labels.length && (i == 0 || i == n - 1 || stepLabel)) {
                canvas.drawText(labels[i], cx, h - 4f * d, axisPaint);
            }
        }
    }
}
