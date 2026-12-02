package com.skammessenger.chats

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.R

/** What «Оформление чатов» reads and does (NativeTextPlugin; chat-appearance.js keeps it). Main thread. */
internal interface AppearanceSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** {color, background, scale, photo, colors:[{id, label, color}]}, or null. */
    fun state(done:(JSONObject?)->Unit)
    /** Any of color, background, scale; [done] false: not kept. */
    fun change(change:JSONObject,done:(Boolean)->Unit)
    fun reset(done:(Boolean)->Unit)
    fun undo(done:(Boolean)->Unit)
    /** The wallpaper photo from the phone (the page keeps it, then the background is «Фото»). */
    fun pickPhoto()
    /** A new theme is this run's (SkamTheme.choose): the open screens are drawn again in it, this one among them. */
    fun themeChosen()
}

/** Settings → «Оформление чатов» natively, the page section's controls
 * (screens.js «Вид» text size + chat-appearance.js renderChatAppearance): the text size, the colour of the own messages, the
 * background (the photo picked here) with the «Матрица 3D» settings, a preview, and the reset that can be undone. */
internal class NativeAppearanceScreen private constructor(activity:ComponentActivity,private val source:AppearanceSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_chats,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:AppearanceSource,onClosed:()->Unit)=NativeAppearanceScreen(activity,source,onClosed).also { it.mount() }
        /** The page's own place (how far it is scrolled down) across a theme change. */
        private var carriedPlace=0
        /** The state the screen before a theme change showed: the new one draws it at once, at its place, under the fading old
         * look. */
        private var carriedState:JSONObject?=null
    }
    /** Where the page stood on the screen before a theme change; 0 once this screen stands there. */
    private var place=carriedPlace.also { carriedPlace=0 }
    private var st:JSONObject?=carriedState.also { carriedState=null }
    private var read=st!=null
    private var undoUntil=0L
    private val undoEnd=Runnable { if(!isClosed)render() }

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start() { if(read)render();reload() }
    // Back from the photo picker: the page keeps the photo a moment later.
    // The lifecycle tells a screen just opened that the app is resumed too: that is no return from the picker.
    override fun resumed() { if(android.os.SystemClock.elapsedRealtime()-openedAt<1500)return
        if(read) { main.postDelayed({ if(!isClosed)reload() },700);main.postDelayed({ if(!isClosed)reload() },1800) } }
    private val openedAt=android.os.SystemClock.elapsedRealtime()
    private fun reload()=source.state { r -> if(isClosed)return@state;read=true;st=r;render() }
    /** The page kept a new wallpaper (the plugin tells it). */
    fun refresh() { if(!isClosed && read)reload() }
    // One change at a time (review 2026-10-21: a double tap reset twice and lost the undo; quick +/− lost steps).
    private fun change(c:JSONObject) {
        if(busy)return
        busy=true;render()
        source.change(c) { ok -> if(isClosed)return@change;busy=false;if(!ok)toast(s(R.string.look_save_failed));reload() }
    }

    override fun render() {
        // Every drawing keeps the page where it stands (a change draws it again, and the cards went away for a moment, so the
        // page fell back to its top); a theme change brings the place of the screen before.
        val keepY=if(place>0)place else pagePlace()
        body.removeAllViews()
        if(!read)return
        val v=st
        if(v==null) { note(s(R.string.notif_read_failed));return }
        // The live preview first, then the text size
        // on a slider, the colours ticked, the backgrounds as tiles one tap away.
        // At least 170 dp, taller with a big text size (2026-11-19: at 2.0× the outgoing sample was cut off).
        body.addView(preview(v).apply { minimumHeight=ui.dp(170) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(4) })
        // The text size right under the preview, then the themes.
        val size=group(R.string.look_text_size)
        val scale=v.optDouble("scale",1.0)
        val sizeValue=ui.text(String.format(java.util.Locale.ROOT,"%.1f×",scale),15f,secondary=true)
        size.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10))
            addView(ui.text("A",13f).apply { contentDescription=s(R.string.look_smaller) })
            addView(SeekBar(activity).apply {
                max=13;progress=Math.round((scale-.7)*10).toInt().coerceIn(0,13);contentDescription=s(R.string.look_text_size)
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b:SeekBar?,p:Int,user:Boolean) { sizeValue.text=String.format(java.util.Locale.ROOT,"%.1f×",.7+p/10.0)
                        if(user && !b!!.isPressed)change(JSONObject().put("scale",Math.round((.7+p/10.0)*10)/10.0)) }
                    override fun onStartTrackingTouch(b:SeekBar?) {}
                    override fun onStopTrackingTouch(b:SeekBar?) { val p=b?.progress ?: return;change(JSONObject().put("scale",Math.round((.7+p/10.0)*10)/10.0)) }
                })
            },LinearLayout.LayoutParams(0,-2,1f).apply { setMargins(ui.dp(8),0,ui.dp(8),0) })
            addView(ui.text("A",22f).apply { contentDescription=s(R.string.look_bigger) })
            addView(sizeValue,LinearLayout.LayoutParams(ui.dp(48),-2).apply { leftMargin=ui.dp(10) })
        })
        themes()
        // The own messages' colour: the chosen one ringed and ticked.
        val colours=group(R.string.look_color)
        val swatches=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(10),ui.dp(12),ui.dp(10),ui.dp(6)) }
        val list=v.optJSONArray("colors")
        for(i in 0 until (list?.length() ?: 0)) {
            val c=list!!.optJSONObject(i) ?: continue
            val id=c.optString("id");val hex=c.optString("color").takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) }
            val on=id==v.optString("color")
            swatches.addView(FrameLayout(activity).apply {
                background=(if(hex==null)own() else GradientDrawable().apply { setColor(Color.parseColor(hex)) }).apply { shape=GradientDrawable.OVAL
                    setStroke(ui.dp(if(on)3 else 1),if(on)ui.accent else NativeChatListView.SEP) }
                if(on)addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon("check",Color.WHITE)) },FrameLayout.LayoutParams(ui.dp(20),ui.dp(20),Gravity.CENTER))
                contentDescription=c.optString("label")+if(on)", "+s(R.string.notif_on) else "";isClickable=true
                // Ticked at once; the read after the change confirms it (or puts the old one back when it was not kept).
                setOnClickListener { if(!on && !busy) { v.put("color",id);change(JSONObject().put("color",id)) } }
            },LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)).apply { setMargins(ui.dp(4),0,ui.dp(8),0) })
        }
        colours.addView(android.widget.HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled=false;addView(swatches) })
        colours.addView(View(activity),LinearLayout.LayoutParams(1,ui.dp(10)))
        // No chat backgrounds at all (the matrix gone too, after the photo and the others on 10-26) - the
        // chat stands on the theme's own ground.
        // The reset, undone for a few seconds.
        val reset=group(null)
        if(android.os.SystemClock.elapsedRealtime()<undoUntil)
            row(reset,s(R.string.look_reset_done),s(R.string.look_undo),null) { undoUntil=0L;main.removeCallbacks(undoEnd);busy=true;render()
                source.undo { ok -> if(isClosed)return@undo;busy=false;if(!ok)toast(s(R.string.look_undo_failed));reload() } }
        else row(reset,s(R.string.look_reset),null,null,danger=true) {
            busy=true;render()
            source.reset { ok -> if(isClosed)return@reset;busy=false
                if(ok) { undoUntil=android.os.SystemClock.elapsedRealtime()+6000;main.removeCallbacks(undoEnd);main.postDelayed(undoEnd,6050) } else toast(s(R.string.look_save_failed))
                reload() } }
        folders()
        eco()
        // The place carried over a theme change is kept until the page really stands there: a second drawing right after the
        // first (its state read again) found the page still at its top and took that.
        placePage(keepY) { place=0 }
    }
    /** The folders over the chat list on or off (ChatFolders). */
    private fun folders() {
        val card=group(R.string.folder_settings)
        row(card,s(R.string.folder_switch),null,ChatFolders.on(activity)) { v -> ChatFolders.set(activity,v==true);render() }
    }
    /** The eco mode here at the very bottom (no item of its own) - a switch and a slider for the charge it
     * turns on at (EcoMode: this phone's, never on by force; it stays off while the phone charges). */
    private fun eco() {
        EcoMode.refresh(activity)
        val card=group(R.string.settings_eco)
        val threshold=EcoMode.threshold(activity)
        row(card,s(R.string.eco_switch),null,EcoMode.auto(activity)) { v -> EcoMode.setAuto(activity,v==true);render() }
        val value=ui.text(s(R.string.eco_at,threshold),15f,secondary=true)
        val state=ui.text(ecoState(),13f,secondary=true).apply { setPadding(ui.dp(14),0,ui.dp(14),ui.dp(12)) }
        card.addView(ui.text(s(R.string.eco_threshold),15f).apply { setPadding(ui.dp(14),ui.dp(10),ui.dp(14),0) })
        card.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(4),ui.dp(14),ui.dp(10))
            addView(SeekBar(activity).apply {
                max=(EcoMode.MAX-EcoMode.MIN)/EcoMode.STEP;progress=(threshold-EcoMode.MIN)/EcoMode.STEP;contentDescription=s(R.string.eco_threshold)
                setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b:SeekBar?,p:Int,user:Boolean) { value.text=s(R.string.eco_at,EcoMode.MIN+p*EcoMode.STEP) }
                    override fun onStartTrackingTouch(b:SeekBar?) {}
                    override fun onStopTrackingTouch(b:SeekBar?) { val p=b?.progress ?: return
                        EcoMode.setThreshold(activity,EcoMode.MIN+p*EcoMode.STEP);state.text=ecoState() }
                })
            },LinearLayout.LayoutParams(0,-2,1f))
            addView(value,LinearLayout.LayoutParams(ui.dp(52),-2).apply { leftMargin=ui.dp(8) })
        })
        card.addView(state)
    }
    private fun ecoState():String { val level=EcoMode.level
        return if(level<0)"" else s(if(EcoMode.active)R.string.eco_now_on else R.string.eco_now_off,level) }
    /** Two sample bubbles over the theme's ground (the page's .chat-appearance-preview). */
    private fun preview(v:JSONObject):View {
        // The chat's own ground: the theme's, as every chat now stands on it.
        val box=FrameLayout(activity).apply { clipToOutline=true
            background=RoundedGround(FlameGround(activity,ui.theme,live=false),ui.dp(18).toFloat())
            // A hairline edge: on «Мята» the preview's ground is the screen's own, and it read as an empty gap (2026-11-01).
            foreground=GradientDrawable().apply { cornerRadius=ui.dp(18).toFloat();setStroke(maxOf(1,ui.dp(1)),ui.theme.line) } }
        // The colour chosen, or the theme's own bubbles (each a fade between two shades in a gradient theme).
        val chosen=list(v).firstOrNull { it.first==v.optString("color") }?.second
        val scale=v.optDouble("scale",1.0).toFloat()
        fun bubble(text:String,mine:Boolean)=ui.text(text,15f*scale).apply {
            setPadding(ui.dp(14),ui.dp(9),ui.dp(14),ui.dp(9));if(mine)setTextColor(Color.WHITE)
            background=(if(mine && chosen!=null)GradientDrawable().apply { setColor(chosen) } else if(mine)own()
                else fade(ui.theme.bubbleIn,ui.theme.bubbleInB)).apply { cornerRadius=ui.dp(18).toFloat() } }
        box.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(14),ui.dp(12),ui.dp(14))
            addView(bubble(s(R.string.look_sample_in),false),LinearLayout.LayoutParams(-2,-2))
            addView(bubble(s(R.string.look_sample_out),true),LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.END;topMargin=ui.dp(10) })
        },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        box.contentDescription=s(R.string.look_preview_label);box.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
        return box
    }
    /** The colours offered: id → the colour, null for «Как в теме» (the theme's own bubble). */
    private fun list(v:JSONObject):List<Pair<String,Int?>> {
        val a=v.optJSONArray("colors") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { c -> c.optString("id") to (c.optString("color").takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) }?.let { Color.parseColor(it) }) } }
    }
    /** Top-left to bottom-right from [a] to [b] (one colour when they are the same). */
    private fun fade(a:Int,b:Int)=if(a==b)GradientDrawable().apply { setColor(a) } else GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(a,b))
    /** The own messages in the theme's colour. */
    private fun own()=fade(ui.theme.out,ui.theme.outB)

    /** The themes, each a small picture of itself - its ground, a bubble of
     * the others' and an own one, its accent - and its name; the theme of this run ringed and ticked. A tap
     * puts another one on at once, every open screen drawn again in it (no restart, no code to enter again). */
    private fun themes() {
        val card=group(R.string.look_theme)
        // Three themes share the card's width evenly, no scrolling.
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(6),ui.dp(16),ui.dp(6),ui.dp(12)) }
        val now=ui.theme.id
        for(p in SkamTheme.ALL) {
            val on=p.id==now
            val radius=ui.dp(14).toFloat()
            val picture=FrameLayout(activity).apply {
                background=RoundedGround(FlameGround(activity,p,live=false),radius)
                fun pill(fill:android.graphics.drawable.Drawable,w:Int,end:Boolean,top:Int)=addView(View(activity).apply { background=fill },
                    FrameLayout.LayoutParams(ui.dp(w),ui.dp(11),Gravity.TOP or if(end)Gravity.END else Gravity.START).apply { setMargins(ui.dp(7),ui.dp(top),ui.dp(7),0) })
                pill(fade(p.bubbleIn,p.bubbleInB).apply { cornerRadius=ui.dp(6).toFloat() },38,false,14)
                pill(fade(p.out,p.outB).apply { cornerRadius=ui.dp(6).toFloat() },32,true,31)
                pill(fade(p.bubbleIn,p.bubbleInB).apply { cornerRadius=ui.dp(6).toFloat() },26,false,48)
                // The accent's circle; the chosen theme's carries the tick.
                addView(FrameLayout(activity).apply { background=SkamTheme.accentFill(p,0f,oval=true)
                    if(on)addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon("check",p.accentInk)) },FrameLayout.LayoutParams(ui.dp(12),ui.dp(12),Gravity.CENTER)) },
                    FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.BOTTOM or Gravity.END).apply { setMargins(0,0,ui.dp(7),ui.dp(7)) })
                foreground=GradientDrawable().apply { cornerRadius=radius
                    setStroke(ui.dp(if(on)2 else 1),if(on)p.accent else NativeChatListView.SEP) }
            }
            val name=s(p.name)
            row.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL
                addView(picture,LinearLayout.LayoutParams(ui.dp(74),ui.dp(100)))
                addView(ui.text(name,12f,secondary=!on).apply { gravity=Gravity.CENTER;maxLines=2;setPadding(0,ui.dp(8),0,0) },LinearLayout.LayoutParams(-1,-2))
                isClickable=true;isFocusable=true
                contentDescription=name+if(on)", "+s(R.string.notif_on) else ""
                setOnClickListener { if(!on && !busy)useTheme(p) }
            },LinearLayout.LayoutParams(0,-2,1f))
        }
        card.addView(row)
        card.addView(View(activity),LinearLayout.LayoutParams(1,ui.dp(10)))
    }
    private fun useTheme(p:SkamTheme.Palette) {
        carriedPlace=pagePlace();carriedState=st
        if(SkamTheme.choose(activity,p.id))source.themeChosen() else { carriedPlace=0;carriedState=null;toast(s(R.string.look_save_failed)) }
    }
    override fun close() { main.removeCallbacks(undoEnd);super.close() }
}

/** A theme's ground with round corners (its picture in the picker), clipped as it is drawn. */
private class RoundedGround(private val inner:android.graphics.drawable.Drawable,private val radius:Float):android.graphics.drawable.Drawable(),
    android.graphics.drawable.Drawable.Callback {
    private val path=android.graphics.Path()
    // The inner ground drawn again later (its pattern drawn off the main thread) draws this one again.
    init { inner.callback=this }
    override fun invalidateDrawable(who:android.graphics.drawable.Drawable) { invalidateSelf() }
    override fun scheduleDrawable(who:android.graphics.drawable.Drawable,what:Runnable,`when`:Long) { scheduleSelf(what,`when`) }
    override fun unscheduleDrawable(who:android.graphics.drawable.Drawable,what:Runnable) { unscheduleSelf(what) }
    override fun onBoundsChange(b:android.graphics.Rect) { inner.bounds=b;path.reset()
        path.addRoundRect(android.graphics.RectF(b),radius,radius,android.graphics.Path.Direction.CW) }
    override fun draw(canvas:android.graphics.Canvas) { canvas.save();canvas.clipPath(path);inner.draw(canvas);canvas.restore() }
    override fun getOutline(outline:android.graphics.Outline) { outline.setRoundRect(bounds,radius) }
    override fun setAlpha(alpha:Int) { inner.alpha=alpha }
    override fun setColorFilter(filter:android.graphics.ColorFilter?) { inner.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
