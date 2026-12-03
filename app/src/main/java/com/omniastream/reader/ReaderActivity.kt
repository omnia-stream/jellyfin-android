/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.reader

import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.platform.ComposeView
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.R
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.android.ext.android.get
import org.readium.r2.navigator.util.DirectionalNavigationAdapter
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.locateProgression
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.shared.util.toUrl
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.json.JSONObject
import java.io.IOException

/**
 * Omnia's book reader on the phone (D-071). Opened by the web app through [OmniaReaderBridge]; fetches the book from
 * the member's own server, shows it with the Readium navigator, and keeps the reading place on the server so the web
 * app and the TV resume from it. Tap the edges (or swipe, or press the volume keys) to turn pages; tap the middle for
 * the toolbar.
 */
class ReaderActivity : AppCompatActivity() {
    private val ui = ReaderUiState()
    private var navigator: EpubNavigatorFragment? = null
    private var progress: BookProgress? = null
    private lateinit var itemId: String

    override fun onCreate(savedInstanceState: Bundle?) {
        itemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        val session = ReaderSession.current?.takeIf { it.itemId == itemId }
        // The navigator fragment can only be rebuilt from an open book; after the app was killed there is none, so
        // a stand-in factory lets Android restore the screen and the book is opened again from scratch.
        supportFragmentManager.fragmentFactory =
            session?.factory?.createFragmentFactory(initialLocator = session.locator, initialPreferences = ReaderStyle.load(this, ReaderStyle.defaultsFor(this)).toEpub(this), listener = linkListener)
                ?: EpubNavigatorFragment.createDummyFactory()
        super.onCreate(savedInstanceState)

        if (!BookFiles.isPlainId(itemId)) {
            finish()
            return
        }
        ui.title.value = intent.getStringExtra(EXTRA_NAME).orEmpty()
        ui.style.value = ReaderStyle.load(this, ReaderStyle.defaultsFor(this))

        val root = FrameLayout(this)
        root.addView(FragmentContainerView(this).apply { id = R.id.omnia_reader_container }, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(
            ComposeView(this).apply {
                setContent {
                    ReaderOverlay(
                        state = ui,
                        onRetry = ::load,
                        onClose = ::finish,
                        onContents = { link -> navigator?.go(link, animated = false); ui.panel.value = ReaderPanel.NONE },
                        onStyle = ::applyStyle,
                    )
                }
            },
            FrameLayout.LayoutParams(MATCH, MATCH),
        )
        setContentView(root)
        // Full screen while reading: the system bars hide with the toolbar and come back with it (or a swipe from the edge).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val bars = WindowCompat.getInsetsController(window, root)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.isAppearanceLightStatusBars = false
        lifecycleScope.launch {
            snapshotFlow { ui.panel.value == ReaderPanel.NONE && ui.phase.value == ReaderPhase.Reading }.collect { reading ->
                if (reading) bars.hide(WindowInsetsCompat.Type.systemBars()) else bars.show(WindowInsetsCompat.Type.systemBars())
            }
        }

        if (session != null && savedInstanceState != null) {
            attach(session, existing = true)
        } else {
            supportFragmentManager.findFragmentById(R.id.omnia_reader_container)?.let { stale ->
                supportFragmentManager.commitNow { remove(stale) }
            }
            load()
        }
    }

    private fun load() {
        ui.phase.value = ReaderPhase.Loading(null)
        val format = BookFormat.from(intent.getStringExtra(EXTRA_FORMAT)?.lowercase()) ?: BookFormat.EPUB
        val startTicks = intent.getLongExtra(EXTRA_START_TICKS, 0)
        val api: ApiClient = get()
        val baseUrl = api.baseUrl
        val token = api.accessToken
        val uuid = itemId.toUUIDOrNull()
        if (baseUrl == null || token == null || uuid == null) {
            ui.phase.value = ReaderPhase.Failed(R.string.omnia_reader_failed)
            return
        }
        lifecycleScope.launch {
            val file = try {
                withContext(Dispatchers.IO) {
                    BookFiles(cacheDir).fetch(baseUrl, token, itemId, format) { done, total ->
                        if (total > 0) ui.phase.value = ReaderPhase.Loading((done * 100 / total).toInt())
                    }
                }
            } catch (e: IOException) {
                ui.phase.value = ReaderPhase.Failed(R.string.omnia_reader_failed)
                return@launch
            }
            val publication = openPublication(file) ?: run {
                ui.phase.value = ReaderPhase.Failed(R.string.omnia_reader_unsupported)
                return@launch
            }
            val locator = startLocator(publication, startTicks)
            val session = ReaderSession(itemId, publication, EpubNavigatorFactory(publication), locator)
            ReaderSession.current?.takeIf { it !== session }?.publication?.close()
            ReaderSession.current = session
            progress = BookProgress(api, uuid).also { it.start(BookPosition.epubTicks(locator?.locations?.totalProgression)) }
            supportFragmentManager.fragmentFactory =
                session.factory.createFragmentFactory(initialLocator = locator, initialPreferences = ui.style.value.toEpub(this@ReaderActivity), listener = linkListener)
            attach(session, existing = false)
        }
    }

    private suspend fun openPublication(file: java.io.File): Publication? = withContext(Dispatchers.IO) {
        val http = DefaultHttpClient()
        val assets = AssetRetriever(contentResolver, http)
        val asset = assets.retrieve(file.toUrl(isDirectory = false)).getOrElse { return@withContext null }
        val opener = PublicationOpener(DefaultPublicationParser(this@ReaderActivity, http, assets, pdfFactory = null))
        opener.open(asset, allowUserInteraction = false).getOrElse { null }
    }

    /** The exact place saved on this device, if it is still the server's place; otherwise the server's place. */
    private suspend fun startLocator(publication: Publication, serverTicks: Long): Locator? {
        val prefs = getSharedPreferences("omnia_reader_places", MODE_PRIVATE)
        val savedTicks = prefs.getLong("ticks_$itemId", -1)
        if (savedTicks == serverTicks && serverTicks > 0) {
            prefs.getString("locator_$itemId", null)?.let { json ->
                runCatching { Locator.fromJSON(JSONObject(json)) }.getOrNull()?.let { return it }
            }
        }
        val fraction = BookPosition.epubFraction(serverTicks) ?: return null
        return publication.locateProgression(fraction)
    }

    private fun attach(session: ReaderSession, existing: Boolean) {
        if (!existing) {
            supportFragmentManager.commitNow {
                replace(R.id.omnia_reader_container, EpubNavigatorFragment::class.java, Bundle(), TAG)
            }
        }
        val nav = supportFragmentManager.findFragmentByTag(TAG) as? EpubNavigatorFragment ?: return
        navigator = nav
        ui.contents.value = flatten(session.publication.tableOfContents)
        ui.phase.value = ReaderPhase.Reading
        if (!existing && ReaderStyle.isTv(this)) ui.panel.value = ReaderPanel.NONE
        if (progress == null) {
            val uuid = itemId.toUUIDOrNull() ?: return
            progress = BookProgress(get(), uuid)
        }
        nav.addInputListener(DirectionalNavigationAdapter(nav))
        nav.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                ui.panel.value = if (ui.panel.value == ReaderPanel.NONE) ReaderPanel.TOOLBAR else ReaderPanel.NONE
                return true
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                nav.currentLocator.collect { locator ->
                    val fraction = locator.locations.totalProgression
                    ui.percent.value = ((fraction ?: 0.0) * 100).toInt()
                    ui.chapter.value = locator.title.orEmpty()
                    val ticks = BookPosition.epubTicks(fraction)
                    getSharedPreferences("omnia_reader_places", MODE_PRIVATE).edit()
                        .putLong("ticks_$itemId", ticks)
                        .putString("locator_$itemId", locator.toJSON().toString())
                        .apply()
                    progress?.moved(ticks)
                }
            }
        }
    }

    private fun applyStyle(style: ReaderStyle) {
        ui.style.value = style
        style.save(this)
        navigator?.submitPreferences(style.toEpub(this))
    }

    // The book view (a WebView, or the page pager) takes remote-control keys first, so catch the reading keys before it does.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in READING_KEYS && onKeyDown(event.keyCode, event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val nav = navigator
        if (nav != null && ui.panel.value == ReaderPanel.NONE) {
            when (keyCode) {
                // Remote control (TV) and volume keys turn pages; select/OK opens the menu bar.
                KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE ->
                    return nav.goForward(animated = true).let { true }
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP ->
                    return nav.goBackward(animated = true).let { true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MENU -> {
                    ui.panel.value = ReaderPanel.TOOLBAR
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        super.onStop()
        // Leaving the screen (home button, phone call): send the place now rather than waiting for the interval.
        val p = progress ?: return
        lifecycleScope.launch { p.moved(p.latestTicks, force = true) }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isFinishing) return
        val p = progress ?: return
        ReaderClosed.notify(p.latestTicks)
        closingScope.launch { p.stop() }
        ReaderSession.current?.takeIf { it.itemId == itemId }?.let {
            it.publication.close()
            ReaderSession.current = null
        }
    }

    private val linkListener = object : EpubNavigatorFragment.Listener {
        // Links to websites inside a book are not followed: the reader never contacts anything but the member's server.
        override fun onExternalLinkActivated(url: AbsoluteUrl) = Unit
    }

    private fun flatten(links: List<Link>, depth: Int = 0): List<Pair<Link, Int>> =
        links.flatMap { listOf(it to depth) + flatten(it.children, depth + 1) }

    companion object {
        private val READING_KEYS = setOf(
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MENU,
        )
        const val EXTRA_ITEM_ID = "itemId"
        const val EXTRA_NAME = "name"
        const val EXTRA_FORMAT = "format"
        const val EXTRA_START_TICKS = "startTicks"
        private const val TAG = "omnia-reader"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

        /** Outlives the screen so the last report reaches the server after the reader closes. */
        private val closingScope: CoroutineScope = MainScope()
    }
}

/** The open book, kept while the reader screen is rebuilt (rotation, dark mode switch). */
class ReaderSession(val itemId: String, val publication: Publication, val factory: EpubNavigatorFactory, val locator: Locator?) {
    companion object {
        @Volatile var current: ReaderSession? = null
    }
}

sealed interface ReaderPhase {
    data class Loading(val percent: Int?) : ReaderPhase
    data object Reading : ReaderPhase
    data class Failed(val message: Int) : ReaderPhase
}

enum class ReaderPanel { NONE, TOOLBAR, CONTENTS, TEXT }

class ReaderUiState {
    val phase = mutableStateOf<ReaderPhase>(ReaderPhase.Loading(null))
    val panel = mutableStateOf(ReaderPanel.TOOLBAR)
    val title = mutableStateOf("")
    val chapter = mutableStateOf("")
    val percent = mutableStateOf(0)
    val style = mutableStateOf(ReaderStyle())
    val contents = mutableStateOf<List<Pair<Link, Int>>>(emptyList())
}
