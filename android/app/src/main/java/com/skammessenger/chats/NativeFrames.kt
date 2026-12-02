package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The WebView plan's step 6: the avatar frames and «Админ» chips of the accounts native screens show,
 * natively - what avatar-frame-choice.js nativeFrames answered. This account's frame and role come with the server's sign-in
 * reply; everyone else's with lookup_users {frames:true}, asked again at most every two minutes. The rules are the page's:
 * a frame the server gave (it checked the purchases and the role), checked loosely and completed with its defaults; groups
 * wear none, an unknown account «Классика».
 * The answer has the page's shape ({v, items: {key: {frame, admin}}, settled}), so the screens read it as before. */
internal object NativeFrames {
    /** «Классика»'s free ring colours (server/avatar-frames.js RING_COLORS), mint the default. */
    internal val RINGS=linkedMapOf("mint" to "#97C7B1","blue" to "#7FB7FF","violet" to "#B79CFF","pink" to "#FF8FB8","orange" to "#FFB36B",
        "gold" to "#E8C66A","red" to "#FF6A5E","white" to "#F3F3F5")
    // Fire, blackhole, radar and pulse gone, and wave, neon, sakura, ice, furious, lightning, prism and
    // halo, and «Ушки»: drawn as «Классика». Corona and shield sold to everyone - whether one is worn is the server's word.
    private val FREE=setOf("classic")
    private val PREMIUM=setOf("lush","galaxy","corona","shield")
    private val FIRES=setOf("lush")
    private val TINTS=setOf("neon","sage","ember","soul","amethyst")
    private val LEVELLED=setOf("wave","live")
    private val KEY=Regex("^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")
    private const val REFRESH_MS=2*60*1000L

    private class Peer(val frame:Any?,val admin:Boolean)
    private var account:String?=null
    private val peers=ConcurrentHashMap<String,Peer>()
    private val asked=ConcurrentHashMap<String,Long>()
    private val version=AtomicInteger(0)
    private val looking=AtomicBoolean(false)

    private fun hasStill(style:String)=style!="classic"
    /** avatar-frame-choice.js pageFrame: anything unknown is «Классика». */
    internal fun normal(f:Any?):JSONObject {
        val o=f as? JSONObject;val style=o?.opt("style") as? String ?: return JSONObject().put("style","classic")
        if(style=="classic") { val color=o.opt("color") as? String
            return if(color!=null && color!="mint" && RINGS.containsKey(color))JSONObject().put("style",style).put("color",color) else JSONObject().put("style","classic") }
        if(style !in FREE && style !in PREMIUM)return JSONObject().put("style","classic")
        val out=JSONObject().put("style",style)
        if(style in LEVELLED)out.put("level",(o.opt("level") as? Int)?.takeIf { it in 0..3 } ?: 2)
        // «Ушки»'s kind (0 cat, 1 anime, 2 fox), cat ears by default.
        if(style=="ears")out.put("level",(o.opt("level") as? Int)?.takeIf { it in 0 until FrameCatalog.EAR_KINDS } ?: 0)
        if(style in FIRES)out.put("tint",(o.opt("tint") as? String)?.takeIf { it in TINTS } ?: "neon")
        if(hasStill(style) && o.opt("still")==true)out.put("still",true)
        return out
    }
    /** avatar-frame-choice.js settingsOf: the settings the frame drawing takes. */
    internal fun settings(f:JSONObject):JSONObject {
        val style=f.optString("style","classic")
        return JSONObject().put("style",style).put("level",f.optInt("level",2)).put("tint",f.optString("tint","neon"))
            .put("still",f.optBoolean("still",false)).put("ring",if(style=="classic")RINGS[f.optString("color","mint")] else JSONObject.NULL)
    }
    /** [own] is the sign-in reply's {frame, role, frameTestPurchases}; [lookup] asks the server (off Main, null: no line). */
    @Synchronized fun answer(me:String,own:JSONObject,keys:List<String>,lookup:(List<String>)->JSONObject?):JSONObject {
        if(account!=me) { account=me;peers.clear();asked.clear();version.incrementAndGet() }
        val now=System.currentTimeMillis()
        val items=JSONObject();val wanted=ArrayList<String>()
        for(k in keys.take(500)) {
            if(!KEY.matches(k)) { items.put(k,JSONObject().put("frame",JSONObject.NULL).put("admin",false));continue }
            val mine=k==me
            val peer=peers[k]
            // This account: the frame looked up since the sign-in (a frame worn since), else the sign-in's; its role the sign-in's.
            val admin=if(mine)own.optString("role")=="admin" else peer?.admin==true
            val known=peer!=null || mine
            val f=normal(if(peer!=null)peer.frame else if(mine)own.opt("frame") else null)
            val frame=if(!known)JSONObject().put("style","classic") else f
            items.put(k,JSONObject().put("frame",settings(frame)).put("admin",admin))
            val last=asked[k]
            if(last==null || now-last>REFRESH_MS)wanted.add(k)
        }
        if(wanted.isNotEmpty())refresh(me,wanted,lookup)
        val settled=keys.all { !KEY.matches(it) || it==me || asked.containsKey(it) }
        return JSONObject().put("v",version.get()).put("items",items).put("settled",settled)
    }
    /** This account's frame now (avatar-frame-choice.js ownFrame), for the frame sheet opened with no page: what was looked
     * up or worn since the sign-in, else the sign-in's [own]. */
    @Synchronized fun own(me:String,own:JSONObject):JSONObject {
        val peer=if(account==me)peers[me] else null
        val f=normal(if(peer!=null)peer.frame else own.opt("frame"))
        return f
    }
    /** This account wore [frame] (the frame sheet): shown at once, as the page showed set_avatar_frame's answer, and looked up
     * again shortly to take the server's word (a frame it refused goes back). */
    @Synchronized fun ownChanged(me:String,frame:JSONObject?) {
        // Worn before any screen asked for frames (the sheet opened first): this account's frames start here.
        if(account==null) { account=me;version.incrementAndGet() }
        if(account!=me)return
        if(frame!=null)peers[me]=Peer(frame,peers[me]?.admin==true)
        version.incrementAndGet();asked[me]=System.currentTimeMillis()-REFRESH_MS+1500
    }
    /** A lock, a sign-out or another account: nothing of this one's contacts stays in memory (the page's onInvalidate). */
    @Synchronized fun forget() { account=null;peers.clear();asked.clear();version.incrementAndGet() }
    private fun refresh(me:String,wanted:List<String>,lookup:(List<String>)->JSONObject?) {
        if(!looking.compareAndSet(false,true))return
        Thread({
            try {
                val r=lookup(wanted) ?: return@Thread // no line: the next draw asks again
                val now=System.currentTimeMillis()
                synchronized(this) {
                    if(account!=me)return@Thread
                    for(k in wanted)asked[k]=now
                    val users=r.optJSONArray("users") ?: JSONArray()
                    for(i in 0 until users.length()) {
                        val u=users.optJSONObject(i) ?: continue
                        val pk=u.opt("pubkey") as? String ?: continue
                        if(pk in wanted)peers[pk]=Peer(u.opt("frame"),u.opt("role")=="admin")
                    }
                    version.incrementAndGet()
                }
                android.util.Log.w("SKAM","frames: ${wanted.size} looked up natively")
            } catch(_:Throwable) { } finally { looking.set(false) }
        },"skam-frames").apply { isDaemon=true }.start()
    }
}
