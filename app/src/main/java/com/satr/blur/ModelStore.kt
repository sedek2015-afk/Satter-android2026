package com.satr.blur

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Which model runs in each slot (person / face / gender / nudity).
 *  - builtin:<name>  shipped in assets/models
 *  - user:<uuid>     an ONNX file the user imported (e.g. a gender model trained with trainer/satter_train.py),
 *                    copied to files/models/user/<uuid>.onnx with a .json sidecar
 * The app has no INTERNET permission: the larger "extra" models are opened in the browser and then imported.
 */
object ModelStore {
    data class Slot(val key: String, val title: String, val desc: String)
    data class Model(
        val id: String, val slot: String, val name: String, val note: String,
        val sizeMb: Double, val builtin: Boolean, val url: String? = null, val meta: JSONObject? = null, val created: Long = 0,
    )

    val SLOTS = listOf(
        Slot("person", "كشف الأشخاص", "يكتشف الأشخاص وحدود أجسامهم (قناع)"),
        Slot("face", "كشف الوجوه", "يكتشف الوجوه و5 نقاط مميزة"),
        Slot("gender", "تقدير الجنس", "احتمال أن يكون الوجه لامرأة — هذا ما يُدرَّب على بياناتك"),
        Slot("nudity", "كشف العري", "مناطق العري الصريح والإيحائي"),
    )
    private const val EXTRA = "https://github.com/sedek2015-afk/Satter-Web2027-extention/raw/main/models-extra/"
    val BUILTIN = listOf(
        Model("builtin:yolo11n-seg", "person", "YOLO11n-seg", "سريع — الافتراضي", 11.2, true),
        Model("builtin:det_500m", "face", "SCRFD-500M", "سريع — الافتراضي", 2.5, true),
        Model("builtin:genderage", "gender", "InsightFace genderage", "الافتراضي", 1.3, true),
        Model("builtin:nudenet320n", "nudity", "NudeNet 320n", "الافتراضي", 12.2, true),
    )
    /** Not shipped: the user downloads the file in the browser, then imports it. */
    val EXTRA_MODELS = listOf(
        Model("extra:yolo11s-seg", "person", "YOLO11s-seg (أدق)", "أدق في الأشخاص الصغار والمتداخلين، أبطأ نحو 2.5×", 40.6, false, EXTRA + "yolo11s-seg.onnx"),
        Model("extra:det_10g", "face", "SCRFD-10G (أدق)", "يلتقط الوجوه الصغيرة والجانبية، أبطأ", 16.9, false, EXTRA + "det_10g.onnx"),
    )
    val DEFAULTS = BUILTIN.associate { it.slot to it.id }

    private fun dir(ctx: Context) = File(ctx.filesDir, "models/user").apply { mkdirs() }
    fun file(ctx: Context, id: String) = File(dir(ctx), id.removePrefix("user:") + ".onnx")

    fun selected(ctx: Context): Map<String, String> {
        val p = Prefs.sp(ctx)
        return SLOTS.associate { s ->
            val id = p.getString("model_${s.key}", null) ?: DEFAULTS.getValue(s.key)
            // a deleted user model falls back to the built-in one
            s.key to (if (id.startsWith("user:") && !file(ctx, id).exists()) DEFAULTS.getValue(s.key) else id)
        }
    }

    fun select(ctx: Context, slot: String, id: String) { Prefs.sp(ctx).edit().putString("model_$slot", id).apply() }

    fun userModels(ctx: Context): List<Model> = dir(ctx).listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { f ->
        runCatching {
            val j = JSONObject(f.readText())
            Model(j.getString("id"), j.getString("slot"), j.getString("name"), j.optString("note"),
                j.optDouble("sizeMb", 0.0), false, meta = j.optJSONObject("meta"), created = j.optLong("created"))
        }.getOrNull()
    }.sortedBy { it.created }

    fun all(ctx: Context) = BUILTIN + EXTRA_MODELS + userModels(ctx)

    fun delete(ctx: Context, id: String) {
        file(ctx, id).delete(); File(dir(ctx), id.removePrefix("user:") + ".json").delete()
        selected(ctx).filterValues { it == id }.keys.forEach { select(ctx, it, DEFAULTS.getValue(it)) }
    }

    fun bytes(ctx: Context, id: String): ByteArray =
        if (id.startsWith("user:")) file(ctx, id).readBytes()
        else ctx.assets.open("models/${id.substringAfter(':')}.onnx").use { it.readBytes() }

    // ------------------------------------------------------------------ validation
    /** Does a session's output shape fit a slot? Same rules as the browser extension. */
    fun fits(slot: String, s: OrtSession): String? {
        val outs = s.outputInfo.values.map { (it.info as? TensorInfo)?.shape ?: longArrayOf() }
        return when (slot) {
            "person" -> if (outs.size >= 2 && outs[0].size == 3 && outs[1].size == 4 && outs[0][1] > 4 + outs[1][1]) null
                        else "يُتوقَّع مخرجان: اكتشافات [1,4+فئات+32,N] وأقنعة [1,32,P,P]"
            "face" -> if (outs.size == 9) null else "يُتوقَّع 9 مخرجات (SCRFD)"
            "gender" -> if (outs.isNotEmpty() && (outs[0].lastOrNull() ?: 0L) >= 2L && s.inputInfo.size == 1) null
                        else "يُتوقَّع مخرج واحد أوله احتمالا امرأة/رجل"
            "nudity" -> if (outs.size == 1 && outs[0].size == 3 && outs[0][1] == 22L) null else "يُتوقَّع مخرج [1,22,N] (NudeNet)"
            else -> "خانة غير معروفة"
        }
    }

    class ImportResult(val model: Model?, val error: String?)

    /**
     * Copy an ONNX file into the app, read its "satter" metadata (written by the trainer) to find its slot,
     * open it with ONNX Runtime and check its outputs fit the slot. [slotHint] = null means "from the file".
     */
    fun import(ctx: Context, uri: Uri, displayName: String, slotHint: String?): ImportResult {
        val id = "user:" + UUID.randomUUID()
        val dst = file(ctx, id)
        try {
            ctx.contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { i.copyTo(it) } }
            return register(ctx, id, dst, displayName, slotHint)
        } catch (t: Throwable) {
            dst.delete(); return ImportResult(null, "تعذّرت قراءة الملف: ${t.message}")
        }
    }

    fun importFile(ctx: Context, src: File, displayName: String, slotHint: String?): ImportResult {
        val id = "user:" + UUID.randomUUID()
        val dst = file(ctx, id); src.copyTo(dst, true)
        return register(ctx, id, dst, displayName, slotHint)
    }

    private fun register(ctx: Context, id: String, dst: File, displayName: String, slotHint: String?): ImportResult {
        val env = OrtEnvironment.getEnvironment()
        val sess = try { env.createSession(dst.path, OrtSession.SessionOptions()) } catch (t: Throwable) {
            dst.delete(); return ImportResult(null, "ليس ملف ONNX صالحاً: ${t.message?.take(120)}")
        }
        sess.use { s ->
            val meta = runCatching { s.metadata.customMetadata["satter"]?.let { JSONObject(it) } }.getOrNull()
            val slot = slotHint ?: meta?.optString("slot")?.takeIf { it.isNotEmpty() }
                ?: SLOTS.map { it.key }.firstOrNull { fits(it, s) == null }
                ?: run { dst.delete(); return ImportResult(null, "لم أتعرّف على نوع النموذج — اختر الخانة يدوياً") }
            fits(slot, s)?.let { err ->
                dst.delete(); return ImportResult(null, "لم يُقبل النموذج: $err (خانة «${SLOTS.first { it.key == slot }.title}»)")
            }
            val name = meta?.optString("name")?.takeIf { it.isNotEmpty() } ?: displayName.removeSuffix(".onnx")
            val m = Model(id, slot, name, "", dst.length() / 1048576.0, false, meta = meta, created = System.currentTimeMillis())
            File(dir(ctx), id.removePrefix("user:") + ".json").writeText(JSONObject().apply {
                put("id", id); put("slot", slot); put("name", name); put("sizeMb", m.sizeMb); put("created", m.created)
                if (meta != null) put("meta", meta)
            }.toString())
            return ImportResult(m, null)
        }
    }

    /** "دقة الاختبار: 59% ← 100% (8 وجوه) · دُرّب على 40 امرأة و35 رجلاً" from the trainer's metadata. */
    fun describe(m: Model): String {
        val j = m.meta ?: return m.note
        val parts = ArrayList<String>()
        j.optJSONObject("samples")?.let { parts.add("دُرّب على ${it.optInt("woman")} امرأة و${it.optInt("man")} رجل") }
        j.optJSONObject("validation")?.let { v ->
            if (v.has("acc_after")) parts.add("دقة الاختبار قبل ${(v.optDouble("acc_before") * 100).toInt()}٪ وبعد ${(v.optDouble("acc_after") * 100).toInt()}٪ على ${v.optInt("n")} وجه")
        }
        return parts.joinToString(" · ")
    }
}
