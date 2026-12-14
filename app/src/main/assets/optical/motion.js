'use strict';

const slideDuration = 280;
const slideEasing = 'cubic-bezier(.32,.15,.28,1)';
document.documentElement.style.setProperty('--slide-duration', slideDuration+'ms');
document.documentElement.style.setProperty('--slide-easing', slideEasing);

// When an action reverses an unfinished transition, start at the displayed position.
const uiAnimations=new Map();
function stopUiMotion(node){
  const animation=uiAnimations.get(node);
  if(!animation)return;
  animation.onfinish=null;animation.cancel();uiAnimations.delete(node);
}
function tweenUi(node,from,to,duration,done,easing='cubic-bezier(.2,.72,.2,1)'){
  if(uiAnimations.has(node)){
    const style=getComputedStyle(node);
    from=Object.fromEntries(Object.keys(to).map(key=>[key,style[key]||from[key]]));
    stopUiMotion(node);
  }
  Object.assign(node.style,to);
  if(!duration||motionReduced()||!node.animate){done?.();return;}
  const animation=node.animate([from,to],{duration,easing});
  uiAnimations.set(node,animation);
  animation.onfinish=()=>{
    if(uiAnimations.get(node)!==animation)return;
    uiAnimations.delete(node);done?.();
  };
}
const slideX=x=>'translate3d('+x+',0,0)';
const slideY=y=>'translate3d(0,'+y+',0)';
function tweenSlide(node,from,to,done,easing=slideEasing){
  const alreadyThere=!uiAnimations.has(node)&&Object.keys(to).every(key=>from[key]===to[key]);
  tweenUi(node,from,to,alreadyThere?0:slideDuration,done,easing);
}
const liftedCard='translate3d(0,8px,0) scale(.975)';
function modalMotion(layer,opening,done){
  const panel=layer.querySelector('.sheet-box,.ws-modal-card');
  const scrim=layer.querySelector('.modal-scrim');
  const bottom=layer.classList.contains('bottom');
  const visible=bottom?{transform:slideY('0px')}:{transform:'none',opacity:'1'};
  const hidden=bottom?{transform:slideY('100%')}:{transform:liftedCard,opacity:'0'};
  const rest=opening?hidden:Object.fromEntries(Object.keys(visible).map(k=>[k,panel.style[k]||visible[k]]));
  tweenSlide(scrim,{opacity:opening?'0':scrim.style.opacity||'1'},{opacity:opening?'1':'0'});
  tweenSlide(panel,rest,opening?visible:hidden,done);
}

function bindSheetDrag(layer){
  const box=layer.querySelector('.sheet-box'),head=box.querySelector('.sheet-head'),scrim=layer.querySelector('.modal-scrim');
  let drag=null;
  head.addEventListener('pointerdown',e=>{
    if(e.pointerType!=='touch'||e.isPrimary===false||e.target.closest('button')||layer.inert)return;
    drag={id:e.pointerId,y:e.clientY,x:e.clientX,height:box.offsetHeight,start:e.timeStamp,offset:0};
  });
  head.addEventListener('pointermove',e=>{
    if(drag?.id!==e.pointerId)return;
    let dy=e.clientY-drag.y;
    if(!drag.active){
      if(Math.abs(e.clientX-drag.x)>Math.abs(dy)+5||dy< -5){drag=null;return;}
      if(dy<5)return;
      drag.active=true;
      if(uiAnimations.has(box)&&typeof DOMMatrixReadOnly==='function'){
        drag.offset=new DOMMatrixReadOnly(getComputedStyle(box).transform).m42;
      }
      stopUiMotion(box);stopUiMotion(scrim);head.setPointerCapture(e.pointerId);
    }
    dy=Math.max(0,Math.min(drag.height,drag.offset+dy));
    box.style.transform=slideY(dy+'px');
    scrim.style.opacity=String(1-dy/Math.max(1,drag.height));
  });
  function finish(e){
    if(drag?.id!==e.pointerId||e.type==='lostpointercapture'&&e.target!==head)return;
    const last=drag;drag=null;
    if(!last.active||layer.classList.contains('leaving'))return;
    if(head.hasPointerCapture?.(last.id))head.releasePointerCapture(last.id);
    const dy=e.clientY-last.y;
    if(!layer.inert&&e.type==='pointerup'&&(dy>Math.min(95,last.height*.24)||dy>22&&dy/(e.timeStamp-last.start)>.6)){
      closeSheet();return;
    }
    tweenSlide(scrim,{opacity:scrim.style.opacity},{opacity:'1'});
    tweenSlide(box,{transform:box.style.transform},{transform:slideY('0px')});
  }
  for(const event of ['pointerup','pointercancel','lostpointercapture'])head.addEventListener(event,finish);
  layer.cancelSheetDrag=()=>{if(drag)finish({pointerId:drag.id,type:'pointercancel'});};
}
