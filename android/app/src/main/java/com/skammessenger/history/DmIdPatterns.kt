package com.skammessenger.history

/** The ids' patterns, made once. Each vault transaction built its helpers (the ledgers,
 * the profile, link and media state) and each of those compiled its own copies again - a dozen ICU regex objects a transaction,
 * with native parts freed through finalizers. Checked without a regex at all (IdShape). */
internal object DmIdPatterns {
    /** A 16-byte id in base64url (22 characters). */
    val ID_16=IdShape.ID_16
    /** A 32-byte key in base64url (43 characters). */
    val KEY_32=IdShape.KEY_32
    /** 43 base64url characters, any last one. */
    val CHARS_43=IdShape.CHARS_43
    /** An ISO time to the second, UTC. */
    val ISO=IdShape.ISO
}
