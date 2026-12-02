let dashboardData = { startPage: 0, pages: [ { name: "Home", cards: [], hotkeys: [], longHotkeys: [] } ], hotkeys: [], longHotkeys: [], irDevices: [], haDevices: [], harmonyAliases: {}, activities: [], theme: {} };
let currentActivePage = 0;
let editingCard = null;    // index of the card being edited within the current page, or null
let editingHotkey = null;  // { scope, listType, i } of the hotkey being edited, or null
let editingPage = null;    // index of the page being edited in the page dialog, or null (= adding a new one)

/**
 * Turns a display name into a stable, ASCII id — used by activities.js
 * (activities) here, and by devices-page.js's own copy for irDevices/
 * haDevices (a separate page, can't share this one) — kept in sync so both
 * slugify the same way. Diacritics are stripped via Unicode NFD decomposition rather than dropped
 * outright: "Série" -> "e" would silently swallow the accented letter if we
 * matched straight against [^a-z0-9], producing "s_rie" instead of "serie".
 * `normalize('NFD')` splits "é" into "e" + a separate combining accent
 * codepoint (U+0301), which \u0300-\u036f then strips, leaving the plain
 * letter behind.
 */
function slugify(name, fallbackPrefix) {
  const base = name
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '');
  return base || (fallbackPrefix + '_' + Date.now());
}

// Mirrors ActivityRuntime.scan()/activityFrom()'s exact id derivation
// (config/ActivityRuntime.kt) — deliberately NOT slugify() above, which
// strips accents via NFD and trims underscores; the Kotlin side does
// neither, so reusing it here would produce an id that doesn't actually
// match what ActivityRuntime tracks at runtime.
function trackedActivityFallbackId(name) {
  return String(name).toLowerCase().replace(/[^a-z0-9]+/g, '_');
}

/**
 * Every Activity that can end up in ActivityRuntime.activeByRoom, mirroring
 * ActivityRuntime.scan() in Kotlin: composed AppConfig.activities, PLUS
 * every "track": true scene_grid tile and every track:true hotkey (global
 * or per-page) — which is where a Harmony Activity lives (a tile with
 * "activityId"+"hub", tracked the same way as any other trackable tile).
 * Used to populate the "Hide unless this Activity" picker — listing only
 * dashboardData.activities there left out every Harmony one, since those
 * are scene_grid tiles/hotkeys, not entries in that array.
 */
function collectTrackableActivities() {
  const seen = new Set();
  const options = [];
  function add(id, label) {
    if (!id || seen.has(id)) return;
    seen.add(id);
    options.push({ id, label });
  }

  (dashboardData.activities || []).forEach(a => add(a.id, `${a.name} (${a.room})`));

  function addFromScene(scene) {
    if (scene.track !== true || !scene.room) return;
    const name = scene.name || scene.entity_id || 'Activity';
    const id = scene.entity_id || scene.activityId || trackedActivityFallbackId(name);
    add(id, `${name} (${scene.room})${scene.activityId ? ' · Harmony' : ''}`);
  }
  function addFromHotkey(hk) {
    if (!hk.track || !hk.room) return;
    const name = hk.harmonyActivity || hk.page || hk.key;
    const id = hk.entityId || hk.harmonyActivity || trackedActivityFallbackId(name);
    add(id, `${name} (${hk.room})${hk.harmonyActivity ? ' · Harmony' : ''}`);
  }

  (dashboardData.hotkeys || []).forEach(addFromHotkey);
  (dashboardData.longHotkeys || []).forEach(addFromHotkey);
  (dashboardData.pages || []).forEach(page => {
    (page.cards || []).forEach(card => {
      if (card.type !== 'scene_grid') return;
      ((card.options && card.options.scenes) || []).forEach(addFromScene);
    });
    (page.hotkeys || []).forEach(addFromHotkey);
    (page.longHotkeys || []).forEach(addFromHotkey);
  });

  return options;
}

function resetAll() {
  dashboardData = { startPage: 0, pages: [ { name: "Home", cards: [], hotkeys: [], longHotkeys: [] } ], hotkeys: [], longHotkeys: [], irDevices: [], haDevices: [], harmonyAliases: {}, activities: [], theme: {} };
  currentActivePage = 0;
  document.getElementById('importBox').value = '';
  initEditor();
}

// Turns one parsed page object from dashboard.json into the shape
// dashboardData.pages expects — every optional page field the app
// understands, listed once here so importJson() and device.js's
// applyParsedDashboard() (device auto-load) can't silently diverge on
// which ones survive a round-trip the way they used to: page fields like
// parent/linkedPage/hiddenUnlessActivity/openWhen* were only ever added to
// this function's old importJson()-only copy, so loading a dashboard via
// the device (not the paste box) silently dropped every one of them.
//
// Fields this function doesn't know about are carried over untouched (see
// PAGE_FIELDS_NORMALIZED): a page field added to the app later must never
// again vanish on import the way "openMode" did — it wasn't listed here,
// so an imported popup page came back as a full page and lost it on save.
const PAGE_FIELDS_NORMALIZED = new Set([
  'name', 'cards', 'hotkeys', 'longHotkeys', 'parent', 'parentKey', 'linkedPage', 'linkedPageMode',
  'popupWidth', 'popupHeight', 'popupPosition', 'popupHideTitle', 'hiddenUnlessActivity',
  'openWhenEntity', 'openWhenState', 'closeWhenState', 'openMode'
]);

function normalizePageFromJson(p) {
  const unknownFields = Object.fromEntries(Object.entries(p).filter(([key]) => !PAGE_FIELDS_NORMALIZED.has(key)));
  return {
    ...unknownFields,
    name: p.name || 'Page',
    cards: p.cards || [],
    hotkeys: p.hotkeys || [],
    longHotkeys: p.longHotkeys || [],
    ...(p.parent ? { parent: p.parent } : {}),
    ...(p.parent && p.parentKey && p.parentKey.toUpperCase() !== 'BACK' ? { parentKey: p.parentKey.toUpperCase() } : {}),
    ...(p.linkedPage ? { linkedPage: p.linkedPage } : {}),
    ...(p.linkedPage && p.linkedPageMode === 'popup' ? { linkedPageMode: 'popup' } : {}),
    // Kept independent of linkedPage/openWhenEntity below — a tile
    // elsewhere (a scene_grid item's "pageMode": "popup", or a title's
    // "..._pageMode": "popup") can be the only thing that opens this page
    // as a popup, invisible from this page's own JSON, so geometry set
    // for that reason alone must still survive a round-trip through the
    // builder rather than being silently dropped.
    ...(p.popupWidth != null ? { popupWidth: p.popupWidth } : {}),
    ...(p.popupHeight != null ? { popupHeight: p.popupHeight } : {}),
    ...(p.popupPosition && p.popupPosition !== 'center' ? { popupPosition: p.popupPosition } : {}),
    ...(p.popupHideTitle ? { popupHideTitle: true } : {}),
    ...(p.hiddenUnlessActivity ? { hiddenUnlessActivity: p.hiddenUnlessActivity } : {}),
    ...(p.openWhenEntity ? { openWhenEntity: p.openWhenEntity } : {}),
    ...(p.openWhenEntity && p.openWhenState && p.openWhenState !== 'on' ? { openWhenState: p.openWhenState } : {}),
    ...(p.openWhenEntity && p.closeWhenState ? { closeWhenState: p.closeWhenState } : {}),
    ...(p.openWhenEntity && p.openMode === 'popup' ? { openMode: 'popup' } : {}),
  };
}

// Single source of truth for turning a parsed dashboard.json into
// dashboardData — shared by importJson() below (the paste box) and
// device.js's applyParsedDashboard() (device auto-load / "Save to
// device"'s own reload). The reverse divergence from normalizePageFromJson's
// existed at this level too: this function's old importJson()-only copy
// never carried haDevices/harmonyAliases at all, while the device.js copy
// had those but not the page fields above — each path was missing
// whichever fields had only ever been added to the *other* one.
function normalizeDashboardData(parsed) {
  const data = {
    startPage: parsed.startPage || 0,
    pages: (parsed.pages || []).map(normalizePageFromJson),
    hotkeys: parsed.hotkeys || [],
    longHotkeys: parsed.longHotkeys || [],
    irDevices: parsed.irDevices || [],
    haDevices: parsed.haDevices || [],
    harmonyAliases: parsed.harmonyAliases || {},
    activities: parsed.activities || [],
    theme: parsed.theme || {},
    // Optional; absent stays absent so an untouched dashboard.json round-trips unchanged.
    dock: parsed.dock && typeof parsed.dock === 'object' ? parsed.dock : undefined,
    power: parsed.power && typeof parsed.power === 'object' ? parsed.power : undefined,
    weather: parsed.weather && typeof parsed.weather === 'object' ? parsed.weather : undefined,
    keepOnDevices: Array.isArray(parsed.keepOnDevices) && parsed.keepOnDevices.length ? parsed.keepOnDevices : undefined,
    // Only written when turned off (both default to true), so they round-trip like the ones above.
    swipePages: parsed.swipePages === false ? false : undefined,
    showPageIndicator: parsed.showPageIndicator === false ? false : undefined,
    // 1.6.4: off by default, only written when on.
    pageArrows: parsed.pageArrows === true ? true : undefined,
    pageBarPosition: parsed.pageBarPosition === 'top' ? 'top' : undefined,
  };
  if (data.pages.length === 0) {
    data.pages.push({ name: "Home", cards: [], hotkeys: [], longHotkeys: [] });
  }
  return data;
}

function importJson() {
  const raw = document.getElementById('importBox').value.trim();
  if (!raw) return;
  try {
    const parsed = JSON.parse(raw);
    dashboardData = normalizeDashboardData(parsed);
    currentActivePage = 0;
    initEditor();
    alert(I18N.t('web_page_imported'));
  } catch (e) {
    alert(I18N.t('web_page_invalid_json', e.message));
  }
}

function initEditor() {
  editingCard = null;
  editingHotkey = null;
  editingPage = null;
  renderTabs();
  renderPreview();
  renderHotkeysList();
  renderActivitiesList();
  if (typeof renderThemeForm === 'function') renderThemeForm();
  if (typeof renderDockForm === 'function') renderDockForm();
  if (typeof renderPowerForm === 'function') renderPowerForm();
  if (typeof applyThemeToPreview === 'function') applyThemeToPreview();
  updateJsonOutput();
  updateHotkeyActionInputs();
  initFolds();
}

/** 1.4.3: the folded sections (theme, dock, standby, JSON) stay as the person left them. */
function initFolds() {
  document.querySelectorAll('details.fold').forEach(el => {
    const key = 'astrion.fold.' + el.id;
    try { if (localStorage.getItem(key) === '1') el.open = true; } catch (e) { /* no storage: folded */ }
    if (el.dataset.foldBound) return;
    el.dataset.foldBound = '1';
    el.addEventListener('toggle', () => {
      try { localStorage.setItem(key, el.open ? '1' : '0'); } catch (e) { /* ignore */ }
    });
  });
}

// ---- Pages: add / rename / delete, all via the page dialog -----------------
// Mirrors Home Assistant's "views" editor: pages live as tabs above the
// preview; a "+" tab adds one, and each tab's own settings (rename, delete,
// set-as-start-page) open in a small dialog instead of a permanent form.

function onPageChange(index) {
  currentActivePage = index;
  cancelCardEdit();
  renderTabs();
  renderPreview();
  renderHotkeysList();
}

function openPageDialog(index) {
  editingPage = index; // null = adding a new page
  const isNew = index === null;
  document.getElementById('pageDialogTitle').textContent = isNew ? I18N.t('web_modal_add_page') : I18N.t('web_modal_page_settings');
  document.getElementById('pageDialogName').value = isNew ? '' : dashboardData.pages[index].name;
  populatePageParentSelect(index);
  document.getElementById('pageDialogParent').value = isNew ? '' : (dashboardData.pages[index].parent || '');
  document.getElementById('pageDialogParentKey').value = isNew ? 'BACK' : (dashboardData.pages[index].parentKey || 'BACK');
  onPageDialogParentChange();
  populatePageLinkedPageSelect(index);
  document.getElementById('pageDialogLinkedPage').value = isNew ? '' : (dashboardData.pages[index].linkedPage || '');
  document.getElementById('pageDialogLinkedPageMode').value = isNew ? 'page' : (dashboardData.pages[index].linkedPageMode === 'popup' ? 'popup' : 'page');
  document.getElementById('pageDialogPopupWidth').value = isNew ? 70 : Math.round((dashboardData.pages[index].popupWidth ?? 0.7) * 100);
  // 1.6.0: "auto", as tall as the page's cards.
  const autoHeight = !isNew && dashboardData.pages[index].popupHeight === 'auto';
  document.getElementById('pageDialogPopupHeightAuto').checked = autoHeight;
  document.getElementById('pageDialogPopupHeight').disabled = autoHeight;
  document.getElementById('pageDialogPopupHeight').value = isNew || autoHeight ? 50 : Math.round((dashboardData.pages[index].popupHeight ?? 0.5) * 100);
  document.getElementById('pageDialogPopupPosition').value = isNew ? 'center' : (dashboardData.pages[index].popupPosition || 'center');
  document.getElementById('pageDialogPopupHideTitle').checked = !isNew && !!dashboardData.pages[index].popupHideTitle;
  // Not itself a stored field — inferred from there being saved popup
  // geometry with neither other trigger set to popup, i.e. it can only be
  // there because some tile elsewhere opens this page as a popup (or the
  // user hand-edited the JSON that way). Doesn't fire onPageDialogTilePopupChange
  // itself; the explicit updatePopupRowVisibility() call below does, once
  // every popup-related field above is in its final loaded state.
  // 1.3.2: also ticked when a tile or a key of this dashboard opens the page as a popup — the
  // size used to stay hidden for a popup opened by a key until this box was ticked by hand.
  document.getElementById('pageDialogTilePopup').checked = !isNew &&
    (dashboardData.pages[index].linkedPageMode !== 'popup') &&
    (dashboardData.pages[index].openMode !== 'popup') &&
    (dashboardData.pages[index].popupWidth != null || dashboardData.pages[index].popupHeight != null ||
      !!dashboardData.pages[index].popupPosition || popupOpenersOf(dashboardData.pages[index].name) > 0);
  onPageDialogLinkedPageChange();
  onPageDialogLinkedPageModeChange();
  populatePageHiddenUnlessActivitySelect();
  document.getElementById('pageDialogHiddenUnlessActivity').value = isNew ? '' : (dashboardData.pages[index].hiddenUnlessActivity || '');
  document.getElementById('pageDialogHideFull').checked = !isNew && dashboardData.pages[index].hideMode === 'full';
  onPageDialogHiddenChange();
  document.getElementById('pageDialogOpenWhenEntity').value = isNew ? '' : (dashboardData.pages[index].openWhenEntity || '');
  document.getElementById('pageDialogOpenWhenState').value = isNew ? '' : (dashboardData.pages[index].openWhenState || '');
  document.getElementById('pageDialogCloseWhenState').value = isNew ? '' : (dashboardData.pages[index].closeWhenState || '');
  document.getElementById('pageDialogOpenMode').value = isNew ? 'page' : (dashboardData.pages[index].openMode === 'popup' ? 'popup' : 'page');
  onPageDialogOpenWhenEntityChange();
  onPageDialogOpenModeChange();
  attachEntityAutocomplete(document.getElementById('pageDialogOpenWhenEntity'), null);
  document.getElementById('pageDialogStart').checked = isNew ? false : (dashboardData.startPage === index);
  document.getElementById('pageDialogFocusNav').checked = isNew || dashboardData.pages[index].focusNavigation !== false;
  document.getElementById('pageDialogDeleteBtn').style.display = isNew ? 'none' : '';
  document.getElementById('pageDialogModal').classList.add('open');
  document.getElementById('pageDialogName').focus();
}

// Shows the "return-to-parent button" picker only once a parent page is
// actually selected — it has nothing to configure otherwise.
function onPageDialogParentChange() {
  const hasParent = !!document.getElementById('pageDialogParent').value;
  document.getElementById('pageDialogParentKeyRow').style.display = hasParent ? '' : 'none';
}

// Shows the "how it opens" (page/popup) picker only once a linked page is
// actually selected — it has nothing to configure otherwise.
function onPageDialogLinkedPageChange() {
  const hasLinked = !!document.getElementById('pageDialogLinkedPage').value;
  document.getElementById('pageDialogLinkedPageModeRow').style.display = hasLinked ? '' : 'none';
}

// Shows the "how it opens" picker for auto-open only once an entity is set.
function onPageDialogOpenWhenEntityChange() {
  const hasEntity = !!document.getElementById('pageDialogOpenWhenEntity').value.trim();
  document.getElementById('pageDialogOpenModeRow').style.display = hasEntity ? '' : 'none';
}

// The shared width/height/position block (and each mode's own one-line
// hint) shows whenever EITHER trigger is set to popup — it's one setting
// on the page, not two, however it gets opened.
function onPageDialogLinkedPageModeChange() {
  updatePopupRowVisibility();
}

function onPageDialogOpenModeChange() {
  updatePopupRowVisibility();
}

// The standalone "opened as a popup from a tile elsewhere" checkbox —
// unlike linkedPage/openWhenEntity, the page dialog has no way to detect
// this on its own (the tile that opens THIS page as a popup lives on some
// OTHER page's card, invisible from here), so it's a manual toggle instead.
function onPageDialogTilePopupChange() {
  updatePopupRowVisibility();
}

/**
 * How many tiles, buttons and keys of the dashboard open page [name] as a popup: any object whose
 * `page` (or `<prefix>_page`) is [name] with the matching `pageMode` (`<prefix>_pageMode`) set to
 * "popup" — scene_grid/button_grid items, their long_press, title cards, hotkeys.
 */
function popupOpenersOf(name) {
  let n = 0;
  const walk = (v) => {
    if (Array.isArray(v)) { v.forEach(walk); return; }
    if (!v || typeof v !== 'object') return;
    Object.keys(v).forEach(k => {
      if (/(^|_)page$/.test(k) && v[k] === name && v[k + 'Mode'] === 'popup') n++;
      walk(v[k]);
    });
  };
  walk(dashboardData.pages);
  walk(dashboardData.hotkeys);
  walk(dashboardData.longHotkeys);
  return n;
}

function updatePopupRowVisibility() {
  const linkedIsPopup = document.getElementById('pageDialogLinkedPageMode').value === 'popup';
  const openIsPopup = document.getElementById('pageDialogOpenMode').value === 'popup';
  const tilePopup = document.getElementById('pageDialogTilePopup').checked;
  document.getElementById('pageDialogPopupRow').style.display = (linkedIsPopup || openIsPopup || tilePopup) ? '' : 'none';
  document.getElementById('pageDialogLinkedPopupHint').style.display = linkedIsPopup ? '' : 'none';
  document.getElementById('pageDialogOpenPopupHint').style.display = openIsPopup ? '' : 'none';
}

// Every page that would create a cycle if picked as `excludeIndex`'s
// parent: the page itself, plus every one of its own descendants
// (transitively) — picking a descendant as your own parent would make the
// tree loop back on itself. `excludeIndex === null` (adding a brand new
// page) has no descendants yet, so nothing to exclude beyond nothing.
function pagesUnavailableAsParentOf(excludeIndex) {
  if (excludeIndex === null) return new Set();
  const excludedNames = new Set([dashboardData.pages[excludeIndex].name]);
  let grew = true;
  while (grew) {
    grew = false;
    dashboardData.pages.forEach(p => {
      if (p.parent && excludedNames.has(p.parent) && !excludedNames.has(p.name)) {
        excludedNames.add(p.name);
        grew = true;
      }
    });
  }
  return excludedNames;
}

function populatePageParentSelect(excludeIndex) {
  const select = document.getElementById('pageDialogParent');
  const unavailable = pagesUnavailableAsParentOf(excludeIndex);
  select.innerHTML = '<option value="">' + I18N.t('web_page_parent_none') + '</option>' +
    dashboardData.pages
      .filter(p => !unavailable.has(p.name))
      .map(p => `<option value="${p.name.replace(/"/g, '&quot;')}">${p.name}</option>`)
      .join('');
}

// Any other page can be the swipe-up target — unlike parent (which must
// stay acyclic to keep BACK well-defined), linking to a page is just a
// jump, so the only page excluded is this one itself (a page linking to
// its own name would swipe-up into a no-op).
function populatePageLinkedPageSelect(excludeIndex) {
  const select = document.getElementById('pageDialogLinkedPage');
  const selfName = excludeIndex === null ? null : dashboardData.pages[excludeIndex].name;
  select.innerHTML = `<option value="">${I18N.t('web_page_linked_none')}</option>` +
    dashboardData.pages
      .filter(p => p.name !== selfName)
      .map(p => `<option value="${p.name.replace(/"/g, '&quot;')}">${p.name}</option>`)
      .join('');
}

// Same id space as a scene_grid tile's own "activity" field (dashboardData.activities[].id) —
// reusing that exact picker pattern (see cards.js) rather than inventing a
// second one, so the id always resolves the same way in both places.
function populatePageHiddenUnlessActivitySelect() {
  const select = document.getElementById('pageDialogHiddenUnlessActivity');
  const options = collectTrackableActivities();
  // 1.6.0: "__never__" (HiddenPages.kt PAGE_NEVER_SHOWN), a page only opened by a tile, a key or a linked page.
  select.innerHTML = `<option value="">${I18N.t('web_page_hidden_always')}</option>` +
    `<option value="__never__">${I18N.t('web_page_hidden_never')}</option>` +
    options.map(o => `<option value="${o.id.replace(/"/g, '&quot;')}">${o.label}</option>`).join('');
  if (options.length === 0) {
    select.innerHTML += `<option value="" disabled>${I18N.t('web_page_hidden_no_activities')}</option>`;
  }
}

function closePageDialog() {
  document.getElementById('pageDialogModal').classList.remove('open');
  editingPage = null;
}

function savePageDialog() {
  const name = document.getElementById('pageDialogName').value.trim();
  if (!name) { alert(I18N.t('web_page_need_name')); return; }
  const parent = document.getElementById('pageDialogParent').value || undefined;
  const parentKey = document.getElementById('pageDialogParentKey').value || 'BACK';
  const linkedPage = document.getElementById('pageDialogLinkedPage').value || undefined;
  const linkedPageMode = document.getElementById('pageDialogLinkedPageMode').value;
  const popupWidth = (document.getElementById('pageDialogPopupWidth').value || 70) / 100;
  const popupHeight = document.getElementById('pageDialogPopupHeightAuto').checked
    ? 'auto'
    : (document.getElementById('pageDialogPopupHeight').value || 50) / 100;
  const popupPosition = document.getElementById('pageDialogPopupPosition').value;
  const popupHideTitle = document.getElementById('pageDialogPopupHideTitle').checked;
  const tilePopup = document.getElementById('pageDialogTilePopup').checked;
  const hiddenUnlessActivity = document.getElementById('pageDialogHiddenUnlessActivity').value || undefined;
  const hideFull = !!hiddenUnlessActivity && hiddenUnlessActivity !== '__never__' && document.getElementById('pageDialogHideFull').checked;
  const openWhenEntity = document.getElementById('pageDialogOpenWhenEntity').value.trim() || undefined;
  const openWhenState = document.getElementById('pageDialogOpenWhenState').value.trim() || undefined;
  const closeWhenState = document.getElementById('pageDialogCloseWhenState').value.trim() || undefined;
  const openMode = document.getElementById('pageDialogOpenMode').value;
  const makeStart = document.getElementById('pageDialogStart').checked;
  const focusNav = document.getElementById('pageDialogFocusNav').checked;

  if (editingPage === null) {
    const page = { name, cards: [], hotkeys: [], longHotkeys: [] };
    if (parent) {
      page.parent = parent;
      if (parentKey !== 'BACK') page.parentKey = parentKey;
    }
    if (linkedPage) {
      page.linkedPage = linkedPage;
      if (linkedPageMode === 'popup') page.linkedPageMode = 'popup';
    }
    if (hiddenUnlessActivity) page.hiddenUnlessActivity = hiddenUnlessActivity;
    if (hideFull) page.hideMode = 'full';
    if (!focusNav) page.focusNavigation = false;
    if (openWhenEntity) {
      page.openWhenEntity = openWhenEntity;
      if (openWhenState && openWhenState !== 'on') page.openWhenState = openWhenState;
      if (closeWhenState) page.closeWhenState = closeWhenState;
      if (openMode === 'popup') page.openMode = 'popup';
    }
    if (linkedPageMode === 'popup' || openMode === 'popup' || tilePopup) {
      page.popupWidth = popupWidth;
      page.popupHeight = popupHeight;
      if (popupPosition !== 'center') page.popupPosition = popupPosition;
      if (popupHideTitle) page.popupHideTitle = true;
    }
    dashboardData.pages.push(page);
    currentActivePage = dashboardData.pages.length - 1;
    if (makeStart) dashboardData.startPage = currentActivePage;
  } else {
    const page = dashboardData.pages[editingPage];
    const oldName = page.name;
    page.name = name;
    if (parent) {
      page.parent = parent;
      if (parentKey !== 'BACK') page.parentKey = parentKey; else delete page.parentKey;
    } else {
      delete page.parent;
      delete page.parentKey;
    }
    if (linkedPage) {
      page.linkedPage = linkedPage;
      if (linkedPageMode === 'popup') page.linkedPageMode = 'popup'; else delete page.linkedPageMode;
    } else {
      delete page.linkedPage;
      delete page.linkedPageMode;
    }
    if (hiddenUnlessActivity) page.hiddenUnlessActivity = hiddenUnlessActivity; else delete page.hiddenUnlessActivity;
    if (hideFull) page.hideMode = 'full'; else delete page.hideMode;
    if (!focusNav) page.focusNavigation = false; else delete page.focusNavigation;
    if (openWhenEntity) {
      page.openWhenEntity = openWhenEntity;
      if (openWhenState && openWhenState !== 'on') page.openWhenState = openWhenState; else delete page.openWhenState;
      if (closeWhenState) page.closeWhenState = closeWhenState; else delete page.closeWhenState;
      if (openMode === 'popup') page.openMode = 'popup'; else delete page.openMode;
    } else {
      delete page.openWhenEntity;
      delete page.openWhenState;
      delete page.closeWhenState;
      delete page.openMode;
    }
    if (linkedPageMode === 'popup' || openMode === 'popup' || tilePopup) {
      page.popupWidth = popupWidth;
      page.popupHeight = popupHeight;
      if (popupPosition !== 'center') page.popupPosition = popupPosition; else delete page.popupPosition;
      if (popupHideTitle) page.popupHideTitle = true; else delete page.popupHideTitle;
    } else {
      delete page.popupWidth;
      delete page.popupHeight;
      delete page.popupPosition;
      delete page.popupHideTitle;
    }
    if (makeStart) dashboardData.startPage = editingPage;
    else if (dashboardData.startPage === editingPage) dashboardData.startPage = 0;

    // Renaming a page that others point to as their parent OR their linked
    // page — keep both trees intact instead of silently orphaning them to
    // a name that no longer exists (which the app would then just treat as
    // "no parent/linked page found").
    if (oldName !== name) {
      dashboardData.pages.forEach(p => {
        if (p.parent === oldName) p.parent = name;
        if (p.linkedPage === oldName) p.linkedPage = name;
      });
    }
  }

  closePageDialog();
  renderTabs(); renderPreview(); renderHotkeysList(); updateJsonOutput();
}

function deletePageFromDialog() {
  const i = editingPage;
  if (i === null) return;
  if (dashboardData.pages.length <= 1) { alert(I18N.t('web_page_need_one')); return; }
  const deletedName = dashboardData.pages[i].name;
  const children = dashboardData.pages.filter(p => p.parent === deletedName);
  const childWarning = children.length
    ? ' ' + I18N.t('web_page_delete_child_warning', children.length, children.map(c => c.name).join(', '))
    : '';
  if (!confirm(I18N.t('web_page_delete_confirm', deletedName) + childWarning)) return;
  children.forEach(c => delete c.parent);
  // Any page linking up to the one being deleted loses that link too —
  // otherwise its swipe-up would silently point at a page that no longer
  // exists (the app just treats that as "nothing happens", but cleaning it
  // up here keeps the exported JSON honest about what's actually wired).
  dashboardData.pages.forEach(p => { if (p.linkedPage === deletedName) delete p.linkedPage; });
  dashboardData.pages.splice(i, 1);
  if (currentActivePage >= dashboardData.pages.length) currentActivePage = dashboardData.pages.length - 1;
  if (dashboardData.startPage >= dashboardData.pages.length) dashboardData.startPage = 0;
  editingCard = null; editingHotkey = null;
  closePageDialog();
  renderTabs(); renderPreview(); renderHotkeysList(); updateJsonOutput();
}

// Reorder a page from fromIdx to toIdx by dragging its tab. Mirrors
// reorderCard() but operates on dashboardData.pages and fixes the two
// positional indices that reference pages by number: startPage (the launch
// page) and currentActivePage (the tab being viewed in the editor). Both must
// follow the page they point to across the splice, otherwise a drag would
// silently change which page launches at boot or which one is shown.
/**
 * Page tree drop (1.4.2): [where] "before" / "after" puts page [fromIdx] next to page [targetIdx]
 * with the same parent; "inside" makes it a sub-page of [targetIdx], right after it. A page can't
 * go under itself or one of its own sub-pages.
 */
function movePageInTree(fromIdx, targetIdx, where) {
  const pages = dashboardData.pages;
  if (fromIdx === targetIdx || !pages[fromIdx] || !pages[targetIdx]) return;
  const moved = pages[fromIdx];
  const target = pages[targetIdx];
  const newParent = where === 'inside' ? target.name : (target.parent || undefined);
  if (newParent && pagesUnavailableAsParentOf(fromIdx).has(newParent)) {
    showToast(I18N.t('web_tree_cannot_nest'), 'error');
    return;
  }
  if (newParent) {
    if (moved.parent !== newParent) delete moved.parentKey; // its key went with the old parent
    moved.parent = newParent;
  } else {
    delete moved.parent;
    delete moved.parentKey;
  }
  const after = where !== 'before';
  let toIdx = fromIdx < targetIdx ? (after ? targetIdx : targetIdx - 1) : (after ? targetIdx + 1 : targetIdx);
  toIdx = Math.max(0, Math.min(pages.length - 1, toIdx));
  if (where === 'inside') pageTreeCollapsed.delete(target.name);
  if (toIdx === fromIdx) {
    renderTabs(); renderPreview(); updateJsonOutput();
  } else {
    reorderPage(fromIdx, toIdx);
  }
}

/** "+" on a page of the tree: the new page dialog, with that page already picked as its parent. */
function openSubPageDialog(parentIdx) {
  openPageDialog(null);
  const select = document.getElementById('pageDialogParent');
  if (select) {
    select.value = dashboardData.pages[parentIdx].name;
    select.dispatchEvent(new Event('change'));
  }
}

function reorderPage(fromIdx, toIdx) {
  const pages = dashboardData.pages;
  if (fromIdx < 0 || fromIdx >= pages.length || toIdx < 0 || toIdx >= pages.length || fromIdx === toIdx) return;
  const [moved] = pages.splice(fromIdx, 1);
  pages.splice(toIdx, 0, moved);
  const fixIndex = (i) => {
    if (i === fromIdx) return toIdx;
    if (fromIdx < toIdx) { if (i > fromIdx && i <= toIdx) return i - 1; }
    else { if (i >= toIdx && i < fromIdx) return i + 1; }
    return i;
  };
  dashboardData.startPage = fixIndex(dashboardData.startPage);
  currentActivePage = fixIndex(currentActivePage);
  renderTabs(); renderPreview(); renderHotkeysList(); updateJsonOutput();
}

// previewModal/modalScreenSlot: scaffolded in index.html (a "✕ Close" button
// already referenced this) but nothing in this codebase currently opens it —
// no ReferenceError either way now, and this'll do the right thing the day
// something does.
// ---- Modal backdrops: close only on a genuine click on the backdrop itself ---
//
// Every modal here is `<div class="preview-modal"><div class="preview-modal-inner">
// ...content...</div></div>` — clicking the OUTER div (not its content) should
// close it, same idea as `onclick="if (event.target === this) close()"` which
// this used to be, directly on each modal's HTML.
//
// That inline version had a real bug: picking an option from a native <select>
// inside the modal (a card type, a domain, a device...) sometimes closed the
// whole card being edited. Native <select> dropdowns are rendered by the OS/
// browser outside the normal DOM click flow — dismissing one after picking an
// option can dispatch a synthetic click that browsers/WebViews report as
// landing directly on the backdrop, even though the person's finger/mouse
// never touched it. A plain `click` listener can't tell that apart from a real
// backdrop tap.
//
// Fix: require the *press* (mousedown) to also have started on the backdrop
// itself, not just the click's target. A real backdrop click always starts
// and ends there; a synthetic post-select-dismiss click never had a real
// mousedown on the backdrop to begin with.
function wireModalBackdropClose(modalId, closeFn) {
  const el = document.getElementById(modalId);
  if (!el) return;
  let downOnBackdrop = false;
  el.addEventListener('mousedown', e => { downOnBackdrop = (e.target === el); });
  el.addEventListener('click', e => {
    if (downOnBackdrop && e.target === el) closeFn();
    downOnBackdrop = false;
  });
}

[
  ['previewModal', () => closePreviewModal()],
  ['cardEditorModal', () => cancelCardEdit()],
  ['pageDialogModal', () => closePageDialog()],
  ['activityWizardModal', () => closeActivityWizard()],
  ['iconPickerModal', () => closeIconPicker()],
].forEach(([id, fn]) => wireModalBackdropClose(id, fn));
/** The "Hide completely" option only makes sense once an Activity is chosen. */
function onPageDialogHiddenChange() {
  const row = document.getElementById('pageDialogHideFullRow');
  const value = document.getElementById('pageDialogHiddenUnlessActivity').value;
  // Never shown is always hidden completely: nothing to choose.
  if (row) row.style.display = value && value !== '__never__' ? '' : 'none';
}
