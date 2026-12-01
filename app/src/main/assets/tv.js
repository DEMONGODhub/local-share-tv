/* LocalShare TV: makes the guest page usable with a TV remote and a gamepad. Injected by the app after every page load. */
(()=>{
if(window.__tv)return;window.__tv=1;
const st=document.createElement("style");
st.textContent="html{font-size:118%}*:focus{outline:5px solid #FFD60A!important;outline-offset:3px;border-radius:8px}::-webkit-scrollbar{display:none}";
document.head.appendChild(st);
const NATIVE=/^(A|BUTTON|INPUT|SELECT|TEXTAREA|SUMMARY)$/;
const gameKeys=()=>(typeof G!=="undefined"&&G.on)||(window.ARC&&ARC.on&&ARC.g&&ARC.g.key);
const typing=e=>{const t=e.target||{};return /^(INPUT|TEXTAREA)$/.test(t.tagName)&&t.type!=="range"&&t.type!=="button"&&t.type!=="checkbox"};
function cands(){
  const out=[],vw=innerWidth,vh=innerHeight;
  for(const e of document.querySelectorAll("*")){
    if(!(NATIVE.test(e.tagName)||e.onclick||e.tabIndex>=0))continue;
    if(e.disabled||e.type==="hidden")continue;
    const r=e.getBoundingClientRect();if(r.width<4||r.height<4||r.bottom<0||r.right<0||r.top>vh||r.left>vw)continue;
    const s=getComputedStyle(e);if(s.visibility==="hidden"||s.display==="none")continue;
    out.push({e,x:r.left+r.width/2,y:r.top+r.height/2});
  }
  return out;
}
function move(dir){
  const list=cands();if(!list.length)return false;
  let cur=document.activeElement;if(cur===document.body)cur=null;
  const me=cur&&list.find(c=>c.e===cur||c.e.contains(cur));
  if(!me){const f=list.sort((a,b)=>a.y-b.y||a.x-b.x)[0];foc(f.e);return true}
  let best=null,bs=1e9;
  for(const c of list){if(c===me)continue;
    const dx=c.x-me.x,dy=c.y-me.y;
    const ok=dir==="ArrowRight"?dx>8&&Math.abs(dy)<=Math.abs(dx)*2.2:dir==="ArrowLeft"?dx<-8&&Math.abs(dy)<=Math.abs(dx)*2.2:dir==="ArrowDown"?dy>8&&Math.abs(dx)<=Math.abs(dy)*2.2:dy<-8&&Math.abs(dx)<=Math.abs(dy)*2.2;
    if(!ok)continue;
    const p=dir==="ArrowLeft"||dir==="ArrowRight"?Math.abs(dx)+2*Math.abs(dy):Math.abs(dy)+2*Math.abs(dx);
    if(p<bs){bs=p;best=c}
  }
  if(best){foc(best.e);return true}
  return false;
}
function foc(e){if(e.tabIndex<0)e.setAttribute("tabindex","-1");e.focus({preventScroll:true});e.scrollIntoView({block:"nearest",inline:"nearest"})}
addEventListener("keydown",e=>{
  if(e.defaultPrevented&&!/Arrow|Enter/.test(e.key))return;
  if(gameKeys()){ // in a game: arrows steer, OK shoots (arena) - the game's own handler runs
    if(typeof G!=="undefined"&&G.on&&e.key==="Enter"&&!G.dead){e.preventDefault();e.stopPropagation();G.keys[" "]=true}
    return;
  }
  if(/^Arrow/.test(e.key)){
    if(typing(e)){const t=e.target,n=t.value.length;if((e.key==="ArrowLeft"&&t.selectionStart>0)||(e.key==="ArrowRight"&&t.selectionEnd<n))return}
    if(move(e.key))e.preventDefault();
  }else if(e.key==="Enter"){
    const a=document.activeElement;
    if(a&&!NATIVE.test(a.tagName)&&a!==document.body){e.preventDefault();a.click()}
  }
},true);
addEventListener("keyup",e=>{if(e.key==="Enter"&&typeof G!=="undefined"&&G.keys&&G.keys[" "])delete G.keys[" "]},true);
/* Back button: close the game, arcade or chat first. true = handled here. */
window.tvBack=()=>{
  const open=(typeof G!=="undefined"&&G.on)||(window.ARC&&ARC.on)||(typeof chOpen!=="undefined"&&chOpen)||!!document.querySelector("dialog[open],.dlg:not(.hide)");
  if(open)document.dispatchEvent(new KeyboardEvent("keydown",{key:"Escape",bubbles:true}));
  if(open)window.dispatchEvent(new KeyboardEvent("keydown",{key:"Escape",bubbles:true}));
  return open;
};
/* Gamepad: left stick / D-pad move, A shoots, B boosts, right stick aims, Start/Back-button ends. Works in the arena. */
let was={};
function pad(){
  requestAnimationFrame(pad);
  const gp=(navigator.getGamepads?navigator.getGamepads():[])[0]||[...(navigator.getGamepads?navigator.getGamepads():[])].find(Boolean);
  if(!gp||typeof G==="undefined"||!G.on)return;
  const lx=gp.axes[0]||0,ly=gp.axes[1]||0,rx=gp.axes[2]||0,ry=gp.axes[3]||0,b=i=>gp.buttons[i]&&gp.buttons[i].pressed;
  const set=(k,v)=>{if(v)G.keys[k]=true;else if(was[k])delete G.keys[k];was[k]=v};
  const dx=lx+(b(15)?1:0)-(b(14)?1:0),dy=ly+(b(13)?1:0)-(b(12)?1:0),T=.35;
  set("ArrowLeft",dx<-T);set("ArrowRight",dx>T);set("ArrowUp",dy<-T);set("ArrowDown",dy>T);
  set(" ",b(0)||b(7)||gp.buttons[7]&&gp.buttons[7].value>.4);set("Shift",b(1)||b(6));
  const ax=Math.abs(rx)>.3||Math.abs(ry)>.3?[rx,ry]:Math.abs(dx)>T||Math.abs(dy)>T?[dx,dy]:null;
  if(ax){G.mouse={x:innerWidth/2+ax[0]*400,y:innerHeight/2+ax[1]*400}}
}
requestAnimationFrame(pad);
})();
