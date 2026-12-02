package com.skammessenger.history

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** «Войти с другого телефона» - a QR of a fresh session (DeviceLink.NewPhone)
 * for the old phone's camera, then the six digits that came to the old phone's «S.K.A.M — system», then the account's seed
 * and name, once, through [done] on Main (null: closed without them), as the recovery phrase's screen gives its seed. Its own
 * window; the screen stays on while it waits; leaving the app or Back ends the session (the old phone hears «cancelled»). */
internal class NativeDeviceLinkScreen private constructor(
    private val activity:ComponentActivity,window:NativeSecureWindow,private val origin:String,
    private var done:((ByteArray?,String)->Unit)?,
):Closeable {
    private val look=EntryLook(activity)
    private val ui=look.ui
    private val entry=EntryStage(activity,look).apply { keepScreenOn=true }
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"skam-device-link-new").apply { isDaemon=true } }
    private var shown:Closeable?=null
    private var closed=false
    private var session:DeviceLink.NewPhone?=null
    private var polling:ScheduledFuture<*>?=null
    private var stage:DeviceLink.Stage?=null
    private var asked=false
    private val content=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private val message=look.err().apply { isSaveEnabled=false }
    private val field=EditText(activity).apply {
        isSaveEnabled=false;isSingleLine=true;gravity=Gravity.CENTER;textSize=26f;letterSpacing=0.3f
        inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD;filters=arrayOf(InputFilter.LengthFilter(6))
        if(Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        hint="••••••";ui.styleInput(this)
        setOnEditorActionListener { _,_,_ -> submit();true }
    }
    val view=FrameLayout(activity).apply {
        isSaveEnabled=false;setBackground(ui.background());keepScreenOn=true
        addView(ScrollView(activity).apply {
            isFillViewport=true;isSaveEnabled=false
            addView(NativeEntryColumn(activity,ui.dp(560),content),ViewGroup.LayoutParams(-1,-2))
        },FrameLayout.LayoutParams(-1,-1))
    }.also { NativeEntryUi.insetPadding(it,content,ui.dp(20),ui.dp(24),ui.dp(20),ui.dp(24)) }
    private val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP || event==Lifecycle.Event.ON_DESTROY)close() }

    init {
        demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
        demand(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),VaultError.LOCKED)
        try {
            activity.lifecycle.addObserver(observer)
            shown=window.show(entry) { close() }
            begin()
        } catch(error:Exception) { close();throw error }
    }
    private fun str(id:Int)=activity.getString(id)
    private fun line(text:String,heading:Boolean=false,secondary:Boolean=false):TextView =
        ui.text(text,if(heading)24f else 17f,bold=heading,secondary=secondary).also {
            if(heading)NativeEntryUi.heading(it)
            content.addView(it,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(if(heading)20 else 16) })
        }
    /** A new session (a new QR): the old one, if any, is told it is over. */
    private fun begin() {
        val old=session;session=null;polling?.cancel(false);polling=null
        old?.let { s -> worker.execute { runCatching { s.cancel() };s.close() } }
        stage=null;asked=false;message.text="";field.text?.clear()
        worker.execute {
            val made=runCatching { DeviceLink.NewPhone(DeviceLinkSodium,DeviceLinkHttp(origin)) { System.currentTimeMillis() } }.getOrNull()
            val bitmap=made?.let { runCatching { qr(it.qr) }.getOrNull() }
            main.post {
                if(closed) { made?.close();return@post }
                if(made==null || bitmap==null) { made?.close();showEnd(R.string.link_failed);return@post }
                session=made;showQr(bitmap)
                polling=worker.scheduleWithFixedDelay({ tick(made) },DeviceLink.POLL_MS,DeviceLink.POLL_MS,TimeUnit.MILLISECONDS)
            }
        }
    }
    /** The worker: one look at the mailbox; a lost connection is tried again on the next turn. */
    private fun tick(s:DeviceLink.NewPhone) {
        val next=try { s.poll() } catch(_:Exception) { return }
        main.post { if(!closed && session===s)follow(s,next) }
    }
    private fun follow(s:DeviceLink.NewPhone,next:DeviceLink.Stage) {
        if(next==stage)return
        val before=stage;stage=next
        when(next) {
            DeviceLink.Stage.WAITING -> {}
            DeviceLink.Stage.CODE -> if(before==DeviceLink.Stage.CHECKING) {
                field.text?.clear();field.isEnabled=true;message.text=activity.getString(R.string.link_wrong,s.left)
            } else showCode()
            DeviceLink.Stage.CHECKING,DeviceLink.Stage.RECEIVING -> { field.isEnabled=false;message.text=str(R.string.link_checking) }
            DeviceLink.Stage.DONE -> {
                polling?.cancel(false);polling=null
                val seed=s.takeSeed();val name=s.name;s.takeHistory()?.let { LinkHistory.keep(it) };s.close();session=null
                val to=done;done=null
                close()
                if(seed==null) { to?.invoke(null,"");return } // The page's call is always answered.
                if(to==null)seed.fill(0) else to(seed,name)
            }
            DeviceLink.Stage.WRONG_LAST -> showEnd(R.string.link_wrong_last)
            DeviceLink.Stage.EXPIRED -> showEnd(R.string.link_expired)
            DeviceLink.Stage.CANCELLED -> showEnd(R.string.link_cancelled)
            DeviceLink.Stage.FAILED -> showEnd(R.string.link_failed)
        }
    }
    // Redrawn 2026-11-10 to the entry: the QR on a light card with SKAM's mark, the wait, then six boxes.
    private fun page(back:Boolean,build:LinearLayout.()->Unit)=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL
        addView(look.top(if(back) ({ close() }) else null),LinearLayout.LayoutParams(-1,look.dp(44)))
        build()
    }
    private fun LinearLayout.put(v:View,top:Int=0,bottom:Int=0,width:Int=-1,gravity:Int=-1)=addView(v,LinearLayout.LayoutParams(width,-2).apply {
        topMargin=look.dp(top);bottomMargin=look.dp(bottom);if(gravity!=-1)this.gravity=gravity })
    private fun showQr(bitmap:Bitmap) {
        (message.parent as? ViewGroup)?.removeView(message)
        entry.show(page(true) {
            put(look.title(str(R.string.link_title)),8)
            // The old phone's way there in its own words: Settings → Security → Devices → «Connect a phone by QR».
            put(look.sub(activity.getString(R.string.link_intro,listOf(R.string.settings_title,R.string.settings_security,R.string.sec_devices).joinToString(" → ") { str(it) },str(R.string.sec_link))),8)
            // The code on its own light card: a camera reads it on a dark screen too (as ProfileQr).
            addView(FrameLayout(activity).apply { background=look.box(26f,Color.parseColor("#F3F3F5"),Color.TRANSPARENT,0f);setPadding(look.dp(17),look.dp(17),look.dp(17),look.dp(17))
                addView(ImageView(activity).apply { setImageBitmap(bitmap);contentDescription=str(R.string.link_title) },FrameLayout.LayoutParams(-1,-1)) },
                LinearLayout.LayoutParams(look.dp(226),look.dp(226)).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=look.dp(22) })
            addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
                addView(EntryDots(activity,look),LinearLayout.LayoutParams(-2,-2).apply { rightMargin=look.dp(10) })
                addView(look.text(str(R.string.link_waiting),15.5f)) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=look.dp(20) })
            put(look.text(str(R.string.entry2_link_ttl),12.5f,look.muted,center=true),10)
            addView(look.grow())
            put(message)
        })
    }
    private var watching=false
    private val boxes=List(6) { look.text("",25f,look.ink,ui.titleFont,true).apply { gravity=Gravity.CENTER } }
    private fun paintBoxes() {
        val v=field.text?.toString().orEmpty();val on=field.hasFocus()
        boxes.forEachIndexed { k,b -> b.text=v.getOrNull(k)?.toString() ?: ""
            b.background=look.box(14f,stroke=if(on && k==minOf(5,v.length))look.accent else look.line) }
    }
    private fun showCode() {
        if(asked)return
        asked=true
        (message.parent as? ViewGroup)?.removeView(message);(field.parent as? ViewGroup)?.removeView(field)
        if(!watching) { watching=true
            field.addTextChangedListener(object:android.text.TextWatcher { override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun afterTextChanged(s:android.text.Editable?) { if(!closed)paintBoxes() } })
            field.setOnFocusChangeListener { _,_ -> if(!closed)paintBoxes() } }
        field.setTextColor(Color.TRANSPARENT);field.background=null;field.isCursorVisible=false;field.setHintTextColor(Color.TRANSPARENT)
        entry.show(page(true) {
            addView(look.grow(0.55f))
            put(look.title(str(R.string.link_code_title),28f,center=true))
            put(look.sub(str(R.string.link_code_intro),center=true),10)
            val row=FrameLayout(activity)
            // The six boxes share the width there
            // is, never wider than they were (46 + 8 each).
            val most=look.dp(6*54)
            val line=object:LinearLayout(activity) { override fun onMeasure(w:Int,h:Int) {
                val room=if(MeasureSpec.getMode(w)==MeasureSpec.UNSPECIFIED)most else minOf(most,MeasureSpec.getSize(w))
                super.onMeasure(MeasureSpec.makeMeasureSpec(room,MeasureSpec.EXACTLY),h) } }.apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER }
            boxes.forEach { (it.parent as? ViewGroup)?.removeView(it);line.addView(it,LinearLayout.LayoutParams(0,look.dp(58),1f).apply { leftMargin=look.dp(4);rightMargin=look.dp(4) }) }
            row.addView(line,FrameLayout.LayoutParams(-2,-2,Gravity.CENTER))
            row.addView(field,FrameLayout.LayoutParams(-1,look.dp(58)))
            put(row,24)
            put(message,12,8)
            put(look.primary(str(R.string.link_confirm)) { submit() })
            addView(look.grow())
        })
        paintBoxes()
        field.isEnabled=true;field.requestFocus()
        runCatching { activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(field,0) }
    }
    private fun submit() {
        val s=session ?: return
        if(closed || stage!=DeviceLink.Stage.CODE)return
        val code=field.text?.toString().orEmpty()
        if(!Regex("^[0-9]{6}$").matches(code)) { message.text=str(R.string.link_code_six);return }
        field.isEnabled=false;message.text=str(R.string.link_checking)
        worker.execute {
            val sent=try { s.submit(code) } catch(_:Exception) { false }
            main.post {
                if(closed || session!==s)return@post
                if(sent) { stage=DeviceLink.Stage.CHECKING } else if(s.stage==DeviceLink.Stage.CODE) { field.isEnabled=true;message.text=str(R.string.link_failed) }
                else follow(s,s.stage)
            }
        }
    }
    private fun showEnd(text:Int) {
        polling?.cancel(false);polling=null
        (message.parent as? ViewGroup)?.removeView(message)
        message.setTextColor(look.danger);message.text=str(text)
        entry.show(page(true) {
            addView(look.grow(0.55f))
            put(look.title(str(R.string.link_title),26f,center=true))
            put(message,14,8)
            put(look.primary(str(R.string.link_again)) { begin() },8)
            addView(look.grow())
        })
    }
    private fun qr(text:String):Bitmap {
        val side=512
        // The mark in the middle: the code keeps the most of its error correction for it.
        val m=com.google.zxing.qrcode.QRCodeWriter().encode(text,com.google.zxing.BarcodeFormat.QR_CODE,side,side,
            mapOf(com.google.zxing.EncodeHintType.MARGIN to 0,com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.H))
        val ink=Color.parseColor("#0A0A0B")
        val bitmap=Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888).apply { setPixels(IntArray(side*side) { i -> if(m[i%side,i/side])ink else Color.parseColor("#F3F3F5") },0,side,0,0,side,side) }
        val c=android.graphics.Canvas(bitmap);val p=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val box=side*0.27f;val l=(side-box)/2
        p.color=ink;c.drawRoundRect(android.graphics.RectF(l,l,l+box,l+box),box*0.26f,box*0.26f,p)
        p.color=Color.parseColor("#8FF5C8")
        val k=box*0.62f/110f;val ox=side/2f-39*k;val oy=side/2f-55*k
        for((col,row) in EntryMarkView.MARK) { val cx=ox+((col-1)*16+7)*k;val cy=oy+(row*16+7)*k;val h=7*k
            c.drawRoundRect(android.graphics.RectF(cx-h,cy-h,cx+h,cy+h),3.5f*k,3.5f*k,p) }
        return bitmap
    }
    override fun close() {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post { close() };return }
        if(closed)return
        closed=true
        polling?.cancel(false);polling=null
        val s=session;session=null
        val window=shown;shown=null;val to=done;done=null
        listOf<()->Unit>({ field.text?.clear() },{ content.removeAllViews() },{ window?.close() },{ activity.lifecycle.removeObserver(observer) },
            { worker.execute { s?.let { runCatching { it.cancel() };it.close() } };worker.shutdown() },{ to?.invoke(null,"") })
            .forEach { try { it() } catch(_:Exception) { } }
    }

    companion object {
        /** Over [activity] in its own window, against [origin]'s mailbox; [done] gets the seed (the receiver wipes it) and the
         * account's name, or null, exactly once, on Main. Main thread, in the foreground. */
        fun show(activity:ComponentActivity,origin:String,done:(ByteArray?,String)->Unit):NativeDeviceLinkScreen {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            // FLAG_SECURE (review 2026-11-03): a screenshot or a recording of the QR would give the session to whoever has it.
            // The QA app alone leaves it off: its emulator check reads the QR from a screenshot.
            return NativeDeviceLinkScreen(activity,NativeSecureWindow.of(activity,secret=!com.skammessenger.BuildConfig.QA_BUILD),origin,done)
        }
    }
}
