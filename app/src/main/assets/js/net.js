(function (global) {
  'use strict';

  const Shard = (global.Shard = global.Shard || {});

  // Пул публичных зеркал Piped API (YouTube / YouTube Music)
  const DEFAULT_MIRRORS = [
    'https://pipedapi.kavin.rocks',
    'https://api.piped.private.coffee',
    'https://pipedapi.leptons.xyz',
    'https://pipedapi.adminforge.de',
    'https://pipedapi.drgns.space',
    'https://pipedapi.r4fo.com'
  ];

  let activeMirror = DEFAULT_MIRRORS[0];
  const listeners = new Set();

  const dl = {
    queue: [],        // [{ remoteId, title, artist, album, trackNumber, duration }]
    active: null,     // текущий скачиваемый объект
    total: 0,
    done: 0,
    failed: 0,
    running: false,
    paused: false,
    waitingWifi: false,
    note: ''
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

  function getMirrorCandidates() {
    const custom = (Shard.Store.getState().settings?.customApi || '').trim().replace(/\/+$/, '');
    const list = [];
    if (custom) list.push(custom);
    if (activeMirror && !list.includes(activeMirror)) list.push(activeMirror);
    DEFAULT_MIRRORS.forEach((m) => {
      if (!list.includes(m)) list.push(m);
    });
    return list;
  }

  async function apiGet(path) {
    const mirrors = getMirrorCandidates();
    let lastErr = null;

    for (const base of mirrors) {
      try {
        const data = await Shard.Bridge.httpGetJson(`${base}${path}`, 9000);
        if (data && data.error) {
          throw new Error(data.message || data.error);
        }
        activeMirror = base;
        return data;
      } catch (err) {
        lastErr = err;
      }
    }

    throw new Error(lastErr ? `Зеркала недоступны (${lastErr.message})` : 'Зеркала API не отвечают');
  }

  function pickBestAudioStream(streams) {
    const list = (streams || []).filter((s) => s && s.url && !s.videoOnly);
    if (!list.length) return null;

    // Сначала ищем m4a/mp4 (нативная совместимость с Android WebView)
    const m4a = list
      .filter((s) => String(s.mimeType || '').includes('mp4') || String(s.codec || '').includes('mp4a'))
      .sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0));
    if (m4a.length) return m4a[0];

    // Иначе берём лучший доступный аудиопоток (opus/webm)
    return list.sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0))[0];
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

      try {
        const streamInfo = await apiGet(`/streams/${encodeURIComponent(item.remoteId)}`);
        const best = pickBestAudioStream(streamInfo.audioStreams);
        if (!best) throw new Error('Нет аудиопотока');

        const blob = await Shard.Bridge.httpDownloadBlob(best.url, best.mimeType || 'audio/mp4');
        const id = `yt_${item.remoteId}`;

        const meta = {
          title: item.title || streamInfo.title || 'Без названия',
          artist: cleanArtist(item.artist || streamInfo.uploader),
          album: item.album || 'Синглы',
          trackNumber: item.trackNumber || 0
        };

        const saved = await Shard.Bridge.saveAudioAsset(id, blob, meta);

        Shard.Store.addTracks([{
          id,
          remoteId: item.remoteId,
          title: meta.title,
          artist: meta.artist,
          album: meta.album,
          trackNumber: meta.trackNumber,
          duration: item.duration || streamInfo.duration || 0,
          folderPath: saved.folderPath,
          fileName: saved.fileName,
          mime: blob.type || best.mimeType || 'audio/mp4',
          size: blob.size,
          nativePath: saved.nativePath,
          addedAt: Date.now()
        }]);

        dl.done++;
      } catch (err) {
        console.warn('[Shard.Net] Ошибка загрузки трека:', item.title, err);
        dl.failed++;
      }

      dl.active = null;
      emit();

      // Небольшая пауза между треками, чтобы зеркало не резало по лимиту
      if (dl.queue.length > 0 && !dl.paused) {
        await sleep(450);
      }
    }

    dl.running = false;
    if (dl.queue.length === 0 && !dl.active) {
      const doneCount = dl.done;
      const failCount = dl.failed;
      dl.total = 0;
      dl.done = 0;
      dl.failed = 0;
      dl.paused = false;
      dl.waitingWifi = false;
      dl.note = failCount > 0 ? `Готово: ${doneCount}, ошибок: ${failCount}` : '';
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
      return custom || activeMirror;
    },

    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },

    getDownloadSnapshot() {
      const pending = dl.queue.length + (dl.active ? 1 : 0);
      return {
        isVisible: pending > 0 || dl.running || dl.waitingWifi,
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

    // --- ПОИСК ---
    async search(query, kind = 'tracks') {
      const q = String(query || '').trim();
      if (!q) return [];

      const filterMap = {
        tracks: ['music_songs', 'videos'],
        albums: ['music_albums', 'music_playlists'],
        artists: ['music_artists', 'channels']
      };
      const filters = filterMap[kind] || ['music_songs'];

      let items = [];
      for (const f of filters) {
        const res = await apiGet(`/search?q=${encodeURIComponent(q)}&filter=${encodeURIComponent(f)}`);
        if (res && Array.isArray(res.items) && res.items.length > 0) {
          items = res.items;
          break;
        }
      }

      if (kind === 'tracks') {
        return items
          .map((it) => {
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
          })
          .filter(Boolean);
      }

      if (kind === 'albums') {
        return items
          .map((it) => {
            const playlistId = extractPlaylistId(it.url);
            if (!playlistId) return null;
            return {
              kind: 'album',
              id: playlistId,
              title: String(it.name || it.title || 'Без названия').trim(),
              artist: cleanArtist(it.uploaderName),
              count: Number(it.videos) || 0
            };
          })
          .filter(Boolean);
      }

      return items
        .map((it) => {
          const channelId = extractChannelId(it.url);
          if (!channelId) return null;
          return {
            kind: 'artist',
            id: channelId,
            name: cleanArtist(it.name || it.title),
            subs: Number(it.subscribers) || 0
          };
        })
        .filter(Boolean);
    },

    async fetchAlbum(playlistId, fallbackTitle = '', fallbackArtist = '') {
      const data = await apiGet(`/playlists/${encodeURIComponent(playlistId)}`);
      const albumTitle = String(data.name || fallbackTitle || 'Альбом').trim();
      const albumArtist = cleanArtist(data.uploader || fallbackArtist);

      const tracks = (data.relatedStreams || [])
        .map((st, idx) => {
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
        })
        .filter(Boolean);

      return {
        id: playlistId,
        title: albumTitle,
        artist: albumArtist,
        tracks
      };
    },

    async fetchArtist(channelId, fallbackName = '') {
      const data = await apiGet(`/channel/${encodeURIComponent(channelId)}`);
      const artistName = cleanArtist(data.name || fallbackName);

      // Топ треков с канала
      const seenTrack = new Set();
      const tracks = (data.relatedStreams || [])
        .map((st) => {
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
        })
        .filter(Boolean)
        .slice(0, 20);

      // Альбомы и релизы: сначала вкладки канала, затем добивка по music_albums
      const albumsMap = new Map();
      const tabs = Array.isArray(data.tabs) ? data.tabs : [];
      const plTab = tabs.find((t) => /albums|playlists/i.test(String(t.name || '')));
      if (plTab && plTab.data) {
        try {
          const tabRes = await apiGet(`/channels/tabs?data=${encodeURIComponent(plTab.data)}`);
          (tabRes.content || []).forEach((it) => {
            const id = extractPlaylistId(it.url);
            if (!id || albumsMap.has(id)) return;
            albumsMap.set(id, {
              id,
              title: String(it.name || it.title || 'Релиз').trim(),
              artist: artistName,
              count: Number(it.videos) || 0
            });
          });
        } catch (_) {}
      }

      // Если канал пуст по вкладкам (часто у Topic-каналов), подтягиваем релизы поиском
      if (albumsMap.size === 0 && artistName) {
        try {
          const found = await this.search(artistName, 'albums');
          found.slice(0, 15).forEach((alb) => {
            if (!albumsMap.has(alb.id)) {
              albumsMap.set(alb.id, {
                id: alb.id,
                title: alb.title,
                artist: alb.artist || artistName,
                count: alb.count || 0
              });
            }
          });
        } catch (_) {}
      }

      return {
        id: channelId,
        name: artistName,
        albums: Array.from(albumsMap.values()),
        tracks
      };
    },

    // --- ОЧЕРЕДЬ ЗАГРУЗОК ---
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
      if (!dl.running) {
        dl.total = 0;
        dl.done = 0;
        dl.failed = 0;
        dl.active = null;
      }
      emit();
    }
  };

  Shard.Net = Net;
})(window);
