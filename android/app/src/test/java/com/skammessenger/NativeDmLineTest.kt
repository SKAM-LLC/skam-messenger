package com.skammessenger

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure

/** One entry's stable line across sockets, and which Net failures are no lifecycle fault.
 * Atomic objects only; no socket, plugin, store or device. */
class NativeDmLineTest {
    private val origin="https://qa.invalid"
    private class Rig {
        val issuer=Any();val slot=Any();val capture=Any()
        val source=NativeIdentitySessions();val identity=source.replace("A")
        val line=NativeDmLine(issuer,"A","https://qa.invalid",identity,slot,capture)
        fun socket()=NativeDmConnection("A","https://qa.invalid",identity)
    }
    private fun illegal(block:()->Unit) { assertThrows(IllegalStateException::class.java) { block() } }

    @Test fun onlyTheIssuerAttachesASocketOfTheExactIdentityAccountAndOrigin() {
        val r=Rig();assertNull(r.line.current());assertFalse(r.line.closed)
        illegal { r.line.attach(Any(),r.socket()) }
        illegal { r.line.attach(r.issuer,NativeDmConnection("B",origin,r.identity)) }
        illegal { r.line.attach(r.issuer,NativeDmConnection("A","https://other.invalid",r.identity)) }
        // Same account, another identity session object (a later unlock): refused although the account matches.
        val other=NativeIdentitySessions().replace("A")
        illegal { r.line.attach(r.issuer,NativeDmConnection("A",origin,other)) }
        assertNull(r.line.current())
        val socket=r.socket();r.line.attach(r.issuer,socket);assertSame(socket,r.line.current())
        assertTrue(r.line.belongsTo(r.slot,r.capture));assertFalse(r.line.belongsTo(Any(),r.capture));assertFalse(r.line.belongsTo(r.slot,Any()))
        assertTrue(r.line.issuedBy(r.issuer));assertFalse(r.line.issuedBy(Any()))
    }

    @Test fun aLostSocketEmptiesTheLineAndALateRevocationNeverClearsANewerSocket() {
        val r=Rig();val first=r.socket();r.line.attach(r.issuer,first)
        first.revoke();assertNull(r.line.current());assertFalse("a lost socket does not end the line",r.line.closed)
        val second=r.socket();r.line.attach(r.issuer,second);assertSame(second,r.line.current())
        val third=r.socket();r.line.attach(r.issuer,third)
        second.revoke() // Replaced already: its revocation finds a newer socket on the line.
        assertSame(third,r.line.current())
        third.revoke();assertNull(r.line.current())
    }

    @Test fun aClosedLineRefusesEverySocketAndForgetsTheCurrentOne() {
        val r=Rig();val socket=r.socket();r.line.attach(r.issuer,socket)
        r.line.close();r.line.close();assertTrue(r.line.closed);assertNull(r.line.current())
        illegal { r.line.attach(r.issuer,r.socket()) };assertNull(r.line.current())
        socket.revoke();assertNull(r.line.current())
    }

    @Test fun anAlreadyRevokedSocketOrIdentityLeavesTheLineEmpty() {
        val r=Rig();val revoked=r.socket();revoked.revoke()
        illegal { r.line.attach(r.issuer,revoked) };assertNull(r.line.current())
        val socket=r.socket();r.source.replace("A") // The identity session itself ended (a lock and a new unlock).
        illegal { r.line.attach(r.issuer,socket) };assertNull(r.line.current())
    }

    @Test fun ordinaryNetOutcomes() {
        data class Case(val error:Throwable,val live:Boolean,val ended:Boolean)
        val cases=listOf(
            Case(DmV2TransportFailure("нет соединения"),true,true),
            Case(NetPlugin.NativeAuthenticationFailure("вход отклонён","AUTH_REJECTED"),true,true),
            Case(java.util.concurrent.TimeoutException(),true,true),
            Case(IllegalStateException("Connection revoked"),false,true),
            Case(VaultException(VaultError.LOCKED),false,true),
            Case(java.util.concurrent.CancellationException(),false,true), // An IllegalStateException too.
            Case(DmV2Refusal("refused"),false,false),
            Case(IllegalArgumentException("bad"),false,false),
            Case(InterruptedException(),false,false),
            Case(RuntimeException("other"),false,false),
            Case(OutOfMemoryError(),false,false))
        for(c in cases) {
            assertEquals(c.error.toString()+" while the entry is live",c.live,isOrdinaryNetOutcome(c.error,false))
            assertEquals(c.error.toString()+" after the entry ended",c.ended,isOrdinaryNetOutcome(c.error,true))
        }
    }

    /** Only the network keeps an entry whose FIRST connect failed. Every server refusal of the
     * sign-in (deleted, suspended, update required, any other answer) still ends it, though it is an ordinary outcome above. */
    @Test fun onlyTheNetworkKeepsAFirstConnect() {
        assertTrue(isOfflineNetOutcome(DmV2TransportFailure("нет соединения")))
        assertTrue(isOfflineNetOutcome(DmV2TransportFailure("сервер не ответил на вход")))
        assertTrue(isOfflineNetOutcome(java.util.concurrent.TimeoutException()))
        for(refusal in listOf(NetPlugin.NativeAuthenticationFailure("Account permanently deleted","AUTH_REJECTED"),
            NetPlugin.NativeAuthenticationFailure("Аккаунт заблокирован администрацией SKAM","AUTH_REJECTED"),
            NetPlugin.NativeAuthenticationFailure("Обновите приложение","CLIENT_UPDATE_REQUIRED"),
            NetPlugin.NativeAuthenticationFailure("вход отклонён","AUTH_REJECTED"))) {
            assertTrue(isOrdinaryNetOutcome(refusal,false));assertFalse(refusal.message,isOfflineNetOutcome(refusal))
        }
        for(other in listOf(VaultException(VaultError.LOCKED),VaultException(VaultError.WRONG_SCOPE),IllegalStateException("Connection revoked"),
            java.util.concurrent.CancellationException(),DmV2Refusal("refused"),InterruptedException(),RuntimeException("other")))
            assertFalse(other.toString(),isOfflineNetOutcome(other))
    }

    /** Review H1 (fixed 2026-10-15): only the server's deletion refusal keeps an entry for its erase; other refusals do not. */
    @Test fun onlyADeletionRefusalKeepsAnEntryForItsErase() {
        assertTrue(isDeletedAccountRefusal(NetPlugin.NativeAuthenticationFailure("Account permanently deleted","AUTH_REJECTED")))
        assertTrue(isDeletedAccountRefusal(NetPlugin.NativeAuthenticationFailure("Account deleted","AUTH_REJECTED")))
        for(other in listOf(NetPlugin.NativeAuthenticationFailure("Account permanently deleted","CLIENT_UPDATE_REQUIRED"),
            NetPlugin.NativeAuthenticationFailure("Account permanently deleted!","AUTH_REJECTED"),
            NetPlugin.NativeAuthenticationFailure("x Account deleted","AUTH_REJECTED"),
            NetPlugin.NativeAuthenticationFailure("Аккаунт заблокирован администрацией SKAM","AUTH_REJECTED"),
            NetPlugin.NativeAuthenticationFailure("вход отклонён","AUTH_REJECTED"),
            DmV2TransportFailure("Account deleted"),DmV2Refusal("Account deleted"),RuntimeException("Account deleted")))
            assertFalse(other.toString(),isDeletedAccountRefusal(other))
    }

    /** An entry's line made before its first connect: empty, its own, and a socket that the first reconnect signs in joins it. */
    @Test fun anEmptyLineTakesItsFirstSocketLater() {
        val r=Rig();assertNull(r.line.current());assertFalse(r.line.closed)
        val first=r.socket();r.line.attach(r.issuer,first);assertSame(first,r.line.current())
        first.revoke();assertNull(r.line.current())
        r.line.close();illegal { r.line.attach(r.issuer,r.socket()) }
    }
}
