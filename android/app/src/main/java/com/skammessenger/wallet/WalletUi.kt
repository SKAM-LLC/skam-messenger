package com.skammessenger.wallet

import android.content.Context
import com.skammessenger.R
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.*

/** Shared native views using the application appearance. */
internal class WalletUi(val context:Context) {
    val tone=true
    val dark=true
    fun dp(n:Int)=(n*context.resources.displayMetrics.density).toInt()
    /** The colours are the chosen theme's (chats/SkamTheme; «Мята» is SKAM as it was). */
    val theme=com.skammessenger.chats.SkamTheme.current(context)
    val ink=theme.ink
    val muted=theme.muted
    val accent=theme.accent
    /** The accent's second shade (its fade) and the text on the accent. */
    val accentB=theme.accentB
    val accentInk=theme.accentInk
    val ground=theme.ground
    val surface=theme.surface
    val line=theme.line
    val titleFont:Typeface=AppFonts.get(context,com.skammessenger.R.font.tone_golos_semibold)
    val bodyFont:Typeface=AppFonts.get(context,com.skammessenger.R.font.tone_golos_regular)

    val surface2=theme.surface2
    val danger=Color.parseColor("#FF6A5E")
    val mediumFont:Typeface=AppFonts.get(context,com.skammessenger.R.font.tone_golos_medium)

    fun styleSystemBars(window:android.view.Window){
        // The theme's bars are see-through; the window's ground shows under them (Play Console 2026-11-17, edge to edge:
        // no Window.setStatusBarColor / setNavigationBarColor).
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(ground))
        androidx.core.view.WindowCompat.getInsetsController(window,window.decorView).apply{
            isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark
        }
    }

    /** A screen's ground: the theme's colour with its gradient (still a ColorDrawable for the opaque-screen checks). */
    fun background():Drawable=com.skammessenger.chats.ThemeGround(theme,context.resources.displayMetrics.density)
    /** A card; the surface and the accent fade between their two shades in a gradient theme. */
    fun card(radius:Int=16,fill:Int=surface):Drawable=
        if(theme.gradient && fill==accent)com.skammessenger.chats.SkamTheme.accentFill(theme,dp(radius).toFloat())
        else com.skammessenger.chats.SkamTheme.surfaceFill(theme,dp(radius).toFloat(),fill)
    /** The accent as a button's or a badge's fill ([oval]: round). */
    fun accentFill(radius:Float,oval:Boolean=false):Drawable=com.skammessenger.chats.SkamTheme.accentFill(theme,radius,oval)
    /** The accent's light shade behind a chosen item. */
    fun softFill(radius:Float):Drawable=com.skammessenger.chats.SkamTheme.softFill(theme,radius)
    fun pressable(radius:Int=16,fill:Int=surface)=RippleDrawable(ColorStateList.valueOf((accent and 0xffffff) or 0x33000000),card(radius,fill),null)
    fun text(value:String,size:Float=17f,bold:Boolean=false,secondary:Boolean=false)=TextView(context).apply{
        text=WalletWords.label(context,value);textSize=if(tone&&size in 20f..28f)24f else if(tone&&size==16f)17f else size;typeface=if(bold||(tone&&size>=20f))titleFont else bodyFont;setTextColor(if(secondary)muted else ink)
        isSaveEnabled=false;setLineSpacing(dp(2).toFloat(),1f)
        if(tone){letterSpacing=if(size>=20f)-.022f else -.011f;setLineSpacing(0f,1.3f)}
    }
    /** Presentation only: input types, filters, listeners and save/security flags belong to callers. */
    fun styleInput(field:EditText){
        field.apply{
            typeface=bodyFont;textSize=17f;setTextColor(ink);setHintTextColor(muted);letterSpacing=-.011f
            minHeight=dp(52);setPadding(dp(16),dp(10),dp(16),dp(10));backgroundTintList=null
            background=android.graphics.drawable.StateListDrawable().apply{
                addState(intArrayOf(android.R.attr.state_focused),GradientDrawable().apply{
                    setColor(surface2);cornerRadius=dp(16).toFloat();setStroke(dp(1).coerceAtLeast(1),accent)
                })
                addState(intArrayOf(),card(16,surface2))
            }
        }
    }
    fun styleSpinner(spinner:Spinner){
        spinner.minimumHeight=dp(52);spinner.setPadding(dp(4),dp(2),dp(4),dp(2))
        val arrow=object:Drawable(){
            private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=muted;style=Paint.Style.STROKE;strokeWidth=dp(2).toFloat();strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
            override fun draw(canvas:Canvas){val x=bounds.right-dp(22).toFloat();val y=bounds.exactCenterY();canvas.drawPath(Path().apply{moveTo(x-dp(4),y-dp(2));lineTo(x,y+dp(2));lineTo(x+dp(4),y-dp(2))},paint)}
            override fun setAlpha(alpha:Int){paint.alpha=alpha};override fun setColorFilter(filter:ColorFilter?){paint.colorFilter=filter}
            @Deprecated("Drawable opacity") override fun getOpacity()=PixelFormat.TRANSLUCENT
        }
        spinner.backgroundTintList=null;spinner.background=android.graphics.drawable.LayerDrawable(arrayOf(card(16,surface2),arrow))
        spinner.setPopupBackgroundDrawable(card(16,surface2))
    }
    fun styleChoice(choice:CheckBox){
        choice.apply{
            typeface=bodyFont;textSize=17f;setTextColor(ink);minHeight=dp(48)
            buttonTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(accent,muted))
        }
    }
    /** Call it after the dialog's create and before its show too. */
    fun styleDialog(window:android.view.Window?){
        if(window==null)return
        window.setBackgroundDrawable(card(20))
        fun decorate(view:View){
            when(view){
                is EditText->styleInput(view)
                // UI audit 2026-11-01: a CheckBox, RadioButton or Switch is a Button too - its label is body text, not an accent action.
                is CompoundButton->view.apply{typeface=bodyFont;textSize=17f;isAllCaps=false;setTextColor(ink);minHeight=dp(48)
                    buttonTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(accent,muted))}
                // A disabled action shows muted (UI audit 2026-11-01: it stayed accent).
                is Button->view.apply{typeface=mediumFont;textSize=17f;isAllCaps=false;minHeight=dp(48)
                    // A red one stays red (UI audit 2026-11-04: «Очистить чат», «Удалить чат», «Закрыть и удалить» lost their
                    // red here, the only mark they act for good).
                    if(currentTextColor!=danger)setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled),intArrayOf()),intArrayOf(muted,accent)))}
                is TextView->view.apply{
                    val heading=textSize/resources.displayMetrics.scaledDensity>=20f||id==android.R.id.title||runCatching{resources.getResourceEntryName(id)}.getOrNull()=="alertTitle"
                    typeface=if(heading)titleFont else bodyFont;textSize=if(heading)24f else 17f;if(currentTextColor!=danger)setTextColor(ink)
                    if(this is CheckedTextView)checkMarkTintList=ColorStateList.valueOf(accent)
                }
                is ListView->view.apply{setBackgroundColor(surface);selector=android.graphics.drawable.ColorDrawable((accent and 0xffffff) or 0x22000000)}
            }
            // No scroll bar, and no line under the title or over the buttons blinking as a long list scrolls.
            if(view is android.widget.AbsListView || view is android.widget.ScrollView || view is android.widget.FrameLayout){
                if(view !is android.widget.FrameLayout)view.isVerticalScrollBarEnabled=false
                if(android.os.Build.VERSION.SDK_INT>=23)view.scrollIndicators=0}
            if(view.id!=View.NO_ID && runCatching{view.resources.getResourceEntryName(view.id)}.getOrNull()?.startsWith("scrollIndicator")==true)view.alpha=0f
            if(view is android.view.ViewGroup)for(i in 0 until view.childCount)decorate(view.getChildAt(i))
        }
        decorate(window.decorView)
        // AlertDialog list rows are inflated during its first layout.
        window.decorView.post{decorate(window.decorView)}
    }
    /** Shows [d] styled, where it stays. The system's enter
     * animation slid the window up, then it jumped ~55 px higher - the animation holds the first frame's place while the list
     * rows, styled after the first layout, make the window taller and the system centres it again. So no enter animation (it
     * fades when it goes), and the window stays invisible until its height held for two frames running (at most ~20 frames,
     * a quarter of a second). */
    fun showSteady(d:android.app.Dialog){
        d.create();styleDialog(d.window)
        d.window?.setWindowAnimations(com.skammessenger.R.style.SkamFadeWindow)
        d.window?.decorView?.alpha=0f
        d.setOnShowListener{
            val v=d.window?.decorView ?: return@setOnShowListener
            styleDialog(d.window)
            var last=-1;var held=0;var frames=0;val from=android.os.SystemClock.uptimeMillis()
            v.postOnAnimation(object:Runnable{ override fun run(){
                if(v.height==last)held++ else {held=0;last=v.height}
                // A slow phone's frames are long: at most a quarter of a second whatever the count.
                if(held>=2||++frames>20||android.os.SystemClock.uptimeMillis()-from>250)v.animate().alpha(1f).setDuration(if(com.skammessenger.chats.Motion.enabled())140 else 0).start()
                else v.postOnAnimation(this) } })
        }
        d.show()
    }
    private val toneIcons=mapOf("back" to com.skammessenger.R.drawable.wallet_tone_back, "profile" to com.skammessenger.R.drawable.wallet_tone_profile, "search" to com.skammessenger.R.drawable.wallet_tone_search, "menu" to com.skammessenger.R.drawable.wallet_tone_menu, "menu-v" to com.skammessenger.R.drawable.wallet_tone_menu_v, "pencil" to com.skammessenger.R.drawable.wallet_tone_pencil, "phone" to com.skammessenger.R.drawable.wallet_tone_phone, "plus" to com.skammessenger.R.drawable.wallet_tone_plus, "minus" to com.skammessenger.R.drawable.wallet_tone_minus, "check" to com.skammessenger.R.drawable.wallet_tone_check, "cross" to com.skammessenger.R.drawable.wallet_tone_cross, "chats" to com.skammessenger.R.drawable.wallet_tone_chats, "contacts" to com.skammessenger.R.drawable.wallet_tone_contacts, "group" to com.skammessenger.R.drawable.wallet_tone_group, "add-member" to com.skammessenger.R.drawable.wallet_tone_add_member, "sun" to com.skammessenger.R.drawable.wallet_tone_sun, "moon" to com.skammessenger.R.drawable.wallet_tone_moon, "bell" to com.skammessenger.R.drawable.wallet_tone_bell, "bell-off" to com.skammessenger.R.drawable.wallet_tone_bell_off, "settings" to com.skammessenger.R.drawable.wallet_tone_settings, "lock" to com.skammessenger.R.drawable.wallet_tone_lock, "smiley" to com.skammessenger.R.drawable.wallet_tone_smiley, "eye" to com.skammessenger.R.drawable.wallet_tone_eye, "eye-off" to com.skammessenger.R.drawable.wallet_tone_eye_off, "reply" to com.skammessenger.R.drawable.wallet_tone_reply, "forward" to com.skammessenger.R.drawable.wallet_tone_forward, "copy" to com.skammessenger.R.drawable.wallet_tone_copy, "trash" to com.skammessenger.R.drawable.wallet_tone_trash, "send" to com.skammessenger.R.drawable.wallet_tone_send, "clip" to com.skammessenger.R.drawable.wallet_tone_clip, "mic" to com.skammessenger.R.drawable.wallet_tone_mic, "download" to com.skammessenger.R.drawable.wallet_tone_download, "play" to com.skammessenger.R.drawable.wallet_tone_play, "pause" to com.skammessenger.R.drawable.wallet_tone_pause, "globe" to com.skammessenger.R.drawable.wallet_tone_globe, "palette" to com.skammessenger.R.drawable.wallet_tone_palette, "key" to com.skammessenger.R.drawable.wallet_tone_key, "shield" to com.skammessenger.R.drawable.wallet_tone_shield, "cloud" to com.skammessenger.R.drawable.wallet_tone_cloud, "clock" to com.skammessenger.R.drawable.wallet_tone_clock, "type" to com.skammessenger.R.drawable.wallet_tone_type, "bug" to com.skammessenger.R.drawable.wallet_tone_bug, "card" to com.skammessenger.R.drawable.wallet_tone_card, "swap" to com.skammessenger.R.drawable.wallet_tone_swap, "speaker" to com.skammessenger.R.drawable.wallet_tone_speaker, "mic-off" to com.skammessenger.R.drawable.wallet_tone_mic_off, "phone-end" to com.skammessenger.R.drawable.wallet_tone_phone_end, "wallet" to com.skammessenger.R.drawable.wallet_tone_wallet, "camera" to com.skammessenger.R.drawable.wallet_tone_camera, "photo" to com.skammessenger.R.drawable.wallet_tone_photo, "gem" to com.skammessenger.R.drawable.wallet_tone_gem, "drop" to com.skammessenger.R.drawable.wallet_tone_drop, "eq" to com.skammessenger.R.drawable.wallet_tone_eq, "sine" to com.skammessenger.R.drawable.wallet_tone_sine, "gallery" to com.skammessenger.R.drawable.wallet_tone_gallery, "bluetooth" to com.skammessenger.R.drawable.wallet_tone_bluetooth, "headphones" to com.skammessenger.R.drawable.wallet_tone_headphones, "wifi" to com.skammessenger.R.drawable.wallet_tone_wifi, "wallet-gift" to com.skammessenger.R.drawable.wallet_tone_wallet_gift, "down" to com.skammessenger.R.drawable.wallet_tone_down, "pin" to com.skammessenger.R.drawable.wallet_tone_pin, "pin-off" to com.skammessenger.R.drawable.wallet_tone_pin_off, "archive" to com.skammessenger.R.drawable.wallet_tone_archive, "unarchive" to com.skammessenger.R.drawable.wallet_tone_unarchive, "select" to com.skammessenger.R.drawable.wallet_tone_select, "read" to com.skammessenger.R.drawable.wallet_tone_read, "bookmark" to com.skammessenger.R.drawable.wallet_tone_bookmark, "devices" to com.skammessenger.R.drawable.wallet_tone_devices)
    fun icon(name:String,color:Int=ink):Drawable {
        val resource=toneIcons.getValue(name)
        return requireNotNull(androidx.appcompat.content.res.AppCompatResources.getDrawable(context,resource)).mutate().apply { setTint(color) }
    }
    fun iconButton(name:String,label:String,action:()->Unit)=ImageButton(context).apply{
        setImageDrawable(icon(name,muted));contentDescription=label;setPadding(dp(12),dp(12),dp(12),dp(12))
        background=RippleDrawable(ColorStateList.valueOf((accent and 0xffffff) or 0x22000000),null,GradientDrawable().apply{shape=GradientDrawable.OVAL;setColor(Color.WHITE)})
        filterTouchesWhenObscured=true;setOnClickListener{action()}
        // UI audit К7: a long press (or a pointer resting on it) says what it does.
        androidx.appcompat.widget.TooltipCompat.setTooltipText(this,label)
    }
    fun button(value:String,action:()->Unit)=styleButton(Button(context),value,action)
    fun preparationButton(value:String,action:()->Unit):LoadingButton {
        val button=LoadingButton(context,surface2,26)
        return styleButton(button,value){if(button.isEnabled&&!button.isLoading)action()}
    }
    private fun <T:Button> styleButton(button:T,value:String,action:()->Unit)=button.apply{
        text=WalletWords.label(context,value);textSize=17f;typeface=mediumFont;isAllCaps=false;setTextColor(accent);minHeight=dp(52)
        if(tone){backgroundTintList=null;stateListAnimator=null;letterSpacing=-.011f}
        background=pressable(26,surface2);setPadding(dp(16),dp(10),dp(16),dp(10));filterTouchesWhenObscured=true
        setOnClickListener{action()}
    }
    /** Keeps the label's measured size while drawing only a native ring during preparation. */
    class LoadingButton(context:Context,private val loadingSurface:Int,private val loadingRadius:Int=16):androidx.appcompat.widget.AppCompatButton(context) {
        private val density=context.resources.displayMetrics.density
        private val ring=androidx.swiperefreshlayout.widget.CircularProgressDrawable(context).apply{
            // UI audit 2026-11-01: the theme's accent on the button's surface (it was white).
            strokeWidth=2*density;centerRadius=8*density;setColorSchemeColors(com.skammessenger.chats.SkamTheme.current(context).accent);callback=this@LoadingButton
        }
        private var enabledBeforeLoading=true
        private var descriptionBeforeLoading:CharSequence?=null
        private var backgroundBeforeLoading:Drawable?=null
        private var loading=false
        val isLoading get()=loading
        fun setLoading(value:Boolean){
            if(loading==value)return
            loading=value
            if(value){
                enabledBeforeLoading=isEnabled;descriptionBeforeLoading=contentDescription;backgroundBeforeLoading=background
                // Keep the progress ring readable against the button.
                background=GradientDrawable().apply{setColor(loadingSurface);cornerRadius=loadingRadius*density}
                isEnabled=false;contentDescription=context.getString(R.string.wu_preparing)
            }else{
                isEnabled=enabledBeforeLoading;contentDescription=descriptionBeforeLoading;background=backgroundBeforeLoading
                backgroundBeforeLoading=null
            }
            updateAnimation();invalidate()
        }
        private fun updateAnimation(){
            if(isLoading&&isAttachedToWindow&&isShown&&windowVisibility==View.VISIBLE&&!com.skammessenger.chats.EcoMode.active&&(if(android.os.Build.VERSION.SDK_INT>=26)android.animation.ValueAnimator.areAnimatorsEnabled()else android.provider.Settings.Global.getFloat(context.contentResolver,android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,1f)>0f)){
                if(!ring.isRunning)ring.start()
            }else{
                ring.stop()
                if(isLoading)ring.setStartEndTrim(0f,.75f)
            }
        }
        override fun onDraw(canvas:Canvas){
            if(!isLoading){super.onDraw(canvas);return}
            val radius=(10*density).toInt()
            ring.setBounds(width/2-radius,height/2-radius,width/2+radius,height/2+radius)
            ring.draw(canvas)
        }
        override fun verifyDrawable(who:Drawable)=who===ring||super.verifyDrawable(who)
        override fun onAttachedToWindow(){super.onAttachedToWindow();updateAnimation()}
        override fun onDetachedFromWindow(){ring.stop();super.onDetachedFromWindow()}
        override fun onWindowVisibilityChanged(visibility:Int){super.onWindowVisibilityChanged(visibility);if(isLoading)updateAnimation()}
        override fun onVisibilityChanged(changedView:View,visibility:Int){super.onVisibilityChanged(changedView,visibility);if(isLoading)updateAnimation()}
    }
    fun action(value:String,iconName:String,action:()->Unit)=LinearLayout(context).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;minimumHeight=dp(48)
        setPadding(dp(8),dp(8),dp(8),dp(8));background=pressable(26,surface2);isClickable=true;isFocusable=true
        contentDescription=value;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES;filterTouchesWhenObscured=true
        addView(ImageView(context).apply{setImageDrawable(icon(iconName));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},LinearLayout.LayoutParams(dp(24),dp(24)))
        addView(text(value,17f,true).apply{gravity=Gravity.CENTER;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(8)})
        setOnClickListener{action()}
    }
    /** A rounded outline triangle drawn like
     * the other icons (2 dp, round caps and joins), instead of a solid red sign with a white mark. No round chip behind it. */
    private fun warningIcon():Drawable=object:Drawable(){
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val triangle=Path().apply{moveTo(12f,4.2f);lineTo(20.4f,18.8f);lineTo(3.6f,18.8f);close()}
        private val rounded=android.graphics.CornerPathEffect(2.6f)
        override fun draw(canvas:Canvas){val saved=canvas.save();canvas.translate(bounds.left.toFloat(),bounds.top.toFloat());canvas.scale(bounds.width()/24f,bounds.height()/24f)
            paint.style=Paint.Style.STROKE;paint.color=danger;paint.strokeWidth=1.7f;paint.strokeJoin=Paint.Join.ROUND;paint.strokeCap=Paint.Cap.ROUND
            paint.pathEffect=rounded;canvas.save();canvas.translate(0f,-.4f);canvas.drawPath(triangle,paint);canvas.restore()
            paint.pathEffect=null;paint.strokeWidth=1.8f;canvas.drawLine(12f,9.4f,12f,12.6f,paint)
            paint.style=Paint.Style.FILL;canvas.drawCircle(12f,15.1f,1.05f,paint);canvas.restoreToCount(saved)}
        override fun setAlpha(alpha:Int){};override fun setColorFilter(filter:ColorFilter?){}
        @Deprecated("Drawable opacity") override fun getOpacity()=PixelFormat.TRANSLUCENT
    }
    /** design/integration/05: a coin row (64 dp, 38 dp icon): the coin, its network chips (always shown), its amount and
     * euros; a coin of several networks opens its networks' own rows under it. */
    data class CoinRow(val view:LinearLayout,val line:LinearLayout,val amount:TextView,val value:TextView,val status:TextView,
                       val networks:LinearLayout,val networkRows:Map<WalletAsset,Pair<TextView,TextView>>)
    data class Dashboard(val root:LinearLayout,val total:TextView,val caption:TextView,val rows:Map<String,CoinRow>,val warning:ImageButton,
                         val reminder:TextView,val progress:ProgressBar,val eye:ImageButton,val assets:List<WalletAsset>) {
        /** The eye: every sum shows as «••••» on this screen only; the data stays as it is. */
        var hidden=false
        var last:WalletBalanceState?=null
    }
    private fun chip(label:String)=TextView(context).apply{
        text=label;textSize=11f;typeface=bodyFont;setTextColor(muted);maxLines=1
        background=card(8,surface2);setPadding(dp(6),dp(1),dp(6),dp(1))
    }
    private fun bigAction(label:String,primary:Boolean,run:()->Unit)=TextView(context).apply{
        text=label;textSize=17f;typeface=titleFont;gravity=Gravity.CENTER;minHeight=dp(56) // UI audit 2026-11-01: Golos semibold, not a faked bold.
        setTextColor(if(primary)accentInk else accent)
        background=RippleDrawable(ColorStateList.valueOf((ink and 0xffffff) or 0x33000000),
            card(28,if(primary)accent else ((accent and 0xffffff) or 0x26000000)),null)
        isClickable=true;isFocusable=true;filterTouchesWhenObscured=true;setOnClickListener{run()}
        contentDescription=label
    }
    fun dashboard(receive:()->Unit,send:()->Unit,assets:List<WalletAsset> = WalletAsset.main,eye:(Boolean)->Unit={},
                  select:(WalletAsset)->Unit):Dashboard {
        val root=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        // While the wallet's phrase is not written down (legacy wallets; the activity decides).
        val reminder=text(context.getString(R.string.wu_phrase_reminder),15f).apply{
            background=card(20,(danger and 0xffffff) or 0x1f000000);setPadding(dp(16),dp(14),dp(16),dp(14));visibility=View.GONE}
        root.addView(reminder,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(12)})
        val headline=LinearLayout(context).apply{gravity=Gravity.CENTER_VERTICAL}
        val totals=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        totals.addView(text(context.getString(R.string.wu_total),14f,secondary=true))
        val total=text("—",36f,true).apply{
            maxLines=1;androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this,22,36,1,android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        totals.addView(total,LinearLayout.LayoutParams(-1,dp(52)))
        headline.addView(totals,LinearLayout.LayoutParams(0,-2,1f))
        val eyeButton=iconButton("eye",context.getString(R.string.wu_hide_sums)){}
        headline.addView(eyeButton,LinearLayout.LayoutParams(dp(48),dp(48)))
        val warning=iconButton("lock",context.getString(R.string.wu_no_backup)){}.apply{setImageDrawable(warningIcon());visibility=View.GONE}
        headline.addView(warning,LinearLayout.LayoutParams(dp(48),dp(48)))
        root.addView(headline)
        val caption=text(context.getString(R.string.wu_getting_balances),13f,secondary=true).apply{accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE};root.addView(caption)
        val progress=ProgressBar(context,null,android.R.attr.progressBarStyleHorizontal).apply{isIndeterminate=true;indeterminateTintList=ColorStateList.valueOf(accent);visibility=View.INVISIBLE;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO}
        root.addView(progress,LinearLayout.LayoutParams(-1,dp(3)).apply{topMargin=dp(6)})
        val actions=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL}
        actions.addView(bigAction(context.getString(R.string.wu_receive),false,receive),LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(5)})
        actions.addView(bigAction(context.getString(R.string.wu_send),true,send),LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(5)})
        root.addView(actions,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
        root.addView(text(context.getString(R.string.wu_coins),20f,true),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(18);bottomMargin=dp(4)})
        val list=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;background=card(20)}
        val rows=LinkedHashMap<String,CoinRow>()
        for(coin in WalletBalancePresentation.coins(WalletBalanceState(),assets)){
            val row=coinRow(coin,select)
            rows[coin.id]=row
            if(list.childCount>0)list.addView(View(context).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,1).apply{marginStart=dp(64)})
            list.addView(row.view,LinearLayout.LayoutParams(-1,-2))
        }
        root.addView(list,LinearLayout.LayoutParams(-1,-2))
        val dashboard=Dashboard(root,total,caption,rows,warning,reminder,progress,eyeButton,assets)
        eyeButton.setOnClickListener{setHidden(dashboard,!dashboard.hidden);eye(dashboard.hidden)}
        return dashboard
    }
    private fun coinRow(coin:WalletCoinLine,select:(WalletAsset)->Unit):CoinRow {
        val view=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        val line=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=pressable(20,Color.TRANSPARENT);minimumHeight=dp(64)
            setPadding(dp(14),dp(8),dp(14),dp(8));isClickable=true;isFocusable=true;filterTouchesWhenObscured=true}
        val bitmap=context.assets.open("wallet-ui/${coin.logo}.png").use{BitmapFactory.decodeStream(it)}
        line.addView(ImageView(context).apply{setImageDrawable(androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(context.resources,bitmap).apply{isCircular=true});importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},
            LinearLayout.LayoutParams(dp(38),dp(38)).apply{marginEnd=dp(12)})
        val description=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        description.addView(text(coin.title,17f,true).apply{maxLines=1})
        val sub=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        coin.subtitle?.let{sub.addView(text(it,13f,secondary=true).apply{maxLines=2})}
        coin.chips.forEach{c->sub.addView(chip(c),LinearLayout.LayoutParams(-2,-2).apply{marginEnd=dp(4)})}
        description.addView(sub)
        val status=text("",11f,secondary=true).apply{visibility=View.GONE};description.addView(status)
        line.addView(description,LinearLayout.LayoutParams(0,-2,1f))
        val right=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.END}
        val amount=text("…",15f,true).apply{gravity=Gravity.END;maxLines=2}
        val value=text("",13f,secondary=true).apply{gravity=Gravity.END;maxLines=1}
        right.addView(amount);right.addView(value)
        line.addView(right,LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(8)})
        view.addView(line)
        // Several networks (Tether): a tap opens each network's own balance; a network row opens that asset.
        val networks=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;visibility=View.GONE}
        val networkRows=LinkedHashMap<WalletAsset,Pair<TextView,TextView>>()
        if(coin.networks.size>1){
            for(n in coin.networks){
                val r=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=pressable(14,Color.TRANSPARENT);minimumHeight=dp(48)
                    setPadding(dp(64),dp(6),dp(14),dp(6));isClickable=true;isFocusable=true;filterTouchesWhenObscured=true;setOnClickListener{select(n.asset)}}
                r.addView(chip(n.chip));r.addView(text(n.asset.network,13f,secondary=true).apply{setPadding(dp(8),0,0,0);maxLines=1},LinearLayout.LayoutParams(0,-2,1f))
                val rightN=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.END}
                val a=text("…",14f).apply{gravity=Gravity.END};val v=text("",12f,secondary=true).apply{gravity=Gravity.END}
                rightN.addView(a);rightN.addView(v);r.addView(rightN)
                networks.addView(r,LinearLayout.LayoutParams(-1,-2))
                networkRows[n.asset]=a to v
            }
            line.setOnClickListener{networks.visibility=if(networks.visibility==View.VISIBLE)View.GONE else View.VISIBLE
                line.stateDescriptionCompat(if(networks.visibility==View.VISIBLE)context.getString(R.string.wu_expanded) else context.getString(R.string.wu_collapsed))}
        } else line.setOnClickListener{select(coin.networks.first().asset)}
        view.addView(networks,LinearLayout.LayoutParams(-1,-2))
        return CoinRow(view,line,amount,value,status,networks,networkRows)
    }
    private fun View.stateDescriptionCompat(value:String){ if(android.os.Build.VERSION.SDK_INT>=30)stateDescription=value }
    /** [warn] - a red ⚠ right beside the title (the phrase is not written down; it opens the settings);
     * [switch] - the two arrows (the wallets' page); [settings] - the gear. */
    fun header(title:String,backLabel:String=context.getString(R.string.wu_back),back:()->Unit,settings:(()->Unit)?=null,lock:(()->Unit)?=null,
               switch:(()->Unit)?=null,warn:(()->Unit)?=null)=LinearLayout(context).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(8),dp(4),dp(12),dp(4))
        addView(iconButton("back",backLabel,back),LinearLayout.LayoutParams(dp(48),dp(48)))
        val titled=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        titled.addView(text(title,24f,true).apply{
            gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(48);maxLines=2
            setLineSpacing(0f,1f)
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this,16,24,1,android.util.TypedValue.COMPLEX_UNIT_SP)
        },LinearLayout.LayoutParams(if(warn!=null)-2 else 0,-2,if(warn!=null)0f else 1f))
        if(warn!=null)titled.addView(iconButton("lock",context.getString(R.string.wu_phrase_not_saved),warn).apply{
            setImageDrawable(warningIcon());setPadding(dp(6),dp(6),dp(6),dp(6))},LinearLayout.LayoutParams(dp(44),dp(44)).apply{marginStart=dp(2)})
        addView(titled,LinearLayout.LayoutParams(0,-2,1f))
        // UI audit К7: the wallets' page as a wallet, not ⇄ (it read as exchanging coins).
        if(switch!=null)addView(iconButton("wallet",context.getString(R.string.wu_switch),switch),LinearLayout.LayoutParams(dp(48),dp(48)))
        if(settings!=null)addView(iconButton("settings",context.getString(R.string.wu_settings),settings),LinearLayout.LayoutParams(dp(48),dp(48)))
        if(lock!=null)addView(iconButton("lock",context.getString(R.string.wu_lock),lock),LinearLayout.LayoutParams(dp(48),dp(48)))
    }
    /** One wallet on the wallets' page - its initial, name, where it lives, a check on the chosen one, and
     * its own menu. */
    fun walletCard(name:String,caption:String,chosen:Boolean,open:()->Unit,menu:(View)->Unit)=LinearLayout(context).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(68)
        setPadding(dp(14),dp(8),dp(4),dp(8));background=pressable(20,if(chosen)surface2 else surface)
        isClickable=true;isFocusable=true;filterTouchesWhenObscured=true;setOnClickListener{open()}
        contentDescription=if(chosen)context.getString(R.string.wu_row_chosen,name,caption) else context.getString(R.string.wu_row,name,caption)
        addView(text(name.trim().firstOrNull()?.uppercaseChar()?.toString()?:"•",18f,true).apply{
            gravity=Gravity.CENTER;setTextColor(accentInk);background=GradientDrawable().apply{shape=GradientDrawable.OVAL;setColor(accent)}
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},LinearLayout.LayoutParams(dp(40),dp(40)).apply{marginEnd=dp(12)})
        val words=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        words.addView(text(name,17f,true).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
        words.addView(text(caption,13f,secondary=true).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
        addView(words,LinearLayout.LayoutParams(0,-2,1f))
        if(chosen)addView(ImageView(context).apply{setImageDrawable(icon("check",accent));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},LinearLayout.LayoutParams(dp(22),dp(22)).apply{marginStart=dp(6)})
        val more=iconButton("menu",context.getString(R.string.wh_menu_of,name)){};more.setOnClickListener{menu(more)}
        addView(more,LinearLayout.LayoutParams(dp(48),dp(48)))
    }
    /** The eye (design/integration/05): every sum of the home screen as «••••», on the screen only. */
    fun setHidden(dashboard:Dashboard,hidden:Boolean){
        dashboard.hidden=hidden
        dashboard.eye.contentDescription=if(hidden)context.getString(R.string.wu_show_sums) else context.getString(R.string.wu_hide_sums)
        dashboard.eye.alpha=if(hidden).55f else 1f
        dashboard.last?.let{renderBalances(dashboard,it)} ?: run{dashboard.total.text=if(hidden)HIDDEN else "—"}
    }
    private val HIDDEN="••••"
    fun renderBalances(dashboard:Dashboard,state:WalletBalanceState){
        dashboard.last=state
        val hide=dashboard.hidden
        for(coin in WalletBalancePresentation.coins(state,dashboard.assets)){
            val row=dashboard.rows[coin.id]?:continue
            val failed=coin.assets.filter{it in state.failed}
            row.amount.text=when{hide->HIDDEN;coin.amount!=null->coin.amount;failed.isNotEmpty()->context.getString(R.string.wu_offline);else->context.getString(R.string.wu_loading)}
            // Prices are never made up: no price (or a network's balance missing) is «нет данных».
            row.value.text=when{hide->"";coin.eur!=null->WalletPortfolio.euro(coin.eur);coin.amount!=null->context.getString(R.string.wu_no_data);else->""}
            row.status.visibility=if(failed.isNotEmpty())View.VISIBLE else View.GONE
            row.status.text=if(failed.isEmpty())"" else context.getString(R.string.wu_network_offline,failed.joinToString{it.network})
            row.status.setTextColor(danger)
            for(n in coin.networks)row.networkRows[n.asset]?.let{(a,v)->
                a.text=when{hide->HIDDEN;n.amount!=null->n.amount;n.asset in state.failed->context.getString(R.string.wu_offline);else->context.getString(R.string.wu_loading)}
                v.text=when{hide->"";n.eur!=null->WalletPortfolio.euro(n.eur);n.amount!=null->context.getString(R.string.wu_no_data);else->""}
            }
            val networks=(listOfNotNull(coin.subtitle)+coin.chips).joinToString(", ")
            row.line.contentDescription=coin.title+(if(networks.isNotEmpty())", $networks" else "")+", "+
                (if(hide)context.getString(R.string.wu_sum_hidden) else row.amount.text.toString()+(if(row.value.text.isNotEmpty())", "+row.value.text else ""))
        }
        val provisional=state.loading||state.failed.isNotEmpty()||state.priceFailed||!state.refreshed.containsAll(dashboard.assets)
        dashboard.total.text=if(hide)HIDDEN else state.totalFor(dashboard.assets)?.let{(if(provisional)"≈ " else "")+WalletPortfolio.euro(it)}?:"—"
        dashboard.total.contentDescription=if(hide)context.getString(R.string.wu_total_hidden) else context.getString(R.string.wu_total_is,dashboard.total.text)
        dashboard.progress.visibility=if(state.loading)View.VISIBLE else View.INVISIBLE
        val savedAt=state.balances.filterKeys{it in dashboard.assets}.values.minOfOrNull{it.at}
        val saved=savedAt?.let{java.text.SimpleDateFormat("dd.MM HH:mm",java.util.Locale.getDefault()).format(java.util.Date(it))}
        val clock=savedAt?.let{java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault()).format(java.util.Date(it))}
        dashboard.caption.text=when{
            state.loading&&saved!=null->context.getString(R.string.wu_saved_updating,saved)
            state.loading->context.getString(R.string.wu_getting_networks)
            state.failed.isNotEmpty()->if(saved!=null)context.getString(R.string.wu_saved_partial,saved) else context.getString(R.string.wu_offline_pull)
            state.priceFailed->context.getString(R.string.wu_no_rate)
            saved==null->context.getString(R.string.wu_getting_networks)
            state.refreshed.isEmpty()->context.getString(R.string.wu_saved_only,saved)
            else->context.getString(R.string.wu_updated_at,clock)
        }
    }
    fun bindBalances(dashboard:Dashboard,session:WalletBalanceSession,swipe:androidx.swiperefreshlayout.widget.SwipeRefreshLayout):()->Unit{
        val stop=session.observe{state->renderBalances(dashboard,state);if(!state.loading)swipe.isRefreshing=false}
        swipe.setOnRefreshListener{session.refresh(true)}
        androidx.core.view.ViewCompat.addAccessibilityAction(swipe,context.getString(R.string.wu_refresh)){_,_->swipe.isRefreshing=true;session.refresh(true);true}
        session.refresh()
        return stop
    }
    fun receive(network:String,address:String,english:Boolean=false,copy:()->Unit)=LinearLayout(context).apply{
        orientation=LinearLayout.VERTICAL
        addView(text(network,24f,true))
        addView(text(context.getString(R.string.wu_send_only_on,network),14f),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
        val matrix=com.google.zxing.qrcode.QRCodeWriter().encode(address,com.google.zxing.BarcodeFormat.QR_CODE,512,512,mapOf(com.google.zxing.EncodeHintType.MARGIN to 3))
        val bitmap=Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
        val pixels=IntArray(512*512){i->if(matrix[i%512,i/512])Color.BLACK else Color.WHITE};bitmap.setPixels(pixels,0,512,0,0,512,512)
        addView(ImageView(context).apply{setImageBitmap(bitmap);contentDescription=context.getString(R.string.wu_qr)},LinearLayout.LayoutParams(dp(224),dp(224)).apply{gravity=Gravity.CENTER_HORIZONTAL;topMargin=dp(16);bottomMargin=dp(16)})
        addView(text(address,17f).apply{typeface=Typeface.MONOSPACE;setTextIsSelectable(true)},LinearLayout.LayoutParams(-1,-2))
        addView(button(context.getString(R.string.wu_copy_address),copy),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
    }
    /** design/integration/05: «Получить» - a coin of several networks chooses its network with a large switch; the warning is
     * built from the asset and the network (never a constant); the address in groups of four, monospaced; copy and share are
     * the system's. Which address is given is the caller's, unchanged. */
    fun receiveCoin(asset:WalletAsset,address:String,networks:List<WalletNetworkLine>,switch:(WalletAsset)->Unit,copy:()->Unit,share:()->Unit)=LinearLayout(context).apply{
        orientation=LinearLayout.VERTICAL
        val chain=asset.network.substringBefore(" · ")
        if(networks.size>1){
            val seg=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;background=card(16,surface2);setPadding(dp(3),dp(3),dp(3),dp(3))}
            for(n in networks){
                val on=n.asset==asset
                seg.addView(TextView(context).apply{
                    text=n.chip+" · "+n.asset.network.substringBefore(" · ");textSize=15f
                    typeface=if(on)titleFont else bodyFont // UI audit 2026-11-01: Golos semibold, not a faked bold.
                    gravity=Gravity.CENTER;minHeight=dp(48);setTextColor(if(on)ink else muted);background=if(on)card(13,surface) else null
                    isClickable=true;isFocusable=true;filterTouchesWhenObscured=true;contentDescription=text
                    androidx.core.view.ViewCompat.setAccessibilityDelegate(this,object:androidx.core.view.AccessibilityDelegateCompat(){
                        override fun onInitializeAccessibilityNodeInfo(host:View,info:androidx.core.view.accessibility.AccessibilityNodeInfoCompat){
                            super.onInitializeAccessibilityNodeInfo(host,info);info.className="android.widget.RadioButton";info.isCheckable=true;info.isChecked=on
                        }
                    })
                    setOnClickListener{if(!on)switch(n.asset)}
                },LinearLayout.LayoutParams(0,-2,1f))
            }
            addView(seg,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(14)})
        }
        addView(text(asset.title,24f,true))
        addView(text(context.getString(R.string.wu_receive_only,asset.symbol,chain),15f).apply{
            background=card(16,(danger and 0xffffff) or 0x1f000000);setPadding(dp(14),dp(12),dp(14),dp(12))
        },LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(10)})
        val matrix=com.google.zxing.qrcode.QRCodeWriter().encode(address,com.google.zxing.BarcodeFormat.QR_CODE,512,512,mapOf(com.google.zxing.EncodeHintType.MARGIN to 3))
        val bitmap=Bitmap.createBitmap(512,512,Bitmap.Config.ARGB_8888)
        val pixels=IntArray(512*512){i->if(matrix[i%512,i/512])Color.BLACK else Color.WHITE};bitmap.setPixels(pixels,0,512,0,0,512,512)
        addView(ImageView(context).apply{setImageBitmap(bitmap);contentDescription=context.getString(R.string.wu_qr)},
            LinearLayout.LayoutParams(dp(224),dp(224)).apply{gravity=Gravity.CENTER_HORIZONTAL;topMargin=dp(16);bottomMargin=dp(16)})
        // In groups of four on two even lines (wallet audit 2026-11-03: a Tron address left «iS» alone on its second line).
        val groups=address.chunked(4);val half=(groups.size+1)/2
        val shown=if(groups.size>5)groups.take(half).joinToString(" ")+"\n"+groups.drop(half).joinToString(" ") else groups.joinToString(" ")
        addView(text(shown,18f).apply{typeface=Typeface.MONOSPACE;gravity=Gravity.CENTER;setTextIsSelectable(true);contentDescription=address},
            LinearLayout.LayoutParams(-1,-2))
        val actions=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL}
        actions.addView(button(context.getString(R.string.wu_copy),copy),LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(5)})
        actions.addView(button(context.getString(R.string.wu_share),share),LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(5)})
        addView(actions,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(14)})
    }
    /** design/integration/05: a settings group - its title and a card of rows. */
    fun settingsGroup(title:String,parent:LinearLayout):LinearLayout{
        parent.addView(text(title,14f,secondary=true).apply{setPadding(dp(4),dp(18),0,dp(6))})
        val card=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;background=card(20)}
        parent.addView(card,LinearLayout.LayoutParams(-1,-2))
        return card
    }
    /** A row: its label, its value on the right (muted) and, when it opens something, a tap. */
    fun settingsRow(group:LinearLayout,label:String,value:String?=null,action:(()->Unit)?=null):TextView{
        if(group.childCount>0)group.addView(View(context).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,1).apply{marginStart=dp(16)})
        val row=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(56);setPadding(dp(16),dp(8),dp(16),dp(8))
            if(action!=null){background=pressable(20,Color.TRANSPARENT);isClickable=true;isFocusable=true;filterTouchesWhenObscured=true;setOnClickListener{action()}}}
        row.addView(text(label,16f).apply{maxLines=2},LinearLayout.LayoutParams(0,-2,1f))
        val v=text(value?:"",15f,secondary=true).apply{gravity=Gravity.END;maxLines=2;if(value==null)visibility=View.GONE}
        row.addView(v,LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(8)})
        row.contentDescription=label+(value?.let{", $it"}?:"")
        group.addView(row,LinearLayout.LayoutParams(-1,-2))
        return v
    }
    /** A row with a switch; [changed] gets the new state. */
    fun settingsSwitch(group:LinearLayout,label:String,on:Boolean,changed:(Boolean)->Unit):Switch{
        if(group.childCount>0)group.addView(View(context).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,1).apply{marginStart=dp(16)})
        val toggle=Switch(context).apply{text=label;textSize=16f;typeface=bodyFont;setTextColor(ink);isChecked=on;minHeight=dp(56);setPadding(dp(16),dp(8),dp(16),dp(8))
            thumbTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(accent,muted))
            // UI audit 2026-11-01: the track in the theme's accent too. The platform track draws its tint at about 30 %, so the
            // tints are full colours, as the framework's own (review 2026-11-01: a pre-faded tint left the track almost unseen).
            trackTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(accent,ink))
            setOnCheckedChangeListener{_,value->changed(value)}}
        group.addView(toggle,LinearLayout.LayoutParams(-1,-2))
        return toggle
    }
    data class AssetRow(val view:LinearLayout,val amount:TextView,val value:TextView,val status:TextView)
    fun assetRow(title:String,network:String,logo:String,action:()->Unit):AssetRow {
        val root=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=pressable(16);minimumHeight=dp(56)
            setPadding(dp(10),dp(8),dp(10),dp(8));isClickable=true;isFocusable=true;filterTouchesWhenObscured=true;setOnClickListener{action()}}
        val bitmap=context.assets.open("wallet-ui/$logo.png").use{BitmapFactory.decodeStream(it)}
        root.addView(ImageView(context).apply{setImageDrawable(androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(context.resources,bitmap).apply{isCircular=true})},LinearLayout.LayoutParams(dp(32),dp(32)).apply{marginEnd=dp(10)})
        val description=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        description.addView(text(title,17f,true))
        if(network.isNotBlank()&&network!=title)description.addView(text(network,12f,secondary=true))
        val amount=text(context.getString(R.string.wu_loading),15f,secondary=true);description.addView(amount)
        val status=text("",11f,secondary=true).apply{visibility=View.GONE};description.addView(status)
        root.addView(description,LinearLayout.LayoutParams(0,-2,1f))
        val value=text("—",15f,true).apply{gravity=Gravity.END;maxWidth=dp(100);maxLines=2}
        root.addView(value,LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(6)})
        return AssetRow(root,amount,value,status)
    }
}
