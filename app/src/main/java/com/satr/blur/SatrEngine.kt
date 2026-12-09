package com.satr.blur

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Letterbox parameters mapping the model input square back to the source frame. */
class Letterbox(val dx: Float, val dy: Float, val r: Float, val nw: Float, val nh: Float, val size: Int, val proto: Int)

enum class Kind { PERSON, BODY, FACE, NUDE }

class Obj(
    val kind: Kind,
    val box: RectF,            // source-frame coordinates
    val score: Float,
    val cls: Int = -1,
    var mask: FloatArray? = null,   // proto-space mask (proto x proto), values 0..1
    var lb: Letterbox? = null,
    var pFemale: Float = 0.5f,
    var kps: Array<FloatArray>? = null,
    var label: String = "",
    var tile: android.graphics.Rect? = null,   // frame-space rect the mask/letterbox refer to
)

/** persons: per-tile detections (sharp, with faces); bodies: whole-frame pass that sees people cut by tile seams. */
class Detections(val persons: List<Obj>, val bodies: List<Obj>, val faces: List<Obj>, val nude: List<Obj>)

/**
 * On-device inference: YOLO11n-seg (persons), SCRFD (faces), InsightFace genderage,
 * NudeNet 320n. Same models and post-processing as the browser extension.
 */
class SatrEngine(private val ctx: Context) : Closeable {
    companion object {
        const val TAG = "Satr"
        const val PERSON = 0
        val NUDE_LABELS = listOf(
            "FEMALE_GENITALIA_COVERED", "FACE_FEMALE", "BUTTOCKS_EXPOSED", "FEMALE_BREAST_EXPOSED",
            "FEMALE_GENITALIA_EXPOSED", "MALE_BREAST_EXPOSED", "ANUS_EXPOSED", "FEET_EXPOSED", "BELLY_COVERED",
            "FEET_COVERED", "ARMPITS_COVERED", "ARMPITS_EXPOSED", "FACE_MALE", "BELLY_EXPOSED",
            "MALE_GENITALIA_EXPOSED", "ANUS_COVERED", "FEMALE_BREAST_COVERED", "BUTTOCKS_COVERED"
        )
        val NUDE_EXPLICIT = setOf("BUTTOCKS_EXPOSED", "FEMALE_BREAST_EXPOSED", "FEMALE_GENITALIA_EXPOSED", "ANUS_EXPOSED", "MALE_GENITALIA_EXPOSED")
        val NUDE_SUGGESTIVE = setOf("FEMALE_GENITALIA_COVERED", "FEMALE_BREAST_COVERED", "BUTTOCKS_COVERED", "BELLY_EXPOSED", "ANUS_COVERED")
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessions = HashMap<String, OrtSession>()
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /** slot -> model id currently selected in the Models screen (re-read every frame: a cheap prefs read). */
    @Volatile private var models: Map<String, String> = ModelStore.selected(ctx)

    /** Pick up a model change from the Models screen and free sessions that are no longer used. */
    @Synchronized
    fun refreshModels() {
        val now = ModelStore.selected(ctx)
        if (now == models) return
        models = now
        sessions.keys.filter { it !in now.values }.forEach { sessions.remove(it)?.let { s -> runCatching { s.close() } } }
        Log.i(TAG, "models: $now")
    }

    fun currentModels(): Map<String, String> = models

    @Synchronized
    private fun session(slot: String): OrtSession {
        val id = models[slot] ?: ModelStore.DEFAULTS.getValue(slot)
        return sessions.getOrPut(id) {
            val bytes = try { ModelStore.bytes(ctx, id) } catch (t: Throwable) {
                Log.e(TAG, "model $id missing, using built-in", t); ModelStore.bytes(ctx, ModelStore.DEFAULTS.getValue(slot))
            }
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                // Default CPU EP (MLAS). XNNPACK crashed natively on SCRFD's dynamic input shape (ORT 1.20).
                // half the cores: leaves room for the UI / the foreground app (an emulator ANR'd at 4 of 4)
                setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
                // ORT worker threads busy-spin between ops by default (100% CPU even while waiting).
                // That starved the system UI on the emulator ("System UI isn't responding"). Turn it off.
                addConfigEntry("session.intra_op.allow_spinning", "0")
                addConfigEntry("session.inter_op.allow_spinning", "0")
            }
            val t0 = System.currentTimeMillis()
            env.createSession(bytes, opts).also { Log.i(TAG, "loaded $id in ${System.currentTimeMillis() - t0} ms") }
        }
    }

    fun warmup(slots: List<String>) { slots.forEach { session(it) } }

    // ------------------------------------------------------------------ helpers
    private fun toCHW(bmp: Bitmap, mean: Float, std: Float): FloatBuffer {
        val w = bmp.width; val h = bmp.height; val n = w * h
        val px = IntArray(n); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = FloatArray(3 * n)
        for (i in 0 until n) {
            val c = px[i]
            out[i] = (((c shr 16) and 0xFF) - mean) / std
            out[i + n] = (((c shr 8) and 0xFF) - mean) / std
            out[i + 2 * n] = ((c and 0xFF) - mean) / std
        }
        return FloatBuffer.wrap(out)
    }

    private fun inputSize(s: OrtSession, default: Int): Int {
        val info = s.inputInfo.values.first().info as TensorInfo
        val d = info.shape.getOrNull(2) ?: -1L
        return if (d > 0) d.toInt() else default
    }

    private fun readAll(v: Any?): Pair<FloatArray, LongArray> {
        val t = v as OnnxTensor
        val fb = t.floatBuffer; val arr = FloatArray(fb.remaining()); fb.get(arr)
        return arr to t.info.shape
    }

    private fun iou(a: RectF, b: RectF): Float {
        val x1 = max(a.left, b.left); val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right); val y2 = min(a.bottom, b.bottom)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val u = a.width() * a.height() + b.width() * b.height() - inter
        return if (u > 0) inter / u else 0f
    }

    private fun nms(list: List<Obj>, thr: Float, limit: Int): List<Obj> {
        val keep = ArrayList<Obj>()
        for (d in list.sortedByDescending { it.score }) {
            if (keep.none { it.cls == d.cls && iou(it.box, d.box) > thr }) keep.add(d)
            if (keep.size >= limit) break
        }
        return keep
    }

    // ------------------------------------------------------------------ YOLO11-seg
    fun runYolo(src: Bitmap, classes: IntArray, conf: Float): List<Obj> {
        val s = session("person")
        val S = inputSize(s, 640)
        val W = src.width.toFloat(); val H = src.height.toFloat()
        val r = min(S / W, S / H); val nw = W * r; val nh = H * r
        val dx = (S - nw) / 2f; val dy = (S - nh) / 2f
        val inp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
        Canvas(inp).apply {
            drawColor(Color.rgb(114, 114, 114))
            drawBitmap(src, null, RectF(dx, dy, dx + nw, dy + nh), filterPaint)
        }
        val t = OnnxTensor.createTensor(env, toCHW(inp, 0f, 255f), longArrayOf(1, 3, S.toLong(), S.toLong()))
        inp.recycle()
        val res = s.run(mapOf(s.inputNames.first() to t))
        val (out, shp) = readAll(res.get(0))
        val (proto, pshp) = readAll(res.get(1))
        res.close(); t.close()
        val C = shp[1].toInt(); val N = shp[2].toInt(); val nm = pshp[1].toInt(); val P = pshp[2].toInt()
        val nc = C - 4 - nm
        val cand = ArrayList<Obj>()
        for (i in 0 until N) {
            var best = -1; var bs = conf
            for (k in classes) { if (k >= nc) continue; val v = out[(4 + k) * N + i]; if (v > bs) { bs = v; best = k } }
            if (best < 0) continue
            val cx = out[i]; val cy = out[N + i]; val w = out[2 * N + i]; val h = out[3 * N + i]
            cand.add(Obj(Kind.PERSON, RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2), bs, best).also { it.label = i.toString() })
        }
        val dets = nms(cand, 0.5f, 60)
        val lb = Letterbox(dx, dy, r, nw, nh, S, P)
        val stride = S.toFloat() / P; val PP = P * P
        val result = ArrayList<Obj>(dets.size)
        for (d in dets) {
            val i = d.label.toInt()
            val coef = FloatArray(nm) { out[(4 + nc + it) * N + i] }
            val m = FloatArray(PP)
            val x1 = max(0, (d.box.left / stride).toInt()); val y1 = max(0, (d.box.top / stride).toInt())
            val x2 = min(P, (d.box.right / stride).toInt() + 1); val y2 = min(P, (d.box.bottom / stride).toInt() + 1)
            for (y in y1 until y2) for (x in x1 until x2) {
                val p = y * P + x; var acc = 0f
                for (k in 0 until nm) acc += coef[k] * proto[k * PP + p]
                m[p] = (1.0 / (1.0 + exp(-acc.toDouble()))).toFloat()
            }
            val ob = RectF((d.box.left - dx) / r, (d.box.top - dy) / r, (d.box.right - dx) / r, (d.box.bottom - dy) / r)
            result.add(Obj(Kind.PERSON, ob, d.score, d.cls, m, lb))
        }
        return result
    }

    // ------------------------------------------------------------------ SCRFD + genderage
    fun runFaces(src: Bitmap, thr: Float): List<Obj> {
        val s = session("face")
        val S = 640
        val W = src.width.toFloat(); val H = src.height.toFloat()
        val sc = min(S / W, S / H)
        val inp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
        Canvas(inp).apply { drawColor(Color.BLACK); drawBitmap(src, null, RectF(0f, 0f, W * sc, H * sc), filterPaint) }
        val t = OnnxTensor.createTensor(env, toCHW(inp, 127.5f, 128f), longArrayOf(1, 3, S.toLong(), S.toLong()))
        inp.recycle()
        val res = s.run(mapOf(s.inputNames.first() to t))
        val outs = (0 until 9).map { readAll(res.get(it)).first }
        res.close(); t.close()
        val strides = intArrayOf(8, 16, 32)
        val cand = ArrayList<Obj>()
        for ((si, st) in strides.withIndex()) {
            val scr = outs[si]; val bb = outs[si + 3]; val kp = outs[si + 6]
            val fw = S / st; val fh = S / st
            for (j in 0 until fw * fh * 2) {
                if (j >= scr.size || scr[j] < thr) continue
                val loc = j shr 1; val cx = (loc % fw) * st.toFloat(); val cy = (loc / fw) * st.toFloat()
                val box = RectF(
                    (cx - bb[j * 4] * st) / sc, (cy - bb[j * 4 + 1] * st) / sc,
                    (cx + bb[j * 4 + 2] * st) / sc, (cy + bb[j * 4 + 3] * st) / sc
                )
                val kps = Array(5) { k -> floatArrayOf((cx + kp[j * 10 + k * 2] * st) / sc, (cy + kp[j * 10 + k * 2 + 1] * st) / sc) }
                cand.add(Obj(Kind.FACE, box, scr[j], 0).also { it.kps = kps })
            }
        }
        val faces = nms(cand, 0.4f, 30)
        if (faces.isEmpty()) return faces
        val ga = session("gender")
        val G = 96
        val crop = Bitmap.createBitmap(G, G, Bitmap.Config.ARGB_8888)
        val cc = Canvas(crop)
        for (f in faces) {
            val m = alignMatrix(f, G)
            // test-time augmentation: the aligned face and its mirror image, averaged
            var pf = 0f
            for (flip in 0..1) {
                val mm = Matrix(m); if (flip == 1) mm.postScale(-1f, 1f, G / 2f, G / 2f)
                cc.drawColor(Color.BLACK)
                cc.drawBitmap(src, mm, filterPaint)
                val gt = OnnxTensor.createTensor(env, toCHW(crop, 0f, 1f), longArrayOf(1, 3, G.toLong(), G.toLong()))
                val gr = ga.run(mapOf(ga.inputNames.first() to gt))
                val o = readAll(gr.get(0)).first
                gr.close(); gt.close()
                val e0 = exp(o[0].toDouble()); val e1 = exp(o[1].toDouble())
                pf += (e0 / (e0 + e1)).toFloat() / 2f
            }
            f.pFemale = pf
        }
        crop.recycle()
        return faces
    }

    /**
     * Face crop used by the gender model: side 1.5 × the larger box side, centred on the box,
     * rotated so the eyes are level (roll correction). trainer/satter_align.py does exactly the same.
     */
    private fun alignMatrix(f: Obj, G: Int): Matrix {
        val cx = f.box.centerX(); val cy = f.box.centerY()
        val scale = G / (max(f.box.width(), f.box.height()) * 1.5f)
        val k = f.kps!!
        val ang = Math.toDegrees(atan2((k[1][1] - k[0][1]).toDouble(), (k[1][0] - k[0][0]).toDouble())).toFloat()
        return Matrix().apply { postTranslate(-cx, -cy); postRotate(-ang); postScale(scale, scale); postTranslate(G / 2f, G / 2f) }
    }

    /** Faces + their aligned 96×96 crops (what the gender model sees) — for the labelling screen. */
    fun faceCrops(src: Bitmap, thr: Float = 0.5f): List<Pair<Obj, Bitmap>> = runFaces(src, thr).map { f ->
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        Canvas(b).apply { drawColor(Color.BLACK); drawBitmap(src, alignMatrix(f, 96), filterPaint) }
        f to b
    }

    // ------------------------------------------------------------------ NudeNet
    fun runNude(src: Bitmap, labels: Set<String>, thr: Float): List<Obj> {
        val s = session("nudity")
        val S = inputSize(s, 320)
        val W = src.width.toFloat(); val H = src.height.toFloat(); val M = max(W, H)
        val inp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
        Canvas(inp).apply { drawColor(Color.BLACK); drawBitmap(src, null, RectF(0f, 0f, W / M * S, H / M * S), filterPaint) }
        val t = OnnxTensor.createTensor(env, toCHW(inp, 0f, 255f), longArrayOf(1, 3, S.toLong(), S.toLong()))
        inp.recycle()
        val res = s.run(mapOf(s.inputNames.first() to t))
        val (d, shp) = readAll(res.get(0))
        res.close(); t.close()
        val N = shp[2].toInt(); val f = M / S
        val cand = ArrayList<Obj>()
        for (i in 0 until N) {
            var best = -1; var bs = thr
            for (k in 0 until 18) { val v = d[(4 + k) * N + i]; if (v > bs && NUDE_LABELS[k] in labels) { bs = v; best = k } }
            if (best < 0) continue
            val cx = d[i] * f; val cy = d[N + i] * f; val w = d[2 * N + i] * f; val h = d[3 * N + i] * f
            cand.add(Obj(Kind.NUDE, RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2), bs, best).also { it.label = NUDE_LABELS[best] })
        }
        return nms(cand, 0.45f, 30)
    }

    // ------------------------------------------------------------------ detect
    /**
     * A phone screen is tall (e.g. 720x1600). Squeezing it into one 640 square makes every photo on it
     * tiny, so we analyse overlapping square tiles of the frame instead.
     */
    fun tiles(W: Int, H: Int): List<android.graphics.Rect> {
        val side = min(W, H); val long = max(W, H)
        if (long <= side * 1.3f) return listOf(android.graphics.Rect(0, 0, W, H))
        val ov = side * 0.25f
        val n = kotlin.math.ceil((long - ov) / (side - ov)).toInt().coerceAtLeast(2)
        val step = (long - side).toFloat() / (n - 1)
        return (0 until n).map { i ->
            val o = (i * step).roundToInt()
            if (H >= W) android.graphics.Rect(0, o, W, o + side) else android.graphics.Rect(o, 0, o + side, H)
        }
    }

    private fun shift(list: List<Obj>, r: android.graphics.Rect): List<Obj> {
        for (o in list) {
            o.box.offset(r.left.toFloat(), r.top.toFloat())
            o.kps?.forEach { it[0] += r.left; it[1] += r.top }
            o.tile = r
        }
        return list
    }

    private fun mergeTiles(list: List<Obj>, thr: Float): List<Obj> {
        val keep = ArrayList<Obj>()
        for (d in list.sortedByDescending { it.score }) {
            // duplicate from the overlap zone: same class and mostly the same box
            val dup = keep.any { k -> k.cls == d.cls && (iou(k.box, d.box) > thr || containment(k.box, d.box) > 0.85f) }
            if (!dup) keep.add(d)
        }
        return keep
    }

    private fun containment(a: RectF, b: RectF): Float {
        val x1 = max(a.left, b.left); val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right); val y2 = min(a.bottom, b.bottom)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val small = min(a.width() * a.height(), b.width() * b.height())
        return if (small > 0) inter / small else 0f
    }

    fun detect(src: Bitmap, s: Prefs.Settings): Detections {
        refreshModels()
        val p = s.params()
        val wantGender = s.women || s.men
        val wantBodies = wantGender && s.mode != "face"
        val nudeLabels = HashSet<String>()
        if (s.nsfwExplicit) nudeLabels.addAll(NUDE_EXPLICIT)
        if (s.nsfwSuggestive) nudeLabels.addAll(NUDE_SUGGESTIVE)
        val persons = ArrayList<Obj>(); val faces = ArrayList<Obj>(); val nude = ArrayList<Obj>()
        val tiles = tiles(src.width, src.height)
        // Sequential: one model at a time keeps memory and thermal load predictable on phones
        for (r in tiles) {
            val whole = r.left == 0 && r.top == 0 && r.width() == src.width && r.height() == src.height
            val sub = if (whole) src else Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())
            // low threshold: weak detections are kept only to confirm already-hidden people (see FrameProcessor)
            if (wantBodies) persons.addAll(shift(runYolo(sub, intArrayOf(PERSON), min(p.conf, 0.15f)), r))
            if (wantGender) faces.addAll(shift(runFaces(sub, 0.55f), r))
            if (nudeLabels.isNotEmpty()) nude.addAll(shift(runNude(sub, nudeLabels, p.nudeThr), r))
            if (!whole) sub.recycle()
        }
        // Whole-frame body pass: a person taller than a tile is cut in two by the tiles; the part
        // without the face would stay visible. One extra low-res pass sees the full body.
        val bodies = if (wantBodies && tiles.size > 1)
            shift(runYolo(src, intArrayOf(PERSON), min(p.conf, 0.15f)), android.graphics.Rect(0, 0, src.width, src.height))
                .filter { it.box.height() > src.width * 0.5f }   // only people big enough to span tiles
        else emptyList()
        return Detections(mergeTiles(persons, 0.5f), bodies, mergeTiles(faces, 0.4f), mergeTiles(nude, 0.45f))
    }

    override fun close() {
        synchronized(this) { sessions.values.forEach { runCatching { it.close() } }; sessions.clear() }
    }
}
