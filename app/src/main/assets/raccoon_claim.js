/*
 * 小浣熊每日积分自动领取（WebView 页面内脚本）。
 * 滑块流程对齐 nircikt/magpie-raccoon 实测 10/10 通过的方案：
 *   setting_info 预检 -> prepare -> 同页只 initAliyunCaptcha 一次（success/fail 回调）
 *   -> instance.refresh() + instance.show() 起弹窗 -> 宿主原生触摸按真人轨迹拖到轨道末端
 *   -> 拿到 captchaVerifyParam 后自己 POST daily-claim。
 */
(function () {
  'use strict';
  if (window.__allinClaimScript) return;
  window.__allinClaimScript = true;

  var CLAIM_PATH = '/api/web/points/v2/daily-claim';
  var PREPARE_PATH = '/api/web/points/v2/daily-claim/prepare';
  var SETTING_PATH = '/api/web/office/v3/setting_info';
  var SDK_URL = 'https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js';
  var SCENE_ID = '1pkmy0x3';
  var EXPIRED_CODES = { 1000203: true, 1000207: true };

  var st = {
    stage: 'boot', outcome: null, result: null,
    drag: null, dragSeq: 0, dragAck: 0, dragOk: false, code: null, message: ''
  };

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

  function withTimeout(promise, ms, label) {
    return new Promise(function (resolve, reject) {
      var done = false;
      var timer = setTimeout(function () {
        if (done) return;
        done = true;
        reject(new Error((label || '请求') + '超时'));
      }, ms);
      Promise.resolve(promise).then(function (value) {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve(value);
      }, function (error) {
        if (done) return;
        done = true;
        clearTimeout(timer);
        reject(error);
      });
    });
  }

  function requestJson(method, path, body, token) {
    var req = fetch(path, {
      method: method,
      credentials: 'include',
      headers: {
        Accept: 'application/json',
        Authorization: 'Bearer ' + token,
        'X-Raccoon-Language': 'zh',
        'Content-Type': 'application/json'
      },
      body: method === 'POST' ? JSON.stringify(body || {}) : undefined
    }).then(function (response) {
      return response.text().then(function (text) {
        var payload;
        try { payload = JSON.parse(text); } catch (e) { payload = { message: String(text).slice(0, 300) }; }
        return { status: response.status, payload: payload };
      });
    });
    return withTimeout(req, 20000, '每日积分请求');
  }

  function post(path, body, token) { return requestJson('POST', path, body, token); }
  function get(path, token) { return requestJson('GET', path, null, token); }

  function payloadCode(payload) {
    var n = Number(payload && payload.code);
    return isNaN(n) ? null : n;
  }

  function payloadMessage(payload, fallback) {
    if (!payload) return fallback || '请求失败';
    var text = payload.message || payload.details || fallback || '请求失败';
    return String(text).slice(0, 200);
  }

  function isVisible(element) {
    if (!element) return false;
    try {
      var rect = element.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return false;
      var style = window.getComputedStyle(element);
      if (!style || style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
      return true;
    } catch (e) { return false; }
  }

  function finish(result) {
    st.stage = 'done';
    st.outcome = result.outcome || 'failed';
    st.code = result.code === undefined ? null : result.code;
    st.message = result.message || '';
    st.result = result;
    st.drag = null;
    report();
    trace('finish ' + st.outcome + ' ' + (st.code === null ? '' : st.code) + ' ' + st.message);
  }

  function hasBlockingTerms() {
    var dialogs = document.querySelectorAll('[role="dialog"]');
    for (var i = 0; i < dialogs.length; i++) {
      var text = dialogs[i].textContent || '';
      if (/附加.{0,12}(服务)?条款|附加服务协议|additional\s+(service\s+)?terms/i.test(text) &&
          /同意|接受|确认|agree|accept/i.test(text)) return true;
    }
    return false;
  }

  async function dismissNotices() {
    for (var round = 0; round < 4; round++) {
      var clicked = false;
      var buttons = document.querySelectorAll('button');
      for (var i = 0; i < buttons.length; i++) {
        var button = buttons[i];
        var label = (button.textContent || '').replace(/\s+/g, '');
        if ((label === '我知道了' || label === '知道了') && isVisible(button)) {
          try { button.click(); clicked = true; } catch (e) {}
          break;
        }
      }
      if (clicked) { await sleep(450); continue; }
      if (round === 0) { await sleep(700); continue; }
      break;
    }
  }

  function loadSdk() {
    return new Promise(function (resolve, reject) {
      if (typeof window.initAliyunCaptcha === 'function') { resolve(); return; }
      var script = document.createElement('script');
      script.src = SDK_URL;
      script.async = true;
      script.onload = function () {
        if (typeof window.initAliyunCaptcha === 'function') resolve();
        else reject(new Error('验证码 SDK 已加载但未提供 initAliyunCaptcha'));
      };
      script.onerror = function () { reject(new Error('验证码 SDK 加载失败')); };
      (document.head || document.documentElement).appendChild(script);
      setTimeout(function () {
        if (typeof window.initAliyunCaptcha === 'function') resolve();
      }, 15000);
    });
  }

  function createCaptchaElements() {
    try { window.__allinCaptchaInst && window.__allinCaptchaInst.destroyCaptcha && window.__allinCaptchaInst.destroyCaptcha(); } catch (e) {}
    var stale = document.querySelectorAll('#aliyunCaptcha-window-popup, #aliyunCaptcha-mask, #allin-claim-captcha');
    for (var i = 0; i < stale.length; i++) { try { stale[i].remove(); } catch (e) {} }
    var host = document.createElement('div');
    host.id = 'allin-claim-captcha';
    host.style.cssText = 'position:fixed;left:0;top:0;z-index:2147483647;';
    var button = document.createElement('button');
    button.id = 'allin-claim-captcha-btn';
    button.type = 'button';
    button.textContent = '安全验证';
    button.style.cssText = 'padding:6px 12px;font-size:14px';
    host.appendChild(button);
    document.body.appendChild(host);
  }

  async function initCaptchaOnce(ev) {
    createCaptchaElements();
    window.AliyunCaptchaConfig = { region: 'cn', prefix: 'hk1r5l' };
    await window.initAliyunCaptcha({
      SceneId: SCENE_ID,
      mode: 'popup',
      element: '#allin-claim-captcha',
      button: '#allin-claim-captcha-btn',
      language: 'zh',
      slideStyle: { width: 320, height: 40 },
      getInstance: function (value) {
        ev.instance = value;
        ev.ready = !!value;
        if (value) window.__allinCaptchaInst = value;
        trace('instance ' + (value ? 'ready' : 'null'));
      },
      success: function (param) {
        if (!param) return;
        ev.successParam = param;
        ev.successSeq += 1;
        trace('captcha success len=' + String(param).length);
      },
      fail: function (err) {
        var code = (err && (err.verifyCode || err.code)) || String(err || 'FAIL');
        ev.failCode = String(code).slice(0, 40);
        ev.failSeq += 1;
        trace('captcha fail ' + ev.failCode);
      },
      onError: function (value) {
        ev.errorSeq += 1;
        ev.error = String((value && value.message) || value || 'Captcha SDK error').slice(0, 200);
        trace('sdk error ' + ev.error);
      }
    });
  }

  function innerCaptcha(ev) {
    try {
      var inst = ev.instance;
      return (inst && inst.captcha && inst.captcha.AliyunCaptcha) || inst;
    } catch (e) { return null; }
  }

  async function refreshChallenge(ev) {
    st.stage = 'refresh';
    report();
    var inner = innerCaptcha(ev);
    try { if (inner && inner.refresh) inner.refresh(); } catch (e) { trace('refresh err ' + e); }
    await sleep(1500);
    try { if (ev.instance && ev.instance.show) ev.instance.show(); } catch (e) {}
    await sleep(900);
    var slider = document.getElementById('aliyunCaptcha-sliding-slider');
    if (!isVisible(slider)) {
      try { document.getElementById('allin-claim-captcha-btn').click(); } catch (e) {}
      await sleep(1500);
    }
  }

  async function waitFor(predicate, timeoutMs) {
    var deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      if (predicate()) return true;
      await sleep(120);
    }
    return predicate();
  }

  function sliderGeometry() {
    var slider = document.getElementById('aliyunCaptcha-sliding-slider');
    if (!isVisible(slider)) return null;
    var wrapper = document.getElementById('aliyunCaptcha-sliding-wrapper') ||
                  document.getElementById('aliyunCaptcha-sliding-text-box');
    if (!wrapper) return null;
    var r = slider.getBoundingClientRect();
    var w = wrapper.getBoundingClientRect();
    if (!(w.width > r.width * 2)) return null;
    return { sx: r.x + r.width / 2, sy: r.y + r.height / 2, ex: w.x + w.width - r.width / 2 };
  }

  async function doDragRound(ev, geo) {
    ev.handledSuccess = ev.successSeq;
    ev.handledFail = ev.failSeq;
    st.stage = 'dragging';
    var id = ++st.dragSeq;
    st.drag = { id: id, sx: geo.sx, sy: geo.sy, ex: geo.ex, ey: geo.sy, dpr: window.devicePixelRatio || 1 };
    report();
    var acked = await waitFor(function () { return st.dragAck === id; }, 20000);
    st.drag = null;
    st.stage = 'verify';
    report();
    trace('drag ack ' + acked + ' ok=' + st.dragOk);
    var got = await waitFor(function () {
      return ev.successSeq > ev.handledSuccess || ev.failSeq > ev.handledFail;
    }, 12000);
    return got;
  }

  async function resultFromClaimResponse(response) {
    var payload = response.payload || {};
    var data = payload.data || {};
    var code = payloadCode(payload);
    var biz = String(payload.biz_code || '');
    if (code === 1000204 || biz === 'POINTS_DAILY_CLAIM_ALREADY_CLAIMED') {
      return { outcome: 'done', message: 'alreadyClaimed' };
    }
    if (response.status === 200 && code === 0) {
      if (data.status && data.status !== 'claimed') {
        return { outcome: 'failed', code: code, message: '领取响应 status=' + data.status };
      }
      return {
        outcome: 'claimed',
        businessDate: data.business_date,
        grantedPoints: data.granted_points,
        availablePoints: data.available_points,
        message: '官方每日积分领取成功'
      };
    }
    return null;
  }

  async function run(token) {
    try {
      st.stage = 'precheck';
      report();
      await dismissNotices();
      if (hasBlockingTerms()) {
        finish({ outcome: 'captcha', manualAction: 'terms', message: '小浣熊要求先处理附加服务条款；请在官方网页中自行阅读并同意后再签到。' });
        return;
      }
      var pre = await get(SETTING_PATH, token).catch(function () { return null; });
      var daily = pre && pre.payload && pre.payload.data && pre.payload.data.daily_point_claim;
      if (daily && daily.enabled === true && daily.status === 'claimed') {
        finish({ outcome: 'done', message: 'alreadyClaimed' });
        return;
      }

      st.stage = 'prepare';
      report();
      var prep = await post(PREPARE_PATH, {}, token);
      var prepCode = payloadCode(prep.payload);
      if (prepCode === 1000204 || String(prep.payload && prep.payload.biz_code) === 'POINTS_DAILY_CLAIM_ALREADY_CLAIMED') {
        finish({ outcome: 'done', message: 'alreadyClaimed' });
        return;
      }
      var prepData = prep.payload && prep.payload.data;
      if (prep.status !== 200 || prepCode !== 0 || !prepData || !prepData.claim_token) {
        finish({ outcome: 'failed', code: prepCode, message: payloadMessage(prep.payload, 'HTTP ' + prep.status) });
        return;
      }
      var claimToken = prepData.claim_token;

      st.stage = 'sdk';
      report();
      await loadSdk();
      var ev = {
        ready: false, instance: null, errorSeq: 0, error: '',
        successSeq: 0, successParam: null, failSeq: 0, failCode: ''
      };
      await initCaptchaOnce(ev);
      var ready = await waitFor(function () { return ev.ready || ev.errorSeq > 0; }, 20000);
      if (!ev.ready) {
        finish({ outcome: 'failed', code: 'CAPTCHA_SDK_ERROR', message: ev.error || '验证码 SDK 初始化超时' });
        return;
      }

      await refreshChallenge(ev);
      var deadline = Date.now() + 100000;
      var attempts = 0;
      var lastNote = '滑块未出现';
      while (Date.now() < deadline && attempts < 5) {
        if (ev.successParam) {
          var param = ev.successParam;
          ev.successParam = null;
          st.stage = 'claim';
          report();
          var response = await post(CLAIM_PATH, { claim_token: claimToken, captcha_param: param }, token);
          var code = payloadCode(response.payload);
          trace('claim resp ' + response.status + ' code=' + code);
          var parsed = await resultFromClaimResponse(response);
          if (parsed) { finish(parsed); return; }
          if (EXPIRED_CODES[code]) {
            var again = await post(PREPARE_PATH, {}, token);
            var againData = again.payload && again.payload.data;
            if (againData && againData.claim_token) claimToken = againData.claim_token;
          } else if (code === 1000201) {
            lastNote = '滑块令牌被拒（1000201）';
            attempts += 1;
            await refreshChallenge(ev);
            continue;
          } else {
            finish({ outcome: 'failed', code: code, message: payloadMessage(response.payload, 'HTTP ' + response.status) });
            return;
          }
        }
        if (ev.failCode) {
          var fcode = ev.failCode;
          ev.failCode = '';
          lastNote = '滑块校验未过（' + fcode + '）';
          attempts += 1;
          if (attempts >= 5) break;
          await refreshChallenge(ev);
          continue;
        }
        var geo = sliderGeometry();
        if (!geo) {
          await sleep(300);
          if (Date.now() > deadline - 20000) break;
          // 弹窗可能被关闭，重新唤起
          var popup = document.getElementById('aliyunCaptcha-window-popup');
          if (!isVisible(popup)) await refreshChallenge(ev);
          continue;
        }
        var got = await doDragRound(ev, geo);
        if (!got) lastNote = '拖动后未收到验证码回调';
      }
      finish({ outcome: 'failed', code: 'CAPTCHA_TIMEOUT', message: '自动滑块未完成：' + lastNote + '（重试 ' + attempts + ' 次）' });
    } catch (error) {
      finish({
        outcome: 'failed', code: 'CLAIM_EXCEPTION',
        message: String((error && error.message) || error).slice(0, 200)
      });
    }
  }

  window.__allinStartClaim = function (token) { run(token); };
  window.__allinClaimDragAck = function (id, ok) {
    st.dragOk = !!ok;
    st.dragAck = id;
  };
})();
