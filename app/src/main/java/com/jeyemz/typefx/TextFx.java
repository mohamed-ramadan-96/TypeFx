package com.jeyemz.typefx;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.Editable;
import android.text.Spannable;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.InputType;
import android.text.Layout;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.widget.EditText;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.Random;
import java.util.WeakHashMap;


/** Per-TextView (editable) animation state + drawing. */
final class TextFx {
    private TextFx() {}

    private static final WeakHashMap<TextView, State> STATES = new WeakHashMap<>();
    private static final Random RND = new Random();

    private static final class Anim {
        final int index;
        final long start;
        // The range that is hidden and redrawn as one piece. Usually just the typed letter, but an
        // Arabic ligature (for example lam-alef) is one glyph for two letters, so it covers both.
        int runStart, runEnd;
        Object span;   // hides the real glyph while the animated copy is drawn
        Anim(int index, long start) {
            this.index = index;
            this.start = start;
            this.runStart = index;
            this.runEnd = index + 1;
        }
    }

    private static final class Particle {
        float x, y, vx, vy, size;
        long born;
        int life;
    }

    private static final class State {
        final ArrayList<Anim> anims = new ArrayList<>();
        final ArrayList<Particle> particles = new ArrayList<>();
        final ArrayList<Integer> bursts = new ArrayList<>();
        float[] blockPre, blockPts;   // where a deleted block of text sat (x, y pairs), taken before it is removed
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rect = new RectF();
        // smooth caret
        float lastCaretX = Float.NaN;   // caret x as last displayed
        float caretFrom = Float.NaN;
        long caretStart = 0;
        Drawable caretDrawable;
        boolean caretLookedUp;
        int accent;
        boolean accentLookedUp;
        // where the app really draws its text (relative to the canvas at onDraw entry)
        float realDx, realDy;
        boolean haveReal;
        boolean cursorHidden;
        int tgField = -1;   // -1 unknown, 0 no, 1 Telegram-style field
        boolean loggedChange;
    }

    // ---------------------------------------------------------------- hooks

    // ---- measuring where the app really draws the text (custom fields shift the canvas)
    private static TextView curTv;
    private static float entryTx, entryTy;
    private static final Matrix MAT = new Matrix();
    private static final float[] MV = new float[9];

    @SuppressWarnings("deprecation")
    private static boolean readTrans(Canvas c, float[] out) {
        try {
            c.getMatrix(MAT);
            MAT.getValues(MV);
            out[0] = MV[Matrix.MTRANS_X];
            out[1] = MV[Matrix.MTRANS_Y];
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static final float[] TMP = new float[2];

    private static int dbgCount;

    /** Temporary: logs every Layout draw seen, to find out who draws Telegram's text. */
    static void dbg(String what, Layout l, Canvas c, int tvDepth, int composeDepth) {
        if (!Config.DEBUG_LOG || dbgCount > 40) return;
        if (curTv == null && tvDepth == 0) return;       // only while an editor is drawing
        dbgCount++;
        float ty = readTrans(c, TMP) ? TMP[1] : Float.NaN;
        TextView tv = curTv;
        Xp.log("dbg " + what + " tvDepth=" + tvDepth + " cDepth=" + composeDepth
                + " cur=" + (tv != null ? tv.getClass().getName() : "null")
                + " sameLayout=" + (tv != null && tv.getLayout() == l)
                + " layoutCls=" + l.getClass().getSimpleName()
                + " len=" + (l.getText() == null ? -1 : l.getText().length())
                + " ty=" + ty + " entryTy=" + entryTy);
    }

    /** Called when the text layout of the field being drawn is drawn: remembers its real offset. */
    static void noteLayoutDraw(Layout l, Canvas c) {
        TextView tv = curTv;
        if (tv == null) return;
        CharSequence lt = l.getText();
        CharSequence vt = tv.getText();
        if (tv.getLayout() != l && lt != vt && !(lt != null && vt != null && lt.length() == vt.length()
                && lt.toString().equals(vt.toString()))) return;
        State st = STATES.get(tv);
        if (st == null || !readTrans(c, TMP)) return;
        st.realDx = TMP[0] - entryTx;
        st.realDy = TMP[1] - entryTy;
        st.haveReal = true;
    }

    /** Any TextView that is currently acting as a text editor (EditText or custom editable). */
    static boolean isEditor(Object o) {
        if (!(o instanceof TextView)) return false;
        if (o instanceof EditText) return true;
        try {
            return ((TextView) o).onCheckIsTextEditor();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Housekeeping before the field draws. Nothing is clipped or saved on the canvas any more
     * (that made some apps, like Telegram, draw their text too low); real glyphs are hidden
     * with a transparent span instead.
     *
     * @return always false (kept so callers do not change)
     */
    static boolean before(final TextView tv, Canvas canvas) {
        Config.maybeReload();
        curTv = tv;
        if (readTrans(canvas, TMP)) { entryTx = TMP[0]; entryTy = TMP[1]; }
        State st = STATES.get(tv);
        if (st == null) {
            st = new State();
            STATES.put(tv, st);
            attach(tv, st);
            if (Config.DEBUG_LOG) {
                Xp.log("TypeFx: editor seen " + tv.getClass().getName()
                        + " in " + tv.getContext().getPackageName());
            }
            return false;
        }
        long now = SystemClock.uptimeMillis();
        CharSequence text = tv.getText();
        for (Iterator<Anim> it = st.anims.iterator(); it.hasNext(); ) {
            Anim a = it.next();
            if (!Config.TYPING_ANIM || now - a.start >= Config.TYPE_DURATION_MS) {
                dropSpan(text, a);
                it.remove();
            }
        }
        rehide(text, st);
        if (!caretAnimating(st, now)) showCursor(tv, st);
        return false;
    }

    /**
     * Telegram (and its forks) draw their input box with EditTextBoldCursor, which moves the canvas
     * down by the top padding itself and makes getExtendedPaddingTop() answer 0 during the draw.
     * Adding the padding again put our letters about one padding too low. The vertical-centering offset still applies (the search bar needs it).
     */
    private static boolean isTelegramField(TextView tv, State st) {
        if (st.tgField < 0) {
            st.tgField = 0;
            for (Class<?> c = tv.getClass(); c != null && c != TextView.class; c = c.getSuperclass()) {
                if (c.getName().endsWith("EditTextBoldCursor")) { st.tgField = 1; break; }
            }
        }
        return st.tgField == 1;
    }

    /**
     * Keyboards that use a composing word (Viber with Gboard, for example) replace the whole word on
     * every key press, and that wipes the hiding spans of letters that are still animating. Those
     * letters then showed up twice (real glyph plus animated copy). Put the missing spans back.
     */
    private static void rehide(CharSequence text, State st) {
        if (!(text instanceof Spannable) || st.anims.isEmpty()) return;
        Spannable sp = (Spannable) text;
        int len = text.length();
        for (Anim a : st.anims) {
            if (a.span == null || a.runStart >= len) continue;
            try {
                if (sp.getSpanStart(a.span) < 0) {
                    sp.setSpan(a.span, a.runStart, Math.min(a.runEnd, len),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } catch (Throwable ignored) { }
        }
    }

    private static void dropSpan(CharSequence text, Anim a) {
        Object sp = a.span;
        a.span = null;
        if (sp != null && text instanceof Spannable) {
            try { ((Spannable) text).removeSpan(sp); } catch (Throwable ignored) { }
        }
    }

    private static void hideCursor(TextView tv, State st) {
        if (!Config.SMOOTH_CARET) return;
        try {
            if (!st.cursorHidden && tv.isCursorVisible()) {
                tv.setCursorVisible(false);
                st.cursorHidden = true;
            }
        } catch (Throwable ignored) { }
    }

    private static void showCursor(final TextView tv, State st) {
        if (!st.cursorHidden) return;
        st.cursorHidden = false;
        tv.post(new Runnable() {
            @Override public void run() {
                try { tv.setCursorVisible(true); } catch (Throwable ignored) { }
            }
        });
    }

    static void after(TextView tv, Canvas canvas, boolean saved) {
        if (saved) canvas.restore();
        if (curTv == tv) curTv = null;
        State st = STATES.get(tv);
        if (st == null) return;

        Layout l = tv.getLayout();
        if (l == null) return;
        CharSequence text = tv.getText();
        long now = SystemClock.uptimeMillis();
        float dp = tv.getResources().getDisplayMetrics().density;
        float offX = st.haveReal ? st.realDx : tv.getCompoundPaddingLeft();
        float offY = st.haveReal ? st.realDy
                : (isTelegramField(tv, st) ? vOffset(tv) : tv.getExtendedPaddingTop() + vOffset(tv));
        int color = tv.getCurrentTextColor();
        boolean more = false;

        // spawn pending deletion bursts
        if (!st.bursts.isEmpty()) {
            if (Config.DELETE_PARTICLES) {
                st.paint.set(tv.getPaint());
                float w = st.paint.measureText("n") * 0.5f;
                for (int idx : st.bursts) {
                    int i = Math.max(0, Math.min(idx, text.length()));
                    int line = l.getLineForOffset(i);
                    // the deleted letter sat right of the caret in LTR text, left of it in RTL text
                    float cx = l.getPrimaryHorizontal(i) + (deletedRtl(l, text, i) ? -w : w);
                    float cy = (l.getLineTop(line) + l.getLineBottom(line)) * 0.5f;
                    for (int k = 0; k < Config.PARTICLES_PER_CHAR; k++) {
                        Particle p = new Particle();
                        p.x = cx + (RND.nextFloat() - 0.5f) * w;
                        p.y = cy + (RND.nextFloat() - 0.5f) * dp * 6f;
                        p.vx = (RND.nextFloat() - 0.5f) * 2f * Config.PARTICLE_SPEED_DP * dp;
                        p.vy = (-RND.nextFloat() * Config.PARTICLE_SPEED_DP - 8f) * dp;
                        p.size = (Config.PARTICLE_SIZE_MIN_DP
                                + RND.nextFloat() * (Config.PARTICLE_SIZE_MAX_DP - Config.PARTICLE_SIZE_MIN_DP)) * dp;
                        p.born = now;
                        p.life = Config.PARTICLE_LIFE_MIN_MS
                                + RND.nextInt(Math.max(1, Config.PARTICLE_LIFE_MAX_MS - Config.PARTICLE_LIFE_MIN_MS));
                        st.particles.add(p);
                    }
                }
            }
            st.bursts.clear();
        }
        if (st.blockPts != null) {
            if (Config.DELETE_PARTICLES) {
                float w = tv.getPaint().measureText("n") * 0.5f;
                int sites = st.blockPts.length / 2;
                int per = Math.max(2, Math.min(Config.PARTICLES_PER_CHAR, Config.BLOCK_PARTICLES / Math.max(1, sites)));
                for (int k = 0; k < sites; k++) {
                    for (int n = 0; n < per; n++) {
                        Particle p = new Particle();
                        p.x = st.blockPts[2 * k] + (RND.nextFloat() - 0.5f) * w * 2f;
                        p.y = st.blockPts[2 * k + 1] + (RND.nextFloat() - 0.5f) * dp * 6f;
                        p.vx = (RND.nextFloat() - 0.5f) * 2f * Config.PARTICLE_SPEED_DP * dp;
                        p.vy = (-RND.nextFloat() * Config.PARTICLE_SPEED_DP - 8f) * dp;
                        p.size = (Config.PARTICLE_SIZE_MIN_DP
                                + RND.nextFloat() * (Config.PARTICLE_SIZE_MAX_DP - Config.PARTICLE_SIZE_MIN_DP)) * dp;
                        p.born = now;
                        p.life = Config.PARTICLE_LIFE_MIN_MS
                                + RND.nextInt(Math.max(1, Config.PARTICLE_LIFE_MAX_MS - Config.PARTICLE_LIFE_MIN_MS));
                        st.particles.add(p);
                    }
                }
            }
            st.blockPts = null;
        }

        canvas.save();
        canvas.translate(offX, offY);

        // typing animation (+ ghost trail)
        if (Config.TYPING_ANIM) {
            for (Iterator<Anim> it = st.anims.iterator(); it.hasNext(); ) {
                Anim a = it.next();
                float t = (now - a.start) / (float) Config.TYPE_DURATION_MS;
                if (t >= 1f || a.runEnd > text.length()) { dropSpan(text, a); it.remove(); continue; }
                if (!drawable(text, a.index)) continue;
                more = true;

                int line = l.getLineForOffset(a.runStart);
                float base = l.getLineBaseline(line);
                Paint p = st.paint;
                p.set(tv.getPaint());
                // Real left edge and shaped width of the letter in its word. The old code put every
                // letter right of the caret and measured it alone, which is only true for LTR text:
                // an Arabic letter sits left of the caret, joins its neighbours and has a different
                // width inside the word, so its copy landed on top of the previous letter.
                float[] b = runBounds(l, text, a.runStart, a.runEnd, p);
                float x = b[0], w = b[1];
                boolean rtl = b[2] != 0f;

                // ghosts first (behind the real glyph)
                int n = Config.TRAIL_GHOSTS;
                for (int g = n; g >= 1; g--) {
                    float tg = t - g * Config.TRAIL_STEP;
                    if (tg <= 0f) continue;
                    float fade = 1f - t; // trail disappears as the glyph lands
                    float am = Config.TRAIL_ALPHA * ((n - g + 1) / (float) (n + 1)) * fade;
                    glyphRun(canvas, p, text, a.runStart, a.runEnd, rtl, x, base, w, b[3], tg, am, dp, color);
                }
                glyphRun(canvas, p, text, a.runStart, a.runEnd, rtl, x, base, w, b[3], t, 1f, dp, color);
            }
        }

        // deletion particles
        if (!st.particles.isEmpty()) {
            float g = Config.PARTICLE_GRAVITY_DP * dp;
            Paint p = st.paint;
            p.reset();
            p.setAntiAlias(true);
            for (Iterator<Particle> it = st.particles.iterator(); it.hasNext(); ) {
                Particle pt = it.next();
                float age = now - pt.born;
                if (age >= pt.life) { it.remove(); continue; }
                more = true;
                float s = age / 1000f;
                float px = pt.x + pt.vx * s;
                float py = pt.y + pt.vy * s + 0.5f * g * s * s;
                float f = 1f - age / pt.life;
                p.setColor(color);
                p.setAlpha((int) ((color >>> 24) * f * 0.9f));
                FxShapes.draw(canvas, p, px, py, pt.size * (0.5f + 0.5f * f), pt.vx, pt.vy + g * s, pt);
            }
        }

        // smooth caret
        int sel = tv.getSelectionStart();
        if (sel >= 0 && sel == tv.getSelectionEnd() && sel <= text.length()) {
            float cur = l.getPrimaryHorizontal(sel);
            if (Config.SMOOTH_CARET && caretAnimating(st, now) && !Float.isNaN(st.caretFrom)) {
                float ct = (now - st.caretStart) / (float) Config.TYPE_DURATION_MS;
                float x = st.caretFrom + (cur - st.caretFrom) * quint(Math.min(1f, ct));
                drawCaret(tv, st, canvas, l, sel, x, dp);
                st.lastCaretX = x;
                more = true;
            } else {
                st.lastCaretX = cur;
            }
        }

        canvas.restore();
        if (more) tv.postInvalidateOnAnimation();
    }

    // temporary diagnostics: why is the text drawn low while animating?
    private static int diagCount;
    private static long diagLast;

    private static void diag(TextView tv, State st, Layout l) {
        if (!Config.DEBUG_LOG || diagCount > 60) return;
        long now = SystemClock.uptimeMillis();
        boolean anim = !st.anims.isEmpty();
        if (!anim && now - diagLast < 1500) return;
        if (anim && now - diagLast < 60) return;
        diagLast = now;
        diagCount++;
        float dp = tv.getResources().getDisplayMetrics().density;
        int vo = vOffset(tv);
        Xp.log("diag " + (anim ? "ANIM" : "idle") + " dp=" + dp
                + " haveReal=" + st.haveReal + " realDy=" + st.realDy + " realDx=" + st.realDx
                + " extTop=" + tv.getExtendedPaddingTop() + " vOff=" + vo
                + " viewH=" + tv.getHeight() + " layoutH=" + l.getHeight()
                + " lines=" + l.getLineCount() + " gravity=0x" + Integer.toHexString(tv.getGravity())
                + " scrollY=" + tv.getScrollY() + " transY=" + tv.getTranslationY()
                + " padT=" + tv.getPaddingTop() + " padB=" + tv.getPaddingBottom()
                + " cls=" + tv.getClass().getName());
    }

    // -------------------------------------------------------------- drawing

    static void glyph(Canvas canvas, Paint p, CharSequence text, int i,
                              float x, float base, float w, float t, float alphaMul,
                              float dp, int color) {
        float b = move(t);
        float aa = Config.TYPE_START_ALPHA
                + (1f - Config.TYPE_START_ALPHA) * Math.min(1f, t * Config.TYPE_ALPHA_SPEED);
        p.setColor(color);
        int alpha = (int) ((color >>> 24) * aa * alphaMul);
        p.setAlpha(Math.max(0, Math.min(255, alpha)));
        float scale = Config.TYPE_START_SCALE + (1f - Config.TYPE_START_SCALE) * b;
        float dy = (1f - b) * Config.TYPE_DROP_DP * dp;
        canvas.save();
        canvas.translate(x + w * 0.5f, base + dy);
        canvas.scale(scale, scale, 0f, p.ascent() * 0.5f);
        canvas.drawText(text, i, i + 1, -w * 0.5f, 0f, p);
        canvas.restore();
    }

    /**
     * Same animation as {@link #glyph}, but the letter is drawn with the word around it as shaping
     * context, so an Arabic letter keeps its joined form (initial/medial/final) instead of the
     * isolated form a single-letter draw produces. x is the left edge of the letter's cell and w
     * its shaped width, in both directions. Plain LTR text keeps the old single-letter draw, so
     * English looks exactly as before.
     */
    static void glyphRun(Canvas canvas, Paint p, CharSequence text, int start, int end, boolean rtl,
                         float x, float base, float w, float wordLeft, float t, float alphaMul,
                         float dp, int color) {
        if (!rtl && end - start == 1 && !isJoining(text, start)) {
            glyph(canvas, p, text, start, x, base, w, t, alphaMul, dp, color);
            return;
        }
        float b = move(t);
        float aa = Config.TYPE_START_ALPHA
                + (1f - Config.TYPE_START_ALPHA) * Math.min(1f, t * Config.TYPE_ALPHA_SPEED);
        p.setColor(color);
        int alpha = (int) ((color >>> 24) * aa * alphaMul);
        p.setAlpha(Math.max(0, Math.min(255, alpha)));
        float scale = Config.TYPE_START_SCALE + (1f - Config.TYPE_START_SCALE) * b;
        float dy = (1f - b) * Config.TYPE_DROP_DP * dp;
        int ctxStart = contextStart(text, start);
        int ctxEnd = contextEnd(text, end);
        canvas.save();
        if (rtl) {
            // Grow from the right edge of the ink itself, where the letter meets the one before
            // it. Scaling around the cell centre, or even the cell's right edge, moves the ink
            // sideways while it grows: alef after ra (shukran) overhangs its cell on the right,
            // so a gap opened between it and the ra and then shrank as the animation landed.
            float[] ink = inkBounds(text, start, end, ctxStart, ctxEnd, p, w);
            if (Float.isNaN(wordLeft)) wordLeft = x - ink[2];
            float pivot = wordLeft + ink[2] + ink[1];
            if (alphaMul == 1f && t < 0.05f) diagRtl(text, start, end, ctxStart, ctxEnd, p, x, w, pivot);
            // Draw the whole context word at its exact layout position and clip to this letter's
            // ink. Drawing just the letter as a sub-run shifts it by the kerning with its
            // neighbour (ra+alef kerns by -5.6px at 50px text, measured on device), which opened
            // a gap that shrank as the letter landed. The word draw cannot drift: it is the same
            // shaping and position the layout itself uses.
            float drop = Config.TYPE_DROP_DP * dp;
            canvas.clipRect(wordLeft + ink[2] + ink[0] - (ink[1] - ink[0]) * 0.25f - 2f,
                    base + p.ascent() - drop,
                    wordLeft + ink[2] + ink[1] + 2f, base + p.descent() + drop);
            canvas.translate(pivot, base + dy);
            canvas.scale(scale, scale, 0f, p.ascent() * 0.5f);
            canvas.drawTextRun(text, ctxStart, ctxEnd, ctxStart, ctxEnd, wordLeft - pivot, 0f, true, p);
        } else {
            canvas.translate(x + w * 0.5f, base + dy);
            canvas.scale(scale, scale, 0f, p.ascent() * 0.5f);
            // drawTextRun shapes [start, end) using [ctxStart, ctxEnd) as context and draws it
            // with its left edge at the given x, in either direction.
            canvas.drawTextRun(text, start, end, ctxStart, ctxEnd, -w * 0.5f, 0f, false, p);
        }
        canvas.restore();
    }

    // One-entry cache: glyphRun runs several times per frame (the letter plus its ghosts).
    private static String inkKey;
    private static float[] inkValue;

    /**
     * {ink left, ink right, run-left offset inside the context word} for [start, end) shaped in
     * its word context, relative to the run's left edge. The offset is the advance of the logical
     * characters after the run, which sit visually to its left. Falls back to the cell when the
     * glyphs cannot be inspected.
     */
    private static float[] inkBounds(CharSequence text, int start, int end,
                                     int ctxStart, int ctxEnd, Paint p, float w) {
        float[] fallback = {0f, w, 0f};
        if (Build.VERSION.SDK_INT < 31) return fallback;
        try {
            String key = text.subSequence(ctxStart, ctxEnd).toString()
                    + '|' + (start - ctxStart) + '|' + (end - ctxStart) + '|' + p.getTextSize();
            if (key.equals(inkKey) && inkValue != null) return inkValue;
            // shapeTextRun takes (start, count, contextStart, contextCount), not end offsets.
            android.graphics.text.PositionedGlyphs g = android.graphics.text.TextRunShaper
                    .shapeTextRun(text, start, end - start, ctxStart, ctxEnd - ctxStart, 0f, 0f, true, p);
            float left = Float.POSITIVE_INFINITY, right = Float.NEGATIVE_INFINITY;
            RectF bounds = new RectF();
            for (int i = 0; i < g.glyphCount(); i++) {
                g.getFont(i).getGlyphBounds(g.getGlyphId(i), p, bounds);
                left = Math.min(left, g.getGlyphX(i) + bounds.left);
                right = Math.max(right, g.getGlyphX(i) + bounds.right);
            }
            if (!(right > left) || right > w + p.getTextSize()) return fallback;
            float after = 0f;
            if (end < ctxEnd) {
                char[] ctx = text.subSequence(ctxStart, ctxEnd).toString().toCharArray();
                after = p.getTextRunAdvances(ctx, end - ctxStart, ctxEnd - end,
                        0, ctx.length, true, null, 0);
                if (!(after >= 0f)) after = 0f;
            }
            inkKey = key;
            inkValue = new float[] {left, right, after};
            return inkValue;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // Temporary diagnostics for the ra+alef gap: one line per distinct word/letter.
    private static String diagKey;

    private static void diagRtl(CharSequence text, int start, int end,
                                int ctxStart, int ctxEnd, Paint p, float x, float w, float pivot) {
        try {
            String ctx = text.subSequence(ctxStart, ctxEnd).toString();
            String key = ctx + '|' + (start - ctxStart) + '|' + Math.round(x);
            if (key.equals(diagKey)) return;
            diagKey = key;
            StringBuilder sb = new StringBuilder("diag-rtl ctx=").append(ctx)
                    .append(" rel=").append(start - ctxStart).append('-').append(end - ctxStart)
                    .append(" size=").append(p.getTextSize())
                    .append(" x=").append(x).append(" w=").append(w).append(" pivot=").append(pivot);
            if (Build.VERSION.SDK_INT >= 31) {
                // shapeTextRun takes (start, count, contextStart, contextCount), not end offsets.
            android.graphics.text.PositionedGlyphs g = android.graphics.text.TextRunShaper
                        .shapeTextRun(text, start, end - start, ctxStart, ctxEnd - ctxStart, 0f, 0f, true, p);
                sb.append(" adv=").append(g.getAdvance()).append(" glyphs=").append(g.glyphCount());
                RectF bounds = new RectF();
                for (int i = 0; i < g.glyphCount(); i++) {
                    g.getFont(i).getGlyphBounds(g.getGlyphId(i), p, bounds);
                    sb.append(" [id=").append(g.getGlyphId(i))
                            .append(" gx=").append(g.getGlyphX(i))
                            .append(" inkL=").append(g.getGlyphX(i) + bounds.left)
                            .append(" inkR=").append(g.getGlyphX(i) + bounds.right).append(']');
                }
                // The whole context word, to see where the previous letter's ink ends.
                android.graphics.text.PositionedGlyphs all = android.graphics.text.TextRunShaper
                        .shapeTextRun(text, ctxStart, ctxEnd - ctxStart, ctxStart, ctxEnd - ctxStart, 0f, 0f, true, p);
                sb.append(" ctxAdv=").append(all.getAdvance()).append(" ctxGlyphs=").append(all.glyphCount());
                for (int i = 0; i < all.glyphCount(); i++) {
                    all.getFont(i).getGlyphBounds(all.getGlyphId(i), p, bounds);
                    sb.append(" {id=").append(all.getGlyphId(i))
                            .append(" gx=").append(all.getGlyphX(i))
                            .append(" inkL=").append(all.getGlyphX(i) + bounds.left)
                            .append(" inkR=").append(all.getGlyphX(i) + bounds.right).append('}');
                }
            }
            Xp.log(sb.toString());
        } catch (Throwable ignored) { }
    }

    // -------------------------------------------------------------- RTL / shaping

    /** Arabic-script letter: joins its neighbours, so its shape and width depend on the word. */
    static boolean isJoining(CharSequence s, int i) {
        if (i < 0 || i >= s.length()) return false;
        byte d = Character.getDirectionality(s.charAt(i));
        return d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
                || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT;
    }

    private static boolean isMark(char c) {
        int type = Character.getType(c);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    /** Can this character sit in the shaping context of a letter with the given direction? */
    private static boolean inContext(CharSequence s, int i, boolean rtl) {
        char c = s.charAt(i);
        if (Character.isWhitespace(c) || Character.isISOControl(c)) return false;
        if (isMark(c) || c == '\u200C' || c == '\u200D') return true;   // marks, ZWNJ, ZWJ
        byte d = Character.getDirectionality(c);
        if (rtl) {
            return d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
                    || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || d == Character.DIRECTIONALITY_ARABIC_NUMBER;
        }
        return d == Character.DIRECTIONALITY_LEFT_TO_RIGHT
                || d == Character.DIRECTIONALITY_EUROPEAN_NUMBER;
    }

    /** Start of the same-direction word around [start, ...), capped so shaping stays cheap. */
    static int contextStart(CharSequence s, int start) {
        boolean rtl = isJoining(s, start);
        int i = start;
        while (i > 0 && start - i < 24 && inContext(s, i - 1, rtl)) i--;
        return i;
    }

    /** End of the same-direction word around [..., end), capped so shaping stays cheap. */
    static int contextEnd(CharSequence s, int end) {
        boolean rtl = end > 0 && isJoining(s, end - 1);
        int i = end;
        while (i < s.length() && i - end < 24 && inContext(s, i, rtl)) i++;
        return i;
    }

    /**
     * The range to hide and redraw for the letter just typed at i. Normally just that letter; an
     * Arabic ligature (lam-alef and friends) is a single glyph spanning two letters, and drawing
     * or hiding only the new half leaves the real ligature showing next to the animated copy, so
     * the whole ligature is animated as one piece. Returns {start, end}.
     */
    static int[] clusterRange(CharSequence s, int i, Paint p) {
        int start = i, end = i + 1;
        if (!isJoining(s, i)) return new int[] { start, end };
        try {
            while (start > 0 && end - start < 4 && isJoining(s, start - 1)
                    && p.hasGlyph(s.subSequence(start - 1, end).toString())) start--;
            while (end < s.length() && end - start < 4 && isJoining(s, end)
                    && p.hasGlyph(s.subSequence(start, end + 1).toString())) end++;
        } catch (Throwable ignored) { }
        return new int[] { start, end };
    }

    /**
     * Left edge, shaped width and direction of the letters [start, end) as the layout placed them.
     * Returns {left, width, rtl ? 1 : 0, context word left edge or NaN}. Caret boundaries ignore
     * kerning, so a kerned word's glyphs sit shifted from its cell boundaries by the total kern
     * (ra+alef: -5.6px at 50px text); the word's true left edge is its right boundary minus its
     * shaped advance. The caret edge of a letter is its right side in RTL text
     * and its left side in LTR text, and which horizontal (primary/secondary) holds that edge
     * depends on whether the letter's direction matches the paragraph's.
     */
    static float[] runBounds(Layout l, CharSequence s, int start, int end, Paint p) {
        int line = l.getLineForOffset(start);
        boolean paraRtl = l.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT;
        boolean rtl = false;
        try { rtl = l.isRtlCharAt(start); } catch (Throwable ignored) { rtl = isJoining(s, start); }
        float edge = (paraRtl == rtl) ? l.getPrimaryHorizontal(start) : l.getSecondaryHorizontal(start);
        float w;
        if (!rtl && !paraRtl && end - start == 1) {
            w = p.measureText(s, start, end);   // plain LTR: exactly the old measurement
        } else {
            // The cell the layout actually gave these letters, from its two caret edges. Measuring
            // the shaped advance instead can disagree by the kerning between this letter and its
            // neighbour (alef after ra, for example), which shifts the copy until it snaps back.
            w = 0f;
            try {
                if (end <= s.length() && l.getLineForOffset(end) == line) {
                    float far = (paraRtl == rtl) ? l.getPrimaryHorizontal(end)
                            : l.getSecondaryHorizontal(end);
                    w = rtl ? edge - far : far - edge;
                }
            } catch (Throwable ignored) { w = 0f; }
            if (!(w > 0f) || w > p.getTextSize() * 4f) {
                int ctxS = contextStart(s, start), ctxE = contextEnd(s, end);
                char[] ctx = s.subSequence(ctxS, ctxE).toString().toCharArray();
                w = p.getTextRunAdvances(ctx, start - ctxS, end - start, 0, ctx.length, rtl, null, 0);
                if (!(w > 0f)) w = Math.abs(p.measureText(s, start, end));
            }
        }
        float wordLeft = Float.NaN;
        if (rtl && paraRtl) {
            try {
                int ctxS = contextStart(s, start), ctxE = contextEnd(s, end);
                if (l.getLineForOffset(ctxS) == line && l.getLineForOffset(ctxE) == line) {
                    wordLeft = l.getPrimaryHorizontal(ctxS) - p.measureText(s, ctxS, ctxE);
                }
            } catch (Throwable ignored) { wordLeft = Float.NaN; }
        }
        return new float[] { rtl ? edge - w : edge, w, rtl ? 1f : 0f, wordLeft };
    }

    /** Was the letter deleted at this caret position an RTL letter (sitting left of the caret)? */
    static boolean deletedRtl(Layout l, CharSequence s, int i) {
        try {
            if (i > 0 && i <= s.length() && isJoining(s, i - 1)) return true;
            if (i < s.length() && l.isRtlCharAt(i)) return true;
            int line = l.getLineForOffset(Math.min(i, s.length()));
            return l.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT && s.length() > 0
                    && (i == 0 || isJoining(s, Math.min(i, s.length()) - 1));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void drawCaret(TextView tv, State st, Canvas canvas, Layout l, int sel, float x, float dp) {
        int line = l.getLineForOffset(sel);
        int top = l.getLineTop(line);
        int bottom = l.getLineBottom(line);
        Drawable cd = caretDrawable(tv, st);
        if (cd != null) {
            int w = cd.getIntrinsicWidth();
            if (w <= 0) w = Math.round(2f * dp);
            int left = Math.round(x - w / 2f);
            cd.setBounds(left, top, left + w, bottom);
            cd.draw(canvas);
        } else {
            Paint p = st.paint;
            p.reset();
            p.setAntiAlias(true);
            p.setColor(accent(tv, st));
            canvas.drawRect(x - dp, top, x + dp, bottom, p);
        }
    }

    private static Drawable caretDrawable(TextView tv, State st) {
        if (!st.caretLookedUp) {
            st.caretLookedUp = true;
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    Drawable d = tv.getTextCursorDrawable();
                    if (d != null && d.getConstantState() != null) {
                        st.caretDrawable = d.getConstantState().newDrawable().mutate();
                    }
                }
            } catch (Throwable ignored) { }
        }
        return st.caretDrawable;
    }

    private static int accent(TextView tv, State st) {
        if (!st.accentLookedUp) {
            st.accentLookedUp = true;
            TypedValue tvl = new TypedValue();
            st.accent = tv.getContext().getTheme().resolveAttribute(android.R.attr.colorAccent, tvl, true)
                    ? tvl.data : tv.getCurrentTextColor();
        }
        return st.accent;
    }

    // -------------------------------------------------------------- helpers

    /** Steep ease-out (fast start, long glide) for position/scale. */
    private static float quint(float t) {
        float u = 1f - t;
        return 1f - u * u * u * u * u;
    }

    /** quint + a small overshoot that settles back to exactly 1 at t=1. */
    private static float move(float t) {
        float over = Config.TYPE_OVERSHOOT * 0.12f * (float) Math.sin(Math.PI * t) * (1f - t);
        return quint(t) + over;
    }

    private static boolean caretAnimating(State st, long now) {
        return Config.SMOOTH_CARET && st.caretStart != 0
                && now - st.caretStart < Config.TYPE_DURATION_MS;
    }

    static boolean drawable(CharSequence text, int i) {
        if (i < 0 || i >= text.length()) return false;
        char c = text.charAt(i);
        // A combining mark (Arabic tashkeel, an accent) has no cell of its own: animating it alone
        // would tear it off its letter, so it simply appears with the letter it belongs to.
        return !Character.isWhitespace(c) && !Character.isSurrogate(c) && !Character.isISOControl(c)
                && !isMark(c) && Character.getType(c) != Character.FORMAT;
    }

    private static void charRect(TextView tv, Layout l, int i, RectF out, Paint scratch) {
        int line = l.getLineForOffset(i);
        float x0 = l.getPrimaryHorizontal(i);
        float x1;
        if (i + 1 <= tv.getText().length() && l.getLineForOffset(i + 1) == line
                && l.getLineEnd(line) >= i + 1) {
            x1 = l.getPrimaryHorizontal(i + 1);
        } else {
            scratch.set(tv.getPaint());
            x1 = x0 + scratch.measureText(tv.getText(), i, i + 1);
        }
        out.set(Math.min(x0, x1) - 1f, l.getLineTop(line), Math.max(x0, x1) + 1f, l.getLineBottom(line));
    }

    private static int vOffset(TextView tv) {
        try {
            Object o = Xp.callMethod(tv, "getVerticalOffset", false);
            return (o instanceof Integer) ? (Integer) o : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean isPassword(TextView tv) {
        int type = tv.getInputType();
        int v = type & InputType.TYPE_MASK_VARIATION;
        int cls = type & InputType.TYPE_MASK_CLASS;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return v == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        return cls == InputType.TYPE_CLASS_NUMBER && v == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }

    private static void startCaret(TextView tv, State st, long now) {
        if (!Config.SMOOTH_CARET || Float.isNaN(st.lastCaretX)) return;
        hideCursor(tv, st);
        st.caretFrom = st.lastCaretX;
        st.caretStart = now;
    }

    /** Spread a limited number of points over the part of the deleted letters [start, start+count) you can see. */
    private static float[] blockPoints(TextView tv, int start, int count) {
        Layout l = tv.getLayout();
        if (l == null) return null;
        int len = l.getText().length();
        int end = Math.min(len, start + count);
        if (end <= start) return null;
        float w = tv.getPaint().measureText("n") * 0.5f;
        int first = l.getLineForOffset(start), last = l.getLineForOffset(Math.max(start, end - 1));
        android.graphics.Rect vis = new android.graphics.Rect();
        if (tv.getLocalVisibleRect(vis)) {
            int pad = tv.getExtendedPaddingTop();
            first = Math.max(first, l.getLineForVertical(Math.max(0, vis.top - pad)));
            last = Math.min(last, l.getLineForVertical(Math.max(0, vis.bottom - pad)));
        }
        if (last < first) return null;
        int lines = last - first + 1;
        int perLine = Math.max(1, Math.min(8, Config.BLOCK_SITES / lines));
        ArrayList<Float> pts = new ArrayList<>();
        for (int line = first; line <= last && pts.size() < Config.BLOCK_SITES * 2; line++) {
            int s0 = Math.max(start, l.getLineStart(line)), s1 = Math.min(end, l.getLineEnd(line));
            if (s1 <= s0) continue;
            int n = Math.min(s1 - s0, perLine);
            float y = (l.getLineTop(line) + l.getLineBottom(line)) * 0.5f;
            for (int k = 0; k < n; k++) {
                int idx = s0 + (int) ((long) k * (s1 - s0) / n);
                pts.add(l.getPrimaryHorizontal(idx) + (isJoining(tv.getText(), idx) ? -w : w));
                pts.add(y);
            }
        }
        if (pts.isEmpty()) return null;
        float[] out = new float[pts.size()];
        for (int i = 0; i < out.length; i++) out[i] = pts.get(i);
        return out;
    }

    private static int dbgBlock;

    private static void attach(final TextView tv, final State st) {
        tv.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                st.blockPre = null;
                if (count - after <= Config.MAX_BATCH || !Config.DELETE_PARTICLES) return;
                // A whole block is about to be deleted or cut (some apps, Keep for one, replace it with one leftover
                // character): remember where its letters are while the old layout is still there. Clearing the field
                // after a send has no selection, so it is skipped.
                int ss = tv.getSelectionStart(), se = tv.getSelectionEnd();
                boolean selected = ss >= 0 && se >= 0 && ss != se;
                if (Config.DEBUG_LOG && dbgBlock < 12) {
                    dbgBlock++;
                    Xp.log("TypeFx: block change start=" + start + " count=" + count + " after=" + after
                            + " sel=" + ss + ".." + se + " focus=" + tv.hasFocus() + " layout=" + (tv.getLayout() != null));
                }
                if (selected && tv.hasFocus() && !isPassword(tv)) {
                    try { st.blockPre = blockPoints(tv, start, count); } catch (Throwable ignored) { }
                }
            }
            @Override public void afterTextChanged(Editable s) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (Config.DEBUG_LOG && !st.loggedChange) {
                    st.loggedChange = true;
                    Xp.log("TypeFx: text changed in " + tv.getClass().getName()
                            + " focus=" + tv.hasFocus() + " pw=" + isPassword(tv)
                            + " before=" + before + " count=" + count);
                }
                if (!tv.hasFocus() || isPassword(tv)) return;
                long now = SystemClock.uptimeMillis();
                int added = count - before;
                rehide(s, st);
                if (added > 0 && added <= Config.MAX_BATCH) {
                    for (int i = start + before; i < start + count; i++) {
                        Anim an = new Anim(i, now);
                        if (Config.TYPING_ANIM && drawable(s, i) && s instanceof Spannable) {
                            try {
                                // an Arabic ligature is one glyph: hide and animate all of it, and
                                // drop the still-running copy of its earlier letter so the two
                                // copies never show on top of each other
                                int[] cluster = clusterRange(s, i, tv.getPaint());
                                an.runStart = cluster[0];
                                an.runEnd = cluster[1];
                                if (an.runStart < i) {
                                    for (Iterator<Anim> it = st.anims.iterator(); it.hasNext(); ) {
                                        Anim old = it.next();
                                        if (old.index >= an.runStart && old.index < i) {
                                            dropSpan(s, old);
                                            it.remove();
                                        }
                                    }
                                }
                                an.span = new ForegroundColorSpan(0x00000000);
                                ((Spannable) s).setSpan(an.span, an.runStart, an.runEnd,
                                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            } catch (Throwable t) {
                                an.span = null;
                            }
                        }
                        // without a span the real glyph can't be hidden, so don't animate it
                        if (an.span != null || !Config.TYPING_ANIM) st.anims.add(an);
                    }
                    startCaret(tv, st, now);
                    tv.postInvalidateOnAnimation();
                } else if (added < 0 && -added <= Config.MAX_BATCH) {
                    for (int k = 0; k < -added; k++) st.bursts.add(start + count);
                    startCaret(tv, st, now);
                    tv.postInvalidateOnAnimation();
                } else if (added < 0 && st.blockPre != null) {
                    st.blockPts = st.blockPre;
                    st.blockPre = null;
                    startCaret(tv, st, now);
                    tv.postInvalidateOnAnimation();
                }
            }
        });
    }
}
