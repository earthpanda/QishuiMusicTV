package com.earthpanda.qishuimusictv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrExpiryTest {
    @Test fun serverDateDeterminesDeadlineDespiteDeviceClockSkew() {
        assertEquals(310_000L, QrExpiry.deadline(10_000, 1_800_000_000_000, 1_700_000_000_000, 1_800_000_300))
    }

    @Test fun missingOrInvalidServerExpiryUsesBoundedFallback() {
        assertEquals(190_000L, QrExpiry.deadline(10_000, 0, 1_800_000_000_000, 0))
        assertEquals(190_000L, QrExpiry.deadline(10_000, 1_800_000_000_000, 1_800_000_000_000, Long.MAX_VALUE))
        assertEquals(10_000L, QrExpiry.deadline(10_000, 1_800_000_000_000, 1_800_000_000_000, 1_799_999_999))
    }

    @Test fun refreshOnlyUnscannedExpiredOrOverdueWaitingSessions() {
        assertTrue(QrExpiry.shouldRefresh("expired", false, false))
        assertTrue(QrExpiry.shouldRefresh("waiting", false, true))
        assertFalse(QrExpiry.shouldRefresh("waiting", false, false))
        assertFalse(QrExpiry.shouldRefresh("limited", false, true))
        assertFalse(QrExpiry.shouldRefresh("waiting", true, true))
        assertFalse(QrExpiry.shouldRefresh("expired", true, true))
        assertFalse(QrExpiry.shouldRefresh("success", false, true))
    }
}
