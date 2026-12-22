(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
  const el = new Audio();
  el.preload = 'metadata';
  let currentBlobUrl = null;
  let loadToken = 0;
  let lastSavedPosAt = 0;
  let loadedTrackId = null;
  const listeners = new Set();

  function emit(type, payload) {
    listeners.forEach((fn) => {
      try {
        fn(type, payload);
      } catch (err) {
        console.error('[Shard.Audio] listener error:', err);
      }
    });
  }

  function revokeBlobUrl() {
    if (currentBlobUrl) {
      URL.revokeObjectURL(currentBlobUrl);
      currentBlobUrl = null;
    }
  }

  function updateMediaSessionMeta(track) {
    if (!('mediaSession' in navigator)) return;
    if (!track) {
      navigator.mediaSession.metadata = null;
      return;
    }
    try {
      navigator.mediaSession.metadata = new MediaMetadata({
        title: track.title || 'Без названия',
        artist: track.artist || 'Неизвестен',
        album: track.album || 'shard'
      });
    } catch (_) {}
  }

  function updateMediaSessionPosition() {
    if (!('mediaSession' in navigator) || typeof navigator.mediaSession.setPositionState !== 'function') {
      return;
    }
    if (!Number.isFinite(el.duration) || el.duration <= 0) return;
    try {
      navigator.mediaSession.setPositionState({
        duration: el.duration,
        playbackRate: el.playbackRate || 1,
        position: Math.min(el.currentTime || 0, el.duration)
      });
    } catch (_) {}
  }

  function bindMediaSessionHandlers() {
    if (!('mediaSession' in navigator)) return;
    const ms = navigator.mediaSession;
    const safeBind = (action, handler) => {
      try { ms.setActionHandler(action, handler); } catch (_) {}
    };
    safeBind('play', () => AudioEngine.play());
    safeBind('pause', () => AudioEngine.pause());
    safeBind('previoustrack', () => AudioEngine.prev());
    safeBind('nexttrack', () => AudioEngine.next(true));
    safeBind('seekto', (details) => {
      if (details && Number.isFinite(details.seekTime)) {
        AudioEngine.seek(details.seekTime);
      }
    });
  }

  const AudioEngine = {
    init() {
      bindMediaSessionHandlers();
      global.onShardPauseRequest = () => {
        if (!el.paused) this.pause();
      };

      el.addEventListener('loadedmetadata', () => {
        const track = Shard.Store.getCurrentTrack();
        if (track && Number.isFinite(el.duration) && el.duration > 0) {
          Shard.Store.updateTrackDuration(track.id, el.duration);
        }
        updateMediaSessionPosition();
        emit('time', this.getSnapshot());
      });
      el.addEventListener('timeupdate', () => {
        const now = Date.now();
        if (now - lastSavedPosAt > 3000 && !el.paused) {
          lastSavedPosAt = now;
          Shard.Store.setPosition(el.currentTime);
        }
        emit('time', this.getSnapshot());
      });
      el.addEventListener('play', () => {
        if ('mediaSession' in navigator) navigator.mediaSession.playbackState = 'playing';
        updateMediaSessionPosition();
        emit('state', this.getSnapshot());
      });
      el.addEventListener('pause', () => {
        if ('mediaSession' in navigator) navigator.mediaSession.playbackState = 'paused';
        Shard.Store.setPosition(el.currentTime);
        emit('state', this.getSnapshot());
      });
      el.addEventListener('ended', () => {
        this.next(false);
      });
      el.addEventListener('error', () => {
        emit('error', { message: 'Не удалось воспроизвести аудиофайл' });
      });

      Shard.Store.subscribe((_, reason) => {
        if (reason === 'playback:stopped' || reason === 'reset') {
          this.stop();
        }
      });
    },
    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
    getSnapshot() {
      return {
        isPlaying: !el.paused && !el.ended,
        currentTime: Number.isFinite(el.currentTime) ? el.currentTime : 0,
        duration: Number.isFinite(el.duration) ? el.duration : 0,
        trackId: loadedTrackId
      };
    },
    async loadTrack(trackId, opts = {}) {
      const { autoplay = true, startTime = 0 } = opts;
      const track = Shard.Store.getState().tracks[trackId];
      if (!track) {
        this.stop();
        return;
      }
      const myToken = ++loadToken;
      el.pause();
      revokeBlobUrl();

      const source = await Shard.Bridge.resolveTrackSource(track);
      if (myToken !== loadToken) {
        if (source && source.isBlob) URL.revokeObjectURL(source.url);
        return;
      }
      if (!source || !source.url) {
        loadedTrackId = null;
        emit('error', { message: 'Файл трека не найден в хранилище' });
        return;
      }
      if (source.isBlob) currentBlobUrl = source.url;
      loadedTrackId = track.id;
      el.src = source.url;
      updateMediaSessionMeta(track);

      if (startTime > 0) {
        const applyStart = () => {
          el.removeEventListener('loadedmetadata', applyStart);
          if (myToken === loadToken && Number.isFinite(el.duration)) {
            el.currentTime = Math.min(startTime, Math.max(0, el.duration - 1));
          }
        };
        el.addEventListener('loadedmetadata', applyStart);
      }
      el.load();
      emit('state', this.getSnapshot());
      if (autoplay) {
        await this.play();
      }
    },
    async play() {
      const pb = Shard.Store.getState().playback;
      if (!pb.currentTrackId) return;
      if (loadedTrackId !== pb.currentTrackId || !el.src) {
        await this.loadTrack(pb.currentTrackId, { autoplay: true, startTime: pb.position || 0 });
        return;
      }
      try {
        await el.play();
      } catch (err) {
        console.warn('[Shard.Audio] play blocked:', err);
      }
    },
    pause() {
      el.pause();
    },
    async togglePlay() {
      if (!el.paused) this.pause();
      else await this.play();
    },
    stop() {
      loadToken++;
      el.pause();
      el.removeAttribute('src');
      el.load();
      revokeBlobUrl();
      loadedTrackId = null;
      updateMediaSessionMeta(null);
      if ('mediaSession' in navigator) navigator.mediaSession.playbackState = 'none';
      emit('state', this.getSnapshot());
    },
    seek(seconds) {
      if (!Number.isFinite(el.duration) || el.duration <= 0) return;
      const target = Math.max(0, Math.min(seconds, el.duration));
      el.currentTime = target;
      Shard.Store.setPosition(target);
      updateMediaSessionPosition();
      emit('time', this.getSnapshot());
    },
    seekRatio(ratio) {
      if (!Number.isFinite(el.duration) || el.duration <= 0) return;
      this.seek(ratio * el.duration);
    },
    async next(isManual = true) {
      const nextIdx = Shard.Store.getNextIndex(isManual);
      if (nextIdx === -1) {
        this.pause();
        return;
      }
      const pb = Shard.Store.getState().playback;
      if (!isManual && pb.repeat === 'one' && nextIdx === pb.currentIndex) {
        this.seek(0);
        await this.play();
        return;
      }
      const nextId = Shard.Store.setCurrentIndex(nextIdx);
      if (nextId) {
        await this.loadTrack(nextId, { autoplay: true, startTime: 0 });
      }
    },
    async prev() {
      if (el.currentTime > 3) {
        this.seek(0);
        return;
      }
      const prevIdx = Shard.Store.getPrevIndex();
      if (prevIdx === -1) return;
      const prevId = Shard.Store.setCurrentIndex(prevIdx);
      if (prevId) {
        await this.loadTrack(prevId, { autoplay: true, startTime: 0 });
      }
    }
  };

  Shard.Audio = AudioEngine;
})(window);
