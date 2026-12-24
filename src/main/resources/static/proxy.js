// Вкладка «Прокси». Использует $, api, toast, guard из app.js
const PX_NAMES = {STOPPED: 'отключено', CONNECTING: 'подключение…', CONNECTED: 'подключено', WAITING: 'ждёт повтора', FAILED: 'не удалось'};
const PX_CLS = {CONNECTED: 'on', CONNECTING: 'wait', WAITING: 'wait'};
let pxFilled = false;

function pxForm() {
  return {serverHost: $('#pxHost').value.trim(), serverPort: +$('#pxPort').value, autoConnect: $('#pxAuto').checked,
    protocol: $('#pxProtocol').value, linkKey: $('#pxKey').value};
}
function pxProtocolUi() {
  const wsrv = $('#pxProtocol').value === 'wsrv1';
  $('#pxKeyRow').hidden = !wsrv;
  $('#pxHelpBuiltin').hidden = wsrv;
  $('#pxHelpWsrv').hidden = !wsrv;
}
async function pxLoad() {
  let d;
  try { d = await api('/reverse-proxy'); } catch (e) { console.error('VINMAN: состояние прокси', e); $('#pxInfo').textContent = 'нет связи с программой'; return; }
  if (!pxFilled) {
    pxFilled = true;
    $('#pxHost').value = d.serverHost;
    $('#pxPort').value = d.serverPort;
    $('#pxAuto').checked = d.autoConnect;
    $('#pxProtocol').value = d.protocol || 'builtin';
    $('#pxKey').value = d.linkKey || '';
    pxProtocolUi();
  }
  $('#pxSettings').hidden = d.serverMode;
  $('#pxError').textContent = d.error || '';
  if (d.serverMode) {
    $('#pxState').textContent = 'режим сервера';
    $('#pxState').className = 'pill on';
    $('#pxInfo').textContent = 'эта копия принимает подключение';
    return;
  }
  $('#pxState').textContent = PX_NAMES[d.state] || d.state;
  $('#pxState').className = 'pill ' + (PX_CLS[d.state] || '');
  $('#pxInfo').textContent = d.state === 'CONNECTED' ? `уже ${d.connectedSec} с`
    : d.state === 'WAITING' ? `следующая попытка через ${d.retryInSec} с` : '';
}
async function pxSend(btn, method, path, body) {
  const out = $('#pxResult');
  btn.disabled = true;
  out.className = 'muted';
  out.textContent = 'Подождите…';
  try {
    const r = await api('/reverse-proxy' + path, method, body || {});
    out.className = 'good';
    out.textContent = r.message;
  } catch (e) {
    console.error('VINMAN: прокси', e);
    out.className = 'bad';
    out.textContent = e.message;
  }
  btn.disabled = false;
  await pxLoad();
}

$('#pxProtocol').onchange = pxProtocolUi;
$('#pxTest').onclick = e => pxSend(e.target, 'POST', '/test', pxForm());
$('#pxSave').onclick = e => pxSend(e.target, 'PUT', '', pxForm());
$('#pxConnect').onclick = e => pxSend(e.target, 'POST', '/connect');
$('#pxDisconnect').onclick = e => { if (confirm('Отключить тоннель?')) pxSend(e.target, 'POST', '/disconnect'); };
pxLoad();
setInterval(() => { if (!$('#page-proxy').hidden) pxLoad(); }, 2000);
