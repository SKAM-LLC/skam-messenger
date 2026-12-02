package com.skammessenger.chats

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import java.io.Closeable
import org.json.JSONObject
import com.skammessenger.wallet.WalletUi

/** What a native action menu reads and does (NativeTextPlugin; main thread). */
internal interface ActionMenuSource {
    /** The page's open menu: {label, items:[{ref, label, icon, danger} | {sep:true}]}, or null when there is none. */
    fun mirror(done:(JSONObject?)->Unit)
    /** The item [ref] chosen (it was [label]): the page runs its own action. */
    fun tap(ref:String,label:String)
    /** Dismissed without a choice: the page closes its menu. */
    fun dismissed()
    /** The page's view on screen: [x, y, width] in pixels (the menu's place is the page's), or null. */
    fun page():IntArray? = null
}

/** A page's «⋯» menu (public/js/action-menu.js) drawn natively over the native screens, so
 * the screen under it does not flip back to the page while it is open: the same items with their icons, a destructive one
 * red, the groups apart; a choice is the page's own item (it runs its action), a tap outside or Back closes the page's
 * menu too. The page says when it is shown and when it is gone. Main thread. */
internal class NativeActionMenu private constructor(private val activity:ComponentActivity,private val source:ActionMenuSource,
                                                     private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:ActionMenuSource,onClosed:()->Unit):NativeActionMenu {
            require(Looper.myLooper()==Looper.getMainLooper())
            return NativeActionMenu(activity,source,onClosed).also { it.read() }
        }
    }
    private val ui=WalletUi(activity)
    private var dialog:android.app.Dialog?=null
    private var closed=false
    /** Set when the page's menu went away by itself (a choice or the page): no second close goes back. */
    private var quiet=false

    private fun read() {
        source.mirror { m ->
            if(closed)return@mirror
            val items=m?.optJSONArray("items")
            if(items==null || items.length()==0) { close();return@mirror }
            open(m.optString("label"),items,m.optJSONObject("at"))
        }
    }
    private fun open(label:String,items:org.json.JSONArray,at:JSONObject?) {
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(0,ui.dp(8),0,ui.dp(8)) }
        val d=android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        for(i in 0 until items.length()) {
            val o=items.optJSONObject(i) ?: continue
            if(o.optBoolean("sep")) { list.addView(View(activity).apply { setBackgroundColor(NativeChatListView.SEP) },
                LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)).apply { setMargins(0,ui.dp(6),0,ui.dp(6)) });continue }
            val ref=o.optString("ref");val text=o.optString("label");val danger=o.optBoolean("danger")
            val color=if(danger)ui.danger else ui.ink
            list.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(18),ui.dp(12),ui.dp(18),ui.dp(12));minimumHeight=ui.dp(48)
                o.optString("icon").takeIf { it.isNotEmpty() }?.let { n -> runCatching { ui.icon(n,color) }.getOrNull() }?.let { icon ->
                    addView(ImageView(activity).apply { setImageDrawable(icon) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { rightMargin=ui.dp(14) }) }
                addView(ui.text(text,16f).apply { setTextColor(color) },LinearLayout.LayoutParams(0,-2,1f))
                background=ui.pressable(0,Color.TRANSPARENT);isClickable=true;contentDescription=text
                setOnClickListener { if(closed)return@setOnClickListener;quiet=true;source.tap(ref,text);close() }
            },LinearLayout.LayoutParams(-1,-2))
        }
        val content=ScrollView(activity).apply { addView(list);isVerticalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(if(at!=null)14 else 20).toFloat()
                // A hairline edge: a shadow does not show on the dark ground (UI audit 2026-10-31: the menu melted into the chat).
                setStroke(maxOf(1,ui.dp(1)/2),android.graphics.Color.argb(38,255,255,255)) } }
        d.setContentView(content)
        d.setTitle(label);d.setCanceledOnTouchOutside(true)
        val screen=activity.resources.displayMetrics
        // The page's place: beside the button that opened it, its right edge where the page's is, kept 12 off the edges.
        val page=source.page()
        val place=if(at!=null && page!=null && at.optDouble("vw",0.0)>0) {
            val k=page[2]/at.getDouble("vw")
            val maxW=screen.widthPixels-ui.dp(24)
            content.measure(View.MeasureSpec.makeMeasureSpec(maxW,View.MeasureSpec.AT_MOST),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            val w=maxOf(content.measuredWidth,(at.optDouble("w")*k).toInt()).coerceAtMost(maxW)
            val right=page[0]+((at.optDouble("x")+at.optDouble("w"))*k).toInt()
            val x=(right-w).coerceIn(ui.dp(12),maxOf(ui.dp(12),screen.widthPixels-w-ui.dp(12)))
            val y=(page[1]+(at.optDouble("y")*k).toInt()).coerceIn(ui.dp(12),maxOf(ui.dp(12),screen.heightPixels-content.measuredHeight-ui.dp(12)))
            Triple(x,y,w)
        } else null
        d.window?.let { w -> ui.styleDialog(w);com.skammessenger.ScreenCapturePolicy.follow(activity,w)
            w.setBackgroundDrawableResource(android.R.color.transparent)
            if(place!=null) {
                // A popover, as the page's: screen coordinates, the page's light shade (.16) behind it.
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
                w.setGravity(Gravity.TOP or Gravity.START)
                w.setLayout(place.third,if(content.measuredHeight>screen.heightPixels-ui.dp(24))screen.heightPixels-ui.dp(24) else android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                w.attributes=w.attributes.apply { x=place.first;y=place.second;dimAmount=.32f }
                content.elevation=ui.dp(8).toFloat()
            } else {
                w.setGravity(Gravity.BOTTOM)
                w.setLayout(minOf(screen.widthPixels-ui.dp(24),ui.dp(420)),android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                w.attributes=w.attributes.apply { y=ui.dp(16) }
            } }
        d.setOnDismissListener { if(!quiet && !closed)source.dismissed();close() }
        dialog=d
        d.show();Motion.pop(content)
    }
    override fun close() {
        if(closed)return
        closed=true
        dialog?.let { d -> d.setOnDismissListener(null);runCatching { d.dismiss() } }
        dialog=null
        onClosed()
    }
}
