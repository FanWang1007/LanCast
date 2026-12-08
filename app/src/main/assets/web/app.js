'use strict';

/* LanCast 电脑端控制台
 * 职责：配对 → 捕获当前标签页 → WebRTC 推流 → 呈现控制。
 * 注意：getDisplayMedia 只在安全上下文可用，必须用 https:// 访问本页。
 */

const $ = (id) => document.getElementById(id);

const els = {
  dev: $('dev'), dot: $('dot'),
  pairPanel: $('pairPanel'), pin: $('pin'), btnPair: $('btnPair'), pairErr: $('pairErr'),
  castPanel: $('castPanel'), connState: $('connState'), quality: $('quality'),
  btnStart: $('btnStart'), btnStop: $('btnStop'),
  btnMute: $('btnMute'), vol: $('vol'), volVal: $('volVal'),
  preview: $('preview'), stats: $('stats'), castErr: $('castErr')
};

const QUALITY = {
  /*
   * 分辨率与帧率是"设定值"，不接受任何形式的自适应削减；码率只是给编码器的上限。
   *
   * 上一版把上限压到 5/9/3 Mbps，本意是"别把空口顶满"，结果是反向的：
   * Chrome 的 QualityScaler 会盯着编码后的画质，一旦目标码率不足以在该分辨率下
   * 编出合格画面，它就判定"需要降分辨率"——于是 1080p 被降到 720p/540p；
   * 每次降档都要重发 SPS/PPS + 强制关键帧，接收端 MediaCodec 得重新配置解码器，
   * 那一两百毫秒就是肉眼看到的"顿一下"；降档后码率富余又升回去，再顿一次。
   * 分辨率掉了一档、卡顿反而变多，就是这么来的（帧率是被这套来回震荡拖下去的，
   * 不是被显式降帧）。
   *
   * 正确做法：上限给足，让编码器在目标分辨率下有充足余量，永远不会触发降档；
   * 真实发送速率由带宽估计（BWE）自己收敛，不会因此把链路打爆。
   */
  '1080p30': { w: 1920, h: 1080, fps: 30, bitrate: 10000000 },
  '1080p60': { w: 1920, h: 1080, fps: 60, bitrate: 16000000 },
  '720p30': { w: 1280, h: 720, fps: 30, bitrate: 5000000 }
};

let ws = null;
let pc = null;
let stream = null;
let token = localStorage.getItem('lancast.token') || '';
let muted = false;
let rtt = null;
let pingTimer = null;
let statusTimer = null;
let reconnectTimer = null;
let reconnectDelay = 900;
let negTimer = null;
let offerRetry = null;
let manualClose = false;

/** 这条 WebSocket 是否已经配对成功。注意：有 token 不代表这条连接已配对 */
let pairedNow = false;
let busyRetry = 0;

/** 待发消息。信令不是"随时都能发"：重连的几百毫秒里 ws 不是 OPEN，
 *  以前 send() 会把这些消息直接丢掉，而 offer 只发一次 —— 画面就永远不切。 */
let outbox = [];

/** answer 之前的远端候选。和接收端一样，候选常常比 answer 先到，
 *  此时 addIceCandidate 会抛错，catch 一吞就丢了，ICE 只能靠运气连通。 */
let pendingCand = [];
let remoteDescSet = false;

function show(el, on) { el.classList.toggle('hidden', !on); }
function setText(el, t) { el.textContent = t; }
function err(msg) {
  setText(els.castErr, msg || '');
  // 把浏览器端的报错回传到接收端。以前这里只写页面，人站在投影仪前面根本看不到，
  // 只能靠口头转述一句没头没尾的话。现在同样的文字会出现在投影仪屏幕上。
  if (msg) send({ c: 'client_error', msg: String(msg).slice(0, 220) });
}

/** 拖动音量期间为 true，避免设备回显把用户正在拖的滑块抢回去 */
let volDragging = false;
let volDragTimer = null;

/**
 * 用设备音量同步滑块。方向是单向的：设备 → 页面。
 * 页面永远不会在连接/重连/刷新时把自己的默认值推给设备。
 */
function syncVolumeToDevice(v) {
  if (typeof v !== 'number' || v < 0) return;
  if (volDragging) return;
  els.vol.value = String(v);
  setText(els.volVal, String(v));
}
function clearErr() { setText(els.castErr, ''); setText(els.pairErr, ''); }

function send(obj, queue) {
  const s = JSON.stringify(obj);
  if (ws && ws.readyState === WebSocket.OPEN) {
    try { ws.send(s); return true; } catch (e) { /* 落到队列 */ }
  }
  // offer 不排队：它只对当前这个 pc 有意义，等到连接恢复再补发会指向一个已经关掉的会话。
  // 接收端会用 need_offer 主动要一次，那时再按当前 pc 重新发。
  if (queue !== false && outbox.length < 64) outbox.push(s);
  return false;
}

function sendHello() {
  pairedNow = false;
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  try {
    ws.send(JSON.stringify({
      c: 'hello',
      role: 'sender',
      pin: els.pin.value.trim(),
      token: token,
      device: { name: deviceName() }
    }));
  } catch (e) { /* 等下一轮重连 */ }
}

function flushOutbox() {
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  const list = outbox;
  outbox = [];
  for (const s of list) {
    try { ws.send(s); } catch (e) { break; }
  }
}

/** 等信令通道可用。共享画面时浏览器弹窗会卡住十几秒，期间连接可能已经重连过一轮。 */
function waitOpen(timeoutMs) {
  if (ws && ws.readyState === WebSocket.OPEN) return Promise.resolve(true);
  return new Promise((resolve) => {
    const t0 = Date.now();
    const iv = setInterval(() => {
      if (ws && ws.readyState === WebSocket.OPEN) { clearInterval(iv); resolve(true); }
      else if (Date.now() - t0 > timeoutMs) { clearInterval(iv); resolve(false); }
    }, 150);
  });
}

/** 等配对完成。socket 是 OPEN 不代表已经配对，这是两回事。 */
function waitPair(timeoutMs) {
  if (pairedNow) return Promise.resolve(true);
  return new Promise((resolve) => {
    const t0 = Date.now();
    const iv = setInterval(() => {
      if (pairedNow) { clearInterval(iv); resolve(true); }
      else if (Date.now() - t0 > timeoutMs) { clearInterval(iv); resolve(false); }
    }, 150);
  });
}

function deviceName() {
  const ua = navigator.userAgent;
  if (ua.includes('Windows')) return 'Windows 电脑';
  if (ua.includes('Mac')) return 'Mac 电脑';
  if (ua.includes('Linux')) return 'Linux 电脑';
  return '浏览器';
}

/* ---------------- 设备状态 ---------------- */

async function loadStatus() {
  try {
    const r = await fetch('/api/status', { cache: 'no-store' });
    const j = await r.json();
    setText(els.dev, `${j.name} · ${j.ip}:${j.port} · ${j.model}`);
    els.dot.classList.toggle('on', j.state !== 'IDLE');
  } catch (e) { /* 忽略：服务重启瞬间会失败 */ }
}

/* ---------------- 信令 ---------------- */

function connect() {
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
  const scheme = location.protocol === 'https:' ? 'wss://' : 'ws://';
  ws = new WebSocket(scheme + location.host + '/ws');

  ws.onopen = () => {
    reconnectDelay = 900;
    // hello 必须排在最前面：服务端要先配对，后面的 offer 才会被受理
    sendHello();
    flushOutbox();
  };

  ws.onmessage = (ev) => {
    let m;
    try { m = JSON.parse(ev.data); } catch (e) { return; }
    handle(m);
  };

  ws.onclose = () => {
    pairedNow = false;
    setText(els.connState, '连接已断开，正在重连…');
    els.dot.classList.remove('on');
    stopPing();
    if (!manualClose) {
      if (reconnectTimer) clearTimeout(reconnectTimer);
      reconnectTimer = setTimeout(connect, reconnectDelay);
      reconnectDelay = Math.min(reconnectDelay * 1.6, 5000);
    }
  };

  ws.onerror = () => { };
}

function handle(m) {
  switch (m.c) {
    case 'pair_ok':
      token = m.token;
      localStorage.setItem('lancast.token', token);
      pairedNow = true;
      busyRetry = 0;
      show(els.pairPanel, false);
      show(els.castPanel, true);
      setText(els.connState, '已连接 · ' + (m.name || ''));
      els.dot.classList.add('on');
      clearErr();
      // 心跳从"配对成功"就开始，不能等开始投射才发：
      // 服务端有闲置超时，中间挑窗口的十几秒足以把连接掐掉。
      startPing();
      // 音量：只把滑块同步成投影仪当前音量，绝不回推。
      // 原来这里无条件发一次 control volume（值来自写死的滑块默认 70），
      // 于是每次连上、每次重连都把用户用遥控器调好的音量冲掉——
      // 这就是"每次打开软件音量被重置"的全部原因。
      syncVolumeToDevice(m.volume);
      // 配对刚恢复时，如果本地已经有一个待应答的 offer（例如重连前发出的），立刻补发
      resendOfferIfPending();
      break;

    case 'need_offer':
      // 接收端配对后一直没拿到 offer，主动来要。这是"offer 发丢了"的兜底通道。
      // 只有本地确实没有可发的 offer 时才回 no_stream，避免已经连通时误报。
      if (!resendOfferIfPending() && !pc) send({ c: 'no_stream' }, false);
      break;

    case 'unpaired':
      // 收到过一条"这条连接还没配对"的回复：重新握手，配对成功后由上面的
      // resendOfferIfPending 把 offer 补上。
      setText(els.connState, '连接未配对，正在重新配对…');
      sendHello();
      break;

    case 'pair_err':
      token = '';
      pairedNow = false;
      localStorage.removeItem('lancast.token');
      // 投射中被判定配对失效（例如接收端重启过），必须收尾，否则画面停在"connecting"
      if (pc) stopCast();
      show(els.pairPanel, true);
      show(els.castPanel, false);
      setText(els.pairErr, m.msg || '配对失败');
      break;

    case 'busy':
      pairedNow = false;
      setText(els.pairErr, m.msg || '接收端已被占用');
      err(m.msg ? `${m.msg}。若那是你自己上一次的连接，约 10 秒后会自动接管。` : '接收端已被另一台设备占用。');
      scheduleBusyRetry();
      break;

    case 'answer':
      if (!pc) break;
      // 我们补发过 offer 时，接收端会把上次的 answer 再回一遍。已经应用过就忽略，
      // 否则对 stable 状态的 pc 再套一次 answer 会抛 InvalidStateError，误报成"应答无法应用"。
      if (remoteDescSet) break;
      setText(els.connState, '已收到应答，正在建立连接…');
      pc.setRemoteDescription({ type: 'answer', sdp: m.sdp })
        .then(() => {
          remoteDescSet = true;
          flushCandidates();
        })
        .catch((e) => err('接收端应答无法应用：' + e.message));
      break;

    case 'ice':
      if (!pc || !m.cand) break;
      if (!remoteDescSet) { pendingCand.push(m.cand); break; }
      pc.addIceCandidate(m.cand).catch(() => { });
      break;

    case 'ping':
      // 服务端保活，必须回 pong，否则它照样判我们超时
      send({ c: 'pong', t: m.t });
      break;

    case 'pong':
      if (m.t) rtt = Math.max(0, Date.now() - m.t);
      break;

    case 'stats':
      // 接收端自己报的解码 fps / 分辨率。和下面的编码端统计并排摆，
      // 两边数字一比就知道是哪一段掉下来的（编码端 30 → 接收端 22 = 传输/解码）。
      lastReceiverStats = `接收端 ${m.fps} fps · ${m.w}×${m.h}` + (rtt != null ? ` · RTT ${rtt} ms` : '');
      renderSenderStats();
      break;

    case 'stop_ok':
      break;

    case 'control_ack':
      // 音量可能被系统取整（15 级步进），按设备真实值回显，避免滑块和实际音量错位
      syncVolumeToDevice(m.volume);
      break;

    case 'error':
      err(m.msg || '接收端报错');
      // 接收端明确报错时不要把 pc 挂着装死，直接收尾，用户才好重试
      stopCast();
      break;
  }
}

/** 被判定"占用"时别就此卡死：5 秒后自己再试一次。 */
function scheduleBusyRetry() {
  busyRetry++;
  if (busyRetry > 8) {
    err('接收端持续被占用：请在那台设备上停止投屏，或重启投影仪上的接收端。');
    return;
  }
  clearTimeout(reconnectTimer);
  manualClose = true;
  if (ws) { try { ws.close(); } catch (e) { } ws = null; }
  setText(els.connState, `接收端被占用，5 秒后重试（第 ${busyRetry} 次）`);
  setTimeout(() => { manualClose = false; connect(); }, 5000);
}

/** 把当前 pc 上待应答的 offer 重发一次。返回是否真的发出去了。 */
function resendOfferIfPending() {
  if (!pc || !pc.localDescription) return false;
  if (pc.signalingState !== 'have-local-offer') return false;
  const ok = send({ c: 'offer', sdp: pc.localDescription.sdp }, false);
  setText(els.connState, ok
    ? `已补发 offer（${pc.localDescription.sdp.length} 字节），等待应答`
    : '补发 offer 失败：信令未连接');
  return ok;
}

function flushCandidates() {
  const list = pendingCand;
  pendingCand = [];
  if (!pc) return;
  for (const c of list) {
    pc.addIceCandidate(c).catch(() => { });
  }
}

/* ---------------- 捕获与推流 ---------------- */

/**
 * 建 PeerConnection。任何一项可选配置被浏览器拒绝时退回全默认配置，
 * 宁可丢掉 bundle 优化，也不要在这一步整段失败。
 */
function newPeerConnection() {
  try {
    return new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
  } catch (e) {
    err('RTCPeerConnection 拒绝当前配置：' + (e && e.message ? e.message : String(e)) + '，已退回默认配置');
    return new RTCPeerConnection();
  }
}

function preferH264(conn) {
  try {
    if (!window.RTCRtpSender || !RTCRtpSender.getCapabilities) return;
    const order = ['video/H264', 'video/VP8', 'video/VP9', 'video/AV1'];
    const caps = RTCRtpSender.getCapabilities('video');
    if (!caps) return;
    const rank = (c) => {
      const i = order.findIndex(o => c.mimeType.toLowerCase().startsWith(o.toLowerCase()));
      return i < 0 ? 99 : i;
    };
    const sorted = caps.codecs.slice().sort((a, b) => rank(a) - rank(b));
    conn.getTransceivers().forEach(t => {
      if (t.sender && t.sender.track && t.sender.track.kind === 'video') {
        try { t.setCodecPreferences(sorted); } catch (e) { }
      }
    });
  } catch (e) { /* 老浏览器忽略 */ }
}

async function tuneBitrate(bps) {
  if (!pc) return;
  const s = pc.getSenders().find(x => x.track && x.track.kind === 'video');
  if (!s) return;
  const p = s.getParameters();
  if (!p.encodings || p.encodings.length === 0) p.encodings = [{}];

  /*
   * 这里只做两件事：给足码率上限、把适配策略钉死在"保分辨率"。
   *
   * 1) maxBitrate 用 QUALITY 里的值，作为上限而不是目标值。真实速率仍由
   *    BWE 决定，所以提高上限不会把链路打满，只会消除"码率不够 → 降分辨率"。
   * 2) 不设 minBitrate。minBitrate 是编码器码率下限，设成 max*0.7 等于禁止
   *    编码器在链路抖一下时降码率，只能把帧堆在发送缓冲里，堆满再丢——
   *    这是钟摆式卡顿的经典成因，删掉是对的，保留删除。
   * 3) degradationPreference 必须显式给 'maintain-resolution'。
   *    上一版改成 'balanced' 是这次分辨率、帧率一起下滑的直接原因：
   *    'balanced' 允许 Chrome 用"降分辨率换流畅"，而一旦开始降档，
   *    每次档位变化都要关键帧 + 接收端重配解码器，表现比降档前更卡。
   *    这里要的是"设定 1080p 就一直是 1080p"，所以钉死保分辨率。
   */
  p.encodings[0].maxBitrate = bps;
  delete p.encodings[0].minBitrate;
  p.degradationPreference = 'maintain-resolution';

  try { await s.setParameters(p); } catch (e) { /* 不支持就保持默认 */ }
}

/* ---------------- 编码端诊断 ----------------
 * 上一轮之所以会"为了修卡顿反而把画质和帧率修坏"，是因为手上只有一个
 * "卡顿 N 次"的二手数字，看不到编码器到底被什么限制。Chrome 的
 * outbound-rtp.qualityLimitationReason 直接给出答案：
 *   none      → 没受限，卡顿在接收端（解码/渲染/显示）
 *   bandwidth → 带宽估计不够，编码器在压码率/帧率（要查空口，不是查画质参数）
 *   cpu       → 电脑编码器 CPU 打满（降分辨率救不了，只能降负载）
 * 把它和编码 fps、目标码率、可用上行带宽一起摆在页面上，下次不用再猜。
 */

const diagState = { encFps: -1, encW: 0, encH: 0, lim: '-', target: -1, avail: -1, loss: -1 };
let lastReceiverStats = '接收端统计未就绪';
let statTimer = null;

function renderSenderStats() {
  const enc = diagState.lim === '-' ? '编码端统计未就绪' : [
    '编码 ' + (diagState.encFps >= 0 ? diagState.encFps + ' fps' : '—'),
    diagState.encW ? diagState.encW + '×' + diagState.encH : '—',
    '限制 ' + diagState.lim,
    '目标 ' + (diagState.target >= 0 ? Math.round(diagState.target / 1000) + ' kbps' : '—'),
    '可用 ' + (diagState.avail >= 0 ? Math.round(diagState.avail / 1000) + ' kbps' : '—')
  ].join(' · ') + (diagState.loss > 0 ? ' · 对端丢包 ' + diagState.loss : '');
  setText(els.stats, lastReceiverStats + '\n' + enc);
}

async function sampleSenderStats() {
  if (!pc) return;
  let rep;
  try { rep = await pc.getStats(); } catch (e) { return; }
  let out = null, rin = null, pair = null;
  rep.forEach((s) => {
    const kind = s.kind || s.mediaType;
    // 兼容两种命名：老版 Chrome 用 mediaType，新版用 kind
    if (s.type === 'outbound-rtp' && kind === 'video') out = s;
    else if (s.type === 'remote-inbound-rtp' && kind === 'video') rin = s;
    else if (s.type === 'candidate-pair' && s.state === 'succeeded' && s.nominated !== false) pair = s;
  });
  if (out) {
    diagState.encFps = typeof out.framesPerSecond === 'number' ? Math.round(out.framesPerSecond) : -1;
    diagState.encW = out.frameWidth || 0;
    diagState.encH = out.frameHeight || 0;
    diagState.lim = out.qualityLimitationReason || 'none';
    diagState.target = typeof out.targetBitrate === 'number' ? out.targetBitrate : -1;
  }
  if (pair && typeof pair.availableOutgoingBitrate === 'number') {
    diagState.avail = pair.availableOutgoingBitrate;
  }
  if (rin && typeof rin.packetsLost === 'number') diagState.loss = rin.packetsLost;
  renderSenderStats();
}

function startStatSample() {
  stopStatSample();
  statTimer = setInterval(sampleSenderStats, 2000);
  sampleSenderStats();
}

function stopStatSample() {
  if (statTimer) clearInterval(statTimer);
  statTimer = null;
  diagState.encFps = -1; diagState.encW = 0; diagState.encH = 0;
  diagState.lim = '-'; diagState.target = -1; diagState.avail = -1; diagState.loss = -1;
  lastReceiverStats = '接收端统计未就绪';
}

async function startCast() {
  clearErr();

  if (!window.isSecureContext) {
    err('当前不是安全上下文：请用 https:// 打开本页，否则浏览器会禁用画面捕获。');
    return;
  }
  if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
    err('此浏览器不支持画面捕获，请使用 Chrome 或 Edge。');
    return;
  }
  if (pc) {
    err('已经在投射中，请先停止。');
    return;
  }

  const q = QUALITY[els.quality.value] || QUALITY['1080p30'];

  let s;
  try {
    s = await navigator.mediaDevices.getDisplayMedia({
      video: {
        width: { ideal: q.w, max: q.w },
        height: { ideal: q.h, max: q.h },
        frameRate: { ideal: q.fps, max: q.fps },
        displaySurface: 'browser'
      },
      // 只写 audio: true。给 getDisplayMedia 传 echoCancellation/channelCount 这类
      // 约束在部分 Chrome 版本会直接抛 OverconstrainedError，标签页共享本来也不吃这些参数。
      audio: true,
      preferCurrentTab: false,
      // 本控制页不参与选择，避免用户把控制台投到幕布上
      selfBrowserSurface: 'exclude',
      surfaceSwitching: 'exclude'
    });
  } catch (e) {
    err('未获得共享权限：' + e.message);
    return;
  }

  // 关键修复点：用户在这个弹窗里挑窗口可能要十几秒，期间信令连接可能已经断开重连。
  // 以前这里直接往下走，offer 发在一条非 OPEN 的连接上被静默丢弃，于是配对成功、
  // 电脑端也建了 pc，但接收端从来没收到 offer，屏幕永远停在配对页。
  if (!(await waitOpen(6000))) {
    s.getTracks().forEach(t => t.stop());
    err('信令通道不可用：自动重连 6 秒仍未成功。请刷新页面重新配对。');
    return;
  }

  // 有 token 不等于"这条连接已经配对"。之前页面一加载就显示投射面板，
  // 于是用户可能在一条还没配对的连接上开始共享，offer 被服务端按未配对丢弃。
  if (!pairedNow) {
    sendHello();
    if (!(await waitPair(4000))) {
      s.getTracks().forEach(t => t.stop());
      err('信令已连上但没有完成配对：请看投影仪显示的配对码，或点“连接”重新配对。');
      return;
    }
  }

  // 从这里开始任何一步抛异常都必须写在屏幕上。以前 addTrack / new RTCPeerConnection
  // 在 try 之外，一抛就变成未处理的 Promise 拒绝，页面毫无反应，只有投影仪停在配对页。
  try {
    stream = s;
    const vt = stream.getVideoTracks()[0];
    if (vt) {
      // 上一版在这里写 'motion'，是这次帧率下滑的第二个原因：
      // 'motion' 会让屏幕采集走"摄像头/视频"那条路径，丢掉屏幕内容编码器
      // （相同画面帧可以判重跳过、静态区域少花码率）的优化，1080p 每一帧都要
      // 完整编码，编码器 CPU 一忙就掉帧，同时把码率需求抬高，进一步触发降档。
      // 投的是电脑屏幕，就该用屏幕内容的 hint。'detail' 保清晰度，分辨率/帧率
      // 由上面的 degradationPreference + 码率上限决定，不会被 hint 反噬。
      vt.contentHint = 'detail';
      vt.onended = stopCast;
    }
    if (stream.getAudioTracks().length === 0) {
      err('提示：没有捕获到音频。重新投射时请在弹窗中勾选“分享标签页音频”。');
    }

    els.preview.srcObject = stream;
    els.preview.play().catch(() => { });

    remoteDescSet = false;
    pendingCand = [];

    // RTCBundlePolicy 只有 balanced / max-compat / max-bundle 三个合法值。
    // 之前写成 'maxbundle'（少一个连字符），构造器直接抛 TypeError：
    //   Failed to read the 'bundlePolicy' property ... not a valid enum value
    // 结果就是 offer 一行都生不出来，投影仪永远停在配对页。
    pc = newPeerConnection();
    pc.onicecandidate = (e) => {
      if (e.candidate) send({ c: 'ice', cand: e.candidate.toJSON() });
    };
    pc.oniceconnectionstatechange = () => {
      if (!pc) return;
      setText(els.connState, 'ICE：' + pc.iceConnectionState);
    };
    pc.onconnectionstatechange = () => {
      if (!pc) return;
      setText(els.connState, '连接状态：' + pc.connectionState);
      if (pc.connectionState === 'failed') {
        err('连接失败：请确认电脑与投影仪在同一 WiFi，且路由器未开启 AP 隔离。');
        stopCast();
      }
    };

    stream.getTracks().forEach(t => pc.addTrack(t, stream));
    preferH264(pc);

    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
  } catch (e) {
    err('建立连接失败：' + (e && e.message ? e.message : String(e)));
    stopCast();
    return;
  }

  const sdp = pc.localDescription ? pc.localDescription.sdp : '';
  const sent = sdp ? send({ c: 'offer', sdp: sdp }, false) : false;
  setText(els.connState, sent
    ? `已发送 offer（${sdp.length} 字节），等待应答`
    : 'offer 没能发出：信令不在可用状态');
  if (!sent) {
    err('offer 没有发出去，接收端不会切换画面。等信令自动重连后会补发（接收端也会主动来要）。');
  }

  await tuneBitrate(q.bitrate);
  startStatSample();

  // 应答冗余：2.5 秒还没等到 answer 就补发一次 offer。
  // 接收端会识别出这是同一份 offer，直接把上次的 answer 再回一遍，不会重复协商。
  clearTimeout(offerRetry);
  offerRetry = setTimeout(() => {
    if (!pc || remoteDescSet) return;
    if (pc.signalingState === 'have-local-offer') resendOfferIfPending();
  }, 2500);

  // 协商看门狗：8 秒还没连上就把真实状态写出来，而不是让用户对着一个
  // 永远显示"connecting"的界面猜。
  clearTimeout(negTimer);
  negTimer = setTimeout(() => {
    if (!pc) return;
    if (pc.connectionState !== 'connected') {
      err('协商未完成（PC ' + pc.connectionState + ' / ICE ' + pc.iceConnectionState +
        '）。接收端此时的阶段请打开 ' + location.origin + '/api/diag 或看投影仪屏幕。');
    }
  }, 8000);

  show(els.btnStart, false);
  show(els.btnStop, true);
}

function stopCast() {
  if (!stream && !pc) return;   // 防止 track.onended 回调重复进入
  clearTimeout(negTimer);
  clearTimeout(offerRetry);
  stopStatSample();
  if (stream) {
    stream.getTracks().forEach(t => { t.onended = null; t.stop(); });
    stream = null;
  }
  if (pc) {
    try { pc.close(); } catch (e) { }
    pc = null;
  }
  remoteDescSet = false;
  pendingCand = [];
  els.preview.srcObject = null;
  // 只结束媒体会话，保留配对与信令连接。以前这里发 bye，服务端会把整条
  // WebSocket 关掉，电脑端只能重连重配，offer 经常发在重连空档里被丢。
  send({ c: 'stop_cast' });
  show(els.btnStart, true);
  show(els.btnStop, false);
  setText(els.connState, '未投射');
  setText(els.stats, '—');
  rtt = null;
}

function startPing() {
  stopPing();
  // 3 秒一次：服务端 socket 读超时是 30 秒，留出 10 个周期的余量。
  // 原来 5 秒一次，和服务端旧的 5 秒读超时正好顶在边界上，抖一下就被判超时踢下线。
  pingTimer = setInterval(() => send({ c: 'ping', t: Date.now() }), 3000);
}

function stopPing() {
  if (pingTimer) clearInterval(pingTimer);
  pingTimer = null;
}

/* ---------------- 交互绑定 ---------------- */

els.btnPair.addEventListener('click', () => {
  clearErr();
  token = '';
  pairedNow = false;
  localStorage.removeItem('lancast.token');
  manualClose = true;
  if (reconnectTimer) clearTimeout(reconnectTimer);
  outbox = [];
  if (ws) { try { ws.close(); } catch (e) { } ws = null; }
  setTimeout(() => { manualClose = false; connect(); }, 120);
});

els.pin.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') els.btnPair.click();
});

els.btnStart.addEventListener('click', startCast);
els.btnStop.addEventListener('click', stopCast);

els.vol.addEventListener('input', () => {
  setText(els.volVal, els.vol.value);
  // 拖动期间不要被 control_ack 回显抢回去（设备音量是分级步进，回显值会和滑块差一点）
  volDragging = true;
  clearTimeout(volDragTimer);
  volDragTimer = setTimeout(() => { volDragging = false; }, 600);
  send({ c: 'control', action: 'volume', v: Number(els.vol.value) });
});

els.btnMute.addEventListener('click', () => {
  muted = !muted;
  send({ c: 'control', action: 'mute', on: muted });
  setText(els.btnMute, muted ? '取消静音' : '静音');
});

/* ---------------- 启动 ---------------- */

loadStatus();
statusTimer = setInterval(loadStatus, 5000);

if (token) {
  show(els.pairPanel, false);
  show(els.castPanel, true);
}
connect();
