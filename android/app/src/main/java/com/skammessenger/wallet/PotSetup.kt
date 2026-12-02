package com.skammessenger.wallet

import org.json.JSONObject

/** Reuses the existing participant proof; creating a pot also joins its creator. */
internal object PotSetup {
    fun join(config:PotConfig,owner:String,recovery:WalletRecovery):JSONObject {
        require(owner in config.members)
        val address=PotNativeKeys.address(recovery,config)
        return PotJson.event(config,owner,"pot_join").put("address",address)
            .put("proof",PotNativeKeys.sign(recovery,config,PotNativeKeys.proof(config,owner,address)))
            .apply{if(owner==config.creator)put("bootstrap",PotNativeKeys.address(recovery,config,1))}
    }
    fun creatorEvents(config:PotConfig,owner:String,recovery:WalletRecovery):List<JSONObject> {
        require(owner==config.creator)
        return listOf(PotJson.event(config,owner,"pot_create").put("config",PotJson.config(config)),join(config,owner,recovery))
    }
}
