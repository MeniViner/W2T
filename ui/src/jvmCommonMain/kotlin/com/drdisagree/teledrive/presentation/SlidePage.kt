package com.drdisagree.teledrive.presentation

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.presentation.common.AppBackHandler
import com.drdisagree.teledrive.presentation.components.ArchiveNavigationButton
import com.drdisagree.teledrive.presentation.components.ArchiveTopBar
import com.drdisagree.teledrive.resources.Res
import com.drdisagree.teledrive.resources.common_cancel
import org.jetbrains.compose.resources.stringResource

val LocalSharedMedia = staticCompositionLocalOf<SharedTransitionScope?> { null }
val LocalPageVisibility = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }
internal class Page(val id: String, val slide: Boolean, val transparent: Boolean, val back: State<() -> Unit>, val content: State<@Composable () -> Unit>) {
    val visible = androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true }
}
internal val LocalPages = staticCompositionLocalOf<MutableList<Page>?> { null }
val LocalEffectiveLanguage = staticCompositionLocalOf<com.drdisagree.teledrive.domain.model.AppLanguage?> { null }
val LocalLanguageSettings = staticCompositionLocalOf<((String) -> Unit)?> { null }
val LocalSecurePage = staticCompositionLocalOf<@Composable (@Composable () -> Unit) -> Unit> { { it() } }

@Composable
internal fun PageHost(content: @Composable () -> Unit) {
    val stack = remember { mutableStateListOf<Page>() }
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    SharedTransitionLayout {
    CompositionLocalProvider(LocalPages provides stack, LocalSharedMedia provides this) {
        Box(Modifier.fillMaxSize()) {
            content()
            stack.forEach { page ->
                key(page.id) {
                    if (page.visible.isIdle && !page.visible.targetState) {
                        LaunchedEffect(page) { stack.remove(page) }
                    } else {
                        AnimatedVisibility(
                            visibleState = page.visible,
                            enter = if (page.slide) slideInHorizontally { direction * it } else fadeIn(),
                            exit = if (page.slide) slideOutHorizontally { direction * it } else fadeOut()
                        ) {
                            val visibility = this
                            Surface(Modifier.fillMaxSize(),
                                color = if (page.transparent) androidx.compose.ui.graphics.Color.Transparent
                                    else MaterialTheme.colorScheme.surface) {
                                AppBackHandler(enabled = page === stack.lastOrNull()) { page.back.value() }
                                CompositionLocalProvider(LocalPageVisibility provides visibility) { page.content.value() }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
fun SlidePage(back: () -> Unit, secure: Boolean = false, slide: Boolean = true,
              transparent: Boolean = false, content: @Composable () -> Unit) {
    val stack = checkNotNull(LocalPages.current)
    val action = rememberUpdatedState(back)
    val body = rememberUpdatedState<@Composable () -> Unit> {
        if (secure) LocalSecurePage.current(content) else content()
    }
    // Key saved and retained children by this entry across recreation, not by the
    // transient Page object. A second push (even during a fade) gets a new identity.
    val id = androidx.compose.runtime.saveable.rememberSaveable { java.util.UUID.randomUUID().toString() }
    DisposableEffect(stack, id) {
        val page = Page(id, slide, transparent && !secure, action, body)
        stack.add(page)
        onDispose { page.visible.targetState = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionPage(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    secure: Boolean = false
) {
    SlidePage(onDismissRequest, secure) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            ArchiveTopBar(title = { title?.invoke() }, navigationIcon = {
                ArchiveNavigationButton(onClick = onDismissRequest) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.common_cancel))
                }
            })
            Box(Modifier.weight(1f).fillMaxWidth().padding(16.dp)) { text?.invoke() }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
                dismissButton?.invoke()
                Spacer(Modifier.width(12.dp))
                confirmButton()
            }
        }
    }
}
