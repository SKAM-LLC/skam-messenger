package com.skammessenger.chats

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.MotionEvent
import android.widget.TextView
import com.skammessenger.wallet.WalletUi

/** The SKAM administration's badge beside a name (only with the server's role). A gold shield with the
 * letter S, filled, with no shade and no word beside it (it was a shield with a check on a chip «Администрация SKAM»); a tap
 * on it says «Официальный аккаунт» ([tappable]). Part of the name's text, so a long name cuts it as before. */
internal object RoleChip {
    private val INK=Color.parseColor("#F1CE8C")
    /** The letter on the shield: dark on the gold, in either theme. */
    private val LETTER=Color.parseColor("#2A2214")
    /** The logo's S, row by row (ic_stat_skam's blocks). */
    private val S_ROWS=listOf(".####","#....","#....",".###.","....#","....#","####.")

    fun append(name:CharSequence,text:String,ui:WalletUi,px:(Float)->Float):CharSequence =
        SpannableStringBuilder(name).append(" ").also { b -> val at=b.length;b.append(text);b.setSpan(Chip(text,ui,px),at,b.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }

    /** A tap on the chip itself (not on the name) runs [say]; anywhere else the touch goes on to what holds [view] (the
     * header's name opens the profile). */
    fun tappable(view:TextView,say:()->Unit) {
        var down=false
        view.setOnTouchListener { v,e ->
            val tv=v as TextView
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { down=onChip(tv,e.x,e.y);down }
                MotionEvent.ACTION_UP -> { val was=down;down=false;if(was && onChip(tv,e.x,e.y)) { tv.playSoundEffect(android.view.SoundEffectConstants.CLICK);say() };was }
                MotionEvent.ACTION_CANCEL -> { val was=down;down=false;was }
                else -> down
            }
        }
    }
    private fun onChip(tv:TextView,x:Float,y:Float):Boolean {
        val text=tv.text as? Spanned ?: return false
        val chip=text.getSpans(0,text.length,Chip::class.java).firstOrNull() ?: return false
        val layout=tv.layout ?: return false
        val start=text.getSpanStart(chip);if(start<0)return false
        val line=layout.getLineForOffset(start)
        val left=layout.getPrimaryHorizontal(start)+tv.totalPaddingLeft-tv.scrollX
        val right=left+chip.size()
        val top=layout.getLineTop(line)+tv.totalPaddingTop-tv.scrollY;val bottom=layout.getLineBottom(line)+tv.totalPaddingTop-tv.scrollY
        // A finger is wider than the chip's line: some room around it.
        val slop=chip.px(8f)
        return x>=left-slop && x<=right+slop && y>=top-slop && y<=bottom+slop
    }

    /** The badge: a gold shield with the logo's S of blocks, no shade and no word; the word stays under it in the text, so TalkBack still says it. */
    private class Chip(val text:String,val ui:WalletUi,val px:(Float)->Float):ReplacementSpan() {
        private val fill=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=INK;style=Paint.Style.FILL }
        private val block=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=LETTER;style=Paint.Style.FILL }
        private val cell=android.graphics.RectF()
        private val shield=Path()
        private fun high(p:Paint)=maxOf(px(14f),(p.descent()-p.ascent())*.82f)
        private fun wide(h:Float)=h*.86f
        fun size()=px(5f)+wide(px(16f))+px(2f)
        override fun getSize(p:Paint,t:CharSequence?,start:Int,end:Int,fm:Paint.FontMetricsInt?):Int {
            if(fm!=null)p.getFontMetricsInt(fm)
            return (px(5f)+wide(high(p))+px(2f)).toInt()
        }
        override fun draw(canvas:Canvas,t:CharSequence?,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,p:Paint) {
            // The shield: a flat top with soft shoulders down to a point, as high as the name's capitals; filled, no outline.
            val sh=high(p);val w=wide(sh);val l=x+px(5f)
            val mid=(top+bottom)/2f;val tp=mid-sh/2f
            shield.reset()
            shield.moveTo(l+w/2f,tp)
            shield.cubicTo(l+w*.68f,tp+sh*.08f,l+w*.86f,tp+sh*.12f,l+w,tp+sh*.13f)
            shield.lineTo(l+w,tp+sh*.48f)
            shield.cubicTo(l+w,tp+sh*.76f,l+w*.74f,tp+sh*.92f,l+w/2f,tp+sh)
            shield.cubicTo(l+w*.26f,tp+sh*.92f,l,tp+sh*.76f,l,tp+sh*.48f)
            shield.lineTo(l,tp+sh*.13f)
            shield.cubicTo(l+w*.14f,tp+sh*.12f,l+w*.32f,tp+sh*.08f,l+w/2f,tp)
            shield.close()
            canvas.drawPath(shield,fill)
            // The logo's S (res/drawable/ic_stat_skam): 15 rounded blocks on a 5 x 7 grid, in the shield's upper middle.
            val pitch=sh*.68f/7f;val side=pitch*.82f;val gx=l+w/2f-pitch*2.5f+(pitch-side)/2f;val gy=tp+sh*.12f+(pitch-side)/2f
            for(row in S_ROWS.indices)for(col in 0 until 5)if(S_ROWS[row][col]=='#') {
                cell.set(gx+col*pitch,gy+row*pitch,gx+col*pitch+side,gy+row*pitch+side)
                canvas.drawRoundRect(cell,side*.25f,side*.25f,block) }
        }
    }
}
