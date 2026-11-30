package cc.feedtune.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerMotionPolicyTest {
    @Test fun fullMotionUsesTheSharedDurations() {
        val policy = MotionPolicy(systemAnimations = true, reduced = false)

        assertTrue(policy.enabled)
        assertEquals(MotionNavigationDuration, policy.navigationDuration)
        assertEquals(MotionPanelDuration, policy.panelDuration)
        assertEquals(MotionStateDuration, policy.stateDuration)
    }

    @Test fun reducedMotionRemovesStructuralMotionButKeepsShortStateFade() {
        val policy = MotionPolicy(systemAnimations = false, reduced = true)

        assertFalse(policy.enabled)
        assertEquals(0, policy.navigationDuration)
        assertEquals(0, policy.panelDuration)
        assertEquals(MotionFadeDuration, policy.stateDuration)
    }
}
