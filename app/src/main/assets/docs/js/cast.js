// ---- Google Cast devices (1.6.5, direct, no Home Assistant) ------------------------------
//
// The Devices page's Google Cast view: lists the devices and adds them. POST /cast-discover finds
// them on the network (mDNS); the ones ticked are saved with the other connection settings
// (`cast_*[]` rows of POST /save-connection, see persistHaAndHubs() in devices-page.js), and each
// gets a haDevices catalog entry `cast_<id>` so every card picker lists it.
//
// Uses devices-page.js globals and helpers, as sonos.js does.

let castFound = []; // last /cast-discover result

function renderCasts() {
  const list = document.getElementById('castList');
  if (!list) return;
  list.innerHTML = casts.length
    ? casts.map(c => {
        const e = haStates && haStates[c.entityId];
        const a = (e && e.attributes) || {};
        const now = [a.app_name, a.media_title].filter(Boolean).map(atvEsc).join(' · ');
        return deviceCardHtml({
          kind: 'player',
          name: atvEsc(c.name),
          details: `${now ? now + ' · ' : ''}${c.model ? atvEsc(c.model) + ' · ' : ''}${atvEsc(c.host)} · <code>${atvEsc(c.entityId)}</code>`,
          badge: 'Cast',
          state: castStatus(c), tone: deviceStateTone(c.entityId),
          actions: `<span class="remove" style="color:#00E5FF" onclick="renameCast('${atvEsc(c.id)}')">✎</span> <span class="remove" onclick="removeCast('${atvEsc(c.id)}')">✕</span>`
        });
      }).join('')
    : `<div class="hint">${I18N.t('web_dev_list_no_cast')}</div>`;
}

/** "▶ playing" / "● on" / "○ unavailable". */
function castStatus(c) {
  const entity = haStates && haStates[c.entityId];
  if (!entity) return '';
  if (entity.state === 'playing') return I18N.t('web_dev_adtv_playing');
  if (entity.state === 'unavailable') return I18N.t('web_dev_cast_unreachable');
  return I18N.t('web_dev_adtv_on');
}

function openCastForm() {
  document.getElementById('castForm').style.display = '';
  document.getElementById('castFound').innerHTML = '';
  document.getElementById('castHost').value = '';
  document.getElementById('castAddRow').style.display = 'none';
  castFound = [];
  document.getElementById('castForm').scrollIntoView({ behavior: 'smooth', block: 'center' });
  findCasts();
}

function upsertCastHaDevice(c) {
  dashboardData.haDevices = dashboardData.haDevices || [];
  const id = 'cast_' + c.id;
  const existing = dashboardData.haDevices.find(d => d.id === id);
  if (existing) {
    existing.entityId = c.entityId;
    existing.name = c.name;
  } else {
    dashboardData.haDevices.push({ id, domain: 'media_player', entityId: c.entityId, name: c.name });
  }
}

function uniqueCastEntityId(name, extra) {
  const base = 'media_player.cast_' + slugify(name, 'device');
  const taken = id => casts.some(c => c.entityId === id) || extra.includes(id) || (haStates && haStates[id]);
  let id = base;
  let n = 2;
  while (taken(id)) id = base + '_' + (n++);
  return id;
}

/** Asks the network for its Google Cast devices (a few seconds). */
async function findCasts() {
  const host = document.getElementById('castHost').value.trim();
  if (host && !/^[A-Za-z0-9.:-]{1,253}$/.test(host)) {
    showToast(I18N.t('web_dev_adtv_enter_ip'), 'error');
    return;
  }
  const btn = document.getElementById('castFindBtn');
  const out = document.getElementById('castFound');
  btn.disabled = true;
  btn.textContent = I18N.t('web_dev_cast_searching');
  out.innerHTML = '';
  document.getElementById('castAddRow').style.display = 'none';
  try {
    const res = await fetch('/cast-discover', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({ host }).toString()
    });
    const data = await res.json();
    if (!res.ok || data.error) throw new Error(data.error || 'HTTP ' + res.status);
    castFound = data.devices || [];
    out.innerHTML = castFound.map((c, i) => {
      const added = casts.some(x => x.id === c.id);
      return `<label style="display:flex;gap:8px;align-items:center;margin:6px 0">`
        + `<input type="checkbox" id="castPick${i}" ${added ? 'disabled' : 'checked'}>`
        + `<span><b>${atvEsc(c.name)}</b> · ${atvEsc(c.model || 'Google Cast')} · ${atvEsc(c.host)}`
        + `${added ? ' — ' + I18N.t('web_dev_already_added') : ''}</span></label>`;
    }).join('');
    const any = castFound.some(c => !casts.some(x => x.id === c.id));
    document.getElementById('castAddRow').style.display = any ? '' : 'none';
  } catch (e) {
    out.innerHTML = `<div class="hint">${atvEsc(I18N.t('web_dev_cast_failed', e.message))}</div>`;
  } finally {
    btn.disabled = false;
    btn.textContent = I18N.t('web_dev_cast_find_btn');
  }
}

/** Saves the devices ticked. */
async function addCasts() {
  const picked = castFound.filter((c, i) => {
    const box = document.getElementById('castPick' + i);
    return box && box.checked && !box.disabled;
  });
  if (!picked.length) return;
  const ids = [];
  const entries = picked.map(c => {
    const entityId = uniqueCastEntityId(c.name, ids);
    ids.push(entityId);
    return { id: c.id, name: c.name, entityId, host: c.host, port: c.port || 8009, model: c.model || '' };
  });
  casts = casts.concat(entries);
  entries.forEach(upsertCastHaDevice);
  await persistHaAndHubs();
  await saveHaDevicesSilently();
  closeDeviceForms();
  renderDevicesList();
  showToast(I18N.t('web_dev_cast_added', entries.length));
}

async function renameCast(id) {
  const c = casts.find(x => x.id === id);
  if (!c) return;
  const name = prompt(I18N.t('web_dev_zidoo_rename_prompt'), c.name);
  if (name === null || !name.trim()) return;
  c.name = name.trim(); // the entity id is kept, so existing cards keep working
  upsertCastHaDevice(c);
  await persistHaAndHubs();
  await saveHaDevicesSilently();
}

async function removeCast(id) {
  const c = casts.find(x => x.id === id);
  if (!c) return;
  if (!confirm(I18N.t('web_dev_confirm_remove_zidoo', c.name, c.entityId))) return;
  casts = casts.filter(x => x.id !== id);
  dashboardData.haDevices = (dashboardData.haDevices || []).filter(d => d.id !== 'cast_' + id);
  await persistHaAndHubs();
  await saveHaDevicesSilently();
}
