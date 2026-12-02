package com.skammessenger.wallet

import android.content.Context
import android.content.res.Configuration
import kotlin.math.roundToInt

internal object WalletUiScale {
    fun context(base: Context): Context {
        val config = Configuration(base.resources.configuration)
        config.densityDpi = (config.densityDpi * .88f).roundToInt()
        return base.createConfigurationContext(config)
    }
}
