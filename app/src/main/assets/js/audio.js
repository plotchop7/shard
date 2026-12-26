(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
  const listeners = new Set();

  const snap = {
    isPlaying: false,
    isLoading: false,
    currentTime: 0,
    duration: 0,
    trackId: null
  };

  function emit(type, payload) {
    listeners.forEach((fn) => {
      try { fn(type, payload); } catch (err) { console.error('[Shard.Audio]', err); }
    });
  }

  const AudioEngine = {
    init() {
      global.onShardNativeState = (playing, posSec, durSec, loading) => {
        snap.isPlaying = Boolean(playing);
        snap.isLoading = Boolean(loading);
        snap.currentTime = Number.isFinite(posSec) ? posSec : 0;
        if (Number.isFinite(durSec) && durSec > 0) snap.duration = durSec;
        Shard.Store.setPosition(snap.currentTime);
        emit('state', { ...snap });
      };
      global.onShardNativeEnded = () => this.next();
      global.onShardNativeNext = () => this.next();
      global.onShardNativePrev = () => this.prev();
      global.onShardNativeShuffle = (enabled) => {
        Shard.Store.setShuffle(Boolean(enabled), true);
      };
      global.onShardNativeErrorB64 = (b64) => {
        snap.isPlaying = false;
        snap.isLoading = false;
        let msg = 'Ошибка воспроизведения';
        try { msg = Shard.Bridge.decodeBase64Utf8(b64); } catch (_) {}
        emit('error', { message: msg });
      };
    },

    subscribe(fn) {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },

    getSnapshot() {
      return { ...snap };
    },

    loadTrack(trackId, opts = {}) {
      const { autoplay = true, startTime = 0 } = opts;
      const st = Shard.Store.getState();
      const track = Shard.Store.getTrack(trackId);
      if (!track) return;

      snap.trackId = track.id;
      snap.currentTime = startTime || 0;
      snap.duration = track.duration || 0;
      snap.isPlaying = Boolean(autoplay) && !track.isRemote;
      snap.isLoading = Boolean(track.isRemote);

      Shard.Bridge.playNativeTrack(track, (startTime || 0) * 1000, autoplay, st.playback.shuffle);
      emit('state', { ...snap });
    },

    play() {
      const pb = Shard.Store.getState().playback;
      if (!pb.currentTrackId) return;
      if (snap.trackId !== pb.currentTrackId) {
        this.loadTrack(pb.currentTrackId, { autoplay: true, startTime: pb.position || 0 });
        return;
      }
      Shard.Bridge.setNativePlaying(true);
    },

    pause() {
      Shard.Bridge.setNativePlaying(false);
    },

    togglePlay() {
      if (snap.isPlaying) this.pause();
      else this.play();
    },

    seek(seconds) {
      if (!Number.isFinite(snap.duration) || snap.duration <= 0) return;
      const target = Math.max(0, Math.min(seconds, snap.duration));
      snap.currentTime = target;
      Shard.Store.setPosition(target);
      Shard.Bridge.seekNative(target * 1000);
      emit('time', { ...snap });
    },

    seekRatio(ratio) {
      if (!Number.isFinite(snap.duration) || snap.duration <= 0) return;
      this.seek(ratio * snap.duration);
    },

    next() {
      const nextIdx = Shard.Store.getNextIndex();
      if (nextIdx === -1) return;
      const nextId = Shard.Store.setCurrentIndex(nextIdx);
      if (nextId) this.loadTrack(nextId, { autoplay: true, startTime: 0 });
    },

    prev() {
      if (snap.currentTime > 3) {
        this.seek(0);
        return;
      }
      const prevIdx = Shard.Store.getPrevIndex();
      if (prevIdx === -1) return;
      const prevId = Shard.Store.setCurrentIndex(prevIdx);
      if (prevId) this.loadTrack(prevId, { autoplay: true, startTime: 0 });
    }
  };

  Shard.Audio = AudioEngine;
})(window);
