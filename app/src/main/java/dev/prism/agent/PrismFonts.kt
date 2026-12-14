package dev.prism.agent

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily

internal object PrismFonts {
    private var base: Typeface? = null

    @Synchronized fun ui(context: Context, weight: Int = 400): Typeface {
        val typeface = base ?: Typeface.CustomFallbackBuilder(family(context.assets, "google-sans.ttf"))
            .addCustomFallback(family(context.assets, "noto-serif-sc.ttf"))
            .setSystemFallback("sans-serif")
            .build().also { base = it }
        return Typeface.create(typeface, weight, false)
    }

    private fun family(assets: AssetManager, file: String): FontFamily {
        val regular = Font.Builder(assets, "optical/fonts/$file")
            .setFontVariationSettings("'wght' 400").setWeight(400).build()
        val family = FontFamily.Builder(regular)
        for (weight in listOf(500, 700)) {
            family.addFont(Font.Builder(regular.buffer)
                .setFontVariationSettings("'wght' $weight").setWeight(weight).build())
        }
        return family.build()
    }
}
