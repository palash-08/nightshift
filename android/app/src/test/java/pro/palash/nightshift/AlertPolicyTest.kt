package pro.palash.nightshift

import org.junit.Assert.*
import org.junit.Test

class AlertPolicyTest {
    private val ring = Room("rev1", "ringing", false, emptyList(), null, emptyList(), false, null)
    private val policy = AlertPolicy()

    @Test fun foregroundRingsLocallyAndBackgroundAlertsOnce() {
        assertEquals(AlertChange.NONE, policy.update(ring, true))
        assertEquals(AlertChange.SHOW, policy.update(ring, false))
        assertEquals(AlertChange.NONE, policy.update(ring.copy(), false))
        assertEquals(AlertChange.CLEAR, policy.update(ring, true))
    }

    @Test fun obsoleteNotificationsAreClearedOrReplaced() {
        policy.update(ring, false)
        assertEquals(AlertChange.SHOW, policy.update(ring.copy(revision = "rev2"), false))
        assertEquals(AlertChange.CLEAR, policy.update(ring.copy(phase = "active"), false))
        assertEquals(AlertChange.NONE, policy.update(ring.copy(phase = "recovered"), false))
        policy.update(ring, false)
        assertEquals(AlertChange.CLEAR, policy.update(null, false))
    }

    @Test fun onlyCurrentIncomingCallActionsAreAccepted() {
        for (kind in listOf("answer", "hangup")) {
            val action = AlertAction("rev1", kind)
            assertTrue(action.matches(ring))
            assertFalse(action.matches(ring.copy(revision = "rev2")))
            assertFalse(action.matches(ring.copy(phase = "active")))
        }
        for (kind in listOf("approve", "deny", "say", "reset", "")) {
            assertFalse(AlertAction("rev1", kind).matches(ring))
        }
    }
}
