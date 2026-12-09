package com.satr.blur

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Mark each face as woman / man so it can be used to fine-tune the gender model.
 * Sources: frames from the screen just before "Satter missed this" was tapped, images shared to Satter
 * (Share → Satter), or photos picked from the gallery. Only the 96×96 aligned face crop is saved.
 */
class LabelActivity : AppCompatActivity() {
    private class Item(val load: () -> Bitmap?, val source: String)
    private class Face(val box: RectF, val crop: Bitmap, val pFemale: Float, var label: String)

    private val io = Executors.newSingleThreadExecutor()
    private var engine: SatrEngine? = null
    private val items = ArrayList<Item>()
    private var idx = 0
    private var image: Bitmap? = null
    private var faces = listOf<Face>()
    private var fromScreen = false

    private lateinit var stage: Stage
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var pos: TextView
    private lateinit var frameNav: LinearLayout

    private val picker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) { items.clear(); uris.forEach { addUri(it) }; idx = 0; show() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        title = "تحديد الوجوه"
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }
        col.addView(TextView(this).apply { text = "حدّد كل وجه: امرأة أم رجل؟"; textSize = 20f; setTypeface(typeface, Typeface.BOLD) })
        col.addView(TextView(this).apply {
            text = "التصنيف المقترح من النموذج الحالي — صحّح الخطأ ثم احفظ. يُحفظ مقطع الوجه الصغير فقط، والصورة نفسها لا تُخزَّن."
            textSize = 13f; alpha = 0.75f
        })
        pos = TextView(this).apply { textSize = 12f; alpha = 0.7f; setPadding(0, dp(6), 0, 0) }
        col.addView(pos)
        stage = Stage(this).apply { onTap = { i -> cycle(i) } }
        col.addView(MaterialCardView(this).apply {
            radius = dp(16).toFloat(); useCompatPadding = true
            addView(stage, LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        frameNav = row().apply {
            addView(btn("◀ إطار أقدم", outlined = true) { if (idx > 0) { idx--; show() } }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(btn("إطار أحدث ▶", outlined = true) { if (idx < items.size - 1) { idx++; show() } }, LinearLayout.LayoutParams(0, -2, 1f))
            visibility = View.GONE
        }
        col.addView(frameNav)
        col.addView(row().apply {
            addView(btn("الكل نساء", outlined = true) { setAll("woman") }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(btn("الكل رجال", outlined = true) { setAll("man") }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        status = TextView(this).apply { textSize = 14f; setPadding(0, dp(8), 0, dp(4)) }
        col.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        col.addView(row().apply {
            addView(btn("تخطٍّ", outlined = true) { next() }.apply { id = R.id.labelSkip }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(btn("💾 حفظ") { save() }.apply { id = R.id.labelSave }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        col.addView(btn("🖼️ اختر صوراً من المعرض", outlined = true) { picker.launch("image/*") })
        col.addView(btn("📁 بيانات التدريب والنماذج", outlined = true) { startActivity(Intent(this, ModelsActivity::class.java).putExtra("tab", "data")) })
        setContentView(ScrollView(this).apply { addView(col) })

        io.execute { engine = SatrEngine(applicationContext) }
        readIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); readIntent(intent) }

    @Suppress("DEPRECATION")
    private fun readIntent(i: Intent) {
        items.clear(); idx = 0; fromScreen = false
        when {
            i.getBooleanExtra(CaptureService.EXTRA_FROM_SCREEN, false) -> {
                fromScreen = true
                val frames = CaptureService.recentFrames()
                frames.forEachIndexed { k, f -> items.add(Item({ f }, "screen -%.1fs".format((frames.size - k) * 0.7))) }
                idx = 0   // oldest: taken before the notification shade was opened
            }
            i.action == Intent.ACTION_SEND -> (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { addUri(it) }
            i.action == Intent.ACTION_SEND_MULTIPLE -> (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.forEach { addUri(it) }
            i.hasExtra("paths") -> i.getStringArrayExtra("paths")!!.forEach { p -> items.add(Item({ decode(File(p).readBytes()) }, File(p).name)) }
            i.data != null -> addUri(i.data!!)
        }
        frameNav.visibility = if (fromScreen && items.size > 1) View.VISIBLE else View.GONE
        if (items.isEmpty()) {
            status.text = if (fromScreen) "لا توجد لقطات حديثة — شغّل ستر أولاً." else "اختر صوراً من المعرض، أو شارك صورة إلى «ستر» من أي تطبيق."
            if (!fromScreen && !i.hasExtra("paths")) picker.launch("image/*")
        } else show()
    }

    private fun addUri(u: Uri) {
        items.add(Item({ contentResolver.openInputStream(u)?.use { decode(it.readBytes()) } }, "shared"))
    }

    /** Decode and shrink to at most 1280 px: faces are detected at 640 px anyway. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1; while (max(o.outWidth, o.outHeight) / (s * 2) >= 1280) s *= 2
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        val k = 1280f / max(b.width, b.height)
        return if (k < 1f) Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true).also { b.recycle() } else b
    }

    private fun show() {
        list.removeAllViews(); faces = emptyList(); stage.set(null, emptyList())
        if (idx >= items.size) { done(); return }
        pos.text = if (items.size > 1) "${idx + 1} / ${items.size}" + (if (fromScreen) " — لقطات الشاشة قبل الضغط على الإشعار" else "") else ""
        status.text = "جارٍ اكتشاف الوجوه…"
        val item = items[idx]
        io.execute {
            val bmp = runCatching { item.load() }.getOrNull()
            val res = if (bmp != null) runCatching { engine!!.faceCrops(bmp) }.getOrNull() else null
            runOnUiThread {
                if (bmp == null || res == null) { status.text = "تعذّر فتح هذه الصورة."; return@runOnUiThread }
                image = bmp
                faces = res.map { (o, c) -> Face(o.box, c, o.pFemale, if (o.pFemale >= 0.5f) "woman" else "man") }
                status.text = if (faces.isEmpty()) "لم يُكتشف أي وجه في هذه الصورة." else ""
                stage.set(bmp, faces.map { f -> f.box to f.label })
                renderFaces()
            }
        }
    }

    private fun renderFaces() {
        list.removeAllViews()
        faces.forEachIndexed { i, f ->
            val r = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            r.addView(ImageView(this).apply { setImageBitmap(f.crop); scaleType = ImageView.ScaleType.CENTER_CROP }, LinearLayout.LayoutParams(dp(64), dp(64)))
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, dp(10), 0) }
            val unsure = f.pFemale in 0.2f..0.8f
            info.addView(TextView(this).apply { text = "وجه ${i + 1}  ·  امرأة ${(f.pFemale * 100).toInt()}%" + if (unsure) "  ·  غير متأكد" else ""; textSize = 13f })
            val g = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
            val ids = mapOf("woman" to View.generateViewId(), "man" to View.generateViewId(), "skip" to View.generateViewId())
            listOf("woman" to "👩 امرأة", "man" to "👨 رجل", "skip" to "تجاهل").forEach { (k, t) ->
                g.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    id = ids.getValue(k); text = t; textSize = 12f; minWidth = 0; setPadding(dp(8), 0, dp(8), 0)
                })
            }
            g.check(ids.getValue(f.label))
            g.addOnButtonCheckedListener { _, id, checked ->
                if (checked) { f.label = ids.entries.first { it.value == id }.key; stage.set(image, faces.map { it.box to it.label }) }
            }
            info.addView(g)
            r.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            list.addView(r)
        }
    }

    private fun cycle(i: Int) {
        val f = faces.getOrNull(i) ?: return
        f.label = when (f.label) { "woman" -> "man"; "man" -> "skip"; else -> "woman" }
        stage.set(image, faces.map { it.box to it.label }); renderFaces()
    }

    private fun setAll(l: String) { faces.forEach { it.label = l }; stage.set(image, faces.map { it.box to it.label }); renderFaces() }

    private fun save() {
        val keep = faces.filter { it.label != "skip" }
        val src = items.getOrNull(idx)?.source ?: ""
        io.execute {
            keep.forEach { Dataset.add(applicationContext, it.crop, it.label, it.pFemale, src) }
            runOnUiThread { status.text = "حُفظ ${keep.size} وجه."; list.postDelayed({ next() }, 500) }
        }
    }

    /** From the screen the frames are alternatives of the same moment: one save is enough. */
    private fun next() { if (fromScreen) idx = items.size else idx++; show() }

    private fun done() {
        val n = Dataset.list(this)
        pos.text = ""
        status.text = "تم. في بيانات التدريب الآن ${n.count { it.label == "woman" }} امرأة و${n.count { it.label == "man" }} رجل."
        frameNav.visibility = View.GONE
    }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun btn(t: String, outlined: Boolean = false, f: () -> Unit) =
        (if (outlined) MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle) else MaterialButton(this)).apply {
            text = t; setOnClickListener { f() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        }

    override fun onDestroy() { io.execute { engine?.close() }; io.shutdown(); super.onDestroy() }

    /** The picture with numbered face boxes (pink = woman, blue = man, grey = skip); tap a box to change it. */
    private class Stage(ctx: Context) : View(ctx) {
        var onTap: (Int) -> Unit = {}
        private var bmp: Bitmap? = null
        private var boxes = listOf<Pair<RectF, String>>()
        private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * resources.displayMetrics.density }
        private val tag = Paint(Paint.ANTI_ALIAS_FLAG)
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13 * resources.displayMetrics.density; typeface = Typeface.DEFAULT_BOLD }
        private val dst = RectF()

        fun set(b: Bitmap?, bx: List<Pair<RectF, String>>) { bmp = b; boxes = bx; requestLayout(); invalidate() }
        private fun color(l: String) = when (l) { "woman" -> Color.parseColor("#EC4899"); "man" -> Color.parseColor("#0EA5E9"); else -> Color.GRAY }

        override fun onMeasure(w: Int, h: Int) {
            val W = MeasureSpec.getSize(w); val b = bmp
            setMeasuredDimension(W, if (b == null) (W * 0.6f).toInt() else min((W * b.height / b.width.toFloat()).toInt(), (resources.displayMetrics.heightPixels * 0.55f).toInt()))
        }

        override fun onDraw(c: Canvas) {
            val b = bmp ?: return
            val k = min(width / b.width.toFloat(), height / b.height.toFloat())
            val ox = (width - b.width * k) / 2; val oy = (height - b.height * k) / 2
            dst.set(ox, oy, ox + b.width * k, oy + b.height * k); c.drawBitmap(b, null, dst, null)
            boxes.forEachIndexed { i, (r, l) ->
                box.color = color(l); tag.color = color(l)
                val rr = RectF(ox + r.left * k, oy + r.top * k, ox + r.right * k, oy + r.bottom * k)
                c.drawRoundRect(rr, 8f, 8f, box)
                val s = "${i + 1}"; val tw = txt.measureText(s) + 16
                c.drawRoundRect(rr.right - tw, rr.top - txt.textSize - 10, rr.right, rr.top, 8f, 8f, tag)
                c.drawText(s, rr.right - tw + 8, rr.top - 6, txt)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val b = bmp ?: return false
            if (e.action != MotionEvent.ACTION_UP) return true
            val k = min(width / b.width.toFloat(), height / b.height.toFloat())
            val ox = (width - b.width * k) / 2; val oy = (height - b.height * k) / 2
            val x = (e.x - ox) / k; val y = (e.y - oy) / k
            boxes.indexOfFirst { it.first.contains(x, y) }.takeIf { it >= 0 }?.let { onTap(it) }
            return true
        }
    }
}
