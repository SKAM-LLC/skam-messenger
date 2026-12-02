package com.skammessenger.history

import com.skammessenger.R
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** The app's code entry, natively (public/js/lockcode-entry.js and lockcode-rules.js). A PIN pad of 4–16 digits, or a 3×3 pattern where a line through an
 * untouched middle point takes it, as Android does. The code lives only in arrays — never a String, Bundle, accessibility
 * event or log — and is handed out once in the characters the page's lock screen sends ("123456", "1-5-9-6") so the codes
 * people already have keep working; then it is wiped. Main thread only; no state is saved with the view hierarchy.
 * The layout is built once per kind: a keystroke only updates the dots and enabled states, so a key still held is never
 * cancelled and TalkBack keeps its focus. */
internal class NativeCodePad(context:Context,private val ui:WalletUi,initial:Kind,private val okLabel:String,
                             private val onKind:(Kind)->Unit={},private val onSubmit:(CharArray,Kind)->Unit):Closeable {
    enum class Kind { PIN, PATTERN }
    var kind:Kind=initial; private set
    private val digits=CharArray(MAX_DIGITS); private var count=0
    private val nodes=IntArray(9); private var drawn=0
    private var enabled=true
    private var failed=false
    val view=LinearLayout(context).apply {
        orientation=LinearLayout.VERTICAL;isSaveEnabled=false;isSaveFromParentEnabled=false;filterTouchesWhenObscured=true
    }
    /** The typed digits as dots (pin-pad.js .pp-dot): one view each, so a new one pops in, an erased one dips and a refusal
     * shakes the row. Only how many there are is ever shown or animated. */
    private val dots=LinearLayout(context).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;minimumHeight=ui.dp(36)
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES;accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private var dotsShown=0
    private var goReady=false
    private val ease=android.view.animation.PathInterpolator(.32f,.72f,0f,1f)
    private fun moving()=com.skammessenger.chats.Motion.enabled()
    private fun dot(on:Boolean)=android.graphics.drawable.GradientDrawable().apply {
        shape=android.graphics.drawable.GradientDrawable.OVAL
        if(on)setColor(ui.ink) else { setColor(android.graphics.Color.TRANSPARENT);setStroke(maxOf(1,ui.dp(2)),ui.muted) }
    }
    /** A bounce through the scales given (each a keyframe at equal steps), [ms] long. */
    private fun bounce(v:View,ms:Long,vararg scales:Float) {
        v.animate().cancel();if(!moving()) { v.scaleX=1f;v.scaleY=1f;return }
        val a=android.animation.ValueAnimator.ofFloat(*scales).apply { duration=ms;interpolator=ease
            addUpdateListener { val s=it.animatedValue as Float;v.scaleX=s;v.scaleY=s } }
        a.start()
    }
    private val keys=GridLayout(context).apply { columnCount=3;isSaveEnabled=false }
    /** The bottom row's keys: backspace left of 0 (hidden while nothing is typed), the continue arrow right of it; with a
     * fixed length no arrow: the side key left of 0 (the fingerprint, or nothing), backspace right. */
    private lateinit var eraseKey:Button
    private lateinit var goKey:Button
    /** A PIN of this many digits goes as soon as it is typed, no confirming tap; 0: 4..16 and the arrow. */
    private var length=0
    /** The shorter known lengths below [length] -
     * at one of them the code goes after a short pause with no next digit; the longest goes at once. */
    private var shorter:List<Int> = emptyList()
    private var typedAt=0
    /** A new code: at most [limit], and it goes by itself at the limit. */
    private var limit=MAX_DIGITS
    private val maxDigits get()=if(length>0)length else limit
    /** The switch to a pattern is offered only to an account that already opens by one. */
    private val offersPattern=initial==Kind.PATTERN
    private val pattern=PatternView(context)
    private val patternBox=FrameLayout(context).apply { addView(pattern,FrameLayout.LayoutParams(ui.dp(264),ui.dp(264),Gravity.CENTER)) }
    private val toggle=ui.button("") { switchTo(if(kind==Kind.PIN)Kind.PATTERN else Kind.PIN) }
    /** Which key was pressed never reaches accessibility services: the key labels stay explorable for TalkBack, but the
     * click event carries no text (API 34+ also marks the keys as sensitive data). */
    private val quietClicks=object:View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityEvent(host:View,event:AccessibilityEvent) {
            super.onInitializeAccessibilityEvent(host,event)
            if(event.eventType==AccessibilityEvent.TYPE_VIEW_CLICKED) { event.text.clear();event.contentDescription=null }
        }
        override fun onPopulateAccessibilityEvent(host:View,event:AccessibilityEvent) {
            if(event.eventType!=AccessibilityEvent.TYPE_VIEW_CLICKED)super.onPopulateAccessibilityEvent(host,event)
        }
    }
    private fun key(label:String):Button {
            val cell=Button(view.context).apply {
                text=label;isSaveEnabled=false;filterTouchesWhenObscured=true;isAllCaps=false
                // 64 dp at the normal font; taller with a large font (UI audit 2026-10-08: at ×2 a digit needs more).
                minHeight=ui.dp(64);minimumHeight=ui.dp(64)
                textSize=24f;setTextColor(ui.ink);background=ui.pressable(32,ui.surface);accessibilityDelegate=quietClicks
                // UI audit 2026-11-01: the app's Golos (not the system font) and no press shadow, as the pad's other buttons.
                typeface=ui.mediumFont;stateListAnimator=null
                if(Build.VERSION.SDK_INT>=34)setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                when(label) {
                    "⌫" -> { contentDescription=ui.context.getString(R.string.cp_delete_digit);setOnClickListener { erase() };eraseKey=this
                        // A code of another length than the remembered one (set before 2026-10-26): a long press brings the arrow back.
                        setOnLongClickListener { freeLength();true } }
                    "→" -> { contentDescription=okLabel;textSize=26f;setOnClickListener { submitPin() };goKey=this }
                    "" -> { isEnabled=false;background=null;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                    else -> setOnClickListener { type(label[0]) }
                }
            }
            // Rows as tall as their keys (no weight: spare height on a wide screen must not stretch them); columns share the width.
            // Centred in the row, never on the text's
            // baseline (GridLayout's default for rows), which «⌫», «→» and the fingerprint key each have at another height.
            keys.addView(cell,GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED,GridLayout.CENTER),GridLayout.spec(GridLayout.UNDEFINED,1f)).apply {
                width=0;height=ViewGroup.LayoutParams.WRAP_CONTENT;setMargins(ui.dp(6),ui.dp(6),ui.dp(6),ui.dp(6))
            })
            return cell
    }
    /** The side key: a fingerprint sign-in left of 0 while the length is fixed. */
    private var side:Button?=null
    private var sideAction:Pair<String,()->Unit>?=null
    /** Below the keys (review 2026-10-26): after a refusal at a fixed length «Код другой длины» (the arrow back); with the
     * arrow back, the fingerprint as a link. */
    private val otherLength=ui.text(ui.context.getString(R.string.cp_other_length),14f).apply {
        setTextColor(ui.accent);gravity=Gravity.CENTER;setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(6));isClickable=true;visibility=View.GONE
        setOnClickListener { if(enabled)freeLength() } }
    private val fingerLink=ui.text("",14f).apply {
        setTextColor(ui.accent);gravity=Gravity.CENTER;setPadding(ui.dp(12),ui.dp(6),ui.dp(12),ui.dp(6));isClickable=true;visibility=View.GONE
        setOnClickListener { if(enabled)sideAction?.second?.invoke() } }
    private var refusedFixed=false
    /** On a full screen (NativeUnlockPad.screenPage centres the pad in the free height): «Код другой длины» keeps its room
     * while hidden, so a refusal never moves the pad (review 2026-11-03). */
    var steady=false
        set(value) { field=value;update() }
    private fun freeLength() {
        if(length==0)return
        length=0;wipe();bottomRow(null);refusedFixed=false
        sideAction?.let { (label,_) -> fingerLink.text=label;fingerLink.visibility=View.VISIBLE }
        update()
    }
    /** The last row: «⌫ 0 →», or with a fixed length «[side] 0 ⌫». */
    private fun bottomRow(sideKey:Pair<String,()->Unit>?) {
        while(keys.childCount>9)keys.removeViewAt(keys.childCount-1)
        side=null
        if(length==0) { key("⌫");key("0");key("→");return }
        val first=key("")
        if(sideKey!=null)first.apply {
            val (label,run)=sideKey
            isEnabled=true;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES;contentDescription=label
            background=ui.pressable(32,ui.surface);setOnClickListener { if(enabled)run() }
            // Drawn in the middle of the key, over it: the key keeps the size of the others (a drawable above the text made it
            // taller and moved the row).
            // The platform's own fingerprint sign (res/drawable/ic_skam_fingerprint).
            val glyph=requireNotNull(androidx.core.content.ContextCompat.getDrawable(context,R.drawable.ic_skam_fingerprint)).mutate().apply { setTint(ui.accent) }
            foreground=android.graphics.drawable.LayerDrawable(arrayOf(glyph)).apply {
                setLayerSize(0,ui.dp(30),ui.dp(30));setLayerGravity(0,Gravity.CENTER) }
            side=this
        }
        key("0");key("⌫")
        goKey=Button(view.context) // Never shown: the pad answers by itself.
    }
    init {
        for(label in listOf("1","2","3","4","5","6","7","8","9"))key(label)
        bottomRow(null)
        if(Build.VERSION.SDK_INT>=34)pattern.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        layout()
    }
    /** A PIN of [digits] digits (0: 4..16 with the arrow) answers as soon as the last one is typed;
     * [sideKey] (a fingerprint sign-in) sits left of 0. Before the pad is shown. */
    fun fixed(digits:Int,sideKey:Pair<String,()->Unit>?=null) {
        length=if(digits in MIN_DIGITS..MAX_DIGITS)digits else 0;shorter=emptyList()
        sideAction=if(length>0)sideKey else null;refusedFixed=false;fingerLink.visibility=View.GONE
        wipe();bottomRow(if(length>0)sideKey else null);update()
    }
    /** Every length a code of this phone is known with ([lengths], see [knownLengths]): the longest is the pad's own, a
     * shorter one goes after a 600 ms pause; none known: the arrow. */
    fun fixedAny(lengths:List<Int>,sideKey:Pair<String,()->Unit>?=null) {
        val known=lengths.filter { it in MIN_DIGITS..MAX_DIGITS }.distinct().sorted()
        fixed(known.lastOrNull() ?: 0,sideKey);shorter=known.dropLast(1);update()
    }
    /** A new code of 4..[max] digits: the arrow for a shorter one, by itself at [max]. */
    fun upTo(max:Int) { length=0;limit=max.coerceIn(MIN_DIGITS,MAX_DIGITS);wipe();bottomRow(null);update() }
    /** The fingerprint key arrives once the sign-in is known to have one - into a pad already shown, the
     * digits typed so far kept. */
    fun sideKey(sideKey:Pair<String,()->Unit>) {
        sideAction=sideKey
        if(length>0)bottomRow(sideKey) else { fingerLink.text=sideKey.first;fingerLink.visibility=View.VISIBLE }
        update()
    }
    /** Whether the fingerprint went into the pad's own row (the caller then leaves it out of its links). */
    val hasSideKey get()=side!=null
    /** The rows of the current kind: built here and on a switch of kind only. */
    private fun layout() {
        view.removeAllViews()
        fun row(child:View,gap:Int=12) { view.addView(child,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(gap) }) }
        if(kind==Kind.PIN) { row(dots);row(keys,0);row(otherLength,0);row(fingerLink,0) } else row(patternBox,16)
        toggle.text=if(kind==Kind.PIN)ui.context.getString(R.string.cp_draw_a_pattern) else ui.context.getString(R.string.cp_enter_pin)
        if(offersPattern)row(toggle)
        update()
    }
    /** What a keystroke, a refusal or a pause changes: the dots, the enabled states and the drawing. */
    private fun update() {
        // As many dots as the code has (a known length), else four growing to six, never more than six.
        // With codes of two lengths the dots grow from the shorter one (never telling there is a longer code).
        val wanted=if(length>0 && shorter.isEmpty())length else if(length>0)maxOf(shorter.first(),count) else minOf(MIN_SHOWN,maxOf(MIN_DIGITS,count))
        while(dots.childCount<wanted)dots.addView(View(dots.context),LinearLayout.LayoutParams(ui.dp(12),ui.dp(12)).apply { setMargins(ui.dp(7),0,ui.dp(7),0) })
        while(dots.childCount>wanted)dots.removeViewAt(dots.childCount-1)
        for(i in 0 until dots.childCount)dots.getChildAt(i).background=dot(i<count)
        // pin-pad.js: the new digit's dot pops (.35 → 1.28 → 1, 300 ms); an erased one dips (1 → .6 → 1, 200 ms).
        if(count>dotsShown && count>0 && count<=dots.childCount)bounce(dots.getChildAt(count-1),300,.35f,1.28f,1f)
        // Past the sixth dot of a longer code each new digit still answers: the last dot pops again.
        else if(count>dotsShown && count>dots.childCount && dots.childCount>0)bounce(dots.getChildAt(dots.childCount-1),300,.6f,1.2f,1f)
        else if(count<dotsShown && count<dots.childCount)bounce(dots.getChildAt(count),200,1f,.6f,1f)
        dotsShown=count
        dots.contentDescription=ui.context.getString(R.string.cp_digits_entered,count)
        toggle.isEnabled=enabled
        for(i in 0 until keys.childCount) { val k=keys.getChildAt(i);k.isEnabled=enabled && (k===side || !digitsResting && (k !is Button || k.text.isNotEmpty())) }
        // The arrow fills with the accent once enough digits are typed; backspace shows only while something is typed.
        val ready=enabled && count>=MIN_DIGITS
        goKey.isEnabled=ready
        // The arrow becoming ready pops (.6 → 1.12 → 1, 300 ms) as the page's.
        if(ready && !goReady)bounce(goKey,300,.6f,1.12f,1f)
        goReady=ready
        goKey.background=ui.pressable(32,if(ready)ui.accent else ui.surface)
        goKey.setTextColor(if(ready)ui.accentInk else ui.muted) // UI audit 2026-11-01: the theme's ink on the accent, not the ground.
        eraseKey.visibility=if(count>0)View.VISIBLE else View.INVISIBLE
        otherLength.visibility=if(length>0 && refusedFixed && kind==Kind.PIN)View.VISIBLE else if(steady && length>0 && kind==Kind.PIN)View.INVISIBLE else View.GONE
        pattern.invalidate()
    }
    private fun type(digit:Char) {
        if(!enabled || digitsResting || count>=maxDigits)return;digits[count++]=digit;update();PadHaptics.tick(ui.context)
        // The last digit shows filled for a moment, then the code goes (an erase in between keeps it).
        val at=++typedAt
        if(length>0 && count==length)view.postDelayed({ if(length>0 && count==length)submitPin() },110)
        else if(length>0 && count in shorter)view.postDelayed({ if(typedAt==at && count in shorter)submitPin() },600)
        else if(length==0 && limit<MAX_DIGITS && count==limit)view.postDelayed({ if(length==0 && count==limit)submitPin() },110)
    }
    private fun erase() { if(!enabled || digitsResting || count==0)return;digits[--count]='\u0000';update();PadHaptics.tick(ui.context) }
    private fun submitPin() {
        if(!enabled || kind!=Kind.PIN || count<MIN_DIGITS || (length>0 && count!=length && count !in shorter))return
        val code=digits.copyOf(count);reset();onSubmit(code,Kind.PIN)
    }
    private fun submitPattern() {
        if(!enabled || drawn==0)return
        val code=CharArray(drawn*2-1) { if(it%2==1)'-' else ('0'+nodes[it/2]) }
        nodes.fill(0);drawn=0;pattern.invalidate();onSubmit(code,Kind.PATTERN)
    }
    private fun has(n:Int):Boolean { for(i in 0 until drawn)if(nodes[i]==n)return true;return false }
    /** Adds point [n] (1..9), and the untouched middle point a line to it passes, as Android does. */
    private fun add(n:Int) {
        if(has(n))return
        val last=if(drawn>0)nodes[drawn-1] else 0
        if(last!=0)MIDDLE[minOf(last,n) to maxOf(last,n)]?.let { mid -> if(!has(mid))nodes[drawn++]=mid }
        nodes[drawn++]=n
    }
    /** The pad's confirming button text (a first start: «Дальше», then «Создать аккаунт»). */
    fun label(value:String) { goKey.contentDescription=value }
    fun switchTo(next:Kind) { if(next==kind)return;wipe();kind=next;layout();onKind(next) }
    fun setEnabled(value:Boolean) { enabled=value;update() }
    /** The digits rest (a pause after wrong codes, review 2026-10-26): the fingerprint key and the links stay usable. */
    private var digitsResting=false
    fun restDigits(on:Boolean) { digitsResting=on;update() }
    private fun wipe() { digits.fill('\u0000');count=0;nodes.fill(0);drawn=0;failed=false }
    /** Wipes what is typed or drawn (also after a refusal: the entry starts again). */
    fun reset() { wipe();update() }
    /** A refused code: a PIN starts again; the pattern's points show red until the next touch (the drawn line itself is
     * already wiped). */
    /** A refusal before this pad (the lock screen's pad comes again with it): «Код другой длины» shows. */
    fun refused() { if(length>0) { refusedFixed=true;update() };PadHaptics.wrong(ui.context) } // The lock screen's wrong code.
    fun wrong() {
        if(length>0)refusedFixed=true
        wipe();failed=kind==Kind.PATTERN;update();PadHaptics.wrong(ui.context)
        // A refusal shakes the row (pin-pad.js: -13, 11, -7, 4 px over 440 ms).
        val row=if(kind==Kind.PIN)dots else patternBox
        row.animate().cancel();row.translationX=0f
        if(moving()) {
            val d=ui.dp(1).toFloat()
            android.animation.ObjectAnimator.ofFloat(row,View.TRANSLATION_X,0f,-13*d,11*d,-7*d,4*d,0f).apply {
                duration=440;interpolator=android.view.animation.PathInterpolator(.36f,.07f,.19f,.97f) }.start()
        }
    }
    override fun close()=reset()

    @SuppressLint("ViewConstructor")
    private inner class PatternView(context:Context):View(context) {
        private val point=Paint(Paint.ANTI_ALIAS_FLAG)
        private val line=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND }
        private var tipX=-1f;private var tipY=-1f;private var drawing=false;private var finger=-1
        init {
            isSaveEnabled=false;filterTouchesWhenObscured=true;importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription=ui.context.getString(R.string.cp_pattern_swipe_across_the)
        }
        private fun cx(n:Int)=width*(((n-1)%3)*2+1)/6f
        private fun cy(n:Int)=height*(((n-1)/3)*2+1)/6f
        /** The page's hit area: 35 of 280 units around each point (lockcode CSS), an eighth of the side. */
        private fun hit(x:Float,y:Float):Int {
            val radius=minOf(width,height)/8f
            return (1..9).firstOrNull { n -> val dx=x-cx(n);val dy=y-cy(n);dx*dx+dy*dy<=radius*radius } ?: 0
        }
        override fun onDraw(canvas:Canvas) {
            val color=if(failed)ui.danger else ui.accent
            line.color=color;line.strokeWidth=ui.dp(4).toFloat()
            for(i in 1 until drawn)canvas.drawLine(cx(nodes[i-1]),cy(nodes[i-1]),cx(nodes[i]),cy(nodes[i]),line)
            if(drawing && drawn>0 && tipX>=0)canvas.drawLine(cx(nodes[drawn-1]),cy(nodes[drawn-1]),tipX,tipY,line)
            for(n in 1..9) {
                val on=has(n)
                point.color=when { !enabled -> ui.line;failed -> ui.danger;on -> color;else -> ui.muted }
                canvas.drawCircle(cx(n),cy(n),ui.dp(if(on)9 else 6).toFloat(),point)
            }
        }
        private fun stop() { drawing=false;finger=-1;tipX=-1f }
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event:MotionEvent):Boolean {
            if(!enabled) { if(drawing) { stop();nodes.fill(0);drawn=0;invalidate() };return false }
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    nodes.fill(0);drawn=0;failed=false;drawing=true;finger=event.getPointerId(0);track(event.x,event.y)
                }
                // One finger draws; a second one is ignored, and the line ends when the drawing finger lifts.
                MotionEvent.ACTION_MOVE -> if(drawing) {
                    val index=event.findPointerIndex(finger);if(index>=0)track(event.getX(index),event.getY(index))
                }
                MotionEvent.ACTION_POINTER_UP -> if(drawing && event.getPointerId(event.actionIndex)==finger) { stop();invalidate();submitPattern() }
                MotionEvent.ACTION_UP -> if(drawing) { stop();invalidate();submitPattern() }
                MotionEvent.ACTION_CANCEL -> if(drawing) { stop();nodes.fill(0);drawn=0;invalidate() }
            }
            return true
        }
        private fun track(x:Float,y:Float) {
            val n=hit(x,y);if(n!=0)add(n)
            tipX=x;tipY=y;invalidate()
        }
    }
    companion object {
        /** A new code has 4 to 6 digits (a pad making one answers at the sixth). */
        const val NEW_DIGITS=6
        private const val LENGTHS="skam_code_pad"
        /** How many digits this phone's code has (0: not known yet - learned at its first right entry; until then the arrow).
         * Only the length, never a digit; one for the phone (a hidden account's code is made with the same length). */
        /** Review 2026-10-26: every length a code of this phone was seen with (a hidden account's may differ from the visible
         * one's); the pads answer by themselves only while there is exactly one - else the arrow, never a cut-off code. */
        private fun lengths(context:Context):MutableSet<Int> =
            context.getSharedPreferences(LENGTHS,Context.MODE_PRIVATE).getString("lengths",null)?.split(',')
                ?.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in MIN_DIGITS..MAX_DIGITS } }?.toMutableSet() ?: mutableSetOf()
        private fun save(context:Context,set:Set<Int>)=context.getSharedPreferences(LENGTHS,Context.MODE_PRIVATE).edit()
            .putString("lengths",set.sorted().joinToString(",")).remove("digits").apply()
        fun knownLength(context:Context)=lengths(context).singleOrNull() ?: 0
        /** Every known length, shortest first. */
        fun knownLengths(context:Context)=lengths(context).sorted()
        private fun digitsOf(code:CharArray)=if(code.isNotEmpty() && code.all { it in '0'..'9' })code.size else 0
        /** A PIN of [code]'s length opened an account, was checked right or was set. */
        fun remember(context:Context,code:CharArray)=rememberLength(context,digitsOf(code))
        /** The same with only the length (0 or out of 4..16: nothing changes). */
        fun rememberLength(context:Context,digits:Int) {
            if(digits !in MIN_DIGITS..MAX_DIGITS)return
            val set=lengths(context);if(set.add(digits))save(context,set)
        }
        /** A code was changed from [old] to [next] (or set, [old] null; or turned off, [next] null): its length moves with it;
         * a pattern on either side forgets the lengths (the next PIN teaches its own). */
        fun replace(context:Context,old:CharArray?,next:CharArray?) {
            val set=lengths(context)
            if((old!=null && digitsOf(old)==0) || (next!=null && digitsOf(next)==0)) { save(context,emptySet());return }
            old?.let { set.remove(digitsOf(it)) };next?.let { set.add(digitsOf(it)) }
            save(context,set)
        }
        /** The phone has no account left (a visible account's erase takes the hidden one): no length is known. */
        fun forgetLengths(context:Context)=save(context,emptySet())
        const val MIN_DIGITS=4
        const val MAX_DIGITS=16
        const val MIN_POINTS=4
        private const val MIN_SHOWN=6
        private val MIDDLE=mapOf((1 to 3) to 2,(4 to 6) to 5,(7 to 9) to 8,(1 to 7) to 4,(2 to 8) to 5,(3 to 9) to 6,(1 to 9) to 5,(3 to 7) to 5)
        /** Points in a pattern code ("1-5-9-6" has four). */
        fun points(code:CharArray)=if(code.isEmpty())0 else (code.size+1)/2
    }
}

/** A light tick on every key of the code pad and a double buzz on a wrong code. */
private object PadHaptics {
    private fun vibrator(context:Context):android.os.Vibrator? =
        if(android.os.Build.VERSION.SDK_INT>=31)context.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") (context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator)
    fun tick(context:Context) { val v=vibrator(context)?.takeIf { it.hasVibrator() } ?: return
        runCatching { when {
            android.os.Build.VERSION.SDK_INT>=29 -> v.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK))
            android.os.Build.VERSION.SDK_INT>=26 -> v.vibrate(android.os.VibrationEffect.createOneShot(12,android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            else -> @Suppress("DEPRECATION") v.vibrate(12)
        } } }
    fun wrong(context:Context) { val v=vibrator(context)?.takeIf { it.hasVibrator() } ?: return
        val pattern=longArrayOf(0,45,70,45)
        runCatching { if(android.os.Build.VERSION.SDK_INT>=26)v.vibrate(android.os.VibrationEffect.createWaveform(pattern,-1)) else @Suppress("DEPRECATION") v.vibrate(pattern,-1) } }
}
