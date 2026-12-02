package com.skammessenger.chats

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.skammessenger.wallet.WalletUi

/** Every sheet from the bottom alike - the screen's whole width, only its top corners rounded, a
 * handle bar at its top (UI audit 2026-11-01: some had a handle, some not, some all four corners rounded at the screen's
 * edge). Main thread. */
internal object SheetLook {
    /** The sheet's ground: [fill] with its two top corners rounded. */
    fun background(ui:WalletUi,fill:Int=ui.surface)=GradientDrawable().apply {
        setColor(fill);val r=ui.dp(24).toFloat();cornerRadii=floatArrayOf(r,r,r,r,0f,0f,0f,0f) }
    /** The handle bar (decoration only: the sheet closes by Back, a tap outside or its own buttons). */
    fun handle(context:Context,ui:WalletUi):View=View(context).apply {
        background=GradientDrawable().apply { setColor(SkamTheme.alpha(ui.muted,.45f));cornerRadius=ui.dp(2).toFloat() }
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun handleParams(ui:WalletUi,topPadding:Int)=LinearLayout.LayoutParams(ui.dp(36),ui.dp(4)).apply {
        gravity=Gravity.CENTER_HORIZONTAL;topMargin=ui.dp(10)-topPadding;bottomMargin=ui.dp(10) }
    /** [sheet] as every sheet: its ground and the handle as its first row, 10 dp under its top edge whatever its padding. */
    fun apply(sheet:LinearLayout,ui:WalletUi,fill:Int=ui.surface) {
        sheet.background=background(ui,fill)
        sheet.addView(handle(sheet.context,ui),0,handleParams(ui,sheet.paddingTop))
    }
}
