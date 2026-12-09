package com.satr.blur

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color

/** User settings — same options as the browser extension. */
object Prefs {
    private const val NAME = "satr"

    data class Params(val conf: Float, val femaleThr: Float, val maleThr: Float, val unknownBlur: Boolean, val nudeThr: Float, val confirmOther: Float)

    data class Settings(
        val women: Boolean = true,
        val men: Boolean = false,
        val nsfwExplicit: Boolean = true,
        val nsfwSuggestive: Boolean = false,
        val mode: String = "shape",          // shape | face | whole
        val style: String = "blur",          // blur | pixel | solid
        val intensity: Int = 70,             // 5..100
        val grayscale: Boolean = true,
        val solidColor: Int = Color.parseColor("#1F2937"),
        val strictness: Int = 50,            // 0..100
        val fps: Int = 8,                    // analysed frames per second
    ) {
        fun params(): Params {
            val k = strictness / 100f
            return Params(
                conf = 0.5f - 0.25f * k,
                femaleThr = 0.62f - 0.24f * k,
                maleThr = 0.62f - 0.24f * k,
                unknownBlur = k >= 0.6f,
                nudeThr = 0.5f - 0.3f * k,
                // Hide a person unless the model is confident they are the *other* gender.
                // Measured on test faces: men scored >= 0.92 male, women 0.55-0.99 female, so 0.65
                // (balanced) catches ambiguous women (tilted / lying / eyes closed) without hiding men.
                confirmOther = when { k >= 0.6f -> 0.85f; k >= 0.35f -> 0.65f; else -> 0f },
            )
        }
        fun anyTarget() = women || men || nsfwExplicit || nsfwSuggestive
    }

    fun sp(ctx: Context): SharedPreferences = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun load(ctx: Context): Settings {
        val p = sp(ctx); val d = Settings()
        return Settings(
            women = p.getBoolean("women", d.women),
            men = p.getBoolean("men", d.men),
            nsfwExplicit = p.getBoolean("nsfwExplicit", d.nsfwExplicit),
            nsfwSuggestive = p.getBoolean("nsfwSuggestive", d.nsfwSuggestive),
            mode = p.getString("mode", d.mode) ?: d.mode,
            style = p.getString("style", d.style) ?: d.style,
            intensity = p.getInt("intensity", d.intensity),
            grayscale = p.getBoolean("grayscale", d.grayscale),
            solidColor = p.getInt("solidColor", d.solidColor),
            strictness = p.getInt("strictness", d.strictness),
            fps = p.getInt("fps", d.fps),
        )
    }

    fun save(ctx: Context, s: Settings) {
        sp(ctx).edit()
            .putBoolean("women", s.women).putBoolean("men", s.men)
            .putBoolean("nsfwExplicit", s.nsfwExplicit).putBoolean("nsfwSuggestive", s.nsfwSuggestive)
            .putString("mode", s.mode).putString("style", s.style)
            .putInt("intensity", s.intensity).putBoolean("grayscale", s.grayscale)
            .putInt("solidColor", s.solidColor).putInt("strictness", s.strictness).putInt("fps", s.fps)
            .apply()
    }
}
