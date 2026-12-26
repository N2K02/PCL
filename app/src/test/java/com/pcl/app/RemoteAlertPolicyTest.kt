package com.pcl.app

import com.pcl.app.PermissionOutcome.Next
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAlertPolicyTest {
    @Test fun remoteFollowsItsOwnRingerSwitch() {
        assertTrue(RemoteAlertPolicy.rings(RemoteAlertPolicy.NORMAL))
        assertTrue(RemoteAlertPolicy.vibrates(RemoteAlertPolicy.NORMAL))
        assertFalse(RemoteAlertPolicy.rings(RemoteAlertPolicy.VIBRATE))
        assertTrue(RemoteAlertPolicy.vibrates(RemoteAlertPolicy.VIBRATE))
        assertFalse(RemoteAlertPolicy.rings(RemoteAlertPolicy.SILENT))
        assertFalse(RemoteAlertPolicy.vibrates(RemoteAlertPolicy.SILENT))
    }

    @Test fun dialledNumberBelongsOnlyToTheCallThatFollows() {
        assertTrue(GatewayDialCarryover.belongsToNewCall(1_000L, 1_000L))
        assertTrue(GatewayDialCarryover.belongsToNewCall(1_000L, 21_000L))
        assertFalse(GatewayDialCarryover.belongsToNewCall(1_000L, 21_001L))
        assertFalse(GatewayDialCarryover.belongsToNewCall(0L, 5_000L))
        assertFalse(GatewayDialCarryover.belongsToNewCall(9_000L, 5_000L))
    }

    @Test fun permanentRefusalLeadsToSettingsInsteadOfADeadButton() {
        assertEquals(Next.CONTINUE, PermissionOutcome.next(answered = true, refused = emptyList()))
        assertEquals(Next.ASK_AGAIN, PermissionOutcome.next(answered = true, refused = listOf(true)))
        assertEquals(Next.OPEN_SETTINGS, PermissionOutcome.next(answered = true, refused = listOf(true, false)))
        assertEquals("Dialog closed without an answer", Next.ASK_AGAIN,
            PermissionOutcome.next(answered = false, refused = listOf(false)))
    }
}
