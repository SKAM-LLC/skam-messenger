package com.skammessenger.chats

/** The composer's emoji panel sets, as the page's (public/js/emoji.js EMOJI_TABS): «2000-е» are text smileys, inserted as text. */
internal object ChatEmoji {
    class Tab(val id:String,val label:Int,val items:List<String>,val text:Boolean=false)
    val TABS=listOf(
        Tab("smileys",com.skammessenger.R.string.emoji_smileys,listOf(
            "😀","😃","😄","😁","😆","😅","🤣","😂","🙂","🙃",
            "😉","😊","😇","🥰","😍","🤩","😘","😗","😚","😙",
            "😋","😛","😜","🤪","😝","🤑","🤗","🤭","🤫","🤔",
            "🤐","🤨","😐","😑","😶","😏","😒","🙄","😬","😌",
            "😔","😪","🤤","😴","😷","🤒","🤕","🥴","😵","🤯",
            "🥳","😎","🤓","🧐","😕","😟","🙁","😮","😯","😲",
            "😳","🥺","😦","😧","😨","😰","😥","😢","😭","😱",
            "😖","😣","😞","😓","😩","😫","🥱","😤","😡","😠",
            "🤬","😈","👿","💀","☠️","💩","🤡","👻","👽","🤖")),
        Tab("gestures",com.skammessenger.R.string.emoji_gestures,listOf(
            "👍","👎","👌","🤌","✌️","🤞","🤟","🤘","🤙","👈",
            "👉","👆","👇","☝️","✋","🤚","🖐️","🖖","👋","🤝",
            "🙏","✊","👊","🤛","🤜","👏","🙌","👐","🤲","💪",
            "❤️","🧡","💛","💚","💙","💜","🖤","🤍","💔","💯")),
        Tab("things",com.skammessenger.R.string.emoji_things,listOf(
            "🔥","⭐","🌟","✨","⚡","💥","💫","🎉","🎊","🎈",
            "🎁","🏆","🥇","🎮","🕹️","👾","🎬","🎵","🎶","📺",
            "💻","📱","⌨️","🖥️","🔒","🔑","🛡️","⚙️","🔧","📡",
            "☕","🍕","🍔","🍟","🌮","🍺","🍻","🥂","🍿","🍩",
            "🚀","🛸","🌙","☀️","🌈","❄️","🌊","🍀","🌵","🐈")),
        Tab("retro",com.skammessenger.R.string.emoji_retro,listOf(
            ":)",":-)",":D",":-D","=)","^_^",":P",":-P",";)",";-)",
            ":(",":-(",":'(",">:(",":|",":-|",":O",":-O","8)","B)",
            "xD","XD",":3","<3","</3","*_*","o_O","O_o","-_-","T_T",
            "\\m/","\\o/","orz","(y)","(n)",":-*",":-X",":-/",":-\\","=^.^=",
            "¯\\_(ツ)_/¯","( ͡° ͜ʖ ͡°)","(╯°□°)╯","ಠ_ಠ","(¬_¬)","(・_・)","(>_<)","\\(^o^)/"),text=true)
    )
    /** The set last chosen (the page's S.emojiTab: for the app's run). */
    var last="smileys"
    /** The emoji used last on this phone, newest first (at most 32), as a tab of
     * their own before the sets - the phone's own preferences, nothing leaves it. */
    private const val RECENT_MAX=32
    private fun prefs(context:android.content.Context)=context.getSharedPreferences("skam_emoji",android.content.Context.MODE_PRIVATE)
    fun recent(context:android.content.Context):List<String> =
        prefs(context).getString("recent","").orEmpty().split('\n').filter { it.isNotEmpty() }.take(RECENT_MAX)
    fun used(context:android.content.Context,item:String) {
        if(item.isEmpty() || '\n' in item)return
        val next=(listOf(item)+(recent(context)-item)).take(RECENT_MAX)
        prefs(context).edit().putString("recent",next.joinToString("\n")).apply()
    }
    /** «Недавние» first when something was used, then the sets. */
    fun tabs(context:android.content.Context):List<Tab> = recent(context).let { r ->
        if(r.isEmpty())TABS else listOf(Tab("recent",com.skammessenger.R.string.emoji_recent,r))+TABS }
}
