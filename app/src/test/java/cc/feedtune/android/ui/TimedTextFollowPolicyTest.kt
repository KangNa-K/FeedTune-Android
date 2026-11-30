package cc.feedtune.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimedTextFollowPolicyTest {
    @Test fun nearbyCueChangesUseAnimatedFollow() {
        assertTrue(shouldAnimateTimedTextFollow(10, 8))
        assertTrue(shouldAnimateTimedTextFollow(10, 12))
    }

    @Test fun distantOrInvalidCueChangesJumpDirectly() {
        assertFalse(shouldAnimateTimedTextFollow(10, 13))
        assertFalse(shouldAnimateTimedTextFollow(10, -1))
    }
}
