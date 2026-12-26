package com.drdisagree.teledrive.presentation.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.*
import com.drdisagree.teledrive.resources.common_clear
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DriveSearchFieldTest {
    @get:Rule val ui = createComposeRule()

    @Test fun existingDriveFieldStillHasOneClearAction() = exercise(false)
    @Test fun narrowRtlReaderKeepsDateClearAndImeInOneField() = exercise(true)

    private fun exercise(reader: Boolean) {
        var date = 0
        var submitted = 0
        var value by mutableStateOf("")
        ui.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (reader) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(1f, if (reader) 1.6f else 1f)) {
                MaterialTheme {
                    Box(Modifier.width(284.dp)) {
                        if (reader) DriveSearchField(value, { value = it }, "חיפוש", onSubmit = { submitted++ },
                            endAction = { IconButton({ date++ }) { Text("יום") } })
                        else DriveSearchField(value, { value = it }, "Search")
                    }
                }
            }
        }
        val field = ui.onNode(hasSetTextAction())
        field.performClick().performTextInput("Dana דנה")
        field.assertTextContains("Dana דנה")
        if (reader) {
            field.performImeAction()
            val action = ui.onNodeWithText("יום").assertIsDisplayed()
            val outer = field.getUnclippedBoundsInRoot()
            val inner = action.getUnclippedBoundsInRoot()
            assertTrue(inner.top >= outer.top && inner.bottom <= outer.bottom)
            action.performClick()
            assertEquals(1, date)
            assertEquals(1, submitted)
        }
        val clear = kotlinx.coroutines.runBlocking {
            org.jetbrains.compose.resources.getString(com.drdisagree.teledrive.resources.Res.string.common_clear)
        }
        ui.onNodeWithContentDescription(clear).assertHasClickAction().performClick()
        ui.runOnIdle { assertEquals("", value) }
    }
}
