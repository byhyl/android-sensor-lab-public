package com.sensorlab.android.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountAccessTest {
    private val claims = EntitlementVerifier.Claims(
        1, "sensorlab", 7, null, null, listOf("core"), 12, "android", null, 50, 100,
    )
    private val state = AccountState(
        signedIn = true,
        user = AccountUser(7, "user@example.org", "User", "user", true, null),
        deviceId = 12,
        claims = claims,
        entitlementSource = "server",
    )

    @Test fun acceptsOnlySignedInUnexpiredAndBoundOnlineGrant() {
        assertEquals(listOf("core"), state.verifiedClaimsAt(99)?.features)
        assertNull(state.verifiedClaimsAt(100))
        assertNull(state.copy(signedIn = false).verifiedClaimsAt(99))
        assertNull(state.copy(deviceId = 14).verifiedClaimsAt(99))
        assertNull(state.copy(user = state.user?.copy(id = 8)).verifiedClaimsAt(99))
        assertNull(state.copy(claims = claims.copy(deviceId = null)).verifiedClaimsAt(99))
        assertNull(state.copy(entitlementSource = "cache").verifiedClaimsAt(99))
    }

    @Test fun summaryDoesNotProvideAccess() {
        val summary = EntitlementSummary(true, "pro", listOf("core", "reports"), null)
        assertNull(state.copy(claims = null, entitlementSummary = summary).verifiedClaimsAt(99))
    }
}
