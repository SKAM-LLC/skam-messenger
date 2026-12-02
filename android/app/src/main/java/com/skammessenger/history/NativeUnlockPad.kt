package com.skammessenger.history

import android.app.Activity
import android.app.AlertDialog
import android.view.WindowManager
import android.widget.LinearLayout
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** Secrets review 2026-10-20 (point 50, finding 3): the lock screen's code is typed natively, not on the page's pad (where
 * every digit lived on as a JS string and crossed the bridge as one). The app's own pad (NativeCodePad) in a secure window
 * of its own; the code leaves once, as characters, to [show]'s receiver, which wipes them. The page only says what to show
 * above the pad (the last refusal) and gets the open's answer. Main thread. */
internal class NativeUnlockPad(private val activity:Activity,private val pattern:Boolean) {
    private val ui=WalletUi(activity)
    private var dialog:android.app.Dialog?=null
    private var pad:NativeCodePad?=null
    private var answered=false
    private var failLine:android.widget.TextView?=null
    /** A line over the pad; the pad stays. */
    fun note(text:String) { failLine?.text=text }
    /** The fingerprint key added to a pad already shown (the start's pad learns that the sign-in has one only
     * once the start flow takes it); [stay]: the pad stays after the tap. */
    fun addSideKey(label:String,stay:Boolean,run:()->Unit) {
        pad?.sideKey(label to { if(!answered) { if(!stay) { answered=true;dismiss() };run() } })
    }
    private var onCancel:()->Unit={}
    /** Each [show] counts: a step that shows the next one from its answer keeps the window (the new code, then its repeat). */
    private var shows=0
    private var screenShown=false

    /** [code] gets the typed code (the receiver wipes it) or [cancel] runs - exactly one of them, once. */
    /** [title]/[note]: the step's words (the page's, not secret); [check]: a problem with what was typed (the pad stays). */
    /** [screen]: the lock screen's own look - the whole window, the SKAM mark, the
     * words and the pad, instead of a small dialog over the page's lock card. Every SKAM code is asked on it, so it is the default. */
    /** [fresh]: a new code is made (4..6 digits), else an existing one at its remembered length; [exact]:
     * a new code of exactly this many digits (a hidden account's: as many as the PIN's); [sideKey]: the fingerprint, in the
     * pad's last row when the length is known (else one more of [actions]); [stay] keeps the pad open after it. */
    fun show(message:String?,code:(CharArray)->Unit,cancel:()->Unit,title:String?=null,note:String?=null,check:(CharArray)->String?={ null },screen:Boolean=true,
             actions:List<Pair<String,()->Unit>> = emptyList(),fresh:Boolean=false,sideKey:Pair<String,()->Unit>?=null,exact:Int=0,stay:Boolean=false,
             pauseMs:Long=0,cancelable:Boolean=true) {
        shows++
        NativeCreatingCover.dropWhole() // A code to type is a question: never under a creation's or a wallet's picture.
        if(screen && screenShown && dialog!=null) { pad?.close();pad=null } else dismiss()
        answered=false;onCancel=cancel
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(4),ui.dp(20),0) }
        val fail=ui.text(message.orEmpty(),14f).apply { accessibilityLiveRegion=android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE;setTextColor(android.graphics.Color.parseColor("#FF8A80"));setPadding(0,0,0,ui.dp(8)) }
        var headingView:android.widget.TextView?=null
        val entry=NativeCodePad(activity,ui,if(pattern)NativeCodePad.Kind.PATTERN else NativeCodePad.Kind.PIN,activity.getString(R.string.unlock_pad_go),
            { kind -> fail.text=""
                // The pad's own heading follows a switch between PIN and pattern (a caller's own title stays).
                if(title.isNullOrBlank())headingView?.text=activity.getString(if(kind==NativeCodePad.Kind.PATTERN)R.string.unlock_pad_title_pattern else R.string.unlock_pad_title_pin)
            },onSubmit@{ chars,kind ->
                if(answered) { chars.fill('\u0000');return@onSubmit }
                if(kind==NativeCodePad.Kind.PATTERN && NativeCodePad.points(chars)<NativeCodePad.MIN_POINTS) {
                    chars.fill('\u0000');fail.text=activity.getString(R.string.unlock_pad_points,NativeCodePad.MIN_POINTS);return@onSubmit
                }
                val problem=check(chars)
                if(problem!=null) { chars.fill('\u0000');fail.text=problem;return@onSubmit }
                val copy=chars.copyOf();chars.fill('\u0000')
                answered=true;val at=shows
                try { code(copy) } finally { if(shows==at)dismiss() }
            })
        val side=sideKey?.let { (label,run) -> label to { if(!answered) { if(!stay) { answered=true;dismiss() };run() } } }
        entry.steady=screen
        when {
            pattern -> Unit // A pattern has no keypad: the fingerprint is a link (review 2026-10-26).
            exact>0 -> entry.fixed(exact)
            fresh -> entry.upTo(NativeCodePad.NEW_DIGITS)
            else -> entry.fixedAny(NativeCodePad.knownLengths(activity),side)
        }
        failLine=fail
        // The pause after wrong codes is counted down here, the keys resting until
        // it ends - never the page's old card instead of the pad.
        if(pauseMs>0) {
            // Review 2026-10-26: only the digits rest (the fingerprint is never paused by the vault), on the clock that keeps
            // running while the phone sleeps (the vault's own).
            entry.restDigits(true)
            val until=android.os.SystemClock.elapsedRealtime()+pauseMs
            val tick=object:Runnable { override fun run() {
                if(answered || pad!==entry)return
                val left=until-android.os.SystemClock.elapsedRealtime()
                if(left<=0) { entry.restDigits(false);fail.text="";return }
                fail.text=if(left>=60_000)activity.getString(R.string.entry_wait_minutes,((left+59_999)/60_000).toInt())
                    else activity.getString(R.string.entry_wait_seconds,((left+999)/1000).toInt())
                fail.postDelayed(this,minOf(1000L,left))
            } }
            fail.post(tick)
        }
        // The page reopens the pad with the last refusal: the way back to the arrow shows (review 2026-10-26).
        if(!fresh && !message.isNullOrBlank())entry.refused()
        // Not in the keypad (the length not known yet, a pattern): the fingerprint as a link, the same wrapper (review
        // 2026-10-26: the raw one closed the pad without an answer and the lock screen hung).
        val stayLink=if(side!=null && !entry.hasSideKey && stay)side else null
        val links=if(side!=null && !entry.hasSideKey && !stay)listOf(side)+actions else actions
        // Full screen: the note centred under the centred heading, and a blank line of its height when there is none, so the
        // keypad stays where it was between «Create a PIN» and «Repeat the PIN» (wallet audit 2026-11-03).
        if(!note.isNullOrBlank() || screen)box.addView(ui.text(note?.takeIf { it.isNotBlank() } ?: " ",14f,secondary=true).apply { setPadding(0,0,0,ui.dp(8))
            if(screen)gravity=android.view.Gravity.CENTER_HORIZONTAL;if(note.isNullOrBlank())visibility=android.view.View.INVISIBLE },
            android.widget.LinearLayout.LayoutParams(-1,-2))
        box.addView(fail);box.addView(entry.view)
        val heading=title?.takeIf { it.isNotBlank() } ?: activity.getString(if(pattern)R.string.unlock_pad_title_pattern else R.string.unlock_pad_title_pin)
        if(screen) { showScreen(box,heading,fail,entry,cancel,links,stayLink,cancelable);headingView=dialog?.window?.decorView?.findViewWithTag(HEADING);return }
        val shown=AlertDialog.Builder(activity)
            .setCustomTitle(ui.text(heading,20f,true).apply { setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(8)) })
            .setView(android.widget.ScrollView(activity).apply { addView(box) })
            .setNegativeButton(activity.getString(R.string.unlock_pad_cancel),null).create()
        shown.setCanceledOnTouchOutside(false)
        val cancelOnce={ if(!answered) { answered=true;dismiss();cancel() } }
        shown.setOnCancelListener { cancelOnce() }
        shown.setOnShowListener {
            ui.styleDialog(shown.window)
            shown.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { cancelOnce() }
        }
        // A dialog is a window of its own: it does not inherit the activity's FLAG_SECURE.
        com.skammessenger.ScreenCapturePolicy.follow(activity,shown.window)
        dialog=shown;pad=entry
        shown.show()
    }
    /** [cancelable] false: no «Отмена» - Back leaves SKAM, the page's old card
     * never shows behind the pad. */
    private fun showScreen(box:LinearLayout,heading:String,fail:android.widget.TextView,entry:NativeCodePad,cancel:()->Unit,actions:List<Pair<String,()->Unit>>,
                           stayLink:Pair<String,()->Unit>?=null,cancelable:Boolean=true) {
        val d=dialog.takeIf { screenShown } ?: screenWindow(activity,ui)
        fail.gravity=android.view.Gravity.CENTER
        val page=screenPage(activity,ui,heading,box).apply {
            for((label,run) in actions)addView(ui.text(label,15f).apply {
                setTextColor(ui.accent);gravity=android.view.Gravity.CENTER;setPadding(ui.dp(16),ui.dp(10),ui.dp(16),ui.dp(10));isClickable=true
                setOnClickListener { if(!answered) { answered=true;dismiss();run() } } })
            // A link that leaves the pad open (its own wrapper decides; the pad still answers by its code or cancel).
            stayLink?.let { (label,run) -> addView(ui.text(label,15f).apply {
                setTextColor(ui.accent);gravity=android.view.Gravity.CENTER;setPadding(ui.dp(16),ui.dp(10),ui.dp(16),ui.dp(10));isClickable=true
                setOnClickListener { run() } }) }
            if(cancelable)addView(ui.text(activity.getString(R.string.unlock_pad_cancel),15f,secondary=true).apply {
                gravity=android.view.Gravity.CENTER;setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12));isClickable=true
                setOnClickListener { if(!answered) { answered=true;dismiss();cancel() } } })
        }
        d.setContentView(page)
        d.setCancelable(cancelable);d.setOnCancelListener { if(!answered) { answered=true;dismiss();cancel() } }
        d.setOnKeyListener(if(cancelable)null else android.content.DialogInterface.OnKeyListener { _,key,event ->
            if(key==android.view.KeyEvent.KEYCODE_BACK) { if(event.action==android.view.KeyEvent.ACTION_UP)activity.moveTaskToBack(true);true } else false })
        val again=screenShown;dialog=d;pad=entry;screenShown=true
        if(!again) { d.show()
            // From Android 13 Back is no key event - the pad's own callback, added after
            // the dialog's (the newest wins), keeps it: the app goes behind, the pad stays.
            if(!cancelable && android.os.Build.VERSION.SDK_INT>=33)d.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { activity.moveTaskToBack(true) } }
    }
    companion object {
        /** The tag of [screenPage]'s heading (a pad's own heading follows its kind). */
        const val HEADING="skam-pad-heading"
        /** The lock screen's window: the whole screen on the app's ground, protected as the activity's window is (a dialog
         * does not inherit the activity's FLAG_SECURE). */
        fun screenWindow(activity:Activity,ui:WalletUi)=android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_NoActionBar).apply {
            window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(ui.ground))
                setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                com.skammessenger.ScreenCapturePolicy.follow(activity,this)
            }
        }
        /** Its page: the SKAM mark, [heading], then [body] (the words, the refusal line and the pad); the links the caller adds
         * stay at the bottom. The mark, the
         * heading and the pad sit lower - three fifths of the free height above them, two below (about a fifth of a phone's
         * screen; nothing on a screen too small for them, which scrolls). */
        fun screenPage(activity:Activity,ui:WalletUi,heading:String,body:android.view.View)=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;gravity=android.view.Gravity.CENTER_HORIZONTAL;setBackground(ui.background())
            setPadding(ui.dp(24),ui.dp(56),ui.dp(24),ui.dp(24))
            val middle=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=android.view.Gravity.CENTER_HORIZONTAL
                // UI audit 2026-11-01: the mark in the theme's accent («Мята» keeps the drawable's own green).
                addView(android.widget.ImageView(activity).apply { setImageResource(R.drawable.skam_launch_mark)
                    if(ui.theme.gradient)imageTintList=android.content.res.ColorStateList.valueOf(ui.accent) },LinearLayout.LayoutParams(ui.dp(64),ui.dp(64)))
                addView(ui.text(heading,24f,true).apply { gravity=android.view.Gravity.CENTER;setPadding(0,ui.dp(18),0,ui.dp(10));tag=HEADING },LinearLayout.LayoutParams(-1,-2))
                addView(body,LinearLayout.LayoutParams(-1,-2))
            }
            val low=android.widget.Space(activity)
            val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=android.view.Gravity.CENTER_HORIZONTAL
                // Four fifths of the free height above, one below (was 3:2).
                addView(android.widget.Space(activity),LinearLayout.LayoutParams(-1,0,4f))
                addView(middle,LinearLayout.LayoutParams(-1,-2))
                addView(low,LinearLayout.LayoutParams(-1,0,1f))
            }
            addView(android.widget.ScrollView(activity).apply { isFillViewport=true;addView(column) },LinearLayout.LayoutParams(-1,0,1f))
            // The window
            // reaches under the system's buttons, so the links at the bottom stand above them. The pad keeps its place - the
            // buttons' room is taken from the free height under it, as far as that goes.
            var room=0
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { v,insets ->
                room=insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()).bottom
                if(v.paddingBottom!=ui.dp(24)+room)v.setPadding(v.paddingLeft,v.paddingTop,v.paddingRight,ui.dp(24)+room)
                insets }
            low.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> middle.translationY=minOf(room*.8f,low.height.toFloat()) }
        }
    }
    /** Closed from outside (a lock, the page or the activity going): an unanswered pad answers as cancelled. */
    fun close() { if(!answered) { answered=true;dismiss();onCancel() } else dismiss() }
    /** Closes whatever is shown; an unanswered pad is not answered by this (the caller decides). */
    fun dismiss() {
        pad?.close();pad=null;screenShown=false
        val shown=dialog;dialog=null
        try { shown?.dismiss() } catch(_:Exception) { }
    }
}
