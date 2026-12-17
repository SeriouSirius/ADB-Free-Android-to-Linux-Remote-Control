package com.androidlinuxremote.agent.clipboard

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe SHA-256 loop-prevention filter ensuring incoming remote clipboard updates
 * are never echoed back to the Linux client.
 */
class ClipboardLoopFilter {
    private val lock = Any()
    private var lastRemoteHash: ByteArray? = null
    private var lastLocalHash: ByteArray? = null
    private val sequenceCounter = AtomicLong(0L)

    /**
     * Records the SHA-256 hash of an incoming remote clipboard payload BEFORE writing it
     * to `ClipboardManager`.
     */
    fun recordRemoteApplied(data: ByteArray) {
        val hash = sha256(data)
        synchronized(lock) {
            lastRemoteHash = hash
            lastLocalHash = hash
        }
    }

    /**
     * Returns a monotonically increasing `sequence_id` if [data] should be transmitted to Linux,
     * or `null` if it is empty, matches the most recently applied remote clipboard (echo),
     * or is a duplicate passive notification.
     */
    fun shouldSendLocal(data: ByteArray, allowResendSameLocal: Boolean = false): Long? {
        if (data.isEmpty()) return null
        val hash = sha256(data)
        synchronized(lock) {
            if (lastRemoteHash != null && lastRemoteHash!!.contentEquals(hash)) {
                return null
            }
            if (!allowResendSameLocal && lastLocalHash != null && lastLocalHash!!.contentEquals(hash)) {
                return null
            }
            lastRemoteHash = null
            lastLocalHash = hash
        }
        return sequenceCounter.incrementAndGet()
    }

    companion object {
        fun sha256(data: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(data)
    }
}
