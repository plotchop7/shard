(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});

  function detectEnvironment() {
    const isNative = Boolean(global.ShardNative);
    return {
      mode: isNative ? 'native' : 'test',
      runtime: isNative ? 'android-bridge' : 'web',
      isNative
    };
  }

  const env = detectEnvironment();

  function isLocalAndroidHost() {
    return env.isNative && global.location && global.location.hostname === 'shard.local';
  }

  function decodeBase64Utf8(b64) {
    const binary = atob(String(b64 || ''));
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    if (typeof TextDecoder !== 'undefined') {
      return new TextDecoder('utf-8').decode(bytes);
    }
    return decodeURIComponent(escape(binary));
  }

  function parseFileName(rawName) {
    let base = String(rawName || 'Без названия')
      .replace(/\.[^/.]+$/, '')
      .replace(/_/g, ' ')
      .replace(/^\s*\d{1,3}[\s._-]+(?=[A-Za-zА-Яа-яЁё])/, '')
      .replace(/\[(320|256|192|128|flac|mp3|official.*?)\]/gi, '')
      .replace(/\((official\s*(video|audio|lyric.*?)|audio|hq|hd)\)/gi, '')
      .replace(/\s+/g, ' ')
      .trim();
    if (!base) base = 'Без названия';
    const sepMatch = base.match(/^(.+?)\s[-–—]\s(.+)$/);
    if (sepMatch) {
      return { artist: sepMatch[1].trim(), title: sepMatch[2].trim() };
    }
    return { artist: 'Неизвестный исполнитель', title: base };
  }

  function makeAbortController(timeoutMs, label, externalSignal) {
    if (typeof AbortController === 'undefined') return { ctrl: null, cleanup: () => {} };
    const ctrl = new AbortController();
    const timer = setTimeout(() => {
      try { ctrl.abort(new Error(label || 'Таймаут сети')); } catch (_) { ctrl.abort(); }
    }, timeoutMs);
    let onExtAbort = null;
    if (externalSignal) {
      if (externalSignal.aborted) {
        try { ctrl.abort(new Error('Отменено')); } catch (_) { ctrl.abort(); }
      } else {
        onExtAbort = () => {
          try { ctrl.abort(new Error('Отменено')); } catch (_) { ctrl.abort(); }
        };
        externalSignal.addEventListener('abort', onExtAbort, { once: true });
      }
    }
    return {
      ctrl,
      cleanup() {
        clearTimeout(timer);
        if (externalSignal && onExtAbort) externalSignal.removeEventListener('abort', onExtAbort);
      }
    };
  }

  async function fetchLocalJson(path, timeoutMs = 25000, externalSignal = null) {
    const { ctrl, cleanup } = makeAbortController(timeoutMs, 'Таймаут запроса', externalSignal);
    try {
      const res = await fetch(`${global.location.origin}${path}`, {
        signal: ctrl ? ctrl.signal : undefined
      });
      const data = await res.json().catch(() => null);
      if (!res.ok || !data || data.ok === false) {
        throw new Error((data && data.error) ? data.error : `HTTP ${res.status}`);
      }
      return data;
    } catch (err) {
      if (err && err.name === 'AbortError') {
        throw new Error(externalSignal && externalSignal.aborted ? 'Отменено' : 'Таймаут сети');
      }
      throw err;
    } finally {
      cleanup();
    }
  }

  const Bridge = {
    env,
    isLocalAndroidHost,
    parseFileName,

    cancelNativeDownload() {
      if (global.ShardNative && typeof global.ShardNative.cancelDownload === 'function') {
        try { global.ShardNative.cancelDownload(); } catch (_) {}
      }
    },

    async nativeYtSearch(query, kind, source = 'ytm') {
      if (!isLocalAndroidHost()) return { items: [], nextToken: null };
      return fetchLocalJson(
        `/ytsearch?q=${encodeURIComponent(query)}&kind=${encodeURIComponent(kind)}&source=${encodeURIComponent(source)}`,
        25000
      );
    },

    async nativeYtSearchMore(token) {
      if (!isLocalAndroidHost()) return { items: [], nextToken: null };
      return fetchLocalJson(`/ytsearchmore?token=${encodeURIComponent(token)}`, 25000);
    },

    async nativeYtAlbum(id) {
      if (!isLocalAndroidHost()) return null;
      return fetchLocalJson(`/ytalbum?id=${encodeURIComponent(id)}`, 30000);
    },

    async nativeYtArtist(id, name = '') {
      if (!isLocalAndroidHost()) return null;
      return fetchLocalJson(`/ytartist?id=${encodeURIComponent(id)}&name=${encodeURIComponent(name)}`, 35000);
    },

    async nativeYtDownload(item, externalSignal = null) {
      if (!isLocalAndroidHost()) throw new Error('Скачивание работает в APK');
      const qs = new URLSearchParams({
        id: item.remoteId,
        title: item.title || '',
        artist: item.artist || ''
      });
      return fetchLocalJson(`/ytdownload?${qs.toString()}`, 180000, externalSignal);
    },

    async scanShardFolder() {
      if (!global.ShardNative || typeof global.ShardNative.scanLibrary !== 'function') {
        return { playlists: [], tracks: [] };
      }
      const hasPerm = typeof global.ShardNative.hasPermission === 'function'
        ? Boolean(global.ShardNative.hasPermission())
        : true;

      if (!hasPerm && typeof global.ShardNative.requestPermission === 'function') {
        const granted = await new Promise((resolve) => {
          const prev = global.onShardPermissionResult;
          global.onShardPermissionResult = (ok) => {
            global.onShardPermissionResult = prev;
            resolve(Boolean(ok));
          };
          global.ShardNative.requestPermission();
        });
        if (!granted) {
          throw new Error('Нужно разрешение на доступ к аудиофайлам');
        }
      }

      const raw = await new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('Таймаут сканирования')), 25000);
        const prev = global.onShardLibraryScanned;
        global.onShardLibraryScanned = (b64) => {
          clearTimeout(timer);
          global.onShardLibraryScanned = prev;
          try {
            resolve(JSON.parse(decodeBase64Utf8(b64)));
          } catch (e) {
            reject(e);
          }
        };
        global.ShardNative.scanLibrary();
      });

      const tracks = (Array.isArray(raw.tracks) ? raw.tracks : []).map((it) => {
        const parsed = parseFileName(it.fileName || '');
        const title = (it.title && it.title.trim()) ? it.title.trim() : parsed.title;
        const artist = (it.artist && it.artist.trim()) ? it.artist.trim() : parsed.artist;
        return {
          id: `m_${it.mediaId}`,
          mediaId: Number(it.mediaId) || -1,
          filePath: '',
          title,
          artist,
          playlist: String(it.playlist || ''),
          fileName: it.fileName || `track_${it.mediaId}`,
          size: Number(it.size) || 0,
          duration: Number(it.duration) || 0,
          addedAt: Number(it.addedAt) || 0
        };
      });

      const playlists = Array.isArray(raw.playlists) ? raw.playlists.map(String) : [];
      return { playlists, tracks };
    },

    playNativeTrack(track, startMs, autoplay, shuffle) {
      if (!global.ShardNative || typeof global.ShardNative.playTrack !== 'function') return;
      global.ShardNative.playTrack(
        Number(track.mediaId) || -1,
        String(track.filePath || ''),
        String(track.title || ''),
        String(track.artist || ''),
        Math.max(0, Math.round(startMs || 0)),
        Boolean(autoplay),
        Boolean(shuffle)
      );
    },

    setNativePlaying(play) {
      if (global.ShardNative && typeof global.ShardNative.setPlaying === 'function') {
        global.ShardNative.setPlaying(Boolean(play));
      }
    },

    seekNative(posMs) {
      if (global.ShardNative && typeof global.ShardNative.seekTo === 'function') {
        global.ShardNative.seekTo(Math.max(0, Math.round(posMs || 0)));
      }
    },

    setNativeShuffle(shuffle) {
      if (global.ShardNative && typeof global.ShardNative.setShuffle === 'function') {
        global.ShardNative.setShuffle(Boolean(shuffle));
      }
    },

    stopNative() {
      if (global.ShardNative && typeof global.ShardNative.stopPlayback === 'function') {
        global.ShardNative.stopPlayback();
      }
    }
  };

  Shard.Bridge = Bridge;
})(window);
