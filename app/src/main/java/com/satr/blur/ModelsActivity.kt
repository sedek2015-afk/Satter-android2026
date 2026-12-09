package com.satr.blur

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Models & training:
 *  1) choose the model for each slot (built-in, or an imported ONNX — e.g. a gender model you trained);
 *  2) training data: the faces you labelled (from "Satter missed this", shared images or the gallery);
 *     export them as a ZIP folder for trainer/satter_train.py;
 *  3) import the trained model — it appears as an option under its slot.
 */
class ModelsActivity : AppCompatActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var slotsBox: LinearLayout
    private lateinit var dataBox: LinearLayout
    private lateinit var importMsg: TextView
    private lateinit var slotSpinner: Spinner
    private lateinit var scroll: ScrollView
    private lateinit var dataCard: View

    private val importer = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { doImport(it) } }
    private val exporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri ?: return@registerForActivityResult
        io.execute {
            val n = runCatching { contentResolver.openOutputStream(uri)!!.use { Dataset.export(this, it) } }
            runOnUiThread { toast(n.fold({ "صُدّر $it وجه إلى ملف ZIP" }, { "فشل التصدير: ${it.message}" })) }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(32)) }
        col.addView(TextView(this).apply { text = "🧠 النماذج والتدريب"; textSize = 22f; setTypeface(typeface, Typeface.BOLD) })
        col.addView(sub("اختر النموذج لكل مهمة، واجمع الصور التي أخطأ فيها ستر، ودرّب نموذجك واستورده. كل شيء على جهازك."))

        // ---- import
        col.addView(card {
            addView(heading("📥 استيراد نموذج"))
            addView(sub("ملف ‎.onnx‎ — مثلاً نموذج الجنس الذي درّبته بأداة satter_train.py. يُفحص قبل قبوله."))
            slotSpinner = Spinner(this@ModelsActivity).apply {
                adapter = ArrayAdapter(this@ModelsActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("الخانة: تلقائي من الملف") + ModelStore.SLOTS.map { it.title })
            }
            addView(slotSpinner)
            addView(button("اختر ملف ONNX") { importer.launch(arrayOf("*/*")) }.apply { id = R.id.importBtn })
            importMsg = sub(""); addView(importMsg)
        })

        slotsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(slotsBox)

        // ---- training data
        dataCard = card {
            addView(heading("📁 بيانات التدريب"))
            addView(sub("كل وجه صورة 96×96 بنفس محاذاة المحرك. اضغط على وجه لتبديل تصنيفه، أو اضغط مطوّلاً لحذفه."))
            dataBox = LinearLayout(this@ModelsActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(dataBox)
            addView(row(
                button("➕ أضف صوراً", outlined = true) { startActivity(Intent(this@ModelsActivity, LabelActivity::class.java)) },
                button("⬇️ تصدير ZIP") { exporter.launch("satter-dataset.zip") }.apply { id = R.id.exportBtn },
            ))
            addView(button("مسح الكل", outlined = true) {
                AlertDialog.Builder(this@ModelsActivity).setMessage("حذف كل بيانات التدريب؟")
                    .setPositiveButton("حذف") { _, _ -> Dataset.clear(this@ModelsActivity); renderData() }.setNegativeButton("إلغاء", null).show()
            })
            addView(sub("الالتقاط من أي تطبيق: أثناء عمل ستر اسحب الإشعار ← «📸 لم يُخفِ — أضف للتدريب». أو من المعرض/أي تطبيق: مشاركة ← ستر."))
        }
        col.addView(dataCard)

        // ---- how to train
        col.addView(card {
            addView(heading("🛠️ كيف تدرّب نموذجك"))
            addView(TextView(this@ModelsActivity).apply {
                textSize = 13f; setLineSpacing(0f, 1.25f)
                text = """1. اجمع الوجوه التي أخطأ فيها ستر وحدّد امرأة/رجل (يفضَّل 50 وجهاً أو أكثر من كل نوع).
2. صدّر ZIP وانقله إلى الحاسوب وفكّه.
3. على الحاسوب (بايثون، لا يحتاج كرت شاشة):
   pip install -r trainer/requirements.txt
   python trainer/satter_train.py satter-dataset --out my_gender.onnx --name "نموذجي"
4. انقل my_gender.onnx إلى الهاتف ← «استيراد نموذج» ← اختره تحت «تقدير الجنس».
يحجز المدرّب 20% من الوجوه للاختبار ويكتب الدقة قبل/بعد داخل النموذج؛ تظهر هنا بجانبه."""
            })
        })
        scroll = ScrollView(this).apply { addView(col) }
        setContentView(scroll)
        renderSlots(); renderData()
        // after the cards are laid out (scrolling earlier lands at 0)
        if (intent.getStringExtra("tab") == "data") scroll.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (dataCard.top > 0) { scroll.viewTreeObserver.removeOnGlobalLayoutListener(this); scroll.scrollTo(0, dataCard.top) }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("tab") == "data") scroll.post { scroll.scrollTo(0, dataCard.top) }
    }

    override fun onResume() { super.onResume(); if (::dataBox.isInitialized) { renderData(); renderSlots() } }

    // ------------------------------------------------------------------ models
    private fun renderSlots() {
        slotsBox.removeAllViews()
        val sel = ModelStore.selected(this); val all = ModelStore.all(this)
        for (s in ModelStore.SLOTS) {
            slotsBox.addView(card {
                addView(heading(s.title)); addView(sub(s.desc))
                for (m in all.filter { it.slot == s.key }) {
                    val extra = m.id.startsWith("extra:")
                    val on = sel[s.key] == m.id
                    val r = LinearLayout(this@ModelsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(6), dp(8), dp(6))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(12).toFloat(); setStroke(dp(1), if (on) Color.parseColor("#059669") else Color.parseColor("#33888888"))
                            setColor(if (on) Color.parseColor("#1A059669") else Color.TRANSPARENT)
                        }
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
                    }
                    r.addView(RadioButton(this@ModelsActivity).apply {
                        isChecked = on; isEnabled = !extra
                        setOnClickListener { ModelStore.select(this@ModelsActivity, s.key, m.id); CaptureService.instance?.requestFrameSoon(); renderSlots() }
                    })
                    val info = LinearLayout(this@ModelsActivity).apply { orientation = LinearLayout.VERTICAL }
                    val badge = when { m.builtin -> "مضمّن"; extra -> "للتنزيل"; else -> "مستورد" }
                    info.addView(TextView(this@ModelsActivity).apply { text = "${m.name}   [$badge]"; textSize = 14f; setTypeface(typeface, Typeface.BOLD) })
                    // one fact per line: mixing Latin dates/sizes and Arabic on one line garbles the bidi order
                    info.addView(sub(listOf(ModelStore.describe(m), "الحجم: %.1f MB".format(m.sizeMb),
                        if (m.created > 0) "أضيف: " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(m.created)) else "")
                        .filter { it.isNotBlank() }.joinToString("\n")))
                    r.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                    if (extra) r.addView(smallButton("تنزيل") {
                        // no INTERNET permission in Satter: the browser downloads the file, then import it here
                        AlertDialog.Builder(this@ModelsActivity).setMessage("ستر لا يتصل بالإنترنت. سيُفتح الرابط في المتصفح لتنزيل الملف (${"%.0f".format(m.sizeMb)} MB)، ثم استورده من «استيراد نموذج».")
                            .setPositiveButton("افتح الرابط") { _, _ -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.url))) }
                            .setNegativeButton("إلغاء", null).show()
                    })
                    if (!m.builtin && !extra) r.addView(smallButton("حذف") {
                        AlertDialog.Builder(this@ModelsActivity).setMessage("حذف «${m.name}»؟")
                            .setPositiveButton("حذف") { _, _ -> ModelStore.delete(this@ModelsActivity, m.id); renderSlots() }.setNegativeButton("إلغاء", null).show()
                    })
                    r.setOnClickListener { if (!extra) { ModelStore.select(this@ModelsActivity, s.key, m.id); renderSlots() } }
                    addView(r)
                }
            })
        }
    }

    private fun doImport(uri: Uri) {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "model.onnx"
        val hint = slotSpinner.selectedItemPosition.let { if (it == 0) null else ModelStore.SLOTS[it - 1].key }
        importMsg.text = "جارٍ الفحص…"
        io.execute {
            val r = ModelStore.import(this, uri, name, hint)
            runOnUiThread { showImport(r) }
        }
    }

    private fun showImport(r: ModelStore.ImportResult) {
        val m = r.model
        if (m == null) { importMsg.setTextColor(Color.parseColor("#DC2626")); importMsg.text = r.error; return }
        importMsg.setTextColor(Color.parseColor("#059669"))
        importMsg.text = "تم استيراد «${m.name}» إلى خانة «${ModelStore.SLOTS.first { it.key == m.slot }.title}». اختره من القائمة."
        renderSlots()
    }

    // ------------------------------------------------------------------ data
    private fun renderData() {
        dataBox.removeAllViews()
        val list = Dataset.list(this)
        dataBox.addView(TextView(this).apply {
            text = "${list.count { it.label == "woman" }} امرأة   ·   ${list.count { it.label == "man" }} رجل"
            textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(8), 0, dp(8))
        })
        val per = 4
        list.chunked(per).forEach { chunk ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEach { s ->
                val cell = FrameLayout(this).apply {
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    addView(ImageView(this@ModelsActivity).apply {
                        setImageBitmap(BitmapFactory.decodeFile(s.file.path)); scaleType = ImageView.ScaleType.CENTER_CROP
                        background = GradientDrawable().apply { setStroke(dp(3), Color.parseColor(if (s.label == "woman") "#EC4899" else "#0EA5E9")) }
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                    }, FrameLayout.LayoutParams(-1, dp(80)))
                    addView(TextView(this@ModelsActivity).apply {
                        text = if (s.label == "woman") "امرأة" else "رجل"; textSize = 11f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                        setBackgroundColor(Color.parseColor("#99000000"))
                    }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
                    setOnClickListener { Dataset.toggle(this@ModelsActivity, s.id); renderData() }
                    setOnLongClickListener { Dataset.delete(this@ModelsActivity, s.id); renderData(); true }
                }
                r.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
            }
            repeat(per - chunk.size) { r.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            dataBox.addView(r)
        }
    }

    // ------------------------------------------------------------------ ui helpers
    private fun card(build: LinearLayout.() -> Unit) = MaterialCardView(this).apply {
        radius = dp(18).toFloat(); useCompatPadding = true
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        addView(LinearLayout(this@ModelsActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(14)); build() })
    }
    private fun heading(t: String) = TextView(this).apply { text = t; textSize = 16f; setTypeface(typeface, Typeface.BOLD) }
    private fun sub(t: String) = TextView(this).apply { text = t; textSize = 12.5f; alpha = 0.75f; setPadding(0, dp(3), 0, dp(3)) }
    private fun button(t: String, outlined: Boolean = false, f: () -> Unit) =
        (if (outlined) MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle) else MaterialButton(this)).apply {
            text = t; setOnClickListener { f() }
        }
    private fun smallButton(t: String, f: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { text = t; textSize = 12f; minWidth = 0; setOnClickListener { f() } }
    private fun row(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }) }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    override fun onDestroy() { io.shutdown(); super.onDestroy() }
}
