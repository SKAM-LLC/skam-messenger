package com.skammessenger.chats

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import com.skammessenger.chats.NadeMath.NZ
import com.skammessenger.chats.NadeMath.TAU
import com.skammessenger.chats.NadeMath.mix
import com.skammessenger.chats.NadeMath.smooth
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** The HE grenade's damage, as the preview's wreck: a ragged hole torn out of the bubbles near the blast, its wedges flying
 * off (gone again about five seconds later), charred and sooty edges, and a scorch mark on the ground.
 * Polygons are [x0,y0,x1,y1,...] in the preview's css px; the bitmaps are made at [R] px per css px, off the main thread. */
internal object NadeWreck {
    const val BLAST=210f
    const val R=2f
    class Target(val key:String,val x:Float,val y:Float,val w:Float,val h:Float,val snapshot:Bitmap?,val old:Damage?)
    class Damage(val mask:Bitmap,val char:Bitmap,@Volatile var ember:Bitmap?,val born:Long)
    class Piece(val bmp:Bitmap,val bx:Float,val by:Float,val ox:Float,val oy:Float,val px:Float,val py:Float,var vx:Float,var vy:Float,val va:Float)
    class Scorch(val key:String,val dx:Float,val dy:Float,val bmp:Bitmap,val embers:Bitmap,val born:Long)
    class Result(val damage:Map<String,Damage>,val pieces:List<Piece>,val scorch:Scorch?)

    private fun edge(a:Float,scale:Float,seed:Float)=NZ.nz(cos(a)*scale+seed,sin(a)*scale-seed)
    fun ragged(rng:NadeMath.Rng,cx:Float,cy:Float,r0:Float,seed:Float):FloatArray {
        val n=max(40,ceil(TAU*r0/1.4f).toInt());val out=FloatArray(n*2)
        for(i in 0 until n) { val a=i.toFloat()/n*TAU
            val r=r0*(.72f+.34f*edge(a,1.6f,seed)+.16f*edge(a,5f,seed+3)+.07f*edge(a,18f,seed+7))+(rng.next()-.5f)*1.3f
            out[i*2]=cx+cos(a)*r;out[i*2+1]=cy+sin(a)*r }
        return out
    }
    private fun tearLine(rng:NadeMath.Rng,x0:Float,y0:Float,x1:Float,y1:Float,seed:Float):FloatArray {
        val l=max(1f,hypot(x1-x0,y1-y0));val n=max(4,ceil(l/1.5f).toInt());val nx=-(y1-y0)/l;val ny=(x1-x0)/l;val out=FloatArray((n+1)*2)
        for(i in 0..n) { val t=i.toFloat()/n;val off=sin(t*PI.toFloat())*(NZ.nz(t*3+seed,seed)-.5f)*l*.28f+(rng.next()-.5f)*1.1f
            out[i*2]=x0+(x1-x0)*t+nx*off;out[i*2+1]=y0+(y1-y0)*t+ny*off }
        return out
    }
    /** Sutherland-Hodgman against the rectangle 0..w x 0..h. */
    private fun clipRect(poly:FloatArray,w:Float,h:Float):FloatArray {
        var p=poly
        for(side in 0 until 4) {
            if(p.size<6)return FloatArray(0)
            fun inside(x:Float,y:Float)=when(side) { 0 -> x>=0;1 -> x<=w;2 -> y>=0;else -> y<=h }
            fun cut(ax:Float,ay:Float,bx:Float,by:Float):Pair<Float,Float> { val t=when(side) { 0 -> -ax/(bx-ax);1 -> (w-ax)/(bx-ax);2 -> -ay/(by-ay);else -> (h-ay)/(by-ay) }
                return (ax+(bx-ax)*t) to (ay+(by-ay)*t) }
            val out=ArrayList<Float>();val n=p.size/2
            for(i in 0 until n) { val ax=p[i*2];val ay=p[i*2+1];val j=(i+1)%n;val bx=p[j*2];val by=p[j*2+1]
                val ai=inside(ax,ay);val bi=inside(bx,by)
                if(ai)out.add(ax).also { out.add(ay) }
                if(ai!=bi) { val (x,y)=cut(ax,ay,bx,by);out.add(x);out.add(y) } }
            p=out.toFloatArray()
        }
        return p
    }
    fun area(p:FloatArray):Float { var s=0f;val n=p.size/2;for(i in 0 until n) { val j=(i+1)%n;s+=p[i*2]*p[j*2+1]-p[j*2]*p[i*2+1] };return abs(s)/2 }
    private fun centroid(p:FloatArray):Pair<Float,Float> { var x=0f;var y=0f;val n=p.size/2;for(i in 0 until n) { x+=p[i*2];y+=p[i*2+1] };return x/n to y/n }
    private fun path(p:FloatArray,s:Float,dx:Float=0f,dy:Float=0f)=Path().apply { if(p.size>=6) { moveTo(p[0]*s+dx,p[1]*s+dy)
        for(i in 1 until p.size/2)lineTo(p[i*2]*s+dx,p[i*2+1]*s+dy);close() } }
    private val FILL=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE }
    private val CLEAR=Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
    private val ATOP=Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP) }
    private val DSTIN=Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    /** Three box passes, about a Gaussian of [sigma] px, over 0..255 values. */
    private fun blur(v:IntArray,w:Int,h:Int,sigma:Float):IntArray {
        val r=max(1,sigma.toInt());var a=v.copyOf();val b=IntArray(v.size)
        repeat(3) {
            for(y in 0 until h) { var s=0;val o=y*w;for(x in -r..r)s+=a[o+x.coerceIn(0,w-1)]
                for(x in 0 until w) { b[o+x]=s/(2*r+1);s+=a[o+(x+r+1).coerceAtMost(w-1)]-a[o+(x-r).coerceAtLeast(0)] } }
            for(x in 0 until w) { var s=0;for(y in -r..r)s+=b[y.coerceIn(0,h-1)*w+x]
                for(y in 0 until h) { a[y*w+x]=s/(2*r+1);s+=b[(y+r+1).coerceAtMost(h-1)*w+x]-b[(y-r).coerceAtLeast(0)*w+x] } }
        }
        return a
    }
    /** attachChar: the burnt rim next to what is gone ([gone] 0..255 per px), an ember line in it, and soot further out. */
    private fun char(w:Int,h:Int,gone:IntArray,reach:Float,soot:((Float,Float)->Float)?,rng:NadeMath.Rng):Pair<Bitmap,Bitmap?> {
        val near=blur(gone,w,h,reach*2);val ox=rng.next()*400;val oy=rng.next()*400
        val out=IntArray(w*h);val emb=if(soot!=null)IntArray(w*h) else null
        for(y in 0 until h) for(x in 0 until w) {
            val i=y*w+x;if(gone[i]>160)continue
            val nv=near[i]/255f;var a=0f;var cr=0f;var cg=0f;var cb=0f
            if(nv>.02f) {
                val n1=NZ.fbm(x/30f+ox,y/30f+oy,3);val n2=NZ.nz(x/5f+ox,y/5f+oy);val v=nv*1.3f+(n1-.5f)*.6f+(n2-.5f)*.16f
                if(v>.6f) { val k=min(1f,(v-.6f)/.12f);cr=mix(44f,13f,k);cg=mix(25f,9f,k);cb=mix(12f,6f,k);a=.97f }
                else if(v>.43f) { val k=(v-.43f)/.17f;cr=mix(116f,44f,k);cg=mix(68f,25f,k);cb=mix(30f,12f,k);a=mix(.5f,.95f,k) }
                else if(v>.27f) { cr=146f;cg=94f;cb=46f;a=(v-.27f)/.16f*.42f }
                if(emb!=null && v>.55f && v<.71f) { val k=1-abs(v-.63f)/.08f
                    if(k>0)emb[i]=((k*230).toInt() shl 24) or (255 shl 16) or ((110+90*n2).toInt().coerceIn(0,255) shl 8) or 30 }
            }
            if(soot!=null) { val s=soot(x/R,y/R)*(.35f+.65f*NZ.fbm(x/46f+oy,y/46f+ox,3))
                if(s>.01f) { val na=a+s*(1-a);cr=(cr*a+18*s*(1-a))/na;cg=(cg*a+16*s*(1-a))/na;cb=(cb*a+14*s*(1-a))/na;a=na } }
            if(a>0)out[i]=((a*255).toInt().coerceIn(0,255) shl 24) or (cr.toInt().coerceIn(0,255) shl 16) or (cg.toInt().coerceIn(0,255) shl 8) or cb.toInt().coerceIn(0,255)
        }
        return Bitmap.createBitmap(out,w,h,Bitmap.Config.ARGB_8888) to emb?.let { Bitmap.createBitmap(it,w,h,Bitmap.Config.ARGB_8888) }
    }
    private fun alphaOf(b:Bitmap):IntArray { val px=IntArray(b.width*b.height);b.getPixels(px,0,b.width,0,0,b.width,b.height)
        for(i in px.indices)px[i]=px[i] ushr 24;return px }

    /** The scorch on the ground (S=350 css px around the blast) and its embers. */
    private fun scorch(rng:NadeMath.Rng):Pair<Bitmap,Bitmap> {
        val rr0=175f;val s=350;val ox=rng.next()*500;val oy=rng.next()*500;val px=IntArray(s*s)
        for(y in 0 until s) for(x in 0 until s) { val rr=hypot(x-rr0,y-rr0)/rr0;if(rr>1.25f)continue
            val n=NZ.fbm(x/40f+ox,y/40f+oy,4);val n2=NZ.fbm(x/9f+oy,y/9f+ox,2)
            val base=1-smooth(.05f,.95f,rr+(n-.5f)*.6f);if(base<=.005f)continue
            val a=min(1f,base*(.5f+.5f*n2)+(1-smooth(0f,.3f,rr))*.25f)*.88f
            px[y*s+x]=((a*255).toInt() shl 24) or (mix(40f,5f,base).toInt() shl 16) or (mix(24f,4f,base).toInt() shl 8) or mix(12f,3f,base).toInt() }
        val embers=Bitmap.createBitmap(s,s,Bitmap.Config.ARGB_8888);val g=Canvas(embers)
        repeat(70) { val a=rng.next()*TAU;val dd=rng.next().pow(.8f)*95;val r=.8f+rng.next()*2.2f;val x=rr0+cos(a)*dd;val y=rr0+sin(a)*dd
            g.drawCircle(x,y,r*2.4f,Paint(Paint.ANTI_ALIAS_FLAG).apply { shader=RadialGradient(x,y,r*2.4f,
                intArrayOf(Color.argb(230,255,170,70),Color.argb(140,240,80,20),Color.argb(0,200,50,10)),floatArrayOf(0f,.45f,1f),Shader.TileMode.CLAMP) }) }
        return Bitmap.createBitmap(px,s,s,Bitmap.Config.ARGB_8888) to embers
    }

    /** The blast at (cx,cy) over [targets] (on-screen bubbles, overlay css px); [anchor]: the bubble the scorch moves with.
     * [born]: when it happened (an aftermath shown later passes a time long gone: no embers glowing on an opened chat). */
    fun compute(cx:Float,cy:Float,targets:List<Target>,anchor:Target?,seed:Int,born:Long=System.currentTimeMillis()):Result {
        val rng=NadeMath.Rng(seed);val now=born
        val (sb,se)=scorch(rng)
        val sc=anchor?.let { Scorch(it.key,cx-175f-it.x,cy-175f-it.y,sb,se,now) }
        val core=ragged(rng,cx,cy,88+rng.next()*26,rng.next()*100);val n=core.size/2
        val k=8+floor(rng.next()*4).toInt()
        val hx=cx+(rng.next()-.5f)*14;val hy=cy+(rng.next()-.5f)*14;val a0=rng.next()*TAU
        val idx=IntArray(k) { i -> val cut=(a0+(i+.2f+rng.next()*.6f)/k*TAU)%TAU;((cut/TAU*n).toInt()+n)%n }
        val rays=Array(k) { i -> tearLine(rng,hx,hy,core[idx[i]*2],core[idx[i]*2+1],rng.next()*50) }
        val wedges=(0 until k).map { i -> val j=(i+1)%k;val pts=ArrayList<Float>();rays[i].forEach { pts.add(it) }
            var c=idx[i];while(c!=idx[j]) { c=(c+1)%n;pts.add(core[c*2]);pts.add(core[c*2+1]) }
            val back=rays[j];for(q in back.size/2-2 downTo 0) { pts.add(back[q*2]);pts.add(back[q*2+1]) }
            pts.toFloatArray() }
        class Job(val t:Target,val hole:FloatArray?,val lost:Float,val pieces:List<FloatArray>,val strength:Float)
        val jobs=targets.mapNotNull { t ->
            val d=hypot(max(0f,max(t.x-cx,cx-(t.x+t.w))),max(0f,max(t.y-cy,cy-(t.y+t.h))));if(d>BLAST)return@mapNotNull null
            fun local(p:FloatArray)=clipRect(FloatArray(p.size) { i -> p[i]-(if(i%2==0)t.x else t.y) },t.w,t.h)
            val clipped=local(core);val has=clipped.size>=6
            Job(t,if(has)FloatArray(core.size) { i -> core[i]-(if(i%2==0)t.x else t.y) } else null,if(has)area(clipped)/(t.w*t.h) else 0f,
                if(has)wedges.map(::local).filter { it.size>=6 && area(it)>420 } else emptyList(),max(0f,1-d/BLAST).pow(.8f))
        }
        val flying=jobs.flatMap { j -> j.pieces.map { j to it } }.sortedByDescending { area(it.second)*(.5f+rng.next()) }.take(8)
        val damage=HashMap<String,Damage>();val pieces=ArrayList<Piece>()
        for(j in jobs) {
            val r=NadeMath.Rng((rng.next()*2147483647f).toInt());val t=j.t;val lx=cx-t.x;val ly=cy-t.y
            val w=max(1,(t.w*R).toInt());val h=max(1,(t.h*R).toInt())
            val holes=ArrayList<FloatArray>();j.hole?.let { holes.add(it) }
            val keep=if(j.lost>.8f)ragged(r,if(lx<t.w/2)t.w else 0f,if(ly<t.h/2)t.h else 0f,max(26f,min(t.w,t.h)*.75f),r.next()*100) else null
            var shots=floor(j.strength*6).toInt();var tries=0
            while(shots>0 && tries++<300) { val sx=5+r.next()*(t.w-10);val sy=5+r.next()*(t.h-10)
                if(r.next()>exp(-hypot(sx-lx,sy-ly)/120f))continue
                holes.add(ragged(r,sx,sy,1.4f+r.next()*2.8f*max(.4f,j.strength),r.next()*100));shots-- }
            if(holes.isEmpty() && j.strength<.05f)continue
            val full=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);val mc=Canvas(full);mc.drawColor(Color.WHITE)
            for(p in holes)mc.drawPath(path(p,R),CLEAR);keep?.let { mc.drawPath(path(it,R),FILL) }
            t.old?.let { mc.drawBitmap(it.mask,null,android.graphics.RectF(0f,0f,w.toFloat(),h.toFloat()),DSTIN) }
            val gone=alphaOf(full).also { for(i in it.indices)it[i]=255-it[i] }
            val mask=full.extractAlpha();full.recycle()
            val (ch,emb)=char(w,h,gone,6+4*j.strength,{ x,y -> .55f*max(0f,1-hypot(x-lx,y-ly)/(BLAST*.8f)) },r)
            t.old?.let { old -> val merged=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);val g=Canvas(merged)
                g.drawBitmap(old.char,null,android.graphics.RectF(0f,0f,w.toFloat(),h.toFloat()),null);g.drawBitmap(ch,0f,0f,null)
                damage[t.key]=Damage(mask,merged,emb,now) } ?: run { damage[t.key]=Damage(mask,ch,emb,now) }
            for((fj,poly) in flying) { if(fj!==j)continue;pieces.add(piece(r,t,poly,lx,ly,j.strength) ?: continue) }
        }
        return Result(damage,pieces,sc)
    }
    private fun piece(r:NadeMath.Rng,t:Target,poly:FloatArray,lx:Float,ly:Float,strength:Float):Piece? {
        val snap=t.snapshot ?: return null
        val back=r.next()<.3f;val (mx,my)=centroid(poly)
        val shape=if(back)FloatArray(poly.size) { i -> if(i%2==0)2*mx-poly[i] else poly[i] } else poly
        var x0=Float.MAX_VALUE;var y0=Float.MAX_VALUE;var x1=-Float.MAX_VALUE;var y1=-Float.MAX_VALUE
        for(i in 0 until shape.size/2) { x0=min(x0,shape[i*2]);x1=max(x1,shape[i*2]);y0=min(y0,shape[i*2+1]);y1=max(y1,shape[i*2+1]) }
        val pad=3f;val bx=x0-pad;val by=y0-pad;val w=((x1-x0+pad*2)*R).toInt().coerceAtLeast(2);val h=((y1-y0+pad*2)*R).toInt().coerceAtLeast(2)
        val bmp=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);val g=Canvas(bmp);val p=path(shape,R,-bx*R,-by*R)
        if(back) { val c=snap.getPixel((mx*R).toInt().coerceIn(0,snap.width-1),(my*R).toInt().coerceIn(0,snap.height-1))
            val base=if(Color.alpha(c)<40)Color.rgb(120,120,126) else c
            g.drawPath(p,Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.rgb(mix(Color.red(base).toFloat(),92f,.3f).toInt(),
                mix(Color.green(base).toFloat(),92f,.3f).toInt(),mix(Color.blue(base).toFloat(),96f,.3f).toInt()) }) }
        else { g.save();g.clipPath(p);g.drawBitmap(snap,-bx*R,-by*R,null);g.restore() }
        val shapeMask=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);Canvas(shapeMask).drawPath(p,FILL)
        val gone=alphaOf(shapeMask).also { for(i in it.indices)it[i]=255-it[i] };shapeMask.recycle()
        g.drawBitmap(char(w,h,gone,2+1.6f*strength,null,r).first,0f,0f,ATOP)
        val ca=r.next()*TAU;val qx=(mx-bx)*R;val qy=(my-by)*R
        g.drawRect(0f,0f,w.toFloat(),h.toFloat(),Paint().apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
            shader=LinearGradient(qx+26*R*cos(ca),qy+26*R*sin(ca),qx-26*R*cos(ca),qy-26*R*sin(ca),Color.argb(40,255,255,255),Color.argb(46,0,0,0),Shader.TileMode.CLAMP) })
        val (ux,uy)=centroid(poly);val dir=atan2(uy-ly,ux-lx)+(r.next()-.5f)*.6f;val sp=360+r.next()*420
        return Piece(bmp,bx,by,t.x,t.y,mx,my,cos(dir)*sp,sin(dir)*sp,(r.next()-.5f)*22)
    }
}
