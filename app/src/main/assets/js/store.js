(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
  const PREFS_KEY = 'shard_prefs_v4';

  function loadPrefs() {
    try { return JSON.parse(localStorage.getItem(PREFS_KEY) || '{}') || {}; } catch (_) { return {}; }
  }

  function savePrefs() {
    try {
      localStorage.setItem(PREFS_KEY, JSON.stringify({
        shuffle: state.playback.shuffle,
        searchSource: state.settings.searchSource,
        playlistSort: state.settings.playlistSort
      }));
    } catch (_) {}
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

  const saved = loadPrefs();
  const validSources = ['ytm', 'yt', 'local'];
  const state = {
    settings: {
      searchSource: validSources.includes(saved.searchSource) ? saved.searchSource : 'ytm',
      playlistSort: saved.playlistSort || 'added_desc'
    },
    tracks: {},
    remoteTracks: {},
    remoteToLocal: {},
    trackOrder: [],
    playlists: [],
    savedRemoteIds: new Set(),
    playback: {
      queue: [],
      originalQueue: [],
      currentIndex: -1,
      currentTrackId: null,
      shuffle: Boolean(saved.shuffle),
      position: 0
    }
  };

  const listeners = new Set();

  function emit(reason) {
    listeners.forEach((fn) => {
      try { fn(state, reason); } catch (err) { console.error('[Shard.Store]', err); }
    });
  }

  const Store = {
    getState() {
      return state;
    },
    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    setSetting(key, value) {
      state.settings[key] = value;
      savePrefs();
      emit('settings');
    },
    getTrack(id) {
      if (!id) return null;
      return state.tracks[id] || state.remoteTracks[id] || null;
    },
    hasRemoteTrack(remoteId) {
      return Boolean(remoteId && state.savedRemoteIds.has(remoteId));
    },
    setLibrary(playlistsNames, tracksList) {
      const nextTracks = {};
      const nextOrder = [];
      const plMap = new Map();

      (playlistsNames || []).forEach((name) => {
        if (name) plMap.set(name, []);
      });

      (tracksList || []).forEach((t) => {
        if (!t || !t.id) return;
        nextTracks[t.id] = t;
        nextOrder.push(t.id);
        if (t.playlist) {
          if (!plMap.has(t.playlist)) plMap.set(t.playlist, []);
          plMap.get(t.playlist).push(t.id);
        }
      });

      state.tracks = nextTracks;
      state.trackOrder = nextOrder;
      state.playlists = Array.from(plMap.entries())
        .map(([name, trackIds]) => ({ name, trackIds }))
        .sort((a, b) => a.name.localeCompare(b.name, 'ru'));

      const pb = state.playback;
      const keep = (id) => Boolean(nextTracks[id] || state.remoteTracks[id]);
      pb.queue = pb.queue.filter(keep);
      pb.originalQueue = pb.originalQueue.filter(keep);
      if (pb.currentTrackId && !keep(pb.currentTrackId)) {
        pb.currentTrackId = null;
        pb.currentIndex = -1;
        pb.position = 0;
      } else if (pb.currentTrackId) {
        pb.currentIndex = pb.queue.indexOf(pb.currentTrackId);
      }

      emit('library');
    },
    addDownloadedTrack(t) {
      if (!t || !t.id) return;
      const clean = { ...t, isRemote: false };
      state.tracks[clean.id] = clean;
      if (!state.trackOrder.includes(clean.id)) {
        state.trackOrder.unshift(clean.id);
      }
      if (clean.remoteId) {
        state.savedRemoteIds.add(clean.remoteId);
        state.remoteToLocal[clean.remoteId] = clean.id;
      }
      emit('library');
    },
    getPlaylist(name) {
      return state.playlists.find((p) => p.name === name) || null;
    },
    setQueue(trackIds, startIndex = 0, forceShuffle = null) {
      const valid = (trackIds || []).filter((id) => Boolean(this.getTrack(id)));
      const pb = state.playback;
      if (typeof forceShuffle === 'boolean' && pb.shuffle !== forceShuffle) {
        pb.shuffle = forceShuffle;
        savePrefs();
        Shard.Bridge.setNativeShuffle(pb.shuffle);
      }
      pb.originalQueue = valid.slice();
      pb.position = 0;
      if (!valid.length) {
        pb.queue = [];
        pb.currentIndex = -1;
        pb.currentTrackId = null;
        emit('queue');
        return null;
      }

      if (pb.shuffle) {
        if (startIndex < 0) {
          pb.queue = shuffleArray(valid);
          pb.currentIndex = 0;
        } else {
          const safeIdx = Math.max(0, Math.min(startIndex, valid.length - 1));
          const chosen = valid[safeIdx];
          const rest = valid.filter((_, i) => i !== safeIdx);
          pb.queue = [chosen, ...shuffleArray(rest)];
          pb.currentIndex = 0;
        }
      } else {
        const safeIdx = Math.max(0, Math.min(startIndex, valid.length - 1));
        pb.queue = valid.slice();
        pb.currentIndex = safeIdx;
      }

      pb.currentTrackId = pb.queue[pb.currentIndex];
      emit('queue');
      return pb.currentTrackId;
    },
    setRemoteQueue(remoteItems, startIndex = 0) {
      const ids = [];
      (remoteItems || []).forEach((it) => {
        if (!it || !it.remoteId) return;
        const localId = state.remoteToLocal[it.remoteId];
        if (localId && state.tracks[localId]) {
          ids.push(localId);
          return;
        }
        const rid = `yt_${it.remoteId}`;
        state.remoteTracks[rid] = {
          id: rid,
          remoteId: it.remoteId,
          mediaId: -1,
          filePath: '',
          isRemote: true,
          title: it.title || 'Без названия',
          artist: it.artist || 'Неизвестный исполнитель',
          duration: Number(it.duration) || 0
        };
        ids.push(rid);
      });
      return this.setQueue(ids, startIndex);
    },
    setCurrentIndex(index) {
      const pb = state.playback;
      if (index < 0 || index >= pb.queue.length) return null;
      pb.currentIndex = index;
      pb.currentTrackId = pb.queue[index];
      pb.position = 0;
      emit('playback:track');
      return pb.currentTrackId;
    },
    setPosition(sec) {
      if (Number.isFinite(sec) && sec >= 0) state.playback.position = sec;
    },
    setShuffle(enabled, fromNative = false) {
      const pb = state.playback;
      const next = Boolean(enabled);
      if (pb.shuffle === next) return next;
      pb.shuffle = next;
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
      savePrefs();
      if (!fromNative) Shard.Bridge.setNativeShuffle(pb.shuffle);
      emit('playback:mode');
      return pb.shuffle;
    },
    toggleShuffle() {
      return this.setShuffle(!state.playback.shuffle, false);
    },
    getNextIndex() {
      const pb = state.playback;
      if (!pb.queue.length) return -1;
      return (pb.currentIndex + 1) % pb.queue.length;
    },
    getPrevIndex() {
      const pb = state.playback;
      if (!pb.queue.length) return -1;
      return pb.currentIndex > 0 ? pb.currentIndex - 1 : pb.queue.length - 1;
    },
    getCurrentTrack() {
      return this.getTrack(state.playback.currentTrackId);
    }
  };

  Shard.Store = Store;
})(window);
