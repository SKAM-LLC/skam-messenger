package com.skammessenger;

import android.content.Context;
import javax.crypto.Cipher;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** Opt-in local test APK only. Not controlled by intents, JS, preferences or the server. */
public final class QaAccessMode {
    private QaAccessMode() {}
    private static final Set<Cipher> automatic=Collections.newSetFromMap(new WeakHashMap<>());
    public static boolean allowed(boolean requested,boolean debug,boolean qa,String packageName,String endpoint) {
        return requested && debug && qa && "com.skammessenger.securitytest".equals(packageName)
            && "ws://127.0.0.1:18151".equals(endpoint);
    }
    public static boolean enabled(Context context) {
        return allowed(BuildConfig.QA_NO_AUTH,BuildConfig.DEBUG,BuildConfig.QA_BUILD,context.getPackageName(),BuildConfig.QA_SERVER_URL);
    }
    public static synchronized void markAutomatic(Context context,Cipher cipher) {
        if(!enabled(context))throw new IllegalStateException("Automatic wallet access is limited to local device tests");
        automatic.add(cipher);
    }
    public static synchronized boolean consumeAutomatic(Context context,Cipher cipher) {
        return enabled(context) && automatic.remove(cipher);
    }
}
