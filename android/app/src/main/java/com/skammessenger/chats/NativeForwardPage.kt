package com.skammessenger.chats

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import kotlin.math.abs
import kotlin.math.ceil

/** «Переслать» brings Telegram's sheet up over the chat - its handle, «Искать…», the chats four to
 * a row under their round photos. The chat stays in sight above it, the messages being forwarded too ([onTop] gets the
 * sheet's top on the screen once it is up). It is dragged: up to the whole height, down to close; a tap above it or Back
 * closes it too. A tap on a chat gives its key to [pick]; closing gives null. [photo] reads a chat's photo off Main and
 * hands it back on Main (null: none). Main thread. */
internal class NativeForwardPage(private val activity:ComponentActivity,private val ui:WalletUi,
                                 private val targets:List<Pair<String,String>>,
                                 private val photo:(String,(Bitmap?)->Unit)->Unit,
                                 private val onTop:(Int)->Unit={},
                                 private val pick:(String?)->Unit) {
    private val photos=HashMap<String,Bitmap?>()
    private var shown=targets.indices.toList()
    private var done=false
    private var back:OnBackPressedCallback?=null
    private var motion:ValueAnimator?=null
    // Telegram's share sheet: 56 dp photos, 12 sp names under them, four to a row.
    private val avatarSide=ui.dp(56)
    private val rowHeight=ui.dp(102)
    private val chromeHeight=ui.dp(76) // the handle and the search field
    private var bottomRoom=0
    private val scrim=View(activity).apply { setBackgroundColor(Color.BLACK);alpha=0f }
    private val search=EditText(activity)
    private val empty=TextView(activity)
    private val grid=GridView(activity)
    private val sheet=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL;isClickable=true
        val r=ui.dp(16).toFloat()
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadii=floatArrayOf(r,r,r,r,0f,0f,0f,0f) }
    }
    private val cover=Frame()

    private val adapter=object:BaseAdapter() {
        override fun getCount()=shown.size
        override fun getItem(position:Int)=targets[shown[position]]
        override fun getItemId(position:Int)=shown[position].toLong()
        override fun getView(position:Int,convertView:View?,parent:ViewGroup):View {
            val (key,title)=targets[shown[position]]
            val cell=(convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;minimumHeight=rowHeight
                setPadding(ui.dp(2),ui.dp(8),ui.dp(2),ui.dp(6));background=ui.pressable(14,Color.TRANSPARENT)
                addView(ChatAvatarView(activity,ui.titleFont),LinearLayout.LayoutParams(avatarSide,avatarSide))
                addView(TextView(activity).apply { textSize=12f;setTextColor(ui.ink);typeface=ui.bodyFont;maxLines=2;gravity=Gravity.CENTER
                    ellipsize=android.text.TextUtils.TruncateAt.END;setLineSpacing(0f,.95f) },
                    LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
            }
            if(!photos.containsKey(key)) { photos[key]=null;photo(key) { b -> if(b!=null && !done) { photos[key]=b;notifyDataSetChanged() } } }
            (cell.getChildAt(0) as ChatAvatarView).set(title.take(1).uppercase(),AvatarTone.colors(key.substringAfter(':')),photos[key])
            (cell.getChildAt(1) as TextView).text=title
            cell.contentDescription=title
            return cell
        }
    }

    fun show() {
        sheet.addView(View(activity).apply { background=GradientDrawable().apply { setColor(ui.muted);cornerRadius=ui.dp(2).toFloat() };alpha=.45f },
            LinearLayout.LayoutParams(ui.dp(36),ui.dp(4)).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=ui.dp(8);bottomMargin=ui.dp(8) })
        val field=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(12),0,ui.dp(12),0)
            background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=ui.dp(20).toFloat() }
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("search",ui.muted));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                LinearLayout.LayoutParams(ui.dp(20),ui.dp(20)))
            addView(search.apply {
                background=null;isSingleLine=true;isSaveEnabled=false;textSize=16f;typeface=ui.bodyFont;setTextColor(ui.ink);setHintTextColor(ui.muted)
                hint=activity.getString(R.string.forward_search_hint);setPadding(ui.dp(10),0,0,0)
                imeOptions=EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
                setOnFocusChangeListener { _,focused -> if(focused)settle(expandedAt()) }
                addTextChangedListener(object:TextWatcher {
                    override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int)=Unit
                    override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int)=Unit
                    override fun afterTextChanged(s:Editable?) {
                        val needle=s?.toString()?.trim()?.lowercase().orEmpty()
                        shown=targets.indices.filter { needle.isEmpty() || targets[it].second.lowercase().contains(needle) }
                        empty.visibility=if(shown.isEmpty())View.VISIBLE else View.GONE;adapter.notifyDataSetChanged()
                    }
                })
            },LinearLayout.LayoutParams(0,-1,1f))
        }
        sheet.addView(field,LinearLayout.LayoutParams(-1,ui.dp(40)).apply { leftMargin=ui.dp(12);rightMargin=ui.dp(12);bottomMargin=ui.dp(8) })
        sheet.addView(empty.apply { text=activity.getString(R.string.chats_empty);textSize=15f;setTextColor(ui.muted);typeface=ui.bodyFont
            gravity=Gravity.CENTER;setPadding(0,ui.dp(28),0,ui.dp(28));visibility=if(targets.isEmpty())View.VISIBLE else View.GONE },
            LinearLayout.LayoutParams(-1,-2))
        sheet.addView(grid.apply {
            numColumns=4;stretchMode=GridView.STRETCH_COLUMN_WIDTH;selector=ColorDrawable(Color.TRANSPARENT);isVerticalScrollBarEnabled=false
            overScrollMode=View.OVER_SCROLL_NEVER;setPadding(ui.dp(6),0,ui.dp(6),0);clipToPadding=false;adapter=this@NativeForwardPage.adapter
            setOnItemClickListener { _,_,position,_ -> shown.getOrNull(position)?.let { finish(targets[it].first) } }
        },LinearLayout.LayoutParams(-1,0,1f))

        cover.addView(scrim,FrameLayout.LayoutParams(-1,-1))
        cover.addView(sheet,FrameLayout.LayoutParams(-1,-1,Gravity.BOTTOM))
        cover.translationZ=Motion.OVER_TABS
        sheet.visibility=View.INVISIBLE
        activity.addContentView(cover,ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        // The sheet reaches up to the status bar; under it the navigation bar's room, or the keyboard's.
        var first=true
        ChatInsets.edges(cover) { _,top,_,bottom ->
            (sheet.layoutParams as FrameLayout.LayoutParams).topMargin=top;bottomRoom=bottom
            sheet.setPadding(0,0,0,bottom);sheet.requestLayout()
            if(first) { first=false;sheet.post { open() } }
        }
        cover.postDelayed({ if(first) { first=false;open() } },300) // no insets came
        back=object:OnBackPressedCallback(true) { override fun handleOnBackPressed() { finish(null) } }
        activity.onBackPressedDispatcher.addCallback(activity,back!!)
    }

    /** The sheet's offset when it stands at its first height: two rows and part of the third when there are more. */
    private fun peekAt():Float {
        val rows=ceil(targets.size/4f).toInt()
        val shownRows=if(rows<=2)maxOf(rows,1).toFloat() else 2.45f
        val peek=chromeHeight+(if(targets.isEmpty())ui.dp(80).toFloat() else shownRows*rowHeight)+bottomRoom
        return maxOf(0f,sheet.height-peek)
    }
    /** All the way up when the chats do not fit the first height; else the first height is the whole sheet. */
    private fun expandedAt()=if(ceil(targets.size/4f)>2)0f else peekAt()
    private fun open() {
        if(done)return
        sheet.translationY=sheet.height.toFloat();sheet.visibility=View.VISIBLE
        settle(peekAt(),ms=260L) { if(!done) { val at=IntArray(2);cover.getLocationOnScreen(at);onTop(at[1]+sheet.top+peekAt().toInt()) } }
    }
    private fun dim() { val h=sheet.height.coerceAtLeast(1);scrim.alpha=.28f*(1f-sheet.translationY/h).coerceIn(0f,1f) }
    private fun settle(to:Float,ms:Long=220L,end:()->Unit={}) {
        motion?.cancel()
        if(!Motion.enabled()) { sheet.translationY=to;dim();end();return }
        motion=ValueAnimator.ofFloat(sheet.translationY,to).apply { duration=ms;interpolator=android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener { sheet.translationY=it.animatedValue as Float;dim() }
            addListener(object:android.animation.AnimatorListenerAdapter() {
                private var cancelled=false
                override fun onAnimationCancel(animation:android.animation.Animator) { cancelled=true }
                override fun onAnimationEnd(animation:android.animation.Animator) { if(!cancelled)end() } })
            start() }
    }
    /** Where a drag let go goes: closed past a third of the first height (or a fling down), else the nearer stop. */
    private fun released(velocity:Float) {
        val t=sheet.translationY;val peek=peekAt();val top=expandedAt()
        when {
            velocity>ui.dp(900) || t>peek+(sheet.height-peek)*.3f -> finish(null)
            velocity< -ui.dp(900) -> settle(top)
            t<peek && t<(top+peek)/2f -> settle(top)
            else -> settle(peek)
        }
    }

    /** Leaves with [key] picked (null: none). Once. */
    fun finish(key:String?) {
        if(done)return;done=true
        back?.remove();back=null;ChatInsets.hideKeyboard(cover)
        val gone={ (cover.parent as? ViewGroup)?.removeView(cover)
            for(b in photos.values)b?.let { if(!it.isRecycled)it.recycle() };photos.clear() }
        if(key!=null || !Motion.enabled())gone() else settle(sheet.height.toFloat(),ms=200L) { gone() }
        pick(key)
    }

    /** The cover: the sheet follows a drag; the chats scroll once it is all the way up (a drag down with them at their top moves
     * the sheet again). */
    private inner class Frame:FrameLayout(activity) {
        private val slop=ViewConfiguration.get(activity).scaledTouchSlop
        private var downY=0f;private var startT=0f;private var dragging=false;private var outside=false
        private var tracker:VelocityTracker?=null
        init { isClickable=true;isSaveEnabled=false }
        override fun onInterceptTouchEvent(e:MotionEvent):Boolean {
            if(done)return true
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY=e.rawY;startT=sheet.translationY;dragging=false
                    outside=e.y<sheet.top+sheet.translationY;if(outside)return true }
                MotionEvent.ACTION_MOVE -> {
                    val dy=e.rawY-downY
                    if(!dragging && abs(dy)>slop) {
                        val atTop=sheet.translationY<=expandedAt()+.5f
                        dragging=if(!atTop)true else dy>0 && !grid.canScrollVertically(-1)
                        if(dragging) { motion?.cancel();downY=e.rawY;startT=sheet.translationY
                            tracker?.recycle();tracker=VelocityTracker.obtain() }
                    }
                    if(dragging)return true
                }
            }
            return false
        }
        override fun onTouchEvent(e:MotionEvent):Boolean {
            if(done)return true
            tracker?.addMovement(e) // the cover never moves: its own coordinates do
            when(e.actionMasked) {
                MotionEvent.ACTION_MOVE -> if(dragging) { sheet.translationY=(startT+e.rawY-downY).coerceIn(expandedAt(),sheet.height.toFloat());dim() }
                MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> {
                    if(dragging) { val v=tracker?.let { it.computeCurrentVelocity(1000);it.yVelocity } ?: 0f;dragging=false;released(v) }
                    else if(outside && e.actionMasked==MotionEvent.ACTION_UP && abs(e.rawY-downY)<slop)finish(null)
                    tracker?.recycle();tracker=null;outside=false
                }
            }
            return true
        }
    }
}
