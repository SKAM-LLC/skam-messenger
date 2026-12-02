package com.skammessenger

import android.content.Context

/** Where this build is distributed: the Play build (res/values bool play_store, true only
 * in the play build type's resources) has no self-updater, no «Пространства», no keep-alive channel and no broad photo
 * access - Google Play's rules. The website build keeps them. */
internal object Store {
    fun play(context:Context)=context.resources.getBoolean(R.bool.play_store)
    /** The crypto wallet, gifts and shared pots: in every build but a Play build without them (owner
     * 2026-11-03: the Play build has the wallet again, from the company's developer account; R.bool.play_wallet). */
    fun wallet(context:Context)=!play(context) || context.resources.getBoolean(R.bool.play_wallet)
    /** The test networks' things - the Tron Nile test coins and the groups' shared pots (Nile only for now): not in the Play
     * build, elsewhere with the
     * wallet. */
    fun testnet(context:Context)=(!play(context) || context.resources.getBoolean(R.bool.test_pots)) && wallet(context)
}
