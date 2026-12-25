// Пакетная обработка: запуск, пауза и опрос состояния
const BT_STATES = {idle: 'не запущена', running: 'работает', paused: 'остановлена', stopping: 'завершается', finished: 'закончена', reconnect: 'переподключение'};
let btBusy = false;

function btLogins(items) {
  $('#btLoginCard').hidden = !items.length;
  const limit = n => n < 0 ? '∞' : n;
  $('#btLogins').innerHTML = items.map(x => {
    const kind = x.status === 'работает' ? ' on' : /пауза|отключ|остановлен/.test(x.status) ? ' wait' : '';
    return `<tr><td><b>${esc(x.login)}</b><div class="muted small">аккаунтов: ${x.accounts} · в работе: ${x.inFlight}</div></td>
      <td>${x.hourUsed} / ${limit(x.hourLimit)}</td><td>${x.ok}</td><td>${x.notFound}</td><td>${x.errors}</td>
      <td>${x.dayUsed} / ${limit(x.dayLimit)}</td><td><span class="pill${kind}">${esc(x.status)}</span></td></tr>`;
  }).join('');
}

// 950, 12.5k, 3.2M
function btShort(n) {
  if (n < 0) return '—';
  if (n >= 999950) return +(n / 1e6).toFixed(1) + 'M';
  return n >= 1000 ? +(n / 1e3).toFixed(1) + 'k' : String(Math.round(n));
}
const btTime = ms => ms < 0 ? '—' : ms >= 1000 ? (ms / 1000).toFixed(1) + ' сек' : ms.toFixed(ms < 10 ? 1 : 0) + ' мс';
const btPercent = v => v < 0 ? '—' : v > 0 && v < 0.1 ? '<0.1%' : v.toFixed(1) + '%';

function btPerf(p) {
  $('#btPerfBox').hidden = !p;
  if (!p) return;
  // прогноз с учётом лимитов: меньшее из скорости и лимита (-1 у лимита - без ограничения)
  const capped = (speed, limit) => speed < 0 || limit < 0 ? speed : Math.min(speed, limit);
  $('#btPerf').innerHTML = [['Запись в базу, среднее', btTime(p.writeAvgMs)], ['Запись, последняя / макс.', `${btTime(p.writeLastMs)} / ${btTime(p.writeMaxMs)}`],
    ['Выборка VIN из базы', btTime(p.selectMs)], ['Ответ API, среднее', btTime(p.apiAvgMs)],
    ['Доля базы', btPercent(p.dbShare)], ['Загрузка записи', btPercent(p.writerLoad)],
    ['База выдержит в сутки', btShort(p.dbDay)], ['Скорость упирается в', p.bottleneck || '—'],
    ['Откатов на обычную запись', p.fallbacks],
    ['Технически в час', btShort(p.techHour)], ['Технически в сутки', btShort(p.techDay)],
    ['С лимитами в час', btShort(capped(p.techHour, p.limitHour))], ['С лимитами в сутки', btShort(capped(p.techDay, p.limitDay))]]
    .map(([k, v]) => `<div class="stat"><span>${k}</span><b>${esc(v)}</b></div>`).join('');
}

function btShow(s) {
  const active = ['running', 'paused', 'reconnect', 'stopping'].includes(s.state);
  const ended = batchActive && !active;
  batchActive = active;
  $('#btState').textContent = BT_STATES[s.state];
  $('#btState').className = 'pill' + (s.state === 'running' ? ' on' : active ? ' wait' : '');
  $('#btSingle').hidden = $('#btMulti').hidden = active;
  $('#btPause').hidden = !['running', 'reconnect'].includes(s.state);
  $('#btResume').hidden = !['paused', 'reconnect'].includes(s.state);
  $('#btAbort').hidden = !active || s.state === 'stopping';
  for (const id of ['btThreads', 'btAll', 'btDelay', 'btRamp', 'btWrite', 'btFast', 'btLoop', 'btSticky', 'btReDb', 'btReApi']) $('#' + id).disabled = active;
  if (!active) $('#btThreads').disabled = $('#btAll').checked;
  $('#next').disabled = !profileId || active || nextBusy;
  btLogins(s.logins);
  btPerf(s.perf);
  if (s.state === 'idle') return;
  const name = state?.profiles.find(p => p.profile.id === s.profileId)?.profile.name ?? '';
  $('#btMessage').hidden = false;
  $('#btMessage').textContent = `${name}: ${s.message}`;
  $('#btMessage').className = 'notice' + (['paused', 'reconnect'].includes(s.state) ? ' warn' : '');
  $('#btStats').innerHTML = [['Потоков / аккаунтов', `${s.threads} / ${s.accounts}`], ['Отключено аккаунтов', s.accountsOff],
    ['VIN в пачке', s.queued], ['Ждут ответа', s.inFlight], ['Пишутся в базу', s.writing], ['Не записано', s.unwritten],
    ['Отправлено', s.sent], ['Успех', s.ok], ['Не найдено', s.notFound], ['Отказ доступа', s.denied], ['Ошибки', s.errors],
    ['Уже в кэше / бане', s.skipped], ['Записано', s.written]]
    .map(([k, v]) => `<div class="stat"><span>${k}</span><b>${v}</b></div>`).join('');
  $('#btLogBox').hidden = !s.events.length;
  $('#btLog').textContent = s.events.join('\n');
  if (ended) load().catch(e => console.error('VINMAN:', e));
}

async function btStart(threads) {
  if (!profileId) return toast('Сначала создайте конфигурацию', true);
  const writeDb = $('#btWrite').checked;
  const text = writeDb ? 'Результаты будут записываться в базу автоматически. Запустить?'
    : 'Без записи в базу: запросы к API уйдут, а результаты не сохранятся. Запустить?';
  if (!confirm(text)) return;
  $('#btSingle').disabled = $('#btMulti').disabled = true;
  try {
    btShow(await api(`/profiles/${profileId}/batch`, 'POST', {threads, delaySeconds: +$('#btDelay').value,
      rampMillis: Math.round(+$('#btRamp').value), continuous: $('#btLoop').checked, writeDb, fastDb: $('#btFast').checked, stickyBrand: $('#btSticky').checked,
      reconnectDb: $('#btReDb').checked, reconnectApi: $('#btReApi').checked}));
  } finally { $('#btSingle').disabled = $('#btMulti').disabled = false; }
}

$('#btSingle').onclick = guard(() => btStart(1));
$('#btMulti').onclick = guard(() => {
  const all = $('#btAll').checked, n = Math.floor(+$('#btThreads').value);
  if (!all && !(n >= 1)) return toast('Укажите число потоков', true);
  return btStart(all ? 0 : n);
});
$('#btAll').onchange = e => { $('#btThreads').disabled = e.target.checked; };
for (const [id, action] of [['btPause', 'pause'], ['btResume', 'resume'], ['btAbort', 'abort']]) {
  $('#' + id).onclick = guard(async () => {
    if (action === 'abort' && !confirm('Завершить обработку? Оставшаяся пачка будет отброшена.')) return;
    btShow(await api('/batch/' + action, 'POST'));
  });
}

async function btPoll() {
  if (btBusy) return;
  btBusy = true;
  try { btShow(await api('/batch')); }
  catch (e) { console.error('VINMAN: не удалось получить состояние обработки', e); }
  finally { btBusy = false; }
}
btPoll();
setInterval(() => { if (!document.hidden) btPoll(); }, 1000);
