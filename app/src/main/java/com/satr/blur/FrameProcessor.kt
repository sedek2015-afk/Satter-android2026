package com.satr.blur

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns detections into the regions to hide, and renders the overlay bitmap.
 *
 * Live screen mode has a feedback problem: our own overlay appears in the next screen capture,
 * so a blurred woman can no longer be recognised as a woman. We solve it with sticky tracks:
 *  - a person who was a target stays a target while YOLO still sees *a person* at that place
 *    (a blurred silhouette is still detected as a person, but its face/gender is not),
 *  - regions not re-detected stay for a short TTL,
 *  - all stale regions are dropped when the visible (non-hidden) part of the screen changes a lot
 *    (scroll, new screen, new shot).
 */
class FrameProcessor(private val engine: SatrEngine) {

    class Result(val overlay: Bitmap?, val targets: Int, val ms: Long)

    private class Track(
        var box: RectF, var mask: FloatArray?, var lb: Letterbox?, var ellipse: RectF?,
        var lastSeen: Long, val kind: Kind, var tile: Rect? = null,
        var ring: IntArray? = null,   // fine-grid cells just around the box, as seen when last confirmed
    )

    private val tracks = ArrayList<Track>()
    private var lastSig: IntArray? = null
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dstIn = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private var lastProc = 0L
    private var interval = 0L

    fun reset() { tracks.clear(); lastSig = null; lastProc = 0L; interval = 0L }

    /** Single still image (no tracking). */
    fun processStill(frame: Bitmap, s: Prefs.Settings): Result {
        reset(); val r = process(frame, s, System.currentTimeMillis(), sticky = false); reset(); return r
    }

    fun process(frame: Bitmap, s: Prefs.Settings, now: Long, sticky: Boolean = true): Result {
        val t0 = System.currentTimeMillis()
        val det = engine.detect(frame, s)
        val p = s.params()
        // detections below the normal confidence are "weak": they can only confirm an already-hidden person
        // (a person under our own blur is still a silhouette, but scores low) — they never create a new target
        fun weak(o: Obj) = o.score < p.conf
        interval = if (lastProc > 0) now - lastProc else 0L; lastProc = now
        val g = grid(frame)
        fun isTarget(pF: Float) =
            (s.women && (pF >= p.femaleThr || (1 - pF) < p.confirmOther)) ||
            (s.men && ((1 - pF) >= p.maleThr || pF < p.confirmOther))

        lastSig = signature(frame, tracks.map { it.box })

        val fresh = ArrayList<Track>()
        val matchedOld = HashSet<Track>()
        fun matchOld(box: RectF, kind: Kind): Track? =
            tracks.filter { it.kind == kind && it !in matchedOld && iou(it.box, box) > 0.3f }.maxByOrNull { iou(it.box, box) }

        // --- persons: associate faces (upper half of the box, smallest box wins)
        // A face belongs to the person whose segmentation mask covers the face centre — not merely the box:
        // in a hug the woman's head lies inside the man's box, and box-only matching gave her decision to him.
        val faceOwner = HashMap<Obj, Obj>()
        for (f in det.faces) {
            val fx = f.box.centerX(); val fy = f.box.centerY()
            val cands = det.persons.filter { !weak(it) && fx in it.box.left..it.box.right && fy >= it.box.top && fy <= it.box.top + it.box.height() * 0.6f }
            val scored = cands.map { it to maskAt(it, fx, fy) }
            val byMask = scored.filter { it.second > 0.3f }.maxByOrNull { it.second }?.first
            // box fallback only if that person's mask reaches the face at all; otherwise the face is "bodiless"
            // (hidden on its own when the gender confidence is high) instead of deciding for someone else
            val owner = byMask ?: scored.filter { it.second > 0.1f }.minByOrNull { it.first.box.width() * it.first.box.height() }?.first
            if (owner != null) faceOwner[f] = owner
        }
        // decide each person, then propagate across tile seams (one body split into parts)
        val decided = HashMap<Obj, Boolean>(); val olds = HashMap<Obj, Track>()
        for (person in det.persons) {
            val fs = faceOwner.filterValues { it === person }.keys
            val old = if (sticky) matchOld(person.box, Kind.PERSON) else null
            if (old != null) { olds[person] = old; matchedOld.add(old) }
            decided[person] = when {
                old != null -> true                                     // sticky: was a target, still a person here
                weak(person) -> false
                fs.isEmpty() -> p.unknownBlur
                else -> isTarget(fs.sumOf { (it.pFemale * it.score).toDouble() }.toFloat() / fs.sumOf { it.score.toDouble() }.toFloat())
            }
        }
        val faceless = det.persons.filter { pr -> faceOwner.values.none { it === pr } }
        repeat(2) {
            for (pr in faceless) if (decided[pr] == false &&
                det.persons.any { o -> o !== pr && decided[o] == true && sameBody(o.box, pr.box) }) decided[pr] = true
        }
        // whole-frame bodies: a body is a target if a targeted part lies inside it (or it was one before);
        // its faceless parts then become targets too — this covers the half of a person cut off by a tile seam.
        for (b in det.bodies) {
            val old = if (sticky) matchOld(b.box, Kind.BODY) else null
            if (weak(b)) continue
            // the targeted part must look like a piece of this body (a person cut by a seam: same width, about
            // half the height) — not a small person inside a big box that spans two photos on the screen
            val hasTargetPart = det.persons.any {
                decided[it] == true && containment(it.box, b.box) > 0.6f &&
                    it.box.width() >= 0.6f * b.box.width() && it.box.width() * it.box.height() >= b.box.width() * b.box.height() / 3f
            }
            if (!hasTargetPart && old == null) continue
            if (old != null) matchedOld.add(old)
            for (pr in faceless) if (containment(pr.box, b.box) > 0.6f) decided[pr] = true
            fresh.add(Track(b.box, b.mask, b.lb, null, now, Kind.BODY, b.tile))
        }
        for (person in det.persons) if (decided[person] == true)
            fresh.add(Track(person.box, person.mask, person.lb, null, now, Kind.PERSON, person.tile))
        // targeted faces whose body YOLO missed (or "face only" mode)
        for (f in det.faces) {
            val bodyHandled = faceOwner.containsKey(f) && s.mode != "face"
            if (bodyHandled) continue
            // a face without a detected body needs a confident gender (dogs' faces sometimes pass the detector)
            val strong = (s.women && f.pFemale >= max(p.femaleThr + 0.2f, 0.8f)) || (s.men && 1 - f.pFemale >= max(p.maleThr + 0.2f, 0.8f))
            if (if (s.mode == "face") !isTarget(f.pFemale) else !strong) {
                val old = if (sticky) matchOld(f.box, Kind.FACE) else null
                if (old == null) continue
                matchedOld.add(old)
            }
            val w = f.box.width(); val h = f.box.height()
            val e = RectF(f.box.centerX() - w * 0.75f, f.box.centerY() - h * 0.9f, f.box.centerX() + w * 0.75f, f.box.centerY() + h * 0.8f)
            fresh.add(Track(f.box, null, null, e, now, Kind.FACE))
        }
        for (n in det.nude) {
            matchOld(n.box, Kind.NUDE)?.let { matchedOld.add(it) }
            val pad = 0.2f * max(n.box.width(), n.box.height())
            fresh.add(Track(n.box, null, null, RectF(n.box.left - pad, n.box.top - pad, n.box.right + pad, n.box.bottom + pad), now, Kind.NUDE))
        }

        // --- un-matched old tracks: our own blur can hide the person from the detector, so keep the region
        //     while its surroundings are unchanged (no scroll / new screen / new shot), even if a video plays
        //     elsewhere on the screen. Without a usable ring, fall back to a hold that scales with device speed.
        if (sticky) {
            val hidden = (tracks + fresh).map { it.box }
            val hold = max(if (s.style == "solid") 1500L else 800L, interval * 5 / 2)
            for (t in tracks) {
                if (t in matchedOld || fresh.any { it.kind == t.kind && iou(it.box, t.box) > 0.3f }) continue
                val rd = ringDiff(t, g, frame.width, frame.height, hidden)
                val keep = if (rd != null) rd < 10f else now - t.lastSeen < hold
                if (keep) fresh.add(t)
            }
        }
        // new / re-confirmed tracks remember how their surroundings look now
        val hiddenNow = fresh.map { it.box }
        for (t in fresh) if (t.lastSeen == now) t.ring = ringSnapshot(t.box, g, frame.width, frame.height, hiddenNow)
        tracks.clear(); tracks.addAll(fresh)

        val overlay = if (tracks.isEmpty()) null else render(frame, s)
        return Result(overlay, tracks.size, System.currentTimeMillis() - t0)
    }

    // ------------------------------------------------------------------ rendering
    private fun render(frame: Bitmap, s: Prefs.Settings): Bitmap {
        val W = frame.width; val H = frame.height
        val fx = effect(frame, s)
        if (s.mode == "whole") return fx
        val mask = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val mc = Canvas(mask)
        for (t in tracks) {
            val m = t.mask; val lb = t.lb
            if (m != null && lb != null) {
                val pb = protoBitmap(m, lb.proto, if (t.kind == Kind.BODY) 1 else 2)
                val st = lb.size.toFloat() / lb.proto
                val src = Rect((lb.dx / st).roundToInt(), (lb.dy / st).roundToInt(), ((lb.dx + lb.nw) / st).roundToInt(), ((lb.dy + lb.nh) / st).roundToInt())
                mc.drawBitmap(pb, src, t.tile ?: Rect(0, 0, W, H), maskPaint)
                pb.recycle()
            }
            t.ellipse?.let { mc.drawOval(it, white) }
        }
        Canvas(fx).drawBitmap(mask, 0f, 0f, dstIn)
        mask.recycle()
        return fx
    }

    private fun protoBitmap(m: FloatArray, P: Int, dilate: Int): Bitmap {
        var cur = BooleanArray(P * P) { m[it] > 0.5f }
        repeat(dilate) {
            val nx = BooleanArray(P * P)
            for (y in 0 until P) for (x in 0 until P) {
                val i = y * P + x
                nx[i] = cur[i] || (x > 0 && cur[i - 1]) || (x < P - 1 && cur[i + 1]) || (y > 0 && cur[i - P]) || (y < P - 1 && cur[i + P])
            }
            cur = nx
        }
        val px = IntArray(P * P) { if (cur[it]) Color.WHITE else Color.TRANSPARENT }
        return Bitmap.createBitmap(px, P, P, Bitmap.Config.ARGB_8888)
    }

    private fun effect(frame: Bitmap, s: Prefs.Settings): Bitmap {
        val W = frame.width; val H = frame.height; val k = s.intensity / 100f
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint()
        if (s.grayscale) paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        when (s.style) {
            "solid" -> c.drawColor(s.solidColor)
            "pixel" -> {
                val b = max(4, (max(W, H) * (0.012f + 0.05f * k)).roundToInt())
                val small = Bitmap.createScaledBitmap(frame, max(1, W / b), max(1, H / b), true)
                c.drawBitmap(small, null, Rect(0, 0, W, H), paint) // no filter flag => hard pixels
                small.recycle()
            }
            else -> {
                // strong, smooth blur: downscale hard, then upscale in two bilinear steps
                val sw = max(3, (W * (0.10f - 0.085f * k)).roundToInt())
                val sh = max(3, (H.toFloat() * sw / W).roundToInt())
                val small = Bitmap.createScaledBitmap(frame, sw, sh, true)
                val mid = Bitmap.createScaledBitmap(small, max(sw * 4, 8), max(sh * 4, 8), true)
                paint.isFilterBitmap = true
                c.drawBitmap(mid, null, Rect(0, 0, W, H), paint)
                small.recycle(); mid.recycle()
            }
        }
        return out
    }

    // ------------------------------------------------------------------ utils
    // ------------------------------------------------------------------ surroundings ("ring") check
    private val GW = 36   // fine grid: 36 columns (20 px cells on a 720 px wide capture)

    private fun grid(frame: Bitmap): IntArray {
        val gh = max(1, (GW.toFloat() * frame.height / frame.width).roundToInt())
        val small = Bitmap.createScaledBitmap(frame, GW, gh, true)
        val px = IntArray(GW * gh); small.getPixels(px, 0, GW, 0, 0, GW, gh); small.recycle()
        return IntArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8 }
    }

    /** Grid cells in a band around [box] (not inside it, nor inside any other hidden region): -1 = not part of the ring. */
    private fun ringSnapshot(box: RectF, g: IntArray, W: Int, H: Int, hidden: List<RectF>): IntArray {
        val gh = g.size / GW; val cw = W.toFloat() / GW; val ch = H.toFloat() / gh
        val pad = max(2.5f * cw, 0.2f * max(box.width(), box.height()))
        val outer = RectF(box.left - pad, box.top - pad, box.right + pad, box.bottom + pad)
        return IntArray(g.size) { i ->
            val x = (i % GW + 0.5f) * cw; val y = (i / GW + 0.5f) * ch
            if (outer.contains(x, y) && hidden.none { it.contains(x, y) }) g[i] else -1
        }
    }

    /** Mean change of the ring since the track was last confirmed; null if too few ring cells are visible. */
    private fun ringDiff(t: Track, g: IntArray, W: Int, H: Int, hidden: List<RectF>): Float? {
        val snap = t.ring ?: return null
        if (snap.size != g.size) return null                       // rotation / size change
        val gh = g.size / GW; val cw = W.toFloat() / GW; val ch = H.toFloat() / gh
        var sum = 0L; var n = 0
        for (i in snap.indices) {
            if (snap[i] < 0) continue
            val x = (i % GW + 0.5f) * cw; val y = (i / GW + 0.5f) * ch
            if (hidden.any { it.contains(x, y) }) continue
            sum += abs(snap[i] - g[i]); n++
        }
        return if (n < 8) null else sum.toFloat() / n
    }

    /** Value of a person's segmentation mask at a frame-space point (0 if outside). */
    private fun maskAt(o: Obj, x: Float, y: Float): Float {
        val m = o.mask ?: return 0f; val lb = o.lb ?: return 0f
        val t = o.tile
        val lx = (x - (t?.left ?: 0)) * lb.r + lb.dx; val ly = (y - (t?.top ?: 0)) * lb.r + lb.dy
        val st = lb.size.toFloat() / lb.proto
        val px = (lx / st).toInt(); val py = (ly / st).toInt()
        return if (px in 0 until lb.proto && py in 0 until lb.proto) m[py * lb.proto + px] else 0f
    }

    /** Fraction of box a that lies inside box b. */
    private fun containment(a: RectF, b: RectF): Float {
        val x1 = max(a.left, b.left); val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right); val y2 = min(a.bottom, b.bottom)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val area = a.width() * a.height()
        return if (area > 0) inter / area else 0f
    }

    /**
     * Static screen check (reading a page, a paused video): if the visible part of the screen is the same
     * as at the last analysis, the previous overlay is still right — skip the models and save battery.
     * The hidden regions are excluded because our own overlay changes them.
     */
    fun isStatic(frame: Bitmap): Boolean {
        val last = lastSig ?: return false
        return diff(last, signature(frame, tracks.map { it.box })) < 1.5f
    }

    /** Two person boxes that are parts of the same body cut by a tile seam. */
    private fun sameBody(a: RectF, b: RectF): Boolean {
        val ox = min(a.right, b.right) - max(a.left, b.left)
        val oy = min(a.bottom, b.bottom) - max(a.top, b.top)
        return ox > 0.6f * min(a.width(), b.width()) && oy > -0.02f * max(a.height(), b.height())
    }

    private fun iou(a: RectF, b: RectF): Float {
        val x1 = max(a.left, b.left); val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right); val y2 = min(a.bottom, b.bottom)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val u = a.width() * a.height() + b.width() * b.height() - inter
        return if (u > 0) inter / u else 0f
    }

    /** 24x14 grayscale signature of the frame; cells covered by hidden regions are excluded (-1). */
    private fun signature(frame: Bitmap, hidden: List<RectF>): IntArray {
        val sw = 24; val sh = 14
        val small = Bitmap.createScaledBitmap(frame, sw, sh, true)
        val px = IntArray(sw * sh); small.getPixels(px, 0, sw, 0, 0, sw, sh); small.recycle()
        val cw = frame.width / sw.toFloat(); val ch = frame.height / sh.toFloat()
        return IntArray(sw * sh) { i ->
            val x = (i % sw + 0.5f) * cw; val y = (i / sw + 0.5f) * ch
            if (hidden.any { it.contains(x, y) }) -1
            else { val c = px[i]; (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8 }
        }
    }

    private fun diff(a: IntArray, b: IntArray): Float {
        var s = 0L; var n = 0
        for (i in a.indices) if (a[i] >= 0 && b[i] >= 0) { s += abs(a[i] - b[i]); n++ }
        return if (n < 20) 0f else s.toFloat() / n
    }
}
