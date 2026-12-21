package w2t.local.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.components.glass.GlassDropdownMenu
import com.drdisagree.teledrive.presentation.components.glass.GlassToolbarItem
import com.drdisagree.teledrive.presentation.components.glass.LocalGlassBackdrop
import com.drdisagree.teledrive.presentation.search.DriveSearchField
import w2t.chat.ChatFilter

/**
 * Polished conversation header with back navigation, avatar, title, search, filter, and overflow menu.
 */
@Composable
fun ConversationHeader(
    title: String,
    filter: ChatFilter,
    visibleCount: Int,
    searching: Boolean,
    onBack: () -> Unit,
    onSearchToggle: () -> Unit,
    onFilterClick: () -> Unit,
    onQueryChange: (String) -> Unit,
    onClearFilters: () -> Unit,
    showAvatar: Boolean = true,
    overflowItems: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val config = LocalConfiguration.current
    val backdrop = LocalGlassBackdrop.current
    val isRtl = config.layoutDirection == 1 // LayoutDirection.Rtl.ordinal
    val glass = backdrop != null

    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (isRtl) Arrangement.End else Arrangement.Start
    ) {
        // Back button
        GlassToolbarItem {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
            }
        }

        // Avatar + Title or Search field
        if (searching) {
            val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
            Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                DriveSearchField(
                    query = filter.query,
                    onQuery = onQueryChange,
                    placeholder = tr(R.string.cf_search),
                    modifier = Modifier.focusRequester(focusRequester)
                )
            }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
        } else {
            Box(Modifier.weight(1f).padding(horizontal = 8.dp).padding(vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showAvatar) {
                        // Avatar placeholder - using initial from title
                        val initial = title.firstOrNull()?.uppercase() ?: "?"
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(18.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                initial,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (filter != ChatFilter()) {
                            Text(
                                tr(R.string.cp_results, visibleCount),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Search button (when not searching)
        if (!searching) {
            GlassToolbarItem {
                IconButton(onClick = onSearchToggle) {
                    Icon(Icons.Rounded.Search, tr(R.string.cf_search))
                }
            }
        }

        // Filter/Sort button
        GlassToolbarItem {
            IconButton(onClick = onFilterClick) {
                Icon(
                    if (searching) Icons.Rounded.CalendarMonth else Icons.Rounded.Tune,
                    if (searching) tr(R.string.w_by_date) else tr(R.string.w_filters_sort)
                )
            }
        }

        // Overflow menu (hidden while searching, like the original)
        if (!searching) {
            GlassToolbarItem {
                Box {
                    var menuExpanded by remember { mutableStateOf(false) }
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, tr(R.string.cp_more))
                    }
                    GlassDropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        overflowItems()
                    }
                }
            }
        }
    }

    // Active filter chips row
    if (searching) {
        ActiveFilterChips(filter = filter, onClear = onClearFilters)
    }
}

/** Chips showing active search filters (date range). */
@Composable
private fun ActiveFilterChips(
    filter: ChatFilter,
    onClear: () -> Unit,
) {
    filter.from?.let { from ->
        val to = filter.untilInclusive ?: from
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = true,
                onClick = onClear,
                label = {
                    Text("$from – $to")
                },
                leadingIcon = { Icon(Icons.Rounded.CalendarMonth, null) },
                trailingIcon = { Icon(Icons.Rounded.Close, null) },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer
                )
            )
        }
    }
}