package com.skammessenger.chats

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.R

/** What the SKAM administration sections read and do (NativeTextPlugin): the server's moderation requests (off Main, [run];
 * a refusal throws with the server's words), a person's card, and the page told to read its state again. */
internal interface AdminSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun request(payload:JSONObject):JSONObject
    fun openPerson(peer:String)
    fun changed()
}

/** Settings → «Жалобы», «Заблокированные» and «Администраторы» natively
 * (moderation.js renderReports / renderBans / renderAdmins), for the operator and the administrators they appoint; the
 * server answers anyone else with nothing. Main thread. */
internal class NativeAdminScreen private constructor(activity:ComponentActivity,private val source:AdminSource,private val kind:String,onClosed:()->Unit):
    NativeSettingsCover(activity,when(kind) { "bans" -> R.string.settings_bans;"admins" -> R.string.settings_admins;"frameshop" -> R.string.settings_frame_shop
        "deletions" -> R.string.settings_deletions;else -> R.string.settings_reports },onClosed) {
    companion object {
        /** [kind]: "reports", "bans", "admins", "frameshop" or "deletions". */
        fun show(activity:ComponentActivity,source:AdminSource,kind:String,onClosed:()->Unit)=NativeAdminScreen(activity,source,kind,onClosed).also { it.mount() }
        private val KEY=Regex("^[A-Za-z0-9_-]{43}$")
        /** A short S.K.A.M ID (server/short-ids.js SHORT_ID_RE). */
        private val SHORT_ID=Regex("^[2-9A-HJKMNP-Z]{6}$")
        private val REASONS=mapOf("spam" to R.string.mod_r_spam,"harassment" to R.string.mod_r_harassment,"impersonation" to R.string.mod_r_impersonation,
            "fraud" to R.string.mod_r_fraud,"child-safety" to R.string.mod_r_child,"illegal-content" to R.string.mod_r_illegal,"other" to R.string.mod_r_other)
        private val TABS=listOf("open" to R.string.mod_tab_open,"reviewed" to R.string.mod_tab_reviewed,"closed" to R.string.mod_tab_closed)
        private var shownStatus="open"
        private val DEL_TABS=listOf("open" to R.string.del_tab_open,"verified" to R.string.del_tab_verified,"completed" to R.string.del_tab_completed,
            "rejected" to R.string.del_tab_rejected)
        private var shownDeletion="open"
        // The offers of server/frame-shop.js, in the order the sheet sells them.
        private val OFFERS=listOf("rare" to R.string.shop_rare,"epic" to R.string.shop_epic,"legendary" to R.string.shop_legendary,
            "rare:still" to R.string.shop_rare_still,"epic:still" to R.string.shop_epic_still,"legendary:still" to R.string.shop_legendary_still,
            "tint" to R.string.shop_tint)
    }
    // Views typed and not saved yet, per offer.
    private val drafts=HashMap<String,String>()
    private var data:JSONObject?=null
    private var loading=true
    private var failed:String?=null
    private var draft=""

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start()=reload()
    private fun reload() {
        loading=true;failed=null;render()
        val payload=when(kind) { "bans" -> JSONObject().put("t","list_app_bans");"admins" -> JSONObject().put("t","moderation_state")
            "frameshop" -> JSONObject().put("t","frame_offers")
            "deletions" -> JSONObject().put("t","list_deletion_requests").put("status",shownDeletion)
            else -> JSONObject().put("t","list_reports").put("status",shownStatus) }
        if(!run(Runnable { val r=runCatching { source.request(payload) }
                main.post { if(isClosed)return@post;loading=false;data=r.getOrNull();failed=r.exceptionOrNull()?.let { it.message ?: s(R.string.safety_offline) };render() } }))close()
    }
    private fun reason(code:String)=REASONS[code]?.let { s(it) } ?: code
    private fun who(p:JSONObject?):String { val name=p?.optString("name").orEmpty().ifBlank { s(R.string.mod_no_name) }
        // The server sends a missing handle as null, which optString reads as "null" (emulator 2026-11-04: «QA Drei  @null»).
        val handle=p?.takeUnless { it.isNull("handle") }?.optString("handle").orEmpty();return if(handle.isNotEmpty())"$name  @$handle" else name }
    // In the app's language (emulator 2026-11-04: an English screen read «4 нояб., 07:58»), in its order too (German
    // «4. Nov., 07:58», English «Nov 4, 07:58» - as the chat's day lines, NativeChatScreen dayPatterns).
    private val whenFormat by lazy { val locale=activity.resources.configuration.locales.get(0)
        java.text.SimpleDateFormat(runCatching { android.text.format.DateFormat.getBestDateTimePattern(locale,"dMMMHHmm") }.getOrDefault("d MMM, HH:mm"),locale) }
    private fun whenText(ts:Long)=whenFormat.format(java.util.Date(ts))
    /** A server change; the list is read again after it. */
    private fun apply(payload:JSONObject,ok:Int) {
        if(busy)return
        busy=true;render()
        if(!run(Runnable { val r=runCatching { source.request(payload) }
                main.post { if(isClosed)return@post;busy=false
                    toast(r.fold({ s(ok) },{ it.message ?: s(R.string.safety_offline) }));if(r.isSuccess)source.changed();reload() } })) { busy=false;render() }
    }
    /** A server change after a question. */
    private fun act(title:String,text:String,yes:String,payload:JSONObject,ok:Int)=confirm(title,text,yes) { apply(payload,ok) }
    /** The account's restriction in SKAM, chosen in one window; [now] is its current level, which the window can also lift. A report's reason goes with it. */
    private fun restrict(pubkey:String,name:String,reason:String?,now:String?) {
        if(busy)return
        val n=name.ifBlank { s(R.string.mod_this_account) }
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(4),ui.dp(20),0) }
        fun choices(items:List<String>,first:Int):android.widget.RadioGroup=android.widget.RadioGroup(activity).apply {
            items.forEachIndexed { i,label -> addView(android.widget.RadioButton(activity).apply { id=android.view.View.generateViewId();text=label;textSize=16f;setTextColor(ui.ink)
                typeface=ui.bodyFont;buttonTintList=android.content.res.ColorStateList.valueOf(ui.accent);setPadding(ui.dp(8),ui.dp(10),0,ui.dp(10));isChecked=i==first }) } }
        val levels=choices(Restriction.LEVELS.map { s(it.second) },Restriction.LEVELS.indexOfFirst { it.first==now }.coerceAtLeast(0))
        val terms=choices(Restriction.TERMS.map { s(it.second) },0)
        box.addView(levels)
        box.addView(ui.text(s(R.string.restrict_term),13f,secondary=true).apply { setPadding(0,ui.dp(10),0,ui.dp(2)) })
        box.addView(terms)
        fun picked(g:android.widget.RadioGroup)=(0 until g.childCount).firstOrNull { (g.getChildAt(it) as android.widget.RadioButton).isChecked } ?: 0
        val d=android.app.AlertDialog.Builder(activity).setTitle(s(R.string.restrict_title,n))
            .setView(android.widget.ScrollView(activity).apply { addView(box) })
            .setPositiveButton(s(R.string.restrict_apply)) { _,_ ->
                val payload=JSONObject().put("t","set_app_ban").put("account",pubkey).put("banned",true).put("level",Restriction.LEVELS[picked(levels)].first)
                Restriction.TERMS[picked(terms)].first?.let { payload.put("days",it) }
                if(!reason.isNullOrEmpty())payload.put("reason",reason)
                apply(payload,R.string.restrict_done) }
            .setNegativeButton(s(R.string.chats_cancel),null)
            .apply { if(now!=null)setNeutralButton(s(R.string.restrict_lift)) { _,_ ->
                apply(JSONObject().put("t","set_app_ban").put("account",pubkey).put("banned",false),R.string.restrict_lifted) } }
            .create()
        d.setOnShowListener { ui.styleDialog(d.window) }
        d.show()
    }
    override fun render() {
        body.removeAllViews()
        // No note over the lists.
        if(kind!="bans" && kind!="admins" && kind!="frameshop")tabs()
        if(kind=="admins")addForm()
        if(loading) { note(s(R.string.mod_loading));return }
        val d=data
        if(d==null) { note(failed ?: s(R.string.safety_offline));group(null).also { row(it,s(R.string.privacy_retry),null,null) { reload() } };return }
        when(kind) { "bans" -> bans(d.optJSONArray("bans"));"admins" -> admins(d.optJSONArray("admins"));"frameshop" -> frameShop(d);"deletions" -> deletions(d)
            else -> reports(d) }
    }
    /** Each offer's videos (0: only bought) and
     * its Google Play product, the code its price is set under in Play Console. */
    private fun frameShop(d:JSONObject) {
        val offers=d.optJSONObject("offers") ?: return
        val card=group(null)
        for((key,name) in OFFERS) {
            val o=offers.optJSONObject(key) ?: continue
            val line=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10)) }
            line.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
                addView(ui.text(s(name),16f));addView(ui.text(s(R.string.shop_product,o.optString("product")),12f,secondary=true).apply { setTextIsSelectable(true) }) },
                LinearLayout.LayoutParams(0,-2,1f))
            line.addView(EditText(activity).apply {
                setText(drafts[key] ?: o.optInt("views").toString());setSingleLine(true);gravity=Gravity.CENTER;setTextColor(ui.ink)
                typeface=ui.bodyFont // UI audit 2026-11-01: the app's Golos, not the system font.
                inputType=android.text.InputType.TYPE_CLASS_NUMBER;contentDescription=s(R.string.shop_views_of,s(name));isEnabled=!busy
                background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=ui.dp(10).toFloat() };setPadding(ui.dp(8),ui.dp(8),ui.dp(8),ui.dp(8))
                addTextChangedListener(object:android.text.TextWatcher {
                    override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                    override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                    override fun afterTextChanged(e:android.text.Editable?) { drafts[key]=e?.toString().orEmpty() }
                })
            },LinearLayout.LayoutParams(ui.dp(76),-2))
            card.addView(line)
        }
        row(group(null),s(R.string.shop_save),null,null,enabled=!busy) { saveViews(offers) }
        if(!d.optBoolean("billing"))note(s(R.string.shop_no_billing))
        if(d.isNull("ads") || d.optString("ads").isEmpty())note(s(R.string.shop_no_ads))
    }
    private fun saveViews(offers:JSONObject) {
        if(busy)return
        val changes=ArrayList<Pair<String,Int>>()
        for((key,text) in drafts) {
            val n=text.trim().toIntOrNull()
            if(n==null || n<0 || n>1000) { toast(s(R.string.shop_bad));return }
            if(n!=offers.optJSONObject(key)?.optInt("views"))changes.add(key to n)
        }
        if(changes.isEmpty()) { toast(s(R.string.shop_saved));return }
        busy=true;render()
        if(!run(Runnable { val r=runCatching { for((key,n) in changes)source.request(JSONObject().put("t","set_frame_offer_views").put("offer",key).put("views",n)) }
                main.post { if(isClosed)return@post;busy=false
                    r.fold({ drafts.clear();toast(s(R.string.shop_saved)) },{ toast(it.message ?: s(R.string.safety_offline)) });reload() } })) { busy=false;render() }
    }
    private fun tabs() {
        val open=(data?.opt("open") as? Number)?.toInt() ?: 0
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(0,ui.dp(12),0,0) }
        val deletionTabs=kind=="deletions"
        for((status,label) in if(deletionTabs)DEL_TABS else TABS) {
            val on=status==(if(deletionTabs)shownDeletion else shownStatus)
            row.addView(ui.text(s(label)+if(status=="open" && open>0)" · $open" else "",14f).apply {
                setPadding(ui.dp(14),ui.dp(8),ui.dp(14),ui.dp(8));if(on)setTextColor(NativeChatListView.ACCENT_INK)
                background=GradientDrawable().apply { setColor(if(on)ui.accent else ui.surface2);cornerRadius=ui.dp(16).toFloat() }
                isClickable=true;setOnClickListener { if(!on && !busy) { if(deletionTabs)shownDeletion=status else shownStatus=status;reload() } }
            },LinearLayout.LayoutParams(-2,-2).apply { rightMargin=ui.dp(8) })
        }
        body.addView(row)
    }
    /** The website's account deletion requests - the account each names, whom to answer, the answer to copy,
     * where it stands. Nothing here deletes an account: an account is deleted from itself (the answer says how), never because
     * of a handle or an email alone. */
    private fun deletions(d:JSONObject) {
        val list=d.optJSONArray("requests") ?: JSONArray()
        if(list.length()==0) { note(s(R.string.del_none));return }
        for(i in 0 until list.length()) {
            val r=list.optJSONObject(i) ?: continue
            val id=r.optString("id");val ref=r.optString("account");val email=r.optString("email")
            val user=r.optJSONObject("user");val pk=user?.optString("pubkey").orEmpty()
            val card=group(null)
            card.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(4))
                addView(ui.text(ref,16f,true).apply { setTextIsSelectable(true) },LinearLayout.LayoutParams(0,-2,1f))
                addView(ui.text(whenText(r.optLong("created")),13f,secondary=true)) })
            if(KEY.matches(pk))row(card,s(R.string.del_account)+": "+who(user),null,null) { source.openPerson(pk) }
            else card.addView(ui.text(s(R.string.del_not_found),14f,secondary=true).apply { setPadding(ui.dp(14),ui.dp(4),ui.dp(14),ui.dp(4)) })
            card.addView(ui.text(s(R.string.del_email)+": "+email,15f).apply { setTextIsSelectable(true);setPadding(ui.dp(14),ui.dp(4),ui.dp(14),ui.dp(8)) })
            row(card,s(R.string.del_copy),null,null) {
                activity.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("SKAM",s(R.string.del_answer,ref,id)))
                toast(s(R.string.del_copied)) }
            val next=if(r.optString("status")=="open")listOf("verified" to R.string.del_mark_verified,"completed" to R.string.del_mark_completed,"rejected" to R.string.del_mark_rejected)
                else listOf("open" to R.string.del_mark_open)
            for((status,label) in next)row(card,s(label),null,null,enabled=!busy,danger=status=="rejected") { setDeletion(id,status) }
        }
    }
    private fun setDeletion(id:String,status:String) {
        if(busy)return
        busy=true;render()
        if(!run(Runnable { val res=runCatching { source.request(JSONObject().put("t","set_deletion_request_status").put("id",id).put("status",status)) }
                main.post { if(isClosed)return@post;busy=false
                    if(res.isFailure)toast(res.exceptionOrNull()?.message ?: s(R.string.safety_offline)) else source.changed();reload() } })) { busy=false;render() }
    }
    private fun reports(d:JSONObject) {
        val list=d.optJSONArray("reports") ?: JSONArray()
        if(list.length()==0) { note(s(when(shownStatus) { "open" -> R.string.mod_none_open;"reviewed" -> R.string.mod_none_reviewed;else -> R.string.mod_none_closed }));return }
        for(i in 0 until list.length()) {
            val r=list.optJSONObject(i) ?: continue
            val subject=r.optJSONObject("subject");val reporter=r.optJSONObject("reporter")
            val card=group(null)
            card.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(4))
                addView(ui.text(reason(r.optString("reason")),16f,true),LinearLayout.LayoutParams(0,-2,1f))
                addView(ui.text(whenText(r.optLong("created")),13f,secondary=true)) })
            val against=r.optInt("againstSubject",1)
            val extra=listOfNotNull(if(against>1)s(R.string.mod_count,against) else null,if(r.optBoolean("subjectBlocked"))Restriction.name(activity,r.optString("subjectLevel").takeIf { !r.isNull("subjectLevel") && it.isNotEmpty() } ?: "full") else null).joinToString(" · ")
            row(card,s(R.string.mod_against)+": "+who(subject),extra.ifEmpty { null },null) { subject?.optString("pubkey")?.takeIf { KEY.matches(it) }?.let(source::openPerson) }
            row(card,s(R.string.mod_from)+": "+who(reporter),null,null) { reporter?.optString("pubkey")?.takeIf { KEY.matches(it) }?.let(source::openPerson) }
            // A report holds no description since 2026-12-01 (as Signal's); an older one still shows its own.
            r.optString("detail").takeIf { it.isNotBlank() }?.let { card.addView(ui.text(it,15f).apply { setPadding(ui.dp(14),ui.dp(6),ui.dp(14),ui.dp(10)) }) }
            said(card,r.optJSONArray("messages"),subject,reporter)
            val id=r.opt("id")
            val next=when(r.optString("status")) { "open" -> listOf("reviewed" to R.string.mod_to_reviewed,"closed" to R.string.mod_to_closed)
                "reviewed" -> listOf("closed" to R.string.mod_to_closed,"open" to R.string.mod_to_open);else -> listOf("open" to R.string.mod_to_open) }
            for((status,label) in next) row(card,s(label),null,null,enabled=!busy) {
                if(busy)return@row
                busy=true;render()
                if(!run(Runnable { val res=runCatching { source.request(JSONObject().put("t","set_report_status").put("report",id).put("status",status)) }
                        main.post { if(isClosed)return@post;busy=false;if(res.isFailure)toast(res.exceptionOrNull()?.message ?: s(R.string.safety_offline)) else source.changed();reload() } })) { busy=false;render() }
            }
            val pk=subject?.optString("pubkey").orEmpty()
            // An older server names no level: a block there is the whole one.
            val level=if(r.optBoolean("subjectBlocked")) r.optString("subjectLevel").takeIf { !r.isNull("subjectLevel") && it.isNotEmpty() } ?: "full" else null
            if(KEY.matches(pk))row(card,level?.let { s(R.string.restrict_now,Restriction.name(activity,it)) } ?: s(R.string.restrict_skam),null,null,enabled=!busy,danger=level==null) {
                restrict(pk,subject?.optString("name").orEmpty(),r.optString("reason"),level) }
        }
    }
    /** The chat's last messages the reporter's phone sent with the report, each with its author and time. */
    private fun said(card:LinearLayout,list:JSONArray?,subject:JSONObject?,reporter:JSONObject?) {
        if(list==null || list.length()==0)return
        card.addView(ui.text(s(R.string.mod_messages),13f,secondary=true).apply { setPadding(ui.dp(14),0,ui.dp(14),ui.dp(2)) })
        for(i in 0 until list.length()) {
            val m=list.optJSONObject(i) ?: continue
            val author=(if(m.optString("from")=="subject")subject else reporter)?.optString("name").orEmpty().ifBlank { s(R.string.mod_no_name) }
            val media=when(m.optString("kind")) { "text" -> null;"photo","album" -> s(R.string.chats_photo);"voice" -> s(R.string.chats_voice_message)
                "gif" -> s(R.string.chats_gif);else -> s(R.string.chats_file) }
            val body=listOfNotNull(media,m.optString("text").takeIf { it.isNotEmpty() }).joinToString(": ")
            card.addView(ui.text(whenText(m.optLong("at"))+" · "+author+"\n"+body,14f).apply { setTextIsSelectable(true)
                setPadding(ui.dp(14),ui.dp(4),ui.dp(14),if(i==list.length()-1)ui.dp(10) else ui.dp(4)) })
        }
    }
    /** Off Main: an account by its key, its short S.K.A.M ID (as the app shows it, GE9UCC) or its nickname, in the order of
     * «Найти пользователя». */
    private fun lookup(raw:String):Pair<String,String> {
        if(KEY.matches(raw))return raw to ""
        fun user(reply:JSONObject)=reply.optJSONObject("user")?.let { u -> u.optString("pubkey").takeIf { KEY.matches(it) }?.let { it to u.optString("name") } }
        val code=raw.removePrefix("#").removePrefix("~").replace(Regex("[\\s-]"),"").uppercase()
        if(SHORT_ID.matches(code))user(source.request(JSONObject().put("t","find_by_short_id").put("code",code)))?.let { return it }
        return user(source.request(JSONObject().put("t","find_by_handle").put("handle",raw.lowercase()))) ?: throw IllegalStateException(s(R.string.mod_no_such))
    }
    private fun bans(list:JSONArray?) {
        if(list==null || list.length()==0) { note(s(R.string.mod_no_bans));return }
        val card=group(null)
        for(i in 0 until list.length()) {
            val b=list.optJSONObject(i) ?: continue
            val pk=b.optString("pubkey");if(!KEY.matches(pk))continue
            val level=b.optString("level").takeIf { !b.isNull("level") && it.isNotEmpty() } ?: "full"
            val until=if(b.isNull("until"))0L else b.optLong("until")
            val sub=listOfNotNull(Restriction.name(activity,level),whenText(b.optLong("banned"))+(if(until>0)" – "+whenText(until) else ""),
                b.optString("reason").takeIf { !b.isNull("reason") && it.isNotEmpty() }?.let(::reason),
                b.optString("by").takeIf { it.isNotEmpty() }).joinToString(" · ")
            row(card,who(b),sub,null,enabled=!busy) { restrict(pk,b.optString("name"),b.optString("reason").takeIf { !b.isNull("reason") && it.isNotEmpty() },level) }
        }
    }
    private fun admins(list:JSONArray?) {
        if(list==null || list.length()==0) { note(s(R.string.mod_no_admins));return }
        val card=group(null)
        for(i in 0 until list.length()) {
            val a=list.optJSONObject(i) ?: continue
            val pk=a.optString("pubkey");if(!KEY.matches(pk))continue
            val n=a.optString("name")
            row(card,who(a),s(R.string.mod_granted)+" "+whenText(a.optLong("granted")),null,enabled=!busy) {
                act(s(R.string.mod_revoke_title,if(n.isBlank())"" else s(R.string.mod_at,n)),s(R.string.mod_revoke_text),s(R.string.mod_revoke),
                    JSONObject().put("t","set_app_admin").put("account",pk).put("admin",false),R.string.mod_revoked) }
        }
    }
    private fun addForm() {
        val card=group(R.string.mod_add)
        val input=EditText(activity).apply {
            setText(draft);hint=s(R.string.mod_add_hint);setSingleLine(true);setTextColor(ui.ink);setHintTextColor(ui.muted);background=null
            typeface=ui.bodyFont // UI audit 2026-11-01: the app's Golos, not the system font.
            setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object:android.text.TextWatcher {
                override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun afterTextChanged(e:android.text.Editable?) { draft=e?.toString().orEmpty() }
            })
        }
        card.addView(input,LinearLayout.LayoutParams(-1,-2))
        row(card,s(R.string.mod_appoint),null,null,enabled=!busy) {
            val raw=draft.trim().removePrefix("@")
            if(raw.isEmpty()) { input.requestFocus();return@row }
            busy=true;render()
            if(!run(Runnable { val found=runCatching { lookup(raw) }
                main.post { if(isClosed)return@post;busy=false;render()
                    found.fold({ (pk,name) -> act(s(R.string.mod_appoint_title,name.ifBlank { s(R.string.mod_this_account) }),s(R.string.mod_appoint_text),s(R.string.mod_appoint),
                        JSONObject().put("t","set_app_admin").put("account",pk).put("admin",true),R.string.mod_appointed);draft="" },
                        { toast(it.message ?: s(R.string.safety_offline)) }) } })) { busy=false;render() }
        }
    }
}
