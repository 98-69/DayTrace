const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..').replace(/\\/g, '/');
const EDGE = process.env.RIJI_BROWSER || ['C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', 'C:/Program Files/Microsoft/Edge/Application/msedge.exe', 'C:/Program Files/Google/Chrome/Application/chrome.exe'].find((p) => fs.existsSync(p)) || 'msedge';
const PORT = 9335;
const USER_DIR = path.join(ROOT, '.tools/edge-profile-deploy');
const SHARE = process.env.RIJI_CHECK_URL || 'https://98-69.github.io/DayTrace/';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  fs.mkdirSync(USER_DIR, { recursive: true });
  const proc = spawn(EDGE, [
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-extensions', '--hide-scrollbars', '--remote-debugging-port=' + PORT,
    '--user-data-dir=' + USER_DIR, 'about:blank'
  ], { stdio: 'ignore' });

  let ok = false;
  for (let i = 0; i < 60; i++) {
    try { const r = await fetch('http://127.0.0.1:' + PORT + '/json/version'); if (r.ok) { ok = true; break; } } catch (e) {}
    await sleep(250);
  }
  if (!ok) throw new Error('Edge headless 没起来');
  const targets = await (await fetch('http://127.0.0.1:' + PORT + '/json/list')).json();
  const target = targets.find((t) => t.type === 'page');
  const ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });

  let seq = 0; const pending = new Map(); const errors = [];
  ws.onmessage = (ev) => {
    const msg = JSON.parse(ev.data);
    if (msg.id && pending.has(msg.id)) {
      const p = pending.get(msg.id); pending.delete(msg.id);
      msg.error ? p.reject(new Error(JSON.stringify(msg.error))) : p.resolve(msg.result);
    } else if (msg.method === 'Runtime.exceptionThrown') {
      errors.push(msg.params.exceptionDetails.text);
    }
  };
  const send = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq; pending.set(id, { resolve, reject });
    ws.send(JSON.stringify({ id, method, params }));
  });
  const evalJS = async (expression) => {
    const r = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
    if (r.exceptionDetails) throw new Error('页面脚本报错: ' + (r.exceptionDetails.exception?.description || r.exceptionDetails.text));
    return r.result.value;
  };

  await send('Page.enable');
  await send('Runtime.enable');
  await send('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
  await send('Page.navigate', { url: SHARE });
  for (let i = 0; i < 80; i++) {
    try { if (await evalJS("document.readyState === 'complete' && document.querySelectorAll('#calGrid .day').length === 42")) break; } catch (e) {}
    await sleep(200);
  }
  await sleep(800);

  const page = await evalJS(`(function(){
    // 底部添加栏已删：输入框字号改成量「一句话」弹窗的输入框样式（临时挂一个再量）
    var probe = document.createElement('div');
    probe.style.position = 'absolute'; probe.style.visibility = 'hidden';
    probe.innerHTML = '<input class="quick-input">';
    document.body.appendChild(probe);
    var inputFont = getComputedStyle(probe.querySelector('input')).fontSize;
    probe.remove();
    return { title: document.title, days: document.querySelectorAll('#calGrid .day').length, month: document.querySelector('#monthTitle').textContent,
             ver: document.querySelector('.ver') ? document.querySelector('.ver').textContent : '', apkRow: !document.querySelector('#rowApk').classList.contains('hidden'),
             noAddbar: !document.querySelector('#addbar'), noMic: !document.querySelector('#quickMic') && !document.querySelector('#voiceHud'),
             exportBtn: document.querySelector('#diaryExport') ? document.querySelector('#diaryExport').textContent : '',
             inputFont: inputFont, secure: window.isSecureContext, storageOk: (function(){ try { localStorage.setItem('t','1'); localStorage.removeItem('t'); return true; } catch(e){ return false; } })() };
  })()`);
  console.log('PAGE', JSON.stringify(page));

  const res = await evalJS(`(async function(){
    var out = {};
    for (var u of ['manifest.webmanifest', 'icons/icon-192.png', 'icons/apple-touch-icon.png', 'download/riji.apk', 'version.json']) {
      var r = await fetch(u, { method: u.endsWith('.apk') ? 'GET' : 'GET' });
      out[u] = r.status + ' ' + (r.headers.get('content-type') || '') + ' ' + (r.headers.get('content-length') || '');
    }
    return out;
  })()`);
  console.log('ASSETS', JSON.stringify(res));

  try {
    const mf = await send('Page.getAppManifest');
    const parsed = mf.parsed || {};
    console.log('MANIFEST', JSON.stringify({ errors: mf.errors, url: mf.url, name: mf.manifest && mf.manifest.name, short: mf.manifest && mf.manifest.shortName, display: mf.manifest && mf.manifest.display, icons: mf.manifest && (mf.manifest.icons || []).map(i => i.sizes) }));
  } catch (e) { console.log('MANIFEST_ERR', e.message); }

  const shot = await send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  fs.writeFileSync(path.join(ROOT, '.tools/shots/deployed-mobile.png'), Buffer.from(shot.data, 'base64'));
  console.log('JS_ERRORS', JSON.stringify(errors));
  ws.close(); proc.kill();
  process.exit(0);
}

main().catch((e) => { console.error('CHECK ERROR:', e.message); process.exit(2); });
