package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** A short page sheet natively (Kotlin port, 2026-10-25): a title, a line under it and its choices, the last a plain
 * dismiss - «X не отвечает» after an unanswered call, «Фото профиля» (gallery or camera). A sheet from the bottom. Main thread. */
internal object NativeChoiceSheet {
    fun show(activity:Activity,title:String,text:String?,choices:List<Pair<String,()->Unit>>,dismiss:String):Dialog {
        val ui=WalletUi(activity)
        val d=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val sheet=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(18),ui.dp(20),ui.dp(16));background=ui.card(24,ui.surface)
            // A two-line title keeps its lines together (UI audit 2026-10-31: body spacing made a gap between them).
            addView(ui.text(title,20f,bold=true).apply { maxLines=2;setLineSpacing(0f,1.08f) })
            text?.let { addView(ui.text(it,15f,secondary=true).apply { setPadding(0,ui.dp(6),0,0) }) }
            val gap=LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) }
            for((label,run) in choices)addView(ui.button(label) { d.dismiss();run() },LinearLayout.LayoutParams(gap))
            addView(ui.button(dismiss) { d.dismiss() },LinearLayout.LayoutParams(gap))
        }
        SheetLook.apply(sheet,ui);d.setContentView(sheet)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this);setWindowAnimations(R.style.SkamSheetWindow)
        }
        d.show();Motion.sheetUp(sheet,d)
        return d
    }
    /** One of [rows] (id "dm:<peer>" / "group:<id>", name) to pick, as the chat list draws them - its initial on its tone and
     * its name; at most 60 % of the screen high and scrolling, then a plain dismiss. «Переслать в» was the
     * system's bare list. [picked] gets the row's index. */
    fun pick(activity:Activity,title:String,rows:List<Pair<String,String>>,dismiss:String,picked:(Int)->Unit):Dialog {
        val ui=WalletUi(activity)
        val d=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        rows.forEachIndexed { i,(id,name) ->
            val row=LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(8),ui.dp(8),ui.dp(8),ui.dp(8))
                background=ui.pressable(14,Color.TRANSPARENT);isClickable=true;isFocusable=true;contentDescription=name
                setOnClickListener { d.dismiss();picked(i) }
            }
            val tone=AvatarTone.colors(if(id.startsWith("dm:"))id.removePrefix("dm:") else id)
            row.addView(ChatAvatarView(activity,ui.titleFont).apply { set(name.trim().take(1).uppercase(),tone,null) },
                LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)).apply { rightMargin=ui.dp(14) })
            row.addView(ui.text(name,17f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END },LinearLayout.LayoutParams(0,-2,1f))
            list.addView(row,LinearLayout.LayoutParams(-1,-2))
        }
        val most=(activity.resources.displayMetrics.heightPixels*.6f).toInt()
        val scroll=object:android.widget.ScrollView(activity) {
            override fun onMeasure(w:Int,h:Int)=super.onMeasure(w,MeasureSpec.makeMeasureSpec(most,MeasureSpec.AT_MOST))
        }.apply { isVerticalScrollBarEnabled=false;overScrollMode=android.view.View.OVER_SCROLL_NEVER;addView(list) }
        val sheet=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(14),ui.dp(18),ui.dp(14),ui.dp(16));background=ui.card(24,ui.surface)
            addView(ui.text(title,20f,bold=true).apply { setPadding(ui.dp(8),0,ui.dp(8),ui.dp(8)) })
            addView(scroll,LinearLayout.LayoutParams(-1,-2))
            addView(ui.button(dismiss) { d.dismiss() },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        }
        SheetLook.apply(sheet,ui);d.setContentView(sheet)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this);setWindowAnimations(R.style.SkamSheetWindow)
        }
        d.show();Motion.sheetUp(sheet,d)
        return d
    }
}
