package com.skammessenger.history

/** The direct chat open on screen. The intake receives that person's waiting
 * envelopes before the rest of a long queue (NativeDmTextIncomingCoordinator). The chat screen writes it, the intake reads it. */
internal object NativeIntakeFocus { @Volatile var peer:String?=null
    /** The group chat open on screen: its envelopes before the rest of the group queue (NativeDmRuntime.receiveGroupMessages). */
    @Volatile var group:Long?=null }
