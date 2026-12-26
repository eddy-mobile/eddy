package app.eddy;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** Eddy's mark: three open concentric arcs, each rotated a quarter turn (same geometry as the launcher icon). */
final class EddyMark extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int outer, middle;

    EddyMark(int outer, int middle) {
        this.outer = outer;
        this.middle = middle;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(7);
    }

    @Override
    public void draw(Canvas c) {
        Rect b = getBounds();
        float s = Math.min(b.width(), b.height()) / 100f;
        c.save();
        c.translate(b.left + (b.width() - 100 * s) / 2f, b.top + (b.height() - 100 * s) / 2f);
        c.scale(s, s);
        arc(c, 34, -90, outer);
        arc(c, 22, 0, middle);
        arc(c, 10, 90, outer);
        c.restore();
    }

    private void arc(Canvas c, float r, float start, int color) {
        paint.setColor(color);
        c.drawArc(50 - r, 50 - r, 50 + r, 50 + r, start, 270, false, paint);
    }

    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
