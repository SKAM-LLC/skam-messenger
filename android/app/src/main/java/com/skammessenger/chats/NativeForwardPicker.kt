package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** «Переслать сообщение» natively (Kotlin port; the page's openForwardModal): the chats a message may go
 * to, newest first, with a search over their names once there are more than six; a tap picks one ([pick] gets its index),
 * [pick] (-1) for «Отмена» or Back. The page forwards. A sheet from the bottom, most of the screen high. Main thread. */
internal object NativeForwardPicker {
    data class Target(val key:String,val title:String,val group:Boolean)
    class Words(val title:String,val search:String,val empty:String,val group:String,val cancel:String)

    /** [photo] starts a photo read for a row and says whether it took it (false: too many in flight now - asked again later). */
    fun show(activity:Activity,words:Words,targets:List<Target>,photo:(Target,(Bitmap?)->Unit)->Boolean,pick:(Int)->Unit):Dialog {
        val ui=WalletUi(activity)
        val d=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        var answered=false
        fun answer(i:Int) { if(answered)return;answered=true;pick(i) }
        val photos=HashMap<String,Bitmap?>()
        var shown=targets.indices.toList()
        val avatarSide=ui.dp(44)
        val adapter=object:BaseAdapter() {
            override fun getCount()=shown.size
            override fun getItem(position:Int)=targets[shown[position]]
            override fun getItemId(position:Int)=shown[position].toLong()
            override fun getView(position:Int,convertView:View?,parent:ViewGroup):View {
                val t=targets[shown[position]]
                val row=(convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                    orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=ui.dp(60);setPadding(ui.dp(4),ui.dp(6),ui.dp(4),ui.dp(6))
                    addView(ChatAvatarView(activity,ui.titleFont),LinearLayout.LayoutParams(avatarSide,avatarSide))
                    addView(TextView(activity).apply { textSize=16f;setTextColor(ui.ink);typeface=ui.bodyFont;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
                        setPadding(ui.dp(14),0,ui.dp(8),0) },LinearLayout.LayoutParams(0,-2,1f))
                    addView(TextView(activity).apply { textSize=13f;setTextColor(ui.muted);typeface=ui.bodyFont })
                }
                val avatar=row.getChildAt(0) as ChatAvatarView
                if(!photos.containsKey(t.key) && photo(t) { b -> if(b!=null && !answered) { photos[t.key]=b;notifyDataSetChanged() } })photos[t.key]=null
                avatar.set(t.title.take(1).uppercase(),AvatarTone.colors(t.key.substringAfter(':')),photos[t.key])
                (row.getChildAt(1) as TextView).text=t.title
                (row.getChildAt(2) as TextView).text=if(t.group)words.group else ""
                return row
            }
        }
        val empty=ui.text(words.empty,15f,secondary=true).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(24),0,ui.dp(24));visibility=View.GONE }
        val list=ListView(activity).apply {
            divider=null;dividerHeight=0;selector=ColorDrawable(Color.TRANSPARENT);isVerticalScrollBarEnabled=false;this.adapter=adapter
            setOnItemClickListener { _,_,position,_ -> val i=shown.getOrNull(position) ?: return@setOnItemClickListener;d.dismiss();answer(i) }
        }
        val sheet=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(18),ui.dp(20),ui.dp(12));background=ui.card(24,ui.surface)
            addView(ui.text(words.title,20f,bold=true).apply { maxLines=2;setPadding(0,0,0,ui.dp(8)) })
            if(targets.size>6)addView(EditText(activity).apply {
                ui.styleInput(this);hint=words.search;isSingleLine=true;isSaveEnabled=false
                addTextChangedListener(object:TextWatcher {
                    override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int)=Unit
                    override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int)=Unit
                    override fun afterTextChanged(s:Editable?) {
                        val needle=s?.toString()?.trim()?.lowercase().orEmpty()
                        shown=targets.indices.filter { needle.isEmpty() || targets[it].title.lowercase().contains(needle) }
                        empty.visibility=if(shown.isEmpty())View.VISIBLE else View.GONE;adapter.notifyDataSetChanged()
                    }
                })
            },LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(6) })
            addView(empty)
            addView(list,LinearLayout.LayoutParams(-1,0,1f))
            addView(ui.button(words.cancel) { d.dismiss() },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        }
        SheetLook.apply(sheet,ui);d.setContentView(sheet)
        d.setOnDismissListener { answer(-1) }
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,(activity.resources.displayMetrics.heightPixels*.78f).toInt())
            com.skammessenger.ScreenCapturePolicy.follow(activity,this);setWindowAnimations(R.style.SkamSheetWindow)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        d.show();Motion.sheetUp(sheet,d)
        return d
    }
}
