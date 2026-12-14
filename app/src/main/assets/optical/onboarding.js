'use strict';
(() => {
  const root = $('onboarding'), html = document.documentElement;
  const steps = ['lit', 'appearance', 'providers', 'permissions'];
  const tick = '<svg class="ob-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="m5 12 4.5 4.5L19 7"/></svg>';
  const arrow = '<svg class="ob-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 12h16m-7-7 7 7-7 7"/></svg>';
  const mark = '<svg viewBox="0 0 212 136" aria-hidden="true"><use href="#brand-prism-mark"/></svg>';
  const skip = '<button class="ob-skip" data-ob="skip">跳过</button>';
  let step, page, provider, disposeIntro, celebration, gesture, replay = false, limit, connecting;
  let stopTrackingBrand;
  const field = selector => page.querySelector(selector);

  function remember(value) {
    step = root.dataset.step = value;
    nativeAction('onboarding',{step:value,provider:provider?.id || ''});
    reportOverlay();
  }

  function shell(index, title, content, subtitle) {
    const meter = [1,2,3].map(i=>'<i class="'+(i===index?'active':i<index?'filled':'')+'"></i>').join('');
    return '<header class="ob-head"><button data-ob="back" aria-label="上一步">'+
      '<svg class="ob-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="m14.5 5-7 7 7 7"/></svg></button>'+
      '<span class="ob-meter" role="img" aria-label="第 '+index+' 项，共 3 项">'+meter+'</span>'+skip+'</header>'+
      '<div class="ob-scroll"><div class="ob-title-block"><h1 tabindex="-1">'+escapeHtml(title)+'</h1>'+
      (subtitle?'<p class="ob-subtitle">'+escapeHtml(subtitle)+'</p>':'')+'</div>'+content+'</div>'+
      '<footer class="ob-foot"><p role="status"></p><button data-ob="'+(index===3?'finish':'next')+'">'+
      (index===3?'完成设置':'下一步')+arrow+'</button></footer>';
  }

  function options(action, label, items) {
    return '<h2>'+label+'</h2><div class="ob-options ob-card" role="group" aria-label="'+label+'">'+
      items.map(([key,text])=>{
        const preview=action==='theme'?renderMiniThemeScreen(key):'<span class="ob-aa" aria-hidden="true"><span>Aa</span></span>';
        return '<button class="ob-'+action+'-card" data-ob="'+action+'" data-value="'+key+'">'+preview+'<span>'+text+'</span></button>';
      }).join('')+'</div>';
  }

  function appearance() {
    const themes = [['system','跟随系统'],['light','雾白'],['dark','曜黑']];
    const sizes = [[0,'紧凑'],[1,'标准'],[2,'大字']];
    return shell(1,'个性化','<div class="ob-sample ob-card" role="group" aria-label="对话预览">'+
      '<div class="ob-sample-head" aria-hidden="true"><svg viewBox="-1 -1 191 47" fill="currentColor"><use href="#brand-wordmark"/></svg><span>就绪</span></div>'+
      '<span class="ob-sample-user">今天有什么安排？</span>'+
      '<div class="ob-sample-by">'+mark+'Prism</div>'+
      '<p>下午 3 点有一场会议。</p></div>'+options('theme','主题',themes)+options('size','对话字号',sizes),
      '选择适合你的光学材质与对话阅读字号');
  }

  function providerGroupHtml(title, list) {
    return '<h2>'+title+'</h2><div class="ob-card ob-providers pv-page">'+list.map(p=>
      '<button class="ob-row pv-row pv-'+p.icon+'" data-ob="provider" data-value="'+p.id+'">'+providerIcon(p)+
      '<span class="pv-row-name"><strong>'+(p.type==='oauth'?providerShortNames[p.id]:p.name)+'</strong>'+
      '<span class="ob-row-sub">'+providerDescriptions[p.id]+'</span></span>'+
      '<small class="pv-status on" hidden></small><i class="ws-chevron" aria-hidden="true"></i></button>'
    ).join('')+'</div>';
  }

  function providers() {
    if(!provider) return shell(2,'连接模型',
      providerGroupHtml('官方订阅',providerList.filter(p=>p.type==='oauth'))+
      providerGroupHtml('API 接口',providerList.filter(p=>p.type!=='oauth')),
      '使用官方订阅账号，或填入自有 API Key');
    limit=modelPageSize;
    return shell(2,provider.name,
      '<div class="ob-account ob-card pv-page pv-'+provider.icon+'">'+
      '<div class="ob-link" aria-hidden="true">'+mark+'<i><b></b></i>'+providerIcon(provider,'lg')+'</div>'+
      '<div class="ob-identity">'+providerIcon(provider)+'<strong>'+providerShortNames[provider.id]+'</strong>'+
      '<small class="pv-status on"></small></div>'+
      '<p class="ob-status" role="status"></p>'+
      '<button class="ob-connect pd-action" data-ob="connect"></button></div>'+
      '<ul class="ob-model-tips"><li>在对话中随时切换模型</li><li>按模型支持的档位调节推理强度</li></ul>'+
      '<div class="ob-models"><h2>新对话默认模型<button class="pd-fetch" data-ob="fetch">'+
      '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 12a8 8 0 1 1-2.34-5.66M20 4v5h-5"/></svg>'+
      '<span>获取模型</span></button></h2><div class="ob-card">'+
      '<input class="ob-query pd-search" type="search" aria-label="搜索模型名称或 ID" placeholder="搜索模型名称或 ID" autocomplete="off" spellcheck="false">'+
      '<div class="ob-list"></div></div></div>',providerDescriptions[provider.id]);
  }

  function modelConnected(choice) {
    return providerReady(choice.provider) && providerModels(choice.provider).some(id=>sameModel(choice,choice.provider,id));
  }

  function syncProviders() {
    const current = selectedChoice(), valid = modelConnected(current);
    updateText(field('footer p'),valid?'默认使用 '+modelChoice(current).name:'可稍后在「模型提供商」中连接');
    if(!provider){
      for(const btn of page.querySelectorAll('[data-ob=provider]')){
        const id=btn.dataset.value, pill=btn.querySelector('.pv-status');
        pill.hidden=!providerReady(id);
        updateText(pill,pill.hidden?'':providerStatus(providerById(id)));
      }
      return;
    }
    const id=provider.id, ready=providerReady(id), fetching=modelRequests.has(id);
    const gpt=id==='chatgpt', connect=field('.ob-connect'), fetch=field('[data-ob=fetch]');
    const busy=gpt?screen.busy:id==='gemini' && info.googleStatus?.startsWith('正在');
    const label=provider.type!=='oauth'?(ready?'管理连接':'配置连接'):
      gpt&&screen.login?'继续授权':ready?'重新登录':'使用个人账号登录';
    const account=field('.ob-account');
    account.classList.toggle('ob-connect-hero',!ready);
    account.classList.toggle('ob-linked-bar',ready);
    field('.ob-link').hidden=field('.ob-model-tips').hidden=ready;
    field('.ob-identity').hidden=!ready;
    updateText(field('.ob-identity .pv-status'),ready?providerStatus(provider):'');
    connect.classList.toggle('primary',!ready);
    updateText(connect,label);
    connect.disabled=!!busy&&!(gpt&&screen.login);
    fetch.disabled=!!busy||fetching;
    fetch.setAttribute('aria-busy',String(fetching));
    updateText(fetch.querySelector('span'),fetching?'获取中…':'获取模型');
    const message = id==='gemini'?info.googleStatus:gpt&&connecting===id&&!ready?screen.status:'';
    const hint = provider.type==='oauth'?'在官方页面登录并授权，再返回 Prism 选择模型。':
      id==='custom'?'选择协议，填写接口地址和 API Key 后获取模型。':'填入 API Key 后即可获取模型，也可以手动添加模型 ID。';
    updateText(field('.ob-status'),discoveryMessages.get(id)||message||(ready?'':hint));
    if(ready&&!valid)updateText(field('footer p'),'点选模型，设为新对话默认');
    field('.ob-models').hidden=!ready;
    if(!ready)return;
    const names=providerModels(id), query=field('.ob-query');
    query.hidden=names.length<8;
    if(query.hidden)query.value='';
    const matches=query.value?names.filter(m=>modelMatchesSearch(id,m,query.value)):names;
    const buttons=matches.slice(0,limit).map(m=>{
      const selected=sameModel(current,id,m);
      return '<button class="ob-row" data-ob="model" data-value="'+escapeHtml(m)+'" aria-pressed="'+selected+'">'+
        '<span>'+escapeHtml(modelDisplayName(id,m))+'</span>'+(selected?'<i class="pv-check">'+tick+'</i>':'')+'</button>';
    }).join('');
    setSlotHtml(field('.ob-list'), buttons ? buttons+(matches.length>limit?'<button class="pd-more" data-ob="more">更多模型</button>':'') :
      '<p class="ob-status">'+(query.value?'没有匹配的模型':'请获取模型后选择')+'</p>');
  }

  function syncPermissions() {
    const progress=permissionProgress(permissionGroups());
    const {required,ready,total,done,lit,permissions}=progress;
    updateText(field('footer p'),!ready?'':lit?'必需权限已就绪':'可稍后在「权限管理」中补齐');
    const panel=field('.ob-perms');
    // Reuse controls after a trip to system settings, including the focused row and spectrum.
    const layout=JSON.stringify(required.map(g=>g.rows?.map(p=>p.key)));
    if(panel.dataset.layout!==layout){
      panel.dataset.layout=layout;
      panel.innerHTML=permissionOverview(required,false)+required.filter(g=>g.rows?.length).map(group=>
        '<h2>'+group.name+'</h2><div class="pm-card pm-'+group.tone+'">'+group.rows.map(p=>
          permissionRow(p.key,p.name,'data-ob="permission" data-value="'+escapeHtml(p.key)+'"',
            '<span class="pm-state"></span>'+permissionChevron)
        ).join('')+'</div>').join('');
    }
    if(ready)syncPermissionOverview(panel.querySelector('.pm-hero'),progress,lit?progress.title:'还差 '+(total-done)+' 项必需权限');
    panel.querySelectorAll('[data-ob=permission]').forEach((button,i)=>{
      const p=permissions[i], pill=button.querySelector('.pm-state');
      const pending=p.key==='a11y'&&['等待系统连接','请查看系统授权'].includes(p.state);
      button.disabled=!!p.granted;
      updateText(button.querySelector('strong'),p.name);
      updateText(pill,p.granted?(p.state||'已允许'):pending?p.state:'去开启');
      pill.classList.toggle('need',!p.granted);
    });
  }

  function refresh(){
    if(step==='celebrating'&&motionReduced())close();
    else if(step==='appearance'){
      for(const btn of page.querySelectorAll('[data-value]')){
        const value=btn.dataset.ob==='theme'?info.theme:String(info.chatSize??1);
        btn.setAttribute('aria-pressed',String(btn.dataset.value===value));
      }
    } else if(step==='providers') syncProviders();
    else if(step==='permissions') syncPermissions();
  }

  function show(value,detail=null,direction=-1){
    const previous=page, oldDispose=disposeIntro;
    gesture=disposeIntro=null;
    provider=detail;
    root.hidden=false;
    html.dataset.setup=value;
    page=document.createElement('section');
    const current=page;
    page.className='ob-page';
    root.prepend(page);
    remember(value);
    if(value==='intro'||value==='lit'){
      page.classList.add('ob-intro');
      page.innerHTML=skip;
      function illuminated(){
        if(page!==current)return;
        current.classList.add('ob-lit');
        nativeAction('onboarding',{step:'lit'});
      }
      disposeIntro=PrismIntro.mount(page,{
        lit:value==='lit', next:advance,
        onLight:()=>remember('lighting'),
        onIlluminated:illuminated,
        onReady(){
          if(page!==current)return;
          page.classList.add('ob-lit');
          if(step!=='lit') remember('lit');
        }
      });
    }else{
      page.innerHTML=value==='appearance'?appearance():value==='providers'?providers():
        shell(3,'运行权限','<div class="ob-perms"></div>','开启无障碍后，Prism 可以读取屏幕并代你操作。');
      refresh();
      field('h1').focus({preventScroll:true});
    }
    if(previous){
      previous.inert=true;
      const remove=()=>{oldDispose?.();previous.remove();};
      if(page.animate&&!motionReduced()){
        const timing={duration:280,easing:'cubic-bezier(.2,.68,.24,1)'};
        previous.getAnimations().forEach(a=>a.cancel());
        previous.animate([{transform:previous.style.transform||'none'},{transform:'translateX('+direction*48+'px)',opacity:0}],timing).finished.then(remove,remove);
        page.animate([{transform:'translateX('+direction*-48+'px)',opacity:.2},{transform:'none',opacity:1}],timing);
      }else remove();
    }
    syncModalLayers();
  }

  function close(){
    clearTimeout(celebration);
    stopTrackingBrand?.();
    stopTrackingBrand=null;
    delete html.dataset.setupFinale;
    disposeIntro?.();
    disposeIntro=gesture=provider=page=connecting=null;
    root.replaceChildren();
    root.hidden=true;
    delete html.dataset.setup;
    syncModalLayers();
    if(step==='celebrating'){step=root.dataset.step='done';reportOverlay();}
    else remember('done');
    scheduleDrawerPreparation();
  }

  function placeWelcome(welcome) {
    const viewport=$('viewport');
    function align(){
      const bounds=viewport.querySelector('.hero-logo-wrap')?.getBoundingClientRect();
      const shared=!!bounds?.width;
      welcome.classList.toggle('ob-shared-brand',shared);
      if(!shared)return;
      const overlay=root.getBoundingClientRect();
      welcome.style.setProperty('--brand-x',(bounds.left+bounds.width/2-overlay.left)+'px');
      welcome.style.setProperty('--brand-y',(bounds.top-overlay.top)+'px');
      welcome.style.setProperty('--brand-width',bounds.width+'px');
      welcome.style.setProperty('--brand-height',bounds.height+'px');
    }
    align();
    // Native insets, the composer and an incoming conversation can change the destination.
    const resize=window.ResizeObserver&&new ResizeObserver(align);
    resize?.observe(viewport);
    resize?.observe(root);
    const content=new MutationObserver(align);
    content.observe(viewport,{childList:true});
    return ()=>{resize?.disconnect();content.disconnect();};
  }

  function landOnHome(){
    if(motionReduced()||document.hidden)return close();
    html.dataset.setupFinale='landing';
    celebration=setTimeout(close,840);
  }

  function celebrate(){
    if(motionReduced())return close();
    // Commit before the animation so process death never repeats setup.
    remember('done');
    step=root.dataset.step='celebrating';
    reportOverlay();
    const ready=modelConnected(selectedChoice())&&permissionProgress(permissionGroups()).lit;
    const message=ready?'一切已就绪，开始你的第一条指令':'未完成的项目可在全部设置中补齐';
    html.dataset.setupFinale='welcome';
    page.innerHTML=skip+'<div class="ob-welcome" role="status"><div class="ob-burst" aria-hidden="true">'+
      '<svg viewBox="0 0 512 136"><use href="#brand-color-lockup"/></svg></div>'+
      '<div class="ob-finale-copy"><h1>欢迎使用 Prism</h1><p class="ob-subtitle">'+message+'</p></div></div>';
    page.classList.add('ob-end');
    page.getAnimations?.().forEach(animation=>animation.cancel());
    syncModalLayers();
    stopTrackingBrand=placeWelcome(field('.ob-welcome'));
    const burst=field('.ob-burst');
    const colors=['#ef5463','#f59346','#f8cd4b','#63bc73','#27bdbb','#5b82ed','#ad78ed'];
    for(let i=0;i<48;i++){
      const bit=document.createElement('i');
      // Keep the lower arc open for the welcome text.
      const angle=Math.PI*(.92+1.16*((i*.618)%1)), radius=24+Math.random()*38;
      bit.className='ob-paper';
      bit.style.cssText='--x:'+Math.cos(angle)*radius+'vmin;--y:'+Math.sin(angle)*radius+'vmin;--spin:'+i*19+'deg;color:'+colors[i%7]+
        ';animation-delay:'+i*2+'ms';
      burst.append(bit);
    }
    celebration=setTimeout(landOnHome,1080);
  }

  function advance(){
    if(step==='celebrating')close();
    else if(step==='permissions')celebrate();
    else show(steps[Math.max(0,steps.indexOf(step))+1]);
  }
  function goBack(){
    if(root.hidden)return false;
    if(step==='celebrating'||step==='intro')close();
    else if(provider)show('providers',null,1);
    else show(steps[steps.indexOf(step)-1]||'intro',null,1);
    return true;
  }
  window.PrismSetup={
    refresh,back:goBack, handlesBack:()=>!root.hidden&&(step!=='intro'||replay),
    replay(){replay=true;show('intro');}
  };

  root.addEventListener('click',event=>{
    const button=event.target.closest('[data-ob]');
    if(!button||!page?.contains(button)||button.disabled)return;
    const {ob,value}=button.dataset;
    switch(ob){
      case 'back':goBack();break;
      case 'next':case 'skip':case 'finish':advance();break;
      case 'theme':nativeAction('theme',{value});break;
      case 'size':nativeAction('runOption',{key:'chat_size',value:Number(value)});break;
      case 'provider':show('providers',providerById(value));break;
      case 'connect':
        connecting=provider.id;
        discoveryMessages.delete(connecting);
        if(provider.type==='oauth')nativeAction(connecting==='chatgpt'?'login':'googleLogin');
        else nativeAction('providerConfig',{provider:connecting});
        break;
      case 'fetch':requestProviderModels(provider);refresh();break;
      case 'more':limit+=modelPageSize;refresh();break;
      case 'model':if(providerReady(provider.id))actOnModel(provider,value,true);break;
      case 'permission':nativeAction('permission',{key:value});break;
    }
  });
  root.addEventListener('input',event=>{
    if(event.target.matches('.ob-query')){limit=modelPageSize;refresh();}
  });
  // WebView can swallow the next tap after a fling. Deliver that tap once.
  let swipedAt=-Infinity, tap, consumed=null;
  const canSwipe=dx=>dx<0 ? step!=='permissions' : step!=='lit';
  document.addEventListener('pointerdown',()=>{consumed=tap=null;},true);
  document.addEventListener('click',e=>{
    if(consumed===null||!e.detail||(e.pointerId>0&&e.pointerId!==consumed))return;
    consumed=null;e.preventDefault();e.stopImmediatePropagation();
  },true);
  root.addEventListener('pointerdown',e=>{
    if(!e.isPrimary){gesture=null;page.style.transform='';return;}
    const btn=e.target.closest('button');
    if(btn&&e.pointerType==='touch'&&performance.now()-swipedAt<800)
      tap={id:e.pointerId,x:e.clientX,y:e.clientY,btn};
    if(!steps.includes(step)||e.target.closest('input,[data-ob]'))return;
    gesture={id:e.pointerId,x:e.clientX,y:e.clientY};
  });
  root.addEventListener('pointermove',e=>{
    if(tap&&Math.hypot(e.clientX-tap.x,e.clientY-tap.y)>9)tap=null;
    if(gesture?.id!==e.pointerId)return;
    const dx=e.clientX-gesture.x,dy=e.clientY-gesture.y;
    if(!gesture.drag){
      if(Math.max(Math.abs(dx),Math.abs(dy))<10)return;
      if(Math.abs(dx)<1.4*Math.abs(dy)||!canSwipe(dx)){gesture=null;return;}
      gesture.drag=true;
      root.setPointerCapture?.(e.pointerId);
    }
    if(!motionReduced())page.style.transform='translateX('+40*Math.tanh(dx/110)+'px)';
  });
  function endSwipe(e){
    if(tap?.id===e.pointerId){
      const hit=tap;tap=null;
      if(e.type==='pointerup'&&page?.contains(hit.btn)&&Math.hypot(e.clientX-hit.x,e.clientY-hit.y)<=9){
        consumed=e.pointerId;
        hit.btn.click();
      }
    }
    if(gesture?.id!==e.pointerId)return;
    // Touch initially captures the child. Its loss bubbles when root takes over.
    if(e.type==='lostpointercapture'&&e.target!==root)return;
    const {x,drag}=gesture;
    gesture=null;
    if(!drag)return;
    swipedAt=performance.now();
    const dx=e.clientX-x;
    if(e.type==='pointerup'&&Math.abs(dx)>=54&&canSwipe(dx)){
      if(dx<0)advance();else goBack();
    }else{
      if(!motionReduced())page.animate?.([{transform:page.style.transform},{transform:'none'}],{duration:180});
      page.style.transform='';
    }
  }
  for(const event of ['pointerup','pointercancel','lostpointercapture'])root.addEventListener(event,endSwipe);
  const initial=html.dataset.setup;
  if(initial)show(initial,initial==='providers'?providerById(new URLSearchParams(location.search).get('provider')):null);
})();
