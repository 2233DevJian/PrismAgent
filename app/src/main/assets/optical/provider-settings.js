'use strict';

const providerDescriptions = {
  chatgpt: 'Codex CLI',
  gemini: 'Google Antigravity CLI',
  claude: 'Anthropic Messages API',
  deepseek: 'DeepSeek API',
  custom: 'OpenAI 或 Anthropic 兼容协议'
};
const providerShortNames = {chatgpt:'ChatGPT', gemini:'Gemini', claude:'Claude', deepseek:'DeepSeek', custom:'自定义'};
const providerPlus = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14"/></svg>';
const modelRequests = new Map();
const discoveryMessages = new Map();
const discoveryContexts = new Map();
const modelListKeys = new WeakMap();
const modelPageSize = 40;
let modelRequestNumber = 0;

function providerById(id) { return providerList.find(p => p.id === id); }
function sameModel(choice, provider, id) {
  return choice?.provider === provider && modelFamilyId(provider,choice.model)===modelFamilyId(provider,id);
}
function pinnedSlot(provider, id) { return catalogSlots().findIndex(item => sameModel(item, provider, id)); }
function selectedChoice() { return info.catalog?.selected || defaultChoice; }

function discoveryContext(id){
  const provider=info.catalog?.providers?.[id];
  return JSON.stringify([providerStatus(providerById(id)),provider?.address,provider?.protocol,provider?.hasKey]);
}
function clearDiscovery(id){
  discoveryContexts.delete(id);discoveryMessages.delete(id);modelRequests.delete(id);
}
function reconcileDiscovery(){
  for(const [id,context] of discoveryContexts)if(context!==discoveryContext(id))clearDiscovery(id);
}

function providerStatus(p) {
  if (p.type !== 'oauth') return info.catalog?.providers?.[p.id] ? (providerReady(p.id) ? '已配置' : '待配置') : '待检查';
  const signedIn = p.id === 'chatgpt' ? screen.signedIn : info.googleSignedIn;
  return signedIn == null ? '待检查' : signedIn ? '已登录' : '未登录';
}

function providerIcon(p, size = '') {
  return '<span class="pv-logo ' + size + '" aria-hidden="true">' + providerMark(p.icon) + '</span>';
}
function statusPill(p) {
  return '<span class="pv-status' + (providerReady(p.id) ? ' on' : '') + '">' + providerStatus(p) + '</span>';
}
function providerSlotIcon(slot) {
  const p = slot && providerById(slot.provider);
  return p ? providerIcon(p, 'sm') : '<span class="pv-plus" aria-hidden="true">' + providerPlus + '</span>';
}
function providerGroup(label, providers) {
  const rows = providers.map(p => '<button class="pv-row pv-' + p.icon + '" data-provider-action="detail" data-provider="' + p.id + '">' +
    providerIcon(p) + '<span class="pv-row-name">' + p.name + '</span><span class="pv-status"></span><i class="ws-chevron" aria-hidden="true"></i></button>');
  return '<section class="pv-section"><h3 class="pv-label">' + label + '</h3><div class="pv-card">' + rows.join('') + '</div></section>';
}

function renderProviderSettingsHtml(backBtn) {
  const p = providerById(state.activeProviderId);
  if (!p) {
    return backBtn + '<div class="pv-page">' +
      providerGroup('官方订阅', providerList.filter(item => item.type === 'oauth')) +
      providerGroup('API', providerList.filter(item => item.type !== 'oauth')) + '</div>';
  }
  // Keep this shell stable. Native account, quota and catalog updates patch only the regions below.
  return (backBtn ? '<button class="subview-back" onclick="back()">‹ 返回模型提供商</button>' : '') +
    '<div class="pv-page"><section class="pd-hero pv-' + p.icon + '"><div class="pd-id">' + providerIcon(p, 'lg') +
    '<div class="pd-id-text"><div class="pd-name-row"><strong class="pd-name">' + providerShortNames[p.id] + '</strong>' +
    '<span id="provider-status"></span></div><span class="pd-via">' + providerDescriptions[p.id] + '</span></div></div><div id="provider-auth"></div></section>' +
    (p.id === 'custom' ? '<div class="pv-card"><button type="button" class="pv-row pv-custom" data-provider-action="model-settings">' +
      '<span class="pv-logo">' + settingIcon('operate') + '</span><span class="pv-row-name">模型设置</span><i class="ws-chevron" aria-hidden="true"></i></button></div>' :
      p.type !== 'oauth' ? '<section class="pv-section"><h3 class="pv-label">连接</h3><div class="pv-card" id="provider-connection"></div></section>' : '') +
    (p.id === 'chatgpt' ? '<section class="pv-section"><h3 class="pv-label">订阅额度</h3><div id="provider-quota"></div></section>' : '') +
    '<section class="pv-section"><h3 class="pv-label"><span>可用模型</span><span class="tnum" id="provider-model-count"></span></h3>' +
    '<div class="pv-card"><div class="pd-tools"><input class="pd-search" type="search" id="provider-search" aria-label="搜索本提供商模型" placeholder="搜索模型名称或 ID" autocomplete="off" spellcheck="false">' +
    '<button class="pd-fetch" data-provider-action="fetch" id="provider-fetch" aria-label="获取模型" title="获取模型"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 12a8 8 0 1 1-2.34-5.66M20 4v5h-5"/></svg></button></div>' +
    '<div class="pd-message" role="status" id="provider-fetch-message" hidden></div><div class="pd-models" id="provider-model-list"></div></div></section></div>';
}

function renderProviderAccount(p) {
  const oauth = p.type === 'oauth', linked = providerReady(p.id);
  const chatgpt = p.id === 'chatgpt';
  const busy = chatgpt && screen.busy && !screen.login;
  const description = busy ? '请在本轮结束后登录。' : p.id === 'gemini' ? info.googleStatus : '';
  const label = oauth ? (chatgpt && screen.login ? '继续账号授权' : linked ? '重新登录' : '使用个人账号登录') :
    linked ? '管理连接与手动模型' : p.id === 'custom' ? '配置连接' : '配置 API Key';
  return '<button class="pd-action' + (linked ? '' : ' primary') + '" data-provider-action="' + (oauth ? 'login' : 'config') +
    '"' + (busy ? ' disabled' : '') + '>' + label + '</button>' +
    (description ? '<p class="pd-account-note" role="status">' + escapeHtml(description) + '</p>' : '');
}

function providerConnection(p) {
  const data = info.catalog?.providers?.[p.id];
  const key = data?.hasKey === true ? '已保存' : data?.hasKey === false ? '未设置' : '请在连接设置中查看';
  return '<div class="pd-kv"><span class="pd-kv-key">API Key</span><span class="pd-kv-val">' + key + '</span></div>';
}

const cmDefaults = {
  displayName: '',
  effort: null,
  topP: null,
  temperature: null,
  contextLimit: '',
  maxOutputTokens: ''
};
const customModelUi = {
  ...cmDefaults, model:'', revision:null, saveTimer:0,
  pending:new Map(), ping:null, latencyMs:null, pingError:''
};
function customProvider() { return info.catalog?.providers?.custom; }
function savedCustomOptions(model) {
  const data=customProvider(), pending=customModelUi.pending.get(model);
  if(pending && pending.revision===data?.revision)return pending.options;
  return data?.options && Object.hasOwn(data.options,model) ? data.options[model] : {};
}
function customEffort(model) {
  const data=customProvider();
  if(data?.protocol!=='openai')return 'default';
  return savedCustomOptions(model).effort || (data.reasoningModels?.includes(model)?'medium':'default');
}
function customOptions(model) {
  const value = savedCustomOptions(model);
  return {...cmDefaults, ...value, contextLimit:String(value.contextLimit || ''),
    maxOutputTokens:String(value.maxOutputTokens || '')};
}
function customModelTitle(id) {
  const alias = modelDisplayName('custom',id);
  return alias === id ? id : id + ' · ' + alias;
}
function customModelRequestId(){ return 'cm-' + (++modelRequestNumber); }

function saveCustomOptions(model, options) {
  const request = {model, revision:customProvider().revision, requestId:customModelRequestId(), options};
  customModelUi.pending.set(model,request);
  nativeAction('customModelSave',request);
}
function flushCustomModelSave() {
  const ui = customModelUi;
  if (!ui.saveTimer) return;
  clearTimeout(ui.saveTimer);
  ui.saveTimer = 0;
  if (ui.revision !== customProvider()?.revision || !providerModels('custom').includes(ui.model)) {
    showToast('连接或模型已更改，请重新设置');
    return;
  }
  const options = {};
  if (ui.displayName.trim()) options.displayName = ui.displayName.trim();
  if (ui.effort) options.effort = ui.effort;
  if (ui.topP !== null) options.topP = ui.topP;
  if (ui.temperature !== null) options.temperature = ui.temperature;
  if (Number(ui.contextLimit)) options.contextLimit = Number(ui.contextLimit);
  if (Number(ui.maxOutputTokens)) options.maxOutputTokens = Number(ui.maxOutputTokens);
  const stored = customOptions(ui.model);
  if (Object.keys(cmDefaults).every(key=>String(options[key] ?? cmDefaults[key]) === String(stored[key]))) return;
  saveCustomOptions(ui.model,options);
}

function scheduleCustomModelSave(immediate) {
  clearTimeout(customModelUi.saveTimer);
  customModelUi.saveTimer = setTimeout(flushCustomModelSave,300);
  if (immediate) flushCustomModelSave();
}

function finishCustomModelSave(data) {
  const ui = customModelUi;
  if (data.revision !== customProvider()?.revision || ui.pending.get(data.model)?.requestId !== data.requestId) return;
  ui.pending.delete(data.model);
  if (!data.ok) {
    showToast(data.message || '未能保存模型设置');
    renderModelPopover();
    if (state.controlSubView==='ws-default-model')refreshDrawer();
  }
  if (data.model === ui.model && state.controlSubView === 'custom-model-settings')
    refreshCustomModelForm(providerPanel(), !data.ok && !ui.saveTimer);
}

document.addEventListener('visibilitychange',()=>{ if (document.hidden) flushCustomModelSave(); });

function customModelHasChanges() {
  return Boolean(
    customModelUi.displayName.trim() ||
    customModelUi.effort !== null ||
    customModelUi.topP !== null ||
    customModelUi.temperature !== null ||
    (customModelUi.contextLimit !== '' && customModelUi.contextLimit !== '0') ||
    customModelUi.maxOutputTokens !== ''
  );
}

function renderCustomModelConnectionHtml() {
  const data = info.catalog?.providers?.custom;
  const unknown = '请在连接设置中查看';
  const addr = data?.address === undefined ? unknown : (data.address || '未设置');
  const proto = data?.address === undefined
    ? unknown
    : (!data.address ? '未设置' : ({openai: 'OpenAI', anthropic: 'Anthropic'})[data.protocol] || 'OpenAI');
  const ready = data?.localWithoutKey === true || data?.hasKey === true;
  const unset = data?.hasKey === false && !data?.localWithoutKey;
  const keyLabel = data?.localWithoutKey ? '免密钥' : ready ? '就绪' : unset ? '未设置' : '待检查';
  const pillCls = ready ? 'is-ready' : unset ? 'is-unset' : 'is-pending';

  const ms = customModelUi.latencyMs;
  const probing = !!customModelUi.ping;
  const latencyCls = !ready
    ? 'is-idle'
    : probing
      ? 'is-probing'
      : ms === null ? 'is-idle' : (ms < 250 ? 'is-good' : ms < 600 ? 'is-mid' : 'is-slow');
  const latencyText = !ready ? '-- ms' : probing ? '测速中' :
    ms !== null ? ms + ' ms' : customModelUi.pingError ? '测速失败' : '点击测速';

  return '<div class="pd-kv"><span class="pd-kv-key">接口地址</span><span class="pd-kv-val">' + escapeHtml(addr) + '</span></div>' +
    '<div class="pd-kv"><span class="pd-kv-key">协议</span><span class="pd-kv-val">' + escapeHtml(proto) + '</span></div>' +
    '<div class="pd-kv cm-key-row"><span class="pd-kv-key">API Key</span>' +
    '<span class="cm-conn-cluster">' +
      '<span class="cm-ready-pill ' + pillCls + '"><span class="cm-ready-dot" aria-hidden="true"></span><span>' + keyLabel + '</span></span>' +
      '<button type="button" class="cm-latency-chip ' + latencyCls + '" data-cm-action="ping"' + (ready && !probing ? '' : ' disabled') +
        ' aria-label="模型列表响应时间 ' + escapeHtml(latencyText) + '" title="测量模型列表接口的响应时间">' +
        '<span class="cm-sig-bars" aria-hidden="true"><i></i><i></i><i></i></span>' +
        '<span class="tnum">' + escapeHtml(latencyText) + '</span>' +
      '</button>' +
    '</span></div>';
}

function renderCustomModelRangeField(opts) {
  const {field, id, label, desc, min, max, step, fallback, ticks, toneCls = ''} = opts;
  return '<div class="cm-field">' +
    '<div class="cm-field-top">' +
      '<span class="cm-field-title">' + label + '</span>' +
      '<input class="cm-num-input tnum" id="' + id + '-num" aria-label="' + label + '数值" data-cm-num="' + field + '" type="number" min="' + min + '" max="' + max + '" step="any" inputmode="decimal" placeholder="默认">' +
    '</div>' +
    '<p class="cm-field-desc">' + escapeHtml(desc) + '</p>' +
    '<div class="cm-slider-box">' +
      '<div class="cm-range-wrap ' + toneCls + ' is-default" data-cm-wrap="' + field + '">' +
        '<div class="cm-range-track" aria-hidden="true"><span class="cm-range-fill"></span></div>' +
        '<button type="button" role="slider" class="cm-range" id="' + id + '-range" data-cm-range="' + field + '" data-step="' + step + '" aria-valuemin="' + min + '" aria-valuemax="' + max + '" aria-valuenow="' + fallback + '" aria-label="' + label + '"></button>' +
      '</div>' +
      '<div class="cm-ticks tnum">' + ticks.map(t => '<span>' + escapeHtml(t) + '</span>').join('') + '</div>' +
    '</div>' +
  '</div>';
}

function renderCustomModelLimitField(opts) {
  const {field, id, label, desc, placeholder, unit, min, max, step, presets = []} = opts;
  const presetHtml = presets.length
    ? '<div class="cm-presets" role="group" aria-label="' + label + '快捷选项">' +
        presets.map(([pv,pl])=>'<button type="button" class="cm-preset-btn tnum" data-cm-preset="' + field + '" data-value="' + pv + '">' + pl + '</button>').join('') +
      '</div>'
    : '';

  return '<div class="cm-field">' +
    '<label class="cm-field-title" for="' + id + '">' + label + '</label>' +
    '<p class="cm-field-desc">' + escapeHtml(desc) + '</p>' +
    '<div class="cm-limit-row">' +
      '<div class="cm-unit-box">' +
        '<input class="cm-unit-input tnum" id="' + id + '" data-cm-field="' + field + '" type="number" min="' + min + '" max="' + max + '" step="' + step + '" inputmode="numeric" placeholder="' + placeholder + '">' +
        '<span class="cm-unit-sfx">' + unit + '</span>' +
      '</div>' +
      presetHtml +
    '</div>' +
  '</div>';
}

// Stable markup keeps the focused input, composing text and native range drag through readbacks.
function renderCustomModelSettingsHtml(backBtn) {
  const header = backBtn ? '<button class="subview-back" onclick="back()">‹ 返回自定义模型提供商</button><h2 class="ws-title">模型设置</h2>' : '';
  return header + '<div class="pv-page cm-page">' +
    '<section class="pv-section">' +
      '<h3 class="pv-label"><span>连接状态</span></h3>' +
      '<div class="pv-card" id="cm-connection-card"></div>' +
    '</section>' +
    '<section class="pv-section">' +
      '<h3 class="pv-label"><span>自定义</span><button type="button" class="cm-reset-btn" id="cm-reset-btn" data-cm-action="reset" hidden>恢复默认</button></h3>' +
      '<div class="pv-card cm-card">' +
        '<button type="button" class="cm-model-select" data-cm-action="choose" aria-haspopup="dialog">' +
          '<span class="cm-field-title">编辑模型</span><span class="pd-kv-val"></span><i class="ws-chevron" aria-hidden="true"></i>' +
        '</button>' +
        (customProvider()?.protocol==='openai' ? '<button type="button" class="cm-model-select" role="switch" aria-checked="false" data-cm-action="effort">' +
          '<span class="cm-field-title">支持推理深度调节</span><span class="switch" aria-hidden="true"></span></button>' : '') +
        '<div class="cm-field">' +
          '<label class="cm-field-title" for="cm-display-name">自定义模型名称</label>' +
          '<p class="cm-field-desc">用于对话和模型选单。提供商目录显示原始 ID，智能体名称单独设置。</p>' +
          '<input class="cm-input" id="cm-display-name" data-cm-field="displayName" type="text" maxlength="48" placeholder="留空则沿用原始模型 ID" autocomplete="off" spellcheck="false">' +
        '</div>' +
        renderCustomModelRangeField({
          field: 'topP', id: 'cm-top-p', label: 'Top P',
          desc: '核采样概率阈值（0.0 – 1.0）。数值越小输出越集中稳定，留空则沿用服务端默认。',
          min: 0, max: 1, step: 0.05, fallback: 1, ticks: ['0', '0.5', '1.0']
        }) +
        renderCustomModelRangeField({
          field: 'temperature', id: 'cm-temp', label: '温度',
          desc: '控制回复的随机性与发散程度（0.0 – 2.0）。数值越低越严谨确定，越高越具创造性。',
          min: 0, max: 2, step: 0.05, fallback: 1, ticks: ['0 严谨', '1.0 均衡', '2.0 发散'],
          toneCls: 'is-temp'
        }) +
        renderCustomModelLimitField({
          field: 'contextLimit', id: 'cm-context-limit', label: '上下文消息限制',
          desc: '按条数选取最近的历史消息。留空或设为 0 时，使用 Prism 保留的历史（最多 32 轮）。',
          placeholder: '不限', unit: '条', min: 0, max: 999, step: 1,
          presets: [['', '不限'], ['10', '10'], ['20', '20'], ['50', '50']]
        }) +
        renderCustomModelLimitField({
          field: 'maxOutputTokens', id: 'cm-max-tokens', label: '最大输出 Token 数',
          desc: customProvider()?.protocol === 'anthropic' ? '单次回复的 Token 上限。留空时使用 4096。' :
            '单次回复的 Token 上限。留空则沿用服务端默认。',
          placeholder: '默认', unit: 'Tokens', min: 1, max: 1048576, step: 1
        }) +
      '</div>' +
    '</section>' +
  '</div>';
}

function syncCustomModelControls(panel) {
  if (!panel) return;
  const resetBtn = panel.querySelector('#cm-reset-btn');
  if (resetBtn) resetBtn.hidden = !customModelHasChanges();
  for (const field of ['contextLimit', 'maxOutputTokens']) {
    const val = String(customModelUi[field] ?? '');
    const normalized = field === 'contextLimit' && val === '0' ? '' : val;
    for (const btn of panel.querySelectorAll('[data-cm-preset="' + field + '"]')) {
      const on = btn.dataset.value === normalized;
      btn.classList.toggle('active', on);
      btn.setAttribute('aria-pressed', String(on));
    }
  }
}

function syncCustomModelRange(panel, field, force = false, raw = customModelUi[field]) {
  if (!panel) return;
  const cfg = field === 'topP' ? {min: 0, max: 1, fallback: 1} : {min: 0, max: 2, fallback: 1};
  const wrap = panel.querySelector('[data-cm-wrap="' + field + '"]');
  const range = panel.querySelector('[data-cm-range="' + field + '"]');
  const num = panel.querySelector('[data-cm-num="' + field + '"]');
  if (!wrap || !range || !num) return;
  if (!force && range.classList.contains('is-dragging')) return;
  const isDefault = raw === null || raw === '';
  const val = isDefault ? cfg.fallback : Math.min(cfg.max, Math.max(cfg.min, Number(raw)));
  const ratio = (val - cfg.min) / (cfg.max - cfg.min);
  wrap.classList.toggle('is-default', isDefault);
  wrap.style.setProperty('--ratio', ratio.toFixed(4));
  range.setAttribute('aria-valuenow',val);
  range.setAttribute('aria-valuetext',isDefault?'默认':String(val));
  if (force || document.activeElement !== num) num.value = isDefault ? '' : String(val);
}

function commitCustomRange(slider, value) {
  const field = slider.dataset.cmRange, panel = slider.closest('.cm-page');
  customModelUi[field] = value;
  syncCustomModelRange(panel,field,true);
  syncCustomModelControls(panel);
  scheduleCustomModelSave(true);
}

document.addEventListener('pointerdown',event=>{
  const slider = event.target.closest('[data-cm-range]');
  if (!slider || slider.disabled || event.isPrimary === false || event.button !== 0) return;
  event.preventDefault();
  slider.focus({preventScroll:true});
  const {model,revision} = customModelUi;
  const panel = slider.closest('.cm-page'), field = slider.dataset.cmRange;
  const max = Number(slider.getAttribute('aria-valuemax')), step = Number(slider.dataset.step);
  const valueAt = ratio => Number((Math.round(ratio*max/step)*step).toFixed(2));
  slider.setPointerCapture(event.pointerId);
  slider.classList.add('is-dragging');
  const release = trackSliderPreview(slider,event,ratio=>syncCustomModelRange(panel,field,true,valueAt(ratio)),10);
  function end(e) {
    if (e.pointerId !== event.pointerId) return;
    const value = valueAt(release(e));
    slider.onpointermove = slider.onpointerup = slider.onpointercancel = slider.onlostpointercapture = null;
    slider.classList.remove('is-dragging');
    if (e.type==='pointerup' && model===customModelUi.model && revision===customModelUi.revision &&
        state.controlSubView==='custom-model-settings' && !slider.disabled) commitCustomRange(slider,value);
    else syncCustomModelRange(panel,field,true);
  }
  slider.onpointerup = slider.onpointercancel = slider.onlostpointercapture = end;
});

document.addEventListener('keydown',event=>{
  const slider = event.target.closest('[data-cm-range]');
  if (!slider || slider.disabled) return;
  const max = Number(slider.getAttribute('aria-valuemax')), step = Number(slider.dataset.step);
  const current = Number(slider.getAttribute('aria-valuenow'));
  const value = {Home:0,End:max,ArrowLeft:current-step,ArrowDown:current-step,ArrowRight:current+step,ArrowUp:current+step}[event.key];
  if (value === undefined) return;
  event.preventDefault();
  commitCustomRange(slider,Number(Math.min(max,Math.max(0,value)).toFixed(2)));
});

function refreshCustomModelForm(panel, force = false) {
  const form = panel?.querySelector('.cm-page');
  if (!form) return;
  const ui = customModelUi, revision = customProvider()?.revision, models = providerModels('custom');
  if (revision !== ui.revision || !models.includes(ui.model)) {
    flushCustomModelSave();
    if (revision !== ui.revision) {
      for(const [id,request] of ui.pending)if(request.revision!==revision)ui.pending.delete(id);
      ui.ping = ui.latencyMs = null;
      ui.pingError = '';
      ui.revision = revision;
    }
    const selected = selectedChoice();
    ui.model = selected.provider === 'custom' && models.includes(selected.model) ? selected.model : models[0] || '';
    force = true;
  }
  force ||= form.dataset.model !== ui.model;
  form.dataset.model = ui.model;
  if (!ui.saveTimer) Object.assign(ui,customOptions(ui.model));
  setSlotHtml(form.querySelector('#cm-connection-card'), renderCustomModelConnectionHtml());
  updateText(form.querySelector('.cm-model-select .pd-kv-val'),ui.model ? customModelTitle(ui.model) : '请先获取或添加模型');
  const toggle=form.querySelector('[data-cm-action="effort"]');
  if(toggle){
    const on=!!ui.model && customEffort(ui.model)!=='default';
    toggle.setAttribute('aria-checked',String(on));
    toggle.querySelector('.switch').classList.toggle('on',on);
  }
  const disabled = !ui.model || !Number.isSafeInteger(revision);
  for (const control of form.querySelectorAll('.cm-card input,.cm-card button,#cm-reset-btn')) control.disabled = disabled;
  for (const field of form.querySelectorAll('[data-cm-field]')) {
    const value = ui[field.dataset.cmField];
    if ((force || document.activeElement !== field) && field.value !== value) field.value = value;
  }
  syncCustomModelRange(form,'topP',force);
  syncCustomModelRange(form,'temperature',force);
  syncCustomModelControls(form);
}

function openCustomModelEditorPicker() {
  flushCustomModelSave();
  sheet('选择要编辑的模型',
    '<div class="provider-picker cm-model-picker"><input class="pd-search" type="search" aria-label="搜索自定义模型" ' +
    'placeholder="搜索模型名称或 ID" autocomplete="off" spellcheck="false"><div class="picker-results"></div></div>',
    {prepare(root){
      root.classList.add('pv-sheet');
      refreshCustomEditorPicker(root.querySelector('.cm-model-picker'));
    }});
}

function refreshCustomEditorPicker(picker) {
  const results = picker.querySelector('.picker-results');
  const query = picker.querySelector('input').value.trim().toLowerCase();
  const limit = Number(results.dataset.custom) || modelPageSize;
  if (!modelViewChanged(results,JSON.stringify([query,limit,customModelUi.model]))) return;
  const matches = providerModels('custom').filter(id=>modelMatchesSearch('custom',id,query));
  const rows = matches.slice(0,limit).map(id=>{
    const chosen = id === customModelUi.model;
    return '<button type="button" class="provider-option' + (chosen ? ' chosen' : '') +
      '" data-cm-action="edit" data-model="' + escapeHtml(id) + '" aria-pressed="' + chosen + '">' +
      '<span>' + escapeHtml(customModelTitle(id)) + '</span></button>';
  }).join('');
  setSlotHtml(results,rows ? '<div class="pv-sheet-items">' + rows + moreModelsButton(matches.length,limit,'custom') +
    '</div>' : '<div class="kv-sub">没有匹配的模型</div>');
}

function triggerCustomModelPing() {
  const ui = customModelUi;
  if (ui.ping || !Number.isSafeInteger(ui.revision)) return;
  ui.ping = customModelRequestId();
  nativeAction('customModelPing',{requestId:ui.ping,revision:ui.revision});
  refreshProviderSettings();
}

function finishCustomModelPing(data) {
  const ui = customModelUi;
  if (data.revision !== customProvider()?.revision || !ui.ping || ui.ping !== data.requestId) return;
  ui.ping = null;
  ui.latencyMs = data.ok && Number.isFinite(data.latencyMs) ? data.latencyMs : null;
  ui.pingError = ui.latencyMs === null ? data.message || '测速失败，请重试' : '';
  if (state.controlSubView === 'custom-model-settings') {
    if (ui.pingError) showToast(ui.pingError);
    refreshProviderSettings();
  }
}

function providerQuota() {
  const windows = screen.signedIn ? screen.windows || [] : [];
  const meters = [[10080, '本周已用'], [300, '5 小时已用']].map(([mins, label]) => {
    const w = windows.find(item => item.mins === mins && Number.isFinite(item.pct));
    if (!w) return '';
    const pct = Math.min(100, Math.max(0, w.pct));
    const reset = w.reset ? new Date(w.reset * 1000).toLocaleString('zh-CN', {month:'numeric', day:'numeric', hour:'2-digit', minute:'2-digit'}) + ' 重置' : '';
    return '<div class="pd-meter"><div class="pd-meter-head"><span>' + label + '</span><strong>' + pct + '<small>%</small></strong></div>' +
      '<div class="pd-bar' + (pct >= 60 ? ' mid' : '') + '"><i style="width:' + pct + '%"></i></div>' +
      (reset ? '<span class="pd-reset">' + escapeHtml(reset) + '</span>' : '') + '</div>';
  }).join('');
  return meters ? '<div class="pd-quota">' + meters + '</div>' : '<div class="pv-card pd-quota-empty">尚未收到官方用量回报</div>';
}

function providerPanel(){
  return workspaceSession?.layer?.querySelector('.ws-screen-body') ||
    document.getElementById(state.controlSubView === 'custom-model-settings' ? 'drawer-model-settings' : state.activeProviderId ? 'drawer-provider' : 'drawer-subpage');
}
function refreshProviderOverview(panel) {
  for (const row of panel.querySelectorAll('.pv-row')) {
    const status = row.querySelector('.pv-status'), p = providerById(row.dataset.provider);
    updateText(status, providerStatus(p));
    status.classList.toggle('on', providerReady(p.id));
  }
}
function refreshProviderSettings() {
  const p = providerById(state.activeProviderId);
  const panel=providerPanel();
  const field=id=>panel?.querySelector('#'+id);
  if (state.controlSubView === 'custom-model-settings') refreshCustomModelForm(panel);
  if (!p && state.controlSubView === 'providers' && panel) refreshProviderOverview(panel);
  if (p && field('provider-model-list')) {
    setSlotHtml(field('provider-status'), statusPill(p));
    setSlotHtml(field('provider-auth'), renderProviderAccount(p));
    const names = providerModels(p.id);
    const connection = field('provider-connection');
    if (connection) setSlotHtml(connection, providerConnection(p));
    updateText(field('provider-model-count'), String(names.length));
    const loading = modelRequests.has(p.id);
    const needsConfig = p.type !== 'oauth' && !providerReady(p.id);
    const runtimeBusy = p.id === 'chatgpt' && screen.busy;
    const fetch = field('provider-fetch');
    fetch.disabled = loading || needsConfig || runtimeBusy;
    fetch.setAttribute('aria-busy', String(loading));
    fetch.setAttribute('aria-label', loading ? '正在获取模型' : '获取模型');
    const hint = needsConfig ? '保存连接后可获取模型。' : runtimeBusy ? '本轮结束后可获取模型。' : '';
    const message = loading ? '正在获取模型列表…' : hint || discoveryMessages.get(p.id) || '';
    const status = field('provider-fetch-message');
    updateText(status, message);
    status.hidden = !message;
    refreshProviderModelList(p);
    if (p.id === 'chatgpt') setSlotHtml(field('provider-quota'), providerQuota());
  }
  const picker = sheetStack.at(-1)?.layer.querySelector('.provider-picker');
  if (picker?.matches('.cm-model-picker')) refreshCustomEditorPicker(picker);
  else if (picker) refreshProviderPicker(picker);
}

function moreModelsButton(count, limit, provider) {
  if (count <= limit) return '';
  return '<button class="pd-more" data-provider-action="more" data-provider="' + provider + '">再显示 ' +
    Math.min(count - limit, modelPageSize) + ' 个模型</button>';
}

// Native publishes catalog snapshots atomically. Search and screen updates can reuse the snapshot
// without serializing every model ID, including IDs beyond the current page.
function modelViewChanged(container, key) {
  const previous = modelListKeys.get(container);
  if (previous?.catalog === info.catalog && previous?.key === key) return false;
  modelListKeys.set(container, {catalog:info.catalog, key});
  return true;
}

function refreshProviderModelList(p) {
  const panel=providerPanel(), list=panel.querySelector('#provider-model-list');
  const query = panel.querySelector('#provider-search').value.trim().toLowerCase();
  const slots = catalogSlots(), current = selectedChoice(), names = providerModels(p.id);
  const limit = Number(list.dataset[p.id]) || modelPageSize;
  const ready = providerReady(p.id);
  if (!modelViewChanged(list, JSON.stringify([p.id, query, limit, ready]))) return;
  const matches = query ? names.filter(id => modelMatchesSearch(p.id,id,query)) : names;
  const rows = matches.slice(0, limit).map(id => {
    const name = escapeHtml(p.id === 'custom' ? id : modelDisplayName(p.id,id));
    return '<div class="pd-model" data-model="' + escapeHtml(id) + '"><button class="pd-model-name" data-provider-action="use" title="' +
      name + '">' + name + '</button><button class="pd-pin"></button></div>';
  }).join('');
  const empty = query ? '没有匹配的模型' : ready ? '尚无可用模型，请获取模型' :
    p.type === 'oauth' ? '登录后可获取模型' : '保存连接后可获取模型';
  setSlotHtml(list, rows ? rows + moreModelsButton(matches.length, limit, p.id) :
    '<div class="pd-empty"><span class="pd-empty-art"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3 4.5 7.2v9.6L12 21l7.5-4.2V7.2Z"/><path d="M4.5 7.2 12 11.5l7.5-4.3M12 11.5V21"/></svg></span><strong>' +
    empty + '</strong></div>');
  for (const row of list.querySelectorAll('.pd-model')) {
    const id = row.dataset.model, active = sameModel(current, p.id, id);
    const index = slots.findIndex(slot => sameModel(slot, p.id, id));
    const pin = row.lastElementChild, use = row.firstElementChild;
    if (row.classList.contains('is-current') !== active || !use.hasAttribute('aria-pressed')) {
      row.classList.toggle('is-current', active);
      use.setAttribute('aria-pressed', String(active));
    }
    if (pin.dataset.slot === String(index)) continue;
    pin.dataset.slot = String(index);
    pin.classList.toggle('on', index >= 0);
    pin.dataset.providerAction = index >= 0 ? 'move-slot' : 'pin';
    if (index >= 0) pin.setAttribute('aria-haspopup', 'dialog');
    else pin.removeAttribute('aria-haspopup');
    const name = p.id === 'custom' ? id : modelDisplayName(p.id,id);
    pin.setAttribute('aria-label', index >= 0 ? '调整 ' + name + ' 的槽位 ' + (index + 1) : '将 ' + name + ' 加入快捷槽位');
    setSlotHtml(pin, index >= 0 ? String(index + 1) : providerPlus);
  }
}

function requestProviderModels(p) {
  if (modelRequests.has(p.id) || providerPanel()?.querySelector('#provider-fetch')?.disabled) return;
  const requestId = 'models-' + (++modelRequestNumber);
  discoveryContexts.set(p.id,discoveryContext(p.id));
  modelRequests.set(p.id, requestId);
  discoveryMessages.delete(p.id);
  refreshProviderSettings();
  nativeAction('providerModels', {provider:p.id, requestId});
}

function finishProviderModels(data) {
  if (!data || !modelRequests.has(data.provider) || modelRequests.get(data.provider) !== data.requestId) return;
  modelRequests.delete(data.provider);
  discoveryMessages.set(data.provider, data.message || (data.ok ? '已更新模型列表。' : '获取失败，请重试。'));
  if ((drawer || workspaceSession?.layer) && state.controlSubView === 'providers') refreshProviderSettings();
}

function actOnModel(p, modelId, use) {
  if (!providerModels(p.id).includes(modelId)) return;
  const slot = pinnedSlot(p.id, modelId);
  if (slot >= 0) {
    if (use) {
      if (!sameModel(selectedChoice(), p.id, modelId)) nativeAction('providerSelect', {provider:p.id, model:modelId});
    } else if (catalogSlots().filter(Boolean).length > 1) {
      nativeAction('providerSlot', {slot, provider:'', model:''});
    }
    return;
  }
  const empty = catalogSlots().findIndex(item => !item);
  const action = use ? 'providerUse' : 'providerSlot';
  if (empty >= 0) nativeAction(action, {slot:empty, provider:p.id, model:modelId});
  else openTargetSlotPicker(p.id, modelId, action);
}

function openTargetSlotPicker(provider, modelId, action) {
  const moving = action === 'providerMove';
  const name = modelDisplayName(provider,modelId);
  sheet(moving ? '选择新的槽位' : '选择要替换的槽位',
    '<div class="provider-picker"><div class="kv-sub"></div><div class="provider-slots picker-results"></div></div>',
    {onClose:refreshProviderSettings, prepare(root){
      root.classList.add('pv-sheet');
      const picker = root.querySelector('.provider-picker');
      picker.dataset.action = action;
      picker.dataset.provider = provider;
      picker.dataset.model = modelFamilyId(provider,modelId);
      picker.querySelector('.kv-sub').textContent = moving ? '移动 ' + name + '。选择已占用的槽位会交换两个模型的位置。' :
        '三个槽位已满，选择一个放入 ' + name + '。';
      refreshProviderPicker(picker);
  }});
}

function openTaskModelPicker() {
  if (screen.task) openModelPicker(screen.task);
}

function openModelPicker(task = null) {
  if (task && screen.busy) { showToast('请在本轮结束后切换模型'); return; }
  sheet(task ? '选择当前对话模型' : '选择新任务模型',
    '<div class="provider-picker"><input class="pd-search" type="search" aria-label="搜索提供商或模型" ' +
    'placeholder="搜索提供商或模型" autocomplete="off" spellcheck="false">' +
    '<div class="picker-results"></div></div>', {prepare(root){
      root.classList.add('pv-sheet');
      const picker=root.querySelector('.provider-picker');
      if(task)picker.conversation={id:task.id,attempt:task.attempt};
      refreshProviderPicker(picker);
    }});
}

function refreshProviderPicker(picker) {
  const results = picker.querySelector('.picker-results'), slots = catalogSlots();
  if (picker.dataset.action) {
    const moving = picker.dataset.action === 'providerMove';
    const source = pinnedSlot(picker.dataset.provider, picker.dataset.model);
    const rows = slots.map((slot, i) => {
      const label = moving ? (i === source ? '所在槽位' : slot ? '交换位置' : '移入此槽') : '放入此槽';
      return '<button class="provider-slot" data-provider-action="target-slot" data-slot="' + i + '"' +
        (moving && (i === source || source < 0) ? ' disabled' : '') + '>' + providerSlotIcon(slot) + '<span>' +
        '<small>槽位 ' + (i+1) + ' · ' + label + '</small>' + escapeHtml(slot ? modelDisplayName(slot.provider,slot.model) : '空槽位') + '</span></button>';
    });
    setSlotHtml(results, rows.join(''));
    return;
  }
  const query = picker.querySelector('input').value.trim().toLowerCase();
  if (!modelViewChanged(results, JSON.stringify([query, results.dataset]))) return;
  const groups = providerList.map(p => {
    const matchesProvider = [p.name, p.id, providerDescriptions[p.id]].join(' ').toLowerCase().includes(query);
    const catalog = providerModels(p.id);
    const names = matchesProvider ? catalog : catalog.filter(id => modelMatchesSearch(p.id,id,query));
    if (!names.length) return '';
    const limit = Number(results.dataset[p.id]) || modelPageSize;
    const rows = names.slice(0, limit).map(id => {
      const chosen = picker.conversation ? dockModelSelected(p.id,id) : sameModel(selectedChoice(),p.id,id);
      return '<button class="provider-option' + (chosen ? ' chosen' : '') + '" data-provider-action="choose" data-provider="' + p.id +
        '" data-model="' + escapeHtml(id) + '" aria-pressed="' + chosen + '"><span>' +
        escapeHtml(modelDisplayName(p.id,id)) + '</span>' + (chosen ? '<span class="pv-check" aria-hidden="true"><svg viewBox="0 0 24 24"><path d="M5 13l4 4L19 7"/></svg></span>' : '') + '</button>';
    }).join('');
    return '<section class="picker-group"><h3>' + providerIcon(p, 'sm') + p.name + '</h3><div class="pv-sheet-items">' +
      rows + moreModelsButton(names.length, limit, p.id) + '</div></section>';
  }).join('');
  setSlotHtml(results, groups || '<div class="kv-sub">' + (query ? '没有匹配的提供商或模型。' : '尚无可选模型，请先在提供商详情获取模型。') + '</div>');
}

document.addEventListener('input', event => {
  const t = event.target;
  if (t.id === 'provider-search') {
    const p = providerById(state.activeProviderId);
    if (p) refreshProviderModelList(p);
  } else if (t.matches('.cm-model-picker input')) {
    refreshCustomEditorPicker(t.closest('.cm-model-picker'));
  } else if (t.matches('.provider-picker input')) {
    refreshProviderPicker(t.closest('.provider-picker'));
  }
});

for (const type of ['input','change','compositionend']) document.addEventListener(type, event => {
  const t = event.target;
  const field = t.dataset.cmField || t.dataset.cmNum;
  if (!field || t.disabled || event.isComposing) return;
  const panel = t.closest('.cm-page');
  if (state.controlSubView !== 'custom-model-settings' || panel?.dataset.model !== customModelUi.model) return;
  const commit = type === 'change';
  if (!t.validity.valid) {
    if (commit) {
      showToast('请输入 ' + t.min + ' 至 ' + t.max + (t.dataset.cmField ? ' 的整数' : ' 的数值'));
      t.value = customModelUi[field] ?? '';
    }
    return;
  }
  if (t.dataset.cmField) customModelUi[field] = t.value;
  else {
    customModelUi[field] = t.value === '' ? null : Number(t.value);
    syncCustomModelRange(panel,field,commit);
  }
  syncCustomModelControls(panel);
  scheduleCustomModelSave(commit);
});

document.addEventListener('click', event => {
  const cmBtn = event.target.closest('button[data-cm-action],button[data-cm-preset]');
  if (cmBtn && !cmBtn.disabled) {
    const panel = cmBtn.closest('.cm-page');
    if (cmBtn.dataset.cmAction === 'effort') {
      if (state.busy) {showToast('请在本轮结束后调整');return;}
      customModelUi.effort = customEffort(customModelUi.model)==='default'?'medium':'default';
      scheduleCustomModelSave(true);
      refreshCustomModelForm(providerPanel());
      return;
    }
    if (cmBtn.dataset.cmAction === 'choose') {
      openCustomModelEditorPicker();
      return;
    }
    if (cmBtn.dataset.cmAction === 'edit') {
      flushCustomModelSave();
      customModelUi.model = cmBtn.dataset.model;
      closeSheet();
      refreshCustomModelForm(providerPanel(),true);
      return;
    }
    if (cmBtn.dataset.cmAction === 'ping') {
      triggerCustomModelPing();
      return;
    }
    if (cmBtn.dataset.cmAction === 'reset') {
      Object.assign(customModelUi, cmDefaults);
      scheduleCustomModelSave(true);
      refreshCustomModelForm(providerPanel(),true);
      return;
    }
    if (cmBtn.dataset.cmPreset) {
      const field = cmBtn.dataset.cmPreset;
      customModelUi[field] = cmBtn.dataset.value;
      const inputEl = panel?.querySelector('[data-cm-field="' + field + '"]');
      if (inputEl) inputEl.value = cmBtn.dataset.value;
      syncCustomModelControls(panel);
      scheduleCustomModelSave(true);
      return;
    }
  }
  const button = event.target.closest('button[data-provider-action]');
  if (!button || button.disabled) return;
  const action = button.dataset.providerAction;
  if (action === 'detail') { openProviderDetail(button.dataset.provider); return; }
  if (action === 'move-slot') {
    const choice = catalogSlots()[Number(button.dataset.slot)];
    if (choice) openTargetSlotPicker(choice.provider, choice.model, 'providerMove');
    return;
  }
  const picker = button.closest('.provider-picker');
  if (action === 'more') {
    const list = picker ? picker.querySelector('.picker-results') : providerPanel()?.querySelector('#provider-model-list');
    const id = button.dataset.provider;
    list.dataset[id] = String((Number(list.dataset[id]) || modelPageSize) + modelPageSize);
    if (picker?.matches('.cm-model-picker')) refreshCustomEditorPicker(picker);
    else if (picker) refreshProviderPicker(picker);
    else refreshProviderModelList(providerById(id));
    return;
  }
  if (picker) {
    if (action === 'target-slot') {
      nativeAction(picker.dataset.action, {slot:Number(button.dataset.slot), provider:picker.dataset.provider, model:picker.dataset.model});
    } else if (action === 'choose') {
      if(picker.conversation){
        closeSheet();
        if(screen.task?.id===picker.conversation.id && screen.task?.attempt===picker.conversation.attempt)
          selectTaskModel(button.dataset.provider,button.dataset.model);
        else showToast('当前对话已变化，请重新选择模型');
        return;
      }
      closeSheet();
      actOnModel(providerById(button.dataset.provider),button.dataset.model,true);
      return;
    }
    closeSheet();
    return;
  }
  const p = providerById(state.activeProviderId);
  if (!p) return;
  if (action === 'login' || action === 'config') {
    clearDiscovery(p.id);
    refreshProviderSettings();
    if(action==='config')nativeAction('providerConfig',{provider:p.id});
    else nativeAction(p.id==='chatgpt'?'login':'googleLogin');
  }
  else if (action === 'model-settings' && p.id === 'custom') {
    const choice = selectedChoice();
    if (choice.provider === 'custom') customModelUi.model = choice.model;
    openControlSubView('custom-model-settings');
    if (!workspaceSession) document.querySelector('#drawer-model-settings .subview-back')?.focus({preventScroll:true});
  }
  else if (action === 'fetch') requestProviderModels(p);
  else if (action === 'use' || action === 'pin') actOnModel(p, button.closest('[data-model]').dataset.model, action === 'use');
});
