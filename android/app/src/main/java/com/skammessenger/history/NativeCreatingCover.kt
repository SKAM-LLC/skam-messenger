package com.skammessenger.history

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.skammessenger.chats.Motion
import com.skammessenger.chats.NativeHandshakeScene
import com.skammessenger.wallet.WalletUi

/** The
 * account's creation as one picture - the handshake (design/handshake, as the connection chip draws it) large in the middle,
 * [text] under it and «SKAM» at the bottom. It covers the welcome while its creation starts, the entry screen while it
 * creates and the preparation's own progress, so no page of text shows between the name and the chats. Every cover draws
 * the same moment of the pulse at the same place on the screen, so one taking over from another shows nothing. Main thread. */
@SuppressLint("ViewConstructor")
internal class NativeCreatingCover(context:Context,ui:WalletUi,text:String):FrameLayout(context) {
    /** A new account's making and an account's restore are the entry's own picture -
     * the lock in its ring over the water, the title and a line under it; anything else (the wallet's opening) keeps the
     * handshake. */
    private val entry=text==context.getString(com.skammessenger.R.string.welcome_creating) || text==context.getString(com.skammessenger.R.string.entry_restoring)
    private val scene=NativeHandshakeScene(context,ui)
    private val column=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL }
    private val brand=ui.text("SKAM",14f,bold=true,secondary=true).apply { letterSpacing=.32f }
    private val brandGap=ui.dp(40)
    private var pulse:ValueAnimator?=null
    private var pic:EntryPicView?=null
    init {
        isClickable=true;isFocusable=true;setBackground(ui.background())
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES;contentDescription=text
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        if(entry) {
            val look=EntryLook(context)
            addView(WaterView(context),LayoutParams(-1,-1))
            val restoring=text!=context.getString(com.skammessenger.R.string.welcome_creating)
            val way=if(restoring)EntryWelcomeBack.way(context) else null
            val made=EntryPicView(context,look,if(restoring)"restore" else "make").also { pic=it }
            column.addView(made,LinearLayout.LayoutParams(look.dp(176),look.dp(176)))
            val title=when { !restoring -> text;way=="link" -> context.getString(com.skammessenger.R.string.entry2_make_link_t);else -> text }
            // The title alone, no line about where the keys are.
            column.addView(look.title(title,26f,center=true),LinearLayout.LayoutParams(-2,-2).apply { topMargin=look.dp(28) })
            addView(column,LayoutParams(-1,-2,Gravity.CENTER))
        } else {
            column.addView(scene,LinearLayout.LayoutParams(ui.dp(186),ui.dp(60)))
            column.addView(ui.text(text,17f,secondary=true).apply { gravity=Gravity.CENTER;setPadding(ui.dp(24),ui.dp(22),ui.dp(24),0) },
                LinearLayout.LayoutParams(-2,-2))
            addView(column,LayoutParams(-2,-2,Gravity.CENTER))
            addView(brand,LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin=brandGap })
        }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if(entry) {
            // The ring closes round the lock as the time goes - from the first such picture, so one cover taking over from
            // another shows the same moment; it nears the full circle and waits there for the chats.
            if(since==0L)since=SystemClock.uptimeMillis()
            if(pulse==null) pulse=ValueAnimator.ofFloat(0f,1f).apply {
                duration=1000;repeatCount=ValueAnimator.INFINITE;interpolator=android.view.animation.LinearInterpolator()
                addUpdateListener { val s=(SystemClock.uptimeMillis()-since)/1000f
                    pic?.progress=if(!Motion.enabled())0.9f else (0.92f*(1-Math.exp(-s/1.1).toFloat())+0.06f*(1-Math.exp(-s/9.0).toFloat())) }
                start() }
        }
        // The pulse follows the clock, not its own start: a cover that takes over from another goes on from the same moment.
        else if(pulse==null && Motion.enabled()) pulse=ValueAnimator.ofFloat(0f,1f).apply {
            duration=PERIOD;repeatCount=ValueAnimator.INFINITE;interpolator=android.view.animation.LinearInterpolator()
            addUpdateListener { scene.phase=(SystemClock.uptimeMillis()%PERIOD)/PERIOD.toFloat();scene.invalidate() };start() }
        post { align() }
    }
    override fun onDetachedFromWindow() { pulse?.cancel();pulse=null;super.onDetachedFromWindow() }
    override fun onLayout(changed:Boolean,left:Int,top:Int,right:Int,bottom:Int) { super.onLayout(changed,left,top,right,bottom);align() }
    /** The picture in the middle of the screen and «SKAM» above its bottom, whatever window this cover is in (the welcome's
     * own window stops at the system bars, the whole app's does not). */
    private fun align() {
        if(!isAttachedToWindow || height==0)return
        val at=IntArray(2);getLocationOnScreen(at);val screen=screen()
        column.translationY=screen.exactCenterY()-(at[1]+column.top+column.height/2f)
        if(!entry)brand.translationY=(screen.bottom-brandGap).toFloat()-(at[1]+brand.bottom)
    }
    private fun screen():Rect {
        val manager=context.getSystemService(WindowManager::class.java)
        if(Build.VERSION.SDK_INT>=30)return manager.currentWindowMetrics.bounds
        val metrics=android.util.DisplayMetrics();@Suppress("DEPRECATION") manager.defaultDisplay.getRealMetrics(metrics)
        return Rect(0,0,metrics.widthPixels,metrics.heightPixels)
    }
    companion object {
        private const val PERIOD=1050L
        /** When the entry's picture first showed (its ring's clock); forgotten with the whole app's picture. */
        private var since=0L
        /** Over the chat list, its tabs and the start's own covers (Motion.OVER_TABS). */
        private const val WHOLE_Z=4f
        /** The cover over [host] (on top, filling it), once; [remove] takes it away again. */
        fun over(host:ViewGroup,ui:WalletUi,text:String):NativeCreatingCover {
            (0 until host.childCount).map { host.getChildAt(it) }.filterIsInstance<NativeCreatingCover>().firstOrNull()?.let { return it }
            return NativeCreatingCover(host.context,ui,text).also { host.addView(it,ViewGroup.LayoutParams(-1,-1)) }
        }
        /** An error or a question replaces the picture: the whole app's cover goes too, so it is read. */
        fun remove(host:ViewGroup) {
            (0 until host.childCount).map { host.getChildAt(it) }.filterIsInstance<NativeCreatingCover>().forEach { host.removeView(it) }
            dropWhole()
        }

        private var whole:NativeCreatingCover?=null
        /** The wallet's opening (the page locks and reopens the account under it): neither the lock nor the chats end it. */
        private var wholeWallet=false
        /** From «Создать аккаунт» to the chats one picture over
         * the whole app - over the page, the entry's own screens and the page's reload between them - until the chat list is
         * drawn ([finishWhole]), an error or a question is shown ([dropWhole], any [remove], any code pad) or [limitMs] pass.
         * [wallet]: the same picture while a new PIN opens the wallet, until the wallet's window ([dropWhole] from it). */
        fun overAll(activity:Activity,ui:WalletUi,text:String,wallet:Boolean=false,limitMs:Long=60_000) {
            if(whole!=null)return
            val cover=NativeCreatingCover(activity,ui,text).apply { translationZ=WHOLE_Z }
            activity.addContentView(cover,ViewGroup.LayoutParams(-1,-1))
            whole=cover;wholeWallet=wallet
            cover.postDelayed({ if(whole===cover)dropWhole() },limitMs)
        }
        private val afterWhole=ArrayList<()->Unit>()
        /** [run] once the picture is gone, at once without one: a sheet asked under it comes over what it covered. */
        fun afterWhole(run:()->Unit) { if(whole==null)run() else afterWhole.add(run) }
        private fun runAfter() { val waiting=afterWhole.toList();afterWhole.clear();waiting.forEach { runCatching { it() } } }
        /** The chats are drawn: a new account's picture fades out over them. */
        fun finishWhole() {
            if(wholeWallet)return
            val cover=whole ?: return
            whole=null;since=0L;cover.isClickable=false;cover.isFocusable=false;runAfter()
            // An account brought back at the welcome ends on «С возвращением!» over its first chats.
            (cover.context as? androidx.activity.ComponentActivity)?.let { a -> EntryWelcomeBack.way(a)?.let { EntryWelcomeBack.clear(a);EntryDoneScreen.show(a,back=true) {} } }
            if(Motion.enabled())cover.animate().alpha(0f).setDuration(220).withEndAction { (cover.parent as? ViewGroup)?.removeView(cover) }.start()
            else (cover.parent as? ViewGroup)?.removeView(cover)
        }
        /** At once (an error, a question, another start screen, the wallet's window; a lock - unless the wallet opens). */
        fun dropWhole(atLock:Boolean=false) {
            if(atLock && wholeWallet)return
            val cover=whole ?: return;whole=null;wholeWallet=false;since=0L;(cover.parent as? ViewGroup)?.removeView(cover);runAfter()
        }
    }
}
