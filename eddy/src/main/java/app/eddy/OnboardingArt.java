package app.eddy;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/** Line illustrations for the onboarding pages, drawn in a 300x200 space with the theme's colors. */
final class OnboardingArt extends View {
    private final int page;
    private final Theme t;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    OnboardingArt(Context ctx, int page, Theme t) {
        super(ctx);
        this.page = page;
        this.t = t;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        fill.setStyle(Paint.Style.FILL);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextAlign(Paint.Align.CENTER);
    }

    @Override
    protected void onDraw(Canvas c) {
        float s = Math.min(getWidth() / 300f, getHeight() / 200f);
        c.save();
        c.translate((getWidth() - 300 * s) / 2f, (getHeight() - 200 * s) / 2f);
        c.scale(s, s);
        switch (page) {
            case 0: drawAsk(c); break;
            case 1: drawSigned(c); break;
            default: drawUpdate(c); break;
        }
        c.restore();
    }

    /** Chat bubble → arrow → phone with app tiles. */
    private void drawAsk(Canvas c) {
        RectF bubble = new RectF(20, 50, 130, 120);
        box(c, bubble, 14, t.surface, t.line);
        Path tail = new Path();
        tail.moveTo(40, 120);
        tail.lineTo(34, 136);
        tail.lineTo(56, 120);
        fill.setColor(t.surface);
        c.drawPath(tail, fill);
        line(c, 36, 72, 112, 72, t.muted, 5);
        line(c, 36, 86, 98, 86, t.muted, 5);
        line(c, 36, 100, 80, 100, t.primary, 5);
        arrow(c, 148, 92, 184, 92);
        phone(c, 200, 30, 80, 140);
        eddyTile(c, 212, 52, 24);
        tile(c, 244, 52, 24, t.signal);
        tile(c, 212, 84, 24, t.markMiddle);
        tileOutline(c, 244, 84, 24);
    }

    /** Phone with the Eddy mark and a key. */
    private void drawSigned(Canvas c) {
        phone(c, 110, 20, 80, 160);
        EddyMark mark = new EddyMark(t.markOuter, t.markMiddle);
        mark.setBounds(124, 52, 176, 104);
        mark.draw(c);
        // key
        stroke.setColor(t.primary);
        stroke.setStrokeWidth(5);
        c.drawCircle(136, 140, 10, stroke);
        c.drawLine(146, 140, 170, 140, stroke);
        c.drawLine(162, 140, 162, 150, stroke);
        c.drawLine(170, 140, 170, 148, stroke);
        // signature waves left and right
        stroke.setColor(t.line);
        stroke.setStrokeWidth(3);
        c.drawArc(new RectF(60, 70, 100, 130), 120, 120, false, stroke);
        c.drawArc(new RectF(200, 70, 240, 130), -60, 120, false, stroke);
    }

    /** v1 → v2, same data underneath. */
    private void drawUpdate(Canvas c) {
        drawVersion(c, 40, "v1", t.muted);
        arrow(c, 134, 80, 166, 80);
        drawVersion(c, 180, "v2", t.primary);
        // the data rows stay identical
        for (int i = 0; i < 3; i++) {
            float y = 148 + i * 12;
            line(c, 52, y, 108 - i * 14, y, t.signal, 5);
            line(c, 192, y, 248 - i * 14, y, t.signal, 5);
        }
    }

    private void drawVersion(Canvas c, float x, String v, int color) {
        RectF r = new RectF(x, 40, x + 80, 120);
        box(c, r, 18, t.surface, t.line);
        fill.setColor(color);
        c.drawRoundRect(new RectF(x + 22, 56, x + 58, 92), 10, 10, fill);
        text.setColor(t.fg);
        text.setTextSize(14);
        c.drawText(v, x + 40, 112, text);
    }

    private void phone(Canvas c, float x, float y, float w, float h) {
        box(c, new RectF(x, y, x + w, y + h), 14, t.bg, t.fg);
        line(c, x + w / 2 - 10, y + h - 10, x + w / 2 + 10, y + h - 10, t.line, 3);
    }

    private void tile(Canvas c, float x, float y, float size, int color) {
        fill.setColor(color);
        c.drawRoundRect(new RectF(x, y, x + size, y + size), 7, 7, fill);
    }

    /** Eddy's own launcher icon (Vortice: aquamarine arcs on black), first on the phone. */
    private void eddyTile(Canvas c, float x, float y, float size) {
        RectF r = new RectF(x, y, x + size, y + size);
        fill.setColor(0xFF0A0A0A);
        c.drawRoundRect(r, 7, 7, fill);
        stroke.setColor(t.line);
        stroke.setStrokeWidth(1.5f);
        c.drawRoundRect(r, 7, 7, stroke);
        EddyMark mark = new EddyMark(0xFF2DE1C2, 0xFF8A9A99);
        int in = Math.round(size * 0.2f);
        mark.setBounds(Math.round(x) + in, Math.round(y) + in, Math.round(x + size) - in, Math.round(y + size) - in);
        mark.draw(c);
    }

    private void tileOutline(Canvas c, float x, float y, float size) {
        stroke.setColor(t.line);
        stroke.setStrokeWidth(2.5f);
        c.drawRoundRect(new RectF(x, y, x + size, y + size), 7, 7, stroke);
        line(c, x + size / 2, y + 7, x + size / 2, y + size - 7, t.muted, 2.5f);
        line(c, x + 7, y + size / 2, x + size - 7, y + size / 2, t.muted, 2.5f);
    }

    private void box(Canvas c, RectF r, float radius, int fillColor, int strokeColor) {
        fill.setColor(fillColor);
        c.drawRoundRect(r, radius, radius, fill);
        stroke.setColor(strokeColor);
        stroke.setStrokeWidth(2.5f);
        c.drawRoundRect(r, radius, radius, stroke);
    }

    private void line(Canvas c, float x1, float y1, float x2, float y2, int color, float width) {
        stroke.setColor(color);
        stroke.setStrokeWidth(width);
        c.drawLine(x1, y1, x2, y2, stroke);
    }

    private void arrow(Canvas c, float x1, float y, float x2, float y2) {
        line(c, x1, y, x2, y2, t.primary, 4);
        Path head = new Path();
        head.moveTo(x2 - 9, y2 - 7);
        head.lineTo(x2, y2);
        head.lineTo(x2 - 9, y2 + 7);
        c.drawPath(head, stroke);
    }
}
