// Install once with npm ci --prefix tools/optical-tests, then npm test --prefix tools/optical-tests.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { JSDOM } = require('jsdom');
const assets = path.resolve(__dirname, '../../app/src/main/assets/optical');
const source = name => fs.readFileSync(path.join(assets, name), 'utf8');

function fixture(t, { systemReducedMotion = false, query = '' } = {}) {
  const dom = new JSDOM(source('index.html'), {
    runScripts: 'dangerously', pretendToBeVisual: true, url: query ? 'https://app.example.test/' + query : 'about:blank'
  });
  t.after(() => dom.window.close());
  const w = dom.window, d = w.document, sent = [], ticks = [];
  w.matchMedia = query => ({ matches: systemReducedMotion && query === '(prefers-reduced-motion: reduce)', addEventListener() {} });
  w.setInterval = fn => ticks.push(fn);
  const animations = [];
  w.Element.prototype.animate = function (keyframes, options) {
    const anim = { target:this, duration:options.duration,
      cancel() { this.cancelled = true; }, finish(){ if(!this.cancelled)this.onfinish?.(); } };
    animations.push(anim);
    return anim;
  };
  for (const script of d.querySelectorAll('script[src]')) {
    const name = script.getAttribute('src');
    vm.runInContext(source(name), dom.getInternalVMContext(), { filename: name });
  }
  const port = { postMessage: msg => sent.push(JSON.parse(msg)) };
  w.dispatchEvent(new w.MessageEvent('message', { data: 'prism-port', ports: [port] }));
  const receive = (type, data) => port.onmessage({ data: JSON.stringify({ type, data }) });
  const run = (task, busy = task.phase === 'RUNNING') => receive('screen', { busy, status: '处理中', task });
  return { w, d, sent, ticks, animations, receive, run, el: selector => d.querySelector(selector) };
}
function assertSlideTimings(animations, ...nodes) {
  for (const node of nodes) {
    const timings = animations.filter(animation => animation.target === node).map(animation => animation.duration);
    assert.deepEqual(timings, [280], node.className);
  }
}

function spectrumFixture(t,options){
  const {w,el}=fixture(t,options), callbacks=new Map();
  let tick=0, sequence=0, bands=[], opaque=false;
  w.requestAnimationFrame=cb=>{callbacks.set(++sequence,cb);return sequence;};
  w.cancelAnimationFrame=id=>callbacks.delete(id);
  w.Image.prototype.decode=async()=>{};
  for(const [name,value] of [['naturalWidth',256],['naturalHeight',720]])
    Object.defineProperty(w.HTMLImageElement.prototype,name,{get:()=>value});
  for(const [name,value] of [['clientWidth',420],['clientHeight',840]])
    Object.defineProperty(w.HTMLElement.prototype,name,{get:()=>value});
  w.HTMLCanvasElement.prototype.getContext=function(){
    const canvas=this;
    return {
      canvas,
      clearRect(){bands=[];opaque=false;},
      fillRect(x,y,width,height){
        if(x===0 && y===0 && width>=canvas.width && height>=canvas.height && typeof this.fillStyle==='string')
          opaque ||= /^rgba\([^)]*,\s*1(?:\.0+)?\s*\)$/.test(this.fillStyle) || /^rgb\(/.test(this.fillStyle);
      },
      createRadialGradient(){return {addColorStop(){}};},
      drawImage(_image,_sx,_sy,_sw,_sh,x,_y,width){bands.push({x,width});},
    };
  };
  async function start(action){
    action();
    await new Promise(resolve=>setImmediate(resolve));
  }
  function frame(ms=16){
    tick+=ms;
    const snapshot=[...callbacks];
    for(const [id,callback] of snapshot)if(callbacks.delete(id))callback(tick);
    const overlay=el('.ws-transition'),canvas=overlay?.querySelector('canvas');
    return {overlay:!!overlay,fade:Number(overlay?.style.opacity),width:canvas?.width,opaque,
      shown:Number(el('.ws-screen')?.style.opacity||0)>=.99,bands:[...bands]};
  }
  function finish(){
    const frames=[];
    while(el('.ws-transition')&&frames.length<120)frames.push(frame());
    assert.equal(el('.ws-transition'),null,'transition did not finish');
    return frames;
  }
  return {w,el,start,frame,finish};
}

function coveredSwap(frames,show){
  const index=frames.findIndex((f,i)=>i>0 && f.overlay && f.shown===show && frames[i-1].shown!==show);
  assert.ok(index>0,'no covered page switch observed');
  for(const frame of frames.slice(index-1,index+1)){
    assert.equal(frame.bands.length,9,'all nine source rows must have been painted');
    assert.ok(frame.opaque,'feathered band edges must have an opaque backing during the switch');
    assert.ok(frame.width>0);
    assert.ok(frame.bands.every(b=>b.x<=0 && b.x+b.width>=frame.width),'a band does not cover the viewport');
  }
  assert.deepEqual(frames[index].bands,frames[index-1].bands,'hold a painted cover across the switch');
}

test('each settings sweep presents the full cover before changing pages, including after a missed frame',async t=>{
  const {w,el,start,frame,finish}=spectrumFixture(t);
  for(let visit=0;visit<2;visit++){
    await start(()=>w.goToWorkspaceSettings());
    const page=el('.ws-screen');
    assert.ok(page.inert);
    const enter=Array.from({length:5},()=>frame());
    enter.push(frame(600));
    assert.ok(enter.at(-1).overlay&&!enter.at(-1).shown,'a long frame swallowed the entry');
    enter.push(...finish());
    coveredSwap(enter,true);
    assert.equal(page.inert,false);
    await start(()=>w.back());
    coveredSwap(finish(),false);
    assert.equal(el('.ws-screen'),null);
  }
});

test('Back can reverse the spectrum on either side of the covered page switch',async t=>{
  const {w,el,start,frame,finish}=spectrumFixture(t);
  for(const afterSwap of [false,true]){
    await start(()=>w.goToWorkspaceSettings());
    const frames=Array.from({length:6},()=>frame());
    if(afterSwap){
      for(let i=0;i<32&&!frames.at(-1).shown;i++)frames.push(frame());
      assert.ok(frames.at(-1).shown);
      for(let i=0;i<5;i++)frames.push(frame());
    }else assert.equal(frames.at(-1).shown,false);
    w.back();
    const reverse=finish();
    if(afterSwap)coveredSwap([frames.at(-1),...reverse],false);
    else assert.ok(reverse.every(f=>!f.shown),'cancelled entry exposed the settings page');
    assert.equal(w.eval('workspaceSession'),null);
    assert.equal(el('.ws-screen'),null);
  }
});

test('reentering during exit reverses to the same settings page without exposing an uncovered switch',async t=>{
  const {w,el,start,frame,finish}=spectrumFixture(t);
  await start(()=>w.goToWorkspaceSettings());finish();
  const page=el('.ws-screen');
  for(const afterSwap of [false,true]){
    await start(()=>w.back());
    const frames=Array.from({length:6},()=>frame());
    if(afterSwap){
      for(let i=0;i<32&&frames.at(-1).shown;i++)frames.push(frame());
      assert.equal(frames.at(-1).shown,false);
      for(let i=0;i<5;i++)frames.push(frame());
    }else assert.ok(frames.at(-1).shown);
    w.goToWorkspaceSettings();
    const reverse=finish();
    if(afterSwap)coveredSwap([frames.at(-1),...reverse],true);
    else assert.ok(reverse.filter(f=>f.overlay).every(f=>f.shown));
    assert.equal(el('.ws-screen'),page);
    assert.equal(page.inert,false);
  }
});

test('reduced motion fades across an opaque frame in both directions without drawing spectrum bands',async t=>{
  const {w,el,start,finish}=spectrumFixture(t,{systemReducedMotion:true});
  for(const opening of [true,false]){
    await start(()=>opening?w.goToWorkspaceSettings():w.back());
    assert.equal(el('.ws-transition canvas'),null);
    const frames=finish();
    const switchIndex=frames.findIndex((f,i)=>i>0&&f.overlay&&f.shown===opening&&f.shown!==frames[i-1].shown);
    assert.ok(switchIndex>0);
    assert.equal(frames[switchIndex-1].fade,1);
    assert.equal(frames[switchIndex].fade,1);
    assert.ok(frames.length<18,'the short fade should not run for a full sweep');
  }
});

test('reentering settings reuses the inert hub after a swipe and refreshes its version',t=>{
  const {w,el,receive}=settingsFixture(t,{systemReducedMotion:true});
  w.goToWorkspaceSettings();
  const hub=el('.ws-screen-body'), layer=el('.ws-screen');
  w.eval("settleWorkspaceDrag({front:workspaceSession.layer,progress:.9},true)");
  assert.equal(layer.inert,true);
  assert.equal(el('.ws-screen'),null);
  receive('info',{versionName:'0.9'});
  w.goToWorkspaceSettings();
  assert.equal(el('.ws-screen-body'),hub);
  assert.equal(el('.ws-screen'),layer);
  assert.equal(layer.inert,false);
  assert.equal(layer.style.transform,'');
  assert.equal(el('.ws-screen .ws-hero-ver').textContent,'0.9');
});
const task = { id:'one', attempt:1, phase:'RUNNING', prompt:'任务', label:'执行中', previous:[], steps:[], reply:'', note:'' };
test('stop carries the displayed operation token and notification handoff returns to the conversation', t=>{
  const {w,receive,el,sent}=settingsFixture(t,{systemReducedMotion:true});
  receive('screen',{busy:true,operationId:'work-1',task});
  w.handleSendOrStop();
  assert.deepEqual(sent.at(-1),{id:task.id,attempt:task.attempt,operationId:'work-1',action:'stop'});
  w.goToWorkspaceSettings();
  assert.ok(el('.ws-screen'));
  receive('showConversation',null);
  assert.equal(el('.ws-screen'),null);
  assert.equal(sent.filter(message=>message.action==='overlay').at(-1)?.open,false);
});
test('settings readbacks leave a live transcript in place until its displayed agent identity changes', t=>{
  const {w,receive,run}=fixture(t);
  run({...task,agentId:'prism'});
  const render=w.renderTask;
  let calls=0;
  w.renderTask=(...args)=>{calls++;return render(...args);};
  receive('info',{permissions:[],folders:[]});
  assert.equal(calls,0);
  const profile={id:'prism',name:'学习助手',avatarTone:1,useAvatar:true,provider:'chatgpt',model:'gpt-6.2-sol'};
  receive('info',{agentProfiles:{selectedId:'prism',items:[profile]}});
  assert.equal(calls,1);
  receive('info',{agentProfiles:{selectedId:'prism',items:[{...profile}]}});
  assert.equal(calls,1);
});
function record(id, title, startedAt = Date.now()) {
  return { id, title, summary:'', phase:'COMPLETED', startedAt, progressAt:startedAt,
    usage:{ total:{ totalTokens:10, outputTokens:8, inputTokens:2 } } };
}

function settingsFixture(t, options) {
  const f=fixture(t, options), {w,receive}=f;
  // The browser layout check exercises the spectrum animation. DOM tests use its actual swap callbacks.
  w.runWorkspaceTransition=(enter,swap,done)=>{swap(enter);done(enter);};
  w.Element.prototype.scrollIntoView=function(){this.dataset.scrolled='true';};
  receive('info',{versionName:'0.6.1',versionCode:9,installedAt:1700000000000,theme:'system',chatSize:1,
    launchMode:0,permissions:[{key:'a11y',name:'屏幕操作',state:'已连接',granted:true}],
    systemAccess:[{key:'calendar',name:'日历',state:'待授权',granted:false}],optionalPerms:[],folders:[],
    catalog:{selected:{provider:'chatgpt',model:'fixture'},slots:[null,null,null],providers:{}}});
  return f;
}

function setupFixture(t, query = '', reduced = true) {
  const f = settingsFixture(t, {query, systemReducedMotion: reduced});
  const root = f.el('#onboarding');
  const button = (action, value) => root.querySelector('[data-ob="' + action + '"]' +
    (value == null ? '' : '[data-value="' + value + '"]'));
  const last = action => f.sent.findLast(m => m.action === action);
  return {...f, root, button, last};
}

test('onboarding stays out of existing sessions and can be replayed without resetting settings', t => {
  const {w, el, root, last, receive} = setupFixture(t);
  receive('info', {theme:'dark', chatSize:2});
  assert.ok(root.hidden);
  assert.equal(last('onboarding'), undefined);
  w.goToWorkspaceSettings();
  el('[data-target="ws-support"]').click();
  el('[data-setting="onboarding"]').click();
  assert.equal(root.hidden, false);
  assert.equal(root.dataset.step, 'intro');
  assert.equal(last('theme'), undefined);
  assert.equal(last('runOption'), undefined);
});

test('onboarding reduces motion, persists appearance and routes native Back through the guide', t => {
  const {el, root, button, last, receive} = setupFixture(t, '?onboarding=intro');
  assert.equal(root.dataset.step, 'intro');
  assert.equal(el('.pi-next').disabled, true);
  el('.pi-start').click();
  assert.equal(root.dataset.step, 'lit');
  assert.equal(last('onboarding').step, 'lit');
  el('.pi-next').click();
  assert.equal(last('onboarding').step, 'appearance');
  button('theme','dark').click();
  button('size',2).click();
  assert.equal(last('theme').value, 'dark');
  assert.equal(last('runOption').key, 'chat_size');
  assert.equal(last('runOption').value, 2);
  receive('info', {theme:'dark', chatSize:2});
  button('next').click();
  assert.equal(root.dataset.step, 'providers');
  receive('back');
  assert.equal(root.dataset.step, 'appearance');
  assert.equal(el('html').dataset.theme, 'dark');
  assert.equal(el('html').dataset.chatSize, 'large');
});

test('onboarding keeps the opening sequence on a state refresh and permits an early second tap', t => {
  const {el, root, receive, last} = setupFixture(t, '?onboarding=intro', false);
  const start = el('.pi-start');
  start.click();
  assert.equal(last('onboarding').step, 'lighting');
  assert.equal(el('.pi-next').disabled, true);
  receive('screen', {busy:false, signedIn:false, task:null});
  assert.equal(el('.pi-start'), start);
  start.click();
  assert.equal(root.dataset.step, 'lit');
  assert.equal(el('.pi-next').disabled, false);
  assert.equal(start.hidden, true);
});

test('onboarding advances on a left swipe without opening the home drawer', t => {
  const {w, root, last} = setupFixture(t, '?onboarding=lit');
  const swipe = (to, end) => {
    touchAt(w,root,'pointerdown',272,365);
    touchAt(w,root,'pointermove',to,365);
    touchAt(w,root.querySelector('.pi-mark'),'lostpointercapture',to,365);
    touchAt(w,root,end,to,365);
  };
  swipe(110,'pointercancel');
  assert.equal(root.dataset.step, 'lit');
  swipe(110,'pointerup');
  assert.equal(last('onboarding').step, 'appearance');
  assert.equal(w.eval('drawer'), false);
  const next=root.querySelector('[data-ob=next]');
  touchAt(w,next,'pointerdown',150,735);
  touchAt(w,next,'pointerup',150,735);
  assert.equal(last('onboarding').step, 'providers');
  root.querySelector('[data-ob=next]').dispatchEvent(new w.MouseEvent('click',{bubbles:true,detail:1}));
  assert.equal(last('onboarding').step, 'providers');
});

test('onboarding tracks each swipe through the transition and stops at both ends', t => {
  const {w, root, last} = setupFixture(t, '?onboarding=lit', false);
  const slides = [];
  w.Element.prototype.getAnimations = () => [];
  w.Element.prototype.animate = function(frames, options) {
    if (this.matches('.ob-page')) slides.push({frames, duration:options.duration});
    return {finished:Promise.resolve(), cancel(){}};
  };
  function swipe(dx, step, end=dx) {
    touchAt(w,root,'pointerdown',165,400);
    touchAt(w,root,'pointermove',165+dx,400);
    touchAt(w,root,'pointerup',165+end,400);
    assert.equal(last('onboarding').step, step);
  }
  swipe(90,'lit');
  swipe(-90,'appearance');
  assert.equal(slides.at(-2).frames[1].transform, 'translateX(-48px)');
  assert.equal(slides.at(-1).frames[0].transform, 'translateX(48px)');
  assert.equal(slides.at(-1).duration, 280);
  swipe(90,'lit');
  assert.equal(slides.at(-2).frames[1].transform, 'translateX(48px)');
  assert.equal(slides.at(-1).frames[0].transform, 'translateX(-48px)');
  swipe(-90,'appearance');
  swipe(-90,'providers');
  swipe(-90,'permissions');
  swipe(-90,'permissions');
  swipe(90,'permissions',-90);
  swipe(90,'providers');
  assert.equal(w.eval('drawer'), false);
});

test('onboarding skips unconfigured steps without initiating account or permission actions', t => {
  const {root, button, sent, last} = setupFixture(t, '?onboarding=intro');
  button('skip').click();
  assert.equal(root.dataset.step, 'appearance');
  button('skip').click();
  assert.equal(root.dataset.step, 'providers');
  button('skip').click();
  assert.equal(root.dataset.step, 'permissions');
  button('skip').click();
  assert.equal(last('onboarding').step, 'done');
  assert.ok(root.hidden);
  assert.equal(last('overlay').open, false);
  assert.deepEqual(sent.filter(m => /^(permission|optionalPerm|theme|runOption|provider.*|login|googleLogin)$/.test(m.action)), []);
});

test('onboarding remembers provider detail for external login and uses real model IDs', t => {
  const {root, button, receive, last} = setupFixture(t, '?theme=dark&onboarding=providers&provider=gemini');
  button('connect').click();
  assert.ok(last('googleLogin'));
  const current = {provider:'chatgpt', model:'gpt-6.1-terra'};
  const catalog = {selected:current, slots:[current,null,null], providers:{
    gemini:{models:['gemini-4-neon-medium','gemini-4-neon-high']}
  }};
  receive('info', {googleSignedIn:true, catalog});
  assert.equal(root.dataset.step, 'providers');
  button('fetch').click();
  const {requestId, provider} = last('providerModels');
  assert.equal(provider, 'gemini');
  assert.ok(button('fetch').disabled);
  receive('providerModelsResult', {requestId, provider, ok:true});
  assert.equal(button('fetch').disabled, false);
  assert.equal(root.querySelectorAll('[data-ob="model"]').length, 1);
  const model = button('model','gemini-4-neon');
  assert.match(model.textContent, /Gemini 4 Neon/);
  model.click();
  const choice = last('providerUse');
  assert.equal(choice.provider, 'gemini');
  assert.equal(choice.model, 'gemini-4-neon');
  assert.equal(choice.slot, 1);
  receive('back');
  for (const [provider, action] of [['chatgpt','login'],['custom','providerConfig']]) {
    button('provider',provider).click();
    assert.equal(last('onboarding').provider, provider);
    button('connect').click();
    assert.ok(last(action));
    button('back').click();
  }
  assert.equal(last('providerConfig').provider, 'custom');
});

test('onboarding keeps full model slots unchanged until the user picks a replacement', t => {
  const {el, root, button, last, receive} = setupFixture(t, '?onboarding=providers&provider=custom');
  const slots = ['one','two','three'].map(model => ({provider:'custom',model}));
  receive('info', {catalog:{selected:slots[0], slots, providers:{
    custom:{configured:true,models:['one','two','three','four']}
  }}});
  button('model','four').click();
  assert.ok(root.inert);
  assert.equal(last('providerUse'), undefined);
  receive('back');
  assert.equal(root.inert, false);
  assert.equal(root.dataset.step, 'providers');
  button('model','four').click();
  el('[data-provider-action="target-slot"][data-slot="2"]').click();
  assert.equal(last('providerUse').slot, 2);
  assert.equal(last('providerUse').model, 'four');
  assert.equal(root.inert, false);
});

test('onboarding reflects returned permission state and ignores optional access on completion', t => {
  const {root, button, last, receive} = setupFixture(t, '?onboarding=permissions');
  receive('info', {optionalPerms:[{key:'contacts',name:'读取联系人',granted:false}]});
  assert.equal(button('permission','contacts'), null);
  assert.equal(last('permission'), undefined);
  const hero=root.querySelector('.pm-hero'), calendar=button('permission','calendar');
  assert.equal(hero.querySelector('.pm-count').textContent,'1 / 2');
  assert.equal(hero.querySelectorAll('.pm-seg.on').length,1);
  assert.equal(calendar.querySelector('.pm-state').textContent,'去开启');
  button('permission','calendar').click();
  assert.equal(last('permission').key, 'calendar');
  receive('info', {systemAccess:[{key:'calendar',name:'日历',state:'已允许',granted:true}]});
  assert.equal(root.dataset.step, 'permissions');
  assert.ok(button('permission','calendar').disabled);
  assert.equal(button('permission','calendar'),calendar);
  assert.equal(root.querySelector('.pm-hero.lit'),hero);
  assert.equal(hero.querySelector('.pm-title').textContent,'光路已导通');
  assert.equal(hero.querySelectorAll('.pm-seg.on').length,2);
  receive('info',{permissions:[{key:'a11y',name:'屏幕操作',state:'等待系统连接',granted:false}]});
  assert.equal(hero.classList.contains('lit'),false);
  assert.equal(button('permission','a11y').querySelector('.pm-state').textContent,'等待系统连接');
  button('finish').click();
  assert.ok(root.hidden);
  assert.equal(last('onboarding').step, 'done');
  assert.equal(last('overlay').open, false);
});

test('onboarding commits completion before showing confetti and dismisses the celebration on Back', t => {
  const {root, button, last, receive} = setupFixture(t, '?onboarding=permissions', false);
  button('finish').click();
  assert.equal(last('onboarding').step, 'done');
  assert.equal(root.dataset.step, 'celebrating');
  assert.ok(root.querySelector('.ob-paper'));
  assert.doesNotMatch(root.querySelector('.ob-welcome').textContent,/一切已就绪/);
  receive('back');
  assert.ok(root.hidden);
  assert.equal(last('overlay').open, false);
});

test('finishing setup keeps the live homepage brand mounted while its controls land', t=>{
  const {w,d,el,root,button,sent}=setupFixture(t,'?onboarding=permissions',false);
  const brand=el('.hero-logo-wrap'), viewport=el('#viewport');
  brand.getBoundingClientRect=()=>({left:60,top:260,width:240,height:64});
  const timers=[];
  w.setTimeout=callback=>timers.push(callback);
  button('finish').click();
  const welcome=root.querySelector('.ob-shared-brand');
  assert.equal(welcome.style.getPropertyValue('--brand-y'),'260px');
  assert.equal(d.documentElement.dataset.setupFinale,'welcome');
  assert.equal(viewport.inert,true);
  timers.shift()();
  assert.equal(d.documentElement.dataset.setupFinale,'landing');
  assert.equal(root.hidden,false);
  timers.shift()();
  assert.equal(el('.hero-logo-wrap'),brand);
  assert.equal(d.documentElement.dataset.setupFinale,undefined);
  assert.equal(viewport.inert,false);
  assert.ok(root.hidden);
  assert.equal(sent.filter(m=>m.action==='onboarding'&&m.step==='done').length,1);
});

function depthButtons(panel) {
  return [...panel.querySelectorAll('.codex-scale-btn')];
}

function chooseDepth(panel, label) {
  const button = depthButtons(panel).find(node => node.textContent.trim() === label);
  assert.ok(button && !button.disabled, label + ' must be selectable');
  button.click();
}

test('a cold settings deep link uses the pending startup history snapshot', t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  const reads=()=>sent.filter(message=>message.action==='history').length;
  assert.equal(reads(),1);
  w.goToWorkspaceSettings('ws-folders');
  assert.equal(reads(),1);
  assert.equal(el('.ds-stats').getAttribute('aria-busy'),'true');
  receive('history',[record('saved','记录')]);
  assert.equal(el('.ds-stats').getAttribute('aria-busy'),'false');
  assert.equal(el('.ds-stat b').textContent,'1');
  w.back();w.back();w.goToWorkspaceSettings();
  assert.ok(el('.ws-hub'));
  assert.equal(reads(),1);
});

test('agent context editors use the selected profile, preserve composition, and wait for native validation', t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  const agent={id:'prism',name:'Prism',avatarTone:0,useAvatar:true,provider:'chatgpt',model:'fixture'};
  const context={agentId:agent.id,systemPrompt:'原文',perChatPrompt:false,enabled:true,globalShare:false,refHistory:false,
    items:[],presets:[],regexRules:[]};
  receive('info',{agentProfiles:{selectedId:agent.id,items:[agent]},agentContext:context});
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();
  el('[data-target="ws-custom-agent"]').click();el('[data-target="ws-agent-prompt"]').click();
  const text=el('#ws-sys-prompt');
  assert.equal(text.value,'原文');
  text.focus();text.value='中文';
  text.dispatchEvent(new w.InputEvent('input',{bubbles:true,isComposing:true}));
  assert.ok(!sent.some(m=>m.action==='agentContext'));
  text.setSelectionRange(1,1);
  receive('info',{agentContext:{...context,perChatPrompt:true,presets:[{id:'p',role:'user',text:'刚更新'}]}});
  assert.equal(el('#ws-sys-prompt'),text);
  assert.equal(text.value,'中文');assert.equal(text.selectionStart,1);assert.equal(el(':focus'),text);
  assert.equal(el('[data-setting="prompt-per-chat"]').getAttribute('aria-checked'),'true');
  assert.match(el('[data-setting="prompt-edit"]').textContent,/刚更新/);
  text.dispatchEvent(new w.Event('compositionend',{bubbles:true}));
  assert.equal(sent.at(-1).value,'中文');
  receive('info',{agentContext:{...context,systemPrompt:'中文'}});
  assert.equal(el('#ws-sys-prompt'),text);
  text.blur();
  el('[data-setting="prompt-add-regex"]').click();
  el('#ac-pattern').value='(unbalanced';el('#ac-text').value='示例';
  el('.sheet-box [data-save]').click();
  const req=sent.at(-1);
  assert.equal(req.key,'regexRules');assert.equal(req.agentId,'prism');
  receive('agentContextResult',{requestId:req.requestId,error:'无效表达式'});
  assert.equal(el('#ac-pattern').value,'(unbalanced');
  assert.equal(el('.ws-editor-foot [role="status"]').textContent,'无效表达式');
  w.closeSheet();w.back();el('[data-target="ws-agent-memory"]').click();
  assert.match(el('.ws-mem-count').textContent,/0 条/);
  el('[data-setting="mem-add"]').click();
  const memorySheet=el('#ac-title').closest('.sheet-box');
  memorySheet.querySelector('#ac-title').value='标题';memorySheet.querySelector('#ac-text').value='内容';
  memorySheet.querySelector('[data-save]').click();
  assert.deepEqual([sent.at(-1).key,sent.at(-1).shared,sent.at(-1).summary],['items',false,'内容']);
});

test('update settings use device state and wait for the native release check', t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  w.goToWorkspaceSettings();el('[data-target="ws-update"]').click();
  const check=()=>el('[data-setting="upd-check"]');
  assert.equal(check().disabled,true);
  const updates={autoCheck:true,channel:'stable',checking:false,lastChecked:0,status:'未配置更新源'};
  receive('info',{updates,versionName:'1.3',versionCode:42,buildAbi:'arm64-v8a',
    linuxKernel:'test-kernel',codexVersion:'test-codex',antigravityVersion:'test-agy'});
  assert.match(check().textContent,/尚未检查/);
  assert.match(check().textContent,/未配置更新源/);
  assert.match(el('.ws-upd-device-card').textContent,/42 \(arm64-v8a\)/);
  el('[data-setting="upd-auto"]').click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).value],['updateAuto',false]);
  el('[data-setting="upd-channel-toggle"]').click();
  el('[data-setting="upd-channel"][data-value="beta"]').click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).value],['updateChannel','beta']);
  check().click();assert.equal(sent.at(-1).action,'updateCheck');
  assert.doesNotMatch(check().textContent,/已是最新/);
  receive('info',{updates:{...updates,checking:true}});
  assert.equal(check().disabled,true);
  assert.match(check().textContent,/检查中/);
  receive('info',{updates:{...updates,autoCheck:false,channel:'beta',lastChecked:1700000000000,status:'更新源拒绝访问'}});
  assert.equal(check().disabled,false);
  assert.match(check().textContent,/更新源拒绝访问/);
  assert.doesNotMatch(check().textContent,/尚未检查/);
  assert.equal(el('[data-setting="upd-auto"]').getAttribute('aria-checked'),'false');
  assert.match(el('[data-setting="upd-channel-toggle"]').textContent,/Beta/);
});

test('settings hub opens all six functional menus and preserves the provider path on Back', t=>{
  const {w,el,d}=settingsFixture(t);
  w.goToWorkspaceSettings();
  assert.equal(el('.ws-hero-ver').textContent,'0.6.1');
  assert.deepEqual([...d.querySelectorAll('.ws-hub > .hub-row')].map(row=>row.dataset.target),['ws-update','ws-support']);
  assert.equal(d.querySelectorAll('.hub-split > .hub-tile[data-target]').length,4);
  const entries=[...d.querySelectorAll('.ws-hub [data-target]')].map(b=>[b.dataset.target,b.textContent.trim()]);
  assert.deepEqual(entries.map(e=>e[1]),['更新设置','模型与服务','个性化','权限管理','数据管理','支持']);
  for(const [target,title] of entries){
    el('[data-target="'+target+'"]').click();
    assert.equal(el('#ws-screen-title').textContent,title);
    assert.ok(el('.ws-screen-body button[data-setting]'));
    if(target==='ws-models'){
      el('.ws-screen-body [data-setting="providers"]').click();
      el('.ws-screen-body [data-provider-action="detail"][data-provider="claude"]').click();
      w.back();assert.equal(el('#ws-screen-title').textContent,'模型提供商');
      w.back();assert.equal(el('#ws-screen-title').textContent,title);
    }
    w.back();assert.equal(el('#ws-screen-title').textContent,'全部设置');
  }
});

test('data and support retain disclosures, focused controls and pages across native snapshots and back drags',t=>{
  const {w,d,el,sent,receive,animations}=settingsFixture(t);
  w.goToWorkspaceSettings();el('[data-target="ws-support"]').click();
  const support=el('.ws-screen-body'),question=support.querySelector('[data-setting="filesHelp"]');
  const answer=support.querySelector('#ds-answer-filesHelp'),runtime=support.querySelector('.ds-runtime');
  question.click();assert.equal(answer.hidden,false);assert.equal(question.getAttribute('aria-expanded'),'true');
  receive('screen',{runtimePhase:'PREPARING',busy:false});
  assert.equal(support.querySelector('.ds-runtime'),runtime);assert.equal(runtime.querySelector('[role="status"]').textContent,'准备中');
  assert.ok(runtime.querySelector('[data-setting="prepare"]').disabled);assert.equal(d.activeElement,question);
  question.click();assert.ok(answer.hidden&&answer.hasAttribute('inert'));question.click();
  answer.querySelector('[data-target="ws-data"]').click();
  const data=el('.ws-screen-body'),folder={id:'first',label:'资料',uri:'content://tree/first',write:true};
  receive('info',{folders:[folder,{...folder,id:'second'}]});
  const row=data.querySelector('[data-folder-key="first"]'),details=row.querySelector('details');
  const remove=row.querySelector('[data-setting="removeAsk"]'),confirm=row.querySelector('.ds-reveal');
  details.open=true;remove.click();assert.equal(confirm.hidden,false);
  remove.click();assert.equal(remove.getAttribute('aria-expanded'),'false');assert.ok(confirm.hidden);
  remove.click();
  const cancel=confirm.querySelector('[data-setting="removeCancel"]');cancel.focus();
  receive('history',[record('done','已完成')]);
  receive('info',{folders:[{...folder,write:false},{...folder,id:'second'}]});
  assert.equal(row.querySelector('.ds-perm').textContent,'只读');assert.ok(details.open);
  assert.equal(d.activeElement,cancel);assert.equal(data.querySelector('.ds-stat b').textContent,'1');
  cancel.click();assert.ok(confirm.hidden);assert.equal(d.activeElement,remove);
  remove.click();confirm.querySelector('[data-setting="removeYes"]').click();
  assert.equal(sent.at(-1).folderId,'first');assert.ok(sent.at(-1).confirmed);assert.ok(row.isConnected);
  receive('info',{folders:[{...folder,id:'second'}]});
  assert.equal(row.isConnected,false);assert.equal(d.activeElement,data.querySelector('[data-setting="addFolder"]'));
  const finish=()=>animations.forEach(a=>a.finish());
  finish();data.setPointerCapture=()=>{};Object.defineProperty(data,'clientWidth',{value:390});
  for(const end of ['pointercancel','pointerup']){
    touchAt(w,data,'pointerdown',20,250);touchAt(w,data,'pointermove',105,250);
    assert.ok(support.isConnected);assert.equal(question.isConnected,true);assert.equal(answer.hidden,false);
    touchAt(w,data,end,105,250);finish();
    assert.equal(el('.ws-screen-body'),end==='pointerup'?support:data);
  }
  assert.equal(support.querySelector('[data-setting="filesHelp"]'),question);assert.equal(answer.hidden,false);
});

test('workspace selections use native readback, shortcuts target exact sections, and diagnostic copy waits for a receipt', t=>{
  const {w,el,sent,receive,d}=settingsFixture(t);
  w.goToWorkspaceSettings('ws-system');
  assert.equal(el('#ws-system').dataset.scrolled,'true');
  el('[data-setting="perm"][data-key="calendar"]').click();
  assert.equal(sent.at(-1).key,'calendar');
  w.back();el('[data-target="ws-personalize"]').click();
  el('[data-setting="pers-size"][data-value="2"]').click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).key,sent.at(-1).value],['runOption','chat_size',2]);
  receive('info',{chatSize:2,launchMode:1});
  assert.equal(d.documentElement.dataset.chatSize,'large');
  assert.equal(el('[data-setting="pers-size"][aria-pressed="true"]').dataset.value,'2');
  assert.equal(el('[data-setting="pers-launch"][aria-pressed="true"]').dataset.value,'1');
  el('[data-setting="pers-motion"]').click();assert.equal(sent.at(-1).action,'reduceMotion');
  el('[data-setting="pers-theme"][data-value="dark"]').click();assert.equal(sent.at(-1).action,'theme');
  w.back();el('[data-target="ws-support"]').click();
  el('[data-setting="diagnostics"]').click();const req=sent.at(-1);
  assert.match(req.value,/Prism/);receive('copyResult',{requestId:req.requestId,ok:true});
  assert.match(el('#toast').textContent,/已复制诊断摘要/);
  w.back();w.back();w.goToWorkspaceSettings('ws-folders');
  assert.equal(el('#ws-screen-title').textContent,'数据管理');
  assert.equal(el('#ws-folders').dataset.scrolled,'true');
  el('[data-setting="history"]').click();
  assert.equal(el('#ws-screen-title').textContent,'管理任务记录');
  w.back();
  assert.equal(el('#ws-screen-title').textContent,'数据管理');
});

test('task island controls follow native permission and preference without sending a task', t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  w.goToWorkspaceSettings();
  el('[data-target="ws-personalize"]').click();
  const button=key=>el('[data-setting="'+key+'"]');
  receive('info',{taskIsland:true,islandAllowed:false});
  assert.equal(el('[data-setting="pers-launch"][data-value="1"]').textContent,'系统画中画');
  assert.equal(button('task_island').getAttribute('aria-checked'),'true');
  button('previewIsland').click();
  assert.equal(sent.at(-1).action,'previewIsland');
  button('islandPermission').click();
  assert.equal(sent.at(-1).action,'islandPermission');
  receive('info',{islandAllowed:true});
  assert.equal(button('islandPermission'),null);
  const mode=el('[data-setting="pers-launch"][data-value="1"]');
  assert.equal(mode.textContent,'顶部任务岛');
  mode.click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).key,sent.at(-1).value],['runOption','launch_mode',1]);
  button('task_island').click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).key,sent.at(-1).value],['runOption','task_island',false]);
  assert.equal(button('task_island').getAttribute('aria-checked'),'true');
  receive('info',{taskIsland:false});
  assert.equal(el('[data-setting="pers-launch"][data-value="1"]').textContent,'系统画中画');
  assert.equal(button('task_island').getAttribute('aria-checked'),'false');
  button('previewIsland').click();
  assert.equal(sent.at(-1).action,'previewIsland');
});

test('data management keeps search and archive actions in its own page and exports all saved chats',t=>{
  const {w,el,receive,sent}=settingsFixture(t);
  w.openDrawer('history');
  const drawerSearch=el('#drawer-search-input');
  drawerSearch.value='另一项';drawerSearch.dispatchEvent(new w.Event('input'));
  w.goToWorkspaceSettings('ws-folders');
  const parent=el('.ws-screen-body'),exportButton=parent.querySelector('[data-setting=exportChats]');
  assert.ok(exportButton.disabled);
  const row=record('test-1','工作文档');
  receive('history',[row]);
  exportButton.click();assert.equal(sent.at(-1).action,'exportChats');
  el('[data-setting=history]').click();
  const search=el('#ws-history-search'),list=el('#ws-history-results');
  assert.equal(search.value,'');
  search.value='文档';search.dispatchEvent(new w.Event('input'));
  list.querySelector('.history-act-link').click();
  assert.equal(sent.at(-1).action,'archive');
  receive('history',[{...row,archived:true},record('test-2','其他')]);
  assert.equal(el('#ws-history-search'),search);
  assert.equal(list.querySelectorAll('.history-card').length,1);
  list.querySelector('.history-card').click();
  assert.ok(el('[data-open-chat]'));
  el('[data-unarchive]').click();
  assert.equal(sent.at(-1).action,'unarchive');
  assert.equal(el('#ws-screen-title').textContent,'管理任务记录');
  assert.equal(drawerSearch.value,'另一项');
  w.back();
  assert.equal(el('.ws-screen-body'),parent);
});

test('custom agent controls use native identities and folder grants, and a conversation retains its own identity', t=>{
  const {w,d,el,sent,receive,run}=settingsFixture(t);
  const a={id:'prism',name:'Prism',provider:'chatgpt',model:'main',useAvatar:true,avatarTone:0};
  const b={id:'agent-2',name:'工作助手',provider:'custom',model:'work-model',useAvatar:true,avatarTone:1};
  const other={id:'other',label:'其他',write:true};
  receive('info',{agentProfiles:{selectedId:b.id,items:[a,b]},folders:[{id:'global',label:'公共',write:true}],
    agentFolders:{[a.id]:[other],[b.id]:[{id:'approved',label:'课程',write:true}]}});
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();el('[data-target="ws-custom-agent"]').click();
  assert.equal(el('.ws-agent-model-name').textContent,'work-model');
  assert.deepEqual([...d.querySelectorAll('.ws-ws-chip')].map(n=>n.textContent),['课程×']);
  el('[data-setting="agent-add-folder"]').click();assert.equal(sent.at(-1).profileId,b.id);
  el('[data-setting="agent-remove-folder"]').click();assert.equal(sent.at(-1).folderId,'approved');
  const editor=el('#ws-agent-name-input');editor.focus();editor.value='yan';
  editor.dispatchEvent(new w.InputEvent('input',{bubbles:true,isComposing:true}));
  receive('info',{agentProfiles:{selectedId:b.id,items:[a,{...b,model:'更新模型'}]},agentFolders:{[b.id]:[other]}});
  assert.equal(el('#ws-agent-name-input'),editor);assert.equal(d.activeElement,editor);
  assert.equal(editor.value,'yan');assert.equal(el('#ws-agent-live-name').textContent,'yan');
  assert.equal(el('.ws-agent-model-name').textContent,'更新模型');assert.equal(el('.ws-ws-chip').textContent,'其他×');
  assert.ok(!sent.some(m=>m.action==='agentProfile'&&m.op==='name'));
  editor.value='研究助手';editor.dispatchEvent(new w.CompositionEvent('compositionend',{bubbles:true}));
  editor.dispatchEvent(new w.Event('input',{bubbles:true}));
  assert.equal(sent.filter(m=>m.action==='agentProfile'&&m.op==='name').length,1);
  const edit=sent.at(-1);assert.deepEqual([edit.action,edit.profileId,edit.op,edit.value],['agentProfile',b.id,'name','研究助手']);
  receive('info',{agentProfiles:{selectedId:b.id,items:[a,{...b,name:edit.value}]}});
  assert.equal(el('#ws-agent-name-input'),editor);assert.equal(editor.value,'研究助手');
  editor.blur();el('[data-setting="agent-select"][data-value="0"]').click();assert.equal(sent.at(-1).profileId,'prism');
  receive('info',{agentProfiles:{selectedId:a.id,items:[a,{...b,name:edit.value}]}});
  run({...task,phase:'COMPLETED',agentId:b.id,provider:'custom',model:b.model},false);
  assert.match(el('.sig-model-name').textContent,/研究助手.*work-model/);
  assert.ok(el('.prism-live-slot .ws-agent-avatar.tone-azure'));
  receive('info',{agentProfiles:{selectedId:a.id,items:[a,{...b,useAvatar:false}]}});
  assert.equal(el('.prism-live-slot').hidden,true);assert.equal(el('.sig-model-name').textContent,b.model);
});

test('custom extension actions keep native IDs, open directly and render skill instructions', t=>{
  const {w,el,receive,sent}=settingsFixture(t);
  const skill={name:'research-notes',description:'整理资料',enabled:true,builtIn:false};
  receive('info',{extensionsReady:true,reduceMotion:true,skillItems:[skill],
    pluginItems:[{id:'mcp-id',name:'资料库',url:'https://example.test/mcp',enabled:false}]});
  const last=()=>sent.findLast(m=>m.action==='extension');
  w.openControlSubView('plugins');
  el('[data-ext=editPlugin]').click();
  const form=el('.ext-form');
  assert.equal(form.elements.namedItem('url').value,'https://example.test/mcp');
  form.elements.namedItem('enabled').click();
  form.querySelector('button[type=submit]').click();
  assert.deepEqual([last().op,last().pluginId,last().enabled],['savePlugin','mcp-id',true]);
  receive('extensionResult',{requestId:last().requestId,ok:true});
  w.openControlSubView('skills');
  el('[data-ext=importSkill]').click();
  assert.equal(last().op,'importSkill');
  el('[data-ext=addSkill]').click();
  assert.ok(el('.ext-form textarea[name=body]'));
  w.closeSheet();
  el('[data-ext=skillDetail]').click();
  receive('extensionResult',{requestId:last().requestId,ok:true,result:{...skill,body:'核对**来源**。'}});
  assert.equal(el('.ext-reader strong').textContent,'来源');
  el('.ext-detail [data-ext=insertSkill]').click();
  assert.deepEqual([last().op,last().name],['insertSkill',skill.name]);
});

test('workspace model pickers select live provider IDs, preserve search, and wait for native dock readback', t=>{
  const {w,el,sent,receive}=settingsFixture(t), current={provider:'chatgpt',model:'same'};
  const other={provider:'custom',model:'same'}, catalog={selected:current,slots:[current,other,null],
    providers:{chatgpt:{models:['same']},custom:{models:['same','different']},gemini:{models:['g']}}};
  receive('info',{catalog,toolFamilies:[],tools:8,extensionsReady:true,pluginItems:[],skills:2});
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();
  assert.equal(el('.ws-mh-name').textContent,'Same');
  assert.equal(el('[data-setting="plugins"] .ws-count').textContent,'8 项已安装');
  assert.equal(el('[data-setting="skills"] .ws-count').textContent,'2 项已启用');
  el('[data-target="ws-default-model"]').click();
  assert.equal(el('.pv-kicker').textContent,'默认用于新对话的模型');
  assert.equal(el('.pv-chip.is-current').dataset.slot,'0');
  assert.ok(el('.pv-chip.is-empty').disabled);
  assert.equal(el('[data-setting="ws-open-default-picker"]'),null);
  el('[data-setting="ws-pick-default"][data-slot="1"]').click();
  assert.ok(sent.some(m=>m.action==='providerSelect'&&m.provider==='custom'&&m.model==='same'));
  assert.equal(el('.ws-modal-host'),null);
  assert.equal(el('.pv-chip.is-current').dataset.slot,'0');
  receive('info',{catalog:{...catalog,selected:other}});
  assert.equal(el('.pv-chip.is-current').dataset.slot,'1');
  w.back();
  assert.ok(el('.ws-model-hero').classList.contains('tone-custom'));
  el('[data-setting="ws-open-slot-picker"][data-slot="2"]').click();
  assert.equal(el('.ws-picker-item[data-provider="custom"][data-model="same"]').disabled,true);
  const search=el('#ws-picker-search');
  search.focus();search.value='dif';search.dispatchEvent(new w.Event('input',{bubbles:true}));
  assert.equal(el('#ws-picker-search'),search);
  assert.equal(el('.ws-picker-item').dataset.model,'different');
  receive('info',{catalog:{...catalog,providers:{...catalog.providers,custom:{models:['different-v2']}}}});
  assert.equal(el('#ws-picker-search'),search);
  assert.equal(el('.ws-picker-item').dataset.model,'different-v2');
  el('.ws-picker-item').click();
  assert.ok(sent.some(m=>m.action==='providerSlot'&&m.slot===2&&m.provider==='custom'&&m.model==='different-v2'));
  assert.equal(el('[data-setting="ws-open-slot-picker"][data-slot="2"] .ws-slot-empty').textContent,'空');
  el('[data-setting="ws-open-slot-picker"][data-slot="1"]').click();
  el('[data-setting="ws-clear-slot"]').click();
  assert.ok(sent.some(m=>m.action==='providerSlot'&&m.slot===1&&m.model===''));
  receive('info',{catalog:{...catalog,slots:[current,null,null]}});
  el('[data-setting="ws-open-slot-picker"][data-slot="0"]').click();
  assert.equal(el('[data-setting="ws-clear-slot"]').disabled,true);
  el('.ws-modal-head [data-setting="ws-picker-close"]').click();
  assert.equal(el('.ws-modal-host:not(.leaving)'),null);
});

test('official model names are consistent on catalog cards, search, slot labels and native selection',t=>{
  const {w,d,el,sent,receive}=settingsFixture(t);
  const terra={provider:'chatgpt',model:'gpt-6.1-terra'};
  const neon={provider:'gemini',model:'gemini-4-neon'};
  const variants={medium:'gemini-4-neon-medium',high:'gemini-4-neon-high'};
  receive('info',{catalog:{selected:terra,slots:[terra,null,null],providers:{
    chatgpt:{models:[terra.model,'gpt-6.2-sol']},
    gemini:{models:[neon.model],variants:{[neon.model]:variants}},
    custom:{models:[terra.model]},
  }},googleSignedIn:true});
  assert.equal(el('#dock-model-label').textContent,'GPT 6.1 Terra');
  w.goToWorkspaceSettings('ws-models');el('[data-target="ws-default-model"]').click();
  assert.equal(el('.pv-hero-name').textContent,'GPT 6.1 Terra');
  assert.equal(el('.pv-chip-name').textContent,'GPT 6.1 Terra');
  assert.match(el('.pv-chip').getAttribute('aria-label'),/GPT 6\.1 Terra/);
  w.back();w.back();w.back();
  w.openControlSubView('providers');
  assert.equal(el('#drawer-subpage .pv-hero'),null);
  w.openProviderDetail('chatgpt');
  const search=el('#provider-search');
  for(const query of ['GPT 6.1 Terra','gpt-6.1-terra']){
    search.value=query;search.dispatchEvent(new w.Event('input',{bubbles:true}));
    assert.deepEqual([...d.querySelectorAll('#provider-model-list .pd-model-name')].map(node=>node.textContent),['GPT 6.1 Terra']);
    assert.equal(el('#provider-model-list .pd-model').dataset.model,terra.model);
  }
  w.back();w.openProviderDetail('gemini');
  assert.equal(el('.pd-model-name').textContent,'Gemini 4 Neon');
  assert.equal(el('.pd-model-name').title,'Gemini 4 Neon');
  el('.pd-model-name').click();
  const action=sent.findLast(m=>m.action==='providerUse');
  assert.deepEqual([action.provider,action.model],[neon.provider,neon.model]);
  w.back();w.openProviderDetail('custom');
  assert.equal(el('.pd-model-name').textContent,terra.model);
});

test('workspace slot picker groups legacy Google variant IDs and keeps the chosen effort separate',t=>{
  const {w,d,el,sent,receive}=settingsFixture(t);
  const family='gemini-4-hydrogen', model={provider:'gemini',model:family};
  const catalog={selected:model,slots:[model,null,null],providers:{gemini:{
    models:[family+'-medium',family+'-high','gemini-4-neon-high'],
  }}};
  receive('info',{catalog,effort:'medium',effortExplicit:true,googleSignedIn:true});
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();
  assert.equal(el('.ws-mh-name').textContent,'Gemini 4 Hydrogen');
  el('[data-setting="ws-open-slot-picker"][data-slot="1"]').click();
  const rows=[...d.querySelectorAll('.ws-picker-item[data-provider="gemini"]')];
  assert.deepEqual(rows.map(b=>b.textContent.trim()),['Gemini 4 Hydrogen','Gemini 4 Neon']);
  assert.ok(rows[0].disabled);
  const search=el('#ws-picker-search');
  search.value='Gemini 4 Neon';search.dispatchEvent(new w.Event('input',{bubbles:true}));
  el('.ws-picker-item').click();
  const slot=sent.findLast(m=>m.action==='providerSlot');
  assert.deepEqual([slot.provider,slot.model,slot.slot],['gemini','gemini-4-neon',1]);
  const neon={provider:'gemini',model:'gemini-4-neon'};
  const slots=[model,neon,null];
  receive('info',{catalog:{...catalog,slots}});
  w.back();w.back();
  el('#dock-model-btn').click();
  const neonChoice=[...d.querySelectorAll('.model-opt')].find(b=>b.textContent.includes('Gemini 4 Neon'));
  neonChoice.click();
  const selected=sent.findLast(m=>m.action==='providerSelect');
  assert.deepEqual([selected.provider,selected.model],['gemini','gemini-4-neon']);
  receive('info',{catalog:{...catalog,slots,selected:neon}});
  el('#dock-model-btn').click();
  const depthPanel=el('#depth-panel');
  assert.deepEqual(depthButtons(depthPanel).map(b=>b.textContent.trim()),['High']);
  chooseDepth(depthPanel,'High');
  assert.equal(sent.findLast(m=>m.action==='effort').value,'high');
  assert.equal(el('#dock-model-label').textContent,'Gemini 4 Neon');
});

test('provider picker confirms a slot before replacing one', t=>{
  const {w,el,sent,receive}=settingsFixture(t), current={provider:'chatgpt',model:'same'};
  receive('info',{catalog:{selected:current,slots:[current,{provider:'custom',model:'same'},{provider:'gemini',model:'g'}],
    providers:{chatgpt:{models:['same']},custom:{models:['same','different']},gemini:{models:['g']}}}});
  const picker=()=>el('.sheet-backdrop:not([inert]):not(.leaving) .provider-picker');
  w.openModelPicker();
  picker().querySelector('[data-model="different"]').click();
  assert.equal(picker().dataset.action,'providerUse');
  assert.ok(!sent.some(m=>m.action==='providerUse'));
  picker().querySelector('[data-slot="1"]').click();
  assert.ok(sent.some(m=>m.action==='providerUse'&&m.slot===1&&m.model==='different'));
});

test('only required grants light the branded permission card, even before optional grants load',t=>{
  const {w,el,receive,sent}=settingsFixture(t);
  const grant=(key,granted=true)=>({key,name:key,granted,state:granted?'已允许':'待授权'});
  const permissions=['a11y','notif','system','folder'].map(key=>grant(key));
  const systemAccess=['calendar','alarm','volume','writeSettings'].map(key=>grant(key));
  receive('info',{permissions,systemAccess,optionalPerms:null});
  w.goToWorkspaceSettings('ws-permissions');
  assert.equal(el('.pm-prism use').getAttribute('href'),'#brand-prism-mark');
  assert.ok(el('.pm-hero.lit'));
  assert.equal(el('.pm-count').textContent,'6 / 6');
  receive('info',{optionalPerms:[grant('location',false)]});
  const hero=el('.pm-hero.lit'), location=el('.pm-row[data-key="location"]');
  assert.equal(hero.querySelectorAll('.pm-seg').length,6);
  location.click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).key],['optionalPerm','location']);
  receive('info',{optionalPerms:[grant('location')]});
  assert.equal(el('.pm-hero.lit'),hero);
  assert.equal(location.querySelector('.pm-state').textContent,'已允许');
  receive('info',{systemAccess:[grant('calendar',false),...systemAccess.slice(1)]});
  assert.ok(!hero.classList.contains('lit'));
  assert.equal(el('.pm-count').textContent,'5 / 6');
  receive('info',{systemAccess,optionalPerms:[grant('location',false)]});
  assert.equal(el('.pm-hero.lit'),hero);
  assert.equal(el('.pm-title').textContent,'光路已导通');
});

test('permission readbacks retain the focused control, spectrum and background switches', t=>{
  const {w,el,d,receive,sent}=settingsFixture(t);
  w.goToWorkspaceSettings('ws-system');
  const row=el('.pm-row[data-key="calendar"]'), spectrum=el('.pm-band'), fold=el('[data-setting="fold_recents"]');
  const panel=el('.ws-screen-body');panel.scrollTop=95;
  row.focus();row.click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).key],['optionalPerm','calendar']);
  assert.equal(row.querySelector('.pm-state').textContent,'待授权');
  receive('info',{systemAccess:[{key:'calendar',name:'日历',state:'已允许',granted:true}],foldRecents:true,
    batteryStatus:'Android 后台限制未开启 · 未获电池优化豁免'});
  assert.equal(row,el('.pm-row[data-key="calendar"]'));assert.equal(d.activeElement,row);
  assert.equal(spectrum,el('.pm-band'));assert.equal(panel.scrollTop,95);
  assert.equal(row.querySelector('.pm-state').textContent,'已允许');
  assert.ok(el('.pm-hero.lit'));assert.equal(el('.pm-count').textContent,'2 / 2');
  assert.equal(fold,el('[data-setting="fold_recents"]'));assert.equal(fold.getAttribute('aria-checked'),'true');
  assert.match(el('.pm-detail').textContent,/未获电池优化豁免/);
});

test('typing in the composer retains the send and quota icons and attachment controls', t=>{
  const {w,el,receive}=fixture(t);
  receive('screen',{signedIn:true,windows:[{mins:10080,pct:31}],task:null});
  receive('files',{pending:[{name:'附件'}],items:[]});
  const icon=el('#send-icon path'),quota=el('#dock-quota-ring svg'),attachment=el('#dock-chips button');
  assert.ok(icon&&quota&&attachment);
  const input=el('#prompt-input');input.value='新消息';input.dispatchEvent(new w.Event('input',{bubbles:true}));
  assert.equal(icon,el('#send-icon path'));assert.equal(quota,el('#dock-quota-ring svg'));
  assert.equal(attachment,el('#dock-chips button'));assert.equal(el('#send-btn').disabled,false);
});

test('home drawer survives touch capture transfer and cancels when its own capture is lost', t => {
  for (const finish of ['pointerup', 'lostpointercapture']) {
    const { w, el, sent, animations } = fixture(t);
    const phone = el('#phone'), start = el('#viewport');
    Object.defineProperty(phone, 'clientWidth', { value: 390 });
    phone.setPointerCapture = id => assert.equal(id, 7);
    function touch(target, type, x) {
      const e = new w.MouseEvent(type, { bubbles:true, clientX:x, clientY:240 });
      Object.assign(e, { pointerId:7, pointerType:'touch', isPrimary:true });
      target.dispatchEvent(e);
    }
    touch(start, 'pointerdown', 48);
    touch(start, 'pointermove', 75);
    const layer = el('.sheet-backdrop.left[data-reveal="tracking"]');
    assert.ok(layer);
    // A touch implicitly captured by the child is transferred to #phone on the next move.
    touch(start, 'lostpointercapture', 100);
    touch(phone, 'gotpointercapture', 100);
    touch(phone, 'pointermove', 180);
    assert.equal(layer.dataset.reveal,'tracking','drag is still live');
    const panel=layer.firstElementChild, scrim=layer.lastElementChild;
    assert.ok(!animations.some(animation => animation.target===panel||animation.target===scrim));
    const historyRequests = sent.filter(m => m.action === 'history').length;
    touch(phone, finish, 200);
    assertSlideTimings(animations,panel,scrim);
    assert.equal(layer.firstElementChild.inert, finish !== 'pointerup');
    assert.equal(layer.inert,false,'backdrop blocks the page until settlement');
    assert.equal(sent.filter(m => m.action === 'history').length, historyRequests + Number(finish === 'pointerup'));
  }
});

test('drawer navigation retains its frame and advances one panel at each provider level', t => {
  const { w, el } = fixture(t);
  w.openDrawer('history');
  const box=el('.sheet-box'), tabs=el('.sheet-tabs'), input=el('.drawer-search'), pages=el('.drawer-pages');
  input.value='作业';
  for(const [go,offset] of [
    [()=>w.openDrawer('control'),'-100%'],[()=>w.openControlSubView('providers'),'-200%'],
    [()=>w.openProviderDetail('deepseek'),'-300%'],[()=>w.back(),'-200%'],[()=>w.back(),'-100%'],
    [()=>w.openDrawer('history'),'0%']]){
    go();
    assert.equal(el('.sheet-box'),box);
    assert.equal(el('.sheet-tabs'),tabs);
    assert.equal(pages.style.getPropertyValue('--drawer-offset'),offset);
    assert.equal(pages.querySelectorAll(':scope > section:not([inert])').length,1);
  }
  assert.equal(el('.drawer-search'),input);assert.equal(input.value,'作业');
});

test('a touch selects the tab during reveal and dismisses from the scrim without a generated click', t=>{
  const {w,el,sent,animations}=fixture(t);
  w.openDrawer('history');
  const layer=el('.sheet-backdrop.left'),box=layer.firstElementChild,tab=el('#tab-control');
  const opening=animations.at(-1);
  assertSlideTimings(animations,box,layer.lastElementChild);
  touchAt(w,tab,'pointerdown',165,76);touchAt(w,layer,'pointerup',165,76);
  assert.equal(tab.getAttribute('aria-selected'),'true');assert.equal(layer.dataset.reveal,'opening');
  assert.equal(animations.at(-1),opening);
  const motions=sent.filter(m=>m.action==='motion').length;
  tab.dispatchEvent(new w.MouseEvent('click',{bubbles:true,detail:1}));
  assert.equal(sent.filter(m=>m.action==='motion').length,motions,'compatibility click does not activate twice');
  opening.finish();
  const beforeClose=animations.length;
  touchAt(w,layer,'pointerdown',380,160);touchAt(w,layer,'pointerup',380,160);
  assertSlideTimings(animations.slice(beforeClose),box,layer.lastElementChild);
  assert.equal(layer.dataset.reveal,'closing');assert.equal(box.inert,true);
  assert.equal(layer.inert,false);assert.equal(el('#viewport').inert,true);
  const stale=animations.at(-1).onfinish;
  w.openDrawer('history');stale();
  assert.ok(layer.isConnected);assert.equal(box.inert,false);assert.equal(el('#tab-history').getAttribute('aria-selected'),'true');
  touchAt(w,layer,'pointerdown',380,160);touchAt(w,layer,'pointermove',380,180);touchAt(w,layer,'pointerup',380,160);
  assert.notEqual(layer.dataset.reveal,'closing','a pan does not trigger the scrim');
});

test('tab drag reveals the populated neighbour, tracks the finger, and cancels without changing tabs', t=>{
  const {w,el,receive}=fixture(t);
  w.openDrawer('history');
  const pages=el('.drawer-pages'),tabs=el('.sheet-tabs .seg-row');
  Object.defineProperty(pages,'clientWidth',{value:320});
  pages.setPointerCapture=()=>{};
  function touch(type,x,target=pages,y=280){
    const e=new w.MouseEvent(type,{bubbles:true,clientX:x,clientY:y});
    Object.assign(e,{pointerId:4,pointerType:'touch',isPrimary:true});target.dispatchEvent(e);
  }
  assert.ok(el('#drawer-control .all-settings-btn'));
  touch('pointerdown',240);touch('pointermove',160);
  assert.equal(pages.style.transform,'translate3d(-80px,0,0)');
  assert.equal(tabs.style.getPropertyValue('--tab-index'),'0.25');
  touch('pointercancel',160);
  assert.equal(pages.dataset.depth,'0');assert.equal(pages.style.transform,'');
  touch('pointerdown',240);touch('pointermove',120);touch('pointerup',120);
  assert.equal(pages.dataset.depth,'1');
  receive('history',[record('next','收到的新记录')]);
  assert.match(el('#drawer-history').textContent,/收到的新记录/);
  touch('pointerdown',70);touch('pointermove',180);
  assert.equal(pages.style.transform,'translate3d(-210px,0,0)');
  const fraction=tabs.style.getPropertyValue('--tab-index');
  receive('info',{foldRecents:true});
  assert.equal(tabs.style.getPropertyValue('--tab-index'),fraction);
  touch('lostpointercapture',180);
  assert.equal(pages.style.transform,'');assert.equal(pages.dataset.depth,'1');
  touch('pointerdown',60);touch('pointermove',64,pages,332);touch('pointerup',100,pages,360);
  assert.equal(pages.dataset.depth,'1');
});

function touchAt(w, target, type, x, y){
  const event=new w.MouseEvent(type,{bubbles:true,clientX:x,clientY:y});
  Object.assign(event,{pointerId:8,pointerType:'touch',isPrimary:true});
  target.dispatchEvent(event);
}

test('settings submenu slides both pages for 280 ms on entry and Back', t=>{
  const {w,el,animations}=settingsFixture(t);
  w.goToWorkspaceSettings();
  const hub=el('.ws-screen-body'), beforeOpen=animations.length;
  el('[data-target="ws-models"]').click();
  const models=el('.ws-screen-body');
  assert.equal(models.dataset.sub,'ws-models');
  assertSlideTimings(animations.slice(beforeOpen),hub,models);
  const beforeBack=animations.length;
  el('.ws-screen-back').click();
  assert.equal(el('.ws-screen-body'),hub);
  assertSlideTimings(animations.slice(beforeBack),hub,models);
});

test('system and app reduced motion settle the drawer, bottom sheet and submenu synchronously', t=>{
  for(const systemReducedMotion of [true,false]){
    const {w,el,receive,animations}=settingsFixture(t,{systemReducedMotion});
    if(!systemReducedMotion)receive('info',{reduceMotion:true});
    const beforeOpen=animations.length;
    w.openDrawer('history');
    const drawer=el('.sheet-backdrop.left');
    assert.equal(drawer.dataset.reveal,'open');
    const tab=el('#tab-control');
    touchAt(w,tab,'pointerdown',165,76);touchAt(w,tab,'pointerup',165,76);
    assert.equal(tab.getAttribute('aria-selected'),'true');
    w.back();assert.equal(drawer.isConnected,false);
    w.openAttachSheet();
    const sheet=el('.sheet-backdrop.bottom');
    sheet.querySelector('[data-sheet-close]').click();assert.equal(sheet.isConnected,false);
    w.goToWorkspaceSettings();
    const hub=el('.ws-screen-body');
    el('[data-target="ws-models"]').click();assert.equal(hub.isConnected,false);
    el('.ws-screen-back').click();assert.equal(el('.ws-screen-body'),hub);
    assert.equal(animations.length,beforeOpen);
  }
});

test('a hardware back during a workspace swipe consumes the gesture once', t=>{
  const {w,el,receive}=settingsFixture(t);
  w.goToWorkspaceSettings();w.openControlSubView('ws-models');w.openControlSubView('ws-custom-agent');
  const child=el('.ws-screen-body');child.setPointerCapture=()=>{};
  Object.defineProperty(child,'clientWidth',{value:390});
  touchAt(w,child,'pointerdown',40,180);touchAt(w,child,'pointermove',130,180);
  receive('back',{});assert.equal(el('.ws-screen-title').textContent,'模型与服务');
  touchAt(w,w.document,'pointerup',190,180);
  assert.equal(el('.ws-screen-title').textContent,'模型与服务');
});

test('Android serves every bundled script and stylesheet used by the optical UI',t=>{
  const {d}=fixture(t);
  const webview=fs.readFileSync(path.resolve(assets,'../../java/dev/prism/agent/OpticalHome.kt'),'utf8');
  for(const script of d.querySelectorAll('script[src]'))
    assert.ok(webview.includes('"'+script.getAttribute('src')+'" to "text/javascript"'),script.src);
  for(const link of d.querySelectorAll('link[rel="stylesheet"]')){
    const name=link.getAttribute('href');
    assert.ok(fs.existsSync(path.join(assets,name)),name);
    assert.ok(webview.includes('"'+name+'" to "text/css"'),name);
  }
});

test('rapid forward, back and re-entry keep the selected page and popover visible',t=>{
  const {w,el,animations}=settingsFixture(t);
  w.goToWorkspaceSettings();const hub=el('.ws-screen-body');
  w.openControlSubView('ws-models');
  const stale=animations.map(a=>a.onfinish).filter(Boolean);
  w.back();w.openControlSubView('ws-data');
  for(const finish of stale)finish();
  for(const animation of animations)animation.finish();
  assert.equal(el('.ws-screen-body').dataset.sub,'ws-data');assert.equal(el('.ws-pages').children.length,1);
  w.back();assert.equal(el('.ws-screen-body'),hub);
  w.closeWorkspaceScreen();
  const trigger=el('#telemetry-btn'),pop=el('#telemetry-popover');
  trigger.click();trigger.click();trigger.click();
  for(const animation of animations)animation.finish();
  assert.ok(!pop.hidden&&!pop.inert&&!pop.classList.contains('leaving'));
});

test('slot picker follows a drag on its header, cancels, and dismisses only the top sheet', t=>{
  const {w,el,animations}=settingsFixture(t);
  w.openDrawer('control');w.openControlSubView('providers');
  w.openTargetSlotPicker('chatgpt','fixture','providerSlot');
  const layer=el('.sheet-backdrop.bottom'), box=layer.querySelector('.sheet-box'),head=box.querySelector('.sheet-head');
  const scrim=layer.querySelector('.modal-scrim');
  assertSlideTimings(animations,box,scrim);
  head.setPointerCapture=()=>{};
  Object.defineProperty(box,'offsetHeight',{value:420});
  touchAt(w,head,'pointerdown',120,220);touchAt(w,head,'pointermove',120,270);
  assert.match(box.style.transform,/50px/);
  const beforeCancel=animations.length;
  touchAt(w,head,'pointercancel',120,270);
  assertSlideTimings(animations.slice(beforeCancel),box,scrim);
  assert.equal(layer.inert,false);
  touchAt(w,head,'pointerdown',120,220);touchAt(w,head,'pointermove',120,400);
  touchAt(w,head.querySelector('.sheet-title'),'lostpointercapture',120,250);
  const beforeClose=animations.length;
  touchAt(w,head,'pointerup',120,400);
  assertSlideTimings(animations.slice(beforeClose),box,scrim);
  assert.ok(layer.inert);assert.equal(el('.drawer-pages').dataset.depth,'2');
});

test('interrupting a sheet drag restores the underlying sheet before its next interaction',t=>{
  const {w,el}=settingsFixture(t);
  w.openControlSubView('providers');w.openTargetSlotPicker('chatgpt','fixture','providerSlot');
  const layer=el('.sheet-backdrop.bottom'),head=layer.querySelector('.sheet-head'),box=layer.querySelector('.sheet-box');
  head.setPointerCapture=()=>{};Object.defineProperty(box,'offsetHeight',{value:420});
  touchAt(w,head,'pointerdown',120,210);touchAt(w,head,'pointermove',120,290);
  assert.match(box.style.transform,/80px/);
  w.sheet('新对话','');
  assert.ok(layer.inert);
  w.closeSheet();
  assert.equal(layer.inert,false);assert.equal(layer.querySelector('.modal-scrim').style.opacity,'1');
  assert.match(box.style.transform,/0,0px,0/);
});

test('a direct subpage has an up-to-date control page behind it and history cards accept keyboard activation', t=>{
  const {w,el,receive,sent}=settingsFixture(t);
  w.openControlSubView('providers');
  const control=el('#drawer-control');
  assert.ok(control.querySelector('.qs-card'));
  const previous=control.controlSignature;
  receive('history',[record('keyboard','活动记录')]);
  assert.notEqual(control.controlSignature,previous);
  w.openDrawer('history');
  const card=el('#history-results .history-card');
  card.focus();
  card.dispatchEvent(new w.KeyboardEvent('keydown',{bubbles:true,key:' '}));
  assert.ok(sent.some(m=>m.action==='select'&&m.id==='keyboard'));
});

test('native drafts and task switches discard obsolete composer state',t=>{
  const {w,el,receive,run}=settingsFixture(t);
  receive('draft','  整理  ');w.optimizePrompt();
  assert.match(el('#dock-chips').textContent,/撤销/);
  receive('draft','新的草稿');w.undoOptimize();
  assert.doesNotMatch(el('#dock-chips').textContent,/撤销/);
  assert.equal(el('#prompt-input').value,'新的草稿');
  run({...task,id:'codex',provider:'chatgpt',model:'old',effort:'low'});
  const button=el('#dock-model-btn');
  assert.match(button.getAttribute('aria-label'),/Low/i);
  run({...task,id:'google',provider:'gemini',model:'new',effort:'high'});
  assert.equal(el('#dock-model-label').textContent,'new');assert.match(button.getAttribute('aria-label'),/High/i);
  assert.ok(!el('#cloud-dot').classList.contains('available'));
  receive('info',{googleSignedIn:true});
  assert.ok(el('#cloud-dot').classList.contains('available'));
});

test('closing the dock picker while dragging cancels a reduced-motion preview',t=>{
  const {w,el,receive,sent}=settingsFixture(t);
  receive('info',{effort:'medium',reduceMotion:true});
  el('#dock-model-btn').click();
  const slider=el('#codex-slider');slider.setPointerCapture=()=>{};
  slider.getBoundingClientRect=()=>({left:0,width:152});
  w.startCodexSliderDrag({currentTarget:slider,clientX:136,button:0,pointerId:3,preventDefault(){}});
  assert.ok(el('#dock-depth-chip').classList.contains('is-ultra'));
  w.back();
  assert.equal(el('#codex-slider'),null);
  assert.ok(!el('#dock-depth-chip').classList.contains('is-dragging'));
  assert.ok(!el('#dock-depth-chip').classList.contains('is-ultra'));
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/Medium/);
  assert.ok(!sent.some(m=>m.action==='effort'));
});

test('workspace picker paginates large catalogs and searches beyond the visible page', t=>{
  const {w,d,el,receive,sent}=settingsFixture(t);
  const choice={provider:'custom',model:'item-0'};
  const catalog={selected:choice,slots:[choice,null,null],providers:{custom:{models:Array.from({length:2000},(_,i)=>'item-'+i)}}};
  receive('info',{catalog});
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();
  el('[data-setting="ws-open-slot-picker"][data-slot="1"]').click();
  const rows=()=>d.querySelectorAll('[data-setting="ws-pick-slot"]').length;
  assert.equal(rows(),40);el('[data-setting="ws-picker-more"]').click();assert.equal(rows(),80);
  const field=el('#ws-picker-search');field.focus();field.value='1999';
  field.dispatchEvent(new w.Event('input',{bubbles:true}));
  assert.equal(rows(),1);assert.equal(d.activeElement,field);
  el('[data-setting="ws-pick-slot"]').click();
  assert.ok(sent.some(m=>m.action==='providerSlot'&&m.model==='item-1999'));
});

test('provider discovery results expire on connection changes and give way to current status',t=>{
  const {w,el,receive,sent}=settingsFixture(t);
  const choice={provider:'custom',model:'item'};
  const provider={configured:true,address:'https://example.test',models:['item']};
  const catalog={selected:choice,slots:[choice,null,null],providers:{custom:provider}};
  receive('info',{catalog});w.openControlSubView('providers');w.openProviderDetail('custom');
  el('#provider-fetch').click();
  const request=sent.at(-1);assert.equal(request.action,'providerModels');
  receive('providerModelsResult',{provider:'custom',requestId:request.requestId,ok:true,message:'旧连接已完成'});
  assert.match(el('#provider-fetch-message').textContent,/旧连接/);
  receive('info',{catalog:{...catalog,providers:{custom:{...provider,configured:false}}}});
  assert.match(el('#provider-fetch-message').textContent,/保存连接/);
  receive('info',{catalog});
  assert.doesNotMatch(el('#provider-fetch-message').textContent,/旧连接/);
});

for (const fromSettings of [false,true]) {
  const entry=fromSettings?'all settings':'control center';
  test('custom provider exposes its saved models and returns from model settings via '+entry,t=>{
    const {w,el,receive,sent}=settingsFixture(t);
    const choice={provider:'chatgpt',model:'fixture'};
    const catalog=(configured,models)=>({selected:choice,slots:[choice,null,null],providers:{
      custom:{configured,models,protocol:'openai',address:configured?'https://example.test/v1':''},
      deepseek:{configured:false,models:[]}
    }});
    receive('info',{catalog:catalog(false,[])});
    if(fromSettings){
      w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();
      el('.ws-screen-body [data-setting="providers"]').click();
    }else w.openControlSubView('providers');
    const panel=()=>el(fromSettings?'.ws-screen-body':'.drawer-pages > :not([inert])');
    const detail=id=>panel().querySelector('[data-provider-action="detail"][data-provider="'+id+'"]').click();
    const settings='[data-provider-action="model-settings"]';
    detail('custom');
    const config=panel().querySelector('#provider-auth [data-provider-action="config"]');
    assert.equal(config.textContent.trim(),'配置连接');
    config.click();
    assert.equal(sent.at(-1).action,'providerConfig');
    assert.equal(sent.at(-1).provider,'custom');
    receive('info',{catalog:catalog(true,['old-model'])});
    assert.equal(panel().querySelector('#provider-model-list [data-model]').dataset.model,'old-model');
    assert.ok(![...panel().querySelectorAll('.pv-label')].some(label=>label.textContent.trim()==='连接'));
    const go=panel().querySelector(settings);
    assert.equal(go?.textContent.trim(),'模型设置');
    panel().querySelector('#provider-fetch').click();
    const pending=sent.at(-1);
    assert.equal(pending.action,'providerModels');
    go.click();
    const child=panel();
    if(fromSettings)assert.equal(el('#ws-screen-title').textContent,'模型设置');
    else assert.equal(child.id,'drawer-model-settings');
    receive('info',{catalog:catalog(true,['new-model'])});
    receive('providerModelsResult',{provider:'custom',requestId:pending.requestId,ok:true});
    assert.equal(panel(),child,'a late discovery result must keep the current page open');
    w.back();
    const model=panel().querySelector('#provider-model-list [data-model="new-model"] [data-provider-action="use"]');
    assert.ok(model);
    model.click();
    assert.deepEqual([sent.at(-1).action,sent.at(-1).provider,sent.at(-1).model],['providerUse','custom','new-model']);
    w.back();detail('deepseek');
    assert.equal(panel().querySelector(settings),null);
    assert.ok(panel().querySelector('#provider-connection'));
  });
}

function customOptionsFixture(t, workspace=false) {
  const f=settingsFixture(t), {w,el,receive,sent}=f;
  const selected={provider:'custom',model:'model-b'};
  const options={'model-a':{displayName:'别名 A',topP:0},'model-b':{temperature:0,maxOutputTokens:512}};
  const config={configured:true,hasKey:true,revision:2,models:Object.keys(options),options,
    protocol:'openai',address:'https://example.test/v1'};
  const update=()=>receive('info',{catalog:{selected,slots:[selected,null,null],providers:{custom:config}}});
  update();
  if(workspace){
    w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();
    el('.ws-screen-body [data-setting="providers"]').click();
  }else w.openControlSubView('providers');
  w.openProviderDetail('custom');el('[data-provider-action="model-settings"]').click();
  const edit=(id,value,type='input')=>{
    const input=el(id);
    input.value=value;
    input.dispatchEvent(new w.Event(type,{bubbles:true}));
  };
  const save=()=>sent.findLast(m=>m.action==='customModelSave');
  const ack=message=>{
    config.options[message.model]=message.options;
    update();
    receive('customModelResult',{...message,ok:true});
  };
  return {...f,config,update,edit,save,ack};
}

test('custom effort follows the individual model and can be enabled for other compatible IDs',t=>{
  const {w,el,edit,save,ack,config,update}=customOptionsFixture(t);
  const toggle=()=>el('[data-cm-action=effort]');
  assert.equal(toggle().getAttribute('aria-checked'),'false');
  toggle().click();
  assert.equal(save().model,'model-b');
  assert.equal(save().options.effort,'medium');
  ack(save());
  edit('#cm-top-p-num','0.3','change');
  assert.equal(save().options.effort,'medium');ack(save());
  toggle().click();assert.equal(save().options.effort,'default');ack(save());
  config.reasoningModels=['model-b'];update();
  assert.equal(toggle().getAttribute('aria-checked'),'false');
  el('#cm-reset-btn').click();ack(save());
  assert.equal(toggle().getAttribute('aria-checked'),'true');
  w.closeOverlay();
  el('#dock-model-btn').click();chooseDepth(el('#depth-panel'),'High');
  assert.deepEqual([save().model,save().options.effort],['model-b','high']);ack(save());
  assert.equal(config.options['model-a'].effort,undefined);
});

test('sampling sliders take non-text focus, save on release and restore cancelled drags',t=>{
  const {w,el,save,ack}=customOptionsFixture(t);
  for(const [id,field,max] of [['cm-top-p','topP',1],['cm-temp','temperature',2]]){
    const slider=el('#'+id+'-range'),num=el('#'+id+'-num');
    slider.getBoundingClientRect=()=>({left:0,width:120});
    slider.setPointerCapture=()=>{};
    assert.equal(slider.getAttribute('role'),'slider');
    assert.equal(slider.matches('input,textarea,[contenteditable]'),false);
    num.focus();
    touchAt(w,slider,'pointerdown',10,10);
    assert.equal(w.document.activeElement,slider);
    slider.onpointerup({pointerId:8,type:'pointerup',clientX:50});
    assert.equal(save().options[field],max*.4);
    ack(save());
    touchAt(w,slider,'pointerdown',110,10);
    slider.onpointercancel({pointerId:8,type:'pointercancel',clientX:110});
    assert.equal(Number(num.value),max*.4);
    assert.equal(w.document.activeElement,slider);
  }
});

test('custom model selector edits individual IDs and keeps execution selection and catalog IDs intact',t=>{
  const {w,el,sent,edit,save,ack}=customOptionsFixture(t);
  assert.match(el('.cm-model-select').textContent,/model-b/);
  assert.equal(el('#cm-temp-num').value,'0');
  edit('#cm-display-name','别名 B');
  edit('#cm-top-p-num','0.4');
  el('[data-cm-preset="contextLimit"][data-value="20"]').click();
  const first=save();
  assert.equal(first.model,'model-b');
  assert.deepEqual(first.options,{displayName:'别名 B',temperature:0,topP:0.4,contextLimit:20,maxOutputTokens:512});
  el('.cm-model-select').click();
  edit('.cm-model-picker input','别名 A');
  const candidate=el('[data-cm-action="edit"]');
  assert.match(candidate.textContent,/model-a/);
  candidate.click();ack(first);
  assert.equal(el('#cm-top-p-num').value,'0');
  assert.equal(el('#cm-display-name').value,'别名 A');
  assert.equal(el('#cm-max-tokens').value,'');
  el('#cm-reset-btn').click();
  assert.deepEqual([save().model,save().options],['model-a',{}]);
  ack(save());
  assert.equal(el('#cm-reset-btn').hidden,true);
  assert.equal(sent.some(m=>['providerUse','providerSelect','providerSlot'].includes(m.action)),false);
  w.back();
  edit('#provider-search','别名 B');
  assert.equal(el('#provider-model-list .pd-model-name').textContent,'model-b');
});

test('native model readbacks preserve newer text and workspace Back flushes a pending edit',t=>{
  const {w,el,d,edit,save,ack}=customOptionsFixture(t,true);
  const input=el('#cm-display-name');
  edit('#cm-max-tokens','2.5','change');
  assert.equal(save(),undefined);
  edit('#cm-max-tokens','4096','change');
  const first=save();
  input.focus();edit('#cm-display-name','新名称');
  input.setSelectionRange(1,2);
  ack(first);
  assert.equal(d.activeElement,input);
  assert.equal(input.selectionStart,1);
  assert.equal(input.value,'新名称');
  w.back();
  assert.deepEqual(save().options,{maxOutputTokens:4096,temperature:0,displayName:'新名称'});
  ack(save());
  el('.ws-screen-body [data-provider-action="model-settings"]').click();
  assert.equal(el('.ws-screen-body #cm-display-name').value,'新名称');
});

test('custom latency uses native responses and drops edits and stale results across connections',t=>{
  const {el,sent,config,receive,edit,update,save}=customOptionsFixture(t);
  const ping=()=>el('[data-cm-action="ping"]');
  assert.match(ping().textContent,/点击测速/);
  ping().click();
  const old=sent.at(-1);
  assert.equal(old.action,'customModelPing');
  assert.equal(ping().disabled,true);
  edit('#cm-display-name','旧连接');
  config.revision++;config.options={};update();
  assert.equal(save(),undefined);
  assert.equal(el('#cm-display-name').value,'');
  ping().click();
  const current=sent.at(-1);
  receive('customModelPingResult',{...old,ok:true,latencyMs:123});
  assert.match(ping().textContent,/测速中/);
  receive('customModelPingResult',{...current,ok:true,latencyMs:426});
  assert.match(ping().textContent,/426 ms/);
  ping().click();
  receive('customModelPingResult',{...sent.at(-1),ok:false,message:'HTTP 403'});
  assert.match(ping().textContent,/测速失败/);
  config.models=[];update();
  assert.equal(el('#cm-display-name').disabled,true);
});

test('rapid edits survive earlier readbacks and a failed save restores the last persisted value',t=>{
  const {el,edit,save,ack,receive}=customOptionsFixture(t);
  edit('#cm-display-name','第一次','change');
  const first=save();
  edit('#cm-display-name','第二次','change');
  const second=save();
  ack(first);
  assert.equal(el('#cm-display-name').value,'第二次');
  receive('customModelResult',{...second,ok:false,message:'保存失败'});
  assert.equal(el('#cm-display-name').value,'第一次');
  edit('#cm-display-name','第二次','change');
  assert.notEqual(save().requestId,second.requestId);
  ack(save());
  assert.equal(el('#cm-display-name').value,'第二次');
});

test('workspace retains the populated parent during an interactive return from an unfinished submenu', t=>{
  const {w,el,animations}=settingsFixture(t);
  w.goToWorkspaceSettings();w.openControlSubView('ws-models');w.openControlSubView('ws-custom-agent');
  const parent=el('.ws-screen-body');parent.scrollTop=47;
  w.openControlSubView('ws-agent-request');
  const child=el('.ws-screen-body');child.setPointerCapture=()=>{};
  Object.defineProperty(child,'clientWidth',{value:350});
  assert.notEqual(child,parent);assert.ok(child.querySelector('.ws-placeholder-card'));
  touchAt(w,child,'pointerdown',50,200);touchAt(w,child,'pointermove',143,201);
  assert.match(child.style.transform,/93px/);assert.ok(parent.isConnected&&parent.inert);
  const beforeCancel=animations.length;
  touchAt(w,child,'pointercancel',143,201);
  assertSlideTimings(animations.slice(beforeCancel),child,parent);
  assert.equal(el('.ws-screen-body'),child);
  touchAt(w,child,'pointerdown',50,200);touchAt(w,child,'pointermove',185,201);
  const beforeBack=animations.length;
  touchAt(w,child,'pointerup',185,201);
  assertSlideTimings(animations.slice(beforeBack),child,parent);
  assert.equal(el('.ws-screen-body'),parent);assert.equal(parent.scrollTop,47);
});

test('long press on an archive offers management without also opening its conversation', async t => {
  const { w, el, receive, sent }=fixture(t);
  w.openDrawer('history');
  receive('history',[{...record('qa','可回收测试任务'),archived:true}]);
  const card=el('[data-archived-id="qa"]');
  const fire=type=>card.dispatchEvent(new w.MouseEvent(type,{bubbles:true,cancelable:true,button:0}));
  fire('pointerdown');await new Promise(r=>setTimeout(r,540));fire('contextmenu');fire('pointerup');fire('click');
  assert.ok(el('.sheet-box [data-unarchive]'));
  assert.ok(el('.sheet-box [data-delete]'));
  assert.ok(!sent.some(m=>m.action==='select'&&m.id==='qa'));
  w.back();
  fire('pointerdown');fire('pointerup');fire('click');
  assert.ok(sent.some(m=>m.action==='select'&&m.id==='qa'));
});

test('model selection uses the provider and model together, even with identical model ids', t => {
  const { w,el,receive,sent }=fixture(t);
  receive('info',{permissions:[],catalog:{selected:{provider:'custom',model:'same'},slots:[{provider:'custom',model:'same'},{provider:'claude',model:'same'},null],
    providers:{custom:{configured:true,models:['same']},claude:{configured:true,models:['same','<note>']}}}});
  w.toggleModelPopover({stopPropagation(){}});
  assert.equal(el('.model-opt.selected .model-opt-desc').textContent,'自定义模型提供商');
  w.selectModel(1);
  assert.ok(sent.some(m=>m.action==='providerSelect'&&m.provider==='claude'&&m.model==='same'));
  w.openControlSubView('providers');
  w.openProviderDetail('claude');
  assert.ok(el('#drawer-provider').textContent.includes('<note>'));
  assert.equal(el('#drawer-provider note'),null);
});

test('history keeps the editable node, composition, selection and drawer scroll across native updates', t => {
  const { w, d, el, receive } = fixture(t);
  w.openDrawer('history');
  receive('history', [record('one','测试任务'), record('two','其他')]);
  const input = el('.drawer-search'), body = el('.sheet-body');
  body.scrollTop = 31;
  input.focus();
  input.value = '测试';
  input.setSelectionRange(1, 1);
  input.dispatchEvent(new w.CompositionEvent('compositionstart', { bubbles:true }));
  input.dispatchEvent(new w.InputEvent('input', { bubbles:true, isComposing:true }));
  receive('history', [record('three','新测试')]);
  receive('info', { permissions:[], temporary:true });
  assert.equal(el('.drawer-search'), input);
  assert.equal(d.activeElement, input);
  assert.equal(input.selectionStart, 1);
  assert.equal(body.scrollTop, 31);
  assert.equal(el('.history-title').textContent, '新测试');
  assert.ok(el('.temp-banner') && !el('.temp-banner').hidden);
});

test('streaming keeps the selected text node, chat controls, scroll and prism slot', t => {
  const { w, el, run } = fixture(t);
  run({ ...task, reply:'already rendered' });
  const answer = el('.agent-answer'), text = answer.firstChild;
  const reason = el('.reason-card'), slot = el('#live-prism-slot'), vp = el('#viewport');
  Object.defineProperties(vp, {
    scrollHeight:{get:()=>1000 + answer.textContent.length},
    clientHeight:{value:240}
  });
  vp.scrollTop = 80;
  const sel = w.getSelection();
  sel.setBaseAndExtent(text, 0, text, 7);
  for (const reply of ['already rendered\n', 'already rendered\nmore']) run({ ...task, reply });
  assert.equal(el('.agent-answer').firstChild, text);
  assert.equal(sel.toString(), 'already');
  assert.equal(el('.reason-card'), reason);
  assert.equal(el('#live-prism-slot'), slot);
  assert.equal(vp.scrollTop, 80);
  const selectedAtBottom = vp.scrollHeight - vp.clientHeight;
  vp.scrollTop = selectedAtBottom;
  run({ ...task, reply:'already rendered\nmore ' });
  assert.equal(vp.scrollTop, selectedAtBottom);
  sel.removeAllRanges();
  vp.scrollTop = vp.scrollHeight - vp.clientHeight;
  run({ ...task, reply:'already rendered\nmore text' });
  assert.equal(vp.scrollTop, vp.scrollHeight);
});

test('existing progress, trace entries and selections survive subsequent tool and text updates', t => {
  const { w, el, run, receive } = fixture(t);
  const a={tool:'A',desc:'first step',at:1000}, b={tool:'B',desc:'second',at:2000};
  run({...task,steps:[a]});
  const trace=el('.trace-step'), progress=el('.reason-card');
  const node=el('.step-desc').firstChild, sel=w.getSelection();
  sel.setBaseAndExtent(node,0,node,5);
  receive('screen',{busy:true,status:'新增进展',task:{...task,steps:[a,b],reply:'more'}});
  assert.equal(el('.reason-card'),progress);
  assert.equal(el('.trace-step'),trace);
  assert.equal(sel.toString(),'first');
  assert.equal(el('.plan-text').textContent,'新增进展');
});

test('incremental open and closed fences match the finished text across every delta and a correction', t => {
  const { w, d }=fixture(t), host=d.createElement('div');
  const fence='\x60\x60\x60';
  const value='intro\r\n'+fence+'js\r\n  <pre>&  \r\n'+fence+'\r\nbetween\n~~~~txt\n~~~\nend\n~~~~\nfinal';
  for(let i=0;i<=value.length;i++)w.renderReply(host,value.slice(0,i),true);
  assert.deepEqual([...host.children].map(n=>n.dataset.kind),['text','code','text','code','text']);
  assert.deepEqual([...host.querySelectorAll('code')].map(c=>c.textContent),['  <pre>&  \r\n','~~~\nend\n']);
  w.renderReply(host,'new text');
  assert.equal(host.childElementCount,1);
  assert.equal(host.textContent,'new text');
  assert.ok(!host.classList.contains('streaming-reply'));
});

test('current and earlier fences stay ordered, safe and individually copyable after native acknowledgement', t => {
  const { w, d, el, run, receive, sent } = fixture(t);
  const timers = new Map();
  let id = 0;
  w.setTimeout = fn => { timers.set(++id, fn); return id; };
  w.clearTimeout = key => timers.delete(key);
  const fence = '```';
  const previous = [{ input:'原问题', output:fence+'js\n<svg onload=bad>\n'+fence }];
  const first = '前文\n'+fence+'txt\n  one  \n\n'+fence+'\n中间\n'+fence+'html\n<img src=x>';
  run({ ...task, previous, reply:first });
  const code = () => [...d.querySelectorAll('.code-lines code')];
  assert.deepEqual(code().map(el=>el.textContent), ['<svg onload=bad>\n', '  one  \n\n', '<img src=x>']);
  assert.equal(el('.code-lines img'), null);
  assert.equal(el('.code-lines svg'), null);
  const firstNode = code()[1];
  run({ ...task, previous, reply:first+'\n'+fence+'\n后文' });
  assert.equal(code()[1], firstNode);
  assert.ok(el('#task-answer').textContent.indexOf('中间') < el('#task-answer').textContent.indexOf('<img'));
  assert.match(el('#task-answer').textContent, /后文/);
  const buttons = [...d.querySelectorAll('.code-copy')];
  buttons[2].click(); buttons[0].click();
  const [a,b] = sent.filter(m=>m.action==='copy');
  assert.equal(a.value,'<img src=x>\n');
  assert.equal(b.value,'<svg onload=bad>\n');
  assert.notEqual(a.requestId,b.requestId);
  assert.doesNotMatch(el('#toast').textContent,/已复制/);
  receive('copyResult',{requestId:b.requestId,ok:true});
  assert.match(buttons[0].textContent,/已复制/);
  receive('copyResult',{requestId:a.requestId,ok:false});
  assert.doesNotMatch(buttons[2].textContent,/已复制/);
  assert.match(el('#toast').textContent,/失败/);
  for (const callback of timers.values()) callback();
  assert.equal(buttons[0].textContent, '复制');
  assert.ok(!buttons[0].classList.contains('copied'));
  run({ ...task, previous:null, followUp:'继续', reply:'ok' });
  assert.match(el('.task-view').textContent,/继续/);
});

test('continue, feedback and completion have distinct actions in paused and review states', t => {
  const { d, el, run, sent } = fixture(t);
  for (const phase of ['REVIEW','PAUSED']) {
    run({ ...task, phase });
    const button = label => [...d.querySelectorAll('.info-card button')].find(b=>b.textContent.includes(label));
    button('补充意见').click();
    assert.equal(d.activeElement, el('#prompt-input'));
    button('继续').click();
    assert.equal(sent.at(-1).action, 'resume');
    assert.equal(sent.at(-1).plain, true);
    button('办妥').click();
    assert.equal(sent.at(-1).action, 'done');
  }
});

test('switching attempts cancels the old flight and does not invent a current tool call', t => {
  const { w, el, run, animations } = fixture(t);
  w.Element.prototype.getBoundingClientRect = () => ({ width:80,height:40,left:0,top:0 });
  run({ ...task, steps:[{tool:'first',desc:'上次调用',at:1}] });
  assert.ok(el('.prism-fly-ghost'));
  const lastFinish = animations[0].onfinish;
  run({ ...task, attempt:2, toolStep:'上次调用', steps:[] });
  assert.equal(el('.prism-fly-ghost'), null);
  assert.ok(animations[0].cancelled);
  lastFinish?.();
  assert.equal(el('#task-tools .trace-step'), null);
  assert.ok(el('#task-tools .trace-empty'));
  assert.equal(el('#live-prism-slot').style.opacity, '');
});

test('CLI Max and confirmed Ultra select the requested effort; direct APIs keep their own settings', t => {
  const { w, el, receive, sent } = fixture(t);
  receive('info',{reduceMotion:true,permissions:[]});
  el('#dock-model-btn').click();
  chooseDepth(el('#depth-panel'),'Max');
  assert.equal(sent.at(-1).value,'max');
  const original=el('#codex-slider');
  chooseDepth(el('#depth-panel'),'Ultra');
  assert.equal(el('#model-popover').hidden,false);
  assert.ok(el('#dock-wrap').inert);
  assert.match(el('[role=alertdialog]').textContent,/Codex 原生 Ultra/);
  assert.match(el('.ultra-head').textContent,/GPT 6.2 Sol/);
  w.back();
  assert.equal(el('#codex-slider'),original);
  assert.equal(el('#dock-wrap').inert,false);
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/推理强度 Max$/);
  assert.equal(el('#dock-depth-chip').hidden,false);
  const catalog={selected:{provider:'gemini',model:'google-model'}};
  receive('info',{catalog,effort:'max',effortExplicit:true});
  assert.ok(!el('#depth-panel').hidden);
  const googleSlider=el('#codex-slider');
  chooseDepth(el('#depth-panel'),'Ultra');
  const modal=el('[role=alertdialog]');
  assert.match(modal.textContent,/xHigh.*子代理/);
  modal.querySelector('[data-confirm]').click();
  assert.equal(el('#model-popover').hidden,false);
  assert.equal(el('#codex-slider'),googleSlider);
  assert.equal(sent.filter(m=>m.action==='effort').at(-1).value,'ultra');
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/推理强度 Ultra$/);
  assert.ok(el('#dock-depth-chip').classList.contains('is-ultra'));
  receive('info',{catalog:{selected:{provider:'claude',model:'api-model'}}});
  assert.equal(el('#depth-panel [role="slider"]'),null);
  assert.match(el('#depth-panel').textContent,/自动/);
  assert.equal(el('#dock-depth-chip').hidden,true);
  assert.doesNotMatch(el('#dock-model-btn').getAttribute('aria-label'),/Ultra/);
});

test('confirming an old Ultra dialog cannot change a different model',t=>{
  const {el,receive,sent}=fixture(t);
  receive('info',{reduceMotion:true});
  el('#dock-model-btn').click();
  chooseDepth(el('#depth-panel'),'Ultra');
  receive('info',{catalog:{selected:{provider:'chatgpt',model:'gpt-6.1-terra'}}});
  el('.ultra-confirm [data-confirm]').click();
  assert.ok(!sent.some(m=>m.action==='effort'));
  assert.equal(el('#model-popover').hidden,false);
  assert.equal(el('#dock-model-label').textContent,'GPT 6.1 Terra');
});

test('custom Ultra confirms the edited model and rejects a changed connection',t=>{
  const {el,receive,sent}=fixture(t);
  const id='gpt-6.2-sol', selected={provider:'custom',model:id};
  const custom={protocol:'openai',address:'https://example.test/v1',models:[id],reasoningModels:[id],
    options:{[id]:{effort:'high',displayName:'我的模型'}}};
  const update=revision=>receive('info',{reduceMotion:true,catalog:{
    selected,slots:[selected,null,null],providers:{custom:{...custom,revision}}
  }});
  update(7);
  el('#dock-model-btn').click();
  chooseDepth(el('#depth-panel'),'Ultra');
  assert.match(el('.ultra-head').textContent,/我的模型/);
  assert.match(el('.ultra-note').textContent,/xHigh.*子代理/);
  update(8);
  el('.ultra-confirm [data-confirm]').click();
  assert.ok(!sent.some(m=>m.action==='customModelSave'));
  chooseDepth(el('#depth-panel'),'Ultra');
  el('.ultra-confirm [data-confirm]').click();
  const request=sent.findLast(m=>m.action==='customModelSave');
  assert.deepEqual([request.model,request.revision,request.options.effort],[id,8,'ultra']);
  assert.equal(el('#model-popover').hidden,false);
  assert.equal(el('#codex-slider').getAttribute('aria-valuetext'),'Ultra');
});

test('explicit reasoning levels synchronize drag, keyboard, Ultra confirmation and the running task', t=>{
  const {w,el,sent,receive,run}=settingsFixture(t);
  const choice={provider:'chatgpt',model:'test-codex'};
  const catalog={selected:choice,slots:[choice,null,null],providers:{chatgpt:{models:['test-codex']}}};
  receive('info',{catalog,reduceMotion:true,effort:'medium',effortExplicit:false});
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();el('[data-target="ws-default-model"]').click();
  const slider=()=>el('#ws-codex-slider'), efforts=()=>sent.filter(m=>m.action==='effort');
  assert.deepEqual(depthButtons(el('#ws-depth-panel')).map(b=>b.textContent.trim()),['Low','Med','High','xHigh','Max','Ultra']);
  assert.equal(slider().getAttribute('aria-valuetext'),'Medium');
  const drag=(endType,x)=>{
    const node=slider();
    node.getBoundingClientRect=()=>({left:0,width:152});
    node.setPointerCapture=()=>{};
    assert.equal(node.getAttribute('onpointerdown'),'startWsDepthSliderDrag(event)');
    w.startWsDepthSliderDrag({currentTarget:node,clientX:16,button:0,pointerId:3,preventDefault(){}});
    node.onpointerup({type:'pointerup',pointerId:4,clientX:136});
    assert.ok(node.classList.contains('is-dragging'));
    node['on'+endType]({type:endType,pointerId:3,clientX:x});
  };
  drag('pointercancel',136);
  assert.equal(efforts().length,0);
  assert.equal(slider().getAttribute('aria-valuetext'),'Medium');
  const originalSlider=slider();
  drag('pointerup',88);
  assert.equal(efforts().at(-1).value,'xhigh');
  assert.equal(slider(),originalSlider);
  slider().dispatchEvent(new w.KeyboardEvent('keydown',{bubbles:true,key:'End'}));
  assert.match(el('[role="alertdialog"]').textContent,/Ultra/);
  w.back();assert.equal(efforts().at(-1).value,'xhigh');
  assert.equal(slider(),originalSlider);
  chooseDepth(el('#ws-depth-panel'),'Ultra');
  el('[role="alertdialog"] [data-confirm]').click();
  assert.equal(efforts().at(-1).value,'ultra');
  assert.equal(slider(),originalSlider);
  assert.equal(slider().getAttribute('aria-valuetext'),'Ultra');
  slider().dispatchEvent(new w.KeyboardEvent('keydown',{bubbles:true,key:'Home'}));
  assert.equal(efforts().at(-1).value,'low');
  receive('info',{effort:'default',effortExplicit:true});
  assert.equal(slider().getAttribute('aria-valuetext'),'Medium');
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/推理强度 Medium$/);
  const google={provider:'gemini',model:'google'};
  receive('info',{catalog:{...catalog,selected:google,slots:[google,null,null]},effort:'medium',effortExplicit:false});
  assert.equal(slider().getAttribute('aria-valuetext'),'Medium');
  run({...task,provider:'chatgpt',model:'test-codex',effort:'high'});
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/推理强度 High$/);
  assert.equal(slider().getAttribute('aria-valuetext'),'Medium');
  const before=efforts().length;
  chooseDepth(el('#ws-depth-panel'),'Med');
  assert.equal(efforts().length,before);
  assert.ok(efforts().every(m=>m.value!=='default'&&m.value!=='auto'));
});

test('legacy Auto resolves to a supported explicit level across both reasoning controls',t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  const terra={provider:'chatgpt',model:'gpt-6.1-terra'};
  const neon={provider:'gemini',model:'gemini-4-neon'};
  const catalog={selected:terra,slots:[terra,neon,null],providers:{
    chatgpt:{models:[terra.model]},gemini:{models:[neon.model+'-medium',neon.model+'-high']},
  }};
  receive('info',{catalog,effort:'default',effortExplicit:true,reduceMotion:true});
  el('#dock-model-btn').click();
  const dock=()=>el('#depth-panel'), workspace=()=>el('#ws-depth-panel');
  const labels=panel=>depthButtons(panel).map(b=>b.textContent.trim());
  assert.deepEqual(labels(dock()),['Low','Med','High','xHigh','Max','Ultra']);
  assert.equal(el('#codex-slider').getAttribute('aria-valuetext'),'Medium');
  w.back();
  receive('info',{catalog:{...catalog,selected:neon}});
  el('#dock-model-btn').click();
  assert.deepEqual(labels(dock()),['Med','High']);
  assert.equal(el('#codex-slider').getAttribute('aria-valuetext'),'Medium');
  el('#codex-slider').dispatchEvent(new w.KeyboardEvent('keydown',{bubbles:true,key:'End'}));
  assert.equal(sent.findLast(m=>m.action==='effort').value,'high');
  w.back();
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();el('[data-target="ws-default-model"]').click();
  assert.deepEqual(labels(workspace()),['Med','High']);
  assert.equal(el('#ws-codex-slider').getAttribute('aria-valuetext'),'High');
  el('#ws-codex-slider').dispatchEvent(new w.KeyboardEvent('keydown',{bubbles:true,key:'Home'}));
  assert.equal(sent.findLast(m=>m.action==='effort').value,'medium');
  receive('info',{catalog:{...catalog,selected:{...neon,model:neon.model+'-high'}},effort:'default',effortExplicit:true});
  assert.equal(el('#ws-depth-val-pill').textContent.trim(),'High');
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/推理强度 High$/);
  receive('info',{catalog:{...catalog,selected:neon,providers:{gemini:{models:[neon.model+'-high']}}},
    effort:'default',effortExplicit:false});
  assert.deepEqual(labels(workspace()),['High']);
  assert.equal(workspace().querySelector('.depth-val-pill').textContent.trim(),'High');
  assert.match(el('#dock-model-btn').getAttribute('aria-label'),/推理强度 High$/);
  assert.ok(sent.filter(m=>m.action==='effort').every(m=>!['default','auto'].includes(m.value)));
});

test('a provider without effort controls presents its automatic setting without an adjustable slider',t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  const choice={provider:'custom',model:'provider-managed'};
  receive('info',{catalog:{selected:choice,slots:[choice,null,null],providers:{custom:{models:[choice.model]}}},
    effort:'high',effortExplicit:true});
  el('#dock-model-btn').click();
  const dock=el('#depth-panel');
  assert.match(dock.textContent,/自动/);
  assert.equal(dock.querySelector('[role="slider"],.codex-scale-btn'),null);
  w.back();
  w.goToWorkspaceSettings();el('[data-target="ws-models"]').click();el('[data-target="ws-default-model"]').click();
  const workspace=el('#ws-depth-panel');
  assert.match(workspace.textContent,/自动/);
  assert.equal(workspace.querySelector('[role="slider"],.codex-scale-btn'),null);
  assert.ok(!sent.some(m=>m.action==='effort'));
});

test('provider login is routed to the native account and weekly ring uses three levels', t => {
  const { w, el, sent } = fixture(t);
  w.openProviderDetail('chatgpt');
  el('[data-provider-action=login]').click();
  assert.ok(sent.some(m=>m.action==='login'));
  const colors = [49,50,79,80].map(weeklyPct=>{
    const div = w.document.createElement('div');
    div.innerHTML=w.renderQuotaRingHtml({icon:'gpt',quota:{weeklyPct}});
    return div.querySelectorAll('circle')[1].getAttribute('stroke');
  });
  assert.equal(new Set(colors).size, 3);
  assert.equal(colors[1], colors[2]);
});

test('daily heatmap retains progress-date fallback and summary totals for each time range', t => {
  const {w,el,receive}=fixture(t);
  const old=record('old','旧',Date.now()-120*86400000), recent=record('recent','新');
  recent.startedAt=0;
  receive('history',[old,recent]);
  w.openControlSubView('stats');w.setStatsRange('today');
  const totals=()=>[...w.document.querySelectorAll('.stat-num')].map(node=>node.textContent);
  assert.deepEqual(totals(),['1','10']);
  const scroll=el('.hm-scroll');
  w.setStatsRange('all');
  assert.equal(el('.hm-scroll'),scroll);
  assert.deepEqual(totals(),['2','20']);
  for(const row of [old,recent]){
    const day=w.calendarDay(row.progressAt);
    scroll.scrollLeft=Math.floor((day-w.calendarTotals([old,recent]).first)/7)*12;
    scroll.dispatchEvent(new w.Event('scroll'));
    const cell=el('.hm-cell[data-day="'+day+'"]');
    assert.equal(cell.dataset.count,'10');
    cell.click();
    assert.match(el('.hm-readout').textContent,/10 Tokens$/);
    assert.equal(cell.getAttribute('aria-pressed'),'true');
  }
});

test('model usage and diagnostic summaries group official variants without renaming third-party IDs', t=>{
  const {w,el,sent,receive}=settingsFixture(t);
  const high='gemini-4-neon-high',medium='gemini-4-neon-medium',terra='gpt-6.1-terra';
  const selected={provider:'gemini',model:high};
  receive('info',{catalog:{selected,slots:[selected,null,null],providers:{
    gemini:{models:[medium,high]},chatgpt:{models:[terra]},custom:{models:[high]}
  }}});
  receive('history',[
    ['gemini',medium],['gemini',high],['chatgpt',terra],['custom',high]
  ].map(([provider,model],i)=>({...record('r'+i,'任务'),provider,model})));
  w.openControlSubView('stats');
  const rows=[...el('#drawer-subpage .share-list').querySelectorAll('.share-row')];
  assert.deepEqual(rows.map(row=>[row.querySelector('.share-name').textContent,row.querySelector('.share-sub').textContent]),[
    ['Gemini 4 Neon','2 次'],['GPT 6.1 Terra','1 次'],[high,'1 次']
  ]);
  w.copyWorkspaceDiagnostics();
  assert.match(sent.at(-1).value,/模型 Gemini 4 Neon .*3 个模型/);
});

test('multi-year daily heatmap scrolls to oldest/newest dates with bounded nodes and accessible live selections', t => {
  const {w,d,el,receive}=fixture(t);
  const recentTime=Date.now(), tenYearsAgo=new Date(recentTime);
  tenYearsAgo.setFullYear(tenYearsAgo.getFullYear()-10);
  w.openControlSubView('stats');w.setStatsRange('all');
  for(const earliest of [+tenYearsAgo,new Date(1970,1,1,12).getTime()]){
    const rows=[record('old','旧',earliest),record('again','同日',earliest),record('new','新',recentTime)];
    rows[1].startedAt=0;rows[2].usage.total.totalTokens=17;
    receive('history',rows);
    const scroll=el('.hm-scroll');
    Object.defineProperty(scroll,'clientWidth',{value:322,configurable:true});
    const {first,today}=w.calendarTotals(rows),oldDay=w.calendarDay(earliest);
    const cell=day=>el('.hm-cell[data-day="'+day+'"]');
    const scrollTo=day=>{
      scroll.scrollLeft=Math.max(0,Math.floor((day-first)/7)*12-40);
      scroll.dispatchEvent(new w.Event('scroll'));
    };
    const bounded=()=>assert.ok(d.querySelectorAll('.hm-cell').length<600);
    const totals=()=>[...d.querySelectorAll('.stat-num')].map(n=>n.textContent);
    assert.deepEqual(totals(),['3','37']);
    scrollTo(today);bounded();assert.equal(cell(today).dataset.count,'17');
    assert.equal(cell(oldDay),null);
    scrollTo(oldDay);bounded();
    assert.equal(cell(oldDay).dataset.count,'20');
    assert.equal(cell(oldDay).getAttribute('aria-label'),w.keyForDay(oldDay)+'，20 Tokens');
    cell(oldDay).focus();cell(oldDay).click();
    const focused=cell(oldDay),left=scroll.scrollLeft;
    rows[0].usage.total.totalTokens=14;
    receive('history',rows);
    assert.equal(scroll.scrollLeft,left);
    assert.equal(cell(oldDay),focused);
    assert.equal(d.activeElement,focused);
    assert.equal(focused.getAttribute('aria-pressed'),'true');
    assert.equal(el('.hm-readout').textContent,w.keyForDay(oldDay)+' · 24 Tokens');
    assert.deepEqual(totals(),['3','41']);
    const key=(target,key)=>target.dispatchEvent(new w.KeyboardEvent('keydown',{key,bubbles:true,cancelable:true}));
    key(focused,'End');assert.equal(d.activeElement,cell(today));
    key(cell(today),'ArrowLeft');assert.equal(d.activeElement,cell(today-7));
    key(cell(today-7),'Home');assert.equal(d.activeElement,cell(first));bounded();
  }
});

test('telemetry refreshes only its values on a timer and freezes on terminal phase', t => {
  const { w, el, ticks, run } = fixture(t);
  let now = 11000;
  w.Date.now = () => now;
  const data={...task,turnStartedAt:1000,firstTextAt:3000,priorOutput:10,usage:{total:{outputTokens:90}}};
  run(data); el('#telemetry-btn').click();
  const speed = el('.tm-val');
  assert.equal(speed.textContent,'10.0 tok/s');
  now=19000; ticks.forEach(tick=>tick());
  assert.equal(el('.tm-val'),speed);
  assert.equal(speed.textContent,'5.0 tok/s');
  run({...data,phase:'REVIEW',progressAt:19000});
  now=27000; ticks.forEach(tick=>tick());
  assert.equal(speed.textContent,'5.0 tok/s');
  el('#telemetry-btn').click();
  assert.ok(el('#telemetry-popover').inert);
  w.eval('uiAnimations.get(document.getElementById("telemetry-popover")).finish()');
  assert.ok(el('#telemetry-popover').hidden);
});

test('Markdown sentences retain quotation marks, decimals, abbreviations, links and inline formatting', t => {
  const {w,d}=fixture(t), host=d.createElement('div');
  const source='他说：“完成了！”下一句？ Dr. Liu uses v1.2.3. **First. Second!** 再看 [文档](https://example.org/a.b?q=x) 和 \x60a.b?!\x60。结束。';
  w.renderReply(host, source);
  assert.deepEqual([...host.children].map(n=>n.textContent),[
    '他说：“完成了！”','下一句？','Dr. Liu uses v1.2.3.','First.','Second!','再看 文档 和 a.b?!。','结束。'
  ]);
  assert.deepEqual([...host.querySelectorAll('strong')].map(n=>n.textContent), ['First.','Second!']);
  assert.equal(host.querySelector('a').getAttribute('href'),'https://example.org/a.b?q=x');
  assert.equal(host.querySelector('code').textContent,'a.b?!');
  w.renderReply(host,'说明。Visit https://example.org/api?v=2.3&n=1. Then stop.');
  assert.deepEqual([...host.children].map(n=>n.textContent),['说明。','Visit https://example.org/api?v=2.3&n=1.','Then stop.']);
  w.renderReply(host,'文档在 www.example.org/a?lang=zh。请看。');
  assert.deepEqual([...host.children].map(n=>n.textContent),['文档在 www.example.org/a?lang=zh。','请看。']);
  assert.equal(host.querySelector('a').getAttribute('href'),'http://www.example.org/a?lang=zh');
});

test('Markdown closes Chinese bold labels before text or digits in streamed and restored lists', t => {
  const {w,d}=fixture(t), streamed=d.createElement('div'), restored=d.createElement('div');
  const value='已核对。\n\n- **消防演练：**25 栋，下午 **15:00** 集合。\n- **宿舍检查：**通知称将检查。\n- **提醒：**请核对。';
  const boundaries=[6];
  for(let end=1;end<=value.length;end++)w.renderReply(streamed,value.slice(0,end),end<value.length,boundaries);
  w.renderReply(restored,value,false,boundaries);
  assert.equal(streamed.innerHTML,restored.innerHTML);
  assert.deepEqual([...restored.querySelectorAll('strong')].map(el=>el.textContent),['消防演练：','15:00','宿舍检查：','提醒：']);
  assert.equal(restored.querySelectorAll('.reply-bubble ul').length,1);
  assert.equal(restored.querySelectorAll('li').length,3);
  assert.ok(!restored.textContent.includes('**'));
  const literal='**时间：**8 点', c=String.fromCharCode(96);
  w.renderReply(restored,'前缀：**明天**。 '+c+literal+c+'。 \\*\\*时间：\\*\\*8 点。\n\n~~~text\n'+literal+'\n~~~');
  assert.deepEqual([...restored.querySelectorAll('strong')].map(el=>el.textContent),['明天']);
  assert.deepEqual([...restored.querySelectorAll('code')].map(el=>el.textContent),[literal,literal+'\n']);
  assert.ok([...restored.querySelectorAll('.reply-prose')].some(el=>!el.querySelector('code')&&el.textContent.includes(literal)));
});

test('Markdown keeps each entire ordered, unordered or nested list and table in one bubble', t => {
  const {w,d}=fixture(t), host=d.createElement('div');
  w.renderReply(host,'# 标题\n\n- 第一项。还有一句！\n  1. 嵌套。仍在第一项。\n- 第二项。\n\n3. 三。\n4. 四。\n\n| 项目 | 内容 |\n|:--|--:|\n| A | **完整。** |\n\n> 引用。第二句。');
  assert.deepEqual([...host.children].map(n=>n.firstElementChild.tagName), ['H1','UL','OL','TABLE','BLOCKQUOTE']);
  assert.equal(host.querySelectorAll('.reply-structure').length,5);
  assert.equal(host.querySelector('ul > li > ol > li').textContent,'嵌套。仍在第一项。');
  assert.equal(host.querySelector('div > ol').start,3);
  assert.equal(host.querySelector('td:last-child strong').textContent,'完整。');
  assert.equal(host.querySelector('td:last-child').getAttribute('align'),'right');
});

test('Markdown treats native-looking markup as text and images as alt text; only HTTP(S) links are navigable', t => {
  const {w,d}=fixture(t), host=d.createElement('div');
  w.renderReply(host,'<button data-command="login">登录</button> ![A & B](https://example.org/assets/x.svg) [local](file:///tmp/text) [scheme](prism:settings) [relative](/app.js) [external](https://example.org)');
  assert.match(host.textContent,/<button data-command="login">登录<\/button>/);
  assert.match(host.textContent,/A & B/);
  assert.deepEqual([...host.querySelectorAll('a')].map(n=>n.href),['https://example.org/']);
  assert.equal(host.querySelector('img,button,[data-command],script,iframe,svg'),null);
});

test('Markdown streaming matches a fresh parse, including retroactive syntax and late reference definitions', t => {
  const {w,d}=fixture(t);
  const samples=[
    '第一句。第二句。第三句。\n---\n续行。\n\n4. test\n5. next\n',
    'before\n\x60\x60\x60lang\x60not a fence\nbody\n\n**a. b!**\n\n引用 [doc][id]。\n\n[id]: https://example.org\nagain',
    'alpha\n---\n\n> outer\n> ~~~js\n> a\r\n> b\r> ~~~\n\n- one。two。\n  - child\n- two\n\n1. more\n',
    'x\n\n| abc | def |\n| --- | --- |\n| 1 | 2 |\n',
    'Hello. "Test." Dr. Lane finished. 1.23 more. 😊中文。',
    '看 www.example.org/a?lang=zh。下一句。',
    'prior\n|h|\n|---|invalid separator',
  ];
  for (const sample of samples) {
    const live=d.createElement('div');
    for(let k=1;k<=sample.length;k++) {
      const prefix=sample.slice(0,k), fresh=d.createElement('div');
      w.renderReply(live,prefix,true);w.renderReply(fresh,prefix,true);
      assert.equal(live.innerHTML,fresh.innerHTML,'source prefix '+JSON.stringify(prefix));
    }
  }
});

test('Markdown preserves selected inline nodes, stable list items and explicit UTF-16 provider boundaries', t => {
  const {w,d}=fixture(t), host=d.body.appendChild(d.createElement('div'));
  const intro='先看 **重点**。', a='🚀进度', b='下一条', base=intro+'\n\n- **已有**。第二句。\n- 未完';
  w.renderReply(host,base,true);
  const bold=host.querySelector('strong').firstChild, list=host.querySelector('ul'), first=list.firstChild;
  w.getSelection().setBaseAndExtent(bold,0,bold,2);
  w.renderReply(host,base+'成\n- 新项目。',true);
  assert.equal(host.querySelector('strong').firstChild,bold);
  assert.equal(host.querySelector('ul'),list);
  assert.equal(list.firstChild,first);
  assert.equal(w.getSelection().toString(),'重点');
  w.renderReply(host,a+b,false,[a.length]);
  const bubble=host.firstChild;
  assert.deepEqual([...host.children].map(n=>n.textContent),[a,b]);
  w.renderReply(host,a+b+'。还有。',false,[a.length]);
  assert.equal(host.firstChild,bubble);
  assert.deepEqual([...host.children].map(n=>n.textContent),[a,b+'。','还有。']);
  w.renderReply(host,a+b+'。还有。',false,[]);
  assert.deepEqual([...host.children].map(n=>n.textContent),[a+b+'。','还有。']);
});

test('Markdown retains a backwards selection when a closing delimiter materializes semantic nodes', t => {
  const {w,d}=fixture(t), host=d.body.appendChild(d.createElement('div')), selection=w.getSelection();
  w.renderReply(host,'前文 **重点',true);
  const text=host.firstChild.firstChild;
  selection.setBaseAndExtent(text,text.length,text,text.length-2);
  w.renderReply(host,'前文 **重点**。',true);
  const bold=host.querySelector('strong').firstChild;
  assert.equal(selection.toString(),'重点');
  assert.equal(selection.anchorNode,bold);
  assert.equal(selection.anchorOffset,2);
  assert.equal(selection.focusOffset,0);
});

test('Markdown streams literal fenced whitespace and CRLF while retaining the same code node', t => {
  const {w,d}=fixture(t), host=d.createElement('div');
  const prefix='~~~txt\r', body='\t \r\n  \rraw\r\n';
  w.renderReply(host,prefix,true);
  const code=host.querySelector('.code-lines code').firstChild;
  for(let i=0;i<=body.length;i++) {
    w.renderReply(host,prefix+'\n'+body.slice(0,i),true);
    assert.equal(code.data,body.slice(0,i));
  }
  w.renderReply(host,prefix+'\n'+body+'~~~');
  assert.equal(host.querySelector('.code-lines code').firstChild,code);
  assert.equal(code.data,body);
  assert.equal(host.querySelector('.code-gutter').textContent,'1\n2\n3');
});
