package com.satr.blur

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Runs the real models inside the emulator on test photos downloaded from the internet by CI
 * (Wikimedia Commons, pushed to the app's private folder `files/samples`). Every test photo shows
 * at least one woman and at least one man. Results are saved to `files/test-out` and pulled by CI.
 */
@RunWith(AndroidJUnit4::class)
class EngineTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val inDir = File(ctx.filesDir, "samples")
    private val outDir = File(ctx.filesDir, "test-out").apply { mkdirs() }

    private fun photos(): List<File> =
        inDir.listFiles()?.filter { it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp") }?.sortedBy { it.name } ?: emptyList()

    /** The photo as a phone would show it: 720 px wide. */
    private fun load(f: File): Bitmap {
        val b = BitmapFactory.decodeFile(f.path)
        val sc = 720f / b.width
        return Bitmap.createScaledBitmap(b, 720, (b.height * sc).toInt(), true).also { if (it !== b) b.recycle() }
    }

    private fun save(frame: Bitmap, overlay: Bitmap?, name: String) {
        val out = frame.copy(Bitmap.Config.ARGB_8888, true)
        if (overlay != null) Canvas(out).drawBitmap(overlay, null, Rect(0, 0, out.width, out.height), null)
        File(outDir, name).outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 85, it) }
    }

    private fun runSet(tag: String, s: Prefs.Settings, report: StringBuilder): List<Int> {
        val engine = SatrEngine(ctx); val fp = FrameProcessor(engine)
        val counts = ArrayList<Int>()
        for (f in photos()) {
            val frame = load(f)
            val r = fp.processStill(frame, s)
            save(frame, r.overlay, "${tag}_${f.nameWithoutExtension}.jpg")
            report.appendLine("$tag ${f.name} hidden=${r.targets} ms=${r.ms}")
            Log.i(SatrEngine.TAG, "$tag ${f.name} hidden=${r.targets} ms=${r.ms}")
            counts.add(r.targets)
        }
        engine.close()
        return counts
    }

    @Test
    fun womenAndMen() {
        assumeTrue("no test photos pushed", photos().isNotEmpty())
        val report = StringBuilder()
        val women = runSet("women", Prefs.Settings(women = true, nsfwExplicit = true), report)
        val strict = runSet("women_strict", Prefs.Settings(women = true, nsfwExplicit = true, strictness = 70), report)
        val men = runSet("men", Prefs.Settings(women = false, men = true, nsfwExplicit = false), report)
        File(outDir, "report.txt").writeText(report.toString())
        // ground truth from the file name: _wm = women and men in the photo, _w = women only
        val names = photos().map { it.nameWithoutExtension }
        val withMen = names.indices.filter { names[it].endsWith("_wm") }
        val womenOnly = names.indices.filter { names[it].endsWith("_w") }
        val n = women.size
        val menHit = withMen.count { men[it] > 0 }
        val menFalse = womenOnly.count { men[it] > 0 }
        report.appendLine("SUMMARY women-balanced ${women.count { it > 0 }}/$n, women-strict ${strict.count { it > 0 }}/$n, " +
            "men-mode hit $menHit/${withMen.size} photos with men, men-mode false alarms $menFalse/${womenOnly.size} women-only photos")
        File(outDir, "report.txt").writeText(report.toString())
        assertTrue("balanced: a woman hidden in >= 80% of photos (${women.count { it > 0 }}/$n)", women.count { it > 0 } >= (n * 0.8).toInt())
        assertTrue("strict: a woman hidden in every photo (${strict.count { it > 0 }}/$n)", strict.all { it > 0 })
        assertTrue("men mode: a man hidden in >= 70% of photos with men ($menHit/${withMen.size})", menHit >= (withMen.size * 0.7).toInt())
    }

    /** One tall phone screen made of several photos — the live path (tiles + whole-frame body pass). */
    @Test
    fun tallScreen() {
        val ph = photos(); assumeTrue(ph.size >= 3)
        val parts = ph.take(4).map { load(it) }
        val H = parts.sumOf { it.height + 12 }
        val screen = Bitmap.createBitmap(720, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(screen); c.drawColor(android.graphics.Color.WHITE); var y = 0
        parts.forEach { c.drawBitmap(it, 0f, y.toFloat(), null); y += it.height + 12 }
        val crop = Bitmap.createBitmap(screen, 0, 0, 720, minOf(H, 1600))
        val engine = SatrEngine(ctx); val fp = FrameProcessor(engine)
        val r = fp.processStill(crop, Prefs.Settings(women = true, nsfwExplicit = true))
        save(crop, r.overlay, "screen_tiled.jpg")
        File(outDir, "screen_report.txt").writeText("tiled screen 720x${crop.height} hidden=${r.targets} ms=${r.ms} tiles=${engine.tiles(720, crop.height).size}\n")
        engine.close()
        assertTrue("tall screen: women hidden", r.targets >= 2)
    }
}
