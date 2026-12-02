package com.skammessenger.chats

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** What the frame sheet asks the page to do (NativeTextPlugin; main thread). The page keeps the logic for now - the server's
 * set_avatar_frame, the QA stand's test purchases, the photo change - and answers with a new state. */
internal interface FrameSheetSource {
    /** "wear" {frame, items?} (bought: worn on the server; items: every item held now, after a purchase), "buy"
     * {frame} (the QA stand's test purchase, then worn), "items" {items} (held now, nothing worn), "photo" {source:
     * camera|gallery|remove}, "closed" {}. */
    fun action(kind:String,data:JSONObject)
}

/** The frames as the page's avatar-frame-choice.js knows them: tiers, purchases and what a frame still needs. */
internal object FrameCatalog {
    // No fire, blackhole, radar or pulse, and no wave, neon, sakura, ice, furious, lightning, prism or
    // halo, and no «Ушки»; the team's corona and shield sold as epic, in the grid after the others.
    val PREMIUM=mapOf("lush" to "epic","galaxy" to "epic","corona" to "epic","shield" to "epic")
    /** The administration's own: worn without a purchase (server/avatar-frames.js ADMIN_FRAMES). */
    val ADMIN=setOf("corona")
    val FIRES=setOf("lush")
    val TINTS=listOf("neon","sage","ember","soul","amethyst")
    val PREMIUM_TINTS=setOf("soul","amethyst")
    /** «Ушки»'s kinds (level 0…2) and their TalkBack names. */
    const val EAR_KINDS=3
    val EAR_NAMES=listOf(com.skammessenger.R.string.frames_ears_cat,com.skammessenger.R.string.frames_ears_anime,com.skammessenger.R.string.frames_ears_fox)
    val RARITY=mapOf("rare" to Color.parseColor("#6FA8FF"),"epic" to Color.parseColor("#B07CFF"),"legendary" to Color.parseColor("#F1CE8C"))
    val TINT_SWATCH=mapOf("neon" to ("#6BFF33" to "#F0FFB8"),"sage" to ("#80D6AD" to "#EBFFF2"),"ember" to ("#FF7514" to "#FFF09E"),
        "soul" to ("#3399FF" to "#D9F7FF"),"amethyst" to ("#B84DFF" to "#FAD9FF"))
    fun hasStill(style:String)=style!="classic"
    /** The tile a frame belongs to: both waves share «Волна». */
    fun tileOf(style:String)=if(style=="live")"wave" else style
    data class Need(val kind:String,val tier:String,val item:String)
    /** The purchase [f] needs with [items] owned, or null (the page's frameNeed). */
    fun need(f:FrameSpec,items:Set<String>):Need? {
        PREMIUM[f.style]?.let { tier ->
            if(f.style !in items && !(f.still && "${f.style}:still" in items))
                return Need(if("${f.style}:still" in items)"upgrade" else "style",tier,if(f.still)"${f.style}:still" else f.style)
        }
        if(f.style in FIRES && f.tint in PREMIUM_TINTS && "tint:${f.tint}" !in items)return Need("tint","epic","tint:${f.tint}")
        return null
    }
    /** The same frame (the page's frameKey); «Классика»'s colour by its name (the worn default may come without one). */
    fun key(f:FrameSpec)=listOf(f.style,if(f.style in setOf("wave","live","ears"))f.level else "",if(f.style in FIRES)f.tint else "",if(f.still)1 else 0,
        if(f.style=="classic")ringName(f.ring) else "").joinToString("|")
    /** «Классика»'s ring colour by name (the worn one comes with its colour, mint included: NativeFrames.settings). */
    fun ring(name:String):Int=Color.parseColor(NativeFrames.RINGS[name] ?: NativeFrames.RINGS.getValue("mint"))
    fun ringName(ring:Int?):String=NativeFrames.RINGS.entries.firstOrNull { ring!=null && Color.parseColor(it.value)==ring }?.key ?: "mint"
    fun json(f:FrameSpec):JSONObject=JSONObject().put("style",f.style).put("level",f.level).put("tint",f.tint).put("still",f.still)
        .apply { if(f.style=="classic")put("color",ringName(f.ring)) }
}

/** «Фото и рамка» natively - the page's avatar-frame-sheet.js: the 140 preview
 * wearing the chosen frame, the frame's own settings (the wave's kind, still or moving, height or strength, the fire's tint),
 * the grid of the account's own avatar in every frame, and the one button: worn (closes), apply, or buy in the rarity's
 * colour. A frame not bought is a try-on seen only here. No captions, as the page's (TalkBack names only). Main thread. */
internal class NativeFrameSheet private constructor(private val activity:ComponentActivity,private val source:FrameSheetSource,
                                                    private val photo:Bitmap?,private val letter:String,private val tone:Pair<Int,Int>,
                                                    private val shop:FrameShop?,private val onClosed:()->Unit):Closeable {
    companion object {
        /** [shop]: premium frames for money; null shows the padlock as before. */
        fun show(activity:ComponentActivity,source:FrameSheetSource,state:JSONObject,photo:Bitmap?,letter:String,tone:Pair<Int,Int>,
                 shop:FrameShop?,onClosed:()->Unit)=NativeFrameSheet(activity,source,photo,letter,tone,shop,onClosed).also { it.open(state) }
    }
    private val ui=WalletUi(activity)
    private fun css(v:Float)=NativeChatListView.css(activity,v)
    private fun icss(v:Float)=css(v).toInt()
    private var dialog:Dialog?=null
    private var closed=false;private var quiet=false
    // The page's state.
    private var worn=FrameSpec("classic",2,"neon",false,null)
    private var items:Set<String> = emptySet()
    private var tiles:List<String> = emptyList()
    private var test=false;private var canPhoto=false;private var sending=false
    // Google Play's sheet is open, or the server checks what it gave.
    private var shopBusy=false
    private val uiThread=android.os.Handler(android.os.Looper.getMainLooper())
    private val sendingTimeout=Runnable { if(!closed && sending) { sending=false;acting=null;render()
        com.skammessenger.chats.AppNotice.show(activity,com.skammessenger.R.string.frames_failed) } }
    // Each tile's settings while the sheet is open; the worn frame's own first.
    private data class Opts(var view:String="live",var level:Int=2,var tint:String="neon",var still:Boolean=false,var ring:String="mint")
    private val opts=HashMap<String,Opts>()
    private fun optsOf(tile:String)=opts.getOrPut(tile) { Opts(level=if(tile=="ears")0 else 2) }
    private var sel="classic"
    private var photoRowOpen=false
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }

    private fun frameOf(tile:String):FrameSpec {
        val o=optsOf(tile);val style=if(tile=="wave")o.view else tile
        return FrameSpec(style,o.level,o.tint,o.still && FrameCatalog.hasStill(style),if(style=="classic")FrameCatalog.ring(o.ring) else null)
    }
    private fun remember(f:FrameSpec) {
        val o=optsOf(FrameCatalog.tileOf(f.style))
        if(f.style=="wave" || f.style=="live")o.view=f.style
        o.level=f.level;o.tint=f.tint;o.still=f.still
        if(f.style=="classic")o.ring=FrameCatalog.ringName(f.ring)
    }
    private fun read(state:JSONObject) {
        FrameSpec.of(state.optJSONObject("worn"))?.let { worn=it }
        items=state.optJSONArray("items")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: items
        tiles=state.optJSONArray("list")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } } ?: tiles
        test=state.optBoolean("test",test);canPhoto=state.optBoolean("photo",canPhoto)
    }

    private fun open(state:JSONObject) {
        read(state);remember(worn);sel=FrameCatalog.tileOf(worn.style)
        val d=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val sheet=ScrollView(activity).apply {
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadii=floatArrayOf(css(24f),css(24f),css(24f),css(24f),0f,0f,0f,0f) }
            setPadding(icss(16f),icss(10f),icss(16f),icss(18f));addView(body)
            isVerticalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER // No bar on a sheet.
        }
        d.setContentView(sheet)
        d.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM);setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this)
        }
        d.setOnDismissListener { if(!closed) { closed=true;shop?.close();if(!quiet)source.action("closed",JSONObject());onClosed() } }
        d.window?.setWindowAnimations(com.skammessenger.R.style.SkamSheetWindow) // it slides back down when it goes
        dialog=d;render();d.show();Motion.sheetUp(sheet,d)
        shop?.onChange={ render() }
        // A purchase delivered late (paid, then the app closed): the page learns what the account holds now.
        shop?.onItems={ list -> items=list.toSet();source.action("items",JSONObject().put("items",org.json.JSONArray(list)));render() }
        shop?.load()
    }
    /** The page's new state (a frame worn, a purchase, a refusal); [state].close closes the sheet. */
    fun update(state:JSONObject) {
        if(closed)return
        if(state.optBoolean("close")) { quiet=true;dialog?.dismiss();return }
        read(state);sending=false;uiThread.removeCallbacks(sendingTimeout)
        val error=state.optString("error")
        error.takeIf { it.isNotEmpty() }?.let { com.skammessenger.chats.AppNotice.show(activity,it) }
        val did=acting;acting=null
        // Celebrated only when the frame acted on is the one worn now (review 2026-10-21: a purchase still needing more, or
        // bought but not worn, said nothing about it).
        val wornNow=FrameCatalog.key(worn)==actingKey;actingKey=null
        render()
        // The page's afsCheck on the button (a frame worn), and after a purchase its sparks in the rarity's colour.
        if(did!=null && error.isEmpty() && wornNow && Motion.enabled()) mainIcon?.let { icon -> icon.post {
            icon.scaleX=.3f;icon.scaleY=.3f;icon.alpha=0f
            android.animation.ValueAnimator.ofFloat(0f,1f).apply { duration=500;addUpdateListener { a -> val f=a.animatedValue as Float
                val sc=if(f<.6f).3f+(1.25f-.3f)*(f/.6f) else 1.25f-(.25f)*((f-.6f)/.4f);icon.scaleX=sc;icon.scaleY=sc;icon.alpha=minOf(1f,f/.6f) };start() }
            if(did=="buy")sparks(mainView ?: return@post,actingColor)
        } }
    }
    private var acting:String?=null;private var actingColor=0;private var actingKey:String?=null
    private var mainView:View?=null;private var mainIcon:ImageView?=null
    /** 12 sparks out of [button]'s middle (afsSpark: 70 × 34 px out, down to .2 and gone, 700 ms). */
    private fun sparks(button:View,colour:Int) {
        val root=button.rootView as? android.view.ViewGroup ?: return
        val at=IntArray(2);button.getLocationInWindow(at)
        val cx=at[0]+button.width/2f;val cy=at[1]+button.height/2f;val r=css(3f)
        val dots=(0 until 12).map { i -> val a=i/12.0*Math.PI*2
            Triple(android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()).apply { paint.color=colour },
                (Math.cos(a)*css(70f)).toFloat(),(Math.sin(a)*css(34f)).toFloat()) }
        dots.forEach { root.overlay.add(it.first) }
        android.animation.ValueAnimator.ofFloat(0f,1f).apply { duration=700;interpolator=android.view.animation.PathInterpolator(.32f,.72f,0f,1f)
            addUpdateListener { a -> val f=a.animatedValue as Float;val size=r*(1f-.8f*f)
                for((d,dx,dy) in dots) { val x=cx+dx*f;val y=cy+dy*f;d.setBounds((x-size).toInt(),(y-size).toInt(),(x+size).toInt(),(y+size).toInt());d.alpha=(255*(1f-f)).toInt() } }
            addListener(object:android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a:android.animation.Animator) { dots.forEach { root.overlay.remove(it.first) } } })
            start() }
    }
    override fun close() { if(closed)return;quiet=true;uiThread.removeCallbacks(sendingTimeout);shop?.close();dialog?.dismiss();closed=true;onClosed() }

    private fun round(icon:String,label:String,fill:Int,ink:Int,size:Float,click:()->Unit)=ImageView(activity).apply {
        setImageDrawable(ui.icon(icon,ink));scaleType=ImageView.ScaleType.CENTER_INSIDE
        val pad=icss(size*.26f);setPadding(pad,pad,pad,pad)
        background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(fill) }
        contentDescription=label;isClickable=true;setOnClickListener { if(!closed)click() }
    }
    /** One avatar a place ([slot]: the preview, a tile), kept from one render to the next: its frame goes on moving from the
     * picture it shows. Every
     * render made all of them anew, so a tap stopped every frame for a third of a second while each waited for its first
     * picture again, and then they all jumped ahead. */
    private val avatars=HashMap<String,ChatAvatarView>()
    private fun avatar(size:Float,frame:FrameSpec?,slot:String):ChatAvatarView {
        val v=avatars.getOrPut(slot) { ChatAvatarView(activity,ui.titleFont).apply { set(letter,tone,photo) } }
        (v.parent as? android.view.ViewGroup)?.removeView(v)
        v.setFrame(frame,.37f) // the same frame again: kept as it is (AvatarFrame.set)
        v.layoutParams=FrameLayout.LayoutParams(icss(size),icss(size),Gravity.CENTER)
        return v
    }

    private fun render() {
        if(closed)return
        body.removeAllViews();body.addView(SheetLook.handle(activity,ui),SheetLook.handleParams(ui,body.paddingTop+((body.parent as? View)?.paddingTop ?: 0)))
        val f=frameOf(sel);val need=FrameCatalog.need(f,items);val o=optsOf(sel)
        // The preview: the frame's reach needs room around the 140 avatar. The frames higher, so the
        // button under them shows without scrolling - the close button sits in the preview's corner, no row of its own.
        // 212: the tallest flames (Lush and Furious fire) fit under the sheet's top edge (UI audit 2026-10-31: they were cut off).
        // «Ушки» reach up only, the fox ears most (0.9 of the radius): room above the avatar for them, the rest unmoved.
        val earsRoom=if(f.style=="ears")icss(32f) else 0
        val preview=FrameLayout(activity).apply { clipChildren=false;clipToPadding=false;minimumHeight=icss(212f)+earsRoom;setPadding(0,earsRoom,0,0) }
        preview.addView(avatar(140f,f,"preview"))
        if(canPhoto) {
            val cam=round("camera",activity.getString(com.skammessenger.R.string.frames_photo),if(photoRowOpen)ui.accent else ui.surface2,
                if(photoRowOpen)NativeChatListView.ACCENT_INK else ui.ink,38f) { photoRowOpen=!photoRowOpen;render() }
            // FrameLayout moves a centred child by its whole margin: the camera on the avatar's lower right edge, all of it
            // inside the preview.
            // Review 2026-10-27: with the photo row open the camera moves up, clear of «Убрать фото» under it.
            preview.addView(cam,FrameLayout.LayoutParams(icss(38f),icss(38f),Gravity.CENTER).apply { leftMargin=icss(50f);topMargin=icss(if(photoRowOpen)8f else 50f) })
        }
        preview.addView(round("cross",activity.getString(com.skammessenger.R.string.frames_close),ui.surface2,ui.muted,34f) { dialog?.dismiss() },
            FrameLayout.LayoutParams(icss(34f),icss(34f),Gravity.TOP or Gravity.END).apply { topMargin=-earsRoom })
        if(photoRowOpen && canPhoto) {
            val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(icss(5f),icss(5f),icss(5f),icss(5f))
                background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=css(24f) } }
            for((icon,label,kind) in listOf(Triple("camera",com.skammessenger.R.string.frames_photo_camera,"camera"),
                    Triple("gallery",com.skammessenger.R.string.frames_photo_gallery,"gallery"),Triple("trash",com.skammessenger.R.string.frames_photo_remove,"remove")))
                row.addView(round(icon,activity.getString(label),Color.argb(255,0x2C,0x2C,0x30),if(kind=="remove")Color.parseColor("#FF8A80") else ui.ink,38f) {
                    quiet=true;source.action("photo",JSONObject().put("source",kind));dialog?.dismiss()
                },LinearLayout.LayoutParams(icss(38f),icss(38f)).apply { leftMargin=icss(4f);rightMargin=icss(4f) })
            preview.addView(row,FrameLayout.LayoutParams(-2,-2,Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM))
        } else if(need!=null) {
            // A try-on: the eye and the purchase's mark in its rarity's colour.
            val c=FrameCatalog.RARITY[need.tier] ?: ui.accent
            val state=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(icss(12f),0,icss(12f),0)
                background=GradientDrawable().apply { setColor(Color.argb(46,Color.red(c),Color.green(c),Color.blue(c)));cornerRadius=css(14f) }
                contentDescription=activity.getString(com.skammessenger.R.string.frames_try_on)
                addView(ImageView(activity).apply { setImageDrawable(ui.icon("eye",c)) },LinearLayout.LayoutParams(icss(15f),icss(15f)).apply { rightMargin=icss(6f) })
                addView(ImageView(activity).apply { setImageDrawable(ui.icon(if(need.kind=="tint")"drop" else "gem",c)) },LinearLayout.LayoutParams(icss(15f),icss(15f))) }
            preview.addView(state,FrameLayout.LayoutParams(-2,icss(28f),Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM))
        }
        body.addView(preview,LinearLayout.LayoutParams(-1,icss(212f)))
        // The chosen frame's own settings.
        val optsRow=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;minimumHeight=icss(54f) }
        fun sep()=optsRow.addView(View(activity).apply { setBackgroundColor(Color.argb(33,255,255,255)) },LinearLayout.LayoutParams(1,icss(22f)).apply { leftMargin=icss(8f);rightMargin=icss(8f) })
        fun group(choices:List<Triple<String,String,Int>>,current:String,set:(String)->Unit) {
            if(optsRow.childCount>0)sep()
            val g=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(icss(3f),icss(3f),icss(3f),icss(3f))
                background=GradientDrawable().apply { setColor(Color.argb(41,130,130,140));cornerRadius=css(14f) } }
            for((value,icon,label) in choices) {
                val on=value==current
                g.addView(ImageView(activity).apply {
                    setImageDrawable(ui.icon(icon,if(on)ui.ink else ui.muted));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(icss(8f),icss(7f),icss(8f),icss(7f))
                    background=if(on)GradientDrawable().apply { setColor(Color.parseColor("#2C2C30"));cornerRadius=css(11f) } else null
                    contentDescription=activity.getString(label);isClickable=true;setOnClickListener { set(value);render() }
                },LinearLayout.LayoutParams(icss(34f),icss(32f)))
            }
            optsRow.addView(g)
        }
        if(sel=="wave")group(listOf(Triple("live","eq",com.skammessenger.R.string.frames_wave_live),Triple("wave","sine",com.skammessenger.R.string.frames_wave_running)),o.view) { o.view=it }
        if(FrameCatalog.hasStill(f.style))group(listOf(Triple("0","play",com.skammessenger.R.string.frames_moving),Triple("1","pause",com.skammessenger.R.string.frames_still)),
            if(o.still)"1" else "0") { o.still=it=="1" }
        if(sel=="wave") {
            if(optsRow.childCount>0)sep()
            val bars=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.BOTTOM;setPadding(icss(4f),0,icss(4f),0)
                contentDescription=activity.getString(if(sel=="wave")com.skammessenger.R.string.frames_height else com.skammessenger.R.string.frames_strength) }
            for(i in 0..3) bars.addView(View(activity).apply {
                background=GradientDrawable().apply { setColor(if(i<=o.level)ui.accent else Color.argb(41,130,130,140));cornerRadius=css(4f) }
                contentDescription=activity.getString(com.skammessenger.R.string.frames_level,i+1);isClickable=true
                setOnClickListener { o.level=i;render() }
            },LinearLayout.LayoutParams(icss(12f),icss(12f+i*7f)).apply { leftMargin=icss(1.5f);rightMargin=icss(1.5f) })
            optsRow.addView(bars,LinearLayout.LayoutParams(-2,icss(38f)))
        }
        // «Классика» in eight colours, free for everyone (mint the default).
        if(sel=="classic") for((name,hex) in NativeFrames.RINGS) {
            val on=name==o.ring
            optsRow.addView(View(activity).apply {
                background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.parseColor(hex))
                    if(on)setStroke(icss(2f),ui.ink) else setStroke(1,Color.argb(31,255,255,255)) }
                isClickable=true;isSelected=on;setOnClickListener { o.ring=name;render() }
                contentDescription=activity.getString(when(name) { "mint" -> com.skammessenger.R.string.frames_ring_mint;"blue" -> com.skammessenger.R.string.frames_ring_blue
                    "violet" -> com.skammessenger.R.string.frames_ring_violet;"pink" -> com.skammessenger.R.string.frames_ring_pink
                    "orange" -> com.skammessenger.R.string.frames_ring_orange;"gold" -> com.skammessenger.R.string.frames_ring_gold
                    "red" -> com.skammessenger.R.string.frames_ring_red;else -> com.skammessenger.R.string.frames_ring_white })
            },LinearLayout.LayoutParams(icss(26f),icss(26f)).apply { leftMargin=icss(4f);rightMargin=icss(4f) })
        }
        // «Ушки»'s three kinds as swatches in their own colours, as the fire's tints.
        if(sel=="ears") {
            if(optsRow.childCount>0)sep()
            for(i in 0 until FrameCatalog.EAR_KINDS) {
                val (a,b)=AvatarFrames.swatch(activity,FrameSpec("ears",i,"neon",false,null));val on=i==o.level
                optsRow.addView(View(activity).apply {
                    background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(a,b)).apply {
                        shape=GradientDrawable.OVAL;if(on)setStroke(icss(2f),ui.ink) else setStroke(1,Color.argb(31,255,255,255)) }
                    isClickable=true;isSelected=on;setOnClickListener { o.level=i;render() }
                    contentDescription=activity.getString(FrameCatalog.EAR_NAMES[i])
                },LinearLayout.LayoutParams(icss(26f),icss(26f)).apply { leftMargin=icss(3f);rightMargin=icss(3f) })
            }
        }
        if(f.style in FrameCatalog.FIRES) {
            if(optsRow.childCount>0)sep()
            for(v in FrameCatalog.TINTS) {
                val (a,b)=FrameCatalog.TINT_SWATCH.getValue(v);val on=v==o.tint
                val sw=FrameLayout(activity).apply {
                    background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(Color.parseColor(a),Color.parseColor(b))).apply {
                        shape=GradientDrawable.OVAL;if(on)setStroke(icss(2f),ui.ink) else setStroke(1,Color.argb(31,255,255,255)) }
                    isClickable=true;setOnClickListener { o.tint=v;render() }
                    contentDescription=activity.getString(when(v) { "neon" -> com.skammessenger.R.string.frames_tint_neon;"sage" -> com.skammessenger.R.string.frames_tint_sage
                        "ember" -> com.skammessenger.R.string.frames_tint_ember;"soul" -> com.skammessenger.R.string.frames_tint_soul;else -> com.skammessenger.R.string.frames_tint_amethyst })
                }
                if(v in FrameCatalog.PREMIUM_TINTS && "tint:$v" !in items) sw.addView(ImageView(activity).apply {
                    setImageDrawable(ui.icon("gem",Color.parseColor("#B07CFF")));setPadding(icss(2f),icss(2f),icss(2f),icss(2f))
                    background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface) } },FrameLayout.LayoutParams(icss(14f),icss(14f),Gravity.TOP or Gravity.END))
                optsRow.addView(sw,LinearLayout.LayoutParams(icss(26f),icss(26f)).apply { leftMargin=icss(3f);rightMargin=icss(3f) })
            }
        }
        body.addView(optsRow,LinearLayout.LayoutParams(-1,-2))
        // The grid: the account's own avatar in every frame, no captions.
        val grid=GridLayout(activity).apply { columnCount=4;useDefaultMargins=false }
        val wornTile=FrameCatalog.tileOf(worn.style)
        for(tile in tiles) {
            val tier=FrameCatalog.PREMIUM[tile]
            val frame=frameOf(tile)
            val ring=if(tile==sel)(FrameCatalog.need(frame,items)?.let { FrameCatalog.RARITY[it.tier] } ?: ui.accent) else null
            val tierColor=tier?.let { FrameCatalog.RARITY[it] }
            val cell=FrameLayout(activity).apply {
                clipChildren=false
                background=GradientDrawable().apply {
                    setColor(if(tierColor!=null)Color.argb(255,0x22+Color.red(tierColor)/12,0x22+Color.green(tierColor)/12,0x24+Color.blue(tierColor)/12) else Color.argb(41,130,130,140))
                    cornerRadius=css(20f);if(ring!=null)setStroke(icss(2f),ring) }
                isClickable=true;isSelected=tile==sel
                // The tile's state in words (UI audit 2026-10-21: only its badge icon said it).
                val state=when {
                    tile==wornTile -> com.skammessenger.R.string.frames_state_worn
                    tier!=null && tile !in items -> com.skammessenger.R.string.frames_state_locked
                    else -> null
                }
                contentDescription=activity.getString(FrameNames.of(tile))+(state?.let { ", "+activity.getString(it) } ?: "")
                setOnClickListener { sel=tile;render() }
                addView(avatar(44f,frame,"tile:$tile"))
                val badge:Pair<String,Int>?=when {
                    tile==wornTile -> "check" to NativeChatListView.ACCENT_INK
                    tier!=null && tile !in items && "$tile:still" !in items -> "gem" to (tierColor ?: ui.accent)
                    tier!=null && tile !in items -> "play" to (tierColor ?: ui.accent)
                    else -> null
                }
                if(badge!=null) addView(ImageView(activity).apply {
                    setImageDrawable(ui.icon(badge.first,badge.second));setPadding(icss(4f),icss(4f),icss(4f),icss(4f))
                    background=GradientDrawable().apply { shape=GradientDrawable.OVAL
                        setColor(if(tile==wornTile)ui.accent else Color.argb(255,0x2A,0x2A,0x2E)) }
                },FrameLayout.LayoutParams(icss(19f),icss(19f),Gravity.TOP or Gravity.END).apply { topMargin=icss(5f);rightMargin=icss(5f) })
            }
            val w=(activity.resources.displayMetrics.widthPixels-icss(32f)-icss(8f)*3)/4
            grid.addView(cell,GridLayout.LayoutParams().apply { width=w;height=icss(80f);setMargins(0,icss(4f),icss(8f),icss(4f)) })
        }
        body.addView(grid,LinearLayout.LayoutParams(-1,-2).apply { topMargin=icss(6f) })
        // The button below: a frame not bought offers its price (offerRow).
        if(need!=null) { offerRow(f,need);return }
        val isWorn=FrameCatalog.key(f)==FrameCatalog.key(worn)
        val color=if(!isWorn)ui.accent else Color.argb(41,130,130,140)
        val main=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;alpha=if(sending).6f else 1f
            background=GradientDrawable().apply { setColor(color);cornerRadius=css(28f) }
            // UI audit 2026-11-01: the check in the theme's ink on the accent (it was «Мята»'s ground).
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("check",if(!isWorn)ui.accentInk else ui.muted));mainIcon=this },
                LinearLayout.LayoutParams(icss(22f),icss(22f)))
            contentDescription=activity.getString(if(isWorn)com.skammessenger.R.string.frames_done else com.skammessenger.R.string.frames_apply)
            isClickable=true
            setOnClickListener {
                if(sending || closed)return@setOnClickListener
                if(isWorn) { dialog?.dismiss();return@setOnClickListener }
                acting="wear";actingColor=color;actingKey=FrameCatalog.key(f)
                sending=true;render();source.action("wear",JSONObject().put("frame",FrameCatalog.json(f)))
                // No answer from the page: the button comes back instead of staying dead.
                uiThread.postDelayed(sendingTimeout,15_000)
            }
        }
        mainView=main
        body.addView(main,LinearLayout.LayoutParams(-1,icss(56f)).apply { topMargin=icss(12f) })
    }
    /** A frame not bought - its price in Google Play, in the rarity's colour; the QA stand's test purchase instead of the
     * price; a muted padlock while it cannot be bought here (Google Play not connected yet). Words only for the price, as
     * everywhere on this sheet. */
    private fun offerRow(f:FrameSpec,need:FrameCatalog.Need) {
        val tier=FrameCatalog.RARITY[need.tier] ?: ui.accent
        val price=if(test)null else shop?.price(need.item)
        val busy=sending || shopBusy
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;alpha=if(busy).6f else 1f }
        fun button(fill:Int,icon:String?,ink:Int,label:String?,talk:String,tap:()->Unit)=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
            background=GradientDrawable().apply { setColor(fill);cornerRadius=css(28f) }
            if(icon!=null)addView(ImageView(activity).apply { setImageDrawable(ui.icon(icon,ink)) },LinearLayout.LayoutParams(icss(22f),icss(22f)))
            if(label!=null)addView(ui.text(label,16f,true).apply { setTextColor(ink);fontFeatureSettings="tnum" },
                LinearLayout.LayoutParams(-2,-2).apply { if(icon!=null)leftMargin=icss(8f) })
            contentDescription=talk;isClickable=true
            setOnClickListener { if(!sending && !shopBusy && !closed)tap() }
        }
        fun add(v:View) { row.addView(v,LinearLayout.LayoutParams(0,icss(56f),1f).apply { if(row.childCount>0)leftMargin=icss(10f) }) }
        val icon=when(need.kind) { "tint" -> "drop";"upgrade" -> "play";else -> "gem" }
        if(test) add(button(tier,icon,Color.parseColor("#0A0A0B"),null,activity.getString(com.skammessenger.R.string.frames_buy)) {
            acting="buy";actingColor=tier;actingKey=FrameCatalog.key(f)
            sending=true;render();source.action("buy",JSONObject().put("frame",FrameCatalog.json(f)))
            uiThread.postDelayed(sendingTimeout,15_000) })
        // The price alone on the buy button.
        else if(price!=null) add(button(tier,null,Color.parseColor("#0A0A0B"),price,activity.getString(com.skammessenger.R.string.frames_buy_for,price)) { confirmBuy(price) { buy(f,need,tier) } })
        if(row.childCount==0) add(button(Color.argb(41,130,130,140),"lock",ui.muted,null,activity.getString(com.skammessenger.R.string.frames_buy_later)) {
            com.skammessenger.chats.AppNotice.show(activity,com.skammessenger.R.string.frames_buy_later) })
        mainView=row;mainIcon=null
        body.addView(row,LinearLayout.LayoutParams(-1,icss(56f)).apply { topMargin=icss(12f) })
    }
    private fun toast(text:String)=com.skammessenger.chats.AppNotice.show(activity,text)
    /** Google Play opens once that consent is ticked. */
    private fun confirmBuy(price:String,go:()->Unit) {
        if(closed)return
        val box=android.widget.CheckBox(activity).apply {
            text=activity.getString(com.skammessenger.R.string.frames_consent);setTextColor(ui.ink);textSize=15f
            buttonTintList=android.content.res.ColorStateList.valueOf(ui.accent)
        }
        val terms=android.widget.TextView(activity).apply {
            text=activity.getString(com.skammessenger.R.string.doc_terms);setTextColor(ui.accent);textSize=15f
            setPadding(0,icss(10f),0,icss(4f));isClickable=true
            setOnClickListener { NativeDocumentViewer.open(activity,"https://app.skammessenger.com/terms.html") }
        }
        val d=android.app.AlertDialog.Builder(activity).setTitle(com.skammessenger.R.string.frames_consent_title)
            .setView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(icss(20f),icss(8f),icss(20f),0)
                addView(box);addView(terms) })
            .setPositiveButton(activity.getString(com.skammessenger.R.string.frames_buy_for,price)) { _,_ -> if(box.isChecked && !closed)go() }
            .setNegativeButton(com.skammessenger.R.string.chats_cancel,null).create()
        ui.showSteady(d)
        val pay=d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
        pay?.isEnabled=false
        box.setOnCheckedChangeListener { _,on -> pay?.isEnabled=on }
    }
    private fun buy(f:FrameSpec,need:FrameCatalog.Need,tier:Int) {
        val s=shop ?: return
        shopBusy=true;render()
        s.buy(need.item) { r -> if(closed)return@buy
            shopBusy=false
            r.fold({ list -> if(list==null) { toast(activity.getString(com.skammessenger.R.string.frames_pay_pending));render() } else gained(f,list,tier) },
                { if(it !is java.util.concurrent.CancellationException)toast(it.message ?: activity.getString(com.skammessenger.R.string.frames_failed));render() })
        }
    }
    /** Every item held now, after a purchase: the frame is worn when it needs nothing more (the page learns the
     * items with it), otherwise the page learns them and the sheet shows what is still missing. */
    private fun gained(f:FrameSpec,list:List<String>,tier:Int) {
        items=list.toSet()
        if(FrameCatalog.need(f,items)!=null) { source.action("items",JSONObject().put("items",org.json.JSONArray(list)));render();return }
        acting="buy";actingColor=tier;actingKey=FrameCatalog.key(f)
        sending=true;render();source.action("wear",JSONObject().put("frame",FrameCatalog.json(f)).put("items",org.json.JSONArray(list)))
        uiThread.postDelayed(sendingTimeout,15_000)
    }
}

/** TalkBack names of the frames (the page's NAME). */
internal object FrameNames {
    fun of(tile:String):Int=when(tile) {
        "classic" -> com.skammessenger.R.string.frame_classic;"wave" -> com.skammessenger.R.string.frame_wave;"fire" -> com.skammessenger.R.string.frame_fire
        "neon" -> com.skammessenger.R.string.frame_neon;"sakura" -> com.skammessenger.R.string.frame_sakura;"ice" -> com.skammessenger.R.string.frame_ice
        "furious" -> com.skammessenger.R.string.frame_furious;"lush" -> com.skammessenger.R.string.frame_lush;"lightning" -> com.skammessenger.R.string.frame_lightning
        "galaxy" -> com.skammessenger.R.string.frame_galaxy;"blackhole" -> com.skammessenger.R.string.frame_blackhole;"corona" -> com.skammessenger.R.string.frame_corona
        "prism" -> com.skammessenger.R.string.frame_prism;"radar" -> com.skammessenger.R.string.frame_radar;"shield" -> com.skammessenger.R.string.frame_shield
        "pulse" -> com.skammessenger.R.string.frame_pulse;"ears" -> com.skammessenger.R.string.frame_ears;else -> com.skammessenger.R.string.frame_halo
    }
}
