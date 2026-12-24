/*
 * 豆包工作每日签到（隐藏 WebView 页面内脚本）。
 * 依据 peiniwan/doubao-work-checkin 的页面判据：
 *   活动页以 /SamanthaDoubao/ 校验 navigator.userAgent；
 *   签到卡片有稳定属性 [data-reward-code="daily_signin"]，
 *   未签时卡片内有 button，已签时 button 消失（换对勾图标）。
 * 页面通过 window.AllInClaim.state(json) 把状态回传宿主。
 */
(function () {
  'use strict';
  if (window.__allinDoubaoScript) return;
  window.__allinDoubaoScript = true;

  var CARD_SELECTOR = '[data-reward-code="daily_signin"]';
  var CLIENT_ONLY_MARK = '仅支持在豆包电脑版';
  var DIALOG_BUTTONS = ['知道了', '我知道了', '确定', '好的', '关闭'];

  var st = { stage: 'boot', outcome: null, result: null, message: '', tap: null, tapSeq: 0, tapAck: 0 };
  var net = [];
  var netAll = [];
  function recordAll(url, status) {
    try {
      var u = String(url || '');
      if (netAll.length < 60) netAll.push(u.replace(/^https?:\/\/[^/]+/, '').slice(0, 90) + ' ' + status);
      if (u.indexOf('/alice/') >= 0 && u.indexOf('checkin') >= 0) trace('reqNow ' + u.replace(/^https?:\/\/[^/]+/, '').slice(0, 70) + ' status=' + status + ' t=' + (Date.now() % 100000));
    } catch (e) {}
  }
  function qsSummary(rawUrl, tag, status, text) {
    try {
      var u = new URL(rawUrl, location.href);
      var get = function (k) { return u.searchParams.get(k); };
      var has = function (k) { var v = get(k); return v ? 'Y' + String(v).length : 'N'; };
      var code = '';
      try { var p = JSON.parse(text || ''); code = String(p.code); } catch (e) {}
      var path = u.pathname.replace('/alice/ug/campaign/', '~/').slice(-30);
      trace('Q ' + tag + ' ' + path + ' aid=' + get('aid') + ' pcv=' + get('pc_version') + ' wp=' + get('web_platform') + ' rt=' + get('runtime_version') + ' ms=' + has('msToken') + ' ab=' + has('a_bogus') + ' st=' + status + ' code=' + code);
    } catch (e) { trace('qs err ' + e); }
  }
  function recordNet(url, status, text, requestBody, finalUrl) {
    recordAll(url, status);
    try {
      if (String(url || '').indexOf('/alice/') >= 0) qsSummary(finalUrl || url, 'net', status, text);
      if (net.length < 20) net.push({ url: String(url || '').slice(0, 180), status: status, body: String(text || '').slice(0, 260), req: String(requestBody || '').slice(0, 300) });
    } catch (e) {}
  }
  // 监听真实到达页面的指针/点击事件：确认宿主 MotionEvent 是否真的落在签到卡片上且 isTrusted=true。
  (function events() {
    try {
      var kinds = ['pointerdown', 'touchstart', 'mousedown', 'pointerup', 'touchend', 'mouseup', 'click'];
      kinds.forEach(function (kind) {
        document.addEventListener(kind, function (ev) {
          try {
            if (kind === 'pointerup' || kind === 'touchend' || kind === 'mouseup') return;
            var host = card();
            var inside = !!(host && ev.target && host.contains(ev.target));
            var sameBtn = ev.target === cardButton();
            var tag = ev.target && ev.target.tagName ? ev.target.tagName.toLowerCase() : '?';
            var cls = ev.target && typeof ev.target.className === 'string' ? '.' + ev.target.className.split(/\s+/)[0] : '';
            var x = ev.clientX !== undefined ? Math.round(ev.clientX) : -1;
            var y = ev.clientY !== undefined ? Math.round(ev.clientY) : -1;
            trace('ev ' + kind + ' trust=' + ev.isTrusted + ' inCard=' + inside + ' sameBtn=' + sameBtn + ' target=' + tag + cls + ' xy=' + x + ',' + y);
          } catch (e) {}
        }, true);
      });
    } catch (e) {}
  })();

  function clearCoveringOverlays(target) {
    try {
      var r = target.getBoundingClientRect();
      var hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
      var hitTag = hit && hit.tagName ? hit.tagName.toLowerCase() : 'null';
      var hitClass = hit && hit.className && typeof hit.className === 'string' ? '.' + hit.className.split(/\s+/).slice(0, 2).join('.') : '';
      var inTarget = !!(hit && target.contains(hit));
      trace('hitTest inBtn=' + inTarget + ' el=' + hitTag + hitClass.slice(0, 60) + ' disabled=' + !!target.disabled);
      if (!inTarget) {
        // 顶部可能有引导浮层/弹窗遮罩挡住了坐标点击：尝试 ESC 和常见关闭按钮。
        try { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', keyCode: 27, bubbles: true })); } catch (e) {}
        var closes = document.querySelectorAll('[aria-label="关闭"], [aria-label="Close"], [class*="close-btn"], [class*="modalClose"], [class*="dialogClose"], button[class*="close"], div[role="button"][class*="close"]');
        for (var i = 0; i < closes.length && i < 8; i++) {
          if (visible(closes[i]) && !closes[i].closest(CARD_SELECTOR)) {
            try { closes[i].click(); trace('closed overlay ' + i); } catch (e) {}
          }
        }
      }
    } catch (e) {}
  }

  (function hook() {
    try {
      var originalFetch = window.fetch;
      if (originalFetch) {
        window.fetch = function () {
          var args = arguments;
          var url = '';
          try { url = String((args[0] && args[0].url) || args[0] || ''); } catch (e) {}
          var reqBody = '';
          try { reqBody = (args[1] && args[1].body) ? String(args[1].body) : ''; } catch (e) {}
          var pending = originalFetch.apply(this, args);
          pending.then(function (response) { try { recordAll(url, response.status); } catch (e) {} }).catch(function () { try { recordAll(url, 'ERR'); } catch (e) {} });
          if (/campaign|reward|checkin|sign|task|\/alice\//i.test(url)) {
            pending.then(function (response) {
              try {
                response.clone().text().then(function (text) { recordNet(url, response.status, text, reqBody, response.url); }).catch(function () {});
              } catch (e) {}
            }).catch(function () {});
          }
          return pending;
        };
      }
      var open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function (method, url) {
        this.__allinUrl = String(url || '');
        return open.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function () {
        var xhr = this;
        xhr.addEventListener('loadend', function () { try { recordAll(xhr.__allinUrl, xhr.status); } catch (e) {} });
        if (/campaign|reward|checkin|sign|task|\/alice\//i.test(xhr.__allinUrl || '')) {
          var body = arguments.length ? arguments[0] : '';
          xhr.addEventListener('load', function () {
            try { recordNet(xhr.__allinUrl, xhr.status, xhr.responseText, body, xhr.responseURL); } catch (e) {}
          });
        }
        return send.apply(this, arguments);
      };
    } catch (e) {}
  })();

  function report() {
    try {
      if (window.AllInClaim && typeof window.AllInClaim.state === 'function') {
        window.AllInClaim.state(JSON.stringify(st));
      }
    } catch (e) {}
  }

  function trace(line) {
    try {
      if (window.AllInClaim && typeof window.AllInClaim.log === 'function') {
        window.AllInClaim.log(String(line).slice(0, 300));
      }
    } catch (e) {}
  }

  function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

  function bodyText() {
    try { return (document.body && document.body.innerText) || ''; } catch (e) { return ''; }
  }

  function visible(element) {
    if (!element) return false;
    try {
      var rect = element.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return false;
      var style = window.getComputedStyle(element);
      if (!style || style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
      return true;
    } catch (e) { return false; }
  }

  function card() {
    try { return document.querySelector(CARD_SELECTOR); } catch (e) { return null; }
  }

  function cardButton() {
    var host = card();
    if (!host) return null;
    var buttons = host.querySelectorAll('button');
    for (var i = 0; i < buttons.length; i++) {
      if (visible(buttons[i])) return buttons[i];
    }
    return null;
  }

  function finish(result) {
    try { if (netAll.length) trace('net ' + netAll.join(' | ')); } catch (e) {}
    st.stage = 'done';
    st.outcome = result.outcome || 'failed';
    st.message = result.message || '';
    st.result = result;
    report();
    trace('finish ' + st.outcome + ' ' + st.message);
  }

  function dismissDialogs() {
    var buttons = document.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < buttons.length; i++) {
      var element = buttons[i];
      if (!visible(element)) continue;
      var label = (element.textContent || '').replace(/\s+/g, '');
      for (var j = 0; j < DIALOG_BUTTONS.length; j++) {
        if (label === DIALOG_BUTTONS[j] || (label.length <= 6 && label.indexOf(DIALOG_BUTTONS[j]) >= 0)) {
          try { element.click(); return true; } catch (e) {}
        }
      }
    }
    return false;
  }

  function openTaskEntry() {
    var candidates = document.querySelectorAll('button, [role="button"], a, div, span');
    for (var i = 0; i < candidates.length; i++) {
      var element = candidates[i];
      if (!visible(element)) continue;
      var label = (element.textContent || '').replace(/\s+/g, '');
      if (label === '做任务' || label === '任务中心' || label === '每日签到') {
        try { element.click(); trace('clicked entry ' + label); return true; } catch (e) {}
      }
    }
    return false;
  }

  async function waitForCard(timeoutMs) {
    var deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      var body = bodyText();
      if (body.indexOf(CLIENT_ONLY_MARK) >= 0) return 'client_only';
      if (body.indexOf('扫码登录') >= 0 || body.indexOf('验证码登录') >= 0) return 'login_required';
      if (card()) return 'card';
      await sleep(500);
    }
    return '';
  }

  function successMarkers() {
    var body = bodyText();
    return body.indexOf('签到成功') >= 0 || body.indexOf('已签到') >= 0 || body.indexOf('明日再来') >= 0 || body.indexOf('今日已领') >= 0;
  }

  async function waitSettled(timeoutMs) {
    var deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      if (!cardButton()) return true;
      if (successMarkers()) return true;
      await sleep(400);
    }
    return !cardButton() || successMarkers();
  }

  function requestHostTap(element) {
    try {
      var rect = element.getBoundingClientRect();
      var vh = window.innerHeight || document.documentElement.clientHeight || 800;
      // 按钮若在折叠区外，先滚到屏幕中部，保证坐标落在 WebView 可视区域内。
      if (rect.top < 20 || rect.bottom > vh - 20) {
        try { element.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
      }
      rect = element.getBoundingClientRect();
      var id = ++st.tapSeq;
      st.tap = { id: id, x: rect.left + rect.width / 2, y: rect.top + rect.height / 2, dpr: window.devicePixelRatio || 1 };
      trace('tap#' + id + ' css=' + Math.round(st.tap.x) + ',' + Math.round(st.tap.y) + ' rect=' + Math.round(rect.width) + 'x' + Math.round(rect.height));
      report();
      return new Promise(function (resolve) {
        var deadline = Date.now() + 8000;
        var timer = setInterval(function () {
          if (st.tapAck >= id) { clearInterval(timer); st.tap = null; resolve(true); }
          else if (Date.now() > deadline) { clearInterval(timer); st.tap = null; resolve(false); }
        }, 60);
      });
    } catch (e) { return Promise.resolve(false); }
  }

  function describeNet() {
    for (var i = net.length - 1; i >= 0; i--) {
      var entry = net[i];
      var text = entry.body || '';
      var code = '';
      try { var parsed = JSON.parse(text); code = String(parsed.code !== undefined ? parsed.code : (parsed.data && parsed.data.biz_error ? parsed.data.biz_error.code : '')); } catch (e) {}
      var message = '';
      try { var p2 = JSON.parse(text); message = String(p2.message || p2.msg || (p2.data && p2.data.biz_error && p2.data.biz_error.message) || ''); } catch (e) {}
      var path = '';
      try { path = new URL(entry.url, location.href).pathname; } catch (e) { path = entry.url; }
      if (path.indexOf('landing/checkin') >= 0 || path.indexOf('campaign') >= 0 && path.indexOf('detail') >= 0 || path.indexOf('campaign/list') >= 0) {
        try {
          var u = new URL(entry.url, location.href);
          var get = function (k) { return u.searchParams.get(k); };
          var has = function (k) { var v = get(k); return v ? 'Y' + String(v).length : 'N'; };
          var line1 = 'QS1 ' + path.slice(-24) + ' aid=' + get('aid') + ' pcv=' + get('pc_version') + ' dpcv=' + get('doubao_pc_version') + ' wp=' + get('web_platform') + ' rt=' + get('runtime') + '/' + get('runtime_version') + ' dp=' + get('device_platform') + '/' + get('doubao_device_platform') + ' os=' + get('os');
          var line2 = 'QS2 ms=' + has('msToken') + ' ab=' + has('a_bogus') + ' dev=' + (get('device_id') ? 'Y' + String(get('device_id')).length : 'N') + ' wid=' + (get('web_id') ? 'Y' + String(get('web_id')).length : 'N') + ' status=' + entry.status + ' code=' + code + ' req=' + String(entry.req || '').slice(0, 80);
          trace(line1.slice(0, 290));
          trace(line2.slice(0, 290));
        } catch (e) { trace('qs err ' + e); }
      }
      if (code && code !== '0') return 'code ' + code + (message ? ' ' + message.slice(0, 60) : '') + ' @' + path;
      if (entry.status >= 400) return 'HTTP ' + entry.status + (message ? ' ' + message.slice(0, 60) : '') + ' @' + path;
    }
    return '';
  }

  async function run() {
    try {
      st.stage = 'wait-page';
      report();
      // 只读探针：验证页面安全 SDK(bdms) 是否给普通 /alice 请求自动附加 a_bogus/msToken。
      try {
        trace('bdms type=' + typeof window.bdms);
        fetch('/alice/ug/campaign/v3/detail/?version_code=20800&language=zh&device_platform=web&aid=497858', {
          method: 'POST', headers: { 'Content-Type': 'application/json', 'Agw-Js-Conv': 'str' },
          body: JSON.stringify({ campaign_group_code: 'pc_incentive_task_mvp_v3' })
        }).then(function (r) { return r.text(); }).catch(function (e) { trace('probe fail ' + e); });
      } catch (e) { trace('probe err ' + e); }
      var ready = await waitForCard(30000);
      if (ready === 'client_only') {
        finish({ outcome: 'failed', code: 'client_only', message: '豆包活动页提示仅支持在豆包电脑版参与（UA 未被识别）' });
        return;
      }
      if (ready === 'login_required') {
        finish({ outcome: 'failed', code: 'login_required', message: '豆包工作登录态已失效，请重新登录' });
        return;
      }
      if (ready !== 'card') {
        // 卡片可能在任务中心里：点一下入口再等
        if (openTaskEntry()) {
          ready = await waitForCard(12000);
        }
      }
      if (ready === 'client_only') {
        finish({ outcome: 'failed', code: 'client_only', message: '豆包活动页提示仅支持在豆包电脑版参与（UA 未被识别）' });
        return;
      }
      if (ready === 'login_required') {
        finish({ outcome: 'failed', code: 'login_required', message: '豆包工作登录态已失效，请重新登录' });
        return;
      }
      if (!card()) {
        finish({ outcome: 'failed', code: 'no_card', message: '活动页未找到每日签到卡片（活动未投放或页面已改版）' });
        return;
      }
      st.stage = 'check';
      report();
      // 活动页的签到 SDK（biz_params/AgwCommonParam）在卡片出现后还要初始化几秒，
      // 太早点会拿到 710010702 system error（peiniwan 的脚本固定等 7 秒再点）。
      await sleep(5000);
      var button = cardButton();
      if (!button) {
        finish({ outcome: 'done', code: 'already', message: '每日签到卡片无按钮，今天已签到' });
        return;
      }
      dismissDialogs();
      await sleep(300);
      button = cardButton();
      if (!button) {
        finish({ outcome: 'done', code: 'already', message: '每日签到卡片无按钮，今天已签到' });
        return;
      }
      st.stage = 'click';
      report();
      try {
        var hostEl = card();
        var btns = hostEl.querySelectorAll('button');
        var desc = [];
        for (var bi = 0; bi < btns.length; bi++) {
          var bRect = btns[bi].getBoundingClientRect();
          desc.push(bi + ':' + (btns[bi].textContent || '').trim().slice(0, 10) + '[' + Math.round(bRect.x) + ',' + Math.round(bRect.y) + ' ' + Math.round(bRect.width) + 'x' + Math.round(bRect.height) + (btns[bi].disabled ? ' dis' : '') + ']');
        }
        var cb = cardButton();
        var propsKeys = [];
        if (cb) {
          for (var pk in cb) { if (pk.indexOf('__reactProps$') === 0) { for (var kk in cb[pk]) propsKeys.push(kk + ':' + typeof cb[pk][kk]); } }
        }
        trace('dom btns(' + btns.length + ') ' + desc.join(' ') + ' react=' + propsKeys.join(','));
      } catch (e) { trace('dom err ' + e); }
      // 710010702 根因：活动页风控拒绝 isTrusted=false 的 HTMLElement.click()。
      // 官方实测对照：脚本 .click() 回 710010702，原生触摸事件(isTrusted=true)才能成功。
      // 所以优先用宿主 MotionEvent 点真实按钮，最多试两次；都不行再退回 .click() 兜底。
      var settled = false;
      for (var attempt = 1; attempt <= 2 && !settled; attempt++) {
        var target = cardButton();
        if (!target) break;
        clearCoveringOverlays(target);
        await sleep(400);
        target = cardButton() || target;
        var tapped = await requestHostTap(target);
        trace('host tap#' + attempt + ' ' + tapped);
        await sleep(2000);
        dismissDialogs();
        settled = await waitSettled(8000);
        if (settled) { finish({ outcome: 'claimed', message: '已点击每日签到，页面已显示已签到' }); return; }
        if (attempt === 1) await sleep(2500);
      }
      var fallbackBtn = cardButton();
      if (fallbackBtn) {
        try { fallbackBtn.click(); trace('fallback js click'); } catch (e) {}
        await sleep(2500);
        dismissDialogs();
        settled = await waitSettled(8000);
        if (settled) { finish({ outcome: 'claimed', message: '已点击每日签到，页面已显示已签到' }); return; }
      }
      var reason = describeNet();
      finish({ outcome: 'failed', code: 'click_no_effect', message: '已点击签到按钮但页面状态未变化' + (reason ? '（' + reason + '）' : '') });
    } catch (error) {
      finish({ outcome: 'failed', message: String((error && error.message) || error).slice(0, 200) });
    }
  }

  window.__allinDoubaoStart = function () { run(); };
  window.__allinDoubaoAck = function (id) { if (id && id > st.tapAck) st.tapAck = id; };
})();
