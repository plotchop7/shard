(function (global) {
  'use strict';

  const Shard = (global.Shard = global.Shard || {});

  // Пул зеркал Piped API (основной — для поиска, альбомов и авторов)
  const DEFAULT_MIRRORS = [
    'https://api.piped.private.coffee',
    'https://pipedapi.kavin.rocks',
    'https://pipedapi.leptons.xyz',
    'https://pipedapi.adminforge.de',
    'https://pipedapi.drgns.space',
    'https://pipedapi.r4fo.com'
  ];

  // Резерв на случай недоступности прямого InnerTube
  const INVIDIOUS_MIRRORS = [
    'https://inv.nadeko.net',
    'https://yewtu.be',
    'https://invidious.nerdvpn.de',
    'https://invidious.f5.si'
  ];

  let activeMirror = DEFAULT_MIRRORS[0];
  const mirrorCooldown = new Map();
  const listeners = new Set();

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

  function pickBestError(errs) {
    if (!errs.length) return 'Не удалось скачать аудиопоток';
    const real = errs.find((e) => !/таймаут|timeout|504|abort/i.test(e.msg));
    return (real || errs[0]).text;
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
    return orderByHealth(list);
  }

  async function apiGet(path) {
    const mirrors = getMirrorCandidates();
    const errs = [];

    for (const base of mirrors) {
      try {
        const data = await Shard.Bridge.httpGetJson(`${base}${path}`, 16000);
        if (data && data.error) {
          throw new Error(data.message || data.error);
        }
        mirrorCooldown.delete(base);
        activeMirror = base;
        return data;
      } catch (err) {
        markMirrorFailed(base);
        const msg = err && err.message ? err.message : 'Ошибка';
        errs.push({ msg, text: `${hostOf(base)}: ${msg}` });
      }
    }

    throw new Error(`Зеркала недоступны (${pickBestError(errs)})`);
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

  async function downloadRemoteAudio(remoteId) {
    const errs = [];

    // 1. Прямой канал в YouTube InnerTube через MainActivity.java (/ytinfo)
    if (typeof Shard.Bridge.fetchDirectYtInfo === 'function') {
      try {
        const direct = await Shard.Bridge.fetchDirectYtInfo(remoteId);
        if (direct && direct.ok && Array.isArray(direct.streams) && direct.streams.length > 0) {
          for (const st of direct.streams) {
            try {
              const blob = await Shard.Bridge.httpDownloadBlob(
                st.url,
                st.mime || 'audio/mp4',
                120000,
                st.ua || ''
              );
              return {
                blob,
                meta: {
                  title: direct.title || '',
                  uploader: direct.uploader || '',
                  duration: Number(direct.duration) || 0
                },
                mime: st.mime || blob.type || 'audio/mp4'
              };
            } catch (dlErr) {
              const msg = dlErr && dlErr.message ? dlErr.message : 'Сбой потока';
              errs.push({ msg, text: `yt(${direct.client}): ${msg}` });
            }
          }
        }
      } catch (err) {
        const msg = err && err.message ? err.message : 'Ошибка InnerTube';
        errs.push({ msg, text: `yt-direct: ${msg}` });
      }
    }

    // 2. Резерв через зеркала Piped
    const mirrors = getMirrorCandidates();
    for (const base of mirrors) {
      try {
        const info = await Shard.Bridge.httpGetJson(`${base}/streams/${encodeURIComponent(remoteId)}`, 16000);
        if (!info || info.error) {
          throw new Error(info?.message || info?.error || 'Пустой ответ');
        }
        const candidates = rankAudioStreams(info.audioStreams);
        if (!candidates.length) {
          throw new Error('Нет аудиопотоков');
        }

        for (const st of candidates) {
          try {
            const blob = await Shard.Bridge.httpDownloadBlob(st.url, st.mimeType || 'audio/mp4', 120000);
            mirrorCooldown.delete(base);
            activeMirror = base;
            return {
              blob,
              meta: {
                title: info.title,
                uploader: info.uploader,
                duration: Number(info.duration) || 0
              },
              mime: blob.type || st.mimeType || 'audio/mp4'
            };
          } catch (dlErr) {
            const msg = dlErr && dlErr.message ? dlErr.message : 'Сбой потока';
            errs.push({ msg, text: `${hostOf(base)} audio: ${msg}` });
          }
        }
        markMirrorFailed(base);
      } catch (err) {
        markMirrorFailed(base);
        const msg = err && err.message ? err.message : 'Ошибка';
        errs.push({ msg, text: `${hostOf(base)}: ${msg}` });
      }
    }

    // 3. Резерв через Invidious
    const invList = orderByHealth(INVIDIOUS_MIRRORS);
    for (const inv of invList) {
      try {
        const info = await Shard.Bridge.httpGetJson(`${inv}/api/v1/videos/${encodeURIComponent(remoteId)}`, 16000);
        const formats = (info?.adaptiveFormats || [])
          .filter((f) => String(f.type || '').startsWith('audio/') && f.url)
          .sort((a, b) => Number(b.bitrate || 0) - Number(a.bitrate || 0));

        const m4a = formats.filter((f) => String(f.type || '').includes('mp4'));
        const ordered = [...m4a, ...formats.filter((f) => !m4a.includes(f))].slice(0, 2);
        if (!ordered.length) {
          throw new Error('Нет аудиоформатов');
        }

        for (const fmt of ordered) {
          const urls = [fmt.url];
          if (fmt.itag) {
            urls.push(`${inv}/latest_version?id=${encodeURIComponent(remoteId)}&itag=${encodeURIComponent(fmt.itag)}&local=true`);
          }
          for (const u of urls) {
            try {
              const mime = String(fmt.type || 'audio/mp4').split(';')[0];
              const blob = await Shard.Bridge.httpDownloadBlob(u, mime, 120000);
              mirrorCooldown.delete(inv);
              return {
                blob,
                meta: {
                  title: info.title,
                  uploader: info.author,
                  duration: Number(info.lengthSeconds) || 0
                },
                mime: blob.type || mime
              };
            } catch (dlErr) {
              const msg = dlErr && dlErr.message ? dlErr.message : 'Сбой потока';
              errs.push({ msg, text: `${hostOf(inv)} audio: ${msg}` });
            }
          }
        }
        markMirrorFailed(inv);
      } catch (err) {
        markMirrorFailed(inv);
        const msg = err && err.message ? err.message : 'Ошибка';
        errs.push({ msg, text: `${hostOf(inv)}: ${msg}` });
      }
    }

    global.__shardLastDlErrors = errs;
    throw new Error(pickBestError(errs));
  }

  function mapSearchItems(items, kind) {
    if (!Array.isArray(items)) return [];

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

      try {
        const downloaded = await downloadRemoteAudio(item.remoteId);
        const id = `yt_${item.remoteId}`;

        const meta = {
          title: item.title || downloaded.meta.title || 'Без названия',
          artist: cleanArtist(item.artist || downloaded.meta.uploader),
          album: item.album || 'Синглы',
          trackNumber: item.trackNumber || 0
        };

        const saved = await Shard.Bridge.saveAudioAsset(id, downloaded.blob, meta);

        Shard.Store.addTracks([{
          id,
          remoteId: item.remoteId,
          title: meta.title,
          artist: meta.artist,
          album: meta.album,
          trackNumber: meta.trackNumber,
          duration: item.duration || downloaded.meta.duration || 0,
          folderPath: saved.folderPath,
          fileName: saved.fileName,
          mime: downloaded.mime,
          size: downloaded.blob.size,
          nativePath: saved.nativePath,
          addedAt: Date.now()
        }]);

        dl.done++;
      } catch (err) {
        console.warn('[Shard.Net] Ошибка загрузки трека:', item.title, err);
        dl.failed++;
        dl.lastError = err && err.message ? err.message : 'Ошибка сети';
      }

      dl.active = null;
      emit();

      if (dl.queue.length > 0 && !dl.paused) {
        await sleep(350);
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
      return custom || activeMirror;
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

    // --- ПОИСК С ПАГИНАЦИЕЙ ---
    async search(query, kind = 'tracks') {
      const q = String(query || '').trim();
      if (!q) return { items: [], nextpage: null, filter: '', mirror: activeMirror };

      const filterMap = {
        tracks: ['music_songs', 'videos'],
        albums: ['music_albums', 'music_playlists'],
        artists: ['music_artists', 'channels']
      };
      const filters = filterMap[kind] || ['music_songs'];

      let res = null;
      let usedFilter = filters[0];

      for (const f of filters) {
        const data = await apiGet(`/search?q=${encodeURIComponent(q)}&filter=${encodeURIComponent(f)}`);
        if (data && Array.isArray(data.items) && data.items.length > 0) {
          res = data;
          usedFilter = f;
          break;
        }
      }

      return {
        items: mapSearchItems(res ? res.items : [], kind),
        nextpage: res && res.nextpage ? res.nextpage : null,
        filter: usedFilter,
        mirror: activeMirror
      };
    },

    async searchNextPage(ctx) {
      if (!ctx || !ctx.nextpage || !ctx.query || !ctx.filter) {
        return { items: [], nextpage: null };
      }
      const base = ctx.mirror || activeMirror;
      const url = `${base}/nextpage/search?nextpage=${encodeURIComponent(ctx.nextpage)}&q=${encodeURIComponent(ctx.query)}&filter=${encodeURIComponent(ctx.filter)}`;
      const data = await Shard.Bridge.httpGetJson(url, 16000);
      if (data && data.error) {
        throw new Error(data.message || data.error);
      }
      return {
        items: mapSearchItems(data ? data.items : [], ctx.kind),
        nextpage: data && data.nextpage ? data.nextpage : null
      };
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
        .filter(Boolean);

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

      if (albumsMap.size === 0 && artistName) {
        try {
          const found = await this.search(artistName, 'albums');
          (found.items || []).forEach((alb) => {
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
