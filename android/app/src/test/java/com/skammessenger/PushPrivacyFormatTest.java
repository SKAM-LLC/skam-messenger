package com.skammessenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * The phone opens exactly what the server seals (UI audit S11-02). FIXTURE was produced by server/push.js
 * sealPushMeta(key, { s: "A" x 43, g: 7 }) with key bytes 1..32 (see scripts/test-push-meta.mjs for the server side).
 */
public class PushPrivacyFormatTest {
    private static final String FIXTURE = "jCbTHD0FtqjTFRKF6jM7E4fR2LtLCNMi_qMLjR01cB6XQ2WFw17pnKawMRUjwEjM888_ApWXDCHG30crBV_zk1Efko9NqSI1Nr9uTovL8GWc583zYQ";

    private static byte[] key(int first) {
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) (first + i);
        return key;
    }

    @Test public void opensTheServersSealing() {
        StringBuilder sender = new StringBuilder();
        for (int i = 0; i < 43; i++) sender.append('A');
        assertEquals("{\"s\":\"" + sender + "\",\"g\":7}", PushPrivacy.openPlain(key(1), FIXTURE));
    }

    @Test public void anotherKeyOrAChangedByteOpensNothing() {
        assertNull(PushPrivacy.openPlain(key(2), FIXTURE));
        char flipped = FIXTURE.charAt(20) == 'A' ? 'B' : 'A';
        assertNull(PushPrivacy.openPlain(key(1), FIXTURE.substring(0, 20) + flipped + FIXTURE.substring(21)));
    }

    @Test public void onlyBase64urlIsAccepted() {
        assertNull(PushPrivacy.base64url("abc+def"));
        assertNull(PushPrivacy.openPlain(key(1), "short"));
        assertEquals(3, PushPrivacy.base64url("AQID").length);
    }
}
