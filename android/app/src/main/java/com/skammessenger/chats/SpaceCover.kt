package com.skammessenger.chats

import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** A full-screen cover whose pages
 * are a stack - forward pushes a page in from the right, back (the button or the gesture) takes it off, the first page's
 * back closes the cover. Each page draws its own header ([head]), its content ([body], scrolled) and what stays at the
 * bottom ([foot]: a button, «Создать»). [alive] false (lock, another account) closes it. Main thread. */
internal abstract class SpaceCover<P:Any>(protected val activity:ComponentActivity,first:P,private val onClosed:()->Unit):Closeable {
    protected val ui=WalletUi(activity)
    protected val sp=SpaceUi(activity,ui)
    protected val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    private val cover=LiveCover(activity).apply { isSaveEnabled=false;setBackground(ui.background());isClickable=true }
    private val column=FrameLayout(activity)
    protected val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=ui.dp(56) }
    private val scroll=ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false }
    protected val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    protected val foot=FrameLayout(activity)
    private val toasts=FrameLayout(activity)
    private var back:androidx.activity.OnBackPressedCallback?=null
    private var stopInsets:()->Unit={}
    private val held=ArrayList<Dialog>()
    /** A change is on its way: what changes takes no taps until it is done. */
    protected var busy=false
    private class Entry<P>(val page:P,var scrollY:Int=0)
    private val stack=ArrayList<Entry<P>>().apply { add(Entry(first)) }
    protected val page:P get()=stack.last().page
    protected val depth get()=stack.size
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!alive()) { close();return } } }
    private val lifecycle=androidx.lifecycle.LifecycleEventObserver { _,event -> if(event==androidx.lifecycle.Lifecycle.Event.ON_RESUME && !closed.get())resumed() }

    protected abstract fun alive():Boolean
    /** Off Main, its own thread; false: it could not start (the cover closes). */
    protected abstract fun run(task:Runnable):Boolean
    /** Main: [page] drawn again (after every change): [head], [body] and [foot] are empty when it is called. */
    protected abstract fun draw(page:P)
    /** Main, once mounted. */
    protected open fun start() {}
    protected open fun resumed() {}
    /** Main: [page] left for [next] (null: closed) - true keeps it (asked first). */
    protected open fun leaving(page:P,next:P?):Boolean=false
    /** Main: the stack changed ([page] now on top). */
    protected open fun shown(page:P) {}

    protected fun mount() {
        val stackView=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        stackView.addView(head,LinearLayout.LayoutParams(-1,-2))
        // A minimised call's bar under the page's header (CallBar).
        stackView.addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2))
        scroll.addView(body,FrameLayout.LayoutParams(-1,-2))
        stackView.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        column.addView(stackView,FrameLayout.LayoutParams(-1,-1))
        column.addView(foot,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        column.addView(toasts,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        stopInsets=ChatInsets.keep(cover,column,bottom=true)
        back=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { goBack() } }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        Motion.pushIn(cover)
        stopWatch=ScreenWatch.add(watch)
        activity.lifecycle.addObserver(lifecycle)
        render();shown(page);start()
    }
    protected val isClosed get()=closed.get()
    protected fun s(id:Int,vararg args:Any):String=activity.getString(id,*args)
    protected fun plural(id:Int,n:Int):String=activity.resources.getQuantityString(id,n,n)

    /** Main: the page on top drawn again, where it was scrolled. */
    protected fun render() {
        if(closed.get())return
        head.removeAllViews();body.removeAllViews();foot.removeAllViews()
        body.setPadding(0,0,0,ui.dp(32))
        draw(page)
    }
    /** Forward to [next]. */
    protected fun push(next:P) {
        if(closed.get() || leaving(page,next))return
        stack.last().scrollY=scroll.scrollY
        stack.add(Entry(next));swapTo(false)
    }
    /** [next] in place of the page on top (no way back to it). */
    protected fun replace(next:P) {
        if(closed.get())return
        stack[stack.size-1]=Entry(next);swapTo(false)
    }
    /** Back one page; on the first, the cover closes. */
    protected fun goBack() {
        if(closed.get())return
        if(stack.size<=1) { if(!leaving(page,null))close();return }
        if(leaving(page,stack[stack.size-2].page))return
        stack.removeAt(stack.size-1);swapTo(true)
    }
    /** The first page, then [next] over it (a flow that ended: its steps are no way back). */
    protected fun rootThen(next:P) {
        if(closed.get())return
        while(stack.size>1)stack.removeAt(stack.size-1)
        stack.add(Entry(next));swapTo(false)
    }
    /** Back without asking (a page that asked has its answer). */
    protected fun dropTop() { if(stack.size<=1)close() else { stack.removeAt(stack.size-1);swapTo(true) } }
    private fun swapTo(backwards:Boolean) {
        ChatInsets.hideKeyboard(cover)
        render()
        val y=if(backwards)stack.last().scrollY else 0
        scroll.scrollTo(0,0);if(y>0)scroll.post { scroll.scrollTo(0,y) }
        Motion.contentIn(column.getChildAt(0),backwards)
        shown(page)
    }
    /** Pages under the top one whose page [which] picks drop out (a page shown with stale state). */
    protected fun pages()=stack.map { it.page }

    /** Off Main: [read], then [done] on Main while the cover is open. */
    protected fun <T> load(read:()->T,done:(Result<T>)->Unit) {
        if(!run(Runnable { val r=runCatching { read() };main.post { if(!closed.get())done(r) } }))close()
    }
    /** Off Main: [job] while [busy] (the page drawn so), then [after] on Main with whether it went through; a failure is
     * told by its message. */
    protected fun work(job:()->Unit,failed:String,after:(Boolean)->Unit) {
        if(busy)return
        busy=true;render()
        if(!run(Runnable { val r=runCatching { job() }
                main.post { if(closed.get())return@post;busy=false
                    r.exceptionOrNull()?.let { toast(it.message?.takeIf { m -> m.isNotBlank() && m.length<160 } ?: failed) }
                    after(r.isSuccess) } })) { busy=false;render() }
    }

    /** The header's back arrow. */
    protected fun headBack(label:String=s(R.string.find_back),close:Boolean=false) {
        head.setPadding(ui.dp(6),0,ui.dp(6),0)
        head.addView(sp.iconButton(if(close)"cross" else "back",label,ui.ink) { goBack() })
    }
    /** The header's title (19, semibold) and its count in grey. */
    protected fun headTitle(title:String,count:String?=null) {
        val t=sp.line(if(count==null)title else "$title  $count",19f,2)
        if(count!=null) t.text=android.text.SpannableString("$title  $count").apply {
            setSpan(android.text.style.ForegroundColorSpan(ui.muted),title.length+2,length,0)
            // TypefaceSpan(Typeface) is Android 9+: older phones keep the title's font for the count (it crashed there).
            if(android.os.Build.VERSION.SDK_INT>=28)setSpan(android.text.style.TypefaceSpan(ui.mediumFont),title.length+2,length,0) }
        androidx.core.view.ViewCompat.setAccessibilityHeading(t,true)
        head.addView(t,LinearLayout.LayoutParams(0,-2,1f).apply { leftMargin=ui.dp(4) })
    }
    /** A header's text action at its end («+ Роль», «Готово»). */
    protected fun headAction(label:String,iconName:String?,enabled:Boolean=true,tap:()->Unit) {
        val a=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(12),0,ui.dp(14),0)
            isClickable=true;isFocusable=true;background=sp.press(24);contentDescription=label;minimumHeight=ui.dp(48)
            if(iconName!=null)addView(sp.iconView(iconName,ui.accent,20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(4) })
            addView(sp.line(label,15f,2,ui.accent).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
            setOnClickListener { if(!busy && isEnabled)tap() } }
        sp.enable(a,enabled)
        head.addView(a,LinearLayout.LayoutParams(-2,ui.dp(48)))
    }
    /** What stays at the bottom over the content (the content keeps clear of it by [reserve] dp). */
    protected fun pin(view:View,reserve:Int,margin:Int=20,bottom:Int=28) {
        foot.addView(view,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply { leftMargin=ui.dp(margin);rightMargin=ui.dp(margin);bottomMargin=ui.dp(bottom) })
        body.setPadding(0,0,0,ui.dp(reserve))
    }

    /** A dialog or sheet the cover owns (dismissed with it). */
    protected fun hold(d:Dialog):Dialog {
        held.removeAll { !it.isShowing };held.add(d)
        return d
    }
    protected fun sheet(title:String?)=sp.sheet(title,s(R.string.notif_cancel)).also { hold(it.dialog) }
    protected fun showSheet(sheet:SpaceUi.Sheet) { if(!closed.get() && alive())sheet.dialog.show() }
    /** «Are you sure» as a sheet: [title], [text], [yes] in red, «Отмена». */
    protected fun confirm(title:String,text:String,yes:String,iconName:String="trash",danger:Boolean=true,then:()->Unit) {
        val sh=sheet(null)
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(16),ui.dp(20),0) }
        box.addView(android.widget.FrameLayout(activity).apply { background=sp.round(if(danger)SpaceUi.shade(0xFF6A5E,.14f) else SpaceUi.shade(SkamTheme.now.accent,.16f),sp.dpf(28f))
            addView(sp.iconView(iconName,if(danger)ui.danger else ui.accent),FrameLayout.LayoutParams(ui.dp(24),ui.dp(24),Gravity.CENTER)) },
            LinearLayout.LayoutParams(ui.dp(56),ui.dp(56)).apply { bottomMargin=ui.dp(16) })
        box.addView(sp.text(title,21f,2).apply { androidx.core.view.ViewCompat.setAccessibilityHeading(this,true) })
        box.addView(sp.text(text,15f,0,ui.muted).apply { setPadding(0,ui.dp(8),0,ui.dp(22)) })
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL }
        row.addView(sp.button(s(R.string.notif_cancel),SpaceUi.Kind.SECONDARY) { sh.dialog.dismiss() },LinearLayout.LayoutParams(0,ui.dp(52),1f).apply { rightMargin=ui.dp(10) })
        row.addView(sp.button(yes,if(danger)SpaceUi.Kind.DANGER else SpaceUi.Kind.PRIMARY) { sh.dialog.dismiss();if(!closed.get() && alive())then() },LinearLayout.LayoutParams(0,ui.dp(52),1f))
        box.addView(row)
        sh.body.addView(box)
        showSheet(sh)
    }

    /** The cover's toast (StToast): a check, [text], [action]; 2.5 s, its time running out along its bottom. */
    protected fun toast(text:String,iconName:String="check",action:Pair<String,()->Unit>?=null) {
        if(closed.get())return
        toasts.removeAllViews()
        val t=FrameLayout(activity).apply { background=sp.round(ui.ink,sp.dpf(18f));elevation=sp.dpf(12f);clipToOutline=true
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(8),ui.dp(6),ui.dp(8));minimumHeight=ui.dp(56) }
        row.addView(FrameLayout(activity).apply { background=sp.round(SpaceUi.ACCENT_INK,sp.dpf(14f))
            addView(sp.iconView(iconName,ui.accent,16),FrameLayout.LayoutParams(ui.dp(16),ui.dp(16),Gravity.CENTER)) },LinearLayout.LayoutParams(ui.dp(28),ui.dp(28)).apply { rightMargin=ui.dp(12) })
        row.addView(sp.text(text,15f,2,ui.ground).apply { maxLines=3 },LinearLayout.LayoutParams(0,-2,1f))
        // UI audit 2026-11-01: the action in the theme's own deep shade (out) on the light toast; «Мята» keeps its green.
        if(action!=null)row.addView(sp.line(action.first,14.5f,2,if(!ui.theme.gradient)android.graphics.Color.parseColor("#2F6B53") else ui.theme.out).apply {
            gravity=Gravity.CENTER;setPadding(ui.dp(12),0,ui.dp(12),0);background=sp.press(14);isClickable=true
            setOnClickListener { toasts.removeAllViews();action.second() } },LinearLayout.LayoutParams(-2,ui.dp(44)))
        else row.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8))
        t.addView(row,FrameLayout.LayoutParams(-1,-2))
        val time=View(activity).apply { setBackgroundColor(ui.accent);pivotX=0f }
        t.addView(time,FrameLayout.LayoutParams(-1,ui.dp(3),Gravity.BOTTOM))
        val lift=if(foot.childCount>0 && foot.height>0) foot.height else ui.dp(28)
        toasts.addView(t,FrameLayout.LayoutParams(-1,-2).apply { leftMargin=ui.dp(12);rightMargin=ui.dp(12);bottomMargin=lift })
        Motion.rise(t,24f,300)
        val gone=Runnable { if(t.parent!=null) { if(Motion.enabled())t.animate().alpha(0f).setDuration(200).withEndAction { toasts.removeView(t) }.start() else toasts.removeView(t) } }
        if(Motion.enabled())time.animate().scaleX(0f).setDuration(2500).setInterpolator(android.view.animation.LinearInterpolator()).start()
        main.postDelayed(gone,if(action!=null)4000 else 2500)
    }

    fun raise() { if(!closed.get()) { cover.bringToFront();raised() } }
    /** Main: just raised over the other covers. */
    protected open fun raised() {}
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        for(d in held)runCatching { d.dismiss() };held.clear()
        stopWatch();back?.remove();stopInsets();activity.lifecycle.removeObserver(lifecycle)
        ChatInsets.hideKeyboard(cover)
        Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover);onClosed() }
    }
    /** Closed at once (another tab chosen). */
    fun closeNow() { Motion.instantly { close() } }
}
