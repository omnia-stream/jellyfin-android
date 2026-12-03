/*
 * Omnia addition (D-078): a Chapters list on an audiobook's details page.
 * Copyright (C) 2026 Omnia Stream, LLC. GPL-2.0-or-later.
 *
 * Jellyfin's web details page shows chapters for videos only. For an AudioBook this adds a plain list (name and start
 * time); tapping one plays the book from there. Chapters come from the member's own server (item.Chapters).
 */
const SECTION_ID = 'omniaAudiobookChapters';

function clock(ticks) {
    const s = Math.floor((ticks || 0) / 10000000);
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = String(s % 60).padStart(2, '0');
    return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${sec}` : `${m}:${sec}`;
}

export class OmniaAudiobookChapters {
    constructor({ playbackManager, ServerConnections }) {
        this.playbackManager = playbackManager;
        this.ServerConnections = ServerConnections;
        this.shownFor = null;
        setInterval(() => this.check(), 1000);
    }

    check() {
        try {
            const m = /[?&]id=([0-9a-fA-F-]{32,36})/.exec(window.location.hash || '');
            const page = document.querySelector('#itemDetailPage:not(.hide)');
            const existing = document.getElementById(SECTION_ID);
            if (!m || !page) { if (existing) existing.remove(); this.shownFor = null; return; }
            if (existing && this.shownFor === m[1]) return;
            if (existing) existing.remove();
            this.shownFor = m[1];
            this.build(m[1], page);
        } catch (e) { /* never break the page */ }
    }

    async build(id, page) {
        const api = this.ServerConnections.currentApiClient();
        if (!api) return;
        const item = await api.getItem(api.getCurrentUserId(), id);
        if (this.shownFor !== id || !item || item.Type !== 'AudioBook') return;
        const chapters = (item.Chapters || []).filter((c) => c && typeof c.StartPositionTicks === 'number');
        if (chapters.length < 2 || document.getElementById(SECTION_ID)) return;
        const host = page.querySelector('.detailPageContent') || page;
        const box = document.createElement('div');
        box.id = SECTION_ID;
        box.className = 'verticalSection';
        box.style.padding = '0 1em';
        const title = document.createElement('h2');
        title.className = 'sectionTitle';
        title.textContent = 'Chapters';
        box.appendChild(title);
        chapters.forEach((c, i) => {
            const b = document.createElement('button');
            b.type = 'button';
            b.style.cssText = 'display:flex;justify-content:space-between;width:100%;padding:0.9em 0.4em;background:none;border:0;border-bottom:1px solid rgba(255,255,255,0.12);color:inherit;font:inherit;text-align:left;';
            const n = document.createElement('span');
            n.textContent = c.Name || `Chapter ${i + 1}`;
            const t = document.createElement('span');
            t.textContent = clock(c.StartPositionTicks);
            b.append(n, t);
            b.addEventListener('click', () => this.playbackManager.play({ ids: [id], startPositionTicks: c.StartPositionTicks, serverId: item.ServerId }));
            box.appendChild(b);
        });
        host.appendChild(box);
    }
}
