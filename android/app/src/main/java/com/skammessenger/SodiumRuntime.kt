package com.skammessenger

import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid

/**
 * Process-wide JNI binding, not account state. Each SodiumAndroid constructor
 * registers JNA native methods and global references. Rebinding per vault,
 * plugin or signature check eventually exhausts Android's reference table.
 * Keys and mutable cipher state stay in each caller's owned byte arrays.
 */
internal object SodiumRuntime {
    val instance: LazySodiumAndroid by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LazySodiumAndroid(SodiumAndroid())
    }
}
