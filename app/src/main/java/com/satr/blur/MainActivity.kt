package com.satr.blur

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

class MainActivity : AppCompatActivity() {

    private lateinit var s: Prefs.Settings
    private val ui = Handler(Looper.getMainLooper())

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) {
            val i = Intent(this, CaptureService::class.java)
                .setAction(CaptureService.ACTION_START)
                .putExtra(CaptureService.EXTRA_CODE, r.resultCode)
                .putExtra(CaptureService.EXTRA_DATA, r.data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            ui.postDelayed({ refresh() }, 600)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        s = Prefs.load(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        bind()
        if (intent?.getBooleanExtra("autostart", false) == true && !CaptureService.running) ui.postDelayed({ start() }, 800)
    }

    override fun onResume() { super.onResume(); refresh(); ui.postDelayed(ticker, 1000) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(ticker) }
    private val ticker = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 1000) } }

    private fun save() { Prefs.save(this, s) }

    private fun bind() {
        fun chip(id: Int, get: () -> Boolean, set: (Boolean) -> Unit) {
            val c = findViewById<Chip>(id); c.isChecked = get()
            c.setOnCheckedChangeListener { _, v -> set(v); save() }
        }
        chip(R.id.cWomen, { s.women }) { s = s.copy(women = it) }
        chip(R.id.cMen, { s.men }) { s = s.copy(men = it) }
        chip(R.id.cNsfw, { s.nsfwExplicit }) { s = s.copy(nsfwExplicit = it) }
        chip(R.id.cSugg, { s.nsfwSuggestive }) { s = s.copy(nsfwSuggestive = it) }

        val mode = findViewById<MaterialButtonToggleGroup>(R.id.modeGroup)
        mode.check(when (s.mode) { "face" -> R.id.mFace; "whole" -> R.id.mWhole; else -> R.id.mShape })
        mode.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            s = s.copy(mode = when (id) { R.id.mFace -> "face"; R.id.mWhole -> "whole"; else -> "shape" }); save()
        }
        val style = findViewById<MaterialButtonToggleGroup>(R.id.styleGroup)
        style.check(when (s.style) { "pixel" -> R.id.sPixel; "solid" -> R.id.sSolid; else -> R.id.sBlur })
        style.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            s = s.copy(style = when (id) { R.id.sPixel -> "pixel"; R.id.sSolid -> "solid"; else -> "blur" }); save()
        }

        val inten = findViewById<Slider>(R.id.intensity)
        inten.value = s.intensity.coerceIn(5, 100).toFloat()
        val il = findViewById<TextView>(R.id.intensityLbl)
        il.text = "الشدة: ${s.intensity}%"
        inten.addOnChangeListener { _, v, _ -> il.text = "الشدة: ${v.toInt()}%" }
        inten.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(sl: Slider) {}
            override fun onStopTrackingTouch(sl: Slider) { s = s.copy(intensity = sl.value.toInt()); save() }
        })

        val gs = findViewById<MaterialSwitch>(R.id.grayscale)
        gs.isChecked = s.grayscale
        gs.setOnCheckedChangeListener { _, v -> s = s.copy(grayscale = v); save() }

        val st = findViewById<Slider>(R.id.strictness)
        st.value = (s.strictness / 5 * 5).coerceIn(0, 100).toFloat(); strictText(s.strictness)
        st.addOnChangeListener { _, v, _ -> strictText(v.toInt()) }
        st.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(sl: Slider) {}
            override fun onStopTrackingTouch(sl: Slider) { s = s.copy(strictness = sl.value.toInt()); save() }
        })

        val fps = findViewById<Slider>(R.id.fps)
        val fl = findViewById<TextView>(R.id.fpsLbl)
        fps.value = s.fps.coerceIn(2, 15).toFloat(); fl.text = "معدل التحليل: ${s.fps} إطار/ث"
        fps.addOnChangeListener { _, v, _ -> fl.text = "معدل التحليل: ${v.toInt()} إطار/ث" }
        fps.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(sl: Slider) {}
            override fun onStopTrackingTouch(sl: Slider) { s = s.copy(fps = sl.value.toInt()); save() }
        })

        findViewById<MaterialButton>(R.id.accBtn).setOnClickListener { openAccessibility() }
        findViewById<MaterialButton>(R.id.startBtn).setOnClickListener {
            if (CaptureService.running) {
                startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                ui.postDelayed({ refresh() }, 500)
            } else start()
        }
        findViewById<MaterialButton>(R.id.demoBtn).setOnClickListener { startActivity(Intent(this, DemoActivity::class.java)) }
        findViewById<MaterialButton>(R.id.modelsBtn).setOnClickListener { startActivity(Intent(this, ModelsActivity::class.java)) }
    }

    private fun strictText(v: Int) {
        val (name, hint) = when {
            v >= 85 -> "صارم جدًا" to "أعلى تغطية: يلتقط الأهداف الضعيفة والبعيدة، وقد يُخفي أشياء زائدة."
            v >= 60 -> "صارم" to "يُخفي أيضًا أي شخص لا يظهر وجهه أو لا يُعرف جنسه."
            v >= 35 -> "متوازن" to "توازن بين الدقة والتغطية. يناسب أغلب التطبيقات."
            else -> "متساهل" to "يُخفي فقط ما يتعرف عليه بثقة عالية."
        }
        findViewById<TextView>(R.id.strictLbl).text = "🛡️  الصرامة: $name"
        findViewById<TextView>(R.id.strictHint).text = hint
    }

    private fun openAccessibility() {
        AlertDialog.Builder(this)
            .setTitle("تفعيل طبقة الإخفاء")
            .setMessage("لكي يرسم ستر البلور فوق التطبيقات الأخرى (واتساب، يوتيوب، المعرض...) فعّل خدمة \"ستر — طبقة الإخفاء\" من إعدادات إمكانية الوصول.\n\nالخدمة لا تقرأ النصوص ولا محتوى الشاشة، وكل التحليل يتم على جهازك.")
            .setPositiveButton("فتح الإعدادات") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .setNegativeButton("لاحقًا", null)
            .show()
    }

    private fun start() {
        if (!s.anyTarget()) { AlertDialog.Builder(this).setMessage("اختر شيئًا واحدًا على الأقل لإخفائه.").setPositiveButton("حسنًا", null).show(); return }
        if (!SatrAccessibilityService.isEnabled(this)) {
            if (!Settings.canDrawOverlays(this)) {
                AlertDialog.Builder(this)
                    .setTitle("مطلوب إذن واحد")
                    .setMessage("فعّل \"طبقة الإخفاء\" من إمكانية الوصول (مستحسن)، أو اسمح بالظهور فوق التطبيقات (البلور سيكون بشفافية 80% بسبب قيود أندرويد).")
                    .setPositiveButton("إمكانية الوصول") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .setNeutralButton("الظهور فوق التطبيقات") { _, _ ->
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }
                    .show()
                return
            }
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun refresh() {
        val acc = SatrAccessibilityService.isEnabled(this)
        findViewById<TextView>(R.id.accState).text = if (acc) "✅ طبقة الإخفاء مفعّلة" else "⚠️ طبقة الإخفاء غير مفعّلة"
        findViewById<MaterialButton>(R.id.accBtn).visibility = if (acc) android.view.View.GONE else android.view.View.VISIBLE
        val run = CaptureService.running
        findViewById<TextView>(R.id.runState).text =
            if (run) "🟢 يعمل — آخر تحليل ${CaptureService.lastMs} ms • عناصر مخفية: ${CaptureService.lastTargets}" else "⚪ متوقف"
        findViewById<MaterialButton>(R.id.startBtn).text = if (run) "إيقاف ستر" else "تشغيل ستر"
    }
}
