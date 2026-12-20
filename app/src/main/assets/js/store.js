(function (global) {
  'use strict';

  const Shard = (global.Shard = global.Shard || {});

  const SCHEMA_VERSION = 2;

  function createEmptyState() {
    return {
      schemaVersion: SCHEMA_VERSION,
      settings: {
        wifiOnly: true,
        customApi: ''
      },
      tracks: {},       // { [id]: trackObj }
      trackOrder: [],   // [id, ...]
      playlists: {},    // { [id]: { id, name, trackIds: [], createdAt } }
      combinations: {}, // { [id]: { id, name, playlistIds: [], createdAt } }
      playback: {
        queue: [],
        originalQueue: [],
        currentIndex: -1,
        currentTrackId: null,
        sourceType: 'all',
        sourceId: null,
        shuffle: false,
        repeat: 'off',
        position: 0
      }
    };
  }

  function makeId(prefix) {
    return `${prefix}_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;
  }

  function shuffleArray(arr) {
    const copy = arr.slice();
    for (let i = copy.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      const tmp = copy[i];
      copy[i] = copy[j];
      copy[j] = tmp;
    }
    return copy;
  }

  function normalizeTrack(t) {
    return {
      ...t,
      title: String(t.title || 'Без названия').trim(),
      artist: String(t.artist || 'Неизвестный исполнитель').trim(),
      album: String(t.album || 'Без альбома').trim(),
      trackNumber: Number.isFinite(Number(t.trackNumber)) ? Number(t.trackNumber) : 0,
      remoteId: t.remoteId || null,
      folderPath: t.folderPath || ''
    };
  }

  let state = createEmptyState();
  const listeners = new Set();
  let saveTimer = null;

  function emit(reason) {
    listeners.forEach((fn) => {
      try {
        fn(state, reason);
      } catch (err) {
        console.error('[Shard.Store] listener error:', err);
      }
    });
  }

  function scheduleSave(immediate) {
    if (saveTimer) {
      clearTimeout(saveTimer);
      saveTimer = null;
    }
    const doSave = () => {
      Shard.Bridge.saveState(state).catch((err) => {
        console.error('[Shard.Store] autosave error:', err);
      });
    };

    if (immediate) {
      doSave();
    } else {
      saveTimer = setTimeout(doSave, 250);
    }
  }

  function sanitizeLoadedState(saved) {
    const base = createEmptyState();
    if (!saved || typeof saved !== 'object') return base;

    const rawTracks = saved.tracks && typeof saved.tracks === 'object' ? saved.tracks : {};
    const tracks = {};
    Object.keys(rawTracks).forEach((id) => {
      if (rawTracks[id]) tracks[id] = normalizeTrack(rawTracks[id]);
    });

    const merged = {
      ...base,
      ...saved,
      schemaVersion: SCHEMA_VERSION,
      settings: {
        ...base.settings,
        ...(saved.settings || {})
      },
      tracks,
      trackOrder: Array.isArray(saved.trackOrder) ? saved.trackOrder : [],
      playlists: saved.playlists && typeof saved.playlists === 'object' ? saved.playlists : {},
      combinations: saved.combinations && typeof saved.combinations === 'object' ? saved.combinations : {},
      playback: {
        ...base.playback,
        ...(saved.playback || {})
      }
    };

    merged.trackOrder = merged.trackOrder.filter((id) => Boolean(merged.tracks[id]));
    merged.playback.queue = (merged.playback.queue || []).filter((id) => Boolean(merged.tracks[id]));
    merged.playback.originalQueue = (merged.playback.originalQueue || []).filter((id) => Boolean(merged.tracks[id]));

    if (merged.playback.currentTrackId && !merged.tracks[merged.playback.currentTrackId]) {
      merged.playback.currentTrackId = null;
      merged.playback.currentIndex = -1;
      merged.playback.position = 0;
    }

    return merged;
  }

  const Store = {
    async init() {
      const saved = await Shard.Bridge.loadState();
      state = sanitizeLoadedState(saved);

      document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'hidden') scheduleSave(true);
      });
      global.addEventListener('pagehide', () => scheduleSave(true));

      emit('init');
      return state;
    },

    getState() {
      return state;
    },

    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },

    resetMemory() {
      state = createEmptyState();
      emit('reset');
    },

    // --- НАСТРОЙКИ ---
    setSetting(key, value) {
      state.settings[key] = value;
      scheduleSave(true);
      emit('settings');
    },

    // --- ТРЕКИ И ИЕРАРХИЯ ---
    hasRemoteTrack(remoteId) {
      if (!remoteId) return false;
      if (state.tracks[`yt_${remoteId}`]) return true;
      return state.trackOrder.some((id) => state.tracks[id]?.remoteId === remoteId);
    },

    addTracks(trackList) {
      let addedCount = 0;
      for (const raw of trackList) {
        if (!raw || !raw.id) continue;
        const t = normalizeTrack(raw);
        const exists = Boolean(state.tracks[t.id]);
        state.tracks[t.id] = {
          ...(state.tracks[t.id] || {}),
          ...t
        };
        if (!exists) {
          state.trackOrder.push(t.id);
          addedCount++;
        }
      }
      scheduleSave();
      emit('tracks');
      return addedCount;
    },

    updateTrackDuration(trackId, duration) {
      const track = state.tracks[trackId];
      if (!track || !Number.isFinite(duration) || duration <= 0) return;
      if (Math.abs((track.duration || 0) - duration) < 0.5) return;

      track.duration = duration;
      scheduleSave();
      emit('track:meta');
    },

    async removeTrack(trackId) {
      const target = state.tracks[trackId];
      if (!target) return;

      delete state.tracks[trackId];
      state.trackOrder = state.trackOrder.filter((id) => id !== trackId);

      Object.values(state.playlists).forEach((pl) => {
        pl.trackIds = pl.trackIds.filter((id) => id !== trackId);
      });

      const pb = state.playback;
      const wasCurrent = pb.currentTrackId === trackId;
      pb.originalQueue = pb.originalQueue.filter((id) => id !== trackId);

      const newQueue = [];
      let newIndex = pb.currentIndex;
      pb.queue.forEach((id, idx) => {
        if (id === trackId) {
          if (idx < pb.currentIndex) newIndex--;
        } else {
          newQueue.push(id);
        }
      });

      pb.queue = newQueue;
      if (wasCurrent || newQueue.length === 0) {
        pb.currentIndex = -1;
        pb.currentTrackId = null;
        pb.position = 0;
      } else {
        pb.currentIndex = Math.max(0, Math.min(newIndex, newQueue.length - 1));
        pb.currentTrackId = newQueue[pb.currentIndex] || null;
      }

      await Shard.Bridge.deleteAudioAsset(target);

      scheduleSave(true);
      emit(wasCurrent ? 'playback:stopped' : 'tracks');
    },

    // Дерево авторов
    getArtistsIndex() {
      const map = new Map();
      for (const id of state.trackOrder) {
        const t = state.tracks[id];
        if (!t) continue;
        const key = t.artist || 'Неизвестный исполнитель';
        if (!map.has(key)) {
          map.set(key, { artist: key, albums: new Set(), trackIds: [] });
        }
        const entry = map.get(key);
        entry.albums.add(t.album || 'Без альбома');
        entry.trackIds.push(id);
      }
      return Array.from(map.values())
        .map((e) => ({
          artist: e.artist,
          albumCount: e.albums.size,
          trackIds: e.trackIds
        }))
        .sort((a, b) => a.artist.localeCompare(b.artist, 'ru'));
    },

    // Дерево альбомов (всех или конкретного автора)
    getAlbumsIndex(filterArtist = null) {
      const map = new Map();
      for (const id of state.trackOrder) {
        const t = state.tracks[id];
        if (!t) continue;
        if (filterArtist && t.artist !== filterArtist) continue;

        const artist = t.artist || 'Неизвестный исполнитель';
        const album = t.album || 'Без альбома';
        const key = `${artist}::${album}`;
        if (!map.has(key)) {
          map.set(key, { key, artist, album, trackIds: [] });
        }
        map.get(key).trackIds.push(id);
      }

      const list = Array.from(map.values());
      list.forEach((alb) => {
        alb.trackIds.sort((aId, bId) => {
          const a = state.tracks[aId];
          const b = state.tracks[bId];
          const na = a.trackNumber || 9999;
          const nb = b.trackNumber || 9999;
          if (na !== nb) return na - nb;
          return a.title.localeCompare(b.title, 'ru');
        });
      });

      return list.sort((a, b) => a.album.localeCompare(b.album, 'ru'));
    },

    // --- ПЛЕЙЛИСТЫ ---
    createPlaylist(name) {
      const clean = String(name || '').trim();
      if (!clean) return null;

      const id = makeId('pl');
      state.playlists[id] = {
        id,
        name: clean,
        trackIds: [],
        createdAt: Date.now()
      };
      scheduleSave();
      emit('playlists');
      return id;
    },

    deletePlaylist(plId) {
      if (!state.playlists[plId]) return;
      delete state.playlists[plId];

      Object.values(state.combinations).forEach((combo) => {
        combo.playlistIds = combo.playlistIds.filter((id) => id !== plId);
      });

      scheduleSave();
      emit('playlists');
    },

    addTrackToPlaylist(plId, trackId) {
      const pl = state.playlists[plId];
      if (!pl || !state.tracks[trackId]) return false;
      if (pl.trackIds.includes(trackId)) return false;

      pl.trackIds.push(trackId);
      scheduleSave();
      emit('playlists');
      return true;
    },

    removeTrackFromPlaylist(plId, trackId) {
      const pl = state.playlists[plId];
      if (!pl) return;
      pl.trackIds = pl.trackIds.filter((id) => id !== trackId);
      scheduleSave();
      emit('playlists');
    },

    // --- КОМБИНАЦИИ ПЛЕЙЛИСТОВ ---
    createCombination(name, playlistIds) {
      const clean = String(name || '').trim();
      const validIds = Array.from(new Set(playlistIds || [])).filter((id) => Boolean(state.playlists[id]));
      if (!clean || validIds.length === 0) return null;

      const id = makeId('cmb');
      state.combinations[id] = {
        id,
        name: clean,
        playlistIds: validIds,
        createdAt: Date.now()
      };
      scheduleSave();
      emit('combos');
      return id;
    },

    deleteCombination(comboId) {
      if (!state.combinations[comboId]) return;
      delete state.combinations[comboId];
      scheduleSave();
      emit('combos');
    },

    getCombinationTrackIds(comboId) {
      const combo = state.combinations[comboId];
      if (!combo) return [];

      const unique = new Set();
      combo.playlistIds.forEach((plId) => {
        const pl = state.playlists[plId];
        if (!pl) return;
        pl.trackIds.forEach((tId) => {
          if (state.tracks[tId]) unique.add(tId);
        });
      });

      return Array.from(unique);
    },

    // --- ОЧЕРЕДЬ И ВОСПРОИЗВЕДЕНИЕ ---
    setQueue(trackIds, startIndex = 0, sourceType = 'all', sourceId = null) {
      const valid = (trackIds || []).filter((id) => Boolean(state.tracks[id]));
      const pb = state.playback;

      pb.sourceType = sourceType;
      pb.sourceId = sourceId;
      pb.originalQueue = valid.slice();
      pb.position = 0;

      if (valid.length === 0) {
        pb.queue = [];
        pb.currentIndex = -1;
        pb.currentTrackId = null;
        scheduleSave();
        emit('queue');
        return null;
      }

      const safeIdx = Math.max(0, Math.min(startIndex, valid.length - 1));
      const chosenId = valid[safeIdx];

      if (pb.shuffle) {
        const rest = valid.filter((_, i) => i !== safeIdx);
        pb.queue = [chosenId, ...shuffleArray(rest)];
        pb.currentIndex = 0;
      } else {
        pb.queue = valid.slice();
        pb.currentIndex = safeIdx;
      }

      pb.currentTrackId = chosenId;
      scheduleSave();
      emit('queue');
      return chosenId;
    },

    enqueueEnd(trackId) {
      if (!state.tracks[trackId]) return;
      const pb = state.playback;
      pb.queue.push(trackId);
      pb.originalQueue.push(trackId);
      scheduleSave();
      emit('queue');
    },

    removeFromQueue(index) {
      const pb = state.playback;
      if (index < 0 || index >= pb.queue.length) return false;

      const removedId = pb.queue[index];
      pb.queue.splice(index, 1);

      const origIdx = pb.originalQueue.indexOf(removedId);
      if (origIdx !== -1) pb.originalQueue.splice(origIdx, 1);

      let stoppedCurrent = false;
      if (index === pb.currentIndex) {
        stoppedCurrent = true;
        if (pb.queue.length === 0) {
          pb.currentIndex = -1;
          pb.currentTrackId = null;
        } else {
          pb.currentIndex = Math.min(index, pb.queue.length - 1);
          pb.currentTrackId = pb.queue[pb.currentIndex];
        }
        pb.position = 0;
      } else if (index < pb.currentIndex) {
        pb.currentIndex--;
      }

      scheduleSave();
      emit('queue');
      return stoppedCurrent;
    },

    clearQueue() {
      const pb = state.playback;
      pb.queue = [];
      pb.originalQueue = [];
      pb.currentIndex = -1;
      pb.currentTrackId = null;
      pb.position = 0;
      scheduleSave();
      emit('playback:stopped');
    },

    setCurrentIndex(index) {
      const pb = state.playback;
      if (index < 0 || index >= pb.queue.length) return null;
      pb.currentIndex = index;
      pb.currentTrackId = pb.queue[index];
      pb.position = 0;
      scheduleSave();
      emit('playback:track');
      return pb.currentTrackId;
    },

    setPosition(seconds) {
      if (!Number.isFinite(seconds) || seconds < 0) return;
      state.playback.position = seconds;
      scheduleSave();
    },

    toggleShuffle() {
      const pb = state.playback;
      pb.shuffle = !pb.shuffle;

      if (pb.queue.length > 1) {
        const curId = pb.currentTrackId;
        if (pb.shuffle) {
          const rest = pb.originalQueue.filter((id) => id !== curId);
          pb.queue = curId ? [curId, ...shuffleArray(rest)] : shuffleArray(pb.originalQueue);
          pb.currentIndex = curId ? 0 : -1;
        } else {
          pb.queue = pb.originalQueue.slice();
          pb.currentIndex = curId ? pb.queue.indexOf(curId) : -1;
        }
      }

      scheduleSave();
      emit('playback:mode');
      return pb.shuffle;
    },

    cycleRepeat() {
      const order = ['off', 'all', 'one'];
      const pb = state.playback;
      const next = order[(order.indexOf(pb.repeat) + 1) % order.length];
      pb.repeat = next;
      scheduleSave();
      emit('playback:mode');
      return next;
    },

    getNextIndex(isManual = false) {
      const pb = state.playback;
      if (pb.queue.length === 0) return -1;
      if (!isManual && pb.repeat === 'one') return pb.currentIndex;
      if (pb.currentIndex + 1 < pb.queue.length) return pb.currentIndex + 1;
      if (pb.repeat === 'all') return 0;
      return -1;
    },

    getPrevIndex() {
      const pb = state.playback;
      if (pb.queue.length === 0) return -1;
      if (pb.currentIndex > 0) return pb.currentIndex - 1;
      if (pb.repeat === 'all') return pb.queue.length - 1;
      return 0;
    },

    getCurrentTrack() {
      const id = state.playback.currentTrackId;
      return id ? state.tracks[id] || null : null;
    }
  };

  Shard.Store = Store;
})(window);
