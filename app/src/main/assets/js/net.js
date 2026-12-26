(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
  const listeners = new Set();

  const CACHE_TTL_MS = 15 * 60 * 1000;
  const searchCache = new Map();
  const albumCache = new Map();
  const artistCache = new Map();

  let dlSnap = {
    isVisible: false,
    running: false,
    paused: false,
    activeTitle: '',
    activeId: '',
    done: 0,
    total: 0,
    pending: 0,
    failed: 0,
    note: '',
    queuedSet: new Set()
  };

  function emit() {
    const copy = Net.getDownloadSnapshot();
    listeners.forEach((fn) => {
      try { fn(copy); } catch (err) { console.error('[Shard.Net]', err); }
    });
  }

  function trimCache(map, max) {
    while (map.size > max) {
      const firstKey = map.keys().next().value;
      map.delete(firstKey);
    }
  }

  function cacheGet(map, key) {
    const rec = map.get(key);
    if (!rec) return null;
    if (Date.now() > rec.expiresAt) {
      map.delete(key);
      return null;
    }
    return rec.value;
  }

  function cacheSet(map, key, value, max = 40) {
    map.delete(key);
    map.set(key, { value, expiresAt: Date.now() + CACHE_TTL_MS });
    trimCache(map, max);
  }

  function applyDownloadSnap(raw) {
    if (!raw || typeof raw !== 'object') return;
    dlSnap = {
      isVisible: Boolean(raw.isVisible),
      running: Boolean(raw.running),
      paused: Boolean(raw.paused),
      activeTitle: String(raw.activeTitle || ''),
      activeId: String(raw.activeId || ''),
      done: Number(raw.done) || 0,
      total: Number(raw.total) || 0,
      pending: Number(raw.pending) || 0,
      failed: Number(raw.failed) || 0,
      note: String(raw.note || ''),
      queuedSet: new Set(Array.isArray(raw.queuedIds) ? raw.queuedIds : [])
    };
    emit();
  }

  function searchKey(query, kind, source) {
    return `${source}:${kind}:${String(query || '').trim().toLowerCase()}`;
  }

  const Net = {
    init() {
      global.onShardDownloadUpdateB64 = (b64) => {
        try {
          applyDownloadSnap(JSON.parse(Shard.Bridge.decodeBase64Utf8(b64)));
        } catch (_) {}
      };
      global.onShardTrackDownloadedB64 = (b64) => {
        try {
          const track = JSON.parse(Shard.Bridge.decodeBase64Utf8(b64));
          Shard.Store.addDownloadedTrack(track);
        } catch (_) {}
      };
      this.syncFromNative();
    },

    syncFromNative() {
      const raw = Shard.Bridge.getNativeDownloadState();
      if (raw) applyDownloadSnap(raw);
    },

    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },

    getDownloadSnapshot() {
      return {
        isVisible: dlSnap.isVisible,
        running: dlSnap.running,
        paused: dlSnap.paused,
        activeTitle: dlSnap.activeTitle,
        done: dlSnap.done,
        total: dlSnap.total,
        pending: dlSnap.pending,
        failed: dlSnap.failed,
        note: dlSnap.note
      };
    },

    isQueuedOrSaved(remoteId) {
      if (!remoteId) return null;
      if (Shard.Store.hasRemoteTrack(remoteId)) return 'saved';
      if (dlSnap.activeId === remoteId || dlSnap.queuedSet.has(remoteId)) return 'queued';
      return null;
    },

    getCachedSearch(query, kind, source) {
      const cached = cacheGet(searchCache, searchKey(query, kind, source));
      return cached ? { items: cached.items.slice(), nextpage: cached.nextpage } : null;
    },

    async search(query, kind = 'tracks', source = 'ytm', force = false) {
      const q = String(query || '').trim();
      if (!q) return { items: [], nextpage: null };
      const key = searchKey(q, kind, source);
      if (!force) {
        const cached = cacheGet(searchCache, key);
        if (cached) return { items: cached.items.slice(), nextpage: cached.nextpage };
      }
      const res = await Shard.Bridge.nativeYtSearch(q, kind, source);
      const entry = { items: res.items || [], nextpage: res.nextToken || null };
      cacheSet(searchCache, key, entry, 40);
      return { items: entry.items.slice(), nextpage: entry.nextpage };
    },

    async searchNextPage(query, kind, source, token) {
      if (!token) return { items: [], nextpage: null };
      const res = await Shard.Bridge.nativeYtSearchMore(token);
      const added = res.items || [];
      const next = res.nextToken || null;
      const key = searchKey(query, kind, source);
      const cached = cacheGet(searchCache, key);
      if (cached) {
        const seen = new Set(cached.items.map((x) => x.remoteId || x.id));
        added.forEach((it) => {
          const k = it.remoteId || it.id;
          if (!seen.has(k)) { seen.add(k); cached.items.push(it); }
        });
        cached.nextpage = next;
      }
      return { items: added, nextpage: next };
    },

    async fetchAlbum(playlistId, fallbackTitle = '', fallbackArtist = '') {
      const cached = cacheGet(albumCache, playlistId);
      if (cached) return cached;
      const data = await Shard.Bridge.nativeYtAlbum(playlistId);
      const res = {
        id: data.id || playlistId,
        title: data.title || fallbackTitle || 'Альбом',
        artist: data.artist || fallbackArtist || 'Неизвестный исполнитель',
        tracks: data.tracks || []
      };
      cacheSet(albumCache, playlistId, res, 30);
      return res;
    },

    async fetchArtist(channelId, fallbackName = '') {
      const cached = cacheGet(artistCache, channelId);
      if (cached) return cached;
      const data = await Shard.Bridge.nativeYtArtist(channelId, fallbackName);
      const res = {
        id: data.id || channelId,
        name: data.name || fallbackName || 'Исполнитель',
        albums: data.albums || [],
        tracks: data.tracks || []
      };
      cacheSet(artistCache, channelId, res, 20);
      return res;
    },

    enqueueTracks(items) {
      const batch = [];
      for (const raw of (items || [])) {
        if (!raw || !raw.remoteId) continue;
        if (this.isQueuedOrSaved(raw.remoteId)) continue;
        dlSnap.queuedSet.add(raw.remoteId);
        batch.push({
          remoteId: raw.remoteId,
          title: raw.title || 'Без названия',
          artist: raw.artist || '',
          duration: Number(raw.duration) || 0
        });
      }
      if (batch.length > 0) {
        Shard.Bridge.enqueueNativeDownloads(batch);
        emit();
      }
      return batch.length;
    },

    async enqueueAlbumById(playlistId, fallbackTitle = '', fallbackArtist = '') {
      const alb = await this.fetchAlbum(playlistId, fallbackTitle, fallbackArtist);
      return this.enqueueTracks(alb.tracks);
    },

    async enqueueAlbumsBatch(albums) {
      for (const alb of (albums || [])) {
        try { await this.enqueueAlbumById(alb.id, alb.title, alb.artist); } catch (_) {}
      }
    },

    togglePause() {
      Shard.Bridge.toggleNativeDownloadPause();
    },

    cancelDownloads() {
      Shard.Bridge.cancelNativeDownloads();
    }
  };

  Shard.Net = Net;
})(window);
