// ---- Epson projectors (direct, no Home Assistant) ---------------------------
//
// The Devices page's projector view (TV & box tab): lists the projectors and adds one by
// its IP address. No pairing and no network probe: the remote's web API takes what is typed
// (host, port, username, password) as it is, so nothing is powered on or sent to a
// projector that is not one. The projector is saved with the other connection settings
// (`epson_*[]` rows of POST /save-connection, see persistHaAndHubs() in devices-page.js)
// and gets haDevices catalog entries — its media_player (`epson_<localId>`) and its
// lens-memory select (`epson_<localId>_lens_memory`) — so every card picker lists them.
// /devices-config exposes `passwordSet` but never the password; a save posting it blank
// keeps the saved one, so the entry only carries the password typed while adding it.
//
// Uses devices-page.js globals: epsons, denons, zidoos, lgTvs, samsungs, skys, androidTvs,
// appleTvs, playnites, casts, musicCasts, sonos, haStates, dashboardData, and its helpers
// (showToast, slugify, atvEsc, deviceCardHtml, deviceStateTone, persistHaAndHubs,
// saveHaDevicesSilently, closeDeviceForms, renderDevicesList).

function renderEpsons() {
  const list = document.getElementById('epsonsList');
  if (!list) return;
  list.innerHTML = epsons.length
    ? epsons.map(p => {
        const e = haStates && haStates[p.entityId];
        const a = (e && e.attributes) || {};
        const now = e && e.state === 'on' ? [a.source].filter(Boolean).join('') : '';
        return deviceCardHtml({
          kind: 'tv',
          name: atvEsc(p.name),
          details: `${now ? atvEsc(now) + ' · ' : ''}${atvEsc(p.host)}${p.port && p.port !== 80 ? ':' + p.port : ''} · <code>${atvEsc(p.entityId)}</code>`,
          badge: I18N.t('web_dev_epson_badge'),
          state: epsonStatus(p), tone: deviceStateTone(p.entityId),
          actions: `<span class="remove" style="color:#00E5FF" onclick="renameEpson('${atvEsc(p.localId)}')">✎</span> <span class="remove" onclick="removeEpson('${atvEsc(p.localId)}')">✕</span>`
        });
      }).join('')
    : `<div class="hint">${I18N.t('web_dev_list_no_epson')}</div>`;
}

/** "● on" / "○ off or standby". */
function epsonStatus(p) {
  const entity = haStates && haStates[p.entityId];
  if (!entity) return '';
  return entity.state === 'on' ? I18N.t('web_dev_adtv_on') : I18N.t('web_dev_sky_off');
}

/** The lens-memory select's catalog entry for a projector: `select.epson_<slug>_lens_memory`. */
function epsonLensMemoryEntry(p) {
  const slug = p.entityId.replace(/^media_player\.epson_/, '') || slugify(p.name, 'projector');
  return { id: 'epson_' + p.localId + '_lens_memory', domain: 'select', entityId: 'select.epson_' + slug + '_lens_memory', name: p.name + ' Lens Memory', kind: 'tv' };
}

/** Upserts both catalog entries for a projector — its media_player and its lens-memory select.
 *  Returns true when anything changed (added or corrected), so the catch-up can save once. */
function upsertEpsonHaDevice(p) {
  dashboardData.haDevices = dashboardData.haDevices || [];
  let changed = false;
  [{ id: 'epson_' + p.localId, domain: 'media_player', entityId: p.entityId, name: p.name, kind: 'tv' }, epsonLensMemoryEntry(p)].forEach(entry => {
    const existing = dashboardData.haDevices.find(d => d.id === entry.id);
    if (!existing) {
      dashboardData.haDevices.push(entry);
      changed = true;
    } else if (existing.domain !== entry.domain || existing.entityId !== entry.entityId || existing.name !== entry.name || existing.kind !== entry.kind) {
      existing.domain = entry.domain;
      existing.entityId = entry.entityId;
      existing.name = entry.name;
      existing.kind = entry.kind;
      changed = true;
    }
  });
  return changed;
}

function uniqueEpsonEntityId(name) {
  const base = 'media_player.epson_' + slugify(name, 'projector');
  const taken = id => epsons.some(p => p.entityId === id) || denons.some(b => b.entityId === id) ||
    zidoos.some(z => z.entityId === id) || lgTvs.some(t => t.entityId === id) ||
    samsungs.some(t => t.entityId === id) || skys.some(b => b.entityId === id) ||
    androidTvs.some(t => t.entityId === id) || appleTvs.some(t => t.entityId === id) ||
    playnites.some(p => p.entityId === id) || casts.some(c => c.entityId === id) ||
    musicCasts.some(d => d.entityId === id) || sonos.some(s => s.entityId === id) ||
    (haStates && haStates[id]);
  let id = base;
  let n = 2;
  while (taken(id)) id = base + '_' + (n++);
  return id;
}

/** Adds the projector exactly as typed — no probe, so a standby projector is never woken. */
async function addEpson() {
  const host = document.getElementById('epsonHost').value.trim();
  if (!/^[A-Za-z0-9.:-]{1,253}$/.test(host)) {
    showToast(I18N.t('web_dev_epson_enter_ip'), 'error');
    return;
  }
  if (epsons.some(p => p.host === host)) {
    showToast(I18N.t('web_dev_already_added'), 'error');
    return;
  }
  const port = parseInt(document.getElementById('epsonPort').value, 10);
  const name = document.getElementById('epsonName').value.trim() || 'Epson';
  // The server caps localId at 40 characters: keep the timestamp suffix, truncate the slug.
  const suffix = '_' + Date.now().toString(36);
  const entry = {
    localId: (slugify(name, 'epson').slice(0, 40 - suffix.length) || 'epson') + suffix,
    name,
    entityId: uniqueEpsonEntityId(name),
    host,
    port: Number.isFinite(port) && port >= 1 && port <= 65535 ? port : 80,
    username: document.getElementById('epsonUsername').value.trim() || 'EPSONWEB',
    password: document.getElementById('epsonPassword').value
  };
  epsons = epsons.concat(entry);
  upsertEpsonHaDevice(entry);
  await persistHaAndHubs();
  await saveHaDevicesSilently();
  closeDeviceForms();
  renderDevicesList();
  showToast(I18N.t('web_dev_epson_added', entry.name, entry.entityId));
}

async function renameEpson(localId) {
  const p = epsons.find(x => x.localId === localId);
  if (!p) return;
  const name = prompt(I18N.t('web_dev_epson_rename_prompt'), p.name);
  if (name === null || !name.trim()) return;
  p.name = name.trim(); // localId and entityId are kept, so existing cards keep working
  upsertEpsonHaDevice(p);
  await persistHaAndHubs();
  await saveHaDevicesSilently();
}

async function removeEpson(localId) {
  const p = epsons.find(x => x.localId === localId);
  if (!p) return;
  if (!confirm(I18N.t('web_dev_confirm_remove_zidoo', p.name, p.entityId))) return;
  epsons = epsons.filter(x => x.localId !== localId);
  // Exact ids only: localIds can share prefixes (foo and foo_bar), so a prefix match
  // would wrongly remove another projector's entries.
  const removedIds = new Set(['epson_' + p.localId, epsonLensMemoryEntry(p).id]);
  dashboardData.haDevices = (dashboardData.haDevices || []).filter(d => !removedIds.has(d.id));
  await persistHaAndHubs();
  await saveHaDevicesSilently();
}
