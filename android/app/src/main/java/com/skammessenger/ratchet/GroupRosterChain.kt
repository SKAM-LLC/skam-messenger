package com.skammessenger.ratchet

/** The trusted root of a group's chain on this device: the digest and owner of revision 1, learned from this account's own
 * creation or from an invitation it accepted (its `genesis`), never from a server reply. */
internal data class GroupRosterRoot(val digest: String, val owner: String)

/** One accepted revision as stored: the exact signed texts it was accepted with (§4в evidence), enough to check it again. */
internal class StoredRosterRevision(val revision: Long, val text: String, val sig: String, val certText: String, val certSig: String,
    val listText: String, val listSig: String, val listRevision: Long, val digest: String)

/**
 * The pinned head of an accepted chain: what sending and receiving rely on. [since] is each member's start of its current
 * continuous membership, computed from the chain; [lifecycles] are the membership contexts the server sent with the last head
 * page (its assertion, kept to bind later exit statements); [closed] once a `close` revision is accepted.
 */
internal class AcceptedRosterHead(val group: Long, val revision: Long, val digest: String, val root: GroupRosterRoot,
    val owner: String, val members: List<String>, val admins: List<String>, val info: String?, val closed: Boolean,
    val since: Map<String, Long>, val lifecycles: Map<String, String>)

/** Roster rows of the vault's single FULL transaction, beside [GroupTx]. */
internal interface GroupRosterTx {
    fun rosterHead(group: Long): AcceptedRosterHead?
    fun putRosterHead(head: AcceptedRosterHead)
    fun rosterRevision(group: Long, revision: Long): StoredRosterRevision?
    /** Immutable: an accepted revision is never replaced by other bytes. */
    fun putRosterRevision(group: Long, revision: StoredRosterRevision)
}

/** A fixed refusal code; nothing was pinned. Codes of [GroupRosterSignerVerifier] and its structural link pass through; own:
 * argument, root, corrupt, gap, conflict, exit, exit-signature, deletion, deletion-unverified, invitation, empty, state,
 * contexts, since. */
internal class GroupRosterRefused(val code: String) : RuntimeException(code)

/**
 * Client acceptance of a group's signed roster chain (GROUP-ROSTER-V2-FORMAT-PROPOSAL §1, §4): one page of untrusted chain
 * revisions is walked link by link from the pinned head (or from revision 1 under the caller's trusted [GroupRosterRoot]), each
 * revision checked by [GroupRosterSignerVerifier] (device signature under the evidence saved at acceptance) and by its
 * structural link (parent, authority, membership), and its proofs where this device can judge them:
 *  - `exit`: each statement verifies under the departing ACCOUNT key over its exact bytes, then applies to the membership the
 *    chain shows (its `since`), the parent revision and owner, and the lifecycle the server's context gave for that account when
 *    this device pinned one (on a first walk through history no context exists: the account signature and `since` bind it);
 *  - `add` of this account: an invitation it accepted from the signing owner under the same genesis;
 *  - `deletion`: each proof against the server's deletion event for this group (§4б, fetched by the caller before the
 *    transaction): the subject, the proof's lifecycle (and a pinned context's), its departure seq, and the membership start
 *    the chain shows. The server is the authority for account lifecycle (a stated boundary, no server signature); without its
 *    event the walk stops (`deletion-unverified`) rather than trusting the transition alone.
 * An already accepted revision seen again must be the same exact bytes (`conflict`, never a silent switch); a gap stops. At the
 * head the server's state and membership contexts must match the chain. All accepted revisions and the new head are written in
 * the caller's ONE transaction, or nothing is. Not covered: the departure barrier and the server CAS (server rules), current
 * device authority for NEW messages (the device registry), Megolm keys, history and ACKs.
 */
internal object GroupRosterChain {
    fun accept(tx: GroupRosterTx, server: String, page: UntrustedGroupRosterPage, root: GroupRosterRoot, self: String,
               invitations: List<InviteControl> = emptyList(), deletions: Map<String, UntrustedDeletionEvent> = emptyMap()): AcceptedRosterHead {
        need(KEY_32.matches(self) && HEX_32.matches(root.digest) && KEY_32.matches(root.owner), "argument")
        val group = page.group
        val verifier = GroupRosterSignerVerifier(server)
        val prior = tx.rosterHead(group)
        if (prior != null) need(prior.group == group && prior.root == root, "root")
        var parent = prior?.let { stored(tx, verifier, group, it.revision, it.digest) }
        var state = prior?.let { State.of(it) }
        val accepted = ArrayList<StoredRosterRevision>()
        for (raw in page.revisions) {
            val at = state?.revision ?: 0L
            if (raw.revision <= at) {
                // Accepted already (here or before): the same revision is the same signed bytes, or a visible conflict.
                val known = accepted.firstOrNull { it.revision == raw.revision } ?: tx.rosterRevision(group, raw.revision) ?: refuse("corrupt")
                need(DeviceIdentity.sha256Hex(raw.text.toByteArray(Charsets.UTF_8)) == known.digest, "conflict")
                continue
            }
            need(raw.revision == at + 1, "gap")
            val checked = signer { verifier.verify(raw, group) }
            val link = signer { checked.validateStructure(parent, root.digest, root.owner) }
            val roster = checked.roster()
            when (link.kind) {
                "exit" -> exits(server, roster, parent!!.roster(), state!!)
                "deletion" -> deletions(roster, state!!, deletions)
                "add" -> if (self in roster.op.subject) joined(server, group, root, roster, self, invitations)
            }
            state = (state ?: State.EMPTY).next(roster, link)
            val e = raw.evidence
            accepted += StoredRosterRevision(raw.revision, raw.text, raw.sig, e.certText, e.certSig, e.listText, e.listSig, e.listRevision, checked.digest)
            parent = checked
        }
        val s = state ?: refuse("empty")
        var lifecycles = s.lifecycles
        page.contexts?.let { contexts ->
            // The page reached the server's head: its state is the chain's, and its contexts describe the chain's members. A group
            // the server closed without a revision (its owner's account was deleted: no succession) has no active membership left,
            // so no contexts (the read transport checks that): the pinned lifecycles stay, and a closed group takes no transition.
            need(s.revision == page.state.revision && s.digest == page.state.digest, "state")
            if (!s.closed && page.state.status == "open") {
                need(contexts.map { it.account }.toSet() == s.members.toSet(), "contexts")
                contexts.forEach { need(s.since[it.account] == it.since, "contexts") }
                lifecycles = contexts.associate { it.account to it.lifecycle }
            }
        }
        val head = AcceptedRosterHead(group, s.revision, s.digest, root, s.owner, s.members, s.admins, s.info, s.closed, s.since, lifecycles)
        accepted.forEach { tx.putRosterRevision(group, it) }
        tx.putRosterHead(head)
        return head
    }

    /** The pinned revision, checked again from its stored exact texts (a damaged row refuses, never a silent repin). */
    private fun stored(tx: GroupRosterTx, verifier: GroupRosterSignerVerifier, group: Long, revision: Long, digest: String): SignerCheckedGroupRoster {
        val r = tx.rosterRevision(group, revision) ?: refuse("corrupt")
        need(r.digest == digest, "corrupt")
        val raw = try {
            val roster = GroupRosterV2Wire.parseRoster(r.text.toByteArray(Charsets.UTF_8))
            val cert = DeviceIdentity.parseCertificate(r.certText.toByteArray(Charsets.UTF_8))
            val list = DeviceIdentity.parseDeviceList(r.listText.toByteArray(Charsets.UTF_8))
            UntrustedRosterRevision(r.revision, r.text, r.sig, roster, UntrustedSignerEvidence(r.certText, r.certSig, r.listText, r.listSig, r.listRevision, cert, list), 0)
        } catch (_: DeviceIdentityException) { refuse("corrupt") } catch (_: IllegalArgumentException) { refuse("corrupt") }
        val checked = try { verifier.verify(raw, group) } catch (_: GroupRosterSignerFailure) { refuse("corrupt") }
        need(checked.digest == digest, "corrupt")
        return checked
    }

    private fun exits(server: String, roster: GroupRoster, parent: GroupRoster, state: State) {
        roster.op.subject.forEachIndexed { i, account ->
            val p = roster.op.proofs.getOrNull(i) ?: refuse("exit")
            need(p.kind == "exit" && p.statement != null && p.sig != null, "exit")
            val bytes = canonicalB64(p.statement!!) ?: refuse("exit")
            need(bytes.size <= GroupRosterV2Wire.MAX_STATEMENT_BYTES, "exit")
            // The departing ACCOUNT key signed its own statement; it is parsed only after the signature verifies.
            need(DeviceIdentity.verify(GroupRosterV2Wire.EXIT_DOMAIN, bytes, p.sig!!, account), "exit-signature")
            val st = try { GroupRosterV2Wire.parseExitStatement(bytes) } catch (_: DeviceIdentityException) { refuse("exit") }
            val since = state.since[account] ?: refuse("exit")
            val ctx = ExitContext(server, roster.group, account, state.lifecycles[account] ?: st.lifecycle, since, roster.revision - 1, parent.owner)
            need(GroupRosterV2Wire.exitStatementApplies(st, ctx), "exit")
        }
    }

    private fun deletions(roster: GroupRoster, state: State, events: Map<String, UntrustedDeletionEvent>) {
        roster.op.subject.forEachIndexed { i, account ->
            val p = roster.op.proofs.getOrNull(i) ?: refuse("deletion")
            need(p.kind == "deletion" && p.account == account && p.eventId != null && p.lifecycle != null && p.seq != null, "deletion")
            val e = events[p.eventId] ?: refuse("deletion-unverified")
            need(e.group == roster.group && e.eventId == p.eventId && e.account == account && e.lifecycle == p.lifecycle && e.seq == p.seq &&
                e.since == state.since[account] && (state.lifecycles[account] ?: e.lifecycle) == e.lifecycle, "deletion")
        }
    }

    /** This account's own `add`: signed by the inviting owner under the genesis of an invitation it accepted. */
    private fun joined(server: String, group: Long, root: GroupRosterRoot, roster: GroupRoster, self: String, invitations: List<InviteControl>) {
        val proof = roster.op.proofs.getOrNull(roster.op.subject.indexOf(self)) ?: refuse("invitation")
        need(invitations.any { it.server == server && it.group == group && it.genesis == root.digest && it.toAccount == self &&
            it.from.account == roster.from.account && it.invitationId == proof.invitationId }, "invitation")
    }

    private class State(val revision: Long, val digest: String, val owner: String, val members: List<String>, val admins: List<String>,
                        val info: String?, val closed: Boolean, val since: Map<String, Long>, val lifecycles: Map<String, String>) {
        fun next(roster: GroupRoster, link: StructureOnlyRosterLink): State {
            val since = LinkedHashMap(this.since); val lifecycles = LinkedHashMap(this.lifecycles)
            when (roster.op.kind) {
                "create" -> { since.clear(); lifecycles.clear(); since[link.owner] = roster.revision }
                "add" -> roster.op.subject.forEach { since[it] = roster.revision }
                "remove", "exit", "deletion" -> roster.op.subject.forEach { since.remove(it); lifecycles.remove(it) }
            }
            val members = link.members()
            need(since.keys == members.toSet(), "since")
            return State(roster.revision, roster.sha256, link.owner, members, link.admins(), link.info, closed || roster.op.kind == "close", since, lifecycles)
        }
        companion object {
            val EMPTY = State(0, "", "", emptyList(), emptyList(), null, false, emptyMap(), emptyMap())
            fun of(h: AcceptedRosterHead) = State(h.revision, h.digest, h.owner, h.members, h.admins, h.info, h.closed, h.since, h.lifecycles)
        }
    }

    private inline fun <T> signer(block: () -> T): T = try { block() } catch (e: GroupRosterSignerFailure) { refuse(e.code) }
    private const val B64_FLAGS = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    /** Base64url bytes only in their canonical spelling (no aliases with stray low bits). */
    private fun canonicalB64(s: String): ByteArray? = try {
        android.util.Base64.decode(s, B64_FLAGS).takeIf { it.isNotEmpty() && android.util.Base64.encodeToString(it, B64_FLAGS) == s }
    } catch (_: IllegalArgumentException) { null }
    private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val HEX_32 = Regex("[0-9a-f]{64}")
    private fun refuse(code: String): Nothing = throw GroupRosterRefused(code)
    private fun need(ok: Boolean, code: String) { if (!ok) refuse(code) }
}
