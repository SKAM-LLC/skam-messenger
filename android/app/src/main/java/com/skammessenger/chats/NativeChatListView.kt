package com.skammessenger.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.skammessenger.wallet.WalletUi

/** One row of the chat list as the native screen draws it (data only; where it comes from is the caller's business). */
internal data class ChatRow(
    val key:String,
    val title:String,
    val preview:CharSequence,
    val time:String,
    val unread:Int=0,
    val mention:Boolean=false,
    val missedCall:Boolean=false,
    val letter:String,
    /** The avatar's gradient (AvatarTone.colors of the account id). */
    val tone:Pair<Int,Int>,
    val photo:Bitmap?=null,
    /** The account's avatar frame (avatar-frame-choice.js through the page; null: none) and the «Админ» chip. */
    val frame:FrameSpec?=null,
    val admin:Boolean=false,
    /** The seed of the frame's motion (the account's own). */
    val seed:Float=0f,
    /** A section's label between rows («Сообщения» under the found chats): [title] only, not tappable. */
    val section:Boolean=false,
    /** Its notifications are off now (the bell-off beside the time). */
    val muted:Boolean=false,
    /** Open beside the list (two panes, TwoPane): the row is marked, as Telegram marks the chat on the right. */
    val selected:Boolean=false,
    /** Pinned to the top - a pin where the unread count would be. */
    val pinned:Boolean=false,
    /** The unread count drawn grey (muted chats, the archive's row), as Telegram's. */
    val quietBadge:Boolean=false,
    /** The newest message's time (ms), for «Отметить прочитанным». */
    val newest:Long=0L,
    /** Chosen - a check on the avatar. */
    val checked:Boolean=false,
    /** The newest message's attachment as a small picture before the line (its sender's blurred preview),
     * with a play mark for a video or a GIF. */
    val thumb:Bitmap?=null,
    val thumbPlay:Boolean=false,
    /** A slim row - a half-size
     * icon and half the height, for the «Недавние звонки» entry at the top of the contacts. */
    val compact:Boolean=false,
)

/** The Tone chat list natively - the same look as the web list
 * (artifacts/native-chats-spec.md, ref-chatlist.png): «Чаты», the compose button, the search field and rows of 76 with
 * a 54 avatar, the name, a two-line preview, the time and the unread badge. Sizes are the web's CSS pixels at the web's
 * interface scale (.88), so the native list looks as the owner sees it today. Main thread only. */
internal class NativeChatListView(context:Context, private val ui:WalletUi,
                                  private val onOpen:(ChatRow)->Unit,
                                  /** The compose button (itself: a menu opens beside it). */
                                  private val onCompose:(View)->Unit,
                                  private val onSearch:(String)->Unit,
                                  /** The heading, the button's icon and label and the search hint (the contacts use their own). */
                                  private val title:String=context.getString(com.skammessenger.R.string.chats_title),
                                  private val actionIcon:String="pencil",
                                  private val actionLabel:String=context.getString(com.skammessenger.R.string.chats_compose),
                                  private val searchHint:String=context.getString(com.skammessenger.R.string.chats_search_hint),
                                  /** The padlock beside the compose button (the page's «Чаты» header); null: none. */
                                  private val onLock:(()->Unit)?=null,
                                  /** A long press on a row; null: none. */
                                  private val onHold:((ChatRow,View)->Unit)?=null,
                                  /** Pulled down from the top: read again; the argument ends the indicator. */
                                  private val onPull:((()->Unit)->Unit)?=null,
                                  /** A row swiped left far enough (the archive); null: no swipes. */
                                  private val onSwipe:((ChatRow)->Unit)?=null,
                                  /** The search field goes under the heading while the list is scrolled
                                   * down, and a loupe beside the padlock brings it back. */
                                  private val hidesSearch:Boolean=false,
                                  /** Pulled down at the top, the list
                                   * gives way a little and springs back (no reading again). */
                                  private val elastic:Boolean=false):LinearLayout(context) {
    /** The padlock: shown only with a PIN to open the app again. Declared before the views that set it. */
    private var lockView:ImageView?=null
    private var lockWanted=false
    /** «Архив чатов» opened in this list - its own heading and a back arrow. */
    private var archiveBack:ImageView?=null
    private var titleView:TextView?=null
    private var composeView:ImageView?=null
    private var archiveExit:(()->Unit)?=null
    fun setArchive(on:Boolean,exit:(()->Unit)?) {
        archiveExit=exit
        archiveBack?.visibility=if(on)View.VISIBLE else View.GONE
        titleView?.text=if(on)context.getString(com.skammessenger.R.string.chats_archive_title) else title
        composeView?.visibility=if(on)View.GONE else View.VISIBLE
        lockView?.visibility=if(!on && lockWanted)View.VISIBLE else View.GONE
    }
    fun clearSearch() { if(search.text.isNotEmpty())search.setText("") }
    /** A touch on the rows: the keyboard goes; an empty field gives up its cursor and folds with the rows again (fold). */
    private fun dropSearch() {
        if(!search.hasFocus())return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(search.windowToken,0)
        if(search.text.isEmpty())search.clearFocus()
    }
    /** The search field's band ([hidesSearch]): its height goes to nothing and the field slides up under the heading. */
    private var searchBox:FrameLayout?=null
    private var searchField:View?=null
    private var loupeView:ImageView?=null
    private var searchClear:ImageView?=null
    /** The ✕ in the field: shown while something is typed or the field has the cursor. */
    private fun clearTo() {
        val v=searchClear ?: return
        val want=search.text.isNotEmpty() || search.hasFocus()
        if((v.visibility==View.VISIBLE)==want)return
        v.animate().cancel();v.visibility=if(want)View.VISIBLE else View.GONE
        if(want && Motion.enabled()) { v.alpha=0f;v.scaleX=.6f;v.scaleY=.6f;v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start() }
        else { v.alpha=1f;v.scaleX=1f;v.scaleY=1f }
    }
    /** The heading folds with the rows themselves. As the top row comes up to the
     * search, the search goes up out of sight with it, then the line of «Чаты» and its buttons; scrolled back down they come
     * out again the same way, so the rows never leave a gap under them. Among the chats a scroll back up (24 dp) brings the
     * buttons alone (quick); «Чаты» shows only when the rows bring it back. The search stays while it is used, the heading
     * while chats are picked. */
    private var quick=false
    private var quickAnim:android.animation.ValueAnimator?=null
    private var headShown=-1
    /** How far the top row has gone up from where it stands at rest (a large number once it is out of the list). */
    private fun risen():Int {
        val lm=list.layoutManager as? LinearLayoutManager ?: return 0
        if(lm.itemCount==0 || list.childCount==0)return 0
        val first=lm.findViewByPosition(0) ?: return Int.MAX_VALUE/2
        return (list.paddingTop-lm.getDecoratedTop(first)).coerceAtLeast(0)
    }
    private fun placeSearch(h:Int) {
        val box=searchBox ?: return;val full=ipx(38f)
        if(box.layoutParams.height!=h)box.layoutParams=box.layoutParams.apply { height=h }
        searchField?.translationY=(h-full).toFloat();searchField?.alpha=h.toFloat()/full
        loupeView?.let { v -> val want=if(h==0)View.VISIBLE else View.GONE
            if(v.visibility!=want) { v.animate().cancel();v.visibility=want
                if(want==View.VISIBLE) { v.alpha=0f;v.scaleX=.6f;v.scaleY=.6f
                    v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(if(Motion.enabled())180 else 0).start() } } }
    }
    private fun placeHead(h:Int) {
        val box=headBox ?: return;val full=headFull.takeIf { it>0 } ?: return
        headShown=h;headHidden=h==0
        val height=if(h>=full)LayoutParams.WRAP_CONTENT else h
        if(box.layoutParams.height!=height)box.layoutParams=box.layoutParams.apply { this.height=height }
        for(i in 0 until box.childCount)box.getChildAt(i).translationY=(h-full).toFloat()
        box.alpha=h.toFloat()/full
    }
    private fun fold(dy:Int) {
        if(!hidesSearch)return
        val hs=ipx(38f);val hh=headFull.takeIf { it>0 } ?: return
        val y=risen()
        val searching=search.text.isNotEmpty() || search.hasFocus()
        placeSearch(if(searching)hs else hs-y.coerceIn(0,hs))
        val linked=if(picking)hh else hh-(y-hs).coerceIn(0,hh)
        upward=if(dy<0)upward-dy else 0
        val was=quick
        // Back near the top (the rows have brought the whole line again) «Чаты» comes with it.
        if(y<=hs || dy>0 || picking)quick=false else if(upward>ipx(24f) && linked<hh)quick=true
        titleTo(!quick)
        val want=if(quick)hh else linked
        if(quick!=was && Motion.enabled()) {
            val old=quickAnim;quickAnim=null;old?.cancel()
            quickAnim=android.animation.ValueAnimator.ofInt(if(headShown>=0)headShown else hh,want).apply {
                duration=200;interpolator=android.view.animation.DecelerateInterpolator()
                addUpdateListener { a -> placeHead(a.animatedValue as Int) }
                addListener(object:android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation:android.animation.Animator) { if(quickAnim===animation) { quickAnim=null;fold(0) } } })
                start() }
        } else if(quickAnim==null)placeHead(want)
    }
    /** «Чаты» (and «Соединение…» beside it) shown only at the very top; the heading brought back among the chats has its
     * buttons alone. */
    private var titleShown=true
    private fun titleTo(shown:Boolean) {
        if(!hidesSearch || shown==titleShown)return
        titleShown=shown
        for(v in listOfNotNull<View>(titleView,connChip)) { v.animate().cancel()
            if(Motion.enabled())v.animate().alpha(if(shown)1f else 0f).setDuration(160).start() else v.alpha=if(shown)1f else 0f }
    }
    /** Another folder: the rows now on screen are kept as a picture to page out (rowsIn), before they change. */
    private var leavingRows:android.graphics.Bitmap?=null
    /** The next rows are another folder's page: no row slides to a new place or fades in on its own (they page as one). */
    private var pagingRows=false
    fun rowsLeaving() {
        leavingRows?.recycle();leavingRows=null;pagingRows=true
        if(!Motion.enabled() || list.width<=0 || list.height<=0)return
        leavingRows=runCatching { android.graphics.Bitmap.createBitmap(list.width,list.height,android.graphics.Bitmap.Config.ARGB_8888)
            .also { b -> list.draw(android.graphics.Canvas(b)) } }.getOrNull()
    }
    /** Only the rows page (another folder): the heading, the search and the folders stay. */
    fun rowsIn(back:Boolean) { val shot=leavingRows;leavingRows=null;Motion.rowsPage(list,shot,back) }
    /** The folders under the search field - (id, name, chats waiting
     * unread), the one shown marked; [shown] false hides the row (a search, the archive). */
    private val folderRow=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(14f),0,ipx(14f),0) }
    private val folderBar=android.widget.HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER;visibility=View.GONE;addView(folderRow) }
    private var foldersShown=""
    fun setFolders(folders:List<Triple<String,String,Int>>,current:String,shown:Boolean,onPick:(String)->Unit) {
        folderBar.visibility=if(shown)View.VISIBLE else View.GONE
        val key=folders.joinToString("|")+current
        if(key==foldersShown)return
        foldersShown=key;folderRow.removeAllViews()
        for((id,label,count) in folders) {
            val on=id==current
            val chip=LinearLayout(context).apply {
                orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(14f),0,ipx(if(count>0)8f else 14f),0)
                background=GradientDrawable().apply { setColor(if(on)ui.accent else ui.surface);cornerRadius=px(15f) }
                isClickable=true;isFocusable=true;isSelected=on
                contentDescription=label+(if(count>0)", "+count else "")
                setOnClickListener { onPick(id) }
                addView(TextView(context).apply { text=label;typeface=ui.titleFont;textSize=sp(14.5f);maxLines=1
                    setTextColor(if(on)ACCENT_INK else ui.muted);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
                if(count>0)addView(TextView(context).apply {
                    text=if(count>99)"99+" else count.toString();typeface=ui.titleFont;textSize=sp(11.5f);gravity=Gravity.CENTER
                    minWidth=ipx(18f);setPadding(ipx(5f),0,ipx(5f),0);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setTextColor(if(on)ui.accent else ACCENT_INK)
                    background=GradientDrawable().apply { setColor(if(on)ACCENT_INK else ui.accent);cornerRadius=px(9f) }
                },LayoutParams(LayoutParams.WRAP_CONTENT,ipx(18f)).apply { leftMargin=ipx(6f) })
            }
            folderRow.addView(chip,LayoutParams(LayoutParams.WRAP_CONTENT,ipx(30f)).apply { rightMargin=ipx(8f) })
        }
    }
    /** The heading's place while chats are chosen - ✕, how many, and
     * the [actions] (ref, icon, label) for them all; [count] 0 brings the heading back. */
    private var headRow:View?=null
    /** The band of the heading and of the chosen chats' bar, and its natural height (fold folds it). */
    private var headBox:FrameLayout?=null
    private var headFull=0
    private var headHidden=false
    private var upward=0
    private val pickBar=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE }
    private val pickCount=TextView(context).apply { typeface=ui.titleFont;textSize=sp(20f);setTextColor(ui.ink);maxLines=1 }
    private val pickActions=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
    var picking=false; private set
    fun setSelection(count:Int,actions:List<Triple<String,String,Int>>,onAction:(String)->Unit,onClose:()->Unit) {
        val was=picking
        picking=count>0
        if(was!=picking)swapHeads(picking)
        fold(0)
        if(!picking)return
        pickCount.text=context.getString(com.skammessenger.R.string.chats_picked,count)
        pickBar.getChildAt(0)?.setOnClickListener { onClose() }
        pickActions.removeAllViews()
        for((ref,icon,label) in actions) pickActions.addView(ImageView(context).apply {
            setImageDrawable(ui.icon(icon,if(ref=="delete")ui.danger else ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE
            setPadding(ipx(9f),ipx(9f),ipx(9f),ipx(9f));contentDescription=context.getString(label);isClickable=true;isFocusable=true
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(SkamTheme.alpha(ui.accent,.2f)),null,
                GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.WHITE) })
            setOnClickListener { onAction(ref) }
        },LayoutParams(ipx(40f),ipx(40f)).apply { leftMargin=ipx(2f) })
    }
    /** The heading and the bar of the
     * chosen chats' actions fade one into the other. */
    private fun swapHeads(picking:Boolean) {
        val head=headRow ?: return
        val show=if(picking)pickBar else head;val hide=if(picking)head else pickBar
        val gone=if(hide===head)View.INVISIBLE else View.GONE
        show.animate().cancel();hide.animate().cancel()
        if(!Motion.enabled() || !isAttachedToWindow) { show.alpha=1f;hide.alpha=1f;show.visibility=View.VISIBLE;hide.visibility=gone;return }
        if(show.visibility!=View.VISIBLE) { show.alpha=0f;show.visibility=View.VISIBLE }
        show.animate().alpha(1f).setDuration(200).start()
        hide.animate().alpha(0f).setDuration(150).withEndAction { hide.visibility=gone;hide.alpha=1f }.start()
    }
    fun setLockShown(shown:Boolean) { lockWanted=shown;lockView?.visibility=if(shown && archiveBack?.visibility!=View.VISIBLE)View.VISIBLE else View.GONE }
    companion object {
        /** The web's --ui-scale: a CSS pixel there is this much of a dp here. */
        const val SCALE=.88f
        /** The call lines' mark in the strings (chats_call_*), drawn as the app's phone icon in the list. */
        const val PHONE="📞"
        /** A touch longer than this no longer holds the rows back ([setRows]). */
        const val HOLD_MAX_MS=4000L
        /** A new row's appearance: 280 ms after its first frame, with room for a late frame. */
        const val APPEAR_MS=700L
        /** [v] css pixels of the page in pixels here (one conversion for every native screen drawn after the page). */
        fun css(context:Context,v:Float)=TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,v*SCALE,context.resources.displayMetrics)
        val SEP=Color.argb(20,255,255,255)
        /** The text on the accent (the theme's). */
        val ACCENT_INK get()=SkamTheme.now.accentInk
        val FILL=Color.argb(41,130,130,140)
    }
    private fun px(v:Float)=Companion.css(context,v)
    /** The gap between the search field and the first row (CSS px). */
    private val topRoom=8f
    private fun ipx(css:Float)=px(css).toInt()
    /** [v] density-independent pixels (the rows' sizes are a screenshot's, in dp, not the page's CSS). */
    private fun dp(v:Float)=TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,v,context.resources.displayMetrics).toInt()
    private fun sp(css:Float)=css*SCALE

    private val adapter=RowAdapter()
    /** A chat that moves slides to its new place, the rows it passes aside (300 ms); a row comes in place at once -
     * a new chat's own entrance is the row's (arriving) - and a changed row is drawn again where it is, never cross-faded. */
    private val animator=object:DefaultItemAnimator() {
        init { supportsChangeAnimations=false;moveDuration=300L;removeDuration=120L }
        override fun animateAdd(holder:RecyclerView.ViewHolder):Boolean { dispatchAddFinished(holder);return false }
    }
    private val list=SwipeList(context).apply {
        layoutManager=LinearLayoutManager(context)
        itemAnimator=if(Motion.enabled())animator else null
        isVerticalScrollBarEnabled=false;overScrollMode=Motion.edge();isSaveEnabled=false
        // The avatars' frames reach past their rows (as the page's); over the first row they have the gap under the search
        // field, inside the list.
        clipChildren=false;clipToPadding=false;setPadding(0,ipx(topRoom),0,ipx(110f))
        isVerticalFadingEdgeEnabled=true
        adapter=this@NativeChatListView.adapter
    }
    /** The room under the last row: the tab bar's band measured (review 2026-10-26: three-button navigation or a large
     * display size made the band taller than the fixed 110), never less than before. */
    fun setBottomRoom(px:Int) { val room=maxOf(ipx(110f),px+ipx(16f));if(list.paddingBottom!=room)list.setPadding(0,list.paddingTop,0,room) }
    private val empty=ui.text("",15f,secondary=true).apply { gravity=Gravity.CENTER;setPadding(ipx(24f),ipx(40f),ipx(24f),0) }
    /** Something to do from an empty list (the page's chat-empty-actions, UI audit S2-08; emulator 2026-11-03: a new account's
     * chats said only «Чатов пока нет»): one button under the line, only when [setRows] names one. */
    private var emptyRun:(()->Unit)?=null
    private val emptyAction=ui.button("") { emptyRun?.invoke() }
    private val emptyBox=LinearLayout(context).apply {
        orientation=VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;visibility=View.GONE
        addView(empty,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        addView(emptyAction,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { topMargin=ipx(18f) })
    }
    val search=EditText(context)
    // «Соединение…» half the size it had (it was as large as «Чаты»).
    val connChip=NativeConnChip(context,ui,android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,sp(15f),context.resources.displayMetrics))
    private val pull=PullFrame(context)

    init {
        // No ground of its own: every screen holding it (the chats, the contacts, the start's picture) lays the theme's under
        // it - the same ground twice filled the whole screen twice every frame.
        orientation=VERTICAL;isSaveEnabled=false
        // «Чаты» and the compose button.
        val head=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(18f),ipx(14f),ipx(16f),ipx(10f)) }
        head.addView(ImageView(context).apply {
            archiveBack=this;visibility=View.GONE
            setImageDrawable(ui.icon("back",ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(8f),ipx(8f),ipx(8f),ipx(8f))
            contentDescription=context.getString(com.skammessenger.R.string.chats_back);isClickable=true;isFocusable=true
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(SkamTheme.alpha(ui.accent,.2f)),null,
                GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.WHITE) })
            setOnClickListener { archiveExit?.invoke() }
        },LayoutParams(ipx(40f),ipx(40f)).apply { rightMargin=ipx(4f) })
        head.addView(ui.text(title,30f,bold=true).apply {
            textSize=sp(30f);letterSpacing=-.022f;maxLines=1;titleView=this
        },LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
        // «Соединение» beside the title while offline (the chats list tells it; design/integration/01).
        head.addView(connChip,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { leftMargin=ipx(10f) })
        head.addView(View(context),LayoutParams(0,1,1f))
        if(hidesSearch)head.addView(ImageView(context).apply {
            loupeView=this;visibility=View.GONE // Shown while the search field is folded away (placeSearch).
            setImageDrawable(ui.icon("search",ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(10f))
            background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface2) }
            contentDescription=searchHint;isClickable=true;isFocusable=true
            // The field comes out
            // over the rows where they are; a touch on the list puts it away again while nothing is typed (dropSearch).
            setOnClickListener { list.stopScroll();search.requestFocus()
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(search,0) }
            post { HitArea.expand(this) }
        },LayoutParams(ipx(40f),ipx(40f)).apply { rightMargin=ipx(8f) })
        if(onLock!=null)head.addView(ImageView(context).apply {
            lockView=this;visibility=View.GONE // Shown once the account is known to have a PIN (setLockShown).
            setImageDrawable(ui.icon("lock",ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(10f))
            background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface2) }
            contentDescription=context.getString(com.skammessenger.R.string.chats_lock);isClickable=true;isFocusable=true
            setOnClickListener { onLock() };post { HitArea.expand(this) }
        },LayoutParams(ipx(40f),ipx(40f)).apply { rightMargin=ipx(8f) })
        head.addView(ImageView(context).apply {
            composeView=this
            setImageDrawable(ui.icon(actionIcon,ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(10f))
            background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface2) }
            contentDescription=actionLabel;isClickable=true;isFocusable=true
            setOnClickListener { v -> onCompose(v) };post { HitArea.expand(this) }
        },LayoutParams(ipx(40f),ipx(40f)))
        // The heading and, in its place while chats are chosen, the bar of their actions.
        headRow=head
        pickBar.setPadding(ipx(10f),ipx(14f),ipx(12f),ipx(10f))
        pickBar.addView(ImageView(context).apply {
            setImageDrawable(ui.icon("cross",ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(9f),ipx(9f),ipx(9f),ipx(9f))
            contentDescription=context.getString(com.skammessenger.R.string.chats_cancel);isClickable=true;isFocusable=true
        },LayoutParams(ipx(40f),ipx(40f)))
        pickBar.addView(pickCount,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f).apply { leftMargin=ipx(8f) })
        pickBar.addView(pickActions,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
        addView(FrameLayout(context).apply {
            headBox=this
            addView(head,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
            addView(pickBar,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
        },LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        // A minimised call's bar, under the title and over the search (a tab: it stands still while the tabs page).
        addView(CallSlot(context,steady=true),LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        // The search field.
        val field=LinearLayout(context).apply {
            orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(12f),0,ipx(12f),0)
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=px(12f) }
        }
        field.addView(ImageView(context).apply { setImageDrawable(ui.icon("search",ui.muted)) },LayoutParams(ipx(18f),ipx(18f)))
        search.apply {
            isSaveEnabled=false;background=null;setPadding(ipx(8f),0,0,0);setSingleLine(true)
            typeface=ui.bodyFont;textSize=sp(16f);setTextColor(ui.ink);setHintTextColor(ui.muted)
            hint=searchHint
            imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN // the results stay in sight
            addTextChangedListener(object:TextWatcher {
                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int)=Unit
                override fun afterTextChanged(s:Editable?) { onSearch(s?.toString().orEmpty());clearTo() }
            })
            setOnFocusChangeListener { _,_ -> clearTo();fold(0) }
        }
        field.addView(search,LayoutParams(0,ipx(38f),1f))
        // ✕ while the field is used - the
        // words go, the keyboard and the cursor too.
        field.addView(ImageView(context).apply {
            searchClear=this;visibility=View.GONE
            setImageDrawable(ui.icon("cross",ui.muted));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(8f),ipx(8f),ipx(8f),ipx(8f))
            contentDescription=context.getString(com.skammessenger.R.string.chats_cancel);isClickable=true;isFocusable=true
            setOnClickListener { search.setText("")
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(search.windowToken,0)
                search.clearFocus() }
        },LayoutParams(ipx(34f),ipx(34f)).apply { rightMargin=-ipx(8f) })
        // The gap under the field is the list's own (topRoom): the rows stand where they stood.
        val box=FrameLayout(context).apply { clipChildren=true;addView(field,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,ipx(38f),Gravity.BOTTOM)) }
        searchBox=box;searchField=field
        addView(box,LayoutParams(LayoutParams.MATCH_PARENT,ipx(38f)).apply { setMargins(ipx(16f),0,ipx(16f),0) })
        // The heading folds with the rows (fold); onScrolled also comes after each layout, so a list that changed stays in step.
        if(hidesSearch) {
            list.addOnScrollListener(object:RecyclerView.OnScrollListener() {
                override fun onScrolled(rv:RecyclerView,dx:Int,dy:Int) { fold(dy) }
            })
            list.addOnItemTouchListener(object:RecyclerView.SimpleOnItemTouchListener() {
                override fun onInterceptTouchEvent(rv:RecyclerView,e:android.view.MotionEvent):Boolean {
                    if(e.actionMasked==android.view.MotionEvent.ACTION_DOWN)dropSearch()
                    return false
                }
            })
        }
        addView(folderBar,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply { topMargin=ipx(10f) })
        val body=pull
        body.addView(list,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
        body.addView(pull.spinner,FrameLayout.LayoutParams(ipx(30f),ipx(30f),Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin=ipx(6f+topRoom) })
        body.addView(emptyBox,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply { topMargin=ipx(topRoom) })
        addView(body,LayoutParams(LayoutParams.MATCH_PARENT,0,1f))
        isChildrenDrawingOrderEnabled=true // the list first, the heading over it (see underNow)
    }

    // The list runs on under the heading, the folders and the search - drawn first, beneath them -
    // and scrolled rows fade over that stretch, still there under the folders, gone under the title. At rest the first row
    // stands where it stood (the list's top room is the heading's height with its search shown); a search folding away
    // moves nothing. A touch there is the heading's: never a row's (PullFrame).
    /** The heading's height over the list now (its search may be folding) and at rest (its search shown). */
    private var underNow=0
    private var underRest=-1
    override fun onMeasure(widthSpec:Int,heightSpec:Int) {
        super.onMeasure(widthSpec,heightSpec)
        val at=indexOfChild(pull);if(at<0)return
        var now=0;var rest=0
        for(i in 0 until at) { val c=getChildAt(i);if(c.visibility==View.GONE)continue
            val lp=c.layoutParams as LayoutParams;val h=c.measuredHeight+lp.topMargin+lp.bottomMargin
            if(c===headBox && !headHidden && lp.height==LayoutParams.WRAP_CONTENT && c.measuredHeight>0)headFull=c.measuredHeight
            now+=h;rest+=if(hidesSearch && c===searchBox)ipx(38f)+lp.topMargin+lp.bottomMargin
                else if(hidesSearch && c===headBox)headFull+lp.topMargin+lp.bottomMargin else h }
        underNow=now
        if(rest!=underRest) { underRest=rest
            if(list.paddingTop!=rest+ipx(topRoom))list.setPadding(0,rest+ipx(topRoom),0,list.paddingBottom)
            (pull.spinner.layoutParams as FrameLayout.LayoutParams).topMargin=rest+ipx(6f+topRoom)
            (emptyBox.layoutParams as FrameLayout.LayoutParams).topMargin=rest+ipx(topRoom) }
        // With the heading folded the rows still fade over a short stretch under the status bar, not at a hard line.
        list.setFadingEdgeLength(maxOf(now,ipx(24f)))
        if(now>0)pull.measure(MeasureSpec.makeMeasureSpec(pull.measuredWidth,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(pull.measuredHeight+now,MeasureSpec.EXACTLY))
    }
    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
        super.onLayout(changed,l,t,r,b)
        if(underNow>0)pull.layout(pull.left,pull.top-underNow,pull.right,pull.bottom-underNow)
    }
    override fun getChildDrawingOrder(childCount:Int,drawingPosition:Int):Int {
        val at=indexOfChild(pull)
        return if(at<0)drawingPosition else if(drawingPosition==0)at else if(drawingPosition<=at)drawingPosition-1 else drawingPosition
    }

    /** A chat new to the list slides in from above (tone-row-in) and an
     * unread count that grows pops (tone-unread); never on the first look or a search. */
    private val arriving=HashSet<String>();private val counting=HashSet<String>()
    /** A finger is on the list, or its tap is being performed: [setRows] waits ([heldRows]) until [releaseRows]. */
    private var touching=false;private var touchedAt=0L;private var holding=false;private var heldRows:(()->Unit)?=null
    private val releaseRows=Runnable { holding=false;heldRows?.let { r -> heldRows=null;r() } }
    /** The rows to show, newest first; [emptyText] when there are none, with [emptyAction]'s button under it when named.
     * [instant]: the rows are put in place at once, nothing slides or fades. */
    fun setRows(rows:List<ChatRow>,emptyText:String="",emptyAction:Pair<String,()->Unit>?=null,instant:Boolean=false) {
        // A finger held for seconds is a scroll or a lost UP: the rows go on (a touch's UP that never came cannot freeze the list).
        if(touching && android.os.SystemClock.uptimeMillis()-touchedAt>HOLD_MAX_MS) { touching=false;holding=false;heldRows=null;list.removeCallbacks(releaseRows) }
        // A chat chosen by a long press: only checks change, no row moves - shown under the finger at once (as WhatsApp's).
        val before0=adapter.rows
        val checksOnly=heldRows==null && rows.size==before0.size && rows.indices.all { i -> rows[i]==before0[i] || rows[i].copy(checked=before0[i].checked)==before0[i] }
        if((touching || holding) && !checksOnly) { heldRows={ setRows(rows,emptyText,emptyAction,instant) };holding=true;return } // the newest only
        val before=adapter.rows
        val page=pagingRows;pagingRows=false
        if(!page && !instant && before.isNotEmpty() && Motion.enabled()) {
            val old=before.associate { it.key to it.unread }
            rows.take(3).filter { !it.section && it.key !in old && !it.key.startsWith("hit:") }.forEach { arriving.add(it.key) }
            rows.filter { r -> (old[r.key] ?: return@filter false)<r.unread }.forEach { counting.add(it.key) }
            if(arriving.isNotEmpty() || counting.isNotEmpty())list.postDelayed({ arriving.clear();counting.clear() },500)
        }
        // Only what changed is drawn again (DiffUtil): a chat that moves (a new message lifts it to the top) slides there and the
        // rows it passes slide aside (the animator); another folder's page comes whole.
        list.itemAnimator=if(Motion.enabled() && !page && !instant)animator else null
        val atTop=!list.canScrollVertically(-1)
        adapter.rows=rows
        if(page || before.isEmpty())adapter.notifyDataSetChanged()
        else {
            DiffUtil.calculateDiff(object:DiffUtil.Callback() {
                override fun getOldListSize()=before.size
                override fun getNewListSize()=rows.size
                override fun areItemsTheSame(o:Int,n:Int)=before[o].key==rows[n].key && before[o].section==rows[n].section
                override fun areContentsTheSame(o:Int,n:Int)=before[o]==rows[n]
            },true).dispatchUpdatesTo(adapter)
            // The last row has no line under it: the one that was last and the one that is now are drawn again.
            val wasLast=before.last().key;val nowLast=rows.lastOrNull()?.key
            if(wasLast!=nowLast) { rows.indexOfFirst { it.key==wasLast }.takeIf { it>=0 }?.let { adapter.notifyItemChanged(it) }
                if(rows.isNotEmpty())adapter.notifyItemChanged(rows.lastIndex) }
        }
        // Another folder opens at its top - an empty one has no top (Fold5 2026-11-24: One UI asked an empty list for row 0
        // and SKAM crashed); a list at its top stays there and shows the chat lifted to it (a RecyclerView keeps its first
        // row in place otherwise, the new top above the screen).
        if((page || atTop) && rows.isNotEmpty())list.scrollToPosition(0)
        empty.text=emptyText;emptyBox.visibility=if(rows.isEmpty() && emptyText.isNotEmpty())View.VISIBLE else View.GONE
        emptyRun=emptyAction?.second;emptyAction?.let { this.emptyAction.text=it.first }
        this.emptyAction.visibility=if(emptyAction!=null)View.VISIBLE else View.GONE
    }

    private inner class RowAdapter:RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows:List<ChatRow> = emptyList()
        override fun getItemCount()=rows.size
        override fun getItemViewType(position:Int)=if(rows[position].section)1 else if(rows[position].compact)2 else 0
        override fun onCreateViewHolder(parent:ViewGroup,viewType:Int):RecyclerView.ViewHolder {
            if(viewType==1)return object:RecyclerView.ViewHolder(TextView(context).apply {
                typeface=ui.titleFont;textSize=sp(13f);setTextColor(ui.muted);isAllCaps=false;setPadding(ipx(18f),ipx(16f),ipx(16f),ipx(6f))
                layoutParams=RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT) }) {}
            if(viewType==2) {
                // A slim row (ChatRow.compact): the icon half a chat's avatar (27 of 54) and the row half a chat's height.
                val icon=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_INSIDE;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                val label=TextView(context).apply { typeface=ui.titleFont;textSize=17f;setTextColor(ui.ink);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
                val row=LinearLayout(context).apply {
                    orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(10f),0,dp(16f),0);minimumHeight=dp(36f)
                    background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(SkamTheme.alpha(ui.accent,33/255f)),null,
                        android.graphics.drawable.ColorDrawable(Color.WHITE))
                    isClickable=true;isFocusable=true
                    // The icon in the middle of the avatars' column, the words on the names' line.
                    addView(FrameLayout(context).apply { addView(icon,FrameLayout.LayoutParams(dp(27f),dp(27f),Gravity.CENTER)) },LayoutParams(dp(54f),dp(27f)))
                    addView(label,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f).apply { leftMargin=dp(13f) })
                }
                // Set apart from the contacts under it: a short line, and the list a little lower.
                val root=LinearLayout(context).apply {
                    orientation=VERTICAL;layoutParams=RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT)
                    addView(row,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
                    addView(View(context).apply { background=GradientDrawable().apply { setColor(SkamTheme.alpha(ui.muted,.32f));cornerRadius=dp(1f).toFloat() }
                        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                        LayoutParams(dp(40f),maxOf(1,dp(2f))).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=dp(10f);bottomMargin=dp(14f) })
                }
                return CompactSlot(icon,label,root).also { slot ->
                    row.setOnClickListener { rows.getOrNull(slot.adapterPosition)?.let(onOpen) } }
            }
            val holder=RowHolder()
            holder.root.layoutParams=RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT)
            return RowSlot(holder).also { slot ->
                holder.root.setOnClickListener { rows.getOrNull(slot.adapterPosition)?.takeIf { !it.section }?.let(onOpen) }
                holder.root.setOnLongClickListener { v ->
                    val row=rows.getOrNull(slot.adapterPosition);val hold=onHold
                    if(row==null || row.section || hold==null)return@setOnLongClickListener false
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);hold(row,v);true
                }
            }
        }
        override fun onBindViewHolder(slot:RecyclerView.ViewHolder,position:Int) {
            val row=rows[position]
            if(row.section) { (slot.itemView as TextView).text=row.title;return }
            if(slot is CompactSlot) { slot.icon.setImageBitmap(row.photo);slot.label.text=row.title;slot.itemView.contentDescription=row.title;return }
            val holder=(slot as RowSlot).row
            holder.bind(row,position==rows.lastIndex)
            val ease=android.view.animation.PathInterpolator(.32f,.72f,0f,1f)
            if(arriving.remove(row.key)) holder.root.apply {
                animate().cancel();alpha=0f;translationY=-px(14f);holder.appearUntil=android.os.SystemClock.uptimeMillis()+APPEAR_MS
                post { animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(ease).start() }
                // The list's own item animator can cancel
                // this appearance and leave the row transparent - after its time the row stands shown whatever happened.
                postDelayed({ if(holder.shownKey==row.key && alpha!=1f) { animate().cancel();alpha=1f;translationY=0f } },APPEAR_MS)
            } else if(holder.root.alpha!=1f && (holder.shownKey!=row.key || android.os.SystemClock.uptimeMillis()>holder.appearUntil)) {
                holder.root.animate().cancel();holder.root.alpha=1f;holder.root.translationY=0f }
            if(holder.shownKey!=row.key) holder.badge.apply { animate().cancel();scaleX=1f;scaleY=1f } // A reused row's badge stands.
            if(counting.remove(row.key) && holder.badge.visibility==View.VISIBLE) holder.badge.apply {
                animate().cancel();scaleX=0f;scaleY=0f
                animate().scaleX(1.25f).scaleY(1.25f).setDuration(170).withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(110).start() }.start()
            }
            holder.shownKey=row.key
        }
    }
    private class RowSlot(val row:RowHolder):RecyclerView.ViewHolder(row.root)
    private class CompactSlot(val icon:ImageView,val label:TextView,root:View):RecyclerView.ViewHolder(root)

    /** A row: 76 high, the 54 avatar, the name and the time on one line, the preview (up to 2 lines) and the badge. */
    private inner class RowHolder {
        var shownKey:String?=null
        /** Until when (uptime) the row's own appearance may keep it transparent. */
        var appearUntil=0L
        /** What it shows now: the same row again (a list pass where this chat did not change) is not bound again
         * (TECH-AUDIT-2026-11-24 C - every pass bound every visible row). A theme makes the list anew, so no colour is kept. */
        private var bound:ChatRow?=null;private var boundLast=false
        // A row of 72 dp, a 54 dp photo 10 dp from the edge, the text
        // 13 dp after it; the name 17 sp with the bell-off right after it, the time 13 sp at the end (a pinned chat's in a pill
        // with its pin); one line of 16 sp under it with the attachment's picture first and a 23 dp counter at the end; no lines
        // between the rows.
        val avatar=ChatAvatarView(context,ui.titleFont)
        val name=TextView(context).apply { typeface=ui.titleFont;textSize=17f;setTextColor(ui.ink);maxLines=1;ellipsize=TextUtils.TruncateAt.END;letterSpacing=-.01f }
        val time=TextView(context).apply { typeface=ui.bodyFont;textSize=13f;setTextColor(ui.muted);maxLines=1 }
        val preview=TextView(context).apply { typeface=ui.bodyFont;textSize=16f;setTextColor(ui.muted);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
        val badge=TextView(context).apply {
            typeface=ui.titleFont;textSize=13f;setTextColor(ACCENT_INK);gravity=Gravity.CENTER;minWidth=dp(23f);setPadding(dp(7f),0,dp(7f),0)
            background=ui.accentFill(dp(11.5f).toFloat())
        }
        val thumb=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_CROP;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val thumbPlay=ImageView(context).apply { setImageDrawable(ui.icon("play",Color.WHITE));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val thumbBox=FrameLayout(context).apply { visibility=View.GONE
            addView(thumb,FrameLayout.LayoutParams(dp(20f),dp(20f)))
            addView(thumbPlay,FrameLayout.LayoutParams(dp(10f),dp(10f),Gravity.CENTER)) }
        val timeBox=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
        val info=SeparatedColumn(context)
        val mute=ImageView(context).apply { setImageDrawable(ui.icon("bell-off",ui.muted));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO;visibility=View.GONE }
        val pin=ImageView(context).apply { setImageDrawable(ui.icon("pin",ui.muted));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO;visibility=View.GONE }
        /** The name and its bell-off: the name only as wide as it is (the bell right after it), ellipsized when long. */
        val nameBox=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addOnLayoutChangeListener { v,l,_,r,_,_,_,_,_ -> val room=(r-l)-(if(mute.visibility==View.VISIBLE)dp(22f) else 0)
                if(room>0 && name.maxWidth!=room)v.post { name.maxWidth=room;name.requestLayout() } } }
        val check=ImageView(context).apply {
            setImageDrawable(ui.icon("check",ACCENT_INK));setPadding(ipx(3f),ipx(3f),ipx(3f),ipx(3f));visibility=View.GONE
            background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.accent);setStroke(ipx(2f),ui.ground) }
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val root=LinearLayout(context).apply {
            orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(10f),0,0,0);minimumHeight=dp(72f);clipChildren=false;clipToPadding=false
            // UI audit 2026-11-01: the press in the theme's accent (it was «Мята»'s in every theme).
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(SkamTheme.alpha(ui.accent,33/255f)),null,
                android.graphics.drawable.ColorDrawable(Color.WHITE))
            addView(FrameLayout(context).apply { clipChildren=false;clipToPadding=false
                addView(avatar,FrameLayout.LayoutParams(dp(54f),dp(54f)))
                addView(check,FrameLayout.LayoutParams(dp(22f),dp(22f),Gravity.BOTTOM or Gravity.END))
            },LayoutParams(dp(54f),dp(54f)))
            val top=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
            nameBox.addView(name,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            nameBox.addView(mute,LayoutParams(dp(16f),dp(16f)).apply { leftMargin=dp(6f) })
            top.addView(nameBox,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
            timeBox.addView(pin,LayoutParams(dp(13f),dp(13f)).apply { rightMargin=dp(4f) })
            timeBox.addView(time,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            top.addView(timeBox,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { leftMargin=dp(8f) })
            val bottom=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
            bottom.addView(thumbBox,LayoutParams(dp(20f),dp(20f)).apply { rightMargin=dp(6f) })
            bottom.addView(preview,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
            bottom.addView(badge,LayoutParams(LayoutParams.WRAP_CONTENT,dp(23f)).apply { leftMargin=dp(8f) })
            info.addView(top);info.addView(bottom,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply { topMargin=dp(5f) })
            info.separated=false;info.setPadding(0,0,dp(16f),0)
            addView(info,LayoutParams(0,dp(72f),1f).apply { leftMargin=dp(13f) })
            tag=this@RowHolder
        }
        fun bind(row:ChatRow,last:Boolean) {
            if(row==bound && last==boundLast)return
            val was=bound
            bound=row;boundLast=last
            avatar.set(row.letter,row.tone,row.photo);avatar.setFrame(row.frame,row.seed)
            name.text=if(row.admin)RoleChip.append(row.title,context.getString(com.skammessenger.R.string.chats_admin_chip),ui,::px) else row.title;time.text=row.time
            preview.text=callIcon(row.preview,if(row.missedCall)ui.danger else ui.muted)
            // No second line (a contact without a @handle): the name sits in the row's middle, not at its top (UI audit 2026-10-31).
            preview.visibility=if(row.preview.isEmpty())View.GONE else View.VISIBLE
            preview.setTextColor(if(row.missedCall)ui.danger else ui.muted)
            mute.visibility=if(row.muted)View.VISIBLE else View.GONE
            // The time in the accent for unread news of a chat with sound only (a muted chat's stays grey).
            time.setTextColor(if(row.unread>0 && !row.muted)ui.accent else ui.muted)
            thumbBox.visibility=if(row.thumb!=null)View.VISIBLE else View.GONE
            thumb.setImageDrawable(row.thumb?.let { b -> androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(context.resources,b).apply { cornerRadius=dp(4f).toFloat() } })
            thumbPlay.visibility=if(row.thumb!=null && row.thumbPlay)View.VISIBLE else View.GONE
            badge.visibility=if(row.unread>0 || row.mention)View.VISIBLE else View.GONE
            badge.text=if(row.mention)"@" else if(row.unread>999)"999+" else row.unread.toString()
            (badge.background as GradientDrawable).setColor(if(row.mention)FILL else if(row.quietBadge)SkamTheme.alpha(ui.muted,.55f) else ui.accent)
            badge.setTextColor(if(row.mention)ui.accent else if(row.quietBadge)ui.ground else ACCENT_INK)
            pin.visibility=if(row.pinned)View.VISIBLE else View.GONE
            timeBox.background=if(row.pinned)GradientDrawable().apply { setColor(ui.surface2);cornerRadius=dp(10f).toFloat() } else null
            timeBox.setPadding(if(row.pinned)dp(7f) else 0,if(row.pinned)dp(2f) else 0,if(row.pinned)dp(7f) else 0,if(row.pinned)dp(2f) else 0)
            markChecked(row.checked,row.selected,was!=null && was.key==row.key && was.checked!=row.checked && root.isAttachedToWindow && Motion.enabled())
            root.isSelected=row.checked
            root.contentDescription=row.title+(if(row.pinned)". "+context.getString(com.skammessenger.R.string.chats_pinned_label) else "")+(if(row.muted)". "+context.getString(com.skammessenger.R.string.chats_muted_label) else "")+". "+row.preview.toString().removePrefix(PHONE).trim()+(if(row.unread>0)". "+row.unread else "")+
                (if(row.checked)". "+context.getString(com.skammessenger.R.string.chats_picked_one) else "")
        }
        /** The tint of a chosen row (or of the chat open beside the list) and how much of it shows. */
        private val tint=android.graphics.drawable.ColorDrawable(SkamTheme.alpha(ui.accent,.14f))
        private var tintRun:android.animation.ValueAnimator?=null
        /** A chat chosen [flip]s - its tint
         * comes in and its check pops out of the avatar's corner; let go, the check shrinks away and the tint goes. */
        private fun markChecked(checked:Boolean,marked:Boolean,flip:Boolean) {
            tintRun?.cancel();tintRun=null;check.animate().cancel()
            val on=checked || marked
            if(!flip) { tint.alpha=255;root.foreground=if(on)tint else null
                check.scaleX=1f;check.scaleY=1f;check.visibility=if(checked)View.VISIBLE else View.GONE;return }
            root.foreground=tint
            tintRun=android.animation.ValueAnimator.ofInt(if(on)0 else 255,if(on)255 else 0).apply {
                duration=if(on)140L else 180L
                addUpdateListener { tint.alpha=it.animatedValue as Int }
                addListener(object:android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a:android.animation.Animator) { if(tintRun===a) { tintRun=null;if(!on)root.foreground=null } } })
                start() }
            if(checked) { check.visibility=View.VISIBLE;check.scaleX=0f;check.scaleY=0f
                check.animate().scaleX(1f).scaleY(1f).setDuration(240).setInterpolator(android.view.animation.OvershootInterpolator(1.8f)).start() }
            else check.animate().scaleX(0f).scaleY(0f).setDuration(150).setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction { check.visibility=View.GONE;check.scaleX=1f;check.scaleY=1f }.start()
        }
        /** A call's «📞» as the app's own phone icon in the line's colour. */
        private fun callIcon(text:CharSequence,color:Int):CharSequence {
            val words=text.toString();if(!words.startsWith(PHONE))return text
            val size=(preview.textSize*1.05f).toInt()
            val icon=ui.icon("phone",color).mutate().apply { setBounds(0,0,size,size) }
            val align=if(android.os.Build.VERSION.SDK_INT>=29)android.text.style.DynamicDrawableSpan.ALIGN_CENTER else android.text.style.DynamicDrawableSpan.ALIGN_BASELINE
            return android.text.SpannableStringBuilder("\u00A0 ").append(words.removePrefix(PHONE).trimStart()).apply {
                setSpan(android.text.style.ImageSpan(icon,align),0,1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
    }

    /** A row follows a finger moved left on it, over the archive's colour and icon;
     * let go past a third of the width and [onSwipe] takes it (to the archive), short of that it slides back. A vertical move
     * stays the list's scroll; not while chats are chosen, not for the archive's own row or a found message. */
    private inner class SwipeList(context:Context):RecyclerView(context) {
        private val slop=android.view.ViewConfiguration.get(context).scaledTouchSlop
        private var downX=0f;private var downY=0f;private var swiping=false
        private var row:ChatRow?=null;private var rowView:View?=null
        private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
        private val icon by lazy { ui.icon("archive",ACCENT_INK) }
        // The fade is the top one only (under the heading, see underNow); the bottom edge under the tab bar stays as it was.
        override fun getBottomFadingEdgeStrength()=0f
        // The fade starts at the list's own top (under the heading), not at its top room: View puts it at the padding unless
        // a padding offset says otherwise.
        override fun isPaddingOffsetRequired()=true
        override fun getTopPaddingOffset()=-paddingTop
        override fun dispatchTouchEvent(e:android.view.MotionEvent):Boolean {
            // A finger on the list holds new rows back until its tap is done: rows changed under a finger move the chat it is on
            // (and a ListView dropped such a tap - emulator 2026-11-04, a chat tapped a second after the PIN did not open).
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { touching=true;touchedAt=android.os.SystemClock.uptimeMillis();removeCallbacks(releaseRows) }
                android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL -> if(!swiping) {
                    touching=false;removeCallbacks(releaseRows);postDelayed(releaseRows,android.view.ViewConfiguration.getPressedStateDuration()+120L) }
            }
            val swipe=onSwipe
            if(swipe==null || picking)return super.dispatchTouchEvent(e)
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX=e.x;downY=e.y;swiping=false
                    val under=findChildViewUnder(e.x,e.y)
                    val p=if(under!=null)getChildAdapterPosition(under) else RecyclerView.NO_POSITION
                    row=this@NativeChatListView.adapter.rows.getOrNull(p)?.takeIf { !it.section && (it.key.startsWith("dm:") || it.key.startsWith("group:")) }
                    rowView=if(row!=null)under else null
                }
                android.view.MotionEvent.ACTION_MOVE -> if(!swiping && rowView!=null) {
                    val mx=e.x-downX;val my=e.y-downY
                    if(mx< -slop && Math.abs(mx)>2*Math.abs(my)) {
                        swiping=true;parent?.requestDisallowInterceptTouchEvent(true)
                        // The list lets go of the touch (no click, no long press, no press colour).
                        val c=android.view.MotionEvent.obtain(e).apply { action=android.view.MotionEvent.ACTION_CANCEL };super.dispatchTouchEvent(c);c.recycle()
                        touching=true;touchedAt=android.os.SystemClock.uptimeMillis()
                    }
                }
            }
            if(!swiping)return super.dispatchTouchEvent(e)
            val v=rowView
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_MOVE -> { v?.translationX=(e.x-downX).coerceIn(-width*.8f,0f);invalidate() }
                android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL -> {
                    swiping=false;val r=row;val taken=e.actionMasked==android.view.MotionEvent.ACTION_UP && v!=null && -v.translationX>width/3f
                    touching=false;removeCallbacks(releaseRows);postDelayed(releaseRows,300L)
                    if(v!=null) {
                        if(taken && r!=null) { v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                            v.animate().translationX(-width.toFloat()).setDuration(160).setUpdateListener { invalidate() }.withEndAction { v.translationX=0f;invalidate();swipe(r) }.start() }
                        else v.animate().translationX(0f).setDuration(180).setUpdateListener { invalidate() }.withEndAction { invalidate() }.start()
                    }
                }
            }
            return true
        }
        override fun dispatchDraw(canvas:Canvas) {
            val v=rowView
            if(v!=null && v.parent===this && v.translationX<0f) {
                val left=v.right+v.translationX
                fill.color=ui.accent;canvas.drawRect(left,v.top.toFloat(),v.right.toFloat(),v.bottom.toFloat(),fill)
                val side=ipx(24f);val cx=(v.right-ipx(40f)).toInt();val cy=(v.top+v.bottom)/2
                if(left<cx-side) { icon.setBounds(cx-side/2,cy-side/2,cx+side/2,cy+side/2);icon.draw(canvas) }
            }
            super.dispatchDraw(canvas)
        }
    }
    /** The info column with its .5 separator below (not under the avatar), as the web row. */
    /** The pull's ring. While the finger pulls it is drawn from nothing to a whole circle ([progress], back as
     * the finger goes up); once let go at a whole circle it turns ([spin]) until the list has read again. */
    private inner class PullRing(context:Context):View(context) {
        private val stroke=px(2.6f)
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=stroke;strokeCap=Paint.Cap.ROUND;color=ui.accent }
        private val box=android.graphics.RectF()
        var progress=0f
            set(value) { field=value.coerceIn(0f,1f);invalidate() }
        private var spinFrom=-1L
        fun spin() { spinFrom=android.os.SystemClock.uptimeMillis();postInvalidateOnAnimation() }
        fun stop() { spinFrom=-1L;invalidate() }
        override fun onDraw(canvas:Canvas) {
            val inset=stroke/2f+px(1f);box.set(inset,inset,width-inset,height-inset)
            if(spinFrom>=0L) {
                // Turning: a full turn a second, the arc breathing between a quarter and most of the circle.
                val t=android.os.SystemClock.uptimeMillis()-spinFrom
                val sweep=70f+200f*(.5f-.5f*Math.cos(2*Math.PI*(t%1400L)/1400.0).toFloat())
                canvas.drawArc(box,(t%1000L)*.36f-90f,sweep,false,paint)
                postInvalidateOnAnimation()
            } else if(progress>0f) canvas.drawArc(box,-90f,360f*progress,false,paint)
        }
    }
    /** Pulled
     * down from the top of the list, the ring is drawn as far as the finger went; let go at a whole circle and [onPull] reads
     * again (the ring turns until its answer, at least a moment); let go before, or the finger back up, and nothing is read. */
    private inner class PullFrame(context:Context):FrameLayout(context) {
        // Under the heading a touch is the heading's (its buttons have it first): a row there is never tapped or dragged.
        override fun dispatchTouchEvent(e:android.view.MotionEvent):Boolean {
            if(e.actionMasked==android.view.MotionEvent.ACTION_DOWN && e.y<underNow)return false
            return super.dispatchTouchEvent(e)
        }
        private val slop=android.view.ViewConfiguration.get(context).scaledTouchSlop
        private val reach=px(76f)
        private var startY=0f;private var startX=0f;private var pulling=false;private var busy=false;private var whole=false
        val spinner=PullRing(context).apply {
            alpha=0f;translationY=-px(40f);isClickable=false;visibility=View.INVISIBLE // no frames at rest
        }
        private fun atTop()=!list.canScrollVertically(-1)
        override fun onInterceptTouchEvent(e:android.view.MotionEvent):Boolean {
            if((onPull==null && !elastic) || busy)return false
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { startY=e.y;startX=e.x;pulling=false }
                android.view.MotionEvent.ACTION_MOVE -> { val dy=e.y-startY
                    if(!pulling && dy>slop && dy>Math.abs(e.x-startX) && atTop()) { pulling=true;startY=e.y;parent?.requestDisallowInterceptTouchEvent(true) } }
            }
            return pulling
        }
        override fun onTouchEvent(e:android.view.MotionEvent):Boolean {
            if(!pulling)return false
            if(onPull==null) { when(e.actionMasked) {
                android.view.MotionEvent.ACTION_MOVE -> stretch((e.y-startY).coerceAtLeast(0f))
                android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL,android.view.MotionEvent.ACTION_POINTER_DOWN -> { pulling=false;springBack() }
            };return true }
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_MOVE -> follow((e.y-startY).coerceAtLeast(0f)*.5f)
                android.view.MotionEvent.ACTION_UP -> { pulling=false;if((e.y-startY)*.5f>=reach)start() else settle() }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> { pulling=false;settle() }
                android.view.MotionEvent.ACTION_CANCEL -> { pulling=false;settle() }
            }
            return true
        }
        /** The list gives way less the further it is pulled (a rubber band), never more than [give] - a slight twitch, not a
         * slide. */
        private val give=px(22f)
        private fun stretch(d:Float) {
            list.animate().cancel()
            list.translationY=give*(1f-Math.exp((-d/(give*2.2f)).toDouble()).toFloat())
        }
        private fun springBack() {
            if(list.translationY==0f)return
            list.animate().translationY(0f).setInterpolator(android.view.animation.OvershootInterpolator(1f))
                .setDuration(if(Motion.enabled())260 else 0).start()
        }
        private fun follow(d:Float) {
            val shown=minOf(d,reach)
            spinner.animate().cancel();list.animate().cancel()
            spinner.visibility=View.VISIBLE;spinner.progress=shown/reach
            // The list moves down as far as the pull, and the ring
            // sits in the middle of the room it opens, never over a chat.
            spinner.alpha=minOf(1f,.35f+shown/reach);list.translationY=shown;spinner.translationY=shown/2f-px(15f)-px(6f)
            // The circle closed: a light tick (once until it opens again).
            val closed=d>=reach
            if(closed && !whole)performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            whole=closed
        }
        private fun start() {
            busy=true;whole=true;follow(reach);spinner.spin() // the tick came as the circle closed
            val began=android.os.SystemClock.uptimeMillis();var ended=false
            val end={ if(!ended) { ended=true
                postDelayed({ busy=false;settle() },maxOf(0L,600L-(android.os.SystemClock.uptimeMillis()-began))) } }
            postDelayed({ end() },8_000) // never turning longer than this
            try { onPull?.invoke { post { end() } } } catch(_:Exception) { end() }
        }
        private fun settle() {
            if(busy)return
            whole=false;spinner.stop()
            // Let go short of a whole circle: the ring winds back as it goes.
            val from=spinner.progress
            if(from>0f && from<1f)android.animation.ValueAnimator.ofFloat(from,0f).apply { duration=180
                addUpdateListener { a -> if(!busy && !pulling)spinner.progress=a.animatedValue as Float } }.start()
            spinner.animate().alpha(0f).translationY(-px(40f)).setDuration(180).withEndAction { if(!busy) { spinner.progress=0f;spinner.visibility=View.INVISIBLE } }.start()
            list.animate().translationY(0f).setDuration(180).start()
        }
    }
    private inner class SeparatedColumn(context:Context):LinearLayout(context) {
        var separated=true
            set(value) { field=value;invalidate() }
        private val paint=Paint().apply { color=SEP;strokeWidth=resources.displayMetrics.density*.5f }
        init { orientation=VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(0,0,ipx(16f),0);setWillNotDraw(false) }
        override fun onDraw(canvas:Canvas) { super.onDraw(canvas);if(separated)canvas.drawLine(0f,height-paint.strokeWidth,width.toFloat(),height-paint.strokeWidth,paint) }
    }

}
