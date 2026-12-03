/*
 * Omnia additions (shared by the phone and TV apps; tools/android-shared-sync.mjs in the Omnia repo copies it).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.playStateApi
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.RepeatMode
import java.util.UUID

/**
 * Tells the member's server where they are in a book, with the same start / progress / stop calls Jellyfin's web
 * readers make, so "Continue reading" and other devices pick it up. Progress is sent at most every [minIntervalMs]
 * while reading; the place is always sent when the book closes. Failures are ignored: the next report carries the
 * newer place anyway, and the reader keeps working offline.
 */
class BookProgress(
    private val api: ApiClient,
    private val itemId: UUID,
    private val minIntervalMs: Long = 10_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var lastSentAt = 0L
    private var lastSentTicks = -1L
    var latestTicks = 0L
        private set

    suspend fun start(ticks: Long) {
        latestTicks = ticks
        send {
            api.playStateApi.reportPlaybackStart(
                PlaybackStartInfo(
                    itemId = itemId, positionTicks = ticks, canSeek = true, isPaused = false, isMuted = false,
                    playMethod = PlayMethod.DIRECT_PLAY, repeatMode = RepeatMode.REPEAT_NONE, playbackOrder = PlaybackOrder.DEFAULT,
                ),
            )
        }
        lastSentAt = now()
        lastSentTicks = ticks
    }

    /** Called on every page turn; sends only when the place changed and the interval has passed (or [force]). */
    suspend fun moved(ticks: Long, force: Boolean = false) {
        latestTicks = ticks
        if (ticks == lastSentTicks || (!force && now() - lastSentAt < minIntervalMs)) return
        lastSentAt = now()
        lastSentTicks = ticks
        send {
            api.playStateApi.reportPlaybackProgress(
                PlaybackProgressInfo(
                    itemId = itemId, positionTicks = ticks, canSeek = true, isPaused = false, isMuted = false,
                    playMethod = PlayMethod.DIRECT_PLAY, repeatMode = RepeatMode.REPEAT_NONE, playbackOrder = PlaybackOrder.DEFAULT,
                ),
            )
        }
    }

    /** The book closed: send the final place even if the screen is going away. */
    suspend fun stop(): Long = withContext(NonCancellable) {
        val ticks = latestTicks
        send { api.playStateApi.reportPlaybackStopped(PlaybackStopInfo(itemId = itemId, positionTicks = ticks, failed = false)) }
        ticks
    }

    private suspend fun send(call: suspend () -> Unit) {
        try {
            withContext(Dispatchers.IO) { call() }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Offline or the server is asleep: the next report carries the place.
        }
    }
}

/** Told when a reader closes with the final place. The phone app uses it to refresh the web page; the TV needs nothing. */
object ReaderClosed {
    @Volatile var listener: ((Long) -> Unit)? = null

    fun notify(ticks: Long) {
        listener?.invoke(ticks)
    }
}
