(function (global) {
  'use strict';
  const Shard = (global.Shard = global.Shard || {});

  const SORT_OPTIONS = [
    ['added_desc', 'Новые сверху'],
    ['added_asc', 'Старые сверху'],
    ['title_asc', 'Название (А → Я)'],
    ['title_desc', 'Название (Я → А)'],
    ['artist_asc', 'Исполнитель (А → Я)'],
    ['artist_desc', 'Исполнитель (Я → А)'],
    ['dur_asc', 'Короткие → Длинные'],
    ['dur_desc', 'Длинные → Короткие'],
    ['size_desc', 'Размер (больше → меньше)'],
    ['random', 'Вперемешку']
  ];

  const ui = {
    openPlaylist: null,
    plQuery: '',
    plSearchMode: false,
    plRandomSeed: 1,
    isSeeking: false,
    loadingLibrary: false,
    libraryError: '',
    searchOpen: false,
    searchTab: 'tracks',
    searchQuery: '',
    searchMode: false,
    searchLoading: false,
    searchLoadingMore: false,
    searchError: '',
    searchResults: [],
    searchNextPage: null,
    remoteView: null,
    lastDlRenderSig: ''
  };

  const dom = {};
  const $ = (id) => document.getElementById(id);

  function escapeHtml(str) {
    return String(str || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function clip15(name) {
    const s = String(name || '').trim();
    return s.length > 15 ? s.slice(0, 15) + '…' : s;
  }

  function formatTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) return '0:00';
    const total = Math.floor(sec);
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}:${String(s).padStart(2, '0')}`;
  }

  function searchIconSvg(asCross) {
    return asCross
      ? '<path d="m6 6 12 12M18 6 6 18"></path>'
      : '<circle cx="10.8" cy="10.8" r="6.3"></circle><path d="m16 16 4.2 4.2"></path>';
  }

  function isEditingInput() {
    const el = document.activeElement;
    if (!el || !dom.view || !dom.view.contains(el)) return false;
    return el.tagName === 'INPUT' || el.tagName === 'SELECT';
  }

  function cacheDom() {
    dom.btnRefresh = $('btn-refresh');
    dom.btnSearch = $('btn-search');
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
    dom.btnPrev = $('btn-prev');
    dom.btnPlay = $('btn-play');
    dom.btnNext = $('btn-next');
    dom.btnShuffle = $('btn-shuffle');
  }

  function setSeekVisual(ratio) {
    const pct = Math.max(0, Math.min(100, (ratio || 0) * 100));
    dom.seekBar.style.setProperty('--seek-pct', `${pct}%`);
  }

  function renderDownloadBar() {
    const snap = Shard.Net.getDownloadSnapshot();
    if (!snap.isVisible) {
      dom.dlBar.hidden = true;
      return;
    }
    dom.dlBar.hidden = false;
    if (!snap.running && snap.pending === 0 && snap.note) {
      dom.dlStatus.textContent = snap.note;
      dom.dlFill.style.width = '100%';
      dom.btnDlToggle.hidden = true;
      return;
    }
    dom.btnDlToggle.hidden = false;
    const step = Math.min(snap.done + (snap.activeTitle ? 1 : 0), Math.max(snap.total, 1));
    dom.dlStatus.textContent = snap.paused
      ? `Пауза · ${snap.done}/${snap.total}`
      : `Загрузка ${step}/${snap.total}${snap.activeTitle ? ' · ' + snap.activeTitle : ''}`;
    const pct = snap.total > 0 ? Math.round((snap.done / snap.total) * 100) : 0;
    dom.dlFill.style.width = `${pct}%`;
    dom.btnDlToggle.textContent = snap.paused ? '▶' : 'II';
  }

  function renderDockMeta() {
    const st = Shard.Store.getState();
    const track = Shard.Store.getCurrentTrack();
    const snap = Shard.Audio.getSnapshot();
    if (track) {
      dom.dockTitle.textContent = track.title;
      dom.dockArtist.textContent = track.artist;
    } else {
      dom.dockTitle.textContent = 'Ничего не играет';
      dom.dockArtist.textContent = st.trackOrder.length
        ? `Треков в music/shard: ${st.trackOrder.length}`
        : 'Папка music/shard';
    }
    dom.btnPlay.textContent = snap.isPlaying ? 'PAUSE' : 'PLAY';
    dom.btnShuffle.textContent = st.playback.shuffle ? 'ВПЕРЕМЕШКУ' : 'ПО ОЧЕРЕДИ';
    dom.btnShuffle.classList.toggle('is-on', st.playback.shuffle);
  }

  function renderDockTime(snap) {
    const stTrack = Shard.Store.getCurrentTrack();
    const cur = snap ? snap.currentTime : (Shard.Store.getState().playback.position || 0);
    const dur = (snap && snap.duration > 0) ? snap.duration : (stTrack ? stTrack.duration : 0);
    dom.timeCur.textContent = formatTime(cur);
    dom.timeDur.textContent = formatTime(dur);
    if (!ui.isSeeking) {
      const ratio = dur > 0 ? Math.min(1, cur / dur) : 0;
      dom.seekBar.value = String(Math.round(ratio * 1000));
      setSeekVisual(ratio);
    }
  }

  // --- СОРТИРОВКА И ФИЛЬТРАЦИЯ ПЛЕЙЛИСТА ---
  function getSortedPlaylistIds(pl, st) {
    let ids = pl.trackIds.filter((id) => Boolean(st.tracks[id]));
    const q = ui.plQuery.trim().toLowerCase();
    if (q) {
      ids = ids.filter((id) => {
        const t = st.tracks[id];
        return t.title.toLowerCase().includes(q) || t.artist.toLowerCase().includes(q);
      });
    }
    const mode = st.settings.playlistSort || 'added_desc';
    if (mode === 'random') {
      const copy = ids.slice();
      let seed = ui.plRandomSeed;
      for (let i = copy.length - 1; i > 0; i--) {
        seed = (seed * 1664525 + 1013904223) >>> 0;
        const j = seed % (i + 1);
        const tmp = copy[i];
        copy[i] = copy[j];
        copy[j] = tmp;
      }
      return copy;
    }
    return ids.slice().sort((aId, bId) => {
      const a = st.tracks[aId];
      const b = st.tracks[bId];
      switch (mode) {
        case 'added_asc': return (a.addedAt || 0) - (b.addedAt || 0);
        case 'title_asc': return a.title.localeCompare(b.title, 'ru');
        case 'title_desc': return b.title.localeCompare(a.title, 'ru');
        case 'artist_asc': return a.artist.localeCompare(b.artist, 'ru') || a.title.localeCompare(b.title, 'ru');
        case 'artist_desc': return b.artist.localeCompare(a.artist, 'ru') || a.title.localeCompare(b.title, 'ru');
        case 'dur_asc': return (a.duration || 0) - (b.duration || 0);
        case 'dur_desc': return (b.duration || 0) - (a.duration || 0);
        case 'size_desc': return (b.size || 0) - (a.size || 0);
        case 'added_desc':
        default: return (b.addedAt || 0) - (a.addedAt || 0);
      }
    });
  }

  function buildTrackRow(t, idx, curId, action) {
    const sub = [t.artist];
    if (t.duration > 0) sub.push(formatTime(t.duration));
    return `
      <div class="track-row ${t.id === curId ? 'is-playing' : ''}" data-action="${action}" data-index="${idx}">
        <div class="row-main">
          <div class="row-title">${escapeHtml(t.title)}</div>
          <div class="row-sub">${escapeHtml(sub.join(' · '))}</div>
        </div>
      </div>
    `;
  }

  // --- ГЛАВНЫЙ ЭКРАН ---
  function renderHomeView(st) {
    if (ui.loadingLibrary) {
      dom.view.innerHTML = `<div class="empty-note">Сканирую music/shard...</div>`;
      return;
    }
    if (ui.libraryError) {
      dom.view.innerHTML = `
        <div class="empty-note">
          ${escapeHtml(ui.libraryError)}
          <div style="margin-top:14px;">
            <button class="btn btn--primary" data-action="retry-scan">Повторить</button>
          </div>
        </div>
      `;
      return;
    }

    const curId = st.playback.currentTrackId;
    const stripHtml = st.playlists.length
      ? `
        <div class="pl-strip">
          ${st.playlists.map((pl) => `
            <div class="pl-card" data-action="open-pl" data-pl="${encodeURIComponent(pl.name)}">
              <div class="pl-card-title">${escapeHtml(clip15(pl.name))}</div>
              <div class="pl-card-foot">
                <span class="pl-card-count">${pl.trackIds.length} тр.</span>
                <div class="pl-card-btns">
                  <button class="pl-mini-btn" data-action="play-pl-shuffle" data-pl="${encodeURIComponent(pl.name)}" title="Вперемешку">
                    <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                      <polyline points="16 3 21 3 21 8"></polyline>
                      <line x1="4" y1="20" x2="21" y2="3"></line>
                      <polyline points="21 16 21 21 16 21"></polyline>
                      <line x1="15" y1="15" x2="21" y2="21"></line>
                      <line x1="4" y1="4" x2="9" y2="9"></line>
                    </svg>
                  </button>
                  <button class="pl-mini-btn pl-mini-btn--play" data-action="play-pl-order" data-pl="${encodeURIComponent(pl.name)}" title="Играть">
                    <svg width="12" height="12" viewBox="0 0 24 24" fill="currentColor">
                      <polygon points="6 4 20 12 6 20 6 4"></polygon>
                    </svg>
                  </button>
                </div>
              </div>
            </div>
          `).join('')}
        </div>
      `
      : '';

    const listHtml = st.trackOrder.length
      ? `<div class="list">${st.trackOrder.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-all')).join('')}</div>`
      : `<div class="empty-note">В папке <b>music/shard</b> пока пусто.<br>Открой поиск сверху, чтобы скачать треки, или закинь музыку и папки через проводник.</div>`;

    dom.view.innerHTML = `${stripHtml}${listHtml}`;
  }

  // --- ЭКРАН ПЛЕЙЛИСТА (ПАПКИ) ---
  function renderPlaylistView(st) {
    const pl = Shard.Store.getPlaylist(ui.openPlaylist);
    if (!pl) {
      ui.openPlaylist = null;
      renderHomeView(st);
      return;
    }
    const ids = getSortedPlaylistIds(pl, st);
    const curId = st.playback.currentTrackId;
    const sortVal = st.settings.playlistSort || 'added_desc';
    const hasQuery = Boolean(ui.plQuery.trim());
    const asCross = ui.plSearchMode && hasQuery;

    const optionsHtml = SORT_OPTIONS.map(([val, label]) =>
      `<option value="${val}" ${val === sortVal ? 'selected' : ''}>${label}</option>`
    ).join('');

    const listHtml = ids.length
      ? `<div class="list" id="pl-track-list">${ids.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-pl-track')).join('')}</div>`
      : `<div class="empty-note" id="pl-track-list">${hasQuery ? 'Ничего не найдено' : 'В этой папке пока нет треков'}</div>`;

    dom.view.innerHTML = `
      <div class="section-bar">
        <button class="btn btn--sm" data-action="close-pl">←</button>
        <span class="section-title">${escapeHtml(clip15(pl.name))}</span>
        <button class="btn btn--sm btn--primary" data-action="play-pl-current">Играть</button>
      </div>
      <form class="search-row" id="form-pl-search">
        <div class="searchbox">
          <input id="input-pl-search" type="search" placeholder="Поиск в плейлисте..." value="${escapeHtml(ui.plQuery)}" autocomplete="off">
          <button class="search-action ${hasQuery ? 'visible' : ''}" id="btn-pl-search-act" type="button" aria-label="${asCross ? 'Очистить' : 'Найти'}">
            <svg id="icon-pl-search" viewBox="0 0 24 24">${searchIconSvg(asCross)}</svg>
          </button>
        </div>
      </form>
      <div class="sort-row">
        <select class="sort-select" id="select-pl-sort">${optionsHtml}</select>
      </div>
      ${listHtml}
    `;
  }

  function updatePlaylistListOnly() {
    const st = Shard.Store.getState();
    const pl = Shard.Store.getPlaylist(ui.openPlaylist);
    if (!pl) return;
    const container = $('pl-track-list');
    if (!container) return;
    const ids = getSortedPlaylistIds(pl, st);
    const curId = st.playback.currentTrackId;
    if (ids.length) {
      container.className = 'list';
      container.innerHTML = ids.map((id, idx) => buildTrackRow(st.tracks[id], idx, curId, 'play-pl-track')).join('');
    } else {
      container.className = 'empty-note';
      container.textContent = ui.plQuery.trim() ? 'Ничего не найдено' : 'В этой папке пока нет треков';
    }
  }

  function updatePlSearchBtn() {
    const btn = $('btn-pl-search-act');
    const icon = $('icon-pl-search');
    if (!btn || !icon) return;
    const has = Boolean(ui.plQuery.trim());
    btn.classList.toggle('visible', has);
    const asCross = ui.plSearchMode && has;
    icon.innerHTML = searchIconSvg(asCross);
  }

  // --- ЭКРАН ПОИСКА ---
  function dlButtonHtml(remoteId, actionAttr) {
    const status = Shard.Net.isQueuedOrSaved(remoteId);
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
          <div class="track-row">
            <div class="row-main">
              <div class="row-title">${String(t.trackNumber || idx + 1).padStart(2, '0')}. ${escapeHtml(t.title)}</div>
              <div class="row-sub">${escapeHtml(t.artist)}${t.duration ? ' · ' + formatTime(t.duration) : ''}</div>
            </div>
            <div class="row-tools">
              ${dlButtonHtml(t.remoteId, `data-action="dl-album-track" data-idx="${idx}"`)}
            </div>
          </div>
        `).join('')
      : `<div class="empty-note">В этом релизе нет треков.</div>`;
    dom.view.innerHTML = `
      <div class="section-bar">
        <button class="btn btn--sm" data-action="remote-back">←</button>
        <span class="section-title">${escapeHtml(alb.title)}</span>
        ${dlAllBtn}
      </div>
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
          <button class="btn btn--sm" data-action="artist-select-all">Все</button>
          <button class="btn btn--sm btn--primary" data-action="artist-dl-selected" ${sel.size === 0 ? 'disabled' : ''}>Скачать (${sel.size})</button>
          <button class="btn btn--sm" data-action="artist-toggle-select">Отмена</button>
        </div>
      `
      : '';
    const albumsHtml = art.albums.length
      ? art.albums.map((alb, idx) => `
          <div class="track-row">
            ${view.selectMode ? `<input class="row-check" type="checkbox" data-action="artist-check-alb" data-id="${escapeHtml(alb.id)}" ${sel.has(alb.id) ? 'checked' : ''}>` : ''}
            <div class="row-main" data-action="open-remote-album" data-source="artist" data-idx="${idx}">
              <div class="row-title">${escapeHtml(alb.title)}</div>
              <div class="row-sub">${alb.count ? `Треков: ${alb.count}` : 'Релиз'}</div>
            </div>
            ${view.selectMode ? '' : `<div class="row-tools"><button class="btn btn--sm" data-action="dl-remote-album-quick" data-source="artist" data-idx="${idx}">↓</button></div>`}
          </div>
        `).join('')
      : `<div class="row-sub">Альбомы не найдены.</div>`;
    const tracksHtml = art.tracks.length
      ? art.tracks.map((t, idx) => `
          <div class="track-row">
            <div class="row-main">
              <div class="row-title">${escapeHtml(t.title)}</div>
              <div class="row-sub">${t.duration ? formatTime(t.duration) : 'Трек'}</div>
            </div>
            <div class="row-tools">${dlButtonHtml(t.remoteId, `data-action="dl-artist-track" data-idx="${idx}"`)}</div>
          </div>
        `).join('')
      : '';

    dom.view.innerHTML = `
      <div class="section-bar">
        <button class="btn btn--sm" data-action="remote-back">←</button>
        <span class="section-title">${escapeHtml(art.name)}</span>
        ${art.albums.length && !view.selectMode ? `<button class="btn btn--sm" data-action="artist-toggle-select">Выбрать</button>` : ''}
      </div>
      ${batchControls}
      <div class="sub-heading">Альбомы (${art.albums.length})</div>
      <div class="list">${albumsHtml}</div>
      ${tracksHtml ? `<div class="sub-heading">Треки (${art.tracks.length})</div><div class="list">${tracksHtml}</div>` : ''}
    `;
  }

  function renderSearchView(st) {
    if (ui.remoteView) {
      if (ui.remoteView.type === 'album') { renderRemoteAlbumView(); return; }
      if (ui.remoteView.type === 'artist') { renderRemoteArtistView(); return; }
    }
    const isYtm = st.settings.searchSource !== 'yt';
    const hasQuery = Boolean(ui.searchQuery.trim());
    const asCross = ui.searchMode && hasQuery;

    let bodyHtml = '';
    if (ui.searchLoading) {
      bodyHtml = `<div class="empty-note">Ищу...</div>`;
    } else if (ui.searchError && ui.searchResults.length === 0) {
      bodyHtml = `<div class="empty-note">${escapeHtml(ui.searchError)}</div>`;
    } else if (ui.searchResults.length > 0) {
      const moreBtn = ui.searchNextPage
        ? `<button class="btn" data-action="search-more" ${ui.searchLoadingMore ? 'disabled' : ''}>${ui.searchLoadingMore ? 'Подгружаю...' : `Загрузить ещё (${ui.searchResults.length})`}</button>`
        : '';
      bodyHtml = `<div class="list">` + ui.searchResults.map((item, idx) => {
        if (item.kind === 'track') {
          return `
            <div class="track-row">
              <div class="row-main">
                <div class="row-title">${escapeHtml(item.title)}</div>
                <div class="row-sub">${escapeHtml(item.artist)}${item.duration ? ' · ' + formatTime(item.duration) : ''}</div>
              </div>
              <div class="row-tools">${dlButtonHtml(item.remoteId, `data-action="dl-search-track" data-idx="${idx}"`)}</div>
            </div>
          `;
        }
        if (item.kind === 'album') {
          return `
            <div class="track-row">
              <div class="row-main" data-action="open-remote-album" data-source="search" data-idx="${idx}">
                <div class="row-title">${escapeHtml(item.title)}</div>
                <div class="row-sub">${escapeHtml(item.artist)}${item.count ? ' · Треков: ' + item.count : ''}</div>
              </div>
              <div class="row-tools"><button class="btn btn--sm" data-action="dl-remote-album-quick" data-source="search" data-idx="${idx}">↓</button></div>
            </div>
          `;
        }
        return `
          <div class="track-row" data-action="open-remote-artist" data-idx="${idx}">
            <div class="row-main">
              <div class="row-title">${escapeHtml(item.name)}</div>
              <div class="row-sub">Исполнитель</div>
            </div>
            <div class="row-tools"><span class="btn btn--sm">→</span></div>
          </div>
        `;
      }).join('') + `</div>${moreBtn}`;
    } else if (ui.searchQuery && ui.searchMode) {
      bodyHtml = `<div class="empty-note">Ничего не найдено.</div>`;
    } else {
      bodyHtml = `<div class="empty-note">Всё скачивается прямо в корень <b>music/shard</b>.</div>`;
    }

    dom.view.innerHTML = `
      <form class="search-row" id="form-search">
        <div class="searchbox">
          <input id="input-search" type="search" placeholder="${isYtm ? 'Поиск в YouTube Music...' : 'Поиск в YouTube...'}" value="${escapeHtml(ui.searchQuery)}" autocomplete="off">
          <button class="search-action ${hasQuery ? 'visible' : ''}" id="btn-search-act" type="button" aria-label="${asCross ? 'Очистить' : 'Найти'}">
            <svg id="icon-search-act" viewBox="0 0 24 24">${searchIconSvg(asCross)}</svg>
          </button>
        </div>
        <button type="button" class="source-toggle ${isYtm ? 'is-ytm' : ''}" data-action="toggle-source" title="Переключить YouTube Music / YouTube">
          ${isYtm ? 'YTM' : 'YT'}
        </button>
      </form>
      <div class="subtabs">
        <button type="button" class="subtab ${ui.searchTab === 'tracks' ? 'is-active' : ''}" data-action="search-tab" data-kind="tracks">Треки</button>
        <button type="button" class="subtab ${ui.searchTab === 'albums' ? 'is-active' : ''}" data-action="search-tab" data-kind="albums">Альбомы</button>
        <button type="button" class="subtab ${ui.searchTab === 'artists' ? 'is-active' : ''}" data-action="search-tab" data-kind="artists">Авторы</button>
      </div>
      ${bodyHtml}
    `;
  }

  function updateMainSearchBtn() {
    const btn = $('btn-search-act');
    const icon = $('icon-search-act');
    if (!btn || !icon) return;
    const has = Boolean(ui.searchQuery.trim());
    btn.classList.toggle('visible', has);
    const asCross = ui.searchMode && has;
    icon.innerHTML = searchIconSvg(asCross);
  }

  function renderView() {
    const st = Shard.Store.getState();
    dom.btnSearch.classList.toggle('is-active', ui.searchOpen);
    if (ui.searchOpen) { renderSearchView(st); return; }
    if (ui.openPlaylist) { renderPlaylistView(st); return; }
    renderHomeView(st);
  }

  // --- СЕТЕВЫЕ ЗАПРОСЫ И СКАН ---
  async function refreshLibrary() {
    ui.loadingLibrary = true;
    ui.libraryError = '';
    if (!ui.searchOpen) renderView();
    try {
      const data = await Shard.Bridge.scanShardFolder();
      Shard.Store.setLibrary(data.playlists, data.tracks);
    } catch (err) {
      ui.libraryError = err && err.message ? err.message : 'Ошибка чтения папки music/shard';
    } finally {
      ui.loadingLibrary = false;
      renderView();
      renderDockMeta();
    }
  }

  async function runSearch() {
    const q = ui.searchQuery.trim();
    if (!q) return;
    const btn = $('btn-search-act');
    if (btn) {
      btn.classList.add('spinning');
      setTimeout(() => btn.classList.remove('spinning'), 460);
    }
    ui.searchMode = true;
    ui.remoteView = null;
    ui.searchLoading = true;
    ui.searchLoadingMore = false;
    ui.searchError = '';
    ui.searchNextPage = null;
    renderView();
    try {
      const source = Shard.Store.getState().settings.searchSource || 'ytm';
      const res = await Shard.Net.search(q, ui.searchTab, source);
      ui.searchResults = res.items || [];
      ui.searchNextPage = res.nextpage || null;
    } catch (err) {
      ui.searchResults = [];
      ui.searchError = err.message || 'Ошибка сети';
    } finally {
      ui.searchLoading = false;
      renderView();
    }
  }

  async function loadMoreSearch() {
    if (!ui.searchNextPage || ui.searchLoadingMore) return;
    ui.searchLoadingMore = true;
    renderView();
    try {
      const res = await Shard.Net.searchNextPage(ui.searchNextPage);
      const seen = new Set(ui.searchResults.map((x) => x.remoteId || x.id));
      (res.items || []).forEach((it) => {
        const key = it.remoteId || it.id;
        if (!seen.has(key)) { seen.add(key); ui.searchResults.push(it); }
      });
      ui.searchNextPage = res.nextpage || null;
    } catch (err) {
      ui.searchError = err.message || 'Не удалось подгрузить ещё';
    } finally {
      ui.searchLoadingMore = false;
      renderView();
    }
  }

  async function openRemoteAlbum(albMeta, fromArtist = null) {
    ui.searchLoading = true;
    ui.searchError = '';
    ui.remoteView = null;
    renderView();
    try {
      const data = await Shard.Net.fetchAlbum(albMeta.id, albMeta.title, albMeta.artist);
      ui.remoteView = { type: 'album', data, fromArtist };
    } catch (err) {
      ui.remoteView = fromArtist;
      ui.searchError = err.message || 'Не удалось открыть альбом';
    } finally {
      ui.searchLoading = false;
      renderView();
    }
  }

  async function openRemoteArtist(artMeta) {
    ui.searchLoading = true;
    ui.searchError = '';
    ui.remoteView = null;
    renderView();
    try {
      const data = await Shard.Net.fetchArtist(artMeta.id, artMeta.name);
      ui.remoteView = { type: 'artist', data, selectMode: false, selectedIds: new Set() };
    } catch (err) {
      ui.searchError = err.message || 'Не удалось открыть автора';
    } finally {
      ui.searchLoading = false;
      renderView();
    }
  }

  global.handleAndroidBack = () => {
    if (ui.searchOpen) {
      if (ui.remoteView) {
        ui.remoteView = (ui.remoteView.type === 'album' && ui.remoteView.fromArtist)
          ? ui.remoteView.fromArtist : null;
        renderView();
        return true;
      }
      ui.searchOpen = false;
      renderView();
      return true;
    }
    if (ui.openPlaylist) {
      ui.openPlaylist = null;
      ui.plQuery = '';
      ui.plSearchMode = false;
      renderView();
      return true;
    }
    return false;
  };

  // --- СОБЫТИЯ ---
  function bindEvents() {
    dom.btnRefresh.addEventListener('click', refreshLibrary);
    dom.btnSearch.addEventListener('click', () => {
      ui.searchOpen = !ui.searchOpen;
      renderView();
      if (ui.searchOpen && !ui.remoteView) {
        const inp = $('input-search');
        if (inp) inp.focus();
      }
    });
    dom.btnDlToggle.addEventListener('click', () => Shard.Net.togglePause());
    dom.btnDlCancel.addEventListener('click', () => Shard.Net.cancelDownloads());

    dom.view.addEventListener('input', (e) => {
      if (e.target.id === 'input-search') {
        ui.searchQuery = e.target.value;
        if (ui.searchMode) ui.searchMode = false;
        updateMainSearchBtn();
      } else if (e.target.id === 'input-pl-search') {
        ui.plQuery = e.target.value;
        ui.plSearchMode = Boolean(ui.plQuery.trim());
        updatePlSearchBtn();
        updatePlaylistListOnly();
      }
    });

    dom.view.addEventListener('change', (e) => {
      if (e.target.id === 'select-pl-sort') {
        if (e.target.value === 'random') ui.plRandomSeed = Date.now() >>> 0;
        Shard.Store.setSetting('playlistSort', e.target.value);
        updatePlaylistListOnly();
        return;
      }
      if (e.target.dataset.action === 'artist-check-alb' && ui.remoteView?.type === 'artist') {
        const id = e.target.dataset.id;
        if (e.target.checked) ui.remoteView.selectedIds.add(id);
        else ui.remoteView.selectedIds.delete(id);
        renderView();
      }
    });

    dom.view.addEventListener('submit', (e) => {
      e.preventDefault();
      if (e.target.id === 'form-search') {
        const inp = $('input-search');
        if (inp) ui.searchQuery = inp.value;
        runSearch();
      } else if (e.target.id === 'form-pl-search') {
        const inp = $('input-pl-search');
        if (inp) inp.blur();
      }
    });

    dom.view.addEventListener('click', async (e) => {
      if (e.target.closest('#btn-search-act')) {
        const btn = $('btn-search-act');
        const inp = $('input-search');
        if (ui.searchMode) {
          ui.searchMode = false;
          ui.searchQuery = '';
          ui.searchResults = [];
          ui.searchNextPage = null;
          ui.searchError = '';
          if (btn) btn.classList.add('instant');
          renderView();
          const freshInp = $('input-search');
          if (freshInp) freshInp.focus();
        } else {
          if (inp) ui.searchQuery = inp.value;
          runSearch();
        }
        return;
      }

      if (e.target.closest('#btn-pl-search-act')) {
        const inp = $('input-pl-search');
        if (ui.plSearchMode) {
          ui.plSearchMode = false;
          ui.plQuery = '';
          if (inp) { inp.value = ''; inp.focus(); }
          updatePlSearchBtn();
          updatePlaylistListOnly();
        } else if (inp && inp.value.trim()) {
          ui.plSearchMode = true;
          updatePlSearchBtn();
          inp.blur();
        }
        return;
      }

      const el = e.target.closest('[data-action]');
      if (!el) return;
      const action = el.dataset.action;
      const st = Shard.Store.getState();

      if (action === 'retry-scan') {
        refreshLibrary();
      } else if (action === 'play-all') {
        const id = Shard.Store.setQueue(st.trackOrder, Number(el.dataset.index) || 0);
        if (id) Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'play-pl-order' || action === 'play-pl-shuffle') {
        e.stopPropagation();
        const name = decodeURIComponent(el.dataset.pl);
        const pl = Shard.Store.getPlaylist(name);
        if (!pl || !pl.trackIds.length) return;
        const shuffle = action === 'play-pl-shuffle';
        const id = Shard.Store.setQueue(pl.trackIds, shuffle ? -1 : 0, shuffle);
        if (id) Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'open-pl') {
        ui.openPlaylist = decodeURIComponent(el.dataset.pl);
        ui.plQuery = '';
        ui.plSearchMode = false;
        renderView();
      } else if (action === 'close-pl') {
        ui.openPlaylist = null;
        ui.plQuery = '';
        ui.plSearchMode = false;
        renderView();
      } else if (action === 'play-pl-current') {
        const pl = Shard.Store.getPlaylist(ui.openPlaylist);
        if (!pl) return;
        const ids = getSortedPlaylistIds(pl, st);
        const id = Shard.Store.setQueue(ids, 0);
        if (id) Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'play-pl-track') {
        const pl = Shard.Store.getPlaylist(ui.openPlaylist);
        if (!pl) return;
        const ids = getSortedPlaylistIds(pl, st);
        const id = Shard.Store.setQueue(ids, Number(el.dataset.index) || 0);
        if (id) Shard.Audio.loadTrack(id, { autoplay: true });
      } else if (action === 'toggle-source') {
        const next = st.settings.searchSource === 'yt' ? 'ytm' : 'yt';
        Shard.Store.setSetting('searchSource', next);
        if (ui.searchQuery.trim() && ui.searchMode) runSearch();
        else renderView();
      } else if (action === 'search-tab') {
        ui.searchTab = el.dataset.kind;
        if (ui.searchQuery.trim()) runSearch();
        else renderView();
      } else if (action === 'search-more') {
        loadMoreSearch();
      } else if (action === 'dl-search-track') {
        const item = ui.searchResults[Number(el.dataset.idx)];
        if (item) { Shard.Net.enqueueTracks([item]); renderView(); }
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
          try { await Shard.Net.enqueueAlbumById(alb.id, alb.title, alb.artist); } catch (err) { ui.searchError = err.message; }
          renderView();
        }
      } else if (action === 'open-remote-artist') {
        const item = ui.searchResults[Number(el.dataset.idx)];
        if (item) openRemoteArtist(item);
      } else if (action === 'remote-back') {
        ui.remoteView = (ui.remoteView?.type === 'album' && ui.remoteView.fromArtist) ? ui.remoteView.fromArtist : null;
        renderView();
      } else if (action === 'dl-current-album') {
        if (ui.remoteView?.type === 'album') { Shard.Net.enqueueTracks(ui.remoteView.data.tracks); renderView(); }
      } else if (action === 'dl-album-track') {
        const t = ui.remoteView?.data?.tracks?.[Number(el.dataset.idx)];
        if (t) { Shard.Net.enqueueTracks([t]); renderView(); }
      } else if (action === 'dl-artist-track') {
        const t = ui.remoteView?.data?.tracks?.[Number(el.dataset.idx)];
        if (t) { Shard.Net.enqueueTracks([t]); renderView(); }
      } else if (action === 'artist-toggle-select') {
        if (ui.remoteView?.type === 'artist') {
          ui.remoteView.selectMode = !ui.remoteView.selectMode;
          ui.remoteView.selectedIds.clear();
          renderView();
        }
      } else if (action === 'artist-select-all') {
        if (ui.remoteView?.type === 'artist') {
          ui.remoteView.data.albums.forEach((a) => ui.remoteView.selectedIds.add(a.id));
          renderView();
        }
      } else if (action === 'artist-dl-selected') {
        if (ui.remoteView?.type === 'artist') {
          const chosen = ui.remoteView.data.albums.filter((a) => ui.remoteView.selectedIds.has(a.id));
          ui.remoteView.selectMode = false;
          ui.remoteView.selectedIds.clear();
          renderView();
          Shard.Net.enqueueAlbumsBatch(chosen);
        }
      }
    });

    dom.btnPlay.addEventListener('click', () => Shard.Audio.togglePlay());
    dom.btnNext.addEventListener('click', () => Shard.Audio.next());
    dom.btnPrev.addEventListener('click', () => Shard.Audio.prev());
    dom.btnShuffle.addEventListener('click', () => Shard.Store.toggleShuffle());

    dom.seekBar.addEventListener('pointerdown', () => { ui.isSeeking = true; });
    dom.seekBar.addEventListener('touchstart', () => { ui.isSeeking = true; }, { passive: true });
    dom.seekBar.addEventListener('input', () => {
      const ratio = Number(dom.seekBar.value) / 1000;
      setSeekVisual(ratio);
      const dur = Shard.Audio.getSnapshot().duration || (Shard.Store.getCurrentTrack()?.duration || 0);
      dom.timeCur.textContent = formatTime(ratio * dur);
    });
    dom.seekBar.addEventListener('change', () => {
      ui.isSeeking = false;
      Shard.Audio.seekRatio(Number(dom.seekBar.value) / 1000);
    });

    Shard.Store.subscribe((_, reason) => {
      if (reason === 'playback:mode') {
        renderDockMeta();
        return;
      }
      if (reason === 'settings') return;
      renderDockMeta();
      if (!isEditingInput()) {
        const prevScroll = dom.view.scrollTop;
        renderView();
        dom.view.scrollTop = prevScroll;
      }
    });

    Shard.Net.subscribe((snap) => {
      renderDownloadBar();
      const sig = `${snap.done}:${snap.failed}:${snap.pending}`;
      if (sig !== ui.lastDlRenderSig) {
        ui.lastDlRenderSig = sig;
        if (ui.searchOpen && !isEditingInput()) {
          const prevScroll = dom.view.scrollTop;
          renderView();
          dom.view.scrollTop = prevScroll;
        }
      }
    });

    Shard.Audio.subscribe((type, payload) => {
      if (type === 'time') renderDockTime(payload);
      else if (type === 'state') {
        renderDockMeta();
        renderDockTime(payload);
      } else if (type === 'error' && payload?.message) {
        dom.dockArtist.textContent = payload.message;
      }
    });
  }

  function boot() {
    cacheDom();
    bindEvents();
    Shard.Audio.init();
    renderDockMeta();
    renderDockTime(Shard.Audio.getSnapshot());
    refreshLibrary();
  }

  document.addEventListener('DOMContentLoaded', boot);
})(window);
