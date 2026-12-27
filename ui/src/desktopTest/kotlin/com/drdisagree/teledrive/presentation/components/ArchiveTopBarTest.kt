package com.drdisagree.teledrive.presentation.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import com.drdisagree.teledrive.presentation.theme.TeleDriveTypography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ArchiveTopBarTest {
    @get:Rule val ui = createComposeRule()

    @Test fun archiveTypeScale() {
        with(TeleDriveTypography) {
            assertEquals(12.sp, labelSmall.fontSize)
            assertEquals(12.sp, bodySmall.fontSize)
            assertEquals(14.sp, titleSmall.fontSize)
            assertEquals(16.sp, bodyLarge.fontSize)
            assertEquals(20.sp, titleLarge.fontSize)
            assertEquals(28.sp, headlineLarge.fontSize)
        }
    }

    @Test fun hebrewLargeText() = verify(LayoutDirection.Rtl, "הגדרות", 1.5f)
    @Test fun english() = verify(LayoutDirection.Ltr, "Settings", 1f)

    private fun verify(direction: LayoutDirection, title: String, scale: Float) {
        var back = 0
        ui.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides Density(1f, scale)) {
                MaterialTheme(typography = TeleDriveTypography) {
                    Scaffold(topBar = {
                        Box(Modifier.testTag("bar")) {
                            ArchiveTopBar(
                                title = { Text(title) },
                                navigationIcon = {
                                    ArchiveNavigationButton({ back++ }, Modifier.testTag("back")) { Text("‹") }
                                }
                            )
                        }
                    }) { padding ->
                        GroupedList(Modifier.padding(padding)) {
                            add { Text("A", Modifier.testTag("first")) }
                            add(visible = false) { Text("hidden") }
                            add { Text("B", Modifier.testTag("last")) }
                        }
                    }
                }
            }
        }
        fun bounds(tag: String) = ui.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val bar = bounds("bar")
        assertEquals(64.dp, bar.height)
        assertEquals(48.dp, bounds("back").height)
        assertEquals(48.dp, bounds("back").width)
        val text = ui.onNodeWithText(title).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(if (direction == LayoutDirection.Rtl) text.right <= bounds("back").left
                   else text.left >= bounds("back").right)
        assertEquals(bar.bottom, bounds("first").top)
        assertEquals(8.dp, bounds("last").top - bounds("first").bottom)
        ui.onNodeWithTag("back").performClick()
        ui.runOnIdle { assertEquals(1, back) }
    }
}
