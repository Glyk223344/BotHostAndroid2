// Дымовой тест веб-панели: поддельные DOM и сервер, без браузера. Запуск: node tests/web_smoke.js
const fs = require('fs');
const path = require('path');
const html = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'index.html'), 'utf8');
const code = html.match(/<script>([\s\S]*?)<\/script>/)[1];
const calls = [];
function mkEl(id){
  const e = { id, children: [], style: {}, dataset: {}, value: '', checked: false, disabled: false, className: '',
    classList: { toggle(){}, add(){}, remove(){} }, scrollTop: 0, scrollHeight: 0,
    appendChild(c){ if (c.id === 'frag') { this.children.push(...c.children); } else { this.children.push(c); } return c; }, remove(){}, focus(){}, click(){},
    addEventListener(n, f){ (this.h = this.h || {})[n] = f; }, setAttribute(){} };
  let tc = '';
  Object.defineProperty(e, 'textContent', { get(){ return tc; }, set(v){ tc = String(v); if (v === '') e.children = []; } });
  return e;
}
const els = {};
global.document = {
  getElementById: id => els[id] || (els[id] = mkEl(id)),
  createElement: t => mkEl(t), createDocumentFragment: () => mkEl('frag'),
  querySelectorAll: sel => sel === '.tabs button' ? ['logs','files','terminal','settings'].map(t => { const b = mkEl('t'+t); b.dataset.tab = t; return b; }) : [],
  addEventListener(){},
};
global.window = { addEventListener(){} };
global.location = { reload(){}, href: '' };
global.navigator = { clipboard: { writeText: async () => {} } };
global.URL = { createObjectURL: () => 'blob:x' }; global.Blob = function(){};
global.FormData = function(){ this.append = () => {}; };
global.confirm = () => true; global.prompt = () => 'new.py';
global.setTimeout = (f) => 0; global.clearInterval = () => {};
let tick; global.setInterval = (f) => { tick = f; return 1; };
const state = { authed: true };
global.fetch = async (url, init = {}) => {
  calls.push((init.method || 'GET') + ' ' + url);
  const j = (o, status = 200) => ({ ok: status < 400, status, json: async () => o });
  if (url === '/api/auth') return j({ authRequired: true, authenticated: state.authed });
  if (url === '/api/login') return j({ ok: true });
  if (url === '/api/info') return j({ version: '2.0.0', pythonReady: true, authEnabled: true, addresses: ['192.168.1.5'], running: 1, bots: 1 });
  if (url === '/api/status') return j({ now: Date.now(), bots: [{ id: 'a1', name: '<img src=x onerror=alert(1)>', entryFile: 'main.py', status: 'RUNNING', autoStart: true, autoRestart: true, autoDeps: false, startedAt: Date.now() - 65000, restarts: 2, lastExit: 'упал' }] });
  if (url.startsWith('/api/logs?')) return j({ logs: ['[10:00:00] Запуск main.py…', '[10:00:01] Traceback (most recent call last):', 'ok'] });
  if (url.startsWith('/api/files')) return j({ files: [{ path: 'main.py', isDirectory: false, size: 120 }, { path: 'lib', isDirectory: true, size: 0 }, { path: 'lib/a.py', isDirectory: false, size: 2000 }] });
  if (url.startsWith('/api/file?')) return j({ content: 'print(1)' });
  if (url === '/api/terminal') return j({ output: 'hello', cwd: '', prompt: 'bot:/$' });
  return j({ ok: true });
};
(async () => {
  new Function(code)();
  await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r));
  const E = id => els[id];
  const assert = (c, m) => { if (!c) { console.log('FAIL:', m); process.exitCode = 1; } else console.log('ok  :', m); };
  assert(E('botsList').children.length === 1, 'список ботов отрисован');
  const card = E('botsList').children[0];
  assert(card.children[0].children[0].textContent.includes('<img'), 'имя бота вставлено как текст (XSS невозможен), не как HTML');
  assert(E('bStart').disabled === true && E('bStop').disabled === false, 'кнопки: бот работает -> Старт выключен, Стоп включен');
  assert(E('uptime').textContent.startsWith('аптайм 1м'), 'аптайм посчитан: ' + E('uptime').textContent);
  assert(E('logsBox').children.length === 3, 'логи отрисованы');
  assert(E('logsBox').children[1].className === 'err', 'Traceback подсвечен как ошибка');
  E('logFilter').value = 'ok'; E('logFilter').oninput(); assert(E('logsBox').children.length === 1, 'фильтр логов работает');
  await E('fRefresh').onclick(); assert(E('filesList').children.length === 3, 'дерево файлов отрисовано');
  await E('filesList').children[0].onclick(); await new Promise(r => setImmediate(r));
  assert(E('editor').value === 'print(1)' && E('editor').disabled === false, 'файл открыт в редакторе');
  E('editor').h.input(); assert(E('dirtyMark').textContent.includes('не сохранено'), 'индикатор несохранённого');
  await E('fSave').onclick(); assert(E('dirtyMark').textContent === '', 'после сохранения индикатор снят');
  assert(calls.some(c => c === 'POST /api/file'), 'сохранение ушло POST /api/file');
  E('termIn').value = 'ls'; await E('termRun').onclick();
  assert(E('termOut').textContent.includes('hello') && E('prompt').textContent === 'bot:/$', 'терминал: вывод и prompt');
  E('termIn').value = 'pwd'; await E('termRun').onclick();
  E('termIn').h.keydown({ key: 'ArrowUp', preventDefault(){}, target: E('termIn') }); assert(E('termIn').value === 'pwd', 'история ↑');
  await E('bRestart').onclick(); assert(calls.some(c => c === 'POST /api/bot/restart'), 'перезапуск вызывает /api/bot/restart');
  await E('sRestart').onchange({ target: { checked: false } }); assert(calls.filter(c => c === 'POST /api/bot/settings').length === 1, 'настройки сохраняются');
  tick && await tick();
  // 401 -> показывается вход
  state.authed = false;
  global.fetch = async () => ({ ok: false, status: 401, json: async () => ({ error: 'unauthorized' }) });
  await tick(); await new Promise(r => setImmediate(r));
  assert(document.getElementById('login').style.display === 'flex', 'ответ 401 открывает экран входа');
  console.log(process.exitCode ? 'SMOKE: FAILED' : 'SMOKE: ALL OK');
})().catch(e => { console.log('EXC', e); process.exit(1); });
