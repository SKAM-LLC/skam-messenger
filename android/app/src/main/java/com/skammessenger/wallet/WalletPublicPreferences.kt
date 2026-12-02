package com.skammessenger.wallet

import android.content.Context
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.demand
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Worker-only public/advisory legacy preferences. Routes are syntax, never owner
 * authentication, signing admission, FULL capture or producer-retirement proof.
 * Each operation rereads disk under the common root lease; no preference cache. */
internal class WalletPublicPreferences private constructor(
    paths: Pair<File, File>, private val afterFinish: (AtomicFile) -> Unit
) {
    constructor(context: Context) : this(contextPaths(context), {})

    private val root = storage { worker(); paths.first.absoluteFile }
    private val directory = storage { paths.second.absoluteFile }

    // Point 34 (audit 2026-10-20): these files are phone-wide and outlive an account's erase; their keys named the account
    // and its wallet address in plain text («owner:0x…»), a trace of a hidden account. Now the key is its SHA-256; an entry
    // under the old plain key is still read, and moves to the hashed one at the next save.
    fun selection(owner: String, ethereum: String): Set<String> = access {
        val key = route(owner, ethereum)
        val values = read("wallet-gift-selection")
        if (values.containsKey(hashed(key))) selected(values, hashed(key)) else selected(values, key)
    }

    fun saveSelection(owner: String, ethereum: String, assets: Set<String>): Unit = access {
        val key = route(owner, ethereum)
        demand(assets.size <= MAX_SET && assets.all { it in mainAssets }, VaultError.INVALID)
        val values = read("wallet-gift-selection")
        selected(values, key) // Never repair an existing malformed selected key.
        selected(values, hashed(key))
        values.remove(key)
        values[hashed(key)] = assets.toSet()
        write("wallet-gift-selection", values)
    }

    /** Legacy opens is an Int in 0..9. Zero prompts, then advances modulo ten. */
    fun nextReminder(ethereum: String): Boolean = access {
        address(ethereum)
        val plain = "$ethereum-opens"; val key = hashed(plain)
        val values = read("wallet-reminder")
        val value = values[key] ?: values[plain]
        demand(value == null || value is Int && value in 0..9)
        val count = value as? Int ?: 0
        values.remove(plain)
        values[key] = (count + 1) % 10
        write("wallet-reminder", values)
        count % 10 == 0
    }

    /** design/integration/05: the home's eye - whether the sums are hidden now, and whether they are hidden at every opening. */
    data class AmountsView(val hidden: Boolean, val hideOnEntry: Boolean)

    /** Point 34: per wallet ([ethereum], its public address; the key is hashed): one account's eye never shows in another's
     * wallet. Without an address (an old caller) the phone-wide values as before. */
    fun amountsView(ethereum: String? = null): AmountsView = access {
        val values = read("wallet-view")
        val hidden = values[viewKey("hidden", ethereum)]; val onEntry = values[viewKey("hideOnEntry", ethereum)]
        demand(hidden == null || hidden is Boolean); demand(onEntry == null || onEntry is Boolean)
        AmountsView(hidden as? Boolean ?: false, onEntry as? Boolean ?: false)
    }

    fun setAmountsHidden(hidden: Boolean, ethereum: String? = null): Unit = access {
        val values = read("wallet-view"); values[viewKey("hidden", ethereum)] = hidden; write("wallet-view", values)
    }

    fun setHideOnEntry(on: Boolean, ethereum: String? = null): Unit = access {
        val values = read("wallet-view"); values[viewKey("hideOnEntry", ethereum)] = on; write("wallet-view", values)
    }
    private fun viewKey(name: String, ethereum: String?): String {
        if (ethereum == null) return name
        address(ethereum);return hashed("$ethereum-$name")
    }

    /** The version of the [scope]'s terms last accepted on this phone, or null (off the main thread, as every access). */
    fun acceptedTerms(scope: String): String? = access {
        demand(scope == "wallet" || scope == "pot", VaultError.INVALID)
        read("wallet-terms")["$scope-version"] as? String
    }

    fun acceptTerms(scope: String, version: String, at: Long): Unit = access {
        demand(scope == "wallet" || scope == "pot", VaultError.INVALID)
        demand(version.length in 1..128 && xmlString(version) && at > 0, VaultError.INVALID)
        val values = read("wallet-terms")
        val oldVersion = values["$scope-version"]
        val oldAt = values["$scope-acceptedAt"]
        demand(oldVersion == null || oldVersion is String && oldVersion.length in 1..128)
        demand(oldAt == null || oldAt is Long && oldAt > 0)
        values["$scope-version"] = version
        values["$scope-acceptedAt"] = at
        write("wallet-terms", values)
    }

    private fun <T> access(job: () -> T): T = WalletFileGate.sourceGate(root) { storage(job) }
    private fun atomic(name: String) = AtomicFile(File(directory, "$name.xml"))

    private fun names(file: AtomicFile) {
        regular(file.baseFile)
        regular(File(file.baseFile.path + ".bak"))
        regular(File(file.baseFile.path + ".new"))
    }

    private fun read(name: String): MutableMap<String, Any> {
        demand(directory.parentFile?.let { verifyDirectory(it) } == true, VaultError.UNAVAILABLE)
        if (!verifyDirectory(directory)) return linkedMapOf()
        val file = atomic(name)
        names(file)
        val bytes = NativeWalletAtomicSource.read(file, MAX_BYTES)
        return try { if (bytes.isEmpty()) linkedMapOf() else parse(bytes) }
        finally { bytes.fill(0) }
    }

    private fun write(name: String, values: Map<String, Any>) {
        val bytes = encode(values)
        try {
            if (!verifyDirectory(directory)) {
                demand(directory.parentFile?.let { verifyDirectory(it) } == true, VaultError.UNAVAILABLE)
                demand(directory.mkdir() || verifyDirectory(directory), VaultError.UNAVAILABLE)
            }
            demand(verifyDirectory(directory), VaultError.UNAVAILABLE)
            val file = atomic(name)
            names(file)
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (_: Exception) {
                try { file.failWrite(stream) } catch (_: Exception) { /* fixed error below */ }
                throw VaultException(VaultError.UNAVAILABLE)
            }
            // After successful finish, failure is a lost reply, never permission to roll back.
            try {
                afterFinish(file)
                demand(verifyDirectory(directory), VaultError.UNAVAILABLE)
                names(file)
                val actual = NativeWalletAtomicSource.read(file, MAX_BYTES)
                try { demand(actual.contentEquals(bytes), VaultError.UNAVAILABLE) }
                finally { actual.fill(0) }
            } catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }
        } finally { bytes.fill(0) }
    }

    private fun selected(values: Map<String, Any>, key: String): Set<String> {
        val value = values[key] ?: return emptySet()
        demand(value is Set<*> && value.all { it is String && it in mainAssets })
        return (value as Set<*>).map { it as String }.toSet()
    }

    companion object {
        private const val MAX_BYTES = 1024 * 1024
        private const val MAX_ENTRIES = 4096
        private const val MAX_KEY = 256
        private const val MAX_STRING = 4096
        private const val MAX_SET = 256
        private val OWNER = Regex("[A-Za-z0-9_-]{43}")
        private val ADDRESS = Regex("0x[0-9a-fA-F]{40}")
        private val INTEGER = Regex("[+-]?[0-9]+")
        private val FIXTURE = Regex("wallet-preferences-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val mainAssets get() = WalletAsset.main.map { it.name }.toSet()

        private fun worker() {
            if (Looper.myLooper() === Looper.getMainLooper()) throw NativeWalletSourceBusy()
            NativeWalletAtomicSource.worker()
        }

        private fun contextPaths(context: Context): Pair<File, File> {
            worker() // Before Context storage getters, filesystem work or acquiring any lease.
            return storage {
                val root = context.noBackupFilesDir
                val data = context.applicationInfo.dataDir
                demand(root.isAbsolute && data != null && File(data).isAbsolute, VaultError.UNAVAILABLE)
                root to File(data, "shared_prefs")
            }
        }

        private fun address(value: String) = demand(ADDRESS.matches(value), VaultError.INVALID)
        /** A file key that does not name what it is for: "h" and the SHA-256 of it in hex. */
        private fun hashed(plain: String): String =
            "h" + java.security.MessageDigest.getInstance("SHA-256").digest(plain.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        private fun route(owner: String, ethereum: String): String {
            demand(OWNER.matches(owner), VaultError.INVALID)
            address(ethereum)
            return "$owner:$ethereum"
        }

        private fun <T> storage(job: () -> T): T = try { job() }
            catch (error: VaultException) { throw VaultException(error.code) }
            catch (error: NativeWalletSourceBusy) { throw error }
            catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }

        private fun stat(file: File) = try { Os.lstat(file.path) }
            catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) null else throw VaultException(VaultError.UNAVAILABLE)
            }

        private fun regular(file: File): Boolean {
            val value = stat(file) ?: return false
            demand(OsConstants.S_ISREG(value.st_mode), VaultError.UNAVAILABLE)
            return true
        }

        private fun verifyDirectory(file:File)=WalletFileGate.verifyDirectory(file)

        /** Only a UUID cache fixture can use the postcommit hook. No production fallback. */
        internal fun isolated(root: File, afterFinish: (AtomicFile) -> Unit = {}): WalletPublicPreferences {
            worker()
            val fixture = storage { root.absoluteFile }
            demand(fixture.parentFile?.name == "cache" && FIXTURE.matches(fixture.name), VaultError.INVALID)
            storage { demand(verifyDirectory(fixture), VaultError.UNAVAILABLE) }
            return WalletPublicPreferences(fixture to File(fixture, "shared_prefs"), afterFinish)
        }

        private fun xmlString(value: String): Boolean {
            var i = 0
            while (i < value.length) {
                val code = Character.codePointAt(value, i)
                if (!(code == 9 || code == 10 || code == 13 || code in 0x20..0xD7FF ||
                    code in 0xE000..0xFFFD || code in 0x10000..0x10FFFF)) return false
                i += Character.charCount(code)
            }
            return true
        }

        private fun validate(values: Map<String, Any>, error: VaultError) {
            demand(values.size <= MAX_ENTRIES, error)
            for ((key, value) in values) {
                demand(key.length <= MAX_KEY && xmlString(key), error)
                when (value) {
                    is String -> demand(value.length <= MAX_STRING && xmlString(value), error)
                    is Int, is Long, is Boolean -> Unit
                    is Float -> demand(value.isFinite(), error)
                    is Set<*> -> demand(value.size <= MAX_SET && value.all {
                        it is String && it.length <= MAX_STRING && xmlString(it)
                    }, error)
                    else -> throw VaultException(error)
                }
            }
        }

        private fun parse(bytes: ByteArray): MutableMap<String, Any> = try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            demand(xmlString(text))
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(StringReader(text))
            val values = linkedMapOf<String, Any>()

            fun token(): Int {
                val type = parser.nextToken()
                demand(type != XmlPullParser.DOCDECL && type != XmlPullParser.PROCESSING_INSTRUCTION)
                if (type == XmlPullParser.ENTITY_REF) {
                    val name = parser.name ?: ""
                    demand(parser.text != null && (name in setOf("amp", "lt", "gt", "apos", "quot") || name.startsWith("#")))
                }
                return type
            }
            fun structural(): Int {
                while (true) {
                    val type = token()
                    if (type == XmlPullParser.COMMENT) continue
                    if (type == XmlPullParser.TEXT || type == XmlPullParser.IGNORABLE_WHITESPACE) {
                        demand(parser.text.all { it == ' ' || it == '\t' || it == '\n' || it == '\r' })
                        continue
                    }
                    return type
                }
            }
            fun attributes(expected: Set<String>): Map<String, String> {
                val attrs = linkedMapOf<String, String>()
                for (i in 0 until parser.attributeCount) {
                    val name = parser.getAttributeName(i)
                    demand(name in expected && !attrs.containsKey(name))
                    attrs[name] = parser.getAttributeValue(i)
                }
                demand(attrs.keys == expected)
                return attrs
            }
            fun stringBody(): String {
                val out = StringBuilder()
                while (true) {
                    when (token()) {
                        XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF,
                        XmlPullParser.IGNORABLE_WHITESPACE -> {
                            out.append(parser.text)
                            demand(out.length <= MAX_STRING)
                        }
                        XmlPullParser.COMMENT -> Unit
                        XmlPullParser.END_TAG -> {
                            demand(parser.name == "string")
                            return out.toString()
                        }
                        else -> throw VaultException(VaultError.CORRUPT)
                    }
                }
            }
            demand(structural() == XmlPullParser.START_TAG && parser.name == "map")
            attributes(emptySet())
            while (structural() != XmlPullParser.END_TAG) {
                demand(parser.eventType == XmlPullParser.START_TAG && values.size < MAX_ENTRIES)
                val tag = parser.name
                demand(tag in setOf("string", "int", "long", "float", "boolean", "set"))
                val attrs = attributes(if (tag in setOf("string", "set")) setOf("name") else setOf("name", "value"))
                val key = attrs.getValue("name")
                demand(key.length <= MAX_KEY && !values.containsKey(key))
                val value: Any = when (tag) {
                    "string" -> stringBody()
                    "set" -> {
                        val members = linkedSetOf<String>()
                        while (structural() != XmlPullParser.END_TAG) {
                            demand(parser.eventType == XmlPullParser.START_TAG && parser.name == "string" && members.size < MAX_SET)
                            attributes(emptySet())
                            demand(members.add(stringBody()))
                        }
                        demand(parser.name == "set")
                        members
                    }
                    else -> {
                        val raw = attrs.getValue("value")
                        val scalar: Any = when (tag) {
                            "int" -> { demand(INTEGER.matches(raw)); raw.toInt() }
                            "long" -> { demand(INTEGER.matches(raw)); raw.toLong() }
                            "float" -> raw.toFloat().also { demand(it.isFinite()) }
                            else -> { demand(raw == "true" || raw == "false"); raw == "true" }
                        }
                        demand(structural() == XmlPullParser.END_TAG && parser.name == tag)
                        scalar
                    }
                }
                values[key] = value
            }
            demand(parser.name == "map" && structural() == XmlPullParser.END_DOCUMENT)
            validate(values, VaultError.CORRUPT)
            values
        } catch (_: Exception) { throw VaultException(VaultError.CORRUPT) }

        private fun encode(values: Map<String, Any>): ByteArray = try {
            validate(values, VaultError.INVALID)
            val out = StringBuilder()
            fun add(value: String) {
                demand(value.length <= MAX_BYTES - out.length, VaultError.INVALID)
                out.append(value)
            }
            fun escaped(value: String) {
                for (char in value) add(when (char) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '"' -> "&quot;"
                    '\'' -> "&apos;"
                    '\t' -> "&#9;"
                    '\n' -> "&#10;"
                    '\r' -> "&#13;"
                    else -> char.toString()
                })
            }
            add("<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>")
            for ((key, value) in values) {
                val tag = when (value) {
                    is String -> "string"
                    is Int -> "int"
                    is Long -> "long"
                    is Float -> "float"
                    is Boolean -> "boolean"
                    else -> "set"
                }
                add("<$tag name=\"")
                escaped(key)
                add("\"")
                when (value) {
                    is String -> { add(">"); escaped(value); add("</string>") }
                    is Set<*> -> {
                        add(">")
                        for (member in value) {
                            add("<string>"); escaped(member as String); add("</string>")
                        }
                        add("</set>")
                    }
                    else -> add(" value=\"$value\" />")
                }
            }
            add("</map>")
            val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(out))
            demand(buffer.remaining() in 1..MAX_BYTES, VaultError.INVALID)
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            // Also check our output against the strict reader before touching disk.
            demand(parse(bytes) == values, VaultError.INVALID)
            bytes
        } catch (_: Exception) { throw VaultException(VaultError.INVALID) }
    }
}
