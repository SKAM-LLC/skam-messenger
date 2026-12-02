# R8 for the Google Play build (Play Console 2026-11-17: «Оптимизация DEX-кода ниже нашего порога», obfuscation 0 %).
# The app is open source: renaming hides nothing that matters; what it gives is a smaller, faster app. R8 is deterministic,
# so the same sources and these rules give the same APK, and each release's mapping.txt goes into the bundle (and is kept
# with the release) to read crash traces. What must keep its names is kept below: everything reached by name from native
# code, from JNA, through Java reflection or by a library's own serialization.

# Crash traces with line numbers (read back with the release's mapping).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions

# JNI: a native method's class and name are its symbol (Java_<class>_<method>).
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# Our own native crypto (libskam_ratchet): its whole package, as the library calls back into it by name.
-keep class com.skammessenger.ratchet.** { *; }

# The module host's types (ModuleCall, JSObject): kept whole. No module method is called by its name any more
# (docs/json-wire-plan-2026-11-24.md: NativeSession names every call in Kotlin), so R8 drops the ones nothing calls.
-keep class com.skammessenger.host.** { *; }

# NetPlugin reads OkHttp's RealWebSocket.taskQueue by reflection (to close a socket without its executor).
-keepclassmembers class okhttp3.internal.ws.RealWebSocket {
    *** taskQueue;
}

# libsodium through lazysodium and JNA: JNA binds Java interface methods to native symbols by their names.
-keep class com.goterl.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep interface * extends com.sun.jna.Library { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# SQLCipher (the vault's database): its JNI reaches its classes by name.
-keep class net.zetetic.** { *; }

# Trust Wallet Core: JNI classes and the protobuf messages it reads and writes by field name.
-keep class wallet.core.** { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }

# WebRTC (calls): its native side calls Java classes and methods by name. libjingle_peerconnection_so's JNI_OnLoad
# looks up org.jni_zero.JniInit (webrtc-sdk 144 registers its natives through jni_zero) - renamed, the call crashed (QA 2.0.125-r8).
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.webrtc.**
-dontwarn org.jni_zero.**

-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
