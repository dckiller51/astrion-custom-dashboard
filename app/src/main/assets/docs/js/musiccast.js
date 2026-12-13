// ---- Yamaha MusicCast devices (1.6.6, direct, no Home Assistant) ---------------------------
//
// The Devices page's MusicCast view: lists the devices and adds one by its IP address. No
// pairing: the remote asks its web API what answers there (POST /musiccast-check: its model and
// zones). Devices are saved with the other connection settings (`musiccast_*[]` rows of POST
// /save-connection, see persistHaAndHubs() in devices-page.js); each zone gets a haDevices catalog
// entry (`musiccast_<localId>`, `musiccast_<localId>_zone2`…) so every card picker lists it.
//
// Uses devices-page.js globals and helpers, as denon.js does.

/** A zone's entity id and name: the main zone's are the device's, another's get `_zone2` / " Zone2". */
function musicCastZoneEntity(d, zone) {
  return zone === 'main' ? d.entityId : d.entityId + '_' + zone;
}

function musicCastZoneName(d, zone) {
  return zone === 'main' ? d.name : d.name + ' ' + zone.charAt(0).toUpperCase() + zone.slice(1);
}

function renderMusicCasts() {
  const list = document.getElementById('musicCastList');
  if (!list) return;
  list.innerHTML = musicCasts.length
    ? musicCasts.map(d => {
        const e = haStates && haStates[d.entityId];
        const a = (e && e.attributes) || {};
        const now = [a.source, a.media_title].filter(Boolean).map(atvEsc).join(' · ');
        const zones = (d.zones || ['main']).filter(z => z !== 'main');
        const extra = zones.length ? ' · ' + zones.map(z => `<code>${atvEsc(musicCastZoneEntity(d, z))}</code>`).join(' ') : '';
        return deviceCardHtml({
          kind: 'audio',
          name: atvEsc(d.name),
          details: `${now ? now + ' · ' : ''}${atvEsc(d.host)} · <code>${atvEsc(d.entityId)}</code>${extra}`,
          badge: atvEsc(a.model || d.model || 'MusicCast'),
          state: musicCastStatus(d), tone: deviceStateTone(d.entityId),
          actions: `<span class="remove" style="color:#00E5FF" onclick="renameMusicCast('${atvEsc(d.localId)}')">✎</span> <span class="remove" onclick="removeMusicCast('${atvEsc(d.localId)}')">✕</span>`
        });
      }).join('')
    : `<div class="hint">${I18N.t('web_dev_list_no_musiccast')}</div>`;
}

/** "▶ playing" / "● on" / "○ off". */
function musicCastStatus(d) {
  const entity = haStates && haStates[d.entityId];
  if (!entity) return '';
  if (entity.state === 'playing') return I18N.t('web_dev_adtv_playing');
  return I18N.t(entity.state === 'off' ? 'web_dev_sky_off' : 'web_dev_adtv_on');
}

function openMusicCastForm() {
  document.getElementById('musicCastForm').style.display = '';
  document.getElementById('musicCastHost').value = '';
  document.getElementById('musicCastName').value = '';
  document.getElementById('musicCastForm').scrollIntoView({ behavior: 'smooth', block: 'center' });
  document.getElementById('musicCastHost').focus();
}

/** One catalog entry per zone. */
function upsertMusicCastHaDevices(d) {
  dashboardData.haDevices = dashboardData.haDevices || [];
  (d.zones || ['main']).forEach(z => {
    const id = 'musiccast_' + d.localId + (z === 'main' ? '' : '_' + z);
    const entityId = musicCastZoneEntity(d, z);
    const name = musicCastZoneName(d, z);
    const existing = dashboardData.haDevices.find(x => x.id === id);
    if (existing) {
      existing.entityId = entityId;
      existing.name = name;
    } else {
      dashboardData.haDevices.push({ id, domain: 'media_player', entityId, name });
    }
  });
}

function uniqueMusicCastEntityId(name) {
  const base = 'media_player.musiccast_' + slugify(name, 'device');
  const taken = id => musicCasts.some(d => d.entityId === id) || (haStates && haStates[id]);
  let id = base;
  let n = 2;
  while (taken(id)) id = base + '_' + (n++);
  return id;
}

async function addMusicCast() {
  const host = document.getElementById('musicCastHost').value.trim();
  if (!/^[A-Za-z0-9.:-]{1,253}$/.test(host)) {
    showToast(I18N.t('web_dev_adtv_enter_ip'), 'error');
    return;
  }
  if (musicCasts.some(d => d.host === host)) {
    showToast(I18N.t('web_dev_already_added'), 'error');
    return;
  }
  const btn = document.getElementById('musicCastAddBtn');
  btn.disabled = true;
  btn.textContent = I18N.t('web_dev_contacting', host);
  try {
    const res = await fetch('/musiccast-check', {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({ host }).toString()
    });
    const data = await res.json();
    if (!res.ok || data.error) throw new Error(data.error || 'HTTP ' + res.status);
    const name = document.getElementById('musicCastName').value.trim() || data.model || 'MusicCast';
    const entry = {
      localId: slugify(name, 'musiccast') + '_' + Date.now().toString(36),
      name,
      entityId: uniqueMusicCastEntityId(name),
      host,
      model: data.model || '',
      zones: Array.isArray(data.zones) && data.zones.length ? data.zones : ['main']
    };
    musicCasts = musicCasts.concat(entry);
    upsertMusicCastHaDevices(entry);
    await persistHaAndHubs();
    await saveHaDevicesSilently();
    closeDeviceForms();
    renderDevicesList();
    showToast(I18N.t('web_dev_musiccast_added', data.model || 'MusicCast', entry.entityId));
  } catch (e) {
    showToast(I18N.t('web_dev_musiccast_failed', e.message), 'error');
  } finally {
    btn.disabled = false;
    btn.textContent = I18N.t('web_dev_sky_add_btn');
  }
}

async function renameMusicCast(localId) {
  const d = musicCasts.find(x => x.localId === localId);
  if (!d) return;
  const name = prompt(I18N.t('web_dev_zidoo_rename_prompt'), d.name);
  if (name === null || !name.trim()) return;
  d.name = name.trim(); // the entity ids are kept, so existing cards keep working
  upsertMusicCastHaDevices(d);
  await persistHaAndHubs();
  await saveHaDevicesSilently();
  renderMusicCasts();
}

async function removeMusicCast(localId) {
  const d = musicCasts.find(x => x.localId === localId);
  if (!d) return;
  if (!confirm(I18N.t('web_dev_confirm_remove_zidoo', d.name, d.entityId))) return;
  musicCasts = musicCasts.filter(x => x.localId !== localId);
  const prefix = 'musiccast_' + localId;
  dashboardData.haDevices = (dashboardData.haDevices || []).filter(x => x.id !== prefix && !x.id.startsWith(prefix + '_zone'));
  await persistHaAndHubs();
  await saveHaDevicesSilently();
  renderMusicCasts();
  renderDirectCounts();
}
