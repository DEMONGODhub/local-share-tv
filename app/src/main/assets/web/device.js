"use strict";
/* Device modules: tags <html data-dev="phone|tablet|desktop|tv" data-ori="land|port"> and loads /static/dev-<type>.css.
   Add a new look for one device by editing only its dev-*.css file. TV also gets D-pad (arrow key) navigation. */
(function(){
const d=document.documentElement,q=m=>matchMedia(m).matches;let link;
function kind(){
 if(/Android TV|SMART-TV|SmartTV|GoogleTV|AFTT|BRAVIA|Tizen|Web0S|HbbTV/i.test(navigator.userAgent)||/[?&]tv=1/.test(location.search))return"tv";
 const s=Math.min(innerWidth,innerHeight);
 if(q("(pointer:coarse)"))return s<600?"phone":"tablet";
 return innerWidth<700?"phone":"desktop"}
function set(){
 const k=kind();d.dataset.ori=innerWidth>innerHeight?"land":"port";
 if(d.dataset.dev===k)return;d.dataset.dev=k;
 if(!link){link=document.createElement("link");link.rel="stylesheet";document.head.appendChild(link)}
 link.href="/static/dev-"+k+".css?v=2"}
set();addEventListener("resize",set);
/* TV remote: arrow keys jump to the nearest button in that direction */
addEventListener("keydown",e=>{
 if(d.dataset.dev!=="tv"||!/^Arrow/.test(e.key)||/TEXTAREA|SELECT|IFRAME/.test((document.activeElement||{}).tagName||"")||(document.activeElement.tagName==="INPUT"&&/Left|Right/.test(e.key)))return;
 const dx=e.key==="ArrowRight"?1:e.key==="ArrowLeft"?-1:0,dy=e.key==="ArrowDown"?1:e.key==="ArrowUp"?-1:0;
 const all=[...document.querySelectorAll("button,a[href],[tabindex]:not([tabindex='-1']),input")].filter(n=>n.offsetParent&&!n.disabled);
 const cur=document.activeElement&&all.includes(document.activeElement)?document.activeElement:null;
 if(!cur){if(all[0]){all[0].focus();e.preventDefault()}return}
 const r=cur.getBoundingClientRect(),cx=r.left+r.width/2,cy=r.top+r.height/2;let best=null,bs=1e9;
 all.forEach(n=>{if(n===cur)return;const b=n.getBoundingClientRect(),x=b.left+b.width/2-cx,y=b.top+b.height/2-cy,fwd=x*dx+y*dy;
  if(fwd<=4)return;const s=fwd+3*Math.abs(dx?y:x);if(s<bs){bs=s;best=n}});
 if(best){best.focus();best.scrollIntoView({block:"nearest",inline:"nearest"});e.preventDefault()}
},true);
})();
