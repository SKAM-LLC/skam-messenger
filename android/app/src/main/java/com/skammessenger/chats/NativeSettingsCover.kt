package com.skammessenger.chats

import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** One Settings section as a native full-screen cover: the back button and the
 * section's title, then cards of rows as the page's list-group / list-row (screens.js renderSettingsContent). A section says
 * what it shows in [render]; [alive] false (lock, another account) closes it. Main thread. */
internal abstract class NativeSettingsCover(protected val activity:ComponentActivity,private val title:Int,private val onClosed:()->Unit):Closeable {
    protected val ui=WalletUi(activity)
    protected val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    private val cover=android.widget.FrameLayout(activity).apply { isSaveEnabled=false;setBackground(ui.background());isClickable=true }
    protected val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(16),ui.dp(4),ui.dp(16),ui.dp(40)) }
    private var back:androidx.activity.OnBackPressedCallback?=null
    private var stopInsets:()->Unit={}
    /** A change is on its way: the rows take no taps until it is done. */
    protected var busy=false
    private var asked:AlertDialog?=null
    private var wasCovered=false
    /** Main: whether another full screen stands over this one now (checked with the lock, every 250 ms). */
    protected open fun covered(on:Boolean) {}
    private fun coveredNow():Boolean {
        val p=cover.parent as? ViewGroup ?: return false
        for(i in p.indexOfChild(cover)+1 until p.childCount) { val v=p.getChildAt(i)
            if(v.visibility==View.VISIBLE && v.width>=p.width*.9f && v.height>=p.height*.6f && (v.background as? android.graphics.drawable.ColorDrawable)?.alpha==255)return true }
        return false
    }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!alive()) { close();return }
        val c=coveredNow();if(c!=wasCovered) { wasCovered=c;covered(c) } } }

    protected abstract fun alive():Boolean
    /** Off Main, its own thread; false: it could not start (the cover closes). */
    protected abstract fun run(task:Runnable):Boolean
    /** Main: the section's cards, drawn again after every change. */
    protected abstract fun render()
    /** Main, once mounted: the first read. */
    protected open fun start()=render()
    /** Main: the app came to the front again (back from Android's own settings, say). */
    protected open fun resumed() {}
    /** Main: back (the button or the gesture) inside the section - true when it went to the section's own previous page. */
    protected open fun back():Boolean=false
    private var heading:android.widget.TextView?=null
    private var page:ScrollView?=null
    /** Main: how far the section's page is scrolled now (0 at its top). */
    protected fun pagePlace()=page?.scrollY ?: 0
    /** Main: the page stands [y] down in the first frame after the cards just made are laid out - a section made again
     * keeps the place of the one it replaces. */
    protected fun placePage(y:Int,done:()->Unit={}) {
        val sv=page ?: return
        if(y<=0) { done();return }
        var frames=0
        val watcher=sv.viewTreeObserver
        watcher.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener { override fun onPreDraw():Boolean {
            if(!sv.isAttachedToWindow) { watcher.takeIf { it.isAlive }?.removeOnPreDrawListener(this);return true } // the screen went
            sv.scrollTo(0,y)
            // The cards drawn a second time right behind the
            // first were not all laid out yet, so the page stopped short (119 of 211 px); it is placed again each frame until
            // it stands there (a dozen frames at most).
            if(sv.scrollY>=y || ++frames>=12) { watcher.takeIf { it.isAlive }?.removeOnPreDrawListener(this);done() }
            return true } })
    }
    /** Main: the title of the page shown now (a section's inner page). */
    protected fun retitle(text:String) { heading?.text=text }
    private val lifecycle=androidx.lifecycle.LifecycleEventObserver { _,event -> if(event==androidx.lifecycle.Lifecycle.Event.ON_RESUME && !closed.get())resumed() }

    protected fun mount() {
        val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(16),ui.dp(8)) }
        head.addView(ui.iconButton("back",s(R.string.find_back)) { if(!back())close() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        head.addView(ui.text(s(title),19f,true).apply { setPadding(ui.dp(8),0,0,0);heading=this },LinearLayout.LayoutParams(0,-2,1f))
        column.addView(head)
        column.addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2))
        column.addView(ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;addView(body);page=this },LinearLayout.LayoutParams(-1,0,1f))
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        TwoPane.keepRight(activity,cover) { close() } // A wide window: right of the left column.
        stopInsets=ChatInsets.keep(cover,column,bottom=true)
        back=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { if(!back())close() } }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        Motion.pushIn(cover)
        stopWatch=ScreenWatch.add(watch)
        activity.lifecycle.addObserver(lifecycle)
        start()
    }
    protected val isClosed get()=closed.get()
    protected fun s(id:Int,vararg args:Any):String=activity.getString(id,*args)
    protected fun toast(text:String)=com.skammessenger.chats.AppNotice.show(activity,text)
    /** Off Main: [read], then [done] on Main while the cover is open. */
    protected fun <T> load(read:()->T,done:(T?)->Unit) {
        if(!run(Runnable { val r=runCatching { read() }.getOrNull()
                main.post { if(!closed.get())done(r) } }))close()
    }
    /** Off Main: a change on the account's or the phone's own; then [toast]ed and [after] (the state read again). */
    protected fun change(job:()->Unit,done:Int,failed:Int,after:()->Unit) {
        if(busy)return
        busy=true;render()
        if(!run(Runnable { val r=runCatching { job() }
                main.post { if(closed.get())return@post;busy=false;toast(s(if(r.isSuccess)done else failed));after() } })) { busy=false;render() }
    }
    protected fun group(title:Int?):LinearLayout {
        if(title!=null)body.addView(ui.text(s(title),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(16),ui.dp(4),ui.dp(6)) })
        val card=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;background=ui.card(18) }
        body.addView(card,LinearLayout.LayoutParams(-1,-2).apply { if(title==null)topMargin=ui.dp(16) });return card
    }
    /** A row: a switch when [checked] is set (tapped: the opposite of it), else a button ([tap] with null). */
    /** [end]: an icon button at the row's end (its icon, its words for TalkBack, its action), beside a button row. */
    protected fun row(card:LinearLayout,title:String,sub:String?,checked:Boolean?,enabled:Boolean=true,danger:Boolean=false,
                      end:Triple<String,String,()->Unit>?=null,tap:(Boolean?)->Unit) {
        val line=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(10),ui.dp(12))
            background=ui.pressable(18,android.graphics.Color.TRANSPARENT);isClickable=true;minimumHeight=ui.dp(56) }
        line.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            addView(ui.text(title,16f).apply { if(danger)setTextColor(ui.danger) });if(!sub.isNullOrEmpty())addView(ui.text(sub,13f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
        if(checked!=null) {
            val sw=Switch(activity).apply { isChecked=checked;isEnabled=enabled && !busy;isClickable=false;isFocusable=false }
            line.addView(sw)
            line.contentDescription=title+", "+s(if(checked)R.string.notif_on else R.string.notif_off)
            line.setOnClickListener { if(!busy && enabled && !closed.get())tap(!checked) }
        } else {
            line.contentDescription=title;line.isEnabled=enabled;line.alpha=if(enabled)1f else 0.5f
            line.setOnClickListener { if(!busy && enabled && !closed.get())tap(null) }
            end?.let { (icon,words,run) -> line.addView(android.widget.ImageButton(activity).apply {
                setImageDrawable(ui.icon(icon,ui.muted));background=ui.pressable(20,android.graphics.Color.TRANSPARENT);contentDescription=words
                setOnClickListener { if(!busy && enabled && !closed.get())run() } },LinearLayout.LayoutParams(ui.dp(44),ui.dp(44))) }
        }
        if(card.childCount>0)card.addView(View(activity).apply { setBackgroundColor(NativeChatListView.SEP) },LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)).apply { leftMargin=ui.dp(14) })
        card.addView(line,LinearLayout.LayoutParams(-1,-2))
    }
    /** One of several choices: a check mark beside the chosen one ([tap] on any). */
    protected fun pick(card:LinearLayout,title:String,sub:String?,chosen:Boolean,enabled:Boolean=true,tap:()->Unit) {
        val line=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            background=ui.pressable(18,android.graphics.Color.TRANSPARENT);isClickable=true;minimumHeight=ui.dp(56) }
        line.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            addView(ui.text(title,16f));if(!sub.isNullOrEmpty())addView(ui.text(sub,13f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
        if(chosen)line.addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon("check",ui.accent)) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)))
        line.contentDescription=title;line.isSelected=chosen;line.isEnabled=enabled;line.alpha=if(enabled)1f else 0.5f
        line.setOnClickListener { if(!busy && enabled && !closed.get())tap() }
        if(card.childCount>0)card.addView(View(activity).apply { setBackgroundColor(NativeChatListView.SEP) },LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)).apply { leftMargin=ui.dp(14) })
        card.addView(line,LinearLayout.LayoutParams(-1,-2))
    }
    protected fun note(text:String)=body.addView(ui.text(text,13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),ui.dp(4),0) })
    /** A dialog the cover owns (dismissed with it), shown where it stays. */
    protected fun dialog(d:AlertDialog) {
        runCatching { asked?.dismiss() }
        asked=d;ui.showSteady(d)
    }
    protected fun confirm(title:String,text:String,yes:String,then:()->Unit)=dialog(AlertDialog.Builder(activity).setTitle(title).setMessage(text)
        .setNegativeButton(s(R.string.notif_cancel),null).setPositiveButton(yes) { _,_ -> if(!closed.get() && alive())then() }.create())
    fun raise() { if(!closed.get())cover.bringToFront() }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        runCatching { asked?.dismiss() };asked=null
        stopWatch();back?.remove();stopInsets();activity.lifecycle.removeObserver(lifecycle)
        Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover);onClosed() }
    }
}
