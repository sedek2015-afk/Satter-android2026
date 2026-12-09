package com.satr.blur

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Training data: aligned 96×96 face crops in files/dataset/{woman,man}/<id>.png plus samples.json.
 * Only the small crop is kept — never the full screenshot or photo.
 * Export layout is identical to the browser extension, so the same trainer works for both.
 */
object Dataset {
    data class Sample(val id: String, val label: String, val file: File, val pFemale: Float, val corrected: Boolean, val source: String, val created: Long)

    private fun root(ctx: Context) = File(ctx.filesDir, "dataset").apply { mkdirs() }
    private fun index(ctx: Context) = File(root(ctx), "samples.json")

    @Synchronized
    private fun readIndex(ctx: Context): JSONArray = runCatching { JSONArray(index(ctx).readText()) }.getOrDefault(JSONArray())

    @Synchronized
    private fun writeIndex(ctx: Context, a: JSONArray) { index(ctx).writeText(a.toString()) }

    fun list(ctx: Context): List<Sample> {
        val a = readIndex(ctx); val out = ArrayList<Sample>()
        for (i in 0 until a.length()) {
            val j = a.getJSONObject(i)
            val f = File(root(ctx), j.getString("label") + "/" + j.getString("id") + ".png")
            if (f.exists()) out.add(Sample(j.getString("id"), j.getString("label"), f, j.optDouble("pFemale").toFloat(),
                j.optBoolean("corrected"), j.optString("source"), j.optLong("created")))
        }
        return out
    }

    @Synchronized
    fun add(ctx: Context, crop: Bitmap, label: String, pFemale: Float, source: String) {
        val id = UUID.randomUUID().toString()
        val d = File(root(ctx), label).apply { mkdirs() }
        File(d, "$id.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val corrected = (pFemale >= 0.5f) != (label == "woman")
        writeIndex(ctx, readIndex(ctx).put(JSONObject().apply {
            put("id", id); put("label", label); put("pFemale", pFemale.toDouble()); put("corrected", corrected)
            put("source", source); put("created", System.currentTimeMillis())
        }))
    }

    @Synchronized
    fun toggle(ctx: Context, id: String) = edit(ctx, id) { j ->
        val old = j.getString("label"); val new = if (old == "woman") "man" else "woman"
        val src = File(root(ctx), "$old/$id.png"); val dst = File(root(ctx), "$new/$id.png").apply { parentFile?.mkdirs() }
        src.renameTo(dst); j.put("label", new); j.put("corrected", (j.optDouble("pFemale") >= 0.5) != (new == "woman")); j
    }

    @Synchronized
    fun delete(ctx: Context, id: String) = edit(ctx, id) { j -> File(root(ctx), j.getString("label") + "/$id.png").delete(); null }

    @Synchronized
    fun clear(ctx: Context) { root(ctx).deleteRecursively() }

    private fun edit(ctx: Context, id: String, f: (JSONObject) -> JSONObject?) {
        val a = readIndex(ctx); val out = JSONArray()
        for (i in 0 until a.length()) { val j = a.getJSONObject(i); if (j.getString("id") == id) f(j)?.let { out.put(it) } else out.put(j) }
        writeIndex(ctx, out)
    }

    /** satter-dataset/faces/{woman,man}/ (png) + samples.json + README.txt */
    fun export(ctx: Context, os: OutputStream): Int {
        val list = list(ctx)
        ZipOutputStream(os).use { z ->
            for (s in list) { z.putNextEntry(ZipEntry("satter-dataset/faces/${s.label}/${s.id}.png")); s.file.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            val meta = JSONArray()
            list.forEach { s -> meta.put(JSONObject().apply {
                put("file", "faces/${s.label}/${s.id}.png"); put("label", s.label); put("pFemale", s.pFemale.toDouble())
                put("corrected", s.corrected); put("source", s.source); put("created", s.created)
            }) }
            z.putNextEntry(ZipEntry("satter-dataset/samples.json")); z.write(meta.toString(1).toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("satter-dataset/README.txt"))
            z.write(("Satter training data — aligned 96x96 face crops (exported from the Android app).\n" +
                "Train:  python trainer/satter_train.py satter-dataset --out my_gender.onnx\n" +
                "Then in the app: Models & training → Import model.\n").toByteArray())
            z.closeEntry()
        }
        return list.size
    }
}
