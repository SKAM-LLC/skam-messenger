package com.skammessenger.chats

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.R

/** «Оформление чатов» kept natively. The same two things the page keeps for this phone, not for an account: the
 * colour of the own messages and the text size of the chat (chat backgrounds are gone since 2026-10-28). While the page is
 * there it stays the owner and every read of its state is kept here too, so the look goes on without the page. Pure apart
 * from [prefs] and [state]'s labels (JVM-tested through [Store]). */
internal object ChatLook {
    /** Where the look is kept: the app's own preferences on a phone, a map in the tests. */
    interface Store { fun get(key:String):String?;fun put(color:String,scale:String):Boolean }
    private const val PREFS="skam-chat-look"
    fun prefs(context:Context):Store=object:Store {
        private val p=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
        override fun get(key:String)=p.getString(key,null)
        override fun put(color:String,scale:String)=p.edit().putString("color",color).putString("scale",scale).commit()
    }
    /** The page's COLORS (chat-appearance.js), in its order: id to the bubble colour (null: the theme's). */
    private val COLORS=linkedMapOf<String,String?>("default" to null,"blue" to "#244965","green" to "#245548","purple" to "#4f396a","terracotta" to "#643b2b")
    private const val UNDO_MS=6_500L

    data class Look(val color:String="default",val scale:Double=1.0)

    /** As the page's setChatTextScale: 0.7-2.0, one decimal. */
    fun clampScale(v:Double):Double=if(!v.isFinite())1.0 else Math.round(v.coerceIn(0.7,2.0)*10)/10.0
    fun knownColor(id:String)=COLORS.containsKey(id)

    fun read(store:Store):Look {
        val color=store.get("color")?.takeIf { knownColor(it) } ?: "default"
        val scale=store.get("scale")?.toDoubleOrNull() ?: 1.0
        return Look(color,clampScale(scale))
    }
    private fun write(store:Store,look:Look):Boolean=knownColor(look.color) && store.put(look.color,clampScale(look.scale).toString())
    private fun keep(store:Store,next:Look) { if(next!=read(store))write(store,next) }
    /** The page's own state as it answered (appearance(): {color, scale, ...}), kept for a start without the page. */
    fun keepFromPage(store:Store,state:JSONObject?) {
        val color=state?.optString("color")?.takeIf { knownColor(it) } ?: return
        val scale=state.optDouble("scale",Double.NaN).takeIf { it.isFinite() } ?: return
        keep(store,Look(color,clampScale(scale)))
    }
    /** The look a chat took from the page (chatLookForNative: the bubble colour itself, not its name), kept the same way. */
    fun keepFromChat(store:Store,look:JSONObject?) {
        val hex=look?.optString("color") ?: return
        val color=if(hex.isEmpty())"default" else COLORS.entries.firstOrNull { it.value.equals(hex,ignoreCase=true) }?.key ?: return
        val scale=look.optDouble("scale",Double.NaN).takeIf { it.isFinite() } ?: return
        keep(store,Look(color,clampScale(scale)))
    }

    /** The screen's state, the page's appearanceState() shape. */
    fun state(context:Context):JSONObject {
        val look=read(prefs(context))
        val labels=mapOf("default" to R.string.look_bg_default,"blue" to R.string.theme_blue,"green" to R.string.look_color_green,
            "purple" to R.string.theme_violet,"terracotta" to R.string.look_color_warm)
        val colors=JSONArray()
        for((id,hex) in COLORS)colors.put(JSONObject().put("id",id).put("label",context.getString(labels.getValue(id))).put("color",hex ?: ""))
        return JSONObject().put("color",look.color).put("background","default").put("scale",look.scale).put("photo",false).put("colors",colors)
    }
    /** What a chat takes (the page's chatLookForNative): the bubble colour ("" for the theme's), the background, the text size. */
    fun chatLook(store:Store):JSONObject { val look=read(store)
        return JSONObject().put("color",COLORS[look.color] ?: "").put("background","default").put("scale",look.scale) }

    /** A change from the screen ({color} and/or {scale}); false when nothing valid was asked or it was not kept. */
    fun change(store:Store,change:JSONObject):Boolean {
        val was=read(store)
        val color=change.optString("color","").takeIf { knownColor(it) }
        val scale=change.optDouble("scale",Double.NaN).takeIf { it.isFinite() }
        if(color==null && scale==null)return false
        return write(store,Look(color ?: was.color,scale?.let(::clampScale) ?: was.scale))
    }

    /** The look before a reset, for its «Вернуть» (as the page's undoLook: never kept past a lock). */
    @Volatile private var undo:Pair<Look,Long>?=null
    fun forgetUndo() { undo=null }
    fun reset(store:Store,now:Long=System.currentTimeMillis()):Boolean {
        // A second reset while the first can still be undone would lose the look it keeps.
        undo?.let { if(now-it.second<UNDO_MS)return false }
        val was=read(store)
        if(!write(store,Look()))return false
        undo=was to now
        return true
    }
    fun undo(store:Store,now:Long=System.currentTimeMillis()):Boolean {
        val before=undo;undo=null
        if(before==null || now-before.second>=UNDO_MS)return false
        return write(store,before.first)
    }
}
