'use strict';
const $ = id => document.getElementById(id);
const input = $('prompt-input');
input.maxLength = 32000;
const screen = {busy:false, resident:false, status:'', task:null};
const info = {effort:'medium', theme:'system', tools:0, skills:0, permissions:[]};
const model = {id:'gpt-6.2-sol'};
const state = {selectedModel:model.id, drawerTab:'history', controlSubView:null, historyQuery:'',
  historyTasks:[],archivedTasks:[],archivedOpen:true, requiredPerms:[],providers:[],plugins:[],skills:[],
  tempChat:false,busy:false,task:null,modelMenuOpen:false,telemetryOpen:false,msgTokenOpen:false,
  statsRange:'7d'};
const labels = {RUNNING:'执行中',PAUSED:'待续办',COMPLETED:'已交付',ACTION:'等待你操作',INPUT:'等待你回答',REVIEW:'等待你审阅'};
let port, pending=[], items=[], records=[], drawer=false, popup='', toastTimer, originalPrompt=null;
let lastOverlay=false, copySequence=0, chromeState='';
const copyRequests=new Map(), slotContents=new WeakMap();
function setSlotHtml(slot, html) {
  if (slotContents.get(slot) === html) return;
  slot.innerHTML=html;
  slotContents.set(slot,html);
}
const themeMedia=matchMedia('(prefers-color-scheme: dark)');
const buffered=[];
const providerList = [
  {id:'chatgpt',icon:'gpt',name:'ChatGPT 官方订阅',type:'oauth'},
  {id:'gemini',icon:'gemini',name:'Gemini 官方订阅',type:'oauth'},
  {id:'claude',icon:'claude',name:'Claude API',type:'api'},
  {id:'deepseek',icon:'deepseek',name:'DeepSeek 官方 API',type:'api'},
  {id:'custom',icon:'custom',name:'自定义模型提供商',type:'custom_api'}
];
function subscriptionQuota(){
  const windows=screen.windows||[];
  const week=windows.find(w=>w.mins===10080), five=windows.find(w=>w.mins===300);
  if(!week||!screen.signedIn)return null;
  return {weeklyPct:week.pct,fiveHourPct:five?.pct??null,week,five};
}

function nativeAction(action, args={}) {
  const msg=JSON.stringify({id:screen.task?.id||'', attempt:screen.task?.attempt||0,...args,action});
  if(port) port.postMessage(msg); else if(buffered.length<32) buffered.push(msg);
}
window.addEventListener('message', e=>{
  if(e.data!=='prism-port'||!e.ports[0]||port) return;
  port=e.ports[0];
  port.onmessage=event=>{ const {type,data}=JSON.parse(event.data); receive(type,data); };
  while(buffered.length) port.postMessage(buffered.shift());
  nativeAction('history');
});
function escapeHtml(v) {return String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
const defaultChoice={provider:'chatgpt',model:model.id};
function catalogSlots(){return info.catalog?.slots || [defaultChoice,null,null];}
const geminiVariant=/^(gemini-.+)-(low|medium|high|xhigh|max|ultra)$/i;
function modelFamilyId(provider,id){
  return provider==='gemini' && typeof id==='string' ? id.replace(geminiVariant,'$1') : id;
}
function subscriptionModelTitle(id){
  return id.split(/[-_]+/).map(part=>{
    if(/^gpt$/i.test(part))return 'GPT';
    if(/^oss$/i.test(part))return 'OSS';
    if(/^o\d/i.test(part))return part;
    return part.charAt(0).toUpperCase()+part.slice(1);
  }).join(' ');
}
function connectedApiRoute(provider){
  const custom=info.catalog?.providers?.custom;
  return provider==='custom'&&custom?.address ? (custom.protocol||'openai')+'|'+custom.address : '';
}
function modelDisplayName(provider,id,apiRoute){
  if(!id)return '';
  if(provider==='custom'&&(!apiRoute||apiRoute===connectedApiRoute(provider))){
    const alias=info.catalog?.providers?.custom?.options?.[id]?.displayName;
    if(alias)return alias;
  }
  if(provider==='chatgpt'){
    const official=info.catalog?.providers?.chatgpt?.displayNames?.[id];
    if(typeof official==='string' && official.trim() && official.toLowerCase()!==id.toLowerCase())
      return official.trim().replace(/^gpt[- ](?=\d)/i,'GPT ');
    return subscriptionModelTitle(id);
  }
  if(provider==='gemini' && /^gemini-/i.test(id))return subscriptionModelTitle(modelFamilyId(provider,id));
  return id;
}
// Older catalog snapshots contain the concrete CLI IDs. Index them once per snapshot.
const geminiCatalogs=new WeakMap();
function geminiCatalog(){
  const catalog=info.catalog?.providers?.gemini;
  if(!catalog)return {models:[],variants:{}};
  if(geminiCatalogs.has(catalog))return geminiCatalogs.get(catalog);
  const ids=catalog.models||[];
  const models=[...new Set(ids.map(id=>modelFamilyId('gemini',id)))];
  const variants=catalog.variants??Object.create(null);
  if(!catalog.variants){
    for(const id of ids){
      const match=geminiVariant.exec(id);
      if(match)(variants[match[1]]??=Object.create(null))[match[2].toLowerCase()]=id;
    }
    for(const id of ids)if(Object.hasOwn(variants,id))variants[id].default=id;
  }
  const result={models,variants};
  geminiCatalogs.set(catalog,result);
  return result;
}
function modelMatchesSearch(provider,id,query){
  const text=query.trim().toLowerCase();
  if(!text)return true;
  const family=modelFamilyId(provider,id);
  const names=[id,modelDisplayName(provider,id)];
  if(provider==='gemini'){
    const variants=geminiCatalog().variants;
    if(Object.hasOwn(variants,family))names.push(...Object.values(variants[family]));
  }
  return names.some(name=>name.toLowerCase().includes(text));
}
function modelChoice(choice){
  const p=providerList.find(v=>v.id===choice.provider)||providerList[0];
  const id=modelFamilyId(p.id,choice.model),name=modelDisplayName(p.id,id,choice.apiRoute);
  return {id,provider:p.id,short:name,name,desc:p.name};
}
function getDockModelObjs(){return catalogSlots().filter(Boolean).map(modelChoice);}
function providerModels(id){return id==='gemini'?geminiCatalog().models:
  info.catalog?.providers?.[id]?.models || (id==='chatgpt'&&!info.catalog?[model.id]:[]);}
function providerReady(id){
  if(id==='chatgpt')return screen.signedIn===true;
  if(id==='gemini')return info.googleSignedIn===true;
  return info.catalog?.providers?.[id]?.configured===true;
}
function refreshProviders(){
  state.providers=providerList.map(p=>({...p,enabled:providerReady(p.id)}));
  reconcileDiscovery();
}
function dockChoice(){return screen.task?.nextModel || (screen.task?.model ? screen.task : currentCustomAgent());}
function dockProvider(){return dockChoice().provider || 'chatgpt';}
function dockModelId(){return dockChoice().model;}
function dockModelSelected(provider,id){
  const choice=dockChoice();
  return sameModel(choice,provider,id)&&(!choice.apiRoute||choice.apiRoute===connectedApiRoute(provider));
}
function hasModelEffort(provider,id){
  return provider==='chatgpt'||provider==='gemini'||(provider==='custom'&&customEffort(id)!=='default');
}
function modelDepthIndices(provider,id){
  if(!hasModelEffort(provider,id))return [0];
  const family=modelFamilyId(provider,id);
  const routes=provider==='gemini'?geminiCatalog().variants:null;
  const variants=routes&&Object.hasOwn(routes,family)?routes[family]:null;
  return DEPTH_LEVELS.flatMap((level,i)=>{
    const effort=level.isUltra?'xhigh':level.id.toLowerCase();
    return !level.isAuto && (!variants||variants.default||variants[effort]) ? [i] : [];
  });
}
function nearestDepth(position,allowed){
  return allowed.reduce((best,i)=>Math.abs(i-position)<Math.abs(best-position)?i:best);
}
function depthIndex(effort){return Math.max(0,DEPTH_LEVELS.findIndex(level=>level.id.toLowerCase()===effort));}
function effectiveDepthIndex(provider,id,effort){
  if(!hasModelEffort(provider,id))return 0;
  const allowed=modelDepthIndices(provider,id);
  if(!allowed.length)return -1;
  const explicit=depthIndex(effort);
  if(explicit)return explicit;
  const suffix=provider==='gemini' && geminiVariant.exec(id)?.[2];
  const legacy=depthIndex(suffix && suffix.toLowerCase());
  if(legacy && allowed.includes(legacy))return legacy;
  return nearestDepth(depthIndex('medium'),allowed);
}
function preferredDepthIndex(provider,id){
  if(provider==='custom')return depthIndex(customEffort(id));
  return effectiveDepthIndex(provider,id,info.effortExplicit===false?null:info.effort);
}
function dockDepthIndex(provider=dockProvider()){
  if(screen.busy&&screen.task?.effort&&provider===screen.task.provider)
    return effectiveDepthIndex(provider,dockModelId(),screen.task.effort);
  return preferredDepthIndex(provider,dockModelId());
}
function isAllRequiredGranted(){return state.requiredPerms.length===4&&state.requiredPerms.every(x=>x.granted);}
function setPrompt(v,report=false){input.value=v;autoResizeInput();renderDock();if(report) nativeAction('draft',{value:v});}
function recordTime(row){return Number.isFinite(row.startedAt)&&row.startedAt>0?row.startedAt:row.progressAt;}
function number(n){return Number.isFinite(n)?n.toLocaleString('zh-CN'):'—';}
function receive(type,data){
  if(type==='confirmNew'){confirmNewTask(data);return;}
  if(type==='safeInsets'){
    for(const side of ['top','bottom','left','right'])
      document.documentElement.style.setProperty('--safe-'+side,Math.max(0,Number(data?.[side])||0)+'px');
    return;
  }
  if(type==='copyResult'){if(!finishDiagnosticCopy(data))finishCopy(data);return;}
  if(type==='providerModelsResult'){finishProviderModels(data);window.PrismSetup?.refresh();return;}
  if(type==='customModelResult'){finishCustomModelSave(data);return;}
  if(type==='customModelPingResult'){finishCustomModelPing(data);return;}
  if(type==='extensionResult'){window.PrismExtensions.receive(data);return;}
  if(type==='agentContextResult'){finishContextWrite(data);return;}
  if(type==='draft'){originalPrompt=null;setPrompt(data);return;}
  if(type==='focus'){input.focus();return;}
  if(type==='preview'){showFilePreview(data);return;}
  if(type==='back'){back();return;}
  if(type==='showConversation'){returnToComposer();return;}
  if(type==='pip'){document.body.classList.toggle('pip-active',data);renderPip();return;}
  if(type==='files'){ pending=data.pending;items=data.items;renderAll();return;}
  if(type==='info'){
    if(Object.keys(data).length===1 && data.agentContext){
      info.agentContext=data.agentContext;
      if(workspaceSession?.layer && ['ws-agent-prompt','ws-agent-memory'].includes(state.controlSubView))refreshDrawer();
      return;
    }
    const hadPermissions=state.requiredPerms.length===4, wasGranted=isAllRequiredGranted();
    const wasTemporary=state.tempChat;
    const identityChanged=screen.task && Object.hasOwn(data,'agentProfiles') &&
      taskIdentitySignature(screen.task,info.agentProfiles)!==taskIdentitySignature(screen.task,data.agentProfiles);
    Object.assign(info,data);refreshProviders();state.requiredPerms=info.permissions;state.tempChat=!!info.temporary;
    document.documentElement.dataset.chatSize=['compact','standard','large'][info.chatSize]||'standard';
    if(!isAllRequiredGranted())state.prismJustIgnited=false;
    else if(hadPermissions&&!wasGranted)state.prismJustIgnited=true;
    if(wsModelsUi.picker&&data.catalog)syncWsPickerOverlay();
    applyMotionPreference();applyTheme();
    window.PrismSetup?.refresh();
    if(identityChanged||(!screen.task&&wasTemporary!==state.tempChat))renderAll();
    else {
      if(data.catalog && screen.task)
        document.querySelectorAll('#conversation-turns .sig-model-name').forEach(refreshTurnModelName);
      renderChrome();
    }
    if(drawer||workspaceSession?.layer)refreshDrawer();else scheduleDrawerPreparation();
    return;
  }
  if(type==='history'){
    historyLoaded=true;
    records=data.filter(r=>/^[\w-]+$/.test(r.id));
    const dates=records.length?new Intl.DateTimeFormat('zh-CN',{month:'short',day:'numeric'}):null;
    const row=r=>{
      const date=new Date(recordTime(r)||NaN);
      const time=Number.isFinite(date.getTime())?dates.format(date):'';
      return {...r,stageLabel:labels[r.phase]||'',time,done:r.phase==='COMPLETED'};
    };
    state.historyTasks=records.filter(r=>!r.archived).map(row);
    state.archivedTasks=records.filter(r=>r.archived).map(row);
    scheduleDrawerPreparation();
    if(workspaceSession?.layer||drawer&&(!state.controlSubView||state.controlSubView==='stats'))refreshDrawer();
    else if(drawer&&drawerShell?.isConnected)prepareDrawerPages(drawerShell);
    return;
  }
  if(type!=='screen')return;
  const old=screen.task;
  const rect=!old&&data.task&&data.busy&&!motionReduced()&&document.querySelector('.hero-logo-wrap')?.getBoundingClientRect();
  Object.assign(screen,data,{task:data.task||null});
  refreshProviders();
  window.PrismSetup?.refresh();
  state.busy=screen.busy;
  const t=screen.task;
  const newTurn=old?.id!==t?.id || old?.attempt!==t?.attempt;
  if(newTurn || !screen.busy) cancelPrismFlight();
  if(newTurn)state.msgTokenOpen=false;
  if(old?.id!==t?.id)copyRequests.clear();
  if(old?.id!==t?.id||old?.phase!==t?.phase)nativeAction('history');
  const chrome=JSON.stringify([screen.runtimePhase,screen.busy,!!t,t?.provider,t?.model,t?.apiRoute,t?.nextModel,t?.modelKnown,t?.effort,
    screen.resident,screen.signedIn,screen.windows,screen.login,screen.importing,t?'':screen.status]);
  const chromeChanged=chrome!==chromeState;
  chromeState=chrome;
  renderAll(chromeChanged);
  if(rect&&screen.busy&&t&&!motionReduced())animatePrismFlight(rect);
  if((drawer||workspaceSession?.layer)&&state.drawerTab==='control'&&(chromeChanged||state.controlSubView==='stats'&&old?.usage?.total?.totalTokens!==t?.usage?.total?.totalTokens))drawDrawer();
}
function applyTheme(){
  const theme=info.theme==='system'?((info.systemDark??themeMedia.matches)?'dark':'light'):info.theme;
  if(document.documentElement.dataset.theme===theme && applyTheme.lastNative===theme)return;
  applyTheme.lastNative=theme;
  document.documentElement.dataset.theme=theme;nativeAction('systemTheme',{value:theme});
}
themeMedia.addEventListener('change',applyTheme);
function cardAction(label,action){return `<button class="btn-ghost" data-command="${action}">${escapeHtml(label)}</button>`;}
function refreshTurnModelName(name){
  const {provider,model,apiRoute,agentPrefix}=name.dataset;
  const label=model ? modelDisplayName(provider,model,apiRoute) : '模型未记录';
  if(name.title!==(model?label:''))name.title=model?label:'';
  updateText(name,(agentPrefix||'')+label);
}
function renderTurn(group, task, row, current, inputText, answer) {
  const running=current && screen.busy && row.phase==='RUNNING';
  const prompt=group.querySelector('.turn-prompt');
  if(inputText){
    if(!prompt.firstElementChild)prompt.innerHTML='<div class="user-bubble"></div>';
    updateText(prompt.firstElementChild,inputText);
  }else if(prompt.firstElementChild)prompt.replaceChildren();
  const prism=group.querySelector('.prism-live-slot');
  if(prismFlight?.slot!==prism){
    prism.classList.toggle('is-active',running);
    if(!running)prism.classList.remove('is-steady');
  }
  prism.setAttribute('aria-label',running?'棱镜正在持续入射并折射执行任务':'棱镜');
  // Older turns without metadata inherit the task's original selection.
  const sameProvider=!row.provider || row.provider===task.provider;
  const pinnedModel=sameProvider && task.modelKnown!==false ? task.model : '';
  const modelId=row.modelKnown===false ? '' : row.model || pinnedModel;
  const name=group.querySelector('.sig-model-name');
  const profile=info.agentProfiles?.items.find(a=>a.id===task.agentId);
  const custom=profile && (profile.id!=='prism'||profile.avatarTone!==0||profile.name!=='Prism');
  const showIdentity=custom && profile.useAvatar;
  prism.hidden=profile?.useAvatar===false;
  prism.querySelector('.prism-live-svg').toggleAttribute('hidden',!!showIdentity);
  let avatar=prism.querySelector('.ws-agent-avatar');
  if(showIdentity){
    if(!avatar){prism.insertAdjacentHTML('beforeend',profileAvatarMarkup(profile.avatarTone));avatar=prism.lastElementChild;}
    avatar.className='ws-agent-avatar '+wsAgentAvatarTones[profile.avatarTone];
    avatar.style.zoom=String(28/82);
    prism.setAttribute('aria-label',profile.name||'未命名智能体');
  }else if(avatar)avatar.remove();
  const provider=row.provider||task.provider||'chatgpt';
  const agentPrefix=showIdentity?(profile.name||'未命名智能体')+' · ':'';
  if(name.dataset.provider!==provider)name.dataset.provider=provider;
  if(name.dataset.model!==modelId)name.dataset.model=modelId||'';
  const route=row.apiRoute || (sameProvider && task.apiRoute) || '';
  if(name.dataset.apiRoute!==route)name.dataset.apiRoute=route;
  if(name.dataset.agentPrefix!==agentPrefix)name.dataset.agentPrefix=agentPrefix;
  refreshTurnModelName(name);
  const elapsed=group.querySelector('.sig-elapsed');
  elapsed.hidden=!(row.turnStartedAt>0 && (current || row.turnEndedAt>=row.turnStartedAt));
  if(!elapsed.hidden)updateText(elapsed,formatDuration(elapsedSeconds(row)));

  const steps=Array.isArray(row.steps)?row.steps:null;
  const label=row.label || labels[row.phase] || '';
  const note=row.note!==answer?row.note:'';
  const description=running ? screen.status||row.lastStep : row.lastStep||note;
  const detail=!running && note!==description ? note : '';
  renderProgress(group.querySelector('.turn-progress'),label,description,detail,running,!!steps?.length,current);
  renderToolTrace(group.querySelector('.turn-tools'),steps,running,current);
  renderReply(group.querySelector('.turn-answer'),answer,running&&!!answer,row.replyBreaks);
}

const mountedConversations=new WeakMap();
function taskIdentitySignature(task,profiles){
  const identity=profiles?.items.find(p=>p.id===task.agentId);
  return JSON.stringify([identity?.name,identity?.avatarTone,identity?.useAvatar]);
}
function renderConversationTurns(t, output) {
  const host=$('conversation-turns');
  const history=Array.isArray(t.previous)?t.previous:[];
  let mounted=mountedConversations.get(host);
  // Archived rows are immutable during a running attempt. Streaming snapshots
  // can update the current card without traversing or reparsing earlier replies.
  const signature=taskIdentitySignature(t,info.agentProfiles);
  if(!mounted || mounted.signature!==signature || mounted.attempt!==t.attempt || mounted.historyCount!==history.length ||
      mounted.model!==t.model || mounted.modelKnown!==t.modelKnown || mounted.provider!==t.provider){
    const rows=[...history,t];
    const firstAttempt=(t.attempt||1)-history.length;
    const stamps=new Map();
    const keys=rows.map((row,i)=>{
      if(!row.turnStartedAt)return 'attempt-'+(firstAttempt+i);
      const count=stamps.get(row.turnStartedAt)||0;
      stamps.set(row.turnStartedAt,count+1);
      return 'start-'+row.turnStartedAt+'-'+count;
    });
    const old=new Map([...host.children].map(group=>[group.dataset.turnKey,group]));
    const keep=new Set(keys);
    for(const [key,group] of old)if(!keep.has(key))group.remove();
    rows.forEach((row,i)=>{
      const current=i===history.length;
      let group=old.get(keys[i]);
      if(!group){
        group=document.createElement('div');
        group.className='task-slot conversation-turn';
        group.dataset.turnKey=keys[i];
        group.innerHTML=renderTurnHtml(current&&screen.busy&&row.phase==='RUNNING');
      }
      if(host.children[i]!==group)host.insertBefore(group,host.children[i]||null);
      group.classList.toggle('current-turn',current);
      group.classList.toggle('historical-turn',!current);
      for(const slot of group.querySelectorAll('[data-live-id]')){
        if(current)slot.id=slot.dataset.liveId;
        else slot.removeAttribute('id');
      }
      if(current){
        mounted={attempt:t.attempt,historyCount:history.length,model:t.model,modelKnown:t.modelKnown,provider:t.provider,signature,group};
        mountedConversations.set(host,mounted);
      }else{
        const original=i===0 && firstAttempt<=1 && row.input===t.prompt;
        renderTurn(group,t,row,false,original?'':row.input,row.output||'');
        setSlotHtml(group.querySelector('.turn-files'),'');
        setSlotHtml(group.querySelector('.turn-usage'),'');
      }
    });
  }
  const original=!history.length && (t.attempt||1)===1 && t.followUp===t.prompt;
  renderTurn(mounted.group,t,t,true,original?'':t.followUp,output);
}
function inputRequestHtml(t){
  const request=t.inputRequest;
  if(request.removeMemory){
    const item=request.removeMemory;
    return `<div class="info-card answer-request">
      <strong>删除${request.shared?'共享':''}记忆？</strong>
      <div>${escapeHtml(item.title)}<p>${escapeHtml(item.summary)}</p></div>
      <div class="modal-actions">${cardAction('保留','keepMemory')}
        <button class="btn-danger" data-command="deleteMemory">确认删除</button>
      </div></div>`;
  }
  return `<form class="info-card answer-request" data-attempt="${t.attempt}">
    ${request.questions.map((q,i)=>`<fieldset data-multiple="${q.multiple}">
      <legend>${escapeHtml(q.question)}</legend>
      ${q.options.map(o=>`<button type="button" class="answer-choice" aria-pressed="false">${escapeHtml(o)}</button>`).join('')}
      <textarea rows="1" maxlength="4000" aria-label="第 ${i+1} 题的答复" placeholder="${q.multiple?'可多选，也可补充':'输入答复'}"></textarea>
    </fieldset>`).join('')}
    <button type="submit" class="btn-primary">发送答复</button></form>`;
}
document.addEventListener('click',e=>{
  const button=e.target.closest('.answer-choice');
  if(!button)return;
  const group=button.parentElement, chosen=button.getAttribute('aria-pressed')==='true';
  if(!chosen && group.dataset.multiple!=='true'){
    group.querySelector('[aria-pressed=true]')?.setAttribute('aria-pressed','false');
    group.querySelector('textarea').value='';
  }
  button.setAttribute('aria-pressed',String(!chosen));
});
document.addEventListener('input',e=>{
  if(e.target.matches('.answer-request [data-multiple=false] textarea') && e.target.value.trim())
    e.target.parentElement.querySelector('[aria-pressed=true]')?.setAttribute('aria-pressed','false');
});
document.addEventListener('submit',e=>{
  if(!e.target.matches('form.answer-request'))return;
  e.preventDefault();
  if(screen.busy||screen.importing)return;
  const answers=[];
  for(const group of e.target.querySelectorAll('fieldset')){
    const choices=[...group.querySelectorAll('[aria-pressed=true]')].map(button=>button.textContent);
    const text=group.querySelector('textarea').value.trim();
    if(text)choices.push(text);
    if(!choices.length){showToast('请回答第 '+(answers.length+1)+' 题');return;}
    answers.push(choices.join('、'));
  }
  nativeAction('send',{value:answers.length===1?answers[0]:answers.map((v,i)=>(i+1)+'. '+v).join('\n')});
});
function renderTask(t) {
  const blocked=['INPUT','ACTION','REVIEW','PAUSED'].includes(t.phase);
  const output=t.reply||(t.phase==='COMPLETED'?t.note:'')||'';
  const files=items.filter(f=>f.kind==='artifact'&&/^[0-9a-f]{64}$/.test(f.fileId)).map(f=>{
    const ext=f.name.split('.').pop().slice(0,6).toUpperCase();
    const type=f.mime.startsWith('image/')?'jpg':f.mime==='text/plain'?'txt':'docx';
    return {id:f.fileId,name:f.name,type,badge:escapeHtml(ext),meta:Math.ceil(f.bytes/1024)+' KB · '+f.path};
  });
  const total=t.usage?.total;
  const view={answer:output,streamingAnswer:screen.busy&&t.phase==='RUNNING'&&!!output,
    artifacts:files,calendar:t.eventId?{eventId:t.eventId,month:'日历',day:'↗',title:'在系统日历中查看',timeRange:'系统事件',reminder:''}:null,
    usage:total?{input:number(total.inputTokens),output:number(total.outputTokens),cached:number(total.cachedInputTokens)}:null};
  const prompt=$('task-prompt');
  prompt.classList.toggle('temp-bubble',!!t.temporary);
  const tags=items.filter(f=>f.kind==='attachment').map(f=>'<span class="bubble-tag">'+uiIcon('attachment')+escapeHtml(f.name)+'</span>');
  if(t.temporary)tags.unshift('<span class="bubble-tag temp">'+uiIcon('temporary')+' 临时对话 · 不入历史</span>');
  const tagList=prompt.querySelector('.bubble-tags');
  tagList.hidden=!tags.length;
  setSlotHtml(tagList,tags.join(''));
  updateText(prompt.querySelector('.prompt-text'),t.prompt);
  renderConversationTurns(t,output);
  setSlotHtml($('task-files'),renderDeliverablesHtml(view));
  setSlotHtml($('task-usage'),renderMessageFooterHtml(view));

  let actions='';
  if(!screen.busy && t.phase==='INPUT' && (t.inputRequest?.removeMemory || t.inputRequest?.questions?.length)){
    actions=inputRequestHtml(t);
  }else if(blocked){
    const review=t.phase==='REVIEW'||t.phase==='PAUSED';
    const primary=review?cardAction('继续任务','continue'):cardAction(t.phase==='INPUT'?'输入答复':'已处理，继续','resume');
    actions='<div class="info-card"><strong>'+escapeHtml(t.label)+'</strong><div class="kv-sub">'+escapeHtml(t.note)+
      '</div><div class="row-between">'+primary+(review?cardAction('补充意见','feedback'):'')+cardAction('我已办妥','done')+'</div></div>';
  }
  setSlotHtml($('task-actions'),actions);
}
function elapsedSeconds(t){return t?.turnStartedAt?Math.max(0,Math.floor(((t.turnEndedAt||(t.phase==='RUNNING'?Date.now():t.progressAt)||t.turnStartedAt)-t.turnStartedAt)/1000)):0;}
function renderPip(){
 const t=screen.task;if(!$('pip-surface'))return;
 updateText($('pip-phase'),t?.label||'待命');
 updateText($('pip-step'),t?.lastStep||screen.status||'');
 updateText($('pip-time'),t?.progressAt?new Date(t.progressAt).toLocaleTimeString('zh-CN'):'本机运行');
}
setInterval(()=>{
  if(screen.task?.phase==='RUNNING'&&screen.busy&&$('live-elapsed'))
    updateText($('live-elapsed'),formatDuration(elapsedSeconds(screen.task)));
  if(state.telemetryOpen&&screen.busy&&screen.task?.phase==='RUNNING')renderTelemetry();
},1000);
function renderAll(updateChrome=true){
  renderPip();
  const vp=$('viewport'),t=screen.task;
  const sameTask=t&&state.task?.id===t.id;
  state.task=t;
  if(t){
    const selection=window.getSelection();
    const selecting=selection&&!selection.isCollapsed&&
      (vp.contains(selection.anchorNode)||vp.contains(selection.focusNode));
    const follow=!sameTask||(!selecting && vp.scrollHeight-vp.scrollTop-vp.clientHeight<48);
    if(!sameTask)vp.innerHTML=renderTaskShellHtml();
    renderTask(t);
    if(follow)vp.scrollTop=vp.scrollHeight;
  } else if(!vp.querySelector('.home-view')||!!vp.querySelector('.home-temp-whisper')!==state.tempChat){
    vp.innerHTML=renderHomeHtml();
  }
  if(updateChrome)renderChrome();
  else if(state.telemetryOpen)renderTelemetry();
}
function renderChrome(){
  renderTopbarState();renderDock();renderModelPopover();renderLocalIndicator();
}
function renderDock(){
  const chips=$('dock-chips'),btn=$('send-btn');
  const parts=pending.map((f,i)=>'<span class="dock-chip file">'+uiIcon('attachment')+escapeHtml(f.name)+' <button aria-label="移除附件" onclick="detachFile('+i+')">'+uiIcon('close')+'</button></span>');
  if(state.tempChat)parts.unshift('<span class="dock-chip temp">'+uiIcon('temporary')+' 临时对话 · 不入历史</span>');
  if(originalPrompt!==null)parts.push('<button class="dock-chip" onclick="undoOptimize()">已整理 · 撤销</button>');
  if(screen.importing)parts.push('<span class="dock-chip">正在导入附件…</span>');
  if(screen.login)parts.push(cardAction('打开官方登录页面','login'));
  if(!screen.task&&screen.status&&(screen.busy||screen.status.startsWith('操作未完成')))parts.push('<span class="dock-chip">'+escapeHtml(screen.status)+'</span>');
  chips.hidden=!parts.length;setSlotHtml(chips,parts.join(''));
  input.placeholder=state.tempChat?'临时对话，不计入历史…':state.task?'继续这项任务…':'向 Prism 下达任务…';
  btn.disabled=!state.busy&&(!input.value.trim()||screen.importing);
  btn.classList.toggle('stop',state.busy);$('dock-shell').classList.toggle('active-beam',state.busy||document.activeElement===input);
  setSlotHtml($('send-icon'),state.busy?'<rect x="6" y="6" width="12" height="12" rx="2.2" fill="currentColor" stroke="none"/>':'<path d="M12 19V5M6 11l6-6 6 6"/>');
  const quota=dockProvider()==='chatgpt'?subscriptionQuota():null;
  const ring=$('dock-quota-ring');ring.hidden=!quota;
  if(quota)setSlotHtml(ring,renderQuotaRingHtml({icon:'gpt',quota},30));

  showTransient($('telemetry-popover'),state.telemetryOpen);
  $('telemetry-btn').classList.toggle('active',state.telemetryOpen);
  $('telemetry-btn').setAttribute('aria-expanded',String(state.telemetryOpen));
  if(state.telemetryOpen)renderTelemetry();
}
function renderLocalIndicator(){
  const pill=$('local-pill');
  const phase=screen.runtimePhase||'IDLE';
  const status=phase==='FAILED'?'failed':screen.importing||phase==='PREPARING'?'preparing':
    phase==='RUNNING'?'running':screen.resident||phase==='READY'?'ready':'idle';
  if(pill.dataset.status===status)return;
  pill.dataset.status=status;
  const label={failed:'运行异常',preparing:'准备中',running:'执行中',ready:'已就绪',idle:'待准备'}[status];
  pill.setAttribute('aria-label','本机 · '+label);
  pill.title='本机 · '+label;
}
function compactTokens(n){
  if(n<1000)return String(n);
  const scale=n>=1e6?1e6:1000;
  return Number((n/scale).toFixed(1))+(scale===1e6?'M':'k');
}
function renderTelemetry() {
  const t=screen.task,u=t?.usage;
  const latency=t?.firstTextAt>0&&t.turnStartedAt>0?(t.firstTextAt-t.turnStartedAt)/1000:null;
  const end=t?.turnEndedAt||(screen.busy&&t?.phase==='RUNNING'?Date.now():t?.progressAt);
  const seconds=end&&t?.firstTextAt>0?(end-t.firstTextAt)/1000:0;
  const delta=(u?.total?.outputTokens??0)-(t?.priorOutput||0);
  const speed=seconds>0&&delta>0?(delta/seconds).toFixed(1)+' tok/s':'—';
  const last=u?.last;
  const subtotal=last&&(last.inputTokens!=null||last.outputTokens!=null)?(last.inputTokens||0)+(last.outputTokens||0):null;
  const used=last?.totalTokens??subtotal??u?.total?.inputTokens??u?.total?.totalTokens??0;
  const cap=u?.modelContextWindow||0, pct=cap>0?100*used/cap:0;
  const context=cap>0?compactTokens(used)+' / '+compactTokens(cap)+' · '+Number(pct.toFixed(1))+'%':
    used>0?'已占 '+compactTokens(used):'—';
  const meter=$('context-meter');
  meter.hidden=cap<=0;
  if(cap>0){
    meter.dataset.level=pct>=85?'high':pct>=60?'mid':'low';
    meter.firstElementChild.style.transform='scaleX('+Math.min(1,pct/100)+')';
    meter.setAttribute('aria-label','上下文窗口，'+context);
    meter.setAttribute('aria-valuenow',String(Math.min(100,pct)));
  }
  const rows=[speed,latency!==null&&latency>=0?latency.toFixed(1)+'s':'—',context];
  $('telemetry-popover').querySelectorAll('.tm-val').forEach((el,i)=>updateText(el,rows[i]));
}
function handleSendOrStop(){if(state.busy)nativeAction('stop',{operationId:screen.operationId});else if(!screen.importing&&input.value.trim()){originalPrompt=null;nativeAction('send',{value:input.value});}}
function optimizePrompt(){const raw=input.value;if(!raw.trim()){input.focus();return;}const next=raw.split(/\r?\n/).map(s=>s.trim()).join('\n').replace(/\n{3,}/g,'\n\n').trim();if(raw===next){showToast('指令格式已整理');return;}originalPrompt=raw;setPrompt(next,true);}
function undoOptimize(){if(originalPrompt!==null){const v=originalPrompt;originalPrompt=null;setPrompt(v,true);}}
function toggleTempChat(){if(state.busy){showToast('当前任务结束后可开启临时对话');return;}nativeAction('new',{temporary:!state.tempChat});}
function goHomeNew(){if(!state.busy)nativeAction('new',{temporary:false});else showToast('请先停止当前任务');}
function toggleMsgTokens(){state.msgTokenOpen=!state.msgTokenOpen;renderAll();}
function previewArtifact(id){nativeAction('file',{id});}
function detachFile(i){if(pending[i])nativeAction('detach',{fileId:pending[i].id});}
function showFilePreview(data){
 const f=data.file;if(!items.some(a=>a.fileId===f.fileId))return;
 const body='<div class="kv-sub">保存路径：'+escapeHtml(f.path)+'</div><div class="sha-box">SHA-256 · 写后校验<br>'+escapeHtml(f.sha256)+'</div>'+
   (data.jpeg?'<img alt="截图预览" style="max-width:100%;max-height:54vh;object-fit:contain" src="data:image/jpeg;base64,'+escapeHtml(data.jpeg)+'">':data.text?'<pre class="preview-pre">'+escapeHtml(data.text)+'</pre>':'')+
   '<div class="modal-actions"><button class="btn-primary" data-file-action="fileShare">系统分享</button><button class="btn-ghost" data-file-action="fileOpen">其他应用打开</button></div>';
 const layer=sheet(f.name,body,{position:'center'});
 layer.querySelectorAll('[data-file-action]').forEach(button=>button.onclick=()=>nativeAction(button.dataset.fileAction,{fileId:f.fileId}));
}
function copyCodeSnippet(button){
  const code=button.closest('.code-block').querySelector('code');
  const value=code.textContent, requestId=String(++copySequence);
  if(!port||JSON.stringify(value).length>219000){showToast('复制失败，请选择代码后复制');return;}
  for(const [id,req] of copyRequests)if(req.button===button)copyRequests.delete(id);
  copyRequests.set(requestId,{button,code,value});
  nativeAction('copy',{requestId,value});
}
const copyResetTimers = new WeakMap();
function finishCopy(data){
  const req=copyRequests.get(data?.requestId);
  if(!req)return;
  copyRequests.delete(data.requestId);
  if(!req.button.isConnected)return;
  if(data.ok===true){
    if(req.code.textContent===req.value){
      const button=req.button;
      clearTimeout(copyResetTimers.get(button));
      button.classList.add('copied');
      button.textContent='已复制 ✓';
      copyResetTimers.set(button,setTimeout(()=>{
        button.classList.remove('copied');
        button.textContent='复制';
        copyResetTimers.delete(button);
      },1600));
    }
    showToast('已复制代码');
  }else showToast('复制失败，请选择代码后复制');
}
function selectTaskModel(provider,id){
  if(!screen.task)return;
  if(screen.busy){showToast('请在本轮结束后切换模型');return;}
  nativeAction('taskModel',{provider,model:id,apiRoute:connectedApiRoute(provider),displayName:modelDisplayName(provider,id)});
}
function selectModel(index){
  const item=getDockModelObjs()[index];if(!item)return;
  if(screen.task)selectTaskModel(item.provider,item.id);
  else if(currentCustomAgent().id==='prism')nativeAction('providerSelect',{provider:item.provider,model:item.id});
  else changeAgent('model',{provider:item.provider,model:item.id});
  state.modelMenuOpen=false;renderModelPopover();reportOverlay();
}
function applyEffort(value,provider,id){
  if(!canAdjustDepth(provider,id))return;
  if(provider==='custom'){
    flushCustomModelSave();
    saveCustomOptions(id,{...savedCustomOptions(id),effort:value});
  }else{
    info.effortExplicit=true;
    info.effort=value;
    nativeAction('effort',{value});
  }
  renderAll();
  if(drawer||workspaceSession?.layer)refreshDrawer();
}
function canAdjustDepth(provider,id){
  if(state.busy){showToast('请在本轮结束后调整');return false;}
  if(!hasModelEffort(provider,id)){showToast('此模型使用提供商默认推理设置');return false;}
  if(provider==='custom' && state.controlSubView!=='ws-default-model' &&
      dockChoice().apiRoute && dockChoice().apiRoute!==connectedApiRoute(provider)){
    showToast('接口已更改，请重新选择当前对话的模型');return false;
  }
  return true;
}
function requestDepthIndex(i,provider=dockProvider(),id=dockModelId()){
  const level=DEPTH_LEVELS[i];
  if(!level||!canAdjustDepth(provider,id))return;
  if(!modelDepthIndices(provider,id).includes(i)){showToast('当前模型不支持这个推理档位');return;}
  if(level.isUltra){openUltraWarningModal(provider,id);return;}
  applyEffort(level.id.toLowerCase(),provider,id);
}
function trackSliderPreview(el,event,render,inset=16){
  const rect=el.getBoundingClientRect();
  const fraction=x=>Math.max(0,Math.min(1,(x-rect.left-inset)/Math.max(1,rect.width-2*inset)));
  let latest=fraction(event.clientX),frame=0;
  render(latest);
  el.onpointermove=move=>{
    if(move.pointerId!==event.pointerId)return;
    const next=fraction(move.clientX);
    if(next===latest)return;
    latest=next;
    if(!frame)frame=requestAnimationFrame(()=>{frame=0;render(latest);});
  };
  return release=>{
    if(frame)cancelAnimationFrame(frame);
    return Number.isFinite(release.clientX)?fraction(release.clientX):latest;
  };
}
function startCodexSliderDrag(e){
  if(e.isPrimary===false||e.button!==0)return;
  e.preventDefault();
  if(!canAdjustDepth(dockProvider(),dockModelId()))return;
  const el=e.currentTarget,wrap=$('codex-bar-wrap'),chip=$('dock-depth-chip');
  const provider=dockProvider(), id=dockModelId(), allowed=modelDepthIndices(provider,id);
  if(allowed.length<2)return;
  el.classList.add('is-dragging');
  wrap?.classList.add('is-dragging');
  chip?.classList.add('is-dragging');
  el.setPointerCapture(e.pointerId);
  const finishPreview=trackSliderPreview(el,e,frac=>updateCodexSliderVisual(frac,allowed));
  function end(m){
    if(m.pointerId!==e.pointerId)return;
    const lastFrac=finishPreview(m);
    el.onpointermove=el.onpointerup=el.onpointercancel=el.onlostpointercapture=null;
    el.cancelDepthDrag=null;
    if(el.hasPointerCapture?.(e.pointerId))el.releasePointerCapture(e.pointerId);
    el.classList.remove('is-dragging');
    wrap?.classList.remove('is-dragging');
    chip?.classList.remove('is-dragging');
    if(m.type==='pointerup'&&provider===dockProvider()&&id===dockModelId())
      requestDepthIndex(allowed[Math.round(lastFrac*(allowed.length-1))],provider,id);
    if(state.modelMenuOpen)renderModelPopover();
  }
  el.onpointerup=end;el.onpointercancel=end;el.onlostpointercapture=end;
  el.cancelDepthDrag=()=>end({type:'pointercancel',pointerId:e.pointerId});
}
function requestDepthKey(e,current,provider,id=dockModelId()){
  const allowed=modelDepthIndices(provider,id);
  if(allowed.length<2)return false;
  const previous=allowed.filter(i=>i<current).at(-1)??allowed[0];
  const next=allowed.find(i=>i>current)??allowed.at(-1);
  const target={ArrowLeft:previous,ArrowDown:previous,ArrowRight:next,ArrowUp:next,Home:allowed[0],End:allowed.at(-1)}[e.key];
  if(target===undefined)return false;
  e.preventDefault();
  requestDepthIndex(target,provider,id);
  return true;
}
function handleSliderKey(e){requestDepthKey(e,dockDepthIndex(),dockProvider());}
function toggleModelPopover(e){e.stopPropagation();state.modelMenuOpen=!state.modelMenuOpen;state.telemetryOpen=false;renderDock();renderModelPopover();reportOverlay();}
function toggleTelemetry(e){e.stopPropagation();state.telemetryOpen=!state.telemetryOpen;state.modelMenuOpen=false;renderDock();renderModelPopover();reportOverlay();}
function reportOverlay(){const open=drawer||!!drawerShell?.isConnected||!!workspaceSession||!!popup||state.modelMenuOpen||state.telemetryOpen||!!window.PrismSetup?.handlesBack();if(open!==lastOverlay){lastOverlay=open;nativeAction('overlay',{open});}}
const systemMotion=matchMedia('(prefers-reduced-motion: reduce)');
function motionReduced(){return !!info.reduceMotion||systemMotion.matches;}
function applyMotionPreference(){
  document.documentElement.toggleAttribute('data-reduce-motion',motionReduced());
  if(motionReduced()){cancelPrismFlight();for(const animation of uiAnimations.values())animation.finish?.();}
}
systemMotion.addEventListener('change',()=>{
  applyMotionPreference();
  if(workspaceSession?.layer)drawDrawer();
});
applyMotionPreference();
const sheetStack=[];
function showTransient(node,open,onHidden){
  if(open===(!node.hidden&&!node.classList.contains('leaving')))return;
  const toast=node.id==='toast',rest={opacity:'1',transform:toast?'translateX(-50%)':'none'};
  const inline=node.matches('.trace-body,.reason-body,.ws-tools,.archived-items');
  const away={opacity:'0',transform:toast?'translate(-50%,6px)':inline?slideY('-4px'):liftedCard};
  node.inert=!open;node.hidden=false;node.classList.toggle('leaving',!open);
  const finish=()=>{
    if(!open){node.hidden=true;node.classList.remove('leaving');onHidden?.();}
    node.style.removeProperty('opacity');node.style.removeProperty('transform');
  };
  if(toast)tweenUi(node,open?away:rest,open?rest:away,open?165:135,finish);
  else tweenSlide(node,open?away:rest,open?rest:away,finish);
}
function syncModalLayers(){
  const top=sheetStack.at(-1)?.layer || workspaceSession?.layer || (drawerShell?.isConnected?drawerShell:null);
  for(const layer of $('overlay-root').children){
    layer.inert=layer!==top||layer.hasAttribute('data-sweeping')||!!workspaceSession?.slidingOut;
    if(layer.inert&&!layer.classList.contains('leaving'))layer.cancelSheetDrag?.();
  }
  for(const main of document.querySelectorAll('.topbar,#viewport,#dock-wrap'))
    main.inert=!!top||!!document.documentElement.dataset.setupFinale;
  $('onboarding').inert=!!top;
}
function closeSheet(){
  const entry=sheetStack.pop();
  if(!entry)return;
  popup=sheetStack.at(-1)?.title||'';
  entry.layer.inert=true;entry.layer.classList.add('leaving');
  modalMotion(entry.layer,false,()=>entry.layer.remove());
  syncModalLayers();reportOverlay();
  if(entry.opener?.isConnected&&!entry.opener.closest('[inert]'))entry.opener.focus({preventScroll:true});
  entry.onClose?.();
}
function closeOverlay(afterClose){
  flushCustomModelSave();
  cancelDrawerSwipe();
  if(sheetStack.length){closeSheet();return;}
  if(workspaceSession){closeWorkspaceScreen();return;}
  homeSwipe=null;
  const layer=drawerShell?.isConnected?drawerShell:null;
  drawer=false;state.controlSubView=null;state.activeProviderId=null;
  state.modelMenuOpen=state.telemetryOpen=false;
  observePermissionRays(null);
  if(layer)settleHomeDrawer(layer,false,afterClose);
  syncModalLayers();renderDock();renderModelPopover();reportOverlay();
  if(!layer&&typeof afterClose==='function')afterClose();
}
function returnToComposer(after){
  while(sheetStack.length)closeSheet();
  if(workspaceSession){
    workspaceSession.toComposer=after||(()=>{});
    closeWorkspaceScreen();return;
  }
  closeOverlay(after);
}
function back(){
  cancelDrawerSwipe();
  if(sheetStack.length){closeSheet();return;}
  if(window.PrismSetup?.back())return;
  if(workspaceTransition){closeWorkspaceScreen();return;}
  if(workspaceSession){returnWorkspacePage();return;}
  if(drawer&&state.controlSubView==='custom-model-settings'){
    openProviderDetail('custom');
    $('drawer-provider').querySelector('[data-provider-action="model-settings"]')?.focus({preventScroll:true});
    return;
  }
  if(['plugins','skills'].includes(state.controlSubView)&&window.PrismExtensions?.back?.(state.controlSubView))return;
  if(drawer&&state.controlSubView==='providers'&&state.activeProviderId){state.activeProviderId=null;drawDrawer();}
  else if(drawer&&state.controlSubView){state.controlSubView=null;drawDrawer();}
  else closeOverlay();
}
function sheet(title,body,{position='bottom',onClose,prepare,role='dialog',keepModelMenu=false}={}){
  cancelDrawerSwipe();
  const opener=document.activeElement;
  if((state.modelMenuOpen&&!keepModelMenu)||state.telemetryOpen){
    state.modelMenuOpen=state.telemetryOpen=false;renderModelPopover();renderDock();
  }
  const layer=document.createElement('div');
  layer.className='sheet-backdrop '+(position==='center'?'center':'bottom');
  layer.innerHTML='<div class="sheet-box" tabindex="-1" aria-modal="true"><div class="sheet-head">'+
    '<span class="sheet-title"></span><button class="icon-btn" type="button" data-sheet-close aria-label="关闭">'+
    '<svg viewBox="0 0 24 24"><path d="M18 6L6 18M6 6l12 12"/></svg></button></div><div class="sheet-body"></div></div>';
  const box=layer.firstElementChild;
  box.setAttribute('role',role);box.setAttribute('aria-label',title);
  box.querySelector('.sheet-title').textContent=title;
  box.querySelector('.sheet-body').innerHTML=body;
  layer.onclick=e=>{if(e.target===layer||e.target.closest('[data-sheet-close]'))closeSheet();};
  const scrim=document.createElement('div');scrim.className='modal-scrim';layer.append(scrim);
  prepare?.(layer);
  if(position==='bottom')bindSheetDrag(layer);
  sheetStack.push({layer,title,opener,onClose});popup=title;
  $('overlay-root').append(layer);syncModalLayers();reportOverlay();
  modalMotion(layer,true);
  box.focus({preventScroll:true});
  return layer;
}
function confirmSheet({title,message,confirmLabel='确认',cancelLabel='取消',danger=false,onConfirm,onClose}){
  const layer=sheet(title,'<p class="confirm-message">'+escapeHtml(message)+'</p><div class="modal-actions">'+
    '<button type="button" class="btn-ghost" data-sheet-close>'+escapeHtml(cancelLabel)+'</button>'+
    '<button type="button" class="'+(danger?'btn-danger':'btn-primary')+'" data-confirm>'+escapeHtml(confirmLabel)+'</button></div>',
    {position:'center',role:'alertdialog',onClose});
  layer.querySelector('[data-confirm]').onclick=()=>{closeSheet();onConfirm();};
  return layer;
}
let newTaskConfirmation=null;
function confirmNewTask(data){
  if(typeof data?.value!=='string'||!data.token||data.token===newTaskConfirmation)return;
  const {value,token,temporary}=data;
  if(newTaskConfirmation&&sheetStack.at(-1)?.title==='开始新任务？')closeSheet();
  newTaskConfirmation=token;
  confirmSheet({title:'开始新任务？',confirmLabel:'开始新任务',cancelLabel:'返回',
    message:temporary?'当前是临时对话，切换后无法从历史恢复。已交付的文件会保留。':'当前任务会保存在任务记录中，你可以稍后回来继续。',
    onClose:()=>{if(newTaskConfirmation===token)newTaskConfirmation=null;},
    onConfirm:()=>nativeAction('send',{value,confirmationToken:token,confirmed:true})});
}
function openAttachSheet(){sheet('导入任务附件',pending.map(f=>'<div class="kv-label">'+escapeHtml(f.name)+'</div>').join('')+cardAction('从手机选择文件','attach'));}
function openHistoryTask(id){
  if(state.controlSubView==='ws-history'){archiveOptions(id);return;}
  closeOverlay();nativeAction('select',{id});
}
function archiveTask(id){nativeAction('archive',{id});}
function unarchiveTask(id){nativeAction('unarchive',{id});}
function archiveOptions(id){
  const manage=state.controlSubView==='ws-history';
  const row=(manage?records:state.archivedTasks).find(task=>task.id===id);
  if(!row)return;
  const title=row.title||'任务记录';
  const actions=row.archived?'<button class="btn-ghost" data-unarchive>撤销归档</button>'+
    '<button class="btn-danger" data-delete>删除任务记录</button>':'<button class="btn-ghost" data-archive>归档</button>';
  const layer=sheet(title,(manage?'<button class="btn-primary" data-open-chat>打开对话</button>':'')+actions);
  if(manage)layer.querySelector('[data-open-chat]').onclick=()=>{
    if(screen.busy&&screen.task?.id!==id){showToast('请等本轮结束后再切换对话');return;}
    returnToComposer(()=>nativeAction('select',{id}));
  };
  if(!row.archived){
    layer.querySelector('[data-archive]').onclick=()=>{closeSheet();archiveTask(id);};
    return;
  }
  layer.querySelector('[data-unarchive]').onclick=()=>{closeSheet();unarchiveTask(id);};
  layer.querySelector('[data-delete]').onclick=()=>{
    confirmSheet({title:'删除这条任务记录？',message:'“'+title+'”的本机对话记录将被删除，已交付的文件会保留。',
      danger:true,confirmLabel:'删除',onConfirm:()=>{closeSheet();nativeAction('deleteArchived',{id});}});
  };
}
let archivePress=null, heldArchive=null;
function cancelArchivePress(){
  if(archivePress) clearTimeout(archivePress.timer);
  archivePress=null;
}
function showHeldArchive(card){
  cancelArchivePress();
  if(!card.isConnected||heldArchive===card)return;
  heldArchive=card;
  archiveOptions(card.dataset.archivedId);
}
document.addEventListener('pointerdown',e=>{
  cancelArchivePress(); heldArchive=null;
  const card=e.target.closest('[data-archived-id]');
  if(!card||e.button!==0||e.target.closest('button')||e.isPrimary===false)return;
  archivePress={id:e.pointerId,x:e.clientX,y:e.clientY,timer:setTimeout(()=>showHeldArchive(card),500)};
});
document.addEventListener('pointermove',e=>{
  if(archivePress && archivePress.id===e.pointerId && Math.hypot(e.clientX-archivePress.x,e.clientY-archivePress.y)>8)cancelArchivePress();
});
for(const event of ['pointerup','pointercancel','scroll'])document.addEventListener(event,cancelArchivePress,true);
document.addEventListener('contextmenu',e=>{
  const card=e.target.closest('[data-archived-id]');
  if(card){e.preventDefault();showHeldArchive(card);}
});
document.addEventListener('click',e=>{
  if(heldArchive && heldArchive.contains(e.target)){e.preventDefault();e.stopImmediatePropagation();heldArchive=null;}
},true);
document.addEventListener('keydown',e=>{
  const card=e.target.closest('.history-card');
  if(card!==e.target||!card)return;
  if(card.hasAttribute('data-archived-id')&&(e.key==='ContextMenu'||(e.shiftKey&&e.key==='F10'))){e.preventDefault();archiveOptions(card.dataset.archivedId);}
  else if(e.key==='Enter'||e.key===' '){e.preventDefault();if(!e.repeat)card.click();}
});
function toggleRequiredPerm(i){
  const key=state.requiredPerms[i]?.key;
  if(key==='system'||key==='folder')goToWorkspaceSettings(key==='system'?'ws-system':'ws-folders');
  else if(key)nativeAction('permission',{key});
}
function grantAllRequiredPerms(){goToWorkspaceSettings('ws-permissions');}
function drawDrawer(){
  if(state.controlSubView!=='custom-model-settings')flushCustomModelSave();
  if(workspaceSession?.layer)drawWorkspaceScreen();else renderDrawer();
  syncModalLayers();
  if(state.controlSubView==='providers'||state.controlSubView==='custom-model-settings'||workspaceSession?.layer)refreshProviderSettings();
  reportOverlay();
}
function refreshDrawer(){
  if(!workspaceSession?.layer && drawer && state.drawerTab==='history' && drawerShell?.isConnected){
    prepareDrawerPages(drawerShell);observePermissionRays(drawerShell.querySelector('#drawer-control'));
  }else drawDrawer();
}
const swipeExcluded='input,textarea,select,[contenteditable]:not([contenteditable=false]),[role=slider],.code-block,pre,code,.hm-scroll,.codex-slider';
let homeSwipe=null,drawerTap=null,consumedDrawerPointer=null;
function drawerProgress(layer){
  const scrim=layer.lastElementChild;
  return Number(uiAnimations.has(scrim)?getComputedStyle(scrim).opacity:scrim.style.opacity);
}
function setHomeReveal(layer,progress){
  layer.firstElementChild.style.transform=slideX((progress-1)*100+'%');
  layer.lastElementChild.style.opacity=String(progress);
}
function settleHomeDrawer(layer,open,afterClose){
  const target=open?1:0,phase=open?'opening':'closing';
  if(typeof afterClose==='function')layer.afterDrawerClose=afterClose;
  if(layer.dataset.reveal===phase||open&&layer.dataset.reveal==='open')return;
  const progress=drawerProgress(layer),box=layer.firstElementChild,scrim=layer.lastElementChild;
  const easing=layer.dataset.reveal==='tracking'?'cubic-bezier(.22,.66,.3,1)':slideEasing;
  layer.dataset.reveal=phase;box.inert=!open;
  if(open)layer.afterDrawerClose=null;
  tweenSlide(scrim,{opacity:String(progress)},{opacity:String(target)},null,easing);
  tweenSlide(box,{transform:slideX((progress-1)*100+'%')},{transform:slideX((target-1)*100+'%')},()=>{
    if(layer.dataset.reveal!==phase)return;
    layer.dataset.reveal=open?'open':'closed';
    if(!open){
      const after=layer.afterDrawerClose;layer.afterDrawerClose=null;layer.remove();
      syncModalLayers();reportOverlay();if(after)queueMicrotask(after);
    }
  },easing);
}
function finishHomeSwipe(e){
  const swipe=homeSwipe;
  if(!swipe||e.pointerId!==swipe.id)return;
  homeSwipe=null;
  if(!swipe.layer)return;
  const dx=(Number.isFinite(e.clientX)?e.clientX:swipe.samples.at(-1).x)-swipe.x;
  const recent=swipe.samples.find(s=>e.timeStamp-s.time<=100);
  const speed=recent?(e.clientX-recent.x)/Math.max(16,e.timeStamp-recent.time):0;
  const accept=e.type==='pointerup'&&(dx>=swipe.viewportWidth*.22||(dx>=28&&speed>=.55));
  if(e.type==='pointerup')consumedDrawerPointer=swipe.id;
  drawer=accept;
  settleHomeDrawer(swipe.layer,accept);
  syncModalLayers();reportOverlay();if(accept)nativeAction('history');
}
// Android can suppress the compatibility click after a scroll or while the tab is moving.
// Activate the control touched on down, while leaving vertical pans and keyboard clicks alone.
document.addEventListener('pointerdown',e=>{
  consumedDrawerPointer=null;drawerTap=null;
  if(!drawer||e.pointerType!=='touch'||e.isPrimary===false||drawerShell?.inert)return;
  const tab=e.target.closest('#tab-history,#tab-control'),layer=e.target.closest('.sheet-backdrop.left');
  if(layer && (tab||e.target===layer))drawerTap={id:e.pointerId,x:e.clientX,y:e.clientY,tab};
},true);
document.addEventListener('pointermove',e=>{
  if(drawerTap && drawerTap.id===e.pointerId && Math.hypot(e.clientX-drawerTap.x,e.clientY-drawerTap.y)>9)drawerTap=null;
},true);
document.addEventListener('pointercancel',e=>{if(drawerTap && drawerTap.id===e.pointerId)drawerTap=null;},true);
document.addEventListener('pointerup',e=>{
  if(!drawerTap||drawerTap.id!==e.pointerId)return;
  const tap=drawerTap;drawerTap=null;
  if(!drawer||drawerShell.inert||Math.hypot(e.clientX-tap.x,e.clientY-tap.y)>9)return;
  consumedDrawerPointer=e.pointerId;
  if(tap.tab)openDrawer(tap.tab.id==='tab-history'?'history':'control');
  else closeOverlay();
},true);
document.addEventListener('click',e=>{
  if(consumedDrawerPointer===null||!e.detail||e.pointerId>0&&e.pointerId!==consumedDrawerPointer)return;
  consumedDrawerPointer=null;e.preventDefault();e.stopImmediatePropagation();
},true);
document.addEventListener('pointerdown',e=>{
  if(e.pointerType!=='touch')return;
  if(!e.isPrimary){
    if(homeSwipe)finishHomeSwipe({pointerId:homeSwipe.id,type:'pointercancel'});
    return;
  }
  if(drawer||workspaceSession||popup||state.modelMenuOpen||state.telemetryOpen||
    document.body.classList.contains('pip-active')||
    !e.target.closest('#viewport,.topbar,#dock-wrap,.sheet-backdrop.left[data-reveal="closing"]')||e.target.closest(swipeExcluded)||
    window.getSelection()?.isCollapsed===false)return;
  const phone=$('phone'),viewportWidth=phone.clientWidth;
  // Read before mounting the drawer. Forcing its first layout in pointermove stalls the drag.
  const fraction=parseFloat(getComputedStyle(phone).getPropertyValue('--drawer-width'))/100;
  homeSwipe={id:e.pointerId,x:e.clientX,y:e.clientY,viewportWidth,width:Math.max(1,viewportWidth*(fraction||1)),
    samples:[{x:e.clientX,time:e.timeStamp}]};
});
document.addEventListener('pointermove',e=>{
  const swipe=homeSwipe;
  if(!swipe||swipe.id!==e.pointerId)return;
  const dx=e.clientX-swipe.x,dy=Math.abs(e.clientY-swipe.y);
  if(!swipe.layer){
    if(drawer||popup||workspaceSession||state.modelMenuOpen||state.telemetryOpen||
      dx<=-9||dy>8&&dy>=Math.abs(dx)||window.getSelection()?.isCollapsed===false){homeSwipe=null;return;}
    if(dx<5||dx<dy*1.35)return;
    $('phone').setPointerCapture(e.pointerId);
    state.drawerTab='history';state.controlSubView=state.activeProviderId=null;
    renderDrawer();
    swipe.layer=drawerShell;swipe.origin=drawerProgress(drawerShell);
    stopUiMotion(drawerShell.firstElementChild);stopUiMotion(drawerShell.lastElementChild);
    drawerShell.afterDrawerClose=null;drawerShell.dataset.reveal='tracking';drawerShell.firstElementChild.inert=true;
    syncModalLayers();reportOverlay();
  }
  swipe.samples.push({x:e.clientX,time:e.timeStamp});
  while(swipe.samples.length>1&&e.timeStamp-swipe.samples[0].time>120)swipe.samples.shift();
  setHomeReveal(swipe.layer,Math.max(0,Math.min(1,swipe.origin+dx/swipe.width)));
});
for(const name of ['pointerup','pointercancel'])document.addEventListener(name,finishHomeSwipe);
$('phone').addEventListener('lostpointercapture',e=>{
  // The touched child loses implicit capture when #phone takes over the drag.
  if(e.target===e.currentTarget)finishHomeSwipe(e);
});
let drawerSwipe=null;
function cancelDrawerSwipe(){
  if(!drawerSwipe)return;
  finishDrawerSwipe({type:'pointercancel',pointerId:drawerSwipe.id,
    clientX:drawerSwipe.samples.at(-1).x,timeStamp:performance.now()});
}
document.addEventListener('pointerdown',e=>{
  if(e.pointerType==='touch'&&e.isPrimary===false){cancelDrawerSwipe();return;}
  const pages=e.target.closest('.drawer-pages,.ws-screen-body');
  if(!pages || e.pointerType!=='touch' || e.isPrimary===false || sheetStack.length || wsModelsUi.picker || workspaceTransition ||
    e.target.closest(swipeExcluded) ||
    !window.getSelection()?.isCollapsed)return;
  const fullscreen=pages.classList.contains('ws-screen-body');
  drawerSwipe={pages,id:e.pointerId,x:e.clientX,y:e.clientY,width:pages.clientWidth,depth:fullscreen?2:Number(pages.dataset.depth),
    fullscreen,dragging:false,samples:[{x:e.clientX,time:e.timeStamp}]};
});
document.addEventListener('pointermove',e=>{
  const swipe=drawerSwipe;
  if(!swipe||e.pointerId!==swipe.id)return;
  const dx=e.clientX-swipe.x,dy=e.clientY-swipe.y;
  if(!swipe.dragging){
    if(Math.abs(dy)>8 && Math.abs(dy)>=Math.abs(dx)){drawerSwipe=null;return;}
    if(Math.abs(dx)<5 || Math.abs(dx)<Math.abs(dy)*1.3)return;
    if((swipe.depth===0)!==(dx<0)){drawerSwipe=null;return;}
    swipe.dragging=true; cancelArchivePress();
    swipe.pages.setPointerCapture(e.pointerId);
    if(swipe.fullscreen)beginWorkspaceDrag(swipe);
    else{
      swipe.layer=swipe.pages.closest('.sheet-backdrop');
      swipe.tabs=swipe.layer.querySelector('.sheet-tabs .seg-row');
      // A new drag can catch a tab that is still sliding after a tap or a previous release.
      swipe.origin=-swipe.depth*swipe.width;
      if(typeof DOMMatrixReadOnly==='function' && swipe.pages.getAnimations?.().some(a=>a.transitionProperty==='transform')){
        swipe.origin=new DOMMatrixReadOnly(getComputedStyle(swipe.pages).transform).m41;
      }
      swipe.layer.classList.add('drawer-panning');
    }
  }
  const width=swipe.width;
  if(!width)return;
  swipe.samples.push({x:e.clientX,time:e.timeStamp});
  while(swipe.samples.length>1&&e.timeStamp-swipe.samples[0].time>120)swipe.samples.shift();
  if(swipe.fullscreen){trackWorkspaceDrag(swipe,dx);return;}
  const left=-Math.max(1,swipe.depth)*width;
  const x=Math.min(left+width,Math.max(left,swipe.origin+dx));
  swipe.pages.style.transform='translate3d('+x+'px,0,0)';
  if(swipe.depth<2)swipe.tabs.style.setProperty('--tab-index',String(-x/width));
});
function finishDrawerSwipe(e){
  const swipe=drawerSwipe;
  if(!swipe||swipe.id!==e.pointerId)return;
  drawerSwipe=null;
  if(!swipe.dragging)return;
  const dx=e.clientX-swipe.x;
  const dir=swipe.depth===0?-1:1,travel=dx*dir;
  const recent=swipe.samples.find(s=>e.timeStamp-s.time<=100);
  const speed=recent?(e.clientX-recent.x)*dir/Math.max(16,e.timeStamp-recent.time):0;
  const commit=e.type==='pointerup'&&(travel>Math.min(55,swipe.width*.18)||travel>=16&&speed>.45);
  if(swipe.fullscreen){settleWorkspaceDrag(swipe,commit);return;}
  swipe.layer.classList.remove('drawer-panning');
  swipe.pages.style.removeProperty('transform');
  if(swipe.depth<2)swipe.tabs.style.setProperty('--tab-index',String(commit?1-swipe.depth:swipe.depth));
  if(commit){
    if(swipe.depth>1)back();else openDrawer(swipe.depth===0?'control':'history');
  }
}
document.addEventListener('pointerup',finishDrawerSwipe);
document.addEventListener('pointercancel',finishDrawerSwipe);
document.addEventListener('lostpointercapture',e=>{if(e.target===drawerSwipe?.pages)finishDrawerSwipe(e);});
function openDrawer(tab){
  cancelDrawerSwipe();
  nativeAction('motion');
  homeSwipe=null;
  const first=!drawer;drawer=true;state.controlSubView=null;state.activeProviderId=null;state.drawerTab=tab||'history';
  if(first)nativeAction('history');drawDrawer();
}
function openControlSubView(view){
  cancelDrawerSwipe();
  if(view==='stats')scrollToLatestActivity();
  if(view==='all'){goToWorkspaceSettings();return;}
  if(['plugins','skills'].includes(view))window.PrismExtensions?.enter?.(view);
  if(workspaceSession?.layer){moveWorkspacePage(view);return;}
  removingFolderId=null;
  drawer=true;state.drawerTab='control';state.controlSubView=view;state.activeProviderId=null;drawDrawer();
}
function renderControlSubViewHtml(backBtn='<button class="subview-back" onclick="back()">‹ 返回控制中心</button>'){
  if(state.controlSubView==='custom-model-settings')
    return renderCustomModelSettingsHtml(backBtn);
  if(backBtn&&window.PrismExtensions?.inBuiltin?.(state.controlSubView)){
    backBtn='<button class="subview-back" onclick="back()">‹ 返回'+workspaceTitles[state.controlSubView]+'</button>';
  }
  if(['all','plugins','skills'].includes(state.controlSubView)||state.controlSubView?.startsWith('ws-'))return renderWorkspacePage(state.controlSubView,backBtn);
  if(state.controlSubView==='stats'){updateStats();return renderStatsSubViewHtml(backBtn);}
  return renderProviderSettingsHtml(backBtn);
}
function openProviderDetail(id){
  cancelDrawerSwipe();
  if(id==='gemini'&&info.googleSignedIn==null)nativeAction('googleCheck');
  if(workspaceSession?.layer){moveWorkspacePage('providers',id);return;}
  state.activeProviderId=id;state.controlSubView='providers';drawer=true;state.drawerTab='control';drawDrawer();
}
function quotaDetails(){
 const q=subscriptionQuota();if(!q)return '<div class="info-card"><div class="kv-label">当前套餐用量情况</div><div class="kv-sub">尚未收到官方用量回报</div></div>';
 const bars=[[q.week,'周额度（外环）'],[q.five,'5 小时额度（内环）']].filter(([w])=>w).map(([w,label])=>'<div class="qbar-item"><div class="qbar-top"><span>'+label+'</span><strong>'+w.pct+'%</strong></div><div class="qbar-track"><div class="qbar-fill" style="background:var(--accent);width:'+w.pct+'%"></div></div><span>'+ (w.reset?new Date(w.reset*1000).toLocaleString('zh-CN')+' 重置':'')+'</span></div>').join('');
 return '<div class="info-card"><div class="kv-label">当前套餐用量情况</div><div class="quota-detail-row"><div style="position:relative;width:44px;height:44px;display:grid;place-items:center">'+renderQuotaRingHtml({icon:'gpt',quota:q},42)+'</div><div class="quota-bars">'+bars+'</div></div></div>';
}
function toggleQuotaPopover(e){e.stopPropagation();sheet('ChatGPT 官方订阅',quotaDetails());}
function scrollToLatestActivity(){
  requestAnimationFrame(()=>{
    const heat=document.querySelector('.ws-screen-body .hm-scroll')||document.querySelector('#drawer-subpage .hm-scroll');
    if(heat)heat.scrollLeft=heat.scrollWidth;
  });
}
function setStatsRange(r){state.statsRange=r;drawDrawer();}
const STATS_BY_RANGE={};

function calendarDay(timestamp){
  const date=new Date(timestamp);
  return Date.UTC(date.getFullYear(),date.getMonth(),date.getDate())/86400000;
}
function keyForDay(day){return new Date(day*86400000).toISOString().slice(0,10);}
function calendarTotals(rows){
  const days=new Map(), today=calendarDay(Date.now());
  let first=today-364;
  function add(day,n){
    if(!Number.isInteger(day)||day<0||day>today)return;
    first=Math.min(first,day);
    const count=days.get(day)||{total:0,input:0,output:0};
    for(const key of ['total','input','output'])if(Number.isFinite(n[key])&&n[key]>=0)count[key]+=n[key];
    days.set(day,count);
  }
  for(const r of rows){
    const at=recordTime(r);
    if(Number.isFinite(at)&&at>0&&calendarDay(at)<=today)first=Math.min(first,calendarDay(at));
    const entries=Object.entries(r.tokenDays||{});
    if(entries.length){
      for(const [key,n] of entries){
        if(!/^\d{4}-\d{2}-\d{2}$/.test(key)||!n)continue;
        add(Date.parse(key+'T00:00:00Z')/86400000,n);
      }
    }else if(at>0&&r.usage?.total){
      const u=r.usage.total;
      add(calendarDay(at),{total:u.totalTokens??((u.inputTokens||0)+(u.outputTokens||0)),input:u.inputTokens,output:u.outputTokens});
    }
  }
  return {days,today,first:first-new Date(first*86400000).getUTCDay()};
}
function updateStats(){
  const focused=document.activeElement;
  if(focused?.matches('.hm-cell'))focused.closest('#token-calendar').heatFocusDay=focused.dataset.day;
  const live=screen.task;
  const rows=records.slice();
  if(live&&!live.temporary){
    const index=rows.findIndex(row=>row.id===live.id);
    if(index>=0)rows[index]={...rows[index],...live};else rows.push(live);
  }
  const timeline=calendarTotals(rows);
  const size={today:1,'7d':7,'30d':30}[state.statsRange];
  const since=size?timeline.today-size+1:timeline.first;
  const included=rows.filter(row=>{
    const time=recordTime(row),day=calendarDay(time);
    return time>0&&day>=since&&day<=timeline.today;
  });
  const sums={total:0,input:0,output:0};
  let reported=false;
  for(const [day,counts] of timeline.days){
    if(day<since)continue;
    reported=true;
    for(const key of Object.keys(sums))sums[key]+=counts[key];
  }
  const byModel=new Map(),byDepth=new Map();
  for(const row of included){
    const provider=row.provider||'chatgpt', id=row.model||model.id, depth=row.effort||'medium';
    const key=JSON.stringify([provider,modelFamilyId(provider,id),row.apiRoute||'']);
    const entry=byModel.get(key);
    if(entry)entry.count++;
    else byModel.set(key,{name:modelDisplayName(provider,id,row.apiRoute),count:1});
    byDepth.set(depth,(byDepth.get(depth)||0)+1);
  }
  const pct=count=>Math.round(count*100/included.length);
  STATS_BY_RANGE[state.statsRange]={timeline,label:{today:'当天','7d':'近 7 天','30d':'近 30 天',all:'全部'}[state.statsRange],
    tasks:included.filter(r=>r.phase==='COMPLETED').length,verify:'—',
    tokens:reported?number(sums.total):'—',tokenSub:reported?'入 '+number(sums.input)+' · 出 '+number(sums.output):'尚无用量回报',
    models:[...byModel.values()].map(({name,count})=>({name:escapeHtml(name),count:count+' 次',pct:pct(count),color:'#119f96'})),
    depths:[...byDepth].map(([id,n])=>{
      const depth=DEPTH_LEVELS.find(d=>d.id.toLowerCase()===id);
      return {name:depth?.id||'默认',count:n,pct:pct(n),isUltra:!!depth?.isUltra,color:depth?.color||'#119f96'};
    })};
}
let selectedHeatDay=null;
const heatWeekWidth=12, heatChunkWeeks=12;
function syncTokenHeatmap(panel){
  const host=panel.querySelector('#token-calendar');
  if(!host)return;
  const timeline=STATS_BY_RANGE[state.statsRange].timeline;
  let view=host.heatView;
  if(!view){
    host.innerHTML='<span class="kv-label">Token 活动</span><div id="hm-scroll" class="hm-scroll" role="group" aria-label="每日 Token 用量。上下方向键切换日期，左右方向键切换周，Home 和 End 跳到首尾。"><div class="hm-inner"></div></div>'+
      '<div class="hm-foot"><span class="hm-readout" aria-live="polite"></span><span class="hm-legend" aria-label="用量由少到多">少 '+
      [0,1,2,3,4].map(i=>'<i class="lv-'+i+'"></i>').join('')+' 多</span></div>';
    const scroll=host.querySelector('.hm-scroll');
    view=host.heatView={scroll,inner:scroll.firstElementChild};
    scroll.addEventListener('scroll',()=>renderHeatWindow(view),{passive:true});
    scroll.addEventListener('keydown',event=>navigateHeatDay(event,view));
  }
  const signature=JSON.stringify([timeline.first,timeline.today,...timeline.days]);
  if(view.signature===signature){restoreHeatFocus(host);return;}
  const previous=view.timeline, width=view.scroll.clientWidth||360;
  const atEnd=!previous||view.scroll.scrollLeft>=view.weeks*heatWeekWidth-width-3;
  const offset=view.scroll.scrollLeft+(previous?(previous.first-timeline.first)/7*heatWeekWidth:0);
  if(previous&&(previous.first!==timeline.first||previous.today>timeline.today))view.inner.replaceChildren();
  view.timeline=timeline;
  view.signature=signature;
  view.weeks=Math.ceil((timeline.today-timeline.first+1)/7);
  view.max=0;
  for(const counts of timeline.days.values())view.max=Math.max(view.max,counts.total);
  view.inner.style.width=view.weeks*heatWeekWidth+'px';
  view.scroll.scrollLeft=atEnd?Math.max(0,view.weeks*heatWeekWidth-width+2):Math.max(0,offset);
  renderHeatWindow(view,true);
  const selected=selectedHeatDay!=null&&selectedHeatDay>=timeline.first&&selectedHeatDay<=timeline.today;
  updateText(host.querySelector('.hm-readout'),selected?heatReadout(selectedHeatDay,timeline.days.get(selectedHeatDay)?.total||0):'点按方块查看当日用量');
  restoreHeatFocus(host);
}
function restoreHeatFocus(host){
  // The settings panel temporarily detaches this card when the summary totals change.
  if(host.heatFocusDay===undefined)return;
  if(document.activeElement===document.body){
    host.querySelector('[data-day="'+host.heatFocusDay+'"]')?.focus({preventScroll:true});
  }
  delete host.heatFocusDay;
}
function renderHeatWindow(view,update=false){
  const {scroll,inner,weeks}=view;
  const chunkWidth=heatWeekWidth*heatChunkWeeks, width=scroll.clientWidth||360;
  const first=Math.max(0,Math.floor(scroll.scrollLeft/chunkWidth)-1);
  const last=Math.min(Math.ceil(weeks/heatChunkWeeks)-1,Math.floor((scroll.scrollLeft+width)/chunkWidth)+1);
  if(!update&&view.firstChunk===first&&view.lastChunk===last)return;
  view.firstChunk=first;view.lastChunk=last;
  for(const piece of [...inner.children]){
    const index=Number(piece.dataset.chunk);
    if((index<first||index>last)&&!piece.contains(document.activeElement))piece.remove();
    else if(update)syncHeatChunk(piece,view);
  }
  for(let index=first;index<=last;index++){
    if(inner.querySelector('[data-chunk="'+index+'"]'))continue;
    const piece=document.createElement('div');
    piece.className='hm-chunk';piece.dataset.chunk=String(index);piece.style.left=index*chunkWidth+'px';
    piece.innerHTML='<div class="hm-months" aria-hidden="true"></div><div class="hm-grid"></div>';
    syncHeatChunk(piece,view);
    const after=[...inner.children].find(other=>Number(other.dataset.chunk)>index);
    inner.insertBefore(piece,after||null);
  }
}
function syncHeatChunk(piece,view){
  const {timeline,max}=view, grid=piece.lastElementChild;
  const start=timeline.first+Number(piece.dataset.chunk)*heatChunkWeeks*7;
  const end=Math.min(start+heatChunkWeeks*7-1,timeline.today);
  // A button keeps its identity as live usage changes or neighboring weeks enter the viewport.
  for(let day=start;day<=end;day++){
    let cell=grid.children[day-start];
    if(!cell){
      cell=document.createElement('button');cell.type='button';cell.dataset.day=String(day);
      grid.append(cell);
      const date=new Date(day*86400000);
      if(date.getUTCDate()===1||(day===timeline.first&&date.getUTCDate()<=10)){
        const label=document.createElement('span');label.className='hm-month-lbl';
        label.style.setProperty('--week',String(Math.floor((day-start)/7)));
        label.textContent=(date.getUTCMonth()===0?date.getUTCFullYear()+' · ':'')+(date.getUTCMonth()+1)+'月';
        piece.firstElementChild.append(label);
      }
    }
    const n=timeline.days.get(day)?.total||0, lv=n&&max?Math.min(4,Math.ceil(4*n/max)):0;
    const selected=day===selectedHeatDay, name='hm-cell lv-'+lv+(selected?' selected':'');
    if(cell.className!==name)cell.className=name;
    if(cell.dataset.count!==String(n)){
      cell.dataset.count=String(n);
      cell.setAttribute('aria-label',keyForDay(day)+'，'+number(n)+' Tokens');
    }
    if(cell.getAttribute('aria-pressed')!==String(selected))cell.setAttribute('aria-pressed',String(selected));
  }
}
function navigateHeatDay(event,view){
  const cell=event.target.closest('.hm-cell');
  if(!cell||event.altKey||event.ctrlKey||event.metaKey)return;
  const {first,today}=view.timeline,day=Number(cell.dataset.day);
  const delta={ArrowUp:-1,ArrowDown:1,ArrowLeft:-7,ArrowRight:7}[event.key];
  const target=event.key==='Home'?first:event.key==='End'?today:delta?Math.max(first,Math.min(today,day+delta)):null;
  if(target===null)return;
  event.preventDefault();
  const left=Math.floor((target-first)/7)*heatWeekWidth, width=view.scroll.clientWidth||360;
  if(left<view.scroll.scrollLeft)view.scroll.scrollLeft=left;
  else if(left+heatWeekWidth>view.scroll.scrollLeft+width)view.scroll.scrollLeft=left+heatWeekWidth-width;
  renderHeatWindow(view);
  view.inner.querySelector('[data-day="'+target+'"]')?.focus({preventScroll:true});
}
window.addEventListener('resize',()=>{
  for(const host of document.querySelectorAll('#token-calendar'))if(host.heatView)renderHeatWindow(host.heatView);
});
function heatReadout(day,count){return keyForDay(day)+' · '+number(count)+' Tokens';}
document.addEventListener('click',event=>{
  const cell=event.target.closest('.hm-cell[data-day]');
  if(!cell)return;
  const card=cell.closest('.info-card');
  const old=card.querySelector('.hm-cell.selected');
  if(old){old.classList.remove('selected');old.setAttribute('aria-pressed','false');}
  selectedHeatDay=Number(cell.dataset.day);
  cell.classList.add('selected');cell.setAttribute('aria-pressed','true');
  updateText(card.querySelector('.hm-readout'),heatReadout(selectedHeatDay,Number(cell.dataset.count)));
});
input.addEventListener('input',()=>{originalPrompt=null;autoResizeInput();renderDock();nativeAction('draft',{value:input.value});});
input.addEventListener('focus',()=>$('dock-shell').classList.add('active-beam'));
input.addEventListener('blur',()=>$('dock-shell').classList.toggle('active-beam',state.busy));
input.addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.isComposing&&e.keyCode!==229){e.preventDefault();if(!screen.busy)handleSendOrStop();}});
document.addEventListener('click',e=>{
  const copy=e.target.closest('.code-copy');if(copy){copyCodeSnippet(copy);return;}
  const cmd=e.target.closest('[data-command]');
  if(cmd){
    const action=cmd.dataset.command;
    if(sheetStack.length)closeSheet();else if(drawer&&action==='login')closeOverlay();
    if(action==='feedback')input.focus();
    else if(action==='continue')nativeAction('resume',{plain:true});
    else nativeAction(action);
    return;
  }
  const route=e.composedPath();
  if(!route.includes($('dock-wrap'))&&!route.includes($('overlay-root'))&&(state.modelMenuOpen||state.telemetryOpen)){
    state.modelMenuOpen=state.telemetryOpen=false;renderDock();renderModelPopover();reportOverlay();
  }
});
document.addEventListener('keydown',e=>{if(e.key==='Escape')back();});
state.plugins=[];state.skills=[];
renderAll();
scheduleDrawerPreparation();

