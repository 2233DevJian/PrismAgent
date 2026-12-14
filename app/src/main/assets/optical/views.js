// Visual templates adapted from PrismUI-OpticalConcept.html.
const DEPTH_LEVELS = [
  { id: 'Auto',   short: '自动',  label: '自动',   barH: 5,  color: '#84989c', glow: 'rgba(132, 152, 156, .24)', hsl: [-4.2, 9, 60],   isAuto: true },
  { id: 'Low',    short: 'Low',   label: 'Low',    barH: 6,  color: '#e53844', glow: 'rgba(229, 56, 68, .26)',   hsl: [-4.2, 77, 56] },
  { id: 'Medium', short: 'Med',   label: 'Medium', barH: 8,  color: '#eb7320', glow: 'rgba(235, 115, 32, .26)',  hsl: [24.5, 84, 52] },
  { id: 'High',   short: 'High',  label: 'High',   barH: 10, color: '#259e6b', glow: 'rgba(37, 158, 107, .26)',  hsl: [154.7, 62, 38] },
  { id: 'xHigh',  short: 'xHigh', label: 'xHigh',  barH: 12, color: '#197fb8', glow: 'rgba(25, 127, 184, .28)',  hsl: [201.5, 76, 41] },
  { id: 'Max',    short: 'Max',   label: 'Max',    barH: 14, color: '#8549b8', glow: 'rgba(133, 73, 184, .30)',  hsl: [272.4, 44, 50] },
  { id: 'Ultra',  short: 'Ultra', label: 'Ultra',  barH: 16, color: '#8549b8', glow: 'rgba(133, 73, 184, .36)',  hsl: [272.4, 52, 54], isUltra: true }
];
const DEPTH_FOOTNOTE = '并非所有模型提供商都支持推理深度调节。详情请咨询您的模型提供商';

function depthFraction(selected, allowed) {
  if (allowed.length < 2) return 0;
  return allowed.indexOf(nearestDepth(selected, allowed)) / (allowed.length - 1);
}

function sampleDepthOptics(frac, allowed) {
  const maxIdx = allowed.length - 1;
  const clamped = Math.max(0, Math.min(1, Number.isFinite(frac) ? frac : 0));
  const pos = clamped * maxIdx;
  const stop = Math.round(pos);
  const nearestIdx = allowed[stop];
  const left = DEPTH_LEVELS[allowed[Math.floor(pos)]];
  const right = DEPTH_LEVELS[allowed[Math.ceil(pos)]];
  const a = left.hsl;
  const b = right.hsl;
  const u = pos - Math.floor(pos);
  const h = a[0] + (b[0] - a[0]) * u;
  const s = a[1] + (b[1] - a[1]) * u;
  const l = a[2] + (b[2] - a[2]) * u;
  const ultraMix = left.isUltra ? 1 : right.isUltra ? u : 0;
  const hue = ((h % 360) + 360) % 360;
  const mid = `hsl(${hue.toFixed(1)}, ${s.toFixed(1)}%, ${l.toFixed(1)}%)`;
  const edge = `hsl(${hue.toFixed(1)}, ${Math.min(92, s + 5).toFixed(1)}%, ${Math.max(26, l - 7).toFixed(1)}%)`;
  const core = `hsl(${hue.toFixed(1)}, ${Math.min(96, s + 12).toFixed(1)}%, ${Math.min(76, l + 19).toFixed(1)}%)`;
  const glow = `hsla(${hue.toFixed(1)}, ${Math.min(94, s + 8).toFixed(1)}%, ${Math.min(64, l + 6).toFixed(1)}%, .42)`;
  return { frac: clamped, stop, nearestIdx, mid, edge, core, glow, ultraMix };
}

function applyOpticsVars(el, optics) {
  if (!el || !optics) return;
  el.style.setProperty('--beam-mid', optics.mid);
  el.style.setProperty('--beam-edge', optics.edge);
  el.style.setProperty('--beam-core', optics.core);
  el.style.setProperty('--beam-glow', optics.glow);
  el.style.setProperty('--ultra-mix', optics.ultraMix.toFixed(3));
}


function uiIcon(name) {
  return '<svg class="inline-icon" viewBox="0 0 24 24" aria-hidden="true"><use href="#ui-'+name+'"/></svg>';
}
function renderHomeHtml() {
  return `
    <div class="home-view">
      <div class="hero-optic">
        <div class="hero-caustic" aria-hidden="true"></div>
        <div class="hero-logo-wrap">
          <svg viewBox="0 0 512 136" style="display:block;width:100%;height:auto" role="img" aria-label="PRISM 彩色玻璃三棱镜标识">
            <use href="#brand-color-lockup"/>
          </svg>
        </div>
        <div class="hero-horizon" aria-hidden="true"></div>
        <h1 class="hero-greeting">今天过得<span class="hero-greeting-prism">怎么样</span>？</h1>
        ${state.tempChat ? `
          <div class="home-temp-whisper">
            ${uiIcon('temporary')}
            <span>临时对话 · 不计入历史会话</span>
          </div>
        ` : ''}
      </div>
    </div>
  `;
}

function artifactSvgIcon(type) {
  if (type === 'txt') {
    return `<svg viewBox="0 0 24 24"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6M8 13h8M8 17h5"/></svg>`;
  }
  if (type === 'docx') {
    return `<svg viewBox="0 0 24 24"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6M8 12h8M8 16h8M8 20h4"/></svg>`;
  }
  return `<svg viewBox="0 0 24 24"><rect x="3" y="4" width="18" height="16" rx="2.5"/><circle cx="8.5" cy="9.5" r="1.5"/><path d="M21 15.5l-4.5-4.5L6 20"/></svg>`;
}

function renderLivePrismSvg(isActive) {
  const steady = isActive;
  return `
    <span class="prism-live-slot ${isActive ? 'is-active' : ''} ${steady ? 'is-steady' : ''}" data-live-id="live-prism-slot" role="img" aria-label="${isActive ? '棱镜正在持续入射并折射执行任务' : '棱镜'}">
      <svg class="prism-live-svg" viewBox="0 0 212 136" aria-hidden="true">
        <!-- 1. 左侧入射光（执行中先左→右扫入，随后保持常亮与持续流光脉冲直至任务结束） -->
        <g transform="translate(127.26 59) rotate(-9)">
          <path class="prism-live-incident prism-live-incident-stroke" d="M-119.735 0H-56.552" fill="none" stroke-width="3.2" stroke-linecap="round"/>
          <path class="prism-live-incident-pulse prism-live-pulse-stroke" d="M-119.735 0H-56.552" fill="none" stroke-width="3.4" stroke-linecap="round"/>
        </g>
        <!-- 2. 玻璃三棱镜主体（常驻显示） -->
        <g class="prism-live-crystal" transform="translate(-44.45 3.8) scale(0.9)">
          <ellipse cx="166" cy="76" rx="86" ry="68" fill="url(#p04-glow)" opacity="${isActive ? '.88' : '.42'}"/>
          <polygon points="160,18 110,103 172,121" fill="url(#p04-left-face)"/>
          <polygon points="160,18 214,94 172,121" fill="url(#p04-right-face)"/>
          <polygon points="110,103 214,94 172,121" fill="url(#p04-bottom-face)"/>
          <path d="M160 18L110 103" stroke="#76a999" stroke-opacity=".85" stroke-width="1.3"/>
          <path d="M160 18L214 94" stroke="#69a39e" stroke-opacity=".85" stroke-width="1.3"/>
          <path d="M160 18L172 121" stroke="#ffffff" stroke-opacity=".95" stroke-width="2"/>
          <path d="M110 103L172 121" stroke="#70a69e" stroke-opacity=".85" stroke-width="1.2"/>
          <path d="M172 121L214 94" stroke="#679aa3" stroke-opacity=".85" stroke-width="1.2"/>
        </g>
        <!-- 3. 右侧七色出射光（仅执行中在入射到达后自左向右展开并持续保持至结束） -->
        <g transform="translate(127.26 59) rotate(-9)">
          <g class="prism-live-output" mask="url(#p04-feather)">
            <use href="#p04-spectrum" filter="url(#p04-bloom)" opacity=".88"/>
            <use href="#p04-spectrum" filter="url(#p04-blend)" opacity=".98"/>
          </g>
          <ellipse class="prism-live-spark" cx=".65" cy="0" rx="3.2" ry="1.8" fill="#fff8dc" filter="url(#p04-blend)"/>
        </g>
      </svg>
    </span>
  `;
}

let prismFlight = null;
let beamTimer = 0;
function cancelPrismFlight() {
  clearTimeout(beamTimer);
  if (!prismFlight) return;
  const {anim, ghost, slot} = prismFlight;
  prismFlight = null;
  anim.onfinish = null;
  anim.cancel();
  ghost.remove();
  slot.style.opacity = '';
}

function animatePrismFlight(fromRect) {
  const phone = document.getElementById('phone');
  const slot = document.getElementById('live-prism-slot');
  if (!phone || !slot || !fromRect) return;

  const phoneRect = phone.getBoundingClientRect();
  const toRect = slot.getBoundingClientRect();
  if (!toRect.width) return;

  // 计算首页 lockup 中左侧三棱镜的大致起点区域
  const startW = Math.min(92, fromRect.width * 0.38);
  const startH = startW * (136 / 212);
  const startX = fromRect.left - phoneRect.left + fromRect.width * 0.04;
  const startY = fromRect.top - phoneRect.top + (fromRect.height - startH) / 2;

  const endX = toRect.left - phoneRect.left;
  const endY = toRect.top - phoneRect.top;
  const scaleX = toRect.width / startW;
  const scaleY = toRect.height / startH;

  slot.style.opacity = '0';
  slot.classList.remove('is-active');

  const ghost = document.createElement('div');
  ghost.className = 'prism-fly-ghost';
  ghost.style.left = startX + 'px';
  ghost.style.top = startY + 'px';
  ghost.style.width = startW + 'px';
  ghost.style.height = startH + 'px';
  ghost.style.transformOrigin = 'top left';
  ghost.innerHTML = `
    <svg viewBox="0 0 212 136" style="width:100%;height:100%;display:block">
      <g transform="translate(-44.45 3.8) scale(0.9)">
        <ellipse cx="166" cy="76" rx="86" ry="68" fill="url(#p04-glow)" opacity=".85"/>
        <polygon points="160,18 110,103 172,121" fill="url(#p04-left-face)"/>
        <polygon points="160,18 214,94 172,121" fill="url(#p04-right-face)"/>
        <polygon points="110,103 214,94 172,121" fill="url(#p04-bottom-face)"/>
        <path d="M160 18L110 103" stroke="#76a999" stroke-opacity=".85" stroke-width="1.3"/>
        <path d="M160 18L214 94" stroke="#69a39e" stroke-opacity=".85" stroke-width="1.3"/>
        <path d="M160 18L172 121" stroke="#ffffff" stroke-opacity=".95" stroke-width="2"/>
        <path d="M110 103L172 121" stroke="#70a69e" stroke-opacity=".85" stroke-width="1.2"/>
        <path d="M172 121L214 94" stroke="#679aa3" stroke-opacity=".85" stroke-width="1.2"/>
      </g>
    </svg>
  `;
  phone.appendChild(ghost);

  const dx = endX - startX;
  const dy = endY - startY;
  const anim = ghost.animate([
    { transform: 'translate(0px, 0px) scale(1, 1)', opacity: 1 },
    { transform: `translate(${dx * 0.55}px, ${dy * 0.42 - 14}px) scale(${(1 + scaleX) / 2}, ${(1 + scaleY) / 2})`, opacity: 1, offset: 0.55 },
    { transform: `translate(${dx}px, ${dy}px) scale(${scaleX}, ${scaleY})`, opacity: 0.96 }
  ], {
    duration: 460,
    easing: 'cubic-bezier(.22, .85, .32, 1)',
    fill: 'forwards'
  });

  prismFlight = {anim, ghost, slot};
  anim.onfinish = () => {
    if (prismFlight?.anim !== anim) return;
    prismFlight = null;
    ghost.remove();
    slot.style.opacity = '';
    if (state.busy) {
      slot.classList.remove('is-steady');
      slot.classList.add('is-active');
      beamTimer = setTimeout(() => slot.classList.add('is-steady'), 1020);
    }
  };
}

function traceHeaderHtml(title, soft = '') {
  return `<button type="button" class="trace-head" onclick="toggleTurnCard(this)">
    <span class="trace-spectrum-bar ${soft}"></span>
    <span class="trace-summary"><span class="main">${title}</span><span class="sub"></span></span>
    <svg class="trace-chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M6 9l6 6 6-6"/></svg>
  </button>`;
}

function setTurnCardOpen(button, open, animate=false) {
  button.setAttribute('aria-expanded', String(open));
  button.parentElement.classList.toggle('open', open);
  if(animate)showTransient(button.nextElementSibling,open);
  else button.nextElementSibling.hidden = !open;
}

function toggleTurnCard(button) {
  setTurnCardOpen(button, button.getAttribute('aria-expanded') !== 'true',true);
}

function renderProgress(slot, label, description, detail, running, usingTools, current) {
  if (!slot.firstElementChild) {
    slot.innerHTML = `<div class="reason-card">
    ${traceHeaderHtml('折射光路', 'soft')}
    <div class="reason-body"><span class="plan-section-lbl">执行进展 · PROGRESS</span>
      <div class="plan-list"><div class="plan-item"><span class="plan-badge"></span><span class="plan-text"></span></div></div>
      <div class="refract-thought-box"><div class="refract-encrypted"><span class="refract-dot"></span><span class="refract-label"></span></div></div>
    </div></div>`;
    setTurnCardOpen(slot.querySelector('button'), current);
  }
  const card = slot.firstElementChild, active = running && !usingTools;
  const recorded = !!(label || description);
  card.classList.toggle('active-stage', active);
  card.querySelector('.plan-item').className = 'plan-item ' + (running ? 'active' : recorded ? 'done' : 'pending');
  card.querySelector('.refract-encrypted').classList.toggle('is-live', active);
  card.querySelector('.refract-thought-box').hidden = !recorded;
  card.querySelector('.refract-dot').hidden = !active;
  updateText(card.querySelector('.sub'), label || (recorded ? '' : '未保存进展'));
  updateText(card.querySelector('.plan-badge'), running ? '●' : recorded ? '✓' : '–');
  updateText(card.querySelector('.plan-text'), description || label || '此轮未保存执行进展。');
  updateText(card.querySelector('.refract-label'), active ? '正在执行当前任务…' : detail || '✦ 任务阶段已记录');
}

const displayedTraces = new WeakMap();
function renderToolTrace(slot, steps, running, current) {
  if (!slot.firstElementChild) {
    slot.innerHTML = '<div class="trace-card">' + traceHeaderHtml('调用工具') + '<div class="trace-body"></div></div>';
    setTurnCardOpen(slot.querySelector('button'), current);
  }
  const card = slot.firstElementChild, body = card.querySelector('.trace-body');
  card.classList.toggle('running', running && !!steps?.length);
  // Each bridge message has fresh arrays. Keep the user's selected step nodes
  // when only the streamed answer changed.
  const signature = JSON.stringify(steps) + (running ? ' live' : '');
  if (displayedTraces.get(card) === signature) return;
  displayedTraces.set(card, signature);
  if (!steps?.length) {
    updateText(card.querySelector('.main'), steps ? '调用工具 · 0 项' : '调用工具');
    updateText(card.querySelector('.sub'), steps ? '' : '未保存明细');
    if (!body.querySelector('.trace-empty')) body.innerHTML = '<div class="trace-empty kv-sub"></div>';
    updateText(body.firstElementChild, steps ? (running ? '本轮尚未调用工具。' : '本轮未调用工具。') : '此轮未保存工具调用明细。');
    return;
  }
  updateText(card.querySelector('.main'), '调用工具 · ' + steps.length + ' 项');
  const last = steps[steps.length - 1];
  updateText(card.querySelector('.sub'), [last.ok === false ? '未成功' : '', last.desc].filter(Boolean).join(' · '));
  const keys = steps.map(st => JSON.stringify([st.at, st.tool, st.desc, st.ok]));
  const retained = new Set(keys);
  for (const row of [...body.children]) if (!retained.has(row.dataset.key)) row.remove();
  steps.forEach((st, index) => {
    const existing = body.children[index];
    if (existing?.dataset.key === keys[index]) return;
    const row = document.createElement('div');
    const failed = st.ok === false;
    row.className = failed ? 'trace-step failed' : 'trace-step';
    row.dataset.key = keys[index];
    row.innerHTML = '<span aria-hidden="true" class="step-node ' + (failed ? 'failed' : 'done') + '"></span>' +
      '<div><div class="step-tool-row"><span class="step-tool"></span>' + (failed ? '<span class="step-result">未成功</span>' : '') + '</div>' +
      '<div class="step-desc"></div></div><span class="step-t tnum"></span>';
    updateText(row.querySelector('.step-tool'), st.tool || '');
    updateText(row.querySelector('.step-desc'), st.desc || '');
    updateText(row.querySelector('.step-t'), st.at ? new Date(st.at).toLocaleTimeString('zh-CN') : '');
    body.insertBefore(row, existing || null);
  });
  while (body.children.length > steps.length) body.lastElementChild.remove();
}

function renderDeliverablesHtml(t) {
  return (t.artifacts?.length || t.calendar) ? `
    <div class="deliverables">
      ${(t.artifacts || []).map(a => `
        <button class="artifact-card" onclick="previewArtifact('${a.id}')">
          <span class="artifact-icon ${a.type}">
            ${artifactSvgIcon(a.type)}
            <span>${a.badge}</span>
          </span>
          <span class="artifact-info">
            <span class="artifact-name">${escapeHtml(a.name)}</span>
            <span class="artifact-meta">
              <span>${escapeHtml(a.meta)}</span>
              <span class="verify-chip">✓ SHA-256</span>
            </span>
          </span>
          ${uiIcon('next')}
        </button>
      `).join('')}

      ${t.calendar ? `
        <button class="artifact-card" onclick="nativeAction('event')">
          <span class="cal-leaf" aria-hidden="true">
            <span class="cal-leaf-m">${t.calendar.month}</span>
            <span class="cal-leaf-d">${t.calendar.day}</span>
          </span>
          <span class="artifact-info">
            <span class="artifact-name">${escapeHtml(t.calendar.title)}</span>
            <span class="artifact-meta tnum">
              <span>${escapeHtml(t.calendar.timeRange)}</span>
              <span class="verify-chip">✓ 回读 #${t.calendar.eventId}</span>
            </span>
            <span class="artifact-meta" style="margin-top:2px">${escapeHtml(t.calendar.reminder)}</span>
          </span>
          ${uiIcon('external')}
        </button>
      ` : ''}
    </div>
  ` : '';
}

function renderMessageFooterHtml(t) {
  const replyDone = !state.busy && !t.streamingAnswer && !!t.answer;
  const usage = t.usage || {input:"—", output:"—", cached:"—"};
  return replyDone ? `
    <div class="msg-footer-bar">
      <button class="msg-more-btn ${state.msgTokenOpen ? 'open' : ''}" onclick="toggleMsgTokens()" title="查看本次回复 Token 消耗" aria-label="查看本次回复 Token 消耗" aria-expanded="${state.msgTokenOpen}">
        <svg viewBox="0 0 24 24"><circle cx="5" cy="12" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="19" cy="12" r="2"/></svg>
      </button>
    </div>
    ${state.msgTokenOpen ? `
      <div class="msg-token-card tnum">
        <div class="msg-tok-item">
          <span class="msg-tok-lbl">线程累计输入</span>
          <span class="msg-tok-val">${usage.input}</span>
        </div>
        <div class="msg-tok-item">
          <span class="msg-tok-lbl">线程累计输出</span>
          <span class="msg-tok-val">${usage.output}</span>
        </div>
        <div class="msg-tok-item">
          <span class="msg-tok-lbl">线程累计缓存</span>
          <span class="msg-tok-val is-cache">${usage.cached}</span>
        </div>
      </div>
    ` : ''}
  ` : '';
}

function renderTaskShellHtml() {
  return `<div class="task-view">
    <div id="task-prompt" class="user-bubble"><div class="bubble-tags" hidden></div><span class="prompt-text"></span></div>
    <div id="conversation-turns" class="task-slot"></div>
    <div id="task-actions" class="task-slot"></div>
  </div>`;
}

function renderTurnHtml(running) {
  return `<div class="turn-prompt task-slot"></div>
    <div class="agent-block">
      <div class="agent-sig">
        ${renderLivePrismSvg(running)}
        <span class="sig-model-name"></span>
        <span class="sig-elapsed tnum" data-live-id="live-elapsed"></span>
      </div>
      <div class="task-slot turn-progress" data-live-id="task-progress"></div>
      <div class="task-slot turn-tools" data-live-id="task-tools"></div>
      <div class="task-slot turn-answer" data-live-id="task-answer"></div>
      <div class="task-slot turn-files" data-live-id="task-files"></div>
      <div class="task-slot turn-usage" data-live-id="task-usage"></div>
    </div>`;
}

let rayCanvas = null, rayObserver = null;
function observePermissionRays(panel) {
  const canvas = panel?.querySelector('.pps-canvas') || null;
  if (canvas === rayCanvas) return;
  rayObserver?.disconnect();
  rayObserver = null;
  rayCanvas = canvas;
  if (!canvas) return;
  const svg = canvas.querySelector('.pps-svg-back');
  const cards = [...canvas.querySelectorAll('.pps-perm-card')];
  const rays = svg.querySelectorAll('.pps-input-ray');
  function layout() {
    const matrix = svg.getScreenCTM?.();
    if (!matrix || !svg.isConnected) return;
    const determinant = matrix.a * matrix.d - matrix.b * matrix.c;
    if (!Number.isFinite(determinant) || determinant === 0) return;
    const inverse = matrix.inverse();
    function point(x, y) {
      const pt = svg.createSVGPoint(); pt.x = x; pt.y = y;
      return pt.matrixTransform(inverse);
    }
    const paths=cards.map(card => {
      const r = card.getBoundingClientRect();
      const start = point(r.left + 9, r.bottom + 2);
      const edge = point(r.right + 1, r.bottom + 2);
      return `M ${start.x} ${start.y} H ${edge.x} L 194 114`;
    });
    paths.forEach((d,i)=>{if(rays[i].getAttribute('d')!==d)rays[i].setAttribute('d',d);});
  }
  if (typeof ResizeObserver !== 'undefined') {
    rayObserver = new ResizeObserver(layout);
    rayObserver.observe(canvas);
    for (const card of cards) rayObserver.observe(card);
  } else layout();
}

function renderControlMainHtml() {
  const allLit = isAllRequiredGranted();
  const grantedCount = state.requiredPerms.filter(p => p.granted).length;
  const totalReq = state.requiredPerms.length;
  const missingCount = totalReq - grantedCount;

  const activeProviders = state.providers.filter(p => p.enabled).length;
  const activePlugins = info.tools;
  const activeSkills = info.skills;

  return `
    <!-- 控制中心上半大半部分：光学权限棱镜舞台 -->
    <div class="perm-prism-stage ${allLit ? 'lit' : ''}">
      <div class="pps-head">
        <span class="pps-title">运行权限</span>
        <span class="pps-badge ${allLit ? 'lit' : ''}">
          <span class="pps-dot"></span>
          <span>${allLit ? `光路导通 · ${grantedCount}/${totalReq}` : `${missingCount} 项待授权`}</span>
        </span>
      </div>

      <div class="pps-canvas">
        <!-- 背景层 SVG：棱镜本体 + 右侧七色折射光线（权限齐备时双闪后常亮） -->
        <svg class="pps-svg-back" viewBox="0 0 310 236" preserveAspectRatio="xMidYMid meet" aria-hidden="true">
          <defs>
            <linearGradient id="pps-ray-grad" x1="0" y1="0" x2="1" y2="0">
              <stop class="pps-ray-s0" offset="0%"/>
              <stop class="pps-ray-s1" offset="45%"/>
              <stop class="pps-ray-s2" offset="100%"/>
            </linearGradient>
            <linearGradient id="pps-out-decay" x1="0" y1="0" x2="1" y2="0">
              <stop offset="0%" stop-color="white" stop-opacity=".98"/>
              <stop offset="68%" stop-color="white" stop-opacity=".86"/>
              <stop offset="100%" stop-color="white" stop-opacity="0"/>
            </linearGradient>
            <mask id="pps-out-mask">
              <rect x="214" y="42" width="98" height="156" fill="url(#pps-out-decay)"/>
            </mask>
            <filter id="pps-glow" x="-30%" y="-30%" width="160%" height="160%">
              <feGaussianBlur stdDeviation="4.5"/>
            </filter>
          </defs>

          <g class="incident-rays-group" aria-hidden="true">
            ${state.requiredPerms.map(() => '<path class="pps-input-ray" fill="none" stroke="url(#pps-ray-grad)" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>').join('')}
            <circle class="pps-ray-spot" cx="194" cy="114" r="2.6"/>
          </g>
          <!-- 3D 玻璃棱镜主体（位于卡片右侧） -->
          <g class="prism-crystal-group" transform="translate(154, 48) scale(0.84)">
            <ellipse cx="62" cy="82" rx="56" ry="44" fill="url(#p04-glow)" opacity=".85"/>
            <polygon points="60,12 16,104 72,124" fill="url(#p04-left-face)"/>
            <polygon points="60,12 108,96 72,124" fill="url(#p04-right-face)"/>
            <polygon points="16,104 108,96 72,124" fill="url(#p04-bottom-face)"/>
            <path d="M60 12L16 104" stroke="#8ec7b9" stroke-opacity=".88" stroke-width="1.2"/>
            <path d="M60 12L108 96" stroke="#7ab8b8" stroke-opacity=".88" stroke-width="1.2"/>
            <path d="M60 12L72 124" stroke="#ffffff" stroke-opacity=".95" stroke-width="1.9"/>
            <path d="M16 104L72 124" stroke="#7eb8b2" stroke-opacity=".85" stroke-width="1.1"/>
            <path d="M72 124L108 96" stroke="#78b0ba" stroke-opacity=".85" stroke-width="1.1"/>
          </g>

          <!-- 棱镜右侧七色折射输出光线：必需权限不全时完全关闭，全齐时双闪再常亮 -->
          <g class="output-spectrum-group" mask="url(#pps-out-mask)">
            <g transform="translate(226, 114) rotate(-6) scale(1.16, 1.38)">
              <use href="#p04-spectrum" filter="url(#pps-glow)" opacity=".92"/>
              <use href="#p04-spectrum" opacity=".98"/>
            </g>
            <ellipse class="pps-out-spark" cx="226" cy="114" rx="4.2" ry="2.4" filter="url(#pps-glow)"/>
          </g>
        </svg>

        <!-- 左侧排列的 4 张必需权限状态卡片 -->
        <div class="pps-cards">
          ${state.requiredPerms.map((p, i) => `
            <button class="pps-perm-card ${p.granted ? 'granted' : 'missing'}" onclick="toggleRequiredPerm(${i})">
              <span class="pps-card-dot"></span>
              <span class="pps-card-text">
                <span class="pps-card-name">${escapeHtml(p.name)}</span>
                <span class="pps-card-sub">${escapeHtml(p.state || (p.granted ? '已授权' : '待授权'))}</span>
              </span>
            </button>
          `).join('')}
        </div>



      </div>

      ${!allLit ? '<div class="pps-foot"><button class="pps-quick-grant" onclick="grantAllRequiredPerms()">管理权限</button></div>' : ''}
    </div>

    <!-- 快捷设置板块 -->
    <div class="ctrl-title" style="padding-left:2px;margin-top:2px">快捷设置</div>
    <div class="quick-settings-grid">
      <button class="qs-card" onclick="openControlSubView('providers')">
        <div class="qs-card-top">
          <span class="qs-card-ico c-blue">
            <svg viewBox="0 0 24 24"><path d="M12 2L2 7l10 5 10-5-10-5z"/><path d="M2 17l10 5 10-5M2 12l10 5 10-5"/></svg>
          </span>
          <span class="qs-card-badge tnum">${activeProviders}/${state.providers.length}</span>
        </div>
        <span class="qs-card-name">模型提供商</span>
      </button>

      <button class="qs-card" onclick="openControlSubView('stats')">
        <div class="qs-card-top">
          <span class="qs-card-ico c-green">
            <svg viewBox="0 0 24 24"><path d="M18 20V10M12 20V4M6 20v-6"/></svg>
          </span>
          <span class="qs-card-badge tnum">${state.historyTasks.length + state.archivedTasks.length} 项</span>
        </div>
        <span class="qs-card-name">统计数据</span>
      </button>

      <button class="qs-card" onclick="openControlSubView('plugins')">
        <div class="qs-card-top">
          <span class="qs-card-ico c-purple">
            <svg viewBox="0 0 24 24" aria-hidden="true">${settingPaths.plug}</svg>
          </span>
          <span class="qs-card-badge tnum">${activePlugins} 项</span>
        </div>
        <span class="qs-card-name">插件</span>
      </button>

      <button class="qs-card" onclick="openControlSubView('skills')">
        <div class="qs-card-top">
          <span class="qs-card-ico c-amber">
            <svg viewBox="0 0 24 24"><path d="M13 2L3 14h8l-1 8 10-12h-8l1-8z"/></svg>
          </span>
          <span class="qs-card-badge tnum">${activeSkills} 项</span>
        </div>
        <span class="qs-card-name">技能</span>
      </button>

    </div>

    <!-- 最下方：全部设置入口 -->
    <button class="all-settings-btn" onclick="openControlSubView('all')">
      <span class="all-settings-ico">
        <svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>
      </span>
      <span class="all-settings-text">
        <span class="all-settings-title">全部设置</span>
      </span>
      ${uiIcon('next')}
    </button>
  `;
}

function renderHistoryListHtml(query, archivedOpen) {
  const q = query.trim().toLowerCase();
  const filteredHistory = state.historyTasks.filter(h =>
    !q || h.title.toLowerCase().includes(q) || h.summary.toLowerCase().includes(q)
  );
  const filteredArchived = state.archivedTasks.filter(h =>
    !q || h.title.toLowerCase().includes(q) || h.summary.toLowerCase().includes(q)
  );

  return `
    ${filteredHistory.length ? filteredHistory.map(h => `
      <div class="history-card" role="button" tabindex="0" onclick="openHistoryTask('${h.id}')">
        <div class="history-top">
          <span class="history-title">${escapeHtml(h.title)}</span>
          <span class="stage-pill ${h.done ? 'done' : ''}" style="font-size:10px;padding:2px 7px">${h.stageLabel}</span>
        </div>
        <div class="history-sub">${escapeHtml(h.summary)}</div>
        <div class="history-meta">
          <span>${h.time}</span>
          <button class="history-act-link" onclick="event.stopPropagation();archiveTask('${h.id}')">归档</button>
        </div>
      </div>
    `).join('') : `<div style="text-align:center;padding:16px 8px;font-size:12px;color:var(--muted)">暂无匹配的活动任务</div>`}

    <!-- 下方新增：已归档的任务 -->
    <div class="archived-section">
      <button class="archived-toggle ${archivedOpen ? 'open' : ''}" aria-expanded="${archivedOpen}" onclick="toggleArchivedList(this)">
        <span class="archived-left">
          <svg viewBox="0 0 24 24"><rect x="3" y="4" width="18" height="4" rx="1"/><path d="M5 8v10a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8M10 12h4"/></svg>
          <span>已归档的任务</span>
          <span class="archived-count tnum">${filteredArchived.length}</span>
        </span>
        <svg class="archived-chev" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M6 9l6 6 6-6"/></svg>
      </button>

      <div class="archived-items" ${archivedOpen?'':'hidden'}>${filteredArchived.length ? filteredArchived.map(a => `
        <div class="history-card is-archived" data-archived-id="${a.id}" role="button" tabindex="0" onclick="openHistoryTask('${a.id}')">
          <div class="history-top">
            <span class="history-title">${escapeHtml(a.title)}</span>
            <span class="stage-pill archived" style="font-size:10px;padding:2px 7px">已归档</span>
          </div>
          <div class="history-sub">${escapeHtml(a.summary)}</div>
          <div class="history-meta">
            <span>${a.time}</span>
            <button class="history-act-link" aria-label="管理此归档任务" onclick="event.stopPropagation();archiveOptions('${a.id}')">更多</button>
          </div>
        </div>
      `).join('') : `<div style="text-align:center;padding:10px 8px;font-size:11.5px;color:var(--muted)">暂无已归档任务</div>`}</div>
    </div>
  `;

}

function toggleArchivedList(button){
  const list=button.closest('[data-history-list]'), open=!list.historyView.open;
  list.historyView.open=open;
  if(list.id==='history-results')state.archivedOpen=open;
  button.setAttribute('aria-expanded',String(open));
  button.classList.toggle('open',open);
  showTransient(button.nextElementSibling,open);
}
function refreshHistoryList(root) {
  const list = root.querySelector('[data-history-list]');
  if (!list) return;
  const banner=root.querySelector('#history-temp-banner');
  if(banner)banner.hidden=!state.tempChat;
  const previous=list.historyView;
  const query=root.querySelector('.drawer-search').value;
  const open=banner?state.archivedOpen:previous?.open??true;
  if(previous && previous.tasks===state.historyTasks && previous.archived===state.archivedTasks &&
      previous.query===query && previous.open===open)return;
  setSlotHtml(list,renderHistoryListHtml(query,open));
  list.historyView={tasks:state.historyTasks,archived:state.archivedTasks,query,open};
}

// Both forms have a fixed path to the editor. Keep that entire path connected so Android's
// composing span, selection and keyboard survive readbacks while adjacent controls update.
function syncAgentForm(panel,sub,html){
  const selector=sub==='ws-custom-agent'?'#ws-agent-name-input':'#ws-sys-prompt';
  const editor=panel.querySelector(selector);
  if(!editor || (editor!==document.activeElement && editor.pendingValue===undefined))return false;
  const template=document.createElement('template');
  template.innerHTML=html;
  const next=template.content.querySelector(selector);
  if(!next || editor.dataset.profile!==next.dataset.profile || editor.dataset.agent!==next.dataset.agent)return false;
  if(editor.pendingValue===next.value)delete editor.pendingValue;
  if(editor.defaultValue!==next.value)editor.defaultValue=next.value;
  if(editor!==document.activeElement && editor.pendingValue===undefined)editor.value=next.value;
  if(editor.tagName==='TEXTAREA'){
    editor.className=next.className;editor.rows=next.rows;
  }else template.content.querySelector('#ws-agent-live-name').textContent=editor.value.trim()||'未命名智能体';
  function syncAround(parent,fresh){
    const old=[...parent.children],items=[...fresh.children];
    items.forEach((child,i)=>{
      if(old[i]===editor)return;
      if(old[i]?.contains(editor))syncAround(old[i],child);
      else if(!old[i])parent.append(child);
      else if(!old[i].isEqualNode(child))old[i].replaceWith(child);
    });
    old.slice(items.length).forEach(child=>child.remove());
  }
  syncAround(panel,template.content);
  return true;
}
function updateDrawerPanel(panel,sub,html){
  if(sub==='ws-history'){
    setSlotHtml(panel,html);
    panel.dataset.sub=sub;
    refreshHistoryList(panel);
    return;
  }
  if(slotContents.get(panel)===html&&panel.dataset.sub===sub){
    if(sub==='stats')syncTokenHeatmap(panel);
    return;
  }
  const samePage=panel.dataset.sub===sub;
  if(samePage && (sub==='ws-custom-agent'||sub==='ws-agent-prompt') && syncAgentForm(panel,sub,html)){
    slotContents.set(panel,html);return;
  }
  if(samePage && sub==='ws-permissions' && syncPermissionPage(panel)){
    slotContents.set(panel,html);return;
  }
  if(samePage && (sub==='ws-data'||sub==='ws-support')){
    syncDataSupportPage(panel,sub);slotContents.set(panel,html);return;
  }
  if(sub==='ws-default-model'){
    const choice=info.catalog?.selected;
    const allowed=modelDepthIndices(choice?.provider,choice?.model);
    const selected=preferredDepthIndex(choice?.provider,choice?.model);
    const modelKey=JSON.stringify([choice,info.catalog?.slots?.map(slot=>slot&&modelChoice(slot)),
      allowed,allowed.includes(selected)?null:selected]);
    if(samePage&&panel.wsDepthModelKey===modelKey){
      // Retain the slider so native readbacks preserve pointer capture and its optical transitions.
      if(!panel.querySelector('.codex-slider.is-dragging'))
        updateWsDepthSliderVisual(depthFraction(selected,allowed),allowed,selected);
      slotContents.set(panel,html);
      return;
    }
    panel.wsDepthModelKey=modelKey;
  }
  const vertical=samePage?panel.scrollTop:0;
  const calendar=samePage&&sub==='stats'?panel.querySelector('#token-calendar'):null;
  const memoryTabs=samePage&&sub==='ws-agent-memory'?panel.querySelector('.ws-mem-seg'):null;
  const previous=new Map();
  if(samePage&&!motionReduced()){
    for(const group of panel.querySelectorAll('.stats-range-seg,.ws-segment')){
      previous.set(group.getAttribute('aria-label'),group.querySelector('.active')?.offsetLeft);
    }
  }
  setSlotHtml(panel,html);panel.dataset.sub=sub;
  const nextTabs=memoryTabs&&panel.querySelector('.ws-mem-seg');
  if(nextTabs){
    const previous=memoryTabs.style.getPropertyValue('--tab-index'),next=nextTabs.style.getPropertyValue('--tab-index');
    for(const tab of memoryTabs.children){
      const selected=tab.dataset.value===wsMemoryTab;
      tab.classList.toggle('active',selected);tab.setAttribute('aria-selected',String(selected));
    }
    nextTabs.replaceWith(memoryTabs);memoryTabs.style.setProperty('--tab-index',next);
    if(previous!==next)for(const block of panel.querySelectorAll('.ws-mem-page > :not(.ws-mem-tabs)'))
      tweenSlide(block,{opacity:'.45',transform:slideX(next==='1'?'12px':'-12px')},{opacity:'1',transform:'none'});
  }
  panel.scrollTop=vertical;
  if(sub==='stats'){
    if(calendar)panel.querySelector('#token-calendar').replaceWith(calendar);
    syncTokenHeatmap(panel);
  }
  for(const group of panel.querySelectorAll('.stats-range-seg,.ws-segment')){
    const active=group.querySelector('.active'),left=previous.get(group.getAttribute('aria-label'));
    if(!active||left==null||left===active.offsetLeft)continue;
    active.style.setProperty('--segment-shift',(left-active.offsetLeft)+'px');
    active.classList.add('segment-slide');
  }
}
let drawerShell=null, drawerPreparationPending=false;
function getDrawerShell() {
  if(drawerShell)return drawerShell;
  const template=document.createElement('template');
  template.innerHTML=`
    <div class="sheet-backdrop left" onclick="if(event.target===this)closeOverlay()">
      <div class="sheet-box" role="dialog" aria-modal="true" aria-label="任务记录与控制中心">
        <div class="sheet-head">
          <div style="display:flex;align-items:center;gap:8px">
            <svg class="wordmark-daily wm-light" style="height:15px" viewBox="-1 -1 191 47" fill="#141c1d"><use href="#brand-wordmark"/></svg>
            <svg class="wordmark-daily wm-dark" style="height:15px" viewBox="-1 -1 191 47" fill="#f1f7f6"><use href="#brand-wordmark"/></svg>
          </div>
          <button class="icon-btn" onclick="closeOverlay()" aria-label="关闭"><svg viewBox="0 0 24 24"><path d="M18 6L6 18M6 6l12 12"/></svg></button>
        </div>
        <div class="sheet-tabs">
          <div class="seg-row" role="tablist">
            <button class="seg-btn" id="tab-history" role="tab" aria-controls="drawer-history" onclick="openDrawer('history')">任务记录</button>
            <button class="seg-btn" id="tab-control" role="tab" aria-controls="drawer-control" onclick="openDrawer('control')">控制中心</button>
          </div>
        </div>
        <div class="drawer-pages">
          <section class="sheet-body" id="drawer-history" role="tabpanel" aria-labelledby="tab-history">
            <div class="temp-banner" id="history-temp-banner" hidden>${uiIcon('temporary')} 当前处于<strong>临时聊天</strong>模式，新产生的对话不会写入下方历史列表。</div>
            <input class="drawer-search" id="drawer-search-input" value="${escapeHtml(state.historyQuery)}" placeholder="搜索本机任务记录与已归档…" oninput="state.historyQuery=this.value;refreshHistoryList(this.parentElement)">
            <div id="history-results" class="task-slot" data-history-list></div>
          </section>
          <section class="sheet-body" id="drawer-control" role="tabpanel" aria-labelledby="tab-control"></section>
          <section class="sheet-body" id="drawer-subpage" aria-label="控制中心详情"></section>
          <section class="sheet-body" id="drawer-provider" aria-label="提供商详情"></section>
          <section class="sheet-body" id="drawer-model-settings" aria-label="模型设置"></section>
        </div>
      </div>
      <div class="drawer-scrim" aria-hidden="true"></div>
    </div>
  `;
  drawerShell=template.content.firstElementChild;
  return drawerShell;
}

// Parse both destinations off the input path. The detached shell owns no modal/focus state.
function prepareDrawerPages(layer) {
  refreshHistoryList(layer);
  const control=layer.querySelector('#drawer-control');
  const signature=JSON.stringify([state.requiredPerms,state.providers.length,state.providers.filter(p=>p.enabled).length,
    state.historyTasks.length+state.archivedTasks.length,info.tools,info.skills]);
  if(control.controlSignature===signature)return;
  setSlotHtml(control,renderControlMainHtml());
  control.controlSignature=signature;
  control.dataset.sub='';
}
function scheduleDrawerPreparation() {
  if(document.documentElement.dataset.setup || drawerPreparationPending || !window.requestIdleCallback)return;
  drawerPreparationPending=true;
  requestIdleCallback(()=>{
    drawerPreparationPending=false;
    if(!drawer && !workspaceSession && !homeSwipe?.layer)prepareDrawerPages(getDrawerShell());
    scheduleWorkspacePreparation();
  },{timeout:500});
}
function renderDrawer() {
  if(state.modelMenuOpen){state.modelMenuOpen=false;renderModelPopover();}
  if(state.telemetryOpen){state.telemetryOpen=false;renderDock();}
  const overlay=document.getElementById('overlay-root'),layer=getDrawerShell();
  if(!layer.isConnected){
    layer.classList.remove('drawer-panning');
    stopUiMotion(layer.firstElementChild);stopUiMotion(layer.lastElementChild);
    layer.dataset.reveal='closed';setHomeReveal(layer,0);
    layer.querySelector('.drawer-pages').style.removeProperty('transform');
    layer.querySelector('#drawer-search-input').value=state.historyQuery;
    for(const panel of layer.querySelectorAll('#drawer-subpage,#drawer-provider,#drawer-model-settings')){
      setSlotHtml(panel,'');delete panel.dataset.sub;
    }
    overlay.prepend(layer);
  }
  if(drawer)settleHomeDrawer(layer,true);

  const pages = overlay.querySelector('.drawer-pages');
  pages.dataset.tab = state.drawerTab;
  const depth = state.drawerTab === 'history' ? 0 : !state.controlSubView ? 1 : state.controlSubView === 'custom-model-settings' ? 4 :
    (state.controlSubView === 'providers' && state.activeProviderId || window.PrismExtensions.inBuiltin(state.controlSubView)) ? 3 : 2;
  pages.dataset.depth = depth;
  if(!layer.classList.contains('drawer-panning'))
    overlay.querySelector('.sheet-tabs .seg-row').style.setProperty('--tab-index',state.drawerTab==='history'?0:1);
  pages.style.setProperty('--drawer-offset', (-100 * depth) + '%');
  const panels = [...pages.children];
  panels.forEach((panel, index) => panel.toggleAttribute('inert', index !== depth));
  for (const key of ['history', 'control']) {
    const selected = state.drawerTab === key;
    const tab = document.getElementById('tab-' + key);
    tab.classList.toggle('active', selected);
    tab.setAttribute('aria-selected', String(selected));
  }
  prepareDrawerPages(layer);
  observePermissionRays(panels[1]);
  if (depth < 2) {
    if (depth===1 && state.prismJustIgnited) {
      state.prismJustIgnited=false;
      panels[1].querySelector('.perm-prism-stage.lit')?.classList.add('just-ignited');
    }
  }else {
    updateDrawerPanel(panels[depth],state.activeProviderId || state.controlSubView,renderControlSubViewHtml());
  }

}

function syncDockDepthShard(depthChip, trigger, modelText, provider, liveOptics = null) {
  const levelIdx = dockDepthIndex(provider);
  const level = levelIdx > 0 ? DEPTH_LEVELS[levelIdx] : null;
  if (depthChip) {
    if (liveOptics) {
      depthChip.hidden = false;
      applyOpticsVars(depthChip, liveOptics);
      depthChip.classList.toggle('has-ultra-mix', liveOptics.ultraMix > 0.005);
      depthChip.classList.toggle('is-ultra', liveOptics.ultraMix >= 0.995);
    } else if (level) {
      const optics = sampleDepthOptics(0, [levelIdx]);
      depthChip.hidden = false;
      applyOpticsVars(depthChip, optics);
      depthChip.classList.toggle('has-ultra-mix', optics.ultraMix > 0.005);
      depthChip.classList.toggle('is-ultra', !!level.isUltra);
    } else {
      depthChip.hidden = true;
      depthChip.classList.remove('is-ultra', 'has-ultra-mix');
      for (const prop of ['--beam-mid', '--beam-edge', '--beam-core', '--beam-glow', '--ultra-mix']) {
        depthChip.style.removeProperty(prop);
      }
    }
  }
  if (trigger) {
    const labelLevel = liveOptics ? DEPTH_LEVELS[liveOptics.nearestIdx] : level;
    const suffix = labelLevel ? ` · 推理强度 ${labelLevel.label || labelLevel.id}` : '';
    const title = `切换云端模型与推理深度${suffix}`, label = `${modelText}${suffix}`;
    if (trigger.title !== title) trigger.title = title;
    if (trigger.getAttribute('aria-label') !== label) trigger.setAttribute('aria-label', label);
  }
}

function renderModelPopover() {
  const pop = document.getElementById('model-popover');
  const trigger = document.getElementById('dock-model-btn');
  const label = document.getElementById('dock-model-label');
  const depthChip = document.getElementById('dock-depth-chip');

  const m = modelChoice(dockChoice());
  const dockDepth = dockDepthIndex();

  const provider = dockProvider();
  document.getElementById('cloud-dot').classList.toggle('available', providerReady(provider));
  const modelText = m.short;
  updateText(label,modelText);
  const draggingSlider = pop.querySelector('.codex-slider.is-dragging');
  if (!state.modelMenuOpen) draggingSlider?.cancelDepthDrag?.();
  if (!draggingSlider || !state.modelMenuOpen) syncDockDepthShard(depthChip, trigger, modelText, provider);
  trigger.classList.toggle('open', state.modelMenuOpen);
  trigger.setAttribute('aria-expanded', state.modelMenuOpen ? 'true' : 'false');

  if (!state.modelMenuOpen) {
    showTransient(pop, false, () => {
      pop.dataset.structureKey = '';
      setSlotHtml(pop, '');
    });
    return;
  }

  const dockList = getDockModelObjs();
  const allowed=modelDepthIndices(provider,dockModelId());
  showTransient(pop, true);
  if (draggingSlider) return;

  const structureKey = JSON.stringify([
    dockList.map(item => [item.provider, item.id, item.name]),
    m.provider, m.id, dockChoice().apiRoute, connectedApiRoute(provider), !!screen.task, allowed, allowed.includes(dockDepth) ? null : dockDepth
  ]);
  if (pop.dataset.structureKey === structureKey) {
    updateCodexSliderVisual(depthFraction(dockDepth,allowed),allowed,dockDepth);
    return;
  }

  pop.dataset.structureKey = structureKey;
  setSlotHtml(pop, `
    <div class="pop-head">
      <span class="pop-title">模型选择</span>
      ${screen.task ? '<button class="cloud-sub-pill" onclick="openTaskModelPicker()" aria-haspopup="dialog">全部模型</button>' : ''}
      <button class="cloud-sub-pill" onclick="state.modelMenuOpen=false;renderModelPopover();goToWorkspaceSettings('ws-models')" title="调整默认模型与快捷模型">
        <span>模型设置</span>${uiIcon('next')}
      </button>
    </div>

    <div class="model-list" role="listbox" aria-label="对话框 3 个快捷模型栏位">
      ${dockList.map((item,index) => {
        const selected = dockModelSelected(item.provider,item.id);
        const icon=providerList.find(p=>p.id===item.provider)?.icon||'custom';
        return `
          <button class="model-opt ${selected ? 'selected' : ''}" role="option" aria-selected="${selected}" aria-label="${escapeHtml(item.name + ' · ' + item.desc)}" onclick="selectModel(${index})">
            <span class="prov-ico c-${icon}">${providerMark(icon)}</span>
            <span class="model-opt-main">
              <span class="model-opt-name">
                <span>${escapeHtml(item.name)}</span>
              </span>
              ${dockList.some(other => other.name === item.name && other.provider !== item.provider) ? '<span class="model-opt-desc">' + escapeHtml(item.desc) + '</span>' : ''}
            </span>
            <span class="model-check">
              <svg viewBox="0 0 24 24"><path d="M5 13l4 4L19 7"/></svg>
            </span>
          </button>
        `;
      }).join('')}
    </div>

    ${renderDepthPanel(allowed,dockDepth,false)}
  `);
}

function renderDepthPanel(allowed,selected,workspace) {
  const prefix=workspace?'ws-':'';
  const panelId=prefix+'depth-panel', classes=workspace?'info-card ws-card ws-depth-card':'depth-panel';
  const label=DEPTH_LEVELS[selected]?.label || '暂无可用档位';
  const scaleButton=(i,position,only=false)=>{
    const level=DEPTH_LEVELS[i];
    const action=workspace?`data-setting="ws-depth-stop" data-value="${i}"`:`onclick="requestDepthIndex(${i})"`;
    return `<button class="codex-scale-btn ${i===selected?'is-current':''} ${level.isUltra?'is-ultra-lbl':''} ${only?'depth-val-pill only-depth':''}"
      aria-label="${level.label}" aria-pressed="${i===selected}" style="--dot-frac:${position}" ${action}>${only?level.label:level.short}</button>`;
  };
  const unsupported=allowed.length && !allowed.includes(selected);
  const caption=unsupported?`当前模型不支持已选的 ${label}，请重新选择推理档位。`:'';
  if(allowed.length<2){
    const only=allowed[0];
    const value=only>0 ? scaleButton(only,0,true) :
      `<span class="depth-val-pill"><span>${only===0?'自动':'暂无可用档位'}</span></span>`;
    return `<div class="${classes}" id="${panelId}"><div class="depth-head"><span class="depth-title">推理深度</span>${value}</div>
      ${caption?`<div class="depth-caption">${caption}</div>`:''}</div>`;
  }
  const max=allowed.length-1, frac=depthFraction(selected,allowed);
  const optics=sampleDepthOptics(frac,allowed), ultra=!!DEPTH_LEVELS[selected]?.isUltra;
  const style=`--slider-frac:${frac};--beam-mid:${optics.mid};--beam-edge:${optics.edge};--beam-core:${optics.core};--beam-glow:${optics.glow};--ultra-mix:${optics.ultraMix}`;
  return `<div class="${classes}" id="${panelId}" style="${style}">
    <div class="depth-head"><span class="depth-title">推理深度</span>
      <span class="depth-val-pill ${ultra?'is-ultra-pill':''}" id="${prefix}depth-val-pill"><span>${label}</span></span>
    </div>
    <div class="codex-bar-wrap ${ultra?'is-ultra has-ultra-mix':''}" id="${prefix}codex-bar-wrap">
      <div class="codex-bar-aura" aria-hidden="true"></div>
      <div class="codex-slider" id="${prefix}codex-slider" role="slider" tabindex="0"
        aria-label="${workspace?'默认推理深度':'推理强度'}" aria-valuemin="0" aria-valuemax="${max}"
        aria-valuenow="${optics.stop}" aria-valuetext="${unsupported?caption:label}"
        onpointerdown="${workspace?'startWsDepthSliderDrag':'startCodexSliderDrag'}(event)"
        onkeydown="${workspace?'handleWsDepthSliderKey':'handleSliderKey'}(event)">
        <div class="codex-slider-track" aria-hidden="true"><div class="codex-slider-fill">
          <span class="codex-beam-body"></span><span class="codex-beam-ultra"></span><span class="codex-beam-veil"></span>
        </div></div>
        <div class="codex-slider-dots" aria-hidden="true">${allowed.map((i,pos)=>
          `<span class="codex-dot ${pos<optics.stop?'is-lit':''} ${i===selected?'is-current':''}" style="--dot-frac:${pos/max}"></span>`).join('')}</div>
        <div class="codex-slider-thumb" aria-hidden="true"></div>
      </div>
    </div>
    <div class="codex-scale-labels">${allowed.map((i,pos)=>scaleButton(i,pos/max)).join('')}</div>
    <div class="depth-caption"><span>${caption||DEPTH_FOOTNOTE}</span></div>
  </div>`;
}

function updateDepthBar(panel, optics, allowed, selected=optics.nearestIdx) {
  const wrap = panel.querySelector('.codex-bar-wrap');
  if (!wrap || (panel.depthFraction === optics.frac && panel.depthSelected === selected)) return;
  panel.depthFraction = optics.frac;
  panel.depthSelected = selected;
  const slider = wrap.querySelector('.codex-slider');
  const last = allowed.length - 1;
  panel.style.setProperty('--slider-frac', String(optics.frac));
  applyOpticsVars(panel, optics);
  wrap.classList.toggle('has-ultra-mix', optics.ultraMix > 0.005);
  const level = DEPTH_LEVELS[selected];
  const supported=allowed.includes(selected);
  const label=level.label;
  const text=supported?label:`当前模型不支持已选的 ${label}，请重新选择推理档位。`;
  if(slider.getAttribute('aria-valuetext')!==text){
    slider.setAttribute('aria-valuetext',text);
    wrap.classList.toggle('is-ultra', !!level.isUltra);
    const pill = panel.querySelector('.depth-val-pill');
    pill.classList.toggle('is-ultra-pill', !!level.isUltra);
    updateText(pill.firstElementChild, label);
    const previous=panel.querySelector('.codex-scale-btn.is-current');
    previous?.classList.remove('is-current');
    previous?.setAttribute('aria-pressed','false');
    if(supported){
      const current=panel.querySelector('.codex-scale-labels').children[optics.stop];
      current.classList.add('is-current');
      current.setAttribute('aria-pressed','true');
    }
  }
  if(slider.getAttribute('aria-valuenow')!==String(optics.stop))slider.setAttribute('aria-valuenow',String(optics.stop));
  const lastLit = Math.ceil((optics.frac - .04) * last) - 1;
  const currentDot = supported && Math.abs(optics.stop / last - optics.frac) < .055 ? optics.stop : -1;
  if (panel.lastLit !== lastLit || panel.currentDot !== currentDot) {
    slider.querySelectorAll('.codex-dot').forEach((dot,i) => {
      dot.classList.toggle('is-lit', i <= lastLit);
      dot.classList.toggle('is-current', i === currentDot);
    });
    panel.lastLit = lastLit;panel.currentDot = currentDot;
  }
}
function updateCodexSliderVisual(frac,allowed,selected) {
  const panel = document.getElementById('depth-panel');
  if (!panel || allowed.length<2) return;
  const optics = sampleDepthOptics(frac,allowed);
  updateDepthBar(panel,optics,allowed,selected);
  const modelText = document.getElementById('dock-model-label').textContent;
  syncDockDepthShard(document.getElementById('dock-depth-chip'), document.getElementById('dock-model-btn'),
    modelText, dockProvider(), selected===undefined?optics:null);
}

const providerArt = {
  gpt: 'openai.svg', gemini: 'gemini-color.svg', claude: 'claude-color.svg', deepseek: 'deepseek-color.svg'
};
function providerMark(icon) {
  if (typeof providerArt[icon] === 'string') {
    return '<img class="provider-mark mark-' + icon + '" src="providers/' + providerArt[icon] +
      '" alt="" draggable="false" width="24" height="24">';
  }
  return '<svg class="provider-mark" viewBox="0 0 24 24" aria-hidden="true"><use href="#provider-custom"/></svg>';
}

function renderQuotaRingHtml(provider, size = 30) {
  const q = provider?.quota;
  if (!q) return '';
  const has5h = typeof q.fiveHourPct === 'number';
  const rOut = 12.2;
  const cOut = +(2 * Math.PI * rOut).toFixed(2);
  const offOut = +(cOut * (1 - q.weeklyPct / 100)).toFixed(2);
  const outColor = q.weeklyPct >= 80 ? '#ef4444' : q.weeklyPct >= 50 ? '#f59e0b' : '#2ec4b6';

  const rIn = 8.8;
  const cIn = +(2 * Math.PI * rIn).toFixed(2);
  const offIn = has5h ? +(cIn * (1 - q.fiveHourPct / 100)).toFixed(2) : cIn;
  const inColor = has5h && q.fiveHourPct >= 80 ? '#ef4444' : '#2ec4b6';

  const markerDeg = q.weeklyMarkerDeg || 275;
  const iconSize = Math.round(size * 0.40);

  return `
    <svg class="quota-ring-svg" style="width:${size}px;height:${size}px" viewBox="0 0 32 32" aria-hidden="true">
      <!-- 外环底轨（周额度） -->
      <circle cx="16" cy="16" r="${rOut}" fill="none" stroke="var(--border-strong)" stroke-width="2.6" opacity=".65"/>
      <!-- 外环进度（周额度） -->
      <circle cx="16" cy="16" r="${rOut}" fill="none" stroke="${outColor}" stroke-width="2.6"
              stroke-linecap="round"
              stroke-dasharray="${cOut}" stroke-dashoffset="${offOut}"
              transform="rotate(-90 16 16)"/>
      <!-- 白色节奏刻度标 -->
      <g transform="rotate(${markerDeg} 16 16)">
        <line x1="16" y1="2.2" x2="16" y2="5.4" stroke="#ffffff" stroke-width="1.6" stroke-linecap="round"/>
      </g>
      ${has5h ? `
        <!-- 内环底轨与进度（5小时额度） -->
        <circle cx="16" cy="16" r="${rIn}" fill="none" stroke="var(--border-strong)" stroke-width="2.0" opacity=".48"/>
        <circle cx="16" cy="16" r="${rIn}" fill="none" stroke="${inColor}" stroke-width="2.0"
                stroke-linecap="round"
                stroke-dasharray="${cIn}" stroke-dashoffset="${offIn}"
                transform="rotate(-90 16 16)"/>
      ` : ''}
    </svg>
    <span class="quota-ring-center-ico" style="font-size:${iconSize}px">
      ${providerMark(provider.icon)}
    </span>
  `;
}

function renderStatsSubViewHtml(backBtn) {
  const cur = STATS_BY_RANGE[state.statsRange] || STATS_BY_RANGE['7d'];
  const ranges = [
    { id: 'today', label: '当天' },
    { id: '7d',    label: '7天' },
    { id: '30d',   label: '30天' },
    { id: 'all',   label: '全部' }
  ];
  return `
    ${backBtn}
    <div class="row-between" style="padding:0 2px">
      <div class="ctrl-title">运行统计数据</div>
      <span class="ctrl-hint">${cur.label}</span>
    </div>

    <!-- 时间范围切换：当天 · 7天 · 30天 · 全部 -->
    <div class="stats-range-seg" role="tablist" aria-label="统计时间范围">
      ${ranges.map(r => `
        <button class="stats-range-btn ${state.statsRange === r.id ? 'active' : ''}"
                role="tab" aria-selected="${state.statsRange === r.id}"
                onclick="setStatsRange('${r.id}')">${r.label}</button>
      `).join('')}
    </div>

    <!-- 核心指标：任务数、Token 消耗、核验率、平均耗时 -->
    <div class="stat-grid tnum">
      <div class="stat-box">
        <div class="stat-num">${cur.tasks}</div>
        <div class="stat-lbl">完成任务数</div>
        <div class="stat-sub">已登记文件 ${cur.verify}</div>
      </div>
      <div class="stat-box">
        <div class="stat-num">${cur.tokens}</div>
        <div class="stat-lbl">Token 消耗</div>
        <div class="stat-sub">${cur.tokenSub}</div>
      </div>
    </div>

    <div class="info-card" id="token-calendar" style="gap:7px"></div>

    <!-- 常用模型占比 -->
    <div class="info-card">
      <div class="row-between">
        <span class="kv-label">常用模型占比</span>
        <span class="ctrl-hint">${cur.label}</span>
      </div>
      <div class="share-bar">
        ${cur.models.map(m => `<span class="share-seg" style="width:${m.pct}%;background:${m.color}"></span>`).join('')}
      </div>
      <div class="share-list">
        ${cur.models.map(m => `
          <div class="share-row">
            <span class="share-left">
              <span class="share-dot" style="background:${m.color}"></span>
              <span class="share-name">${m.name}</span>
            </span>
            <span class="share-right tnum">
              <span class="share-sub">${m.count}</span>
              <span class="share-pct">${m.pct}%</span>
            </span>
          </div>
        `).join('')}
      </div>
    </div>

    <!-- 推理深度占比 -->
    <div class="info-card">
      <div class="row-between">
        <span class="kv-label">推理深度占比</span>
      </div>
      <div class="share-bar">
        ${cur.depths.map(d => `<span class="share-seg ${d.isUltra ? 'is-ultra-seg' : ''}" style="width:${d.pct}%;${d.isUltra ? '' : 'background:' + d.color}"></span>`).join('')}
      </div>
      <div class="share-list">
        ${cur.depths.map(d => `
          <div class="share-row">
            <span class="share-left">
              <span class="share-dot ${d.isUltra ? 'is-ultra-dot' : ''}" style="${d.isUltra ? '' : 'background:' + d.color}"></span>
              <span class="share-name" style="font-size:11px">${escapeHtml(d.name)}</span>
            </span>
            <span class="share-right tnum">
              <span class="share-pct">${d.pct}%</span>
            </span>
          </div>
        `).join('')}
      </div>
    </div>
  `;
}

function formatDuration(sec) {
  const m = String(Math.floor(sec / 60)).padStart(2, '0');
  const s = String(sec % 60).padStart(2, '0');
  return `${m}:${s}`;
}

function renderTopbarState() {
  const tempBtn = document.getElementById('temp-chat-btn');
  if (tempBtn) {
    tempBtn.classList.toggle('temp-on', state.tempChat);
    tempBtn.setAttribute('aria-pressed', state.tempChat ? 'true' : 'false');
    tempBtn.title = state.tempChat ? '临时聊天已开启（不计入历史）· 点击关闭' : '开启临时聊天（不计入历史会话）';
  }
}

function autoResizeInput() {
  const el = document.getElementById('prompt-input');
  el.style.height = 'auto';
  el.style.height = Math.min(el.scrollHeight, 100) + 'px';
}

function showToast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  showTransient(el,true);
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => showTransient(el,false),2200);
}

function openUltraWarningModal(provider,id) {
  const settings = state.controlSubView === 'ws-default-model';
  const route = connectedApiRoute(provider);
  const revision = info.catalog?.providers?.[provider]?.revision;
  const task = screen.task, agent = currentCustomAgent().id;
  const mode = provider==='chatgpt' ? '调用 Codex 原生 Ultra。' : '请求 xHigh，鼓励可用的子代理协作。';
  const layer = sheet('启用 Ultra 推理？', `
    <div class="ultra-head">
      <svg aria-hidden="true" viewBox="0 0 212 136"><use href="#brand-prism-mark"/></svg>
      <div><h2>Ultra 推理</h2><p>${escapeHtml(modelDisplayName(provider,id))}</p></div>
    </div>
    <p class="ultra-note" id="ultra-note">${mode}<br>可能增加等待时间和用量。</p>
    <div class="modal-actions">
      <button type="button" class="btn-ghost" data-sheet-close>取消</button>
      <button type="button" class="btn-primary" data-confirm>启用 Ultra</button>
    </div>`, {
    position:'center',role:'alertdialog',keepModelMenu:true,
    prepare(root) {
      root.classList.add('ultra-confirm');
      root.querySelector('.sheet-head').remove();
      root.querySelector('.sheet-box').setAttribute('aria-describedby','ultra-note');
    }
  });
  layer.querySelector('[data-confirm]').onclick = () => {
    if (sheetStack.at(-1)?.layer!==layer) return;
    closeSheet();
    const sameTarget = settings ?
      state.controlSubView==='ws-default-model' && sameModel(selectedChoice(),provider,id) :
      dockModelSelected(provider,id) && task?.id===screen.task?.id && task?.attempt===screen.task?.attempt && agent===currentCustomAgent().id;
    if (!sameTarget || connectedApiRoute(provider)!==route || info.catalog?.providers?.[provider]?.revision!==revision ||
        !modelDepthIndices(provider,id).includes(depthIndex('ultra'))) {
      showToast('模型配置已变化，请重新选择推理档位');
      return;
    }
    applyEffort('ultra',provider,id);
  };
}
