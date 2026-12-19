const { chromium } = require('C:/Users/Administrator.DESKTOP-4R3JBU3/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const assetsDir = path.resolve('D:/1ruanjian/gemini/TongshiLookup/app/src/main/assets');
const html = fs.readFileSync(path.join(assetsDir, 'index.html'), 'utf8');
const css = fs.readFileSync(path.join(assetsDir, 'app.css'), 'utf8');
const js = fs.readFileSync(path.join(assetsDir, 'app.js'), 'utf8');
new Function(js);
assert(html.includes('电能表速查 · 3.1.0'), 'version 3.1.0 string present');

async function setup(context, opts = {}) {
  await context.route('https://tongshi.local/**', async route => {
    const url = route.request().url();
    if (url.endsWith('.jpg')) {
      const file = url.includes('alipay') ? 'sponsor-alipay.jpg' : 'sponsor-wechat.jpg';
      await route.fulfill({ contentType: 'image/jpeg', body: fs.readFileSync(path.join(assetsDir, file)) });
    } else if (url.endsWith('app.css')) {
      await route.fulfill({ contentType: 'text/css; charset=utf-8', body: css });
    } else if (url.endsWith('app.js')) {
      await route.fulfill({ contentType: 'application/javascript; charset=utf-8', body: js });
    } else {
      await route.fulfill({ contentType: 'text/html; charset=utf-8', body: html });
    }
  });

  await context.addInitScript(opts => {
    window.__calls = [];
    window.__presets = { 'db-a': [], 'db-b': [] };
    window.__active = 'db-a';
    window.__nativeSettings = {
      scanBeepEnabled: true,
      scanSoundLoud: true,
      scanAudioStream: 'media',
      scanVibrateEnabled: true,
      scanDefaultTorch: false,
      scanCloseupZoom: false,
      batchCooldownMs: 1800,
      preserveOnBackground: true,
      mediaMuted: !!opts.simulateMutedMedia,
      streamMuted: !!opts.simulateMutedMedia,
      streamPercent: opts.simulateMutedMedia ? 0 : 80,
      alarmStream: false,
      systemFontScale: opts.sysFont || 1,
      recommendedFontScale: opts.sysFont >= 1.35 ? 'large' : (opts.sysFont >= 1.15 ? 'medium' : 'normal')
    };
    window.__dbs = [
      { id: 'db-a', name: '数据导入模板（示例）', count: 30, isDemo: false, noteCount: 0 },
      { id: 'db-b', name: '往期演示库', count: 3, isDemo: false, noteCount: 2 }
    ];

    const areaNames = ['东区一公变', '东区中变', '西区南公变', '南郊示范变', '北城新区变'];
    const labels = ['户号', '户名', '手机号', '用户分类', '地址', '台区', '电能表资产号', '电表箱资产号', '行', '列'];
    const makeRow = (i, forceNote) => {
      const area = areaNames[i % areaNames.length];
      const name = i === 0 ? '示例长名电力用户站' : ('示例用户' + String(i + 1).padStart(2, '0'));
      const account = '000100000' + String(i + 1).padStart(3, '0');
      const asset = '00000000000000000' + String(10001 + i);
      const boxAsset = i < 6 ? '0000000000000000099001' : (i === 6 ? '0000000000000000099002' : '');
      const boxRow = i < 6 ? String(Math.floor(i / 3) + 1) : '';
      const boxColumn = i < 6 ? String((i % 3) + 1) : '';
      const phone = i === 1 ? '' : ('1380000' + String(1000 + i));
      const rawMap = { 0: account, 1: name, 2: phone, 3: '低压居民', 4: '示范东街' + (i + 1) + '号', 5: area, 6: asset, 7: boxAsset, 8: boxRow, 9: boxColumn };
      return {
        id: i + 1, account, name, asset, area, phone, phones: phone ? [phone] : [], boxAsset, boxRow, boxColumn,
        notePhone: forceNote ? '18900009999' : '',
        noteRemark: forceNote ? '表箱上锁' : '',
        noteStatus: forceNote ? 'ok' : '',
        _raw: rawMap,
        fields: labels.map((label, idx) => ({ label, value: rawMap[idx] }))
      };
    };

    const count = opts.rowCount || 30;
    window.__rows = {
      'db-a': Array.from({ length: count }, (_, i) => makeRow(i, false)),
      'db-b': [makeRow(0, true), makeRow(2, true), Object.assign(makeRow(8, false), { asset: '0000000000000000099888', name: '旧库老表户' })]
    };
    window.__dbs[0].count = count;
    window.__state = opts.initialState || { theme: 'light', fontScale: 'normal', autoCollapse: true, onboardingV31Done: false };

    function rows() { return window.__rows[window.__active] || []; }
    function statsObj() {
      const db = window.__dbs.find(d => d.id === window.__active);
      return { databaseId: db.id, databaseName: db.name, count: rows().length, source: db.name + '.csv', updatedAt: Date.now(), isDemo: db.isDemo, fields: labels.map((label, index) => ({ index, label })) };
    }
    function matchConds(r, conds) {
      return (conds || []).every(c => {
        if (Number(c.i) === -2) return !!(r.noteRemark || r.notePhone);
        if (Number(c.i) === -3) return !r.phone;
        if (Number(c.i) === -4) return !!r.boxAsset && (!r.boxRow || !r.boxColumn);
        if (Number(c.i) === -5) return r.noteStatus === 'ok';
        if (Number(c.i) === -6) return r.noteStatus === 'issue';
        const v = String(r._raw[c.i] || '').toLowerCase();
        const vs = (c.vs || []).concat(c.v ? [c.v] : []).map(x => String(x).toLowerCase()).filter(Boolean);
        if (!vs.length) return true;
        return vs.some(x => v.includes(x));
      });
    }
    function filterRows(q, mode, conds, allFields) {
      const needle = String(q || '').trim().toLowerCase();
      return rows().filter(r => matchConds(r, conds)).filter(r => {
        if (!needle) return true;
        if (mode === 'boxExact') return r.boxAsset.toLowerCase() === needle;
        const hay = allFields ? [r.name, r.account, r.asset, r.area, r.boxAsset, ...Object.values(r._raw)] : [r.name, r.account, r.asset, r.area, r.boxAsset];
        return hay.some(v => String(v || '').toLowerCase().includes(needle));
      });
    }

    function emit(id, type, data) { setTimeout(() => window.NativeResult({ id: String(id), type, data }), 15); }

    window.Android = new Proxy({}, {
      get(_, prop) {
        return (...args) => {
          window.__calls.push({ prop, args });
          const id = args[args.length - 1];
          if (prop === 'loadState') emit(id, 'state', window.__state);
          else if (prop === 'saveState') { try { window.__state = JSON.parse(args[0]); } catch (e) {} }
          else if (prop === 'getStats') emit(id, 'stats', statsObj());
          else if (prop === 'getDatabases') emit(id, 'databases', window.__dbs.map(d => ({ ...d, active: d.id === window.__active })));
          else if (prop === 'getHistory') emit(id, 'history', []);
          else if (prop === 'getDiagnostics') emit(id, 'diagnostics', { databaseId: window.__active, totalRecords: rows().length, distinctBoxes: 2, missingPhoneCount: 1, missingBoxPosCount: 0, noteCount: rows().filter(r => r.noteRemark || r.notePhone || r.noteStatus).length, topAreas: [{ area: '东区一公变', count: 6 }], duplicatePosBoxes: [] });
          else if (prop === 'loadFilterPresets') emit(id, 'presets', window.__presets[window.__active] || []);
          else if (prop === 'getNativeSettings') emit(id, 'nativeSettings', window.__nativeSettings);
          else if (prop === 'saveNativeSettings') { Object.assign(window.__nativeSettings, JSON.parse(args[0] || '{}')); emit(id, 'nativeSettings', window.__nativeSettings); }
          else if (prop === 'resetNativeSettings') { Object.assign(window.__nativeSettings, { scanBeepEnabled: true, scanSoundLoud: true, scanAudioStream: 'media', scanVibrateEnabled: true, scanDefaultTorch: false, scanCloseupZoom: false, batchCooldownMs: 1800, preserveOnBackground: true }); emit(id, 'nativeSettings', window.__nativeSettings); }
          else if (prop === 'search') {
            const [q, mode, limit, offset] = args;
            const list = filterRows(q, mode, [], false);
            const exactBox = (mode === 'boxExact' || mode === 'scan') && list.length > 0 && list.every(r => r.boxAsset && r.boxAsset.toLowerCase() === String(q).trim().toLowerCase());
            emit(id, 'search', { items: list.slice(offset, offset + limit), total: list.length, hasMore: offset + limit < list.length, matchType: exactBox ? 'box' : '', boxAsset: exactBox ? list[0].boxAsset : '' });
          } else if (prop === 'searchAdvanced') {
            const [q, mode, limit, offset, fj, allF] = args;
            const list = filterRows(q, mode, JSON.parse(fj || '[]'), !!allF);
            emit(id, 'search', { items: list.slice(offset, offset + limit), total: list.length, hasMore: offset + limit < list.length });
          } else if (prop === 'countAdvanced') {
            const [q, mode, fj, allF] = args;
            emit(id, 'advCount', { total: filterRows(q, mode, JSON.parse(fj || '[]'), !!allF).length });
          } else if (prop === 'searchOtherDatabases') {
            const [q] = args;
            const needle = String(q || '').trim().toLowerCase();
            const hits = window.__dbs.filter(d => d.id !== window.__active).map(d => {
              const m = (window.__rows[d.id] || []).filter(r => r.asset.toLowerCase().includes(needle) || r.name.toLowerCase().includes(needle));
              return m.length ? { databaseId: d.id, databaseName: d.name, count: m.length, sampleName: m[0].name } : null;
            }).filter(Boolean);
            emit(id, 'otherDbMatches', hits);
          } else if (prop === 'searchBatchScan') {
            const codes = JSON.parse(args[0] || '[]');
            const matched = [], unmatched = [];
            codes.forEach(c => {
              const hit = rows().filter(r => r.asset === c || r.boxAsset === c || (c.length >= 4 && c.length <= 8 && r.asset.endsWith(c)));
              if (hit.length) hit.forEach(h => { if (!matched.includes(h)) matched.push(h); });
              else unmatched.push(c);
            });
            const boxSet = new Set(matched.map(m => m.boxAsset).filter(Boolean));
            const boxAudits = Array.from(boxSet).map(b => {
              const full = rows().filter(r => r.boxAsset === b);
              const missingMeters = full.filter(r => !matched.includes(r)).map(r => ({ id: r.id, name: r.name, boxRow: r.boxRow, boxColumn: r.boxColumn, assetTail: r.asset.slice(-5) }));
              return { boxAsset: b, totalInBox: full.length, scannedCount: full.length - missingMeters.length, missingCount: missingMeters.length, missingMeters };
            });
            emit(id, 'batchScan', { databaseId: window.__active, items: matched, total: matched.length, hasMore: false, matchType: 'batch', totalScanned: codes.length, matchedBoxes: boxAudits.map(a => ({ boxAsset: a.boxAsset, count: a.totalInBox })), boxAudits, unmatched });
          } else if (prop === 'getDetail') {
            const hit = rows().find(r => String(r.id) === String(args[0]));
            emit(id, 'detail', hit || null);
          } else if (prop === 'saveRecordNoteWithStatus') {
            const [recId, phone, remark, status] = args;
            const hit = rows().find(r => String(r.id) === String(recId));
            if (hit) { hit.notePhone = phone || ''; hit.noteRemark = remark || ''; hit.noteStatus = status || ''; }
            emit(id, 'noteSaved', hit || null);
          } else if (prop === 'compareDatabases') {
            emit(id, 'diffResult', {
              addedCount: 1, removedCount: 1, meterChangedCount: 1, phoneChangedCount: 1,
              added: [{ account: '000100000099', name: '新增演示户', asset: '0000000000000000099099', area: '东区一公变' }],
              removed: [{ account: '000100000088', name: '减少演示户', asset: '0000000000000000099088', area: '西区南公变' }],
              meterChanged: [{ account: '000100000001', name: '示例长名电力用户站', oldAsset: '0000000000000000010000', newAsset: '0000000000000000010001', area: '东区一公变' }],
              phoneChanged: [{ account: '000100000003', name: '示例用户03', oldPhone: '13800001000', newPhone: '13800001002', area: '西区南公变' }]
            });
          } else if (prop === 'switchDatabase') {
            window.__active = args[0];
            emit(id, 'switchDatabase', statsObj());
          } else if (prop === 'openPgyerPage' || prop === 'openSafeUrl' || prop === 'dismissRemoteNotice' || prop === 'shareFeedback' || prop === 'navigateTo' || prop === 'captureEvidencePhoto' || prop === 'shareEvidencePhoto' || prop === 'speakScanResult' || prop === 'exportTaskReportZip') {
          } else if (prop === 'saveAmapKey') { emit(id, 'amapKeySaved', { set: !!args[0] });
          } else if (prop === 'testAmapKey') { emit(id, 'amapKeyTested', { ok: true, message: '测试通过' });
          } else if (prop === 'listNearbyBoxes') { emit(id, 'nearbyBoxes', { hasOrigin: true, items: [{ boxAsset: '0000000000000000099001', lat: 35.12, lng: 118.65, meterCount: 6, distanceMeters: 42, label: '昌里东口' }] });
          } else if (prop === 'getAppLockStatus') { emit(id, 'appLockStatus', { enabled: false, biometric: true, biometricSupported: true });
          } else if (prop === 'getCrashStatus') { emit(id, 'crashStatus', { count: 0, latestPreview: '' });
          } else if (prop === 'listTasks' || prop === 'clearTasks') { emit(id, 'tasksList', { items: rows().slice(0, 2), total: 2, doneCount: 1, okCount: 1, issueCount: 0 });
          } else if (prop === 'toggleTaskItem') { emit(id, 'taskToggled', { inTask: true, totalTasks: 1 });
          } else if (prop === 'checkUpdate') { emit(id, 'updateChecked', { status: 'latest', versionCode: 23, versionName: '3.1.0', currentVersionName: '3.1.0' });
          } else if (prop === 'exportNoteBackup' || prop === 'importNoteBackup' || prop === 'exportDiffCsv') {
            // handled
          }
        };
      }
    });
  }, opts);
}

async function runViewport(browser, viewport, saveScreenshots) {
  const context = await browser.newContext({ viewport });
  await setup(context, { rowCount: 30 });
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', e => { console.error('PAGEERR:', e.message); errors.push(e.message); });
  page.on('console', msg => { if (msg.type() === 'error') { console.error('CONSOLEERR:', msg.text()); errors.push(msg.text()); } });

  await page.goto('https://tongshi.local/index.html', { waitUntil: 'networkidle' });
  await page.waitForSelector('#onboarding-modal:not(.hidden)');
  assert(!(await page.textContent('#onboarding-modal')).includes('退出'), 'Onboarding has no Exit button');
  await page.click('#onboarding-next');
  await page.click('#onboarding-next');
  await page.click('#onboarding-next');
  await page.waitForSelector('#onboarding-modal.hidden', { state: 'attached' });
  await page.waitForSelector('.record-card');
  const overflow0 = await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth);
  assert(overflow0, `No horizontal overflow on home (${viewport.width}x${viewport.height})`);

  if (saveScreenshots) {
    fs.mkdirSync('D:/1ruanjian/gemini/TongshiLookup/docs/screenshots', { recursive: true });
    await page.screenshot({ path: 'D:/1ruanjian/gemini/TongshiLookup/docs/screenshots/01-home-query.png' });
  }

  // 1. Settings: high contrast & closeup zoom
  await page.click('[data-tab="settings"]');
  await page.waitForSelector('#setting-high-contrast');
  await page.click('#setting-high-contrast');
  await page.waitForSelector('#setting-auto-update');
  assert(await page.$eval('#setting-auto-update', el => el.classList.contains('active')), 'auto update default active');
  await page.waitForSelector('#setting-app-lock');
  await page.waitForSelector('#setting-scan-tts');
  await page.waitForSelector('#amap-key-input');
  await page.click('#open-privacy');
  await page.waitForSelector('#privacy-modal:not(.hidden)');
  await page.click('#privacy-close');
  await page.click('#check-update-now');
  await page.waitForFunction(() => {
    const el = document.querySelector('#update-check-status');
    return el && !el.classList.contains('hidden') && el.textContent.includes('最新版本');
  });
  assert.equal(await page.getAttribute('#app', 'data-contrast'), 'high');
  await page.click('#setting-closeup-zoom');
  assert(await page.$eval('#setting-closeup-zoom', el => el.classList.contains('active')), 'closeup zoom active');
  if (saveScreenshots) {
    await page.screenshot({ path: 'D:/1ruanjian/gemini/TongshiLookup/docs/screenshots/03-settings-font.png' });
  }
  await page.click('#setting-high-contrast');
  await page.waitForSelector('#setting-auto-update');
  assert(await page.$eval('#setting-auto-update', el => el.classList.contains('active')), 'auto update default active');
  await page.waitForSelector('#setting-app-lock');
  await page.waitForSelector('#setting-scan-tts');
  await page.waitForSelector('#amap-key-input');
  await page.click('#open-privacy');
  await page.waitForSelector('#privacy-modal:not(.hidden)');
  await page.click('#privacy-close');
  await page.click('#check-update-now');
  await page.waitForFunction(() => {
    const el = document.querySelector('#update-check-status');
    return el && !el.classList.contains('hidden') && el.textContent.includes('最新版本');
  });

  // 2. Detail + Note modal (status + quick phrase chips) + Advanced status filter
  await page.click('[data-tab="query"]');
  await page.waitForSelector('.record-card .record-open');
  await page.click('#open-nearby-btn');
  await page.waitForSelector('#nearby-modal:not(.hidden)');
  await page.waitForFunction(() => {
    const el = document.querySelector('#nearby-list');
    return el && el.textContent.includes('42 m');
  });
  await page.click('#nearby-close');
  await page.click('#open-tasks-btn');
  await page.waitForSelector('#tasks-modal:not(.hidden)');
  await page.click('#task-import-btn');
  await page.waitForSelector('#task-import-textarea');
  await page.click('#task-import-cancel');
  await page.click('#tasks-close');
  await page.click('.record-card .record-open');
  await page.waitForSelector('#detail-nav-btn');
  await page.waitForSelector('#detail-gps-btn');
  await page.waitForSelector('#detail-photo-btn');
  await page.waitForSelector('#detail-task-btn');
  await page.waitForSelector('#edit-note-btn');
  await page.click('#edit-note-btn');
  await page.waitForSelector('#note-modal:not(.hidden)');
  await page.click('[data-note-status="ok"]');
  await page.click('[data-phrase="表箱上锁"]');
  await page.click('#note-modal-save');
  await page.waitForSelector('.detail-note-body .status-badge.ok');
  await page.click('#detail-back');

  await page.click('#advanced-toggle');
  await page.waitForSelector('#advanced-status-ok');
  await page.check('#advanced-status-ok');
  await page.click('#advanced-apply-btn');
  await page.waitForFunction(() => document.querySelectorAll('.record-card').length === 1);
  await page.click('#advanced-clear');
  await page.waitForFunction(() => document.querySelectorAll('.record-card').length >= 6);

  // 3. Batch scan box audit radar + Box grid rulers + flip rows + corner badge
  await page.evaluate(() => {
    window.NativeResult({ id: 'b1', type: 'scanBatch', data: { barcodes: ['0000000000000000010001', '10002', '0000000000000000010003'] } });
  });
  await page.waitForSelector('.box-audit-card');
  const auditTxt = await page.textContent('.box-audit-card');
  assert(auditTxt.includes('应有 6') && auditTxt.includes('已扫 3') && auditTxt.includes('漏扫 3'), 'Box audit counts: ' + auditTxt);
  await page.click('[data-audit-box="1"]');
  await page.waitForSelector('.cabinet-col-rulers');
  assert.equal(await page.$$eval('.audit-scanned', els => els.length), 3);
  assert.equal(await page.$$eval('.audit-missing', els => els.length), 3);
  assert.equal(await page.$$eval('.meter-corner.ok', els => els.length), 1);
  if (saveScreenshots) {
    await page.screenshot({ path: 'D:/1ruanjian/gemini/TongshiLookup/docs/screenshots/02-box-grid.png' });
  }
  await page.click('#box-flip-rows');
  const firstPos = await page.$eval('.cabinet-cell[data-position]', el => el.dataset.position);
  assert(firstPos.startsWith('2-'), 'Flipped rows starts at row 2: ' + firstPos);

  // 4. Empty state escape buttons + Cross-DB match banner
  await page.fill('#search-input', '0000000000000000099888');
  await page.waitForSelector('#other-db-results:not(.hidden)');
  assert(await page.textContent('#other-db-results').then(t => t.includes('往期演示库')), 'Cross-DB match shown');
  assert(await page.$('#empty-switch-all'), 'Empty state switch-all escape button shown');
  await page.click('#clear-search');

  // 5. Data tab template banner + backup + diff modal
  await page.click('[data-tab="data"]');
  await page.waitForSelector('#demo-note:not(.hidden)');
  await page.waitForSelector('#export-template-csv');
  await page.waitForSelector('#open-diff-modal');
  if (saveScreenshots) {
    await page.screenshot({ path: 'D:/1ruanjian/gemini/TongshiLookup/docs/screenshots/04-data-tools.png' });
  }
  await page.click('#open-diff-modal');
  await page.waitForFunction(() => {
    const el = document.querySelector('#diff-summary');
    return el && el.textContent.includes('新增');
  });
  const diffSummary = await page.textContent('#diff-summary');
  assert(diffSummary.includes('新增 1') && diffSummary.includes('换表 1'), 'Diff summary rendered: ' + diffSummary);
  await page.click('[data-diff-tab="meterChanged"]');
  assert((await page.textContent('#diff-list')).includes('0000000000000000010001'), 'Meter changed row rendered');
  await page.click('#diff-cancel');

  assert.equal(errors.length, 0, 'Zero console/page errors: ' + errors.join('; '));
  await context.close();
}

(async () => {
  const browser = await chromium.launch({
    executablePath: 'C:/Program Files/Google/Chrome/Application/chrome.exe',
    headless: true,
    args: ['--no-sandbox']
  });
  try {
    await runViewport(browser, { width: 393, height: 852 }, true);
    await runViewport(browser, { width: 360, height: 720 }, false);
    console.log('UI_V300_VERIFY_PASSED (393x852 + 360x720)');
  } finally {
    await browser.close();
  }
})();
