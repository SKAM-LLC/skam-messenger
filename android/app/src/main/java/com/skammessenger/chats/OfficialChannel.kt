package com.skammessenger.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.core.content.ContextCompat
import org.json.JSONObject
import com.skammessenger.R

/** «S.K.A.M — official», SKAM's one channel, where its news are published - from the server only
 * (server/official-channel.js, official_posts), the same for every account, so
 * a new one has it from its first sign-in. It is listed among the chats at its newest post's time. What this account has of it is kept in its vault settings under "nk_official" (a native key the page never sees):
 * the newest post time it has read, and whether the first entry's show has played. Pure apart from [avatar] (JVM-tested). */
internal object OfficialChannel {
    const val KEY="official"
    /** «S.K.A.M - news», the same in every language (no check, no «official» line). */
    const val NAME="S.K.A.M - news"
    const val SETTING="nk_official"
    /** The chats' search finds it by «SKAM», «S.K.A.M» or «news» (owner: a channel left is found there and joined again):
     * the query's letters and digits only, against the name's. */
    fun matches(query:String):Boolean {
        val q=query.lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }
        return q.length>=2 && "skamnews".contains(q)
    }

    /** A post of SKAM's in the app's language; [cover]: the «S.K.A.M 2.0» picture above it. */
    data class Post(val id:String,val ts:Long,val title:String,val text:String,val cover:Boolean=false)
    /** The server's posts (official_posts) in [lang]: Russian for ru, uk and be, English otherwise (or when a post has no
     * Russian). Oldest first; anything malformed is left out; at most 200. A later post counts as unread. */
    fun posts(raw:Any?,lang:String):List<Post> {
        val a=raw as? org.json.JSONArray ?: return emptyList()
        val key=if(lang in setOf("ru","uk","be"))"ru" else "en"
        val out=ArrayList<Post>()
        for(i in 0 until minOf(a.length(),200)) {
            val o=a.optJSONObject(i) ?: continue
            val id=o.optString("id");val at=(o.opt("at") as? Number)?.toLong() ?: continue
            val words=o.optJSONObject(key) ?: o.optJSONObject("en") ?: continue
            val title=words.optString("title").trim().take(120);val text=words.optString("text").trim().take(4000)
            if(!Regex("[a-z0-9-]{1,40}").matches(id) || at<=0 || title.isEmpty() || text.isEmpty())continue
            out.add(Post(id,at,title,text,o.optBoolean("cover",false)))
        }
        return out.sortedWith(compareBy({ it.ts },{ it.id }))
    }

    /** [read]: the time of the newest post this account has seen; [played]: the first entry's show is over for it; [left]: it
     * left the channel (not listed, found by the search); [notify]: notifications of new posts on. The last two are the
     * server's (official_member), kept here as it last said them. */
    data class State(val read:Long=0L,val played:Boolean=false,val left:Boolean=false,val notify:Boolean=false)
    fun of(raw:Any?):State {
        val o=raw as? JSONObject ?: return State()
        return State(o.optLong("read",0L).coerceAtLeast(0L),o.optBoolean("played",false),o.optBoolean("left",false),o.optBoolean("notify",false))
    }
    fun json(s:State):JSONObject=JSONObject().put("read",s.read).put("played",s.played).put("left",s.left).put("notify",s.notify)
    /** Unread posts; none while it is left. */
    fun unread(s:State,posts:List<Post>)=if(s.left)0 else posts.count { it.ts>s.read }
    /** The channel opened: every post read, the show played. */
    fun opened(s:State,posts:List<Post>)=s.copy(read=maxOf(s.read,posts.maxOfOrNull { it.ts } ?: 0L),played=true)
    /** The server's word on this account ({left, notify}); a malformed one changes nothing. */
    fun withServer(s:State,me:JSONObject?):State {
        val left=me?.opt("left") as? Boolean ?: return s;val notify=me.opt("notify") as? Boolean ?: return s
        return s.copy(left=left,notify=notify && !left)
    }
    /** What the channel's foot offers: [JOIN] when left, [NOTIFY] while notifications are off, nothing once they are on. */
    enum class Foot { JOIN, NOTIFY, NONE }
    fun foot(s:State)=when { s.left -> Foot.JOIN;!s.notify -> Foot.NOTIFY;else -> Foot.NONE }

    /** Its picture: SKAM's mark in the theme's start colours (the splash's), on a round ground. Main or any thread. */
    fun avatar(context:Context,side:Int):Bitmap {
        val p=SkamTheme.current(context)
        val bmp=Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888)
        val c=Canvas(bmp);val r=side/2f
        val ground=SkamTheme.launchGround(p)
        val lighter=android.graphics.Color.rgb(minOf(255,android.graphics.Color.red(ground)+14),minOf(255,android.graphics.Color.green(ground)+22),
            minOf(255,android.graphics.Color.blue(ground)+18))
        c.drawCircle(r,r,r,Paint(Paint.ANTI_ALIAS_FLAG).apply { shader=RadialGradient(r,r*0.9f,r,lighter,ground,Shader.TileMode.CLAMP) })
        ContextCompat.getDrawable(context,R.drawable.skam_launch_mark)?.mutate()?.let { d ->
            // The mark's drawing fills about 62% of its box; the box is set so the mark is about 70% of the circle.
            val box=(side*1.13f).toInt();val o=(side-box)/2
            d.setBounds(o,o,o+box,o+box);d.setTint(SkamTheme.launchInk(p));d.draw(c)
        }
        return bmp
    }
}
