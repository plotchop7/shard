(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});
  const ui = {
    activeTab: 'tracks',
    openPlaylistId: null,
    isSeeking: false,
    tracksMode: 'all',
    libArtist: null,
    libAlbumKey: null,
    searchOpen: false,
    searchTab: 'tracks',
    searchQuery: '',
    searchLoading: false,
    searchLoadingMore: false,
    searchError: '',
    searchResults: [],
    searchNextPage: null,
    searchFilter: '',
    searchMirror: '',
    showMirrorForm: false,
    remoteView: null,
    lastDlRenderSig: ''
  };
  const dom = {};

  function $(id) {
    return document.getElementById(id);
  }

  function escapeHtml(str) {
    return String(str || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function formatTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) return '0:00';
    const total = Math.floor(sec);
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}:${String(s).padStart(2, '0')}`;
  }

  function isEditingInput() {
    const el = document.activeElement;
    if (!el || !dom.view || !dom.view.contains(el)) return false;
    return el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT';
  }

  function showRuntimeMessage(msg) {
    if (dom.dockArtist) {
      dom.dockArtist.textContent = String(msg || '');
    }
  }

  function cacheDom() {
    dom.gate = $('env-gate');
    dom.gateRuntime = $('gate-runtime');
    dom.gateIdb = $('gate-idb');
    dom.gateTracks = $('gate-tracks');
    dom.gateGroups = $('gate-groups');
    dom.btnEnterTest = $('btn-enter-test');
    dom.btnNukeCache = $('btn-nuke-cache');
    dom.shell = $('app-shell');
    dom.envBadge = $('env-badge');
    dom.btnSearch = $('btn-search');
    dom.fileInput = $('file-input');
    dom.navTabs = $('nav-tabs');
    dom.view = $('view-container');
    dom.dlBar = $('dl-bar');
    dom.dlStatus = $('dl-status');
    dom.dlFill = $('dl-progress-fill');
    dom.btnDlToggle = $('btn-dl-toggle');
    dom.btnDlCancel = $('btn-dl-cancel');
    dom.dockTitle = $('dock-title');
    dom.dockArtist = $('dock-artist');
    dom.timeCur = $('time-cur');
    dom.timeDur = $('time-dur');
    dom.seekBar = $('seek-bar');
    dom.btnShuffle = $('btn-shuffle');
    dom.btnPrev = $('btn-prev');
    dom.btnPlay = $('btn-play');
    dom.btnNext = $('btn-next');
    dom.btnRepeat = $('btn-repeat');
  }

  function renderGateInfo() {
    const env = Shard.Bridge.env;
    const st = Shard.Store.getState();
    dom.gateRuntime.textContent = env.runtime.toUpperCase();
    dom.gateIdb.textContent = env.hasIDB ? 'OK' : 'OFF';
    dom.gateTracks.textContent = String(st.trackOrder.length);
    dom.gateGroups.textContent = `${Object.keys(st.playlists).length} / ${Object.keys(st.combinations).length}`;
  }

  function enterPlayer() {
    dom.gate.hidden = true;
    dom.shell.hidden = false;
    dom.envBadge.textContent = Shard.Bridge.env.isNative ? 'APK' : 'TEST';
    renderAll();
  }

  function renderDownloadBar() {
    if (!Shard.Net) return;
    const snap = Shard.Net.getDownloadSnapshot();
    if (!snap.isVisible) {
      dom.dlBar.hidden = true;
      return;
    }
    dom.dlBar.hidden = false;
    if (!snap.running && !snap.waitingWifi && snap.pending === 0 && snap.note) {
      dom.dlStatus.textContent = snap.note;
      dom.dlFill.style.width = '100%';
      dom.btnDlToggle.hidden = true;
      return;
    }
    dom.btnDlToggle.hidden = false;
    const step = Math.min(snap.done + (snap.activeTitle ? 1 : 0), Math.max(snap.total, 1));
    if (snap.waitingWifi) {
      dom.dlStatus.textContent = `Жду Wi-Fi · ${snap.done}/${snap.total}`;
    } else if (snap.paused) {
      dom.dlStatus.textContent = `Пауза · ${snap.done}/${snap.total}`;
    } else {
      dom.dlStatus.textContent = `Загрузка ${step}/${snap.total}${snap.activeTitle ? ' · ' + snap.activeTitle : ''}`;
    }
    const pct = snap.total > 0 ? Math.round((snap.done / snap.total) * 100) : 0;
    dom.dlFill.style.width = `${pct}%`;
    dom.btnDlToggle.textContent = (snap.paused || snap.waitingWifi) ? '▶' : 'II';
  }

  function renderDockMeta() {
    const st = Shard.Store.getState();
    const pb = st.playback;
    const track = Shard.Store.getCurrentTrack();
    const snap = Shard.Audio.getSnapshot();
    if (track) {
      dom.dockTitle.textContent = track.title;
      dom.dockArtist.textContent = track.album && track.album !== 'Без альбома'
        ? `${track.artist} · ${track.album}`
        : track.artist;
    } else {
      dom.dockTitle.textContent = 'Ничего не играет';
      dom.dockArtist.textContent = st.trackOrder.length
        ? 'Выбери трек из списка'
        : 'Нажми поиск сверху, чтобы найти треки или добавить файлы';
    }
    dom.btnPlay.textContent = snap.isPlaying ? 'PAUSE' : 'PLAY';
    dom.btnShuffle.classList.toggle('is-on', pb.shuffle);
    dom.btnRepeat.textContent = `REP:${pb.repeat.toUpperCase()}`;
    dom.btnRepeat.classList.toggle('is-on', pb.repeat !== 'off');
  }

  function renderDockTime(snap) {
    const stTrack = Shard.Store.getCurrentTrack();
    const cur = snap ? snap.currentTime : (Shard.Store.getState().playback.position || 0);
    const dur = (snap && snap.duration > 0) ? snap.duration : (stTrack ? stTrack.duration : 0);
    dom.timeCur.textContent = formatTime(cur);
    dom.timeDur.textContent = formatTime(dur);
    if (!ui.isSeeking) {
      dom.seekBar.value = dur > 0 ? String(Math.round((cur / dur) * 1000)) : '0';
    }
  }

  // --- ВКЛАДКА «ТРЕКИ» ---
  function renderTracksSubtabs() {
    return `
      <div class="subtabs">
        <button class="subtab ${ui.tracksMode === 'all' ? 'is-active' : ''}" data-action="tracks-mode" data-mode="all">Все</button>
        <button class="subtab ${ui.tracksMode === 'artists' ? 'is-active' : ''}" data-action="tracks-mode" data-mode="artists">Авторы</button>
        <button class="subtab ${ui.tracksMode === 'albums' ? 'is-active' : ''}" data-action="tracks-mode" data-mode="albums">Альбомы</button>
      </div>
    `;
  }

  function buildTrackRowHtml(t, idx, st, playAction, extraAttr, showNum) {
    const playlists = Object.values(st.playlists);
    const curId = st.playback.currentTrackId;
    const plOptions = playlists.length
      ? `<option value="">+ ПЛ</option>` + playlists.map((p) =>
          `<option value="${p.id}">${escapeHtml(p.name)}</option>`
        ).join('')
      : '';
    const prefix = showNum && t.trackNumber > 0 ? `${String(t.trackNumber).padStart(2, '0')}. ` : '';
    const subParts = [t.artist];
    if (t.album && t.album !== 'Без альбома') subParts.push(t.album);
    if (t.duration > 0) subParts.push(formatTime(t.duration));
    return `
      <div class="row-item ${t.id === curId ? 'is-playing' : ''}">
        <div class="row-main" data-action="${playAction}" data-index="${idx}" ${extraAttr}>
          <div class="row-title">${prefix}${escapeHtml(t.title)}</div>
          <div class="row-sub">${escapeHtml(subParts.join(' · '))}</div>
        </div>
        <div class="row-tools">
          ${plOptions ? `<select class="select-mini" data-action="add-to-pl" data-id="${t.id}">${plOptions}</select>` : ''}
          <button class="btn btn--sm" data-action="enqueue" data-id="${t.id}">+Q</button>
          <button class="btn btn--sm btn--danger" data-action="del-track" data-id="${t.id}">×</button>
        </div>
      </div>
    `;
  }

  function renderTracksView(st) {
    if (st.trackOrder.length === 0) {
      dom.view.innerHTML = `
        <div class="empty-note">
          База пуста. Открой поиск сверху, чтобы скачать музыку, или импортируй файлы с устройства.
          <div style="margin-top:14px;">
            <button class="btn btn--sm btn--primary" data-action="import-local">+ Локальные файлы</button>
          </div>
        </div>
      `;
      return;
    }

    if (ui.libAlbumKey && typeof Shard.Store.getAlbumsIndex === 'function') {
      const albums = Shard.Store.getAlbumsIndex(ui.libArtist);
      const alb = albums.find((a) => a.key === ui.libAlbumKey);
      if (alb) {
        const listHtml = alb.trackIds.map((id, idx) =>
          buildTrackRowHtml(st.tracks[id], idx, st, 'play-lib-album', `data-key="${encodeURIComponent(alb.key)}"`, true)
        ).join('');
        dom.view.innerHTML = `
          <div class="section-bar">
            <button class="btn btn--sm" data-action="lib-back-album">← Назад</button>
            <span class="section-title">${escapeHtml(alb.album)} · ${escapeHtml(alb.artist)}</span>
            <button class="btn btn--sm btn--primary" data-action="play-lib-album" data-key="${encodeURIComponent(alb.key)}" data-index="0">PLAY</button>
          </div>
          <div class="list">${listHtml}</div>
        `;
        return;
      }
      ui.libAlbumKey = null;
    }

    if (ui.tracksMode === 'artists' && ui.libArtist && typeof Shard.Store.getArtistsIndex === 'function') {
      const albums = Shard.Store.getAlbumsIndex(ui.libArtist);
      const artistEntry = Shard.Store.getArtistsIndex().find((a) => a.artist === ui.libArtist);
      if (artistEntry) {
        const albumsHtml = albums.map((alb) => `
          <div class="row-item">
            <div class="row-main" data-action="lib-open-album" data-key="${encodeURIComponent(alb.key)}">
              <div class="row-title">${escapeHtml(alb.album)}</div>
              <div class="row-sub">Треков: ${alb.trackIds.length}</div>
            </div>
            <div class="row-tools">
              <button class="btn btn--sm" data-action="play-lib-album" data-key="${encodeURIComponent(alb.key)}" data-index="0">PLAY</button>
            </div>
          </div>
        `).join('');
        const tracksHtml = artistEntry.trackIds.map((id, idx) =>
          buildTrackRowHtml(st.tracks[id], idx, st, 'play-lib-artist', `data-artist="${encodeURIComponent(ui.libArtist)}"`, false)
        ).join('');
        dom.view.innerHTML = `
          <div class="section-bar">
            <button class="btn btn--sm" data-action="lib-back-artist">← Авторы</button>
            <span class="section-title">${escapeHtml(ui.libArtist)} (${artistEntry.trackIds.length})</span>
            <button class="btn btn--sm btn--primary" data-action="play-lib-artist" data-artist="${encodeURIComponent(ui.libArtist)}" data-index="0">PLAY</button>
          </div>
          <div class="sub-heading">Альбомы (${albums.length})</div>
          <div class="list">${albumsHtml}</div>
          <div class="sub-heading">Все треки</div>
          <div class="list">${tracksHtml}</div>
        `;
        return;
      }
      ui.libArtist = null;
    }

    const head = renderTracksSubtabs();
    if (ui.tracksMode === 'artists' && typeof Shard.Store.getArtistsIndex === 'function') {
      const artists = Shard.Store.getArtistsIndex();
      const html = artists.map((a) => `
        <div class="row-item">
          <div class="row-main" data-action="lib-open-artist" data-artist="${encodeURIComponent(a.artist)}">
            <div class="row-title">${escapeHtml(a.artist)}</div>
            <div class="row-sub">Альбомов: ${a.albumCount} · Треков: ${a.trackIds.length}</div>
          </div>
          <div class="row-tools">
            <button class="btn btn--sm" data-action="play-lib-artist" data-artist="${encodeURIComponent(a.artist)}" data-index="0">PLAY</button>
          </div>
        </div>
      `).join('');
      dom.view.innerHTML = `${head}<div class="list">${html}</div>`;
      return;
    }

    if (ui.tracksMode === 'albums' && typeof Shard.Store.getAlbumsIndex === 'function') {
      const albums = Shard.Store.getAlbumsIndex();
      const html = albums.map((alb) => `
        <div class="row-item">
          <div class="row-main" data-action="lib-open-album" data-key="${encodeURIComponent(alb.key)}">
            <div class="row-title">${escapeHtml(alb.album)}</div>
            <div class="row-sub">${escapeHtml(alb.artist)} · Треков: ${alb.trackIds.length}</div>
          </div>
          <div class="row-tools">
            <button class="btn btn--sm" data-action="play-lib-album" data-key="${encodeURIComponent(alb.key)}" data-index="0">PLAY</button>
          </div>
        </div>
      `).join('');
      dom.view.innerHTML = `${head}<div class="list">${html}</div>`;
      return;
    }

    const html = st.trackOrder.map((id, idx) =>
      buildTrackRowHtml(st.tracks[id], idx, st, 'play-all', '', false)
    ).join('');
    dom.view.innerHTML = `${head}<div class="list">${html}</div>`;
  }

  // --- ЭКРАН ПОИСКА И ЗАГРУЗКИ ---
  function dlButtonHtml(remoteId, actionAttr) {
    const status = Shard.Net ? Shard.Net.isQueuedOrSaved(remoteId) : null;
    if (status === 'saved') return `<button class="btn btn--sm btn--muted" disabled>✓</button>`;
    if (status === 'queued') return `<button class="btn btn--sm btn--muted" disabled>...</button>`;
    return `<button class="btn btn--sm" ${actionAttr}>↓</button>`;
  }

  function renderRemoteAlbumView() {
    const alb = ui.remoteView.data;
    const notSavedCount = alb.tracks.filter((t) => !Shard.Net.isQueuedOrSaved(t.remoteId)).length;
    const dlAllBtn = notSavedCount > 0
      ? `<button class="btn btn--sm btn--primary" data-action="dl-current-album">Скачать (${notSavedCount})</button>`
      : `<button class="btn btn--sm btn--muted" disabled>В базе</button>`;
    const listHtml = alb.tracks.length
      ? alb.tracks.map((t, idx) => `
          <div class="row-item">
            <div class="row-main">
              <div class="row-title">${String(t.trackNumber || idx + 1).padStart(2, '0')}. ${escapeHtml(t.title)}</div>
              <div class="row-sub">${escapeHtml(t.artist)}${t.duration ? ' · ' + formatTime(t.duration) : ''}</div>
            </div>
            <div class="row-tools">
              ${dlButtonHtml(t.remoteId, `data-action="dl-album-track" data-idx="${idx}"`)}
            </div>
          </div>
        `).join('')
      : `<div class="empty-note">В этом релизе нет доступных треков.</div>`;
    dom.view.innerHTML = `
      <div class="section-bar">
        <button class="btn btn--sm" data-action="remote-back">← Назад</button>
        <span class="section-title">${escapeHtml(alb.title)}</span>
        ${dlAllBtn}
      </div>
      <div class="row-sub">Исполнитель: ${escapeHtml(alb.artist)} · Треков: ${alb.tracks.length}</div>
      <div class="list">${listHtml}</div>
    `;
  }

  function renderRemoteArtistView() {
    const view = ui.remoteView;
    const art = view.data;
    const sel = view.selectedIds;
    const batchControls = view.selectMode
      ? `
        <div class="batch-bar">
          <button class="btn btn--sm" data-action="artist-select-all">Выбрать все</button>
          <button class="btn btn--sm btn--primary" data-action="artist-dl-selected" ${sel.size === 0 ? 'disabled' : ''}>
            Скачать (${sel.size})
          </button>
          <button class="btn btn--sm" data-action="artist-toggle-select">Отмена</button>
        </div>
      `
      : '';
    const albumsHtml = art.albums.length
      ? art.albums.map((alb, idx) => {
          const checked = sel.has(alb.id) ? 'checked' : '';
          return `
            <div class="row-item">
              ${view.selectMode ? `<input class="row-check" type="checkbox" data-action="artist-check-alb" data-id="${escapeHtml(alb.id)}" ${checked}>` : ''}
              <div class="row-main" data-action="open-remote-album" data-source="artist" data-idx="${idx}">
                <div class="row-title">${escapeHtml(alb.title)}</div>
                <div class="row-sub">${alb.count ? `Треков: ${alb.count}` : 'Релиз / Альбом'}</div>
              </div>
              ${view.selectMode ? '' : `
                <div class="row-tools">
                  <button class="btn btn--sm" data-action="dl-remote-album-quick" data-source="artist" data-idx="${idx}">↓</button>
                </div>
              `}
            </div>
          `;
        }).join('')
      : `<div class="row-sub">Альбомы не найдены.</div>`;
    const tracksHtml = art.tracks.length
      ? art.tracks.map((t, idx) => `
          <div class="row-item">
            <div class="row-main">
              <div class="row-title">${escapeHtml(t.title)}</div>
              <div class="row-sub">${t.duration ? formatTime(t.duration) : 'Трек'}</div>
            </div>
            <div class="row-tools">
              ${dlButtonHtml(t.remoteId, `data-action="dl-artist-track" data-idx="${idx}"`)}
            </div>
          </div>
        `).join('')
      : '';
    dom.view.innerHTML = `
      <div class="section-bar">
        <button class="btn btn--sm" data-action="remote-back">← Назад</button>
        <span class="section-title">${escapeHtml(art.name)}</span>
        ${art.albums.length && !view.selectMode ? `<button class="btn btn--sm" data-action="artist-toggle-select">Выбрать релизы</button>` : ''}
      </div>
      ${batchControls}
      <div class="sub-heading">Альбомы и релизы (${art.albums.length})</div>
      <div class="list">${albumsHtml}</div>
      ${tracksHtml ? `<div class="sub-heading">Треки (${art.tracks.length})</div><div class="list">${tracksHtml}</div>` : ''}
    `;
  }

  function renderSearchView(st) {
    if (ui.remoteView) {
      if (ui.remoteView.type === 'album') {
        renderRemoteAlbumView();
        return;
      }
      if (ui.remoteView.type === 'artist') {
        renderRemoteArtistView();
        return;
      }
    }
    const settings = st.settings || {};
    const wifiChecked = settings.wifiOnly !== false ? 'checked' : '';
    const mirrorHost = Shard.Net
      ? Shard.Net.getActiveMirror().replace(/^https?:\/\//, '')
      : 'net.js не загружен';
    const ytLogged = Shard.Bridge.isYtLoggedIn();
    const ytAuthBtn = Shard.Bridge.env.runtime === 'android-bridge'
      ? `<button type="button" class="mirror-pill" data-action="yt-auth" style="${ytLogged ? 'color:#fff;border-color:#fff;' : ''}">${ytLogged ? 'YT: OK ×' : 'Вход YT'}</button>`
      : '';
    const mirrorFormHtml = ui.showMirrorForm
      ? `
        <form class="inline-row" id="form-mirror">
          <input class="input" id="input-mirror" type="url" placeholder="Пусто = прямой NewPipe" value="${escapeHtml(settings.customApi || '')}">
          <button class="btn btn--sm btn--primary" type="submit">OK</button>
        </form>
      `
      : '';

    let bodyHtml = '';
    if (ui.searchLoading) {
      bodyHtml = `<div class="empty-note">Ищу...</div>`;
    } else if (ui.searchError && ui.searchResults.length === 0) {
      bodyHtml = `<div class="empty-note">${escapeHtml(ui.searchError)}</div>`;
    } else if (ui.searchResults.length > 0) {
      const moreBtn = ui.searchNextPage
        ? `<button class="btn" data-action="search-more" ${ui.searchLoadingMore ? 'disabled' : ''}>${ui.searchLoadingMore ? 'Подгружаю...' : `Загрузить ещё (показано ${ui.searchResults.length})`}</button>`
        : '';
      const errNote = ui.searchError ? `<div class="row-sub">${escapeHtml(ui.searchError)}</div>` : '';
      bodyHtml = `<div class="list">` + ui.searchResults.map((item, idx) => {
        if (item.kind === 'track') {
          return `
            <div class="row-item">
              <div class="row-main">
                <div class="row-title">${escapeHtml(item.title)}</div>
                <div class="row-sub">${escapeHtml(item.artist)}${item.duration ? ' · ' + formatTime(item.duration) : ''}</div>
              </div>
              <div class="row-tools">
                ${dlButtonHtml(item.remoteId, `data-action="dl-search-track" data-idx="${idx}"`)}
              </div>
            </div>
          `;
        }
        if (item.kind === 'album') {
          return `
            <div class="row-item">
              <div class="row-main" data-action="open-remote-album" data-source="search" data-idx="${idx}">
                <div class="row-title">${escapeHtml(item.title)}</div>
                <div class="row-sub">${escapeHtml(item.artist)}${item.count ? ' · Треков: ' + item.count : ''}</div>
              </div>
              <div class="row-tools">
                <button class="btn btn--sm" data-action="dl-remote-album-quick" data-source="search" data-idx="${idx}">↓</button>
              </div>
            </div>
          `;
        }
        return `
          <div class="row-item">
            <div class="row-main" data-action="open-remote-artist" data-idx="${idx}">
              <div class="row-title">${escapeHtml(item.name)}</div>
              <div class="row-sub">Исполнитель</div>
            </div>
            <div class="row-tools">
              <button class="btn btn--sm" data-action="open-remote-artist" data-idx="${idx}">→</button>
            </div>
          </div>
        `;
      }).join('') + `</div>${errNote}${moreBtn}`;
    } else if (ui.searchQuery) {
      bodyHtml = `<div class="empty-note">Ничего не найдено.</div>`;
    } else {
      bodyHtml = `
        <div class="empty-note">Введи исполнителя, альбом или трек — всё скачается в офлайн с раскладкой по папкам.</div>
        <div class="local-import-box">
          <span class="local-import-text">Есть свои файлы на устройстве?</span>
          <button class="btn btn--sm" data-action="import-local">+ Локальные файлы</button>
        </div>
      `;
    }

    dom.view.innerHTML = `
      <form class="inline-form" id="form-search">
        <div class="inline-row">
          <input class="input" id="input-search" type="search" placeholder="Исполнитель, альбом или трек..." value="${escapeHtml(ui.searchQuery)}" autocomplete="off">
          <button class="btn btn--primary" type="submit">Найти</button>
        </div>
        <div class="subtabs">
          <button type="button" class="subtab ${ui.searchTab === 'tracks' ? 'is-active' : ''}" data-action="search-tab" data-kind="tracks">Треки</button>
          <button type="button" class="subtab ${ui.searchTab === 'albums' ? 'is-active' : ''}" data-action="search-tab" data-kind="albums">Альбомы</button>
          <button type="button" class="subtab ${ui.searchTab === 'artists' ? 'is-active' : ''}" data-action="search-tab" data-kind="artists">Авторы</button>
        </div>
        <div class="search-meta">
          <label class="check-chip">
            <input type="checkbox" id="chk-wifi-only" ${wifiChecked}>
            <span>Только Wi-Fi</span>
          </label>
          ${ytAuthBtn}
          <button type="button" class="mirror-pill" data-action="toggle-mirror" title="Источник API">API: ${escapeHtml(mirrorHost)}</button>
        </div>
      </form>
      ${mirrorFormHtml}
      ${bodyHtml}
    `;
  }

  // --- ПЛЕЙЛИСТЫ, КОМБО, ОЧЕРЕДЬ ---
  function renderPlaylistsView(st) {
    if (ui.openPlaylistId && st.playlists[ui.openPlaylistId]) {
      const pl = st.playlists[ui.openPlaylistId];
      const curId = st.playback.currentTrackId;
      const validIds = pl.trackIds.filter((id) => Boolean(st.tracks[id]));
      const listHtml = validIds.length
        ? validIds.map((id, idx) => {
            const t = st.tracks[id];
            return `
              <div class="row-item ${id === curId ? 'is-playing' : ''}">
                <div class="row-main" data-action="play-pl" data-pl="${pl.id}" data-index="${idx}">
                  <div class="row-title">${escapeHtml(t.title)}</div>
                  <div class="row-sub">${escapeHtml(t.artist)}</div>
                </div>
                <div class="row-tools">
                  <button class="btn btn--sm btn--danger" data-action="rm-from-pl" data-pl="${pl.id}" data-id="${id}">×</button>
                </div>
              </div>
            `;
          }).join('')
        : `<div class="empty-note">В плейлисте пока пусто. Добавь треки из вкладки «Треки».</div>`;
      dom.view.innerHTML = `
        <div class="section-bar">
          <button class="btn btn--sm" data-action="close-pl">← Назад</button>
          <span class="section-title">${escapeHtml(pl.name)} (${validIds.length})</span>
          <button class="btn btn--sm btn--primary" data-action="play-pl" data-pl="${pl.id}" data-index="0">Играть</button>
        </div>
        <div class="list">${listHtml}</div>
      `;
      return;
    }
    ui.openPlaylistId = null;
    const pls = Object.values(st.playlists);
    const listHtml = pls.length
      ? pls.map((pl) => `
          <div class="row-item">
            <div class="row-main" data-action="open-pl" data-pl="${pl.id}">
              <div class="row-title">${escapeHtml(pl.name)}</div>
              <div class="row-sub">Треков: ${pl.trackIds.length}</div>
            </div>
            <div class="row-tools">
              <button class="btn btn--sm" data-action="play-pl" data-pl="${pl.id}" data-index="0">PLAY</button>
              <button class="btn btn--sm btn--danger" data-action="del-pl" data-pl="${pl.id}">×</button>
            </div>
          </div>
        `).join('')
      : `<div class="empty-note">Плейлистов ещё нет.</div>`;
    dom.view.innerHTML = `
      <form class="inline-form" id="form-new-pl">
        <div class="inline-row">
          <input class="input" id="input-pl-name" type="text" placeholder="Название плейлиста..." maxlength="50">
          <button class="btn btn--primary" type="submit">Создать</button>
        </div>
      </form>
      <div class="list">${listHtml}</div>
    `;
  }

  function renderCombosView(st) {
    const pls = Object.values(st.playlists);
    const combos = Object.values(st.combinations);
    const formHtml = pls.length > 0
      ? `
        <form class="inline-form" id="form-new-combo">
          <div class="inline-row">
            <input class="input" id="input-combo-name" type="text" placeholder="Название комбо..." maxlength="50">
            <button class="btn btn--primary" type="submit">Собрать</button>
          </div>
          <div class="check-grid">
            ${pls.map((p) => `
              <label class="check-chip">
                <input type="checkbox" name="combo-pl" value="${p.id}">
                <span>${escapeHtml(p.name)}</span>
              </label>
            `).join('')}
          </div>
        </form>
      `
      : `<div class="inline-form"><div class="row-sub">Сначала создай хотя бы один плейлист, чтобы собирать комбинации.</div></div>`;
    const listHtml = combos.length
      ? combos.map((c) => {
          const mergedIds = Shard.Store.getCombinationTrackIds(c.id);
          const names = c.playlistIds.map((id) => st.playlists[id]?.name).filter(Boolean).join(' + ');
          return `
            <div class="row-item">
              <div class="row-main" data-action="play-combo" data-combo="${c.id}">
                <div class="row-title">${escapeHtml(c.name)}</div>
                <div class="row-sub">${escapeHtml(names || 'Пусто')} · уник. треков: ${mergedIds.length}</div>
              </div>
              <div class="row-tools">
                <button class="btn btn--sm" data-action="play-combo" data-combo="${c.id}">PLAY</button>
                <button class="btn btn--sm btn--danger" data-action="del-combo" data-combo="${c.id}">×</button>
              </div>
            </div>
          `;
        }).join('')
      : `<div class="empty-note">Комбинаций пока нет.</div>`;
    dom.view.innerHTML = `${formHtml}<div class="list">${listHtml}</div>`;
  }

  function renderQueueView(st) {
    const pb = st.playback;
    if (pb.queue.length === 0) {
      dom.view.innerHTML = `<div class="empty-note">Очередь пуста.</div>`;
      return;
    }
    const listHtml = pb.queue.map((id, idx) => {
      const t = st.tracks[id];
      if (!t) return '';
      const isCur = idx === pb.currentIndex;
      return `
        <div class="row-item ${isCur ? 'is-playing' : ''}">
          <div class="row-main" data-action="jump-queue" data-index="${idx}">
            <div class="row-title">${idx + 1}. ${escapeHtml(t.title)}</div>
            <div class="row-sub">${escapeHtml(t.artist)}</div>
          </div>
          <div class="row-tools">
            <button class="btn btn--sm btn--danger" data-action="rm-queue" data-index="${idx}">×</button>
          </div>
        </div>
      `;
    }).join('');
    dom.view.innerHTML = `
      <div class="section-bar">
        <span class="section-title">Источник: ${pb.sourceType.toUpperCase()} (${pb.queue.length})</span>
        <button class="btn btn--sm btn--danger" data-action="clear-queue">Очистить</button>
      </div>
      <div class="list">${listHtml}</div>
    `;
  }

  function renderActiveTab() {
    const st = Shard.Store.getState();
    dom.btnSearch.classList.toggle('is-active', ui.searchOpen);
    dom.navTabs.querySelectorAll('.tab').forEach((btn) => {
      btn.classList.toggle('is-active', !ui.searchOpen && btn.dataset.tab === ui.activeTab);
    });
    if (ui.searchOpen) {
      renderSearchView(st);
      return;
    }
    if (ui.activeTab === 'tracks') renderTracksView(st);
    else if (ui.activeTab === 'playlists') renderPlaylistsView(st);
    else if (ui.activeTab === 'combos') renderCombosView(st);
    else if (ui.activeTab === 'queue') renderQueueView(st);
  }

  function renderAll() {
    renderActiveTab();
    renderDownloadBar();
    renderDockMeta();
    renderDockTime(Shard.Audio.getSnapshot());
  }

  // --- СЕТЕВЫЕ ДЕЙСТВИЯ ---
  async function runSearch() {
    const q = ui.searchQuery.trim();
    if (!q) {
      ui.searchResults = [];
      ui.searchNextPage = null;
      ui.searchError = '';
      renderActiveTab();
      return;
    }
    ui.remoteView = null;
    ui.searchLoading = true;
    ui.searchLoadingMore = false;
    ui.searchError = '';
    ui.searchNextPage = null;
    renderActiveTab();
    try {
      const res = await Shard.Net.search(q, ui.searchTab);
      ui.searchResults = res.items || [];
      ui.searchNextPage = res.nextpage || null;
      ui.searchFilter = res.filter || '';
      ui.searchMirror = res.mirror || '';
    } catch (err) {
      ui.searchResults = [];
      ui.searchError = err.message || 'Ошибка сети';
    } finally {
      ui.searchLoading = false;
      renderActiveTab();
    }
  }

  async function loadMoreSearch() {
    if (!ui.searchNextPage || ui.searchLoadingMore) return;
    ui.searchLoadingMore = true;
    ui.searchError = '';
    renderActiveTab();
    try {
      const res = await Shard.Net.searchNextPage({
        query: ui.searchQuery.trim(),
        kind: ui.searchTab,
        filter: ui.searchFilter,
        mirror: ui.searchMirror,
        nextpage: ui.searchNextPage
      });
      const seen = new Set(ui.searchResults.map((x) => x.remoteId || x.id));
      (res.items || []).forEach((it) => {
        const key = it.remoteId || it.id;
        if (!seen.has(key)) {
          seen.add(key);
          ui.searchResults.push(it);
        }
      });
      ui.searchNextPage = res.nextpage || null;
    } catch (err) {
      ui.searchError = err.message || 'Не удалось подгрузить ещё';
    } finally {
      ui.searchLoadingMore = false;
      renderActiveTab();
    }
  }

  async function openRemoteAlbum(albMeta, fromArtistView = null) {
    ui.searchLoading = true;
    ui.searchError = '';
    ui.remoteView = null;
    renderActiveTab();
    try {
      const data = await Shard.Net.fetchAlbum(albMeta.id, albMeta.title, albMeta.artist);
      ui.remoteView = { type: 'album', data, fromArtist: fromArtistView };
    } catch (err) {
      ui.remoteView = fromArtistView;
      ui.searchError = err.message || 'Не удалось открыть альбом';
    } finally {
      ui.searchLoading = false;
      renderActiveTab();
    }
  }

  async function openRemoteArtist(artMeta) {
    ui.searchLoading = true;
    ui.searchError = '';
    ui.remoteView = null;
    renderActiveTab();
    try {
      const data = await Shard.Net.fetchArtist(artMeta.id, artMeta.name);
      ui.remoteView = {
        type: 'artist',
        data,
        selectMode: false,
        selectedIds: new Set()
      };
    } catch (err) {
      ui.searchError = err.message || 'Не удалось открыть автора';
    } finally {
      ui.searchLoading = false;
      renderActiveTab();
    }
  }

  // --- КНОПКА «НАЗАД» ANDROID ---
  global.handleAndroidBack = () => {
    if (dom.shell.hidden) return false;
    if (ui.searchOpen) {
      if (ui.remoteView) {
        ui.remoteView = (ui.remoteView.type === 'album' && ui.remoteView.fromArtist)
          ? ui.remoteView.fromArtist
          : null;
        renderActiveTab();
        return true;
      }
      if (ui.showMirrorForm) {
        ui.showMirrorForm = false;
        renderActiveTab();
        return true;
      }
      ui.searchOpen = false;
      renderActiveTab();
      return true;
    }
    if (ui.activeTab === 'tracks') {
      if (ui.libAlbumKey) {
        ui.libAlbumKey = null;
        renderActiveTab();
        return true;
      }
      if (ui.libArtist) {
        ui.libArtist = null;
        renderActiveTab();
        return true;
      }
      return false;
    }
    if (ui.activeTab === 'playlists' && ui.openPlaylistId) {
      ui.openPlaylistId = null;
      renderActiveTab();
      return true;
    }
    ui.activeTab = 'tracks';
    renderActiveTab();
    return true;
  };

  // --- ОБРАБОТЧИКИ СОБЫТИЙ ---
  function bindEvents() {
    global.addEventListener('error', (e) => {
      showRuntimeMessage('ERR: ' + (e.message || 'JS error'));
    });
    global.addEventListener('unhandledrejection', (e) => {
      const r = e.reason;
      showRuntimeMessage('ERR: ' + (r && r.message ? r.message : String(r)));
    });
    global.onShardYtAuthChanged = () => {
      if (!dom.shell.hidden && ui.searchOpen) {
        renderActiveTab();
      }
    };

    dom.btnEnterTest.addEventListener('click', enterPlayer);
    dom.btnNukeCache.addEventListener('click', async () => {
      await Shard.Bridge.nukeAll();
      Shard.Store.resetMemory();
      renderGateInfo();
    });
    dom.btnSearch.addEventListener('click', () => {
      ui.searchOpen = !ui.searchOpen;
      renderActiveTab();
      if (ui.searchOpen && !ui.remoteView) {
        const inp = $('input-search');
        if (inp) inp.focus();
      }
    });
    dom.fileInput.addEventListener('change', async (e) => {
      const files = e.target.files;
      if (!files || !files.length) return;
      const imported = await Shard.Bridge.importBrowserFiles(files);
      Shard.Store.addTracks(imported);
      ui.searchOpen = false;
      ui.activeTab = 'tracks';
      renderActiveTab();
    });
    dom.navTabs.addEventListener('click', (e) => {
      const btn = e.target.closest('.tab');
      if (!btn) return;
      ui.searchOpen = false;
      ui.activeTab = btn.dataset.tab;
      if (ui.activeTab !== 'playlists') ui.openPlaylistId = null;
      renderActiveTab();
    });
    dom.btnDlToggle.addEventListener('click', () => Shard.Net && Shard.Net.togglePause());
    dom.btnDlCancel.addEventListener('click', () => Shard.Net && Shard.Net.cancelDownloads());

    dom.view.addEventListener('click', async (e) => {
      const el = e.target.closest('[data-action]');
      if (!el) return;
      const action = el.dataset.action;
      const st = Shard.Store.getState();

      if (action === 'yt-auth') {
        if (Shard.Bridge.isYtLoggedIn()) Shard.Bridge.logoutYt();
        else Shard.Bridge.openYtLogin();
      } else if (action === 'tracks-mode') {
        ui.tracksMode = el.dataset.mode;
        ui.libArtist = null;
        ui.libAlbumKey = null;
        renderActiveTab();
      } else if (action === 'lib-open-artist') {
        ui.libArtist = decodeURIComponent(el.dataset.artist);
        ui.libAlbumKey = null;
        renderActiveTab();
      } else if (action === 'lib-back-artist') {
        ui.libArtist = null;
        renderActiveTab();
      } else if (action === 'lib-open-album') {
        ui.libAlbumKey = decodeURIComponent(el.dataset.key);
        renderActiveTab();
      } else if (action === 'lib-back-album') {
        ui.libAlbumKey = null;
        renderActiveTab();
      } else if (action === 'play-lib-artist') {
        const artist = decodeURIComponent(el.dataset.artist);
        const entry = Shard.Store.getArtistsIndex().find((a) => a.artist === artist);
        if (!entry) return;
        const id = Shard.Store.setQueue(entry.trackIds, Number(el.dataset.index) || 0, 'artist', artist);
        if (id) await Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'play-lib-album') {
        const key = decodeURIComponent(el.dataset.key);
        const alb = Shard.Store.getAlbumsIndex().find((a) => a.key === key);
        if (!alb) return;
        const id = Shard.Store.setQueue(alb.trackIds, Number(el.dataset.index) || 0, 'album', key);
        if (id) await Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'import-local') {
        if (Shard.Bridge.env.isNative) {
          el.disabled = true;
          el.textContent = 'Сканирую...';
          try {
            const tracks = await Shard.Bridge.scanNativeLibrary();
            if (tracks.length) {
              const added = Shard.Store.addTracks(tracks);
              ui.searchOpen = false;
              ui.activeTab = 'tracks';
              renderActiveTab();
              showRuntimeMessage(`Найдено треков: ${tracks.length} (новых: ${added})`);
            } else {
              showRuntimeMessage('На устройстве не найдено аудиофайлов');
              renderActiveTab();
            }
          } catch (err) {
            showRuntimeMessage(err && err.message ? err.message : 'Ошибка сканирования');
            renderActiveTab();
          }
          return;
        }
        dom.fileInput.value = '';
        dom.fileInput.click();
      } else if (action === 'search-tab') {
        ui.searchTab = el.dataset.kind;
        const inp = $('input-search');
        if (inp) ui.searchQuery = inp.value;
        if (ui.searchQuery.trim()) runSearch();
        else renderActiveTab();
      } else if (action === 'search-more') {
        loadMoreSearch();
      } else if (action === 'toggle-mirror') {
        ui.showMirrorForm = !ui.showMirrorForm;
        renderActiveTab();
      } else if (action === 'dl-search-track') {
        const item = ui.searchResults[Number(el.dataset.idx)];
        if (item) {
          Shard.Net.enqueueTracks([item]);
          renderActiveTab();
        }
      } else if (action === 'open-remote-album') {
        const idx = Number(el.dataset.idx);
        const fromArtist = el.dataset.source === 'artist' ? ui.remoteView : null;
        const list = fromArtist ? fromArtist.data.albums : ui.searchResults;
        if (list[idx]) openRemoteAlbum(list[idx], fromArtist);
      } else if (action === 'dl-remote-album-quick') {
        const idx = Number(el.dataset.idx);
        const list = el.dataset.source === 'artist' ? ui.remoteView.data.albums : ui.searchResults;
        const alb = list[idx];
        if (alb) {
          el.textContent = '...';
          el.disabled = true;
          try {
            await Shard.Net.enqueueAlbumById(alb.id, alb.title, alb.artist);
          } catch (err) {
            ui.searchError = err.message;
          }
          renderActiveTab();
        }
      } else if (action === 'open-remote-artist') {
        const item = ui.searchResults[Number(el.dataset.idx)];
        if (item) openRemoteArtist(item);
      } else if (action === 'remote-back') {
        if (ui.remoteView && ui.remoteView.type === 'album' && ui.remoteView.fromArtist) {
          ui.remoteView = ui.remoteView.fromArtist;
        } else {
          ui.remoteView = null;
        }
        renderActiveTab();
      } else if (action === 'dl-current-album') {
        if (ui.remoteView && ui.remoteView.type === 'album') {
          Shard.Net.enqueueTracks(ui.remoteView.data.tracks);
          renderActiveTab();
        }
      } else if (action === 'dl-album-track') {
        if (ui.remoteView && ui.remoteView.type === 'album') {
          const t = ui.remoteView.data.tracks[Number(el.dataset.idx)];
          if (t) {
            Shard.Net.enqueueTracks([t]);
            renderActiveTab();
          }
        }
      } else if (action === 'dl-artist-track') {
        if (ui.remoteView && ui.remoteView.type === 'artist') {
          const t = ui.remoteView.data.tracks[Number(el.dataset.idx)];
          if (t) {
            Shard.Net.enqueueTracks([t]);
            renderActiveTab();
          }
        }
      } else if (action === 'artist-toggle-select') {
        if (ui.remoteView && ui.remoteView.type === 'artist') {
          ui.remoteView.selectMode = !ui.remoteView.selectMode;
          ui.remoteView.selectedIds.clear();
          renderActiveTab();
        }
      } else if (action === 'artist-select-all') {
        if (ui.remoteView && ui.remoteView.type === 'artist') {
          ui.remoteView.data.albums.forEach((a) => ui.remoteView.selectedIds.add(a.id));
          renderActiveTab();
        }
      } else if (action === 'artist-dl-selected') {
        if (ui.remoteView && ui.remoteView.type === 'artist') {
          const chosen = ui.remoteView.data.albums.filter((a) => ui.remoteView.selectedIds.has(a.id));
          ui.remoteView.selectMode = false;
          ui.remoteView.selectedIds.clear();
          renderActiveTab();
          Shard.Net.enqueueAlbumsBatch(chosen);
        }
      } else if (action === 'play-all') {
        const idx = Number(el.dataset.index);
        const id = Shard.Store.setQueue(st.trackOrder, idx, 'all', null);
        if (id) await Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'enqueue') {
        Shard.Store.enqueueEnd(el.dataset.id);
      } else if (action === 'del-track') {
        await Shard.Store.removeTrack(el.dataset.id);
      } else if (action === 'open-pl') {
        ui.openPlaylistId = el.dataset.pl;
        renderActiveTab();
      } else if (action === 'close-pl') {
        ui.openPlaylistId = null;
        renderActiveTab();
      } else if (action === 'del-pl') {
        Shard.Store.deletePlaylist(el.dataset.pl);
      } else if (action === 'rm-from-pl') {
        Shard.Store.removeTrackFromPlaylist(el.dataset.pl, el.dataset.id);
      } else if (action === 'play-pl') {
        const pl = st.playlists[el.dataset.pl];
        if (!pl || !pl.trackIds.length) return;
        const idx = Number(el.dataset.index) || 0;
        const id = Shard.Store.setQueue(pl.trackIds, idx, 'playlist', pl.id);
        if (id) await Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'play-combo') {
        const ids = Shard.Store.getCombinationTrackIds(el.dataset.combo);
        if (!ids.length) return;
        const id = Shard.Store.setQueue(ids, 0, 'combo', el.dataset.combo);
        if (id) await Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'del-combo') {
        Shard.Store.deleteCombination(el.dataset.combo);
      } else if (action === 'jump-queue') {
        const id = Shard.Store.setCurrentIndex(Number(el.dataset.index));
        if (id) await Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'rm-queue') {
        const affectedCurrent = Shard.Store.removeFromQueue(Number(el.dataset.index));
        if (affectedCurrent) {
          const nextId = Shard.Store.getState().playback.currentTrackId;
          if (nextId) await Shard.Audio.loadTrack(nextId, { autoplay: true });
          else Shard.Audio.stop();
        }
      } else if (action === 'clear-queue') {
        Shard.Store.clearQueue();
      }
    });

    dom.view.addEventListener('change', (e) => {
      if (e.target.id === 'chk-wifi-only') {
        if (typeof Shard.Store.setSetting === 'function') {
          Shard.Store.setSetting('wifiOnly', e.target.checked);
        }
        return;
      }
      if (e.target.dataset.action === 'artist-check-alb' && ui.remoteView?.type === 'artist') {
        const id = e.target.dataset.id;
        if (e.target.checked) ui.remoteView.selectedIds.add(id);
        else ui.remoteView.selectedIds.delete(id);
        renderActiveTab();
        return;
      }
      const sel = e.target.closest('select[data-action="add-to-pl"]');
      if (sel && sel.value) {
        Shard.Store.addTrackToPlaylist(sel.value, sel.dataset.id);
        sel.value = '';
      }
    });

    dom.view.addEventListener('submit', (e) => {
      e.preventDefault();
      if (e.target.id === 'form-search') {
        const inp = $('input-search');
        ui.searchQuery = inp ? inp.value : '';
        runSearch();
      } else if (e.target.id === 'form-mirror') {
        const inp = $('input-mirror');
        if (typeof Shard.Store.setSetting === 'function') {
          Shard.Store.setSetting('customApi', inp ? inp.value.trim() : '');
        }
        ui.showMirrorForm = false;
        renderActiveTab();
      } else if (e.target.id === 'form-new-pl') {
        const input = $('input-pl-name');
        Shard.Store.createPlaylist(input.value);
      } else if (e.target.id === 'form-new-combo') {
        const input = $('input-combo-name');
        const checked = Array.from(e.target.querySelectorAll('input[name="combo-pl"]:checked'))
          .map((box) => box.value);
        Shard.Store.createCombination(input.value, checked);
      }
    });

    dom.btnPlay.addEventListener('click', () => Shard.Audio.togglePlay());
    dom.btnNext.addEventListener('click', () => Shard.Audio.next(true));
    dom.btnPrev.addEventListener('click', () => Shard.Audio.prev());
    dom.btnShuffle.addEventListener('click', () => Shard.Store.toggleShuffle());
    dom.btnRepeat.addEventListener('click', () => Shard.Store.cycleRepeat());

    dom.seekBar.addEventListener('pointerdown', () => { ui.isSeeking = true; });
    dom.seekBar.addEventListener('touchstart', () => { ui.isSeeking = true; }, { passive: true });
    dom.seekBar.addEventListener('input', () => {
      const dur = Shard.Audio.getSnapshot().duration || (Shard.Store.getCurrentTrack()?.duration || 0);
      dom.timeCur.textContent = formatTime((Number(dom.seekBar.value) / 1000) * dur);
    });
    dom.seekBar.addEventListener('change', () => {
      ui.isSeeking = false;
      Shard.Audio.seekRatio(Number(dom.seekBar.value) / 1000);
    });

    Shard.Store.subscribe((_, reason) => {
      if (dom.shell.hidden) return;
      if (reason === 'track:meta') {
        renderDockTime(Shard.Audio.getSnapshot());
        if (!ui.searchOpen && ui.activeTab === 'tracks' && !isEditingInput()) renderActiveTab();
        return;
      }
      if (reason === 'playback:mode') {
        renderDockMeta();
        if (!ui.searchOpen && ui.activeTab === 'queue') renderActiveTab();
        return;
      }
      if (reason === 'settings') {
        renderDownloadBar();
        return;
      }
      if (!isEditingInput()) renderActiveTab();
      renderDockMeta();
    });

    if (Shard.Net) {
      Shard.Net.subscribe((snap) => {
        if (dom.shell.hidden) return;
        renderDownloadBar();
        const sig = `${snap.done}:${snap.failed}:${snap.pending}`;
        if (sig !== ui.lastDlRenderSig) {
          ui.lastDlRenderSig = sig;
          if (ui.searchOpen && !isEditingInput()) {
            const prevScroll = dom.view.scrollTop;
            renderActiveTab();
            dom.view.scrollTop = prevScroll;
          }
        }
      });
    }

    Shard.Audio.subscribe((type, payload) => {
      if (dom.shell.hidden) return;
      if (type === 'time') renderDockTime(payload);
      else if (type === 'state') {
        renderDockMeta();
        renderDockTime(payload);
      } else if (type === 'error' && payload?.message) {
        dom.dockArtist.textContent = payload.message;
      }
    });
  }

  async function boot() {
    cacheDom();
    bindEvents();
    try {
      await Shard.Bridge.init();
      await Shard.Store.init();
    } catch (err) {
      showRuntimeMessage('ERR: ' + (err && err.message ? err.message : String(err)));
    }
    Shard.Audio.init();
    if (Shard.Bridge.env.isNative) {
      enterPlayer();
    } else {
      renderGateInfo();
      dom.gate.hidden = false;
    }
  }

  document.addEventListener('DOMContentLoaded', boot);
})(window);
