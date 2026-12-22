(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});

  // Резерв только для браузерного тест-режима (Acode) или ручного кастомного зеркала
  const DEFAULT_MIRRORS = [
    'https://api.piped.private.coffee',
    'https://pipedapi.kavin.rocks',
    'https://pipedapi.leptons.xyz',
    'https://pipedapi.adminforge.de'
  ];

  let activeMirror = DEFAULT_MIRRORS[0];
  const mirrorCooldown = new Map();
  const listeners = new Set();
  let activeAbortCtrl = null;

  const dl = {
    queue: [],
    active: null,
    total: 0,
    done: 0,
    failed: 0,
    running: false,
    paused: false,
    waitingWifi: false,
    note: '',
    lastError: ''
  };

  function emit() {
    const snap = Net.getDownloadSnapshot();
    listeners.forEach((fn) => {
      try {
        fn(snap);
      } catch (err) {
        console.error('[Shard.Net] listener error:', err);
      }
    });
  }

  function cleanArtist(name) {
    return String(name || 'Неизвестный исполнитель')
      .replace(/\s*-\s*Topic$/i, '')
      .trim() || 'Неизвестный исполнитель';
  }

  function hostOf(url) {
    try {
      return new URL(url).hostname.replace(/^(www\.|api\.|pipedapi\.)/, '');
    } catch (_) {
      return String(url || '').replace(/^https?:\/\//, '').split('/')[0];
    }
  }

  function orderByHealth(list) {
    const now = Date.now();
    const fresh = [];
    const cooled = [];
    list.forEach((base) => {
      if ((mirrorCooldown.get(base) || 0) > now) cooled.push(base);
      else fresh.push(base);
    });
    return [...fresh, ...cooled];
  }

  function markMirrorFailed(base) {
    mirrorCooldown.set(base, Date.now() + 90000);
  }

  function extractVideoId(urlOrId) {
    const s = String(urlOrId || '');
    const m = s.match(/[?&]v=([A-Za-z0-9_-]{11})/) || s.match(/^([A-Za-z0-9_-]{11})$/);
    return m ? m[1] : null;
  }

  function extractPlaylistId(urlOrId) {
    const s = String(urlOrId || '');
    const m = s.match(/[?&]list=([A-Za-z0-9_-]+)/) || s.match(/^((?:OLAK|PL|RDCLAK)[A-Za-z0-9_-]+)$/);
    return m ? m[1] : null;
  }

  function extractChannelId(urlOrId) {
    const s = String(urlOrId || '');
    const m = s.match(/\/channel\/([A-Za-z0-9_-]+)/) || s.match(/^(UC[A-Za-z0-9_-]+)$/);
    return m ? m[1] : null;
  }

  function useNativeNewPipe() {
    const custom = (Shard.Store.getState().settings?.customApi || '').trim();
    return Boolean(Shard.Bridge.isLocalAndroidHost && Shard.Bridge.isLocalAndroidHost()) && !custom;
  }

  function getMirrorCandidates() {
    const custom = (Shard.Store.getState().settings?.customApi || '').trim().replace(/\/+$/, '');
    const list = [];
    if (custom) list.push(custom);
    if (activeMirror && !list.includes(activeMirror)) list.push(activeMirror);
    DEFAULT_MIRRORS.forEach((m) => {
      if (!list.includes(m)) list.push(m);
    });
    return orderByHealth(list);
  }

  async function pipedGet(path) {
    const mirrors = getMirrorCandidates();
    const errs = [];
    for (const base of mirrors) {
      try {
        const data = await Shard.Bridge.httpGetJson(`${base}${path}`, 15000);
        if (data && data.error) throw new Error(data.message || data.error);
        mirrorCooldown.delete(base);
        activeMirror = base;
        return data;
      } catch (err) {
        markMirrorFailed(base);
        errs.push(`${hostOf(base)}: ${err && err.message ? err.message : 'Ошибка'}`);
      }
    }
    throw new Error(`Зеркала недоступны (${errs[0] || 'нет ответа'})`);
  }

  function mapPipedSearchItems(items, kind) {
    if (!Array.isArray(items)) return [];
    if (kind === 'tracks') {
      return items.map((it) => {
        const remoteId = extractVideoId(it.url);
        if (!remoteId) return null;
        return {
          kind: 'track',
          remoteId,
          title: String(it.title || 'Без названия').trim(),
          artist: cleanArtist(it.uploaderName),
          album: 'Синглы',
          duration: Number(it.duration) || 0
        };
      }).filter(Boolean);
    }
    if (kind === 'albums') {
      return items.map((it) => {
        const playlistId = extractPlaylistId(it.url);
        if (!playlistId) return null;
        return {
          kind: 'album',
          id: playlistId,
          title: String(it.name || it.title || 'Без названия').trim(),
          artist: cleanArtist(it.uploaderName),
          count: Number(it.videos) || 0
        };
      }).filter(Boolean);
    }
    return items.map((it) => {
      const channelId = extractChannelId(it.url);
      if (!channelId) return null;
      return {
        kind: 'artist',
        id: channelId,
        name: cleanArtist(it.name || it.title),
        subs: Number(it.subscribers) || 0
      };
    }).filter(Boolean);
  }

  function rankAudioStreams(streams) {
    const list = (streams || []).filter((s) => s && s.url && !s.videoOnly);
    const m4a = list
      .filter((s) => String(s.mimeType || '').includes('mp4') || String(s.codec || '').includes('mp4a'))
      .sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0));
    const others = list
      .filter((s) => !m4a.includes(s))
      .sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0));
    return [...m4a, ...others].slice(0, 2);
  }

  async function downloadTrackItem(item, signal) {
    // 1. В APK качаем напрямую через Java (NewPipeExtractor + чанки на диск)
    if (Shard.Bridge.isLocalAndroidHost && Shard.Bridge.isLocalAndroidHost()) {
      const saved = await Shard.Bridge.nativeYtDownload(item, signal);
      return {
        id: `yt_${item.remoteId}`,
        remoteId: item.remoteId,
        title: saved.title || item.title || 'Без названия',
        artist: cleanArtist(saved.artist || item.artist),
        album: saved.album || item.album || 'Синглы',
        trackNumber: item.trackNumber || 0,
        duration: item.duration || Number(saved.duration) || 0,
        folderPath: saved.folderPath || '',
        fileName: saved.fileName || '',
        mime: saved.mime || 'audio/mp4',
        size: Number(saved.size) || 0,
        nativePath: saved.nativePath,
        relPath: saved.relPath || null,
        addedAt: Date.now()
      };
    }

    // 2. В браузерном тест-режиме — через Piped + IndexedDB
    const mirrors = getMirrorCandidates();
    let lastErr = 'Не удалось скачать';
    for (const base of mirrors) {
      if (signal && signal.aborted) throw new Error('Отменено');
      try {
        const info = await Shard.Bridge.httpGetJson(`${base}/streams/${encodeURIComponent(item.remoteId)}`, 15000);
        if (!info || info.error) throw new Error(info?.message || info?.error || 'Пустой ответ');
        const candidates = rankAudioStreams(info.audioStreams);
        if (!candidates.length) throw new Error('Нет аудиопотоков');
        for (const st of candidates) {
          try {
            const blob = await Shard.Bridge.httpDownloadBlob(st.url, st.mimeType || 'audio/mp4', 120000, '', signal);
            const id = `yt_${item.remoteId}`;
            const meta = {
              title: item.title || info.title || 'Без названия',
              artist: cleanArtist(item.artist || info.uploader),
              album: item.album || 'Синглы',
              trackNumber: item.trackNumber || 0
            };
            const saved = await Shard.Bridge.saveAudioAsset(id, blob, meta);
            return {
              id,
              remoteId: item.remoteId,
              title: meta.title,
              artist: meta.artist,
              album: meta.album,
              trackNumber: meta.trackNumber,
              duration: item.duration || Number(info.duration) || 0,
              folderPath: saved.folderPath,
              fileName: saved.fileName,
              mime: blob.type || st.mimeType || 'audio/mp4',
              size: blob.size,
              nativePath: null,
              relPath: null,
              addedAt: Date.now()
            };
          } catch (dlErr) {
            if (signal && signal.aborted) throw new Error('Отменено');
            lastErr = dlErr && dlErr.message ? dlErr.message : 'Сбой потока';
          }
        }
        markMirrorFailed(base);
      } catch (err) {
        if (signal && signal.aborted) throw new Error('Отменено');
        markMirrorFailed(base);
        lastErr = `${hostOf(base)}: ${err && err.message ? err.message : 'Ошибка'}`;
      }
    }
    throw new Error(lastErr);
  }

  function sleep(ms) {
    return new Promise((r) => setTimeout(r, ms));
  }

  function checkWifiLock() {
    const wifiOnly = Shard.Store.getState().settings?.wifiOnly !== false;
    if (!wifiOnly) return true;
    return Shard.Bridge.isWifiReady();
  }

  async function runWorker() {
    if (dl.running) return;
    dl.running = true;
    dl.waitingWifi = false;
    dl.note = '';
    dl.lastError = '';
    emit();

    while (dl.queue.length > 0) {
      if (dl.paused) {
        dl.note = 'На паузе';
        emit();
        break;
      }
      if (!checkWifiLock()) {
        dl.waitingWifi = true;
        dl.note = 'Жду Wi-Fi...';
        emit();
        break;
      }

      const item = dl.queue.shift();
      if (!item || !item.remoteId) continue;
      if (Shard.Store.hasRemoteTrack(item.remoteId)) {
        dl.done++;
        emit();
        continue;
      }

      dl.active = item;
      dl.note = '';
      emit();

      activeAbortCtrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
      try {
        const trackRecord = await downloadTrackItem(item, activeAbortCtrl ? activeAbortCtrl.signal : null);
        Shard.Store.addTracks([trackRecord]);
        dl.done++;
      } catch (err) {
        const msg = err && err.message ? err.message : 'Ошибка сети';
        if (msg !== 'Отменено' && msg !== 'Загрузка отменена') {
          console.warn('[Shard.Net] Ошибка загрузки трека:', item.title, err);
          dl.failed++;
          dl.lastError = msg;
        }
      } finally {
        activeAbortCtrl = null;
      }

      dl.active = null;
      emit();
      if (dl.queue.length > 0 && !dl.paused) {
        await sleep(250);
      }
    }

    dl.running = false;
    if (dl.queue.length === 0 && !dl.active) {
      const doneCount = dl.done;
      const failCount = dl.failed;
      const errText = dl.lastError;
      dl.total = 0;
      dl.done = 0;
      dl.failed = 0;
      dl.paused = false;
      dl.waitingWifi = false;
      dl.note = failCount > 0
        ? `Ошибок: ${failCount}${doneCount ? `, ок: ${doneCount}` : ''} (${errText})`
        : '';
    }
    emit();
  }

  function bindNetworkAutoResume() {
    const tryResume = () => {
      if (dl.waitingWifi && !dl.paused && dl.queue.length > 0 && checkWifiLock()) {
        dl.waitingWifi = false;
        runWorker();
      }
    };
    global.addEventListener('online', tryResume);
    const conn = navigator && (navigator.connection || navigator.mozConnection || navigator.webkitConnection);
    if (conn && typeof conn.addEventListener === 'function') {
      conn.addEventListener('change', tryResume);
    }
  }
  bindNetworkAutoResume();

  const Net = {
    getActiveMirror() {
      const custom = (Shard.Store.getState().settings?.customApi || '').trim();
      if (custom) return custom;
      if (Shard.Bridge.isLocalAndroidHost && Shard.Bridge.isLocalAndroidHost()) {
        return 'NewPipe (прямой)';
      }
      return activeMirror;
    },
    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    getDownloadSnapshot() {
      const pending = dl.queue.length + (dl.active ? 1 : 0);
      return {
        isVisible: pending > 0 || dl.running || dl.waitingWifi || Boolean(dl.note),
        running: dl.running,
        paused: dl.paused,
        waitingWifi: dl.waitingWifi,
        activeTitle: dl.active ? dl.active.title : '',
        done: dl.done,
        total: dl.total,
        pending,
        failed: dl.failed,
        note: dl.note
      };
    },
    isQueuedOrSaved(remoteId) {
      if (!remoteId) return false;
      if (Shard.Store.hasRemoteTrack(remoteId)) return 'saved';
      if (dl.active && dl.active.remoteId === remoteId) return 'queued';
      if (dl.queue.some((x) => x.remoteId === remoteId)) return 'queued';
      return null;
    },

    async search(query, kind = 'tracks') {
      const q = String(query || '').trim();
      if (!q) return { items: [], nextpage: null, filter: '', mirror: '' };

      if (useNativeNewPipe()) {
        const res = await Shard.Bridge.nativeYtSearch(q, kind);
        return {
          items: res.items || [],
          nextpage: res.nextToken || null,
          filter: kind,
          mirror: 'native'
        };
      }

      const filterMap = {
        tracks: ['music_songs', 'videos'],
        albums: ['music_albums', 'music_playlists'],
        artists: ['music_artists', 'channels']
      };
      const filters = filterMap[kind] || ['music_songs'];
      let res = null;
      let usedFilter = filters[0];
      for (const f of filters) {
        const data = await pipedGet(`/search?q=${encodeURIComponent(q)}&filter=${encodeURIComponent(f)}`);
        if (data && Array.isArray(data.items) && data.items.length > 0) {
          res = data;
          usedFilter = f;
          break;
        }
      }
      return {
        items: mapPipedSearchItems(res ? res.items : [], kind),
        nextpage: res && res.nextpage ? res.nextpage : null,
        filter: usedFilter,
        mirror: activeMirror
      };
    },

    async searchNextPage(ctx) {
      if (!ctx || !ctx.nextpage) return { items: [], nextpage: null };

      if (ctx.mirror === 'native' && Shard.Bridge.isLocalAndroidHost && Shard.Bridge.isLocalAndroidHost()) {
        const res = await Shard.Bridge.nativeYtSearchMore(ctx.nextpage);
        return {
          items: res.items || [],
          nextpage: res.nextToken || null
        };
      }

      const data = await pipedGet(
        `/nextpage/search?nextpage=${encodeURIComponent(ctx.nextpage)}&q=${encodeURIComponent(ctx.query)}&filter=${encodeURIComponent(ctx.filter)}`
      );
      return {
        items: mapPipedSearchItems(data ? data.items : [], ctx.kind),
        nextpage: data && data.nextpage ? data.nextpage : null
      };
    },

    async fetchAlbum(playlistId, fallbackTitle = '', fallbackArtist = '') {
      if (useNativeNewPipe()) {
        const data = await Shard.Bridge.nativeYtAlbum(playlistId);
        return {
          id: data.id || playlistId,
          title: data.title || fallbackTitle || 'Альбом',
          artist: cleanArtist(data.artist || fallbackArtist),
          tracks: data.tracks || []
        };
      }

      const data = await pipedGet(`/playlists/${encodeURIComponent(playlistId)}`);
      const albumTitle = String(data.name || fallbackTitle || 'Альбом').trim();
      const albumArtist = cleanArtist(data.uploader || fallbackArtist);
      const tracks = (data.relatedStreams || []).map((st, idx) => {
        const remoteId = extractVideoId(st.url);
        if (!remoteId) return null;
        return {
          remoteId,
          title: String(st.title || 'Без названия').trim(),
          artist: cleanArtist(st.uploaderName || albumArtist),
          album: albumTitle,
          trackNumber: idx + 1,
          duration: Number(st.duration) || 0
        };
      }).filter(Boolean);
      return { id: playlistId, title: albumTitle, artist: albumArtist, tracks };
    },

    async fetchArtist(channelId, fallbackName = '') {
      if (useNativeNewPipe()) {
        const data = await Shard.Bridge.nativeYtArtist(channelId, fallbackName);
        return {
          id: data.id || channelId,
          name: cleanArtist(data.name || fallbackName),
          albums: data.albums || [],
          tracks: data.tracks || []
        };
      }

      const data = await pipedGet(`/channel/${encodeURIComponent(channelId)}`);
      const artistName = cleanArtist(data.name || fallbackName);
      const seenTrack = new Set();
      const tracks = (data.relatedStreams || []).map((st) => {
        const remoteId = extractVideoId(st.url);
        if (!remoteId || seenTrack.has(remoteId)) return null;
        seenTrack.add(remoteId);
        return {
          remoteId,
          title: String(st.title || 'Без названия').trim(),
          artist: cleanArtist(st.uploaderName || artistName),
          album: 'Синглы',
          trackNumber: 0,
          duration: Number(st.duration) || 0
        };
      }).filter(Boolean);

      const albumsMap = new Map();
      const found = await this.search(artistName, 'albums').catch(() => ({ items: [] }));
      (found.items || []).forEach((alb) => {
        if (!albumsMap.has(alb.id)) albumsMap.set(alb.id, alb);
      });
      return {
        id: channelId,
        name: artistName,
        albums: Array.from(albumsMap.values()),
        tracks
      };
    },

    enqueueTracks(items) {
      let added = 0;
      let skipped = 0;
      for (const raw of (items || [])) {
        if (!raw || !raw.remoteId) continue;
        if (this.isQueuedOrSaved(raw.remoteId)) {
          skipped++;
          continue;
        }
        dl.queue.push({
          remoteId: raw.remoteId,
          title: raw.title || 'Без названия',
          artist: cleanArtist(raw.artist),
          album: raw.album || 'Синглы',
          trackNumber: raw.trackNumber || 0,
          duration: raw.duration || 0
        });
        dl.total++;
        added++;
      }
      if (added > 0) {
        dl.paused = false;
        dl.note = '';
        emit();
        runWorker();
      }
      return { added, skipped };
    },
    async enqueueAlbumById(playlistId, fallbackTitle = '', fallbackArtist = '') {
      const alb = await this.fetchAlbum(playlistId, fallbackTitle, fallbackArtist);
      return this.enqueueTracks(alb.tracks);
    },
    async enqueueAlbumsBatch(albums) {
      let totalAdded = 0;
      for (const alb of (albums || [])) {
        try {
          const res = await this.enqueueAlbumById(alb.id, alb.title, alb.artist);
          totalAdded += res.added;
        } catch (err) {
          console.warn('[Shard.Net] Пропуск альбома:', alb.title, err);
        }
      }
      return totalAdded;
    },
    togglePause() {
      if (dl.paused || dl.waitingWifi) {
        dl.paused = false;
        dl.waitingWifi = false;
        runWorker();
      } else {
        dl.paused = true;
        emit();
      }
    },
    cancelDownloads() {
      dl.queue = [];
      dl.paused = true;
      dl.waitingWifi = false;
      dl.note = '';
      dl.lastError = '';
      Shard.Bridge.cancelNativeDownload();
      if (activeAbortCtrl) {
        try { activeAbortCtrl.abort(); } catch (_) {}
        activeAbortCtrl = null;
      }
      if (!dl.running) {
        dl.total = 0;
        dl.done = 0;
        dl.failed = 0;
        dl.active = null;
        dl.paused = false;
      }
      emit();
    }
  };

  Shard.Net = Net;
})(window);
