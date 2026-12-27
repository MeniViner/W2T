package w2t.local.ui

import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource as tr
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import com.drdisagree.teledrive.presentation.search.DriveSearchField

@Composable
internal fun ConversationHeader(
    id: String,
    title: String,
    filtered: Boolean,
    searching: Boolean,
    query: String,
    onBack: () -> Unit,
    onDetails: () -> Unit,
    onSearch: () -> Unit,
    onFilterClick: () -> Unit,
    onJumpClick: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    ArchiveTopBar(
        navigationIcon = {
            ArchiveNavigationButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.w_back))
            }
        },
        title = {
            if (searching) {
                val focus = remember { FocusRequester() }
                DriveSearchField(query, onQueryChange, tr(R.string.cf_search), Modifier.focusRequester(focus),
                    onSubmit = onSubmit,
                    endAction = {
                        IconButton(onClick = onJumpClick) {
                            Icon(Icons.Rounded.CalendarMonth, tr(R.string.w_by_date))
                        }
                    })
                LaunchedEffect(focus) { focus.requestFocus() }
            } else {
                val label = tr(R.string.reader_details_target, title)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("reader-details").clickable(role = Role.Button, onClick = onDetails)
                    .clearAndSetSemantics { contentDescription = label; heading() },
                    verticalAlignment = Alignment.CenterVertically) {
                    ConversationAvatar(id, title, Modifier.size(48.dp))
                    Text(title, Modifier.weight(1f).padding(horizontal = 8.dp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        actions = {
            if (!searching) {
                IconButton(onClick = onSearch) {
                    Icon(Icons.Rounded.Search, tr(R.string.cf_search))
                }
                IconButton(onClick = onFilterClick, modifier = Modifier.semantics { selected = filtered }) {
                    BadgedBox(badge = { if (filtered) Badge() }) {
                        Icon(Icons.Rounded.Tune, tr(R.string.w_filters_sort))
                    }
                }
            }
        }
    )
}

@Composable
internal fun MatchControls(hits: Int?, current: Int, step: (Int) -> Unit, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 4.dp) {
        Row(Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            when (hits) {
                null -> CircularProgressIndicator(Modifier.size(16.dp))
                0 -> Text(tr(R.string.f_no_results), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                else -> {
                    IconButton({ step(-1) }) {
                        Icon(Icons.Rounded.KeyboardArrowUp, tr(R.string.reader_match_previous))
                    }
                    Text(tr(R.string.reader_match_position, current.coerceIn(0, hits - 1) + 1, hits),
                        Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.labelLarge)
                    IconButton({ step(1) }) {
                        Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.reader_match_next))
                    }
                }
            }
        }
    }
}
