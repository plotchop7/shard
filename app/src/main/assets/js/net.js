(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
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
    note: '',
    lastError: ''
  };

  function emit() {
    const snap = Net.getDownloadSnapshot();
    listeners.forEach((fn) => {
      try { fn(snap); } catch (err) { console.error('[Shard.Net]', err); }
    });
  }

  function cleanArtist(name) {
    return String(name || 'Неизвестный исполнитель')
      .replace(/\s*-\s*Topic$/i, '')
      .trim() || 'Неизвестный исполнитель';
  }

  function sleep(ms) {
    return new Promise((r) => setTimeout(r, ms));
  }

  async function runWorker() {
    if (dl.running) return;
    dl.running = true;
    dl.note = '';
    dl.lastError = '';
    emit();

    while (dl.queue.length > 0) {
      if (dl.paused) {
        dl.note = 'На паузе';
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
        const saved = await Shard.Bridge.nativeYtDownload(item, activeAbortCtrl ? activeAbortCtrl.signal : null);
        const mediaId = Number(saved.mediaId) || -1;
        const trackRecord = {
          id: mediaId > 0 ? `m_${mediaId}` : `f_${item.remoteId}`,
          remoteId: item.remoteId,
          mediaId,
          filePath: saved.filePath || '',
          title: saved.title || item.title || 'Без названия',
          artist: cleanArtist(saved.artist || item.artist),
          playlist: '',
          fileName: saved.fileName || '',
          size: Number(saved.size) || 0,
          duration: item.duration || Number(saved.duration) || 0,
          addedAt: Date.now()
        };
        Shard.Store.addDownloadedTrack(trackRecord);
        dl.done++;
      } catch (err) {
        const msg = err && err.message ? err.message : 'Ошибка сети';
        if (msg !== 'Отменено' && msg !== 'Загрузка отменена') {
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
      dl.note = failCount > 0
        ? `Ошибок: ${failCount}${doneCount ? `, ок: ${doneCount}` : ''} (${errText})`
        : '';
    }
    emit();
  }

  const Net = {
    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    getDownloadSnapshot() {
      const pending = dl.queue.length + (dl.active ? 1 : 0);
      return {
        isVisible: pending > 0 || dl.running || Boolean(dl.note),
        running: dl.running,
        paused: dl.paused,
        activeTitle: dl.active ? dl.active.title : '',
        done: dl.done,
        total: dl.total,
        pending,
        failed: dl.failed,
        note: dl.note
      };
    },
    isQueuedOrSaved(remoteId) {
      if (!remoteId) return null;
      if (Shard.Store.hasRemoteTrack(remoteId)) return 'saved';
      if (dl.active && dl.active.remoteId === remoteId) return 'queued';
      if (dl.queue.some((x) => x.remoteId === remoteId)) return 'queued';
      return null;
    },
    async search(query, kind = 'tracks', source = 'ytm') {
      const q = String(query || '').trim();
      if (!q) return { items: [], nextpage: null };
      const res = await Shard.Bridge.nativeYtSearch(q, kind, source);
      return {
        items: res.items || [],
        nextpage: res.nextToken || null
      };
    },
    async searchNextPage(token) {
      if (!token) return { items: [], nextpage: null };
      const res = await Shard.Bridge.nativeYtSearchMore(token);
      return {
        items: res.items || [],
        nextpage: res.nextToken || null
      };
    },
    async fetchAlbum(playlistId, fallbackTitle = '', fallbackArtist = '') {
      const data = await Shard.Bridge.nativeYtAlbum(playlistId);
      return {
        id: data.id || playlistId,
        title: data.title || fallbackTitle || 'Альбом',
        artist: cleanArtist(data.artist || fallbackArtist),
        tracks: data.tracks || []
      };
    },
    async fetchArtist(channelId, fallbackName = '') {
      const data = await Shard.Bridge.nativeYtArtist(channelId, fallbackName);
      return {
        id: data.id || channelId,
        name: cleanArtist(data.name || fallbackName),
        albums: data.albums || [],
        tracks: data.tracks || []
      };
    },
    enqueueTracks(items) {
      let added = 0;
      for (const raw of (items || [])) {
        if (!raw || !raw.remoteId) continue;
        if (this.isQueuedOrSaved(raw.remoteId)) continue;
        dl.queue.push({
          remoteId: raw.remoteId,
          title: raw.title || 'Без названия',
          artist: cleanArtist(raw.artist),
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
      return added;
    },
    async enqueueAlbumById(playlistId, fallbackTitle = '', fallbackArtist = '') {
      const alb = await this.fetchAlbum(playlistId, fallbackTitle, fallbackArtist);
      return this.enqueueTracks(alb.tracks);
    },
    async enqueueAlbumsBatch(albums) {
      for (const alb of (albums || [])) {
        try {
          await this.enqueueAlbumById(alb.id, alb.title, alb.artist);
        } catch (_) {}
      }
    },
    togglePause() {
      if (dl.paused) {
        dl.paused = false;
        runWorker();
      } else {
        dl.paused = true;
        emit();
      }
    },
    cancelDownloads() {
      dl.queue = [];
      dl.paused = true;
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
