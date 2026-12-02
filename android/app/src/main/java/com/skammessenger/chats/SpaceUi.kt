package com.skammessenger.chats

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** The spaces' own look on top of WalletUi -
 * its four new colours, the role colours, the letter on a gradient, chips, the level switch, the switch, fields, buttons and
 * the sheet. 1 px of the canvas is 1 dp. Main thread. */
internal class SpaceUi(val context:Context,val ui:WalletUi=WalletUi(context)) {
    companion object {
        /** A voice going on, «засчитано», «зачислено». */
        val LIVE=Color.parseColor("#5FD08E")
        /** «проверьте», «на проверке», a raised hand, no address. */
        val WARN=Color.parseColor("#F1C27D")
        /** «отправлено», «отметил сам». */
        val INFO=Color.parseColor("#8DB4FF")
        /** Contests. */
        val CONTEST=Color.parseColor("#C9A7FF")
        /** UI audit 2026-11-01: the greys of lines, tracks and quiet fills are the theme's (the literals are «Мята»'s, kept). */
        private fun themed(mint:Int,pick:(SkamTheme.Palette)->Int)=SkamTheme.now.let { if(it.gradient)pick(it) else mint }
        val SEP get()=themed(0xFF26262A.toInt()) { it.line }
        val CHEVRON=Color.parseColor("#5E5E66")
        val HINT=Color.parseColor("#8A8A92")
        val TRACK get()=themed(0xFF2A2A2E.toInt()) { it.line }
        val SWITCH_OFF get()=themed(0xFF2E2E33.toInt()) { it.line }
        val HANDLE=Color.parseColor("#3A3A40")
        val RING=Color.parseColor("#4A4A50")
        val CHANNEL=Color.parseColor("#C9C9CF")
        val SOFT=Color.parseColor("#B4B4BB")
        val SKELETON get()=themed(0xFF202023.toInt()) { it.surface2 }
        /** A note's card: deeper than a surface. */
        val NOTE get()=themed(0xFF111113.toInt()) { it.surfaceB }
        val NOTE_LINE get()=themed(0xFF1E1E22.toInt()) { it.line }
        val ALERT=Color.parseColor("#221816")
        val ALERT_LINE=Color.parseColor("#3A2422")
        val ALERT_SUB=Color.parseColor("#C2B2B0")
        val ACCENT_INK get()=SkamTheme.now.accentInk
        /** The role colours (RTGB), in the canvas' order: Мятный, Синий, Янтарный, Сиреневый, Коралловый, Бирюзовый, Серый. */
        val ROLE_COLORS=intArrayOf(0x97C7B1,0x8DB4FF,0xF1C27D,0xC9A7FF,0xFF9F8A,0x7FD6D2,0xB4B4BB)
        private val GRADIENTS=arrayOf(0xBFE6D4 to 0x79B79C,0xBFD3FF to 0x7E9EE6,0xF6D9A6 to 0xD9A55C,0xDCCBFF to 0xA587E6,
            0xFFC3B6 to 0xE5826C,0xB4ECEA to 0x5FB3B0,0xE9E3C3 to 0xB9AE78,0xD4D4DA to 0x94949C)
        private val ICONS=mapOf("dots" to R.drawable.space_ic_dots,"members" to R.drawable.space_ic_members,"tag" to R.drawable.space_ic_tag,
            "trophy" to R.drawable.space_ic_trophy,"sliders" to R.drawable.space_ic_sliders,"chevron-down" to R.drawable.space_ic_chevron_down,
            "chevron-right" to R.drawable.space_ic_chevron_right,"hash" to R.drawable.space_ic_hash,"megaphone" to R.drawable.space_ic_megaphone,
            "hash-lock" to R.drawable.space_ic_hash_lock,"voice" to R.drawable.space_ic_voice,"crown" to R.drawable.space_ic_crown,
            "user-minus" to R.drawable.space_ic_user_minus,"folder" to R.drawable.space_ic_folder,"grid" to R.drawable.space_ic_grid,
            "alert" to R.drawable.space_ic_alert,"refresh" to R.drawable.space_ic_refresh,"plane" to R.drawable.space_ic_plane,
            "headset" to R.drawable.space_ic_headset)
        fun opaque(rgb:Int)=rgb or 0xFF000000.toInt()
        /** [rgb] at [alpha] (the chips' and tints' 16 %). */
        fun shade(rgb:Int,alpha:Float)=((alpha*255).toInt().coerceIn(0,255) shl 24) or (rgb and 0xFFFFFF)
        /** The letter a name shows on its gradient. */
        fun letter(name:String)=name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
        /** The gradient [key] (an account, a space) always gets. */
        fun gradientOf(key:String)=GRADIENTS[Math.floorMod(key.hashCode(),GRADIENTS.size)]
    }
    fun dp(n:Int)=ui.dp(n)
    fun dpf(v:Float)=v*context.resources.displayMetrics.density

    /** [weight]: 0 regular, 1 medium, 2 semibold. */
    fun text(value:CharSequence,size:Float,weight:Int=0,color:Int=ui.ink)=TextView(context).apply {
        text=value;setTextSize(TypedValue.COMPLEX_UNIT_SP,size);setTextColor(color);isSaveEnabled=false
        typeface=when(weight) { 2 -> ui.titleFont;1 -> ui.mediumFont;else -> ui.bodyFont }
        letterSpacing=if(size>=24f)-.01f else 0f
        setLineSpacing(0f,1.18f)
    }
    /** One line, cut with «…». */
    fun line(value:CharSequence,size:Float,weight:Int=0,color:Int=ui.ink)=text(value,size,weight,color).apply {
        maxLines=1;isSingleLine=true;ellipsize=android.text.TextUtils.TruncateAt.END }
    /** A section's caps («ОБЩЕЕ»): 12.5, spaced .06em, semibold, muted. */
    fun caps(value:String,color:Int=ui.muted)=line(value.uppercase(),12.5f,2,color).apply { letterSpacing=.06f }

    fun icon(name:String,color:Int=ui.ink):Drawable {
        val own=ICONS[name] ?: return ui.icon(name,color)
        return requireNotNull(androidx.appcompat.content.res.AppCompatResources.getDrawable(context,own)).mutate().apply { setTint(color) }
    }
    fun iconView(name:String,color:Int,size:Int=24)=ImageView(context).apply {
        setImageDrawable(icon(name,color));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams=LinearLayout.LayoutParams(dp(size),dp(size))
    }
    /** A round 48 button with an icon. */
    fun iconButton(name:String,label:String,color:Int=ui.ink,tap:()->Unit)=FrameLayout(context).apply {
        contentDescription=label;isClickable=true;isFocusable=true
        background=RippleDrawable(ColorStateList.valueOf(shade(SkamTheme.now.accent,.2f)),null,GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.WHITE) })
        addView(ImageView(context).apply { setImageDrawable(icon(name,color));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            FrameLayout.LayoutParams(dp(24),dp(24),Gravity.CENTER))
        setOnClickListener { tap() }
        layoutParams=LinearLayout.LayoutParams(dp(48),dp(48))
    }
    fun round(fill:Int,radius:Float)=GradientDrawable().apply { setColor(fill);cornerRadius=radius }
    /** A pressed shade over [fill] within [radius]. */
    fun press(radius:Int,fill:Int=Color.TRANSPARENT):Drawable =
        RippleDrawable(ColorStateList.valueOf(shade(0xFFFFFF,.08f)),if(fill==Color.TRANSPARENT) null else round(fill,dpf(radius.toFloat())),
            round(Color.WHITE,dpf(radius.toFloat())))

    /** The letter of [name] on [key]'s gradient, [size] dp round. */
    fun avatar(name:String,key:String,size:Int,textSize:Float=size*.39f)=TextView(context).apply {
        val (a,b)=gradientOf(key)
        text=letter(name);gravity=Gravity.CENTER;setTextColor(ui.ground);typeface=ui.titleFont;setTextSize(TypedValue.COMPLEX_UNIT_SP,textSize)
        includeFontPadding=false;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(opaque(a),opaque(b))).apply { shape=GradientDrawable.OVAL }
        layoutParams=LinearLayout.LayoutParams(dp(size),dp(size))
    }
    /** A role's chip: its name on its colour's 16 %. */
    fun chip(label:String,rgb:Int,height:Int=26,size:Float=12.5f)=line(label,size,2,opaque(rgb)).apply {
        gravity=Gravity.CENTER;setPadding(dp(if(height<=22)8 else 10),0,dp(if(height<=22)8 else 10),0);minHeight=dp(height)
        background=round(shade(rgb,.16f),dpf(height/2f))
        layoutParams=LinearLayout.LayoutParams(-2,dp(height))
    }
    /** The owner's chip: white with a crown. */
    fun ownerChip(label:String,height:Int=22)=LinearLayout(context).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(8),0,dp(8),0)
        background=round(shade(0xF3F3F5,.1f),dpf(height/2f))
        addView(iconView("crown",ui.ink,14).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=dp(4) })
        addView(line(label,12f,2,ui.ink))
        layoutParams=LinearLayout.LayoutParams(-2,dp(height))
    }

    enum class Kind { PRIMARY,SECONDARY,DANGER }
    /** A 52 button: [kind]'s colours, [iconName] before its words. */
    fun button(label:String,kind:Kind=Kind.PRIMARY,iconName:String?=null,height:Int=52,tap:()->Unit)=LinearLayout(context).apply {
        val (fill,ink)=when(kind) { Kind.PRIMARY -> ui.accent to ACCENT_INK;Kind.SECONDARY -> ui.surface2 to ui.ink;Kind.DANGER -> shade(0xFF6A5E,.14f) to ui.danger }
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;isClickable=true;isFocusable=true;minimumHeight=dp(height)
        setPadding(dp(20),0,dp(20),0);background=press(16,fill);contentDescription=label
        if(iconName!=null)addView(iconView(iconName,ink).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=dp(8) })
        addView(line(label,16f,2,ink).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        setOnClickListener { if(isEnabled)tap() }
        ViewCompat.setAccessibilityDelegate(this,object:AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host:View,info:AccessibilityNodeInfoCompat) { super.onInitializeAccessibilityNodeInfo(host,info);info.className="android.widget.Button" } })
        layoutParams=LinearLayout.LayoutParams(-1,dp(height))
    }
    fun enable(view:View,on:Boolean) { view.isEnabled=on;view.alpha=if(on)1f else .45f }

    /** A card: surface, r20, its rows inside. */
    fun card()=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL;background=round(ui.surface,dpf(20f));clipToOutline=true }
    /** A hairline between a card's rows, from [left] dp. */
    fun divider(card:LinearLayout,left:Int) {
        if(card.childCount==0)return
        card.addView(View(context).apply { setBackgroundColor(SEP);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(-1,maxOf(1,dp(1))).apply { leftMargin=dp(left) })
    }
    /** A section's label over a card (13, medium, muted). */
    fun label(value:String)=line(value,13f,1,ui.muted).apply { setPadding(dp(12),dp(20),dp(12),dp(8)) }

    class Field(val view:LinearLayout,val edit:EditText)
    /** A 56 field: [iconName] before it, [max] characters, the count after it when [counter]. */
    fun field(value:String,hint:String,max:Int,fill:Int=ui.surface,iconName:String?=null,counter:Boolean=false,height:Int=56,changed:(String)->Unit):Field {
        val box=LinearLayout(context).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(16),0,dp(14),0) }
        val idle=round(fill,dpf(16f));val focused=round(fill,dpf(16f)).apply { setStroke(maxOf(1,dpf(1.5f).toInt()),ui.accent) }
        box.background=idle
        if(iconName!=null)box.addView(iconView(iconName,ui.muted).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=dp(10) })
        val count=if(counter)line("${value.length}/$max",13f,0,ui.muted) else null
        val edit=EditText(context).apply {
            setText(value);this.hint=hint;setSingleLine(true);setTextColor(ui.ink);setHintTextColor(HINT);typeface=ui.bodyFont
            setTextSize(TypedValue.COMPLEX_UNIT_SP,16.5f);background=null;setPadding(0,0,0,0);filters=arrayOf(InputFilter.LengthFilter(max))
            isSaveEnabled=false;if(android.os.Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
            setOnFocusChangeListener { _,on -> box.background=if(on)focused else idle }
            addTextChangedListener(object:TextWatcher { override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun afterTextChanged(e:Editable?) { val t=e?.toString().orEmpty();count?.text="${t.length}/$max";changed(t) } })
        }
        box.addView(edit,LinearLayout.LayoutParams(0,-1,1f))
        if(count!=null)box.addView(count,LinearLayout.LayoutParams(-2,-2).apply { leftMargin=dp(8) })
        box.layoutParams=LinearLayout.LayoutParams(-1,dp(height))
        box.setOnClickListener { edit.requestFocus() }
        return Field(box,edit)
    }

    /** The switch (52×32): the knob slides, «включено»/«выключено» for TalkBack on its row. */
    class Switch(context:Context,private val s:SpaceUi,on:Boolean):View(context) {
        var checked=on;private set
        private var at=if(on)1f else 0f
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO;layoutParams=LinearLayout.LayoutParams(s.dp(52),s.dp(32)) }
        fun set(on:Boolean) {
            if(on==checked)return
            checked=on
            if(!Motion.enabled() || !isAttachedToWindow) { at=if(on)1f else 0f;invalidate();return }
            ValueAnimator.ofFloat(at,if(on)1f else 0f).apply { duration=200;interpolator=android.view.animation.PathInterpolator(.32f,.72f,0f,1f)
                addUpdateListener { at=it.animatedValue as Float;invalidate() };start() }
        }
        override fun onDraw(canvas:Canvas) {
            val h=height.toFloat();val w=width.toFloat()
            paint.color=blend(SWITCH_OFF,s.ui.accent,at);canvas.drawRoundRect(0f,0f,w,h,h/2,h/2,paint)
            val r=s.dpf(10f);val x=s.dpf(16f)+(w-s.dpf(32f))*at
            paint.color=blend(s.ui.muted,ACCENT_INK,at);canvas.drawCircle(x,h/2,r,paint)
        }
        private fun blend(a:Int,b:Int,t:Float)=Color.rgb((Color.red(a)+(Color.red(b)-Color.red(a))*t).toInt(),
            (Color.green(a)+(Color.green(b)-Color.green(a))*t).toInt(),(Color.blue(a)+(Color.blue(b)-Color.blue(a))*t).toInt())
    }
    /** A row's TalkBack: a switch with its state. */
    fun switchRole(row:View,label:String,on:Boolean,onWord:String,offWord:String) {
        row.contentDescription="$label, ${if(on)onWord else offWord}"
        ViewCompat.setAccessibilityDelegate(row,object:AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host:View,info:AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host,info);info.className="android.widget.Switch";info.isCheckable=true;info.isChecked=on } })
    }
    /** A radio's TalkBack. */
    fun radioRole(view:View,label:String,on:Boolean) {
        view.contentDescription=label
        ViewCompat.setAccessibilityDelegate(view,object:AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host:View,info:AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host,info);info.className="android.widget.RadioButton";info.isCheckable=true;info.isChecked=on } })
    }

    /** The level switch: [options] in a row (3 × 60, 40 high), [selected] lit - [hidden] (the «Скрыт» one) grey, the others
     * in the accent. [name]: the channel's, for TalkBack. */
    fun segment(options:List<String>,selected:Int,name:String,hidden:Int=0,enabled:Boolean=true,pick:(Int)->Unit)=LinearLayout(context).apply {
        orientation=LinearLayout.HORIZONTAL;setPadding(dp(3),dp(3),dp(3),dp(3));background=round(ui.surface2,dpf(14f))
        contentDescription=name
        for((i,o) in options.withIndex()) {
            val on=i==selected
            addView(line(o,12.5f,2,if(on && i!=hidden) ui.accent else if(on) ui.ink else ui.muted).apply {
                gravity=Gravity.CENTER;setPadding(dp(8),0,dp(8),0);minWidth=dp(60)
                background=if(on)round(if(i==hidden) HANDLE else shade(SkamTheme.now.accent,.16f),dpf(11f)) else null
                isClickable=enabled;isFocusable=enabled
                radioRole(this,"$name: $o",on)
                setOnClickListener { if(enabled && !on)pick(i) }
            },LinearLayout.LayoutParams(-2,dp(34)))
        }
        alpha=if(enabled)1f else .5f
        layoutParams=LinearLayout.LayoutParams(-2,-2)
    }

    /** Skeleton blocks breathing (.55 ↔ 1, after 300 ms), still without animations. */
    fun skeleton(width:Int,height:Int,radius:Float=8f,delay:Long=0)=View(context).apply {
        background=round(SKELETON,dpf(radius));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams=LinearLayout.LayoutParams(if(width<0) width else dp(width),dp(height))
        if(Motion.enabled()) {
            alpha=.55f
            val a=ValueAnimator.ofFloat(.55f,1f).apply { duration=800;repeatMode=ValueAnimator.REVERSE;repeatCount=ValueAnimator.INFINITE
                startDelay=300+delay;interpolator=android.view.animation.AccelerateDecelerateInterpolator() }
            a.addUpdateListener { alpha=it.animatedValue as Float }
            addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v:View) { if(!a.isStarted)a.start() }
                override fun onViewDetachedFromWindow(v:View) { a.cancel() } })
        } else alpha=.8f
    }

    /** A sheet from the bottom (r24, the grab line, the scrim): [title] and a close cross over [body]. */
    class Sheet(val dialog:Dialog,val body:LinearLayout)
    fun sheet(title:String?,closeLabel:String,secure:Boolean=true):Sheet {
        val d=Dialog(context,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val root=LinearLayout(context).apply {
            orientation=LinearLayout.VERTICAL;setPadding(0,dp(10),0,dp(24))
            background=GradientDrawable().apply { setColor(ui.surface);val r=dpf(24f);cornerRadii=floatArrayOf(r,r,r,r,0f,0f,0f,0f) }
        }
        root.addView(View(context).apply { background=round(HANDLE,dpf(2f));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(dp(36),dp(4)).apply { gravity=Gravity.CENTER_HORIZONTAL;bottomMargin=dp(4) })
        if(title!=null) {
            val head=LinearLayout(context).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(24),0,dp(8),0);minimumHeight=dp(52) }
            head.addView(line(title,20f,2).apply { ViewCompat.setAccessibilityHeading(this,true) },LinearLayout.LayoutParams(0,-2,1f))
            head.addView(iconButton("cross",closeLabel,ui.muted) { d.dismiss() })
            root.addView(head)
        }
        val body=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
        root.addView(ScrollView(context).apply { isVerticalScrollBarEnabled=false;isFillViewport=false;addView(body) },LinearLayout.LayoutParams(-1,-2))
        SheetLook.apply(root,ui);d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
            if(secure)com.skammessenger.ScreenCapturePolicy.follow(context,this)
            setWindowAnimations(R.style.SkamSheetWindow)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        d.setOnShowListener { Motion.sheetUp(root,d);root.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) }
        return Sheet(d,body)
    }
    /** A sheet's row: an icon, its words, [danger] red. */
    fun menuRow(iconName:String,label:String,danger:Boolean=false,tap:()->Unit)=LinearLayout(context).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(24),0,dp(24),0);minimumHeight=dp(56)
        isClickable=true;isFocusable=true;background=press(0);contentDescription=label
        addView(iconView(iconName,if(danger)ui.danger else ui.muted).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=dp(16) })
        addView(line(label,16.5f,0,if(danger)ui.danger else ui.ink).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },LinearLayout.LayoutParams(0,-2,1f))
        setOnClickListener { tap() }
        layoutParams=LinearLayout.LayoutParams(-1,-2)
    }
}
