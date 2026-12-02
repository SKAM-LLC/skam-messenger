package com.skammessenger.history

/** Text-only native application request. No account, origin, device keys, ciphertext,
 * envelope, revision, receipt or deletion flag is accepted from the interface.
 * Stable logicalId/createdAt are required for an exact retry after an uncertain reply.
 * Plaintext String belongs to the composing UI; this is not a secret-key container and
 * cannot promise JVM String erasure. Native encrypted/history byte buffers are wiped separately.
 */
internal data class NativeDmTextDraft(val peer:String,val logicalId:String,val createdAt:Long,val text:String)

/** Inner format 2: a new message (revision 0: a text with an optional reply or forward, or a reaction) or a later
 * revision of the author's own message (an edit or a tombstone). No account, origin or keys from the interface; a
 * stable logicalId/revision/createdAt for an exact retry. */
internal data class NativeDmMessageDraft(val peer:String,val logicalId:String,val revision:Long,val createdAt:Long,
                                         val body:com.skammessenger.ratchet.DmChatBody)

/** A group message from the interface (the group plaintext, DEVICE-IDENTITY-WIRE-FORMAT 7.6): the group and the content;
 * account, origin and keys are native. A stable logicalId/revision/createdAt makes a retry the same message. */
internal data class NativeGroupMessageDraft(val group:Long,val logicalId:String,val revision:Long,val createdAt:Long,
                                            val body:com.skammessenger.ratchet.DmChatBody)
