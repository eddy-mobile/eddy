package app.eddy;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.LinearInterpolator;

import java.util.ArrayList;
import java.util.List;

/**
 * Home's main button: the Eddy vortex.
 *
 * Motion model. The three arcs always turn the same way; only their angular speeds change, and always
 * along straight-line ramps (no jumps, no reversals).
 *  - Disorder is differential rotation, as in a real vortex: angular speed grows towards the centre
 *    (here ω ∝ r^-0.8), so the arcs slide past each other.
 *  - Order is rigid rotation: one speed for all, with the three openings lined up.
 *  - Going from disorder to order is planned: every arc gets a two-segment linear speed ramp chosen so
 *    that all of them reach the common speed at the same instant with their openings in line.
 *
 * What it shows runs on its own clock and is reported through {@link Listener} once each phase is
 * actually reached (connected only when aligned; disconnecting while slowing down), so the UI never
 * jumps ahead of the animation.
 *
 * Echoes: each arc trails fading copies of itself (lag ∝ its speed), and the vortex sheds faint copies
 * of its arcs that spread outwards, more often and further the faster it turns; once shed they follow
 * the potential-vortex law ω ∝ 1/r², so they fall behind as they grow and curl into a spiral.
 */
final class HeroOrb extends View {
    /** Real states the orb is asked to show. */
    static final int OFF = 0, CONNECTING = 1, CONNECTED = 2, WORKING = 3;
    /** What the orb is showing (reported to the listener). */
    static final int V_OFF = 0, V_CONNECTING = 1, V_CONNECTED = 2, V_WORKING = 3, V_DISCONNECTING = 4;

    interface Listener { void onVisual(int visual); }

    private static final float[] RADIUS = {34, 22, 10};       // logo units (the logo spans 100)
    private static final float[] START = {-90, 0, 90};
    private static final float SWEEP = 270;
    private static final float[] SHEAR = new float[3];        // ω_i / ω_outer for differential rotation
    static {
        for (int i = 0; i < 3; i++) SHEAR[i] = (float) Math.pow(RADIUS[0] / RADIUS[i], 0.8);
    }

    // base speeds (deg/s of the outer arc)
    private static final float CALM = 5, SPIN = 70, WORK = 105, LOCK = 36;
    private static final float RAMP = 1.6f;          // seconds for every speed change
    private static final float ALIGN = 2.0f;         // seconds for the planned alignment
    private static final float DISCONNECT = 2.0f;    // fake slow-down after a disconnection

    private static final int M_CALM = 0, M_SPIN = 1, M_WORK = 2, M_LOCK = 3;

    private final Theme t;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArgbEvaluator argb = new ArgbEvaluator();
    private Listener listener;

    private int target = OFF;
    private int mode = M_CALM;          // where the current plan is heading
    private int reported = -1;

    // angles (deg, without START) and speeds (deg/s) of the arcs
    private final float[] theta = {0, 140, 250};
    private final float[] omega = new float[3];
    private float common;               // shared extra rotation (taps), keeps relative phases intact
    private float boost;                // tap boost, decays

    // current speed plan: from w0 to wm in the first half, wm to wc in the second
    private final float[] w0 = new float[3], wm = new float[3], wc = new float[3];
    private float planT, planAge;
    private boolean planning;
    private boolean alignAtEnd;

    /*
     * Echo laws: everything follows from one variable, the vortex's mean angular speed.
     *   s = mean ω / ECHO_REF,  g = s^ECHO_EXP  (sublinear, so a slow vortex still breathes)
     *   shedding rate      = ECHO_RATE · g            (echoes per second)
     *   expansion (mean)   = ECHO_SPEED · g           (units per second, over a fixed ECHO_LIFE)
     *   rotation           = the flow's ω at the echo's radius (Rankine vortex):
     *                          inside the core (r ≤ outer arc) the arcs' own speeds, interpolated by radius
     *                          (rigid rotation when connected); outside, ω_outer · (R_outer / r)²
     *                          (irrotational flow, v = Γ / 2πr)
     *   opacity            = constant (fades with age only)
     */
    private static final float ECHO_REF = 105f, ECHO_EXP = 0.4f, ECHO_RATE = 4.5f, ECHO_SPEED = 21f, ECHO_LIFE = 1.4f;
    private float level = 0.15f, levelFrom = 0.15f, levelTo = 0.15f;
    private long lastNanos;
    private ValueAnimator ticker;

    private static final class Ripple {
        final int arc;
        float angle, age;
        final float omega0, reach, life;
        Ripple(int arc, float angle, float omega0, float reach) {
            this.arc = arc; this.angle = angle; this.omega0 = omega0; this.reach = reach; this.life = ECHO_LIFE;
        }
    }
    private final List<Ripple> ripples = new ArrayList<>();
    private float rippleDebt;
    private int nextRippleArc;

    HeroOrb(Context ctx, Theme t) {
        super(ctx);
        this.t = t;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < 3; i++) omega[i] = CALM * SHEAR[i];
    }

    void setListener(Listener l) { listener = l; }

    void setTarget(int s) {
        if (s == target) return;
        target = s;
        decide();
    }

    /** Starts directly in the state for s, without transitions (a fresh screen, not a change). */
    void snapTo(int s) {
        target = s;
        planning = false;
        float base = s == CONNECTED ? LOCK : s == WORKING ? WORK : s == CONNECTING ? SPIN : CALM;
        for (int i = 0; i < 3; i++) omega[i] = s == CONNECTED ? LOCK : base * SHEAR[i];
        if (s == CONNECTED) for (int i = 1; i < 3; i++) theta[i] = START[0] + theta[0] - START[i];
        mode = s == CONNECTED ? M_LOCK : s == WORKING ? M_WORK : s == CONNECTING ? M_SPIN : M_CALM;
        level = levelTo = s == CONNECTED ? 1f : s == WORKING ? 0.85f : s == CONNECTING ? 0.6f : 0.15f;
        reported = -1;
        report(s == CONNECTED ? V_CONNECTED : s == WORKING ? V_WORKING : s == CONNECTING ? V_CONNECTING : V_OFF);
    }

    /** A tap: the whole vortex is pushed forward for a moment and sheds a burst of echoes. */
    void kick() {
        boost += 1.6f;
        float reach = 26;
        for (int k = 0; k < 6; k++) {
            int i = k % 3;
            ripples.add(new Ripple(i, START[i] + theta[i] + common + k * 20, omega[i] * 2, reach));
        }
    }

    // ---------------------------------------------------------------- planning

    /** Picks the next plan from the real target and what is on screen now. */
    private void decide() {
        switch (target) {
            case OFF:
                if (mode != M_CALM) {
                    rampTo(M_CALM, CALM, true, DISCONNECT);
                    report(V_DISCONNECTING);
                }
                break;
            case CONNECTING:
                if (mode != M_SPIN) {
                    rampTo(M_SPIN, SPIN, true, RAMP);
                    report(V_CONNECTING);
                }
                break;
            case WORKING:
                if (mode != M_WORK) {
                    rampTo(M_WORK, WORK, true, RAMP);
                    report(V_WORKING);
                }
                break;
            case CONNECTED:
                // order comes from disorder: spin up first if calm, align once the spin-up is done
                if (mode == M_CALM) {
                    rampTo(M_SPIN, SPIN, true, RAMP);
                    report(V_CONNECTING);
                } else if (mode != M_LOCK && !planning) {
                    planAlignment();
                }
                break;
        }
    }

    /** Straight ramps from the current speeds to a (differential or rigid) speed set. */
    private void rampTo(int newMode, float base, boolean differential, float seconds) {
        mode = newMode;
        for (int i = 0; i < 3; i++) {
            w0[i] = omega[i];
            wc[i] = differential ? base * SHEAR[i] : base;
            wm[i] = (w0[i] + wc[i]) / 2f;
        }
        startPlan(seconds, false);
        levelTo = newMode == M_CALM ? 0.15f : newMode == M_WORK ? 0.85f : 0.6f;
    }

    /**
     * Rigid rotation with aligned openings, reached by all arcs at the same instant.
     * Over time T with speed going w0 → wm → wc in two equal linear halves, an arc turns by
     * D = T/4 · (w0 + 2·wm + wc). The outer arc ramps straight; each inner arc gets the wm that makes it
     * land on the outer arc's final angle (mod 360), choosing the turn count that keeps wm closest to a
     * straight ramp and never below a small positive speed (no reversals).
     */
    private void planAlignment() {
        mode = M_LOCK;
        float T = ALIGN;
        for (int i = 0; i < 3; i++) {
            w0[i] = omega[i];
            wc[i] = LOCK;
        }
        wm[0] = (w0[0] + wc[0]) / 2f;
        float outerFinal = START[0] + theta[0] + T / 4f * (w0[0] + 2 * wm[0] + wc[0]);
        for (int i = 1; i < 3; i++) {
            float now = START[i] + theta[i];
            float d = mod(outerFinal - now);
            float straight = (w0[i] + wc[i]) / 2f;
            float best = straight, bestCost = Float.MAX_VALUE;
            for (int k = -1; k <= 8; k++) {
                float D = d + 360f * k;
                float m = (4f * D / T - w0[i] - wc[i]) / 2f;
                if (m < 6f) continue;
                float cost = Math.abs(m - straight);
                if (cost < bestCost) { bestCost = cost; best = m; }
            }
            wm[i] = best;
        }
        startPlan(T, true);
        levelTo = 1f;
    }

    private void startPlan(float seconds, boolean align) {
        planT = seconds;
        planAge = 0;
        planning = true;
        alignAtEnd = align;
        levelFrom = level;
    }

    private void endPlan() {
        planning = false;
        for (int i = 0; i < 3; i++) omega[i] = wc[i];
        if (alignAtEnd) {
            // remove any rounding drift: openings exactly in line
            for (int i = 1; i < 3; i++) theta[i] = START[0] + theta[0] - START[i];
            report(target == CONNECTED ? V_CONNECTED : V_CONNECTING);
        } else if (mode == M_CALM) {
            report(V_OFF);
        }
        decide(); // e.g. spin-up finished and the connection is already there: align now
    }

    private float speedAt(int i, float age) {
        float h = planT / 2f;
        if (age <= h) return w0[i] + (wm[i] - w0[i]) * (age / h);
        if (age <= planT) return wm[i] + (wc[i] - wm[i]) * ((age - h) / h);
        return wc[i];
    }

    private void report(int v) {
        if (v == reported) return;
        reported = v;
        if (listener != null) listener.onVisual(v);
    }

    private static float mod(float a) {
        float r = a % 360f;
        return r < 0 ? r + 360f : r;
    }

    // ---------------------------------------------------------------- ticking

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        lastNanos = 0;
        ticker = ValueAnimator.ofFloat(0f, 1f);
        ticker.setDuration(1000);
        ticker.setRepeatCount(ValueAnimator.INFINITE);
        ticker.setInterpolator(new LinearInterpolator());
        ticker.addUpdateListener(a -> step());
        ticker.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (ticker != null) ticker.cancel();
        super.onDetachedFromWindow();
    }

    private void step() {
        long now = System.nanoTime();
        float dt = lastNanos == 0 ? 0 : Math.min(0.05f, (now - lastNanos) / 1e9f);
        lastNanos = now;
        if (dt == 0) return;

        if (planning) {
            float a0 = planAge, a1 = Math.min(planT, planAge + dt);
            for (int i = 0; i < 3; i++) {
                // exact integral of a piecewise-linear speed (trapezoid on each side of the midpoint)
                float h = planT / 2f;
                float dTheta;
                if (a0 < h && a1 > h) {
                    dTheta = (speedAt(i, a0) + speedAt(i, h)) / 2f * (h - a0) + (speedAt(i, h) + speedAt(i, a1)) / 2f * (a1 - h);
                } else {
                    dTheta = (speedAt(i, a0) + speedAt(i, a1)) / 2f * (a1 - a0);
                }
                theta[i] += dTheta + speedAt(i, planT) * Math.max(0, planAge + dt - planT);
                omega[i] = speedAt(i, a1);
            }
            planAge += dt;
            float p = Math.min(1f, planAge / planT);
            level = levelFrom + (levelTo - levelFrom) * p;
            if (planAge >= planT) endPlan();
        } else {
            for (int i = 0; i < 3; i++) theta[i] += omega[i] * dt;
        }

        // tap boost: a shared push that decays (does not change relative phases)
        float mean = (omega[0] + omega[1] + omega[2]) / 3f;
        common += mean * boost * dt;
        boost *= (float) Math.exp(-2.5 * dt);

        // concentric echoes (laws above)
        float g = (float) Math.pow(mean * (1 + boost) / ECHO_REF, ECHO_EXP);
        rippleDebt += dt * ECHO_RATE * g;
        while (rippleDebt >= 1f) {
            rippleDebt -= 1f;
            int i = nextRippleArc++ % 3;
            ripples.add(new Ripple(i, START[i] + theta[i] + common, omega[i] * (1 + boost), ECHO_SPEED * g * ECHO_LIFE));
        }
        for (int r = ripples.size() - 1; r >= 0; r--) {
            Ripple rp = ripples.get(r);
            rp.age += dt;
            rp.angle += flowOmega(rippleRadius(rp)) * (1 + boost) * dt;
            if (rp.age > rp.life) ripples.remove(r);
        }
        invalidate();
    }

    /** Angular speed of the flow at radius r (Rankine vortex, see the echo laws). */
    private float flowOmega(float r) {
        if (r >= RADIUS[0]) {
            float q = RADIUS[0] / r;
            return omega[0] * q * q;
        }
        if (r >= RADIUS[1]) return lerp(omega[1], omega[0], (r - RADIUS[1]) / (RADIUS[0] - RADIUS[1]));
        if (r >= RADIUS[2]) return lerp(omega[2], omega[1], (r - RADIUS[2]) / (RADIUS[1] - RADIUS[2]));
        return omega[2];
    }

    private static float lerp(float a, float b, float f) {
        return a + (b - a) * f;
    }

    private static float rippleRadius(Ripple rp) {
        float p = Math.min(1f, rp.age / rp.life);
        float eased = 1f - (1f - p) * (1f - p);   // fast at first, then slowing
        return RADIUS[rp.arc] + rp.reach * eased;
    }

    // ---------------------------------------------------------------- drawing

    @Override
    protected void onDraw(Canvas c) {
        float unit = 2.4f * getResources().getDisplayMetrics().density; // 100 logo units = 240dp
        c.save();
        c.translate(getWidth() / 2f - 50 * unit, getHeight() / 2f - 50 * unit);
        c.scale(unit, unit);

        int dimOuter = blend(t.markOuter, t.bg, 0.72f);
        int dimMiddle = blend(t.markMiddle, t.bg, 0.72f);
        int outer = (int) argb.evaluate(level, dimOuter, t.markOuter);
        int middle = (int) argb.evaluate(level, dimMiddle, t.markMiddle);

        for (Ripple rp : ripples) {
            float p = Math.min(1f, rp.age / rp.life);
            float radius = rippleRadius(rp);
            paint.setStrokeWidth(3.2f * (1f - 0.6f * p));
            paint.setColor(rp.arc == 1 ? middle : outer);
            float fade = (1f - p) * (1f - p);
            paint.setAlpha(Math.round(255 * 0.17f * fade));
            c.drawArc(50 - radius, 50 - radius, 50 + radius, 50 + radius, rp.angle, SWEEP, false, paint);
        }

        paint.setStrokeWidth(7);
        for (int i = 0; i < 3; i++) {
            float angle = START[i] + theta[i] + common;
            float w = omega[i] * (1 + boost);
            int color = i == 1 ? middle : outer;
            for (int e = 3; e >= 1; e--) {
                float lag = w * 0.045f * e;
                if (lag < 1.5f) continue;
                paint.setColor(color);
                paint.setAlpha(Math.round(255 * (0.30f / e) * Math.min(1f, lag / 12f)));
                arc(c, RADIUS[i], angle - lag);
            }
            paint.setColor(color);
            paint.setAlpha(255);
            arc(c, RADIUS[i], angle);
        }
        c.restore();
    }

    private void arc(Canvas c, float r, float start) {
        c.drawArc(50 - r, 50 - r, 50 + r, 50 + r, start, SWEEP, false, paint);
    }

    private static int blend(int a, int b, float f) {
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        return 0xFF000000
                | (Math.round(ar + (br - ar) * f) << 16)
                | (Math.round(ag + (bg - ag) * f) << 8)
                | Math.round(ab + (bb - ab) * f);
    }
}
