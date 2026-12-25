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
    try { if (netAll.length < 60) netAll.push(String(url || '').replace(/^https?:\/\/[^/]+/, '').slice(0, 90) + ' ' + status); } catch (e) {}
  }
  function recordNet(url, status, text, requestBody) {
    recordAll(url, status);
    try {
      if (net.length < 20) net.push({ url: String(url || '').slice(0, 180), status: status, body: String(text || '').slice(0, 260), req: String(requestBody || '').slice(0, 300) });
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
          if (/campaign|reward|checkin|sign|task/i.test(url)) {
            pending.then(function (response) {
              try {
                response.clone().text().then(function (text) { recordNet(url, response.status, text, reqBody); }).catch(function () {});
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
        if (/campaign|reward|checkin|sign|task/i.test(xhr.__allinUrl || '')) {
          var body = arguments.length ? arguments[0] : '';
          xhr.addEventListener('load', function () {
            try { recordNet(xhr.__allinUrl, xhr.status, xhr.responseText, body); } catch (e) {}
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

  function lastCheckinCode() {
    for (var i = net.length - 1; i >= 0; i--) {
      if ((net[i].url || '').indexOf('/landing/checkin') < 0) continue;
      try { return String(JSON.parse(net[i].body || '{}').code || ''); } catch (e) {}
    }
    return '';
  }

  function finish(result) {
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
      var id = ++st.tapSeq;
      st.tap = { id: id, x: rect.x + rect.width / 2, y: rect.y + rect.height / 2, dpr: window.devicePixelRatio || 1 };
      report();
      return new Promise(function (resolve) {
        var deadline = Date.now() + 4000;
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
      if (code && code !== '0') return 'code ' + code + (message ? ' ' + message.slice(0, 60) : '') + ' @' + path;
      if (entry.status >= 400) return 'HTTP ' + entry.status + (message ? ' ' + message.slice(0, 60) : '') + ' @' + path;
    }
    return '';
  }

  async function run() {
    try {
      st.stage = 'wait-page';
      report();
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
      try { button.click(); trace('clicked daily_signin button'); } catch (e) { trace('click failed ' + e); }
      await sleep(2500);
      dismissDialogs();
      var settled = await waitSettled(9000);
      if (settled) { finish({ outcome: 'claimed', message: '已点击每日签到，页面已显示已签到' }); return; }
      if (lastCheckinCode() === '710010702') {
        finish({ outcome: 'failed', code: 'official_rejected', message: '官方返回710010702：当前网页登录会话不支持在线签到（或该账号未投放领取资格），请在豆包电脑版客户端内手动签到；已停止重试避免损耗当日奖励' });
        return;
      }
      // 按钮还在：等 SDK 再初始化一会儿后重点一次并复核
      var again = cardButton();
      if (again) {
        await sleep(4000);
        again = cardButton();
      }
      if (again) {
        try { again.click(); trace('second click'); } catch (e) {}
        await sleep(2500);
        dismissDialogs();
        settled = await waitSettled(9000);
        if (settled) { finish({ outcome: 'claimed', message: '已点击每日签到，页面已显示已签到' }); return; }
      }
      // 页面可能只认真实触摸（isTrusted）：交给宿主用 MotionEvent 在按钮位置点一下。
      var third = cardButton();
      if (third) {
        trace('requesting host tap');
        var tapped = await requestHostTap(third);
        trace('host tap ' + tapped);
        if (tapped) {
          await sleep(2500);
          dismissDialogs();
          settled = await waitSettled(9000);
          if (settled) { finish({ outcome: 'claimed', message: '已点击每日签到，页面已显示已签到' }); return; }
        }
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
