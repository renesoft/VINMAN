const $ = s => document.querySelector(s);
const $$ = s => [...document.querySelectorAll(s)];
const esc = v => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const list = s => s.split(/[,\s|]+/).filter(Boolean);
const days = s => list(s).map(Number).filter(d => d >= 1 && d <= 7);
const RULES = ['allowWmi', 'denyWmi', 'allowBrand', 'denyBrand'];
let state, profileId = null, editing = null, selected = new Set();
let clockDelta = 0, clockOffset = 0;
let batchActive = false;
let nextBusy = false;
const ALWAYS = {hourlyLimit: 0, workFrom: '00:00', workTo: '00:00', workDays: [1, 2, 3, 4, 5, 6, 7]};
const isAlways = a => !a.hourlyLimit && a.workFrom === a.workTo && new Set(a.workDays).size === 7;
const limitReached = (a, used) => a.hourlyLimit > 0 && used >= a.hourlyLimit;

// свёрнутые блоки запоминаются в браузере
const COLLAPSE_KEY = 'vinman.collapsed';
let collapsed = new Set();
try { collapsed = new Set(JSON.parse(localStorage.getItem(COLLAPSE_KEY)) || []); } catch (e) { console.warn('VINMAN: хранилище браузера недоступно', e); }
const groupKey = login => JSON.stringify([profileId, login]);
function saveCollapsed() {
  try { localStorage.setItem(COLLAPSE_KEY, JSON.stringify([...collapsed])); } catch (e) { console.warn('VINMAN: хранилище браузера недоступно', e); }
}

function syncClock(server) {
  clockDelta = server.epochMillis - Date.now();
  clockOffset = server.offsetSeconds * 1000;
  const min = Math.abs(server.offsetSeconds / 60);
  $('#serverZone').textContent = `${server.zone}, UTC${server.offsetSeconds < 0 ? '−' : '+'}${Math.floor(min / 60)}${min % 60 ? ':' + String(min % 60).padStart(2, '0') : ''}`;
  tick();
}
function tick() {
  if (!state) return;
  const iso = new Date(Date.now() + clockDelta + clockOffset).toISOString();
  $$('.serverTime').forEach(el => el.textContent = `${iso.slice(8, 10)}.${iso.slice(5, 7)} ${iso.slice(11, 19)}`);
}

window.addEventListener('error', e => console.error('VINMAN: ошибка скрипта', e.error || e.message, `${e.filename}:${e.lineno}`));
window.addEventListener('unhandledrejection', e => console.error('VINMAN: необработанная ошибка', e.reason));

async function api(path, method = 'GET', body) {
  const res = await fetch('/api' + path, {method, headers: body ? {'Content-Type': 'application/json'} : {}, body: body && JSON.stringify(body)});
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; }
  catch (e) { console.error(`VINMAN: ${method} /api${path}: ответ не JSON (${res.status})`, text); throw e; }
  if (!res.ok) {
    console.error(`VINMAN: ${method} /api${path} -> ${res.status}`, data);
    throw new Error(data?.message || data?.error || res.status);
  }
  return data;
}
function toast(msg, bad) {
  const t = $('#toast');
  t.textContent = msg;
  t.className = 'show' + (bad ? ' bad' : '');
  clearTimeout(t.timer);
  t.timer = setTimeout(() => t.className = '', 4500);
}
const guard = fn => async e => { try { await fn(e); } catch (err) { console.error('VINMAN:', err); toast(err.message, true); } };
const current = () => state.profiles.find(p => p.profile.id === profileId);

async function load() {
  state = await api('/state');
  syncClock(state.server);
  if (!current()) profileId = state.profiles[0]?.profile.id ?? null;
  render();
}

function render() {
  $('#profileSelect').innerHTML = state.profiles.map(p => `<option value="${esc(p.profile.id)}">${esc(p.profile.name)}</option>`).join('') || '<option>— нет —</option>';
  $('#profileSelect').value = profileId ?? '';
  const view = current(), p = view?.profile, f = $('#profileForm');
  f.reset();
  if (p) {
    for (const k of ['name', 'pool', 'cacheId', 'jsonFormat']) f[k].value = p[k];
    for (const k of RULES) f[k].value = p.rules[k].join(', ');
  }
  $('#accountsCard').hidden = !p;
  $('#deleteProfile').hidden = !p;
  $('#cloneProfile').hidden = !p;
  $('#testSelect').disabled = !p;
  $('#next').disabled = !p || batchActive || nextBusy;
  const acc = view?.accounts ?? [];
  selected = new Set([...selected].filter(id => acc.some(a => a.account.id === id)));
  renderLive(acc);
  const s = state.settings;
  for (const el of $('#settingsForm').elements) {
    if (!el.name) continue;
    const [a, b] = el.name.split('.');
    el.value = b ? s[a][b] : s[a];
  }
}

// счётчики и таблица; формы не трогаются, поэтому можно обновлять по таймеру
function renderLive(acc) {
  const active = acc.filter(a => a.account.enabled);
  const plan = active.some(a => !a.account.hourlyLimit) ? '∞' : active.reduce((s, a) => s + a.account.hourlyLimit, 0);
  const used = active.reduce((s, a) => s + a.used, 0);
  $('#stats').innerHTML = [['Аккаунтов включено', `${active.length} / ${acc.length}`],
    ['Сейчас в рабочем окне', active.filter(a => a.working).length],
    ['Лимит в час', plan], ['Выдано за этот час', used]]
    .map(([k, v]) => `<div class="stat"><span>${k}</span><b>${v}</b></div>`).join('');
  renderAccounts(acc);
}

function accountRow({account: a, key, used, intervalSeconds, working}) {
  const rules = [['WMI ✓', a.rules.allowWmi], ['WMI ✗', a.rules.denyWmi], ['BRAND ✓', a.rules.allowBrand], ['BRAND ✗', a.rules.denyBrand]]
    .filter(r => r[1].length).map(r => `<div>${r[0]}: ${esc(r[1].join(', '))}</div>`).join('') || '<span class="muted">без ограничений</span>';
  const status = !a.enabled ? '<span class="pill">выключен</span>' : limitReached(a, used) ? '<span class="pill wait">лимит</span>'
    : working ? '<span class="pill on">работает</span>' : '<span class="pill wait">вне окна</span>';
  const pace = intervalSeconds ? `1 код / ~${intervalSeconds >= 60 ? Math.round(intervalSeconds / 60) + ' мин' : intervalSeconds + ' сек'}` : 'без лимита';
  const hours = a.workFrom === a.workTo ? 'круглосуточно' : `${esc(a.workFrom)}–${esc(a.workTo)}`;
  return `<tr>
    <td><input type="checkbox" data-id="${esc(a.id)}" ${selected.has(a.id) ? 'checked' : ''}></td>
    <td><b>${esc(key)}</b><div class="muted small">${esc(a.login)} · ${esc(a.accountName)}</div></td>
    <td>${esc(a.proxy) || '—'}</td><td class="small">${rules}</td>
    <td>${hours}<div class="muted small">дни ${esc(a.workDays.join(''))} · ${pace}</div></td>
    <td>${used} / ${a.hourlyLimit || '∞'}</td><td>${status}</td>
    <td><button class="ghost" data-edit="${esc(a.id)}">Изменить</button></td></tr>`;
}

function groupByLogin(acc) {
  const groups = new Map();
  for (const view of acc) {
    const login = view.account.login;
    if (!groups.has(login)) groups.set(login, []);
    groups.get(login).push(view);
  }
  return groups;
}

function renderAccounts(acc) {
  $('#accounts').innerHTML = [...groupByLogin(acc)].map(([login, items]) => {
    const closed = collapsed.has(groupKey(login));
    const working = items.filter(x => x.account.enabled && x.working && !limitReached(x.account, x.used)).length;
    const used = items.reduce((s, x) => s + x.used, 0);
    const head = `<tr class="group" data-toggle="${esc(login)}">
      <td><input type="checkbox" data-group="${esc(login)}"></td>
      <td colspan="7"><button type="button" class="toggle" aria-expanded="${!closed}">${closed ? '▶' : '▼'} ${esc(login)}</button>
        <span class="muted small">аккаунтов: ${items.length} · работают: ${working} · за этот час: ${used}</span></td></tr>`;
    return head + (closed ? '' : items.map(accountRow).join(''));
  }).join('') || '<tr><td colspan="8" class="muted">Аккаунтов пока нет: добавьте вручную или импортируйте CSV.</td></tr>';
  updateBulk();
}
function updateBulk() {
  $('#bulk').hidden = !selected.size;
  $('#selectedCount').textContent = `Выбрано: ${selected.size}`;
  const acc = current()?.accounts ?? [];
  $('#all').checked = acc.length > 0 && selected.size === acc.length;
  const groups = groupByLogin(acc);
  $$('[data-group]').forEach(box => {
    const items = groups.get(box.dataset.group) ?? [];
    const n = items.filter(x => selected.has(x.account.id)).length;
    box.checked = n > 0 && n === items.length;
    box.indeterminate = n > 0 && n < items.length;
  });
}

const steps = items => items.map((s, i) => `<div class="step"><b>${i + 1}. ${esc(s.title)}</b><small>${esc(s.source)}</small><pre class="code">${esc(s.sql)}</pre></div>`).join('');

let pendingUrl = null, pendingApply = null;

function clearResult() {
  pendingUrl = null;
  pendingApply = null;
  $('#responseCard').hidden = true;
  $('#applyCard').hidden = true;
  $('#applyStatus').hidden = true;
  $('#applyDb').disabled = false;
  $('#applyDb').textContent = 'Занести в базу';
  $('#callApi').disabled = false;
  $('#callApi').textContent = 'Вызвать API';
  $('#vin').textContent = '—';
  $('#vinMeta').textContent = 'Нажмите «Получить VIN»';
  for (const id of ['status', 'apiCard', 'beforeCard', 'outcomeCard', 'executedCard', 'skippedCard']) $('#' + id).hidden = true;
}
function showResult(r) {
  clearResult();
  if (r.entry) {
    $('#vin').textContent = r.entry.vin;
    $('#vinMeta').textContent = `brand: ${r.entry.brand ?? '—'} · catalog: ${r.entry.catalog ?? '—'} · priority: ${r.entry.priority} · попыток: ${r.entry.try_count}`;
  }
  const st = $('#status');
  st.hidden = false;
  st.textContent = r.message;
  st.className = 'notice' + (r.status === 'ok' ? '' : ' warn');
  if (r.apiUrl) { pendingUrl = r.apiUrl; $('#apiCard').hidden = false; $('#apiUrl').textContent = r.apiUrl; }
  if (r.before.length) { $('#beforeCard').hidden = false; $('#before').innerHTML = steps(r.before); }
  if (r.outcomes.length) {
    $('#outcomeCard').hidden = false;
    $('#tabs').innerHTML = r.outcomes.map((o, i) => `<button data-i="${i}">${esc(o.title)}</button>`).join('');
    const open = i => {
      const o = r.outcomes[i];
      $$('#tabs button').forEach((b, n) => b.classList.toggle('active', n === i));
      $('#outcome').innerHTML = `<p>${esc(o.note)}</p>${steps(o.steps)}<div class="step"><b>Строка лога</b><small>log/log.txt</small><pre class="code wrap">${esc(o.log)}</pre></div>`;
    };
    $$('#tabs button').forEach(b => b.onclick = () => open(+b.dataset.i));
    open(0);
  }
  if (r.executed.length) { $('#executedCard').hidden = false; $('#executed').innerHTML = steps(r.executed); }
  if (r.skipped.length) { $('#skippedCard').hidden = false; $('#skipped').innerHTML = r.skipped.map(s => `<li>${esc(s)}</li>`).join(''); }
}

$$('nav button').forEach(b => b.onclick = () => {
  $$('nav button').forEach(x => x.classList.toggle('active', x === b));
  for (const p of ['run', 'profiles', 'settings', 'proxy']) $('#page-' + p).hidden = p !== b.dataset.page;
  $('#title').textContent = b.textContent;
});
$('#profileSelect').onchange = e => { profileId = e.target.value; selected.clear(); clearResult(); $('#sampleCard').hidden = true; render(); };

$('#next').onclick = guard(async () => {
  const btn = $('#next');
  nextBusy = true;
  btn.disabled = true;
  try { showResult(await api(`/profiles/${profileId}/next-vin`, 'POST')); await load(); }
  finally { nextBusy = false; btn.disabled = !profileId || batchActive; }
});
$('#copyApi').onclick = guard(async () => { await navigator.clipboard.writeText($('#apiUrl').textContent); toast('Скопировано'); });

$('#callApi').onclick = guard(async () => {
  const url = pendingUrl, btn = $('#callApi');
  if (!url) return;
  btn.disabled = true;
  btn.textContent = 'Ждём ответ…';
  let r;
  try { r = await api('/call-api', 'POST', {url}); }
  catch (e) {
    if (pendingUrl === url) { btn.disabled = false; btn.textContent = 'Вызвать API'; }
    throw e;
  }
  r.log.forEach(line => console.log(line));
  if (pendingUrl !== url) return; // уже получен другой VIN
  btn.textContent = 'Выполнен';
  $('#responseCard').hidden = false;
  $('#responseStatus').textContent = r.message;
  $('#responseStatus').className = 'notice' + (r.outcome === 'ok' ? '' : ' bad');
  $('#responseLog').textContent = r.log.join('\n');
  $('#responseBodyBox').hidden = !r.body;
  $('#responseBody').textContent = r.body;
  // образцы запросов заменяются точным планом по этому ответу
  $('#beforeCard').hidden = true;
  $('#outcomeCard').hidden = true;
  if (r.applyId) {
    pendingApply = r.applyId;
    $('#applyCard').hidden = false;
    $('#applySteps').innerHTML = steps(r.plan);
  }
});

$('#applyDb').onclick = guard(async () => {
  const id = pendingApply, btn = $('#applyDb'), status = $('#applyStatus');
  if (!id) return;
  btn.disabled = true;
  btn.textContent = 'Записываем…';
  try {
    const r = await api('/apply', 'POST', {id});
    toast(r.message);
    if (pendingApply !== id) return;
    pendingApply = null;
    btn.textContent = 'Занесено';
    status.textContent = r.message;
    status.className = 'notice';
    status.hidden = false;
  } catch (e) {
    if (pendingApply === id) {
      btn.disabled = false;
      btn.textContent = 'Занести в базу';
      status.textContent = e.message;
      status.className = 'notice bad';
      status.hidden = false;
    }
    throw e;
  }
});

$('#cloneProfile').onclick = guard(async () => {
  const r = await api(`/profiles/${profileId}/clone`, 'POST');
  profileId = r.id; selected.clear(); clearResult(); $('#sampleCard').hidden = true; await load();
  toast('Конфигурация склонирована');
});

$('#testSelect').onclick = guard(async () => {
  const btn = $('#testSelect'), id = profileId;
  btn.disabled = true;
  try {
    const r = await api(`/profiles/${id}/sample`, 'POST');
    if (id !== profileId) return;
    const cols = r.rows.length ? Object.keys(r.rows[0]) : [];
    $('#sampleCard').hidden = false;
    $('#sampleInfo').textContent = `Найдено: ${r.rows.length} из 100. ${r.note}. Порядок внутри приоритета случайный. База не меняется.`;
    $('#sampleSql').textContent = r.sql;
    $('#sampleHead').innerHTML = `<tr><th>#</th>${cols.map(c => `<th>${esc(c)}</th>`).join('')}</tr>`;
    $('#sampleRows').innerHTML = r.rows.map((row, i) => `<tr><td>${i + 1}</td>${cols.map(c => `<td>${esc(row[c] ?? '—')}</td>`).join('')}</tr>`).join('');
  } finally { btn.disabled = !profileId; }
});
$('#sampleClose').onclick = () => { $('#sampleCard').hidden = true; };

$('#newProfile').onclick = guard(async () => {
  const r = await api('/profiles', 'POST', {name: 'Конфигурация ' + (state.profiles.length + 1)});
  profileId = r.id; selected.clear(); clearResult(); await load();
});
$('#deleteProfile').onclick = guard(async () => {
  if (!confirm('Удалить конфигурацию вместе с аккаунтами?')) return;
  await api('/profiles/' + profileId, 'DELETE');
  profileId = null; selected.clear(); clearResult(); await load();
});
$('#profileForm').onsubmit = guard(async e => {
  e.preventDefault();
  if (!profileId) return toast('Сначала создайте конфигурацию кнопкой «+ Новая»', true);
  const f = e.target;
  await api('/profiles/' + profileId, 'PUT', {name: f.elements.namedItem('name').value, pool: f.pool.value.trim(), cacheId: f.cacheId.value.trim(), jsonFormat: f.jsonFormat.value.trim(),
    rules: Object.fromEntries(RULES.map(k => [k, list(f[k].value)]))});
  await load(); toast('Конфигурация сохранена');
});

function openAccount(view) {
  const a = view?.account ?? {login: '', accountName: '', password: '', proxy: '', postfix: '', enabled: true, hourlyLimit: 3,
    workFrom: '08:00', workTo: '20:00', workDays: [1, 2, 3, 4, 5, 6, 7], rules: {allowWmi: [], denyWmi: [], allowBrand: [], denyBrand: []}};
  editing = a.id ?? null;
  const f = $('#accountForm');
  for (const k of ['login', 'accountName', 'password', 'proxy', 'postfix', 'hourlyLimit', 'workFrom', 'workTo']) f.elements.namedItem(k).value = a[k];
  f.workDays.value = a.workDays.join(',');
  for (const k of RULES) f[k].value = a.rules[k].join(', ');
  f.enabled.checked = a.enabled;
  f.elements.namedItem('always').checked = isAlways(a);
  lockSchedule(isAlways(a));
  $('#accountDialog').showModal();
}
$('#addAccount').onclick = () => openAccount();
function lockSchedule(on) {
  for (const k of ['hourlyLimit', 'workFrom', 'workTo', 'workDays']) $('#accountForm').elements.namedItem(k).readOnly = on;
}
$('#accountForm').elements.namedItem('always').onchange = e => {
  const on = e.target.checked;
  const v = on ? ALWAYS : {hourlyLimit: 3, workFrom: '08:00', workTo: '20:00', workDays: ALWAYS.workDays};
  const f = $('#accountForm');
  for (const k of ['hourlyLimit', 'workFrom', 'workTo']) f.elements.namedItem(k).value = v[k];
  f.elements.namedItem('workDays').value = v.workDays.join(',');
  lockSchedule(on);
};
$('#saveAccount').onclick = guard(async () => {
  const f = $('#accountForm');
  if (!f.reportValidity()) return;
  const v = k => f.elements.namedItem(k).value;
  await api(`/profiles/${profileId}/accounts`, 'POST', {id: editing, login: v('login').trim(), accountName: v('accountName').trim(),
    password: v('password'), proxy: v('proxy').trim(), postfix: v('postfix').trim(), enabled: f.enabled.checked,
    hourlyLimit: +v('hourlyLimit'), workFrom: v('workFrom'), workTo: v('workTo'), workDays: days(v('workDays')),
    rules: Object.fromEntries(RULES.map(k => [k, list(v(k))]))});
  $('#accountDialog').close(); await load(); toast('Аккаунт сохранён');
});
$('#accounts').onclick = e => {
  const id = e.target.dataset.edit;
  if (id) return openAccount(current().accounts.find(a => a.account.id === id));
  const row = e.target.closest('[data-toggle]');
  if (!row || e.target.matches('input')) return;
  const key = groupKey(row.dataset.toggle);
  collapsed.has(key) ? collapsed.delete(key) : collapsed.add(key);
  saveCollapsed();
  renderAccounts(current().accounts);
};
const setAllCollapsed = on => {
  for (const login of groupByLogin(current()?.accounts ?? []).keys()) on ? collapsed.add(groupKey(login)) : collapsed.delete(groupKey(login));
  saveCollapsed();
  renderAccounts(current()?.accounts ?? []);
};
$('#expandAll').onclick = () => setAllCollapsed(false);
$('#collapseAll').onclick = () => setAllCollapsed(true);
$('#accounts').onchange = e => {
  const login = e.target.dataset.group;
  if (login !== undefined) {
    for (const x of current().accounts) {
      if (x.account.login !== login) continue;
      e.target.checked ? selected.add(x.account.id) : selected.delete(x.account.id);
    }
    return renderAccounts(current().accounts);
  }
  const id = e.target.dataset.id;
  if (!id) return;
  e.target.checked ? selected.add(id) : selected.delete(id);
  updateBulk();
};
$('#all').onchange = e => {
  selected = new Set(e.target.checked ? current().accounts.map(a => a.account.id) : []);
  renderAccounts(current().accounts);
};
const bulk = async patch => { await api(`/profiles/${profileId}/bulk`, 'POST', {ids: [...selected], ...patch}); await load(); toast('Готово'); };
$('#bApply').onclick = guard(async () => {
  const patch = {};
  if ($('#bLimit').value !== '') patch.hourlyLimit = +$('#bLimit').value;
  if ($('#bFrom').value) patch.workFrom = $('#bFrom').value;
  if ($('#bTo').value) patch.workTo = $('#bTo').value;
  if ($('#bDays').value.trim()) patch.workDays = days($('#bDays').value);
  if ($('#bPostfix').value.trim()) patch.postfix = $('#bPostfix').value.trim();
  await bulk(patch);
});
$$('[data-bulk]').forEach(b => b.onclick = guard(async () => {
  const kind = b.dataset.bulk;
  if (kind === 'delete' && !confirm(`Удалить аккаунты: ${selected.size}?`)) return;
  await bulk({always: ALWAYS, enable: {enabled: true}, disable: {enabled: false}, reset: {resetCounters: true}, delete: {delete: true}}[kind]);
}));

$('#openCsv').onclick = () => { $('#csvText').value = ''; $('#csvFile').value = ''; $('#csvDialog').showModal(); };
$('#csvFile').onchange = guard(async e => { if (e.target.files[0]) $('#csvText').value = await e.target.files[0].text(); });
$('#importCsv').onclick = guard(async () => {
  const r = await api(`/profiles/${profileId}/import`, 'POST', {text: $('#csvText').value});
  $('#csvDialog').close(); await load();
  toast(`Добавлено: ${r.added}, обновлено: ${r.updated}${r.errors.length ? '. ' + r.errors.join('; ') : ''}`, r.errors.length > 0);
});
$$('[data-close]').forEach(b => b.onclick = () => b.closest('dialog').close());

function readSettings() {
  const s = {db: {}, api: {}};
  for (const el of $('#settingsForm').elements) {
    if (!el.name) continue;
    const [a, b] = el.name.split('.');
    const value = el.type === 'number' ? +el.value : el.value;
    if (b) s[a][b] = value; else s[a] = value;
  }
  return s;
}
$('#settingsForm').onsubmit = guard(async e => { e.preventDefault(); await api('/settings', 'PUT', readSettings()); await load(); toast('Настройки сохранены'); });
$('#testDb').onclick = guard(async () => toast((await api('/settings/test-db', 'POST', readSettings().db)).message));

guard(load)();
setInterval(tick, 1000);
// раз в 30 секунд обновляем время, счётчики и статусы
setInterval(async () => {
  if (!state || document.hidden) return;
  try {
    state = await api('/state');
    syncClock(state.server);
    renderLive(current()?.accounts ?? []);
  } catch (e) { console.error('VINMAN: не удалось обновить данные', e); }
}, 30000);
