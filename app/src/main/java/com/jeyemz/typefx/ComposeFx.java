package com.jeyemz.typefx;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.view.Choreographer;
import android.view.ViewGroup;
import android.view.inputmethod.CursorAnchorInfo;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.Layout;
import android.view.View;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;


/**
 * EXPERIMENTAL: typing/deleting effect for text drawn through android.text.Layout by
 * Jetpack Compose (and other custom views). There is no view object to attach to, so
 * "which field is this" is guessed from canvas position + layout width + text size, and
 * "is the user typing" from text growing/shrinking by one char right after IME activity.
 */
final class ComposeFx {
    private ComposeFx() {}

    /** Set by the Layout.draw hook; >0 while the outermost Layout.draw is running. */
    static int depth = 0;
    private static volatile long lastIme = 0;
    /** Last time the keyboard reported a real edit (IMM.updateSelection) and where the caret was. */
    private static volatile long lastEdit = 0;
    private static volatile int lastSelEnd = -1;
    // a block cut or deleted by the user comes after a text selection or a delete key from the keyboard;
    // a message being sent clears the field with neither
    private static volatile boolean selReports;
    private static volatile long lastRangeAt, icDeleteAt;
    private static volatile int lastRangeSize;
    private static WeakReference<View> composeView;
    private static FxEntry current;
    private static int dbgClear, dbgR12, dbgBurst, dbgFrozen, dbgLost;
    private static long lastBulkAt;
    private static int dbgFix;
    private static int dbgCalls, dbgChanges, dbgStats;
    /** The field that is typing/animating right now: kept out of the LRU so other texts can't evict it. */
    private static FxEntry activeEntry;
    private static long activeKey, activeUntil;

    private static final Matrix M = new Matrix();
    private static final float[] V = new float[9];
    private static final RectF R = new RectF();
    private static final RectF R2 = new RectF();
    private static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Random RND = new Random();

    private static final LinkedHashMap<Long, FxEntry> MAP = new LinkedHashMap<Long, FxEntry>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, FxEntry> e) { return size() > 256; }
    };

    private static final class Anim {
        final int index; long start;
        boolean overlay;
        boolean waitAnchor;     // r39: first letter after a cold start, the keyboard's first caret report has not arrived yet
        int runStart, runEnd;   // range hidden/redrawn as one piece (an Arabic ligature covers two letters)
        Anim(int i, long s) { index = i; start = s; runStart = i; runEnd = i + 1; }
    }

    private static final class Particle {
        float x, y, vx, vy, size; long born; int life;
    }

    private static final class FxEntry {
        String last = "";
        String prev = "";
        String phText;          // r33: text that showed up when Backspace had just emptied the field (its placeholder)
        final ArrayList<Anim> anims = new ArrayList<>();
        final ArrayList<Particle> parts = new ArrayList<>();
        final ArrayList<Integer> bursts = new ArrayList<>();
        long animStart;
        int drawsSince;
        boolean redrawWorks;
        boolean logged;
        long changedAt;
        long lastDrawAt, sumGap, maxGap;
        int actFrames;
        boolean restorePending;
        float tx, size;
        float ty = Float.NaN;                       // where the field's text sat vertically at the last draw
        final float[] cm = new float[9], cmPrev = new float[9];   // canvas matrix at the last two draws
        float[] av, avPrev;                         // keyboard anchor matrix at the last two draws
        int geo;
        float clipT = Float.NEGATIVE_INFINITY, clipB = Float.POSITIVE_INFINITY;   // its visible part then
        long lastSeen;
        // line geometry of the text as last laid out, so a deleted block can be located after it is gone
        int snapLen = -1, snapLines;
        int[] snapStart;
        float[] snapTop, snapBottom, snapLeft, snapRight;
        boolean[] snapRtl;
    }

    // ------------------------------------------------------------------ IME

    // ---- keyboard edits, seen before the text itself changes ------------------------------------------------
    // The keyboard replaces a whole word (a suggestion tap, an autocorrect on space) through the input connection.
    // That call arrives before the app has even updated its text, so the animated copies of the letters of the old
    // word can be released now, instead of one or two frames after the new text is already on screen.
    private static String icComposing;
    private static final android.os.Handler ICMAIN = new android.os.Handler(Looper.getMainLooper());
    private static final Runnable ICDROP_OLD = () -> {
        try {
            long now = SystemClock.uptimeMillis();
            ArrayList<FxEntry> es = new ArrayList<>();
            for (OGlyph g : ComposeFx.OG) {
                if (!g.restored && g.entry != null && now - g.start > 50L && !es.contains(g.entry)) es.add(g.entry);
            }
            for (FxEntry e : es) dropGlyphsOf(e, now);
        } catch (Throwable ignored) { }
    };
    private static final Runnable ICDROP = new Runnable() {
        @Override public void run() {
            try { dropAllCopies(); } catch (Throwable ignored) { }
        }
    };

    static void onImeEdit(String name, CharSequence t) {
        if (name != null && name.startsWith("deleteSurrounding")) { icDeleteAt = SystemClock.uptimeMillis(); return; }
        boolean replace = false;
        String old;
        synchronized (ComposeFx.class) {
            old = icComposing;
            if ("finishComposingText".equals(name)) {
                icComposing = null;
            } else if ("setComposingText".equals(name)) {
                if (t != null) {
                    String s = t.toString();
                    if (old != null && s.length() > 0 && !(s.startsWith(old) || old.startsWith(s))) replace = true;
                    icComposing = s.length() == 0 ? null : s;
                }
            } else if ("commitText".equals(name)) {
                if (t != null) {
                    String s = t.toString();
                    int e = s.length();
                    while (e > 0 && Character.isWhitespace(s.charAt(e - 1))) e--;
                    String s2 = s.substring(0, e);
                    if (old != null && s2.length() > 0 && !(s2.startsWith(old) || old.startsWith(s2))) replace = true;
                    icComposing = null;
                }
            } else if ("replaceText".equals(name)) {
                replace = true;
                icComposing = null;
            }
        }
        if (replace) {
            if (Config.DEBUG_LOG && dbgFix < 400) {
                dbgFix++;
                Xp.log("r7fix imeReplace " + name + " old='" + old + "' new='" + t + "'");
            }
            ICMAIN.post(ICDROP);
        }
    }

    private static void dropAllCopies() {
        if (OG.isEmpty() && activeEntry == null) return;
        long now = SystemClock.uptimeMillis();
        java.util.HashSet<FxEntry> es = new java.util.HashSet<>();
        for (OGlyph g : OG) if (!g.restored && g.entry != null) es.add(g.entry);
        if (activeEntry != null) es.add(activeEntry);
        for (FxEntry e : es) dropGlyphsOf(e, now);
    }

    static void onSelection(int selStart, int selEnd) {
        selReports = true;
        if (selStart >= 0 && selEnd >= 0 && selStart != selEnd) {
            lastRangeAt = SystemClock.uptimeMillis();
            lastRangeSize = Math.abs(selEnd - selStart);
        }
        onSelection(selEnd);
    }

    static void onKeyDelete() { icDeleteAt = SystemClock.uptimeMillis(); }

    /** A tap (finger up) or the keyboard's Enter/Send action: if animated letters are alive, release them now. */
    static void onSendLike(boolean fromKeyboard) {
        if (OG.isEmpty()) return;
        if (fromKeyboard) { ICMAIN.post(SENDDROP); return; }
        SENDDROP.run();
    }

    private static final Runnable SENDDROP = () -> {
        try {
            if (ComposeFx.OG.isEmpty()) return;
            if (Config.DEBUG_LOG && ComposeFx.dbgFix < 400) { ComposeFx.dbgFix++; Xp.log("r22send released " + ComposeFx.OG.size() + " copies"); }
            dropAllCopies();
        } catch (Throwable ignored) { }
    };

    static void onSelection(int selEnd) {
        long now = SystemClock.uptimeMillis();
        int prevSel = lastSelEnd;
        lastEdit = now;
        lastSelEnd = selEnd;
        // Typing moves the caret one step. A jump, or a caret that stays put while the text changes (the
        // keyboard replaced a whole word with its suggestion), means the animated copies of the letters
        // just typed are about to sit at the wrong place: drop them now, before the next frame draws
        // the new text, otherwise the old copies stay on screen for a frame or two next to it.
        try {
            int d = selEnd - prevSel;
            if (prevSel >= 0 && d != 1 && d != -1 && !OG.isEmpty()) {
                FxEntry e = activeEntry != null ? activeEntry : current;
                if (e != null) dropGlyphsOf(e, now);
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Is this text change plausibly the user typing into it? Counters, badges and list texts that
     * change right after the keyboard was used (Facebook reaction counts, Threads counters) must not
     * be treated as typing. A real edit comes with a fresh selection report whose caret sits at the end of that text.
     */
    private static boolean edited(long now, int len, boolean firstLetter) {
        return edited(now, len, firstLetter, -1);
    }

    /** editPos: where in the text the change happened (-1 unknown); the caret may sit there instead of at the end. */
    private static boolean edited(long now, int len, boolean firstLetter, int editPos) {
        if (lastEdit == 0) {
            // This app never sent a selection report (Compose text fields in Threads, for example).
            // Real typing comes with a keyboard call and a fresh caret report within a few ms; labels
            // and badges that change on their own half a second later have neither.
            if (now - lastIme > 450) return false;
            if (anchorAt == 0) return true;
            if (now - anchorAt >= 400) return false;
            // the keyboard's own caret must be at the end of this text; a badge or counter that
            // changed while the search box (with another text length) is still focused never is
            int s = anchorSelEnd;
            if (s < 0) return true;
            if (firstLetter) return s == 1;
            return Math.abs(s - len) <= 2 || (editPos >= 0 && Math.abs(s - editPos) <= 3);
        }
        if (now - lastEdit > 450) return false;
        // typing and deleting both happen at the end of the text, so the caret sits right after the
        // last letter; counters and other texts that changed on their own never line up like that
        if (firstLetter) return lastSelEnd == len && len == 1;
        // the keyboard's caret report can lag one letter behind fast typing or deleting, and a change
        // in the middle of the text leaves the caret there instead of at the end
        if (Math.abs(lastSelEnd - len) <= 2) return true;
        return editPos >= 0 && Math.abs(lastSelEnd - editPos) <= 3;
    }

    static void onIme(Object v) {
        lastIme = SystemClock.uptimeMillis();
        if (!(v instanceof View)) return;
        String n = v.getClass().getName();
        boolean compose = n.contains("ComposeView");
        if (!compose && v instanceof android.view.ViewGroup && !(v instanceof android.widget.TextView)
                && !n.contains("WebView") && !n.contains("Flutter") && !n.contains("RecyclerView")) {
            // Apps that obfuscate their classes (for example the Claude app) hide the AndroidComposeView
            // under a name like m4.b2. A plain ViewGroup that receives keyboard input is Compose's host.
            compose = true;
        }
        if (compose) composeView = new WeakReference<>((View) v);
    }

    // ------------------------------------------------------------- Layout hooks

    /** @return true if canvas.save() was called (finish() must restore). */
    /** True when nobody has typed for a while and no effect is running, so draws can be skipped cheaply. */
    static boolean idle() {
        return !Config.COMPOSE_FX || (activeEntry == null && SystemClock.uptimeMillis() - lastIme > 30000);
    }

    static boolean prepare(Layout l, Canvas c) {
        Config.maybeReload();
        current = null;
        if (!Config.COMPOSE_FX) return false;
        CharSequence cs = l.getText();
        int len = cs.length();
        long now = SystemClock.uptimeMillis();
        // Texts over 300 letters are only handled while the keyboard is in use (a long message being typed);
        // long texts that are just shown, like message bubbles, are left alone so they cost nothing.
        if (len > 300 && (len > 20000 || now - lastIme > 3000L)) return false;
        // nobody typed lately and nothing is animating: don't touch the (many) other texts at all
        if (activeEntry == null && now - lastIme > 30000) return false;
        dbgCalls++;
        if (Config.DEBUG_LOG && (dbgCalls == 1 || dbgCalls == 30 || dbgCalls == 300)) {
            Xp.log("TypeFx[compose]: build=r41 Layout.draw seen x" + dbgCalls + " len=" + len
                    + " imeAge=" + (now - lastIme) + "ms view=" + (composeView != null));
        }
        long key = keyOf(l, c);
        float size = l.getPaint().getTextSize();
        if (!OG.isEmpty()) markRestoredByField(now, curTx, size);
        FxEntry e = (activeEntry != null && key == activeKey) ? activeEntry : MAP.get(key);
        if (e == null) {
            // The key contains the layout width, which grows with every letter once the field is wider
            // than its minimum. Same field = same x + text size + text one char longer/shorter.
            e = findContinuation(cs, curTx, size, now);
            if (e == null) e = findBulkContinuation(cs, curTx, size, now);
            if (e != null) {
                MAP.put(key, e);
                if (e == activeEntry) activeKey = key;
            } else {
                // Long single-line text that scrolls sideways moves the field's x with every letter, so
                // it looks like a new field each time. Same size, text one letter longer/shorter and a
                // long text: it is the same field, scrolling. Stop animating it and release its letters.
                FxEntry sc = findScrolling(cs, size, now);
                if (sc != null && FOLLOW_SCROLL) {
                    // same field, its content scrolled: keep animating and let refreshGlyphs() move the letters
                    if (Config.DEBUG_LOG && dbgScroll < 40) {
                        dbgScroll++;
                        Xp.log("TypeFx[compose]: follow scroll tx " + sc.tx + "->" + curTx + " len=" + len);
                    }
                    sc.tx = curTx;
                    sc.size = size;
                    MAP.put(key, sc);
                    if (sc == activeEntry) activeKey = key;
                    e = sc;
                } else if (sc != null) {
                    dropGlyphsOf(sc, now);
                    sc.tx = curTx;
                    sc.size = size;
                    sc.prev = sc.last;
                    sc.last = cs.toString();
                    sc.changedAt = now;
                    sc.lastSeen = now;
                    MAP.put(key, sc);
                    if (sc == activeEntry) activeKey = key;
                    return false;
                }
            }
        }
        long prevSeen = now;
        if (e == null) {
            // A whole word replaced by a suggestion changes the field's width, so it looks like a field we have
            // never seen: the animated copies of the letters typed just before belong to the old entry and
            // would hang over the new text until their grace time ran out. Release them right now.
            if (Config.DEBUG_LOG && dbgFix < 400 && !OG.isEmpty()) {
                dbgFix++;
                Xp.log("r7fix newEntry len=" + len + " copies=" + OG.size() + " text='" + tail(cs.toString()) + "'");
            }
            if (!OG.isEmpty()) dropGlyphsAtField(now, curTx, size);
            releaseStray(null, cs, curTx, size, now);
            if (Config.DEBUG_LOG && dbgLost < 200) {
                for (FxEntry o : MAP.values()) {
                    int ol = o.last.length();
                    if (ol > 40 && ol - len > 4 && now - o.lastSeen < 180000L) {
                        dbgLost++;
                        Xp.log("r18miss " + ol + "->" + len + " seen " + (now - o.lastSeen) + "ms ago dtx="
                                + Math.abs(o.tx - curTx) + " dsize=" + Math.abs(o.size - size)
                                + " rangeSize=" + lastRangeSize + " rangeAge=" + (lastRangeAt == 0 ? -1 : now - lastRangeAt)
                                + "ms changedAgo=" + (now - o.changedAt) + "ms selReports=" + selReports);
                        break;
                    }
                }
            }
            e = new FxEntry();
            // First letter typed into a field we have never drawn (the bar swaps to a new field when
            // focused): start from an empty text so this letter animates too.
            boolean first = len == 1 && edited(now, len, true);
            e.last = first ? "" : cs.toString();
            e.tx = curTx;
            e.size = size;
            e.lastSeen = now;
            noteGeometry(e, c);
            snapshot(e, l, cs);
            MAP.put(key, e);
            if (!first) return false;
        } else {
            prevSeen = e.lastSeen;
            // Sending a message swaps the typed field for the idle "Message..." field at the same x. That idle
            // field is an entry we already know, so nothing released the copies of the last typed letters and
            // they stayed on top of the placeholder. Copies owned by another entry that was not drawn just now,
            // at this field's x and size, belong to a field that is gone.
            releaseStray(e, cs, curTx, size, now);
            adopt(e, cs, size, now);
            if (activeEntry == e) activeKey = key;
        }
        e.lastSeen = now;
        current = e;
        final float oldTy = e.ty, oldClipT = e.clipT, oldClipB = e.clipB;
        noteGeometry(e, c);
        // field was cleared / not drawn for a moment and now holds a single new letter: that is a first letter
        if (len == 1 && e.last.length() != 0 && !sameText(e.last, cs)
                && now - prevSeen > 250 && edited(now, len, true)) {
            e.last = "";
            e.prev = "";
        }

        // A single line that is wider than its box scrolls sideways while you type. The animated letter
        // can't follow that scrolling, so it ended up doubled over its neighbours: leave those alone.
        boolean ovf = !FOLLOW_SCROLL && (!OG.isEmpty() || !sameText(e.last, cs)) && overflowing(l, c);
        if (ovf && !OG.isEmpty()) dropGlyphsOf(e, now);
        if (ovf) { lastOvfAt = now; lastOvfSize = size; }
        // While a long line scrolls sideways nothing is animated. The moment you stop, the box settles and the
        // letters erased during the scroll show up as one late delete that has no scroll offset in its position
        // (it lands over the icon at the box edge). Those late deletes are skipped.
        final boolean ovfRecent = !ovf && now - lastOvfAt < 1200L && Math.abs(lastOvfSize - size) < 0.5f;
        if ((ovf || ovfRecent) && !sameText(e.last, cs)) noteBurst(e, cs.toString(), now, size);

        if (!sameText(e.last, cs)) {
            String cur = cs.toString();
            if (Config.DEBUG_LOG && dbgChanges < 200) {
                dbgChanges++;
                Xp.log("TypeFx[compose]: text " + e.last.length() + "->" + len
                        + " imeAge=" + (now - lastIme) + "ms");
            }
            int ll = e.last.length();
            int pf = 0;                      // first position where old and new text differ
            for (int lim = Math.min(len, ll); pf < lim && cur.charAt(pf) == e.last.charAt(pf); pf++) { }
            if (Config.DEBUG_LOG && dbgFix < 400) {
                dbgFix++;
                int liveAll = 0, liveField = 0;
                for (OGlyph g : OG) {
                    if (g.restored) continue;
                    liveAll++;
                    if (Math.abs(g.tx - curTx) < 1.5f && Math.abs(g.size - size) < 0.5f) liveField++;
                }
                Xp.log("r7fix change '" + tail(e.last) + "'>'" + tail(cur) + "' pf=" + pf + " ll=" + ll + " len=" + len
                        + " copies=" + liveAll + " inField=" + liveField + " anims=" + e.anims.size()
                        + " edited=" + edited(now, len, false, pf) + " ovf=" + ovf);
            }
            // a big block cut or a whole text cleared from the selection menu: the keyboard's caret report can arrive
            // after the first draw of the shorter text, so "edited" misses it; any keyboard activity in the last
            // few seconds is enough for these. But it must have been the user: text was selected first, or the
            // keyboard sent a delete. A message being sent clears the field too, and gets no particles.
            boolean bulk = ll - len > 4 && cur.regionMatches(pf, e.last, pf + (ll - len), len - pf);
            // holding Backspace: the keyboard speeds up and removes a whole word in one step. That is still a
            // run of single deletes, so it gets the same caret-side particles as the single ones, not a block burst
            boolean held = ll - len > 4 && len > 0 && now - icDeleteAt < 800L
                    && !(lastRangeAt > e.changedAt && now - lastRangeAt < 30000L)
                    && cur.regionMatches(pf, e.last, pf + (ll - len), len - pf);
            boolean userCut = now - icDeleteAt < 800L
                    || (lastRangeAt > e.changedAt && now - lastRangeAt < 30000L && lastRangeSize >= ll - len - 2);
            // r33: after the last letter is deleted the app shows its placeholder ("Reply to Claude") in the same
            // spot. When that placeholder goes away again while Backspace is still fresh, it looked like the user had
            // cut 15 letters and a block burst sprayed over the placeholder. Remember what appeared right after the
            // field was emptied, and never treat its removal as a user delete.
            final boolean phGone = e.phText != null && e.phText.equals(e.last) && len < ll;
            if (ll == 0 && len > 3 && (now - icDeleteAt < 1500L || (lastRangeAt > e.changedAt && now - lastRangeAt < 30000L))) {
                e.phText = cur;
            } else if (!cur.equals(e.phText)) {
                e.phText = null;
            }
            if (phGone) {
                bulk = false;
                userCut = false;
                if (Config.DEBUG_LOG && dbgFix < 400) { dbgFix++; Xp.log("r33ph placeholder went away " + ll + "->" + len + ", no burst"); }
            }
            if (Config.DEBUG_LOG && ll - len > 4 && dbgR12 < 300) {
                dbgR12++;
                Xp.log("r12clear " + ll + "->" + len + " pf=" + pf + " ovf=" + ovf
                        + " edited=" + edited(now, len, false, pf) + " bulk=" + bulk + " userCut=" + userCut
                        + " range=" + lastRangeSize + "@" + (lastRangeAt == 0 ? -1 : now - lastRangeAt)
                        + "ms icDel=" + (icDeleteAt == 0 ? -1 : now - icDeleteAt) + "ms dy=" + (oldTy - curTy)
                        + " imeAge=" + (now - lastIme) + "ms");
            }
            if (ovfRecent && Config.DEBUG_LOG && dbgFix < 400) { dbgFix++; Xp.log("r28ovf skipped a late delete after scrolling " + ll + "->" + len); }
            if (!ovf && !ovfRecent && (edited(now, len, false, pf) || (bulk && userCut && now - lastIme < 5000L))
                    && !(cur.equals(e.prev) && now - e.changedAt < 120)) {
                if (len == ll + 1 && cur.regionMatches(pf + 1, e.last, pf, ll - pf)) {
                    probe(l, c, len);
                    if (!Config.COMPOSE_TYPING_ANIM) { e.prev = e.last; e.last = cur; return false; }
                    // a letter went in with letters after it (autocorrect: "were" -> "we're"): the animated copies of
                    // those later letters belong to their old positions now, drop them or they hang there doubled
                    if (Config.DEBUG_LOG && pf < ll && dbgDel < 200) {
                        dbgDel++;
                        int live = 0;
                        for (OGlyph g : OG) if (g.entry == e && !g.restored) live++;
                        Xp.log("TypeFx[compose]: middle insert at " + pf + " old='" + e.last + "' new='" + cur
                                + "' copies=" + live + " anims=" + e.anims.size());
                    }
                    dropFrom(e, pf, now);
                    Anim na = new Anim(pf, now);
                    // an Arabic ligature is one glyph: animate all of it, and drop the still-running
                    // copy of its earlier letter so the two never show on top of each other
                    int[] cluster = TextFx.clusterRange(cs, pf, l.getPaint());
                    na.runStart = cluster[0];
                    na.runEnd = cluster[1];
                    if (na.runStart < pf) dropFrom(e, na.runStart, now);
                    e.anims.add(na);
                    if (Config.COMPOSE_OVERLAY && Config.TYPING_ANIM) na.overlay = startOverlay(e, na, l, c, cs, now);
                    if (!na.overlay && Config.COMPOSE_OVERLAY && Config.TYPING_ANIM && anchorVals == null) {
                        // r40: no caret report yet (cold start). Animate this letter inside the text's own canvas and keep
                        // the screen redrawing every frame until it is done, instead of hiding it with nothing to show.
                        na.waitAnchor = true;
                        View wv = composeView != null ? composeView.get() : null;
                        if (wv != null) {
                            wv.postInvalidateOnAnimation();
                            final View wvf = wv;
                            wv.postDelayed(new Runnable() { @Override public void run() { wvf.invalidate(); } }, Config.TYPE_DURATION_MS + 100L);
                        }
                        if (Config.DEBUG_LOG) Xp.log("r40wait first letter idx=" + pf + " animates in the text canvas (no caret report yet)");
                    }
                    e.animStart = now;
                    e.drawsSince = 0;
                    debug(e, "typing detected (redrawWorks=" + e.redrawWorks + ")");
                    activeEntry = e; activeKey = key; activeUntil = now + 2500;
                } else if (bulk && userCut && !held && now - lastBulkAt > 1200L && !dupBurst(e, cur, now, size)) {
                    // a whole block of text was deleted or cut: spread a limited number of particles over where it was
                    dropFrom(e, pf, now);
                    float vt = Float.NEGATIVE_INFINITY, vb = Float.POSITIVE_INFINITY;
                    boolean moved = false;
                    if (e.geo >= 2 && e.av != null && e.avPrev != null) {
                        moved = Math.abs(e.avPrev[Matrix.MTRANS_Y] - e.av[Matrix.MTRANS_Y]) > 2f
                                || Math.abs(e.avPrev[Matrix.MTRANS_X] - e.av[Matrix.MTRANS_X]) > 2f
                                || Math.abs(e.cmPrev[Matrix.MTRANS_Y] - e.cm[Matrix.MTRANS_Y]) > 2f
                                || Math.abs(e.cmPrev[Matrix.MTRANS_X] - e.cm[Matrix.MTRANS_X]) > 2f;
                    }
                    if (moved) { vt = oldClipT; vb = oldClipB; }      // the field moved: how it looked before
                    else if (c.getClipBounds(CLIP)) { vt = CLIP.top; vb = CLIP.bottom; }
                    float[] pts = Config.DELETE_PARTICLES ? blockPoints(e, pf, ll - len, vt, vb, 0f) : null;
                    boolean ov = pts != null && Config.COMPOSE_OVERLAY && (moved
                            ? startBurst(l, c, cs, pf, ll - len, now, pts, e.avPrev, e.cmPrev)
                            : startBurst(l, c, cs, pf, ll - len, now, pts, null, null));
                    if (Config.DEBUG_LOG && dbgBurst < 300) {
                        dbgBurst++;
                        Xp.log("r13burst x" + (ll - len) + " pts=" + (pts == null ? -1 : pts.length / 2) + " overlay=" + ov
                                + " moved=" + moved + " snapLen=" + e.snapLen + "/" + ll + " lines=" + e.snapLines);
                    }
                    noteBurst(e, cur, now, size);
                    lastRangeAt = 0;          // this selection is used up
                    lastBulkAt = now;         // the field flips between its old and new layout for a few frames: one burst only
                    if (ov) { activeEntry = e; activeKey = key; activeUntil = now + 2500; }
                    if (Config.DEBUG_LOG && dbgDel < 40) {
                        dbgDel++;
                        Xp.log("TypeFx[compose]: block delete at " + pf + " (x" + (ll - len) + ") overlay=" + ov);
                    }
                } else if (len < ll && (ll - len <= 4 || held) && cur.regionMatches(pf, e.last, pf + (ll - len), len - pf)
                        && !dupBurst(e, cur, now, size)
                        && !(pf + (ll - len) < ll && !userCut)      // r39: a delete in the middle needs a real keyboard delete or a selection
                        && !(len == 0 && now - icDeleteAt >= 800L
                                && !(lastRangeAt > e.changedAt && now - lastRangeAt < 30000L))) {
                    // (a short text that goes to nothing without a delete key or a selection is a sent message: no particles)
                    dropFrom(e, pf, now);
                    boolean ov = Config.COMPOSE_OVERLAY && Config.DELETE_PARTICLES
                            && startBurst(l, c, cs, pf, Math.min(ll - len, 4), now);
                    if (!ov) { for (int k = len; k < Math.min(ll, len + 4); k++) e.bursts.add(pf); }
                    noteBurst(e, cur, now, size);
                    activeEntry = e; activeKey = key; activeUntil = now + 2500;
                    if (Config.DEBUG_LOG && dbgDel < 40) {
                        dbgDel++;
                        Xp.log("TypeFx[compose]: delete detected at " + pf + " (x" + (ll - len) + ") overlay=" + ov);
                    }
                } else {
                    if (!related(cur, e.last)) dropGlyphsOf(e, now); else dropFrom(e, pf, now);
                    if (Config.DEBUG_LOG && dbgIgn < 200) {
                        dbgIgn++;
                        Xp.log("TypeFx[compose]: change not typing/delete " + ll + "->" + len);
                    }
                }
            } else {
                if (!related(cur, e.last)) dropGlyphsOf(e, now); else dropFrom(e, pf, now);
                if (Config.DEBUG_LOG && dbgIgn < 200) {
                    dbgIgn++;
                    Xp.log("TypeFx[compose]: change ignored " + e.last.length() + "->" + len
                            + " imeAge=" + (now - lastIme) + "ms anchorAge=" + (now - anchorAt)
                            + "ms caret=" + anchorSelEnd + " lastEdit=" + (lastEdit == 0 ? -1 : now - lastEdit) + "ms");
                }
            }
            e.prev = e.last;
            e.last = cur;
            e.changedAt = now;
            snapshot(e, l, cs);
        }

        for (Iterator<Anim> it = e.anims.iterator(); it.hasNext(); ) {
            if (now - it.next().start >= Config.TYPE_DURATION_MS) it.remove();
        }
        for (Anim wa : e.anims) {
            if (!wa.waitAnchor) continue;
            if (now - wa.start >= Config.TYPE_DURATION_MS) { wa.waitAnchor = false; continue; }
            View wv = composeView != null ? composeView.get() : null;
            if (wv != null) wv.postInvalidateOnAnimation();       // r40: next frame, so the letter keeps moving
        }
        if (!OG.isEmpty()) {
            markRestored(e, now);
            refreshGlyphs(e, l, c, cs);
        }
        if (e.anims.isEmpty() && e.actFrames > 0) {
            if (Config.DEBUG_LOG && dbgStats < 40) {
                dbgStats++;
                Xp.log("TypeFx[compose]: frame stats draws=" + e.actFrames + " avgGap="
                        + (e.sumGap / e.actFrames) + "ms maxGap=" + e.maxGap + "ms");
            }
            e.actFrames = 0; e.sumGap = 0; e.maxGap = 0; e.lastDrawAt = 0;
        }
        if (e.anims.isEmpty() || !Config.TYPING_ANIM) return false;
        if (e.lastDrawAt != 0 && now - e.lastDrawAt < 400) {
            long gap = now - e.lastDrawAt;
            e.sumGap += gap;
            if (gap > e.maxGap) e.maxGap = gap;
            e.actFrames++;
        }
        e.lastDrawAt = now;

        e.drawsSince++;
        if (!e.redrawWorks && e.drawsSince >= 3 && now - e.animStart >= 30) {
            e.redrawWorks = true;
            Xp.log("TypeFx[compose]: redraw works, hiding the real glyph during the animation");
        }
        if (!e.redrawWorks) {
            // The counting above never reached 3 draws on the new Instagram, yet the video shows the
            // animated copy moving every frame, so the host does redraw. Trust the compose view.
            View cv = composeView != null ? composeView.get() : null;
            if (cv == null) return false; // can't safely hide the real char yet
            e.redrawWorks = true;
            if (Config.DEBUG_LOG) Xp.log("TypeFx[compose]: hiding the real glyph (compose view known)");
        }

        c.save();
        for (Anim a : e.anims) {
            if (!drawable(cs, a.index)) continue;
            boolean joining = TextFx.isJoining(cs, a.index);
            int s0 = clusterStart(l, cs, a.index);
            if (!a.overlay && !joining && (s0 < a.index || ligNext(l, cs, a.index))) continue;
            if (a.overlay && !hasLiveCopy(a)) continue;   // its copy is gone: show the real letter, never leave a hole
            if (joining) {
                charRect(l, cs, a.runStart, Math.min(a.runEnd, cs.length()), R);
            } else {
                charRect(l, cs, a.index, a.index + 1, R);
                if (s0 < a.index) { charRect(l, cs, s0, s0 + 1, R2); R.union(R2); }   // a ligature can't be cut in half: hide all of it
            }
            c.clipOutRect(R);
        }
        return true;
    }

    static void finish(Layout l, Canvas c, boolean saved) {
        if (saved) c.restore();
        FxEntry e = current;
        current = null;
        if (e == null) return;

        long now = SystemClock.uptimeMillis();
        CharSequence cs = l.getText();
        float dp = Resources.getSystem().getDisplayMetrics().density;
        int color = l.getPaint().getColor();
        if ((color >>> 24) == 0) color = 0xFFFFFFFF;
        boolean inCanvasAnim = false, overlayAnim = false;
        for (Anim a : e.anims) { if (a.overlay) overlayAnim = true; else inCanvasAnim = true; }
        boolean more = saved && !(overlayAnim && !inCanvasAnim);

        if (!e.bursts.isEmpty()) {
            if (Config.DELETE_PARTICLES) {
                P.set(l.getPaint());
                float w = P.measureText("n") * 0.5f;
                for (int idx : e.bursts) {
                    int i = Math.max(0, Math.min(idx, cs.length()));
                    int line = l.getLineForOffset(i);
                    float cx = l.getPrimaryHorizontal(i) + (TextFx.deletedRtl(l, cs, i) ? -w : w);
                    float cy = (l.getLineTop(line) + l.getLineBottom(line)) * 0.5f;
                    for (int k = 0; k < Config.PARTICLES_PER_CHAR; k++) {
                        Particle p = new Particle();
                        p.x = cx + (RND.nextFloat() - 0.5f) * w;
                        p.y = cy + (RND.nextFloat() - 0.5f) * dp * 6f;
                        p.vx = (RND.nextFloat() - 0.5f) * 2f * Config.PARTICLE_SPEED_DP * dp;
                        p.vy = (-RND.nextFloat() * Config.PARTICLE_SPEED_DP - 8f) * dp;
                        p.size = (Config.PARTICLE_SIZE_MIN_DP + RND.nextFloat()
                                * (Config.PARTICLE_SIZE_MAX_DP - Config.PARTICLE_SIZE_MIN_DP)) * dp;
                        p.born = now;
                        p.life = Config.PARTICLE_LIFE_MIN_MS + RND.nextInt(Math.max(1,
                                Config.PARTICLE_LIFE_MAX_MS - Config.PARTICLE_LIFE_MIN_MS));
                        e.parts.add(p);
                    }
                }
            }
            e.bursts.clear();
        }

        if (Config.TYPING_ANIM) {
            for (Anim a : e.anims) {
                boolean joining = TextFx.isJoining(cs, a.index);
                if (a.overlay || !drawable(cs, a.index) || a.runEnd > cs.length()
                        || (!joining && (clusterStart(l, cs, a.index) < a.index || ligNext(l, cs, a.index)))) continue;
                float t = Math.min(1f, (now - a.start) / (float) Config.TYPE_DURATION_MS);
                int line = l.getLineForOffset(a.runStart);
                float base = l.getLineBaseline(line);
                P.set(l.getPaint());
                float[] b = TextFx.runBounds(l, cs, a.runStart, a.runEnd, P);
                float x = b[0], w = b[1];
                boolean rtl = b[2] != 0f;
                int n = Config.TRAIL_GHOSTS;
                for (int g = n; g >= 1; g--) {
                    float tg = t - g * Config.TRAIL_STEP;
                    if (tg <= 0f) continue;
                    float am = Config.TRAIL_ALPHA * ((n - g + 1) / (float) (n + 1)) * (1f - t);
                    TextFx.glyphRun(c, P, cs, a.runStart, a.runEnd, rtl, x, base, w, b[3], tg, am, dp, color);
                }
                TextFx.glyphRun(c, P, cs, a.runStart, a.runEnd, rtl, x, base, w, b[3], t, 1f, dp, color);
                more = true;
            }
        }

        if (!e.parts.isEmpty()) {
            float g = Config.PARTICLE_GRAVITY_DP * dp;
            P.reset();
            P.setAntiAlias(true);
            for (Iterator<Particle> it = e.parts.iterator(); it.hasNext(); ) {
                Particle pt = it.next();
                float age = now - pt.born;
                if (age >= pt.life) { it.remove(); continue; }
                float s = age / 1000f;
                float f = 1f - age / pt.life;
                P.setColor(color);
                P.setAlpha((int) ((color >>> 24) * f * 0.9f));
                FxShapes.draw(c, P, pt.x + pt.vx * s, pt.y + pt.vy * s + 0.5f * g * s * s,
                        pt.size * (0.5f + 0.5f * f), pt.vx, pt.vy + g * s, pt);
                more = true;
            }
        }

        if (!more && activeEntry == e && now > activeUntil) activeEntry = null;
        if (more) {
            final View v = composeView != null ? composeView.get() : null;
            if (v != null) {
                v.postInvalidateOnAnimation();
                if (saved && !e.restorePending) {
                    // safety: one more redraw after the animation so the hidden glyph always comes back
                    e.restorePending = true;
                    final FxEntry fe = e;
                    v.postDelayed(new Runnable() {
                        @Override public void run() { fe.restorePending = false; v.invalidate(); }
                    }, Config.TYPE_DURATION_MS + 120L);
                }
            }
        }
    }

    // ------------------------------------------------------------ overlay layer
    //
    // Compose only re-records its text a few times a second, so an animation drawn inside the text
    // can't be smooth. Instead the animated letter is drawn in a ViewOverlay on top of the window
    // (its own 60 fps clock) while Compose only has to hide the real letter once and bring it back.

    /** Debug: draw a thin red box around where the overlay thinks the letter is. */
    private static final boolean OVERLAY_DEBUG = false;

    /**
     * A single line that is wider than its box scrolls sideways while you type. true: keep animating and
     * move the animated letters with the scrolling text. false: pause the animation once the text scrolls
     * (the behaviour before this switch existed). If the letters ever look doubled at the right end of a
     * long text, set this to false.
     */
    private static final boolean FOLLOW_SCROLL = false;
    private static long lastOvfAt;
    private static float lastOvfSize;
    private static int dbgScroll;

    private static volatile float[] anchorVals;
    private static volatile long anchorAt;

    /** Called with every CursorAnchorInfo the app sends to the keyboard: matrix = field -> screen. */
    private static volatile int anchorSelEnd = -1;
    private static volatile float anchorCaretH, anchorCaretBottom, anchorCaretTop;
    private static volatile boolean anchorCaretOk;

    static void onAnchor(CursorAnchorInfo info) {
        try {
            float[] v = new float[9];
            info.getMatrix().getValues(v);
            float h = info.getInsertionMarkerHorizontal();
            float bt = info.getInsertionMarkerBottom();
            anchorCaretH = h;
            anchorCaretBottom = bt;
            anchorCaretTop = info.getInsertionMarkerTop();
            anchorCaretOk = !Float.isNaN(h) && !Float.isNaN(bt);
            anchorVals = v;
            anchorAt = SystemClock.uptimeMillis();
            anchorSelEnd = info.getSelectionEnd();
            if (anchorSelEnd == 0 && !OG.isEmpty()) ICMAIN.post(ICDROP_OLD);     // the field was emptied: drop the old copies now
            int as = info.getSelectionStart();
            if (as >= 0 && anchorSelEnd >= 0) {
                selReports = true;
                if (as != anchorSelEnd) {
                    lastRangeAt = anchorAt;
                    lastRangeSize = Math.abs(anchorSelEnd - as);
                }
            }
        } catch (Throwable ignored) { }
    }

    private static final float[] CAL = new float[2];
    private static final float[] CPT = new float[2];
    private static final float[] CPT2 = new float[2];
    private static int dbgCalib;

    /**
     * Where the keyboard says the caret is (field space, from the newest anchor) against where our layout
     * and canvas matrix put it. The difference is whatever the scrolling of a tall or long field adds on top
     * of the canvas matrix. Result in CAL (field space px). False: keep the old placement.
     */
    private static volatile float lastCalK, lastCalSize;   // K = correction + canvas scroll, stays steady while the box scrolls
    private static final float[] CV = new float[9];

    private static float tyOf(Matrix m) {
        m.getValues(CV);
        return CV[Matrix.MTRANS_Y];
    }
    private static volatile long lastCalAt;

    /** Best guess for the scroll offset while no matching keyboard report has arrived yet. */
    /**
     * r36: some Compose fields use a line height taller than the font's own (the Claude search bar: caret box 60 px,
     * text line 53 px). The keyboard reports the caret box, and lining the text's bottom up with the caret's bottom
     * put the animated letter about 2 px too low (measured: 4 px extra at the bottom, 3.5 px of error). Centre the text
     * line in the caret box instead (half of the extra height), which is what measuring the frames gave. Fields where the caret box is the text line (the chat box) get 0.
     */
    private static final float LINE_EXTRA_FIX = 0.55f;  // 0.5 = line box centred in the caret box; 0.55 is the in-between pick

    private static float extraFix(float caretTop, float caretBottom, float lineH) {
        if (Float.isNaN(caretTop) || Float.isNaN(caretBottom)) return 0f;
        float extra = (caretBottom - caretTop) - lineH;
        return extra >= 3f ? -LINE_EXTRA_FIX * extra : 0f;
    }

    private static float estimateDy(Layout l, long now, float canvasTy) {
        // the correction cancels the box's scroll, so it follows the scroll as it changes
        float k = (now - lastCalAt < 6000L && Math.abs(lastCalSize - l.getPaint().getTextSize()) < 0.5f) ? lastCalK : 0f;
        return k - canvasTy;
    }

    /** Layout position of the caret at offset `off` (x, bottom of its line), for refining the overlay later. */
    private static void capPoint(Layout l, int len, int off, float[] out) {
        int o = Math.max(0, Math.min(off, len));
        out[0] = l.getPrimaryHorizontal(o);
        out[1] = l.getLineBottom(l.getLineForOffset(o));
    }

    private static boolean calibrate(Layout l, CharSequence cs, Matrix m, int expect, long since) {
        try {
            long now = SystemClock.uptimeMillis();
            if (!anchorCaretOk || now - anchorAt > 400L) return false;
            int off = anchorSelEnd;
            if (off < 0 || off > cs.length()) return false;
            // the keyboard's report lags a letter behind the text: only use it when its caret is the one we expect
            if (expect >= 0 ? off != expect : off != cs.length()) return false;
            // a report made before the text last changed describes the old layout (before a line wrapped,
            // for example), even when its caret number happens to match
            if (anchorAt < since - 30L) return false;
            int line = l.getLineForOffset(off);
            CPT[0] = l.getPrimaryHorizontal(off);
            CPT[1] = l.getLineBottom(line);
            m.mapPoints(CPT);
            float dx = anchorCaretH - CPT[0];
            float dy = anchorCaretBottom - CPT[1];
            dy += extraFix(anchorCaretTop, anchorCaretBottom, l.getLineBottom(line) - l.getLineTop(line));
            float size = l.getPaint().getTextSize();
            if (Math.abs(dx) > l.getWidth() + size || Math.abs(dy) > l.getHeight() + size) return false;
            CAL[0] = dx;
            CAL[1] = dy;
            if (Config.DEBUG_LOG && dbgR34 < 60) {
                dbgR34++;
                float[] tp = new float[] { l.getPrimaryHorizontal(off), l.getLineTop(line) };
                m.mapPoints(tp);
                Xp.log("r34cal size=" + size + " caret top/bottom=" + anchorCaretTop + "/" + anchorCaretBottom
                        + " line top/bottom=" + tp[1] + "/" + CPT[1] + " caretH=" + (anchorCaretBottom - anchorCaretTop)
                        + " lineH=" + (CPT[1] - tp[1]) + " dy=" + dy + " lines=" + l.getLineCount());
            }
            lastCalK = dy + tyOf(m);
            lastCalSize = size;
            lastCalAt = now;
            if (Config.DEBUG_LOG && dbgCalib < 70 && (dbgCalib < 8 || Math.abs(dx) > 2f || Math.abs(dy) > 2f)) {
                dbgCalib++;
                Xp.log("TypeFx[calib]: dx=" + dx + " dy=" + dy + " off=" + off + " len=" + cs.length()
                        + " lines=" + l.getLineCount() + " caretH=" + anchorCaretH + " caretBottom=" + anchorCaretBottom
                        + " lineBottom=" + l.getLineBottom(line) + " mapped=" + CPT[0] + "," + CPT[1]
                        + " layoutH=" + l.getHeight() + " anchorAge=" + (now - anchorAt) + "ms");
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static final class OGlyph {
        FxEntry entry; Anim anim;
        String ch; Paint paint;
        // the word around the letter, so it can be drawn in its joined form; the animated range
        // inside it is [runOff, runOff + runLen). Refreshed as typing changes the word.
        String ctx; int runOff, runLen; boolean rtl;
        float x, base, w, wordLeft, dp; int color;
        long start, created, restoredAt; boolean restored;
        float tx, size, ax, nw, nh, cdx, cdy;
        int expect; float capx, capy, lineH; boolean refined; long calSince;
        final RectF clip = new RectF(); boolean hasClip;
        final float[] cm = new float[9];
        final RectF local = new RectF();
        final float[] vals = new float[9];
        final RectF sr = new RectF();
        long badSince;
        char[] pre; float[] preOff, preW; OGlyph[] preRef;   // letters of a ligature that sit before this one
    }

    /**
     * r30: how long an animated copy may stay on top of the real letter after the real letter is back.
     * It used to be 80 ms (about 5 frames at 60 fps), which showed the letter twice, a bit offset, so it looked
     * bold. Compose records the real letter in the very draw that restores it, so a couple of frames is enough.
     */
    private static final long GRACE_MS = 34L;
    private static int dbgR30, dbgR34, dbgR35;

    private static final ArrayList<OGlyph> OG = new ArrayList<>();
    private static OverlayDrawable overlay;
    private static ViewGroup overlayHost, wantHost;
    private static boolean frameQueued;
    private static int dbgOverlay;
    private static final Matrix OM = new Matrix();
    private static final Matrix CM2 = new Matrix();
    private static final Matrix TM = new Matrix();
    private static final Paint BP = new Paint(Paint.ANTI_ALIAS_FLAG);

    /**
     * field -> screen with the LATEST keyboard anchor, so the overlay follows a field that is still
     * moving (the message bar grows by a line when the text wraps). Falls back to the matrix from
     * when the effect started if the newest anchor belongs to a different field.
     */
    private static void liveMatrix(float[] cm, float ax, float[] frozen, float cdx, float cdy, Matrix out) {
        float[] av = anchorVals;
        if (av != null && Math.abs(av[Matrix.MTRANS_X] - ax) < 4f) {
            out.setValues(av);
            out.preTranslate(cdx, cdy);
            CM2.setValues(cm);
            out.preConcat(CM2);
        } else {
            out.setValues(frozen);
        }
    }

    private static final class OBurst {
        final ArrayList<Particle> parts = new ArrayList<>();
        final float[] cm = new float[9], vals = new float[9];
        float ax, dp, cdx, cdy; int color, maxLife; long start;
        int expect; float capx, capy; boolean refined, frozen;
        final RectF local = new RectF(), sr = new RectF();
    }

    private static final ArrayList<OBurst> OB = new ArrayList<>();
    private static int dbgDel, dbgIgn;

    private static ViewGroup overlayRoot(long now) {
        if (Looper.myLooper() != Looper.getMainLooper()) return null;
        float[] av = anchorVals;
        if (av == null || now - anchorAt > 30000) return null;
        View cv = composeView != null ? composeView.get() : null;
        if (cv == null) return null;
        View rv = cv.getRootView();
        return rv instanceof ViewGroup ? (ViewGroup) rv : null;
    }

    /** Deletion particles in the overlay: 60 fps, not clipped by the text box, no Compose redraws needed. */
    private static boolean startBurst(Layout l, Canvas c, CharSequence cs, int idx, int count, long now) {
        return startBurst(l, c, cs, idx, count, now, null, null, null);
    }

    /** Remember the line geometry of the text on screen (cheap, once per text change). */
    private static void noteGeometry(FxEntry e, Canvas c) {
        e.ty = curTy;
        System.arraycopy(e.cm, 0, e.cmPrev, 0, 9);
        System.arraycopy(V, 0, e.cm, 0, 9);
        e.avPrev = e.av;
        e.av = anchorVals;
        e.geo++;
        if (c.getClipBounds(CLIP)) { e.clipT = CLIP.top; e.clipB = CLIP.bottom; }
        else { e.clipT = Float.NEGATIVE_INFINITY; e.clipB = Float.POSITIVE_INFINITY; }
    }

    private static void snapshot(FxEntry e, Layout l, CharSequence cs) {
        try {
            int n = l.getLineCount();
            if (n <= 0 || n > 600) { e.snapLen = -1; return; }
            if (e.snapStart == null || e.snapStart.length < n) {
                e.snapStart = new int[n]; e.snapTop = new float[n]; e.snapBottom = new float[n];
                e.snapLeft = new float[n]; e.snapRight = new float[n]; e.snapRtl = new boolean[n];
            }
            for (int i = 0; i < n; i++) {
                e.snapStart[i] = l.getLineStart(i);
                e.snapTop[i] = l.getLineTop(i);
                e.snapBottom[i] = l.getLineBottom(i);
                e.snapLeft[i] = l.getLineLeft(i);
                e.snapRight[i] = l.getLineRight(i);
                e.snapRtl[i] = l.getParagraphDirection(i) == Layout.DIR_RIGHT_TO_LEFT;
            }
            e.snapLines = n;
            e.snapLen = cs.length();
        } catch (Throwable t) { e.snapLen = -1; }
    }

    /** Points (x, y pairs, field coordinates) spread over the VISIBLE part of the old letters [from, from+count). */
    private static float[] blockPoints(FxEntry e, int from, int count, float visTop, float visBottom, float dy) {
        if (e.snapLen != e.last.length() || e.snapLines <= 0) return null;
        int to = Math.min(e.snapLen, from + count);
        int first = 0;
        while (first + 1 < e.snapLines && e.snapStart[first + 1] <= from) first++;
        int last = first;
        while (last + 1 < e.snapLines && e.snapStart[last + 1] < to) last++;
        while (first <= last && e.snapBottom[first] < visTop) first++;
        while (last >= first && e.snapTop[last] > visBottom) last--;
        if (last < first) return null;
        int lines = last - first + 1;
        int perLine = Math.max(1, Math.min(8, Config.BLOCK_SITES / lines));
        ArrayList<Float> pts = new ArrayList<>();
        for (int line = first; line <= last && pts.size() < Config.BLOCK_SITES * 2; line++) {
            int s0 = Math.max(from, e.snapStart[line]);
            int s1 = Math.min(to, line + 1 < e.snapLines ? e.snapStart[line + 1] : e.snapLen);
            if (s1 <= s0) continue;
            int n = Math.min(s1 - s0, perLine);
            float y = (e.snapTop[line] + e.snapBottom[line]) * 0.5f;
            int ls = e.snapStart[line];
            int le = line + 1 < e.snapLines ? e.snapStart[line + 1] : e.snapLen;
            for (int k = 0; k < n; k++) {
                int idx = s0 + (int) ((long) k * (s1 - s0) / n);
                float f = (idx - ls) / (float) Math.max(1, le - ls);
                if (e.snapRtl != null && line < e.snapRtl.length && e.snapRtl[line]) f = 1f - f;
                pts.add(e.snapLeft[line] + (e.snapRight[line] - e.snapLeft[line]) * f);
                pts.add(y + dy);
            }
        }
        if (pts.isEmpty()) return null;
        float[] out = new float[pts.size()];
        for (int i = 0; i < out.length; i++) out[i] = pts.get(i);
        return out;
    }

    /**
     * avOld/cmOld: where the text was drawn before the field moved (a long message that shrinks back to one line
     * jumps the whole box). The particles are pinned there instead of following the field to its new place.
     */
    private static boolean startBurst(Layout l, Canvas c, CharSequence cs, int idx, int count, long now, float[] pts,
                                      float[] avOld, float[] cmOld) {
        try {
            ViewGroup root = overlayRoot(now);
            if (root == null) return false;
            float[] av = anchorVals;
            OBurst b = new OBurst();
            b.start = now;
            b.dp = Resources.getSystem().getDisplayMetrics().density;
            b.color = l.getPaint().getColor();
            if ((b.color >>> 24) == 0) b.color = 0xFFFFFFFF;
            P.set(l.getPaint());
            float w = P.measureText("n") * 0.5f;
            int i = Math.max(0, Math.min(idx, cs.length()));
            int line = l.getLineForOffset(i);
            float dir = TextFx.deletedRtl(l, cs, i) ? -1f : 1f;   // deleted letters extend away from the caret
            float cx = l.getPrimaryHorizontal(i) + dir * w;
            float cy = (l.getLineTop(line) + l.getLineBottom(line)) * 0.5f;
            int sites = pts != null ? pts.length / 2 : count;
            int per = pts != null ? Math.max(2, Math.min(Config.PARTICLES_PER_CHAR, Config.BLOCK_PARTICLES / Math.max(1, sites)))
                    : Config.PARTICLES_PER_CHAR;
            float minX = cx, maxX = cx, minY = cy, maxY = cy;
            for (int k = 0; k < sites; k++) {
                for (int n = 0; n < per; n++) {
                    Particle p = new Particle();
                    p.x = (pts != null ? pts[2 * k] : cx + dir * k * w * 2f) + (RND.nextFloat() - 0.5f) * w;
                    p.y = (pts != null ? pts[2 * k + 1] : cy) + (RND.nextFloat() - 0.5f) * b.dp * 6f;
                    if (p.x < minX) minX = p.x;
                    if (p.x > maxX) maxX = p.x;
                    if (p.y < minY) minY = p.y;
                    if (p.y > maxY) maxY = p.y;
                    p.vx = (RND.nextFloat() - 0.5f) * 2f * Config.PARTICLE_SPEED_DP * b.dp;
                    p.vy = (-RND.nextFloat() * Config.PARTICLE_SPEED_DP - 8f) * b.dp;
                    p.size = (Config.PARTICLE_SIZE_MIN_DP + RND.nextFloat()
                            * (Config.PARTICLE_SIZE_MAX_DP - Config.PARTICLE_SIZE_MIN_DP)) * b.dp;
                    p.born = now;
                    p.life = Config.PARTICLE_LIFE_MIN_MS + RND.nextInt(Math.max(1,
                            Config.PARTICLE_LIFE_MAX_MS - Config.PARTICLE_LIFE_MIN_MS));
                    if (p.life > b.maxLife) b.maxLife = p.life;
                    b.parts.add(p);
                }
            }
            Matrix total = new Matrix();
            if (avOld != null && cmOld != null) {
                System.arraycopy(cmOld, 0, b.cm, 0, 9);
                M.setValues(cmOld);
                b.expect = i;
                // the typed letters sit where the keyboard says the caret is, not where the canvas matrix alone puts
                // them; the same correction applies to the text that is being removed
                float k = (now - lastCalAt < 20000L && Math.abs(lastCalSize - l.getPaint().getTextSize()) < 0.5f)
                        ? lastCalK : Float.NaN;
                b.cdx = 0f;
                b.cdy = Float.isNaN(k) ? 0f : k - cmOld[Matrix.MTRANS_Y];
                b.refined = true;
                b.frozen = true;
                if (Config.DEBUG_LOG && dbgFrozen < 200) {
                    dbgFrozen++;
                    Xp.log("r16frozen cdy=" + b.cdy + " k=" + k + " cmOldTy=" + cmOld[Matrix.MTRANS_Y]
                            + " avOldTy=" + avOld[Matrix.MTRANS_Y] + " avNowTy=" + (av == null ? -1f : av[Matrix.MTRANS_Y]));
                }
                av = avOld;
                total.setValues(av);
                total.preTranslate(b.cdx, b.cdy);
                total.preConcat(M);
            } else {
                c.getMatrix(M);
                M.getValues(b.cm);
                b.expect = i;
                capPoint(l, cs.length(), i, CPT2);
                b.capx = CPT2[0]; b.capy = CPT2[1];
                if (calibrate(l, cs, M, i, now)) { b.cdx = CAL[0]; b.cdy = CAL[1]; b.refined = true; }
                else { b.cdx = 0f; b.cdy = estimateDy(l, now, tyOf(M)); }
                total.setValues(av);
                total.preTranslate(b.cdx, b.cdy);
                total.preConcat(M);
            }
            total.getValues(b.vals);
            b.ax = av[Matrix.MTRANS_X];
            float r = 110f * b.dp;
            if (pts != null) b.local.set(minX - r, minY - r, maxX + r, maxY + r);
            else if (dir < 0f) b.local.set(cx - r - count * w * 2f, cy - r, cx + r, cy + r);
            else b.local.set(cx - r, cy - r, cx + r + count * w * 2f, cy + r);
            b.sr.set(b.local);
            total.mapRect(b.sr);
            OB.add(b);
            wantHost = root;
            queueFrame(0);
            return true;
        } catch (Throwable t) {
            Xp.log("TypeFx[overlay]: burst failed " + t);
            return false;
        }
    }
    private static final Paint DP = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static final Choreographer.FrameCallback FRAME = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) { frameQueued = false; tickOverlay(); }
    };

    /**
     * Redraw the overlay on the very next frame. A letter copy that is at rest is only refreshed by a slow tick
     * (every 50 ms), so a copy that was just dropped stayed on screen for a few frames after the real text
     * had already moved (the doubled "s" in "doesn't").
     */
    private static void kickOverlay() {
        try {
            OverlayDrawable od = overlay;
            if (od != null) od.invalidateSelf();
            if (frameQueued) {
                Choreographer.getInstance().removeFrameCallback(FRAME);
                frameQueued = false;
            }
            queueFrame(0);
        } catch (Throwable ignored) { }
    }

    private static void queueFrame(long delayMs) {
        if (frameQueued) return;
        frameQueued = true;
        if (delayMs <= 0) Choreographer.getInstance().postFrameCallback(FRAME);
        else Choreographer.getInstance().postFrameCallbackDelayed(FRAME, delayMs);
    }

    // r41: right after the app starts the keyboard has not sent its first caret report yet (it takes about 170 ms), so
    // the first letter has nowhere to be placed. Remember where each field sat the last time the keyboard told us,
    // and use that for the first letter only. Set to false to go back to r40 behaviour.
    private static final boolean COLD_START_GUESS = true;
    private static final Map<String, float[]> GUESS = new LinkedHashMap<String, float[]>();
    private static SharedPreferences guessPrefs;
    private static long lastGuessSave;

    private static String guessKey(View cv, Canvas c, Layout l) {
        return cv.getContext().getPackageName() + "|" + c.getWidth() + "x" + c.getHeight() + "|"
                + Math.round(l.getPaint().getTextSize() * 10f);
    }

    private static SharedPreferences prefsOf(View cv) {
        if (guessPrefs == null) {
            try { guessPrefs = cv.getContext().getSharedPreferences("typefx_cold_guess", Context.MODE_PRIVATE); }
            catch (Throwable ignored) { }
        }
        return guessPrefs;
    }

    private static float[] guessFor(View cv, String key) {
        float[] g = GUESS.get(key);
        if (g != null) return g;
        try {
            SharedPreferences p = prefsOf(cv);
            String sv = p != null ? p.getString(key, null) : null;
            if (sv == null) return null;
            String[] parts = sv.split(",");
            if (parts.length != 9) return null;
            float[] v = new float[9];
            for (int i = 0; i < 9; i++) v[i] = Float.parseFloat(parts[i]);
            GUESS.put(key, v);
            return v;
        } catch (Throwable t) { return null; }
    }

    private static void rememberGuess(View cv, String key, float[] av, long now) {
        try {
            float[] old = GUESS.get(key);
            boolean same = old != null && Math.abs(old[Matrix.MTRANS_X] - av[Matrix.MTRANS_X]) < 0.5f
                    && Math.abs(old[Matrix.MTRANS_Y] - av[Matrix.MTRANS_Y]) < 0.5f;
            if (same) return;
            if (GUESS.size() > 40) GUESS.clear();
            GUESS.put(key, av.clone());
            if (now - lastGuessSave < 3000L) return;       // write to disk at most every few seconds
            lastGuessSave = now;
            SharedPreferences p = prefsOf(cv);
            if (p == null) return;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 9; i++) { if (i > 0) sb.append(','); sb.append(av[i]); }
            p.edit().putString(key, sb.toString()).apply();
        } catch (Throwable ignored) { }
    }

    private static boolean startOverlay(FxEntry e, Anim a, Layout l, Canvas c, CharSequence cs, long now) {
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) return false;
            View cv = composeView != null ? composeView.get() : null;
            if (cv == null) return false;
            float[] av = anchorVals;
            final String gkey = COLD_START_GUESS ? guessKey(cv, c, l) : null;
            boolean guessed = false;
            if (av == null || now - anchorAt > 30000) {
                av = gkey != null ? guessFor(cv, gkey) : null;
                if (av == null) return false;
                guessed = true;
            } else if (gkey != null) {
                rememberGuess(cv, gkey, av, now);
            }
            View rv = cv.getRootView();
            if (!(rv instanceof ViewGroup)) return false;
            if (!drawable(cs, a.index) || ligNext(l, cs, a.index)) return false;

            Matrix am = new Matrix();
            am.setValues(av);
            c.getMatrix(M);
            OGlyph g = new OGlyph();
            g.expect = a.index + 1;
            capPoint(l, cs.length(), a.index, CPT2);
            g.capx = CPT2[0]; g.capy = CPT2[1];
            g.lineH = l.getLineBottom(l.getLineForOffset(a.index)) - l.getLineTop(l.getLineForOffset(a.index));
            g.calSince = now;
            if (calibrate(l, cs, M, g.expect, now)) { g.cdx = 0f; g.cdy = CAL[1]; g.refined = true; }
            else { g.cdx = 0f; g.cdy = estimateDy(l, now, tyOf(M)); }
            Matrix total = new Matrix(am);
            total.preTranslate(g.cdx, g.cdy);
            total.preConcat(M);

            g.entry = e; g.anim = a; g.start = now; g.created = now;
            g.tx = curTx; g.size = l.getPaint().getTextSize();
            g.ch = String.valueOf(cs.charAt(a.index));
            int line = l.getLineForOffset(a.runStart);
            g.base = l.getLineBaseline(line);
            g.paint = new Paint(l.getPaint());
            g.paint.setAntiAlias(true);
            float[] b = TextFx.runBounds(l, cs, a.runStart, a.runEnd, g.paint);
            g.x = b[0];
            g.w = b[1];
            g.wordLeft = b[3];
            g.rtl = b[2] != 0f;
            int ctxS = TextFx.contextStart(cs, a.runStart);
            int ctxE = TextFx.contextEnd(cs, a.runEnd);
            g.ctx = cs.subSequence(ctxS, ctxE).toString();
            g.runOff = a.runStart - ctxS;
            g.runLen = a.runEnd - a.runStart;
            int s0 = clusterStart(l, cs, a.index);
            if (s0 < a.index) {
                g.x = glyphX(l, cs, a.index, g.paint);   // inside a Latin ligature, anchor to its right edge
                // "fi" / "ff" / "ffi": the real text is one glyph. Hide all of it and animate only the new letter,
                // the letters before it stay put (they keep their own animation if it is still running)
                int n = a.index - s0;
                g.pre = new char[n]; g.preOff = new float[n]; g.preW = new float[n]; g.preRef = new OGlyph[n];
                float px = 0f;
                for (int k = n - 1; k >= 0; k--) {
                    char pc = cs.charAt(s0 + k);
                    float pw = g.paint.measureText(String.valueOf(pc));
                    px -= pw;
                    g.pre[k] = pc; g.preW[k] = pw; g.preOff[k] = px;
                    for (OGlyph o : OG) if (o.entry == e && !o.restored && o.anim.index == s0 + k) g.preRef[k] = o;
                }
            }
            g.dp = Resources.getSystem().getDisplayMetrics().density;
            g.color = l.getPaint().getColor();
            if ((g.color >>> 24) == 0) g.color = 0xFFFFFFFF;
            total.getValues(g.vals);
            M.getValues(g.cm);
            g.nw = c.getWidth();
            g.nh = c.getHeight();
            if (c.getClipBounds(CLIP)) { g.clip.set(CLIP); g.hasClip = true; }
            g.ax = av[Matrix.MTRANS_X];
            float size = g.paint.getTextSize();
            g.local.set(g.x - g.w * 3f, g.base - size * 2.2f, g.x + g.w * 3f, g.base + size * 0.9f);
            g.sr.set(g.local);
            total.mapRect(g.sr);

            holdUntilVisible(g, now);
            OG.add(g);
            wantHost = (ViewGroup) rv;
            queueFrame(0);

            final View vv = cv;
            Runnable inval = new Runnable() { @Override public void run() { vv.invalidate(); } };
            vv.postDelayed(inval, Config.TYPE_DURATION_MS + 100L);
            vv.postDelayed(inval, Config.TYPE_DURATION_MS + 500L);

            if (Config.DEBUG_LOG && dbgOverlay < 6) {
                dbgOverlay++;
                Xp.log("TypeFx[overlay]: start idx=" + a.index + " ch=" + g.ch + " x=" + g.x + " base=" + g.base
                        + " screenRect=" + g.sr + " anchorTy=" + av[Matrix.MTRANS_Y] + " anchorAge=" + (now - anchorAt) + "ms"
                        + (guessed ? " r41guess=remembered position" : ""));
            }
            return true;
        } catch (Throwable t) {
            Xp.log("TypeFx[overlay]: start failed " + t);
            return false;
        }
    }

    /**
     * The text box scrolls a little behind the caret, so a freshly typed letter can be laid out past the
     * right edge of the box for the first fraction of a second, where nothing is visible. Start its
     * animation (and keep the real letter hidden) only once it has come into view, otherwise the whole
     * animation plays unseen and the letter just pops in.
     */
    private static void holdUntilVisible(OGlyph g, long now) {
        if (!FOLLOW_SCROLL || !g.hasClip || g.restored) return;
        if (now - g.created > 900L) return;
        // RTL text scrolls the other way: the new letter can start past the left edge instead
        if (g.rtl ? g.x + g.w * 0.5f < g.clip.left : g.x + g.w * 0.5f > g.clip.right) {
            g.start = now;
            g.anim.start = now;
        }
    }

    /**
     * Word wrap moves letters that were typed a moment ago to the next line. Follow the real layout
     * on every redraw, otherwise the animated copy is left behind at its old spot.
     */
    private static void refreshGlyphs(FxEntry e, Layout l, Canvas c, CharSequence cs) {
        boolean got = false;
        // Copies that belong to another entry of this same field (the keyboard replaced a whole word, so the
        // field looked new): nobody else checks them, so a copy whose letter is no longer there hung on screen.
        boolean released = false;
        for (OGlyph g : OG) {
            if (g.entry == e || g.restored) continue;
            if (Math.abs(g.tx - curTx) >= 1.5f || Math.abs(g.size - l.getPaint().getTextSize()) >= 0.5f) continue;
            int i = g.anim.index;
            if (i >= cs.length() || cs.charAt(i) != g.ch.charAt(0)) {
                g.restored = true; g.restoredAt = SystemClock.uptimeMillis() - 100L;
                released = true;
            }
        }
        if (released) kickOverlay();
        for (OGlyph g : OG) {
            if (g.entry != e || g.restored) continue;
            int i = g.anim.index;
            if (i >= cs.length() || cs.charAt(i) != g.ch.charAt(0)) {
                // the letter this copy belongs to is gone (erased between two draws): if it stays gone for a
                // moment, drop the copy, or it hangs in the air at its old spot
                long t = SystemClock.uptimeMillis();
                if (g.badSince == 0) g.badSince = t;
                else if (t - g.badSince > 30L) {
                    g.restored = true; g.restoredAt = t - 100L;
                    e.anims.remove(g.anim);
                }
                continue;
            }
            g.badSince = 0;
            if (!got) { c.getMatrix(M); got = true; }
            int line = l.getLineForOffset(g.anim.runStart);
            float oldBase = g.base, oldTy = g.cm[Matrix.MTRANS_Y];
            if (g.anim.runEnd <= cs.length()) {
                // follow the real layout, and reshape with the current word: an Arabic letter's
                // form changes as the next letter is typed (isolated -> initial -> medial)
                float[] b = TextFx.runBounds(l, cs, g.anim.runStart, g.anim.runEnd, g.paint);
                g.x = b[0];
                g.w = b[1];
                g.wordLeft = b[3];
                g.rtl = b[2] != 0f;
                int ctxS = TextFx.contextStart(cs, g.anim.runStart);
                int ctxE = TextFx.contextEnd(cs, g.anim.runEnd);
                g.ctx = cs.subSequence(ctxS, ctxE).toString();
                g.runOff = g.anim.runStart - ctxS;
                g.runLen = g.anim.runEnd - g.anim.runStart;
                if (g.pre != null) g.x = glyphX(l, cs, i, g.paint);   // Latin ligature anchor, as at start
            }
            g.base = l.getLineBaseline(line);
            M.getValues(g.cm);
            g.cdy -= g.cm[Matrix.MTRANS_Y] - oldTy;      // keep cancelling the box's scroll as it changes
            if (Math.abs(g.base - oldBase) > 1f || Math.abs(g.cm[Matrix.MTRANS_Y] - oldTy) > 1f) {
                // the letter moved to another line or the box moved: earlier keyboard reports no longer fit
                g.refined = false;
                g.calSince = SystemClock.uptimeMillis();
            }
            if (c.getClipBounds(CLIP)) { g.clip.set(CLIP); g.hasClip = true; }
            holdUntilVisible(g, SystemClock.uptimeMillis());
            capPoint(l, cs.length(), i, CPT2);
            g.capx = CPT2[0]; g.capy = CPT2[1];
            if (calibrate(l, cs, M, g.expect, Math.max(e.changedAt, g.calSince))) { g.cdx = 0f; g.cdy = CAL[1]; g.refined = true; }
            if (FOLLOW_SCROLL) {
                g.tx = curTx;
                // the field moved (scrolled): rebuild the field->screen matrix from the newest keyboard anchor
                float[] av = anchorVals;
                if (av != null && SystemClock.uptimeMillis() - anchorAt < 600L) {
                    TM.setValues(av);
                    TM.preTranslate(g.cdx, g.cdy);
                    TM.preConcat(M);
                    TM.getValues(g.vals);
                    g.ax = av[Matrix.MTRANS_X];
                }
            }
            g.nw = c.getWidth();
            g.nh = c.getHeight();
            float size = g.paint.getTextSize();
            g.local.set(g.x - g.w * 3f, g.base - size * 2.2f, g.x + g.w * 3f, g.base + size * 0.9f);
        }
    }

    /** A Layout.draw of this field without clipping out the glyph means the real letter is back. */
    private static void markRestored(FxEntry e, long now) {
        for (OGlyph g : OG) {
            if (g.entry != e || g.restored) continue;
            boolean still = false;
            for (Anim a : e.anims) { if (a == g.anim) { still = true; break; } }
            if (!still) { g.restored = true; g.restoredAt = now; }
        }
    }

    /**
     * The field's text changed in a way we can't follow (long single-line text that switches to a
     * shortened "abc...xyz" form, or a screen that rebuilt the field). Glyphs we still hold for it
     * would stay on screen at their old position, so release them.
     */
    /** One text is the other one with letters added or removed at the end (typing, batches, deletes). */
    private static boolean related(String a, String b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    private static final android.graphics.Rect CLIP = new android.graphics.Rect();

    /** True when the text is wider than the visible box, i.e. the field scrolls sideways. */
    private static boolean overflowing(Layout l, Canvas c) {
        try {
            float vis = c.getWidth();
            if (c.getClipBounds(CLIP) && CLIP.width() > 0) vis = Math.min(vis, CLIP.width());
            int last = l.getLineCount() - 1;
            float dp = Resources.getSystem().getDisplayMetrics().density;
            return l.getLineWidth(last) > vis + 1f * dp;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Letters from position pos on were just erased (or moved): their animated copies must go right away.
     * Typing fast and erasing a typo within the animation time otherwise left the erased letter hanging in
     * the air at its old spot, and its hidden slot kept hiding whatever letter moved there.
     */
    private static void dropFrom(FxEntry e, int pos, long now) {
        boolean any = false;
        for (OGlyph g : OG) {
            if (g.entry == e && !g.restored && g.anim.index >= pos) { g.restored = true; g.restoredAt = now - 100L; any = true; }
        }
        if (any) kickOverlay();
        for (Iterator<Anim> it = e.anims.iterator(); it.hasNext(); ) {
            if (it.next().index >= pos) it.remove();
        }
    }

    /**
     * Sending a message swaps the typed field for the idle "Message..." field. Its text starts a few pixels
     * further left (the icon beside it is bigger), so the copies of the last typed letters are not "in the same
     * field" by x. Same row, same text size, text of an unrelated field: those letters belong to a field that is gone.
     */
    private static void releaseStray(FxEntry e, CharSequence cs, float curTx, float size, long now) {
        if (OG.isEmpty()) return;
        boolean any = false;
        String curS = null;
        for (OGlyph g : OG) {
            if (g.restored || g.entry == null || g.entry == e) continue;
            if (Math.abs(g.size - size) >= 0.5f || now - g.start <= 40L) continue;
            if (Math.abs(g.tx - curTx) >= g.size * 3f || Math.abs(g.entry.ty - curTy) >= g.size) continue;
            if (curS == null) curS = cs.toString();
            if (g.entry.last.length() > g.anim.index && related(curS, g.entry.last)) continue;
            g.restored = true;
            g.restoredAt = now - 100L;
            any = true;
        }
        if (any) {
            kickOverlay();
            if (Config.DEBUG_LOG && dbgFix < 400) { dbgFix++; Xp.log("r21swap released stale copies tx=" + curTx + " ty=" + curTy); }
        }
    }

    // ---- one delete, one burst ------------------------------------------------------------------------------
    // A search box shows the text you typed a second time (the suggestion row under it). When you delete a letter,
    // that row loses the same letter a moment later and looked like a second delete, with its particles landing
    // off to the side. A delete whose new text is the text another field just ended up with is that echo.
    private static final String[] RB_TEXT = new String[32];
    private static final long[] RB_AT = new long[32];
    private static final FxEntry[] RB_OWNER = new FxEntry[32];
    private static final float[] RB_SIZE = new float[32];
    private static final float[] RB_TY = new float[32];
    private static int rbNext;

    /** Remembers what a field's text became (and where the field is), whether or not it got particles. */
    private static void noteBurst(FxEntry e, String cur, long now, float size) {
        int i = rbNext++ & 31;
        RB_TEXT[i] = cur; RB_AT[i] = now; RB_OWNER[i] = e; RB_SIZE[i] = size; RB_TY[i] = curTy;
    }

    /**
     * True when this delete is the echo of one in another text on screen: the suggestion row under a search box,
     * or the "No results found for ..." line, both repeat what you typed. They are told apart from the field itself
     * by their size or row, because the field gets new entries as it scrolls and must not count as its own echo.
     * The echo may hold exactly the field's text or contain it (inside quotes, after a label), and it can arrive
     * several seconds after the field, once the search has answered.
     */
    private static boolean dupBurst(FxEntry e, String cur, long now, float size) {
        for (int i = 0; i < 32; i++) {
            FxEntry o = RB_OWNER[i];
            if (o == null || o == e || now - RB_AT[i] >= 10000L) continue;
            boolean otherText = Math.abs(RB_SIZE[i] - size) >= 0.5f || Math.abs(RB_TY[i] - curTy) >= size * 0.8f;
            if (!otherText) continue;
            String t = RB_TEXT[i];
            if (cur.equals(t) || (t.length() >= 4 && cur.length() > t.length() && cur.contains(t))) {
                if (Config.DEBUG_LOG && dbgFix < 400) { dbgFix++; Xp.log("r24echo skipped a repeated delete burst len=" + cur.length()); }
                return true;
            }
        }
        return false;
    }

    private static void dropGlyphsOf(FxEntry e, long now) {
        boolean any = false;
        for (OGlyph g : OG) {
            if (g.entry == e && !g.restored) { g.restored = true; g.restoredAt = now - 100L; any = true; }
        }
        if (any) kickOverlay();
        // the real letters were hidden for these animations; show them again right away,
        // otherwise there is a gap in the text until the animation time runs out
        e.anims.clear();
    }

    private static String tail(String t) {
        return t.length() <= 24 ? t : "~" + t.substring(t.length() - 23);
    }

    private static boolean hasLiveCopy(Anim a) {
        for (OGlyph g : OG) if (g.anim == a) return !g.restored;
        return false;
    }

    /** Release every animated copy that sits in this field (same x, same text size), whatever entry owns it. */
    private static void dropGlyphsAtField(long now, float tx, float size) {
        boolean any = false;
        for (OGlyph g : OG) {
            if (g.restored) continue;
            if (Math.abs(g.tx - tx) < 1.5f && Math.abs(g.size - size) < 0.5f) {
                g.restored = true;
                g.restoredAt = now - 100L;
                any = true;
            }
        }
        if (any) kickOverlay();
    }

    /** Fallback: any later draw of this same field (same x, same text size) shows the real letter again. */
    private static void markRestoredByField(long now, float tx, float size) {
        for (OGlyph g : OG) {
            if (g.restored || now - g.start < Config.TYPE_DURATION_MS + 60L) continue;
            if (Math.abs(g.tx - tx) < 1.5f && Math.abs(g.size - size) < 0.5f) {
                g.restored = true;
                g.restoredAt = now;
            }
        }
    }

    /**
     * A whole block was cut out of a field that changed its height or position because of it (a long multi-line
     * message that shrinks back to one line): same field, but the usual key no longer matches.
     */
    private static FxEntry findBulkContinuation(CharSequence cs, float tx, float size, long now) {
        int len = cs.length();
        String cur = cs.toString();
        FxEntry best = null;
        for (FxEntry c : MAP.values()) {
            if (now - c.lastSeen > 180000L) continue;       // a pasted text is not redrawn while it is selected and cut
            if (Math.abs(c.size - size) >= 0.5f) continue;
            int cl = c.last.length();
            if (cl - len <= 4) continue;
            // the text of a tall multi-line box and of the one-line box it shrinks back to need not start at the same x
            if (Math.abs(c.tx - tx) >= 200f) continue;
            // only for the text the user just selected and cut: the selection has the size of what disappeared.
            // Old texts of earlier messages must never be picked up by a later empty field.
            if (!(lastRangeAt > c.changedAt && now - lastRangeAt < 30000L && Math.abs(lastRangeSize - (cl - len)) <= 2)) continue;
            int pf = 0;
            for (int lim = Math.min(len, cl); pf < lim && cur.charAt(pf) == c.last.charAt(pf); pf++) { }
            if (!cur.regionMatches(pf, c.last, pf + (cl - len), len - pf)) continue;
            best = better(best, c);
        }
        return best;
    }

    private static FxEntry findContinuation(CharSequence cs, float tx, float size, long now) {
        int len = cs.length();
        FxEntry best = null;
        for (FxEntry c : MAP.values()) {
            if (now - c.lastSeen > 15000L) continue;
            if (Math.abs(c.tx - tx) >= 1.5f || Math.abs(c.size - size) >= 0.5f) continue;
            int cl = c.last.length();
            if (Math.abs(cl - len) > 1) continue;
            boolean related = len >= cl ? startsWith(cs, c.last) : c.last.startsWith(cs.toString());
            if (!related && Math.abs(cl - len) == 1) related = oneEdit(cs.toString(), c.last);
            if (related) best = better(best, c);
        }
        return best;
    }

    /** One text is the other with a single letter added or removed anywhere (not only at the end). */
    private static boolean oneEdit(String a, String b) {
        String lo = a.length() < b.length() ? a : b;
        String hi = a.length() < b.length() ? b : a;
        if (hi.length() != lo.length() + 1) return false;
        int p = 0;
        while (p < lo.length() && lo.charAt(p) == hi.charAt(p)) p++;
        return hi.regionMatches(p + 1, lo, p, lo.length() - p);
    }

    /** Several entries can describe the same field; the one seen last (or the active one) is the live one. */
    private static FxEntry better(FxEntry best, FxEntry c) {
        if (best == null) return c;
        if (c.lastSeen > best.lastSeen) return c;
        if (c.lastSeen == best.lastSeen && c == activeEntry) return c;
        return best;
    }

    private static boolean ownsGlyph(FxEntry o) {
        for (OGlyph g : OG) { if (g.entry == o) return true; }
        return false;
    }

    /**
     * A fast jump of several letters, or a scroll step, can leave an older entry for the same field that
     * still owns animated letters. Nobody hides, moves or releases those letters any more, so they show
     * doubled next to the real text. Move everything of such an entry over to the live one.
     */
    private static void adopt(FxEntry e, CharSequence cs, float size, long now) {
        if (!FOLLOW_SCROLL) return;
        int len = cs.length();
        if (len < 8) return;
        for (FxEntry o : MAP.values()) {
            if (o == e || now - o.lastSeen > 1500L || Math.abs(o.size - size) >= 0.5f) continue;
            if (o.anims.isEmpty() && o.parts.isEmpty() && o.bursts.isEmpty() && !ownsGlyph(o)) continue;
            int ol = o.last.length();
            if (ol < 8 || Math.abs(ol - len) > 6) continue;
            boolean rel = len >= ol ? startsWith(cs, o.last) : o.last.startsWith(cs.toString());
            if (!rel) continue;
            e.anims.addAll(o.anims); o.anims.clear();
            e.parts.addAll(o.parts); o.parts.clear();
            e.bursts.addAll(o.bursts); o.bursts.clear();
            for (OGlyph g : OG) { if (g.entry == o) g.entry = e; }
            if (activeEntry == o) activeEntry = e;
            if (Config.DEBUG_LOG && dbgScroll < 24) {
                dbgScroll++;
                Xp.log("TypeFx[compose]: merged a duplicate field entry len=" + len);
            }
        }
    }

    /** Same field after its content scrolled sideways: long text, one letter more or less, same size. */
    private static FxEntry findScrolling(CharSequence cs, float size, long now) {
        int len = cs.length();
        if (len < 8) return null;
        int tol = FOLLOW_SCROLL ? 4 : 1;
        FxEntry best = null;
        for (FxEntry c : MAP.values()) {
            if (now - c.lastSeen > 2000L) continue;
            if (Math.abs(c.size - size) >= 0.5f) continue;
            int cl = c.last.length();
            if (cl < 8 || Math.abs(cl - len) > tol) continue;
            boolean related = len >= cl ? startsWith(cs, c.last) : c.last.startsWith(cs.toString());
            if (related) best = better(best, c);
        }
        return best;
    }

    private static boolean startsWith(CharSequence cs, String prefix) {
        if (prefix.length() > cs.length()) return false;
        for (int i = 0; i < prefix.length(); i++) {
            if (cs.charAt(i) != prefix.charAt(i)) return false;
        }
        return true;
    }

    private static void ensureOverlay() {
        ViewGroup host = wantHost;
        if (host == null) return;
        if (overlay != null && overlayHost == host) return;
        if (overlay != null && overlayHost != null) {
            try { overlayHost.getOverlay().remove(overlay); } catch (Throwable ignored) { }
        }
        overlay = new OverlayDrawable(host);
        overlayHost = host;
        overlay.updateBounds();
        host.getOverlay().add(overlay);
    }

    private static void tickOverlay() {
        try {
            long now = SystemClock.uptimeMillis();
            ensureOverlay();
            boolean moving = false;
            for (Iterator<OGlyph> it = OG.iterator(); it.hasNext(); ) {
                OGlyph g = it.next();
                long age = now - g.start;
                if ((g.restored && now - g.restoredAt > GRACE_MS) || age > Config.TYPE_DURATION_MS + 1200L) {
                    it.remove();
                    continue;
                }
                if (age < Config.TYPE_DURATION_MS) moving = true;
            }
            for (Iterator<OBurst> it = OB.iterator(); it.hasNext(); ) {
                OBurst b = it.next();
                if (now - b.start > b.maxLife + 30L) it.remove(); else moving = true;
            }
            refineOverlay();
            OverlayDrawable od = overlay;
            if (od == null) { OG.clear(); OB.clear(); return; }
            od.invalidateSelf(); // old bounds still cover glyphs that were just removed
            if (OG.isEmpty() && OB.isEmpty()) {
                try { overlayHost.getOverlay().remove(od); } catch (Throwable ignored) { }
                overlay = null; overlayHost = null; wantHost = null;
                return;
            }
            od.updateBounds();
            queueFrame(moving ? 0 : 50);
        } catch (Throwable t) {
            Xp.log("TypeFx[overlay]: tick failed " + t);
            OG.clear();
            OB.clear();
            overlay = null; overlayHost = null; wantHost = null;
        }
    }

    /**
     * The first estimate of where a letter or burst sits uses the last known scroll offset. As soon as the
     * keyboard reports the caret this effect belongs to, the exact offset is measured and applied.
     */
    private static void refineOverlay() {
        if (!anchorCaretOk) return;
        int sel = anchorSelEnd;
        long at = anchorAt;
        float bottom = anchorCaretBottom, horiz = anchorCaretH;
        for (OGlyph g : OG) {
            if (g.refined || g.restored || at < g.calSince || sel != g.expect) continue;
            CPT[0] = g.capx; CPT[1] = g.capy;
            CM2.setValues(g.cm);
            CM2.mapPoints(CPT);
            float dy = bottom - CPT[1];
            dy += extraFix(anchorCaretTop, bottom, g.lineH);
            g.refined = true;
            if (Config.DEBUG_LOG && dbgR35 < 80) {
                dbgR35++;
                // r35: where the keyboard says the caret box is, against where the text line box maps to
                float[] tp = new float[] { g.capx, g.capy - g.lineH };
                CM2.mapPoints(tp);
                Xp.log("r35refine '" + g.ch + "' size=" + g.size + " caret top/bottom=" + anchorCaretTop + "/" + bottom
                        + " line top/bottom=" + tp[1] + "/" + CPT[1] + " caretH=" + (bottom - anchorCaretTop)
                        + " lineH=" + g.lineH + " oldCdy=" + g.cdy + " newCdy=" + dy + " delta=" + (dy - g.cdy)
                        + " base=" + g.base + " nh=" + g.nh);
            }
            if (Math.abs(dy) > g.nh + g.size) continue;
            g.cdx = 0f;
            g.cdy = dy;
            lastCalK = dy + g.cm[Matrix.MTRANS_Y]; lastCalSize = g.size; lastCalAt = at;
        }
        for (OBurst b : OB) {
            if (b.refined || at < b.start || sel != b.expect) continue;
            CPT[0] = b.capx; CPT[1] = b.capy;
            CM2.setValues(b.cm);
            CM2.mapPoints(CPT);
            float dx = horiz - CPT[0], dy = bottom - CPT[1];
            b.refined = true;
            if (Math.abs(dy) > 4000f || Math.abs(dx) > 4000f) continue;
            b.cdx = dx;
            b.cdy = dy;
            lastCalK = dy + b.cm[Matrix.MTRANS_Y]; lastCalAt = at;
        }
    }

    private static final class OverlayDrawable extends Drawable {
        final ViewGroup host;
        final int[] loc = new int[2];
        OverlayDrawable(ViewGroup h) { host = h; }

        void updateBounds() {
            if (OG.isEmpty() && OB.isEmpty()) return;
            host.getLocationOnScreen(loc);
            int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = Integer.MIN_VALUE, b = Integer.MIN_VALUE;
            for (OGlyph g : OG) {
                liveMatrix(g.cm, g.ax, g.vals, g.cdx, g.cdy, OM);
                g.sr.set(g.local);
                OM.mapRect(g.sr);
                l = Math.min(l, (int) Math.floor(g.sr.left) - loc[0] - 8);
                t = Math.min(t, (int) Math.floor(g.sr.top) - loc[1] - 8);
                r = Math.max(r, (int) Math.ceil(g.sr.right) - loc[0] + 8);
                b = Math.max(b, (int) Math.ceil(g.sr.bottom) - loc[1] + 8);
            }
            for (OBurst bu : OB) {
                if (bu.frozen) OM.setValues(bu.vals); else liveMatrix(bu.cm, bu.ax, bu.vals, bu.cdx, bu.cdy, OM);
                bu.sr.set(bu.local);
                OM.mapRect(bu.sr);
                l = Math.min(l, (int) Math.floor(bu.sr.left) - loc[0] - 8);
                t = Math.min(t, (int) Math.floor(bu.sr.top) - loc[1] - 8);
                r = Math.max(r, (int) Math.ceil(bu.sr.right) - loc[0] + 8);
                b = Math.max(b, (int) Math.ceil(bu.sr.bottom) - loc[1] + 8);
            }
            setBounds(new Rect(l, t, r, b));
        }

        @Override public void draw(Canvas c) {
            if (OG.isEmpty() && OB.isEmpty()) return;
            long now = SystemClock.uptimeMillis();
            host.getLocationOnScreen(loc);
            for (OGlyph g : OG) {
                if (g.restored && now - g.restoredAt > GRACE_MS) continue;   // dropped, only waiting to be removed from the list
                // r30: fade the copy out while the real letter takes over, never both at full strength
                final float fade = g.restored ? Math.max(0f, 1f - (now - g.restoredAt) / (float) GRACE_MS) : 1f;
                if (g.restored && Config.DEBUG_LOG && dbgR30 < 60) {
                    dbgR30++;
                    Xp.log("TypeFx[compose]: r30handoff copy of '" + g.ch + "' overlaps the real letter for "
                            + (now - g.restoredAt) + "ms fade=" + fade);
                }
                float t = Math.min(1f, (now - g.start) / (float) Config.TYPE_DURATION_MS);
                c.save();
                c.translate(-loc[0], -loc[1]);
                liveMatrix(g.cm, g.ax, g.vals, g.cdx, g.cdy, OM);
                c.concat(OM);
                if (g.nw > 0f && g.nh > 0f) {
                    // keep the letter fully visible while it rises from below; the bar has about this much
                    // padding under the text, so it still can't float outside the bar
                    float m = 4f * g.dp;
                    float clipTop = -2f * g.dp;
                    float clipBottom = g.nh;
                    if (g.hasClip) {
                        clipTop = Math.min(clipTop, g.clip.top - 2f * g.dp);
                        clipBottom = Math.max(clipBottom, g.clip.bottom);
                    }
                    c.clipRect(-m, clipTop, Math.max(g.nw, g.x + g.w * 3f) + m, clipBottom + (Config.TYPE_DROP_DP + 6f) * g.dp);
                }
                // The text box scrolls a little behind the caret, so a new letter can be laid out past the right
                // edge for a moment. The real text is clipped there, the overlay must be too (horizontally only,
                // the rising letter still comes up from below the line).
                if (FOLLOW_SCROLL && g.hasClip) {
                    c.clipRect(g.clip.left - 2f * g.dp, -100000f, g.clip.right + 2f * g.dp, 100000f);
                }
                if (t < 1f) {
                    int n = Config.TRAIL_GHOSTS;
                    for (int k = n; k >= 1; k--) {
                        float tg = t - k * Config.TRAIL_STEP;
                        if (tg <= 0f) continue;
                        float am = Config.TRAIL_ALPHA * ((n - k + 1) / (float) (n + 1)) * (1f - t);
                        TextFx.glyphRun(c, g.paint, g.ctx, g.runOff, g.runOff + g.runLen, g.rtl,
                                g.x, g.base, g.w, g.wordLeft, tg, am, g.dp, g.color);
                    }
                }
                if (g.pre != null) {
                    for (int k = 0; k < g.pre.length; k++) {
                        if (g.preRef[k] != null && OG.contains(g.preRef[k])) continue;   // still drawn by its own animation
                        TextFx.glyph(c, g.paint, String.valueOf(g.pre[k]), 0, g.x + g.preOff[k], g.base, g.preW[k], 1f, fade, g.dp, g.color);
                    }
                }
                TextFx.glyphRun(c, g.paint, g.ctx, g.runOff, g.runOff + g.runLen, g.rtl,
                        g.x, g.base, g.w, g.wordLeft, t, fade, g.dp, g.color);
                if (OVERLAY_DEBUG) {
                    DP.setStyle(Paint.Style.STROKE);
                    DP.setStrokeWidth(2f);
                    DP.setColor(0xFFFF2020);
                    float size = g.paint.getTextSize();
                    c.drawRect(g.x, g.base - size * 0.9f, g.x + g.w, g.base + size * 0.25f, DP);
                }
                c.restore();
            }
            for (OBurst b : OB) {
                float grav = Config.PARTICLE_GRAVITY_DP * b.dp;
                c.save();
                c.translate(-loc[0], -loc[1]);
                if (b.frozen) OM.setValues(b.vals); else liveMatrix(b.cm, b.ax, b.vals, b.cdx, b.cdy, OM);
                c.concat(OM);
                BP.reset();
                BP.setAntiAlias(true);
                for (Particle pt : b.parts) {
                    float age = now - pt.born;
                    if (age < 0 || age >= pt.life) continue;
                    float sec = age / 1000f;
                    float f = 1f - age / pt.life;
                    BP.setColor(b.color);
                    BP.setAlpha((int) ((b.color >>> 24) * f * 0.9f));
                    FxShapes.draw(c, BP, pt.x + pt.vx * sec, pt.y + pt.vy * sec + 0.5f * grav * sec * sec,
                            pt.size * (0.5f + 0.5f * f), pt.vx, pt.vy + grav * sec, pt);
                }
                c.restore();
            }
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    // -------------------------------------------------------------- helpers

    private static int dbgProbe;

    /** Debug: where is the text field on screen, in which coordinates is this canvas? */
    private static void probe(Layout l, Canvas c, int len) {
        if (!Config.DEBUG_LOG || dbgProbe >= 6) return;
        dbgProbe++;
        try {
            View cv = composeView != null ? composeView.get() : null;
            int[] scr = new int[2], win = new int[2];
            int vw = -1, vh = -1;
            if (cv != null) { cv.getLocationOnScreen(scr); cv.getLocationInWindow(win); vw = cv.getWidth(); vh = cv.getHeight(); }
            c.getMatrix(M);
            M.getValues(V);
            Xp.log("TypeFx[probe]: canvasTx=" + V[Matrix.MTRANS_X] + " canvasTy=" + V[Matrix.MTRANS_Y]
                    + " scale=" + V[Matrix.MSCALE_X] + " canvas=" + c.getWidth() + "x" + c.getHeight()
                    + " layout=" + l.getWidth() + "x" + l.getHeight() + " baseline=" + l.getLineBaseline(0)
                    + " caretX=" + l.getPrimaryHorizontal(len) + " size=" + l.getPaint().getTextSize()
                    + " viewScreen=" + scr[0] + "," + scr[1] + " viewWin=" + win[0] + "," + win[1]
                    + " viewSize=" + vw + "x" + vh);
        } catch (Throwable t) {
            Xp.log("TypeFx[probe]: failed " + t);
        }
    }

    private static void debug(FxEntry e, String msg) {
        if (Config.DEBUG_LOG && !e.logged) {
            e.logged = true;
            Xp.log("TypeFx[compose]: " + msg + " view="
                    + (composeView != null && composeView.get() != null));
        }
    }

    private static float curTx, curTy;

    private static long keyOf(Layout l, Canvas c) {
        float tx = 0, ty = 0;
        try {
            c.getMatrix(M);
            M.getValues(V);
            tx = V[Matrix.MTRANS_X];
            ty = V[Matrix.MTRANS_Y];
        } catch (Throwable ignored) { }
        curTx = tx;
        curTy = ty;
        long h = Math.round(tx);
        h = h * 31 + Math.round(ty);
        h = h * 31 + l.getWidth();
        h = h * 31 + Math.round(l.getPaint().getTextSize() * 10f);
        return h;
    }

    private static boolean sameText(String last, CharSequence cs) {
        return last.length() == cs.length() && last.contentEquals(cs);
    }

    private static boolean drawable(CharSequence text, int i) {
        return TextFx.drawable(text, i);
    }

    /**
     * First letter of the Latin ligature ("fi", "ff", "ffi") that ends with letter i, or i itself
     * when there is none. Arabic letters are handled by TextFx.clusterRange instead: joining pairs
     * must not be mistaken for Latin ligatures here.
     */
    private static int clusterStart(Layout l, CharSequence cs, int i) {
        if (TextFx.isJoining(cs, i)) return i;
        try {
            Paint p = l.getPaint();
            if (i > 1 && p.hasGlyph(cs.subSequence(i - 2, i + 1).toString())) return i - 2;
            if (i > 0 && p.hasGlyph(cs.subSequence(i - 1, i + 1).toString())) return i - 1;
        } catch (Throwable ignored) { }
        return i;
    }

    /** Letter i was typed in front of a letter it fuses with (an edit in the middle): not animated. */
    private static boolean ligNext(Layout l, CharSequence cs, int i) {
        if (TextFx.isJoining(cs, i)) return false;   // Arabic ligatures animate as one piece instead
        try {
            if (clusterStart(l, cs, i) < i) return false;
            return i + 2 <= cs.length() && l.getPaint().hasGlyph(cs.subSequence(i, i + 2).toString());
        } catch (Throwable ignored) { }
        return false;
    }

    /** Where letter i is drawn: inside a ligature the caret positions are only an estimate, so use its right edge. */
    private static float glyphX(Layout l, CharSequence cs, int i, Paint p) {
        if (clusterStart(l, cs, i) < i && i + 1 <= cs.length()
                && l.getLineForOffset(i + 1) == l.getLineForOffset(i)) {
            return l.getPrimaryHorizontal(i + 1) - p.measureText(cs, i, i + 1);
        }
        return l.getPrimaryHorizontal(i);
    }

    /** The cell the letters [start, end) occupy, in either direction, for clipping the real glyph out. */
    private static void charRect(Layout l, CharSequence cs, int start, int end, RectF out) {
        int line = l.getLineForOffset(start);
        P.set(l.getPaint());
        float[] b = TextFx.runBounds(l, cs, start, end, P);
        out.set(b[0] - 1f, l.getLineTop(line), b[0] + b[1] + 1f, l.getLineBottom(line));
    }
}
