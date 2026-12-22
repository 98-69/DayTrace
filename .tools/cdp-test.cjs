const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..').replace(/\\/g, '/');
const EDGE = process.env.RIJI_BROWSER || ['C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', 'C:/Program Files/Microsoft/Edge/Application/msedge.exe', 'C:/Program Files/Google/Chrome/Application/chrome.exe'].find((p) => fs.existsSync(p)) || 'msedge';
const PORT = 9333;
const SHOTS = path.join(ROOT, '.tools/shots');
const URL_APP = 'file:///' + encodeURI(ROOT + '/app/www/index.html');
const USER_DIR = path.join(ROOT, '.tools/edge-profile');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  fs.mkdirSync(USER_DIR, { recursive: true });
  fs.mkdirSync(SHOTS, { recursive: true });
  const proc = spawn(EDGE, [
    '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-extensions', '--hide-scrollbars', '--remote-debugging-port=' + PORT,
    '--user-data-dir=' + USER_DIR, 'about:blank'
  ], { stdio: 'ignore' });

  let version = null;
  for (let i = 0; i < 60; i++) {
    try { const r = await fetch('http://127.0.0.1:' + PORT + '/json/version'); if (r.ok) { version = await r.json(); break; } } catch (e) {}
    await sleep(250);
  }
  if (!version) throw new Error('Edge headless 没起来');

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
      errors.push('EXCEPTION: ' + (msg.params.exceptionDetails.exception?.description || msg.params.exceptionDetails.text));
    } else if (msg.method === 'Runtime.consoleAPICalled' && msg.params.type === 'error') {
      errors.push('CONSOLE: ' + msg.params.args.map((a) => a.value || a.description).join(' '));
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
  const shot = async (name) => {
    const r = await send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
    fs.writeFileSync(path.join(SHOTS, name), Buffer.from(r.data, 'base64'));
  };

  await send('Page.enable');
  await send('Runtime.enable');
  // 固定页面时钟为 2026-12-21 周一 10:00，测试里的具体日期断言不随真实日期漂移
  await send('Page.addScriptToEvaluateOnNewDocument', { source: `(function(){
    var FIXED = new Date(2026, 11, 21, 10, 0, 0).getTime();
    var RealDate = Date;
    function FakeDate(y, m, d, h, mi, s, ms) {
      if (!(this instanceof FakeDate)) return new RealDate(FIXED).toString();
      if (arguments.length === 0) return new RealDate(FIXED);
      if (arguments.length === 1) return new RealDate(y);
      return new RealDate(y, m, d, h || 0, mi || 0, s || 0, ms || 0);
    }
    FakeDate.prototype = RealDate.prototype;
    FakeDate.now = function () { return FIXED; };
    FakeDate.parse = RealDate.parse;
    FakeDate.UTC = RealDate.UTC;
    window.Date = FakeDate;
  })();` });
  await send('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
  await send('Page.navigate', { url: URL_APP });
  for (let i = 0; i < 80; i++) {
    try { if (await evalJS("document.readyState === 'complete' && !!document.querySelector('#calGrid .day')")) break; } catch (e) {}
    await sleep(150);
  }
  await evalJS("localStorage.clear(); location.reload(); true");
  await sleep(900);
  for (let i = 0; i < 80; i++) {
    try { if (await evalJS("document.readyState === 'complete' && document.querySelectorAll('#calGrid .day').length === 42")) break; } catch (e) {}
    await sleep(150);
  }

  const results = [];
  const check = (name, ok, extra) => { results.push((ok ? 'PASS ' : 'FAIL ') + name + (extra !== undefined ? '  → ' + JSON.stringify(extra) : '')); };

  // 0. 手机站文件是否齐全
  const manifest = JSON.parse(fs.readFileSync(path.join(ROOT, 'app/www/manifest.webmanifest'), 'utf8').replace(/^\uFEFF/, ''));
  const iconsOk = manifest.icons.every((i) => {
    const p = path.join(ROOT, 'app/www', i.src);
    return fs.existsSync(p) && fs.statSync(p).size > 1000;
  });
  check('主屏幕清单与图标文件齐全', manifest.display === 'standalone' && manifest.icons.length === 2 && iconsOk && fs.existsSync(path.join(ROOT, 'app/www/icons/apple-touch-icon.png')), { name: manifest.name, icons: manifest.icons.map((i) => i.sizes) });
  const manifestXml = fs.readFileSync(path.join(ROOT, 'app/android/AndroidManifest.xml'), 'utf8');
  const notesTxt = fs.readFileSync(path.join(ROOT, 'app/android/release-notes.txt'), 'utf8');
  check('安卓包声明了联网权限（仅检查更新用），更新说明文件存在', manifestXml.includes('android.permission.INTERNET') && notesTxt.trim().length > 0);

  // 1. 初始状态
  const init = await evalJS(`(function(){
    var all = document.body.textContent;
    return {
      month: document.querySelector('#monthTitle').textContent,
      days: document.querySelectorAll('#calGrid .day').length,
      sel: document.querySelector('#calGrid .day.sel .num')?.textContent,
      today: document.querySelector('#calGrid .day.today .num')?.textContent,
      emptyText: document.querySelector('#noteList .empty')?.textContent || '',
      hasOldTip: all.includes('只存在这台手机里'),
      hasOldHint: all.includes('回车就存'),
      overflowX: document.documentElement.scrollWidth - window.innerWidth
    };
  })()`);
  check('页面加载、42 个日期格、默认选中今天', init.days === 42 && init.sel === init.today && init.emptyText.trim() === '这一天还没有日程', init);
  const mobile = await evalJS(`(function(){
    var link = document.querySelector('link[rel="manifest"]');
    var touch = document.querySelector('link[rel="apple-touch-icon"]');
    var cap = document.querySelector('meta[name="apple-mobile-web-app-capable"]');
    return {
      manifest: link ? link.getAttribute('href') : '',
      touchIcon: touch ? touch.getAttribute('href') : '',
      appleCap: cap ? cap.getAttribute('content') : '',
      inputFont: getComputedStyle(document.querySelector('#noteText')).fontSize,
      overscrollY: getComputedStyle(document.body).overscrollBehaviorY,
      contentOverscroll: getComputedStyle(document.querySelector('#content')).overscrollBehaviorY
    };
  })()`);
  check('手机站配置：manifest、主屏幕图标、输入框 16px、禁下拉刷新', mobile.manifest === 'manifest.webmanifest' && mobile.appleCap === 'yes' && mobile.touchIcon === 'icons/apple-touch-icon.png' && mobile.inputFont === '16px' && mobile.overscrollY === 'none', mobile);
  check('两处出戏文案已删掉', !init.hasOldTip && !init.hasOldHint);
  check('无横向溢出', init.overflowX <= 0, init.overflowX);
  await shot('01-cal-empty.png');

  // 2. 添加不带时间的记事；3. 添加带时间的日程
  await evalJS(`(function(){
    document.querySelector('#noteText').value = '写作业';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(200);
  await evalJS(`(function(){
    document.querySelector('#timeToggle').click();
    document.querySelector('#noteTime').value = '09:30';
    document.querySelector('#noteText').value = '早八上课';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(300);
  const afterAdd = await evalJS(`(function(){
    var items = [...document.querySelectorAll('#noteList .note')].map(li => li.querySelector('.ntext').textContent);
    var times = [...document.querySelectorAll('#noteList .note .ntime')].map(e => e.textContent);
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var k = Object.keys(stored)[0];
    return { items, times, storedCount: stored[k].length, timeHidden: document.querySelector('#noteTime').classList.contains('hidden'),
             inputCleared: document.querySelector('#noteText').value === '', dot: !!document.querySelector('#calGrid .day.sel .dot-n'),
             count: document.querySelector('#dayCount').textContent };
  })()`);
  check('两条日程都存下，带时间的排在前面', afterAdd.items.length === 2 && afterAdd.times[0] === '09:30' && afterAdd.items[0] === '早八上课', afterAdd);
  check('添加后输入框清空、时间栏收起、日历出现圆点', afterAdd.timeHidden && afterAdd.inputCleared && afterAdd.dot, afterAdd);
  await shot('02-cal-two-notes.png');

  // 4. 勾选完成
  await evalJS(`(function(){ document.querySelector('#noteList .note .check').click(); return true; })()`);
  const afterCheck = await evalJS(`(function(){
    var li = document.querySelector('#noteList .note');
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var k = Object.keys(stored)[0];
    return { doneClass: li.classList.contains('done'), storedDone: stored[k].some(n => n.done), count: document.querySelector('#dayCount').textContent };
  })()`);
  check('勾选完成会写入存储并更新计数', afterCheck.doneClass && afterCheck.storedDone, afterCheck);

  // 5. 点文字改内容
  await evalJS(`(function(){
    var texts = [...document.querySelectorAll('#noteList .ntext')];
    texts[texts.length - 1].click();
    return true;
  })()`);
  await sleep(150);
  const editState = await evalJS(`(function(){
    var inp = document.querySelector('#noteList .edit-input');
    if (!inp) return { hasInput: false };
    inp.value = '写作业和复习';
    inp.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    return { hasInput: true };
  })()`);
  await sleep(150);
  const afterEdit = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var k = Object.keys(stored)[0];
    return { texts: [...document.querySelectorAll('#noteList .ntext')].map(e => e.textContent), stored: stored[k].map(n => n.text) };
  })()`);
  check('点击文字可原地编辑，回车保存', editState.hasInput && afterEdit.texts.includes('写作业和复习') && afterEdit.stored.includes('写作业和复习'), afterEdit);

  // 6. 删除
  await evalJS(`(function(){
    var notes = [...document.querySelectorAll('#noteList .note')];
    notes[0].querySelector('.del').click();
    return true;
  })()`);
  await sleep(150);
  const afterDel = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var k = Object.keys(stored)[0];
    return { count: document.querySelectorAll('#noteList .note').length, stored: stored[k].length, toast: document.querySelector('#toast').textContent };
  })()`);
  check('删除一条后列表和存储同步', afterDel.count === 1 && afterDel.stored === 1, afterDel);

  // 7. 翻月份再回今天
  await evalJS(`(function(){ document.querySelector('#nextMonth').click(); return true; })()`);
  const nextMonth = await evalJS(`document.querySelector('#monthTitle').textContent`);
  await evalJS(`(function(){ document.querySelector('#calToday').click(); return true; })()`);
  const backToday = await evalJS(`(function(){ return { month: document.querySelector('#monthTitle').textContent, selIsToday: document.querySelector('#calGrid .day.sel').classList.contains('today') }; })()`);
  check('翻月后“回到今天”能回来', nextMonth !== backToday.month && backToday.selIsToday, { nextMonth, backToday });

  // 8. 日记：写、自动保存、写完（离开输入框）才显示“已保存”
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="diary"]').click(); return true; })()`);
  await sleep(200);
  const diaryPage = await evalJS(`(function(){
    var all = document.querySelector('#view-diary').textContent;
    return { hasOldTip: all.includes('只存在这台手机里'), tipEl: !!document.querySelector('.diary-tip'), cardBottomText: document.querySelector('.diary-foot').textContent.replace(/\\s+/g,' ').trim(), status: document.querySelector('#diaryStatus').textContent };
  })()`);
  check('日记页底部只有字数，空日记右下角无任何提示文案', !diaryPage.hasOldTip && !diaryPage.tipEl && diaryPage.status === '' && diaryPage.cardBottomText === '0 字', diaryPage);
  await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    ta.focus();
    ta.value = '今天把计划写好了。';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`);
  const typing = await evalJS(`(function(){ return { focused: document.activeElement === document.querySelector('#diaryText'), status: document.querySelector('#diaryStatus').textContent, count: document.querySelector('#diaryCount').textContent, all: document.querySelector('#view-diary').textContent.includes('正在输入') }; })()`);
  check('聚焦输入时右下角空白（不显示“正在输入”），字数实时更新', typing.focused && typing.status === '' && !typing.all && typing.count === '9 字', typing);
  await sleep(800);
  const duringWrite = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.diary.v1'));
    var k = Object.keys(stored)[0];
    return { status: document.querySelector('#diaryStatus').textContent, saved: !!(k && stored[k].text.includes('今天把计划')), focused: document.activeElement === document.querySelector('#diaryText') };
  })()`);
  check('写的过程中已悄悄自动保存，但右下角仍不显示“已保存”', duringWrite.saved && duringWrite.focused && duringWrite.status === '', duringWrite);
  await shot('04b-diary-typing.png');
  await evalJS(`(function(){ var ta = document.querySelector('#diaryText'); ta.focus(); ta.blur(); ta.dispatchEvent(new Event('blur')); return true; })()`);
  await sleep(150);
  const diary1 = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.diary.v1'));
    var k = Object.keys(stored)[0];
    return { status: document.querySelector('#diaryStatus').textContent, saved: !!(k && stored[k].text.includes('今天把计划')), count: document.querySelector('#diaryCount').textContent,
             addbarHidden: document.querySelector('#addbar').classList.contains('hidden'), title: document.querySelector('#diaryTitle').textContent };
  })()`);
  check('离开输入框（写完）后才显示“已保存 HH:MM”', diary1.saved && diary1.status.startsWith('已保存') && diary1.count === '9 字' && diary1.addbarHidden, diary1);
  await shot('04-diary-today.png');

  await evalJS(`(function(){ document.querySelector('#prevDay').click(); return true; })()`);
  await sleep(200);
  const diaryPrev = await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    return { empty: ta.value === '', title: document.querySelector('#diaryTitle').textContent, status: document.querySelector('#diaryStatus').textContent };
  })()`);
  await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    ta.value = '昨天什么也没干。\\n第二行，留着空行测试。';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`);
  await sleep(750);
  await evalJS(`(function(){ document.querySelector('#nextDay').click(); return true; })()`);
  await sleep(200);
  const diaryBack = await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    var stored = JSON.parse(localStorage.getItem('riji.diary.v1'));
    return { value: ta.value, days: Object.keys(stored).length, status: document.querySelector('#diaryStatus').textContent };
  })()`);
  check('前一天是空白（右下角也无提示），写完后回今天内容还在', diaryPrev.empty && diaryPrev.status === '' && diaryBack.value === '今天把计划写好了。' && diaryBack.days === 2, { diaryPrev, diaryBack });

  // 9. 备份页统计
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="data"]').click(); return true; })()`);
  await sleep(200);
  const data1 = await evalJS(`(function(){
    return { notes: document.querySelector('#stNotes').textContent, diary: document.querySelector('#stDiary').textContent, days: document.querySelector('#stDays').textContent,
             addbarHidden: document.querySelector('#addbar').classList.contains('hidden'),
             exportLabel: document.querySelector('#btnExport .row-main b').textContent };
  })()`);
  check('备份页统计正确（1 条待办 / 2 篇日记 / 2 天）', data1.notes === '1' && data1.diary === '2' && data1.days === '2' && data1.addbarHidden, data1);
  check('导出按钮文案已改为“导出日记（按天）”', data1.exportLabel === '导出日记（按天）', data1.exportLabel);
  const settingsInfo = await evalJS(`(function(){
    var tab = document.querySelector('.tab[data-tab="data"]');
    return { heading: document.querySelector('.data-title').textContent, tabLabel: tab.querySelector('span').textContent,
             updateTitle: document.querySelector('#btnUpdate .row-main b').textContent, updateSub: document.querySelector('#updateSub').textContent,
             privacyEl: !!document.querySelector('.privacy'), privacyText: document.querySelector('#view-data').textContent.includes('关于隐私') };
  })()`);
  check('底部标签与标题已改为“设置”，并多了“检查更新”入口', settingsInfo.heading === '设置' && settingsInfo.tabLabel === '设置' && settingsInfo.updateTitle === '检查更新', settingsInfo);
  check('设置页不再有“关于隐私”说明块', !settingsInfo.privacyEl && !settingsInfo.privacyText);
  await shot('05-data.png');

  // 9.2 检查更新：本地文件版只提示；用假的原生桥验证“有新版本 / 已是最新 / 失败”三条路径
  await evalJS(`(function(){ document.querySelector('#btnUpdate').click(); return true; })()`);
  await sleep(120);
  const updLocal = await evalJS(`(function(){ return { toast: document.querySelector('#toast').textContent, dlg: document.querySelector('#dlg').open }; })()`);
  check('本地文件版点检查更新：只提示，不联网', updLocal.toast.includes('本地文件版') && !updLocal.dlg, updLocal);

  await evalJS(`(function(){
    window.AndroidBridge = {
      httpGet: function(url){ window.__url = url; return JSON.stringify({ name: '日迹', version: '9.9.9', notes: '第一条更新说明\\n第二条更新说明', apk: 'https://example.test/download/riji.apk?sharecode=X' }); },
      openExternal: function(url){ window.__opened = url; }
    };
    document.querySelector('#btnUpdate').click();
    return true;
  })()`);
  await sleep(200);
  const updNew = await evalJS(`(function(){
    return { open: document.querySelector('#dlg').open, title: document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '',
             body: document.querySelector('#dlg .dlg-text') ? document.querySelector('#dlg .dlg-text').textContent : '',
             bodyHtml: document.querySelector('#dlg .dlg-text') ? document.querySelector('#dlg .dlg-text').innerHTML : '',
             ok: document.querySelector('#dlg [data-act="ok"]') ? document.querySelector('#dlg [data-act="ok"]').textContent : '',
             url: window.__url || '' };
  })()`);
  const updNewOk = updNew.open && updNew.title === '发现新版本 v9.9.9' && updNew.body.includes('当前 v') && updNew.body.includes('第一条更新说明') && updNew.body.includes('第二条更新说明') &&
    updNew.ok === '去下载' && updNew.url.indexOf('version.json?') >= 0 && updNew.bodyHtml.includes('<br>');
  check('检查更新：原生桥返回更高版本 → 弹“发现新版本”，显示更新说明与“去下载”', updNewOk, updNew);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(150);
  const updOpen = await evalJS(`(function(){ return { opened: window.__opened || '', dlg: document.querySelector('#dlg').open }; })()`);
  check('点“去下载”会调用原生打开新版 APK 链接', updOpen.opened === 'https://example.test/download/riji.apk?sharecode=X' && !updOpen.dlg, updOpen);

  await evalJS(`(function(){
    var cur = (document.querySelector('.ver').textContent.match(/v([0-9.]+)/) || [])[1] || '0.0.0';
    window.AndroidBridge.httpGet = function(){ return JSON.stringify({ name: '日迹', version: cur, notes: '', apk: '' }); };
    document.querySelector('#btnUpdate').click();
    return true;
  })()`);
  await sleep(200);
  const updSame = await evalJS(`(function(){ return { toast: document.querySelector('#toast').textContent, dlg: document.querySelector('#dlg').open }; })()`);
  check('检查更新：版本相同 → 提示已是最新，不弹窗', updSame.toast.startsWith('已是最新版本 v') && !updSame.dlg, updSame);

  await evalJS(`(function(){
    window.AndroidBridge.httpGet = function(){ return ''; };
    document.querySelector('#btnUpdate').click();
    return true;
  })()`);
  await sleep(200);
  const updFail = await evalJS(`(function(){ return { toast: document.querySelector('#toast').textContent, dlg: document.querySelector('#dlg').open }; })()`);
  check('检查更新：拿不到数据 → 提示失败，不弹窗', updFail.toast.includes('检查更新失败') && !updFail.dlg, updFail);
  await evalJS(`(function(){ try { delete window.AndroidBridge; } catch (e) { window.AndroidBridge = undefined; } return true; })()`);

  // 9.5 新建“日程”：没有完成圈；起止时间选填
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="cal"]').click(); return true; })()`);
  await sleep(200);
  await evalJS(`(function(){
    var seg = [...document.querySelectorAll('#typeSeg .seg-btn')];
    seg.find(function(b){ return b.dataset.type === 'event'; }).click();
    return true;
  })()`);
  await sleep(150);
  const evMode = await evalJS(`(function(){
    return {
      eventWrap: !document.querySelector('#timeWrapEvent').classList.contains('hidden'),
      todoWrap: !document.querySelector('#timeWrapTodo').classList.contains('hidden'),
      start: document.querySelector('#eventStart').value, end: document.querySelector('#eventEnd').value,
      placeholder: document.querySelector('#noteText').getAttribute('placeholder'),
      segActive: document.querySelector('#typeSeg .seg-btn.active') ? document.querySelector('#typeSeg .seg-btn.active').dataset.type : ''
    };
  })()`);
  check('切到“日程”：出现起止时间输入但默认留空（选填，不再预填）', evMode.eventWrap && !evMode.todoWrap && evMode.start === '' && evMode.end === '' && evMode.placeholder === '这段时间做什么…' && evMode.segActive === 'event', evMode);

  // 两边都填时仍检查先后
  await evalJS(`(function(){
    document.querySelector('#eventStart').value = '16:00';
    document.querySelector('#eventEnd').value = '15:00';
    document.querySelector('#noteText').value = '坏日程';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(150);
  const badEv = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var k = Object.keys(stored)[0];
    return { count: stored[k].length, toast: document.querySelector('#toast').textContent, inputKept: document.querySelector('#noteText').value };
  })()`);
  check('起止都填且倒置会被拦下，不入库且保留输入', badEv.count === 1 && badEv.toast === '结束时间要晚于开始时间' && badEv.inputKept === '坏日程', badEv);

  // 起止都填
  await evalJS(`(function(){
    document.querySelector('#eventStart').value = '14:00';
    document.querySelector('#eventEnd').value = '15:30';
    document.querySelector('#noteText').value = '组会';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(250);
  // 只填开始
  await evalJS(`(function(){
    document.querySelector('#eventStart').value = '08:00';
    document.querySelector('#eventEnd').value = '';
    document.querySelector('#noteText').value = '只填开始';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(200);
  // 只填结束
  await evalJS(`(function(){
    document.querySelector('#eventStart').value = '';
    document.querySelector('#eventEnd').value = '20:00';
    document.querySelector('#noteText').value = '只填结束';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(200);
  // 起止都不填
  await evalJS(`(function(){
    document.querySelector('#eventStart').value = '';
    document.querySelector('#eventEnd').value = '';
    document.querySelector('#noteText').value = '无时间的日程';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(300);
  const afterEv = await evalJS(`(function(){
    var items = [...document.querySelectorAll('#noteList .note')].map(function(li){
      return {
        text: li.querySelector('.ntext').textContent,
        event: li.classList.contains('event'),
        hasCheck: !!li.querySelector('.check'),
        time: li.querySelector('.ntime') ? li.querySelector('.ntime').textContent : ''
      };
    });
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var k = Object.keys(stored)[0];
    var evs = stored[k].filter(function(n){ return n.type === 'event'; });
    return { items: items, evs: evs, count: document.querySelector('#dayCount').textContent,
             inputsCleared: document.querySelector('#eventStart').value === '' && document.querySelector('#eventEnd').value === '' && document.querySelector('#noteText').value === '' };
  })()`);
  const evs = afterEv.evs || [];
  const ev1 = evs.find(function(n){ return n.text === '组会'; }) || {};
  const ev2 = evs.find(function(n){ return n.text === '只填开始'; }) || {};
  const ev3 = evs.find(function(n){ return n.text === '只填结束'; }) || {};
  const ev4 = evs.find(function(n){ return n.text === '无时间的日程'; }) || {};
  const evSeq = afterEv.items.map(function(i){ return i.text; }).join('|');
  const evOk = afterEv.items.length === 5 && afterEv.count === '5 条' &&
    evSeq === '只填开始|组会|只填结束|写作业和复习|无时间的日程' &&
    afterEv.items.every(function(i){ return i.hasCheck === (i.text === '写作业和复习'); }) &&
    afterEv.items[0].time === '08:00 起' && afterEv.items[1].time === '14:00–15:30' && afterEv.items[2].time === '至 20:00' && afterEv.items[3].time === '' && afterEv.items[4].time === '' &&
    ev1.start === '14:00' && ev1.end === '15:30' && ev2.start === '08:00' && ev2.end === '' && ev3.start === '' && ev3.end === '20:00' && ev4.start === '' && ev4.end === '' &&
    ev1.done === undefined && ev4.done === undefined && afterEv.inputsCleared;
  check('日程四种填法都行（都填/只填开始/只填结束/都不填），无完成圈且按时间排序', evOk, { evSeq: evSeq, count: afterEv.count, items: afterEv.items, evs: evs, inputsCleared: afterEv.inputsCleared });
  const evGeo = await evalJS(`(function(){
    document.querySelector('#toast').classList.remove('show');
    var seg = document.querySelector('#typeSeg').getBoundingClientRect();
    var a = document.querySelector('#eventStart').getBoundingClientRect();
    var b = document.querySelector('#eventEnd').getBoundingClientRect();
    var box = document.querySelector('.addbox').getBoundingClientRect();
    return { segRight: Math.round(seg.right), startLeft: Math.round(a.left), startW: Math.round(a.width), endRight: Math.round(b.right), boxRight: Math.round(box.right), gap: Math.round(a.left - seg.right), ok: a.left >= seg.right && b.right <= box.right && a.width > 40 };
  })()`);
  check('日程模式：时间输入框在类型切换右侧、不重叠也不超出输入框', evGeo.ok && evGeo.gap >= 0, evGeo);
  await sleep(400);
  await shot('03b-cal-event.png');

  await evalJS(`(function(){
    document.querySelector('#typeSeg .seg-btn[data-type="todo"]').click();
    return true;
  })()`);
  await sleep(120);
  const backTodo = await evalJS(`(function(){
    return { todoWrap: !document.querySelector('#timeWrapTodo').classList.contains('hidden'), eventWrap: !document.querySelector('#timeWrapEvent').classList.contains('hidden'), placeholder: document.querySelector('#noteText').getAttribute('placeholder') };
  })()`);
  check('切回“待办”：恢复时钟按钮与原占位', backTodo.todoWrap && !backTodo.eventWrap && backTodo.placeholder === '要做什么…', backTodo);

  // 10. 按天导出日记：日记页“导出这一天”
  await evalJS(`(function(){
    window.__cap = null; window.__capType = ''; window.__capName = '';
    var OrigBlob = window.Blob;
    window.Blob = function(parts, opts){ window.__cap = parts.join(''); window.__capType = (opts && opts.type) || ''; return new OrigBlob(parts, opts); };
    HTMLAnchorElement.prototype.click = function(){ window.__capName = this.download; };
    return true;
  })()`);
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="diary"]').click(); return true; })()`);
  await sleep(250);
  await evalJS(`(function(){ document.querySelector('#diaryExport').click(); return true; })()`);
  await sleep(250);
  const dayExp = await evalJS(`(function(){
    return { name: window.__capName, type: window.__capType, text: window.__cap, toast: document.querySelector('#toast').textContent };
  })()`);
  const dayText = dayExp.text || '';
  const dayOk = /^日迹-\d{4}-\d{2}-\d{2}\.txt$/.test(dayExp.name) && (dayExp.type || '').startsWith('text/plain') &&
    dayText.charCodeAt(0) === 0xFEFF &&
    dayText.indexOf('\uFEFF━━━━━━━ 2026年12月21日 周一 ━━━━━━━\n\n今天把计划写好了。\n') === 0 &&
    !dayText.includes('【未完成日程】') && !dayText.includes('写作业和复习') && !dayText.includes('组会');
  check('导出这一天：文件名/内容只有当天日记，不带待办和日程', dayOk && dayExp.toast.indexOf('已开始下载') === 0, { name: dayExp.name, type: dayExp.type, toast: dayExp.toast, head: dayText.slice(0, 80), ok: dayOk });

  await evalJS(`(function(){ window.__capName = ''; window.__cap = null; document.querySelector('#nextDay').click(); return true; })()`);
  await sleep(250);
  await evalJS(`(function(){ document.querySelector('#diaryExport').click(); return true; })()`);
  await sleep(200);
  const noDiaryExp = await evalJS(`(function(){ return { toast: document.querySelector('#toast').textContent, name: window.__capName, value: document.querySelector('#diaryText').value }; })()`);
  check('没有日记的那天点导出：只提示，不下载', noDiaryExp.toast === '这一天还没有日记或心情' && noDiaryExp.name === '' && noDiaryExp.value === '', noDiaryExp);
  await evalJS(`(function(){ document.querySelector('#prevDay').click(); return true; })()`);
  await sleep(200);

  // 10b. 备份页“导出日记（按天）”：列出所有写过日记的日期，点一天导一天
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="data"]').click(); return true; })()`);
  await sleep(200);
  await evalJS(`(function(){ document.querySelector('#btnExport').click(); return true; })()`);
  await sleep(200);
  const expDlg = await evalJS(`(function(){
    return { open: document.querySelector('#dlg').open, title: document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '',
             rows: [...document.querySelectorAll('#dayList .day-row')].map(function(b){ return { key: b.dataset.key, title: b.querySelector('b').textContent, preview: b.querySelector('em').textContent }; }) };
  })()`);
  check('导出面板列出每天的日记，新的在前', expDlg.open && expDlg.title === '导出日记（按天）' && expDlg.rows.length === 2 && expDlg.rows[0].key === '2026-12-21' && expDlg.rows[0].title === '2026年12月21日 周一' && expDlg.rows[1].key === '2026-12-20' && expDlg.rows[1].preview.includes('昨天什么也没干'), expDlg);
  await shot('05b-export-days.png');
  await evalJS(`(function(){ window.__capName = ''; window.__cap = null; document.querySelectorAll('#dayList .day-row')[1].click(); return true; })()`);
  await sleep(250);
  const ydayExp = await evalJS(`(function(){ return { name: window.__capName, text: window.__cap, dlgOpen: document.querySelector('#dlg').open, toast: document.querySelector('#toast').textContent }; })()`);
  const yText = ydayExp.text || '';
  check('点昨天：导出昨天的 txt（多行日记保留），面板自动关闭', ydayExp.name === '日迹-2026-12-20.txt' && yText.includes('2026年12月20日 周日') && yText.includes('昨天什么也没干。\n第二行，留着空行测试。') && !ydayExp.dlgOpen && !yText.includes('今天把计划写好了'), { name: ydayExp.name, dlgOpen: ydayExp.dlgOpen, tail: yText.slice(-60) });

  // 11. 按天日记导入：只更新对应日期的日记，不动其他日期和日程
  const editedToday = '\uFEFF' + '━━━━━━━ 2026年12月21日 周一 ━━━━━━━\n\n从文件里导入的今天。\n第二行。\n';
  await evalJS(`(function(){ document.querySelector('#btnImportPaste').click(); return true; })()`);
  await sleep(150);
  await evalJS(`(function(){ document.querySelector('#pasteArea').value = ${JSON.stringify(editedToday)}; document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(150);
  const mergeDlg = await evalJS(`(function(){ return { title: document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '', text: document.querySelector('#dlg .dlg-text') ? document.querySelector('#dlg .dlg-text').textContent : '' }; })()`);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(200);
  const afterMerge = await evalJS(`(function(){
    var n = JSON.parse(localStorage.getItem('riji.notes.v1')), d = JSON.parse(localStorage.getItem('riji.diary.v1'));
    var nk = Object.keys(n);
    var totalNotes = nk.reduce(function(a, k){ return a + n[k].length; }, 0);
    return { todayDiary: d['2026-12-21'] && d['2026-12-21'].text, ydayDiary: d['2026-12-20'] && d['2026-12-20'].text, diaryDays: Object.keys(d).length,
             totalNotes: totalNotes, hasEvent: nk.some(function(k){ return n[k].some(function(x){ return x.type === 'event'; }); }) };
  })()`);
  check('日记 txt 导入是“合并”：只替换文件里那天的日记，待办/日程和其他日记不动',
    mergeDlg.title === '导入日记' && mergeDlg.text.includes('1 篇日记') && mergeDlg.text.includes('12月21日') &&
    afterMerge.todayDiary === '从文件里导入的今天。\n第二行。' && afterMerge.ydayDiary === '昨天什么也没干。\n第二行，留着空行测试。' && afterMerge.diaryDays === 2 && afterMerge.totalNotes === 5 && afterMerge.hasEvent,
    { dlg: mergeDlg.text.slice(0, 60), afterMerge: afterMerge });

  // 11b. 旧版合并 txt（带【未完成日程】）仍按完整备份覆盖
  const legacyTxt = '日迹\n导出时间：2026-12-20 10:00\n内容：日记和未完成的日程\n\n━━━━━━━ 2026年12月20日 周日 ━━━━━━━\n\n【日记】\n旧版合并的日记\n\n【未完成日程】\n- [09:30] 旧版待办\n- 旧版无时间待办\n';
  await evalJS(`(function(){ document.querySelector('#btnImportPaste').click(); return true; })()`);
  await sleep(150);
  await evalJS(`(function(){ document.querySelector('#pasteArea').value = ${JSON.stringify(legacyTxt)}; document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(150);
  const legacyDlg = await evalJS(`(function(){ return { title: document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '', text: document.querySelector('#dlg .dlg-text') ? document.querySelector('#dlg .dlg-text').textContent : '' }; })()`);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(200);
  const afterLegacy = await evalJS(`(function(){
    var n = JSON.parse(localStorage.getItem('riji.notes.v1')), d = JSON.parse(localStorage.getItem('riji.diary.v1'));
    return { noteDays: Object.keys(n), noteTexts: n['2026-12-20'] ? n['2026-12-20'].map(function(x){ return x.text; }) : [], noteTime: n['2026-12-20'] && n['2026-12-20'][0].time, diaryText: d['2026-12-20'] && d['2026-12-20'].text, stats: document.querySelector('#stNotes').textContent };
  })()`);
  check('旧版合并 txt 按完整备份覆盖导入', legacyDlg.title === '导入完整备份' && legacyDlg.text.includes('覆盖') && afterLegacy.noteDays.length === 1 && afterLegacy.noteTexts.join('|') === '旧版待办|旧版无时间待办' && afterLegacy.noteTime === '09:30' && afterLegacy.diaryText === '旧版合并的日记' && afterLegacy.stats === '2', { legacyDlg: legacyDlg.title, afterLegacy: afterLegacy });

  // 12. 旧版 JSON 备份仍能导入
  const backup = JSON.stringify({
    app: 'riji', version: 1, exportedAt: '2026-12-20T10:00:00.000Z',
    notes: { '2026-12-20': [{ id: 'a1', text: '导入的日程', time: '14:00', done: false, createdAt: 1 }, { id: 'a2', type: 'event', text: '导入的日程块', start: '16:00', end: '17:00', createdAt: 2 }] },
    diary: { '2026-12-20': { text: '导入的日记内容', updatedAt: 1766220000000 } }
  });
  await evalJS(`(function(){ document.querySelector('#btnImportPaste').click(); return true; })()`);
  await sleep(150);
  await evalJS(`(function(){ document.querySelector('#pasteArea').value = ${JSON.stringify(backup)}; document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(150);
  const jsonDlg = await evalJS(`document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : ''`);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(200);
  const afterJson = await evalJS(`(function(){
    var n = JSON.parse(localStorage.getItem('riji.notes.v1')), d = JSON.parse(localStorage.getItem('riji.diary.v1'));
    var arr = n['2026-12-20'] || [];
    return { noteText: arr[0] && arr[0].text, noteTime: arr[0] && arr[0].time, evType: arr[1] && arr[1].type, evStart: arr[1] && arr[1].start, evEnd: arr[1] && arr[1].end,
             diaryText: d['2026-12-20'] && d['2026-12-20'].text, stats: document.querySelector('#stNotes').textContent };
  })()`);
  check('旧版 json 备份仍然能导入，日程块类型也保留', jsonDlg === '导入完整备份' && afterJson.noteText === '导入的日程' && afterJson.noteTime === '14:00' && afterJson.evType === 'event' && afterJson.evStart === '16:00' && afterJson.evEnd === '17:00' && afterJson.diaryText === '导入的日记内容' && afterJson.stats === '2', afterJson);

  // 13. 坏内容被拒绝
  for (const bad of ['{"hello": 1}', '随便写的一段话']) {
    await evalJS(`(function(){ document.querySelector('#btnImportPaste').click(); return true; })()`);
    await sleep(100);
    await evalJS(`(function(){ document.querySelector('#pasteArea').value = ${JSON.stringify(bad)}; document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
    await sleep(150);
    const badRes = await evalJS(`(function(){
      return { open: document.querySelector('#dlg').open, toast: document.querySelector('#toast').textContent, notes: JSON.parse(localStorage.getItem('riji.notes.v1'))['2026-12-20'][0].text };
    })()`);
    check('无关内容不会被当成导出文件：' + bad.slice(0, 8), !badRes.open && badRes.toast.includes('不是日迹') && badRes.notes === '导入的日程', badRes);
  }

  // 14. 清空
  await evalJS(`(function(){ document.querySelector('#btnClear').click(); return true; })()`);
  await sleep(120);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="ok"]').click(); return true; })()`);
  await sleep(150);
  const afterClear = await evalJS(`(function(){
    return { n: localStorage.getItem('riji.notes.v1'), d: localStorage.getItem('riji.diary.v1'), st: document.querySelector('#stNotes').textContent };
  })()`);
  check('清空后存储归零', afterClear.n === '{}' && afterClear.d === '{}' && afterClear.st === '0', afterClear);

  // 14b. 手机浏览器（Android UA）导出兜底：没有系统分享能力时，弹复制/下载面板
  const uaOrig = await evalJS('navigator.userAgent');
  await send('Emulation.setUserAgentOverride', { userAgent: 'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36' });
  await evalJS(`(function(){
    try { Object.defineProperty(navigator, 'canShare', { value: undefined, configurable: true }); } catch (e) {}
    try { Object.defineProperty(navigator, 'share', { value: undefined, configurable: true }); } catch (e) {}
    document.querySelector('.tab[data-tab="cal"]').click();
    return true;
  })()`);
  await sleep(200);
  await evalJS(`(function(){ document.querySelector('#noteText').value = '导出兜底测试'; document.querySelector('#addbar').requestSubmit(); return true; })()`);
  await sleep(200);
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="diary"]').click(); return true; })()`);
  await sleep(200);
  await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    ta.value = '手机导出的日记内容。';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`);
  await sleep(800);
  const apkRowHidden = await evalJS(`document.querySelector('#rowApk').classList.contains('hidden')`);
  await evalJS(`(function(){ window.__capName = ''; window.__cap = null; document.querySelector('#diaryExport').click(); return true; })()`);
  await sleep(300);
  const fb = await evalJS(`(function(){
    var area = document.querySelector('#exportArea');
    return { open: document.querySelector('#dlg').open, title: document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '',
             hasText: !!area && area.value.includes('手机导出的日记内容。') && area.value.includes('2026年12月21日') && area.value.charCodeAt(0) !== 0xFEFF,
             btns: [...document.querySelectorAll('#dlg .btn')].map(function(b){ return b.textContent; }) };
  })()`);
  check('手机导出兜底：没有分享能力时弹出复制/下载面板，内容带头部且去掉了 BOM', fb.open && fb.title === '导出到本机' && fb.hasText && fb.btns.includes('复制全文') && fb.btns.includes('下载'), fb);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="copy"]').click(); return true; })()`);
  await sleep(400);
  const copyRes = await evalJS(`(function(){ return { btn: document.querySelector('#dlg [data-act="copy"]').textContent, note: document.querySelector('#dlg #exportNote').textContent }; })()`);
  check('复制全文：按钮或提示给出明确反馈', (copyRes.btn === '已复制' || copyRes.note.includes('长按')) && copyRes.note.length > 0, copyRes);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="dl"]').click(); return true; })()`);
  await sleep(150);
  const dlRes = await evalJS(`document.querySelector('#dlg #exportNote').textContent`);
  check('面板里的下载按钮有结果提示', dlRes.includes('下载'), dlRes);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="cancel"]').click(); return true; })()`);
  await sleep(100);
  check('“下载安卓安装包”入口在本地不出现在页面里', apkRowHidden === true);
  await send('Emulation.setUserAgentOverride', { userAgent: uaOrig });

  // 14c. 日历左右滑动切月
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="cal"]').click(); return true; })()`);
  await sleep(200);
  const swipe = await evalJS(`(function(){
    var grid = document.querySelector('#calGrid');
    var r = grid.getBoundingClientRect();
    var cy = r.top + r.height / 2, x0 = r.left + r.width * 0.72;
    function pe(type, x, y, id) {
      grid.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: id, pointerType: 'touch', isPrimary: true, clientX: x, clientY: y }));
    }
    var before = { month: document.querySelector('#monthTitle').textContent, sel: document.querySelector('#dayTitle').textContent };
    // 竖向滑动：不该切月
    pe('pointerdown', x0, cy, 21); pe('pointermove', x0 - 8, cy - 70, 21); pe('pointerup', x0 - 12, cy - 110, 21);
    var afterVertical = document.querySelector('#monthTitle').textContent;
    // 向左滑 → 下个月
    pe('pointerdown', x0, cy, 11); pe('pointermove', x0 - 30, cy, 11); pe('pointermove', x0 - 96, cy, 11); pe('pointerup', x0 - 130, cy, 11);
    var afterNext = { month: document.querySelector('#monthTitle').textContent, anim: grid.classList.contains('swipe-next'), sel: document.querySelector('#dayTitle').textContent };
    return { before: before, afterVertical: afterVertical, afterNext: afterNext };
  })()`);
  check('滑动切月：左滑到下个月（2027年1月）并带动画，选中日期不变；竖滑不切月', swipe.before.month === '2026年12月' && swipe.afterVertical === '2026年12月' && swipe.afterNext.month === '2027年1月' && swipe.afterNext.anim === true && swipe.afterNext.sel === swipe.before.sel, swipe);
  await sleep(320);
  const swipeBack = await evalJS(`(function(){
    var grid = document.querySelector('#calGrid');
    var r = grid.getBoundingClientRect();
    var cy = r.top + r.height / 2, x0 = r.left + r.width * 0.28;
    function pe(type, x) {
      grid.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: 31, pointerType: 'touch', isPrimary: true, clientX: x, clientY: cy }));
    }
    pe('pointerdown', x0); pe('pointermove', x0 + 40); pe('pointermove', x0 + 100); pe('pointerup', x0 + 130);
    return { month: document.querySelector('#monthTitle').textContent, anim: grid.classList.contains('swipe-prev') };
  })()`);
  check('滑动切月：右滑回到上个月并带反向动画', swipeBack.month === '2026年12月' && swipeBack.anim === true, swipeBack);
  await sleep(320);

  // 14d. 一句话：解析、创建、跳日期、语音回调
  async function typeQuick(v) {
    await evalJS(`(function(){
      var inp = document.querySelector('#quickInput');
      inp.value = ${JSON.stringify(v)};
      inp.dispatchEvent(new Event('input', { bubbles: true }));
      return true;
    })()`);
    await sleep(80);
  }
  await evalJS(`(function(){ document.querySelector('#quickOpen').click(); return true; })()`);
  await sleep(150);
  const qOpen = await evalJS(`(function(){
    return { open: document.querySelector('#dlg').open, quickCls: document.querySelector('#dlg').classList.contains('quick'),
             title: document.querySelector('#dlg h3').textContent, hasInput: !!document.querySelector('#quickInput'), hasMic: !!document.querySelector('#quickMic'),
             hint: document.querySelector('#quickPrev').textContent, okDisabled: document.querySelector('#quickOk').disabled };
  })()`);
  check('日历顶部多出“一句话”入口，点开有输入框、麦克风和使用提示', qOpen.open && qOpen.quickCls && qOpen.title === '一句话' && qOpen.hasInput && qOpen.hasMic && qOpen.hint.indexOf('1月24日') >= 0 && qOpen.okDisabled === true, qOpen);

  await typeQuick('1月24日提醒我交报告');
  const q1 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             text: document.querySelector('#quickPrev .qp-text') ? document.querySelector('#quickPrev .qp-text').textContent : '',
             okText: document.querySelector('#quickOk').textContent, disabled: document.querySelector('#quickOk').disabled };
  })()`);
  check('解析“1月24日提醒我交报告”：明年 1 月 24 日（周日）· 待办 · 交报告', q1.chips.indexOf('2027年1月24日 周日') >= 0 && q1.chips.indexOf('待办') >= 0 && q1.text === '交报告' && !q1.disabled && q1.okText === '添加', q1);
  await shot('03c-cal-quick.png');
  await evalJS(`(function(){ document.querySelector('#quickOk').click(); return true; })()`);
  await sleep(200);
  const q1After = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var arr = stored['2027-01-24'] || [];
    var selEl = document.querySelector('#calGrid .day.sel');
    return { dlgOpen: document.querySelector('#dlg').open, month: document.querySelector('#monthTitle').textContent,
             dayTitle: document.querySelector('#dayTitle').textContent, selKey: selEl ? selEl.dataset.key : '',
             items: [...document.querySelectorAll('#noteList .note')].map(function(li){ return { text: li.querySelector('.ntext').textContent, hasCheck: !!li.querySelector('.check'), time: li.querySelector('.ntime') ? li.querySelector('.ntime').textContent : '' }; }),
             stored: arr, toast: document.querySelector('#toast').textContent };
  })()`);
  check('一句话创建：自动翻到 2027 年 1 月、选中 1 月 24 日，待办“交报告”入库', !q1After.dlgOpen && q1After.month === '2027年1月' && q1After.dayTitle === '1月24日' && q1After.selKey === '2027-01-24' && q1After.items.length === 1 && q1After.items[0].text === '交报告' && q1After.items[0].hasCheck && q1After.items[0].time === '' && q1After.stored.length === 1 && q1After.stored[0].done === false && q1After.stored[0].time === '' && q1After.toast.indexOf('已记到') === 0, q1After);

  await evalJS(`(function(){ document.querySelector('#quickOpen').click(); return true; })()`);
  await sleep(120);
  await typeQuick('明天下午2点到4点 组会');
  const q2 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             text: document.querySelector('#quickPrev .qp-text') ? document.querySelector('#quickPrev .qp-text').textContent : '',
             disabled: document.querySelector('#quickOk').disabled };
  })()`);
  check('解析时间区间“明天下午2点到4点 组会”：明天 14:00–16:00 日程', q2.chips.indexOf('2026年12月22日 周二') >= 0 && q2.chips.indexOf('日程') >= 0 && q2.chips.indexOf('14:00–16:00') >= 0 && q2.text === '组会' && !q2.disabled, q2);
  await evalJS(`(function(){ document.querySelector('#quickOk').click(); return true; })()`);
  await sleep(200);
  const q2After = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'))['2026-12-22'] || [];
    var li = document.querySelector('#noteList .note');
    return { selKey: document.querySelector('#calGrid .day.sel') ? document.querySelector('#calGrid .day.sel').dataset.key : '',
             stored: stored, hasCheck: !!li.querySelector('.check'), time: li.querySelector('.ntime') ? li.querySelector('.ntime').textContent : '', text: li.querySelector('.ntext').textContent };
  })()`);
  check('一句话创建日程：落到 12 月 22 日，无完成圈，显示 14:00–16:00', q2After.selKey === '2026-12-22' && q2After.stored.length === 1 && q2After.stored[0].type === 'event' && q2After.stored[0].start === '14:00' && q2After.stored[0].end === '16:00' && q2After.stored[0].text === '组会' && !q2After.hasCheck && q2After.time === '14:00–16:00' && q2After.text === '组会', q2After);

  await evalJS(`(function(){ document.querySelector('#quickOpen').click(); return true; })()`);
  await sleep(120);
  await typeQuick('2月14日');
  const q3 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             hint: document.querySelector('#quickPrev').textContent,
             okText: document.querySelector('#quickOk').textContent, disabled: document.querySelector('#quickOk').disabled };
  })()`);
  check('只写“2月14日”：按钮变成“跳到这一天”', q3.chips.indexOf('2027年2月14日 周日') >= 0 && q3.hint.indexOf('只说了日期') >= 0 && q3.okText === '跳到这一天' && !q3.disabled, q3);
  await evalJS(`(function(){ document.querySelector('#quickOk').click(); return true; })()`);
  await sleep(200);
  const q3After = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    return { selKey: document.querySelector('#calGrid .day.sel') ? document.querySelector('#calGrid .day.sel').dataset.key : '',
             month: document.querySelector('#monthTitle').textContent, hasNote: !!stored['2027-02-14'], toast: document.querySelector('#toast').textContent };
  })()`);
  check('只写日期确认后：直接跳到 2027-02-14，不新建记录', q3After.selKey === '2027-02-14' && q3After.month === '2027年2月' && !q3After.hasNote && q3After.toast.indexOf('已跳到') === 0, q3After);

  await evalJS(`(function(){ document.querySelector('#quickOpen').click(); return true; })()`);
  await sleep(120);
  await typeQuick('买牛奶');
  const q4 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             text: document.querySelector('#quickPrev .qp-text') ? document.querySelector('#quickPrev .qp-text').textContent : '',
             hint: document.querySelector('#quickPrev').textContent, okText: document.querySelector('#quickOk').textContent };
  })()`);
  check('只说“买牛奶”：默认记到当前选中的 2027-02-14，并给提示', q4.chips.indexOf('2027年2月14日 周日') >= 0 && q4.text === '买牛奶' && q4.hint.indexOf('没说日期') >= 0 && q4.okText === '添加', q4);

  await typeQuick('下午4点到2点 组会');
  const q5 = await evalJS(`(function(){ return { hint: document.querySelector('#quickPrev').textContent, disabled: document.querySelector('#quickOk').disabled }; })()`);
  check('时间区间倒置（下午4点到2点）：预检报错并禁用确定', q5.hint.indexOf('结束时间要晚于开始时间') >= 0 && q5.disabled === true, q5);

  await evalJS(`(function(){
    window.__voiceCalled = false;
    window.AndroidBridge = { startVoice: function(){ window.__voiceCalled = true; return true; } };
    return true;
  })()`);
  await typeQuick('');
  await evalJS(`(function(){ document.querySelector('#quickMic').click(); return true; })()`);
  await sleep(80);
  const micOn = await evalJS(`(function(){ return { on: document.querySelector('#quickMic').classList.contains('on'), called: window.__voiceCalled === true }; })()`);
  check('点麦克风：调起原生语音桥，按钮进入收音状态', micOn.on && micOn.called, micOn);
  await evalJS(`(function(){ if (window.__onVoiceResult) window.__onVoiceResult('下周三早上8点半 体检'); return true; })()`);
  await sleep(100);
  const voiceRes = await evalJS(`(function(){
    return { value: document.querySelector('#quickInput').value, on: document.querySelector('#quickMic').classList.contains('on'),
             chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             text: document.querySelector('#quickPrev .qp-text') ? document.querySelector('#quickPrev .qp-text').textContent : '', disabled: document.querySelector('#quickOk').disabled };
  })()`);
  check('语音识别结果“下周三早上8点半 体检”：回填输入框并解析为 2026-12-30 08:30 待办', voiceRes.value === '下周三早上8点半 体检' && !voiceRes.on && voiceRes.chips.indexOf('2026年12月30日 周三') >= 0 && voiceRes.chips.indexOf('08:30') >= 0 && voiceRes.chips.indexOf('待办') >= 0 && voiceRes.text === '体检' && !voiceRes.disabled, voiceRes);
  await evalJS(`(function(){ document.querySelector('#dlg [data-act="cancel"]').click(); try { delete window.AndroidBridge; } catch (e) { window.AndroidBridge = undefined; } return true; })()`);
  await sleep(120);
  const qClosed = await evalJS(`(function(){ var stored = JSON.parse(localStorage.getItem('riji.notes.v1')); return { open: document.querySelector('#dlg').open, has30: !!stored['2026-12-30'] }; })()`);
  check('取消后关闭弹窗，语音解析的内容不会偷偷入库', !qClosed.open && !qClosed.has30, qClosed);
  await evalJS(`(function(){ var t = document.querySelector('#calToday'); if (t) t.click(); return true; })()`);
  await sleep(150);


  // 14e. 一句话切“日程”：单个时间 / 不带时间都能建日程
  await evalJS(`(function(){ document.querySelector('#quickOpen').click(); return true; })()`);
  await sleep(120);
  await typeQuick('明天下午3点 复盘');
  const qt1 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             segActive: document.querySelector('#quickSeg .seg-btn.active') ? document.querySelector('#quickSeg .seg-btn.active').dataset.type : '' };
  })()`);
  check('一句话默认待办：单个时间 15:00 仍是待办', qt1.segActive === 'todo' && qt1.chips.indexOf('待办') >= 0 && qt1.chips.indexOf('15:00') >= 0, qt1);
  await evalJS(`(function(){ document.querySelector('#quickSeg .seg-btn[data-type="event"]').click(); return true; })()`);
  await sleep(80);
  const qt2 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             segActive: document.querySelector('#quickSeg .seg-btn.active') ? document.querySelector('#quickSeg .seg-btn.active').dataset.type : '',
             disabled: document.querySelector('#quickOk').disabled };
  })()`);
  check('一句话切到“日程”：单个时间显示为“15:00 起”', qt2.segActive === 'event' && qt2.chips.indexOf('日程') >= 0 && qt2.chips.indexOf('15:00 起') >= 0 && !qt2.disabled, qt2);
  await shot('03d-quick-event.png');
  await evalJS(`(function(){ document.querySelector('#quickOk').click(); return true; })()`);
  await sleep(200);
  const qt3 = await evalJS(`(function(){
    var stored = (JSON.parse(localStorage.getItem('riji.notes.v1'))['2026-12-22'] || []).filter(function(n){ return n.text === '复盘'; });
    var lis = [...document.querySelectorAll('#noteList .note')];
    var li = lis.find(function(el){ var t = el.querySelector('.ntext'); return t && t.textContent === '复盘'; }) || lis[0];
    return { selKey: document.querySelector('#calGrid .day.sel') ? document.querySelector('#calGrid .day.sel').dataset.key : '',
             stored: stored, hasCheck: !!li.querySelector('.check'), time: li.querySelector('.ntime') ? li.querySelector('.ntime').textContent : '', text: li.querySelector('.ntext').textContent };
  })()`);
  check('一句话建单时日程：入库 type=event、start=15:00、end 为空、无完成圈', qt3.selKey === '2026-12-22' && qt3.stored.length === 1 && qt3.stored[0].type === 'event' && qt3.stored[0].start === '15:00' && qt3.stored[0].end === '' && !qt3.hasCheck && qt3.time === '15:00 起' && qt3.text === '复盘', qt3);

  await evalJS(`(function(){ document.querySelector('#quickOpen').click(); return true; })()`);
  await sleep(120);
  await typeQuick('后天 交材料');
  await evalJS(`(function(){ document.querySelector('#quickSeg .seg-btn[data-type="event"]').click(); return true; })()`);
  await sleep(80);
  const qt4 = await evalJS(`(function(){
    return { chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             text: document.querySelector('#quickPrev .qp-text') ? document.querySelector('#quickPrev .qp-text').textContent : '' };
  })()`);
  check('一句话日程不带时间：预览只有日期 + 日程类型，不显示时间', qt4.chips.indexOf('2026年12月23日 周三') >= 0 && qt4.chips.indexOf('日程') >= 0 && qt4.chips.length === 2 && qt4.text === '交材料', qt4);
  await evalJS(`(function(){ document.querySelector('#quickOk').click(); return true; })()`);
  await sleep(200);
  const qt5 = await evalJS(`(function(){
    var stored = (JSON.parse(localStorage.getItem('riji.notes.v1'))['2026-12-23'] || []).filter(function(n){ return n.text === '交材料'; });
    var lis = [...document.querySelectorAll('#noteList .note')];
    var li = lis.find(function(el){ var t = el.querySelector('.ntext'); return t && t.textContent === '交材料'; }) || lis[0];
    return { stored: stored, hasCheck: !!li.querySelector('.check'), time: li.querySelector('.ntime') ? li.querySelector('.ntime').textContent : '' };
  })()`);
  check('一句话建无时间日程：入库为 event、起止为空、无完成圈', qt5.stored.length === 1 && qt5.stored[0].type === 'event' && qt5.stored[0].start === '' && qt5.stored[0].end === '' && qt5.stored[0].done === undefined && !qt5.hasCheck && qt5.time === '', qt5);

  // 14f. 顶部“一句话”按钮：微信式按住说话（按住播报、松手识别、上滑取消）
  await evalJS(`(function(){
    window.__voiceState = { start: 0, stop: 0, cancel: 0, startRes: true };
    window.AndroidBridge = {
      startVoiceHold: function(){ window.__voiceState.start++; return window.__voiceState.startRes; },
      stopVoiceHold: function(){ window.__voiceState.stop++; },
      cancelVoiceHold: function(){ window.__voiceState.cancel++; }
    };
    return true;
  })()`);
  const vh1 = await evalJS(`(async function(){
    var btn = document.querySelector('#quickOpen');
    function pe(type, x, y, id) {
      btn.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: id, pointerType: 'touch', isPrimary: true, clientX: x, clientY: y }));
    }
    var r = btn.getBoundingClientRect();
    var x = r.left + r.width / 2, y = r.top + r.height / 2;
    window.__qh = { x: x, y: y };
    pe('pointerdown', x, y, 88);
    await new Promise(function(res){ setTimeout(res, 40); });
    var before = { hud: !document.querySelector('#voiceHud').classList.contains('hidden'), called: window.__voiceState.start };
    await new Promise(function(res){ setTimeout(res, 240); });
    var listening = {
      hudVisible: !document.querySelector('#voiceHud').classList.contains('hidden'),
      hudMain: document.querySelector('#voiceHudMain').textContent,
      hudSub: document.querySelector('#voiceHudSub').textContent,
      label: document.querySelector('#quickOpenLabel').textContent,
      cls: btn.classList.contains('listening') && btn.classList.contains('holding'),
      called: window.__voiceState.start,
      dlgOpen: document.querySelector('#dlg').open
    };
    if (window.__onVoicePartial) window.__onVoicePartial('1月24日 下午3点');
    var partial = { text: document.querySelector('#voiceHudText').textContent, hidden: document.querySelector('#voiceHudText').classList.contains('hidden') };
    return { before: before, listening: listening, partial: partial };
  })()`);
  check('按住“一句话”约 0.2 秒直接开始收音并弹出底部语音面板（微信式：松开结束 / 上滑取消）',
    !vh1.before.hud && vh1.before.called === 0 &&
    vh1.listening.hudVisible && vh1.listening.hudMain === '松开 结束' && vh1.listening.hudSub === '上滑 取消' &&
    vh1.listening.label === '松手结束' && vh1.listening.cls && vh1.listening.called === 1 && !vh1.listening.dlgOpen &&
    vh1.partial.text === '1月24日 下午3点' && !vh1.partial.hidden, vh1);

  const vh2 = await evalJS(`(async function(){
    var btn = document.querySelector('#quickOpen');
    function pe(type, x, y, id) {
      btn.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: id, pointerType: 'touch', isPrimary: true, clientX: x, clientY: y }));
    }
    pe('pointerup', window.__qh.x, window.__qh.y, 88);
    await new Promise(function(res){ setTimeout(res, 90); });
    return {
      hudVisible: !document.querySelector('#voiceHud').classList.contains('hidden'),
      main: document.querySelector('#voiceHudMain').textContent,
      label: document.querySelector('#quickOpenLabel').textContent,
      stop: window.__voiceState.stop, cancel: window.__voiceState.cancel,
      dlgOpen: document.querySelector('#dlg').open
    };
  })()`);
  check('松开手指：结束录音并显示“识别中…”，等识别结果再弹窗',
    vh2.hudVisible && vh2.main === '识别中…' && vh2.label === '识别中…' && vh2.stop === 1 && vh2.cancel === 0 && !vh2.dlgOpen, vh2);

  await evalJS(`(function(){ if (window.__onVoiceResult) window.__onVoiceResult('1月24日 下午3点 复盘会议'); return true; })()`);
  await sleep(160);
  const vh3 = await evalJS(`(function(){
    return { hudHidden: document.querySelector('#voiceHud').classList.contains('hidden'),
             dlgOpen: document.querySelector('#dlg').open, title: document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '',
             value: document.querySelector('#quickInput') ? document.querySelector('#quickInput').value : '',
             chips: [...document.querySelectorAll('#quickPrev .qp-chip')].map(function(s){ return s.textContent; }),
             text: document.querySelector('#quickPrev .qp-text') ? document.querySelector('#quickPrev .qp-text').textContent : '',
             label: document.querySelector('#quickOpenLabel').textContent, listening: document.querySelector('#quickOpen').classList.contains('listening'),
             focused: document.activeElement === document.querySelector('#quickInput') };
  })()`);
  check('说完松手识别出“1月24日 下午3点 复盘会议”：底部面板收起，自动弹窗并填好文字与预览（不弹键盘）',
    vh3.hudHidden && vh3.dlgOpen && vh3.title === '一句话' && vh3.value === '1月24日 下午3点 复盘会议' &&
    vh3.chips.indexOf('2027年1月24日 周日') >= 0 && vh3.chips.indexOf('15:00') >= 0 && vh3.text === '复盘会议' &&
    vh3.label === '一句话' && !vh3.listening && !vh3.focused, vh3);

  const vh4 = await evalJS(`(async function(){
    document.querySelector('#dlg [data-act="cancel"]').click();
    var btn = document.querySelector('#quickOpen');
    function pe(type, x, y, id) {
      btn.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: id, pointerType: 'touch', isPrimary: true, clientX: x, clientY: y }));
    }
    var r = btn.getBoundingClientRect();
    var x = r.left + r.width / 2, y = r.top + r.height / 2;
    pe('pointerdown', x, y, 89);
    await new Promise(function(res){ setTimeout(res, 280); });
    pe('pointermove', x, y - 90, 89);
    var cancelUi = {
      cancelCls: document.querySelector('#voiceHud').classList.contains('cancel'),
      main: document.querySelector('#voiceHudMain').textContent,
      sub: document.querySelector('#voiceHudSub').textContent
    };
    pe('pointermove', x, y, 89);
    var resumed = { main: document.querySelector('#voiceHudMain').textContent, cancelCls: document.querySelector('#voiceHud').classList.contains('cancel') };
    pe('pointermove', x, y - 90, 89);
    pe('pointerup', x, y - 90, 89);
    await new Promise(function(res){ setTimeout(res, 100); });
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    return {
      cancelUi: cancelUi, resumed: resumed,
      cancelCalls: window.__voiceState.cancel, stopCalls: window.__voiceState.stop,
      hudHidden: document.querySelector('#voiceHud').classList.contains('hidden'),
      dlgOpen: document.querySelector('#dlg').open,
      label: document.querySelector('#quickOpenLabel').textContent,
      created: !!(stored['2027-01-24'] && stored['2027-01-24'].some(function(n){ return n.text === '复盘会议'; }))
    };
  })()`);
  check('按住说话上滑 64px 进入“松开 取消”，滑回来可恢复；真的上滑松手则取消且不创建',
    vh4.cancelUi.cancelCls && vh4.cancelUi.main === '松开 取消' && vh4.cancelUi.sub === '下滑 继续' &&
    !vh4.resumed.cancelCls && vh4.resumed.main === '松开 结束' &&
    vh4.cancelCalls === 1 && vh4.hudHidden && !vh4.dlgOpen && vh4.label === '一句话' && !vh4.created, vh4);
  await evalJS(`(function(){ window.__voiceState.startRes = 'need_permission'; return true; })()`);
  const vh5 = await evalJS(`(async function(){
    var btn = document.querySelector('#quickOpen');
    function pe(type, x, y, id) {
      btn.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: id, pointerType: 'touch', isPrimary: true, clientX: x, clientY: y }));
    }
    var r = btn.getBoundingClientRect();
    var x = r.left + r.width / 2, y = r.top + r.height / 2;
    pe('pointerdown', x, y, 90);
    await new Promise(function(res){ setTimeout(res, 280); });
    var res = { toast: document.querySelector('#toast').textContent,
                hudHidden: document.querySelector('#voiceHud').classList.contains('hidden'),
                label: document.querySelector('#quickOpenLabel').textContent,
                listening: btn.classList.contains('listening'), dlgOpen: document.querySelector('#dlg').open };
    pe('pointerup', x, y, 90);
    await new Promise(function(res){ setTimeout(res, 30); });
    return res;
  })()`);
  check('原生返回 need_permission：收起按住面板并提示先允许麦克风权限',
    vh5.toast.indexOf('请允许麦克风权限') >= 0 && vh5.hudHidden && vh5.label === '一句话' && !vh5.listening && !vh5.dlgOpen, vh5);

  await evalJS(`(function(){ try { delete window.AndroidBridge; } catch (e) { window.AndroidBridge = undefined; } return true; })()`);
  await sleep(80);


  // 14g. 灵动岛（JS 侧：设置开关、权限提示、快照同步）
  const islandHidden0 = await evalJS(`document.querySelector('#islandCard').classList.contains('hidden')`);
  check('浏览器/无原生桥时不显示灵动岛设置项', islandHidden0 === true);

  await evalJS(`(function(){
    window.__island = { data: [], setOn: [], next: 'need_overlay', state: { enabled: false, overlay: false, notif: false, running: false, pending: false } };
    window.AndroidBridge = {
      setIslandData: function(json){ window.__island.data.push(JSON.parse(json)); },
      getIslandState: function(){ return JSON.stringify(window.__island.state); },
      setIslandOn: function(v){
        window.__island.setOn.push(v);
        if (v === '0') { window.__island.state.enabled = false; return 'off'; }
        if (window.__island.next === 'on') { window.__island.state.enabled = true; return 'on'; }
        return window.__island.next || 'need_overlay';
      }
    };
    return true;
  })()`);
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="data"]').click(); if (window.__onIslandChange) window.__onIslandChange(); return true; })()`);
  await sleep(150);
  const islandUI1 = await evalJS(`(function(){
    return { hidden: document.querySelector('#islandCard').classList.contains('hidden'),
             sub: document.querySelector('#islandSub').textContent,
             on: document.querySelector('#islandSwitch').classList.contains('on'),
             aria: document.querySelector('#btnIsland').getAttribute('aria-checked') };
  })()`);
  check('有安卓桥时设置页显示“日程/待办灵动岛”，未授权时开关关闭并提示缺悬浮窗权限', !islandUI1.hidden && islandUI1.sub.indexOf('显示在其他应用上层') >= 0 && !islandUI1.on && islandUI1.aria === 'false', islandUI1);

  await evalJS(`(function(){ document.querySelector('#btnIsland').click(); return true; })()`);
  await sleep(120);
  const islandUI2 = await evalJS(`(function(){
    return { called: window.__island.setOn.join(','), toast: document.querySelector('#toast').textContent,
             on: document.querySelector('#islandSwitch').classList.contains('on') };
  })()`);
  check('点开关缺权限：调原生请求“1”并提示允许悬浮窗，开关保持关闭', islandUI2.called === '1' && islandUI2.toast.indexOf('显示在其他应用上层') >= 0 && !islandUI2.on, islandUI2);

  await evalJS(`(function(){
    window.__island.state = { enabled: true, overlay: true, notif: true, running: true, pending: false };
    if (window.__onIslandChange) window.__onIslandChange();
    return true;
  })()`);
  await sleep(80);
  const islandUI3 = await evalJS(`(function(){
    return { sub: document.querySelector('#islandSub').textContent, on: document.querySelector('#islandSwitch').classList.contains('on'),
             aria: document.querySelector('#btnIsland').getAttribute('aria-checked') };
  })()`);
  check('灵动岛开启后：设置项显示“已开启”，开关变亮', islandUI3.on && islandUI3.aria === 'true' && islandUI3.sub.indexOf('已开启') >= 0, islandUI3);

  await evalJS(`(function(){ document.querySelector('#btnIsland').click(); return true; })()`);
  await sleep(120);
  const islandUI4 = await evalJS(`(function(){
    return { last: window.__island.setOn[window.__island.setOn.length - 1], toast: document.querySelector('#toast').textContent,
             on: document.querySelector('#islandSwitch').classList.contains('on') };
  })()`);
  check('再点开关关闭：调原生“0”，提示已关闭且开关熄灭', islandUI4.last === '0' && islandUI4.toast === '灵动岛已关闭' && !islandUI4.on, islandUI4);

  // 快照同步：只收今天起 3 天内、带时间、未完成的日程/待办
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="cal"]').click(); document.querySelector('#calToday').click(); return true; })()`);
  await sleep(150);
  async function addBarNote(type, text, timeOrStart, end) {
    await evalJS(`(function(){
      var seg = document.querySelector('#typeSeg .seg-btn[data-type="${type}"]');
      if (seg) seg.click();
      var inp = document.querySelector('#noteText');
      inp.value = ${JSON.stringify(text)};
      return true;
    })()`);
    await sleep(50);
    if (type === 'event') {
      await evalJS(`(function(){ document.querySelector('#eventStart').value = ${JSON.stringify(timeOrStart || '')}; document.querySelector('#eventEnd').value = ${JSON.stringify(end || '')}; document.querySelector('#addbar').requestSubmit(); return true; })()`);
    } else if (timeOrStart) {
      await evalJS(`(function(){ if (document.querySelector('#noteTime').classList.contains('hidden')) document.querySelector('#timeToggle').click(); document.querySelector('#noteTime').value = ${JSON.stringify(timeOrStart)}; document.querySelector('#addbar').requestSubmit(); return true; })()`);
    } else {
      await evalJS(`(function(){ document.querySelector('#addbar').requestSubmit(); return true; })()`);
    }
    await sleep(140);
  }
  await addBarNote('event', '会议日程', '15:00', '16:00');
  await addBarNote('todo', '带时间待办', '17:40', '');
  await addBarNote('todo', '无时间待办', '', '');
  await addBarNote('todo', '已完成待办', '18:20', '');
  await evalJS(`(function(){
    var lis = [].slice.call(document.querySelectorAll('#noteList .note'));
    var li = lis.find(function(el){ var t = el.querySelector('.ntext'); return t && t.textContent === '已完成待办'; });
    if (li) li.querySelector('.check').click();
    return true;
  })()`);
  await sleep(150);
  await addBarNote('event', '无时间日程', '', '');
  const snap = await evalJS(`(function(){
    var arr = window.__island.data;
    var s = arr[arr.length - 1] || {};
    var items = s.items || [];
    return { version: s.version, hasAt: typeof s.updatedAt === 'number', count: items.length,
             texts: items.map(function(i){ return i.type + ':' + i.text; }),
             ev: items.find(function(i){ return i.text === '会议日程'; }) || null,
             td: items.find(function(i){ return i.text === '带时间待办'; }) || null };
  })()`);
  const snapTexts = (snap.texts || []).join('|');
  check('岛快照只包含带时间且未完成的日程/待办（今天起 3 天）',
    snap.version === 1 && snap.hasAt &&
    snapTexts.indexOf('event:会议日程') >= 0 && snapTexts.indexOf('todo:带时间待办') >= 0 &&
    snapTexts.indexOf('无时间待办') < 0 && snapTexts.indexOf('已完成待办') < 0 && snapTexts.indexOf('无时间日程') < 0 &&
    snap.ev && snap.ev.key === '2026-12-21' && snap.ev.start === '15:00' && snap.ev.end === '16:00' &&
    snap.td && snap.td.key === '2026-12-21' && snap.td.time === '17:40', snap);
  // 14h. 灵动岛设置项：显示时长/提前提醒/大小/位置/三个开关/测试
  await evalJS(`(function(){
    window.__setCalls = [];
    window.__testCalls = 0;
    window.__testRes = 'ok';
    window.AndroidBridge.setIslandSetting = function(k, v){
      window.__setCalls.push(k + '=' + v);
      var st = window.__island.state;
      if (k === 'showSec') st.showSec = Number(v);
      else if (k === 'aheadMin') st.aheadMin = Number(v);
      else if (k === 'snoozeMin') st.snoozeMin = Number(v);
      else if (k === 'widthDp') st.widthDp = Number(v);
      else if (k === 'heightDp') st.heightDp = Number(v);
      else if (k === 'offsetDp') st.offsetDp = Number(v);
      else if (k === 'atStart') st.atStart = (v === '1' || v === true);
      else if (k === 'vibrate') st.vibrate = (v === '1' || v === true);
      else if (k === 'merge') st.merge = (v === '1' || v === true);
      return String(v);
    };
    window.AndroidBridge.testIsland = function(){ window.__testCalls++; return window.__testRes; };
    window.AndroidBridge.startIslandResize = function(){ window.__resizeCalls++; return window.__resizeRes; };
    window.__resizeCalls = 0; window.__resizeRes = 'ok';
    window.__island.state = { enabled: true, overlay: true, notif: true, running: true, pending: false, showSec: 15, aheadMin: 60, snoozeMin: 10, widthDp: 330, heightDp: 100, offsetDp: 4, atStart: true, vibrate: true, merge: true, adjusting: false };
    if (window.__onIslandChange) window.__onIslandChange();
    return true;
  })()`);
  await sleep(100);
  const isCfg0 = await evalJS(`(function(){
    var segs = [...document.querySelectorAll('#islandAheadSeg .seg-btn')].map(function(b){ return b.dataset.min + ':' + b.classList.contains('active'); }).join(',');
    var snzSegs = [...document.querySelectorAll('#islandSnoozeSeg .seg-btn')].map(function(b){ return b.dataset.min + ':' + b.classList.contains('active'); }).join(',');
    return { show: document.querySelector('#islandShowSec').value, showVal: document.querySelector('#islandShowSecVal').textContent,
             ahead: segs, snooze: snzSegs, width: document.querySelector('#islandWidth').value, widthVal: document.querySelector('#islandWidthVal').textContent,
             height: document.querySelector('#islandHeight').value, heightVal: document.querySelector('#islandHeightVal').textContent,
             resizeBtn: document.querySelector('#btnIslandResize').textContent,
             hasOldSize: !!document.querySelector('#islandSize'),
             off: document.querySelector('#islandOffset').value, offVal: document.querySelector('#islandOffsetVal').textContent,
             atStart: document.querySelector('#rowAtStart').getAttribute('aria-checked'), vib: document.querySelector('#rowVibrate').getAttribute('aria-checked'),
             merge: document.querySelector('#rowMerge').getAttribute('aria-checked'), hideOpts: document.querySelector('#islandOpts').classList.contains('hidden'),
             testBtn: document.querySelector('#btnIslandTest').textContent, sub: document.querySelector('#islandSub').textContent };
  })()`);
  check('灵动岛设置项回显：时长 15 秒 / 提前 1 小时 / 稍后提醒 10 分 / 卡片 330×100dp / 间距 4dp / 拖动缩放按钮 / 三开关开 / 测试按钮',
    isCfg0.show === '15' && isCfg0.showVal === '15 秒' && isCfg0.ahead === '15:false,30:false,60:true,120:false' &&
    isCfg0.snooze === '5:false,10:true,15:false,30:false' &&
    isCfg0.width === '330' && isCfg0.widthVal === '330 dp' && isCfg0.height === '100' && isCfg0.heightVal === '100 dp' &&
    isCfg0.resizeBtn === '在屏幕上拖动缩放' && !isCfg0.hasOldSize &&
    isCfg0.off === '4' && isCfg0.offVal === '4 dp' &&
    isCfg0.atStart === 'true' && isCfg0.vib === 'true' && isCfg0.merge === 'true' && !isCfg0.hideOpts &&
    isCfg0.testBtn.indexOf('15 秒') >= 0 && isCfg0.sub.indexOf('1 小时') >= 0, isCfg0);

  await evalJS(`(function(){
    var el = document.querySelector('#islandShowSec');
    el.value = '30'; el.dispatchEvent(new Event('input', { bubbles: true })); el.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  })()`);
  await sleep(80);
  const isCfg1 = await evalJS(`(function(){
    var c = window.__setCalls;
    return { showVal: document.querySelector('#islandShowSecVal').textContent, testBtn: document.querySelector('#btnIslandTest').textContent,
             call: c[c.length - 1], st: window.__island.state.showSec, sub: document.querySelector('#islandSub').textContent };
  })()`);
  check('显示时长滑到 30 秒：标签/测试按钮/状态副标题即时更新并写入原生', isCfg1.showVal === '30 秒' && isCfg1.testBtn.indexOf('30 秒') >= 0 && isCfg1.call === 'showSec=30' && isCfg1.st === 30 && isCfg1.sub.indexOf('30 秒') >= 0, isCfg1);

  await evalJS(`(function(){ document.querySelector('#islandAheadSeg .seg-btn[data-min="120"]').click(); return true; })()`);
  await sleep(80);
  const isCfg2 = await evalJS(`(function(){
    var c = window.__setCalls;
    var active = [...document.querySelectorAll('#islandAheadSeg .seg-btn.active')].map(function(b){ return b.dataset.min; });
    return { active: active.join(','), call: c[c.length - 1], st: window.__island.state.aheadMin, sub: document.querySelector('#islandSub').textContent };
  })()`);
  check('提前提醒点“2 小时”：高亮、写入原生并更新副标题', isCfg2.active === '120' && isCfg2.call === 'aheadMin=120' && isCfg2.st === 120 && isCfg2.sub.indexOf('2 小时') >= 0, isCfg2);

  await evalJS(`(function(){ document.querySelector('#islandSnoozeSeg .seg-btn[data-min="30"]').click(); return true; })()`);
  await sleep(80);
  const isCfg2b = await evalJS(`(function(){
    var c = window.__setCalls;
    var active = [...document.querySelectorAll('#islandSnoozeSeg .seg-btn.active')].map(function(b){ return b.dataset.min; });
    return { active: active.join(','), call: c[c.length - 1], st: window.__island.state.snoozeMin };
  })()`);
  check('稍后提醒点“30 分”：高亮并写入原生 snoozeMin=30', isCfg2b.active === '30' && isCfg2b.call === 'snoozeMin=30' && isCfg2b.st === 30, isCfg2b);

  await evalJS(`(function(){
    var w = document.querySelector('#islandWidth'); w.value = '380'; w.dispatchEvent(new Event('input', { bubbles: true })); w.dispatchEvent(new Event('change', { bubbles: true }));
    var h = document.querySelector('#islandHeight'); h.value = '120'; h.dispatchEvent(new Event('input', { bubbles: true })); h.dispatchEvent(new Event('change', { bubbles: true }));
    var of = document.querySelector('#islandOffset'); of.value = '20'; of.dispatchEvent(new Event('input', { bubbles: true })); of.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  })()`);
  await sleep(80);
  const isCfg3 = await evalJS(`(function(){
    var c = window.__setCalls;
    return { widthVal: document.querySelector('#islandWidthVal').textContent, heightVal: document.querySelector('#islandHeightVal').textContent,
             offVal: document.querySelector('#islandOffsetVal').textContent,
             c1: c[c.length - 3], c2: c[c.length - 2], c3: c[c.length - 1], st: window.__island.state };
  })()`);
  check('卡片宽 380dp / 高 120dp / 距状态栏 20dp：标签更新并写入原生',
    isCfg3.widthVal === '380 dp' && isCfg3.heightVal === '120 dp' && isCfg3.offVal === '20 dp' &&
    isCfg3.c1 === 'widthDp=380' && isCfg3.c2 === 'heightDp=120' && isCfg3.c3 === 'offsetDp=20' &&
    isCfg3.st.widthDp === 380 && isCfg3.st.heightDp === 120 && isCfg3.st.offsetDp === 20, isCfg3);

  await evalJS(`(function(){
    document.querySelector('#rowAtStart').click();
    document.querySelector('#rowVibrate').click();
    document.querySelector('#rowMerge').click();
    return true;
  })()`);
  await sleep(100);
  const isCfg4 = await evalJS(`(function(){
    var c = window.__setCalls.slice(-3);
    return { calls: c, atStart: document.querySelector('#rowAtStart').getAttribute('aria-checked'), vib: document.querySelector('#rowVibrate').getAttribute('aria-checked'),
             merge: document.querySelector('#rowMerge').getAttribute('aria-checked'), st: window.__island.state };
  })()`);
  check('三个开关点一下取反：到点再弹/震动/合并关闭并写入原生', isCfg4.calls.join('|') === 'atStart=0|vibrate=0|merge=0' && isCfg4.atStart === 'false' && isCfg4.vib === 'false' && isCfg4.merge === 'false' && isCfg4.st.atStart === false && isCfg4.st.vibrate === false && isCfg4.st.merge === false, isCfg4);

  await evalJS(`(function(){ document.querySelector('#btnIslandTest').click(); return true; })()`);
  await sleep(80);
  const isTest1 = await evalJS(`(function(){ return { calls: window.__testCalls, toast: document.querySelector('#toast').textContent }; })()`);
  check('点“测试灵动岛”调原生 testIsland 并提示已发送', isTest1.calls === 1 && isTest1.toast.indexOf('已发送测试提醒') >= 0, isTest1);
  await evalJS(`(function(){ window.__testRes = 'need_on'; document.querySelector('#btnIslandTest').click(); return true; })()`);
  await sleep(60);
  const isTest2 = await evalJS(`document.querySelector('#toast').textContent`);
  check('测试时若开关没开：提示先打开开关', isTest2.indexOf('先打开') >= 0, isTest2);
  await evalJS(`(function(){ window.__testRes = 'need_overlay'; document.querySelector('#btnIslandTest').click(); return true; })()`);
  await sleep(60);
  const isTest3 = await evalJS(`document.querySelector('#toast').textContent`);
  check('测试时若缺悬浮窗权限：提示去授权', isTest3.indexOf('显示在其他应用上层') >= 0, isTest3);

  // 切回设置页并滚到滑块处（前面快照测试切去了日历页，隐藏状态下量不到尺寸）
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="data"]').click(); return true; })()`);
  await sleep(180);
  await evalJS(`(function(){ var el = document.getElementById('islandWidth'); if (el && el.scrollIntoView) el.scrollIntoView({ block: 'center' }); return true; })()`);
  await sleep(80);

  // 14h2. 滑块防误触：要先按住约 0.4 秒激活，再左右拖动才改数值
  const sliderCss = await evalJS(`(function(){
    var el = document.getElementById('islandWidth');
    var w = el.closest('.opt-slider');
    return { pe: getComputedStyle(el).pointerEvents, wrap: !!w, before: el.value,
             touchAction: w ? getComputedStyle(w).touchAction : '' };
  })()`);
  check('滑块本身不直接接收触摸/点击（pointer-events:none），外层是按住激活区', sliderCss.pe === 'none' && sliderCss.wrap, sliderCss);

  const sliderTap = await evalJS(`(async function(){
    var el = document.getElementById('islandWidth');
    var w = el.closest('.opt-slider');
    var r = el.getBoundingClientRect();
    var y = r.top + r.height / 2;
    var before = el.value;
    var calls0 = window.__setCalls.length;
    w.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerId: 71, pointerType: 'touch', clientX: r.left + r.width * 0.15, clientY: y }));
    var arming = w.classList.contains('arming') && !w.classList.contains('armed');
    await new Promise(function(res){ setTimeout(res, 90); });
    window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true, pointerId: 71, pointerType: 'touch', clientX: r.left + r.width * 0.15, clientY: y }));
    await new Promise(function(res){ setTimeout(res, 30); });
    return { arming: arming, before: before, after: el.value, calls: window.__setCalls.length - calls0,
             cls: w.className, rowCls: el.closest('.opt-row').className };
  })()`);
  check('轻点滑块（不到 0.4 秒就松手）：只短暂变暗提示按压，数值不变也不保存',
    sliderTap.arming && sliderTap.after === sliderTap.before && sliderTap.calls === 0 &&
    sliderTap.cls.indexOf('armed') < 0 && sliderTap.rowCls.indexOf('armed') < 0, sliderTap);

  const sliderHold = await evalJS(`(async function(){
    var el = document.getElementById('islandWidth');
    var w = el.closest('.opt-slider');
    var r = el.getBoundingClientRect();
    var y = r.top + r.height / 2;
    var calls0 = window.__setCalls.length;
    w.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerId: 72, pointerType: 'touch', clientX: r.left + 8, clientY: y }));
    await new Promise(function(res){ setTimeout(res, 460); });
    var armed = { wrap: w.classList.contains('armed'), arming: w.classList.contains('arming'),
                  row: el.closest('.opt-row').classList.contains('armed'), val: el.value };
    var valAfterArm = el.value;
    window.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, cancelable: true, pointerId: 72, pointerType: 'touch', clientX: r.left + r.width - 8, clientY: y }));
    var moved = { val: el.value, label: document.querySelector('#islandWidthVal').textContent, calls: window.__setCalls.length - calls0 };
    window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true, pointerId: 72, pointerType: 'touch', clientX: r.left + r.width - 8, clientY: y }));
    await new Promise(function(res){ setTimeout(res, 60); });
    var c = window.__setCalls;
    return { armed: armed, valAfterArm: valAfterArm, moved: moved,
             after: { val: el.value, label: document.querySelector('#islandWidthVal').textContent, call: c[c.length - 1],
                      st: window.__island.state.widthDp, wrapCls: w.className, rowCls: el.closest('.opt-row').className } };
  })()`);
  check('按住滑块约 0.45 秒激活（行高亮）再拖到最右：变 480dp 并保存，松手后状态复原',
    sliderHold.armed.wrap && !sliderHold.armed.arming && sliderHold.armed.row &&
    sliderHold.moved.calls === 0 && Number(sliderHold.moved.val) >= 470 &&
    Number(sliderHold.after.val) >= 475 && sliderHold.after.label === sliderHold.after.val + ' dp' &&
    sliderHold.after.call === 'widthDp=' + sliderHold.after.val && String(sliderHold.after.st) === sliderHold.after.val &&
    sliderHold.after.wrapCls.indexOf('armed') < 0 && sliderHold.after.rowCls.indexOf('armed') < 0, sliderHold);

  const sliderScroll = await evalJS(`(async function(){
    var el = document.getElementById('islandWidth');
    var w = el.closest('.opt-slider');
    var r = el.getBoundingClientRect();
    var y = r.top + r.height / 2;
    var before = el.value;
    var calls0 = window.__setCalls.length;
    w.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerId: 73, pointerType: 'touch', clientX: r.left + r.width * 0.5, clientY: y }));
    await new Promise(function(res){ setTimeout(res, 120); });
    window.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, cancelable: true, pointerId: 73, pointerType: 'touch', clientX: r.left + r.width * 0.5 + 4, clientY: y - 28 }));
    await new Promise(function(res){ setTimeout(res, 420); });
    var mid = { arming: w.classList.contains('arming'), armed: w.classList.contains('armed'), val: el.value };
    window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true, pointerId: 73, pointerType: 'touch', clientX: r.left + r.width * 0.5 + 4, clientY: y - 28 }));
    await new Promise(function(res){ setTimeout(res, 30); });
    return { before: before, mid: mid, after: el.value, calls: window.__setCalls.length - calls0 };
  })()`);
  check('按住后先上下滑（滑页面）会取消激活：再等也不会变值、不会保存',
    sliderScroll.mid.val === sliderScroll.before && !sliderScroll.mid.armed && !sliderScroll.mid.arming &&
    sliderScroll.after === sliderScroll.before && sliderScroll.calls === 0, sliderScroll);

  // 复位到 380dp，供后面拖动缩放测试使用
  await evalJS(`(function(){
    var el = document.getElementById('islandWidth');
    el.value = '380';
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  })()`);
  await sleep(80);

  // 14i. 自由缩放：在屏幕上拖动（JS 侧启动、轮询状态、显示调整中、完成后提示保存）
  await evalJS(`(function(){ window.__resizeRes = 'need_on'; document.querySelector('#btnIslandResize').click(); return true; })()`);
  await sleep(60);
  const rz0 = await evalJS(`(function(){ return { calls: window.__resizeCalls, toast: document.querySelector('#toast').textContent }; })()`);
  check('点“在屏幕上拖动缩放”若开关没开：提示先打开开关', rz0.calls === 1 && rz0.toast.indexOf('先打开') >= 0, rz0);

  await evalJS(`(function(){
    window.__resizeRes = 'ok';
    document.querySelector('#btnIslandResize').click();
    return true;
  })()`);
  await sleep(80);
  const rz1 = await evalJS(`(function(){ return { calls: window.__resizeCalls, toast: document.querySelector('#toast').textContent }; })()`);
  check('点“在屏幕上拖动缩放”：调原生 startIslandResize 并提示拖圆点/点完成', rz1.calls === 2 && rz1.toast.indexOf('拖动屏幕顶部') >= 0, rz1);

  // 原生进入调整模式（adjusting=true），页面轮询后按钮变“调整中…”
  await evalJS(`(function(){ window.__island.state.adjusting = true; return true; })()`);
  await sleep(520);
  const rz2 = await evalJS(`(function(){
    return { text: document.querySelector('#btnIslandResize').textContent, w: document.querySelector('#islandWidth').value, h: document.querySelector('#islandHeight').value };
  })()`);
  check('拖动调整中：按钮显示“调整中…”，滑块跟随原生当前宽高', rz2.text.indexOf('调整中') >= 0 && rz2.w === '380' && rz2.h === '120', rz2);

  // 原生拖动结束并保存（width/height 变了、adjusting=false），页面轮询后提示已保存并恢复按钮
  await evalJS(`(function(){ window.__island.state.adjusting = false; window.__island.state.widthDp = 420; window.__island.state.heightDp = 132; return true; })()`);
  await sleep(600);
  const rz3 = await evalJS(`(function(){
    return { text: document.querySelector('#btnIslandResize').textContent, toast: document.querySelector('#toast').textContent,
             w: document.querySelector('#islandWidth').value, wVal: document.querySelector('#islandWidthVal').textContent,
             h: document.querySelector('#islandHeight').value, hVal: document.querySelector('#islandHeightVal').textContent };
  })()`);
  check('拖完点“完成”：轮询到结束，提示已保存 420×132dp 且滑块/标签同步、按钮复原',
    rz3.text === '在屏幕上拖动缩放' && rz3.toast === '已保存灵动岛大小：420 × 132 dp' &&
    rz3.w === '420' && rz3.wVal === '420 dp' && rz3.h === '132' && rz3.hVal === '132 dp', rz3);


  await evalJS(`(function(){
    var seg = document.querySelector('#typeSeg .seg-btn[data-type="todo"]');
    if (seg) seg.click();
    try { delete window.AndroidBridge; } catch (e) { window.AndroidBridge = undefined; }
    if (window.__onIslandChange) window.__onIslandChange();
    return true;
  })()`);
  await sleep(80);


  // 14j. 编辑已有待办 / 日程的时间（Bug 修复：能改时间了）
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="cal"]').click(); return true; })()`);
  await sleep(200);
  // 添加一条带时间的待办
  await evalJS(`(function(){
    document.querySelector('#timeToggle').click();
    document.querySelector('#noteTime').value = '08:00';
    document.querySelector('#noteText').value = '改时间测试';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(250);
  // 点文字进入编辑，应出现时间输入框并回显 08:00
  await evalJS(`(function(){
    var lis = [].slice.call(document.querySelectorAll('#noteList .note'));
    for (var i = 0; i < lis.length; i++) if (lis[i].textContent.indexOf('改时间测试') >= 0) { lis[i].querySelector('.ntext').click(); break; }
    return true;
  })()`);
  await sleep(150);
  const editTimeState = await evalJS(`(function(){
    var li = document.querySelector('#noteList .note.editing');
    if (!li) return { hasEdit: false };
    var t = li.querySelector('[data-field="time"]');
    return { hasEdit: true, hasTimeInput: !!t && !t.classList.contains('hidden'), val: t ? t.value : '' };
  })()`);
  check('编辑待办时出现时间输入框并回显原时间', editTimeState.hasEdit && editTimeState.hasTimeInput && editTimeState.val === '08:00', editTimeState);

  // 改成 09:30 并触发 change
  await evalJS(`(function(){
    var li = document.querySelector('#noteList .note.editing');
    var t = li.querySelector('[data-field="time"]');
    t.value = '09:30';
    t.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  })()`);
  await sleep(200);
  const afterEditTime = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var keys = Object.keys(stored), it = null;
    for (var i = 0; i < keys.length; i++) { var a = stored[keys[i]]; for (var j = 0; j < a.length; j++) if (a[j].text === '改时间测试') it = a[j]; }
    var badge = [].slice.call(document.querySelectorAll('#noteList .ntime')).some(function(e){ return e.textContent === '09:30'; });
    return { time: it ? it.time : 'MISSING', badge: badge };
  })()`);
  check('改待办时间后立即保存并显示新时间', afterEditTime.time === '09:30' && afterEditTime.badge, afterEditTime);

  // 添加一条日程并改它的结束时间
  await evalJS(`(function(){
    document.querySelector('#typeSeg .seg-btn[data-type="event"]').click();
    document.querySelector('#eventStart').value = '14:00';
    document.querySelector('#eventEnd').value = '15:30';
    document.querySelector('#noteText').value = '改日程时间';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(250);
  await evalJS(`(function(){
    var lis = [].slice.call(document.querySelectorAll('#noteList .note'));
    for (var i = 0; i < lis.length; i++) if (lis[i].textContent.indexOf('改日程时间') >= 0) { lis[i].querySelector('.ntext').click(); break; }
    return true;
  })()`);
  await sleep(150);
  const editEventState = await evalJS(`(function(){
    var li = document.querySelector('#noteList .note.editing');
    if (!li) return { hasEdit: false };
    var s = li.querySelector('[data-field="start"]');
    var e = li.querySelector('[data-field="end"]');
    return { hasEdit: true, s: s ? s.value : '', e: e ? e.value : '', noCheck: !li.querySelector('.check') };
  })()`);
  check('编辑日程时出现起止时间输入框且无完成圈', editEventState.hasEdit && editEventState.s === '14:00' && editEventState.e === '15:30' && editEventState.noCheck, editEventState);

  await evalJS(`(function(){
    var li = document.querySelector('#noteList .note.editing');
    var e = li.querySelector('[data-field="end"]');
    e.value = '16:00';
    e.dispatchEvent(new Event('change', { bubbles: true }));
    return true;
  })()`);
  await sleep(200);
  const afterEditEvent = await evalJS(`(function(){
    var stored = JSON.parse(localStorage.getItem('riji.notes.v1'));
    var keys = Object.keys(stored), it = null;
    for (var i = 0; i < keys.length; i++) { var a = stored[keys[i]]; for (var j = 0; j < a.length; j++) if (a[j].text === '改日程时间') it = a[j]; }
    return { start: it ? it.start : '', end: it ? it.end : 'MISSING' };
  })()`);
  check('改日程结束时间后保存', afterEditEvent.start === '14:00' && afterEditEvent.end === '16:00', afterEditEvent);

  // 还原回待办类型，避免影响后面的宽屏用例
  await evalJS(`(function(){ var b = document.querySelector('#typeSeg .seg-btn[data-type="todo"]'); if (b) b.click(); return true; })()`);
  await sleep(80);


  // 14k. 心情：日记页「心情」按钮 + 转盘选择（拖动/确认/清除）+ 导出导入
  await evalJS(`(function(){ document.querySelector('.tab[data-tab="diary"]').click(); return true; })()`);
  await sleep(280);
  const moodBtn0 = await evalJS(`(function(){
    var b = document.querySelector('#diaryMood');
    var r = b.getBoundingClientRect();
    return { label: document.querySelector('#diaryMoodLabel').textContent,
             empty: document.querySelector('#diaryMoodFace').classList.contains('no-mood'),
             visible: r.width > 0 && r.height > 0,
             layerOpen: document.querySelector('#moodLayer').classList.contains('open') };
  })()`);
  check('日记页有「心情」按钮，未选时显示“心情”和默认笑脸，选择层默认关闭',
    moodBtn0.label === '心情' && moodBtn0.empty && moodBtn0.visible && !moodBtn0.layerOpen, moodBtn0);

  await evalJS(`(function(){ document.querySelector('#diaryMood').click(); return true; })()`);
  await sleep(500);
  const moodOpen = await evalJS(`(function(){
    var layer = document.querySelector('#moodLayer');
    var labels = [].slice.call(document.querySelectorAll('#moodLabels .mood-label'));
    var visible = labels.filter(function(l){ return l.style.display !== 'none'; });
    var top = visible.slice().sort(function(a, b){ return parseFloat(b.style.opacity) - parseFloat(a.style.opacity); })[0];
    return { open: layer.classList.contains('open'), aria: layer.getAttribute('aria-hidden'),
             title: document.querySelector('#moodTitle').textContent, name: document.querySelector('#moodName').textContent,
             okText: document.querySelector('#moodOk').textContent, labels: labels.length,
             ticks: document.querySelectorAll('#moodTicks i').length,
             faceSvg: !!document.querySelector('#moodFace svg'),
             clearHidden: document.querySelector('#moodClear').classList.contains('hidden'),
             visibleLabels: visible.length, topLabel: top ? top.textContent : '' };
  })()`);
  check('点「心情」打开全屏选择层：标题/大表情/名称/刻度盘/“是平静啊”按钮，默认选中平静，无清除按钮',
    moodOpen.open && moodOpen.aria === 'false' && moodOpen.title === '你的心情是?' && moodOpen.name === '平静' &&
    moodOpen.okText === '是平静啊' && moodOpen.labels === 18 && moodOpen.ticks === 180 && moodOpen.faceSvg &&
    moodOpen.clearHidden && moodOpen.visibleLabels >= 5 && moodOpen.topLabel === '平静', moodOpen);
  await shot('09-mood-picker.png');

  const moodDrag = await evalJS(`(async function(){
    var dial = document.querySelector('#moodDial');
    var r = dial.getBoundingClientRect();
    var x0 = r.left + r.width * 0.62, y = r.top + r.height * 0.45;
    function pe(type, x) {
      dial.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: 51, pointerType: 'touch', isPrimary: true, clientX: x, clientY: y }));
    }
    pe('pointerdown', x0);
    await new Promise(function(res){ setTimeout(res, 20); });
    pe('pointermove', x0 - 140);
    await new Promise(function(res){ setTimeout(res, 80); });
    var during = { name: document.querySelector('#moodName').textContent, ok: document.querySelector('#moodOk').textContent };
    await new Promise(function(res){ setTimeout(res, 110); }); // 停住再松手：惯性归零，吸附到最近一格
    pe('pointerup', x0 - 140);
    await new Promise(function(res){ setTimeout(res, 420); });
    return { during: during, after: { name: document.querySelector('#moodName').textContent,
             ok: document.querySelector('#moodOk').textContent, open: document.querySelector('#moodLayer').classList.contains('open') } };
  })()`);
  check('向左拖动转盘约 140px：拖动中表情实时跟着变“放松”，松手吸附停稳仍为“放松”，按钮同步“是放松啊”',
    moodDrag.during.name === '放松' && moodDrag.during.ok === '是放松啊' && moodDrag.after.name === '放松' &&
    moodDrag.after.ok === '是放松啊' && moodDrag.after.open, moodDrag);

  await evalJS(`(function(){ document.querySelector('#moodOk').click(); return true; })()`);
  await sleep(420);
  const moodSaved = await evalJS(`(function(){
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    var rec = d['2026-12-21'] || {};
    var face = document.querySelector('#diaryMoodFace');
    return { open: document.querySelector('#moodLayer').classList.contains('open'),
             label: document.querySelector('#diaryMoodLabel').textContent,
             empty: face.classList.contains('no-mood'), faceSvg: !!face.querySelector('svg'),
             mood: rec.mood, hasText: typeof rec.text === 'string',
             dot: !!document.querySelector('#calGrid .day.sel .dot-d'),
             bg: document.querySelector('#diaryMood').style.background };
  })()`);
  check('点“是放松啊”保存到当天：选择层收起，日记页按钮变成“心情 · 放松”并显示表情，日历当天出现标记',
    !moodSaved.open && moodSaved.label === '心情 · 放松' && !moodSaved.empty && moodSaved.faceSvg &&
    moodSaved.mood === 'relaxed' && moodSaved.hasText && moodSaved.dot && moodSaved.bg !== '', moodSaved);

  await evalJS(`(function(){ document.querySelector('#diaryMood').click(); return true; })()`);
  await sleep(440);
  const moodReopen = await evalJS(`(function(){
    return { name: document.querySelector('#moodName').textContent, ok: document.querySelector('#moodOk').textContent,
             clearHidden: document.querySelector('#moodClear').classList.contains('hidden') };
  })()`);
  await evalJS(`(function(){ document.querySelector('#moodClose').click(); return true; })()`);
  await sleep(340);
  const moodCancel = await evalJS(`(function(){
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    return { open: document.querySelector('#moodLayer').classList.contains('open'),
             mood: (d['2026-12-21'] || {}).mood, label: document.querySelector('#diaryMoodLabel').textContent };
  })()`);
  check('再次打开会回显已选“放松”，并出现“清除这一天的心情”；点×关闭不改变已保存心情',
    moodReopen.name === '放松' && moodReopen.ok === '是放松啊' && !moodReopen.clearHidden &&
    !moodCancel.open && moodCancel.mood === 'relaxed' && moodCancel.label === '心情 · 放松',
    { reopen: moodReopen, cancel: moodCancel });

  await evalJS(`(async function(){
    document.querySelector('#diaryMood').click();
    await new Promise(function(res){ setTimeout(res, 440); });
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true }));
    await new Promise(function(res){ setTimeout(res, 100); });
    document.querySelector('#moodOk').click();
    return true;
  })()`);
  await sleep(380);
  const moodChange = await evalJS(`(function(){
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    return { mood: (d['2026-12-21'] || {}).mood, label: document.querySelector('#diaryMoodLabel').textContent,
             open: document.querySelector('#moodLayer').classList.contains('open') };
  })()`);
  check('方向键 → 可切换心情到“无奈”，确认后保存为无奈', moodChange.mood === 'helpless' && moodChange.label === '心情 · 无奈' && !moodChange.open, moodChange);

  await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    ta.value = '今天有点累，但还好。';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`);
  await sleep(780);
  const moodWithText = await evalJS(`(function(){
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    var rec = d['2026-12-21'] || {};
    return { text: rec.text, mood: rec.mood, saved: document.querySelector('#diaryStatus').textContent };
  })()`);
  check('写日记自动保存时会保留当天心情', moodWithText.text === '今天有点累，但还好。' && moodWithText.mood === 'helpless' && moodWithText.saved.indexOf('已保存') === 0, moodWithText);

  await evalJS(`(function(){ window.__cap = null; window.__capName = ''; document.querySelector('#diaryExport').click(); return true; })()`);
  await sleep(280);
  const moodExp = await evalJS(`(function(){ return { name: window.__capName, text: window.__cap }; })()`);
  const moodExpText = moodExp.text || '';
  check('导出这一天带心情：标题下先写“心情：无奈”，再写日记正文',
    moodExp.name === '日迹-2026-12-21.txt' &&
    moodExpText.indexOf('\uFEFF━━━━━━━ 2026年12月21日 周一 ━━━━━━━\n\n心情：无奈\n\n今天有点累，但还好。\n') === 0,
    { name: moodExp.name, head: moodExpText.slice(0, 100) });

  const moodImport = await evalJS(`(async function(){
    document.querySelector('#btnImportPaste').click();
    await new Promise(function(res){ setTimeout(res, 150); });
    document.querySelector('#pasteArea').value = '━━━━━━━ 2026年12月21日 周一 ━━━━━━━\\n\\n心情：兴奋\\n\\n从文件导入的开心日记。';
    document.querySelector('#dlg [data-act="ok"]').click();
    await new Promise(function(res){ setTimeout(res, 180); });
    var title = document.querySelector('#dlg h3') ? document.querySelector('#dlg h3').textContent : '';
    document.querySelector('#dlg [data-act="ok"]').click();
    await new Promise(function(res){ setTimeout(res, 380); });
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    var rec = d['2026-12-21'] || {};
    return { dlgTitle: title, mood: rec.mood, text: rec.text,
             label: document.querySelector('#diaryMoodLabel').textContent,
             ta: document.querySelector('#diaryText').value,
             bodyHasMoodLine: (rec.text || '').indexOf('心情：') >= 0 };
  })()`);
  check('导入带“心情：兴奋”的按天文件：心情与正文一起还原，日记页按钮同步更新，心情行不会混进正文',
    moodImport.dlgTitle === '导入日记' && moodImport.mood === 'excited' && moodImport.text === '从文件导入的开心日记。' &&
    moodImport.label === '心情 · 兴奋' && moodImport.ta === '从文件导入的开心日记。' && !moodImport.bodyHasMoodLine, moodImport);

  await evalJS(`(function(){ document.querySelector('#nextDay').click(); return true; })()`);
  await sleep(280);
  await evalJS(`(async function(){
    document.querySelector('#diaryMood').click();
    await new Promise(function(res){ setTimeout(res, 440); });
    for (var i = 0; i < 3; i++) document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowLeft', bubbles: true }));
    await new Promise(function(res){ setTimeout(res, 100); });
    document.querySelector('#moodOk').click();
    return true;
  })()`);
  await sleep(400);
  const moodOnly = await evalJS(`(function(){
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    var rec = d['2026-12-22'] || {};
    return { mood: rec.mood, text: rec.text, label: document.querySelector('#diaryMoodLabel').textContent,
             ta: document.querySelector('#diaryText').value, count: document.querySelector('#diaryCount').textContent,
             dot: !!document.querySelector('#calGrid .day.sel .dot-d') };
  })()`);
  check('没写正文也能只记心情（默认从平静往左 3 格到“开心”）：按钮显示“心情 · 开心”，日历也有标记',
    moodOnly.mood === 'happy' && moodOnly.text === '' && moodOnly.label === '心情 · 开心' && moodOnly.ta === '' && moodOnly.count === '0 字' && moodOnly.dot, moodOnly);

  await evalJS(`(function(){ window.__cap = null; window.__capName = ''; document.querySelector('#diaryExport').click(); return true; })()`);
  await sleep(260);
  const moodOnlyExp = await evalJS(`(function(){ return { name: window.__capName, text: window.__cap }; })()`);
  check('只有心情的那天也能导出：文件里只有标题和“心情：开心”',
    moodOnlyExp.name === '日迹-2026-12-22.txt' && moodOnlyExp.text === '\uFEFF━━━━━━━ 2026年12月22日 周二 ━━━━━━━\n\n心情：开心\n',
    { name: moodOnlyExp.name, text: moodOnlyExp.text });

  await evalJS(`(function(){ document.querySelector('.tab[data-tab="data"]').click(); return true; })()`);
  await sleep(220);
  await evalJS(`(function(){ document.querySelector('#btnExport').click(); return true; })()`);
  await sleep(240);
  const expMoodList = await evalJS(`(function(){
    return { rows: [].slice.call(document.querySelectorAll('#dayList .day-row')).map(function(b){
      return { key: b.dataset.key, preview: b.querySelector('em').textContent };
    }) };
  })()`);
  check('设置页“导出日记（按天）”也列出只有心情的那天，预览带心情名',
    expMoodList.rows.length === 2 && expMoodList.rows[0].key === '2026-12-22' && expMoodList.rows[0].preview === '开心' &&
    expMoodList.rows[1].key === '2026-12-21' && expMoodList.rows[1].preview.indexOf('兴奋') === 0, expMoodList);
  await evalJS(`(function(){
    var b = document.querySelector('#dlg [data-act="cancel"]'); if (b) b.click();
    document.querySelector('.tab[data-tab="diary"]').click();
    return true;
  })()`);
  await sleep(280);

  await evalJS(`(function(){ document.querySelector('#prevDay').click(); return true; })()`);
  await sleep(280);
  await evalJS(`(async function(){
    document.querySelector('#diaryMood').click();
    await new Promise(function(res){ setTimeout(res, 440); });
    document.querySelector('#moodClear').click();
    return true;
  })()`);
  await sleep(400);
  const moodCleared = await evalJS(`(function(){
    var d = JSON.parse(localStorage.getItem('riji.diary.v1') || '{}');
    var rec = d['2026-12-21'] || {};
    return { open: document.querySelector('#moodLayer').classList.contains('open'), mood: rec.mood,
             hasMoodKey: Object.prototype.hasOwnProperty.call(rec, 'mood'), text: rec.text,
             label: document.querySelector('#diaryMoodLabel').textContent,
             empty: document.querySelector('#diaryMoodFace').classList.contains('no-mood'),
             ta: document.querySelector('#diaryText').value };
  })()`);
  check('点“清除这一天的心情”：只清掉心情，日记正文和按钮都正常恢复为“心情”',
    !moodCleared.open && !moodCleared.hasMoodKey && moodCleared.text === '从文件导入的开心日记。' &&
    moodCleared.label === '心情' && moodCleared.empty && moodCleared.ta === '从文件导入的开心日记。', moodCleared);

  // 15. 桌面宽屏布局
  await send('Emulation.setDeviceMetricsOverride', { width: 1280, height: 860, deviceScaleFactor: 1, mobile: false });  await evalJS(`(function(){ document.querySelector('.tab[data-tab="cal"]').click(); return true; })()`);
  await sleep(300);
  await evalJS(`(function(){
    document.querySelector('#noteText').value = '买牛奶'; document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(250);
  await evalJS(`(function(){
    document.querySelector('#timeToggle').click();
    document.querySelector('#noteTime').value = '19:30';
    document.querySelector('#noteText').value = '晚上复习数据结构';
    document.querySelector('#addbar').requestSubmit();
    return true;
  })()`);
  await sleep(400);
  const desk = await evalJS(`(function(){
    var grid = document.querySelector('#calGrid').getBoundingClientRect();
    var notes = document.querySelector('#noteList').getBoundingClientRect();
    var dayHead = document.querySelector('.day-head').getBoundingClientRect();
    return {
      display: getComputedStyle(document.querySelector('#view-cal')).display,
      sideBySide: grid.right <= notes.left + 1,
      dayHeadRight: dayHead.left >= grid.right,
      appWidth: Math.round(document.querySelector('.app').getBoundingClientRect().width),
      overflowX: document.documentElement.scrollWidth - window.innerWidth
    };
  })()`);
  check('桌面宽屏：左日历右日程并排，无溢出', desk.display === 'grid' && desk.sideBySide && desk.dayHeadRight && desk.overflowX <= 0 && desk.appWidth <= 980, desk);
  await shot('06-desktop-cal.png');

  await evalJS(`(function(){ document.querySelector('.tab[data-tab="diary"]').click(); return true; })()`);
  await sleep(250);
  await evalJS(`(function(){
    var ta = document.querySelector('#diaryText');
    ta.value = '下午把网页版打开试了试，比手机上打字舒服多了。';
    ta.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`);
  await sleep(750);
  const deskDiary = await evalJS(`(function(){
    var r = document.querySelector('.diary-card').getBoundingClientRect();
    return { cardWidth: Math.round(r.width), saved: document.querySelector('#diaryStatus').textContent.startsWith('已保存'), overflowX: document.documentElement.scrollWidth - window.innerWidth };
  })()`);
  check('桌面日记页宽度受限（≤720），自动保存正常', deskDiary.cardWidth <= 720 && deskDiary.saved && deskDiary.overflowX <= 0, deskDiary);
  await shot('07-desktop-diary.png');

  await evalJS(`(function(){ document.querySelector('.tab[data-tab="data"]').click(); return true; })()`);
  await sleep(250);
  await shot('08-desktop-data.png');

  check('全程无 JS 报错', errors.length === 0, errors.slice(0, 5));
  console.log(results.join('\n'));
  ws.close(); proc.kill();
  process.exit(results.some((r) => r.startsWith('FAIL')) ? 1 : 0);
}

main().catch((e) => { console.error('TEST ERROR:', e.message); process.exit(2); });
