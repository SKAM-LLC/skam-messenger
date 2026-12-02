package com.skammessenger.ratchet

import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** A fixed refusal code (listed on [GroupRosterSignerVerifier]); never carries signed text, keys or signatures. */
internal class GroupRosterSignerFailure(val code: String) : RuntimeException(code)

/**
 * Signer check of ONE untrusted chain revision ([UntrustedRosterRevision] of [GroupV2ReadTransport]) against the pinned
 * server origin and the group the caller asked for. It certifies exactly three Ed25519 signatures over the exact received
 * bytes and their identity/scope/list binding, the checks server/group-v2.js made at acceptance (`submit_group_roster_v2`,
 * `evidenceVerifies`), in this order:
 *  1. exact UTF-8 (an unpaired surrogate is refused, never replaced) and bounds of the roster (≤ 32768), certificate
 *     (≤ 4096) and list (≤ 8192) texts, and the canonical 64-byte base64url form of all three signatures, before any crypto;
 *  2. `roster.from.account` of the raw parse is ONLY a key-discovery hint: certificate and list must verify under that
 *     ACCOUNT key ([DmV2Wire.DEVICE_DOMAIN], [DmV2Wire.DEVICE_LIST_DOMAIN]) before they are parsed;
 *  3. certificate/list server and account, `listRevision`, then [DeviceIdentity.authorizeDevice] (device, epoch,
 *     certificate revision and hash, status `active`) under the SAVED signed list;
 *  4. the roster verifies under the certified DEVICE key ([GroupRosterV2Wire.ROSTER_DOMAIN]) before it is parsed; then its
 *     server, group, revision and `from` (account, device, epoch) are bound.
 * Nothing is re-serialized. The raw parsed certificate, list and roster objects serve nothing but the hint.
 *
 * Historical evidence: the saved list is the one the server held when it accepted the revision. A certificate that expired
 * since, or a device revoked by a later list, does not unsign history; whether that device may send NEW messages is the
 * current device registry's separate question. No clock is read and no chronology policy is added: the unsigned
 * `acceptedAt` and the author-chosen `issued` are no time authority, and `acceptedAt` is not carried.
 *
 * A [SignerCheckedGroupRoster] is NOT an accepted roster, NOT current live authority and NOT a TOFU pin. Nothing is
 * written, pinned, keyed or ACKed here. Failures are [GroupRosterSignerFailure] with a fixed code and no source material:
 * identity, group, size, utf16, signature-form, account, certificate-signature, list-signature, certificate, list, scope,
 * list-revision, device-absent, device-revoked, certificate-stale, roster-signature, roster, revision, signer; and for
 * [SignerCheckedGroupRoster.validateStructure]: argument, root, parent, closed, authority, transition.
 */
internal class GroupRosterSignerVerifier(private val server: String) {
    init { if (!DeviceIdentity.isServerOrigin(server)) signerFail("identity") }

    fun verify(raw: UntrustedRosterRevision, expectedGroup: Long): SignerCheckedGroupRoster =
        SignerCheckedGroupRoster.authenticate(server, raw, expectedGroup)
}

/**
 * The three signed texts of one revision after [GroupRosterSignerVerifier.verify]: private copies, handed out only as fresh
 * copies or fresh parses, so no caller mutation reaches later checks. Signer-checked ONLY (see the verifier).
 */
internal class SignerCheckedGroupRoster private constructor(
    val server: String, val group: Long, val revision: Long,
    /** SHA-256 hex of the exact signed roster bytes (what a child names as `parent.digest`). */
    val digest: String,
    val signerAccount: String, val signerDevice: String, val signerEpoch: Long,
    /** The certified device key the roster signature verified under. */
    val signingKey: String,
    val certificateSha256: String, val listRevision: Long,
    val rosterSig: String, val certSig: String, val listSig: String,
    private val signedRoster: ByteArray, private val signedCert: ByteArray, private val signedList: ByteArray,
) {
    fun rosterBytes(): ByteArray = signedRoster.copyOf()
    fun certificateBytes(): ByteArray = signedCert.copyOf()
    fun listBytes(): ByteArray = signedList.copyOf()
    fun roster(): GroupRoster = GroupRosterV2Wire.parseRoster(signedRoster)
    fun certificate(): DeviceCertificate = DeviceIdentity.parseCertificate(signedCert)
    fun deviceList(): DeviceList = DeviceIdentity.parseDeviceList(signedList)

    /**
     * STRUCTURAL link of this revision to [parent] (`null` only for revision 1) under the CALLER-TRUSTED genesis digest and
     * owner, never under anything a server reply states. See [StructureOnlyRosterLink] for what it does not cover.
     */
    fun validateStructure(parent: SignerCheckedGroupRoster?, expectedGenesisDigest: String, expectedGenesisOwner: String): StructureOnlyRosterLink =
        StructureOnlyRosterLink.check(parent, this, expectedGenesisDigest, expectedGenesisOwner)

    companion object {
        /** The only producer: the complete check described on [GroupRosterSignerVerifier]. */
        internal fun authenticate(server: String, raw: UntrustedRosterRevision, expectedGroup: Long): SignerCheckedGroupRoster {
            signerNeed(DeviceIdentity.isServerOrigin(server), "identity")
            signerNeed(expectedGroup in 1..MAX_SAFE, "group")
            val e = raw.evidence
            // 1. Bounds, exact bytes and signature form, before any cryptography.
            val rosterBytes = exactUtf8(raw.text, GroupRosterV2Wire.MAX_ROSTER_BYTES)
            val certBytes = exactUtf8(e.certText, DeviceIdentity.MAX_BYTES)
            val listBytes = exactUtf8(e.listText, DeviceIdentity.MAX_LIST_BYTES)
            signerNeed(SIG_64.matches(raw.sig) && SIG_64.matches(e.certSig) && SIG_64.matches(e.listSig), "signature-form")
            // 2. Account key from the untrusted parse, used for discovery only; exact cert/list bytes verified before parsing.
            val account = raw.roster.from.account
            signerNeed(KEY_32.matches(account), "account")
            signerNeed(DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN, certBytes, e.certSig, account), "certificate-signature")
            signerNeed(DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN, listBytes, e.listSig, account), "list-signature")
            val cert = parsedAs("certificate") { DeviceIdentity.parseCertificate(certBytes) }
            val list = parsedAs("list") { DeviceIdentity.parseDeviceList(listBytes) }
            // 3. Scope and the device's standing in the list saved at acceptance (not the current registry).
            signerNeed(cert.server == server && cert.account == account && list.server == server && list.account == account, "scope")
            signerNeed(list.revision == e.listRevision, "list-revision")
            try { DeviceIdentity.authorizeDevice(cert, list) } catch (x: DeviceIdentityException) {
                signerFail(when (x.code) { "unknown-device" -> "device-absent"; "revoked" -> "device-revoked"; "stale-certificate" -> "certificate-stale"; else -> "scope" })
            }
            // 4. Roster under the certified DEVICE key, then parsed and bound.
            signerNeed(DeviceIdentity.verify(GroupRosterV2Wire.ROSTER_DOMAIN, rosterBytes, raw.sig, cert.signingKey), "roster-signature")
            val roster = parsedAs("roster") { GroupRosterV2Wire.parseRoster(rosterBytes) }
            signerNeed(roster.server == server, "scope")
            signerNeed(roster.group == expectedGroup, "group")
            signerNeed(roster.revision == raw.revision, "revision")
            signerNeed(roster.from.account == account && roster.from.device == cert.device && roster.from.epoch == cert.epoch, "signer")
            return SignerCheckedGroupRoster(server, roster.group, roster.revision, roster.sha256, account, cert.device, cert.epoch, cert.signingKey,
                cert.sha256, list.revision, raw.sig, e.certSig, e.listSig, rosterBytes, certBytes, listBytes)
        }
    }
}

/**
 * STRUCTURE ONLY. [GroupRosterV2Wire.checkTransition] over fresh parses of two signer-checked revisions: parent group,
 * server, revision and digest, the closed parent, and membership/owner/admin/info authority. The root is the caller's
 * trusted genesis digest and owner, checked whenever revision 1 is one side of the link; a longer chain is anchored only by
 * walking it link by link from revision 1 under the same genesis.
 *
 * NOT covered: validity of `add` invitations, `exit` statements and `deletion` events, membership contexts, the departure
 * barrier, server CAS and current device authority. This is NOT acceptance: a durable pin, group key, history or ACK still
 * requires the accepted invitations, authenticated member contexts and deletion events that this type does not carry.
 */
internal class StructureOnlyRosterLink private constructor(
    val roster: SignerCheckedGroupRoster,
    val parentDigest: String?,
    val genesisDigest: String,
    val kind: String,
    val owner: String,
    val info: String?,
    private val memberList: List<String>,
    private val adminList: List<String>,
) {
    fun members(): List<String> = ArrayList(memberList)
    fun admins(): List<String> = ArrayList(adminList)

    companion object {
        internal fun check(parent: SignerCheckedGroupRoster?, child: SignerCheckedGroupRoster, genesisDigest: String, genesisOwner: String): StructureOnlyRosterLink {
            signerNeed(HEX_32.matches(genesisDigest) && KEY_32.matches(genesisOwner), "argument")
            val r = child.roster()
            val p = parent?.roster()
            if (r.revision == 1L) {
                signerNeed(p == null, "parent")
                signerNeed(r.sha256 == genesisDigest && r.owner == genesisOwner, "root")
            } else {
                signerNeed(p != null, "parent")
                if (p!!.revision == 1L) signerNeed(p.sha256 == genesisDigest && p.owner == genesisOwner, "root")
            }
            val expect = try { GroupRosterV2Wire.checkTransition(p, p?.sha256, r) } catch (x: DeviceIdentityException) {
                signerFail(if (x.code in TRANSITION_CODES) x.code else "transition")
            }
            return StructureOnlyRosterLink(child, p?.sha256, genesisDigest, r.op.kind, expect.owner, expect.info, ArrayList(expect.members), ArrayList(expect.admins))
        }
        private val TRANSITION_CODES = setOf("parent", "closed", "authority", "transition")
    }
}

private const val MAX_SAFE = 9007199254740991L
private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
private val HEX_32 = Regex("[0-9a-f]{64}")
/** Canonical base64url of exactly 64 bytes: 86 characters, the last one carrying no stray low bits. */
private val SIG_64 = Regex("[A-Za-z0-9_-]{85}[AQgw]")

private fun signerFail(code: String): Nothing = throw GroupRosterSignerFailure(code)
private fun signerNeed(ok: Boolean, code: String) { if (!ok) signerFail(code) }
private inline fun <T> parsedAs(code: String, block: () -> T): T =
    try { block() } catch (_: DeviceIdentityException) { signerFail(code) } catch (_: IllegalArgumentException) { signerFail(code) }

/** Exact UTF-8 of a received string within [max] bytes; an unpaired surrogate is refused, never replaced. */
private fun exactUtf8(s: String, max: Int): ByteArray {
    signerNeed(s.isNotEmpty() && s.length <= max, "size")   // UTF-8 never has fewer bytes than UTF-16 units
    val buf = try {
        Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(s))
    } catch (_: CharacterCodingException) { signerFail("utf16") }
    val b = ByteArray(buf.remaining()).also { buf.get(it) }
    signerNeed(b.size <= max, "size")
    return b
}
