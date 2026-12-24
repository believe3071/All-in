/*
 * 小浣熊每日积分自动领取（WebView 页面内脚本）。
 * 移植自 kupakupar/kupa-raccoon-plugin 的 claim-worker.mjs（MIT）：
 *   官方页面 prepare -> 阿里云验证码 2.0 无痕/滑块 -> captchaVerifyCallback 内立即 daily-claim。
 * 页面通过 window.AllInClaim.state(json) 把状态回传宿主；滑块拖动由宿主用真实触摸事件完成，
 * 完成后回调 window.__allinClaimDragAck(id, ok)。
 */
(function () {
  'use strict';
  if (window.__allinClaimScript) return;
  window.__allinClaimScript = true;

  var CLAIM_PATH = '/api/web/points/v2/daily-claim';
  var PREPARE_PATH = '/api/web/points/v2/daily-claim/prepare';
  var SDK_URL = 'https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js';
  var SCENE_ID = '1pkmy0x3';
  var EXPIRED_CODES = { 1000203: true, 1000207: true };

  var st = {
    stage: 'boot', outcome: null, result: null,
    drag: null, dragSeq: 0, dragAck: 0, code: null, message: ''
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

  function post(path, body, token) {
    var request = fetch(path, {
      method: 'POST',
      credentials: 'include',
      headers: {
        Accept: 'application/json',
        Authorization: 'Bearer ' + token,
        'Content-Type': 'application/json',
        'X-Raccoon-Language': 'zh'
      },
      body: JSON.stringify(body || {})
    }).then(function (response) {
      return response.text().then(function (text) {
        var payload;
        try { payload = JSON.parse(text); } catch (e) { payload = { message: String(text).slice(0, 300) }; }
        return { status: response.status, payload: payload };
      });
    });
    return withTimeout(request, 25000, '每日积分请求');
  }

  function payloadCode(payload) {
    var n = Number(payload && payload.code);
    return isNaN(n) ? null : n;
  }

  function payloadMessage(payload, fallback) {
    if (!payload) return fallback || '请求失败';
    var text = payload.details || payload.message || fallback || '请求失败';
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

  function resultFromClaim(response) {
    var payload = response.payload || {};
    var data = payload.data || {};
    var code = payloadCode(payload);
    if (response.status === 200 && code === 0 && data.status === 'claimed') {
      return {
        outcome: 'claimed',
        businessDate: data.business_date,
        grantedPoints: data.granted_points,
        availablePoints: data.available_points,
        message: '官方每日积分领取成功'
      };
    }
    if (code === 1000204) return { outcome: 'done', message: 'alreadyClaimed' };
    return { outcome: 'failed', code: code, message: payloadMessage(payload, 'HTTP ' + response.status) };
  }

  function createCaptchaElements() {
    try { window.__raccoonCaptchaInstance && window.__raccoonCaptchaInstance.destroyCaptcha && window.__raccoonCaptchaInstance.destroyCaptcha(); } catch (e) {}
    var stale = document.querySelectorAll('#aliyunCaptcha-window-popup, #aliyunCaptcha-mask, #allin-claim-captcha');
    for (var i = 0; i < stale.length; i++) { try { stale[i].remove(); } catch (e) {} }
    var host = document.createElement('div');
    host.id = 'allin-claim-captcha';
    var button = document.createElement('button');
    button.id = 'allin-claim-captcha-btn';
    button.type = 'button';
    button.textContent = '安全验证';
    button.style.cssText = 'position:fixed;left:12px;top:12px;z-index:2147483000;padding:6px 12px;font-size:14px';
    host.appendChild(button);
    document.body.appendChild(host);
    return button;
  }

  async function initializeCaptcha(token, claimToken, ev) {
    createCaptchaElements();
    window.AliyunCaptchaConfig = { region: 'cn', prefix: 'hk1r5l' };
    await window.initAliyunCaptcha({
      SceneId: SCENE_ID,
      mode: 'popup',
      element: '#allin-claim-captcha',
      button: '#allin-claim-captcha-btn',
      language: 'cn',
      slideStyle: { width: 320, height: 40 },
      rem: Math.min(1, (window.innerWidth - 32) / 320),
      getInstance: function (value) {
        ev.instance = value;
        ev.ready = !!value;
        if (value && ev.retryPending) {
          ev.retryPending = false;
          if (ev.retryTimer) { clearTimeout(ev.retryTimer); ev.retryTimer = 0; }
          ev.ignoreVerifyFailedClose = true;
        }
        trace('instance ' + (value ? 'ready' : 'null'));
      },
      captchaVerifyCallback: async function (param) {
        ev.respSeq += 1;
        var seq = ev.respSeq;
        try {
          var response = await post(CLAIM_PATH, { claim_token: claimToken, captcha_param: param }, token);
          var code = payloadCode(response.payload);
          ev.lastResp = { seq: seq, status: response.status, payload: response.payload };
          trace('claim resp ' + response.status + ' code=' + code);
          if (code === 1000201 && ev.sliderPending) {
            ev.sliderPending = false;
            ev.retryPending = true;
            ev.retryTimer = setTimeout(function () {
              ev.retryTimer = 0;
              if (ev.retryPending) {
                try { ev.instance && ev.instance.reInitCaptcha && ev.instance.reInitCaptcha(); } catch (e) {}
              }
            }, 500);
          }
          return { captchaResult: code === 0 || code === 1000206, bizResult: code === 0 };
        } catch (error) {
          ev.lastResp = { seq: seq, status: 0, payload: { code: 'REQUEST_ERROR', message: String((error && error.message) || error) } };
          trace('claim request error ' + ((error && error.message) || error));
          return { captchaResult: false, bizResult: false };
        }
      },
      onBizResultCallback: function (value) {
        ev.businessSeq += 1;
        ev.businessResult = value === true;
      },
      onError: function (value) {
        ev.errorSeq += 1;
        ev.error = String((value && value.message) || value || 'Captcha SDK error').slice(0, 200);
        trace('sdk error ' + ev.error);
      },
      onClose: function (value) {
        if (value === 'verifyFailed' && (ev.retryPending || ev.ignoreVerifyFailedClose)) {
          ev.ignoreVerifyFailedClose = false;
          return;
        }
        ev.closeSeq += 1;
        ev.closeReason = String(value || 'userDismiss').slice(0, 80);
        trace('sdk close ' + ev.closeReason);
      }
    });
    trace('initAliyunCaptcha returned');
  }

  async function waitFor(predicate, timeoutMs) {
    var deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      if (predicate()) return true;
      await sleep(100);
    }
    return predicate();
  }

  async function clickMainButton() {
    var button = document.getElementById('allin-claim-captcha-btn');
    if (!button) return false;
    try { button.click(); return true; } catch (e) { return false; }
  }

  async function dragSliderOnce(slider, track, ev) {
    await sleep(350 + Math.floor(Math.random() * 250));
    var sliderBox = slider.getBoundingClientRect();
    var trackBox = track.getBoundingClientRect();
    if (!sliderBox || !trackBox) return 'timeout';
    var sx = sliderBox.x + sliderBox.width / 2;
    var sy = sliderBox.y + sliderBox.height / 2;
    var ex = trackBox.x + trackBox.width + 8;
    var id = ++st.dragSeq;
    st.stage = 'dragging';
    st.drag = { id: id, sx: sx, sy: sy, ex: ex, ey: sy, dpr: window.devicePixelRatio || 1 };
    report();
    var acked = await waitFor(function () { return st.dragAck === id; }, 9000);
    st.drag = null;
    st.stage = 'waiting';
    report();
    if (!acked) return 'timeout';
    var deadline = Date.now() + 14000;
    while (Date.now() < deadline) {
      if (ev.respSeq > ev.handledResp && ev.lastResp && ev.lastResp.seq === ev.respSeq) return 'resp';
      if (isVisible(document.getElementById('aliyunCaptcha-sliding-refresh'))) return 'rejected';
      if (ev.closeSeq > 0) return 'rejected';
      await sleep(120);
    }
    return 'timeout';
  }

  async function runPrepared(token, claimToken) {
    var ev = {
      respSeq: 0, lastResp: null, handledResp: 0, ready: false, instance: null,
      retryPending: false, retryTimer: 0, sliderPending: false, ignoreVerifyFailedClose: false,
      closeSeq: 0, closeReason: '', errorSeq: 0, error: '', businessSeq: 0, businessResult: undefined
    };
    st.stage = 'captcha-init';
    report();
    await initializeCaptcha(token, claimToken, ev);
    var ready = await waitFor(function () { return ev.ready === true || ev.errorSeq > 0; }, 15000);
    if (!ev.ready) throw new Error(ev.error || '验证码 SDK 未就绪');
    await sleep(2000 + Math.floor(Math.random() * 500));
    st.stage = 'click';
    report();
    await clickMainButton();

    var deadline = Date.now() + 25000;
    var challengeRejections = 0;
    var dragRounds = 0;
    var lastSliderSig = '';
    while (Date.now() < deadline) {
      if (ev.respSeq > ev.handledResp) {
        var response = ev.lastResp;
        if (!response || response.seq !== ev.respSeq) { await sleep(60); continue; }
        ev.handledResp = ev.respSeq;
        lastSliderSig = '';
        var code = payloadCode(response.payload);
        if (code === 0 || code === 1000204) {
          var result = resultFromClaim(response);
          if (result.outcome === 'claimed' || result.outcome === 'done') return result;
          return { outcome: 'failed', code: code, message: result.message };
        }
        if (code === 1000201) {
          challengeRejections += 1;
          if (challengeRejections > 2) {
            return { outcome: 'failed', code: 1000201, message: payloadMessage(response.payload, '阿里云验证码未通过') };
          }
          ev.sliderPending = false;
          await sleep(650);
          await waitFor(function () { return ev.ready === true && ev.retryPending !== true; }, 12000);
          await clickMainButton();
          deadline = Date.now() + 25000;
          continue;
        }
        return { outcome: 'failed', code: code, message: payloadMessage(response.payload, 'HTTP ' + response.status) };
      }

      var slider = document.getElementById('aliyunCaptcha-sliding-slider');
      var track = document.getElementById('aliyunCaptcha-sliding-text-box');
      if (isVisible(slider) && track) {
        var sliderBox = slider.getBoundingClientRect();
        var sig = Math.round(sliderBox.x) + ':' + Math.round(sliderBox.y) + ':' + Math.round(sliderBox.width);
        if (sig !== lastSliderSig) {
          lastSliderSig = sig;
          dragRounds += 1;
          ev.sliderPending = true;
          var dragResult = await dragSliderOnce(slider, track, ev);
          if (dragResult === 'rejected') {
            if (dragRounds >= 3) {
              return { outcome: 'failed', code: 'CAPTCHA_CLIENT_REJECTED', message: '阿里云验证码未接受滑块验证' };
            }
            var refresh = document.getElementById('aliyunCaptcha-sliding-refresh');
            if (isVisible(refresh)) { try { refresh.click(); } catch (e) {} }
            await sleep(800);
            lastSliderSig = '';
            deadline = Date.now() + 25000;
          } else if (dragResult === 'timeout') {
            if (dragRounds >= 3) {
              return { outcome: 'failed', code: 'CAPTCHA_SLIDER_TIMEOUT', message: '滑块验证等待超时' };
            }
          }
          continue;
        }
      }

      if (ev.closeSeq > 0 && ev.closeReason === 'verifyFailed' && dragRounds > 0) {
        ev.closeSeq = 0;
        if (dragRounds >= 3) {
          return { outcome: 'failed', code: 'CAPTCHA_CLIENT_REJECTED', message: '阿里云验证码未接受滑块验证' };
        }
        var refreshButton = document.getElementById('aliyunCaptcha-sliding-refresh');
        if (isVisible(refreshButton)) { try { refreshButton.click(); } catch (e) {} }
        await sleep(800);
        lastSliderSig = '';
        deadline = Date.now() + 25000;
        continue;
      }
      await sleep(120);
    }
    return { outcome: 'failed', code: 'CAPTCHA_TIMEOUT', message: '验证码等待超时' };
  }

  async function prepare(token) {
    return await post(PREPARE_PATH, {}, token);
  }

  async function run(token) {
    try {
      st.stage = 'page';
      report();
      await dismissNotices();
      if (hasBlockingTerms()) {
        finish({
          outcome: 'captcha', manualAction: 'terms',
          message: '小浣熊要求先处理附加服务条款；请在官方网页中自行阅读并同意后再签到。'
        });
        return;
      }

      st.stage = 'prepare';
      report();
      var prep = await prepare(token);
      var prepCode = payloadCode(prep.payload);
      if (prepCode === 1000204) { finish({ outcome: 'done', message: 'alreadyClaimed' }); return; }
      var prepData = prep.payload && prep.payload.data;
      if (prep.status !== 200 || prepCode !== 0 || !prepData || !prepData.claim_token) {
        finish({ outcome: 'failed', code: prepCode, message: payloadMessage(prep.payload, 'HTTP ' + prep.status) });
        return;
      }
      var claimToken = prepData.claim_token;

      st.stage = 'sdk';
      report();
      window.AliyunCaptchaConfig = { region: 'cn', prefix: 'hk1r5l' };
      await loadSdk();

      for (var round = 0; round < 2; round++) {
        var outcome = await runPrepared(token, claimToken);
        if (outcome && EXPIRED_CODES[Number(outcome.code)]) {
          var again = await prepare(token);
          var againCode = payloadCode(again.payload);
          if (againCode === 1000204) { finish({ outcome: 'done', message: 'alreadyClaimed' }); return; }
          var againData = again.payload && again.payload.data;
          if (again.status !== 200 || againCode !== 0 || !againData || !againData.claim_token) {
            finish({ outcome: 'failed', code: againCode, message: payloadMessage(again.payload, 'HTTP ' + again.status) });
            return;
          }
          claimToken = againData.claim_token;
          continue;
        }
        finish(outcome || { outcome: 'failed', message: '领取状态机未返回结果' });
        return;
      }
      finish({ outcome: 'failed', message: '领取状态机未返回结果' });
    } catch (error) {
      var code = error && error.code;
      finish({
        outcome: 'failed', code: typeof code === 'number' ? code : null,
        message: String((error && error.message) || error).slice(0, 200)
      });
    }
  }

  window.__allinStartClaim = function (token) { run(token); };
  window.__allinClaimDragAck = function (id, ok) {
    if (ok) st.dragAck = id;
    report();
  };
})();
