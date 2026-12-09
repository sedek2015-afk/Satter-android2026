package com.satr.blur

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipFile

/**
 * Model selection, labelling and training-data export, on the internet test photos pushed by CI.
 * CI then trains a gender model on the exported ZIP on the host (trainer/satter_train.py), pushes it back
 * and runs [tunedModel] with `-e tuned /data/local/tmp/my_gender.onnx`.
 */
@RunWith(AndroidJUnit4::class)
class FeaturesTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val outDir = File(ctx.filesDir, "test-out").apply { mkdirs() }
    private val photos = File(ctx.filesDir, "samples").listFiles()?.filter { it.extension == "jpg" }?.sortedBy { it.name } ?: emptyList()

    private fun load(f: File): Bitmap = BitmapFactory.decodeFile(f.path).let { b ->
        val k = 1280f / maxOf(b.width, b.height); if (k < 1) Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true) else b
    }

    private fun log(s: String) { Log.i(SatrEngine.TAG, s); File(outDir, "features.txt").appendText(s + "\n") }

    @Test
    fun labelAndExport() {
        assumeTrue("no test photos pushed", photos.isNotEmpty())
        Dataset.clear(ctx)
        val engine = SatrEngine(ctx)
        for (f in photos) {
            val faces = engine.faceCrops(load(f))
            // the label screen's suggestion, corrected by the ground truth in the file name for women-only photos
            faces.forEach { (o, crop) ->
                val label = if (f.name.contains("_w.") || o.pFemale >= 0.5f) "woman" else "man"
                assertEquals(96, crop.width)
                Dataset.add(ctx, crop, label, o.pFemale, f.name)
            }
            log("label ${f.name}: ${faces.size} faces " + faces.joinToString { "%.2f".format(it.first.pFemale) })
        }
        engine.close()
        val list = Dataset.list(ctx)
        val w = list.count { it.label == "woman" }; val m = list.count { it.label == "man" }
        log("dataset women=$w men=$m")
        assertTrue("need faces of both kinds", w > 0 && m > 0)

        // toggle + delete work on the index and the files
        val first = list.first()
        Dataset.toggle(ctx, first.id); assertTrue(Dataset.list(ctx).first { it.id == first.id }.label != first.label)
        Dataset.toggle(ctx, first.id)

        val zip = File(outDir, "satter-dataset.zip")
        val n = zip.outputStream().use { Dataset.export(ctx, it) }
        val names = ZipFile(zip).use { z -> z.entries().toList().map { it.name } }
        log("zip: $n crops, ${names.size} entries")
        assertEquals(w + m, names.count { it.endsWith(".png") })
        assertTrue(names.contains("satter-dataset/samples.json"))
    }

    @Test
    fun importValidateSelect() {
        // the built-in gender model, imported as a user file: slot found from its outputs
        val f = File(ctx.cacheDir, "ga.onnx"); ctx.assets.open("models/genderage.onnx").use { i -> f.outputStream().use { i.copyTo(it) } }
        val r = ModelStore.importFile(ctx, f, "ga.onnx", null)
        assertNotNull(r.error, r.model); val gm = r.model!!; assertEquals("gender", gm.slot)
        // a gender model in the face slot is refused
        val bad = ModelStore.importFile(ctx, f, "ga.onnx", "face")
        assertNull(bad.model); log("wrong slot refused: ${bad.error}")
        // a file that is not ONNX is refused
        val junk = File(ctx.cacheDir, "junk.onnx").apply { writeText("not a model") }
        assertNull(ModelStore.importFile(ctx, junk, "junk.onnx", null).model)

        ModelStore.select(ctx, "gender", gm.id)
        val engine = SatrEngine(ctx)
        if (photos.isNotEmpty()) FrameProcessor(engine).processStill(load(photos.first()), Prefs.Settings())
        assertEquals(gm.id, engine.currentModels()["gender"])
        // deleting the selected model falls back to the built-in one
        ModelStore.delete(ctx, gm.id)
        assertEquals("builtin:genderage", ModelStore.selected(ctx)["gender"])
        engine.refreshModels(); assertEquals("builtin:genderage", engine.currentModels()["gender"])
        engine.close()
        log("import/select/delete OK")
    }

    /** Runs only when CI passes a model trained on the exported ZIP. */
    @Test
    fun tunedModel() {
        val path = InstrumentationRegistry.getArguments().getString("tuned")
        assumeTrue("no tuned model passed", path != null && File(path).exists())
        val r = ModelStore.importFile(ctx, File(path!!), "my_gender.onnx", null)
        assertNotNull(r.error, r.model)
        val m = r.model!!
        assertEquals("gender", m.slot)
        log("tuned model imported: ${m.name} — ${ModelStore.describe(m)}")
        val s = Prefs.Settings()
        val counts = HashMap<String, IntArray>()
        for ((tag, id) in listOf("builtin" to "builtin:genderage", "tuned" to m.id)) {
            ModelStore.select(ctx, "gender", id)
            val engine = SatrEngine(ctx); val fp = FrameProcessor(engine)
            counts[tag] = photos.map { f -> fp.processStill(load(f).let { b -> Bitmap.createScaledBitmap(b, 720, b.height * 720 / b.width, true) }, s).targets }.toIntArray()
            assertEquals(id, engine.currentModels()["gender"])
            engine.close()
        }
        photos.forEachIndexed { i, f -> log("hidden ${f.name}: built-in=${counts["builtin"]!![i]} tuned=${counts["tuned"]!![i]}") }
        // keep the tuned model selected for the screenshots that follow
    }
}
