package w2t.local

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TouchFeedbackTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onePulseOnEnableAndNoFeedbackWhileDisabledEvenAfterRestart() {
        val root = temp.newFolder()
        val calls = mutableListOf<HapticFeedbackType>()
        val platform = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { calls.add(hapticFeedbackType) }
        }
        fun create() = TouchFeedback(HostLibrary(root).storage.preferences("w2t.device"), platform)
        val first = create()
        assertTrue(first.enabled)
        first.performHapticFeedback(HapticFeedbackType.LongPress)
        first.change(false)
        val second = create()
        assertFalse(second.enabled)
        second.performHapticFeedback(HapticFeedbackType.SegmentTick)
        second.performHapticFeedback(HapticFeedbackType.GestureEnd)
        second.performHapticFeedback(HapticFeedbackType.LongPress)
        assertEquals(listOf(HapticFeedbackType.LongPress), calls)
        second.change(true)
        second.change(true)
        assertTrue(create().enabled)
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.ToggleOn), calls)
    }
}
