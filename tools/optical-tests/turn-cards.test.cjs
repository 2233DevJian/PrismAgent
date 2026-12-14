const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { JSDOM } = require('jsdom');

const assets = path.resolve(__dirname, '../../app/src/main/assets/optical');
const read = name => fs.readFileSync(path.join(assets, name), 'utf8');
function chat(t) {
  const dom = new JSDOM(read('index.html'), {runScripts:'dangerously', pretendToBeVisual:true});
  t.after(() => dom.window.close());
  const w = dom.window, d = w.document, sent = [];
  w.matchMedia = () => ({matches:false, addEventListener() {}});
  w.setInterval = () => 0;
  for (const script of d.querySelectorAll('script[src]'))
    vm.runInContext(read(script.getAttribute('src')), dom.getInternalVMContext());
  const port = {postMessage: msg => sent.push(JSON.parse(msg))};
  w.dispatchEvent(new w.MessageEvent('message', {data:'prism-port', ports:[port]}));
  const receive = (type, data) => port.onmessage({data:JSON.stringify({type, data})});
  const run = task => receive('screen', {busy:task.phase==='RUNNING', status:'正在执行', task});
  return {w, d, sent, receive, run};
}

const task = {id:'turn-cards', prompt:'原始请求', followUp:'', attempt:1, phase:'RUNNING', label:'执行中',
  provider:'custom', model:'model-a', turnStartedAt:1000, steps:[], previous:[], reply:''};
const step = {tool:'list_task_files', desc:'查看任务文件', at:1122};
const buttons = group => [...group.querySelectorAll('.trace-head')];
const open = button => button.getAttribute('aria-expanded')==='true';

test('structured questions support choices and text while memory deletion uses a separate confirmation', t=>{
  const {d,run,sent}=chat(t);
  const waiting={...task,phase:'INPUT',inputRequest:{questions:[
    {question:'选一项',options:['A','B'],multiple:false},
    {question:'选格式',options:['TXT','PDF'],multiple:true}
  ]}};
  run(waiting);
  const form=d.querySelector('form.answer-request');
  const choices=form.querySelectorAll('.answer-choice');
  for(const btn of choices)btn.click();
  form.querySelectorAll('textarea')[1].value='附原图';
  run({...waiting,note:'等你选择'});
  assert.equal(d.querySelector('form.answer-request'),form);
  form.querySelector('[type=submit]').click();
  assert.equal(sent.at(-1).action,'send');
  assert.equal(sent.at(-1).value,'1. B\n2. TXT、PDF、附原图');
  run({...waiting,inputRequest:{removeMemory:{title:'旧偏好',summary:'<b>原文</b>'},shared:true}});
  assert.ok(!d.querySelector('.answer-request b'));
  assert.match(d.querySelector('.answer-request').textContent,/共享记忆/);
  assert.ok(!sent.some(x=>x.action==='deleteMemory'));
  d.querySelector('[data-command=deleteMemory]').click();
  assert.deepEqual([sent.at(-1).action,sent.at(-1).id,sent.at(-1).attempt],['deleteMemory',task.id,1]);
});

test('restored chat headers and composer use subscription display names without rewriting message content or third-party IDs', t=>{
  const {d,run}=chat(t);
  const raw='gemini-4-neon-high';
  const previous=[
    {input:'一',output:'完成',provider:'chatgpt',model:'gpt-6.1-terra'},
    {input:'二',output:'完成',provider:'gemini',model:'gemini-4-hydrogen-medium'},
    {input:'三',output:'完成',provider:'custom',model:raw},
  ];
  run({...task,provider:'gemini',model:raw,previous,attempt:4,followUp:'继续',reply:raw});
  const names=[...d.querySelectorAll('.sig-model-name')].map(el=>el.textContent);
  assert.deepEqual(names,['GPT 6.1 Terra','Gemini 4 Hydrogen',raw,'Gemini 4 Neon']);
  assert.equal(d.querySelector('#dock-model-label').textContent,'Gemini 4 Neon');
  assert.match(d.querySelector('#dock-model-btn').getAttribute('aria-label'),/Gemini 4 Neon/);
  assert.equal([...d.querySelectorAll('.reply-bubble')].at(-1).textContent,raw);
});

test('a later official catalog updates current and archived model labels in place', t=>{
  const {d,receive,run}=chat(t);
  const raw='gpt-6.1-terra';
  run({...task,provider:'chatgpt',model:raw,attempt:2,reply:'第二次回答',
    previous:[{input:'首问',output:'第一段回答',provider:'chatgpt',model:raw}]});
  const labels=[...d.querySelectorAll('.sig-model-name')];
  const replies=[...d.querySelectorAll('.reply-bubble')];
  assert.deepEqual(labels.map(node=>node.textContent),['GPT 6.1 Terra','GPT 6.1 Terra']);
  const display='GPT 6.1 Terra Pro';
  receive('info',{catalog:{selected:{provider:'chatgpt',model:raw},providers:{
    chatgpt:{models:[raw],displayNames:{[raw]:display}},
  }}});
  assert.deepEqual(labels.map(node=>[node.textContent,node.title]),[[display,display],[display,display]]);
  assert.deepEqual([...d.querySelectorAll('.reply-bubble')],replies);
  assert.equal(d.querySelector('#dock-model-label').textContent,display);
});

test('custom aliases follow the recorded endpoint and protocol across current and archived turns', t=>{
  const {d,receive,run}=chat(t);
  const model='shared/model', address='https://example.test/v1', apiRoute='openai|'+address;
  const choice={provider:'custom',model};
  const updateAlias=displayName=>receive('info',{catalog:{selected:choice,slots:[choice,null,null],providers:{
    custom:{configured:true,protocol:'openai',address,models:[model],options:{[model]:{displayName}}},
  }}});
  const previous=[apiRoute,'anthropic|'+address,'openai|https://other.test/v1'].map(route=>({
    ...choice,apiRoute:route,input:'继续',output:model,
  }));
  run({...task,...choice,apiRoute,attempt:4,previous,reply:model});
  const labels=[...d.querySelectorAll('.sig-model-name')];
  for(const alias of ['我的模型','新名称']){
    updateAlias(alias);
    assert.deepEqual(labels.map(node=>node.textContent),[alias,model,model,alias]);
    assert.equal(d.querySelector('#dock-model-label').textContent,alias);
    assert.ok([...d.querySelectorAll('.reply-bubble')].every(node=>node.textContent===model));
  }
});

test('switching an existing task changes only the next turn after native readback', t=>{
  const {d,sent,receive,run}=chat(t);
  const original={provider:'chatgpt',model:'gpt-6.1-terra'};
  const next={provider:'custom',model:'org/actual-id'};
  const address='https://example.test/v1', apiRoute='openai|'+address, displayName='工作助手';
  receive('info',{reduceMotion:true,catalog:{selected:original,slots:[original,next,null],providers:{
    chatgpt:{models:[original.model]},
    custom:{configured:true,protocol:'openai',address,models:[next.model],options:{[next.model]:{displayName}}},
  }}});
  const completed={...task,...original,phase:'COMPLETED',attempt:2,reply:'当前答复',
    previous:[{...original,input:'首问',output:'早期答复'}]};
  run(completed);
  const dock=d.querySelector('#dock-model-btn'), label=d.querySelector('#dock-model-label');
  dock.click();
  const options=[...d.querySelectorAll('.model-opt')];
  assert.equal(options[1].querySelector('.model-opt-name').textContent.trim(),displayName);
  options[1].click();
  const action=sent.findLast(event=>event.action==='taskModel');
  assert.deepEqual([action?.id,action?.attempt,action?.provider,action?.model],
    [completed.id,completed.attempt,next.provider,next.model]);
  assert.ok(!sent.some(event=>event.action==='providerSelect'||event.action==='agentProfile'));
  assert.equal(label.textContent,'GPT 6.1 Terra');
  run({...completed,nextModel:{...next,apiRoute}});
  assert.equal(label.textContent,displayName);
  assert.deepEqual([...d.querySelectorAll('.sig-model-name')].map(node=>node.textContent),
    ['GPT 6.1 Terra','GPT 6.1 Terra']);
  if(dock.getAttribute('aria-expanded')==='false')dock.click();
  assert.equal(d.querySelector('.model-opt[aria-selected=true] .model-opt-name').textContent.trim(),displayName);
  assert.equal(d.querySelector('#depth-panel [role=slider]'),null);
  run(completed);
  assert.equal(label.textContent,'GPT 6.1 Terra');
});

test('the conversation picker can select an unpinned model and rejects a stale task', t=>{
  const {d,sent,receive,run}=chat(t);
  const address='https://example.test/v1', apiRoute='openai|'+address;
  const current={provider:'custom',model:task.model}, unpinned='org/non-dock';
  const options={[unpinned]:{displayName:'备用模型'}};
  receive('info',{reduceMotion:true,catalog:{selected:current,slots:[current,null,null],providers:{
    custom:{configured:true,protocol:'openai',address,models:[task.model,unpinned],options},
  }}});
  const completed={...task,apiRoute,phase:'COMPLETED',reply:'完成'};
  run(completed);
  function openPicker(){
    d.querySelector('#dock-model-btn').click();
    [...d.querySelectorAll('#model-popover button')].find(btn=>btn.textContent.trim()==='全部模型').click();
    return d.querySelector('.provider-picker [data-model="'+unpinned+'"]');
  }
  const button=openPicker();
  assert.equal(button.textContent.trim(),'备用模型');
  button.click();
  const requests=()=>sent.filter(event=>event.action==='taskModel');
  const action=requests().at(-1);
  assert.deepEqual([action.id,action.attempt,action.model,action.provider,action.apiRoute],
    [task.id,task.attempt,unpinned,'custom',apiRoute]);
  assert.ok(!sent.some(event=>['providerSelect','providerSlot','providerUse'].includes(event.action)));
  const staleButton=openPicker();
  run({...completed,id:'other-task'});
  staleButton.click();
  assert.equal(requests().length,1);
});

test('restored turns retain their own model, progress, recorded tools and unavailable legacy fields', t => {
  const {d, run} = chat(t);
  const previous = [
    {input:'原始请求', output:'有调用', phase:'COMPLETED', label:'已交付', provider:'custom', model:'model-b',
      lastStep:'核验输出', note:'完成核对', steps:[step], turnStartedAt:200, turnEndedAt:3200},
    {input:'再算一次', output:'无调用', phase:'COMPLETED', steps:[]},
    {input:'旧版', output:'只有正文'},
  ];
  run({...task, attempt:4, previous, followUp:'继续', turnStartedAt:9000, reply:'新回复'});
  const groups = [...d.querySelectorAll('.conversation-turn')];
  assert.deepEqual([...d.querySelectorAll('.user-bubble')].map(el=>el.textContent), ['原始请求','再算一次','旧版','继续']);
  assert.deepEqual(groups.map(el=>el.querySelector('.sig-model-name').textContent), ['model-b','model-a','model-a','model-a']);
  assert.deepEqual(groups.map(el=>el.querySelector('.prism-live-slot').classList.contains('is-active')), [false,false,false,true]);
  assert.deepEqual(groups.map(el=>buttons(el).map(open)), [[false,false],[false,false],[false,false],[true,true]]);
  assert.equal(groups[0].querySelector('.sig-elapsed').textContent, '00:03');
  assert.ok(groups[1].querySelector('.sig-elapsed').hidden);
  assert.equal(groups[0].querySelector('.step-tool').textContent, step.tool);
  assert.equal(groups[0].querySelector('.plan-text').textContent, '核验输出');
  assert.equal(groups[0].querySelector('.refract-label').textContent, '完成核对');
  assert.match(groups[1].querySelector('.trace-empty').textContent, /本轮未调用/);
  assert.match(groups[2].querySelector('.trace-empty').textContent, /未保存/);
  assert.match(groups[2].querySelector('.plan-text').textContent, /未保存/);
  assert.equal(groups[2].querySelector('.trace-step'), null);
  assert.match(groups[3].querySelector('.trace-empty').textContent, /尚未调用/);
  buttons(groups[0])[0].click();
  buttons(groups[1])[1].click();
  buttons(groups[3])[0].click();
  assert.deepEqual(groups.map(el=>buttons(el).map(open)), [[true,false],[false,true],[false,false],[false,true]]);
  const ids=[...d.querySelectorAll('#viewport [id]')].map(el=>el.id);
  assert.equal(new Set(ids).size, ids.length);
});

test('continuing a turn preserves reply selection, copy acknowledgement, fold state and scroll', t => {
  const {w, d, sent, receive, run} = chat(t);
  const fence=String.fromCharCode(96).repeat(3);
  const reply='第一段\n'+fence+'js\nalert(1)\n'+fence;
  const previous=[{input:'',output:reply,phase:'COMPLETED',steps:[step],turnStartedAt:1000,turnEndedAt:8000,
    replyBreaks:[3]}];
  const delivered={...task,phase:'COMPLETED',label:'已交付',steps:[step],reply,replyBreaks:[3],turnEndedAt:8000};
  const forwarded=[];
  const renderReply=w.renderReply;
  w.renderReply=(host,value,streaming,breaks)=>{
    forwarded.push([value,streaming,Array.from(breaks||[])]);
    return renderReply(host,value,streaming,breaks);
  };
  run(delivered);
  const group=d.querySelector('.current-turn');
  const firstText=group.querySelector('.agent-answer').firstChild;
  const selection=w.getSelection();
  selection.setBaseAndExtent(firstText,0,firstText,1);
  buttons(group)[1].click();
  const copy=group.querySelector('.code-copy');
  copy.click();
  const request=sent.find(x=>x.action==='copy');
  assert.equal(request.value,'alert(1)\n');
  const vp=d.getElementById('viewport');
  Object.defineProperties(vp,{scrollHeight:{value:1000},clientHeight:{value:240}});
  vp.scrollTop=63;
  const next={...task,attempt:2,previous,turnStartedAt:9000,followUp:'追问',reply:'ABCD',replyBreaks:[2]};
  run(next);
  run({...next,reply:'ABCDE'});
  assert.equal(d.querySelector('.historical-turn'),group);
  assert.equal(group.querySelector('.agent-answer').firstChild,firstText);
  assert.equal(selection.toString(),'第');
  assert.equal(vp.scrollTop,63);
  assert.equal(open(buttons(group)[1]),false);
  assert.equal(open(buttons(d.querySelector('.current-turn'))[1]),true);
  assert.equal(group.querySelector('#task-answer'),null);
  assert.equal(group.querySelector('.streaming-reply'),null);
  assert.ok(d.querySelector('#task-answer.streaming-reply'));
  assert.deepEqual(forwarded,[[reply,false,[3]],[reply,false,[3]],['ABCD',true,[2]],['ABCDE',true,[2]]]);
  receive('copyResult',{requestId:request.requestId,ok:true});
  assert.match(copy.textContent,/已复制/);
  receive('files',{pending:[],items:[{kind:'artifact',fileId:'a'.repeat(64),name:'结果.txt',mime:'text/plain',bytes:15,path:'结果.txt'}]});
  assert.equal(group.querySelector('.artifact-card'),null);
  assert.ok(d.querySelector('.current-turn .artifact-card'));
});

test('dropping the oldest retained turn preserves the selected surviving turn and intentional repeated prompts', t => {
  const {w,d,run} = chat(t);
  const first={input:'',output:'旧回复',turnStartedAt:100};
  const second={input:'原始请求',output:'重复请求的回复',turnStartedAt:200};
  const third={input:'第三问',output:'第三答',steps:[],turnStartedAt:300};
  run({...task,attempt:3,previous:[first,second],turnStartedAt:300,followUp:third.input,reply:third.output});
  const selected=d.querySelectorAll('.conversation-turn')[1];
  const text=selected.querySelector('.agent-answer').firstChild;
  w.getSelection().setBaseAndExtent(text,0,text,2);
  run({...task,attempt:4,previous:[second,third],turnStartedAt:400,followUp:'第四问'});
  assert.equal(d.querySelector('.conversation-turn'),selected);
  assert.equal(w.getSelection().toString(),'重复');
  assert.deepEqual([...d.querySelectorAll('.user-bubble')].map(e=>e.textContent),['原始请求','原始请求','第三问','第四问']);
  assert.equal(d.querySelectorAll('#live-prism-slot').length,1);
});

test('a failed tool and its successful retry remain separate accessible entries in the same turn', t => {
  const {d,run} = chat(t);
  const failed = {...step,ok:false};
  run({...task,steps:[failed]});
  assert.match(d.querySelector('#task-tools .sub').textContent,/未成功/);
  const previous = [{input:'',output:'旧版',model:'fallback',modelKnown:false,turnStartedAt:500}];
  run({...task,attempt:2,previous,steps:[failed,{...step,ok:true}]});
  const entries = [...d.querySelectorAll('#task-tools .trace-step')];
  assert.equal(entries.length,2);
  assert.ok(entries[0].classList.contains('failed'));
  assert.ok(entries[0].querySelector('.step-node.failed'));
  const result = entries[0].querySelector('.step-result');
  assert.equal(result.textContent,'未成功');
  assert.equal(result.closest('[aria-hidden="true"],[hidden]'),null);
  assert.equal(entries[1].classList.contains('failed'),false);
  assert.equal(entries[1].querySelector('.step-result'),null);
  assert.doesNotMatch(d.querySelector('#task-tools .sub').textContent,/未成功/);
  assert.equal(d.querySelector('.historical-turn .sig-model-name').textContent,'模型未记录');
  run({...task,attempt:2,modelKnown:false,previous:[{input:'',output:'旧版',turnStartedAt:500}]});
  assert.deepEqual([...d.querySelectorAll('.sig-model-name')].map(el=>el.textContent),['模型未记录','模型未记录']);
});
