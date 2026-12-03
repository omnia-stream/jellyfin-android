/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.reader

import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.focusRequester
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.omniastream.ui.OmniaColors
import com.omniastream.ui.OmniaFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.R
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.android.ext.android.get
import java.io.IOException

/**
 * Omnia's reader for books made of fixed pages: PDF and CBZ comics (D-071). Swipe or tap the edges to turn pages, pinch
 * or double-tap to zoom, tap the middle for the toolbar. The place is kept in Jellyfin's numbers (page × 10,000), like
 * the web readers, so the web, phone and TV resume each other.
 */
class PageReaderActivity : AppCompatActivity() {
    private val phase = mutableStateOf<ReaderPhase>(ReaderPhase.Loading(null))
    private val toolbar = mutableStateOf(true)
    private var source: PageSource? = null
    private var progress: BookProgress? = null
    private var pager: PagerState? = null
    private lateinit var itemId: String
    private lateinit var format: BookFormat

    @OptIn(ExperimentalCoroutinesApi::class)
    private val renderThread = Dispatchers.IO.limitedParallelism(1)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && ReaderStyle.isTv(this)) toolbar.value = false // TV: start on the page; select opens the bar
        // After a rotation, carry on from the page on screen rather than the place the book was opened at.
        savedPage = savedInstanceState?.getInt(STATE_PAGE, -1)?.takeIf { it >= 0 }
        itemId = intent.getStringExtra(ReaderActivity.EXTRA_ITEM_ID).orEmpty()
        format = BookFormat.from(intent.getStringExtra(ReaderActivity.EXTRA_FORMAT)?.lowercase())?.takeIf { it.paged } ?: run {
            finish()
            return
        }
        if (!BookFiles.isPlainId(itemId)) {
            finish()
            return
        }
        val title = intent.getStringExtra(ReaderActivity.EXTRA_NAME).orEmpty()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.isAppearanceLightStatusBars = false
        setContent {
            LaunchedEffect(Unit) {
                snapshotFlow { !toolbar.value && phase.value == ReaderPhase.Reading }.collect { reading ->
                    if (reading) bars.hide(WindowInsetsCompat.Type.systemBars()) else bars.show(WindowInsetsCompat.Type.systemBars())
                }
            }
            when (val p = phase.value) {
                is ReaderPhase.Reading -> source?.let { Pages(it, title) }
                else -> ReaderOverlay(
                    state = ReaderUiState().apply { phase.value = p },
                    onRetry = ::load,
                    onClose = ::finish,
                    onContents = {},
                    onStyle = {},
                )
            }
        }
        load()
    }

    private fun load() {
        phase.value = ReaderPhase.Loading(null)
        val api: ApiClient = get()
        val baseUrl = api.baseUrl
        val token = api.accessToken
        val uuid = itemId.toUUIDOrNull()
        if (baseUrl == null || token == null || uuid == null) {
            phase.value = ReaderPhase.Failed(R.string.omnia_reader_failed)
            return
        }
        val startTicks = intent.getLongExtra(ReaderActivity.EXTRA_START_TICKS, 0)
        lifecycleScope.launch {
            val file = try {
                withContext(Dispatchers.IO) {
                    BookFiles(cacheDir).fetch(baseUrl, token, itemId, format) { done, total ->
                        if (total > 0) phase.value = ReaderPhase.Loading((done * 100 / total).toInt())
                    }
                }
            } catch (e: IOException) {
                phase.value = ReaderPhase.Failed(R.string.omnia_reader_failed)
                return@launch
            }
            val opened = try {
                withContext(renderThread) { PageSource.open(file, format) }
            } catch (e: IOException) {
                phase.value = ReaderPhase.Failed(R.string.omnia_reader_unsupported)
                return@launch
            }
            source?.close()
            source = opened
            startPage = savedPage?.coerceIn(0, opened.pageCount - 1) ?: BookPosition.pageIndex(startTicks, opened.pageCount)
            progress = BookProgress(api, uuid).also { it.start(BookPosition.pageTicks(startPage)) }
            phase.value = ReaderPhase.Reading
        }
    }

    private var startPage = 0
    private var savedPage: Int? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pager?.let { outState.putInt(STATE_PAGE, it.currentPage) }
    }

    @Composable
    private fun Pages(pages: PageSource, title: String) {
        val state = rememberPagerState(initialPage = startPage) { pages.pageCount }
        pager = state
        val scope = rememberCoroutineScope()
        LaunchedEffect(state) {
            snapshotFlow { state.settledPage }.collect { page -> progress?.moved(BookPosition.pageTicks(page)) }
        }
        BackHandler(enabled = toolbar.value) { toolbar.value = false }
        Box(Modifier.fillMaxSize().background(Color(0xFF111111))) {
            var zoomed by remember { mutableStateOf(false) }
            HorizontalPager(state = state, beyondViewportPageCount = 1, userScrollEnabled = !zoomed, modifier = Modifier.fillMaxSize()) { index ->
                Page(
                    pages = pages,
                    index = index,
                    onZoomChange = { if (index == state.currentPage) zoomed = it },
                    onTap = { x, width ->
                        when {
                            x < width / 3 -> scope.launch { state.animateScrollToPage((state.currentPage - 1).coerceAtLeast(0)) }
                            x > width * 2 / 3 -> scope.launch { state.animateScrollToPage((state.currentPage + 1).coerceAtMost(pages.pageCount - 1)) }
                            else -> toolbar.value = !toolbar.value
                        }
                    },
                )
            }
            if (toolbar.value) PageToolbar(title, state.currentPage + 1, pages.pageCount)
        }
    }

    @Composable
    private fun Page(pages: PageSource, index: Int, onZoomChange: (Boolean) -> Unit, onTap: (Float, Float) -> Unit) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val density = LocalDensity.current
            val w = with(density) { maxWidth.roundToPx() }
            val h = with(density) { maxHeight.roundToPx() }
            val bitmap by produceState<Bitmap?>(null, index, w, h) {
                value = try {
                    withContext(renderThread) { pages.render(index, w, h) }
                } catch (e: IOException) {
                    null
                }
            }
            var scale by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
            val transform = rememberTransformableState { zoom, pan, _ ->
                scale = (scale * zoom).coerceIn(1f, 5f)
                offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
                onZoomChange(scale > 1f)
            }
            val label = stringResource(R.string.omnia_reader_page, index + 1, pages.pageCount)
            val current = bitmap
            if (current == null) {
                CircularProgressIndicator(color = OmniaColors.Gold)
            } else {
                Image(
                    bitmap = current.asImageBitmap(),
                    contentDescription = label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y)
                        // One finger only pans a zoomed page; otherwise swipes and taps go to the page turner.
                        .transformable(transform, canPan = { scale > 1f })
                        .pointerInput(index) {
                            detectTapGestures(
                                onDoubleTap = {
                                    scale = if (scale > 1f) 1f else 2.5f
                                    offset = androidx.compose.ui.geometry.Offset.Zero
                                    onZoomChange(scale > 1f)
                                },
                                onTap = { pos -> if (scale == 1f) onTap(pos.x, size.width.toFloat()) else onTap(size.width / 2f, size.width.toFloat()) },
                            )
                        },
                )
            }
        }
    }

    @Composable
    private fun PageToolbar(title: String, page: Int, count: Int) {
        val label = TextStyle(fontFamily = OmniaFonts.Mono, fontWeight = FontWeight.Medium, fontSize = 13.sp, letterSpacing = 1.sp)
        val firstFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().background(OmniaColors.MaroonDeep).statusBarsPadding().padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = ::finish, modifier = Modifier.focusRequester(firstFocus).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.omnia_reader_close).uppercase(), style = label, color = OmniaColors.Cream)
                }
                Text(
                    title,
                    style = TextStyle(fontFamily = OmniaFonts.Serif, fontSize = 17.sp, fontStyle = FontStyle.Italic, fontWeight = FontWeight.SemiBold, color = Color.White),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
                )
            }
            Box(Modifier.weight(1f))
            Text(
                stringResource(R.string.omnia_reader_page, page, count),
                style = label.copy(color = OmniaColors.CreamSoft),
                modifier = Modifier.fillMaxWidth().background(OmniaColors.MaroonDeep).navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }

    // The page pager takes remote-control keys first, so catch the reading keys before it does.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in PAGE_READING_KEYS && onKeyDown(event.keyCode, event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val state = pager ?: return super.onKeyDown(keyCode, event)
        val count = source?.pageCount ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MENU ->
                if (!toolbar.value) { toolbar.value = true; return true }
        }
        if (toolbar.value && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) return super.onKeyDown(keyCode, event)
        val step = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> 1
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> -1
            else -> return super.onKeyDown(keyCode, event)
        }
        lifecycleScope.launch { state.animateScrollToPage((state.currentPage + step).coerceIn(0, count - 1)) }
        return true
    }

    override fun onStop() {
        super.onStop()
        val p = progress ?: return
        lifecycleScope.launch { p.moved(p.latestTicks, force = true) }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isFinishing) return
        progress?.let { p ->
            ReaderClosed.notify(p.latestTicks)
            closingScope.launch { p.stop() }
        }
        val s = source
        source = null
        if (s != null) closingScope.launch(renderThread) { s.close() }
    }

    private companion object {
        const val STATE_PAGE = "page"
        val closingScope = MainScope()
    }
}

private val PAGE_READING_KEYS = setOf(
    KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_SPACE,
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MENU,
)
