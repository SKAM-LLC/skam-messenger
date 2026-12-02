package com.skammessenger.history

import java.io.Closeable

/** Native UI handoff, captured from the original authenticated page binding.
 * Capture/close have no erase effect. Invoke erase on a native worker only AFTER
 * the original explicit confirmation. One attempt; no selector, retry grant or
 * caller-provided disposal proof. true means both erasure and clean scope return.
 * A false reply may follow a durable intent; use original native recovery, never
 * infer that keys survived or repeat deletion on a replacement account. */
internal interface NativeAccountErasure:Closeable {
    fun erase(done:(Boolean)->Unit)
}
