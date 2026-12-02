package com.skammessenger.wallet

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import androidx.core.content.res.ResourcesCompat
import com.skammessenger.R
import java.util.concurrent.ConcurrentHashMap

/**
 * The app's Golos faces with Noto Color Emoji for emoji: Golos first, then the Noto colour font (res/font/noto_color_emoji.ttf,
 * CBDT, SIL OFL 1.1 - credited in «Лицензии открытого ПО»; its own variation table takes the U+FE0F sequences), then the
 * system's fonts for everything else. Custom fallbacks need Android 10; before it the plain Golos face (system emoji).
 * One typeface per face for the whole process, the emoji family built once and shared.
 */
object AppFonts {
    private val faces=ConcurrentHashMap<Int,Typeface>()
    @Volatile private var emoji:FontFamily?=null

    fun get(context:Context,res:Int):Typeface=faces[res] ?: build(context.applicationContext ?: context,res).also { faces.putIfAbsent(res,it) }

    private fun build(context:Context,res:Int):Typeface {
        val golos=requireNotNull(ResourcesCompat.getFont(context,res))
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.Q) return golos
        return runCatching {
            val main=FontFamily.Builder(Font.Builder(context.resources,res).build()).build()
            Typeface.CustomFallbackBuilder(main)
                .addCustomFallback(emojiFamily(context))
                .setSystemFallback("sans-serif")
                .build()
        }.getOrElse { golos }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun emojiFamily(context:Context):FontFamily=emoji ?: synchronized(this) {
        emoji ?: FontFamily.Builder(Font.Builder(context.resources,R.font.noto_color_emoji).build()).build().also { emoji=it }
    }
}
