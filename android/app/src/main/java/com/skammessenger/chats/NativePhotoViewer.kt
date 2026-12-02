package com.skammessenger.chats

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What a finger on the viewer is doing: nothing yet, panning a zoomed photo, sliding to another, or dragging it away. */
private enum class PhotoDrag { NONE,PAN,SLIDE,DROP }

/** The chat's photos full screen as the page's viewer (image-viewer.js,
 * photo-slide-track.js): it opens with a short zoom-in, pinch and a double tap zoom (up to ×4), a zoomed photo pans, a
 * swipe sideways goes to the chat's previous or next photo (the neighbour slides along), a swipe down closes it while the
 * black fades, and a single tap hides or shows the bar. In its own secure window; [alive] false (a lock) closes it.
 * [preview] is the chat's small copy (never recycled here); [full] decodes the full size, which the viewer owns and wipes.
 * Main thread. */
internal class NativePhotoViewer(private val activity:android.app.Activity,private val ui:WalletUi,private val ids:List<String>,start:Int,
                                 private val preview:(String)->Bitmap?,private val full:(String,(Bitmap?)->Unit)->Unit,
                                 private val alive:()->Boolean,
                                 /** The «⋮» items for a photo, given the bitmap shown. */
                                 private val menu:((String)->List<Pair<String,(Bitmap?)->Unit>>)?=null,
                                 private val title:String?=null,private val onClosed:()->Unit) {
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private var index=start.coerceIn(0,max(0,ids.size-1))
    /** Full-size copies, at most three (this photo and its neighbours); wiped when they go. */
    private val fulls=LinkedHashMap<String,Bitmap>()
    private val asked=HashSet<String>()
    private var closed=false
    /** Its window (the chat dismisses it with its other dialogs at a lock). */
    val dialog=Dialog(activity,android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
    private val root=FrameLayout(activity)
    private val stage=Stage(activity)
    private val counter=TextView(activity).apply { setTextColor(Color.WHITE);textSize=14f;alpha=.75f }
    private val bar=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(28),ui.dp(16),ui.dp(8))
        setBackgroundColor(Color.argb(110,0,0,0))
    }

    fun show() {
        bar.addView(ui.iconButton("back",activity.getString(R.string.photo_close)) { close() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        bar.addView(TextView(activity).apply { text=title ?: activity.getString(R.string.chats_photo);setTextColor(Color.WHITE);textSize=17f;setPadding(ui.dp(8),0,0,0)
            maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END },LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(counter)
        if(menu!=null)bar.addView(ui.iconButton("menu",activity.getString(R.string.photo_menu)) { openMenu() }.apply { setColorFilter(Color.WHITE) },
            LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)).apply { leftMargin=ui.dp(4) })
        root.addView(stage,FrameLayout.LayoutParams(-1,-1))
        root.addView(bar,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        // The bar clear of the status bar and a cutout (Android 15 draws this window edge to edge).
        ChatInsets.edges(root) { l,t,r,_ -> bar.setPadding(ui.dp(4)+l,maxOf(ui.dp(28),t+ui.dp(8)),ui.dp(16)+r,ui.dp(8)) }
        dialog.setContentView(root)
        com.skammessenger.ScreenCapturePolicy.follow(activity,dialog.window)
        dialog.setOnKeyListener { _,code,event -> if(code==android.view.KeyEvent.KEYCODE_BACK && event.action==android.view.KeyEvent.ACTION_UP) { close();true } else false }
        // From Android 13 Back comes as a callback, not a key (registered once shown).
        dialog.setOnShowListener { if(android.os.Build.VERSION.SDK_INT>=33)dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { close() } }
        dialog.setOnDismissListener { dialog.window?.let { AppNotice.leftWindow(it) };finish() }
        // 2026-11-19 (emulator with a camera cutout): the full-screen window kept clear of the cutout, and the chat showed through
        // that strip above the photo - drawn into it now (the bar keeps clear of it by its insets).
        dialog.window?.let { w -> androidx.core.view.WindowCompat.setDecorFitsSystemWindows(w,false)
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            if(android.os.Build.VERSION.SDK_INT>=28)w.attributes=w.attributes.apply {
            layoutInDisplayCutoutMode=android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES } }
        dialog.show()
        dialog.window?.let { AppNotice.overWindow(it) }
        // It opens with a short zoom-in (the page grows it from the bubble).
        if(Motion.enabled()) { stage.alpha=0f;stage.scaleX=.92f;stage.scaleY=.92f
            stage.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(android.view.animation.PathInterpolator(.32f,.72f,0f,1f)).start() }
        moved()
        stopWatch=ScreenWatch.add(watch)
    }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed)return;if(!alive()) { close();return } } }
    private fun openMenu() {
        val id=ids.getOrNull(index) ?: return
        val items=menu?.invoke(id).orEmpty();if(items.isEmpty())return
        val shown=fulls[id]?.takeIf { !it.isRecycled } ?: preview(id)
        val d=android.app.AlertDialog.Builder(activity).setItems(items.map { it.first }.toTypedArray()) { _,which -> if(!closed)items[which].second(shown) }.create()
        com.skammessenger.ScreenCapturePolicy.follow(activity,d.window);ui.showSteady(d)
    }
    fun close() { if(closed)return;runCatching { dialog.dismiss() } }
    private fun finish() {
        if(closed)return
        closed=true;stopWatch();stage.stop()
        for(b in fulls.values) if(!b.isRecycled) { if(b.isMutable)b.eraseColor(0);b.recycle() }
        fulls.clear();stage.invalidate();onClosed()
    }
    /** The photo shown changed: the counter, and the full sizes of it and its neighbours (the rest wiped). */
    private fun moved() {
        if(closed)return
        counter.text=if(ids.size>1)activity.getString(R.string.photo_counter,index+1,ids.size) else ""
        val keep=setOfNotNull(ids.getOrNull(index))
        val iter=fulls.entries.iterator()
        while(iter.hasNext()) { val e=iter.next();if(e.key !in keep) { if(!e.value.isRecycled) { if(e.value.isMutable)e.value.eraseColor(0);e.value.recycle() };iter.remove();asked.remove(e.key) } }
        for(id in keep) {
            if(id in fulls || !asked.add(id))continue
            full(id) { b -> if(closed || b==null || ids.getOrNull(index)!=id) { b?.let { if(it.isMutable)it.eraseColor(0);it.recycle() };asked.remove(id);return@full }
                fulls[id]=b;stage.invalidate() }
        }
        stage.invalidate()
    }
    private fun bitmap(at:Int):Bitmap? { val id=ids.getOrNull(at) ?: return null;return fulls[id]?.takeIf { !it.isRecycled } ?: preview(id)?.takeIf { !it.isRecycled } }

    @SuppressLint("ViewConstructor")
    private inner class Stage(context:Context):View(context) {
        private val paint=Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val matrix=Matrix();private val rect=RectF()
        /** The current photo's zoom (1: fitted) and pan, the sideways drag (paging) and the drag down (closing). */
        private var zoom=1f;private var panX=0f;private var panY=0f
        private var slide=0f;private var drop=0f
        private var drag=PhotoDrag.NONE
        private var anim:ValueAnimator?=null
        private val gap get()=ui.dp(12).toFloat()
        private val ease=android.view.animation.PathInterpolator(.2f,.8f,.3f,1f)
        init { contentDescription=context.getString(R.string.photo_hint);isClickable=true }
        /** The viewer closed: no animation runs on (its end would page and load). */
        fun stop() { val a=anim;anim=null;a?.cancel() }
        /** At rest again after a touch that moved nothing (a tap during a snap-back froze it part-way; review 2026-10-21). */
        private fun settle() {
            if(zoom<1.02f) { if(zoom!=1f || panX!=0f || panY!=0f || slide!=0f || drop!=0f)animateTo(1f,0f,0f,0f,0f);return }
            val x=panX;val y=panY;clamp();val cx=panX;val cy=panY;panX=x;panY=y
            if(cx!=x || cy!=y || slide!=0f || drop!=0f)animateTo(zoom,cx,cy,0f,0f)
        }

        private fun fit(b:Bitmap,out:RectF) {
            val s=min(width/b.width.toFloat(),height/b.height.toFloat())
            val w=b.width*s;val h=b.height*s;out.set((width-w)/2,(height-h)/2,(width+w)/2,(height+h)/2)
        }
        override fun onDraw(canvas:Canvas) {
            val fade=(1f-min(1f,abs(drop)/(height*.6f))).coerceIn(0f,1f)
            canvas.drawColor(Color.argb((255*fade).toInt(),0,0,0))
            for(at in index-1..index+1) {
                val b=bitmap(at) ?: continue
                fit(b,rect)
                matrix.reset()
                matrix.setRectToRect(RectF(0f,0f,b.width.toFloat(),b.height.toFloat()),rect,Matrix.ScaleToFit.FILL)
                if(at==index) {
                    matrix.postScale(zoom,zoom,width/2f,height/2f);matrix.postTranslate(panX+slide,panY+drop)
                    val shrink=1f-min(.15f,abs(drop)/(height*4f));matrix.postScale(shrink,shrink,width/2f,height/2f+drop)
                } else matrix.postTranslate((at-index)*(width+gap)+slide,0f)
                canvas.drawBitmap(b,matrix,paint)
            }
        }
        /** The pan kept inside the zoomed photo's edges. */
        private fun clamp() {
            val b=bitmap(index) ?: return;fit(b,rect)
            val mx=max(0f,(rect.width()*zoom-width)/2);val my=max(0f,(rect.height()*zoom-height)/2)
            panX=panX.coerceIn(-mx,mx);panY=panY.coerceIn(-my,my)
        }
        private fun animateTo(z:Float,px:Float,py:Float,s:Float,d:Float,ms:Long=260,then:()->Unit={}) {
            anim?.cancel()
            if(!Motion.enabled()) { zoom=z;panX=px;panY=py;slide=s;drop=d;invalidate();then();return }
            val z0=zoom;val x0=panX;val y0=panY;val s0=slide;val d0=drop
            anim=ValueAnimator.ofFloat(0f,1f).apply { duration=ms;interpolator=ease
                addUpdateListener { val f=it.animatedValue as Float;zoom=z0+(z-z0)*f;panX=x0+(px-x0)*f;panY=y0+(py-y0)*f;slide=s0+(s-s0)*f;drop=d0+(d-d0)*f;invalidate() }
                addListener(object:android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a:android.animation.Animator) { if(anim===a) { anim=null;then() } } })
                start() }
        }
        private val scaler=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d:ScaleGestureDetector):Boolean {
                if(drag==PhotoDrag.SLIDE || drag==PhotoDrag.DROP)return true
                val next=(zoom*d.scaleFactor).coerceIn(1f,4f);val f=next/zoom
                // Around the fingers' midpoint.
                panX=(panX-(d.focusX-width/2f))*f+(d.focusX-width/2f);panY=(panY-(d.focusY-height/2f))*f+(d.focusY-height/2f)
                zoom=next;clamp();drag=PhotoDrag.PAN;invalidate();return true
            }
        }).apply { isQuickScaleEnabled=false } // a double tap zooms by itself
        private val gestures=GestureDetector(context,object:GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e:MotionEvent):Boolean = true
            override fun onSingleTapConfirmed(e:MotionEvent):Boolean {
                val shown=bar.visibility==View.VISIBLE
                bar.animate().cancel()
                if(shown) bar.animate().alpha(0f).setDuration(160).withEndAction { bar.visibility=View.GONE }.start()
                else { bar.visibility=View.VISIBLE;bar.alpha=0f;bar.animate().alpha(1f).setDuration(160).start() }
                return true
            }
            override fun onDoubleTap(e:MotionEvent):Boolean {
                if(zoom>1.05f)animateTo(1f,0f,0f,0f,0f)
                else { val z=2.5f;var px=-(e.x-width/2f)*(z-1);var py=-(e.y-height/2f)*(z-1)
                    val b=bitmap(index);if(b!=null) { fit(b,rect);val mx=max(0f,(rect.width()*z-width)/2);val my=max(0f,(rect.height()*z-height)/2);px=px.coerceIn(-mx,mx);py=py.coerceIn(-my,my) }
                    animateTo(z,px,py,0f,0f) }
                return true
            }
            override fun onScroll(e1:MotionEvent?,e2:MotionEvent,dx:Float,dy:Float):Boolean {
                if(e2.pointerCount>1)return true
                if(drag==PhotoDrag.NONE)drag=when { zoom>1.05f -> PhotoDrag.PAN;abs(dx)>abs(dy) -> PhotoDrag.SLIDE;dy<0 -> PhotoDrag.DROP;else -> PhotoDrag.DROP }
                when(drag) {
                    PhotoDrag.PAN -> { panX-=dx;panY-=dy;clamp() }
                    PhotoDrag.SLIDE -> { slide-=dx
                        // The ends resist (no photo past the first or the last).
                        if((index==0 && slide>0) || (index==ids.size-1 && slide<0))slide+=dx*.65f }
                    PhotoDrag.DROP -> drop-=dy
                    PhotoDrag.NONE -> {}
                }
                invalidate();return true
            }
            override fun onFling(e1:MotionEvent?,e2:MotionEvent,vx:Float,vy:Float):Boolean {
                when(drag) {
                    PhotoDrag.SLIDE -> if(abs(vx)>1200) { go(if(vx<0)1 else -1);drag=PhotoDrag.NONE;return true }
                    PhotoDrag.DROP -> if(abs(vy)>1600) { away();drag=PhotoDrag.NONE;return true }
                    else -> {}
                }
                return false
            }
        })
        private fun go(step:Int) {
            val at=index+step
            if(at<0 || at>=ids.size) { animateTo(zoom,panX,panY,0f,0f);return }
            animateTo(zoom,panX,panY,-step*(width+gap),0f,240) { index=at;zoom=1f;panX=0f;panY=0f;slide=0f;drop=0f;moved() }
        }
        private fun away() { animateTo(zoom,panX,panY,0f,if(drop<0)-height.toFloat() else height.toFloat(),200) { close() } }
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event:MotionEvent):Boolean {
            // A new touch stops a running settle (before the detectors: a double tap's own zoom starts after this).
            if(event.actionMasked==MotionEvent.ACTION_DOWN)stop()
            scaler.onTouchEvent(event);gestures.onTouchEvent(event)
            if(event.actionMasked==MotionEvent.ACTION_UP || event.actionMasked==MotionEvent.ACTION_CANCEL) {
                if(anim==null) when(drag) {
                    PhotoDrag.SLIDE -> if(abs(slide)>width/4f)go(if(slide<0)1 else -1) else animateTo(zoom,panX,panY,0f,0f)
                    PhotoDrag.DROP -> if(abs(drop)>height/5f)away() else animateTo(zoom,panX,panY,0f,0f)
                    PhotoDrag.PAN -> if(zoom<1.02f)animateTo(1f,0f,0f,0f,0f)
                    PhotoDrag.NONE -> settle()
                }
                drag=PhotoDrag.NONE
            }
            return true
        }
    }
}
