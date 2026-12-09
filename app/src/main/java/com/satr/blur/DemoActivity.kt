package com.satr.blur

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * A plain "other app" screen to try the overlay on: shows photos and loops videos.
 * Sources: files in the app's private folder `samples/` (the CI pushes internet test media there),
 * or photos/videos the user picks from the gallery (system picker — no storage permission needed).
 */
class DemoActivity : AppCompatActivity() {

    private lateinit var col: LinearLayout

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data ?: return@registerForActivityResult
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
        data.data?.let { uris.add(it) }
        uris.forEach { u -> if (contentResolver.getType(u)?.startsWith("video") == true) addVideo(u) else addImage(u) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        col.addView(TextView(this).apply { text = "شاشة تجربة — صور وفيديو"; textSize = 18f; setPadding(0, 0, 0, 12) })
        col.addView(Button(this).apply { text = "اختر صورًا أو فيديو من المعرض"; setOnClickListener { pick() } })

        val dir = File(filesDir, "samples")
        val files = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
        // videos first so the CI screenshot shows a playing video at the top
        files.filter { it.extension.lowercase() in setOf("mp4", "webm", "mkv", "3gp") }.forEach { addVideo(Uri.fromFile(it)) }
        files.filter { it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp") }.forEach { addImage(Uri.fromFile(it)) }
        if (files.isEmpty()) col.addView(TextView(this).apply { text = "لا توجد ملفات تجربة — اختر من المعرض."; setPadding(0, 24, 0, 0) })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun pick() {
        val i = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES).putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10)
                else Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        picker.launch(i)
    }

    private fun addImage(u: Uri) {
        val bmp = runCatching { contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it) } }.getOrNull() ?: return
        col.addView(ImageView(this).apply {
            setImageBitmap(bmp); adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 18 }
        })
    }

    private fun addVideo(u: Uri) {
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.widthPixels * 9 / 16)).apply { bottomMargin = 18 }
        }
        val v = VideoView(this)
        box.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        v.setVideoURI(u)
        v.setOnPreparedListener { mp -> mp.isLooping = true; mp.setVolume(0f, 0f); v.start() }
        col.addView(box)
    }
}
