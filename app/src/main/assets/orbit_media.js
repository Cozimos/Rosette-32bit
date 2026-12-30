(function(){try{
if(window.__orbitMedia)return;
var B=window.OrbitVideo;
if(!B||typeof B.found!=='function')return;
window.__orbitMedia=true;
var seen={},last=0,timer=0;
function bad(u){return !u||/^(blob|data|about|javascript):/i.test(u);}
function abs(u){try{return new URL(u,location.href).href;}catch(e){return '';}}
function srcOf(v){
 var u=v.currentSrc||v.src||'';
 if(bad(u)){var s=v.querySelector&&v.querySelector('source[src]');u=s?s.src:'';}
 return bad(u)?'':abs(u);
}
function report(v){
 var u=srcOf(v);
 if(u&&!seen[u]){seen[u]=1;try{B.found(u,document.title||'',location.href);}catch(e){}}
 return u;
}
function hook(v){
 if(v.__om)return;v.__om=1;
 v.addEventListener('loadedmetadata',function(){report(v);},true);
 v.addEventListener('play',function(){
  try{
   var ua=navigator.userActivation;
   if(ua&&!ua.isActive)return;
   if(Date.now()-last<1500||B.takeover()!==true)return;
   var u=report(v)||pageRes();if(!u)return;
   last=Date.now();v.pause();
   B.play(u,document.title||'',location.href,v.currentTime||0);
  }catch(e){}
 },true);
}
function pageRes(){var h=location.hostname,p=location.pathname;return /(^|\.)(youtube\.com|youtu\.be)$/.test(h)&&(/^\/(watch|shorts\/|live\/)/.test(p)||/(^|\.)youtu\.be$/.test(h)&&p.length>1)?location.href:'';}
function scan(){
 timer=0;
 var l=document.getElementsByTagName('video');
 for(var i=0;i<l.length;i++){hook(l[i]);report(l[i]);}
}
var FILE=/\.(mp4|webm|m3u8|mpd)(\?|#|$)/i,extra=0;
function offer(u){
 u=abs(u);
 if(!u||bad(u)||seen[u]||extra>=6||!FILE.test(u))return;
 seen[u]=1;extra++;try{B.found(u,document.title||'',location.href);}catch(e){}
}
/* Video files a page names but has not loaded yet: share tags, structured data, player setup scripts. */
function deep(){
 try{
  var i,j,m=document.querySelectorAll('meta[property^="og:video"],meta[name="twitter:player:stream"],source[src],a[href]');
  for(i=0;i<m.length&&extra<6;i++){var v=m[i].getAttribute('content')||m[i].getAttribute('src')||m[i].getAttribute('href');if(v&&FILE.test(v))offer(v);}
  var sc=document.scripts,re=/https?:\/\/[^"'\s<>\\]+\.(?:mp4|webm|m3u8|mpd)(?:\?[^"'\s<>\\]*)?/gi;
  for(i=0;i<sc.length&&i<80&&extra<6;i++){
   var t=sc[i].textContent;if(!t||t.length>400000)continue;
   var f=t.replace(/\\u0026/g,'&').replace(/\\\//g,'/').match(re);
   if(f)for(j=0;j<f.length&&extra<6;j++)offer(f[j]);
  }
 }catch(e){}
}
window.addEventListener('load',deep);
if(document.readyState==='complete')setTimeout(deep,500);
function later(){if(!timer)timer=setTimeout(scan,400);}
try{new MutationObserver(later).observe(document.documentElement,{childList:true,subtree:true});}catch(e){}
document.addEventListener('DOMContentLoaded',scan);
later();
}catch(e){}})();
