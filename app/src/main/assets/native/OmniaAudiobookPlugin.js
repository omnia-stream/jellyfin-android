/*
 * Omnia addition (D-078): remembers the place in an audiobook.
 * Copyright (C) 2026 Omnia Stream, LLC. GPL-2.0-or-later.
 *
 * Jellyfin 12.4.0 resets an audiobook's resume place to 0 on every playback report (checked 2026-12-03), so the
 * place is written on the member's item data (PlaybackPositionTicks, as the book readers do) a few seconds AFTER the
 * report that comes with a pause or a stop, so ours is the last write. Within 2% of the end the book counts as
 * finished and starts over next time.
 */
export class OmniaAudiobookPlugin {
    constructor({ events, playbackManager, ServerConnections }) {
        this.playbackManager = playbackManager;
        this.ServerConnections = ServerConnections;
        this.last = null; // { item, ticks } while an audiobook is loaded
        this.wasPlaying = false;
        this.timer = null;

        setInterval(() => this.watch(), 1000);
        events.on(playbackManager, 'playbackstop', (_e, info) => {
            const state = info && info.state;
            const item = state && state.NowPlayingItem;
            const ticks = state && state.PlayState && state.PlayState.PositionTicks;
            if (item && typeof ticks === 'number') this.last = { item, ticks };
            this.saveLater();
            this.wasPlaying = false;
        });
    }

    watch() {
        try {
            const player = this.playbackManager.getCurrentPlayer();
            if (!player) return;
            const item = this.playbackManager.currentItem(player);
            if (!item || item.Type !== 'AudioBook') return;
            const ms = this.playbackManager.currentTime(player);
            if (typeof ms === 'number') this.last = { item, ticks: ms * 10000 };
            const playing = !this.playbackManager.paused(player);
            if (this.wasPlaying && !playing) this.saveLater(); // just paused
            this.wasPlaying = playing;
        } catch (e) {
            this.lastError = String(e);
        }
    }

    saveLater() {
        const snapshot = this.last;
        clearTimeout(this.timer);
        this.timer = setTimeout(() => snapshot && this.save(snapshot.item, snapshot.ticks), 3000);
    }

    save(item, ticks) {
        if (item.Type !== 'AudioBook' || !(ticks > 0)) return;
        const total = item.RunTimeTicks || 0;
        const finished = total > 0 && ticks >= total * 0.98;
        const body = { PlaybackPositionTicks: finished ? 0 : Math.floor(ticks) };
        if (finished) body.Played = true;
        const api = this.ServerConnections.getApiClient(item.ServerId);
        if (!api) return;
        api.ajax({
            type: 'POST',
            url: api.getUrl(`UserItems/${item.Id}/UserData`, { userId: api.getCurrentUserId() }),
            data: JSON.stringify(body),
            contentType: 'application/json'
        }).catch((e) => { this.lastError = String(e); });
    }
}
