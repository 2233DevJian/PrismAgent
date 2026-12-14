'use strict';
let workspaceSession = null;
let workspaceTransition = null;
let historyLoaded = false;
let diagnosticRequest = null;
const workspaceTitles = {
  'ws-history':'管理任务记录',
  all:'全部设置', providers:'模型提供商', 'custom-model-settings':'模型设置', plugins:'插件', skills:'技能', stats:'统计数据',
  'ws-update':'更新设置', 'ws-models':'模型与服务', 'ws-default-model':'默认模型设置',
  'ws-custom-agent':'自定义智能体', 'ws-agent-prompt':'提示词', 'ws-agent-memory':'记忆', 'ws-agent-request':'自定义请求',
  'ws-personalize':'个性化', 'ws-permissions':'权限管理', 'ws-data':'数据管理', 'ws-support':'支持'
};
let removingFolderId = null;
const settingPaths = {
  appearance:'<circle cx="12" cy="12" r="8"/><path d="M12 4v16a8 8 0 0 0 0-16Z" fill="currentColor" stroke="none"/>',
  runtime:'<rect x="4" y="6" width="16" height="12" rx="3"/><path d="m8 10 2 2-2 2m5 0h3"/>',
  shield:'<path d="m12 3 7 3v5c0 4.1-2.5 7.1-7 10-4.5-2.9-7-5.9-7-10V6l7-3Z"/><path d="m9.5 11.8 1.8 1.8 3.8-4"/>',
  folder:'<path d="M3 8V6a2 2 0 0 1 2-2h5l2 3h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8Z"/>',
  plug:'<path d="M9 3v5m6-5v5M6 8h12v2a6 6 0 0 1-12 0Zm6 8v4"/>',
  skill:'<path d="m12 3 2.5 6.5L21 12l-6.5 2.5L12 21l-2.5-6.5L3 12l6.5-2.5Z"/>',
  update:'<circle cx="12" cy="12" r="8.8"/><path d="M12 16V8.3M8.8 11.4 12 8.2l3.2 3.2"/>',
  models:'<path d="M12 3 4.5 7.2v9.6L12 21l7.5-4.2V7.2L12 3Z"/><path d="M12 12 4.5 7.2M12 12l7.5-4.8M12 12v9"/>',
  personalize:'<path d="M12 3a9 9 0 1 0 9 9c0-.9-.7-1.5-1.5-1.5H17a2 2 0 0 1-2-2V6.5C15 4.6 13.7 3 12 3Z"/><circle cx="8.5" cy="10" r="1.05" fill="currentColor" stroke="none"/><circle cx="11.6" cy="7.5" r="1.05" fill="currentColor" stroke="none"/><circle cx="7.8" cy="14" r="1.05" fill="currentColor" stroke="none"/>',
  data:'<ellipse cx="12" cy="6" rx="7" ry="2.7"/><path d="M5 6v6c0 1.5 3.13 2.7 7 2.7s7-1.2 7-2.7V6"/><path d="M5 12v6c0 1.5 3.13 2.7 7 2.7s7-1.2 7-2.7v-6"/>',
  support:'<circle cx="12" cy="12" r="8.5"/><circle cx="12" cy="12" r="3.4"/><path d="m6.1 6.1 3.4 3.4m5 5 3.4 3.4m0-11.8-3.4 3.4m-5 5-3.4 3.4"/>',
  operate:'<path d="M4 7h10m4 0h2M4 12h4m4 0h8M4 17h12m4 0h0"/><circle cx="16" cy="7" r="2"/><circle cx="10" cy="12" r="2"/><circle cx="16" cy="17" r="2"/>',
  agent:'<circle cx="12" cy="8.5" r="3.4"/><path d="M5.5 19.2c.9-3.3 3.4-5.2 6.5-5.2s5.6 1.9 6.5 5.2"/><path d="m18.5 3.5.7 1.8 1.8.7-1.8.7-.7 1.8-.7-1.8-1.8-.7 1.8-.7.7-1.8Z" fill="currentColor" stroke="none"/>',
  prompt:'<path d="M5 6.5A2.5 2.5 0 0 1 7.5 4h9A2.5 2.5 0 0 1 19 6.5v7A2.5 2.5 0 0 1 16.5 16H11l-4 3.5V16H7.5A2.5 2.5 0 0 1 5 13.5v-7Z"/><path d="M9 9h6M9 12h4"/>',
  memory:'<rect x="6.5" y="6.5" width="11" height="11" rx="2.5"/><path d="M9.5 3.5v3m5-3v3m-5 11v3m5-3v3M3.5 9.5h3m-3 5h3m11-5h3m-3 5h3"/>',
  request:'<path d="m7.5 8-4 4 4 4m9-8 4 4-4 4m-3-10-3 12"/>'
};
function settingIcon(name) {
  return `<svg class="ws-icon" aria-hidden="true" viewBox="0 0 24 24">${settingPaths[name]}</svg>`;
}
function settingsHeading(icon,title,id='') {
  return `<h3 class="ws-heading"${id?' id="'+id+'"':''}>${settingIcon(icon)}${escapeHtml(title)}</h3>`;
}
function settingsSegment(label, key, labels, values, current, disabled=false) {
  return `<div class="ws-field"><p class="kv-label">${label}</p><div class="seg-row ws-segment" role="group" aria-label="${label}">${labels.map((text,i)=>{
    const on=values[i]===current;
    return `<button class="seg-btn${on?' active':''}" aria-pressed="${on}" data-setting="${key}" data-value="${values[i]}"${disabled?' disabled':''}>${text}</button>`;
  }).join('')}</div></div>`;
}
function settingSwitch(key,label,desc,on,disabled=false) {
  return `<button class="ws-row" role="switch" aria-checked="${!!on}" data-setting="${key}"${disabled?' disabled':''}>
    <span class="ws-label"><strong>${label}</strong>${desc?'<small>'+escapeHtml(desc)+'</small>':''}</span><span aria-hidden="true" class="switch ${on?'on':''}"></span></button>`;
}
function settingLink(key,label,detail='',disabled=false) {
  return `<button class="ws-row" data-setting="${key}"${disabled?' disabled':''}><span class="ws-label"><strong>${label}</strong></span>${detail?'<span class="ws-detail">'+escapeHtml(detail)+'</span>':''}<span class="ws-chevron" aria-hidden="true"></span></button>`;
}
const permissionIcons = {
  overlay:'<rect x="4" y="2.5" width="16" height="19" rx="3.5"/><rect class="solid" x="8" y="5.5" width="8" height="3" rx="1.5"/>',
  usage:'<path d="M5 20h14M7 20v-6M12 20V5M17 20V9"/>',
  a11y:'<circle class="solid" cx="12" cy="4.8" r="1.9"/><path d="M5 8.6c2.3.7 4.6 1 7 1s4.7-.3 7-1M12 9.6v4.6m0 0-3 6.2m3-6.2 3 6.2"/>',
  notif:'<path class="fill" d="M6 16v-5a6 6 0 1 1 12 0v5l1.5 2h-15Z"/><path d="M6 16v-5a6 6 0 1 1 12 0v5l1.5 2h-15Z"/><path d="M10 20.5a2.2 2.2 0 0 0 4 0"/>',
  calendar:'<path class="fill" d="M4 8a3 3 0 0 1 3-3h10a3 3 0 0 1 3 3v2H4Z"/><rect x="4" y="5" width="16" height="15" rx="3"/><path d="M8 3v4M16 3v4"/><circle class="solid" cx="12" cy="15" r="1.7"/>',
  alarm:'<circle class="fill" cx="12" cy="13" r="7"/><circle cx="12" cy="13" r="7"/><path d="M12 9.5V13l2.5 1.8M4.5 5.5 7 3.5m12.5 2L17 3.5"/>',
  volume:'<path class="fill" d="M4 9.5h3.5L12 5.5v13l-4.5-4H4Z"/><path d="M4 9.5h3.5L12 5.5v13l-4.5-4H4Z"/><path d="M15.5 9a4 4 0 0 1 0 6M18 6.5a7.5 7.5 0 0 1 0 11"/>',
  writeSettings:'<path d="M4.5 7h8.5m4 0h2.5M4.5 12h3.5m4 0h7.5M4.5 17H15m4 0h.5"/><circle class="solid" cx="15" cy="7" r="2.2"/><circle class="solid" cx="10" cy="12" r="2.2"/><circle class="solid" cx="17" cy="17" r="2.2"/>',
  contacts:'<circle class="fill" cx="12" cy="8.5" r="3.6"/><circle cx="12" cy="8.5" r="3.6"/><path d="M5 19.5c1-3.4 3.7-5.5 7-5.5s6 2.1 7 5.5"/>',
  location:'<path class="fill" d="M12 21s-6.5-5.6-6.5-11a6.5 6.5 0 0 1 13 0c0 5.4-6.5 11-6.5 11Z"/><path d="M12 21s-6.5-5.6-6.5-11a6.5 6.5 0 0 1 13 0c0 5.4-6.5 11-6.5 11Z"/><circle class="solid" cx="12" cy="10" r="2.2"/>',
  listener:'<rect class="fill" x="4" y="9" width="16" height="10.5" rx="3"/><rect x="4" y="9" width="16" height="10.5" rx="3"/><path d="M6.5 6h11M9 3.5h6M8 13h8M8 16.2h5"/>',
  details:'<circle class="fill" cx="12" cy="12" r="8.5"/><circle cx="12" cy="12" r="8.5"/><path d="M12 11v5.5"/><circle class="solid" cx="12" cy="7.8" r="1.25"/>',
  resident:'<rect class="fill" x="4" y="4" width="16" height="5.5" rx="2"/><rect x="4" y="4" width="16" height="5.5" rx="2"/><path d="M4 14h16M4 18.5h10"/>',
  fold_recents:'<rect class="fill" x="7.5" y="4" width="12" height="15" rx="2.5"/><rect x="7.5" y="4" width="12" height="15" rx="2.5"/><path d="M4.5 7.5v10A2.5 2.5 0 0 0 7 20h8"/>',
  batterySettings:'<rect x="3" y="7" width="15.5" height="10" rx="2.6"/><rect class="solid" x="5.6" y="9.6" width="7.4" height="4.8" rx="1"/><path d="M21 10.5v3"/>'
};
const permissionChevron = '<span class="ws-chevron" aria-hidden="true"></span>';
function permissionRow(icon, name, attributes, trailing) {
  return `<button class="pm-row" ${attributes}>
    <span class="pm-glass" aria-hidden="true"><svg viewBox="0 0 24 24">${permissionIcons[icon] || settingPaths.shield}</svg></span>
    <span class="pm-name"><strong>${escapeHtml(name)}</strong></span>${trailing}</button>`;
}
function permissionRows(rows) {
  if (!rows) return '<p class="pm-loading">正在读取权限</p>';
  return rows.map(p => permissionRow(p.key, p.name, `data-setting="perm" data-key="${escapeHtml(p.key)}"`,
    `<span class="pm-state${p.granted ? '' : ' need'}">${escapeHtml(p.state)}</span>` + permissionChevron)).join('');
}
function dataFolderMessage(){
  if(info.folderError)return info.folderError;
  if(!Array.isArray(info.folders))return '正在读取授权目录';
  return info.folders.length?'':'尚未授权文件夹';
}
function dataFolderName(f){
  const label=escapeHtml(f.label);
  return f.uri?`<details class="ds-name ds-location"><summary title="查看目录位置">${label}</summary><small>${escapeHtml(f.uri)}</small></details>`:`<span class="ds-name">${label}</span>`;
}
function dataFolderRow(f){
  const id=escapeHtml(f.id), label=escapeHtml(f.label);
  const expanded=removingFolderId===f.id;
  return `<div class="ds-folder" data-folder-key="${id}"><div class="ds-row">${dataSupportGlass('folder')}
      ${dataFolderName(f)}
      <span class="ds-perm${f.write?'':' is-readonly'}">${f.write?'可读写':'只读'}</span>
      <button class="ds-remove" aria-label="解除 ${label} 授权" data-setting="removeAsk" data-folder="${id}" aria-expanded="${expanded}" aria-controls="ds-confirm-${id}">${dataSupportIcon('remove')}</button></div>
      <div class="ds-reveal" id="ds-confirm-${id}"${expanded?'':' hidden inert'}><div class="ds-clip"><div class="ds-confirm" role="group" aria-label="解除 ${label} 授权"><span>解除访问权限？</span><button data-setting="removeCancel">取消</button><button class="ds-confirm-yes" data-setting="removeYes" data-folder="${id}">解除授权</button></div></div></div></div>`;
}
function folderList(){
  const message=dataFolderMessage();
  return message?`<p class="ds-folder-note" role="status">${escapeHtml(message)}</p>`:info.folders.map(dataFolderRow).join('');
}
function settingsGroup(icon,title,content,id=''){
  return `<section class="ws-group">${settingsHeading(icon,title,id)}<div class="info-card ws-card">${content}</div></section>`;
}
function settingsValue(label,value){
  return `<div class="ws-summary-row"><span>${label}</span><strong>${escapeHtml(value)}</strong></div>`;
}
function catalogSummary(){
  if(!info.catalog)return '等待读取模型配置';
  const count=Object.keys(info.catalog.providers||{}).reduce((total,id)=>total+providerModels(id).length,0);
  return `${providerList.filter(p=>providerReady(p.id)).length}/${providerList.length} 已配置 · ${count} 个模型`;
}
function historySummary(){
  if(!historyLoaded)return '正在读取任务记录';
  return `${records.length} 项任务 · ${records.filter(r=>r.phase==='COMPLETED').length} 项已完成 · ${state.archivedTasks.length} 项已归档`;
}
const wsModelsUi = {
  picker: null,
  search: ''
};

function splitHeroModelName(name) {
  const raw = String(name || '').trim();
  const spaceIdx = raw.lastIndexOf(' ');
  if (spaceIdx > 0 && spaceIdx < raw.length - 1) {
    return `${escapeHtml(raw.slice(0, spaceIdx + 1))}<span class="ws-mh-accent">${escapeHtml(raw.slice(spaceIdx + 1))}</span>`;
  }
  const dashIdx = raw.lastIndexOf('-');
  if (dashIdx > 0 && dashIdx < raw.length - 1) {
    return `${escapeHtml(raw.slice(0, dashIdx + 1))}<span class="ws-mh-accent">${escapeHtml(raw.slice(dashIdx + 1))}</span>`;
  }
  return escapeHtml(raw);
}

function renderHeroProviderWatermark(providerId) {
  const icon = providerById(providerId)?.icon || 'custom';
  if (icon === 'gpt') {
    return '<span class="ws-mh-watermark is-mask" style="--wm-url:url(\'providers/openai.svg\')" aria-hidden="true"></span>';
  }
  if (typeof providerArt[icon] === 'string') {
    return `<img class="ws-mh-watermark is-img" src="providers/${providerArt[icon]}" alt="" aria-hidden="true" draggable="false">`;
  }
  return '<svg class="ws-mh-watermark is-svg" viewBox="0 0 24 24" aria-hidden="true"><use href="#provider-custom"/></svg>';
}

function modelSettings() {
  const cur = info.catalog?.selected;
  const modelName = cur ? modelChoice(cur).name : '正在读取';
  const provId = cur?.provider || 'custom';
  const pluginCount = info.toolFamilies ? info.tools : null;
  const skillCount = info.extensionsReady ? info.skills : null;

  const slotRows = (info.catalog?.slots || [null, null, null]).map((slot, i) => {
    const prov = slot ? providerById(slot.provider) : null;
    return `<button class="ws-row ws-slot-row" data-setting="ws-open-slot-picker" data-slot="${i}" aria-haspopup="dialog">
      <span class="ws-slot-tag">槽位 ${i + 1}</span>
      <span class="ws-slot-main">
        ${slot
          ? `<strong>${escapeHtml(modelDisplayName(slot.provider,slot.model))}</strong><small>${escapeHtml(prov?.name || slot.provider)}</small>`
          : '<span class="ws-slot-empty">空</span>'}
      </span>
      <span class="ws-chevron" aria-hidden="true"></span>
    </button>`;
  }).join('');

  return `<div class="ws-models-page">
    <section class="ws-group">
      <h3 class="ws-section-label">智能体设置</h3>
      <div class="ws-model-hero tone-${escapeHtml(provId)}" aria-label="默认模型 ${escapeHtml(modelName)}">
        ${renderHeroProviderWatermark(provId)}
        <span class="ws-mh-pill"><span class="ws-mh-dot" aria-hidden="true"></span><span>默认模型</span></span>
        <div class="ws-mh-name">${splitHeroModelName(modelName)}</div>
      </div>

      <div class="info-card ws-card ws-sub-card">
        <button class="ws-row" data-setting="ws-nav" data-target="ws-default-model">
          <span class="ws-entry-ico tone-models ws-row-ico" aria-hidden="true">${settingIcon('models')}</span>
          <span class="ws-row-title">默认模型设置</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
        <button class="ws-row" data-setting="ws-nav" data-target="ws-custom-agent">
          <span class="ws-entry-ico tone-personalize ws-row-ico" aria-hidden="true">${settingIcon('agent')}</span>
          <span class="ws-row-title">自定义智能体</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
        <button class="ws-row" data-setting="providers">
          <span class="ws-entry-ico tone-update ws-row-ico" aria-hidden="true">${settingIcon('runtime')}</span>
          <span class="ws-row-title">模型提供商</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
      </div>
    </section>

    <section class="ws-group ws-models-section">
      <h3 class="ws-section-label">快捷模型设置</h3>
      <div class="info-card ws-card ws-sub-card">
        ${slotRows}
      </div>
    </section>

    <section class="ws-group ws-models-section">
      <div class="info-card ws-card ws-sub-card">
        <button class="ws-row" data-setting="plugins">
          <span class="ws-entry-ico tone-permissions ws-row-ico" aria-hidden="true">${settingIcon('plug')}</span>
          <span class="ws-row-title">插件</span>
          <span class="ws-count tnum">${pluginCount == null ? '待读取' : pluginCount + ' 项已安装'}</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
        <button class="ws-row" data-setting="skills">
          <span class="ws-entry-ico tone-personalize ws-row-ico" aria-hidden="true">${settingIcon('skill')}</span>
          <span class="ws-row-title">技能</span>
          <span class="ws-count tnum">${skillCount == null ? '待读取' : skillCount + ' 项已启用'}</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
      </div>
    </section>
  </div>`;
}

function defaultModelSettings() {
  const cur = info.catalog?.selected;
  const brand = providerById(cur?.provider);
  const slots = (info.catalog?.slots || [null,null,null]).map((slot,i)=>{
    const active = !!slot && sameModel(cur,slot.provider,slot.model);
    const name = slot ? modelDisplayName(slot.provider,slot.model) : '空槽位';
    const label = slot ? name+' · '+providerById(slot.provider).name : name;
    return `<button class="pv-chip${active?' is-current':''}${slot?'':' is-empty'}" data-setting="ws-pick-default" data-slot="${i}"
        aria-label="${escapeHtml(label)}" aria-pressed="${active}" ${slot?'':'disabled'}>
      <span class="pv-chip-top"><span class="pv-chip-icon">${slot?providerSlotIcon(slot):'—'}</span><span class="pv-chip-no">${i+1}</span></span>
      <span class="pv-chip-name">${escapeHtml(name)}</span>
    </button>`;
  }).join('');
  const allowed = modelDepthIndices(cur?.provider,cur?.model);
  const selected = preferredDepthIndex(cur?.provider,cur?.model);
  return `<div class="ws-default-page">
    <section class="pv-hero pv-${brand?.icon||'custom'}" aria-labelledby="default-model-title">
      <span class="pv-watermark" aria-hidden="true">${brand?providerMark(brand.icon):''}</span>
      <span class="pv-kicker" id="default-model-title">默认用于新对话的模型</span>
      <h3 class="pv-hero-name">${cur?escapeHtml(modelChoice(cur).name):'正在读取…'}</h3>
      <div class="pv-slotbar">${slots}</div>
    </section>

    <section class="ws-group ws-models-section">
      <h3 class="ws-section-label">默认推理深度</h3>
      ${renderDepthPanel(allowed,selected,true)}
    </section>
  </div>`;
}

function updateWsDepthSliderVisual(frac,allowed,selected) {
  const panel = document.getElementById('ws-depth-panel');
  if (panel && allowed.length>1) updateDepthBar(panel,sampleDepthOptics(frac,allowed),allowed,selected);
}

function startWsDepthSliderDrag(e) {
  if (e.isPrimary === false || e.button !== 0) return;
  e.preventDefault();
  if (!canAdjustDepth(info.catalog?.selected?.provider,info.catalog?.selected?.model)) return;
  const el = e.currentTarget, wrap = document.getElementById('ws-codex-bar-wrap');
  const choice=info.catalog?.selected, allowed=modelDepthIndices(choice?.provider,choice?.model);
  if(allowed.length<2)return;
  el.classList.add('is-dragging');
  wrap?.classList.add('is-dragging');
  el.setPointerCapture(e.pointerId);
  const finishPreview = trackSliderPreview(el,e,frac=>updateWsDepthSliderVisual(frac,allowed));
  function end(m) {
    if (m.pointerId !== e.pointerId) return;
    const lastFrac = finishPreview(m);
    el.onpointermove = el.onpointerup = el.onpointercancel = el.onlostpointercapture = null;
    el.classList.remove('is-dragging');
    wrap?.classList.remove('is-dragging');
    const current=info.catalog?.selected;
    if(m.type==='pointerup'&&choice?.provider===current?.provider&&choice?.model===current?.model)
      requestDepthIndex(allowed[Math.round(lastFrac*(allowed.length-1))],current?.provider,current?.model);
    const selected=preferredDepthIndex(current?.provider,current?.model);
    const currentAllowed=modelDepthIndices(current?.provider,current?.model);
    updateWsDepthSliderVisual(depthFraction(selected,currentAllowed),currentAllowed,selected);
  }
  el.onpointerup = end; el.onpointercancel = end; el.onlostpointercapture = end;
}

function handleWsDepthSliderKey(e) {
  const current = info.catalog?.selected;
  if (requestDepthKey(e, preferredDepthIndex(current?.provider,current?.model), current?.provider,current?.model) && !sheetStack.length)
    document.getElementById('ws-codex-slider')?.focus({preventScroll:true});
}

function renderWsPickerModal() {
  const picker = wsModelsUi.picker;
  if (!picker) return '';
  const isAgentModel = picker.mode === 'agent-model';
  const slotIdx = picker.slotIdx;
  const slots = info.catalog?.slots || [];
  const currentChoice = isAgentModel ? currentCustomAgent() : slots[slotIdx];
  const q = wsModelsUi.search.trim().toLowerCase();
  const groups = providerList.map(prov => {
    if(!info.catalog?.providers?.[prov.id])return '';
    const catalog = providerModels(prov.id);
    const providerMatches = !q || prov.name.toLowerCase().includes(q) || prov.id.includes(q);
    const items = providerMatches ? catalog : catalog.filter(id => modelMatchesSearch(prov.id,id,q));
    if (!items.length) return '';
    const limit = picker.limits?.[prov.id] || modelPageSize;
    return `<div class="ws-picker-group">
      <div class="ws-picker-group-head">
        <span class="prov-ico c-${prov.icon} ws-picker-prov-ico" aria-hidden="true">${providerMark(prov.icon)}</span>
        <span>${escapeHtml(prov.name)}</span>
      </div>
      <div class="ws-picker-items">
        ${items.slice(0, limit).map(name => {
          const selected = sameModel(currentChoice, prov.id, name);
          const taken = !isAgentModel && !selected && slots.some(slot => sameModel(slot, prov.id, name));
          return `<button class="ws-picker-item ${selected ? 'selected' : ''}" data-setting="${isAgentModel ? 'ws-pick-agent-model' : 'ws-pick-slot'}" data-provider="${escapeHtml(prov.id)}" data-model="${escapeHtml(name)}" aria-pressed="${selected}"${taken ? ' disabled title="此模型已在其他槽位"' : ''}>
            <span>${escapeHtml(modelDisplayName(prov.id,name))}</span>
            <span class="ws-picker-check" aria-hidden="true"><svg viewBox="0 0 24 24"><path d="M5 13l4 4L19 7"/></svg></span>
          </button>`;
        }).join('')}
        ${items.length > limit ? `<button class="pd-more" data-setting="ws-picker-more" data-provider="${prov.id}">再显示 ${Math.min(modelPageSize,items.length-limit)} 个模型</button>` : ''}
      </div>
    </div>`;
  }).filter(Boolean).join('');

  return `<div class="ws-modal-backdrop" data-setting="ws-picker-close">
    <div class="ws-modal-card is-75" role="dialog" aria-modal="true" aria-label="选择一个模型" onclick="if(!event.target.closest('button[data-setting]'))event.stopPropagation()">
      <div class="ws-modal-head">
        <strong>选择一个模型</strong>
        <div class="ws-modal-head-actions">
          ${!isAgentModel && currentChoice ? '<button class="ws-text-btn ws-clear-slot-btn" data-setting="ws-clear-slot"'+(slots.filter(Boolean).length===1?' disabled title="请至少保留一个快捷模型"':'')+'>清空槽位</button>' : ''}
          <button class="icon-btn ws-modal-close" data-setting="ws-picker-close" aria-label="关闭"><svg viewBox="0 0 24 24"><path d="M18 6L6 18M6 6l12 12"/></svg></button>
        </div>
      </div>
      <div class="ws-modal-search-wrap">
        <svg class="ws-modal-search-ico" viewBox="0 0 24 24" aria-hidden="true"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/></svg>
        <input class="ws-modal-search" id="ws-picker-search" type="search" placeholder="搜索或 ID" value="${escapeHtml(wsModelsUi.search)}" oninput="wsModelsUi.search=this.value;wsModelsUi.picker.limits={};syncWsPickerOverlay()">
      </div>
      <div class="ws-modal-body">
        ${groups || '<p class="ws-picker-empty">未找到匹配模型</p>'}
      </div>
    </div>
  </div>`;
}

function syncWsPickerOverlay() {
  const layer = workspaceSession?.layer;
  if (!layer) return;
  let host = layer.querySelector('.ws-modal-host:not(.leaving)');
  if (!wsModelsUi.picker) {
    if (host) {
      host.classList.add('leaving');host.inert=true;
      for (const child of layer.children) if(!child.classList.contains('ws-modal-host'))child.inert=false;
      modalMotion(host,false,()=>host.remove());
      if (host.opener?.isConnected) host.opener.focus({preventScroll:true});
    }
    return;
  }
  const opening = !host;
  if (!host) {
    host = document.createElement('div');
    host.className = 'ws-modal-host';
    host.opener = document.activeElement;
    for (const child of layer.children) child.inert = true;
  }
  const html = renderWsPickerModal();
  if (slotContents.get(host) === html) return;
  if (!opening) {
    // Keep the Android soft keyboard, IME composition and selection on their original input.
    const content = document.createElement('template');
    content.innerHTML = html;
    setSlotHtml(host.querySelector('.ws-modal-body'), content.content.querySelector('.ws-modal-body').innerHTML);
    const actions=host.querySelector('.ws-modal-head-actions');
    if(actions)setSlotHtml(actions, content.content.querySelector('.ws-modal-head-actions').innerHTML);
    slotContents.set(host, html);
  } else {
    setSlotHtml(host, html);
    const scrim=document.createElement('div');scrim.className='modal-scrim';
    host.firstElementChild.prepend(scrim);
    layer.prepend(host);modalMotion(host,true);
  }
  if (opening) host.querySelector('.ws-modal-close')?.focus({preventScroll:true});
}
const hubIcons = {
  update: '<circle cx="12" cy="12" r="2.4" class="fill"/><path d="M19.5 12a7.5 7.5 0 0 1-13.2 4.9"/><path d="M4.5 12a7.5 7.5 0 0 1 13.2-4.9"/><path d="M18 3.8v3.6h-3.6M6 20.2v-3.6h3.6"/>',
  models: '<path class="fill" d="M12 3.5 19.5 7.6 12 11.7 4.5 7.6Z"/><path d="M12 3.5 19.5 7.6v8.8L12 20.5l-7.5-4.1V7.6Z"/><path d="M4.5 7.6 12 11.7l7.5-4.1M12 11.7v8.8"/>',
  personalize: '<path class="fill" d="M12 4a8 8 0 0 0 0 16Z"/><path class="solid" d="M12 4a8 8 0 0 1 0 16Z"/><circle cx="12" cy="12" r="8"/>',
  permissions: '<path class="fill" d="M12 3.2 19 6v5.2c0 4.3-2.9 7.6-7 9.6-4.1-2-7-5.3-7-9.6V6Z"/><path d="M12 3.2 19 6v5.2c0 4.3-2.9 7.6-7 9.6-4.1-2-7-5.3-7-9.6V6Z"/><path class="bold" d="m8.8 12 2.2 2.2 4.3-4.4"/>',
  data: '<ellipse class="fill" cx="12" cy="6.5" rx="7" ry="2.8"/><ellipse cx="12" cy="6.5" rx="7" ry="2.8"/><path d="M5 6.5v11c0 1.5 3.1 2.8 7 2.8s7-1.3 7-2.8v-11"/><path d="M5 12c0 1.5 3.1 2.8 7 2.8s7-1.3 7-2.8"/>',
  support: '<path class="fill" d="M12 3.8c4.6 0 8.2 3.2 8.2 7.4s-3.6 7.4-8.2 7.4c-1 0-2-.2-2.9-.5L5 19.6l1-3.6c-1.4-1.3-2.2-3-2.2-4.8 0-4.2 3.6-7.4 8.2-7.4Z"/><path d="M12 3.8c4.6 0 8.2 3.2 8.2 7.4s-3.6 7.4-8.2 7.4c-1 0-2-.2-2.9-.5L5 19.6l1-3.6c-1.4-1.3-2.2-3-2.2-4.8 0-4.2 3.6-7.4 8.2-7.4Z"/><path d="M10 9.4a2.1 2.1 0 1 1 3 1.9c-.6.3-1 .8-1 1.5v.3"/><circle class="solid" cx="12" cy="15.3" r="1.1"/>'
};
function renderHubCard(view, shape='row'){
  const tone=view.slice(3);
  return `<button type="button" class="hub-${shape} tone-${tone}" data-setting="ws-nav" data-target="${view}">
    <span class="hub-glass" aria-hidden="true"><svg viewBox="0 0 24 24">${hubIcons[tone]}</svg></span>
    <span class="hub-title">${workspaceTitles[view]}</span><span class="ws-chevron" aria-hidden="true"></span>
  </button>`;
}
function renderAllSettings(){
  const ver = info.versionName || '待获取';
  return `<div class="ws-hub">
    <section class="ws-hero-card" aria-label="Prism 版本信息">
      <div class="ws-hero-devices" aria-hidden="true">
        <span class="ws-dev-aura"></span>
        <span class="ws-dev-tablet"><span class="ws-dev-screen"><span class="ws-dev-sheen"></span></span></span>
        <span class="ws-dev-phone"><span class="ws-dev-screen"><span class="ws-dev-sheen"></span></span></span>
      </div>
      <div class="ws-hero-brand">
        <svg class="ws-hero-lockup" viewBox="0 0 512 136" role="img" aria-label="PRISM"><use href="#brand-color-lockup"/></svg>
        <span class="ws-hero-ver tnum">${escapeHtml(ver)}</span>
      </div>
    </section>

    ${renderHubCard('ws-update')}
    <div class="hub-split">
      ${['ws-models','ws-personalize','ws-permissions','ws-data'].map(view=>renderHubCard(view,'tile')).join('')}
    </div>
    ${renderHubCard('ws-support')}
  </div>`;
}
const wsUpdateUi = {channelOpen:false};
function showChannelMenu(open){
  wsUpdateUi.channelOpen=open;
  const wrap=workspaceSession?.layer?.querySelector('.ws-screen-body .ws-channel-wrap');
  if(!wrap)return;
  const trigger=wrap.querySelector('.ws-channel-trigger');
  trigger.classList.toggle('open',open);trigger.setAttribute('aria-expanded',String(open));
  showTransient(wrap.querySelector('.ws-channel-menu'),open);
}
function updateSettings(){
  const updates = info.updates;
  const isBeta = updates?.channel === 'beta';
  const channelLabel = updates ? (isBeta ? 'Beta' : 'Stable') : '待获取';
  const checkBtnLabel = updates?.checking ? '检查中…' : (updates?.status || (updates ? '立即检查' : '待连接'));
  const lastChecked = updates?.lastChecked ? new Date(updates.lastChecked).toLocaleString('zh-CN', {
    month:'numeric',day:'numeric',year:'numeric',hour:'2-digit',minute:'2-digit',hour12:false
  }) : (updates ? '尚未检查' : '待获取');
  const prismVer = info.versionName || '待获取';
  const buildNo = info.versionCode != null ? String(info.versionCode)+(info.buildAbi ? ' ('+info.buildAbi+')' : '') : '待获取';
  const kernelVer = info.linuxKernel || '未读取';
  const codexVer = info.codexVersion || '未读取';
  const agyVer = info.antigravityVersion || '未读取';

  return `<div class="ws-upd-page">
    <div class="info-card ws-card ws-upd-card">
      <button class="ws-row" role="switch" aria-checked="${updates?.autoCheck === true}" data-setting="upd-auto" ${updates ? '' : 'disabled'}>
        <span class="ws-label"><strong>自动检查更新</strong></span>
        <span aria-hidden="true" class="switch ${updates?.autoCheck ? 'on' : ''}"></span>
      </button>

      <div class="ws-row ws-channel-row">
        <span class="ws-label"><strong>更新渠道</strong></span>
        <div class="ws-channel-wrap">
          <button class="ws-channel-trigger" data-setting="upd-channel-toggle" aria-haspopup="listbox" aria-expanded="false" ${updates ? '' : 'disabled'}>
            <span class="ws-channel-dot ${isBeta ? 'is-beta' : 'is-stable'}" aria-hidden="true"></span>
            <span>${channelLabel}</span>
            <svg class="ws-channel-chev" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 9l6 6 6-6"/></svg>
          </button>
            <div class="ws-channel-menu" role="listbox" aria-label="选择更新渠道" hidden>
              <button class="ws-channel-opt ${!isBeta ? 'selected' : ''}" role="option" aria-selected="${!isBeta}" data-setting="upd-channel" data-value="stable">
                <span class="ws-channel-dot is-stable" aria-hidden="true"></span>
                <span class="ws-channel-opt-text"><strong>Stable</strong></span>
                <svg class="ws-channel-check" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 13l4 4L19 7"/></svg>
              </button>
              <button class="ws-channel-opt ${isBeta ? 'selected' : ''}" role="option" aria-selected="${isBeta}" data-setting="upd-channel" data-value="beta">
                <span class="ws-channel-dot is-beta" aria-hidden="true"></span>
                <span class="ws-channel-opt-text"><strong>Beta</strong></span>
                <svg class="ws-channel-check" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 13l4 4L19 7"/></svg>
              </button>
            </div>
        </div>
      </div>
    </div>

    <button class="ws-upd-check-card ${updates?.checking ? 'is-checking' : ''}" data-setting="upd-check" ${!updates || updates.checking ? 'disabled' : ''}>
      <span class="ws-upd-check-ico" aria-hidden="true">
        <svg viewBox="0 0 24 24"><path d="M20 12a8 8 0 1 1-2.34-5.66"/><path d="M20 4v5h-5"/></svg>
      </span>
      <span class="ws-label">
        <strong>检查更新</strong>
        <small class="tnum">上次检查时间：${escapeHtml(lastChecked)}</small>
      </span>
      <span class="ws-upd-check-pill ${!updates?.checking && updates?.status === '已是最新' ? 'is-ok' : ''}">${escapeHtml(checkBtnLabel)}</span>
    </button>

    <section class="ws-group ws-upd-local">
      ${settingsHeading('shield', '本机')}
      <div class="info-card ws-card ws-upd-device-card">
        <div class="ws-spec-row">
          <span class="ws-spec-key">Prism 版本</span>
          <span class="ws-ver-pill tnum">${escapeHtml(prismVer)}</span>
        </div>
        <div class="ws-spec-row">
          <span class="ws-spec-key">内部构建号</span>
          <span class="ws-spec-val tnum">${escapeHtml(buildNo)}</span>
        </div>
        <div class="ws-spec-row">
          <span class="ws-spec-key">Linux 运行内核版本</span>
          <span class="ws-spec-val tnum">${escapeHtml(kernelVer)}</span>
        </div>
        <div class="ws-spec-row">
          <span class="ws-spec-key">Codex CLI 版本</span>
          <span class="ws-spec-val tnum">${escapeHtml(codexVer)}</span>
        </div>
        <div class="ws-spec-row">
          <span class="ws-spec-key">Google Antigravity CLI</span>
          <span class="ws-spec-val tnum">${escapeHtml(agyVer)}</span>
        </div>
      </div>
    </section>
  </div>`;
}
const wsAgentsUi = {
  get agents(){return info.agentProfiles?.items || [];},
  get activeIdx(){return Math.max(0,this.agents.findIndex(a=>a.id===info.agentProfiles?.selectedId));}
};
const wsAgentAvatarTones = ['tone-prism', 'tone-azure', 'tone-violet', 'tone-amber'];

function currentCustomAgent() {
  return wsAgentsUi.agents[wsAgentsUi.activeIdx] || {id:'prism',name:'Prism',avatarTone:0,useAvatar:true,...(info.catalog?.selected||defaultChoice)};
}
function changeAgent(op, args={}, profileId=currentCustomAgent().id){
  nativeAction('agentProfile',{profileId,op,...args});
}

function renderMiniThemeScreen(mode) {
  const half = cls => `<span class="ws-tm-half ${cls}">
    <span class="ws-tm-top"></span>
    <span class="ws-tm-user"><i></i></span>
    <span class="ws-tm-lines"><i></i><i></i><i></i></span>
    <span class="ws-tm-dock"><i></i></span>
  </span>`;
  if (mode === 'system') {
    return `<span class="ws-tm-screen is-split">${half('is-light')}${half('is-dark')}</span>`;
  }
  return `<span class="ws-tm-screen ${mode === 'dark' ? 'is-dark' : 'is-light'}">${half(mode === 'dark' ? 'is-dark' : 'is-light')}</span>`;
}

function personalizeSettings(){
  const theme = info.theme;
  const size = info.chatSize ?? 1;
  const mode = info.launchMode ?? 0;
  const taskIsland = info.taskIsland !== false;
  const themeItems = [
    { value: 'system', label: '跟随' },
    { value: 'light', label: '雾白' },
    { value: 'dark', label: '曜黑' }
  ];
  const sizeItems = [
    { value: 0, label: '紧凑', cls: 'sz-sm' },
    { value: 1, label: '标准', cls: 'sz-md' },
    { value: 2, label: '大字', cls: 'sz-lg' }
  ];
  const modeItems = [
    { value: 0, label: '留在 Prism' },
    { value: 1, label: taskIsland && info.islandAllowed ? '顶部任务岛' : '系统画中画' },
    { value: 2, label: '仅返回后台' }
  ];

  return `<div class="ws-pers-page">
    <section class="ws-group">
      ${settingsHeading('appearance', '外观')}
      <div class="info-card ws-card ws-sub-card ws-pers-card">
        <div class="ws-pers-block">
          <p class="ws-pers-title">主题</p>
          <div class="ws-theme-grid" role="radiogroup" aria-label="主题预览">
            ${themeItems.map(it => `
              <button class="ws-theme-tile ${theme === it.value ? 'active' : ''}" role="radio" aria-checked="${theme === it.value}" data-setting="pers-theme" data-value="${it.value}" aria-label="${it.label}">
                ${renderMiniThemeScreen(it.value)}
              </button>
            `).join('')}
          </div>
          <div class="seg-row ws-segment" role="group" aria-label="主题">
            ${themeItems.map(it => `<button class="seg-btn ${theme === it.value ? 'active' : ''}" aria-pressed="${theme === it.value}" data-setting="pers-theme" data-value="${it.value}">${it.label}</button>`).join('')}
          </div>
        </div>

        <div class="ws-pers-block">
          <p class="ws-pers-title">对话字号</p>
          <div class="ws-font-grid" aria-hidden="true">
            ${sizeItems.map(it => `<button class="ws-font-sample ${it.cls} ${size === it.value ? 'active' : ''}" tabindex="-1" data-setting="pers-size" data-value="${it.value}">Aa</button>`).join('')}
          </div>
          <div class="seg-row ws-segment" role="group" aria-label="对话字号">
            ${sizeItems.map(it => `<button class="seg-btn ${size === it.value ? 'active' : ''}" aria-pressed="${size === it.value}" data-setting="pers-size" data-value="${it.value}">${it.label}</button>`).join('')}
          </div>
        </div>

        <button class="ws-row" role="switch" aria-checked="${!!info.reduceMotion}" data-setting="pers-motion">
          <span class="ws-label"><strong>减少动效</strong></span>
          <span aria-hidden="true" class="switch ${info.reduceMotion ? 'on' : ''}"></span>
        </button>
      </div>
    </section>

    <section class="ws-group ws-models-section">
      ${settingsHeading('operate', '操作')}
      <div class="info-card ws-card ws-sub-card ws-pers-card">
        <div class="ws-pers-block">
          <p class="ws-pers-title">发送任务后</p>
          <div class="seg-row ws-segment" role="group" aria-label="发送任务后">
            ${modeItems.map(it => `<button class="seg-btn ${mode === it.value ? 'active' : ''}" aria-pressed="${mode === it.value}" data-setting="pers-launch" data-value="${it.value}">${it.label}</button>`).join('')}
          </div>
        </div>
        ${settingSwitch('task_island', '跨应用显示任务岛', '', taskIsland)}
        ${taskIsland && !info.islandAllowed ? settingLink('islandPermission', '悬浮窗权限', '去授权') : ''}
        ${settingLink('previewIsland', '预览任务岛')}
      </div>
    </section>
  </div>`;
}

function customAgentSettings() {
  const agent = currentCustomAgent();
  const folders=info.agentFolders?.[agent.id]||[];
  const prov = providerById(agent.provider) || providerList[0];

  return `<div class="ws-agent-page">
    <section class="ws-agent-hero-card">
      <div class="ws-agent-rail" role="tablist" aria-label="智能体配置槽位">
        <span class="ws-agent-rail-lbl">配置</span>
        ${wsAgentsUi.agents.map((a, i) => `
          <button class="ws-rail-btn ${i === wsAgentsUi.activeIdx ? 'active' : ''}" role="tab" aria-selected="${i === wsAgentsUi.activeIdx}" data-setting="agent-select" data-value="${i}" aria-label="配置 ${i + 1}">${i + 1}</button>
        `).join('')}
        ${wsAgentsUi.agents.length < 5 ? '<button class="ws-rail-btn is-add" data-setting="agent-add" aria-label="新建配置">＋</button>' : ''}
      </div>

      <div class="ws-agent-stage">
        <div class="ws-agent-avatar-wrap">
          ${profileAvatarMarkup(agent.avatarTone)}
          <button class="ws-avatar-edit-btn" data-setting="agent-avatar-cycle" aria-label="编辑头像" title="切换头像样式">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16.8 4.4a2 2 0 0 1 2.8 2.8L9.2 17.6 5 18.8l1.2-4.2L16.8 4.4Z"/></svg>
          </button>
        </div>
        <div class="ws-agent-stage-name" id="ws-agent-live-name">${escapeHtml(agent.name.trim() || '未命名智能体')}</div>
      </div>
    </section>

    <section class="ws-group ws-agent-section">
      <div class="info-card ws-card ws-sub-card ws-agent-form-card">
        <div class="ws-agent-field">
          <div class="ws-agent-field-head">
            <strong>智能体名称</strong>
            <small>设置在对话框中显示的名称</small>
          </div>
          <input class="ws-agent-input" id="ws-agent-name-input" data-profile="${escapeHtml(agent.id)}" type="text" maxlength="24" placeholder="输入智能体名称" value="${escapeHtml(agent.name)}">
        </div>

        <div class="ws-agent-field">
          <div class="ws-agent-field-head">
            <strong>模型设置</strong>
            <small>设置驱动该智能体的模型</small>
          </div>
          <button class="ws-agent-model-btn" data-setting="ws-open-agent-model-picker" aria-haspopup="dialog">
            <span class="prov-ico c-${prov.icon} ws-picker-prov-ico" aria-hidden="true">${providerMark(prov.icon)}</span>
            <span class="ws-agent-model-name">${escapeHtml(modelDisplayName(agent.provider,agent.model))}</span>
            <span class="ws-chevron" aria-hidden="true"></span>
          </button>
        </div>

        <div class="ws-agent-field">
          <div class="ws-agent-field-head">
            <strong>专属文件夹</strong>
            <small>仅当前智能体可用，切换模型后仍可访问。</small>
          </div>
          <div class="ws-workspace-chips">
            <button class="ws-ws-add-btn" data-setting="agent-add-folder" aria-label="添加专属文件夹">＋</button>
            ${folders.length
              ? folders.map(f => `<span class="ws-ws-chip"><span title="${escapeHtml(f.uri||f.label)}">${escapeHtml(f.label)}</span>${f.write?'':'<small>只读</small>'}<button data-setting="agent-remove-folder" data-value="${escapeHtml(f.id)}" aria-label="移除 ${escapeHtml(f.label)}">×</button></span>`).join('')
              : `<span class="ws-ws-empty">${info.folderError?'读取授权异常':'无'}</span>`}
          </div>
        </div>

        <button class="ws-row" role="switch" aria-checked="${agent.useAvatar}" data-setting="agent-use-avatar">
          <span class="ws-label">
            <strong>使用助手头像</strong>
            <small>在聊天中展示助手头像与名称</small>
          </span>
          <span aria-hidden="true" class="switch ${agent.useAvatar ? 'on' : ''}"></span>
        </button>
      </div>
    </section>

    <section class="ws-group ws-agent-section">
      <div class="info-card ws-card ws-sub-card">
        <button class="ws-row" data-setting="ws-nav" data-target="ws-agent-prompt">
          <span class="ws-entry-ico tone-models ws-row-ico" aria-hidden="true">${settingIcon('prompt')}</span>
          <span class="ws-row-title">提示词</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
        <button class="ws-row" data-setting="ws-nav" data-target="ws-agent-memory">
          <span class="ws-entry-ico tone-data ws-row-ico" aria-hidden="true">${settingIcon('memory')}</span>
          <span class="ws-row-title">记忆</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
        <button class="ws-row" data-setting="ws-nav" data-target="ws-agent-request">
          <span class="ws-entry-ico tone-support ws-row-ico" aria-hidden="true">${settingIcon('request')}</span>
          <span class="ws-row-title">自定义请求</span>
          <span class="ws-chevron" aria-hidden="true"></span>
        </button>
      </div>
    </section>
  </div>`;
}

function previewCustomAgentName(val) {
  const live = document.getElementById('ws-agent-live-name');
  if (live) live.textContent = val.trim() || '未命名智能体';
}

function profileAvatarMarkup(tone) {
  return `<div class="ws-agent-avatar ${wsAgentAvatarTones[tone]||wsAgentAvatarTones[0]}" aria-hidden="true">
    <svg viewBox="0 0 24 24"><path d="M12 3.2 14.3 9.7 20.8 12 14.3 14.3 12 20.8 9.7 14.3 3.2 12 9.7 9.7 12 3.2Z"/></svg>
  </div>`;
}

let wsPromptExpanded = false, wsMemoryTab = 'content', wsContextRequest = 0;
const wsContextPending = new Map();
const wsRuleDirections = {send:'发送',receive:'接收',both:'收发'};

function selectedAgentContext(){
  const id=currentCustomAgent()?.id;
  return id && info.agentContext?.agentId===id ? info.agentContext : null;
}
function contextWrite(context,key,fields={},callback){
  if(!context||!port){showToast('设备连接尚未就绪');return;}
  const requestId=callback?'ac-'+(++wsContextRequest):'';
  if(callback)wsContextPending.set(requestId,callback);
  nativeAction('agentContext',{agentId:context.agentId,key,requestId,...fields});
}
function finishContextWrite(data){
  const callback=wsContextPending.get(data.requestId);
  wsContextPending.delete(data.requestId);
  if(callback)callback(data.error||'');
}
function saveSystemInput(field){
  const context=selectedAgentContext();
  if(!context||context.agentId!==field.dataset.agent||!port)return;
  if((field.pendingValue??field.defaultValue)===field.value)return;
  field.pendingValue=field.value;
  contextWrite(context,'systemPrompt',{value:field.value});
}
for(const type of ['input','compositionend','change'])document.addEventListener(type,event=>{
  const field=event.target;
  if(field.id==='ws-sys-prompt'&&!event.isComposing)saveSystemInput(field);
  if(field.id==='ws-agent-name-input'&&field.dataset.profile===currentCustomAgent().id){
    previewCustomAgentName(field.value);
    if(!event.isComposing && (field.pendingValue??field.defaultValue)!==field.value){
      field.pendingValue=field.value;
      changeAgent('name',{value:field.value},field.dataset.profile);
    }
  }
});
document.addEventListener('focusout',event=>{
  const field=event.target;
  if(!field.matches('#ws-agent-name-input,#ws-sys-prompt') || field.pendingValue!==undefined)return;
  if(field.value!==field.defaultValue)field.value=field.defaultValue;
  if(field.id==='ws-agent-name-input')previewCustomAgentName(field.value);
});

function contextEditor(context,key,entry=null){
  if(!context)return;
  const row=entry||{}, isChat=key==='chatPrompt', isMemory=key==='items', isRule=key==='regexRules';
  const title=isChat?'本对话系统提示词':(entry?'编辑':'新增')+(isMemory?'记忆':isRule?'正则规则':'预设消息');
  const options=(id,label,choices,selected)=>'<label for="'+id+'">'+label+'</label><select class="ws-agent-input" id="'+id+'">'+
    choices.map(([val,name])=>'<option value="'+val+'"'+(val===selected?' selected':'')+'>'+name+'</option>').join('')+'</select>';
  const field=(id,label,max,val,rows)=>'<label for="'+id+'">'+label+'</label><textarea class="ws-instructions" id="'+id+'" rows="'+rows+
    '" maxlength="'+max+'">'+escapeHtml(val||'')+'</textarea>';
  let body='';
  if(isChat)body=field('ac-text','本对话下次发送时使用',4000,context.chatPrompt??context.systemPrompt,5);
  else if(isMemory)body=options('ac-group','分组',['关于你','话题','事务'].map(g=>[g,g]),row.group||'关于你')+
    field('ac-title','标题',64,row.title,1)+field('ac-text','内容',512,row.summary,4);
  else if(isRule)body=options('ac-direction','消息方向（接收时按完整消息转换）',Object.entries(wsRuleDirections),row.direction||'both')+
    field('ac-pattern','匹配表达式（RE2）',128,row.pattern,2)+field('ac-text','替换文字（原样替换，可留空）',256,row.replacement,2);
  else body=options('ac-role','角色',[['user','用户'],['assistant','助手']],row.role||'user')+field('ac-text','消息内容',800,row.text,4);
  const layer=sheet(title,body+'<div class="ws-editor-foot"><small role="status"></small>'+
    (entry?'<button class="btn-danger" data-remove>删除</button>':'')+
    (isChat&&context.chatPrompt!=null?'<button class="btn-ghost" data-inherit>恢复智能体提示词</button>':'')+
    '<button class="btn-ghost" data-sheet-close>取消</button><button class="btn-primary" data-save>保存</button></div>');
  const value=id=>layer.querySelector('#ac-'+id).value;
  const save=layer.querySelector('[data-save]'),status=layer.querySelector('[role="status"]');
  function submit(fields){
    if(!port){status.textContent='设备连接尚未就绪';return;}
    if(save.disabled)return;
    save.disabled=true;
    contextWrite(context,key,{entryId:row.id||'',shared:context.globalShare,...fields},error=>{
      if(!layer.isConnected){if(error)showToast(error);return;}
      save.disabled=false;
      if(error)status.textContent=error;
      else if(sheetStack.at(-1)?.layer===layer)closeSheet();
    });
  }
  save.onclick=()=>{
    if(isChat)submit({taskId:context.taskId,value:value('text')});
    else if(isMemory)submit({group:value('group'),title:value('title'),summary:value('text')});
    else if(isRule)submit({direction:value('direction'),pattern:value('pattern'),replacement:value('text')});
    else submit({role:value('role'),text:value('text')});
  };
  const inherit=layer.querySelector('[data-inherit]');
  if(inherit)inherit.onclick=()=>submit({taskId:context.taskId,inherit:true});
  const remove=layer.querySelector('[data-remove]');
  if(remove)remove.onclick=()=>confirmSheet({title:'删除条目？',message:'这将从当前列表移除此条目。',confirmLabel:'删除',danger:true,onConfirm:()=>submit({remove:true})});
}

function promptEntries(key,entries){
  return entries.map(row=>{
    const label=key==='presets'?(row.role==='user'?'用户消息':'助手消息'):(wsRuleDirections[row.direction]+'规则');
    const value=key==='presets'?row.text:row.pattern;
    return '<button class="ws-row" data-setting="prompt-edit" data-key="'+key+'" data-value="'+escapeHtml(row.id)+'">'+
      '<span class="ws-label"><strong>'+label+'</strong><small>'+escapeHtml(value.slice(0,80))+'</small></span><span class="ws-chevron" aria-hidden="true"></span></button>';
  }).join('');
}

function promptSettings() {
  const wsPromptUi=selectedAgentContext();
  if(!wsPromptUi)return '<p class="kv-sub">正在读取智能体设置</p>';
  const value=wsPromptUi.systemPrompt;
  return `<div class="ws-prompt-page">
    <div class="info-card ws-card ws-sub-card ws-prompt-card">
      <div class="ws-prompt-block">
        <div class="ws-prompt-head">
          <strong>系统提示词</strong>
          <div class="ws-prompt-tools">
            <button class="ws-mini-ico-btn" data-setting="prompt-expand" aria-label="${wsPromptExpanded ? '收起输入框' : '展开输入框'}" title="${wsPromptExpanded ? '收起' : '展开'}">
              <svg viewBox="0 0 24 24" aria-hidden="true">${wsPromptExpanded
                ? '<path d="M9 4v5H4M15 4v5h5M9 20v-5H4M15 20v-5h5"/>'
                : '<path d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5"/>'}</svg>
            </button>
            <button class="ws-mini-ico-btn" data-setting="prompt-reset-sys" aria-label="清空系统提示词" title="清空">
              <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 12a8 8 0 1 1 2.34 5.66"/><path d="M4 20v-5h5"/></svg>
            </button>
          </div>
        </div>
        <textarea class="ws-prompt-textarea ${wsPromptExpanded ? 'is-tall' : ''}" id="ws-sys-prompt" data-agent="${escapeHtml(wsPromptUi.agentId)}" rows="${wsPromptExpanded ? 10 : 5}" maxlength="4000" placeholder="输入系统提示词…">${escapeHtml(value)}</textarea>
      </div>

      <button class="ws-row" role="switch" aria-checked="${wsPromptUi.perChatPrompt}" data-setting="prompt-per-chat">
        <span class="ws-label">
          <strong>独立对话系统提示</strong>
          <small>允许在单个对话中单独覆盖系统提示词</small>
        </span>
        <span aria-hidden="true" class="switch ${wsPromptUi.perChatPrompt ? 'on' : ''}"></span>
      </button>
      ${wsPromptUi.perChatPrompt&&wsPromptUi.taskId&&wsPromptUi.taskId===screen.task?.id?settingLink('prompt-chat','本对话系统提示词',wsPromptUi.chatPrompt==null?'沿用智能体':'已单独设置'):''}
    </div>

    <div class="info-card ws-card ws-sub-card ws-prompt-section">
      <div class="ws-row ws-prompt-action-row">
        <span class="ws-label">
          <strong>预设聊天消息</strong>
          <small>为新对话自动注入初始消息${wsPromptUi.presets.length ? ` · 已设 ${wsPromptUi.presets.length} 条` : ''}</small>
        </span>
        <button class="ws-ws-add-btn" data-setting="prompt-add-preset" aria-label="添加预设聊天消息">＋</button>
      </div>
      ${promptEntries('presets',wsPromptUi.presets)}
      <div class="ws-row ws-prompt-action-row">
        <span class="ws-label">
          <strong>消息正则表达式</strong>
          <small>在收发消息前按规则转换文本${wsPromptUi.regexRules.length ? ` · 已设 ${wsPromptUi.regexRules.length} 条` : ''}</small>
        </span>
        <button class="ws-ws-add-btn" data-setting="prompt-add-regex" aria-label="添加消息正则表达式">＋</button>
      </div>
      ${promptEntries('regexRules',wsPromptUi.regexRules)}
    </div>
  </div>`;
}

function memorySettings() {
  const wsMemoryUi=selectedAgentContext();
  if(!wsMemoryUi)return '<p class="kv-sub">正在读取智能体设置</p>';
  const isSettings = wsMemoryTab === 'settings';
  const groupOrder = ['关于你', '话题', '事务'];
  const grouped = groupOrder.map(g => ({
    name: g,
    items: wsMemoryUi.items.filter(it => it.group === g)
  })).filter(g => g.items.length);

  return `<div class="ws-mem-page">
    <div class="ws-mem-tabs">
      <div class="seg-row ws-mem-seg" role="tablist" aria-label="记忆视图切换" style="--tab-index:${isSettings ? 1 : 0}">
        <button class="seg-btn ${!isSettings ? 'active' : ''}" role="tab" aria-selected="${!isSettings}" data-setting="mem-tab" data-value="content">记忆内容</button>
        <button class="seg-btn ${isSettings ? 'active' : ''}" role="tab" aria-selected="${isSettings}" data-setting="mem-tab" data-value="settings">记忆设置</button>
      </div>
    </div>

    ${!isSettings ? `
      <div class="ws-mem-toolbar">
        <span class="ws-mem-count tnum">共 ${wsMemoryUi.items.length} 条记忆</span>
        <button class="ws-mem-add-pill" data-setting="mem-add">＋ 新增</button>
      </div>

      ${grouped.map(g => `
        <section class="ws-group ws-mem-group">
          <h3 class="ws-section-label">${escapeHtml(g.name)}</h3>
          <div class="info-card ws-card ws-sub-card">
            ${g.items.map(it => `
              <div class="ws-row ws-mem-row">
                <div class="ws-mem-main">
                  <strong>${escapeHtml(it.title)}</strong>
                  <p>${escapeHtml(it.summary)}</p>
                  <span class="ws-mem-time tnum">${escapeHtml(new Date(it.updatedAt).toLocaleString('zh-CN'))} 更新</span>
                </div>
                <button class="ws-mem-more" data-setting="mem-delete" data-value="${escapeHtml(it.id)}" aria-label="管理 ${escapeHtml(it.title)}">
                  <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="5.5" r="1.5"/><circle cx="12" cy="12" r="1.5"/><circle cx="12" cy="18.5" r="1.5"/></svg>
                </button>
              </div>
            `).join('')}
          </div>
        </section>
      `).join('')}
    ` : `
      <section class="ws-group ws-mem-settings-group">
        <div class="info-card ws-card ws-sub-card">
          <button class="ws-row" role="switch" aria-checked="${wsMemoryUi.enabled}" data-setting="mem-toggle" data-key="enabled">
            <span class="ws-label">
              <strong>启用记忆</strong>
              <small>在非临时对话中参考记忆。按你的要求保存或修改，删除前需确认。</small>
            </span>
            <span aria-hidden="true" class="switch ${wsMemoryUi.enabled ? 'on' : ''}"></span>
          </button>
          <button class="ws-row" role="switch" aria-checked="${wsMemoryUi.globalShare}" data-setting="mem-toggle" data-key="globalShare">
            <span class="ws-label">
              <strong>全局共享记忆</strong>
              <small>切换到共享库，个人库中的条目仍单独保存</small>
            </span>
            <span aria-hidden="true" class="switch ${wsMemoryUi.globalShare ? 'on' : ''}"></span>
          </button>
          <button class="ws-row" role="switch" aria-checked="${wsMemoryUi.refHistory}" data-setting="mem-toggle" data-key="refHistory">
            <span class="ws-label">
              <strong>参考历史对话</strong>
              <small>附上近期摘要，允许模型检索此智能体其他未归档的对话。</small>
            </span>
            <span aria-hidden="true" class="switch ${wsMemoryUi.refHistory ? 'on' : ''}"></span>
          </button>
        </div>
      </section>
    `}
  </div>`;
}

function renderSubPlaceholder(title, iconName, tone) {
  return `<div class="info-card ws-placeholder-card">
    <span class="ws-entry-ico tone-${tone} ws-placeholder-ico" aria-hidden="true">${settingIcon(iconName)}</span>
    <strong>${escapeHtml(title)}</strong>
    <p>此子菜单待后续设计。</p>
  </div>`;
}
function permissionProgress(groups) {
  const required = groups.filter(group => !group.optional);
  const permissions = required.flatMap(group => group.rows || []);
  const total = permissions.length, done = permissions.filter(p => p.granted).length;
  const ready = total > 0 && required.every(group => group.rows?.length);
  const lit = ready && done === total;
  const title = !ready ? '正在读取权限' : lit ? '光路已导通' : `还有 ${total - done} 项待授权`;
  return {required, permissions, total, done, ready, lit, title};
}
function permissionOverview(groups, anchor=true) {
  const {required, total, done, ready, lit, title} = permissionProgress(groups);
  const colors = ['#e53844','#eb7320','#d9a71a','#119f96','#197fb8','#8549b8'];
  let segment = 0;
  const bands = required.filter(group => group.rows?.length).map(group => `
    <div class="pm-band" style="--n:${group.rows.length}"><div class="pm-band-segs">
      ${group.rows.map(p => `<span class="pm-seg${p.granted ? ' on' : ''}" style="--c:${colors[segment++ % colors.length]}" title="${escapeHtml(p.name)}"></span>`).join('')}
    </div><span class="pm-band-name">${group.short}</span></div>`).join('');
  return `<section class="pm-hero${lit ? ' lit' : ''}"${anchor?' id="ws-permissions"':''} aria-live="polite">
    <div class="pm-head">
      <svg class="pm-prism" viewBox="0 0 212 136" aria-hidden="true"><use href="#brand-prism-mark"/></svg>
      <h3 class="pm-title">${title}</h3>${ready ? `<span class="pm-count"><b>${done}</b> / ${total}</span>` : ''}
    </div>${ready ? `<div class="pm-spectrum" aria-hidden="true">${bands}</div>` : ''}</section>`;
}
function permissionGroups() {
  const main = info.permissions?.length ? info.permissions.filter(p => p.key === 'a11y' || p.key === 'notif') : null;
  return [
    {name:'任务权限', short:'任务', tone:'task', rows:main},
    {name:'系统访问', short:'系统', tone:'system', rows:info.systemAccess, id:'ws-system'},
    {name:'按需授权', optional:true, tone:'optional', rows:info.optionalPerms,
      extra:permissionRow('details', '系统应用信息', 'data-setting="details"', permissionChevron)}
  ];
}
function permissionsSettings() {
  const groups = permissionGroups();
  const section = (name, tone, content, id) => `<section class="pm-section"${id ? ` id="${id}"` : ''}>
    <h3 class="pm-label">${name}</h3><div class="pm-card pm-${tone}">${content}</div></section>`;
  const toggle = (key, label, on) => permissionRow(key, label, `data-setting="${key}" role="switch" aria-checked="${!!on}"`,
    '<span class="pm-switch" aria-hidden="true"></span>');
  const battery = info.batteryStatus ? `<span class="pm-detail">${escapeHtml(info.batteryStatus)}</span>` : '';
  return permissionOverview(groups) + groups.map(group =>
    section(group.name, group.tone, permissionRows(group.rows) + (group.extra || ''), group.id)).join('') +
    section('后台运行', 'run', toggle('resident', '通知栏驻留', screen.resident) +
      toggle('fold_recents', '驻留时隐藏最近任务卡', info.foldRecents) +
      permissionRow('batterySettings', '电池与后台限制', 'data-setting="batterySettings"', battery + permissionChevron));
}

function syncPermissionOverview(hero, progress, title=progress.title) {
  hero.classList.toggle('lit', progress.lit);
  updateText(hero.querySelector('.pm-title'), title);
  updateText(hero.querySelector('.pm-count b'), String(progress.done));
  hero.querySelectorAll('.pm-seg').forEach((segment,i) => {
    const p=progress.permissions[i];
    segment.classList.toggle('on', !!p.granted);
    if (segment.title !== p.name) segment.title = p.name;
  });
}

function syncPermissionPage(panel) {
  const hero = panel.querySelector('.pm-hero'), groups = permissionGroups();
  const progress = permissionProgress(groups), {total, ready} = progress;
  const rows = groups.flatMap(group => group.rows || []);
  const buttons = panel.querySelectorAll('.pm-row[data-key]'), segments = panel.querySelectorAll('.pm-seg');
  // The first device snapshot mounts the real controls. Later readbacks keep their focus and transitions.
  if (!hero || !ready || panel.querySelector('.pm-loading') || !info.optionalPerms ||
      total !== segments.length || buttons.length !== rows.length ||
      rows.some((p,i) => p.key !== buttons[i].dataset.key)) return false;
  syncPermissionOverview(hero,progress);
  rows.forEach((p,i) => {
    updateText(buttons[i].querySelector('strong'), p.name);
    const pill = buttons[i].querySelector('.pm-state');
    updateText(pill,p.state);
    pill.classList.toggle('need', !p.granted);
  });
  for (const [key,on] of [['resident',screen.resident],['fold_recents',info.foldRecents]]) {
    const button = panel.querySelector(`[data-setting="${key}"]`);
    if (button.getAttribute('aria-checked') !== String(!!on)) button.setAttribute('aria-checked', String(!!on));
  }
  const battery = panel.querySelector('[data-setting="batterySettings"]');
  let detail = battery.querySelector('.pm-detail');
  if (info.batteryStatus) {
    if (!detail) {
      detail = document.createElement('span');detail.className = 'pm-detail';
      battery.insertBefore(detail, battery.lastElementChild);
    }
    updateText(detail,info.batteryStatus);
  } else detail?.remove();
  return true;
}
const dataSupportPaths={
  chat:'<path class="ds-fill" d="M5 6.5A2.5 2.5 0 0 1 7.5 4h9A2.5 2.5 0 0 1 19 6.5v7A2.5 2.5 0 0 1 16.5 16H11l-4 3.5V16H7.5A2.5 2.5 0 0 1 5 13.5Z"/><path d="M9 9h6M9 12h4"/>',
  history:'<rect class="ds-fill" x="4" y="4" width="16" height="16" rx="3.5"/><path d="M8 9h8M8 12.5h8M8 16h5"/>',
  stats:'<path d="M5 20h14M7 20v-6M12 20V5M17 20V9"/>',
  export:'<path d="M12 3v11m-4-4 4 4 4-4M5 15v4a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-4"/>',
  folder:'<path class="ds-fill" d="M3.5 8V6.5a2 2 0 0 1 2-2h4l2 2.5h7a2 2 0 0 1 2 2v8.5a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2Z"/>',
  add:'<path d="M12 6v12M6 12h12"/>',
  remove:'<path d="M6 6l12 12M18 6 6 18"/>',
  terminal:'<path d="m6 8 4 4-4 4M12.5 16H18"/>',
  prepare:'<path d="M20 12a8 8 0 1 1-2.34-5.66M20 4v5h-5"/>',
  copy:'<rect x="8" y="8" width="12" height="12" rx="2.5"/><path d="M16 8V6.5A2.5 2.5 0 0 0 13.5 4h-7A2.5 2.5 0 0 0 4 6.5v7A2.5 2.5 0 0 0 6.5 16H8"/>',
  help:'<circle class="ds-fill" cx="12" cy="12" r="8.5"/><path d="M9.6 9.4a2.4 2.4 0 1 1 3.4 2.2c-.6.3-1 .9-1 1.6v.3"/><circle cx="12" cy="16.4" r="1" fill="currentColor" stroke="none"/>',
  file:'<path class="ds-fill" d="M13.5 3.5H6.5A1.5 1.5 0 0 0 5 5v14a1.5 1.5 0 0 0 1.5 1.5h10A1.5 1.5 0 0 0 18 19V8Z"/><path d="M13.5 3.5V8H18M8.5 13h6M8.5 16.5h4"/>'
};
function dataSupportIcon(name){
  return `<svg class="ds-icon" aria-hidden="true" viewBox="0 0 24 24">${dataSupportPaths[name]}</svg>`;
}
function dataSupportGlass(name){
  return `<span class="ds-glass" aria-hidden="true">${dataSupportIcon(name)}</span>`;
}
function dataTaskCounts(){
  return [records.length,records.filter(r=>r.phase==='COMPLETED').length,state.archivedTasks.length];
}
function dataSettings(){
  const counts=dataTaskCounts();
  const statCells=['任务','已完成','已归档'].map((label,i)=>
    `<div class="ds-stat"><b>${historyLoaded?number(counts[i]):'—'}</b><span>${label}</span></div>`).join('');
  return `<section class="ds-hero" aria-label="本机对话">
    <h3 class="ds-hero-title">${dataSupportGlass('chat')}本机对话</h3>
    <div class="ds-stats" aria-busy="${!historyLoaded}" aria-label="${historySummary()}">${statCells}</div>
    <button class="ds-row" data-setting="history">${dataSupportGlass('history')}<span class="ds-name">管理任务记录</span><span class="ws-chevron" aria-hidden="true"></span></button>
    <button class="ds-row" data-setting="stats">${dataSupportGlass('stats')}<span class="ds-name">用量统计</span><span class="ws-chevron" aria-hidden="true"></span></button>
  </section>
  <section class="ds-section"><h3 class="ds-label" id="ws-folders">全局授权文件夹 · 所有智能体和模型共用</h3>
    <div class="ds-card ds-folders">${folderList()}
      <button class="ds-row ds-add" data-setting="addFolder">${dataSupportGlass('add')}<span class="ds-name">添加文件夹</span></button>
    </div>
  </section>
  <section class="ds-card ds-export">
    <button class="ds-row" data-setting="exportChats" ${records.length?'':'disabled'}>
      ${dataSupportGlass('export')}<span class="ds-name">导出全部聊天数据</span>
      <span class="ws-count">ZIP</span><span class="ws-chevron" aria-hidden="true"></span>
    </button>
  </section>`;
}
function historySettings(){
  return `<input type="search" id="ws-history-search" class="drawer-search" placeholder="搜索任务记录与已归档…" aria-label="搜索任务记录"
    oninput="refreshHistoryList(this.parentElement)">
    <div id="ws-history-results" class="task-slot" data-history-list></div>`;
}
const supportQuestions=[
  {key:'screenHelp',icon:'help',question:'Prism 读不到屏幕怎么办？',target:'ws-permissions',link:'前往权限管理',
    answer:'在「权限管理」中打开<b>无障碍屏幕操作</b>。如果已开启但仍显示未连接，请在系统设置中关闭后重新开启，再回到原任务继续。'},
  {key:'filesHelp',icon:'file',question:'到哪里找任务交付的文件？',target:'ws-data',link:'前往数据管理',
    answer:'在任务记录里打开对应对话，点回复下方的文件卡片即可预览。可在「数据管理」添加全局授权文件夹，或在「自定义智能体」添加专属文件夹，再在任务里说明目录名称。'}
];
function toggleSupportHelp(button){
  const entry=workspaceSession?.path.at(-1)||state;
  const key=button.dataset.setting;
  entry.supportHelp=entry.supportHelp===key?null:key;
  drawDrawer();
  button.focus({preventScroll:true});
}
function supportPhaseLabel(){
  return {IDLE:'待准备',PREPARING:'准备中',RUNNING:'执行中',READY:'已就绪',FAILED:'异常'}[screen.runtimePhase]||'正在读取';
}
function supportSettings(){
  const phase=screen.runtimePhase;
  const open=(workspaceSession?.path.at(-1)||state).supportHelp;
  const questions=supportQuestions.map(q=>`<div class="ds-faq">
    <button class="ds-row" data-setting="${q.key}" aria-expanded="${open===q.key}" aria-controls="ds-answer-${q.key}">
      ${dataSupportGlass(q.icon)}<span class="ds-name">${q.question}</span><span class="ws-chevron" aria-hidden="true"></span></button>
    <div class="ds-reveal" id="ds-answer-${q.key}"${open===q.key?'':' hidden inert'}><div class="ds-clip"><div class="ds-answer">${q.answer}<br>
      <button class="ds-help-link" data-setting="ws-nav" data-target="${q.target}">${q.link}<span class="ws-chevron" aria-hidden="true"></span></button></div></div></div>
    </div>`).join('');
  return `<section class="ds-runtime" aria-label="本机诊断" data-phase="${escapeHtml(phase)}">
    <div class="ds-runtime-id"><span class="ds-terminal" aria-hidden="true">${dataSupportIcon('terminal')}<i></i></span>
      <div class="ds-runtime-text"><span>Linux 运行环境</span><strong role="status">${supportPhaseLabel()}</strong></div></div>
    <div class="ds-runtime-actions">
      <button data-setting="prepare"${screen.busy||phase==='PREPARING'?' disabled':''}>${dataSupportIcon('prepare')}准备运行环境</button>
      <button data-setting="diagnostics">${dataSupportIcon('copy')}复制诊断摘要</button></div>
  </section>
  <section class="ds-section"><h3 class="ds-label">使用帮助</h3><div class="ds-card ds-help">${questions}
    <button class="ds-row" data-setting="onboarding">${dataSupportGlass('help')}<span class="ds-name">快速设置</span><span class="ws-chevron" aria-hidden="true"></span></button></div></section>`;
}
function syncDataDisclosure(row,open){
  const body=row.querySelector('.ds-reveal');
  if(body.hidden===!open)return;
  const toggle=row.querySelector('[aria-expanded]');
  if(!open&&body.contains(document.activeElement))toggle.focus({preventScroll:true});
  toggle.setAttribute('aria-expanded',String(open));
  body.toggleAttribute('inert',!open);
  body.hidden=!open;
}
function syncDataFolderRow(row,f){
  syncDataDisclosure(row,removingFolderId===f.id);
  const previous=row.folderGrant;
  if(previous&&previous.label===f.label&&previous.uri===f.uri&&previous.write===f.write)return;
  row.folderGrant=f;
  const name=row.querySelector('.ds-name');
  if(name.matches('details')!==!!f.uri){
    name.outerHTML=dataFolderName(f);
  }else if(f.uri){
    updateText(name.querySelector('summary'),f.label);
    updateText(name.querySelector('small'),f.uri);
  }else updateText(name,f.label);
  const permission=row.querySelector('.ds-perm'),label=`解除 ${f.label} 授权`;
  updateText(permission,f.write?'可读写':'只读');
  permission.classList.toggle('is-readonly',!f.write);
  row.querySelector('.ds-remove').setAttribute('aria-label',label);
  row.querySelector('.ds-confirm').setAttribute('aria-label',label);
}
function syncDataFolders(card){
  const add=card.querySelector('.ds-add'),message=dataFolderMessage();
  const grants=message?[]:info.folders, ids=new Set(grants.map(f=>f.id));
  const rows=new Map();
  for(const row of card.querySelectorAll('.ds-folder')){
    const id=row.dataset.folderKey;
    if(ids.has(id))rows.set(id,row);
    else{
      if(row.contains(document.activeElement))add.focus({preventScroll:true});
      row.remove();
    }
  }
  let note=card.querySelector('.ds-folder-note');
  if(message){
    if(!note){
      note=document.createElement('p');note.className='ds-folder-note';note.setAttribute('role','status');
      card.insertBefore(note,add);
    }
    updateText(note,message);
    return;
  }
  note?.remove();
  let previous=null;
  for(const f of grants){
    let row=rows.get(f.id);
    if(row)syncDataFolderRow(row,f);
    else{
      const template=document.createElement('template');
      template.innerHTML=dataFolderRow(f);
      row=template.content.firstElementChild;
      row.folderGrant=f;
    }
    const position=previous?previous.nextElementSibling:card.firstElementChild;
    if(row!==position){
      const focused=row.contains(document.activeElement)?document.activeElement:null;
      card.insertBefore(row,position);
      if(focused&&document.activeElement!==focused)focused.focus({preventScroll:true});
    }
    previous=row;
  }
}
function syncDataSupportPage(panel,sub){
  if(sub==='ws-support'){
    const hero=panel.querySelector('.ds-runtime');
    hero.dataset.phase=screen.runtimePhase||'';
    updateText(hero.querySelector('[role=status]'),supportPhaseLabel());
    hero.querySelector('[data-setting=prepare]').disabled=screen.busy||screen.runtimePhase==='PREPARING';
    const open=(workspaceSession?.path.at(-1)||state).supportHelp;
    for(const row of panel.querySelectorAll('.ds-faq')){
      syncDataDisclosure(row,row.querySelector('[aria-expanded]').dataset.setting===open);
    }
    return;
  }
  const stats=panel.querySelector('.ds-stats'), counts=dataTaskCounts();
  stats.setAttribute('aria-label',historySummary());
  stats.setAttribute('aria-busy',String(!historyLoaded));
  stats.querySelectorAll('.ds-stat b').forEach((value,i)=>updateText(value,historyLoaded?number(counts[i]):'—'));
  panel.querySelector('[data-setting=exportChats]').disabled=!records.length;
  syncDataFolders(panel.querySelector('.ds-folders'));
}
function renderWorkspacePage(view,back){
  if(view==='all')return renderAllSettings();
  const submenu={'ws-update':updateSettings,'ws-models':modelSettings,'ws-default-model':defaultModelSettings,
    'ws-history':historySettings,'ws-custom-agent':customAgentSettings,
    'ws-agent-prompt':promptSettings,
    'ws-agent-memory':memorySettings,
    'ws-agent-request':()=>renderSubPlaceholder('自定义请求','request','support'),
    'ws-personalize':personalizeSettings,'ws-permissions':permissionsSettings,'ws-data':dataSettings,'ws-support':supportSettings}[view];
  if(submenu)return back+submenu();
  return back+(workspaceSession?.layer?'':'<h2 class="ws-title">'+(window.PrismExtensions.inBuiltin(view)?'内置':'')+workspaceTitles[view]+'</h2>')+
    window.PrismExtensions.render(view);
}
function editAssistantInstructions(){
  const layer=sheet('全局助手偏好','<label for="ws-instructions">本轮提交时附带的偏好</label>'+
    '<textarea class="ws-instructions" id="ws-instructions" rows="6" maxlength="2000" placeholder="例如，使用简体中文，先给结论。"></textarea>'+
    '<div class="ws-editor-foot"><small></small><button class="btn-ghost" data-clear>清空</button><button class="btn-ghost" data-sheet-close>取消</button><button class="btn-primary" data-save>保存</button></div>');
  const field=layer.querySelector('textarea'), counter=layer.querySelector('small'), clear=layer.querySelector('[data-clear]');
  field.value=info.assistantInstructions||'';
  function count(){counter.textContent=field.value.length+' / 2000';clear.disabled=!field.value.length;}
  count();field.addEventListener('input',count);
  clear.onclick=()=>{field.value='';count();field.focus({preventScroll:true});};
  layer.querySelector('[data-save]').onclick=()=>{
    nativeAction('assistantInstructions',{value:field.value});closeSheet();
  };
  field.focus({preventScroll:true});
}
function copyWorkspaceDiagnostics(){
  const permissions=[...(info.permissions||[]),...(info.systemAccess||[]),...(info.optionalPerms||[])];
  const value=[
    'Prism '+(info.versionName||'版本待获取'),
    '模型 '+(info.catalog?.selected?modelChoice(info.catalog.selected).name:'未读取')+' · '+catalogSummary(),
    '默认推理强度 '+(DEPTH_LEVELS[preferredDepthIndex(info.catalog?.selected?.provider,info.catalog?.selected?.model)]?.label||'暂无可用档位'),
    '运行环境 '+({IDLE:'待准备',PREPARING:'准备中',RUNNING:'执行中',READY:'已就绪',FAILED:'运行异常'}[screen.runtimePhase]||'状态未读取')+' · 后台驻留'+(screen.resident?'已开启':'已关闭'),
    '内置工具 '+(info.toolFamilies?info.tools+' 项':'等待读取')+' · 已启用技能 '+(info.extensionsReady?info.skills+' 项':'等待读取'),
    '权限 '+permissions.filter(p=>!['system','folder'].includes(p.key)).map(p=>p.name+' '+p.state).join('，'),
    '全局授权文件夹 '+(info.folderError?'读取失败':(info.folders||[]).length+' 个'),
    '任务记录 '+historySummary()
  ].join('\n');
  copySettingsText(value,'诊断摘要');
}
function copySettingsText(value,label){
  if(!port){showToast('复制失败，设备连接尚未就绪');return;}
  if(diagnosticRequest)clearTimeout(diagnosticRequest.timer);
  const requestId='ws-copy-'+(++copySequence);
  diagnosticRequest={id:requestId,label,timer:setTimeout(()=>{
    diagnosticRequest=null;showToast('复制超时，请重试');
  },5000)};
  nativeAction('copy',{requestId,value});
}
function finishDiagnosticCopy(data){
  if(!diagnosticRequest||data?.requestId!==diagnosticRequest.id)return false;
  const label=diagnosticRequest.label;
  clearTimeout(diagnosticRequest.timer);diagnosticRequest=null;
  showToast(data.ok===true?'已复制'+label:'复制失败，请重试');
  return true;
}
document.addEventListener('click',event=>{
  if(wsUpdateUi.channelOpen&&!event.target.closest('.ws-channel-wrap')){
    showChannelMenu(false);
  }
  const button=event.target.closest('[data-setting]');
  if(!button||button.disabled)return;
  const key=button.dataset.setting;
  switch(key){
    case 'upd-auto': nativeAction('updateAuto',{value:!info.updates.autoCheck});break;
    case 'onboarding': returnToComposer(()=>window.PrismSetup.replay());break;
    case 'upd-channel-toggle': showChannelMenu(!wsUpdateUi.channelOpen);break;
    case 'upd-channel':
      showChannelMenu(false);nativeAction('updateChannel',{value:button.dataset.value});break;
    case 'upd-check':
      nativeAction('updateCheck');
      break;
    case 'theme': info.theme=button.dataset.value;applyTheme();nativeAction('theme',{value:info.theme});drawDrawer();break;
    case 'instructions': editAssistantInstructions();break;
    case 'defaultModel': openModelPicker();break;
    case 'prompt-expand': wsPromptExpanded=!wsPromptExpanded;drawDrawer();break;
    case 'prompt-reset-sys': {
      const field=document.getElementById('ws-sys-prompt');
      if(field&&port){field.value='';saveSystemInput(field);}
      break;
    }
    case 'prompt-per-chat':
    case 'mem-toggle':{
      const context=selectedAgentContext(),field=key==='prompt-per-chat'?'perChatPrompt':button.dataset.key;
      if(context)contextWrite(context,field,{value:!context[field]});
      break;
    }
    case 'prompt-chat': contextEditor(selectedAgentContext(),'chatPrompt');break;
    case 'prompt-add-preset': contextEditor(selectedAgentContext(),'presets');break;
    case 'prompt-add-regex': contextEditor(selectedAgentContext(),'regexRules');break;
    case 'mem-tab': wsMemoryTab=button.dataset.value==='settings'?'settings':'content';drawDrawer();break;
    case 'mem-add': contextEditor(selectedAgentContext(),'items');break;
    case 'prompt-edit':
    case 'mem-delete':{
      const context=selectedAgentContext(),list=key==='mem-delete'?'items':button.dataset.key;
      const row=context?.[list]?.find(it=>it.id===button.dataset.value);
      if(row)contextEditor(context,list,row);
      break;
    }
    case 'pers-theme':
      nativeAction('theme',{value:button.dataset.value});break;
    case 'pers-size':
      nativeAction('runOption',{key:'chat_size',value:Number(button.dataset.value)});break;
    case 'pers-motion':
      nativeAction('reduceMotion',{enabled:!info.reduceMotion});break;
    case 'pers-launch':
      nativeAction('runOption',{key:'launch_mode',value:Number(button.dataset.value)});break;
    case 'agent-select':{
      const profile=wsAgentsUi.agents[Number(button.dataset.value)];
      if(profile)changeAgent('select',{},profile.id);
      break;
    }
    case 'agent-add':
      if(wsAgentsUi.agents.length<5)changeAgent('add');
      break;
    case 'agent-avatar-cycle':
      changeAgent('tone',{value:(currentCustomAgent().avatarTone+1)%wsAgentAvatarTones.length});break;
    case 'agent-use-avatar':
      changeAgent('avatar',{value:!currentCustomAgent().useAvatar});break;
    case 'agent-add-folder': nativeAction('agentFolder',{profileId:currentCustomAgent().id});break;
    case 'agent-remove-folder': changeAgent('removeFolder',{folderId:button.dataset.value});break;
    case 'ws-open-agent-model-picker':
      wsModelsUi.picker={mode:'agent-model'};wsModelsUi.search='';syncWsPickerOverlay();break;
    case 'ws-pick-agent-model':{
      const {provider,model}=button.dataset;
      if(!providerModels(provider).includes(model))break;
      wsModelsUi.picker=null;wsModelsUi.search='';syncWsPickerOverlay();
      if(currentCustomAgent().id==='prism')actOnModel(providerById(provider),model,true);
      else changeAgent('model',{provider,model});
      break;
    }
    case 'ws-open-slot-picker':
      wsModelsUi.picker={mode:'slot',slotIdx:Number(button.dataset.slot)||0};wsModelsUi.search='';syncWsPickerOverlay();break;
    case 'ws-picker-more':{
      const picker=wsModelsUi.picker,provider=button.dataset.provider;
      if(!picker||!providerById(provider))break;
      picker.limits??={};
      picker.limits[provider]=(picker.limits[provider]||modelPageSize)+modelPageSize;
      syncWsPickerOverlay();break;
    }
    case 'ws-picker-close':
      wsModelsUi.picker=null;wsModelsUi.search='';syncWsPickerOverlay();break;
    case 'ws-pick-default':{
      const slot=info.catalog?.slots?.[Number(button.dataset.slot)];
      if(slot)nativeAction('providerSelect',{provider:slot.provider,model:modelFamilyId(slot.provider,slot.model)});
      break;
    }
    case 'ws-pick-slot':{
      const idx=wsModelsUi.picker?.slotIdx;
      const {provider,model}=button.dataset;
      if(Number.isInteger(idx)&&providerModels(provider).includes(model))
        nativeAction('providerSlot',{slot:idx,provider,model});
      wsModelsUi.picker=null;wsModelsUi.search='';syncWsPickerOverlay();break;
    }
    case 'ws-clear-slot':{
      const idx=wsModelsUi.picker?.slotIdx;
      if(Number.isInteger(idx)&&info.catalog?.slots?.filter(Boolean).length>1)
        nativeAction('providerSlot',{slot:idx,provider:'',model:''});
      wsModelsUi.picker=null;wsModelsUi.search='';syncWsPickerOverlay();break;
    }
    case 'ws-depth-stop':{
      const idx=Number(button.dataset.value);
      if(Number.isInteger(idx))requestDepthIndex(idx,info.catalog?.selected?.provider,info.catalog?.selected?.model);
      break;
    }
    case 'ws-nav': wsModelsUi.picker=null;syncWsPickerOverlay();openControlSubView(button.dataset.target);break;
    case 'providers':case 'plugins':case 'skills':case 'stats': openControlSubView(key);break;
    case 'reduceMotion': info.reduceMotion=!info.reduceMotion;applyMotionPreference();nativeAction('reduceMotion',{enabled:info.reduceMotion});drawDrawer();break;
    case 'diagnostics': copyWorkspaceDiagnostics();break;
    case 'apkDigest': nativeAction('apkDigest');break;
    case 'copyDigest': if(info.apkDigest)copySettingsText(info.apkDigest,'安装包指纹');break;
    case 'updateHelp': sheet('如何更新 Prism','<p>用现有签名构建新版 APK，在手机上打开并选择「更新」，或通过 ADB 覆盖安装。安装后可在这里核对更新时间和安装包指纹。</p>');break;
    case 'screenHelp': case 'filesHelp': toggleSupportHelp(button);break;
    case 'history': openControlSubView('ws-history');nativeAction('history');break;
    case 'exportChats': nativeAction('exportChats');break;
    case 'resident': nativeAction('resident',{enabled:!screen.resident});break;
    case 'chat_size': case 'launch_mode': nativeAction('runOption',{key,value:Number(button.dataset.value)});break;
    case 'cross_app_window': nativeAction('runOption',{key,value:!info.crossAppWindow});break;
    case 'task_island': nativeAction('runOption',{key,value:info.taskIsland===false});break;
    case 'islandPermission': case 'previewIsland': nativeAction(key);break;
    case 'fold_recents': nativeAction('runOption',{key,value:!info.foldRecents});break;
    case 'perm': nativeAction('optionalPerm',{key:button.dataset.key});break;
    case 'details': nativeAction('optionalPerm',{key:'details'});break;
    case 'removeAsk': removingFolderId=removingFolderId===button.dataset.folder?null:button.dataset.folder;drawDrawer();break;
    case 'removeCancel': removingFolderId=null;drawDrawer();break;
    case 'removeYes': if(removingFolderId===button.dataset.folder){removingFolderId=null;nativeAction('removeFolder',{folderId:button.dataset.folder,confirmed:true});drawDrawer();}break;
    case 'batterySettings':case 'pip':case 'foldBackground':case 'prepare':case 'addFolder':
      nativeAction(key);break;
  }
});

let spectrumDecode, preparedHub, preparingHub=false;

function spectrumReady(){
  if(!spectrumDecode){
    const image=new Image();
    image.src='spectrum-bands.png';
    spectrumDecode=image.decode().then(()=>image).catch(()=>null);
  }
  return spectrumDecode;
}

function createWorkspaceLayer(){
  const layer=document.createElement('section');
  layer.className='ws-screen ws-at-root';
  layer.innerHTML='<header class="ws-screen-header"><button class="icon-btn ws-screen-back" onclick="back()" aria-label="返回"><svg viewBox="0 0 24 24"><path d="m14.5 5-7 7 7 7"/></svg></button><h2 class="ws-screen-title">全部设置</h2></header><div class="ws-pages"></div>';
  return layer;
}

// A new WebView has no settings layout or decoded spectrum. Prepare the real hub
// during idle time; a quick tap can also take the ordinary synchronous mount path.
function scheduleWorkspacePreparation(){
  if(preparedHub || preparingHub || workspaceSession || !window.requestIdleCallback)return;
  preparingHub=true;
  requestIdleCallback(()=>{
    preparingHub=false;
    if(preparedHub || workspaceSession || homeSwipe || screen.busy || document.hidden)return;
    if(!motionReduced())spectrumReady();
    const layer=createWorkspaceLayer(), panel=document.createElement('div');
    layer.classList.replace('ws-screen','ws-prepared');
    layer.inert=true;
    layer.setAttribute('aria-hidden','true');
    panel.className='sheet-body ws-page';
    panel.dataset.sub='all';
    setSlotHtml(panel,renderAllSettings());
    layer.querySelector('.ws-pages').append(panel);
    $('overlay-root').append(layer);
    preparedHub={layer,panel};
    // Keep the warm-up off the interaction path. Hide it once WebView has had
    // an opportunity to paint the hub, without leaving a tinted layer over home.
    requestAnimationFrame(()=>requestAnimationFrame(()=>requestAnimationFrame(()=>{
      if(preparedHub?.layer===layer)layer.classList.add('is-ready');
    })));
  });
}

// The original easing curve is cubic-bezier(.32,.24,.30,.90). Sample it once
// so all nine painted bands use the same clock, including after a reversal.
const sweepCurve=Float32Array.from({length:257},(_,i)=>{
  const bezier=(t,a,b)=>3*(1-t)*(1-t)*t*a+3*(1-t)*t*t*b+t*t*t;
  let low=0,high=1;
  for(let n=0;n<12;n++){
    const t=(low+high)/2;
    if(bezier(t,.32,.30)<i/256)low=t;else high=t;
  }
  return i===0?0:i===256?1:bezier((low+high)/2,.24,.90);
});

let sweepSurface;
function spectrumSurface(){
  if(sweepSurface)return sweepSurface;
  const canvas=document.createElement('canvas');
  canvas.className='ws-band-field';
  const ctx=canvas.getContext('2d');
  if(!ctx)return null;
  let glow,shadeTheme;
  function resize(){
    const cssWidth=Math.max(1,canvas.clientWidth),cssHeight=Math.max(1,canvas.clientHeight);
    const scale=Math.min(.4,320/cssWidth,512/cssHeight);
    const w=Math.max(1,Math.ceil(cssWidth*scale)),h=Math.max(1,Math.ceil(cssHeight*scale));
    const theme=document.documentElement.dataset.theme;
    if(canvas.width===w&&canvas.height===h&&theme===shadeTheme&&glow)return false;
    canvas.width=w;canvas.height=h;shadeTheme=theme;
    glow=ctx.createRadialGradient(w*.52,h*.46,0,w*.52,h*.46,Math.max(w,h)*.68);
    glow.addColorStop(0,theme==='dark'?'rgba(255,255,255,.42)':'rgba(255,255,255,.52)');
    glow.addColorStop(.4,theme==='dark'?'rgba(140,235,228,.22)':'rgba(220,250,245,.26)');
    glow.addColorStop(1,'rgba(255,255,255,0)');
    return true;
  }
  function paint(image,time,entering){
    const w=canvas.width,h=canvas.height,strip=image.naturalHeight/9,row=h/9;
    ctx.clearRect(0,0,w,h);
    // Seal the tiny translucent joins between feathered bands only under full
    // coverage. The frame which changes the underlying page is wholly opaque.
    const cover=Math.max(0,1-Math.abs(time-259)/20);
    if(cover>0){ctx.fillStyle='rgba(126,132,150,'+cover+')';ctx.fillRect(0,0,w,h);}
    for(let i=0;i<9;i++){
      const t=Math.min(1,Math.max(0,(time-(entering?i:8-i)*12)/650))*256;
      const index=Math.floor(t),start=sweepCurve[index];
      const progress=start+(sweepCurve[Math.min(256,index+1)]-start)*(t-index);
      const x=(entering?-1+1.34*progress:.34-1.34*progress)*3*w;
      ctx.drawImage(image,0,i*strip,image.naturalWidth,strip,x,(i-.25)*row,3*w,1.5*row);
    }
    ctx.globalAlpha=.54*Math.sin(Math.PI*time/746);
    ctx.fillStyle=glow;ctx.fillRect(0,0,w,h);
    ctx.globalAlpha=1;
  }
  sweepSurface={canvas,resize,paint};
  return sweepSurface;
}

// Paint the cover, change the page on the following frame, then uncover it.
// All phases, and Back during any phase, advance on this same delivered clock.
function runWorkspaceTransition(entering,swap,done){
  nativeAction('motion');
  const surface=motionReduced()?null:spectrumSurface();
  const duration=surface?746:180, coverAt=surface?259:90;
  const layer=document.createElement('div');
  layer.className='ws-transition'+(surface?'':' ws-transition-fade');
  layer.setAttribute('aria-hidden','true');
  if(surface)layer.append(surface.canvas);
  $('phone').append(layer);
  if(entering)swap(true,true);
  const page=workspaceSession.layer;
  page.dataset.sweeping=entering?'enter':'exit';
  page.inert=true;page.setAttribute('aria-hidden','true');
  const primed='.004';
  page.style.opacity=entering?primed:'1';

  let target=entering,visible=!entering,time=0,lastFrame=null,frame=0,ended=false,image=null;
  const sizeObserver=surface&&typeof ResizeObserver!=='undefined'?new ResizeObserver(()=>{
    if(!ended&&image&&surface.resize())surface.paint(image,time,entering);
  }):null;
  sizeObserver?.observe(layer);
  function paint(){
    if(image)surface.paint(image,time,entering);
    else layer.style.opacity=String(time<=coverAt?time/coverAt:(duration-time)/(duration-coverAt));
  }
  function finish(){
    ended=true;
    cancelAnimationFrame(frame);
    sizeObserver?.disconnect();
    page.style.removeProperty('opacity');
    delete page.dataset.sweeping;
    page.removeAttribute('aria-hidden');
    if(!target)swap(false);
    layer.remove();
    workspaceTransition=null;
    done(target);
    if(target&&!sheetStack.length)page.querySelector('.ws-screen-back').focus({preventScroll:true});
  }
  function tick(timestamp){
    if(ended)return;
    const delta=lastFrame===null?0:Math.max(0,Math.min(timestamp-lastFrame,1000/30));
    lastFrame=timestamp;
    const forward=target===entering;
    const next=Math.max(0,Math.min(duration,time+(forward?delta:-delta)));
    if(target!==visible && time===coverAt){
      // The full cover was already presented. Keep it for this page update too.
      visible=target;
      page.style.opacity=visible?'1':primed;
      if(visible)page.dataset.sweeping='covered';
    }else if(target!==visible && (forward?next>=coverAt:next<=coverAt)){
      time=coverAt;
    }else time=next;
    paint();
    if((forward&&time===duration)||(!forward&&time===0)){finish();return;}
    frame=requestAnimationFrame(tick);
  }
  workspaceTransition={
    enter(){target=true;if(!entering&&time===0)finish();},
    leave(){target=false;if(entering&&time===0)finish();}
  };
  function start(atlas){
    if(ended)return;
    image=atlas;
    if(image)surface.resize();
    else layer.classList.add('ws-transition-fade');
    frame=requestAnimationFrame(tick);
  }
  if(surface)spectrumReady().then(start);else start(null);
}
function workspacePageTitle(){
  if(workspaceSession?.path.at(-1)?.builtin)return '内置'+workspaceTitles[state.controlSubView];
  return state.activeProviderId?providerById(state.activeProviderId)?.name:workspaceTitles[state.controlSubView];
}
function workspacePanel(entry){
  if(!entry.panel){
    entry.panel=document.createElement('div');
    entry.panel.className='sheet-body ws-page';
  }
  return entry.panel;
}
function mountWorkspacePages(active,other,forward){
  const stage=workspaceSession.layer.querySelector('.ws-pages');
  for(const node of [...stage.children]){
    if(node!==active&&node!==other){stopUiMotion(node);node.remove();}
  }
  if(other){
    other.classList.remove('ws-screen-body');other.inert=true;
    other.style.zIndex=forward?'0':'1';
    if(other.parentElement!==stage)stage.append(other);
  }
  active.classList.add('ws-screen-body');active.inert=false;
  active.style.zIndex=forward?'1':'0';
  if(stage.firstElementChild!==active)stage.prepend(active);
}
function slideWorkspacePage(active,other,forward,progress=0){
  const start=forward?'100%':(-24*(1-progress))+'%';
  tweenSlide(active,{transform:slideX(start)},{transform:slideX('0%')});
  tweenSlide(other,{transform:slideX((forward?0:100*progress)+'%')},
    {transform:slideX(forward?'-24%':'100%')},()=>other.remove());
}
function drawWorkspaceScreen(){
  const {layer}=workspaceSession, panel=layer.querySelector('.ws-screen-body');
  layer.classList.toggle('ws-at-root',workspaceSession.path.length===1);
  const title=workspacePageTitle()||'全部设置';
  updateText(layer.querySelector('.ws-screen-title'),title);
  const parentTitle=window.PrismExtensions?.inBuiltin?.(state.controlSubView)?workspaceTitles[state.controlSubView]:
    (workspaceSession.path.at(-2)?.title||workspaceSession.origin.label);
  layer.querySelector('.ws-screen-back').setAttribute('aria-label','返回'+parentTitle);
  if(state.controlSubView==='all'&&panel.dataset.sub==='all'){
    updateText(panel.querySelector('.ws-hero-ver'),info.versionName||'待获取');
  }else{
    updateDrawerPanel(panel,state.activeProviderId||state.controlSubView,renderControlSubViewHtml(''));
  }
  if(state.controlSubView==='ws-update'&&wsUpdateUi.channelOpen)showChannelMenu(true);
}
function moveWorkspacePage(view,providerId=null,builtin=false){
  const session=workspaceSession, panel=session.layer.querySelector('.ws-screen-body');
  removingFolderId=null;
  const current=session.path.at(-1);
  current.scroll=panel.scrollTop;
  current.opener=document.activeElement?.closest('[data-setting],[data-provider-action],[data-ext]');
  current.focus=current.opener?.dataset;
  wsUpdateUi.channelOpen=false;
  state.controlSubView=view;state.activeProviderId=providerId;
  const next={view,providerId,builtin,scroll:0};session.path.push(next);next.title=workspacePageTitle();
  const target=workspacePanel(next);mountWorkspacePages(target,panel,true);
  drawDrawer();session.layer.querySelector('.ws-screen-back').focus({preventScroll:true});
  slideWorkspacePage(target,panel,true);
}
function returnWorkspacePage(progress=0){
  if(wsModelsUi.picker){wsModelsUi.picker=null;wsModelsUi.search='';syncWsPickerOverlay();return;}
  const session=workspaceSession;
  removingFolderId=null;
  if(session.path.length<=1){closeWorkspaceScreen();return;}
  const previous=session.path.pop().panel;
  const parent=session.path.at(-1);
  wsUpdateUi.channelOpen=false;
  const panel=workspacePanel(parent);mountWorkspacePages(panel,previous,false);
  state.controlSubView=parent.view;state.activeProviderId=parent.providerId;drawDrawer();
  panel.scrollTop=parent.scroll;
  const focus=parent.focus;
  const target=panel.contains(parent.opener)?parent.opener:focus&&[...panel.querySelectorAll('[data-setting],[data-provider-action],[data-ext]')].find(el=>
    Object.keys(focus).every(k=>el.dataset[k]===focus[k]));
  (target||session.layer.querySelector('.ws-screen-back')).focus({preventScroll:true});
  slideWorkspacePage(panel,previous,false,progress);
}
function beginWorkspaceDrag(swipe){
  const session=workspaceSession,parent=session.path.at(-2);
  swipe.front=parent?swipe.pages:session.layer;
  if(parent){
    swipe.behind=workspacePanel(parent);
    // A system-permission shortcut can start one level below a never-mounted hub.
    if(!swipe.behind.hasChildNodes()&&parent.view==='all')updateDrawerPanel(swipe.behind,'all',renderAllSettings());
    mountWorkspacePages(swipe.pages,swipe.behind,true);
    swipe.behind.scrollTop=parent.scroll;
    stopUiMotion(swipe.behind);
  }
  swipe.offset=0;
  // Attaching the parent invalidates layout. Only sample a matrix when taking
  // over an unfinished animation; steady pages already have a zero offset.
  if(uiAnimations.has(swipe.front)&&typeof DOMMatrixReadOnly==='function'){
    const transform=getComputedStyle(swipe.front).transform;
    if(transform!=='none')swipe.offset=new DOMMatrixReadOnly(transform).m41;
  }
  stopUiMotion(swipe.front);
}
function trackWorkspaceDrag(swipe,dx){
  const offset=Math.max(0,Math.min(swipe.width,dx+swipe.offset));
  swipe.progress=offset/swipe.width;
  swipe.front.style.transform=slideX(offset===swipe.width?'100%':offset+'px');
  if(swipe.behind)swipe.behind.style.transform=slideX((-24*(1-swipe.progress))+'%');
}
function settleWorkspaceDrag(swipe,commit){
  if(!workspaceSession?.layer||!swipe.front?.isConnected)return;
  if(commit&&swipe.behind){returnWorkspacePage(swipe.progress);return;}
  if(swipe.behind)tweenSlide(swipe.behind,{transform:swipe.behind.style.transform},
    {transform:slideX('-24%')},()=>swipe.behind.remove());
  const session=workspaceSession;
  if(commit){session.slidingOut=true;session.layer.inert=true;}
  tweenSlide(swipe.front,{transform:swipe.front.style.transform},{transform:slideX(commit?'100%':'0px')},()=>{
    if(commit&&workspaceSession===session){swapWorkspaceScreen(false);finishWorkspaceTransition(false);}
  });
}
function swapWorkspaceScreen(show,preparing=false){
  const session=workspaceSession;
  if(show){
    state.drawerTab='control';state.controlSubView=session.path.at(-1).view;state.activeProviderId=null;
    const layer=preparedHub?.layer||createWorkspaceLayer();
    if(preparedHub){session.path[0].panel=preparedHub.panel;preparedHub=null;}
    if(preparing){
      layer.style.opacity='.004';
      layer.dataset.sweeping='enter';
    }
    layer.classList.remove('is-ready','ws-reusable');
    layer.classList.replace('ws-prepared','ws-screen');
    layer.removeAttribute('aria-hidden');
    layer.querySelector('.ws-screen-title').id='ws-screen-title';
    layer.setAttribute('role','dialog');layer.setAttribute('aria-modal','true');
    layer.setAttribute('aria-labelledby','ws-screen-title');
    session.layer=layer;
    const overlays=$('overlay-root');
    if(overlays.lastElementChild!==layer)overlays.append(layer);
    mountWorkspacePages(workspacePanel(session.path.at(-1)),null,true);drawDrawer();
    if(session.anchor)layer.querySelector('#'+session.anchor)?.scrollIntoView({block:'start'});
    if(!preparing&&!sheetStack.length)layer.querySelector('.ws-screen-back').focus({preventScroll:true});
  }else{
    const layer=session.layer, root=session.path[0];
    if(layer && session.path.length===1 && root.panel?.dataset.sub==='all' && root.panel.parentElement?.childElementCount===1){
      // Keep only the static hub. Settings forms and their editing state are
      // discarded on exit. Reopening the hub can reuse its layout and raster.
      root.panel.classList.remove('ws-screen-body');
      root.panel.scrollTop=0;
      layer.style.removeProperty('transform');
      layer.classList.replace('ws-screen','ws-prepared');
      layer.classList.add('is-ready','ws-reusable');
      layer.inert=true;
      layer.setAttribute('aria-hidden','true');
      layer.removeAttribute('role');
      layer.removeAttribute('aria-modal');
      layer.removeAttribute('aria-labelledby');
      layer.querySelector('.ws-screen-title').removeAttribute('id');
      preparedHub={layer,panel:root.panel};
    }else layer?.remove();
    session.layer=null;
    state.drawerTab=session.origin.tab;state.controlSubView=session.origin.view;state.activeProviderId=session.origin.provider;
    if(session.toComposer){
      drawer=false;state.controlSubView=state.activeProviderId=null;
      $('overlay-root').querySelector('.sheet-backdrop.left')?.remove();observePermissionRays(null);
    }
    if(drawer)drawDrawer();else syncModalLayers();
    const opener=session.origin.opener;
    if(!session.toComposer&&!sheetStack.length&&opener?.isConnected&&!opener.closest('[inert]'))opener.focus({preventScroll:true});
  }
}
function finishWorkspaceTransition(show){
  const toComposer=workspaceSession.toComposer;
  if(!show){workspaceSession=null;removingFolderId=null;}
  syncModalLayers();reportOverlay();
  if(!show&&toComposer)toComposer();
}
function goToWorkspaceSettings(anchor){
  if(workspaceSession){
    if(workspaceSession.anchor===anchor)workspaceTransition?.enter?.();
    return;
  }
  if(popup)closeSheet();
  workspaceSession={
    layer:null,anchor,path:[{view:'all',providerId:null,title:'全部设置',scroll:0}],
    origin:{tab:state.drawerTab,view:state.controlSubView,provider:state.activeProviderId,
      opener:document.activeElement,label:drawer?'控制中心':'主界面'}
  };
  const target={ 'ws-models':'ws-models', 'ws-permissions':'ws-permissions', 'ws-system':'ws-permissions', 'ws-folders':'ws-data' }[anchor];
  if(target)workspaceSession.path.push({view:target,providerId:null,title:workspaceTitles[target],scroll:0});
  reportOverlay();
  runWorkspaceTransition(true,swapWorkspaceScreen,finishWorkspaceTransition);
}
function closeWorkspaceScreen(){
  flushCustomModelSave();
  if(workspaceSession?.slidingOut)return;
  if(workspaceTransition){workspaceTransition.leave();return;}
  runWorkspaceTransition(false,swapWorkspaceScreen,finishWorkspaceTransition);
}
