const $ = s => document.querySelector(s);
const $$ = s => [...document.querySelectorAll(s)];
const esc = v => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const list = s => s.split(/[,\s|]+/).filter(Boolean);
const days = s => list(s).map(Number).filter(d => d >= 1 && d <= 7);
const RULES = ['allowWmi', 'denyWmi', 'allowBrand', 'denyBrand'];
let state, profileId = null, editing = null, selected = new Set();

async function api(path, method = 'GET', body) {
  const res = await fetch('/api' + path, {method, headers: body ? {'Content-Type': 'application/json'} : {}, body: body && JSON.stringify(body)});
  const text = await res.text();
  const data = text ? JSON.parse(text) : null;
  if (!res.ok) throw new Error(data?.message || data?.error || res.status);
  return data;
}
function toast(msg, bad) {
  const t = $('#toast');
  t.textContent = msg;
  t.className = 'show' + (bad ? ' bad' : '');
  clearTimeout(t.timer);
  t.timer = setTimeout(() => t.className = '', 4500);
}
const guard = fn => async e => { try { await fn(e); } catch (err) { toast(err.message, true); } };
const current = () => state.profiles.find(p => p.profile.id === profileId);

async function load() {
  state = await api('/state');
  if (!current()) profileId = state.profiles[0]?.profile.id ?? null;
  render();
}

function render() {
  $('#profileSelect').innerHTML = state.profiles.map(p => `<option value="${esc(p.profile.id)}">${esc(p.profile.name)}</option>`).join('') || '<option>— нет —</option>';
  $('#profileSelect').value = profileId ?? '';
  const view = current(), p = view?.profile, f = $('#profileForm');
  f.reset();
  if (p) {
    for (const k of ['name', 'pool', 'cacheId', 'timezone']) f[k].value = p[k];
    for (const k of RULES) f[k].value = p.rules[k].join(', ');
    f.respectPause.checked = p.respectPause;
  }
  $('#accountsCard').hidden = !p;
  $('#deleteProfile').hidden = !p;
  $('#next').disabled = !p;
  const acc = view?.accounts ?? [];
  selected = new Set([...selected].filter(id => acc.some(a => a.account.id === id)));
  const active = acc.filter(a => a.account.enabled);
  const plan = active.reduce((s, a) => s + a.account.dailyLimit, 0);
  const used = active.reduce((s, a) => s + a.used, 0);
  $('#stats').innerHTML = [['Аккаунтов включено', `${active.length} / ${acc.length}`],
    ['Сейчас в рабочем окне', active.filter(a => a.working).length],
    ['План на день', plan], ['Выдано сегодня', used]]
    .map(([k, v]) => `<div class="stat"><span>${k}</span><b>${v}</b></div>`).join('');
  renderAccounts(acc);
  const s = state.settings;
  for (const el of $('#settingsForm').elements) {
    if (!el.name) continue;
    const [a, b] = el.name.split('.');
    el.value = b ? s[a][b] : s[a];
  }
}

function renderAccounts(acc) {
  $('#accounts').innerHTML = acc.map(({account: a, key, used, intervalSeconds, working}) => {
    const rules = [['WMI ✓', a.rules.allowWmi], ['WMI ✗', a.rules.denyWmi], ['BRAND ✓', a.rules.allowBrand], ['BRAND ✗', a.rules.denyBrand]]
      .filter(r => r[1].length).map(r => `<div>${r[0]}: ${esc(r[1].join(', '))}</div>`).join('') || '<span class="muted">без ограничений</span>';
    const status = !a.enabled ? '<span class="pill">выключен</span>' : used >= a.dailyLimit ? '<span class="pill wait">лимит</span>'
      : working ? '<span class="pill on">работает</span>' : '<span class="pill wait">вне окна</span>';
    const pace = intervalSeconds ? `1 код / ~${intervalSeconds >= 60 ? Math.round(intervalSeconds / 60) + ' мин' : intervalSeconds + ' сек'}` : '—';
    return `<tr>
      <td><input type="checkbox" data-id="${esc(a.id)}" ${selected.has(a.id) ? 'checked' : ''}></td>
      <td><b>${esc(key)}</b><div class="muted small">${esc(a.login)} · ${esc(a.accountName)}</div></td>
      <td>${esc(a.proxy) || '—'}</td><td class="small">${rules}</td>
      <td>${esc(a.workFrom)}–${esc(a.workTo)}<div class="muted small">дни ${esc(a.workDays.join(''))} · ${pace}</div></td>
      <td>${used} / ${a.dailyLimit}</td><td>${status}</td>
      <td><button class="ghost" data-edit="${esc(a.id)}">Изменить</button></td></tr>`;
  }).join('') || '<tr><td colspan="8" class="muted">Аккаунтов пока нет: добавьте вручную или импортируйте CSV.</td></tr>';
  updateBulk();
}
function updateBulk() {
  $('#bulk').hidden = !selected.size;
  $('#selectedCount').textContent = `Выбрано: ${selected.size}`;
  const total = current()?.accounts.length ?? 0;
  $('#all').checked = total > 0 && selected.size === total;
}

const steps = items => items.map((s, i) => `<div class="step"><b>${i + 1}. ${esc(s.title)}</b><small>${esc(s.source)}</small><pre class="code">${esc(s.sql)}</pre></div>`).join('');

function clearResult() {
  $('#vin').textContent = '—';
  $('#vinMeta').textContent = 'Нажмите «Получить VIN»';
  for (const id of ['status', 'apiCard', 'beforeCard', 'outcomeCard', 'executedCard', 'skippedCard']) $('#' + id).hidden = true;
}
function showResult(r) {
  clearResult();
  if (r.entry) {
    $('#vin').textContent = r.entry.vin;
    $('#vinMeta').textContent = `brand: ${r.entry.brand} · catalog: ${r.entry.catalog} · priority: ${r.entry.priority} · попыток: ${r.entry.try_count}`;
  }
  const st = $('#status');
  st.hidden = false;
  st.textContent = r.message;
  st.className = 'notice' + (r.status === 'ok' ? '' : ' warn');
  if (r.apiUrl) { $('#apiCard').hidden = false; $('#apiUrl').textContent = r.apiUrl; }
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
$('#profileSelect').onchange = e => { profileId = e.target.value; selected.clear(); clearResult(); render(); };

$('#next').onclick = guard(async () => {
  const btn = $('#next');
  btn.disabled = true;
  try { showResult(await api(`/profiles/${profileId}/next-vin`, 'POST')); await load(); }
  finally { btn.disabled = !profileId; }
});
$('#copyApi').onclick = guard(async () => { await navigator.clipboard.writeText($('#apiUrl').textContent); toast('Скопировано'); });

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
  await api('/profiles/' + profileId, 'PUT', {name: f.elements.namedItem('name').value, pool: f.pool.value.trim(), cacheId: f.cacheId.value.trim(),
    timezone: f.timezone.value.trim(), respectPause: f.respectPause.checked,
    rules: Object.fromEntries(RULES.map(k => [k, list(f[k].value)]))});
  await load(); toast('Конфигурация сохранена');
});

function openAccount(view) {
  const a = view?.account ?? {login: '', accountName: '', password: '', proxy: '', postfix: '', enabled: true, dailyLimit: 30,
    workFrom: '08:00', workTo: '20:00', workDays: [1, 2, 3, 4, 5, 6, 7], rules: {allowWmi: [], denyWmi: [], allowBrand: [], denyBrand: []}};
  editing = a.id ?? null;
  const f = $('#accountForm');
  for (const k of ['login', 'accountName', 'password', 'proxy', 'postfix', 'dailyLimit', 'workFrom', 'workTo']) f.elements.namedItem(k).value = a[k];
  f.workDays.value = a.workDays.join(',');
  for (const k of RULES) f[k].value = a.rules[k].join(', ');
  f.enabled.checked = a.enabled;
  $('#accountDialog').showModal();
}
$('#addAccount').onclick = () => openAccount();
$('#saveAccount').onclick = guard(async () => {
  const f = $('#accountForm');
  if (!f.reportValidity()) return;
  const v = k => f.elements.namedItem(k).value;
  await api(`/profiles/${profileId}/accounts`, 'POST', {id: editing, login: v('login').trim(), accountName: v('accountName').trim(),
    password: v('password'), proxy: v('proxy').trim(), postfix: v('postfix').trim(), enabled: f.enabled.checked,
    dailyLimit: +v('dailyLimit'), workFrom: v('workFrom'), workTo: v('workTo'), workDays: days(v('workDays')),
    rules: Object.fromEntries(RULES.map(k => [k, list(v(k))]))});
  $('#accountDialog').close(); await load(); toast('Аккаунт сохранён');
});
$('#accounts').onclick = e => {
  const id = e.target.dataset.edit;
  if (id) openAccount(current().accounts.find(a => a.account.id === id));
};
$('#accounts').onchange = e => {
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
  if ($('#bLimit').value !== '') patch.dailyLimit = +$('#bLimit').value;
  if ($('#bFrom').value) patch.workFrom = $('#bFrom').value;
  if ($('#bTo').value) patch.workTo = $('#bTo').value;
  if ($('#bDays').value.trim()) patch.workDays = days($('#bDays').value);
  if ($('#bPostfix').value.trim()) patch.postfix = $('#bPostfix').value.trim();
  await bulk(patch);
});
$$('[data-bulk]').forEach(b => b.onclick = guard(async () => {
  const kind = b.dataset.bulk;
  if (kind === 'delete' && !confirm(`Удалить аккаунты: ${selected.size}?`)) return;
  await bulk({enable: {enabled: true}, disable: {enabled: false}, reset: {resetCounters: true}, delete: {delete: true}}[kind]);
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
