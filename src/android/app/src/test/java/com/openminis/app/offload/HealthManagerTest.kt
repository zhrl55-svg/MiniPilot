package com.openminis.app.offload

import androidx.health.connect.client.HealthConnectClient
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PLAN-health-connect v2 Step 6] The pure SDK-status branch (Step 1):
 * no Context, no HealthConnectClient instance, just the mapping from the
 * SDK's own status Int to our [HealthManager.Availability] enum.
 */
class HealthManagerTest {

    @Test
    fun `SDK_AVAILABLE maps to AVAILABLE`() {
        assertEquals(
            HealthManager.Availability.AVAILABLE,
            HealthManager.availabilityForSdkStatus(HealthConnectClient.SDK_AVAILABLE),
        )
    }

    @Test
    fun `SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED maps to UPDATE_REQUIRED`() {
        assertEquals(
            HealthManager.Availability.UPDATE_REQUIRED,
            HealthManager.availabilityForSdkStatus(HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED),
        )
    }

    @Test
    fun `SDK_UNAVAILABLE maps to UNAVAILABLE`() {
        assertEquals(
            HealthManager.Availability.UNAVAILABLE,
            HealthManager.availabilityForSdkStatus(HealthConnectClient.SDK_UNAVAILABLE),
        )
    }

    @Test
    fun `an unknown future status degrades to UNAVAILABLE, not AVAILABLE`() {
        // Fails closed: a status the SDK might add later must never be
        // silently treated as "usable".
        assertEquals(
            HealthManager.Availability.UNAVAILABLE,
            HealthManager.availabilityForSdkStatus(-999),
        )
    }
}
