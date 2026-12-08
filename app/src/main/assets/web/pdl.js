/* Big files: where the browser can save straight to disk (showSaveFilePicker: Chrome/Edge on a computer) fetch the file as
   several parallel ranges, so one TCP stream cannot hold a fast Wi-Fi link back. Everything else keeps the normal download link. */
(()=>{
const MIN=50<<20,CH=8<<20,conns=n=>n>=500<<20?6:n>=200<<20?4:3;   // under 50 MB one plain request is best
document.addEventListener("click",ev=>{
  const a=ev.target.closest&&ev.target.closest('a[download][href^="/api/file?"]');
  if(!a||!window.showSaveFilePicker||ev.defaultPrevented||ev.button||ev.ctrlKey||ev.metaKey||ev.shiftKey||a.dataset.plain)return;
  const p=new URL(a.href,location.href).searchParams.get("path"),size=window.fileSize&&window.fileSize(p);
  if(!size||size<MIN)return;
  ev.preventDefault();ev.stopPropagation();
  get(a.href,a.getAttribute("download")||p.split("/").pop(),size).catch(e=>{
    if(e&&e.name==="AbortError")return;                     // the person closed the save dialog
    window.toast&&window.toast("Fast download failed, using the normal download");a.dataset.plain=1;a.click();delete a.dataset.plain});
},true);
async function get(url,name,size){
  const h=await showSaveFilePicker({suggestedName:name}),w=await h.createWritable(),total=Math.ceil(size/CH),t0=Date.now();
  let next=0,done=0,err=null,shown=0;
  const note=()=>{const t=Date.now();if(t-shown<700)return;shown=t;window.toast&&window.toast(name+"  "+Math.round(done*100/size)+"%  "+(done/1048576/Math.max(.5,(t-t0)/1000)).toFixed(1)+" MB/s")};
  const worker=async()=>{try{while(!err){
    const i=next++;if(i>=total)return;const s=i*CH,e=Math.min(size,s+CH)-1;let buf;
    for(let k=0;;k++){try{const r=await fetch(url,{headers:{Range:"bytes="+s+"-"+e}});if(r.status!==206)throw new Error("range "+r.status);buf=await r.arrayBuffer();if(buf.byteLength!==e-s+1)throw new Error("short");break}catch(x){if(k>=2)throw x}}
    await w.write({type:"write",position:s,data:buf});done+=buf.byteLength;note()}}catch(x){err=x;throw x}};
  try{await Promise.all(Array.from({length:conns(size)},worker));await w.close()}catch(x){try{await w.abort()}catch(_){}throw x}
  window.toast&&window.toast("Saved "+name+"  "+(size/1048576/Math.max(.5,(Date.now()-t0)/1000)).toFixed(1)+" MB/s")}
})();
