/*
 * Omnia addition (D-071): opens books in the app's own reader instead of the web reader.
 * Copyright (C) 2026 Omnia Stream, LLC. GPL-2.0-or-later.
 *
 * The native reader reports the reading place to the member's server itself. When it closes it calls
 * notifyClosed(ticks), so the web app's playback manager ends this "playback" with the same number and
 * doesn't overwrite the place. Formats the native reader doesn't handle fall back to the web readers.
 */
export class OmniaBookPlugin {
    constructor({ events, playbackManager }) {
        window['OmniaBookPlayer'] = this;

        this.events = events;
        this.playbackManager = playbackManager;

        this.name = 'Omnia Reader';
        this.type = 'mediaplayer';
        this.id = 'omniabookplayer';
        // Lower numbers are tried first; the web readers use higher ones.
        this.priority = -2;
        this.supportsProgress = false;
        this.isLocalPlayer = true;
        this.isExternalPlayer = true;
        // In the web app's units: milliseconds, so ticks / 10000.
        this._currentTime = 0;
        this._currentSrc = null;
        this._paused = true;
        this._reader = window['OmniaReader'];
    }

    canPlayMediaType(mediaType) {
        return (mediaType || '').toLowerCase() === 'book';
    }

    canPlayItem(item) {
        return Boolean(this._reader && item && item.Path &&
            this._reader.canOpen(item.Path.split('.').pop().toLowerCase()));
    }

    currentSrc() {
        return this._currentSrc;
    }

    async play(options) {
        // The web app passes books as options.items (its own readers read items[0]).
        const item = (options.items && options.items[0]) || options.item;
        this._currentTime = (options.startPositionTicks || 0) / 10000;
        this._currentSrc = item.Id;
        this._paused = false;
        this._reader.open(JSON.stringify({
            itemId: item.Id,
            name: item.Name || '',
            extension: item.Path.split('.').pop().toLowerCase(),
            startPositionTicks: options.startPositionTicks || 0
        }));
    }

    notifyClosed(ticks) {
        this._currentTime = ticks / 10000;
        this._paused = true;
        const stopInfo = { src: this._currentSrc };
        this.events.trigger(this, 'stopped', [stopInfo]);
        this._currentSrc = null;
    }

    currentTime() { return this._currentTime; }
    duration() { return null; }
    paused() { return this._paused; }
    pause() { }
    unpause() { }
    async stop() { }
    destroy() { }
    volume() { return 100; }
    setMute() { }
    isMuted() { return false; }
    canSetAudioStreamIndex() { return false; }
    setAudioStreamIndex() { }
    setSubtitleStreamIndex() { }
    getDeviceProfile() { return Promise.resolve({}); }
}
