package com.drdisagree.teledrive.presentation.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
fun SettingsSectionTitle(title: String) {
    val settings = LocalSettingsStyle.current
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = if (settings) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = (if (settings) Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp)
            else Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            .semantics { heading() }
    )
}
