// ---- Jellyfin server (1.6.7) ----------------------------------------------------------------
//
// The Jellyfin server, its API key and the user whose library is browsed, kept on the remote
// (GET/POST /jellyfin, web/JellyfinRoutes.kt) rather than in dashboard.json; the key is never sent
// back to the page. The remote then follows the server's client apps: each one that can be
// remote-controlled becomes media_player.jellyfin_<name>, listed here once seen.

let jellyfinState = { configured: false, host: '', user: '', clients: [] };
let jellyfinUsers = [];

function jfEsc(v) {
  return String(v == null ? '' : v).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');
}

async function loadJellyfinServer() {
  try {
    const res = await fetch('/jellyfin');
    if (res.ok) jellyfinState = await res.json();
  } catch (e) { /* the remote didn't answer: shown as not set */ }
  renderJellyfinServer();
}

function renderJellyfinServer() {
  const tile = document.getElementById('tileJellyfinCount');
  if (tile) tile.textContent = jellyfinState.configured ? (jellyfinState.host || '✓') : I18N.t('web_plexdev_tile_off');
  const box = document.getElementById('jellyfinServerBox');
  if (!box) return;
  const users = jellyfinUsers.length
    ? jellyfinUsers
    : (jellyfinState.user ? [{ id: jellyfinState.user, name: jellyfinState.user }] : []);
  const clients = jellyfinState.clients || [];
  box.innerHTML = `
    <p class="hint">${I18N.t('web_jf_intro')}</p>
    <label for="jfHost">${I18N.t('web_jf_host')}</label>
    <input type="text" id="jfHost" value="${jfEsc(jellyfinState.host)}" placeholder="http://192.168.1.10:8096">
    <label for="jfKey">${I18N.t('web_jf_key')}</label>
    <input type="password" id="jfKey" autocomplete="off" placeholder="${jfEsc(I18N.t(jellyfinState.configured ? 'web_tmdb_token_saved' : 'web_jf_key_ph'))}">
    <div class="hint">${I18N.t('web_jf_key_help')}</div>
    <label for="jfUser">${I18N.t('web_jf_user')}</label>
    <select id="jfUser">
      ${users.length ? users.map(u => `<option value="${jfEsc(u.id)}"${u.id === jellyfinState.user ? ' selected' : ''}>${jfEsc(u.name)}</option>`).join('')
        : `<option value="">${I18N.t('web_jf_user_test_first')}</option>`}
    </select>
    <div class="btn-row" style="margin-top:10px">
      <button type="button" class="secondary" onclick="testJellyfinServer()">${I18N.t('web_plexdev_test')}</button>
      <button type="button" onclick="saveJellyfinServer()">${I18N.t('web_tmdb_save')}</button>
      ${jellyfinState.configured ? `<button type="button" class="secondary" onclick="removeJellyfinServer()">${I18N.t('web_tmdb_remove')}</button>` : ''}
    </div>
    <div id="jfStatus" class="hint"></div>
    <h3 class="subsection-title">${I18N.t('web_jf_clients')}</h3>
    <div class="hint">${clients.length
      ? clients.map(c => `${jfEsc(c.name)}${c.app ? ' · ' + jfEsc(c.app) : ''} · <code>${jfEsc(c.entityId)}</code>`).join('<br>')
      : I18N.t('web_jf_no_clients')}</div>
    <div class="hint" style="margin-top:6px">${I18N.t('web_jf_clients_hint')}</div>`;
}

async function postJellyfin(path, params) {
  const res = await fetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams(params).toString()
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok || data.error) throw new Error(data.error || 'HTTP ' + res.status);
  return data;
}

function jellyfinFormParams() {
  const params = { host: document.getElementById('jfHost').value.trim() };
  const key = document.getElementById('jfKey').value.trim();
  if (key) params.key = key;
  const user = document.getElementById('jfUser').value;
  if (user) params.user = user;
  return params;
}

async function testJellyfinServer() {
  const out = document.getElementById('jfStatus');
  out.textContent = '…';
  const params = jellyfinFormParams();
  try {
    const data = await postJellyfin('/jellyfin-test', params);
    jellyfinUsers = (data.users || []).sort((a, b) => (b.admin === true) - (a.admin === true));
    if (!params.user && jellyfinUsers.length) params.user = jellyfinUsers[0].id;
    jellyfinState = Object.assign({}, jellyfinState, { host: params.host, user: params.user || jellyfinState.user });
    const typedKey = document.getElementById('jfKey').value;
    renderJellyfinServer();
    document.getElementById('jfKey').value = typedKey;
    document.getElementById('jfStatus').textContent = I18N.t('web_jf_test_ok', data.name || 'Jellyfin');
  } catch (e) {
    out.textContent = '⚠ ' + e.message;
  }
}

async function saveJellyfinServer() {
  try {
    jellyfinState = await postJellyfin('/jellyfin', jellyfinFormParams());
    renderJellyfinServer();
    document.getElementById('jfStatus').textContent = I18N.t('web_plexdev_saved');
  } catch (e) {
    document.getElementById('jfStatus').textContent = '⚠ ' + e.message;
  }
}

async function removeJellyfinServer() {
  try {
    jellyfinState = await postJellyfin('/jellyfin', { host: '', key: '', user: '' });
    jellyfinUsers = [];
    renderJellyfinServer();
  } catch (e) {
    document.getElementById('jfStatus').textContent = '⚠ ' + e.message;
  }
}

I18N.ready.then(loadJellyfinServer);
