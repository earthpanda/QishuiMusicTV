package com.earthpanda.qishuimusictv

internal object QrExpiry {
    private const val FALLBACK_MS = 180_000L
    private const val MAX_VALIDITY_MS = 30 * 60_000L

    fun deadline(elapsedMs: Long, serverDateMs: Long, localTimeMs: Long, expiresSeconds: Long): Long {
        val referenceMs = serverDateMs.takeIf { it > 0 } ?: localTimeMs
        val validUntilMs = expiresSeconds.takeIf { it > 0 && it <= Long.MAX_VALUE / 1000 }?.times(1000)
        val remaining = validUntilMs?.minus(referenceMs)?.takeIf { it <= MAX_VALIDITY_MS }?.coerceAtLeast(0) ?: FALLBACK_MS
        return elapsedMs + remaining
    }

    fun shouldRefresh(status: String, scanned: Boolean, deadlineReached: Boolean): Boolean =
        !scanned && (status == "expired" || (status == "waiting" && deadlineReached))
}
