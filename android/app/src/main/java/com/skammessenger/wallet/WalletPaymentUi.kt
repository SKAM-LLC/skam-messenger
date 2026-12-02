package com.skammessenger.wallet

import com.skammessenger.R
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.text.InputType
import android.view.View
import android.widget.*
import java.math.BigInteger

/** Existing native theme tokens; shared by built-in and connected-wallet review screens. */
internal class WalletPaymentUi(private val ui:WalletUi,private val body:LinearLayout) {
    private val context get()=ui.context
    /** design/integration/05: the review card - the amount large with its euros, then «Кому» (the whole address in groups of
     * four, the first and last groups marked), «Сеть», the fee with its euros and «Спишется». Rows without data are left out. */
    fun review(c:WalletReviewCard,feeLabel:String=context.getString(R.string.wf_fee)) {
        val panel=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;background=ui.card(20);setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(16))}
        panel.addView(ui.text(c.amount,30f,true).apply{maxLines=2})
        panel.addView(ui.text(c.amountEur,15f,secondary=true))
        fun row(label:String,value:CharSequence,extra:String?=null,mono:Boolean=false){
            panel.addView(ui.text(label,12f,secondary=true).apply{setPadding(0,ui.dp(12),0,ui.dp(2))})
            panel.addView(ui.text("",16f).apply{text=value;if(mono)typeface=android.graphics.Typeface.MONOSPACE;setTextIsSelectable(mono)})
            extra?.let{panel.addView(ui.text(it,13f,secondary=true))}
        }
        if(c.address.isNotEmpty()){
            val address=android.text.SpannableStringBuilder()
            c.address.forEachIndexed{i,group->
                if(i>0)address.append(" ")
                val start=address.length;address.append(group)
                val edge=i==0||i==c.address.lastIndex
                if(edge)address.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),start,address.length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                address.setSpan(android.text.style.ForegroundColorSpan(if(edge)ui.ink else ui.muted),start,address.length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            row(context.getString(R.string.wf_to),address,mono=true)
        }
        c.network?.let{row(context.getString(R.string.wf_network),it)}
        row(feeLabel,c.fee,c.feeEur)
        panel.addView(View(context).apply{setBackgroundColor(ui.line)},LinearLayout.LayoutParams(-1,ui.dp(1).coerceAtLeast(1)).apply{topMargin=ui.dp(12);bottomMargin=ui.dp(2)})
        row(context.getString(R.string.wf_will_be_debited),c.debit)
        body.addView(panel,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(6);bottomMargin=ui.dp(6)})
        body.addView(ui.text(context.getString(R.string.wf_a_transfer_can_t),14f,secondary=true).apply{setPadding(0,ui.dp(4),0,ui.dp(6))})
    }
    fun summary(p:WalletPaymentPreview) {
        val panel=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;background=ui.card(16);setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(12))}
        p.gift?.let{panel.addView(ui.text(WalletWords.shown(context,it),22f,true).apply{setPadding(0,0,0,ui.dp(8))})}
        fun row(label:String,value:String,extra:String?=null){
            panel.addView(ui.text(label,12f,secondary=true).apply{setPadding(0,ui.dp(7),0,ui.dp(2))})
            panel.addView(ui.text(value,17f,true))
            extra?.let{panel.addView(ui.text(it,13f,secondary=true))}
        }
        row(context.getString(R.string.wf_recipient_gets),p.amount)
        row(p.feeLabel,WalletWords.shown(context,p.fee),p.feeUsd)
        panel.addView(View(context).apply{setBackgroundColor(ui.line)},LinearLayout.LayoutParams(-1,ui.dp(1).coerceAtLeast(1)).apply{topMargin=ui.dp(12);bottomMargin=ui.dp(4)})
        row(context.getString(R.string.wf_total_from_your_wallet),WalletWords.shown(context,p.total),p.totalUsd)
        if(p.gift!=null)panel.addView(ui.text(context.getString(R.string.wf_usd_is_approximate_at),12f,secondary=true).apply{setPadding(0,ui.dp(8),0,0)})
        body.addView(panel,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(6);bottomMargin=ui.dp(6)})
    }
    private fun attempt(action:()->Unit){try{action()}catch(e:Exception){com.skammessenger.chats.AppNotice.show(context,WalletWords.shown(context,e.message)?:context.getString(R.string.wf_check_the_fee_rate),long=true)}}
    private fun controls(label:String,levels:()->Unit,speed:()->Unit,custom:()->Unit){
        body.addView(ui.text(label,13f,secondary=true).apply{setPadding(0,ui.dp(8),0,ui.dp(4))})
        val row=LinearLayout(context)
        row.addView(ui.button(context.getString(R.string.wf_priority),levels),LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=ui.dp(6)})
        row.addView(ui.button(context.getString(R.string.wf_speed_up_15),speed),LinearLayout.LayoutParams(0,-2,1f))
        body.addView(row)
        body.addView(ui.button(context.getString(R.string.wf_custom_rate),custom),LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(6)})
        body.addView(ui.text(context.getString(R.string.wf_only_the_fee_changes),12f,secondary=true).apply{setPadding(0,ui.dp(6),0,ui.dp(4))})
    }
    private fun choose(action:(Int)->Unit){
        AlertDialog.Builder(context).setTitle(context.getString(R.string.wf_transfer_priority)).setItems(arrayOf(context.getString(R.string.wf_normal_network_rate),context.getString(R.string.wf_higher_15_to_the),context.getString(R.string.wf_high_30_to_the))){_,which->attempt{action(listOf(100,115,130)[which])}}.setNegativeButton(context.getString(R.string.wf_cancel),null).create().also{ui.showSteady(it)}
    }
    private fun inputs(title:String,values:List<Pair<String,String>>,apply:(List<String>)->Unit){
        val box=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(ui.surface);setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0)}
        val fields=values.map{(label,value)->
            val caption=ui.text(label,13f);box.addView(caption)
            EditText(context).apply{id=View.generateViewId();caption.labelFor=id;isSaveEnabled=false;inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL;setText(value);setTextColor(ui.ink);setHintTextColor(ui.muted);backgroundTintList=ColorStateList.valueOf(ui.accent);typeface=ui.bodyFont;setSingleLine();ui.styleInput(this);box.addView(this)}
        }
        val dialog=AlertDialog.Builder(context).setCustomTitle(ui.text(title,20f,true).apply{setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(8))}).setView(box).setPositiveButton(context.getString(R.string.wf_recalculate),null).setNegativeButton(context.getString(R.string.wf_cancel),null).create()
        dialog.setOnShowListener{
            dialog.window?.setBackgroundDrawable(ui.card(20))
            ui.styleDialog(dialog.window)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.accent)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(ui.accent)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            try{apply(fields.map{it.text.toString().trim().replace(',','.')});dialog.dismiss()}catch(e:Exception){fields.last().error=WalletWords.shown(context,e.message)?:context.getString(R.string.wf_check_the_rate)}
        }}
        dialog.show()
    }
    fun evm(draft:WalletEvmDraft,baseline:WalletEvmDraft,change:(WalletEvmDraft)->Unit){
        fun rate(n:BigInteger)=WalletAmount.format(n,9)
        controls(context.getString(R.string.wf_gas_line,rate(draft.maxFeePerGas),rate(draft.priorityFeePerGas)),
            {choose{change(WalletFeeSpeed.evm(baseline,it))}},
            {attempt{change(WalletFeeSpeed.evm(draft,115))}},
            {inputs(context.getString(R.string.wf_gas_rate_gwei),listOf(context.getString(R.string.wf_maximum_rate) to rate(draft.maxFeePerGas),context.getString(R.string.wf_priority_tip) to rate(draft.priorityFeePerGas))){v->
                change(draft.copy(maxFeePerGas=WalletAmount.parse(v[0],9),priorityFeePerGas=WalletAmount.parse(v[1],9)))
            }})
    }
    fun bitcoin(draft:WalletBitcoinDraft,baseline:WalletBitcoinDraft,change:(Long)->Unit){
        controls(context.getString(R.string.wf_bitcoin_line,draft.rate),
            {choose{change(WalletFeeSpeed.bitcoin(baseline.rate,it))}},
            {attempt{change(WalletFeeSpeed.bitcoin(draft.rate,115))}},
            {inputs(context.getString(R.string.wf_bitcoin_rate),listOf(context.getString(R.string.wf_sat_vb_whole_number) to draft.rate.toString())){v->
                val rate=WalletAmount.toLongExact(WalletAmount.parse(v[0],0));require(rate in 1..10_000){context.getString(R.string.wf_allowed_from_1_to)};change(rate)
            }})
    }
}
