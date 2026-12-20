(function (global) {
  'use strict';

  const Shard = (global.Shard = global.Shard || {});

  const DB_NAME = 'shard_db';
  const DB_VERSION = 1;
  const STORE_FILES = 'files';
  const STORE_META = 'meta';

  let dbInstance = null;

  function detectEnvironment() {
    const hasCustomNative = Boolean(global.ShardNative);
    const hasCapacitorNative = Boolean(
      global.Capacitor &&
      typeof global.Capacitor.isNativePlatform === 'function' &&
      global.Capacitor.isNativePlatform()
    );
    const hasCordova = Boolean(global.cordova);

    const isNative = hasCustomNative || hasCapacitorNative || hasCordova;
    let runtime = 'acode-web';

    if (hasCustomNative) runtime = 'android-bridge';
    else if (hasCapacitorNative) runtime = 'capacitor-apk';
    else if (hasCordova) runtime = 'cordova-apk';

    return {
      mode: isNative ? 'native' : 'test',
      runtime,
      isNative,
      hasIDB: typeof global.indexedDB !== 'undefined'
    };
  }

  const env = detectEnvironment();

  function openDB() {
    return new Promise((resolve, reject) => {
      if (!env.hasIDB) {
        reject(new Error('IndexedDB недоступна'));
        return;
      }
      if (dbInstance) {
        resolve(dbInstance);
        return;
      }

      const req = global.indexedDB.open(DB_NAME, DB_VERSION);

      req.onupgradeneeded = (e) => {
        const db = e.target.result;
        if (!db.objectStoreNames.contains(STORE_FILES)) {
          db.createObjectStore(STORE_FILES, { keyPath: 'id' });
        }
        if (!db.objectStoreNames.contains(STORE_META)) {
          db.createObjectStore(STORE_META, { keyPath: 'key' });
        }
      };

      req.onsuccess = (e) => {
        dbInstance = e.target.result;
        resolve(dbInstance);
      };

      req.onerror = () => reject(req.error || new Error('Ошибка открытия IDB'));
    });
  }

  function txOp(storeName, mode, action) {
    return openDB().then((db) => new Promise((resolve, reject) => {
      const tx = db.transaction(storeName, mode);
      const store = tx.objectStore(storeName);
      const req = action(store);

      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    }));
  }

  function fnv1aHex(bytes, seedStr) {
    let h1 = 0x811c9dc5;
    let h2 = 0x01000193;

    for (let i = 0; i < bytes.length; i++) {
      h1 ^= bytes[i];
      h1 = Math.imul(h1, 0x01000193);
      h2 ^= bytes[i] ^ (i & 0xff);
      h2 = Math.imul(h2, 0x85ebca6b);
    }
    for (let i = 0; i < seedStr.length; i++) {
      h1 ^= seedStr.charCodeAt(i);
      h1 = Math.imul(h1, 0x01000193);
    }

    const p1 = (h1 >>> 0).toString(16).padStart(8, '0');
    const p2 = (h2 >>> 0).toString(16).padStart(8, '0');
    return `fnv_${p1}${p2}`;
  }

  async function computeFileHash(file) {
    const CHUNK = 64 * 1024;
    const size = file.size || 0;
    const headBlob = file.slice(0, Math.min(CHUNK, size));
    const tailBlob = size > CHUNK ? file.slice(Math.max(CHUNK, size - CHUNK), size) : new Blob([]);

    const [headBuf, tailBuf] = await Promise.all([
      headBlob.arrayBuffer(),
      tailBlob.arrayBuffer()
    ]);

    const merged = new Uint8Array(headBuf.byteLength + tailBuf.byteLength + 16);
    merged.set(new Uint8Array(headBuf), 0);
    merged.set(new Uint8Array(tailBuf), headBuf.byteLength);

    const sizeView = new DataView(merged.buffer, headBuf.byteLength + tailBuf.byteLength, 8);
    sizeView.setFloat64(0, size, true);

    if (global.crypto && global.crypto.subtle) {
      try {
        const digest = await global.crypto.subtle.digest('SHA-256', merged);
        const arr = Array.from(new Uint8Array(digest)).slice(0, 12);
        return 'sha_' + arr.map((b) => b.toString(16).padStart(2, '0')).join('');
      } catch (_) {}
    }

    return fnv1aHex(merged, `${size}:${file.type || ''}`);
  }

  function sanitizePathPart(str) {
    return String(str || 'Unknown')
      .replace(/[\\/:*?"<>|]/g, '_')
      .replace(/\s+/g, ' ')
      .trim()
      .slice(0, 80) || 'Unknown';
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
      return {
        artist: sepMatch[1].trim(),
        title: sepMatch[2].trim()
      };
    }

    return {
      artist: 'Неизвестный исполнитель',
      title: base
    };
  }

  function base64ToBlob(base64, mimeType) {
    const clean = String(base64 || '').replace(/^data:[^;]+;base64,/, '');
    const binary = atob(clean);
    const len = binary.length;
    const bytes = new Uint8Array(len);
    for (let i = 0; i < len; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return new Blob([bytes], { type: mimeType || 'audio/mp4' });
  }

  function blobToBase64(blob) {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onloadend = () => {
        const res = String(reader.result || '');
        const idx = res.indexOf(',');
        resolve(idx !== -1 ? res.slice(idx + 1) : res);
      };
      reader.onerror = () => reject(reader.error);
      reader.readAsDataURL(blob);
    });
  }

  function getCapacitorHttp() {
    if (env.isNative && global.Capacitor && global.Capacitor.Plugins && global.Capacitor.Plugins.CapacitorHttp) {
      return global.Capacitor.Plugins.CapacitorHttp;
    }
    return null;
  }

  function getCapacitorFilesystem() {
    if (env.isNative && global.Capacitor && global.Capacitor.Plugins && global.Capacitor.Plugins.Filesystem) {
      return global.Capacitor.Plugins.Filesystem;
    }
    return null;
  }

  function isLocalAndroidHost() {
    return env.runtime === 'android-bridge' && global.location && global.location.hostname === 'shard.local';
  }

  function toProxyUrl(url, ctMs, rtMs, ua) {
    if (isLocalAndroidHost()) {
      let p = `${global.location.origin}/proxy?url=${encodeURIComponent(url)}`;
      if (ctMs) p += `&ct=${Math.round(ctMs)}`;
      if (rtMs) p += `&rt=${Math.round(rtMs)}`;
      if (ua) p += `&ua=${encodeURIComponent(ua)}`;
      return p;
    }
    return url;
  }

  function makeAbortController(timeoutMs, label) {
    if (typeof AbortController === 'undefined') return { ctrl: null, timer: null };
    const ctrl = new AbortController();
    const timer = setTimeout(() => {
      const reason = new Error(label || 'Таймаут сети');
      try { ctrl.abort(reason); } catch (_) { ctrl.abort(); }
    }, timeoutMs);
    return { ctrl, timer };
  }

  function formatHttpError(status, rawText) {
    let detail = String(rawText || '').trim();
    if (detail) {
      try {
        const j = JSON.parse(detail);
        detail = String(j.message || j.error || detail);
      } catch (_) {}
      detail = detail.replace(/\s+/g, ' ').trim().slice(0, 48);
    }
    return `HTTP ${status}${detail ? ': ' + detail : ''}`;
  }

  const Bridge = {
    env,

    async init() {
      if (env.hasIDB) {
        await openDB();
      }
      return env;
    },

    parseFileName,
    computeFileHash,
    sanitizePathPart,

    isYtLoggedIn() {
      if (global.ShardNative && typeof global.ShardNative.isYtLoggedIn === 'function') {
        try { return Boolean(global.ShardNative.isYtLoggedIn()); } catch (_) {}
      }
      return false;
    },

    openYtLogin() {
      if (global.ShardNative && typeof global.ShardNative.openYtLogin === 'function') {
        global.ShardNative.openYtLogin();
      }
    },

    logoutYt() {
      if (global.ShardNative && typeof global.ShardNative.logoutYt === 'function') {
        global.ShardNative.logoutYt();
      }
    },

    isWifiReady() {
      if (typeof navigator !== 'undefined' && navigator.onLine === false) return false;
      const conn = navigator && (navigator.connection || navigator.mozConnection || navigator.webkitConnection);
      if (conn && typeof conn.type === 'string' && conn.type) {
        return conn.type === 'wifi' || conn.type === 'ethernet';
      }
      return true;
    },

    async fetchDirectYtInfo(videoId) {
      if (!isLocalAndroidHost()) return null;
      const { ctrl, timer } = makeAbortController(32000, 'Таймаут YouTube');
      try {
        const res = await fetch(`${global.location.origin}/ytinfo?id=${encodeURIComponent(videoId)}`, {
          signal: ctrl ? ctrl.signal : undefined
        });
        const data = await res.json().catch(() => null);
        if (!res.ok || !data || !data.ok) {
          throw new Error((data && data.error) ? data.error : `HTTP ${res.status}`);
        }
        return data;
      } catch (err) {
        if (err && err.name === 'AbortError') {
          throw new Error('Таймаут YouTube');
        }
        throw err;
      } finally {
        if (timer) clearTimeout(timer);
      }
    },

    async httpGetJson(url, timeoutMs = 10000) {
      const capHttp = getCapacitorHttp();
      if (capHttp) {
        const res = await capHttp.get({
          url,
          connectTimeout: timeoutMs,
          readTimeout: timeoutMs,
          headers: { Accept: 'application/json' }
        });
        if (res.status < 200 || res.status >= 300) {
          throw new Error(formatHttpError(res.status, typeof res.data === 'string' ? res.data : JSON.stringify(res.data || '')));
        }
        return typeof res.data === 'string' ? JSON.parse(res.data) : res.data;
      }

      const jsTimeout = Math.max(timeoutMs, 16000);
      const { ctrl, timer } = makeAbortController(jsTimeout, 'Таймаут запроса');
      try {
        const res = await fetch(toProxyUrl(url, 4000, 7000, ''), {
          signal: ctrl ? ctrl.signal : undefined,
          headers: { Accept: 'application/json' }
        });
        if (!res.ok) {
          const txt = await res.text().catch(() => '');
          throw new Error(formatHttpError(res.status, txt));
        }
        return await res.json();
      } catch (err) {
        if (err && err.name === 'AbortError') {
          throw new Error('Таймаут запроса');
        }
        throw err;
      } finally {
        if (timer) clearTimeout(timer);
      }
    },

    async httpDownloadBlob(url, fallbackMime = 'audio/mp4', timeoutMs = 120000, ua = '') {
      const capHttp = getCapacitorHttp();
      if (capHttp) {
        const res = await capHttp.get({
          url,
          responseType: 'blob',
          connectTimeout: 15000,
          readTimeout: timeoutMs
        });
        if (res.status < 200 || res.status >= 300) {
          throw new Error(formatHttpError(res.status, ''));
        }
        const mime = (res.headers && (res.headers['content-type'] || res.headers['Content-Type'])) || fallbackMime;
        return base64ToBlob(res.data, mime);
      }

      const { ctrl, timer } = makeAbortController(timeoutMs, 'Таймаут скачивания');
      try {
        const res = await fetch(toProxyUrl(url, 6000, 20000, ua), {
          signal: ctrl ? ctrl.signal : undefined
        });
        if (!res.ok) {
          const txt = await res.text().catch(() => '');
          throw new Error(formatHttpError(res.status, txt));
        }
        const ct = (res.headers.get('content-type') || '').toLowerCase();
        if (ct.includes('text/html') || ct.includes('application/json')) {
          throw new Error('Сервер отдал не аудио');
        }
        const blob = await res.blob();
        if (!blob || blob.size < 1024) {
          throw new Error('Пустой аудиофайл');
        }
        return blob.type ? blob : new Blob([blob], { type: fallbackMime });
      } catch (err) {
        if (err && err.name === 'AbortError') {
          throw new Error('Таймаут скачивания');
        }
        throw err;
      } finally {
        if (timer) clearTimeout(timer);
      }
    },

    async saveState(stateObj) {
      return txOp(STORE_META, 'readwrite', (store) =>
        store.put({ key: 'app_state', value: stateObj, updatedAt: Date.now() })
      );
    },

    async loadState() {
      const rec = await txOp(STORE_META, 'readonly', (store) => store.get('app_state'));
      return rec ? rec.value : null;
    },

    async putFile(id, blob) {
      return txOp(STORE_FILES, 'readwrite', (store) =>
        store.put({
          id,
          blob,
          mime: blob.type || 'audio/mp4',
          size: blob.size || 0,
          addedAt: Date.now()
        })
      );
    },

    async getFile(id) {
      return txOp(STORE_FILES, 'readonly', (store) => store.get(id));
    },

    async deleteFile(id) {
      return txOp(STORE_FILES, 'readwrite', (store) => store.delete(id));
    },

    async saveAudioAsset(id, blob, meta) {
      const artistDir = sanitizePathPart(meta.artist || 'Неизвестный исполнитель');
      const albumDir = sanitizePathPart(meta.album || 'Синглы');
      const numPrefix = meta.trackNumber > 0 ? `${String(meta.trackNumber).padStart(2, '0')} - ` : '';
      const ext = (blob.type || '').includes('webm') ? 'webm' : 'm4a';
      const fileName = `${numPrefix}${sanitizePathPart(meta.title)}.${ext}`;
      const relPath = `Music/Shard/${artistDir}/${albumDir}/${fileName}`;

      const fs = getCapacitorFilesystem();
      if (fs) {
        try {
          const base64 = await blobToBase64(blob);
          const written = await fs.writeFile({
            path: relPath,
            data: base64,
            directory: 'DOCUMENTS',
            recursive: true
          });
          return {
            nativePath: written.uri || relPath,
            folderPath: `${artistDir}/${albumDir}`,
            fileName
          };
        } catch (err) {
          console.warn('[Shard.Bridge] Filesystem fallback to IDB:', err);
        }
      }

      await this.putFile(id, blob);
      return {
        nativePath: null,
        folderPath: `${artistDir}/${albumDir}`,
        fileName
      };
    },

    async deleteAudioAsset(track) {
      if (!track) return;
      if (track.nativePath) {
        const fs = getCapacitorFilesystem();
        if (fs) {
          try {
            await fs.deleteFile({ path: track.nativePath });
          } catch (_) {}
        }
      }
      await this.deleteFile(track.id).catch(() => {});
    },

    async nukeAll() {
      await txOp(STORE_FILES, 'readwrite', (store) => store.clear());
      await txOp(STORE_META, 'readwrite', (store) => store.clear());
    },

    async importBrowserFiles(fileList) {
      const files = Array.from(fileList || []).filter((f) => f && f.size > 0);
      const imported = [];

      for (const file of files) {
        const id = await computeFileHash(file);
        const parsed = parseFileName(file.name);

        await this.putFile(id, file);

        imported.push({
          id,
          remoteId: null,
          title: parsed.title,
          artist: parsed.artist,
          album: 'Локальные',
          trackNumber: 0,
          folderPath: `${sanitizePathPart(parsed.artist)}/Локальные`,
          fileName: file.name,
          mime: file.type || 'audio/mpeg',
          size: file.size,
          duration: 0,
          nativePath: null,
          addedAt: Date.now()
        });
      }

      return imported;
    },

    async scanNativeLibrary() {
      if (global.ShardNative && typeof global.ShardNative.scanAudio === 'function') {
        const raw = global.ShardNative.scanAudio();
        return typeof raw === 'string' ? JSON.parse(raw) : raw;
      }
      return [];
    },

    async resolveTrackSource(track) {
      if (!track) return null;

      if (env.isNative && track.nativePath) {
        if (global.Capacitor && typeof global.Capacitor.convertFileSrc === 'function') {
          return { url: global.Capacitor.convertFileSrc(track.nativePath), isBlob: false };
        }
        return { url: track.nativePath, isBlob: false };
      }

      const rec = await this.getFile(track.id);
      if (!rec || !rec.blob) return null;

      return {
        url: URL.createObjectURL(rec.blob),
        isBlob: true
      };
    }
  };

  Shard.Bridge = Bridge;
})(window);
