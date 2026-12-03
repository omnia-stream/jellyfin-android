/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Switch
import androidx.compose.material.SwitchDefaults
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omniastream.ui.OmniaColors
import com.omniastream.ui.OmniaFonts
import org.jellyfin.mobile.R
import kotlin.math.roundToInt

private val label = TextStyle(fontFamily = OmniaFonts.Mono, fontWeight = FontWeight.Medium, fontSize = 13.sp, letterSpacing = 1.sp)
private val body = TextStyle(fontFamily = OmniaFonts.Serif, fontSize = 17.sp, color = OmniaColors.Cream)

/** Everything drawn over the book: loading and error screens, the toolbar, contents and text settings. */
@Composable
fun ReaderOverlay(
    state: ReaderUiState,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onContents: (org.readium.r2.shared.publication.Link) -> Unit,
    onStyle: (ReaderStyle) -> Unit,
) {
    when (val phase = state.phase.value) {
        is ReaderPhase.Loading -> Message(
            text = phase.percent?.let { stringResource(R.string.omnia_reader_opening_percent, it) } ?: stringResource(R.string.omnia_reader_opening),
            busy = true,
        ) { TextButton(onClick = onClose) { Text(stringResource(R.string.omnia_reader_close).uppercase(), style = label, color = OmniaColors.Cream) } }
        is ReaderPhase.Failed -> Message(text = stringResource(phase.message), busy = false) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onRetry, colors = ButtonDefaults.buttonColors(backgroundColor = OmniaColors.Cream, contentColor = OmniaColors.Ink)) {
                    Text(stringResource(R.string.omnia_reader_try_again).uppercase(), style = label)
                }
                TextButton(onClick = onClose) { Text(stringResource(R.string.omnia_reader_close).uppercase(), style = label, color = OmniaColors.Cream) }
            }
        }
        ReaderPhase.Reading -> Reading(state, onClose, onContents, onStyle)
    }
}

@Composable
private fun Message(text: String, busy: Boolean, actions: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(OmniaColors.background).systemBarsPadding().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (busy) CircularProgressIndicator(color = OmniaColors.Gold)
            Text(text, style = body, textAlign = TextAlign.Center, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            actions()
        }
    }
}

@Composable
private fun Reading(
    state: ReaderUiState,
    onClose: () -> Unit,
    onContents: (org.readium.r2.shared.publication.Link) -> Unit,
    onStyle: (ReaderStyle) -> Unit,
) {
    val panel = state.panel.value
    if (panel == ReaderPanel.NONE) return
    BackHandler { state.panel.value = if (panel == ReaderPanel.TOOLBAR) ReaderPanel.NONE else ReaderPanel.TOOLBAR }
    val firstFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(panel) { if (panel == ReaderPanel.TOOLBAR) runCatching { firstFocus.requestFocus() } }
    // The system bars are hidden while reading and come back with the toolbar; the bars' strips take the toolbar colour.
    Column(Modifier.fillMaxSize()) {
        // Top bar: close, title, contents, text settings.
        Row(
            Modifier.fillMaxWidth().background(OmniaColors.MaroonDeep).statusBarsPadding().padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarButton(stringResource(R.string.omnia_reader_close), Modifier.focusRequester(firstFocus), onClose)
            Text(
                state.title.value,
                style = body.copy(fontStyle = FontStyle.Italic, fontWeight = FontWeight.SemiBold, color = androidx.compose.ui.graphics.Color.White),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
            )
            BarButton(stringResource(R.string.omnia_reader_contents)) { state.panel.value = ReaderPanel.CONTENTS }
            BarButton(stringResource(R.string.omnia_reader_text)) { state.panel.value = ReaderPanel.TEXT }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (panel) {
                ReaderPanel.CONTENTS -> Sheet { Contents(state, onContents) }
                ReaderPanel.TEXT -> Sheet { TextSettings(state.style.value, onStyle) }
                else -> Unit
            }
        }
        // Bottom bar: where you are.
        Text(
            listOf(state.chapter.value, stringResource(R.string.omnia_reader_progress, state.percent.value)).filter { it.isNotBlank() }.joinToString(" · "),
            style = label.copy(color = OmniaColors.CreamSoft),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().background(OmniaColors.MaroonDeep).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun BarButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = 48.dp)) {
        Text(text.uppercase(), style = label, color = OmniaColors.Cream)
    }
}

@Composable
private fun Sheet(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        // Deep maroon with a gold rule, so the panel stands apart from a page in the maroon theme.
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().background(OmniaColors.MaroonDeep)) {
            Box(Modifier.fillMaxWidth().height(2.dp).background(OmniaColors.Gold))
            Column(Modifier.padding(16.dp)) { content() }
        }
    }
}

@Composable
private fun Contents(state: ReaderUiState, onContents: (org.readium.r2.shared.publication.Link) -> Unit) {
    val items = state.contents.value
    if (items.isEmpty()) {
        Text(stringResource(R.string.omnia_reader_no_contents), style = body)
        return
    }
    LazyColumn(Modifier.heightIn(max = 420.dp)) {
        items(items) { (link, depth) ->
            TextButton(onClick = { onContents(link) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(
                    link.title ?: link.href.toString(),
                    style = body,
                    modifier = Modifier.fillMaxWidth().padding(start = (depth * 16).dp),
                )
            }
        }
    }
}

@Composable
private fun TextSettings(style: ReaderStyle, onStyle: (ReaderStyle) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BarButton(stringResource(R.string.omnia_reader_smaller)) { onStyle(style.smaller()) }
            Text(
                stringResource(R.string.omnia_reader_size, (style.textSize * 100).roundToInt()),
                style = label.copy(color = OmniaColors.Cream),
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            BarButton(stringResource(R.string.omnia_reader_larger)) { onStyle(style.bigger()) }
        }
        Choices(
            title = stringResource(R.string.omnia_reader_theme),
            options = listOf(
                ReaderTheme.LIGHT to R.string.omnia_reader_theme_light,
                ReaderTheme.SEPIA to R.string.omnia_reader_theme_sepia,
                ReaderTheme.DARK to R.string.omnia_reader_theme_dark,
                ReaderTheme.MAROON to R.string.omnia_reader_theme_maroon,
            ),
            selected = style.theme,
        ) { onStyle(style.copy(theme = it)) }
        Choices(
            title = stringResource(R.string.omnia_reader_font),
            options = listOf(
                ReaderFont.ORIGINAL to R.string.omnia_reader_font_original,
                ReaderFont.SERIF to R.string.omnia_reader_font_serif,
                ReaderFont.SANS to R.string.omnia_reader_font_sans,
                ReaderFont.ACCESSIBLE to R.string.omnia_reader_font_accessible,
            ),
            selected = style.font,
        ) { onStyle(style.copy(font = it)) }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(value = style.scroll, role = Role.Switch) { onStyle(style.copy(scroll = it)) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.omnia_reader_scroll), style = body, modifier = Modifier.weight(1f))
            Switch(
                checked = style.scroll,
                onCheckedChange = null,
                colors = SwitchDefaults.colors(checkedThumbColor = OmniaColors.Gold, checkedTrackColor = OmniaColors.GoldSoft),
            )
        }
    }
}

@Composable
private fun <T> Choices(title: String, options: List<Pair<T, Int>>, selected: T, onSelect: (T) -> Unit) {
    Column {
        Text(title.uppercase(), style = label.copy(color = OmniaColors.CreamSoft), modifier = Modifier.semantics { heading() })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, name) ->
                val isOn = value == selected
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp)
                        .background(if (isOn) OmniaColors.Cream else OmniaColors.MaroonMid)
                        .selectable(selected = isOn, role = Role.RadioButton) { onSelect(value) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(stringResource(name), style = label.copy(color = if (isOn) OmniaColors.Ink else OmniaColors.Cream), textAlign = TextAlign.Center)
                }
            }
        }
    }
}
