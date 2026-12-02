package com.skammessenger.chats

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import android.widget.TextView
import com.skammessenger.wallet.WalletUi

/** One line of a chat as the native screen draws it: a message bubble or a day separator (data only). */
/** Group senders' name colours: readable on the dark bubbles, distinct from each other. */
/** A photo not drawn yet, as the view asks the screen: to be downloaded (automatic download off, or it did
 * not come), being downloaded after a tap, gone from the server. */
internal const val PHOTO_DOWNLOAD=1
internal const val PHOTO_LOADING=2
internal const val PHOTO_GONE=3
private val AUTHOR_COLORS=intArrayOf(0xFFF58FB8.toInt(),0xFF7DB7FF.toInt(),0xFFF2A65A.toInt(),0xFF97C7B1.toInt(),0xFFC59BFF.toInt(),0xFFFFD166.toInt(),0xFF6FD3E0.toInt())

internal sealed class ChatLine {
    abstract val key:String
    data class Day(override val key:String,val label:String):ChatLine()
    data class Bubble(
        override val key:String,
        val mine:Boolean,
        val text:String,
        val time:String,
        /** Own messages: null (nothing to show), "sent", "delivered" or "read". */
        val ticks:String?=null,
        val replyQuote:String?=null,
        val edited:Boolean=false,
        val deleted:Boolean=false,
        val reactions:String="",
        /** First and last of a series of messages from the same side (the web's msg-series-start / msg-group-end). */
        val seriesStart:Boolean=true,
        val seriesEnd:Boolean=true,
        /** A group: the author above the first bubble of their series. */
        val author:String?=null,
        /** Picked in the selection (a long press): copied or forwarded together. */
        val selected:Boolean=false,
        /** A photo: its attachment id (the screen loads it), its size for the frame before it comes. */
        val photoId:String?=null,
        val photoWidth:Int=0,
        val photoHeight:Int=0,
        /** Its blurred preview from the sender (base64url of a tiny JPEG), drawn until the photo comes. */
        val photoThumb:String?=null,
        /** The photo is a GIF: it plays once it is loaded (the page's <img>). */
        val gif:Boolean=false,
        /** A voice message or a file: its row in the bubble. */
        val attachment:AttachmentLine?=null,
        /** «Переслано от …» above the text. */
        val forwarded:String?=null,
        /** The original author's name inside [forwarded] (drawn in bold); null for this account's own words. */
        val forwardedName:String?=null,
        /** The message the reply quote points at (its key): a tap on the quote scrolls there. */
        val replyTo:String?=null,
        /** Who wrote the quoted message («Вы» for this account), above its text (messages.js .rq-author). */
        val replyAuthor:String?=null,
        /** A group: the author's account, whose profile a tap on [author] opens (.author-profile). */
        val authorAccount:String?=null,
        /** Someone else's message whose mentions name this account (messages.js .mentions-me), however it is written. */
        val mentionsMe:Boolean=false,
        /** The @tokens to colour in the text (start, end exclusive, whether it tags this account). */
        val mentionSpans:List<Triple<Int,Int,Boolean>> = emptyList(),
        /** A group invitation card: who sent it, what it says now and its button (the page's renderNativeInviteCard). */
        val invite:InviteCard?=null,
        /** A call as its own card: a tap on it calls back. */
        val call:CallCard?=null,
        /** A grenade thrown in a group: its kind (smoke, flash, he). Shown as its plain text
         * («/flash»), no card. */
        val nade:String?=null,
        /** An album: all its photos, drawn as a grid in place
         * of the one photo; [photoId] stays its first one (forwarding, the menu). Null for anything else. */
        val album:List<AlbumCell>?=null,
        /** Someone else's message that looks like fraud - the warning above its words; null: none. */
        val warning:String?=null,
        /** A shared contact (ContactShare): its profile code, which a tap on its card ([call]) opens. */
        val contactCode:String?=null,
    ):ChatLine()
    /** One photo of an album: its attachment id, its sent size and its blurred preview. */
    data class AlbumCell(val id:String,val width:Int,val height:Int,val thumb:String?)
    /** [title] what happened, [sub] how long or «Нажмите, чтобы перезвонить», [missed] drawn in the danger colour; [icon] in its
     * round tile (a shared contact's card is drawn the same way with the profile's). */
    data class CallCard(val title:String,val sub:String,val missed:Boolean,val icon:String="phone")
    /** [sub] «от …»; [note] the state's words, or [button] with [busy] while it works. */
    data class InviteCard(val sub:String,val note:String?=null,val button:String?=null,val busy:Boolean=false)
    /** [kind] voice or file; [title] the file's name; [sub] the length or the size; the played share of a voice; [download]:
     * a voice message not on this phone with «Автоматическое скачивание» off (its download button). */
    data class AttachmentLine(val kind:String,val title:String,val sub:String,val waveform:List<Int>?=null,
                              val playing:Boolean=false,val progress:Float=0f,val busy:Boolean=false,val download:Boolean=false,
                              val durationMs:Long=0L,
                              /** A file being downloaded: the share come so far (0..1); -1: none. */
                              val load:Float=-1f,
                              /** Own voice message still uploading: an up arrow in a turning ring. */
                              val upload:Boolean=false)
}

/** One chat natively - the same look as the web chat (artifacts/native-chats-spec.md,
 * ref-chat.png): the glass header (back, the name and its subtitle, call, avatar), day separators, bubbles of 78 % with
 * radius 20 and 6 on the inner corners of a series, own bubbles on the right in the dark green, and the composer (+, the
 * field «Сообщение…», the mic that becomes send). Sizes are the web's CSS pixels at its interface scale (.88). Main thread. */
internal class NativeChatView(context:Context, private val ui:WalletUi,
                              private val onBack:()->Unit,
                              private val onCall:(()->Unit)?,
                              private val onSend:(String)->Unit,
                              /** The mic (the field empty): a voice message starts. */
                              private val onVoice:()->Unit,
                              private val onAttach:()->Unit,
                              private val onTap:(ChatLine.Bubble)->Unit,
                              /** The photo of [id] if loaded, otherwise null (the screen loads it and calls [refreshPhotos]). */
                              private val photoOf:(String)->android.graphics.Bitmap?,
                              /** A photo not drawn yet: PHOTO_DOWNLOAD, PHOTO_LOADING or PHOTO_GONE (its frost's button), else 0. */
                              private val photoState:(String)->Int={ 0 },
                              /** A tap on a photo (not on its bubble): the photo full screen. */
                              private val onPhoto:(ChatLine.Bubble)->Unit,
                              /** A tap on a voice message (play, stop) or a file (save). */
                              private val onAttachment:(ChatLine.Bubble)->Unit,
                              /** Someone else's voice message drawn (the screen keeps it here, as a shown photo). */
                              private val onVoiceShown:(ChatLine.Bubble)->Unit={},
                              private val onLongPress:(ChatLine.Bubble)->Unit,
                              /** The button of a group invitation card (join, open the group). */
                              private val onInvite:(ChatLine.Bubble)->Unit={},
                              /** A GIF's moving picture if loaded (Android 9+), otherwise null: its still photo then. */
                              private val gifOf:(String)->android.graphics.drawable.Drawable?={ null },
                              /** A link in a message tapped (the screen asks before a web one opens). */
                              private val onLink:(ChatLine.Bubble,MessageText.Link)->Unit={ _,_ -> },
                              /** A group author's name tapped: their profile. */
                              private val onAuthor:(ChatLine.Bubble)->Unit={},
                              /** The camera in the field: a photo taken and sent. */
                              private val onCamera:()->Unit={},
                              /** The round forward button beside a photo, file or voice message. */
                              private val onForward:(ChatLine.Bubble)->Unit={},
                              /** A message swiped right to left is answered (null: no swipe to answer). */
                              private val onSwipeReply:((ChatLine.Bubble)->Unit)?=null,
                              /** A tap on one photo of an album: that photo full screen. */
                              private val onAlbumPhoto:(ChatLine.Bubble,String)->Unit={ b,_ -> onPhoto(b) }):LinearLayout(context) {
    /** What a swipe left to right carries with the finger before the chat closes (the screen's whole cover; this view if unset). */
    var backTarget:View?=null
    private fun px(css:Float)=TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,css*NativeChatListView.SCALE,resources.displayMetrics)
    private fun ipx(css:Float)=px(css).toInt()
    /** An outline's width: whole pixels, never under two. */
    private fun hair()=maxOf(2,Math.round(resources.displayMetrics.density))
    private fun sp(css:Float)=css*NativeChatListView.SCALE
    /** A size
     * of Telegram's (dp / sp) in this view's css units, so px and sp give it exactly. */
    private fun tg(size:Float)=size/NativeChatListView.SCALE
    /** The bars' back arrow's width. */
    private val BACK_W=38f
    /** The round send / voice button's room at the field's end (40 dp and its 2 dp margin). */
    private val SEND_ROOM=42f
    // The bubbles in the theme's colours, each a fade between two shades (flat in «Мята»).
    private val bubbleIn=ui.theme.bubbleIn
    private val bubbleInB=ui.theme.bubbleInB
    private var bubbleOut=ui.theme.out
    /** The own bubbles' second shade: the theme's; none for a colour chosen in «Оформление чатов». */
    private var bubbleOutB:Int?=ui.theme.outB
    private var scale=1f
    /** Bumped when something a bubble shows besides its line changes (the search's marks, the look, a photo come): every
     * bubble is bound again then; otherwise a bubble given the same line keeps what it shows (TECH-AUDIT-2026-11-24 C). */
    private var look=0
    private val sepStrong=Color.argb(33,255,255,255)
    /** The messages run the whole screen, under the status
     * bar and the header's pills and under the field down to the screen's edge; the header and the field float over them in
     * pills of this glass. */
    // Nearly solid: at .92 the bright words of a bubble behind a pill still read through it (emulator 2026-11-29).
    private val glass=if(!ui.theme.gradient)Color.argb(247,26,26,29) else SkamTheme.alpha(ui.surface,.97f)
    private fun glassPill(radius:Float)=GradientDrawable().apply { setColor(glass);cornerRadius=radius }
    private fun glassPressable(radius:Float)=android.graphics.drawable.RippleDrawable(
        android.content.res.ColorStateList.valueOf(Color.argb(40,255,255,255)),glassPill(radius),null)
    /** The header and the bars under it (the status bar's room on top), over the messages. */
    private val topCluster=LinearLayout(context).apply { orientation=VERTICAL;clipChildren=false;clipToPadding=false
        // The status bar stays legible over the messages: the ground darkens toward the screen's top edge.
        background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(SkamTheme.alpha(ui.ground,.82f),SkamTheme.alpha(ui.ground,.45f),SkamTheme.alpha(ui.ground,0f))) }
    /** The mentions, the field, a reason not to write and the voice bar (the navigation bar's room under them), over the messages. */
    private val bottomCluster=LinearLayout(context).apply { orientation=VERTICAL;clipChildren=false;clipToPadding=false }
    /** The messages with the two clusters over them. */
    private val body=FrameLayout(context).apply { clipChildren=false }
    private var edgeBars=0;private var edgeIme=0
    /** The header's own row (hidden under a pill bar); set by header() from init, so declared before it. */
    private var headRow:View?=null
    /** The header's name and its line (set by chatHeader() from init): the room the name and its marks share. */
    private var nameBox:View?=null

    /** The name alone, as wide as the room up to the search
     * button, the rest running by (a marquee); the shield after it ([marks]) always in sight. A still «…» when animations
     * are off. */
    private val title=TextView(context).apply { typeface=ui.titleFont;textSize=sp(tg(17f));setTextColor(ui.ink);isSingleLine=true;gravity=Gravity.START
        if(EcoMode.active || (android.os.Build.VERSION.SDK_INT>=26 && !android.animation.ValueAnimator.areAnimatorsEnabled()))ellipsize=TextUtils.TruncateAt.END
        else { ellipsize=TextUtils.TruncateAt.MARQUEE;marqueeRepeatLimit=-1;isSelected=true;isHorizontalFadingEdgeEnabled=true;setFadingEdgeLength(ipx(14f)) } }
    /** The administration's shield and the direct link's mark (wifi / bluetooth) after the name, never cut by it. */
    private val marks=TextView(context).apply { typeface=ui.titleFont;textSize=sp(tg(17f));setTextColor(ui.ink);isSingleLine=true;visibility=View.GONE
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO } // said with the name (describeLink)
    // A group's member list ends in «…» when it does not fit (UI audit 2026-10-31: it was cut after a comma, «Olga Tester,»).
    // 13, one step under Telegram's 14.
    private val subtitle=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(tg(13f));setTextColor(ui.muted);maxLines=1;ellipsize=TextUtils.TruncateAt.END;gravity=Gravity.CENTER }
    val avatar=ChatAvatarView(context,ui.titleFont)
    /** The other chats' unread count beside the back arrow (tone .tone-back-unread). */
    private val backUnread=TextView(context).apply { typeface=ui.titleFont;textSize=sp(15f);setTextColor(ui.ink);visibility=View.GONE
        setPadding(ipx(7f),ipx(1f),ipx(7f),ipx(1f));background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=px(10f) }
        isClickable=true;setOnClickListener { onBack() } }
    /** «Добавить в контакты» under the header while the person is not a contact (chatlist.js #add-contact-btn). */
    private var addContactAction:()->Unit={}
    private val addContactBar=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER;visibility=View.GONE;setPadding(ipx(18f),ipx(10f),ipx(20f),ipx(10f))
        background=glassPressable(px(tg(20f)));isClickable=true;isFocusable=true;setOnClickListener { addContactAction() }
        addView(ImageView(context).apply { setImageDrawable(ui.icon("add-member",ui.accent)) },LayoutParams(ipx(18f),ipx(18f)).apply { rightMargin=ipx(8f) })
        addView(TextView(context).apply { text=context.getString(com.skammessenger.R.string.chats_add_contact);typeface=ui.titleFont;textSize=sp(15f);setTextColor(ui.accent) })
    }
    /** The pinned message under the header - a tap goes to it, ✕ takes it off (for
     * whoever may). */
    private var pinnedTap:()->Unit={};private var pinnedClose:(()->Unit)?=null;private var pinnedKey:String?=null
    private val pinnedQuote=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(14.5f);setTextColor(ui.ink);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END }
    private val pinnedCloseView=ImageView(context).apply { setImageDrawable(ui.icon("cross",ui.muted));scaleType=ImageView.ScaleType.CENTER_INSIDE
        setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(10f));isClickable=true;isFocusable=true
        contentDescription=context.getString(com.skammessenger.R.string.chats_unpin);setOnClickListener { pinnedClose?.invoke() } }
    private val pinnedBar=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE;setPadding(ipx(14f),ipx(6f),ipx(4f),ipx(6f))
        background=glassPressable(px(tg(20f)));isClickable=true;isFocusable=true;setOnClickListener { pinnedTap() }
        addView(View(context).apply { background=GradientDrawable().apply { setColor(ui.accent);cornerRadius=px(2f) } },LayoutParams(ipx(3f),ipx(34f)).apply { rightMargin=ipx(10f) })
        addView(LinearLayout(context).apply { orientation=VERTICAL
            addView(TextView(context).apply { text=context.getString(com.skammessenger.R.string.chats_pinned_message);typeface=ui.titleFont;textSize=sp(13.5f);setTextColor(ui.accent) })
            addView(pinnedQuote) },LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
        addView(pinnedCloseView,LayoutParams(ipx(40f),ipx(40f)))
    }
    fun pinnedShown()=pinnedKey
    /** The pinned message [key] with its [quote], or none (null); [unpin] null hides the ✕. */
    fun setPinned(key:String?,quote:String,tap:()->Unit,unpin:(()->Unit)?) {
        pinnedTap=tap;pinnedClose=unpin;pinnedQuote.text=quote
        pinnedCloseView.visibility=if(unpin!=null)View.VISIBLE else View.GONE
        pinnedBar.contentDescription=context.getString(com.skammessenger.R.string.chats_pinned_message)+". "+quote
        val was=pinnedKey;pinnedKey=key
        pinnedBar.visibility=if(key!=null)View.VISIBLE else View.GONE
        if(key!=null && key!=was)Motion.rise(pinnedBar,-6f,200)
    }
    /** A group's join requests waiting for this account's decision, under the
     * header: «N заявок на вступление»; a tap opens their list. */
    private var joinRequestsAction:()->Unit={}
    private val joinRequestsText=TextView(context).apply { typeface=ui.titleFont;textSize=sp(15f);setTextColor(ui.accent) }
    private val joinRequestsBar=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER;visibility=View.GONE;setPadding(ipx(18f),ipx(10f),ipx(20f),ipx(10f))
        background=glassPressable(px(tg(20f)));isClickable=true;isFocusable=true;setOnClickListener { joinRequestsAction() }
        addView(ImageView(context).apply { setImageDrawable(ui.icon("add-member",ui.accent)) },LayoutParams(ipx(18f),ipx(18f)).apply { rightMargin=ipx(8f) })
        addView(joinRequestsText)
    }
    /** [count] waiting requests (0: the bar goes). */
    fun setJoinRequests(count:Int,action:()->Unit) {
        joinRequestsAction=action
        val was=joinRequestsBar.visibility==View.VISIBLE
        if(count>0)joinRequestsText.text=context.resources.getQuantityString(com.skammessenger.R.plurals.chats_join_requests,count,count)
        joinRequestsBar.visibility=if(count>0)View.VISIBLE else View.GONE
        if(count>0 && !was)Motion.rise(joinRequestsBar,-6f,200)
    }
    fun setAddContact(shown:Boolean,busy:Boolean=false,action:()->Unit={}) {
        addContactAction=action;addContactBar.isEnabled=!busy
        // Shown again while it was going: it comes in again (softDrop), never left gone by the lift's end.
        val was=addContactBar.visibility==View.VISIBLE && !addLeaving
        // Busy it dims softly; going, it fades from where it is.
        if(shown) { addLeaving=false;addContactBar.visibility=View.VISIBLE
            if(!was)Motion.softDrop(addContactBar) else if(busy!=addBusy)addContactBar.animate().alpha(if(busy).5f else 1f).setStartDelay(0).setDuration(140).start() }
        else if(was) { addLeaving=true
            Motion.softLift(addContactBar) { if(addLeaving) { addLeaving=false;addContactBar.visibility=View.GONE } } }
        addBusy=busy
    }
    private var addLeaving=false
    private var addBusy=false
    /** A contact's proposal of a direct way («… предлагает сменить способ связи на Bluetooth») with
     * «✓ Подключить»; pressed, the check becomes a spinning circle and the button dims until the link is up. */
    private var linkInviteAction:()->Unit={}
    private var linkInviteClose:()->Unit={}
    private val inviteIcon=ImageView(context)
    private val inviteText=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(14.5f);setTextColor(ui.ink);setLineSpacing(0f,1.2f) }
    private val inviteCheck=ImageView(context).apply { setImageDrawable(ui.icon("check",ui.accentInk)) }
    private val inviteSpin=android.widget.ProgressBar(context,null,android.R.attr.progressBarStyleSmall).apply {
        visibility=View.GONE;indeterminateTintList=android.content.res.ColorStateList.valueOf(ui.accentInk) }
    private val inviteButton=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(16f),ipx(9f),ipx(18f),ipx(9f))
        background=ui.accentFill(px(19f));isClickable=true;isFocusable=true;setOnClickListener { linkInviteAction() }
        addView(inviteCheck,LayoutParams(ipx(18f),ipx(18f)).apply { rightMargin=ipx(8f) })
        addView(inviteSpin,LayoutParams(ipx(18f),ipx(18f)).apply { rightMargin=ipx(8f) })
        addView(TextView(context).apply { text=context.getString(com.skammessenger.R.string.conn_invite_accept);typeface=ui.titleFont
            textSize=sp(15f);setTextColor(ui.accentInk) })
    }
    private val linkInviteBar=LinearLayout(context).apply {
        orientation=VERTICAL;visibility=View.GONE;setPadding(ipx(16f),ipx(14f),ipx(16f),ipx(14f))
        background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=px(18f) }
        addView(LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(inviteIcon,LayoutParams(ipx(22f),ipx(22f)).apply { rightMargin=ipx(12f) })
            addView(inviteText,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
            // A cross declines the proposal.
            addView(ImageView(context).apply { setImageDrawable(ui.icon("cross",ui.muted));setPadding(ipx(9f),ipx(9f),ipx(9f),ipx(9f))
                isClickable=true;isFocusable=true;contentDescription=context.getString(com.skammessenger.R.string.conn_invite_decline)
                setOnClickListener { linkInviteClose() } },LayoutParams(ipx(36f),ipx(36f)).apply { leftMargin=ipx(6f);rightMargin=-ipx(8f) }) })
        addView(inviteButton,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { gravity=Gravity.END;topMargin=ipx(12f) })
    }
    /** The invitation card ([text] null: none); [busy]: the circle spins and the button is dimmed and does nothing. */
    fun setLinkInvite(text:String?,icon:String?,busy:Boolean=false,onClose:()->Unit={},action:()->Unit={}) {
        linkInviteAction=if(busy)({}) else action;linkInviteClose=onClose
        val was=linkInviteBar.visibility==View.VISIBLE
        linkInviteBar.visibility=if(text==null)View.GONE else View.VISIBLE
        if(text==null)return
        inviteText.text=text;icon?.let { inviteIcon.setImageDrawable(ui.icon(it,ui.accent)) }
        inviteCheck.visibility=if(busy)View.GONE else View.VISIBLE;inviteSpin.visibility=if(busy)View.VISIBLE else View.GONE
        inviteButton.alpha=if(busy).55f else 1f;inviteButton.isEnabled=!busy
        if(!was)Motion.rise(linkInviteBar,-6f,200)
    }
    private var backShown=-1
    fun setBackUnread(count:Int) {
        if(count==backShown)return;backShown=count
        backUnread.text=if(count>999)"999+" else count.toString();backUnread.visibility=if(count>0)View.VISIBLE else View.GONE
        backUnread.contentDescription=context.getString(com.skammessenger.R.string.chats_back_unread,count)
    }
    /** Whenever the newest messages are below the
     * screen - a long unread run opened at its first message, or scrolled up - a round button in the lower right corner over the
     * messages takes the chat to its end. */
    private val toBottom=ImageView(context).apply {
        setImageDrawable(ui.icon("down",ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(11f),ipx(11f),ipx(11f),ipx(11f))
        background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface2) };elevation=ipx(4f).toFloat()
        contentDescription=context.getString(com.skammessenger.R.string.chats_to_bottom);isClickable=true;isFocusable=true
        visibility=View.GONE;setOnClickListener { toEnd() }
        androidx.appcompat.widget.TooltipCompat.setTooltipText(this,contentDescription)
    }
    /** How many messages from others came below while the chat is scrolled up, on
     * the round button; gone once the end is on the screen. */
    private var belowNew=0
    private val belowBadge=TextView(context).apply {
        typeface=ui.titleFont;textSize=sp(12f);setTextColor(SkamTheme.now.accentInk);gravity=Gravity.CENTER;includeFontPadding=false
        setPadding(ipx(6f),0,ipx(6f),0);minWidth=ipx(20f);background=ui.accentFill(px(10f));elevation=ipx(5f).toFloat()
        visibility=View.GONE;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun showBelow() {
        val on=belowNew>0 && toBottom.visibility==View.VISIBLE && toBottom.tag==null
        belowBadge.text=if(belowNew>99)"99+" else belowNew.toString();belowBadge.visibility=if(on)View.VISIBLE else View.GONE
        toBottom.contentDescription=context.getString(com.skammessenger.R.string.chats_to_bottom)+
            (if(on)". "+context.resources.getQuantityString(com.skammessenger.R.plurals.chats_below_new,belowNew,belowNew) else "")
    }
    private val adapter=LineAdapter()
    // The times are in the messages themselves - the swipe that showed them beside the bubbles moved part of
    // the text off the screen.
    // The messages in a RecyclerView laid out
    // from its end; what changes is found by the lines' keys and the rows that move slide (the animator), new ones rise.
    private val layout=LinearLayoutManager(context).apply { stackFromEnd=true }
    /** A chat's change moves its rows to their new places (a new message pushes the ones above it up, the gap of a deleted one
     * closes); a row comes in place at once - a new message's own rise is its bind's ([entering]) - and a changed row is drawn
     * again where it is, never cross-faded. */
    private val animator=object:androidx.recyclerview.widget.DefaultItemAnimator() {
        init { supportsChangeAnimations=false;moveDuration=RISE_MS;removeDuration=160L }
        override fun animateAdd(holder:RecyclerView.ViewHolder):Boolean { dispatchAddFinished(holder);return false }
    }
    private val list:RecyclerView=RecyclerView(context).apply {
        layoutManager=layout;itemAnimator=null
        isVerticalScrollBarEnabled=false;overScrollMode=Motion.edge();isSaveEnabled=false;clipToPadding=false
        // The side room is each bubble row's own, so a picked row's tint reaches the screen's edges.
        setPadding(0,ipx(8f),0,ipx(8f));adapter=this@NativeChatView.adapter
        addOnScrollListener(object:RecyclerView.OnScrollListener() {
            override fun onScrolled(view:RecyclerView,dx:Int,dy:Int) { watchBottom() } })
    }
    private fun lastShown()=layout.findLastVisibleItemPosition()
    /** The row drawing the line at [position] now, or null when it is off the screen. */
    private fun rowAt(position:Int):View?=layout.findViewByPosition(position)
    /** Slides to the line at [position], its top [below] under the list's own room on top. */
    private fun slideTo(position:Int,below:Int) {
        if(!Motion.enabled()) { layout.scrollToPositionWithOffset(position,below);return }
        layout.startSmoothScroll(object:LinearSmoothScroller(context) {
            override fun calculateDtToFit(viewStart:Int,viewEnd:Int,boxStart:Int,boxEnd:Int,snapPreference:Int)=boxStart+below-viewStart
        }.apply { targetPosition=position })
    }
    private var bottomReady=true
    /** Shown while the list's last row is not on the screen (or not whole above its lower edge); hidden at the end. */
    private fun watchBottom() {
        if(!bottomReady)return // the list's own first onScroll comes while it is still being made
        val atEnd=atEnd()
        if(!atEnd && toBottom.visibility!=View.VISIBLE) {
            toBottom.visibility=View.VISIBLE;toBottom.alpha=0f;toBottom.scaleX=.8f;toBottom.scaleY=.8f
            toBottom.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(if(Motion.enabled())160 else 0).start()
            showBelow()
        } else if(atEnd && toBottom.visibility==View.VISIBLE && toBottom.tag==null) {
            belowNew=0;showBelow()
            toBottom.tag=true
            toBottom.animate().alpha(0f).scaleX(.8f).scaleY(.8f).setDuration(if(Motion.enabled())140 else 0)
                .withEndAction { toBottom.visibility=View.GONE;toBottom.tag=null }.start()
        }
    }
    /** The chat's end is on the screen: the last row's bottom above the field (a message taller than the screen counts only
     * with its own end in sight). */
    private fun atEnd():Boolean { val n=adapter.count
        return n==0 || (lastShown()>=n-1 && (rowAt(n-1)?.let { it.bottom<=list.height-list.paddingBottom+ipx(24f) } ?: true)) }
    /** The end is the last row's bottom on the room above the field, however tall that row is. */
    private fun showEnd() {
        val last=adapter.count-1;if(last<0)return
        // Until the list has laid the new rows out, the chat counts as kept at its end (a queued message becoming its sent
        // self comes in a second change, when the tall row's bottom is not on the screen yet).
        stickUntil=android.os.SystemClock.uptimeMillis()+600
        if(rowAt(last)==null)list.scrollToPosition(last)
        // Set right before the next frame is drawn, once its rows are laid out (a post could come before that layout).
        val tree=list.viewTreeObserver
        tree.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw():Boolean {
                if(tree.isAlive)tree.removeOnPreDrawListener(this) else list.viewTreeObserver.removeOnPreDrawListener(this)
                return !alignEnd() // moved: this frame is drawn again from the new place
            }
        })
        list.invalidate()
    }
    private var stickUntil=0L
    /** The line the chat opens at instead of its end (its «Непрочитанные сообщения»), until the lines have it. */
    private var openKey:String?=null
    /** The chat opens at [key] at once, under the header, the first time the lines have it. */
    fun openAt(key:String) { openKey=key;openTries=0;placeOpen() }
    private var openTries=0
    private fun placeOpen():Boolean {
        val key=openKey ?: return false
        val i=adapter.lines.indexOfFirst { it.key==key };if(i<0)return false
        stickUntil=0L
        // Under the header and what hangs under it (fitRoom's room): a header not laid out yet is waited for.
        val room=topCluster.height
        if(room==0 && openTries++<20) { list.post { placeOpen() };return true }
        openKey=null
        layout.scrollToPositionWithOffset(i,room+ipx(14f)-list.paddingTop)
        return true
    }
    /** The last row's bottom on the room above the field; true when the list moved for it. */
    private fun alignEnd():Boolean {
        val row=rowAt(adapter.count-1) ?: return false
        val dy=row.bottom-(list.height-list.paddingBottom);if(dy==0)return false
        list.scrollBy(0,dy);return true
    }
    /** To the chat's last message: a far end is reached by a jump close to it first, then the last stretch slides to the
     * last message's bottom. */
    private fun toEnd() {
        val last=adapter.count-1;if(last<0)return
        if(last-lastShown()>20)list.scrollToPosition(last-20)
        list.post {
            if(!Motion.enabled()) { showEnd();return@post }
            layout.startSmoothScroll(object:LinearSmoothScroller(context) {
                override fun getVerticalSnapPreference()=SNAP_TO_END
                override fun onStop() { super.onStop();list.post { showEnd() } }
            }.apply { targetPosition=adapter.count-1 })
        }
    }
    val input=EditText(context)
    private val sendButton=ImageView(context)
    private val cameraButton=ImageView(context)
    private val fieldEnd=LinearLayout(context)
    private fun fieldIcon(icon:String,label:String,action:()->Unit)=ImageView(context).apply {
        setImageDrawable(ui.icon(icon,ui.muted));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(7f),ipx(11f),ipx(7f),ipx(11f))
        contentDescription=label;isClickable=true;isFocusable=true;setOnClickListener { action() } }
    // What the next send is - a reply, an edit, a forward - with a cross to cancel it. Inside the field's own rounded block, over the line being typed, as Telegram's - its icon in
    // the accent above the emoji button, «В ответ <имя>» in the accent, the quoted words muted under it, the cross at the end.
    private val bannerIcon=ImageView(context).apply { scaleType=ImageView.ScaleType.FIT_CENTER;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setPadding(ipx(tg(11f)),ipx(tg(7f)),ipx(tg(11f)),ipx(tg(7f))) }
    private val bannerTitle=TextView(context).apply { typeface=ui.titleFont;textSize=sp(tg(14f));setTextColor(ui.accent);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
    private val bannerText=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(tg(14f));setTextColor(ui.muted);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
    private var bannerCancel:()->Unit={}
    private val banner=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE;setPadding(0,ipx(tg(6f)),0,0)
        addView(bannerIcon,LayoutParams(ipx(tg(48f)),ipx(tg(40f))))
        val column=LinearLayout(context).apply { orientation=VERTICAL;addView(bannerTitle);addView(bannerText) }
        addView(column,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f).apply { leftMargin=ipx(tg(4f)) })
        addView(ImageView(context).apply {
            setImageDrawable(ui.icon("cross",ui.muted));scaleType=ImageView.ScaleType.CENTER_INSIDE;isClickable=true;isFocusable=true
            contentDescription=context.getString(com.skammessenger.R.string.chats_cancel);setOnClickListener { bannerCancel() }
        },LayoutParams(ipx(tg(48f)),ipx(tg(40f))))
    }

    // The selection bar.
    private val selectionCount=TextView(context).apply { typeface=ui.titleFont;textSize=sp(20f);setTextColor(ui.ink) }
    private var selectionCancel:()->Unit={};private var selectionCopy:()->Unit={};private var selectionForward:()->Unit={};private var selectionDelete:()->Unit={}
    // The header's own band - back arrow, the count, then delete,
    // copy and forward as bare icons; the header's content hides under it, so nothing shows through.
    private val selectionBar=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(4f),0,ipx(6f),0);minimumHeight=ipx(tg(44f))
        background=glassPill(px(tg(22f)));visibility=View.GONE;isClickable=true
        addView(edgeBack(context.getString(com.skammessenger.R.string.chats_cancel)) { selectionCancel() },LayoutParams(ipx(tg(BACK_W)),ipx(tg(44f))))
        addView(selectionCount,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f).apply { leftMargin=ipx(12f) })
        addView(bare("trash",context.getString(com.skammessenger.R.string.chats_delete)) { selectionDelete() },LayoutParams(ipx(44f),ipx(44f)).apply { rightMargin=ipx(8f) })
        addView(bare("copy",context.getString(com.skammessenger.R.string.chats_copy)) { selectionCopy() },LayoutParams(ipx(44f),ipx(44f)).apply { rightMargin=ipx(8f) })
        addView(bare("forward",context.getString(com.skammessenger.R.string.chats_forward)) { selectionForward() },LayoutParams(ipx(44f),ipx(44f)))
    }
    // Search in the chat (the native gap of 2026-10-20: V2 had no message search): the field over the header, «N из M»,
    // older / newer; the found message is tinted and the words marked.
    private var query=""
    private var matches:List<String> = emptyList()
    private var at=-1
    private var found:String?=null
    private val searchCount=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(13f);setTextColor(ui.muted);maxLines=1
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val searchInput=EditText(context).apply {
        isSaveEnabled=false;background=null;isSingleLine=true;typeface=ui.bodyFont;textSize=sp(16f);setTextColor(ui.ink);setHintTextColor(ui.muted)
        hint=context.getString(com.skammessenger.R.string.chat_find_hint)
        imeOptions=EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN // the matches stay in sight
        setOnEditorActionListener { _,_,_ -> step(-1);true }
        addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int)=Unit
            override fun afterTextChanged(s:Editable?) { query=s?.toString()?.trim().orEmpty();runSearch(keep=false) }
        })
    }
    // The header's band as the selection's.
    private val searchBar=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(4f),0,ipx(6f),0);minimumHeight=ipx(tg(44f))
        background=glassPill(px(tg(22f)));visibility=View.GONE;isClickable=true
        addView(edgeBack(context.getString(com.skammessenger.R.string.chat_find_close)) { closeSearch() },LayoutParams(ipx(tg(BACK_W)),ipx(tg(44f))))
        addView(searchInput,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f).apply { leftMargin=ipx(8f) })
        addView(searchCount,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { rightMargin=ipx(6f) })
        // The back arrow turned up (older) and down (newer).
        addView(bare("back",context.getString(com.skammessenger.R.string.chat_find_older)) { step(-1) }.apply { rotation=90f },LayoutParams(ipx(40f),ipx(40f)).apply { rightMargin=ipx(2f) })
        addView(bare("back",context.getString(com.skammessenger.R.string.chat_find_newer)) { step(1) }.apply { rotation=-90f },LayoutParams(ipx(40f),ipx(40f)))
    }
    fun searching()=searchBar.visibility==View.VISIBLE
    private fun openSearch() {
        showBar(searchBar,true);searchCount.text="";searchInput.requestFocus()
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(searchInput,0)
    }
    fun closeSearch() {
        if(!searching())return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(searchInput.windowToken,0)
        showBar(searchBar,false);searchInput.setText("");query="";matches=emptyList();at=-1;found=null;look++;adapter.redraw()
    }
    /** The matches again ([keep]: the found one stays found while it is still there - a new message does not move it). */
    private fun runSearch(keep:Boolean) {
        val was=found
        matches=ChatSearch.matches(adapter.lines,query)
        at=if(keep && was!=null && was in matches)matches.indexOf(was) else matches.lastIndex
        found=matches.getOrNull(at)
        searchCount.text=when { query.isEmpty() -> "";matches.isEmpty() -> context.getString(com.skammessenger.R.string.chat_find_none)
            else -> context.getString(com.skammessenger.R.string.chat_find_count,at+1,matches.size) }
        look++;adapter.redraw()
        // Only a new query moves the list: a refresh (a message came, one was edited) never pulls it from where it is read.
        if(!keep && found!=null)scrollTo(found!!)
    }
    private fun step(by:Int) {
        if(matches.isEmpty())return
        val next=(at+by).coerceIn(0,matches.lastIndex);if(next==at)return
        at=next;found=matches[at];searchCount.text=context.getString(com.skammessenger.R.string.chat_find_count,at+1,matches.size)
        look++;adapter.redraw();scrollTo(found!!)
    }
    /** [query] marked in [shown] (case ignored, as found). */
    private fun marked(shown:CharSequence):CharSequence {
        val found=ChatSearch.ranges(shown,query);if(found.isEmpty())return shown
        return android.text.SpannableString(shown).apply { for(r in found)
            setSpan(android.text.style.BackgroundColorSpan(SkamTheme.alpha(ui.accent,110/255f)),r.first,r.last+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }
    /** Shows the selection bar over the header ([count] picked), or hides it at 0. */
    fun setSelection(count:Int,cancel:()->Unit,copy:()->Unit,forward:()->Unit,delete:()->Unit={}) {
        selectionCancel=cancel;selectionCopy=copy;selectionForward=forward;selectionDelete=delete
        selectionCount.text=count.toString();showBar(selectionBar,count>0)
    }
    /** A bar over the header comes (a short fade) or goes; the header's own content hides while one is up. */
    private fun showBar(bar:View,on:Boolean) {
        val was=bar.visibility==View.VISIBLE
        bar.visibility=if(on)View.VISIBLE else View.GONE
        if(on && !was && Motion.enabled()) { bar.alpha=0f;bar.animate().alpha(1f).setDuration(150).start() }
        headRow?.visibility=if(selectionBar.visibility==View.VISIBLE || searchBar.visibility==View.VISIBLE)View.INVISIBLE else View.VISIBLE
    }

    // The voice bar instead of the composer while a voice message is recorded (the web's #voice-bar): cancel, the time, stop,
    // send. Stopped, it is the preview: delete, listen, the bars and the length, send.
    private val recordTime=TextView(context).apply { typeface=ui.titleFont;textSize=sp(16f);setTextColor(ui.ink) }
    private var recordCancel:()->Unit={};private var recordSend:()->Unit={};private var recordStop:()->Unit={};private var reviewToggle:()->Unit={}
    private val recordCancelButton=round("cross",context.getString(com.skammessenger.R.string.chats_cancel)) { recordCancel() }
    private val recordStopButton=FrameLayout(context).apply {
        background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface2) }
        contentDescription=context.getString(com.skammessenger.R.string.chats_voice_stop);isClickable=true;isFocusable=true
        setOnClickListener { recordStop() }
        addView(View(context).apply { background=GradientDrawable().apply { setColor(ui.danger);cornerRadius=px(3f) } },
            FrameLayout.LayoutParams(ipx(14f),ipx(14f),Gravity.CENTER))
        post { HitArea.expand(this) }
    }
    private val reviewPlay=round("play",context.getString(com.skammessenger.R.string.chats_voice_listen)) { reviewToggle() }
    private val reviewWave=WaveView(context)
    private val recordDot=View(context).apply { background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.danger) } }
    private var stopPulse:()->Unit={}
    private val recordBar=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(6f),ipx(6f),ipx(6f),ipx(6f));visibility=View.GONE
        background=glassPill(px(28f)) // over the messages, as the field's block
        addView(recordCancelButton,LayoutParams(ipx(44f),ipx(44f)))
        addView(recordDot,LayoutParams(ipx(10f),ipx(10f)).apply { leftMargin=ipx(16f);rightMargin=ipx(10f) })
        addView(reviewPlay,LayoutParams(ipx(44f),ipx(44f)).apply { leftMargin=ipx(8f) })
        addView(reviewWave,LayoutParams(0,ipx(28f),1f).apply { leftMargin=ipx(10f);rightMargin=ipx(10f) })
        addView(recordTime,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
        addView(recordStopButton,LayoutParams(ipx(44f),ipx(44f)).apply { rightMargin=ipx(10f) })
        addView(round("send",context.getString(com.skammessenger.R.string.chats_send)) { recordSend() }.apply {
            setImageDrawable(ui.icon("send",NativeChatListView.ACCENT_INK));background=ui.accentFill(0f,oval=true)
        },LayoutParams(ipx(44f),ipx(44f)))
    }
    private lateinit var composerRow:View
    // «Кого отметить»: the group members matching what is typed after @, above the composer (the web's .mention-picker).
    private val mentionRow=LinearLayout(context).apply { orientation=HORIZONTAL;setPadding(ipx(10f),ipx(6f),ipx(10f),ipx(4f)) }
    private val mentionBar=android.widget.HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled=false;visibility=View.GONE
        contentDescription=context.getString(com.skammessenger.R.string.chats_mention_who);addView(mentionRow) }
    /** The members to offer ([name] and [handle] each), or none; [pick] gets the index tapped. */
    fun setMentionChoices(choices:List<Pair<String,String?>>,pick:(Int)->Unit) {
        mentionRow.removeAllViews();mentionBar.visibility=if(choices.isEmpty())View.GONE else View.VISIBLE
        for((i,c) in choices.withIndex()) mentionRow.addView(TextView(context).apply {
            text=if(c.second!=null)"${c.first}  @${c.second}" else c.first
            typeface=ui.bodyFont;textSize=sp(14.5f);setTextColor(ui.ink);setPadding(ipx(12f),ipx(7f),ipx(12f),ipx(7f))
            background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=px(16f) };isClickable=true
            setOnClickListener { pick(i) }
        },LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { rightMargin=ipx(6f) })
    }
    private val stage=SwipeStage(context)
    /** Over the messages, a swipe right to left on a message answers it (the bubble follows the finger, the
     * answer arrow fills in, a tick at the mark; let go past it and the quote is over the field) and a swipe left to right
     * takes the chat with the finger back to the list (past a third of the width, or flung). Vertical scrolling, taps and long
     * presses stay the list's; nothing while messages are picked. */
    private inner class SwipeStage(context:Context):FrameLayout(context) {
        private val slop=android.view.ViewConfiguration.get(context).scaledTouchSlop
        private val mark=px(64f)
        private var downX=0f;private var downY=0f;private var mode=0 // 0: not yet, 1: answer, 2: back, -1: not a swipe
        private var row:View?=null;private var rowLine:ChatLine.Bubble?=null;private var armed=false
        private var tracker:android.view.VelocityTracker?=null
        private val arrow=ui.icon("reply",ui.ink).mutate()
        private val disc=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=Color.argb(170,30,30,33) }
        private var shown=0f;private var arrowY=0f
        init { setWillNotDraw(false) }
        private fun picking()=adapter.lines.any { it is ChatLine.Bubble && it.selected }
        private fun rowAt(x:Float,y:Float) {
            row=null;rowLine=null
            val child=list.findChildViewUnder(x-list.left,y-list.top) ?: return
            val line=(child.tag as? BubbleHolder)?.line ?: return
            // A call's card is answered by the swipe too (a tap on it still calls back).
            if(line.deleted)return
            row=child;rowLine=line
        }
        override fun onInterceptTouchEvent(e:android.view.MotionEvent):Boolean {
            when(e.actionMasked) {
                // Screen coordinates: the screen itself moves with the finger on the way back.
                android.view.MotionEvent.ACTION_DOWN -> { downX=e.rawX;downY=e.rawY;mode=0;armed=false;rowAt(e.x,e.y)
                    tracker?.recycle();tracker=android.view.VelocityTracker.obtain().also { it.addMovement(e) } }
                android.view.MotionEvent.ACTION_MOVE -> { tracker?.addMovement(e)
                    if(mode==0) { val dx=e.rawX-downX;val dy=e.rawY-downY
                        if(Math.abs(dy)>slop && Math.abs(dy)>=Math.abs(dx))mode=-1
                        else if(Math.abs(dx)>slop*1.5f && Math.abs(dx)>Math.abs(dy)*2f) {
                            mode=when { picking() -> -1;dx<0 && row!=null && onSwipeReply!=null -> 1;dx>0 -> 2;else -> -1 }
                            // From here the finger moves it (no jump by the slop).
                            if(mode>0) { downX=e.rawX;parent?.requestDisallowInterceptTouchEvent(true) }
                        } } }
                android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL -> if(mode<=0) { tracker?.recycle();tracker=null }
            }
            return mode>0
        }
        override fun onTouchEvent(e:android.view.MotionEvent):Boolean {
            if(mode<=0)return false
            // The speed in screen coordinates too (a moving screen's own would read slower).
            android.view.MotionEvent.obtain(e).also { c -> c.setLocation(e.rawX,e.rawY);tracker?.addMovement(c);c.recycle() }
            val dx=e.rawX-downX
            when(e.actionMasked) {
                android.view.MotionEvent.ACTION_MOVE -> if(mode==1) follow(dx) else Motion.follow(backTarget ?: this@NativeChatView,dx)
                android.view.MotionEvent.ACTION_UP -> { if(mode==1) { val line=rowLine;val go=armed;release();if(go && line!=null)onSwipeReply?.invoke(line) }
                    else { tracker?.computeCurrentVelocity(1000);val v=tracker?.xVelocity ?: 0f;val target=backTarget ?: this@NativeChatView
                        if(dx>width/3f || (v>px(900f) && dx>px(40f))) onBack() else Motion.followBack(target) }
                    mode=0;tracker?.recycle();tracker=null }
                android.view.MotionEvent.ACTION_CANCEL -> { if(mode==1)release() else Motion.followBack(backTarget ?: this@NativeChatView)
                    mode=0;tracker?.recycle();tracker=null }
            }
            return true
        }
        /** The bubble left with the finger (held back past the mark), the arrow filling in on the right. */
        private fun follow(dx:Float) {
            val r=row ?: return
            val pull=-minOf(0f,dx)
            r.translationX=-(if(pull<=mark)pull else mark+(pull-mark)*.25f)
            shown=minOf(1f,pull/mark);arrowY=list.top+r.top+r.height/2f
            val now=pull>=mark
            if(now && !armed)performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            armed=now;invalidate()
        }
        private fun release() {
            row?.animate()?.translationX(0f)?.setDuration(160)?.start()
            android.animation.ValueAnimator.ofFloat(shown,0f).apply { duration=160;addUpdateListener { a -> shown=a.animatedValue as Float;invalidate() } }.start()
            armed=false
        }
        override fun dispatchDraw(canvas:android.graphics.Canvas) {
            super.dispatchDraw(canvas)
            if(shown<=0f)return
            val cx=width-px(30f);val r=px(15f)*(.6f+.4f*shown);val half=(px(18f)*(.6f+.4f*shown)/2f).toInt()
            disc.alpha=(170*shown).toInt();canvas.drawCircle(cx,arrowY,r,disc)
            arrow.alpha=(255*shown).toInt();arrow.setBounds((cx-half).toInt(),(arrowY-half).toInt(),(cx+half).toInt(),(arrowY+half).toInt());arrow.draw(canvas)
        }
    }
    /** Grenades (QA builds): the scorch marks under the messages (with the list's background) and the
     * throws over them. */
    private val ground:View?=if(!ChatNades.on)null else object:View(context) {
        private val paint=android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val add=android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { xfermode=android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD) }
        private val box=android.graphics.RectF()
        override fun onDraw(canvas:android.graphics.Canvas) {
            val u=px(1f);val now=System.currentTimeMillis();var live=false
            for(s in ChatNades.scorches()) { val r=bubbleRect(s.key) ?: continue
                val x=r.left+s.dx*u;val y=r.top+s.dy*u;val age=(now-s.born)/1000f;box.set(x,y,x+350*u,y+350*u)
                paint.alpha=(minOf(1f,age/.4f)*255).toInt();canvas.drawBitmap(s.bmp,null,box,paint)
                if(age<6f) { add.alpha=((1-age/6f)*255).toInt();canvas.drawBitmap(s.embers,null,box,add);live=true } }
            if(live)postInvalidateOnAnimation()
        }
    }
    private var groundAt=""
    private fun groundSig():String { val all=ChatNades.scorches();if(all.isEmpty())return ""
        return all.joinToString(";") { s -> bubbleRect(s.key)?.let { "${it.left.toInt()},${it.top.toInt()}" } ?: "-" } }
    /** [key]'s bubble on the screen, in the stage's px; null when it is not shown. */
    private fun bubbleRect(key:String):android.graphics.RectF? { val h=rowFor(key)?.tag as? BubbleHolder ?: return null
        if(h.line?.key!=key)return null;return rectOf(h.bubble) }
    private fun rectOf(v:View):android.graphics.RectF? { if(v.width==0 || !v.isShown)return null
        return runCatching { val r=android.graphics.Rect(0,0,v.width,v.height);stage.offsetDescendantRectToMyCoords(v,r);android.graphics.RectF(r) }.getOrNull() }
    /** The bubbles on the screen with their rectangles in the stage's px. */
    private fun shownBubbles():List<Pair<BubbleHolder,android.graphics.RectF>> {
        val out=ArrayList<Pair<BubbleHolder,android.graphics.RectF>>()
        for(i in 0 until list.childCount) { val h=list.getChildAt(i).tag as? BubbleHolder ?: continue;if(h.line==null)continue
            rectOf(h.bubble)?.let { out.add(h to it) } }
        return out
    }
    private val nades:NadeOverlay?=if(!ChatNades.on)null else NadeOverlay(context,object:NadeOverlay.Host {
        override val unit get()=px(1f)
        override fun platforms():List<NadeOverlay.Plat> { val u=unit;val tail=px(7f)
            return shownBubbles().map { (h,r) -> val mine=h.line?.mine==true
                NadeOverlay.Plat(h.line!!.key,(r.left+if(mine)0f else tail)/u,r.top/u,(r.width()-tail)/u,r.height()/u) } }
        override fun targets(cx:Float,cy:Float,on:String?):Pair<List<NadeWreck.Target>,NadeWreck.Target?> {
            val u=unit;val out=ArrayList<NadeWreck.Target>()
            for((h,r) in shownBubbles()) { val key=h.line!!.key;val x=r.left/u;val y=r.top/u;val w=r.width()/u;val hh=r.height()/u
                val d=Math.hypot(maxOf(0f,maxOf(x-cx,cx-(x+w))).toDouble(),maxOf(0f,maxOf(y-cy,cy-(y+hh))).toDouble())
                if(d>NadeWreck.BLAST)continue
                // Review 2026-11-10: a bubble larger than two screens (a 32 KB text) is passed over - its picture would take
                // a hundred megabytes and more.
                if(w*hh*NadeWreck.R*NadeWreck.R>3_000_000f)continue
                val snap=runCatching { android.graphics.Bitmap.createBitmap(maxOf(1,(w*NadeWreck.R).toInt()),maxOf(1,(hh*NadeWreck.R).toInt()),
                    android.graphics.Bitmap.Config.ARGB_8888).also { b -> val c=android.graphics.Canvas(b);c.scale(NadeWreck.R/u,NadeWreck.R/u);h.bubble.draw(c) } }.getOrNull()
                out.add(NadeWreck.Target(key,x,y,w,hh,snap,ChatNades.damage(key))) }
            val anchor=out.firstOrNull { it.key==on } ?: out.minByOrNull { Math.hypot((it.x+it.w/2-cx).toDouble(),(it.y+it.h/2-cy).toDouble()) }
            return out to anchor
        }
        override fun wrecked(r:NadeWreck.Result) { ChatNades.wrecked(r)
            for((h,_) in shownBubbles()) { val k=h.line!!.key;if(r.damage.containsKey(k)) { h.bubble.damage=ChatNades.damage(k);h.bubble.invalidate() } }
            groundAt="";ground?.invalidate() }
        // The flash takes the whole screen (the preview's): the header and the composer are in its afterimage and its blur.
        override fun capture():android.graphics.Bitmap? { val v=this@NativeChatView;if(v.width<2 || v.height<2)return null
            return android.graphics.Bitmap.createBitmap(v.width/2,v.height/2,android.graphics.Bitmap.Config.ARGB_8888).also { b ->
                val c=android.graphics.Canvas(b);c.scale(.5f,.5f);v.draw(c) } }
        override fun blur(px:Float) { if(android.os.Build.VERSION.SDK_INT>=31)
            this@NativeChatView.setRenderEffect(if(px>.5f)android.graphics.RenderEffect.createBlurEffect(px,px,android.graphics.Shader.TileMode.CLAMP) else null) }
        override fun shake(dx:Float,dy:Float,deg:Float) { stage.translationX=dx;stage.translationY=dy;stage.rotation=deg }
        override val above get()=(body.top+stage.top)/unit
        // Down to the keyboard while it is up (this view is padded by it), to the screen's edge otherwise.
        override val below get()=(this@NativeChatView.height-(if(imeUp())this@NativeChatView.paddingBottom else 0)-(body.top+stage.bottom))/unit
        override val full get()=this@NativeChatView.height/unit
        override fun redraw() { this@NativeChatView.invalidate() }
    })
    private fun imeUp()=androidx.core.view.ViewCompat.getRootWindowInsets(this)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true
    /** A grenade thrown in this group now (QA): it flies over the screen and lands on a message shown on it. [own]: this
     * person threw it - the keyboard and the emoji panel go first, and the throw waits until the messages have taken their room. */
    fun throwNade(kind:String,key:String,own:Boolean=false) { val o=nades ?: return
        val go=Runnable { if(o.busy()) { if(kind=="he")nadeAftermath(key);return@Runnable }
            val (seed,target,fx)=nadeTarget(key);o.throwNade(kind,seed,target,fx) }
        if(!own) { o.post(go);return }
        val covered=emojiOpen() || imeUp()
        ChatInsets.hideKeyboard(this);closeEmoji()
        o.postDelayed(go,if(covered)450L else 60L)
    }
    /** What the HE throw [key] left, with no animation: a blast at one of the eight bubbles before it, picked by the throw itself, when that bubble is
     * on the screen. */
    fun nadeAftermath(key:String) { val o=nades ?: return
        // After the list's next layout: an opened chat's rows are placed only then.
        o.postDelayed({
            val (seed,target,fx)=nadeTarget(key);if(target==null)return@postDelayed
            val r=bubbleRect(target) ?: return@postDelayed
            val u=px(1f)
            o.aftermath((r.left+fx*r.width())/u,r.top/u+5,target,seed)
        },300)
    }
    /** Where the throw [key] goes, the same on every phone: its seed from the message itself, the message it
     * lands on one of the eight before it (which every phone has in the same order), and the spot on it. */
    private fun nadeTarget(key:String):Triple<Int,String?,Float> {
        val seed=key.hashCode() and 0x7fffffff;val fx=.2f+.6f*((seed/7)%1000)/1000f
        val i=adapter.lines.indexOfFirst { it.key==key }
        val near=if(i<0)emptyList() else adapter.lines.subList(maxOf(0,i-12),i).filterIsInstance<ChatLine.Bubble>().filter { it.nade==null && !it.deleted }.takeLast(8)
        return Triple(seed,if(near.isEmpty())null else near[seed%near.size].key,fx)
    }
    /** «/» in a group (QA): the grenades as a menu over the composer; a tap throws the one tapped. */
    private val nadeMenu=LinearLayout(context).apply { orientation=VERTICAL;visibility=View.GONE;setPadding(0,ipx(6f),0,ipx(6f))
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=px(18f);setStroke(hair(),ui.line) }
        elevation=px(10f);clipToOutline=true }
    private var nadeMenuKinds=emptyList<String>()
    /** The grenades to offer ([kinds]; none: the menu goes); [pick] gets the kind tapped. */
    fun setNadeMenu(kinds:List<String>,pick:(String)->Unit) {
        if(kinds==nadeMenuKinds)return
        val shown=nadeMenuKinds.isNotEmpty();nadeMenuKinds=kinds
        nadeMenu.removeAllViews();nadeMenu.visibility=if(kinds.isEmpty())View.GONE else View.VISIBLE
        for(k in kinds) nadeMenu.addView(LinearLayout(context).apply {
            orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ipx(14f),ipx(8f),ipx(16f),ipx(8f));minimumHeight=ipx(54f)
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((ui.ink and 0xffffff) or 0x26000000),null,
                android.graphics.drawable.ColorDrawable(Color.WHITE))
            isClickable=true;isFocusable=true;contentDescription=ChatNades.name(context,k)
            addView(ImageView(context).apply { setImageDrawable(NadeArt.Icon(k)) },LayoutParams(ipx(30f),ipx(36f)).apply { rightMargin=ipx(12f) })
            addView(LinearLayout(context).apply { orientation=VERTICAL
                addView(TextView(context).apply { text=ChatNades.name(context,k);typeface=ui.titleFont;textSize=sp(15.5f);setTextColor(ui.ink);maxLines=1 })
                addView(TextView(context).apply { text=ChatNades.hint(context,k);typeface=ui.bodyFont;textSize=sp(13f);setTextColor(ui.muted);maxLines=1
                    ellipsize=TextUtils.TruncateAt.END })
            },LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
            addView(TextView(context).apply { text=ChatNades.command(k);typeface=ui.bodyFont;textSize=sp(13f);setTextColor(ui.muted);maxLines=1 },
                LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { leftMargin=ipx(10f) })
            setOnClickListener { pick(k) }
        },LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        if(kinds.isNotEmpty() && !shown)Motion.rise(nadeMenu,14f,160)
    }
    /** The page's .typing-indicator under the last message: three dots hopping 4 px in turn (typing-dot, .9 s, .15 s apart). */
    private val typingDots=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE;setPadding(ipx(16f),ipx(6f),0,ipx(6f))
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        repeat(3) { addView(View(context).apply { background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.muted) } },
            LayoutParams(ipx(5f),ipx(5f)).apply { rightMargin=ipx(4f) }) }
    }
    private val typingAnims=ArrayList<android.animation.Animator>()
    /** «печатает…» heard (the header says who): the dots hop until [on] false. */
    fun setTyping(on:Boolean) {
        if(on==(typingDots.visibility==View.VISIBLE))return
        typingDots.visibility=if(on)View.VISIBLE else View.GONE
        typingAnims.forEach { it.cancel() };typingAnims.clear()
        if(on && Motion.enabled())for(i in 0 until typingDots.childCount) {
            val dot=typingDots.getChildAt(i)
            typingAnims.add(android.animation.ObjectAnimator.ofFloat(dot,View.TRANSLATION_Y,0f,-px(4f),0f).apply {
                duration=900;startDelay=150L*i;repeatCount=android.animation.ValueAnimator.INFINITE
                interpolator=android.view.animation.AccelerateDecelerateInterpolator();start() })
        }
        if(!on)for(i in 0 until typingDots.childCount)typingDots.getChildAt(i).translationY=0f
    }
    private var backdrop:View?=null
    /** The voice bar on ([cancel], [send], [stop] to the preview) or off. */
    fun setRecording(on:Boolean,cancel:()->Unit={},send:()->Unit={},stop:()->Unit={}) {
        recordCancel=cancel;recordSend=send;recordStop=stop;recordTime.text="0:00";reviewMode(false)
        if(on)closeEmoji()
        val was=recordBar.visibility==View.VISIBLE
        recordBar.visibility=if(on)View.VISIBLE else View.GONE;composerRow.visibility=if(on || writeBlocked.visibility==View.VISIBLE)View.GONE else View.VISIBLE
        // The page's voice bar comes up (voice-line-in) and its dot blinks (voice-pulse) while it records.
        if(on && !was) { Motion.rise(recordBar,6f,200,.6f);stopPulse();stopPulse=Motion.pulse(recordDot) }
        if(!on) { stopPulse();stopPulse={} }
    }
    fun setRecordingTime(text:String) { recordTime.text=text }
    /** While it records: the track so far ([bars] of 0..255), drawn as it grows. */
    fun setRecordingLevels(bars:List<Int>) { if(recordStopButton.visibility==View.VISIBLE)reviewWave.set(bars,1f,ui.accent) }
    private fun reviewMode(on:Boolean) {
        recordDot.visibility=if(on)View.GONE else View.VISIBLE;recordStopButton.visibility=if(on)View.GONE else View.VISIBLE
        // The track is drawn while it records too (setRecordingLevels), the same one the stop shows.
        reviewPlay.visibility=if(on)View.VISIBLE else View.GONE;reviewWave.visibility=View.VISIBLE
        if(!on)reviewWave.set(List(40) { 0 },1f,ui.accent)
        recordTime.layoutParams=(recordTime.layoutParams as LayoutParams).apply { width=LayoutParams.WRAP_CONTENT;weight=0f;rightMargin=ipx(10f) }
        recordCancelButton.setImageDrawable(ui.icon(if(on)"trash" else "cross",ui.ink))
        recordCancelButton.contentDescription=context.getString(if(on)com.skammessenger.R.string.chats_voice_delete else com.skammessenger.R.string.chats_cancel)
    }
    /** The recorded voice message before it goes: [bars], [time] (its length, or where it plays), playing or not and how far. */
    private var reviewPlaying:Boolean?=null
    fun setVoiceReview(bars:List<Int>,time:String,playing:Boolean,progress:Float,toggle:()->Unit,delete:()->Unit,send:()->Unit) {
        reviewToggle=toggle;recordCancel=delete;recordSend=send
        // The track shows while recording too (2026-11-09), so it
        // no longer tells the review from the recording - the play button does.
        val was=reviewPlay.visibility==View.VISIBLE
        if(recordBar.visibility!=View.VISIBLE) { recordBar.visibility=View.VISIBLE;composerRow.visibility=View.GONE }
        if(!was) { stopPulse();stopPulse={};reviewMode(true);Motion.rise(reviewWave,6f,200,.6f);reviewPlaying=null }
        if(reviewPlaying!=playing) { reviewPlaying=playing
            reviewPlay.setImageDrawable(ui.icon(if(playing)"pause" else "play",ui.ink))
            reviewPlay.contentDescription=context.getString(if(playing)com.skammessenger.R.string.chats_voice_pause else com.skammessenger.R.string.chats_voice_listen) }
        reviewWave.set(bars,progress,ui.accent);recordTime.text=time
    }
    /** Review 2026-11-10: put on the window's observer only while this chat is shown and taken off when it goes - added at the
     * view's making it stayed on the window's observer after the chat closed and kept the closed chat (its decrypted texts)
     * and a pass over the scorches on every frame for the app's whole life. */
    private val groundWatch=android.view.ViewTreeObserver.OnPreDrawListener {
        ground?.let { g -> val sig=groundSig();if(sig!=groundAt) { groundAt=sig;g.invalidate() } };true }
    override fun onAttachedToWindow() { super.onAttachedToWindow();if(ground!=null)list.viewTreeObserver.addOnPreDrawListener(groundWatch) }
    override fun onDetachedFromWindow() { runCatching { list.viewTreeObserver.removeOnPreDrawListener(groundWatch) }
        stopPulse();stopPulse={};setTyping(false);super.onDetachedFromWindow() }
    /** The reason in place of the composer, or the composer back (null). */
    private val writeBlocked=android.widget.TextView(context).apply {
        visibility=View.GONE;gravity=android.view.Gravity.CENTER;textSize=14f;setTextColor(ui.muted);setPadding(ipx(16f),ipx(14f),ipx(16f),ipx(14f))
        background=glassPill(px(20f)) // over the messages
        typeface=ui.bodyFont // UI audit 2026-11-01: the app's Golos, not the system font.
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    /** Kept out of sight (its room
     * kept) until the group's rules are read - [setWriteBlocked] then shows it or the reason; [releaseComposer] if they never come. */
    fun holdComposer() { if(recordBar.visibility!=View.VISIBLE && writeBlocked.visibility!=View.VISIBLE)composerRow.visibility=View.INVISIBLE }
    fun releaseComposer() { if(composerRow.visibility==View.INVISIBLE)composerRow.visibility=View.VISIBLE }
    /** [way]: a way out under the reason (label, Main action) - the whole bar takes the tap. */
    fun setWriteBlocked(reason:String?,way:Pair<String,()->Unit>?=null) {
        val act=way?.takeIf { reason!=null }
        writeBlocked.text=if(act==null)reason.orEmpty() else android.text.SpannableStringBuilder(reason).append("\n").also { b -> val at=b.length
            b.append(act.first);b.setSpan(android.text.style.ForegroundColorSpan(ui.accent),at,b.length,0)
            b.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),at,b.length,0)
            b.setSpan(android.text.style.RelativeSizeSpan(1.1f),at,b.length,0) }
        if(act==null) { writeBlocked.setOnClickListener(null);writeBlocked.isClickable=false;writeBlocked.background=null }
        else { writeBlocked.setOnClickListener { act.second() }
            writeBlocked.background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((ui.ink and 0xffffff) or 0x26000000),null,
                android.graphics.drawable.ColorDrawable(Color.WHITE)) }
        writeBlocked.visibility=if(reason==null)View.GONE else View.VISIBLE
        if(reason!=null)closeEmoji()
        if(recordBar.visibility!=View.VISIBLE)composerRow.visibility=if(reason==null)View.VISIBLE else View.GONE
        findViewWithTag<View>("call")?.visibility=if(reason==null)View.VISIBLE else View.GONE // a deleted or blocked person (2026-10-27)
    }

    private val emojiButton=ImageView(context)
    private val emojiTabs=LinearLayout(context).apply { orientation=HORIZONTAL;setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(6f)) }
    private val emojiGrid=android.widget.GridView(context).apply {
        stretchMode=android.widget.GridView.STRETCH_COLUMN_WIDTH;numColumns=android.widget.GridView.AUTO_FIT
        selector=android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);isVerticalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER
        setPadding(ipx(8f),0,ipx(8f),ipx(8f));clipToPadding=false
    }
    private val emojiPanel=LinearLayout(context).apply {
        orientation=VERTICAL;visibility=View.GONE;isClickable=true
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadii=floatArrayOf(px(20f),px(20f),px(20f),px(20f),0f,0f,0f,0f) }
        addView(android.widget.HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled=false;addView(emojiTabs) },
            LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        addView(emojiGrid,LayoutParams(LayoutParams.MATCH_PARENT,0,1f))
    }
    private val emptyHint=TextView(context).apply { gravity=Gravity.CENTER;visibility=View.GONE;setTextColor(ui.muted);textSize=sp(14.5f)
        typeface=ui.bodyFont;setLineSpacing(0f,1.25f);setPadding(ipx(32f),0,ipx(32f),0) }
    /** «Сообщений пока нет» in the middle of an empty chat ([text]), or nothing (null). */
    fun setEmptyHint(text:CharSequence?) { emptyHint.text=text ?: "";emptyHint.visibility=if(text==null)View.GONE else View.VISIBLE }
    init {
        // No ground of its own: the chat's screen (NativeChatScreen's cover) lays the theme's under it - two filled the whole
        // screen twice every frame.
        orientation=VERTICAL;isSaveEnabled=false
        // «Ушки» reach above the header's avatar into the band over it: not cut at the header's edge.
        clipChildren=false;clipToPadding=false
        topCluster.addView(header(),LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        // A minimised call's bar, under the person's header and over the messages.
        topCluster.addView(CallSlot(context),LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        // The bars under the header as pills of their own (Telegram's «Закреплённое сообщение»).
        topCluster.addView(pinnedBar,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply {
            leftMargin=ipx(8f);rightMargin=ipx(8f);topMargin=ipx(2f);bottomMargin=ipx(4f) })
        topCluster.addView(addContactBar,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply {
            gravity=Gravity.CENTER_HORIZONTAL;topMargin=ipx(2f);bottomMargin=ipx(4f) })
        topCluster.addView(joinRequestsBar,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply {
            gravity=Gravity.CENTER_HORIZONTAL;topMargin=ipx(2f);bottomMargin=ipx(4f) })
        topCluster.addView(linkInviteBar,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply {
            leftMargin=ipx(12f);rightMargin=ipx(12f);topMargin=ipx(8f) })
        // The list over its backdrop (the «Матрица 3D» view when it is chosen).
        stage.addView(list,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
        stage.addView(emptyHint,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT,Gravity.CENTER))
        ground?.let { g -> stage.addView(g,0,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
            // The scorch moves with its bubble: drawn again when the bubbles it sits by moved (groundWatch, while shown).
        }
        nades?.let { stage.addView(it,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT)) }
        body.addView(stage,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
        // Over the list's lower edge (review 2026-10-21: a strip of its own resized the list and the messages jumped).
        stage.addView(typingDots,FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT,Gravity.BOTTOM or Gravity.START))
        stage.addView(toBottom,FrameLayout.LayoutParams(ipx(44f),ipx(44f),Gravity.BOTTOM or Gravity.END).apply { rightMargin=ipx(12f);bottomMargin=ipx(12f) })
        stage.addView(belowBadge,FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,ipx(20f),Gravity.BOTTOM or Gravity.END).apply { rightMargin=ipx(10f);bottomMargin=ipx(46f) })
        if(ChatNades.on)stage.addView(nadeMenu,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT,Gravity.BOTTOM).apply {
            leftMargin=ipx(10f);rightMargin=ipx(10f);bottomMargin=ipx(8f) })
        bottomCluster.addView(mentionBar,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        composerRow=composer()
        bottomCluster.addView(composerRow,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        bottomCluster.addView(writeBlocked,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply {
            leftMargin=ipx(10f);rightMargin=ipx(10f);bottomMargin=ipx(8f) })
        bottomCluster.addView(recordBar,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply {
            leftMargin=ipx(8f);rightMargin=ipx(8f);bottomMargin=ipx(8f) })
        body.addView(topCluster,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT,Gravity.TOP))
        body.addView(bottomCluster,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT,Gravity.BOTTOM))
        addView(body,LayoutParams(LayoutParams.MATCH_PARENT,0,1f))
        // The emoji panel takes the keyboard's place under the field (the messages end above it).
        addView(emojiPanel,LayoutParams(LayoutParams.MATCH_PARENT,ipx(260f)))
        // The messages keep clear of the clusters: the list's own room grows with them, the round buttons over its end rise.
        val room=View.OnLayoutChangeListener { _,_,top,_,bottom,_,oldTop,_,oldBottom -> if(bottom-top!=oldBottom-oldTop)post { fitRoom() } }
        topCluster.addOnLayoutChangeListener(room);bottomCluster.addOnLayoutChangeListener(room)
    }
    /** The stage's views over the list's lower edge and their own bottom margins (the cluster's height goes on top). */
    private val lowMargins=HashMap<View,Int>()
    private fun fitRoom() {
        val top=topCluster.height;val bottom=bottomCluster.height
        val gap=ipx(8f)
        // [lifted]: the room made under the last message for a sheet over it (liftOver).
        if(list.paddingTop!=top+gap || list.paddingBottom!=bottom+gap+lifted) {
            // A chat read at its end stays at its end: the last message above the field, not under it (emulator 2026-11-29:
            // opened, the room came after the rows and the last one stood behind the field).
            val atEnd=adapter.count>0 && atEnd() && lifted==0
            val wasTop=list.paddingTop
            list.setPadding(0,top+gap,0,bottom+gap+lifted)
            // Set before the frame with the new room is drawn: posted, one frame showed the rows a line off (Fold5 2026-12-01:
            // «Добавить в контакты» going away shook the chat).
            if(atEnd)showEnd()
            // Read above the end, the rows go down as the header grows (the list holds to its bottom, so they went under it):
            // «Непрочитанные сообщения» stays in sight when «Добавить в контакты» comes. A header that shrinks moves nothing.
            else if(adapter.count>0 && wasTop>0 && top+gap>wasTop)list.scrollBy(0,wasTop-(top+gap))
        }
        for(v in listOf<View>(typingDots,toBottom,belowBadge,nadeMenu)) {
            val lp=v.layoutParams as? FrameLayout.LayoutParams ?: continue
            val base=lowMargins.getOrPut(v) { lp.bottomMargin }
            if(lp.bottomMargin!=base+bottom) { lp.bottomMargin=base+bottom;v.layoutParams=lp }
        }
    }
    /** The system's room (ChatInsets.keepEdges): the sides pad the whole view, the status bar the header, the navigation bar
     * the field (or the emoji panel under it), the keyboard the view's bottom - the messages run under all the rest. */
    fun fitEdges(left:Int,top:Int,right:Int,bars:Int,ime:Int) {
        edgeBars=bars;edgeIme=ime
        if(paddingLeft!=left || paddingTop!=0 || paddingRight!=right || paddingBottom!=ime)setPadding(left,0,right,ime)
        if(topCluster.paddingTop!=top)topCluster.setPadding(0,top,0,0)
        fitBottom()
    }
    /** The navigation bar's room (what the keyboard does not cover of it) under the field, or under the emoji panel's keys. */
    private fun fitBottom() {
        val nav=maxOf(0,edgeBars-edgeIme)
        val under=if(emojiOpen())0 else nav
        if(bottomCluster.paddingBottom!=under)bottomCluster.setPadding(0,0,0,under)
        if(emojiPanel.paddingBottom!=nav)emojiPanel.setPadding(0,0,0,nav)
        val panel=ipx(260f)+nav
        emojiPanel.layoutParams?.let { lp -> if(lp.height!=panel) { lp.height=panel;emojiPanel.layoutParams=lp } }
    }

    /** A grenade on its way in over the header or the composer, and the flash over the whole screen (NadeOverlay.drawOver). */
    override fun dispatchDraw(canvas:android.graphics.Canvas) {
        super.dispatchDraw(canvas)
        val o=nades ?: return
        canvas.save();canvas.translate((body.left+stage.left).toFloat(),(body.top+stage.top).toFloat());o.drawOver(canvas);canvas.restore()
    }

    /** A button of the selection and search bars: the icon alone, a soft round ripple when pressed (WhatsApp's). */
    private fun bare(icon:String,label:String,action:()->Unit)=ImageView(context).apply {
        setImageDrawable(ui.icon(icon,ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(10f))
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Color.argb(40,255,255,255)),null,
            GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.WHITE) })
        contentDescription=label;isClickable=true;isFocusable=true;setOnClickListener { action() }
        post { HitArea.expand(this) }
    }
    /** The bars' back arrow (header, selection, search alike): nearer the screen's edge than a [bare] button's. */
    private fun edgeBack(label:String,action:()->Unit)=bare("back",label,action).apply { setPadding(ipx(4f),ipx(10f),ipx(10f),ipx(10f)) }
    /** A header button with no circle of its own: its icon, a round ripple when pressed. */
    private fun plain(icon:String,label:String,action:()->Unit)=ImageView(context).apply {
        setImageDrawable(ui.icon(icon,ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(tg(9f)),ipx(tg(9f)),ipx(tg(9f)),ipx(tg(9f)))
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Color.argb(40,255,255,255)),null,
            GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.WHITE) })
        contentDescription=label;isClickable=true;isFocusable=true;setOnClickListener { action() }
        post { HitArea.expand(this) }
    }
    private fun round(icon:String,label:String,action:()->Unit)=ImageView(context).apply {
        setImageDrawable(ui.icon(icon,ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(tg(9f)),ipx(tg(9f)),ipx(tg(9f)),ipx(tg(9f)))
        background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(ui.surface2) }
        contentDescription=label;isClickable=true;isFocusable=true;setOnClickListener { action() }
        post { HitArea.expand(this) } // 35 dp drawn, 48 dp to tap (UI audit 2026-10-21).
    }
    private fun header()=FrameLayout(context).apply {
        clipChildren=false;clipToPadding=false // the avatar's frame reaches past the header
        // The header's pill and the search and selection pills over it stand in the same place.
        fun pillPlace(height:Int)=FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,height).apply {
            leftMargin=ipx(8f);rightMargin=ipx(8f);topMargin=ipx(6f);bottomMargin=ipx(6f) }
        addView(chatHeader().also { headRow=it },pillPlace(LayoutParams.WRAP_CONTENT))
        addView(searchBar,pillPlace(LayoutParams.MATCH_PARENT))
        addView(selectionBar,pillPlace(LayoutParams.MATCH_PARENT))
    }
    /** No band - one solid pill
     * with the back arrow, the avatar with the name and its line, and the buttons; the messages seen around it. */
    private fun chatHeader()=LinearLayout(context).apply {
        val side=ipx(tg(44f))
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=side;setPadding(ipx(tg(2f)),0,ipx(tg(2f)),0)
        background=glassPill(side/2f)
        // The avatar's frame reaches past the pill and the header.
        clipChildren=false;clipToPadding=false
        addView(plain("back",context.getString(com.skammessenger.R.string.chats_back),onBack).apply {
            setPadding(ipx(tg(10f)),ipx(tg(10f)),ipx(tg(10f)),ipx(tg(10f))) },LayoutParams(side,side))
        // A tap on the avatar or the name opens the profile.
        val person=LinearLayout(context).apply {
            orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false;minimumHeight=side
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Color.argb(40,255,255,255)),null,
                GradientDrawable().apply { setColor(Color.WHITE);cornerRadius=side/2f })
            setPadding(ipx(tg(2f)),ipx(tg(3f)),ipx(tg(8f)),ipx(tg(3f)))
            isClickable=true;setOnClickListener { titleAction?.invoke() }
        }
        person.addView(avatar,LayoutParams(ipx(tg(38f)),ipx(tg(38f))))
        title.gravity=Gravity.START;subtitle.gravity=Gravity.START
        // A tap on the SKAM administration's chip says what it is; the name around it opens the profile.
        RoleChip.tappable(marks) { com.skammessenger.chats.AppNotice.show(context,com.skammessenger.R.string.chats_official) }
        val titleRow=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(title,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            addView(marks,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT)) }
        val names=LinearLayout(context).apply {
            orientation=VERTICAL;gravity=Gravity.CENTER_VERTICAL or Gravity.START;setPadding(ipx(tg(9f)),0,0,0)
            addView(titleRow);addView(subtitle)
            addOnLayoutChangeListener { _,l,_,r,_,ol,_,or_,_ -> if(r-l!=or_-ol)fitTitle() }
        }
        nameBox=names
        person.addView(names,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
        addView(person,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
        // A chat with «⋮» finds through
        // it (useMenu hides this one); a chat without a menu keeps its own search button.
        searchButton=plain("search",context.getString(com.skammessenger.R.string.chat_find)) { openSearch() }
        addView(searchButton,LayoutParams(ipx(tg(40f)),side))
        // The call screen opens as a circle out of this button (CallOrigin).
        if(onCall!=null)addView(plain("phone",context.getString(com.skammessenger.R.string.chats_call),onCall).apply { tag="call"
            setOnClickListener { CallOrigin.mark(this);onCall() } },LayoutParams(ipx(tg(40f)),side))
        menuButton=plain("menu-v",context.getString(com.skammessenger.R.string.chat_menu_more)) { menuAction?.invoke(menuButton) }.apply { visibility=View.GONE }
        addView(menuButton,LayoutParams(ipx(tg(40f)),side))
    }
    private var menuAction:((View)->Unit)?=null
    private lateinit var menuButton:ImageView
    /** «⋮» at the end; the name opens the profile (2026-10-27: the avatar stays at the start). */
    private lateinit var searchButton:ImageView
    fun useMenu(action:(View)->Unit) { menuAction=action;menuButton.visibility=View.VISIBLE;searchButton.visibility=View.GONE }
    /** «Поиск по сообщениям» from the chat's «⋮». */
    fun startSearch() { if(!searching())openSearch() }
    private fun composer()=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.BOTTOM;setPadding(ipx(8f),ipx(8f),ipx(8f),ipx(10f))
        // The banner and the field are one rounded block; its outline lights up with the focus.
        val block=LinearLayout(context).apply { orientation=VERTICAL
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=px(tg(21f));setStroke(hair(),sepStrong) } }
        val field=FrameLayout(context)
        // Telegram's field: its 18 sp words from 52 dp, its 24 dp icons in 48 dp at the start and 42 dp at the end.
        input.apply {
            isSaveEnabled=false;background=null;setPadding(ipx(tg(4f)),ipx(tg(10f)),ipx(tg(6f)),ipx(tg(10f)));minHeight=ipx(tg(44f));maxLines=6
            typeface=ui.bodyFont;textSize=sp(tg(18f));setTextColor(ui.ink);setHintTextColor(ui.muted)
            hint=context.getString(com.skammessenger.R.string.chats_message_hint)
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            // Enter is a new line. Never the keyboard's full-screen field (landscape, emulator 2026-11-04: the
            // chat went out of sight behind «Сообщение…» and «DONE»): the chat stays above the keyboard, as in WhatsApp.
            imeOptions=EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            // No more than one message may carry.
            filters=arrayOf(Utf8Limit(com.skammessenger.ratchet.DmChatContent.MAX_TEXT_BYTES) {
                com.skammessenger.chats.AppNotice.show(context,com.skammessenger.R.string.chats_text_limit) })
            setOnFocusChangeListener { _,focused -> (block.background as GradientDrawable).setStroke(hair(),if(focused)ui.accent else sepStrong)
                if(focused && emojiOpen())closeEmoji(keyboard=false) } // The keyboard comes instead of the panel.
            setOnClickListener { if(emojiOpen())closeEmoji(keyboard=true) }
            addTextChangedListener(object:TextWatcher {
                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int)=Unit
                override fun afterTextChanged(s:Editable?) { syncSend() }
            })
        }
        field.addView(input,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply { leftMargin=ipx(tg(48f));rightMargin=ipx(tg(SEND_ROOM+84f)) })
        // The attachments and the camera inside the field, at its end; the camera steps
        // aside while something is typed.
        fieldEnd.apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(fieldIcon("plus",context.getString(com.skammessenger.R.string.chats_attach),onAttach).apply {
                scaleType=ImageView.ScaleType.FIT_CENTER;setPadding(ipx(tg(7f)),ipx(tg(8f)),ipx(tg(7f)),ipx(tg(8f))) },LayoutParams(ipx(tg(42f)),ipx(tg(44f))))
            addView(cameraButton.apply { setImageDrawable(ui.icon("camera",ui.muted));scaleType=ImageView.ScaleType.FIT_CENTER
                setPadding(ipx(tg(7f)),ipx(tg(8f)),ipx(tg(7f)),ipx(tg(8f)));contentDescription=context.getString(com.skammessenger.R.string.chats_attach_camera)
                isClickable=true;isFocusable=true;setOnClickListener { onCamera() } },LayoutParams(ipx(tg(42f)),ipx(tg(44f)))) }
        field.addView(fieldEnd,FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,ipx(tg(44f)),Gravity.BOTTOM or Gravity.END).apply { rightMargin=ipx(tg(SEND_ROOM)) })
        // The emoji panel's switch at the field's start (tone: #emoji-btn first in the field), the keyboard's while it is open.
        emojiButton.apply { scaleType=ImageView.ScaleType.FIT_CENTER;setPadding(ipx(tg(10f)),ipx(tg(8f)),ipx(tg(10f)),ipx(tg(8f)));isClickable=true;isFocusable=true
            setOnClickListener { if(emojiOpen())closeEmoji(keyboard=true) else openEmoji() } }
        field.addView(emojiButton,FrameLayout.LayoutParams(ipx(tg(48f)),ipx(tg(44f)),Gravity.BOTTOM or Gravity.START))
        syncEmojiButton()
        block.addView(banner,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        block.addView(field,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        // The block takes the whole width and the round
        // send / voice button sits inside it at the end, as Telegram's.
        addView(block,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f))
        sendButton.apply {
            scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(tg(8f)),ipx(tg(8f)),ipx(tg(8f)),ipx(tg(8f)));isClickable=true;isFocusable=true
            setOnClickListener {
                val text=input.text?.toString()?.trim().orEmpty()
                if(text.isNotEmpty() || forwardPending) { onSend(text);input.setText("") } else onVoice()
            }
        }
        field.addView(sendButton,FrameLayout.LayoutParams(ipx(tg(40f)),ipx(tg(40f)),Gravity.BOTTOM or Gravity.END).apply {
            rightMargin=ipx(tg(2f));bottomMargin=ipx(tg(2f)) });sendButton.post { HitArea.expand(sendButton) }
        syncSend()
    }
    // The page's emoji panel (messages.js renderEmojiPanel, tone #emoji-panel): the sets as tabs, a tap puts the emoji where
    // the cursor is; it takes the keyboard's place and goes when the field is tapped.
    fun emojiOpen()=emojiPanel.visibility==View.VISIBLE
    private fun syncEmojiButton() {
        val open=emojiOpen()
        emojiButton.setImageDrawable(ui.icon(if(open)"type" else "smiley",ui.muted))
        emojiButton.contentDescription=context.getString(if(open)com.skammessenger.R.string.chats_emoji_keyboard else com.skammessenger.R.string.chats_emoji)
    }
    private fun openEmoji() {
        if(emojiOpen() || composerRow.visibility!=View.VISIBLE)return
        ChatInsets.hideKeyboard(this)
        ChatEmoji.tabs(context).let { tabs -> showEmojiTab(tabs.firstOrNull { it.id==ChatEmoji.last } ?: tabs[0]) }
        emojiPanel.visibility=View.VISIBLE;fitBottom();Motion.rise(emojiPanel,18f,200);syncEmojiButton()
    }
    /** The panel goes; [keyboard]: the field gets the keyboard back (the panel's own switch or a tap in the field). */
    fun closeEmoji(keyboard:Boolean=false) {
        if(!emojiOpen())return
        emojiPanel.animate().cancel();emojiPanel.visibility=View.GONE;fitBottom();syncEmojiButton()
        if(keyboard) { input.requestFocus()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(input,0) }
    }
    private fun showEmojiTab(tab:ChatEmoji.Tab) {
        ChatEmoji.last=tab.id
        emojiTabs.removeAllViews()
        for(t in ChatEmoji.tabs(context)) emojiTabs.addView(TextView(context).apply {
            text=context.getString(t.label);typeface=ui.titleFont;textSize=sp(13f);setPadding(ipx(14f),ipx(7f),ipx(14f),ipx(7f))
            val on=t.id==tab.id
            setTextColor(if(on)ui.ink else ui.muted)
            background=GradientDrawable().apply { setColor(if(on)ui.surface2 else Color.TRANSPARENT);cornerRadius=px(16f) }
            isClickable=true;isSelected=on;setOnClickListener { if(t.id!=ChatEmoji.last)showEmojiTab(t) }
        },LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { rightMargin=ipx(4f) })
        emojiGrid.columnWidth=ipx(if(tab.text)84f else 66f) // the emoji 1.5 times larger
        emojiGrid.adapter=object:BaseAdapter() {
            override fun getCount()=tab.items.size
            override fun getItem(position:Int)=tab.items[position]
            override fun getItemId(position:Int)=position.toLong()
            override fun getView(position:Int,convertView:View?,parent:ViewGroup?):View =
                ((convertView as? TextView) ?: TextView(context).apply { gravity=Gravity.CENTER;maxLines=1;setTextColor(ui.ink)
                    background=ui.pressable(12,Color.TRANSPARENT) }).apply {
                    text=tab.items[position]
                    minHeight=ipx(if(tab.text)44f else 62f)
                    if(tab.text) { textSize=sp(13f);typeface=ui.titleFont } else { textSize=sp(36f);typeface=ui.bodyFont } // Golos with Noto emoji (AppFonts).
                    setOnClickListener { insertEmoji(tab.items[position]) }
                }
        }
    }
    private fun insertEmoji(item:String) {
        val text=input.text ?: return
        val start=input.selectionStart.takeIf { it>=0 } ?: text.length;val end=input.selectionEnd.takeIf { it>=0 } ?: start
        text.replace(minOf(start,end),maxOf(start,end),item)
        input.setSelection(minOf(start,end)+item.length)
        ChatEmoji.used(context,item)
    }
    /** The mic while the field is empty (a tap records a voice message), send once something is typed. */
    private var typedShown:Boolean?=null
    /** Messages wait to be forwarded here (the banner over the field): send, not the mic, even with nothing typed. */
    var forwardPending=false
        set(value) { if(field!=value) { field=value;syncSend() } }
    private fun syncSend() {
        val typed=!input.text.isNullOrBlank() || forwardPending
        // The mic turning into send and back pops in (composer-action-in), not on the first draw.
        if(typedShown!=null && typedShown!=typed)Motion.swap(sendButton)
        typedShown=typed
        sendButton.setImageDrawable(ui.icon(if(typed)"send" else "mic",NativeChatListView.ACCENT_INK))
        sendButton.background=ui.accentFill(0f,oval=true)
        cameraButton.visibility=if(typed)View.GONE else View.VISIBLE
        // The words reach the «+» while the camera is aside.
        (input.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> val end=ipx(tg(SEND_ROOM+if(typed)42f else 84f))
            if(lp.rightMargin!=end) { lp.rightMargin=end;input.layoutParams=lp } }
        sendButton.contentDescription=context.getString(if(typed)com.skammessenger.R.string.chats_send else com.skammessenger.R.string.chats_voice)
        sendButton.isEnabled=true
    }

    fun setTitle(name:String,sub:String) { this.name=name;title.text=name;subtitle.text=sub;showMarks() }
    /** The header's line as shown now (a typing line included). */
    fun subtitleText():String=subtitle.text.toString()
    /** Only the line under the name (typing, the network, the members): the name and its chip stay (review 2026-10-21: the
     * chip was appended again each time the name was read back from the title). */
    fun setSubtitle(sub:String) { subtitle.text=sub }
    private var name="";private var admin=false
    /** Links without the internet: "wifi" / "bluetooth" while the contact's phone is reached directly, before the line under
     * the name. */
    private var linkIcon:String?=null
    /** How near the phone reached directly is, 1-4 bars (null: not heard, or not direct). */
    private var linkBars:Int?=null
    /** The administration's shield after the name ([marks]; none → hidden) and the link's mark before the line under it. */
    private fun showMarks() {
        val b=android.text.SpannableStringBuilder()
        if(admin)b.append(RoleChip.append("",context.getString(com.skammessenger.R.string.chats_admin_full),ui,::px))
        marks.text=b;marks.visibility=if(b.isEmpty())View.GONE else View.VISIBLE
        showLinkMark()
        describeLink();fitTitle()
    }
    /** The name's width: the room up to the search button left by the marks; a longer name runs by within it. */
    private fun fitTitle() {
        val box=nameBox ?: return
        val room=box.width-box.paddingLeft-box.paddingRight
        if(room<=0)return
        val marksWide=if(marks.visibility==View.VISIBLE) { marks.measure(View.MeasureSpec.UNSPECIFIED,View.MeasureSpec.UNSPECIFIED);marks.measuredWidth } else 0
        val cap=maxOf(0,room-marksWide)
        if(title.maxWidth!=cap)title.maxWidth=cap
    }
    /** The direct link's medium as a bare outline icon before the line under the name («Сквозное
     * шифрование», «печатает…»: it stays when that text changes), sized to that line; none → no icon. */
    private fun showLinkMark() {
        val icon=linkIcon?.let { ui.icon(it,ui.accent).mutate() }
        val side=(subtitle.textSize*1.15f).toInt();val bars=linkBars
        // Reached directly, the bars after the icon.
        val d:android.graphics.drawable.Drawable?=when {
            icon==null -> null
            bars==null -> icon.also { it.setBounds(0,0,side,side) }
            else -> LinkBadge(icon,bars,ui.accent,px(3f),px(2.2f)).also { it.setBounds(0,0,it.width(side),side) }
        }
        subtitle.setCompoundDrawablesRelative(d,null,null,null);subtitle.compoundDrawablePadding=if(d!=null)ipx(4f) else 0
    }
    /** The direct link's medium before the line under the name ([icon] null: none now); said to TalkBack with the name. */
    fun setLink(icon:String?,bars:Int?=null) {
        if(icon==linkIcon && bars==linkBars)return
        linkIcon=icon;linkBars=bars;showMarks()
    }
    /** TalkBack hears the name with the administration's word and the way it is reached (the marks are not read alone). */
    private fun describeLink() { val icon=linkIcon
        val parts=ArrayList<String>()
        if(admin)parts.add(context.getString(com.skammessenger.R.string.chats_admin_full))
        if(icon!=null)parts.add(context.getString(when(icon) { "wifi"->com.skammessenger.R.string.conn_direct_wifi
            "globe"->com.skammessenger.R.string.conn_internet_mark;else->com.skammessenger.R.string.conn_direct_bluetooth }))
        linkBars?.let { parts.add(context.getString(com.skammessenger.R.string.conn_signal,it)) }
        title.contentDescription=if(parts.isEmpty())null else (listOf(name)+parts).joinToString(", ") }
    /** The peer's frame around the header's avatar and «Администрация SKAM» beside the name (the page's chat header). */
    fun setFrame(frame:FrameSpec?,admin:Boolean,seed:Float) { avatar.setFrame(frame,seed);if(admin!=this.admin) { this.admin=admin;showMarks() } }
    /** The page's «Оформление чатов» on this chat: the own bubbles' colour (null: the theme's), the background and the
     * text size (0.7..2, the page's --text-scale). */
    fun setLook(bubble:Int?,background:android.graphics.drawable.Drawable?,textScale:Float,animated:View?=null) {
        bubbleOut=bubble ?: ui.theme.out;bubbleOutB=if(bubble==null)ui.theme.outB else null;scale=textScale.coerceIn(.7f,2f)
        // The header, the
        // field and the banner keep Telegram's sizes whatever this is; it sizes the messages only, as Telegram's does.
        showLinkMark();fitTitle()
        if(ground!=null) { ground.background=background;list.background=null } else list.background=background
        backdrop?.let { stage.removeView(it) };backdrop=animated
        if(animated!=null)stage.addView(animated,0,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
        look++;adapter.redraw()
    }
    /** A tap on the name (as on the avatar): the profile or the group's panel; null: nothing. */
    var titleAction:(()->Unit)?=null
    /** A tap on a message's fraud warning: the screen offers a report or «not fraud». */
    var warningAction:((ChatLine.Bubble)->Unit)?=null
    fun titleText():String=title.text?.toString().orEmpty()
    /** Shows what the next send is (a reply, an edit, a forward: [icon] "reply", "pencil", "forward"); [cancel] runs on the cross. */
    fun showBanner(heading:String,text:String,icon:String,cancel:()->Unit) {
        val was=banner.visibility==View.VISIBLE
        bannerIcon.setImageDrawable(ui.icon(icon,ui.accent))
        bannerTitle.text=heading;bannerText.text=text;bannerCancel=cancel;banner.visibility=View.VISIBLE
        if(!was)Motion.rise(banner,8f,180) // reply-in
    }
    fun hideBanner() { banner.visibility=View.GONE;bannerCancel={} }
    /** Puts [text] into the field (an edit) and the cursor at its end. */
    fun setInput(text:String) { input.setText(text);input.setSelection(input.text?.length ?: 0);input.requestFocus() }
    /** The chat's lines, oldest first; the list keeps to the newest unless the person scrolled up. */
    /** A message that comes while the chat is open rises in; the first lines, an older
     * page and a queued message becoming its sent self do not. A shorter rise,
     * almost no shrink, longer and gentler ([RISE_MS], [RISE_EASE]); the rows above make way at the same pace. */
    private val entering=HashSet<String>()
    private val rising=java.util.WeakHashMap<View,String>()
    /** The lines waiting while a deleted message dissolves (the newest that came meanwhile). */
    private var afterDissolve:List<ChatLine>?=null
    /** [quiet]: the chat's first read after it opened from its last look - what came meanwhile just stands there. */
    fun setLines(lines:List<ChatLine>,quiet:Boolean=false) {
        if(afterDissolve!=null) { afterDissolve=lines;return }
        if(quiet) { entering.clear();applyLines(lines,false,true);return }
        // A message deleted while the chat is open dissolves where it stands first (messages.js animateMessageDeletion, the
        // tone skin's tone-dissolve: to.96 and gone, 440 ms), then the others close the gap. A few at most; a cleared chat or a page change just redraws.
        val before=adapter.lines
        if(before.isNotEmpty() && Motion.enabled()) {
            val now=lines.mapTo(HashSet()) { it.key }
            val gone=before.withIndex().filter { (_,l) -> l is ChatLine.Bubble && l.key !in now && !l.key.startsWith("outbox:") }
            val rows=if(gone.size in 1..6)gone.mapNotNull { (at,l) -> rowAt(at)?.let { it to l.key } } else emptyList()
            if(rows.isNotEmpty()) {
                afterDissolve=lines
                val ease=android.view.animation.PathInterpolator(.32f,.72f,0f,1f)
                for((row,key) in rows) {
                    // Marked as moving: a row reused for another message meanwhile stands still at once (getView).
                    rising[row]=key;row.pivotX=row.width/2f;row.pivotY=row.height/2f
                    row.animate().cancel();row.animate().alpha(0f).scaleX(.96f).scaleY(.96f).setDuration(440).setInterpolator(ease).start()
                }
                list.postDelayed({
                    // No key is "\u0000": the row's next bind stands it up again, even for the same message back (review 2026-10-21).
                    for((row,_) in rows)rising[row]="\u0000"
                    val next=afterDissolve ?: return@postDelayed;afterDissolve=null;applyLines(next,true) },440)
                return
            }
        }
        applyLines(lines,false)
    }
    private fun applyLines(lines:List<ChatLine>,closing:Boolean,quiet:Boolean=false) {
        val before=adapter.lines
        if(!quiet && before.isNotEmpty() && Motion.enabled()) {
            val old=before.mapTo(HashSet()) { it.key }
            val fresh=lines.takeLast(4).filter { it is ChatLine.Bubble && it.key !in old }.map { it as ChatLine.Bubble }
            var replaced=before.count { it.key.startsWith("outbox:") } - lines.count { it.key.startsWith("outbox:") }
            for(b in fresh) { if(b.mine && replaced>0 && !b.key.startsWith("outbox:")) { replaced--;continue };entering.add(b.key) }
        }
        // New messages from others while the end is out of sight are counted on the round button.
        if(before.isNotEmpty() && toBottom.visibility==View.VISIBLE) {
            val old=before.mapTo(HashSet()) { it.key }
            val came=lines.count { it is ChatLine.Bubble && !it.mine && it.key !in old }
            if(came>0) { belowNew+=came;showBelow() }
        }
        // A new message pushes the ones above it up smoothly (messages.js), not in a jump; after a dissolve the gap closes so.
        // Only what changed is told to the list (the keys); the first lines, an older page and a quiet read just stand there.
        // A message of one's own just sent is always shown, wherever the chat was read.
        val oldKeys=if(before.isEmpty())emptySet() else before.mapTo(HashSet()) { it.key }
        val ownNew=lines.takeLast(4).any { it is ChatLine.Bubble && it.mine && it.key !in oldKeys && it.key.startsWith("outbox:") }
        val atEnd=before.isEmpty() || ownNew || atEnd() || android.os.SystemClock.uptimeMillis()<stickUntil
        val moving=!quiet && before.isNotEmpty() && Motion.enabled() && (entering.isNotEmpty() || closing)
        list.itemAnimator=if(moving)animator else null
        adapter.lines=lines
        if(before.isEmpty() || quiet || kotlin.math.abs(lines.size-before.size)>200)adapter.notifyDataSetChanged()
        else DiffUtil.calculateDiff(object:DiffUtil.Callback() {
            override fun getOldListSize()=before.size
            override fun getNewListSize()=lines.size
            override fun areItemsTheSame(o:Int,n:Int)=before[o].key==lines[n].key
            override fun areContentsTheSame(o:Int,n:Int)=before[o]==lines[n]
        },false).dispatchUpdatesTo(adapter)
        // A chat read at its end stays at its end (the list's transcript): the new message comes into sight - unless it
        // opens at its unread messages ([openAt]).
        if(!placeOpen() && atEnd && lines.isNotEmpty())showEnd()
        if(query.isNotEmpty())runSearch(keep=true)
        if(entering.isNotEmpty())list.postDelayed({ entering.clear() },500) // A row never drawn (scrolled away) does not rise later.
    }
    private fun ready(view:View) { view.animate().cancel();view.alpha=0f;view.translationY=px(14f);view.scaleX=.98f;view.scaleY=.98f }
    private fun enter(view:View,mine:Boolean) {
        view.pivotX=if(mine)view.width.toFloat() else 0f;view.pivotY=view.height.toFloat()
        view.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(RISE_MS).setInterpolator(RISE_EASE).start()
    }
    private companion object {
        const val RISE_MS=420L
        val RISE_EASE=android.view.animation.PathInterpolator(.25f,.8f,.25f,1f)
    }
    /** The row drawing [key] now, or null when it is off the screen. */
    fun rowFor(key:String):View? { val i=adapter.lines.indexOfFirst { it.key==key };if(i<0)return null;return rowAt(i) }
    private var lifted=0
    /** The lowest of the messages [keys] that
     * are on the screen goes up over [sheetTop] (the sheet's top on the screen) - room is made under the last message for it.
     * [lower] gives the room back. */
    fun liftOver(keys:Collection<String>,sheetTop:Int) {
        fun overlap():Int { val at=IntArray(2);var lowest=Int.MIN_VALUE
            for(k in keys)rowFor(k)?.let { it.getLocationOnScreen(at);lowest=maxOf(lowest,at[1]+it.height) }
            return if(lowest==Int.MIN_VALUE)0 else lowest-(sheetTop-ipx(8f)) }
        val over=overlap();if(over<=0)return
        lifted+=over
        fitRoom()
        list.viewTreeObserver.addOnGlobalLayoutListener(object:android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() { list.viewTreeObserver.removeOnGlobalLayoutListener(this)
                // At the end the list lays its last row against the new room by itself; elsewhere it is scrolled.
                val left=overlap();if(left>0)list.smoothScrollBy(0,left,null,if(Motion.enabled())240 else 0) }
        })
    }
    fun lower() { if(lifted==0)return;lifted=0;fitRoom() }
    /** Scrolls to the message [key] (a reply's original) when it is in the chat. */
    fun scrollTo(key:String) {
        val i=adapter.lines.indexOfFirst { it.key==key };if(i<0)return
        // Already whole between the header and the field: the chat stays where it is.
        val row=rowAt(i)
        if(row!=null && row.top>=list.paddingTop && row.bottom<=list.height-list.paddingBottom) { flash(row);return }
        slideTo(i,ipx(24f))
        // Once there, the message is lit.
        list.postDelayed({ adapter.lines.indexOfFirst { it.key==key }.takeIf { it>=0 }?.let { at -> rowAt(at)?.let(::flash) } },420)
    }
    /** The message itself - its bubble, not the row - lit softly in the theme's colour, half see-through: up and away over
     * 1.1 s on a sine. A bubble with no ground of its own (large emoji)
     * gets a rounded light of its size. */
    private fun flash(row:View) {
        if(!Motion.enabled())return
        val bubble=(row.tag as? BubbleHolder)?.bubble ?: return
        val shape=bubble.background as? BubbleDrawable
        val plain=if(shape==null)GradientDrawable().apply { cornerRadius=px(18f) } else null
        if(plain!=null)bubble.foreground=plain
        val peak=.38f;val tone=ui.accent
        android.animation.ValueAnimator.ofFloat(0f,1f).apply { duration=1100;interpolator=android.view.animation.LinearInterpolator()
            addUpdateListener { val a=(peak*kotlin.math.sin(Math.PI*(it.animatedValue as Float)).toFloat()*255).toInt()
                val c=Color.argb(a,Color.red(tone),Color.green(tone),Color.blue(tone))
                if(shape!=null) { shape.lit=c;shape.invalidateSelf() } else plain?.setColor(c) }
            addListener(object:android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a:android.animation.Animator) {
                if(shape!=null) { shape.lit=0;shape.invalidateSelf() }
                if(plain!=null && bubble.foreground===plain)bubble.foreground=null } })
            start() }
    }

    /** A voice message's bars (0..255 each), the played share in [color], the rest dimmed. */
    /** While [playing] it moves on by itself every frame from the
     * last place it was told (the place comes every 200 ms) and the played part is cut at its exact point, not bar by bar. */
    class WaveView(context:Context):View(context) {
        private var bars:List<Int> = emptyList();private var progress=0f;private var color=Color.WHITE
        private var playing=false;private var durationMs=0L;private var since=0L
        private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { strokeCap=android.graphics.Paint.Cap.ROUND }
        fun set(waveform:List<Int>?,progress:Float,color:Int,playing:Boolean=false,durationMs:Long=0L) {
            bars=waveform?.takeIf { it.isNotEmpty() } ?: List(32) { 60 };this.progress=progress;this.color=color
            this.playing=playing && durationMs>0;this.durationMs=durationMs;since=android.os.SystemClock.uptimeMillis();invalidate()
        }
        private fun drawBars(canvas:android.graphics.Canvas,tint:Int) {
            val n=bars.size;val step=width.toFloat()/n;paint.strokeWidth=maxOf(2f,step*.55f);paint.color=tint
            for((i,v) in bars.withIndex()) {
                val x=step*i+step/2f;val h=maxOf(paint.strokeWidth,height*(.15f+.85f*v/255f))
                canvas.drawLine(x,(height-h)/2f,x,(height+h)/2f,paint)
            }
        }
        override fun onDraw(canvas:android.graphics.Canvas) {
            if(bars.isEmpty() || width==0)return
            val shown=if(playing)(progress+(android.os.SystemClock.uptimeMillis()-since).toFloat()/durationMs).coerceIn(0f,1f) else progress.coerceIn(0f,1f)
            drawBars(canvas,Color.argb(110,Color.red(color),Color.green(color),Color.blue(color)))
            if(shown>0f) { canvas.save();canvas.clipRect(0f,0f,width*shown,height.toFloat());drawBars(canvas,color);canvas.restore() }
            if(playing && shown<1f)postInvalidateOnAnimation()
        }
    }
    /** A link's place in a message's text (drawn by its UnderlineSpan; the tap is read by the bubble's touch). */
    private class LinkSpan(val link:MessageText.Link)
    /** UI audit 2026-11-01: a run in the app's semibold Golos, not a faked bold (TypefaceSpan(Typeface) needs API 28; minSdk 24). */
    private class FontSpan(private val face:android.graphics.Typeface):android.text.style.MetricAffectingSpan() {
        override fun updateDrawState(paint:android.text.TextPaint) { paint.typeface=face }
        override fun updateMeasureState(paint:android.text.TextPaint) { paint.typeface=face }
    }
    private var madeCount=0;private var madeNanos=0L
    private inner class LineAdapter:RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var lines:List<ChatLine> = emptyList()
        val count get()=lines.size
        override fun getItemCount()=lines.size
        override fun getItemViewType(position:Int)=if(lines[position] is ChatLine.Day)0 else 1
        /** Every row drawn again where it is (the search's marks, the look, a photo come). */
        fun redraw() { if(lines.isNotEmpty())notifyItemRangeChanged(0,lines.size) }
        override fun onCreateViewHolder(parent:ViewGroup,viewType:Int):RecyclerView.ViewHolder {
            // The day in a small pill in the middle of the chat.
            val row=if(viewType==0)FrameLayout(context).apply { tag="day"
                setPadding(ipx(24f),ipx(12f),ipx(24f),ipx(6f))
                addView(TextView(context).apply { typeface=ui.bodyFont;textSize=sp(12.5f);setTextColor(ui.ink);gravity=Gravity.CENTER
                    setPadding(ipx(12f),ipx(5f),ipx(12f),ipx(5f));background=GradientDrawable().apply { setColor(Color.argb(210,30,30,33));cornerRadius=px(12f) } },
                    FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT,Gravity.CENTER_HORIZONTAL))
            } else if(!com.skammessenger.BuildConfig.QA_BUILD)BubbleHolder().root else {
                // QA only: how long the rows of a chat's first look take to make.
                val t0=System.nanoTime();val made=BubbleHolder().root;madeNanos+=System.nanoTime()-t0
                if(madeCount++==0)postOnAnimation { runCatching { android.util.Log.w("SKAM","timing: chat rows made "+madeCount+" in "+madeNanos/1_000_000+" ms") } }
                made }
            row.layoutParams=RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT)
            return object:RecyclerView.ViewHolder(row) {}
        }
        override fun onBindViewHolder(slot:RecyclerView.ViewHolder,position:Int) {
            val v=slot.itemView
            when(val line=lines[position]) {
                is ChatLine.Day -> ((v as FrameLayout).getChildAt(0) as TextView).apply { text=line.label;textSize=sp(12.5f)*scale }
                is ChatLine.Bubble -> {
                    (v.tag as BubbleHolder).bind(line)
                    if(entering.remove(line.key)) { rising[v]=line.key;ready(v);v.post { enter(v,line.mine) } }
                    // A row reused for another message while it was rising stands still at once.
                    else if(rising[v]!=null && rising[v]!=line.key) { rising.remove(v);v.animate().cancel();v.alpha=1f;v.translationY=0f;v.scaleX=1f;v.scaleY=1f }
                }
            }
        }
    }

    /** A bubble: 78 % wide at most, radius 10 on every corner and a tail on a series' first (WhatsApp's, 2026-11-01), the reply quote, the text, «изменено»,
     * the ticks of an own message and the reactions under it. */
    /** Redraws the bubbles whose photo has come. */
    fun refreshPhotos() { look++;adapter.redraw() }
    // The senders' blurred previews, drawn large (a few at a time; a bad one is remembered as none).
    private val previews=object:LinkedHashMap<String,android.graphics.Bitmap?>(16,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,android.graphics.Bitmap?>?)=size>24 }
    /** A photo's preview from its message, blurred: a tiny JPEG (at most 96 px a side, or it is not drawn) scaled down a
     * step and up again - a soft picture of the photo's colours. Main thread. */
    /** One photo of an album drawn as a single photo is: the photo, else its blurred preview, else its frost; on one not
     * here yet its download button (the clock once it has expired), pulsing while it comes. Main thread. */
    private fun drawCell(c:ChatLine.AlbumCell,image:ImageView,badge:ImageView) {
        val still=photoOf(c.id)
        val shown=(image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if(still!=null) { if(shown!==still)image.setImageBitmap(still) }
        else {
            val soft=c.thumb?.let { preview(c.id,it) }
            if(soft!=null) { if(shown!==soft)image.setImageBitmap(soft) }
            else if(image.drawable !is FrostDrawable || image.tag!=c.id)image.setImageDrawable(FrostDrawable(c.id.hashCode(),ui.surface2,ui.accent,ui.muted))
        }
        image.tag=c.id
        val state=if(still==null)photoState(c.id) else 0
        badge.visibility=if(state==0)View.GONE else View.VISIBLE
        if(state!=0) { badge.setImageDrawable(ui.icon(if(state==PHOTO_GONE)"clock" else "download",Color.WHITE));val p=ipx(8f);badge.setPadding(p,p,p,p) }
        if(state==PHOTO_LOADING) { if(badge.animation==null)badge.startAnimation(android.view.animation.AlphaAnimation(1f,.35f).apply {
                duration=550;repeatMode=android.view.animation.Animation.REVERSE;repeatCount=android.view.animation.Animation.INFINITE }) }
        else if(badge.animation!=null)badge.clearAnimation()
        image.contentDescription=context.getString(if(state==PHOTO_DOWNLOAD)com.skammessenger.R.string.chats_download else com.skammessenger.R.string.chats_photo)
    }
    private fun preview(id:String,thumb:String):android.graphics.Bitmap? {
        if(previews.containsKey(id))return previews[id]
        val made=runCatching {
            val bytes=android.util.Base64.decode(thumb,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
            android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            require(bytes.size<=2048 && bounds.outWidth in 1..96 && bounds.outHeight in 1..96)
            val src=android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@runCatching null
            val small=android.graphics.Bitmap.createScaledBitmap(src,maxOf(4,src.width/2),maxOf(4,src.height/2),true)
            if(small!==src)src.recycle()
            // At most 240 px a side drawn (review: a sender's 96 px preview kept large would hold megabytes).
            val grow=(240f/maxOf(small.width,small.height)).coerceIn(1f,10f)
            android.graphics.Bitmap.createScaledBitmap(small,Math.round(small.width*grow),Math.round(small.height*grow),true).also { if(it!==small)small.recycle() }
        }.getOrNull()
        previews[id]=made
        return made
    }
    /** The chat goes: its previews' pixels are cleared with its photos'. Main thread. */
    fun clearPreviews() {
        for(b in previews.values)b?.let { if(!it.isRecycled) { if(it.isMutable)it.eraseColor(0);it.recycle() } }
        previews.clear()
    }
    /** A bubble's column: the time and ticks sit on the text's last line when it leaves
     * room, otherwise on a line of their own at the bubble's right. Measured as usual first; then, when the text stands right
     * above the time, the time moves up onto its last line (the bubble widening as far as the text may). */
    private inner class BubbleBox(context:Context,private val text:TextView,private val meta:TextView):LinearLayout(context) {
        /** The reply quote: measured to its words, then as wide as the bubble (WhatsApp's block). */
        var quote:View?=null
        /** A call card's row and its second line («Tap to call back», the length): the time sits at the row's right instead. */
        var card:View?=null
        var cardSub:View?=null
        /** What a grenade did to this bubble (QA): its holes, burnt edges and dying embers; null: whole. */
        var damage:NadeWreck.Damage?=null
        /** The time on a line of its own under the body (large emoji), never beside its last line. */
        var stacked=false
        override fun draw(canvas:android.graphics.Canvas) {
            val d=damage
            if(d==null || width==0) { super.draw(canvas);return }
            val sc=canvas.saveLayer(0f,0f,width.toFloat(),height.toFloat(),null)
            super.draw(canvas)
            val box=android.graphics.RectF(0f,0f,width.toFloat(),height.toFloat())
            canvas.drawBitmap(d.char,null,box,ChatNades.ATOP)
            d.ember?.let { e -> val age=System.currentTimeMillis()-d.born
                if(age>5000)d.ember=null else { ChatNades.EMBER.alpha=((1-age/5000f)*255).toInt();canvas.drawBitmap(e,null,box,ChatNades.EMBER);postInvalidateOnAnimation() } }
            canvas.drawBitmap(d.mask,null,box,ChatNades.DSTIN)
            canvas.restoreToCount(sc)
        }
        override fun onMeasure(widthSpec:Int,heightSpec:Int) {
            measureBody(widthSpec,heightSpec)
            val q=quote ?: return;if(q.visibility!=View.VISIBLE)return
            val qlp=q.layoutParams as? LayoutParams ?: return
            val w=measuredWidth-paddingLeft-paddingRight-qlp.leftMargin-qlp.rightMargin
            if(q.measuredWidth<w)q.measure(MeasureSpec.makeMeasureSpec(w,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(q.measuredHeight,MeasureSpec.EXACTLY))
        }
        private fun measureBody(widthSpec:Int,heightSpec:Int) {
            val lp=meta.layoutParams as? LayoutParams
            lp?.topMargin=0
            super.onMeasure(widthSpec,heightSpec)
            if(lp==null || meta.visibility!=View.VISIBLE || stacked)return
            var above:View?=null
            for(i in indexOfChild(meta)-1 downTo 0) { val v=getChildAt(i);if(v.visibility!=View.GONE) { above=v;break } }
            val metaWidth=kotlin.math.ceil(meta.paint.measureText(meta.text,0,meta.text.length).toDouble()).toInt()+meta.paddingLeft+meta.paddingRight
            val specRoom=if(MeasureSpec.getMode(widthSpec)==MeasureSpec.UNSPECIFIED)Int.MAX_VALUE else MeasureSpec.getSize(widthSpec)-paddingLeft-paddingRight
            val row=card;val sub=cardSub
            val need:Int
            if(row!=null && above===row && sub!=null && sub.visibility==View.VISIBLE) {
                // The time at the row's right, its foot on
                // the row's - level with «Tap to call back», a touch lower; the bubble widens past that line instead.
                val column=sub.parent as? View ?: return
                need=(row.layoutParams as LayoutParams).leftMargin+row.measuredWidth-column.measuredWidth+sub.measuredWidth+ipx(12f)+metaWidth
                if(need>specRoom)return
            } else {
                if(above!==text)return
                val layout=text.layout ?: return
                val last=layout.lineCount-1
                if(last<0 || layout.getParagraphDirection(last)==android.text.Layout.DIR_RIGHT_TO_LEFT)return
                val lastEnd=text.paddingLeft+kotlin.math.ceil(layout.getLineRight(last).toDouble()).toInt()
                need=lastEnd+ipx(8f)+metaWidth
                if(need>minOf(specRoom,if(text.maxWidth>0)text.maxWidth else Int.MAX_VALUE))return
            }
            lp.topMargin=-meta.measuredHeight
            val content=measuredWidth-paddingLeft-paddingRight
            super.onMeasure(if(need>content)MeasureSpec.makeMeasureSpec(need+paddingLeft+paddingRight,MeasureSpec.EXACTLY) else widthSpec,heightSpec)
        }
    }
    private inner class BubbleHolder {
        // A row
        // makes its author, words, quote, time and reactions at once; a photo's, a file's or call's and an invitation's parts,
        // the fraud warning and the forward buttons the first time it shows a message that has them.
        inner class PhotoPart {
            /** The photo's corners: the bubble's small radius less its 3 px edge inside a bubble; a little rounder standing on its own over its caption. */
            var radius=px(8f)
            val photo=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_CROP;setBackgroundColor(ui.surface2);visibility=View.GONE
                clipToOutline=true;outlineProvider=object:android.view.ViewOutlineProvider() {
                    override fun getOutline(view:View,outline:android.graphics.Outline) { outline.setRoundRect(0,0,view.width,view.height,radius) } } }
            // A photo fills its bubble to a 3 px edge, as Telegram's; a photo
            // without a caption wears its ticks on itself, in a dark pill.
            val meta=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(11.5f);setTextColor(Color.WHITE);visibility=View.GONE
                setPadding(ipx(7f),ipx(2f),ipx(7f),ipx(2f));background=GradientDrawable().apply { setColor(Color.argb(140,0,0,0));cornerRadius=px(10f) } }
            // On a photo not here yet, a round download button (an expired one: the clock); it pulses while
            // the photo comes. The tap itself is the photo's (onPhoto).
            val badge=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_INSIDE;visibility=View.GONE
                setPadding(ipx(13f),ipx(13f),ipx(13f),ipx(13f));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.argb(120,0,0,0)) } }
            var frostFor:String?=null
            val album=AlbumGrid(context).apply { visibility=View.GONE }
            val box=FrameLayout(context).apply { visibility=View.GONE
                addView(photo,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
                addView(album,FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
                addView(badge,FrameLayout.LayoutParams(ipx(50f),ipx(50f),Gravity.CENTER))
                addView(meta,FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT,Gravity.BOTTOM or Gravity.END).apply { setMargins(ipx(6f),ipx(6f),ipx(6f),ipx(6f)) }) }
            init {
                photo.setOnClickListener { line?.let(onPhoto) }
                photo.setOnLongClickListener { line?.let(onLongPress);true }
                album.gap=ipx(2f);album.draw={ c,image,badge -> drawCell(c,image,badge) }
                album.tap={ l,id -> onAlbumPhoto(l,id) };album.hold={ l -> onLongPress(l) }
            }
        }
        /** A file's, a voice message's or a call's card: its round icon, title, waveform and second line. */
        inner class AttachPart {
            val icon=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ipx(10f),ipx(10f),ipx(10f),ipx(10f)) }
            val title=TextView(context).apply { typeface=ui.titleFont;textSize=sp(15f);setTextColor(ui.ink);maxLines=1;ellipsize=TextUtils.TruncateAt.MIDDLE }
            val wave=WaveView(context)
            val sub=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(12.5f);setTextColor(ui.muted);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
            val box=LinearLayout(context).apply {
                orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE
                addView(icon,LayoutParams(ipx(42f),ipx(42f)).apply { rightMargin=ipx(10f) })
                addView(LinearLayout(context).apply { orientation=VERTICAL
                    addView(title,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
                    addView(wave,LayoutParams(ipx(150f),ipx(26f)))
                    addView(sub,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT)) },
                    LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            }
            init {
                box.setOnClickListener { line?.let(onAttachment) }
                box.setOnLongClickListener { line?.let(onLongPress);true }
            }
        }
        /** A group invitation's second line, note and button. */
        inner class InvitePart {
            val sub=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(13.5f);setTextColor(ui.muted);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
            val note=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(13.5f);setTextColor(ui.muted);setPadding(0,ipx(6f),0,0) }
            val button=TextView(context).apply {
                typeface=ui.titleFont;textSize=sp(15f);gravity=Gravity.CENTER;setPadding(ipx(18f),ipx(9f),ipx(18f),ipx(9f));isClickable=true
                background=GradientDrawable().apply { cornerRadius=px(18f) } }
            init { button.setOnClickListener { line?.takeIf { it.invite?.busy==false }?.let(onInvite) } }
        }
        private var photoPart:PhotoPart?=null
        private var attachPart:AttachPart?=null
        private var invitePart:InvitePart?=null
        private var warningView:TextView?=null
        private var forwardViews:Pair<ImageView,ImageView>?=null
        private val photos:PhotoPart get()=photoPart ?: PhotoPart().also { photoPart=it;place(it.box,LayoutParams(0,0).apply { bottomMargin=ipx(6f) }) }
        private val attaches:AttachPart get()=attachPart ?: AttachPart().also {
            attachPart=it;place(it.box,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { bottomMargin=ipx(4f) }) }
        private val invites:InvitePart get()=invitePart ?: InvitePart().also { p -> invitePart=p
            place(p.sub,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            place(p.note,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            place(p.button,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { topMargin=ipx(8f) }) }
        // The warning over a message that looks like fraud, in the danger colour on its own tint.
        private val warning:TextView get()=warningView ?: TextView(context).apply { typeface=ui.bodyFont;textSize=sp(13.5f);setTextColor(ui.danger)
            setLineSpacing(0f,1.12f);setPadding(ipx(9f),ipx(6f),ipx(9f),ipx(6f));isClickable=true
            background=GradientDrawable().apply { setColor((ui.danger and 0xffffff) or 0x24000000);cornerRadius=px(10f) }
            setOnClickListener { line?.let { l -> warningAction?.invoke(l) } }
        }.also { warningView=it;place(it,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { bottomMargin=ipx(6f) }) }
        // A photo, file or voice message has a round forward button on its inner side.
        private val forwards:Pair<ImageView,ImageView> get()=forwardViews ?: (forwardButton() to forwardButton()).also { f -> forwardViews=f
            root.addView(f.first,0,LayoutParams(ipx(34f),ipx(34f)).apply { rightMargin=ipx(8f) })
            root.addView(f.second,LayoutParams(ipx(34f),ipx(34f)).apply { leftMargin=ipx(8f) }) }
        /** [v] into the bubble at its place among the parts made so far: author, warning, «переслано», photo, card, quote,
         * words, invitation, time. */
        private fun place(v:View,lp:LayoutParams) {
            val order=listOf<View?>(author,warningView,forwarded,photoPart?.box,attachPart?.box,quote,text,invitePart?.sub,invitePart?.note,
                invitePart?.button,meta)
            val rank=order.indexOf(v);var at=0
            for(i in 0 until bubble.childCount)if(order.indexOf(bubble.getChildAt(i)) in 0 until rank)at=i+1
            bubble.addView(v,at,lp)
        }
        val author=TextView(context).apply { typeface=ui.titleFont;textSize=sp(13f);setTextColor(ui.accent);maxLines=1;ellipsize=TextUtils.TruncateAt.END }
        // The forward arrow before «Переслано», softer than the text, the author's name in bold.
        val forwarded=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(13f);maxLines=1;ellipsize=TextUtils.TruncateAt.END
            setTextColor(Color.argb(200,Color.red(ui.ink),Color.green(ui.ink),Color.blue(ui.ink)));compoundDrawablePadding=ipx(4f);gravity=Gravity.CENTER_VERTICAL }
        val quote=TextView(context).apply {
            typeface=ui.bodyFont;textSize=sp(13.5f);setTextColor(ui.muted);maxLines=2;ellipsize=TextUtils.TruncateAt.END
            setPadding(ipx(12f),ipx(6f),ipx(12f),ipx(6f))
        }
        val text=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(16.5f);setTextColor(ui.ink);setLineSpacing(0f,1.2f);setTextIsSelectable(false) }
        val meta=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(12f);setTextColor(ui.accent);gravity=Gravity.END }
        val reactions=TextView(context).apply { typeface=ui.bodyFont;textSize=sp(14f);setPadding(ipx(8f),ipx(2f),ipx(8f),ipx(2f))
            background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=px(12f) } }
        val bubble=BubbleBox(context,text,meta).apply {
            quote=this@BubbleHolder.quote
            orientation=VERTICAL;setPadding(ipx(11f),ipx(7f),ipx(11f),ipx(7f))
            addView(author,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { bottomMargin=ipx(2f) })
            addView(forwarded,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { bottomMargin=ipx(4f) })
            addView(quote,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { bottomMargin=ipx(6f) })
            // WRAP_CONTENT, not the default MATCH_PARENT: with
            // a wrapping child shown too (the author), a vertical LinearLayout takes its width from the wrapping children only and
            // then squeezes a MATCH_PARENT text into it at the height of its first, wider measure.
            addView(text,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            addView(meta,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT))
        }
        // Both children WRAP_CONTENT: a MATCH_PARENT bubble in a wrapping column took the reaction chip's width (Fold5 photo
        // 2026-10-19: «Ку ку» one letter a line once a reaction came).
        val column=LinearLayout(context).apply { orientation=VERTICAL
            addView(bubble,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            addView(reactions,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT).apply { topMargin=-ipx(6f) }) }
        private fun forwardButton()=ImageView(context).apply { setImageDrawable(ui.icon("forward",ui.ink));scaleType=ImageView.ScaleType.CENTER_INSIDE
            setPadding(ipx(8f),ipx(8f),ipx(8f),ipx(8f));visibility=View.GONE
            background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.argb(150,30,30,33)) }
            contentDescription=context.getString(com.skammessenger.R.string.chats_forward);isClickable=true;isFocusable=true
            setOnClickListener { line?.let(onForward) } }
        val root=LinearLayout(context).apply { orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;clipChildren=false;clipToPadding=false
            addView(column,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
            tag=this@BubbleHolder }
        var line:ChatLine.Bubble?=null
        private var pressedLink:LinkSpan?=null
        private var downAt=0f to 0f
        private val linkLongPress=Runnable { if(pressedLink!=null) { pressedLink=null;line?.let(onLongPress) } }
        private fun linkAt(e:android.view.MotionEvent):LinkSpan? {
            val spanned=text.text as? android.text.Spanned ?: return null
            val layout=text.layout ?: return null
            val x=e.x-text.totalPaddingLeft+text.scrollX;val y=e.y-text.totalPaddingTop+text.scrollY
            val lineAt=layout.getLineForVertical(y.toInt())
            if(x<layout.getLineLeft(lineAt) || x>layout.getLineRight(lineAt))return null
            val offset=layout.getOffsetForHorizontal(lineAt,x)
            return spanned.getSpans(offset,offset,LinkSpan::class.java).firstOrNull()
        }
        init {
            text.setOnTouchListener { _,e ->
                when(e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { pressedLink=linkAt(e);downAt=e.x to e.y
                        // A long press on a link picks the message, as on the page (messages.js lets .msg-link start it).
                        if(pressedLink!=null)text.postDelayed(linkLongPress,android.view.ViewConfiguration.getLongPressTimeout().toLong());pressedLink!=null }
                    android.view.MotionEvent.ACTION_MOVE -> { val slop=android.view.ViewConfiguration.get(context).scaledTouchSlop
                        if(pressedLink!=null && Math.hypot((e.x-downAt.first).toDouble(),(e.y-downAt.second).toDouble())>slop) { text.removeCallbacks(linkLongPress);pressedLink=null }
                        pressedLink!=null }
                    android.view.MotionEvent.ACTION_UP -> { text.removeCallbacks(linkLongPress);val l=pressedLink;pressedLink=null
                        if(l!=null && linkAt(e)===l)line?.let { onLink(it,l.link) };l!=null }
                    android.view.MotionEvent.ACTION_CANCEL -> { text.removeCallbacks(linkLongPress);val l=pressedLink;pressedLink=null;l!=null }
                    else -> pressedLink!=null
                }
            }
            // A tap opens the message's menu, a long press picks it (copy or forward several). The photo's,
            // the card's, the invitation's and the warning's own taps are set where those parts are made.
            author.setOnClickListener { line?.let(onAuthor) }
            author.setOnLongClickListener { line?.let(onLongPress);true }
            quote.setOnClickListener { val l=line;if(l?.replyTo!=null && !l.selected)scrollTo(l.replyTo) else l?.let(onTap) }
            quote.setOnLongClickListener { line?.let(onLongPress);true }
            for(v in listOf<View>(root,bubble)) {
                v.setOnClickListener { line?.let(onTap) }
                v.setOnLongClickListener { line?.let(onLongPress);true }
            }
        }
        private var boundLook=-1;private var boundWidth=0
        fun bind(b:ChatLine.Bubble) {
            // The same line again draws the same: kept. Not a photo's (its loading, its expiry and its frost live outside the
            // line) nor while grenades may mark it.
            val screenW=resources.displayMetrics.widthPixels
            if(b==line && boundLook==look && boundWidth==screenW && b.photoId==null && b.album==null && !ChatNades.on)return
            boundLook=look;boundWidth=screenW
            line=b
            bubble.damage=if(ChatNades.on)ChatNades.damage(b.key) else null
            // None beside a voice message (it is forwarded from its menu).
            val forwardable=!b.deleted && b.call==null && (b.photoId!=null || (b.attachment!=null && b.attachment.kind!="voice"))
            if(forwardable)forwards.let { (start,end) -> start.visibility=if(b.mine)View.VISIBLE else View.GONE;end.visibility=if(b.mine)View.GONE else View.VISIBLE }
            else forwardViews?.let { (start,end) -> start.visibility=View.GONE;end.visibility=View.GONE }
            val maxWidth=(resources.displayMetrics.widthPixels*.78f).toInt()
            text.maxWidth=maxWidth-ipx(28f);quote.maxWidth=maxWidth-ipx(28f)
            root.gravity=if(b.mine)Gravity.END else Gravity.START
            (column.layoutParams as? LayoutParams)?.gravity=if(b.mine)Gravity.END else Gravity.START
            column.gravity=if(b.mine)Gravity.END else Gravity.START
            root.setPadding(ipx(12f),if(b.seriesStart)ipx(8f) else ipx(2f),ipx(12f),if(b.reactions.isNotEmpty())ipx(12f) else 0)
            // One small radius on every corner; the tail marks a series' first bubble.
            val big=px(10f);val small=px(10f)
            // Corners: top-left, top-right, bottom-right, bottom-left (pairs of radii).
            val tl:Float;val tr:Float;val br:Float;val bl:Float
            if(b.mine) { tl=big;bl=big;tr=if(b.seriesStart)big else small;br=if(b.seriesEnd)big else small }
            else { tr=big;br=big;tl=if(b.seriesStart)big else small;bl=if(b.seriesEnd)big else small }
            // A message naming this account is tinted (tone .msg.mentions-me: 18 % of the accent into the incoming bubble).
            val mentionsMe=!b.mine && !b.deleted && b.mentionsMe
            val fill=if(b.mine)bubbleOut else if(mentionsMe)androidx.core.graphics.ColorUtils.blendARGB(bubbleIn,ui.accent,.18f) else bubbleIn
            author.visibility=if(b.author==null)View.GONE else View.VISIBLE;author.text=b.author.orEmpty()
            // Each sender in a group has a colour of its own, as in Telegram (UI audit 2026-10-31: everyone was the same green).
            b.author?.let { author.setTextColor(AUTHOR_COLORS[Math.floorMod(it.hashCode(),AUTHOR_COLORS.size)]) }
            author.isClickable=b.authorAccount!=null
            author.contentDescription=b.author?.let { context.getString(com.skammessenger.R.string.chats_open_profile,it) }
            if(b.warning==null || b.deleted || b.mine)warningView?.visibility=View.GONE
            else { val w=warning;w.visibility=View.VISIBLE;w.text="⚠ "+b.warning;w.maxWidth=maxWidth-ipx(28f) }
            forwarded.visibility=if(b.forwarded==null || b.deleted)View.GONE else View.VISIBLE
            forwarded.text=b.forwarded?.let { label -> val name=b.forwardedName;val at=if(name.isNullOrEmpty())-1 else label.lastIndexOf(name)
                if(at<0)label else android.text.SpannableString(label).apply { setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),at,at+name!!.length,0) } } ?: ""
            if(b.forwarded!=null && forwarded.compoundDrawablesRelative[0]==null) { val s=ipx(14f)
                forwarded.setCompoundDrawablesRelative(ui.icon("forward",forwarded.currentTextColor).mutate().apply { setBounds(0,0,s,s) },null,null,null) }
            forwarded.maxWidth=maxWidth-ipx(28f)
            val cells=b.album?.takeIf { it.size>=2 }
            if(b.photoId!=null && cells!=null) { val p=photos
                val w=ipx(240f)
                (p.box.layoutParams as LayoutParams).apply { width=w;height=AlbumGrid.heightFor(cells.size,w,ipx(2f)) }
                p.box.visibility=View.VISIBLE;p.photo.visibility=View.GONE;p.photo.setImageBitmap(null);p.frostFor=null
                p.badge.visibility=View.GONE;p.badge.clearAnimation()
                p.album.visibility=View.VISIBLE;p.album.bind(b,cells)
            } else if(b.photoId!=null) { val p=photos;val photo=p.photo;val badge=p.badge
                p.album.visibility=View.GONE;p.album.clear()
                // The frame keeps the photo's proportions (its sent size), at most 240 wide and 320 high, before it comes.
                val w=ipx(240f);val ratio=if(b.photoWidth>0 && b.photoHeight>0)b.photoHeight.toFloat()/b.photoWidth else .75f
                val h=minOf(ipx(320f),(w*ratio).toInt()).coerceAtLeast(ipx(80f))
                (p.box.layoutParams as LayoutParams).apply { width=w;height=h };photo.visibility=View.VISIBLE;p.box.visibility=View.VISIBLE
                val moving=if(b.gif)gifOf(b.photoId) else null
                val still=if(moving==null)photoOf(b.photoId) else null
                if(moving!=null) { if(photo.drawable!==moving) { photo.setImageDrawable(moving);(moving as? android.graphics.drawable.Animatable)?.start() } }
                else if(still!=null) photo.setImageBitmap(still)
                // Not here yet: the sender's blurred preview, or else its frost - never a grey block.
                else {
                    val soft=b.photoThumb?.let { preview(b.photoId,it) }
                    if(soft!=null) { if((photo.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap!==soft) { p.frostFor=b.photoId;photo.setImageBitmap(soft) } }
                    else if(p.frostFor!=b.photoId || photo.drawable !is FrostDrawable) { p.frostFor=b.photoId
                        photo.setImageDrawable(FrostDrawable(b.photoId.hashCode(),ui.surface2,ui.accent,ui.muted)) }
                }
                val state=if(moving==null && still==null)photoState(b.photoId) else 0
                badge.visibility=if(state==0)View.GONE else View.VISIBLE
                if(state!=0)badge.setImageDrawable(ui.icon(if(state==PHOTO_GONE)"clock" else "download",Color.WHITE))
                if(state==PHOTO_LOADING) { if(badge.animation==null)badge.startAnimation(android.view.animation.AlphaAnimation(1f,.35f).apply {
                        duration=550;repeatMode=android.view.animation.Animation.REVERSE;repeatCount=android.view.animation.Animation.INFINITE }) }
                else if(badge.animation!=null)badge.clearAnimation()
                photo.contentDescription=if(state==PHOTO_DOWNLOAD)context.getString(com.skammessenger.R.string.chats_download) else null
            } else photoPart?.let { p -> p.photo.visibility=View.GONE;p.box.visibility=View.GONE;p.photo.setImageBitmap(null);p.frostFor=null
                p.album.visibility=View.GONE;p.album.clear();p.badge.visibility=View.GONE;p.badge.clearAnimation() }
            val a=b.attachment
            if(a!=null) { val p=attaches;val attachIcon=p.icon;val attachTitle=p.title
                p.box.visibility=View.VISIBLE
                val voice=a.kind=="voice"
                // A file not on this phone shows «download»; tapped, a ring round the button fills as it
                // really comes (no numbers); once here, a check.
                attachIcon.setImageDrawable(ui.icon(if(voice) { if(a.upload)"send" else if(a.download && !a.playing)"download" else if(a.playing)"pause" else "play" }
                    else if(a.download)"download" else "check",NativeChatListView.ACCENT_INK))
                attachIcon.background=ui.accentFill(0f,oval=true)
                attachIcon.foreground=if(a.upload)(attachIcon.foreground as? SpinRingDrawable ?: SpinRingDrawable(NativeChatListView.ACCENT_INK,px(2.5f)))
                    else if(!voice && a.load>=0f)RingDrawable(a.load,NativeChatListView.ACCENT_INK,px(2.5f)) else null
                // A file or voice being fetched pulses until it is here.
                if(a.busy) { if(attachIcon.animation==null)attachIcon.startAnimation(android.view.animation.AlphaAnimation(1f,.35f).apply {
                        duration=550;repeatMode=android.view.animation.Animation.REVERSE;repeatCount=android.view.animation.Animation.INFINITE }) }
                else if(attachIcon.animation!=null) { attachIcon.clearAnimation() }
                attachIcon.alpha=1f
                attachTitle.visibility=if(voice)View.GONE else View.VISIBLE;attachTitle.text=a.title
                attachTitle.maxWidth=maxWidth-ipx(90f)
                p.wave.visibility=if(voice)View.VISIBLE else View.GONE;p.wave.set(a.waveform,a.progress,if(b.mine)Color.WHITE else ui.accent,a.playing,a.durationMs)
                p.sub.text=a.sub
                p.box.contentDescription=(if(a.download && !a.playing && a.load<0f)context.getString(com.skammessenger.R.string.chats_download)+", " else "")+
                    (if(voice)context.getString(com.skammessenger.R.string.chats_voice_message) else a.title)+", "+a.sub
                if(voice && !b.mine)onVoiceShown(b)
            } else if(b.call!=null) {
                // The call's icon in a round tile, what happened and how long below it.
                val c=b.call;val p=attaches
                p.box.visibility=View.VISIBLE
                p.icon.setImageDrawable(ui.icon(c.icon,if(c.missed)ui.danger else if(b.mine)Color.WHITE else ui.accent))
                p.icon.background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.argb(if(b.mine)46 else 30,255,255,255)) }
                p.icon.alpha=1f
                p.title.visibility=View.VISIBLE;p.title.text=c.title;p.title.maxWidth=maxWidth-ipx(90f)
                p.wave.visibility=View.GONE;p.sub.text=c.sub
                p.box.contentDescription=c.title+", "+c.sub
            } else attachPart?.let { it.box.visibility=View.GONE;it.icon.foreground=null }
            // A call card's time sits in its row (BubbleBox), so the row keeps no room under it; a file's too.
            val timeInRow=b.call!=null || a?.kind=="file" || a?.kind=="voice" // a voice message's too
            if(b.call!=null)attachPart?.icon?.foreground=null
            bubble.card=if(timeInRow)attachPart?.box else null;bubble.cardSub=attachPart?.sub
            attachPart?.box?.let { (it.layoutParams as LayoutParams).bottomMargin=if(timeInRow)0 else ipx(4f) }
            quote.visibility=if(b.replyQuote.isNullOrEmpty())View.GONE else View.VISIBLE
            // A darker block across the bubble with a bar down its left edge, the author
            // in the bar's colour (the accent for this account, a person's own colour for the others).
            val quoteInk=if(b.replyAuthor==null || b.replyAuthor==context.getString(com.skammessenger.R.string.chats_you))ui.accent
                else AUTHOR_COLORS[Math.floorMod(b.replyAuthor.hashCode(),AUTHOR_COLORS.size)]
            quote.background=QuoteDrawable(Color.argb(if(b.mine)58 else 46,0,0,0),quoteInk,px(7f),px(4f))
            quote.text=if(b.replyAuthor.isNullOrEmpty())b.replyQuote.orEmpty() else android.text.SpannableStringBuilder().apply {
                append(b.replyAuthor,android.text.style.ForegroundColorSpan(quoteInk),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(FontSpan(ui.titleFont),0,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("\n");append(b.replyQuote.orEmpty()) }
            quote.maxLines=if(b.replyAuthor.isNullOrEmpty())2 else 3
            // Telegram's at 100 % - the words 16, the quote, the author and «переслано» 14, the time 12.
            text.textSize=sp(tg(16f))*scale;quote.textSize=sp(tg(14f))*scale;meta.textSize=sp(tg(12f))*scale
            // The text size is the whole chat's - the call and file cards («Вызов отменён», the voice length),
            // the author, «переслано», invitations and reactions too (only the words and the time grew).
            author.textSize=sp(tg(14f))*scale;forwarded.textSize=sp(tg(14f))*scale
            attachPart?.let { it.title.textSize=sp(15f)*scale;it.sub.textSize=sp(12.5f)*scale }
            reactions.textSize=sp(14f)*scale;photoPart?.let { it.meta.textSize=sp(11.5f)*scale }
            // The links underlined in the text's own colour (tone a.msg-link), a tap on one is the link's, elsewhere the bubble's.
            val links=if(b.deleted || b.invite!=null)emptyList() else MessageText.links(b.text)
            // Emoji in a text twice the letters' size (alone they are larger still, below).
            // Review 2026-11-10: a message of thousands of emoji stalled the chat (a span each, each measured on every pass) - past
            // 64 of them they stay the text's own size.
            val emojis=if(b.deleted || b.invite!=null || MessageText.standaloneEmojiCount(b.text)>0)emptyList() else MessageText.emojiRanges(b.text).let { if(it.size>64)emptyList() else it }
            text.text=if(b.deleted)context.getString(com.skammessenger.R.string.chats_deleted)
                else if(b.mentionSpans.isEmpty() && links.isEmpty() && emojis.isEmpty())b.text else android.text.SpannableString(b.text).apply {
                    for(r in emojis) if(r.first>=0 && r.last<length)setSpan(BigEmojiSpan(2f),r.first,r.last+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    for((start,end,me) in b.mentionSpans) if(start>=0 && end<=length && start<end) {
                        setSpan(android.text.style.ForegroundColorSpan(if(b.mine)Color.WHITE else ui.accent),start,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(FontSpan(ui.titleFont),start,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if(me)setSpan(android.text.style.BackgroundColorSpan(SkamTheme.alpha(ui.accent,60/255f)),start,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    for(l in links) if(l.start>=0 && l.end<=length && l.start<l.end) {
                        setSpan(LinkSpan(l),l.start,l.end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(android.text.style.UnderlineSpan(),l.start,l.end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } }
            if(query.isNotEmpty() && !b.deleted) { text.text=marked(text.text);quote.text=marked(quote.text);attachPart?.title?.let { it.text=marked(it.text) } }
            // A photo's frame shown (one photo or an album); a row that never showed one has none.
            val photoMode=photoPart?.box?.visibility==View.VISIBLE
            // A photo without a caption has no empty text line under it (2026-10-27: the Play screenshot showed a band there).
            text.visibility=if(b.call!=null || ((a!=null || photoMode) && text.text.isNullOrEmpty()))View.GONE else View.VISIBLE
            text.setTextColor(if(b.deleted)ui.muted else if(b.mine)Color.WHITE else ui.ink)
            // One to three emoji alone: large, without the bubble, on both sides (tone .msg.msg-emoji, UI audit S3-15).
            val emoji=!b.deleted && a==null && b.call==null && photoPart?.photo?.visibility!=View.VISIBLE && b.replyQuote.isNullOrEmpty() && b.invite==null &&
                b.forwarded==null && query.isEmpty() && MessageText.standaloneEmojiCount(b.text)>0
            // The time under large emoji, not beside them (they stood its width away from the edge).
            bubble.stacked=emoji
            if(emoji) { bubble.background=null;bubble.setPadding(ipx(2f),ipx(2f),ipx(2f),ipx(2f));text.textSize=sp(80f)*scale;text.setLineSpacing(0f,1f) // twice
                // The emoji font's own advance leaves a wide gap between two large ones (emulator 2026-11-09): drawn closer.
                text.letterSpacing=-0.15f
                text.setTextColor(ui.ink) }
            else { val call=b.call!=null // a call card: one row, a little closer to its edges
                text.letterSpacing=0f
                // A voice message or a file 7 a side, a text 9, a little less above and below.
                val card=b.attachment!=null
                bubble.setPadding(ipx(if(card)7f else 9f),ipx(if(call || card)6f else 7f),ipx(if(card)7f else 9f),ipx(if(call || card)6f else 8f));text.setLineSpacing(0f,1.2f) }
            // A photo bubble: a 3 px edge; its caption, author and ticks keep their own room inside.
            val captioned=photoMode && !text.text.isNullOrEmpty()
            // A photo with words stands on its own over
            // the frame, rounded; the frame, right under it, holds only the words (direct chats, groups and channels alike).
            val apart=captioned
            val photoIn=photoMode && !apart
            photoPart?.let { p -> val box=p.box
                if(apart && box.parent===bubble) { val lp=box.layoutParams;bubble.removeView(box);column.addView(box,0,lp) }
                // Back into the bubble at its own place (after «переслано»; index 2 put it before since the warning came).
                else if(!apart && box.parent===column) { val lp=box.layoutParams as LayoutParams;column.removeView(box);place(box,lp) }
                p.radius=if(apart)px(12f) else px(8f);p.photo.invalidateOutline();p.album.radius=p.radius;p.album.invalidateOutline() }
            val inner=if(photoIn)ipx(8f) else 0
            if(photoIn)bubble.setPadding(ipx(2f),ipx(2f),ipx(2f),ipx(2f))
            // The first bubble of a series has a tail at its top outer
            // corner; every bubble keeps the tail's room on that side, so a series stands in one line.
            if(!emoji) { val tail=ipx(7f)
                if(b.mine)bubble.setPadding(bubble.paddingLeft,bubble.paddingTop,bubble.paddingRight+tail,bubble.paddingBottom)
                else bubble.setPadding(bubble.paddingLeft+tail,bubble.paddingTop,bubble.paddingRight,bubble.paddingBottom)
                // Under a photo standing apart the frame has no tail (the photo heads the message).
                photoPart?.let { (it.box.layoutParams as LayoutParams).apply { leftMargin=if(apart && !b.mine)tail else 0;rightMargin=if(apart && b.mine)tail else 0 } }
                bubble.background=BubbleDrawable(fill,floatArrayOf(tl,tr,br,bl),b.mine,b.seriesStart && !apart,tail.toFloat(),
                    if(b.mine)bubbleOutB else if(mentionsMe)null else bubbleInB) }
            for(v in listOf<View>(author,forwarded,quote))v.setPadding(if(v===quote)ipx(14f)+inner else inner,v.paddingTop,if(v===quote)ipx(10f)+inner else inner,v.paddingBottom)
            meta.setPadding(inner,0,inner,0)
            // Large emoji drawn closer (letterSpacing) start a little left of the view: room on both sides so no edge is cut.
            val side=if(emoji)(text.textSize*0.08f).toInt() else inner
            text.setPadding(side,if(captioned && photoIn)ipx(2f) else 0,side,if(captioned && photoIn)ipx(6f) else 0)
            photoPart?.let { (it.box.layoutParams as LayoutParams).bottomMargin=if(apart)ipx(3f) else 0 }
            (author.layoutParams as LayoutParams).topMargin=if(photoIn)ipx(5f) else 0
            // The time in the message itself («изменено 16:23 ✓✓»); only the ticks take the state's colour.
            val metaText=android.text.SpannableStringBuilder().apply {
                if(b.edited && !b.deleted)append(context.getString(com.skammessenger.R.string.chats_edited))
                if(b.time.isNotEmpty()) { if(isNotEmpty())append("  ");append(b.time) }
                if(b.mine && b.ticks!=null) { if(isNotEmpty())append("  ");val from=length
                    append(when(b.ticks) { "sent" -> "✓";"refused" -> "!";"pending" -> "🕓";else -> "✓✓" })
                    val tick=when(b.ticks) { "read" -> ui.accent;"refused" -> ui.danger;else -> null }
                    if(tick!=null)setSpan(android.text.style.ForegroundColorSpan(tick),from,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if(length-from==2 && b.ticks!="pending")setSpan(DoubleTick(tick),from,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            }
            meta.text=metaText;meta.visibility=if(metaText.isEmpty() || (photoMode && !captioned))View.GONE else View.VISIBLE
            photoPart?.meta?.let { it.text=metaText;it.visibility=if(photoMode && !captioned && metaText.isNotEmpty())View.VISIBLE else View.GONE }
            if(captioned && photoIn && meta.visibility==View.VISIBLE)meta.setPadding(inner,0,inner,ipx(5f))
            meta.setTextColor(if(emoji)ui.muted else Color.argb(170,255,255,255))
            val card=b.invite
            if(card!=null) { val p=invites
                p.sub.visibility=View.VISIBLE;p.sub.text=card.sub
                p.note.visibility=if(card.note==null)View.GONE else View.VISIBLE;p.note.text=card.note.orEmpty();p.note.maxWidth=maxWidth-ipx(28f)
                p.button.visibility=if(card.button==null)View.GONE else View.VISIBLE;p.button.text=card.button.orEmpty()
                p.button.alpha=if(card.busy).6f else 1f
                (p.button.background as GradientDrawable).setColor(ui.accent);p.button.setTextColor(NativeChatListView.ACCENT_INK)
                p.sub.textSize=sp(13.5f)*scale;p.note.textSize=sp(13.5f)*scale;p.button.textSize=sp(15f)*scale
            } else invitePart?.let { it.sub.visibility=View.GONE;it.note.visibility=View.GONE;it.button.visibility=View.GONE }
            text.typeface=if(card!=null)ui.titleFont else ui.bodyFont
            reactions.text=b.reactions;reactions.visibility=if(b.reactions.isEmpty())View.GONE else View.VISIBLE
            // A soft rounded tint in the accent, inset from the screen's edges, no outline; the found message the same, fainter.
            // A picked message is the accent's tint over the whole row, edge to edge and
            // over its bubble; the found one a fainter tint behind it.
            root.foreground=if(b.selected)android.graphics.drawable.ColorDrawable(SkamTheme.alpha(ui.accent,.22f)) else null
            root.setBackgroundColor(if(b.key==found && !b.selected)SkamTheme.alpha(ui.accent,.12f) else Color.TRANSPARENT)
            bubble.contentDescription=(if(b.selected)context.getString(com.skammessenger.R.string.chats_selected)+". " else "")+(if(b.mine)context.getString(com.skammessenger.R.string.chats_you)+": " else "")+text.text+", "+b.time
        }
    }
}

/** A bubble's shape: the rounded body kept [tail] px off its outer
 * side ([right] for own messages), and on the first bubble of a series ([withTail]) a tail out of its top outer corner. */
/** A reply quote's block (WhatsApp's): a darker fill with rounded corners and a coloured bar down its left
 * edge. No padding of its own (the quote's padding stays the view's). */
private class QuoteDrawable(fill:Int,bar:Int,private val radius:Float,private val barWidth:Float):android.graphics.drawable.Drawable() {
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=fill }
    private val barPaint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=bar }
    private val box=android.graphics.RectF()
    private val clip=android.graphics.Path()
    override fun draw(canvas:android.graphics.Canvas) {
        box.set(bounds);clip.reset();clip.addRoundRect(box,radius,radius,android.graphics.Path.Direction.CW)
        val saved=canvas.save();canvas.clipPath(clip);canvas.drawRect(box,paint);canvas.drawRect(box.left,box.top,box.left+barWidth,box.bottom,barPaint);canvas.restoreToCount(saved)
    }
    override fun setAlpha(alpha:Int) { paint.alpha=alpha;barPaint.alpha=alpha }
    override fun setColorFilter(filter:android.graphics.ColorFilter?) { paint.colorFilter=filter;barPaint.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
/** The composer's limit: at most [max] bytes of UTF-8 in all (a message's own, DmChatContent.MAX_TEXT_BYTES); whatever
 * would pass it is cut at a whole character, and [cut] says so. */
private class Utf8Limit(private val max:Int,private val cut:()->Unit):android.text.InputFilter {
    private fun size(cp:Int)=if(cp<0x80)1 else if(cp<0x800)2 else if(cp<0x10000)3 else 4
    private fun bytes(cs:CharSequence,from:Int,to:Int):Int { var n=0;var i=from
        while(i<to) { val cp=Character.codePointAt(cs,i);n+=size(cp);i+=Character.charCount(cp) };return n }
    override fun filter(source:CharSequence,start:Int,end:Int,dest:android.text.Spanned,dstart:Int,dend:Int):CharSequence? {
        val room=max-bytes(dest,0,dstart)-bytes(dest,dend,dest.length)
        if(bytes(source,start,end)<=room)return null
        cut()
        var used=0;var i=start
        while(i<end) { val cp=Character.codePointAt(source,i);val n=size(cp);if(used+n>room)break;used+=n;i+=Character.charCount(cp) }
        return source.subSequence(start,i)
    }
}
/** An emoji in a text, [scale] times the letters. Its centre half-way between where a larger letter
 * would sit (on the baseline, high above the words) and the words' own centre; the line
 * takes only the room its picture really fills, not the emoji font's spacing (the bubble was far taller than it). */
private class BigEmojiSpan(private val scale:Float):android.text.style.ReplacementSpan() {
    private val bounds=android.graphics.Rect()
    private fun big(p:android.graphics.Paint)=android.text.TextPaint(p).apply { textSize=p.textSize*scale }
    /** How far below the baseline the emoji is drawn (px). */
    private fun drop(p:android.graphics.Paint):Float { val fm=p.fontMetrics;return -(fm.ascent+fm.descent)/2f*(scale-1f)/2f }
    override fun getSize(p:android.graphics.Paint,t:CharSequence?,start:Int,end:Int,fm:android.graphics.Paint.FontMetricsInt?):Int {
        val bp=big(p);val text=t?.subSequence(start,end)?.toString().orEmpty()
        if(fm!=null) {
            p.getFontMetricsInt(fm)
            bp.getTextBounds(text,0,text.length,bounds)
            val d=drop(p)
            val top=kotlin.math.floor(bounds.top+d).toInt();val bottom=kotlin.math.ceil(bounds.bottom+d).toInt()
            if(top<fm.ascent) { fm.ascent=top;fm.top=minOf(fm.top,top) }
            if(bottom>fm.descent) { fm.descent=bottom;fm.bottom=maxOf(fm.bottom,bottom) }
        }
        return kotlin.math.ceil(bp.measureText(text).toDouble()).toInt()
    }
    override fun draw(canvas:android.graphics.Canvas,t:CharSequence?,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,p:android.graphics.Paint) {
        val text=t?.subSequence(start,end)?.toString() ?: return
        canvas.drawText(text,x,y+drop(p),big(p))
    }
}
/** A file's download: a faint full ring round its button and an arc over it, as far as it has come. */
/** A ring with a quarter of it turning: drawn again while shown. */
private class SpinRingDrawable(ink:Int,private val width:Float):android.graphics.drawable.Drawable() {
    private val track=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style=android.graphics.Paint.Style.STROKE;strokeWidth=width
        color=ink;alpha=70 }
    private val arc=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style=android.graphics.Paint.Style.STROKE;strokeWidth=width
        color=ink;strokeCap=android.graphics.Paint.Cap.ROUND }
    private val box=android.graphics.RectF()
    override fun draw(canvas:android.graphics.Canvas) {
        val inset=width*1.6f
        box.set(bounds.left+inset,bounds.top+inset,bounds.right-inset,bounds.bottom-inset)
        canvas.drawOval(box,track)
        canvas.drawArc(box,(android.os.SystemClock.uptimeMillis()%1100)/1100f*360f-90f,90f,false,arc)
        invalidateSelf()
    }
    override fun setAlpha(alpha:Int) { arc.alpha=alpha }
    override fun setColorFilter(filter:android.graphics.ColorFilter?) { track.colorFilter=filter;arc.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
private class RingDrawable(private val share:Float,ink:Int,private val width:Float):android.graphics.drawable.Drawable() {
    private val track=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style=android.graphics.Paint.Style.STROKE;strokeWidth=width
        color=ink;alpha=70 }
    private val arc=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style=android.graphics.Paint.Style.STROKE;strokeWidth=width
        color=ink;strokeCap=android.graphics.Paint.Cap.ROUND }
    private val box=android.graphics.RectF()
    override fun draw(canvas:android.graphics.Canvas) {
        val inset=width*1.6f
        box.set(bounds.left+inset,bounds.top+inset,bounds.right-inset,bounds.bottom-inset)
        canvas.drawOval(box,track)
        if(share>0f)canvas.drawArc(box,-90f,360f*share.coerceAtMost(1f),false,arc)
    }
    override fun setAlpha(alpha:Int) { arc.alpha=alpha }
    override fun setColorFilter(filter:android.graphics.ColorFilter?) { track.colorFilter=filter;arc.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
private class BubbleDrawable(color:Int,private val radii:FloatArray,private val right:Boolean,private val withTail:Boolean,private val tail:Float,
                             /** The second shade of a theme's bubble: a soft fade across it (null: one colour). */
                             private val color2:Int?=null):
    android.graphics.drawable.Drawable() {
    private val fill=color
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.color=color }
    private val path=android.graphics.Path()
    override fun onBoundsChange(bounds:android.graphics.Rect) {
        super.onBoundsChange(bounds);path.reset()
        val body=android.graphics.RectF(bounds.left+(if(right)0f else tail),bounds.top.toFloat(),bounds.right-(if(right)tail else 0f),bounds.bottom.toFloat())
        paint.shader=if(color2!=null && !bounds.isEmpty)android.graphics.LinearGradient(body.left,body.top,body.right,body.bottom,fill,color2,
            android.graphics.Shader.TileMode.CLAMP) else null
        var tl=radii[0];var tr=radii[1];val br=radii[2];val bl=radii[3]
        if(withTail) { if(right)tr=0f else tl=0f }
        path.addRoundRect(body,floatArrayOf(tl,tl,tr,tr,br,br,bl,bl),android.graphics.Path.Direction.CW)
        if(withTail) {
            val h=minOf(tail*1.7f,body.height()/2f)
            if(right) { path.moveTo(body.right-1f,body.top);path.lineTo(body.right+tail,body.top)
                path.quadTo(body.right+tail*.2f,body.top+h*.3f,body.right-1f,body.top+h) }
            // Drawn the
            // body's way round (clockwise), so where the tail overlaps the body the two add up - the other way they cancelled
            // and left a 1 px gap down the join.
            else { path.moveTo(body.left+1f,body.top+h)
                path.quadTo(body.left-tail*.2f,body.top+h*.3f,body.left-tail,body.top);path.lineTo(body.left+1f,body.top) }
            path.close()
        }
    }
    /** A light over the bubble in its own shape (a message gone to, NativeChatView.flash); 0: none. */
    var lit=0
    private val litPaint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas:android.graphics.Canvas) {
        canvas.drawPath(path,paint)
        if(android.graphics.Color.alpha(lit)>0) { litPaint.color=lit;canvas.drawPath(path,litPaint) }
    }
    override fun setAlpha(alpha:Int) { paint.alpha=alpha }
    override fun setColorFilter(filter:android.graphics.ColorFilter?) { paint.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
/** An album's photos in rows of one to four, as Telegram's;
 * each photo is drawn as a single photo is (the photo, else its blurred preview, else its frost, with the download button)
 * and a tap opens it full screen. Main thread. */
internal class AlbumGrid(context:Context):ViewGroup(context) {
    companion object {
        /** How many photos stand in each row, top to bottom (an album holds 2..10). */
        fun rows(n:Int):IntArray = when(n) { 2 -> intArrayOf(2);3 -> intArrayOf(1,2);4 -> intArrayOf(2,2);5 -> intArrayOf(2,3)
            6 -> intArrayOf(3,3);7 -> intArrayOf(1,3,3);8 -> intArrayOf(2,3,3);9 -> intArrayOf(3,3,3);else -> intArrayOf(2,4,4) }
        /** A row's height: one photo is wide and low, two or more are square. */
        private fun rowHeight(k:Int,w:Int,gap:Int)=if(k<=1)(w*.62f).toInt() else (w-gap*(k-1))/k
        fun heightFor(n:Int,w:Int,gap:Int):Int { val r=rows(n);return r.sumOf { rowHeight(it,w,gap) }+gap*(r.size-1) }
    }
    /** Drawn by the chat: the photo of an id (loaded or null), its blurred preview, its frost, its state (NativeChatView.PHOTO_*). */
    lateinit var draw:(cell:ChatLine.AlbumCell,image:ImageView,badge:ImageView)->Unit
    lateinit var tap:(ChatLine.Bubble,String)->Unit
    lateinit var hold:(ChatLine.Bubble)->Unit
    var gap=2
    var radius=0f
    private var line:ChatLine.Bubble?=null
    private var cells:List<ChatLine.AlbumCell> = emptyList()
    private val images=ArrayList<ImageView>();private val badges=ArrayList<ImageView>()
    init {
        clipToOutline=true
        outlineProvider=object:android.view.ViewOutlineProvider() {
            override fun getOutline(view:View,outline:android.graphics.Outline) { outline.setRoundRect(0,0,view.width,view.height,radius) } }
    }
    fun bind(b:ChatLine.Bubble,album:List<ChatLine.AlbumCell>) {
        line=b;cells=album
        while(images.size<album.size) {
            val n=images.size
            val image=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_CROP
                setOnClickListener { val l=line;val c=cells.getOrNull(n);if(l!=null && c!=null)tap(l,c.id) }
                setOnLongClickListener { line?.let(hold);true } }
            val badge=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_INSIDE;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.argb(120,0,0,0)) } }
            images.add(image);badges.add(badge);addView(image);addView(badge)
        }
        for(i in images.indices) {
            val on=i<album.size
            images[i].visibility=if(on)View.VISIBLE else View.GONE
            if(on)draw(album[i],images[i],badges[i]) else { images[i].setImageDrawable(null);badges[i].visibility=View.GONE }
        }
        requestLayout()
    }
    fun clear() { line=null;cells=emptyList();for(i in images.indices) { images[i].setImageDrawable(null);badges[i].visibility=View.GONE } }
    override fun onMeasure(widthSpec:Int,heightSpec:Int) {
        val w=MeasureSpec.getSize(widthSpec);val h=MeasureSpec.getSize(heightSpec)
        setMeasuredDimension(w,h)
        val badgeSide=minOf(w/5,(36*resources.displayMetrics.density).toInt())
        for(b in badges)b.measure(MeasureSpec.makeMeasureSpec(badgeSide,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(badgeSide,MeasureSpec.EXACTLY))
        place { i,l,t,r,bottom -> images[i].measure(MeasureSpec.makeMeasureSpec(r-l,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(bottom-t,MeasureSpec.EXACTLY)) }
    }
    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
        place { i,left,top,right,bottom ->
            images[i].layout(left,top,right,bottom)
            val badge=badges[i];val bw=badge.measuredWidth;val cx=(left+right)/2;val cy=(top+bottom)/2
            badge.layout(cx-bw/2,cy-bw/2,cx-bw/2+bw,cy-bw/2+bw)
        }
    }
    /** Each shown photo's place: rows of [rows], the last photo of a row taking what rounding left. */
    private fun place(at:(Int,Int,Int,Int,Int)->Unit) {
        val n=cells.size;if(n<2)return
        val w=measuredWidth;var top=0;var index=0
        for(k in rows(n)) {
            val rh=rowHeight(k,w,gap)
            val cw=(w-gap*(k-1))/k
            for(c in 0 until k) {
                if(index>=n || index>=images.size)return
                val left=c*(cw+gap);val right=if(c==k-1)w else left+cw
                at(index,left,top,right,top+rh);index++
            }
            top+=rh+gap
        }
    }
}
/** A photo not here yet: soft blurred patches of the theme's colours on its
 * frame, the same for the same photo ([seed]), until the photo itself (or its own blurred preview) comes. */
private class FrostDrawable(seed:Int,private val base:Int,private val tint:Int,private val light:Int):android.graphics.drawable.Drawable() {
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val spots=java.util.Random(seed.toLong()).let { r -> List(4) { i -> floatArrayOf(r.nextFloat(),r.nextFloat(),.45f+r.nextFloat()*.35f,i.toFloat()) } }
    private val shaders=ArrayList<android.graphics.Shader>()
    override fun onBoundsChange(bounds:android.graphics.Rect) {
        super.onBoundsChange(bounds);shaders.clear()
        if(bounds.isEmpty)return
        val side=maxOf(bounds.width(),bounds.height()).toFloat()
        for(s in spots) {
            val color=if(s[3].toInt()%2==0)tint else light
            shaders.add(android.graphics.RadialGradient(bounds.left+s[0]*bounds.width(),bounds.top+s[1]*bounds.height(),s[2]*side,
                SkamTheme.alpha(color,.55f),Color.TRANSPARENT,android.graphics.Shader.TileMode.CLAMP))
        }
    }
    override fun draw(canvas:android.graphics.Canvas) {
        paint.shader=null;paint.color=base;canvas.drawRect(bounds,paint)
        for(sh in shaders) { paint.shader=sh;canvas.drawRect(bounds,paint) }
    }
    override fun setAlpha(alpha:Int) { paint.alpha=alpha }
    override fun setColorFilter(filter:android.graphics.ColorFilter?) { paint.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.OPAQUE
}

/** «✓✓» with the two ticks closer together and the second a little lower than the first. [color]: the state's
 * colour (read: the accent). Android draws a replacement before it applies a ForegroundColorSpan, so the span's colour never
 * reached these ticks and «прочитано» looked like «доставлено» from 4.11 on (S23 + Fold5 2026-11-19); the colour is set here. */
private class DoubleTick(private val color:Int?):android.text.style.ReplacementSpan() {
    private val STEP=.55f  // the second tick starts this far into the first one's width
    private val DOWN=.1f   // and this much of the text size lower
    override fun getSize(paint:android.graphics.Paint,text:CharSequence?,start:Int,end:Int,fm:android.graphics.Paint.FontMetricsInt?):Int {
        if(fm!=null)paint.getFontMetricsInt(fm)
        return Math.ceil((paint.measureText("✓")*(1f+STEP)).toDouble()).toInt()
    }
    override fun draw(canvas:android.graphics.Canvas,text:CharSequence?,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,paint:android.graphics.Paint) {
        val w=paint.measureText("✓");val before=paint.color
        if(color!=null)paint.color=color
        canvas.drawText("✓",x,y.toFloat(),paint)
        canvas.drawText("✓",x+w*STEP,y+paint.textSize*DOWN,paint)
        paint.color=before
    }
}
