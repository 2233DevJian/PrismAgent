'use strict';

window.PrismExtensions = (() => {
  let builtinView = null;
  let parentScroll = 0;
  const openFamilies = new Set();
  const requests = new Map();
  const pageId = Date.now().toString(36)+'-'+Math.random().toString(36).slice(2);
  let sequence = 0;
  const scenes = [
    ['技能管理', ['prism-skill-creator']],
    ['手机与系统操控', ['prism-phone', 'prism-app-automation', 'prism-device-control', 'prism-clock-schedule']],
    ['通信、通知与出行', ['prism-messaging-social', 'prism-comms', 'prism-notifications', 'prism-travel-location', 'prism-calendar']],
    ['文档、媒体与数据', ['prism-word', 'prism-pdf', 'prism-sheets', 'prism-slides', 'prism-files', 'prism-web-research', 'prism-media-camera', 'prism-data-workflow']]
  ];
  const titles = {
    'prism-skill-creator': '技能创建器',
    'prism-phone': '本机系统操作', 'prism-app-automation': '应用操作', 'prism-device-control': '设备控制',
    'prism-clock-schedule': '时钟与计划', 'prism-messaging-social': '消息与社交', 'prism-comms': '通信与联系人',
    'prism-notifications': '通知处理', 'prism-travel-location': '出行与位置', 'prism-calendar': '日历与提醒',
    'prism-word': 'Word 文档', 'prism-pdf': 'PDF 文件', 'prism-sheets': '电子表格', 'prism-slides': '演示文稿',
    'prism-files': '文件与文件夹', 'prism-web-research': '网页资料检索', 'prism-media-camera': '媒体与相机',
    'prism-data-workflow': '数据处理'
  };

  function request(op, args, onResult) {
    const id = pageId+'-'+(++sequence);
    requests.set(id, onResult);
    nativeAction('extension', {requestId:id, op, ...args});
  }
  function receive(data) {
    const callback = requests.get(data.requestId);
    requests.delete(data.requestId);
    if (callback) callback(data);
    else if (data.message) showToast(data.message);
  }
  function button(action, label, id='', style='btn-ghost', disabled=false) {
    return '<button type="button" class="'+style+'" data-ext="'+action+'" data-ext-id="'+escapeHtml(id)+'"'+
      (disabled?' disabled':'')+'>'+escapeHtml(label)+'</button>';
  }
  function turnSwitch(kind, id, name, enabled) {
    return '<button type="button" class="ext-switch" role="switch" aria-label="'+escapeHtml('启用 '+name)+
      '" aria-checked="'+enabled+'" data-ext="toggle'+kind+'" data-ext-id="'+escapeHtml(id)+
      '"><span class="switch'+(enabled?' on':'')+'" aria-hidden="true"></span></button>';
  }
  function groups() {
    return (info.toolFamilies || []).map((family, index) => {
      const open = openFamilies.has(family.name);
      return '<article class="ws-family info-card"><button type="button" class="ws-row ws-family-toggle" data-ext="family" data-ext-id="'+
        index+'" aria-expanded="'+open+'" aria-controls="ext-family-'+index+'">'+settingIcon('plug')+'<strong>'+escapeHtml(family.name)+
        '</strong><span class="ws-count">'+family.items.length+' 项</span><span class="ws-chevron" aria-hidden="true"></span></button>'+
        '<div id="ext-family-'+index+'" class="ws-tools"'+(open?'':' hidden')+'>'+family.items.map(t=>'<div><code>'+
          escapeHtml(t.name)+'</code><p>'+escapeHtml(t.description)+'</p></div>').join('')+'</div></article>';
    }).join('');
  }
  function pluginList() {
    const cards = (info.pluginItems || []).map(p=>`
      <article class="info-card ext-card">
        <div class="ext-head">
          <button type="button" class="ext-detail-link" data-ext="editPlugin" data-ext-id="${escapeHtml(p.id)}">
            <strong>${escapeHtml(p.name)}</strong><small>${escapeHtml(p.url)}</small>
          </button>${turnSwitch('Plugin',p.id,p.name,p.enabled)}
        </div>
        ${p.description?'<p>'+escapeHtml(p.description)+'</p>':''}
        <div class="ext-actions">${button('editPlugin','编辑配置',p.id)}${button('deletePlugin','删除',p.id,'ext-remove')}</div>
      </article>`).join('');
    return `<button type="button" class="ext-connect" data-ext="addPlugin">
      <span class="ext-plus" aria-hidden="true">＋</span><strong>添加 MCP 服务</strong>
    </button><p class="ext-note">外部插件仅保存配置，暂未接入任务执行。</p>` + cards;
  }
  function skillRow(skill) {
    const id = escapeHtml(skill.name), name = skill.builtIn?(titles[skill.name] || skill.name):skill.name;
    return `<article class="info-card ext-card">
      <div class="ext-head">
        <button type="button" class="ext-detail-link" data-ext="skillDetail" data-ext-id="${id}">
          <strong>${escapeHtml(name)}</strong>${name===skill.name?'':'<small>'+id+'</small>'}
        </button>${turnSwitch('Skill',skill.name,name,skill.enabled)}
      </div>
      <p>${escapeHtml(skill.description)}</p>
      <div class="ext-actions">
        ${button('insertSkill','插入指令',skill.name,'ext-insert',!skill.enabled)}
        ${button('skillDetail','详情',skill.name)}
        ${skill.builtIn?'':button('editSkill','编辑',skill.name)+button('deleteSkill','删除',skill.name,'ext-remove')}
      </div>
    </article>`;
  }
  function builtinSkills() {
    const list = (info.skillItems || []).filter(s=>s.builtIn);
    const byId = new Map(list.map(s=>[s.name,s]));
    const known = new Set(scenes.flatMap(s=>s[1]));
    const sections = scenes.map(([scene, ids],i)=>{
      const rows = ids.map(id=>byId.get(id)).filter(Boolean);
      if (i===scenes.length-1) rows.push(...list.filter(skill=>!known.has(skill.name)));
      return rows.length?settingsHeading('skill',scene)+rows.map(skillRow).join(''):'';
    }).join('');
    const templates = '<div class="info-card ext-card ext-templates">'+button('sampleQQ','整理 QQ 群摘要')+
      button('sampleCalendar','创建日历提醒')+'</div>';
    return sections+settingsHeading('runtime','快捷测试模板')+templates;
  }
  function skillList() {
    const cards = (info.skillItems || []).filter(s=>!s.builtIn).map(skillRow).join('');
    return `<div class="ext-methods">
      <button type="button" data-ext="addSkill"><span class="ext-plus" aria-hidden="true">＋</span>新建技能</button>
      <button type="button" data-ext="importSkill">${settingIcon('folder')}导入 .md</button>
    </div>` + (cards || '<p class="ext-note">支持 SKILL.md。文件头需包含 name 和 description，文件最大 64 KiB。</p>');
  }
  function render(view) {
    const skills = view==='skills', label = skills?'技能':'插件', icon=skills?'skill':'plug';
    const status = '<p role="status" class="ext-empty">'+escapeHtml(info.extensionError || '正在读取本机扩展…')+'</p>'+
      (info.extensionError?button('retry','重新读取'):'');
    if (inBuiltin(view)) {
      const content = skills?(info.extensionsReady?builtinSkills():status):groups();
      return '<div class="ext-page" data-ext-page="'+view+'">'+content+'</div>';
    }
    const count = skills?(info.extensionsReady?(info.skillItems||[]).filter(s=>s.builtIn).length+' 项':'读取中…'):
      (info.toolFamilies?info.toolFamilies.length+' 组 · '+info.tools+' 项':'读取中…');
    const entry = `<button type="button" class="info-card ext-entry" data-ext="openBuiltin">
      <span class="ext-symbol">${settingIcon(icon)}</span><strong>内置${label}</strong>
      <b>${count}</b><i class="ws-chevron" aria-hidden="true"></i>
    </button>`;
    return '<div class="ext-page" data-ext-page="'+view+'">'+entry+'<h3 class="ext-section-label">自定义'+label+'</h3>'+
      (info.extensionsReady?(skills?skillList():pluginList()):status)+'</div>';
  }
  function panel(view) {
    return document.querySelector('.ext-page[data-ext-page="'+view+'"]:not([inert] .ext-page)')?.closest('.sheet-body');
  }
  function inBuiltin(view){
    return workspaceSession?.layer ? workspaceSession.path.at(-1)?.builtin===true&&state.controlSubView===view : builtinView===view;
  }
  function enter(view) {
    builtinView=null;
    parentScroll=0;
    if (view==='plugins') openFamilies.clear();
  }
  function back(view) {
    if (view!==builtinView) return false;
    builtinView=null;
    drawDrawer();
    const root=panel(view);
    if (root) {root.scrollTop=parentScroll;root.querySelector('[data-ext="openBuiltin"]')?.focus({preventScroll:true});}
    return true;
  }

  function report(data) { if (data.message) showToast(data.message); }
  function active(layer) { return sheetStack.at(-1)?.layer === layer; }

  function inputField(label,name,options={}) {
    const {area,required,max,type='text',hint='',placeholder='',locked=false} = options;
    const attrs = ' name="'+name+'" placeholder="'+escapeHtml(placeholder)+'"'+(required?' required':'')+(max?' maxlength="'+max+'"':'')+
      (locked?' readonly':'')+(name==='name'||name==='url'?' autocapitalize="none" autocomplete="off" spellcheck="false"':'');
    return '<label class="ext-field"><span>'+label+(name==='body'?'<small>Markdown</small>':'')+'</span>'+(area?'<textarea rows="'+area+'"'+attrs+'></textarea>':
      '<input type="'+type+'"'+attrs+'>')+(hint?'<small>'+hint+'</small>':'')+'</label>';
  }
  function formMarkup(fields) {
    return '<form class="ext-form">'+fields+'<p role="alert" class="ext-error" hidden></p><div class="modal-actions">'+
      '<button type="button" class="btn-ghost" data-sheet-close>取消</button><button type="submit" class="btn-primary">保存</button></div></form>';
  }
  function bindForm(layer, values, op, extra={}) {
    layer.classList.add('ext-editor');
    const form = layer.querySelector('form'), error = form.querySelector('.ext-error');
    const save = form.querySelector('button[type=submit]');
    Object.entries(values).forEach(([key,value])=>{
      const field = form.elements.namedItem(key);
      if (field.type==='checkbox') field.checked = value===true;
      else field.value = value;
    });
    form.addEventListener('submit',e=>{
      e.preventDefault();
      if (save.disabled) return;
      const fields = {};
      for (const field of form.elements) {
        if (field.name) fields[field.name] = field.type==='checkbox'?field.checked:field.value;
      }
      error.hidden = true;
      save.disabled = true;
      request(op,{...fields,...extra},data=>{
        save.disabled = false;
        if (!active(layer)) { report(data); return; }
        if (data.ok) { closeSheet(); report(data); }
        else { error.textContent=data.message;error.hidden=false; }
      });
    });
  }
  function pluginForm(plugin) {
    const inputs = inputField('插件名称','name',{required:true,max:80,placeholder:'例如，团队资料库'})+
      inputField('MCP 服务地址','url',{type:'url',required:true,max:2048,placeholder:'https://example.com/mcp',hint:'本机回环地址支持 HTTP。请勿在地址中填写密钥。'})+
      inputField('简介','description',{area:2,max:1024,placeholder:'选填，描述这个服务的用途'})+
      '<label class="ext-check">启用配置<input name="enabled" type="checkbox" role="switch"><span class="switch" aria-hidden="true"></span></label>';
    const layer = sheet(plugin?'编辑 MCP 配置':'添加 MCP 配置',formMarkup(inputs));
    bindForm(layer,{name:plugin?.name||'',url:plugin?.url||'',description:plugin?.description||'',enabled:plugin?.enabled??true},
      'savePlugin',{pluginId:plugin?.id||''});
  }
  function skillForm(layer,skill) {
    const fields = inputField('技能标识','name',{required:true,max:49,locked:!!skill,placeholder:'例如，meeting-notes',
      hint:skill?'标识用于草稿中的 $ 指令。':'2–49 个小写字母、数字或连字符，以字母或数字开头。prism- 为内置技能保留。'})+
      inputField('适用场景','description',{required:true,max:1024,placeholder:'什么时候使用这项技能？'})+
      inputField('技能指令','body',{area:7,required:true,max:65536,placeholder:'写下执行步骤、约束和输出格式'});
    const markup = formMarkup(fields);
    if (layer) layer.querySelector('.sheet-body').innerHTML=markup;
    else layer=sheet('新建自定义技能',markup);
    bindForm(layer,{name:skill?.name||'',description:skill?.description||'',body:skill?.body||''},
      'saveSkill',{editingName:skill?.name||'',expectedSha256:skill?.sha256||''});
  }
  function loadSkill(name,edit) {
    const title=Object.hasOwn(titles,name)?titles[name]:'技能详情';
    const layer = sheet(edit?'编辑自定义技能':title,'<p class="ext-empty" role="status">正在读取技能…</p>');
    request('skillDetail',{name},data=>{
      if (!active(layer)) return;
      const body = layer.querySelector('.sheet-body');
      if (!data.ok) { body.textContent=data.message;return; }
      const skill=data.result;
      if (edit && !skill.builtIn) { skillForm(layer,skill);return; }
      body.innerHTML='<div class="ext-detail"><div class="ext-meta"><code>'+escapeHtml(skill.name)+'</code><span>'+
        (skill.enabled?'已启用':'已停用')+'</span></div><p>'+escapeHtml(skill.description)+'</p><div class="ext-reader"></div>'+
        button('insertSkill','插入指令',skill.name,'btn-primary',!skill.enabled)+'</div>';
      renderReply(body.querySelector('.ext-reader'),skill.body);
    });
  }
  function insert(name, buttonElement) {
    const origin = buttonElement.closest('.sheet-backdrop');
    buttonElement.disabled=true;
    request('insertSkill',{name},data=>{
      buttonElement.disabled=false;
      if (!data.ok) { report(data);return; }
      if (origin && active(origin)) closeSheet();
      if (!sheetStack.length && state.controlSubView==='skills') returnToComposer(()=>nativeAction('focusDraft'));
    });
  }
  function remove(kind,id,name) {
    confirmSheet({title:kind==='Skill'?'删除自定义技能？':'删除 MCP 配置？',message:'将从本机移除「'+name+'」。',
      cancelLabel:'取消', confirmLabel:'删除',danger:true,
      onConfirm:()=>request('delete'+kind,kind==='Skill'?{name:id,confirmed:true}:{pluginId:id,confirmed:true},report)});
  }
  document.addEventListener('click',event=>{
    const btn=event.target.closest('[data-ext]');
    if (!btn || btn.disabled) return;
    const action=btn.dataset.ext, id=btn.dataset.extId;
    const plugin=(info.pluginItems||[]).find(p=>p.id===id);
    const skill=(info.skillItems||[]).find(s=>s.name===id);
    switch (action) {
      case 'openBuiltin': {
        const view=state.controlSubView, root=btn.closest('.sheet-body');
        if (!['plugins','skills'].includes(view)) break;
        if(workspaceSession?.layer){moveWorkspacePage(view,null,true);break;}
        parentScroll=root?.scrollTop||0;
        builtinView=view;
        drawDrawer();
        const next=panel(view);
        if(next){next.scrollTop=0;next.querySelector('.ext-page button')?.focus({preventScroll:true});}
        break;
      }
      case 'family': {
        const family=info.toolFamilies?.[Number(id)];
        if (!family) return;
        const open=!openFamilies.has(family.name);
        if (open) openFamilies.add(family.name); else openFamilies.delete(family.name);
        btn.setAttribute('aria-expanded',String(open));showTransient(btn.nextElementSibling,open);
        break;
      }
      case 'retry': nativeAction('extension',{op:'refresh'});break;
      case 'addPlugin': pluginForm(null);break;
      case 'editPlugin': if (plugin) pluginForm(plugin);break;
      case 'deletePlugin': if (plugin) remove('Plugin',plugin.id,plugin.name);break;
      case 'togglePlugin': if (plugin) {btn.disabled=true;request('togglePlugin',{pluginId:id,enabled:!plugin.enabled},d=>{btn.disabled=false;report(d);});}break;
      case 'addSkill': skillForm(null,null);break;
      case 'importSkill': request('importSkill',{},report);break;
      case 'skillDetail': loadSkill(id,false);break;
      case 'editSkill': if (skill && !skill.builtIn) loadSkill(id,true);break;
      case 'deleteSkill': if (skill && !skill.builtIn) remove('Skill',id,id);break;
      case 'toggleSkill': if (skill) {btn.disabled=true;request('toggleSkill',{name:id,enabled:!skill.enabled},d=>{btn.disabled=false;report(d);});}break;
      case 'insertSkill': insert(id,btn);break;
      case 'sampleQQ': case 'sampleCalendar':
        if (screen.busy || screen.importing) {showToast('请在当前任务结束后填入模板。');break;}
        returnToComposer(()=>nativeAction('fillSample',{sample:action==='sampleQQ'?'qq':'calendar'}));break;
    }
  });
  return {render, receive, enter, back, inBuiltin};
})();
