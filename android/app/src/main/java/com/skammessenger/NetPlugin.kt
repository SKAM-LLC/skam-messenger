package com.skammessenger

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import com.skammessenger.host.SkamModule
import com.skammessenger.host.ModuleCall
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure

/**
 * Связь с сервером вне WebView.
 *
 * ЗАЧЕМ. Веб-страница сама открывала соединение и сама проводила вход:
 * получала от сервера строку, просила её подписать и отправляла обратно.
 * То есть страница была УЧАСТНИКОМ входа. Теперь соединение держит нативный
 * код, вход целиком происходит здесь (подпись делает CryptoPlugin, у
 * которого лежит ключ), а страница получает уже готовое соединение и не
 * умеет открывать сетевые связи вовсе.
 *
 * ЧТО ЭТО ДАЁТ ЧЕСТНО. Страница по-прежнему видит расшифрованную переписку —
 * иначе её нечем было бы показать. Меняется другое: она не может ни
 * подключиться куда-то на сторону, ни провести вход, ни удержать соединение
 * при своей поломке. Это защита в глубину, а не волшебная стена.
 *
 * ЗАПАСНОЙ ПУТЬ ОБЯЗАТЕЛЕН. Если этот плагин отсутствует или подводит,
 * страница возвращается к собственному WebSocket (см. api.js). Без такого
 * отката поломка нативной связи означала бы мёртвое приложение, которое
 * нечем починить: правки доезжают как раз по сети.
 */
class NetPlugin : SkamModule {

    companion object {
        @Volatile internal var active: NetPlugin? = null
        /** Checklist point 61 (2026-10-14): whether this process holds a signed-in socket now. Only then does an incoming call
         * reach the open page (calls.js rings and shows its card); on the code screen, after a lock (the native entry closes
         * the socket) or while reconnecting, the call's push is the one place it can ring. */
        @JvmStatic fun signedIn(): Boolean = active?.let { it.socket != null && it.authed } == true
        /** server/index.js answers these for any request (its per-connection rate limit, an internal failure): never final. */
        internal const val SERVER_INTERNAL_ERROR="внутренняя ошибка сервера"
        internal val TRANSIENT_SERVER_ERRORS=setOf("слишком часто, попробуйте ещё раз",SERVER_INTERNAL_ERROR)
    }
    @Volatile private var authenticatedAccount: String? = null
    private var loginAccount: String? = null
    private var loginIdentity:NativeIdentitySession?=null
    private var nativeOrigin:String?=null
    private var nativeConnection:NativeDmConnection?=null
    private var injectedIdentity:(()->CryptoPlugin?)?=null
    internal constructor(identity:()->CryptoPlugin?):this() { injectedIdentity=identity }
    constructor():super()
    private val nativeReplies = ConcurrentHashMap<Int, java.util.concurrent.CompletableFuture<JSObject>>()
    /** A reply `t:error` to an in-process request: the server refused, the outcome is known. */
    private class ServerRefusalReply(message: String) : RuntimeException(message)
    override fun load() { super.load(); active = this }

    /**
     * Request from native code on the authenticated socket (DM v2 enrollment, one-time keys, envelopes).
     * Never waits on the UI thread. A reply `t:error` is a definitive refusal ([DmV2Refusal]); a timeout,
     * a closed socket or an account change is an unknown outcome ([DmV2TransportFailure]) and the caller
     * resends the same bytes later. [owner] must be the account this socket is signed in as.
     */
    /** [replyOutlivesClose]: a reply the server sent before it closed this connection is still the answer (an account
     * deletion: the server answers, then closes every socket of the deleted account at once - field report 2026-10-15, the
     * reply was dropped as «нет соединения» and the phone erased nothing). Every other request keeps the stricter rule:
     * a reply is used only while its connection is still current. */
    internal fun requestNative(owner: String, payload: JSONObject, timeoutSeconds: Long = 15,
                               expectedIdentity:NativeIdentitySession?=null,expectedOrigin:String?=null,
                               expectedConnection:NativeDmConnection?=null,replyOutlivesClose:Boolean=false): JSONObject =
        nativeRequest(replyOutlivesClose) {exact->
            requestNativeOwned(owner,payload,timeoutSeconds,expectedIdentity,expectedOrigin,expectedConnection,exact,replyOutlivesClose)}
    private fun requestNativeOwned(owner: String, payload: JSONObject, timeoutSeconds: Long = 15,
                               expectedIdentity:NativeIdentitySession?=null,expectedOrigin:String?=null,
                               expectedConnection:NativeDmConnection?=null,native:NativeConnectionLease?,
                               replyOutlivesClose:Boolean=false): JSONObject {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { "native requests must run off the UI thread" }
        com.skammessenger.history.IntakeClock.spot("pace") { nativePace.acquire() } // the intake's wait for its share (diagnostics)
        val result = java.util.concurrent.CompletableFuture<JSObject>()
        val id: Int
        val admission:NativeDmRequestScope
        synchronized(stateLock) {
            native?.requireSocketCurrent()
            if (!(authed && socket != null && authenticatedAccount == owner)) throw DmV2TransportFailure("нет соединения")
            admission=NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),owner,expectedIdentity,expectedOrigin,expectedConnection)
            id = nextId.getAndIncrement()
            try {
                native?.retainReply(result)
                nativeReplies[id] = result
                val request = JSONObject(payload.toString()).put("id", id)
                val send={ native?.requireSocketCurrent();if (!socket!!.send(request.toString())) throw DmV2TransportFailure("не удалось отправить") }
                send()
            } catch(e:Throwable) { nativeReplies.remove(id);native?.forgetReply(result);throw e }
        }
        try {
            val reply = com.skammessenger.history.IntakeClock.spot("reply") { result.get(timeoutSeconds, TimeUnit.SECONDS) }
            // A completed reply was delivered on this request's own connection while it was current: closeSocket fails every
            // reply still waiting, and a stale listener delivers nothing.
            if(replyOutlivesClose)return JSONObject(reply.toString())
            return synchronized(stateLock) {
                if(!(authed && socket!=null))throw DmV2TransportFailure("нет соединения")
                admission.check(nativeConnection,crypto()?.nativeIdentitySession())
                JSONObject(reply.toString())
            }
        } catch (e: java.util.concurrent.ExecutionException) {
            if(native?.ownCancellation(e.cause)==true)throw native.cancellation()
            synchronized(stateLock) { admission.check(nativeConnection,crypto()?.nativeIdentitySession()) }
            val cause = e.cause
            // The server's per-connection rate limit and its internal error answer no request: the work goes again later.
            if (cause is ServerRefusalReply && cause.message in TRANSIENT_SERVER_ERRORS) throw DmV2TransportFailure(cause.message ?: "")
            if (cause is ServerRefusalReply) throw DmV2Refusal(cause.message ?: "")
            throw DmV2TransportFailure(cause?.message ?: "связь оборвалась")
        } catch (e: java.util.concurrent.TimeoutException) {
            throw DmV2TransportFailure("сервер не ответил")
        } finally { native?.forgetReply(result);synchronized(stateLock) { nativeReplies.remove(id) } }
    }

    /** Explicit native owners only. This does not enroll/open a slot or activate ordinary v2. */
    internal fun captureNativeConnection(owner:String,identity:NativeIdentitySession,origin:String):NativeDmConnection =
        synchronized(stateLock) {
            nativeSocketOwner?.requireSocketCurrent()
            if(!authed || socket==null || authenticatedAccount!=owner)throw DmV2TransportFailure("нет соединения")
            NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),owner,identity,origin)
            nativeConnection!!
        }
    /** The same checks, then the exact owning lease's stable line, only while the
     * socket on it is this plugin's current authenticated one. The caller still pins its Slot/capture with belongsTo. */
    internal fun captureNativeLine(owner:String,identity:NativeIdentitySession,origin:String):NativeDmLine =
        synchronized(stateLock) {
            val exact=nativeSocketOwner ?: throw DmV2TransportFailure("нет соединения")
            exact.requireSocketCurrent()
            if(!authed || socket==null || authenticatedAccount!=owner)throw DmV2TransportFailure("нет соединения")
            NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),owner,identity,origin)
            val line=exact.line
            if(line.closed || line.current()!==nativeConnection)throw DmV2TransportFailure("нет соединения")
            line
        }
    /** An entry's line made before its first connect,
     * so the entry owns it even when that connect meets no network. Fixed to the opened Slot's exact identity session, account,
     * origin, Slot and capture, as the line a first lease made before; only this plugin attaches a socket to it. */
    internal fun newNativeLine(slot:com.skammessenger.history.NativeAccountSlot,
        capture:com.skammessenger.history.NativeAccountEntryCloseCapture,
        drain:com.skammessenger.history.NativeAccountEntryScopeDrain):NativeDmLine {
        com.skammessenger.history.demand(slot.capturedBy(capture,drain),com.skammessenger.history.VaultError.WRONG_SCOPE)
        return NativeDmLine(nativeConnectToken,slot.account.account,slot.account.server,slot.identity,slot,capture)
    }
    /** The entry's own [line] for its runtime. With a socket on it, exactly
     * [captureNativeLine]. Without one (the first connect met no network), the line itself after the same identity checks:
     * this plugin's, still open, of [owner]/[origin] and the exact identity session, which is still current and still
     * this app's. Its requests then fail as transport failures until a reconnect puts a socket on it. */
    internal fun captureEntryLine(line:NativeDmLine,owner:String,identity:NativeIdentitySession,origin:String):NativeDmLine =
        synchronized(stateLock) {
            if(line.current()!=null)return@synchronized captureNativeLine(owner,identity,origin).also {
                if(it!==line)throw DmV2TransportFailure("нет соединения")
            }
            requireOfflineLine(line,owner,identity,origin);line
        }
    /** The identity checks of a line with no socket on it; stateLock held. */
    private fun requireOfflineLine(line:NativeDmLine,owner:String,identity:NativeIdentitySession,origin:String) {
        val changed="аккаунт или соединение изменились"
        if(!line.issuedBy(nativeConnectToken) || line.closed)throw DmV2TransportFailure("нет соединения")
        if(line.account!=owner || line.origin!=origin || line.identity!==identity)throw DmV2TransportFailure(changed)
        try {identity.requireCurrent()} catch(_:IllegalStateException) {throw DmV2TransportFailure(changed)}
        if(crypto()?.nativeIdentitySession()!==identity)throw DmV2TransportFailure(changed)
    }

    private class HintBinding(val connection:NativeDmConnection,val pump:NativeDmHintPump):Closeable {
        override fun close()=pump.close()
    }
    private val hintBinding=AtomicReference<HintBinding?>(null)
    private val hintExecutor=Executors.newSingleThreadExecutor { task ->
        Thread(task,"skam-native-dm-hints").apply { isDaemon=true }
    }
    /** One bounded hint consumer for this socket. Callbacks run off stateLock and carry no message
     * bytes. A hint is NOT a verified envelope/ACK or a prekey counter. Re-fetch authoritative data.
     * Reconnect never rebinds this subscription, even to the same account; its owner must reopen.
     * onUnavailable MUST only invalidate an atomic access epoch, never wait or touch keys/network.
     */
    internal fun watchNativeHints(connection:NativeDmConnection,onHint:(NativeDmHint)->Unit,
                                  onDetached:()->Unit,onUnavailable:()->Unit={}):Closeable = synchronized(stateLock) {
        if(!authed || socket==null || authenticatedAccount!=connection.account)throw DmV2TransportFailure("нет соединения")
        NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),connection.account,
            connection.identity,connection.origin,connection)
        check(hintBinding.get()==null) { "Native hint owner already attached" }
        val detached=AtomicBoolean(false);val emergencyQueued=AtomicBoolean(false)
        val detachOnce={ if(detached.compareAndSet(false,true))onDetached() }
        val execute:(()->Unit)->Unit={ task ->
            try { hintExecutor.execute(task) }
            catch(failure:Throwable) {
                // MUST only revoke an atomic runtime epoch here; still on a network caller's lock.
                try { onUnavailable() } catch(cleanup:Throwable) { if(cleanup!==failure)failure.addSuppressed(cleanup) }
                // An unavailable shared hint executor cannot strand the owned runtime/workers.
                // One fallback cleanup per binding, off Net/Crypto locks; no network or hint retry.
                if(emergencyQueued.compareAndSet(false,true)) {
                    try { Thread({
                        try { detachOnce() } catch(_:Throwable) { /* terminal cleanup, no exception text */ }
                    },"skam-native-dm-detach").apply { isDaemon=true }.start() }
                    catch(cleanup:Throwable) { if(cleanup!==failure)failure.addSuppressed(cleanup) }
                }
                throw failure
            }
        }
        val pump=NativeDmHintPump(alive={
            try { connection.requireCurrent();true } catch(_:IllegalStateException) { false }
        },execute=execute,onHint=onHint,onDetached=detachOnce)
        val binding=HintBinding(connection,pump)
        hintBinding.set(binding)
        // Do not register scheduler/worker cleanup as a connection revocation callback.
        // closeSocket atomically revokes runtime epochs first, then queues pump detachment here.
        Closeable { hintBinding.compareAndSet(binding,null);binding.close();Unit }
    }

    /** The hint consumer of an entry's LINE, kept apart from [hintBinding]. closeSocket
     * leaves it attached and a reconnected socket on the same line feeds it again; only the line's end (lock, entry close)
     * or its owner's close detaches it. dispatchEvent offers a hint only from the socket currently on that line. */
    private class LineHint(val line:NativeDmLine,val pump:NativeDmHintPump):Closeable {
        override fun close()=pump.close()
    }
    private val lineHint=AtomicReference<LineHint?>(null)
    /** Fixed native producer only. retain is metadata-only while stateLock is held;
     * rollback uses the same caller child first-close OUTSIDE that monitor. */
    internal fun watchNativeHintsCaptured(line:NativeDmLine,onHint:(NativeDmHint)->Unit,
        onDetached:()->Unit,onUnavailable:()->Unit,retain:(Closeable)->Unit,
        closeExact:(Closeable)->Unit):Closeable = captureNativeHintHandle(retain,closeExact) {selected->
        synchronized(stateLock) {
            val connection=line.current()
            if(connection==null) {
                // An entry opened without a network watches its empty line; the
                // first socket a reconnect puts on it feeds this consumer (dispatchEvent offers only the line's socket's hints).
                requireOfflineLine(line,line.account,line.identity,line.origin)
            } else {
                if(line.closed || !authed || socket==null || authenticatedAccount!=line.account)throw DmV2TransportFailure("нет соединения")
                NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),line.account,
                    line.identity,line.origin,connection)
            }
            // An ended line's consumer may still sit here until its own owner closes it: drop the reference only (CAS), never
            // close another owner's pump.
            lineHint.get()?.let {stale->if(stale.line.closed)lineHint.compareAndSet(stale,null)}
            check(lineHint.get()==null) {"Native hint owner already attached"}
            val detached=AtomicBoolean(false);val emergencyQueued=AtomicBoolean(false)
            val detachOnce={if(detached.compareAndSet(false,true))onDetached()}
            val execute:(()->Unit)->Unit={task->
                try {hintExecutor.execute(task)} catch(original:Throwable) {
                    try {onUnavailable()} catch(cleanup:Throwable) {if(cleanup!==original)original.addSuppressed(cleanup)}
                    if(emergencyQueued.compareAndSet(false,true)) {
                        try {Thread({try {detachOnce()}catch(_:Throwable) {}},"skam-native-dm-detach").apply {isDaemon=true}.start()}
                        catch(cleanup:Throwable) {if(cleanup!==original)original.addSuppressed(cleanup)}
                    };throw original
                }
            }
            val pump=NativeDmHintPump(alive={!line.closed && try {line.identity.requireCurrent();true}catch(_:IllegalStateException) {false}},
                execute=execute,onHint=onHint,onDetached=detachOnce)
            val binding=LineHint(line,pump)
            val exact=Closeable {lineHint.compareAndSet(binding,null);binding.close();Unit}
            selected(exact) // BEFORE registry insertion, no cleanup under stateLock.
            lineHint.set(binding)
            exact
        }
    }
    /** A returned reference grants no foreign disposal; only selected exact native
     * acquisition is compensated, including metadata/insertion/return faults. */
    private fun captureNativeHintHandle(retain:(Closeable)->Unit,closeExact:(Closeable)->Unit,
        create:((Closeable)->Unit)->Closeable):Closeable {
        var owned:Closeable?=null
        try {
            val result=create {value->check(owned==null || owned===value);owned=value;retain(value)}
            check(result===owned) {"Foreign returned native hint handle"}
            return result
        } catch(original:Throwable) {
            try {owned?.let(closeExact)} catch(cleanup:Throwable) {
                if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
            };throw original
        }
    }

    private val client = OkHttpClient.Builder()
        // Соединение долгоживущее, читать можем часами — таймаут чтения
        // должен быть снят, иначе сокет рвался бы на каждом затишье.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    // Plugin methods, OkHttp callbacks and deadlines run on different threads.
    // Check the generation and mutate its state under the same lock.
    private val stateLock = Any()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var authed = false

    // Номер поколения соединения.
    //
    // ЗАЧЕМ. Обработчик событий сокета живёт своей жизнью и срабатывает уже
    // ПОСЛЕ того, как этот сокет закрыт и заменён новым. Без этого номера
    // закрытие СТАРОГО соединения обнуляло состояние НОВОГО, живого:
    // authed сбрасывался в false, и все запросы начинали отвечать "нет
    // соединения" сразу после успешного входа. Приложение при этом честно
    // сообщало, что подключилось — и тут же переставало работать.
    // Каждый обработчик помнит своё поколение и молчит, если оно устарело.
    private val epoch = AtomicInteger(0)

    // Номер запроса на вход: ответ на него ждёт connect(), а не request().
    // Раньше это определялось по "ещё не вошли", и любой посторонний ответ,
    // пришедший до входа, принимался за ответ на вход.
    @Volatile private var authId = -1

    private val nextId = AtomicInteger(1)
    // Native requests keep to 6 a second; the page keeps to 12 (public/js/api.js); the server refuses the 21st (NativeRequestPace).
    // 6 a second was the native share beside the page's 12; there is no page any more
    // (MainActivity 2026-11-13), and a burst's fetches and acks waited behind the list's own requests (0.4-1.7 s a page of 200
    // on the emulator). 14 leaves the server's 20 a margin for the module calls.
    private val nativePace = NativeRequestPace(14)
    private val pending = ConcurrentHashMap<Int, Waiting>()

    // Ожидание ответа: сам вызов и его будильник. Будильник обязателен —
    // сервер может промолчать, и без него страница ждала бы вечно; но и
    // снимать его надо при ответе, иначе поток таймеров забьётся мусором.
    private class Waiting(val reply: PageReply,@Volatile var alarm: ScheduledFuture<*>? = null)

    private val timers = Executors.newSingleThreadScheduledExecutor()

    // Шаги входа: сначала ждём строку от сервера, потом ответ на вход.
    @Volatile private var connectCall: PageReply? = null
    private var connectAlarm: ScheduledFuture<*>? = null
    @Volatile private var loginName: String? = null

    // События, пришедшие ДО того, как страница подписалась на них.
    //
    // Сервер отвечает на вход и СРАЗУ ЖЕ досылает накопленные сигналы
    // звонков (см. flushRtcSignals на сервере). Страница подписывается на
    // события только после того, как вход завершился, — то есть на кадр
    // позже. Раньше это уже приводило к молча потерянным сигналам, поэтому
    // здесь события копятся, пока страница не скажет, что готова.
    private class QueuedEvent(val msg:JSObject)
    private val queued = ArrayList<QueuedEvent>()
    @Volatile private var listening = false

    /** The page's answer for one Net call (private merged build, mount stage 3): the ordinary ModuleCall, or a typed private
     * call's Work forked for the actor that answers later (a Waiting, the connect step, a timer, closing). One answer ends it. */
    private interface PageReply { fun ok(data:JSObject); fun fail(message:String,code:String?=null) }
    private fun pageReply(call:ModuleCall):PageReply {
        val typed=call as? com.skammessenger.history.NativeAccountEntryNetCall
            ?: return object:PageReply {
                override fun ok(data:JSObject)=call.resolve(data)
                override fun fail(message:String,code:String?) { if(code==null)call.reject(message) else call.reject(message,code) }
            }
        val work=typed.requireWork().fork()
        val answered=java.util.concurrent.atomic.AtomicBoolean(false)
        return object:PageReply {
            override fun ok(data:JSObject) { if(answered.compareAndSet(false,true))try {work.reply(Result.success(data))} finally {work.close()} }
            override fun fail(message:String,code:String?) {
                if(answered.compareAndSet(false,true))try {work.reply(Result.failure(com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure(message,code)))}
                finally {work.close()}
            }
        }
    }
    /** The line closed, told to the native session (NativeSession). */
    @Volatile internal var closedTap:((String)->Unit)?=null
    /** A server event: the page that listened is gone; only the native session hears the line close. The
     * native screens read what they show from their own native paths. */
    private fun notifyPage(event:String,data:JSObject) {
        if(event=="closed")closedTap?.let { tap -> runCatching { tap(data.optString("reason")) } }
    }

    private fun crypto(): CryptoPlugin? =
        injectedIdentity?.invoke() ?: runCatching { module(CryptoPlugin::class.java) }.getOrNull()

    private val nativeConnectToken=Any()
    private var nativeConnecting:NativeConnectionLease?=null
    private var nativeSocketOwner:NativeConnectionLease?=null

    /** Typed native preparation path. The Slot chooses identity/origin, never a
     * page call, Intent or caller account string. hostActive must be the native
     * reservation's nonblocking fence check, with no acquisition or cleanup.
     * [line] is the open entry's own line for a reconnect (the same Slot and capture,
     * still open), never another entry's; [created] hears the exact lease before it dials, so the entry's close can fence it. */
    internal fun connectForNative(slot:com.skammessenger.history.NativeAccountSlot,
        capture:com.skammessenger.history.NativeAccountEntryCloseCapture,
        drain:com.skammessenger.history.NativeAccountEntryScopeDrain,
        hostActive:()->Boolean,timeoutMillis:Long=30_000,name:String?=null,
        line:NativeDmLine?=null,created:(NativeConnectionLease)->Unit={}):NativeConnectionLease {
        check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper())
        check(!Thread.holdsLock(stateLock)) {"Cannot wait from the Net monitor"}
        require(timeoutMillis in 1..30_000)
        com.skammessenger.history.demand(slot.capturedBy(capture,drain),com.skammessenger.history.VaultError.WRONG_SCOPE)
        com.skammessenger.history.demand(line==null || (line.issuedBy(nativeConnectToken) && line.belongsTo(slot,capture) && !line.closed),
            com.skammessenger.history.VaultError.LOCKED)
        drain.requireWaitAllowed()
        drain.forbidWaitFromMonitor(stateLock) // BEFORE acquisition and capture joins.
        val origin=slot.account.server
        val permitted=if(BuildConfig.QA_BUILD)BuildConfig.QA_SERVER_URL else "wss://app.skammessenger.com"
        val url="wss://"+origin.removePrefix("https://")
        check(origin.startsWith("https://") && url==permitted) {"Native server is not permitted by this build"}
        val request=Request.Builder().url(url).build()
        return capture.producing {
            val record=capture.reserve()
            var exact:NativeConnectionLease?=null
            try {
                val acquired=NativeConnectionLease(nativeConnectToken,slot,capture,drain,record,hostActive,line)
                exact=acquired // Fully returned constructor BEFORE metadata/postchecks.
                acquired.describe()
                created(acquired)
                acquired.start(request,timeoutMillis,name)
                acquired
            } catch(original:Throwable) {
                if(exact==null)record.firstClose {throw original}
                else {
                    // A lost/refused socket is this attempt's outcome, not a fault.
                    if(!exact!!.ordinaryOutcome(original))exact!!.nativeFault(original)
                    try {exact!!.close()} catch(cleanup:Throwable) {exact!!.suppress(original,cleanup)}
                }
                throw original
            }
        }
    }

    @Suppress("INVISIBLE_MEMBER","INVISIBLE_REFERENCE")
    internal inner class NativeConnectionLease internal constructor(token:Any,
        private val slot:com.skammessenger.history.NativeAccountSlot,
        private val capture:com.skammessenger.history.NativeAccountEntryCloseCapture,
        private val drain:com.skammessenger.history.NativeAccountEntryScopeDrain,
        private val record:com.skammessenger.history.NativeAccountEntryCloseCapture.Record,
        private val hostActive:()->Boolean,
        inheritedLine:NativeDmLine?=null,
    ):Closeable {
        init {check(token===nativeConnectToken && slot.capturedBy(capture,drain) && record.belongsTo(capture) &&
            (inheritedLine==null || (inheritedLine.issuedBy(token) && inheritedLine.belongsTo(slot,capture))))}
        /** The entry's stable line. A reconnect's lease inherits it; since 2026-10-15 a page open's first connect inherits the line its entry made ([newNativeLine]) too, and a lease
         * without one still makes it. It outlives this lease: closing the lease revokes only its own socket on the line. */
        internal val line:NativeDmLine=inheritedLine ?:
            NativeDmLine(nativeConnectToken,slot.account.account,slot.account.server,slot.identity,slot,capture)
        /** Physical observation for this exact owned socket, never the shared OkHttp
         * pool/thread lifetime. The reader command is admitted BEFORE delegate
         * enqueue; the exact WebSocket writer queue is retained BEFORE connect. */
        private val transportCompletion=com.skammessenger.history.NativeAccountEntryLifecycleCompletion()
        private val transportExecutor=client.dispatcher.executorService
        private val transportBinding=transportCompletion.bind(this,slot.identity,transportExecutor)
        @Volatile private var transportQueue:okhttp3.internal.concurrent.TaskQueue?=null
        @Volatile private var transportDispatcher:okhttp3.Dispatcher?=null

        /** A forwarding view only: no thread, pool, timer or independent scheduler.
         * It cannot close or report termination of the borrowed executor. */
        private val transportView=object:java.util.concurrent.AbstractExecutorService() {
            override fun execute(command:Runnable) {
                val actor=transportBinding.beginRequest() ?:
                    throw java.util.concurrent.RejectedExecutionException("Native transport fenced")
                var task:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Task?=null
                try {
                    task=actor.reserveTerminalTask() ?:
                        throw java.util.concurrent.RejectedExecutionException("Native transport fenced before enqueue")
                    val exact=task
                    transportExecutor.execute {exact.run {command.run()}}
                } catch(error:Throwable) {
                    // Even an exact JDK executor/AbortPolicy can use a queue that
                    // enqueues then throws. Throwable/class alone is no enqueue
                    // receipt: retain the original command through its actual finally.
                    actor.fault(error);throw error
                } finally {actor.returned()}
            }
            override fun shutdown():Unit=throw UnsupportedOperationException("Borrowed Net executor")
            override fun shutdownNow():MutableList<Runnable> = throw UnsupportedOperationException("Borrowed Net executor")
            override fun isShutdown()=closed.get()
            override fun isTerminated()=false // This view never owns physical pool termination.
            override fun awaitTermination(timeout:Long,unit:TimeUnit):Boolean=
                throw UnsupportedOperationException("Borrowed Net executor")
        }

        @Suppress("INVISIBLE_MEMBER","INVISIBLE_REFERENCE")
        private fun acquireNativeSocket(request:Request,listener:WebSocketListener):WebSocket {
            // Version-bound read-only metadata accessor, resolved BEFORE allocation.
            // Never modifies OkHttp fields, authorization or transport policy.
            val field=okhttp3.internal.ws.RealWebSocket::class.java.getDeclaredField("taskQueue").apply {isAccessible=true}
            val dispatcher=okhttp3.Dispatcher(transportView)
            transportDispatcher=dispatcher // Exact reference BEFORE builder/provider.
            val exactClient=client.newBuilder().dispatcher(dispatcher).build()
            val ws=okhttp3.internal.ws.RealWebSocket(exactClient.taskRunner,
                request,listener,java.util.Random(),exactClient.pingIntervalMillis.toLong(),null,
                exactClient.minWebSocketMessageToCompress,exactClient.webSocketCloseTimeout.toLong())
            exactSocket=ws // BEFORE metadata, native diagnostics and connect effects.
            val queue=field.get(ws) as okhttp3.internal.concurrent.TaskQueue
            transportQueue=queue
            drain.forbidWaitFromMonitor(ws)
            drain.forbidWaitFromMonitor(queue.taskRunner)
            val p=drain.producer(record,slot)
            p.borrowed(ws);p.borrowed(queue);p.borrowed(dispatcher);p.borrowed(transportView)
            p.borrowed(transportExecutor);p.borrowed(exactClient)
            ws.connect(exactClient)
            return ws
        }

        /** Actual original reader/AsyncCall finally has returned, and this exact
         * permanently shut writer queue has no active/future task. No global queue,
         * dispatcher-idle callback or socket cancellation is treated as proof. */
        @Suppress("INVISIBLE_MEMBER","INVISIBLE_REFERENCE")
        private fun transportObservation():com.skammessenger.history.NativeAccountEntryScopeDrain.Observation {
            val actor=transportCompletion.snapshot()
            val local=completion.snapshot()
            fun ended(s:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Snapshot)=
                s.state==com.skammessenger.history.NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                s.state==com.skammessenger.history.NativeAccountEntryLifecycleCompletion.State.FAULTED
            val queue=transportQueue
            val queueEnded=if(queue==null)exactSocket==null else synchronized(queue.taskRunner) {
                queue.shutdown && queue.activeTask==null && queue.futureTasks.isEmpty()
            }
            val dispatcher=transportDispatcher
            val dispatcherEnded=dispatcher==null || (dispatcher.queuedCallsCount()==0 && dispatcher.runningCallsCount()==0)
            val failures=ArrayList<Throwable>()
            (local.failures+actor.failures).forEach {error->if(failures.none {it===error})failures.add(error)}
            return com.skammessenger.history.NativeAccountEntryScopeDrain.Observation(
                ended(actor) && ended(local) && queueEnded && dispatcherEnded,failures)
        }

        internal fun awaitNativeTransportReturns(expectedCapture:com.skammessenger.history.NativeAccountEntryCloseCapture,
            expectedDrain:com.skammessenger.history.NativeAccountEntryScopeDrain,
            expectedSlot:com.skammessenger.history.NativeAccountSlot,timeoutMillis:Long
        ):com.skammessenger.history.NativeAccountEntryScopeDrain.Observation {
            check(expectedCapture===capture && expectedDrain===drain && expectedSlot===slot && slot.capturedBy(capture,drain))
            require(timeoutMillis in 0..60_000)
            check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper())
            drain.requireWaitAllowed();check(!Thread.holdsLock(stateLock))
            val deadline=System.nanoTime()+timeoutMillis*1_000_000
            fun remaining()=(deadline-System.nanoTime()).coerceAtLeast(0)/1_000_000
            completion.awaitReturns(remaining())
            transportCompletion.awaitReturns(remaining())
            while(true) {
                drain.requireWaitAllowed()
                val observed=transportObservation()
                if(observed.returned || System.nanoTime()>=deadline)return observed
                // Observations stay outside every covered queue/monitor. The shared
                // TaskRunner stays live for other sockets; only THIS queue is polled.
                val ms=remaining()
                if(ms==0L)return observed
                try {Thread.sleep(ms.coerceAtMost(10))}
                catch(error:InterruptedException) {Thread.currentThread().interrupt();throw error}
            }
        }

        @Suppress("INVISIBLE_MEMBER","INVISIBLE_REFERENCE")
        private fun closeNativeTransport() {
            val actor=transportBinding.beginClose() ?: return
            try {
                var failure:Throwable?=null
                fun attempt(body:()->Unit) {try {body()}catch(error:Throwable) {
                    actor.fault(error);nativeFault(error)
                    val prior=failure;if(prior==null)failure=error else suppress(prior,error)
                }}
                val ws=exactSocket as? okhttp3.internal.ws.RealWebSocket
                val call=ws?.call // stateLock is held; connect cannot publish later.
                if(call==null) {
                    // No connect effects: compensate only this empty exact queue.
                    // RealWebSocket.cancel would throw when its Call is not installed.
                    attempt {transportQueue?.shutdown()}
                } else {
                    // Original 5.1 failWebSocket must enqueue its noncancelable writer
                    // cleanup BEFORE its own queue shutdown. Premature shutdown loses
                    // that cleanup and can crash the process. Observe its actual finish.
                    attempt {call.cancel()}
                }
                failure?.let {throw it}
            } finally {actor.returned()}
        }

        private val completion=com.skammessenger.history.NativeAccountEntryLifecycleCompletion()
        private val binding=completion.bind(this,slot.identity,this@NetPlugin)
        private val result=java.util.concurrent.CompletableFuture<NativeDmConnection>()
        private val closed=AtomicBoolean(false)
        private val requestCancellation=DmV2TransportFailure("Native entry ended")
        // Exact in-process futures only; callers never receive these handles.
        // Registration precedes send, and fencing never waits on stateLock.
        private val pendingReplies=ConcurrentHashMap<java.util.concurrent.CompletableFuture<JSObject>,Boolean>()
        internal fun retainReply(reply:java.util.concurrent.CompletableFuture<JSObject>) {
            pendingReplies[reply]=true
            if(!binding.requestsOpen() || closed.get() || !hostActive() || slot.session.closed)
                reply.completeExceptionally(requestCancellation)
        }
        internal fun forgetReply(reply:java.util.concurrent.CompletableFuture<JSObject>) {pendingReplies.remove(reply)}
        internal fun ownCancellation(error:Throwable?)=error===requestCancellation
        internal fun cancellation():Throwable=requestCancellation
        private var mine:Int?=null // stateLock only
        private var exactSocket:WebSocket?=null // stateLock only
        private var exactAlarm:ScheduledFuture<*>?=null // stateLock only
        @Volatile private var authenticated:NativeDmConnection?=null
        @Volatile private var authenticationJson:String?=null
        internal fun authenticationReply():JSObject=request {
            JSObject(authenticationJson ?: throw DmV2TransportFailure("нет ответа на вход"))
        }
        val connection:NativeDmConnection get() {
            synchronized(stateLock) {
                requireCurrent()
                val value=authenticated ?: throw DmV2TransportFailure("нет соединения")
                NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),slot.account.account,
                    slot.identity,slot.account.server,value)
                return value
            }
        }
        internal fun describe() {
            val producer=drain.producer(record,slot)
            producer.borrowed(slot);producer.borrowed(this@NetPlugin)
            producer.borrowed(client);producer.borrowed(timers)
            producer.borrowed(line) // The entry's line, no disconnect authority over its other sockets.
            drain.forbidWaitFromMonitor(client.taskRunner)
            fun observed(s:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Snapshot)=
                com.skammessenger.history.NativeAccountEntryScopeDrain.Observation(
                    s.state==com.skammessenger.history.NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                    s.state==com.skammessenger.history.NativeAccountEntryLifecycleCompletion.State.FAULTED,s.failures)
            producer.owned(this,listOf(
                drain.port(this,slot,com.skammessenger.history.NativeAccountEntryScopeDrain.Kind.READS,
                    {_,ms->drain.requireWaitAllowed();check(!Thread.holdsLock(stateLock));observed(completion.awaitReturns(ms))},{observed(completion.snapshot())}),
                // Exact native reader command + permanently shut writer queue.
                // Other sockets, hint/Push/SDK domains require separate evidence.
                drain.port(this,slot,com.skammessenger.history.NativeAccountEntryScopeDrain.Kind.WORKER,
                    {_,ms->awaitNativeTransportReturns(capture,drain,slot,ms)},
                    {transportObservation()})))
            // This port covers native auth/callback/first-close STACKS only.
            // Borrowed OkHttp queues/physical transport and SDK remain separate
            // unqualified obligations; this lease cannot release the App barrier.
        }
        private fun requireCurrent() {
            if(!binding.requestsOpen() || closed.get() || !hostActive() || slot.session.closed)throw requestCancellation
            slot.identity.requireCurrent()
            check(crypto()?.nativeIdentitySession()===slot.identity) {"Native identity changed"}
        }
        internal fun start(request:Request,timeoutMillis:Long)=start(request,timeoutMillis,null)
        internal fun start(request:Request,timeoutMillis:Long,name:String?) {
            val actor=binding.beginStart() ?: throw DmV2TransportFailure("Native entry ended")
            try {
                synchronized(stateLock) {
                    requireCurrent()
                    closeSocket() // Existing old connection retirement, never a connection lookup on later close.
                    requireCurrent()
                    mine=epoch.incrementAndGet()
                    nativeOrigin=slot.account.server;loginName=name
                    nativeConnecting=this;nativeSocketOwner=this
                    val alarmActor=binding.beginRequest() ?: error("Native deadline fenced")
                    var alarmTask:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Task?=null
                    try {
                        alarmTask=alarmActor.reserveTask() ?: error("Native deadline fenced before enqueue")
                        val held=alarmTask
                        exactAlarm=timers.schedule({held.run {callback {
                            synchronized(stateLock) {
                                if(nativeConnecting===this)retireNative(this,DmV2TransportFailure("сервер не ответил на вход"))
                            }
                        }}},timeoutMillis,TimeUnit.MILLISECONDS)
                    } catch(error:Throwable) {alarmTask?.refuseBeforeClaim();alarmActor.fault(error);throw error}
                    finally {alarmActor.returned()}
                    connectAlarm=exactAlarm
                    val ws=acquireNativeSocket(request,Listener(mine!!,this))
                    exactSocket=ws // Exact local ownership BEFORE postcheck/publication.
                    socket=ws
                    requireCurrent()
                }
                val connected=try {result.get(timeoutMillis,TimeUnit.MILLISECONDS)}
                    catch(error:java.util.concurrent.ExecutionException) {throw error.cause ?: error}
                synchronized(stateLock) {
                    requireCurrent()
                    check(authenticated===connected && nativeSocketOwner===this)
                    NativeDmRequestScope.begin(nativeConnection,crypto()?.nativeIdentitySession(),slot.account.account,
                        slot.identity,slot.account.server,connected)
                    // Only now, proven and still under stateLock, does this socket
                    // go onto the entry's line (a closed line refuses it).
                    line.attach(nativeConnectToken,connected)
                }
            } catch(error:Throwable) {
                if(error is InterruptedException)Thread.currentThread().interrupt()
                // A lost/refused socket is this attempt's outcome, not a fault.
                if(!ordinaryOutcome(error))actor.fault(error);throw error
            } finally {actor.returned()}
        }
        /** See [isOrdinaryNetOutcome]. The entry has ended when this lease is retired
         * or closed, its line closed, its host reservation gone, its session closed or its identity no longer current. */
        internal fun ordinaryOutcome(error:Throwable)=isOrdinaryNetOutcome(error,entryEnded())
        private fun entryEnded():Boolean=closed.get() || line.closed || runCatching {!hostActive()}.getOrDefault(true) ||
            slot.session.closed || runCatching {slot.identity.requireCurrent()}.isFailure || crypto()?.nativeIdentitySession()!==slot.identity
        internal fun beforeLogin():NativeIdentitySession {requireSocketCurrent();return slot.identity}
        /** [outlivesClose]: the body's answer stands even when this socket ended right after it (an account deletion's
         * reply, see requestNative); the check before the body still holds. */
        internal fun <T> request(outlivesClose:Boolean=false,body:()->T):T {
            val actor=binding.beginRequest() ?: throw requestCancellation
            try {
                synchronized(stateLock) {requireCurrent();check(nativeSocketOwner===this)}
                val value=body()
                if(!outlivesClose)synchronized(stateLock) {requireCurrent();check(nativeSocketOwner===this)}
                return value
            } catch(error:Throwable) {
                // A lost reply, a changed socket/account or a server refusal is the request's
                // ordinary outcome (the workers retry or stop on it), not a fault of the connection's lifecycle. Recording it
                // made the whole scope drain FAULTED, so the next lock or account switch ended BLOCKED until a restart.
                if(error is com.skammessenger.ratchet.DmV2TransportFailure || error is com.skammessenger.ratchet.DmV2Refusal) error.suppressed.forEach(actor::fault)
                // So is a refusal after this socket or the entry ended (a gift
                // authorization whose reply the dropped socket failed).
                else if(error!==requestCancellation && !ordinaryOutcome(error))actor.fault(error)
                else error.suppressed.forEach(actor::fault)
                throw error
            }
            finally {actor.returned()}
        }
        internal fun requireSocketCurrent() {
            try {requireCurrent();check(nativeSocketOwner===this)} catch(error:Throwable) {
                // RequestCancellation included; a socket gone or an entry ended is no fault.
                if(error!==requestCancellation && !ordinaryOutcome(error))nativeFault(error)
                throw error
            }
        }
        /** A late message after THIS native fence is a terminal delivery, not
         * a new request or a provider failure. Identity errors while admitted
         * still throw and remain native faults. Caller holds stateLock. */
        internal fun receiveCurrent():Boolean {
            check(Thread.holdsLock(stateLock))
            if(closed.get() || !hostActive() || slot.session.closed || nativeSocketOwner!==this)return false
            slot.identity.requireCurrent()
            check(crypto()?.nativeIdentitySession()===slot.identity) {"Native identity changed"}
            return true
        }
        /** Nonblocking admission fence only. No socket/provider close or join;
         * the original first closer still supplies every actual return proof. */
        internal fun fenceAdmission() {
            binding.fenceRequests()
            result.completeExceptionally(requestCancellation)
            pendingReplies.keys.forEach {it.completeExceptionally(requestCancellation)}
        }
        internal fun accept(value:NativeDmConnection) {
            requireCurrent();check(value.identity===slot.identity && value.origin==slot.account.server)
            authenticated=value;result.complete(value)
        }
        internal fun accept(value:NativeDmConnection,message:JSObject) {
            requireCurrent()
            authenticationJson=message.toString() // Exact server payload before completing the caller's future.
            accept(value)
        }
        internal fun retired(error:Throwable) {
            closed.set(true);binding.fenceRequests();result.completeExceptionally(error)
        }
        internal fun nativeFault(error:Throwable)=binding.nativeFailure(error)
        // A socket failure (network loss) is not a lifecycle fault; the socket's
        // actual return is still proven by the WORKER/READS ports, and closeSocket retires this lease right after. Recording
        // it made every lock after a network drop end BLOCKED until a restart.
        @Suppress("UNUSED_PARAMETER") internal fun transportFailed(error:Throwable) {}
        internal fun callback(body:()->Unit) {
            val actor=binding.beginCleanup() // Late terminal delivery never reopens private admission.
            try {body()}catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        internal fun suppress(original:Throwable,cleanup:Throwable) {
            nativeFault(cleanup)
            val seen=java.util.IdentityHashMap<Throwable,Boolean>()
            fun reaches(value:Throwable,target:Throwable):Boolean {
                if(value===target)return true
                if(seen.put(value,true)!=null)return false
                return value.cause?.let {reaches(it,target)}==true || value.suppressed.any {reaches(it,target)}
            }
            if(original!==cleanup && !reaches(cleanup,original)) {
                seen.clear();if(!reaches(original,cleanup))original.addSuppressed(cleanup)
            }
        }
        override fun close() {
            closed.set(true);fenceAdmission()
            record.firstClose {
                val actor=binding.beginClose() ?: error("Native Net first-close claim lost")
                try {
                    synchronized(stateLock) {
                        var failure:Throwable?=null
                        fun attempt(body:()->Unit) {try {body()}catch(error:Throwable) {
                            nativeFault(error);val prior=failure
                            if(prior==null)failure=error else suppress(prior,error)
                        }}
                        attempt {val p=drain.producer(record,slot)
                            exactSocket?.let {p.borrowed(it)};exactAlarm?.let {p.borrowed(it)} }
                        attempt {exactAlarm?.cancel(false);Unit}
                        attempt {authenticated?.revoke()}
                        attempt {result.completeExceptionally(DmV2TransportFailure("Native entry ended"));Unit}
                        // Exact generation AND reference. Old close cannot retire a replacement.
                        attempt {if(nativeSocketOwner===this && mine==epoch.get())closeSocket()}
                        attempt {closeNativeTransport()}
                        failure?.let {throw it}
                    }
                } catch(error:Throwable) {actor.fault(error);throw error}
                finally {actor.returned()}
            }
        }
    }
    private fun <T> nativeRequest(outlivesClose:Boolean=false,body:(NativeConnectionLease?)->T):T {
        val exact=synchronized(stateLock) {nativeSocketOwner}
        return if(exact==null)body(null) else exact.request(outlivesClose) {body(exact)}
    }
    private fun retireNative(exact:NativeConnectionLease,error:Throwable) {
        // Judged BEFORE retired marks the lease closed. A sign-in deadline, a server
        // refusal or an entry that already ended is no fault; a broken invariant of a live entry still is.
        if(!exact.ordinaryOutcome(error))exact.nativeFault(error);exact.retired(error)
        if(nativeSocketOwner===exact)closeSocket(error.message ?: "Native entry ended")
    }
    internal class NativeAuthenticationFailure(message:String,val publicCode:String):RuntimeException(message)
    /** The account, name and @handle of the server's last sign-in reply (the start page's card, NativeTextPlugin.authenticate). */
    @Volatile internal var lastAuthed:Triple<String,String?,String?>?=null
    /** The account and its short SKAM ID (server/short-ids.js) from that reply; null from an older server. */
    @Volatile internal var lastShortId:Pair<String,String>?=null
    /** The WebView plan's step 6 (2026-11-09): the account and its frame, role, test-purchase mode and frame purchases from
     * that reply ({frame, role, frameTestPurchases, frameItems}); null from a server that keeps no frames. With no page the
     * frame sheet puts the server's later answers here too (a frame worn, an item bought: NativeTextPlugin.keepFrameFacts). */
    @Volatile internal var lastFrames:Pair<String,org.json.JSONObject>?=null
    private fun deliverNativeAuthentication(msg:JSObject,exact:NativeConnectionLease) {
        try {
            if(msg.getString("t")!="authed")throw NativeAuthenticationFailure(msg.getString("error") ?: "вход отклонён",
                if(msg.getString("code")=="CLIENT_UPDATE_REQUIRED")"CLIENT_UPDATE_REQUIRED" else "AUTH_REJECTED")
            val identity=exact.beforeLogin()
            check(loginIdentity===identity && nativeOrigin!=null)
            val value=NativeDmConnection(identity.account,nativeOrigin!!,identity)
            exact.accept(value,msg)
            authenticatedAccount=identity.account;nativeConnection=value;authed=true
            nativeConnecting=null;connectAlarm?.cancel(false);connectAlarm=null
            lastAuthed=Triple(identity.account,msg.getString("name"),msg.getString("handle"))
            // This phone's decline-only Keystore key, so «Отклонить» works from a locked phone (calls/CallDeclineKey).
            val declineAccount=identity.account
            Thread({ com.skammessenger.calls.CallDeclineKey.register(declineAccount) { req -> requestNative(declineAccount,req,10) } },"skam-decline-key")
                .apply { isDaemon=true }.start()
            // Each new line says at once whether the app is in front, so
            // «в сети» counts it from the start (a line made while the app is behind says so too).
            val front=com.skammessenger.MainActivity.isInForeground()
            Thread({ runCatching { requestNative(declineAccount,org.json.JSONObject().put("t","presence_state_v1").put("away",!front),10) } },"skam-presence-state")
                .apply { isDaemon=true }.start()
            lastShortId=msg.getString("shortId")?.takeIf { Regex("^[2-9A-HJKMNP-Z]{6}$").matches(it) }?.let { identity.account to it }
            lastFrames=if(msg.has("frame"))identity.account to org.json.JSONObject().put("frame",msg.opt("frame") ?: org.json.JSONObject.NULL)
                .put("role",msg.opt("role") ?: org.json.JSONObject.NULL).put("frameTestPurchases",msg.opt("frameTestPurchases")==true)
                .put("frameItems",msg.optJSONArray("frameItems") ?: org.json.JSONArray()) else null
        } catch(error:Throwable) {retireNative(exact,error)}
    }


    // ---------- подключение и вход ----------

    fun connect(call: ModuleCall) = connectTyped(call, call.getString("url"), call.getString("name"))
    /** NativeSessionCalls.netDirect's way in (docs/json-wire-plan-2026-11-24.md): the line, with its address in Kotlin; the
     * call's Work and admission as before. */
    internal fun connectDirect(call: com.skammessenger.history.NativeAccountEntryNetCall, url: String) = connectTyped(call, url, null)
    private fun connectTyped(call: ModuleCall, url: String?, name: String?) {
      if(call is com.skammessenger.history.NativeAccountEntryNetCall) {
        val text=runCatching { module(NativeTextPlugin::class.java) }.getOrNull()
        if(text==null) {
            pageReply(call).fail("Нативный вход недоступен","UNAVAILABLE");return
        }
        if(text?.capturedNetRequired()==true) {
            val work=call.requireWork().fork()
            if(!text.hasCapturedPageEntry()) {
                try {work.reply(Result.failure(com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure("Вход изменился","LOCKED")))}
                finally {work.close()};return
            }
            // An entry that ended (LOCKED, or no binding any more) answers LOCKED, so the
            // page locks; a lost network answers UNAVAILABLE and the page tries again later without the code.
            fun ended(error:Throwable)=error is com.skammessenger.history.VaultException && error.code==com.skammessenger.history.VaultError.LOCKED
            // Review F7 (2026-10-15): UNAVAILABLE means only that the network failed (the page then opens the entry without it); any other refusal of the attempt is CONNECT_FAILED, which the page never opens offline.
            fun failed(error:Throwable)=if(error is NativeOfflineCodeRequired)"OFFLINE_CODE_REQUIRED"
                else if(isOfflineNetOutcome(error))"UNAVAILABLE" else "CONNECT_FAILED"
            try {text.connectCapturedPage(this,name) {result,current->
                val safe=result.recoverCatching {error->
                    throw com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure(
                        if(error is NativeAuthenticationFailure)error.message ?: "вход отклонён" else if(ended(error))"Вход изменился" else "Не удалось подключиться",
                        if(error is NativeAuthenticationFailure)error.publicCode else if(ended(error))"LOCKED" else failed(error))
                }
                try {work.reply(safe,current)} finally {work.close()}
            }} catch(error:Throwable) {
                try {work.reply(Result.failure(com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure(
                    if(ended(error))"Вход изменился" else "Не удалось подключиться",if(ended(error))"LOCKED" else "CONNECT_FAILED")))}
                finally {work.close()}
            }
            return
        }
      }
      synchronized(stateLock) {
        val reply=pageReply(call)
        if (url.isNullOrBlank()) return reply.fail("нет адреса сервера")
        val permitted = if (BuildConfig.QA_BUILD) BuildConfig.QA_SERVER_URL else "wss://app.skammessenger.com"
        if (url != permitted) return reply.fail("адрес сервера не разрешён этой сборкой")
        if (crypto()?.myPubkeyOrNull() == null) return reply.fail("ключи не разблокированы")

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Throwable) {
            return reply.fail("некорректный адрес сервера: " + (e.message ?: ""))
        }
        closeSocket()
        val mine = epoch.incrementAndGet()
        synchronized(queued) { queued.clear() }
        listening = false
        authed = false
        authId = -1
        nativeOrigin=if(url.startsWith("wss://")) "https://"+url.removePrefix("wss://") else "https://qa.invalid"
        loginName = name
        connectCall = reply
        // Covers TCP, TLS, the challenge and the authentication response.
        connectAlarm = timers.schedule({
            synchronized(stateLock) {
                if (mine == epoch.get() && connectCall != null)
                    finishWithError("сервер не ответил на вход")
            }
        }, 30, TimeUnit.SECONDS)
        try {
            // Save even a not-yet-open socket so close() can cancel its dial.
            socket = client.newWebSocket(request, Listener(mine))
        } catch (e: Throwable) {
            finishWithError(e.message ?: "не удалось подключиться")
        }
      }
    }

    /**
     * Страница готова принимать события. До этого вызова всё, что пришло от
     * сервера, копится и не теряется.
     */
    fun startEvents(call: ModuleCall) {
      synchronized(stateLock) { pageReply(call).ok(JSObject().put("delivered", startEventsDirect())) }
    }
    /** The events kept until someone listens are let go now, and the next ones go at once; how many went. NativeSession's
     * way in (docs/json-wire-plan-2026-11-24.md): no call, no request, nothing to answer. */
    internal fun startEventsDirect(): Int {
      synchronized(stateLock) {
        val toSend: List<QueuedEvent>
        synchronized(queued) {
            listening = true
            toSend = ArrayList(queued)
            queued.clear()
        }
        var delivered=0
        for (entry in toSend) if(emitEvent(entry))delivered++
        return delivered
      }
    }

    /**
     * Версия нативной связи.
     *
     * ЗАЧЕМ. Первая версия содержала ошибку: обработчик закрытого сокета
     * обнулял состояние уже НОВОГО соединения, и приложение уходило в
     * бесконечное переподключение. Страница обновляется с сервера мгновенно,
     * а нативная часть — только переустановкой, поэтому на телефонах со
     * старой сборкой сломанный код останется. Страница спрашивает версию и
     * при слишком старой сама идёт прежним путём — без всякой ручной
     * договорённости о том, кто когда обновился.
     */
    fun version(call: ModuleCall) {
        pageReply(call).ok(JSObject().put("value", 3))
    }

    /** Native readers (the native chat's outbox): whether the line is up and signed in now - a hint, read without the lock. */
    internal fun online(): Boolean = socket != null && authed

    fun isOpen(call: ModuleCall) {
        pageReply(call).ok(JSObject().put("value", socket != null && authed))
    }

    fun close(call: ModuleCall) {
        val reply=pageReply(call)
        synchronized(stateLock) { closeSocket() }
        reply.ok(JSObject().put("ok", true))
    }

    // ---------- запросы ----------

    fun request(call: ModuleCall) {
      synchronized(stateLock) {
        val reply=pageReply(call)
        val ws = socket
        if (ws == null || !authed) return reply.fail("нет соединения")
        val payload = call.getObject("payload") ?: return reply.fail("нет запроса")
        // v1 went from the server and the app: no message operation runs under the v1 gate any more.
        try {
            val submit={
                val timeoutMs = (call.getInt("timeoutMs") ?: 15000).coerceIn(1, 120000).toLong()
                val id = nextId.getAndIncrement();val out = JSONObject(payload.toString()).put("id", id)
                val waiting = Waiting(reply);pending[id] = waiting
                waiting.alarm = timers.schedule({ synchronized(stateLock) {
                    pending.remove(id)?.reply?.fail("сервер не ответил")
                } }, timeoutMs, TimeUnit.MILLISECONDS)
                if (!ws.send(out.toString())) {
                    pending.remove(id);waiting.alarm?.cancel(false);reply.fail("не удалось отправить")
                }
            }
            submit()
        } catch(e:Exception) { reply.fail(e.message ?: "не удалось отправить") }
      }
    }

    // ---------- приём ----------

    private inner class Listener(private val mine: Int,private val native:NativeConnectionLease?) : WebSocketListener() {
        constructor(mine:Int):this(mine,null)

        private fun stale() = mine != epoch.get()

        override fun onOpen(ws: WebSocket, response: Response) {
            val exact=native
            if(exact==null)onOpenOwned(ws,response) else exact.callback {onOpenOwned(ws,response)}
        }
        private fun onOpenOwned(ws: WebSocket, response: Response) {
          synchronized(stateLock) {
            if (stale()) {
                ws.close(1000, null)
                return
            }
            socket = ws
          }
        }

        override fun onMessage(ws: WebSocket, text: String) {
            val exact=native
            if(exact==null)onMessageOwned(ws,text) else exact.callback {onMessageOwned(ws,text)}
        }
        private fun onMessageOwned(ws: WebSocket, text: String) {
          synchronized(stateLock) {
            if (stale()) return
            if(native!=null)try {if(!native.receiveCurrent())return}catch(error:Throwable) {retireNative(native,error);return}
            val msg = try {
                JSObject(text)
            } catch (e: Throwable) {
                return // мусор от сервера молча пропускаем, как и раньше
            }
            when {
                msg.getString("t") == "challenge" && !authed && authId == -1 -> doLogin(ws, msg)
                msg.has("id") -> deliverReply(msg)
                else -> dispatchEvent(msg)
            }
          }
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            val exact=native
            if(exact==null)onFailureOwned(ws,t,response) else exact.callback {onFailureOwned(ws,t,response)}
        }
        private fun onFailureOwned(ws: WebSocket, t: Throwable, response: Response?) {
          native?.transportFailed(t)
          synchronized(stateLock) {
            if (stale()) return
            finishWithError(t.message ?: "связь оборвалась")
          }
        }

        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            val exact=native
            if(exact==null)onClosingOwned(ws,code,reason) else exact.callback {onClosingOwned(ws,code,reason)}
        }
        private fun onClosingOwned(ws: WebSocket, code: Int, reason: String) {
          synchronized(stateLock) {
            if (stale()) return
            // A peer may omit its close code (OkHttp reports reserved 1005),
            // which cannot be echoed as a locally initiated close code.
            ws.close(1000, null)
            finishWithError("соединение закрыто (код $code)")
          }
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            val exact=native
            if(exact==null)onClosedOwned(ws,code,reason) else exact.callback {onClosedOwned(ws,code,reason)}
        }
        private fun onClosedOwned(ws: WebSocket, code: Int, reason: String) {
          synchronized(stateLock) {
            if (stale()) return
            finishWithError("соединение закрыто (код $code" + (if (reason.isNotEmpty()) ": $reason" else "") + ")")
          }
        }
    }

    /** Вход целиком здесь: страница в нём не участвует. */
    private fun doLogin(ws: WebSocket, msg: JSObject) {
        val call = connectCall
        val challenge = msg.getString("challenge")
        val c = crypto()
        val exact=nativeConnecting
        val identity=if(exact==null)c?.nativeIdentitySession() else try {exact.beforeLogin()}catch(error:Throwable) {retireNative(exact,error);return}
        val pubkey = identity?.account
        if ((call == null && exact==null) || challenge == null || c == null || pubkey == null) {
            return finishWithError("вход невозможен: ключи не разблокированы")
        }
        loginAccount = pubkey
        loginIdentity=identity
        val sig = try {
            c.signChallengeForNative(challenge,identity)
        } catch (e: Throwable) {
            if(exact!=null && !exact.ordinaryOutcome(e))exact.nativeFault(e) // A lock during sign-in is no fault.
            return finishWithError("не удалось подписать вход: " + (e.message ?: ""))
        }
        val id = nextId.getAndIncrement()
        authId = id
        val auth = JSONObject()
            .put("id", id)
            .put("t", "auth")
            .put("clientBuild", BuildConfig.VERSION_CODE)
            .put("pubkey", pubkey)
            .put("sig", sig)
        loginName?.let { auth.put("name", it) }
        if(exact!=null)try {exact.beforeLogin()}catch(error:Throwable) {retireNative(exact,error);return}
        if (!ws.send(auth.toString())) finishWithError("не удалось отправить запрос входа")
    }

    private fun deliverReply(msg: JSObject) {
        val id = msg.getInteger("id") ?: return
        // Ответ на вход приходит тем же путём, но ждёт его не request(),
        // а connect(): именно он и завершается успехом или отказом.
        val exact=nativeConnecting
        if(!authed && id==authId && exact!=null) {deliverNativeAuthentication(msg,exact);return}
        if (!authed && id == authId) {
            val call = connectCall ?: return
            connectCall = null
            connectAlarm?.cancel(false)
            connectAlarm = null
            if (msg.getString("t") == "error") {
                closeSocket()
                return call.fail(msg.getString("error") ?: "вход отклонён", if(msg.getString("code")=="CLIENT_UPDATE_REQUIRED") "CLIENT_UPDATE_REQUIRED" else "AUTH_REJECTED")
            }
            if (msg.getString("t") != "authed") {
                closeSocket()
                return call.fail("некорректный ответ на вход")
            }
            val identity=loginIdentity
            if(identity==null || crypto()?.nativeIdentitySession()!==identity || nativeOrigin==null) {
                closeSocket();return call.fail("аккаунт изменился во время входа")
            }
            authenticatedAccount = loginAccount
            nativeConnection=NativeDmConnection(identity.account,nativeOrigin!!,identity)
            authed = true
            return call.ok(msg)
        }
        nativeReplies.remove(id)?.let { reply ->
            if (msg.optString("t") == "error") reply.completeExceptionally(ServerRefusalReply(msg.optString("error", "")))
            else reply.complete(msg)
            return
        }
        val waiting = pending.remove(id) ?: return
        waiting.alarm?.cancel(false)
        val deliver={
            if (msg.getString("t") == "error") waiting.reply.fail(msg.getString("error") ?: "ошибка сервера")
            else waiting.reply.ok(msg)
        }
        try { deliver() } catch(e:Exception) { waiting.reply.fail(e.message ?: "ошибка сервера") }
    }

    private fun emitEvent(entry:QueuedEvent):Boolean {
        return try {
            notifyPage("srv",entry.msg)
            true
        } catch(_:IllegalStateException) { false }
    }
    /** The native chat: «typing…» of a direct chat (from) or a V2 group (from, group) as it
     * comes, besides the page's bus. Ephemeral and unsigned, as on the page: only shown, never stored. */
    /** «typing…» heard: who, in which v2 group (null: a direct chat), and what they make ("voice", "photo", "file", or null). */
    @Volatile internal var typingListener:((from:String,group:Long?,kind:String?)->Unit)?=null

    /** A call signal for the native call logic, taken off the page's bus when it
     * answers true (NativeTextPlugin, with the native calls switch on). */
    @Volatile internal var callSignalTap:((JSObject)->Boolean)?=null
    /** The server's `call_declined` (a ringing call declined by the called account's decline-only key). */
    @Volatile internal var callDeclinedTap:((JSObject)->Unit)?=null
    /** The account's blocked list as the server tells it (safety_changed), for the native call logic; the page hears it too. */
    @Volatile internal var safetyTap:((JSObject)->Unit)?=null
    /** A request to join waits for this owner, or this account's request was decided (hints only). */
    @Volatile internal var groupLinkTap:((JSObject)->Unit)?=null
    /** The WebView plan's step 7 (2026-11-09): the SKAM administration's events (complaints, deletion requests, bans, roles)
     * for the native toasts and counts; the page hears them too. */
    @Volatile internal var moderationTap:((JSObject)->Unit)?=null
    /** The server cancelled a request to delete this account because it signed in; kept until the chat
     * list is up to say it (NativeTextPlugin.watchModeration). */
    @Volatile internal var deletionCancelled=false
    /** The server's one-time code that deletes this account on the site (deletion_code): written to «S.K.A.M — system» by
     * the open account; one that came before the chat list was up waits here. */
    @Volatile internal var deletionCodeTap:((JSObject)->Unit)?=null
    @Volatile internal var deletionCodeWaiting:JSObject?=null
    /** This account's restriction by the SKAM administration as the server said it last ({t:'restriction'}, server/moderation.js):
     * (account, event) - a null level is none. Read by the notice once the chat list is up and by the blocked window. */
    @Volatile internal var restrictionLast:Pair<String,JSObject>?=null
    @Volatile internal var restrictionTap:((String,JSObject)->Unit)?=null

    private fun dispatchEvent(msg: JSObject) {
        val kind=msg.opt("t")
        if(kind=="rtc_signal") callSignalTap?.let { tap -> if(runCatching { tap(msg) }.getOrDefault(false))return }
        if(kind=="safety_changed") safetyTap?.let { tap -> runCatching { tap(msg) } }
        if(kind=="call_declined") callDeclinedTap?.let { tap -> runCatching { tap(msg) } }
        if(kind=="deletion_request_cancelled")deletionCancelled=true
        if(kind=="deletion_code") { val tap=deletionCodeTap;if(tap!=null)runCatching { tap(msg) } else deletionCodeWaiting=msg }
        if(kind=="restriction") (loginIdentity?.account ?: authenticatedAccount)?.let { who ->
            restrictionLast=who to msg;restrictionTap?.let { tap -> runCatching { tap(who,msg) } } }
        if(kind=="reports_changed" || kind=="deletion_requests_changed" || kind=="bans_changed" || kind=="moderation_changed" || kind=="deletion_request_cancelled")
            moderationTap?.let { tap -> runCatching { tap(msg) } }
        if(kind=="group_join_requests_v2" || kind=="group_join_decided_v2" || kind=="group_permissions_changed_v2" || kind=="privacy_changed") groupLinkTap?.let { tap -> runCatching { tap(msg) } }
        if(kind=="typing" || kind=="typing_group_v2") typingListener?.let { listener ->
            val from=msg.optString("from");val group=if(kind=="typing_group_v2")msg.optLong("group",0L).takeIf { it>0 } else null
            val what=msg.optString("kind").takeIf { it=="voice" || it=="photo" || it=="file" }
            if(from.isNotEmpty() && (kind=="typing" || group!=null)) runCatching { listener(from,group,what) }
        }
        // Native hints are consumed before the WebView readiness queue. Ignore their payload:
        // only a scoped fetch + both signatures + FULL commit can produce history or storage ACK.
        val hint=when(msg.opt("t")) {
            // A group envelope waits as well (group_v2_pending, server/group-v2-queue.js), a roster changed, an invitation was
            // accepted, a departure was queued or the group was closed (server/group-v2.js, server/index.js): the same incoming
            // lanes wake and read for themselves.
            "dm_v2", "group_v2_pending", "group_acceptance_v2", "group_outcome_v2" -> NativeDmHint.INCOMING
            "group_roster_changed_v2", "group_departures_changed_v2", "group_closed_v2" -> NativeDmHint.GROUP_ROSTER
            "dm_v2_ack" -> NativeDmHint.STORAGE_ACK
            "dm_prekeys_low" -> NativeDmHint.PREKEYS_LOW
            // This account's device list changed (server/dm-v2.js publish_dm_device): a phone in a v2 group tells a new one.
            "dm_devices_changed_v2" -> NativeDmHint.OWN_DEVICES
            else -> null
        }
        if(hint!=null) {
            val binding=hintBinding.get()
            if(authed && binding!=null && binding.connection===nativeConnection)binding.pump.offer(hint)
            // A line's consumer hears only the socket on its line right now.
            val lined=lineHint.get();val connection=nativeConnection
            if(authed && lined!=null && connection!=null && lined.line.current()===connection)lined.pump.offer(hint)
            return // never expose native v2 envelope/ACK/key notices through the generic JS bus
        }
        val entry=QueuedEvent(msg)
        val dispatch={ synchronized(queued) {
            if (!listening) {
                if (queued.size < 500) queued.add(entry)
            } else emitEvent(entry)
        };Unit }
        dispatch()
    }

    private fun finishWithError(why: String) {
        closeSocket(why)
        notifyPage("closed", JSObject().put("reason", why))
    }

    private fun closeSocket(why: String = "соединение закрыто") {
        // Поколение вперёд — обработчик закрываемого сокета с этого момента
        // молчит и не тронет состояние следующего соединения.
        epoch.incrementAndGet()
        val native=nativeSocketOwner
        nativeConnecting=null;nativeSocketOwner=null
        native?.retired(DmV2TransportFailure(why))
        val ws = socket
        // Revoke storage admission BEFORE clearing socket/login state or completing waiting replies.
        // Listener revocations are atomic only; worker/resource cleanup is queued off stateLock.
        nativeConnection?.revoke()
        try { hintBinding.getAndSet(null)?.close() } catch(_:Throwable) { /* fail closed; socket cleanup continues */ }
        socket = null
        authed = false
        authenticatedAccount = null
        // Point 34 (audit 2026-10-20): the account's pooled connections go with its socket - the next sign-in (perhaps
        // another account) never rides one of them.
        try { client.connectionPool.evictAll() } catch(_:Throwable) { }
        nativeConnection=null
        nativeOrigin=null
        loginAccount = null
        loginIdentity=null
        for (reply in nativeReplies.values) reply.completeExceptionally(IllegalStateException(why))
        nativeReplies.clear()
        authId = -1
        connectAlarm?.cancel(false)
        connectAlarm = null
        val wasConnecting = connectCall
        connectCall = null
        wasConnecting?.fail(why)
        for ((_, waiting) in pending) {
            waiting.alarm?.cancel(false)
            waiting.reply.fail(why)
        }
        pending.clear()
        synchronized(queued) { queued.clear() }
        listening = false
        try {
            // Also cancels an unfinished TCP/TLS connection immediately.
            ws?.cancel()
        } catch (e: Throwable) {
            native?.nativeFault(e)
            /* уже закрыт — не беда */
        }
    }

    /** Entry host's cancel request (off Main, after its reservation): the page's socket and its waiting replies end, as the
     * page's own close does; the reserved page hears no event. */
    fun cancelForNativeEntry() { synchronized(stateLock) { closeSocket("вход в аккаунт") } }

    override fun handleOnDestroy() {
        if (active === this) active = null
        synchronized(stateLock) {
            closeSocket()
            // CloseSocket leaves a line's hint consumer attached; the plugin's own end does not.
            try { lineHint.getAndSet(null)?.close() } catch(_:Throwable) { /* fail closed; destroy continues */ }
        }
        hintExecutor.shutdown() // queued terminal cleanup is allowed to finish; no network on this executor
        timers.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        super.handleOnDestroy()
    }
}
