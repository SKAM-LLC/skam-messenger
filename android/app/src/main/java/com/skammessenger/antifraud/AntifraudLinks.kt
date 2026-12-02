package com.skammessenger.antifraud

import java.util.Locale

/**
 * What a network
 * cannot know - whether a link's site is the one its name pretends to be, and whether a file installs a program. Checked in
 * every chat, from contacts too (an account can be stolen). Only a warning for the person who got it; nothing leaves the phone.
 */
internal object AntifraudLinks {
    enum class Reason { PUNYCODE, MIXED_SCRIPT, LOOKALIKE, SHORTENER, IP_HOST, APK_LINK, PROGRAM_FILE }
    /** [pretends]: the brand as Cyrillic texts name it, [pretendsLatin] as the others do. */
    class Finding(val reason:Reason,val host:String?,val pretends:String?,val pretendsLatin:String?=pretends)

    /** Brands scams imitate, with the sites that are really theirs (a host is theirs when it is one of them or ends with
     * "."+one of them). A host naming the brand in its own name ([token]) but not theirs is a look-alike. */
    private class Brand(val name:String,val tokens:List<String>,val official:List<String>,val latin:String=name)
    private val brands=listOf(
        Brand("ПриватБанк",listOf("privat","privat24","privatbank"),listOf("privatbank.ua","privat24.ua"),"PrivatBank"),
        Brand("monobank",listOf("monobank","mono-bank","monobnk"),listOf("monobank.ua","monobank.com.ua")),
        Brand("Ощадбанк",listOf("oschad","oshchad"),listOf("oschadbank.ua"),"Oschadbank"),
        Brand("Нова Пошта",listOf("novaposhta","nova-poshta","novapochta","novaposta","nova-pochta"),listOf("novaposhta.ua","novapost.com","novaposhta.com"),"Nova Poshta"),
        Brand("Укрпошта",listOf("ukrposhta","ukrpost"),listOf("ukrposhta.ua"),"Ukrposhta"),
        Brand("OLX",listOf("olx"),listOf("olx.ua","olx.pl","olx.kz","olx.uz","olx.ro","olx.pt","olx.bg","olx.com")),
        Brand("Prom",listOf("prom-ua","promua"),listOf("prom.ua")),
        Brand("Rozetka",listOf("rozetka"),listOf("rozetka.com.ua","rozetka.ua")),
        Brand("Дія",listOf("diia","diya"),listOf("diia.gov.ua","gov.ua"),"Diia"),
        Brand("Сбербанк",listOf("sberbank","sber-bank"),listOf("sberbank.ru","sber.ru","sberbank.com"),"Sberbank"),
        Brand("Т-Банк",listOf("tinkoff","tbank"),listOf("tinkoff.ru","tbank.ru"),"T-Bank"),
        Brand("Госуслуги",listOf("gosuslugi","gosuslug"),listOf("gosuslugi.ru"),"Gosuslugi"),
        Brand("Avito",listOf("avito"),listOf("avito.ru")),
        Brand("Kaspi",listOf("kaspi"),listOf("kaspi.kz")),
        Brand("PayPal",listOf("paypal"),listOf("paypal.com","paypal.me")),
        Brand("Binance",listOf("binance"),listOf("binance.com","binance.info")),
        Brand("Bybit",listOf("bybit"),listOf("bybit.com")),
        Brand("Tonkeeper",listOf("tonkeeper"),listOf("tonkeeper.com")),
        Brand("Telegram",listOf("telegram","telegramm"),listOf("telegram.org","telegram.me","t.me","telegra.ph")),
        Brand("SKAM",listOf("skammessenger","skam-messenger"),listOf("skammessenger.com")),
        Brand("Steam",listOf("steamcommunity","steampowered","steamcommunlty"),listOf("steamcommunity.com","steampowered.com")),
    )
    private val shorteners=setOf("bit.ly","cutt.ly","tinyurl.com","t.ly","is.gd","clck.ru","goo.su","shorturl.at","rebrand.ly",
        "ow.ly","rb.gy","v.gd","u.to","tiny.cc","s.id","qps.ru","bit.do","lnkd.in","surl.li","shorter.me")
    private val programExt=setOf("apk","xapk","apks","apkm","exe","msi","bat","cmd","scr","vbs","js","jar")
    /** Endings of file names that look like hosts («фото.jpg»): a «host» without a scheme or a path ending so is text. */
    private val fileExt=setOf("jpg","jpeg","png","gif","webp","heic","pdf","doc","docx","txt","rtf","odt","xls","xlsx","csv","ppt",
        "pptx","zip","rar","7z","mp3","mp4","mov","avi","mkv","wav","ogg","json","xml","html","htm","kt","java","py","md","log")
    /** Second-level suffixes under which the name is the third label (privat.com.ua's name is «privat»). */
    private val suffix2=setOf("com.ua","org.ua","net.ua","gov.ua","in.ua","kiev.ua","co.ua","com.ru","org.ru","net.ru","co.uk",
        "org.uk","com.kz","com.pl","com.br","co.in")

    private val hostRx=Regex("(?i)(?:https?://)?((?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,61}[\\p{L}\\p{N}])?\\.)+(?:[\\p{L}]{2,24}|xn--[a-z0-9-]{2,59}))(?::\\d{1,5})?(/[^\\s]*)?")
    private val ipRx=Regex("(?i)(?:https?://)((?:\\d{1,3}\\.){3}\\d{1,3})(?::\\d{1,5})?(/\\S*)?")

    /** What is wrong with the links in [text], at most one finding a host. */
    fun links(text:String):List<Finding> {
        val out=ArrayList<Finding>()
        ipRx.findAll(text).forEach { out.add(Finding(Reason.IP_HOST,it.groupValues[1],null)) }
        val seen=HashSet<String>()
        for(m in hostRx.findAll(text)) {
            val host=m.groupValues[1].lowercase(Locale.ROOT).trimEnd('.')
            val path=m.groupValues[2]
            // A bare «word.word» without a scheme or a path is often just text («т.е.», «file.txt»): taken only with a
            // known top-level domain shape (letters, at least two) and not a program file's name.
            val tld=host.substringAfterLast('.')
            if(!m.value.startsWith("http",true) && path.isEmpty() && (tld in programExt || tld in fileExt))continue
            if(!seen.add(host))continue
            check(host,path)?.let { out.add(it) }
        }
        return out
    }

    private fun check(host:String,path:String):Finding? {
        if(path.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT).endsWith(".apk"))return Finding(Reason.APK_LINK,host,null)
        if(host.split('.').any { it.startsWith("xn--") })return Finding(Reason.PUNYCODE,host,null)
        if(host.split('.').any { mixedScript(it) })return Finding(Reason.MIXED_SCRIPT,host,null)
        if(host in shorteners)return Finding(Reason.SHORTENER,host,null)
        if(brands.any { b -> b.official.any { host==it || host.endsWith(".$it") } })return null
        val name=registrableName(host);val squashed=name.replace("-","")
        val parts=name.split('-','_')
        // A short token only as a whole part of the name («olx-pay», not «toolxpert»); a long one anywhere in it.
        fun names(t:String)=if(t.length>=5)(name.contains(t) || squashed.contains(t.replace("-",""))) else t in parts
        return brands.firstOrNull { b -> b.tokens.any { t -> names(t) || near(name,t) } }?.let { Finding(Reason.LOOKALIKE,host,it.name,it.latin) }
    }

    /** The label that names the site: «privat-24-bonus» of privat-24-bonus.top, «privat» of privat.com.ua. */
    private fun registrableName(host:String):String {
        val l=host.split('.')
        if(l.size>=3 && l.takeLast(2).joinToString(".") in suffix2)return l[l.size-3]
        return if(l.size>=2)l[l.size-2] else host
    }

    /** One letter changed, added or dropped (rnonobank, monobnak are two; privatbnk is one): a typo-squat of a long token. */
    private fun near(a:String,b:String):Boolean {
        if(b.length<6 || kotlin.math.abs(a.length-b.length)>1 || a==b)return false
        var i=0;var j=0;var edits=0
        while(i<a.length && j<b.length) {
            if(a[i]==b[j]) { i++;j++;continue }
            if(++edits>1)return false
            when { a.length>b.length -> i++ ; a.length<b.length -> j++ ; else -> { i++;j++ } }
        }
        return edits+(a.length-i)+(b.length-j)<=1
    }

    private fun mixedScript(label:String):Boolean {
        var latin=false;var cyrillic=false
        label.codePoints().forEach { cp -> when(Character.UnicodeScript.of(cp)) {
            Character.UnicodeScript.LATIN -> latin=true
            Character.UnicodeScript.CYRILLIC -> cyrillic=true
            else -> {} } }
        return latin && cyrillic
    }

    /** A file that installs or runs a program ([name] as sent), or one dressed as something else («фото.jpg.apk»). */
    fun file(name:String):Finding? {
        val n=name.trim().lowercase(Locale.ROOT)
        val ext=n.substringAfterLast('.',"")
        return if(ext in programExt)Finding(Reason.PROGRAM_FILE,null,null) else null
    }
}
