package w2t.cloud

import androidx.compose.ui.window.SecureFlagPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoCapturePolicyTest {
    @Test fun ordinaryVideoInheritsRatherThanOverridingParentProtection() {
        assertEquals(SecureFlagPolicy.Inherit, videoWindowPolicy(false))
        assertEquals(SecureFlagPolicy.SecureOn, videoWindowPolicy(true))
        assertEquals(SecureFlagPolicy.Inherit, videoWindowPolicy(false))
    }
}
