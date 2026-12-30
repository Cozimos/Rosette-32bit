(function(){try{
if(window.__orbitPG)return;
var B=window.OrbitPG;
if(!B||typeof B.popup!=='function')return;
window.__orbitPG=true;window.__orbitPopup=true;
try{if(B.exempt()===true)return;}catch(e){}
function T(){return Date.now();}
var tap={t:0,last:0,gid:0,used:0,target:null,link:null};
function linkOf(n){try{return n&&n.closest?n.closest('a[href]'):null;}catch(e){return null;}}
function trim(u){var s=String(u||'').split('#')[0].toLowerCase();while(s.length&&s.charAt(s.length-1)==='/')s=s.slice(0,-1);return s;}
function sameHref(a,b){return trim(a)===trim(b);}
function sameOrigin(h){try{return new URL(String(h),location.href).origin===location.origin;}catch(e){return true;}}
function note(k){try{B.note(k);}catch(e){}}

/* Invisible full-screen layer put over the page to catch the first tap (click-hijack / pop-under trigger). */
function isOverlay(el){
 try{
  var n=el;
  for(var i=0;n&&n.nodeType===1&&i<4;i++,n=n.parentElement){
   if(n===document.body||n===document.documentElement)break;
   var cs=getComputedStyle(n);
   if(cs.position!=='fixed'&&cs.position!=='absolute')continue;
   var zi=parseInt(cs.zIndex,10)||0;
   var r=n.getBoundingClientRect();
   var overVid=n.tagName==='A'&&r.width>180&&r.height>120&&!!document.querySelector('video');
   if(zi<999&&!overVid)continue;
   if(!overVid&&(r.width<innerWidth*0.65||r.height<innerHeight*0.65))continue;
   var bg=cs.backgroundColor,clear=parseFloat(cs.opacity)<0.08||bg==='rgba(0, 0, 0, 0)'||bg==='transparent';
   if(!clear)continue;
   if(document.fullscreenElement)continue;
   if(n.closest&&n.closest('.video-js,.jwplayer,.plyr,.fluid_video_wrapper,.artplayer-app,.dplayer,.vjs-tech,.fp-player,[class*="player"]'))continue;
   if(n.parentElement&&n.parentElement.querySelector&&n.parentElement.querySelector('video')&&n.tagName!=='A')continue;
   if(n.querySelector&&n.querySelector('video,audio,canvas,input,textarea,select,button,img,svg'))continue;
   if(n.tagName!=='IFRAME'&&(n.innerText||'').replace(/\s+/g,'')!=='')continue;
   return n;
  }
 }catch(e){}
 return null;
}

/* What the user really touched, recorded before any page script sees the event. */
var sentGid=-1,sentHref='';
function mark(e){
 try{
  if(!e.isTrusted)return;
  var t=T();
  if(t-tap.last>1000)tap.gid++;
  tap.last=t;tap.t=t;tap.target=e.target;tap.link=linkOf(e.target);
  var ty=e.type;
  if(ty==='pointerdown'||ty==='mousedown'||ty==='click'){
   var o=isOverlay(e.target);
   if(o){
    e.stopImmediatePropagation();
    if(e.cancelable)e.preventDefault();
    try{o.remove();}catch(x){}
    note(2);
    return;
   }
  }
  var ctl=e.target&&e.target.closest?e.target.closest('a[href],button,input[type=submit],input[type=button],[role=button],[onclick],.btn'):null;
  if((ty==='pointerdown'||ty==='mousedown'||ty==='click')&&ctl&&!isOverlay(ctl)){
   var lh=(tap.link&&tap.link.href)||'';
   if(sentGid!==tap.gid||sentHref!==lh){
    sentGid=tap.gid;sentHref=lh;
    if(lh){try{B.clicked(lh);}catch(z){}}
    else{try{if(B.tappedInteractive)B.tappedInteractive();}catch(z){}}
   }
  }
  if(ty==='click'){
   var a=tap.link,h=a?(a.href||''):'';
   if(a&&/^https?:/i.test(h)&&!sameOrigin(h)){
    if(B.popup(h,4|1|16)===true){
     e.preventDefault();e.stopImmediatePropagation();note(1);return;
    }
   }
   if(a&&sentHref!==h){sentHref=h;B.clicked(h);}
  }
 }catch(x){}
}
var ev=['pointerdown','mousedown','click','auxclick','keydown'];
for(var i=0;i<ev.length;i++)window.addEventListener(ev[i],mark,{capture:true,passive:false});
window.addEventListener('touchstart',mark,{capture:true,passive:true});
window.addEventListener('touchend',mark,{capture:true,passive:true});

/* Facts for the native side: was it a recent tap, on what, did it already open a window. */
function flagsFor(abs){
 var f=0,ua=navigator.userActivation,recent=(T()-tap.t)<4000;
 if(recent&&(ua?ua.isActive:true))f|=4;
 if(tap.used&&tap.used===tap.gid)f|=8;
 var tg=tap.target;
 if(recent&&tg&&tg.nodeType===1){
  var a=tap.link;
  if(a&&sameHref(a.href,abs)&&!isOverlay(a))f|=17;
  else if(tg.closest&&tg.closest('a[href],button,input,select,summary,label,[role=button],[role=link],[role=menuitem],[role=tab],[onclick]'))f|=1;
  if(isOverlay(tg))f|=2;
 }
 return f;
}
function decide(u){
 try{
  var s=String(u==null?'':u),abs=s;
  if(s!==''){try{abs=new URL(s,location.href).href;}catch(e){}}
  if(B.popup(abs,flagsFor(abs))===true){note(1);return false;}
  tap.used=tap.gid;
  return true;
 }catch(e){return true;}
}
/* A closed-looking null makes ad scripts fall back to redirecting the page, so they get a harmless stand-in. */
function decoy(){
 var f=function(){};
 return {closed:false,opener:null,focus:f,blur:f,close:f,postMessage:f,print:f,stop:f,
  location:{href:'',assign:f,replace:f,reload:f},
  document:{write:f,writeln:f,open:f,close:f,body:{},head:{},documentElement:{},
   createElement:function(){return {style:{},setAttribute:f,appendChild:f};},getElementById:function(){return null;}}};
}
var ro=window.open;
if(typeof ro==='function'){
 window.open=function(u,n){
  var allow=true;
  try{
   var tn=String(n==null?'':n).toLowerCase();
   if(tn!=='_self'&&tn!=='_top'&&tn!=='_parent')allow=decide(u);
  }catch(e){}
  if(!allow)return decoy();
  return ro.apply(window,arguments);
 };
 try{window.open.toString=function(){return 'function open() { [native code] }';};}catch(e){}
}

/* Script-made link clicks (a.click(), dispatchEvent) and form.submit() into a new window. */
function linkOk(a){
 try{
  var h=a.href||'';
  if(!/^https?:/i.test(h)||a.hasAttribute('download'))return true;
  var tg=String(a.target||'').toLowerCase();
  if(tg!=='_blank'&&tg!=='_new'&&sameOrigin(h))return true;
  if(tap.link===a&&(T()-tap.t)<4000)return true;
  return decide(h);
 }catch(e){return true;}
}
try{
 var ac=HTMLAnchorElement.prototype.click;
 HTMLAnchorElement.prototype.click=function(){
  if(!linkOk(this))return;
  return ac.apply(this,arguments);
 };
}catch(e){}
try{
 var de=EventTarget.prototype.dispatchEvent;
 EventTarget.prototype.dispatchEvent=function(x){
  try{if(x&&x.type==='click'&&x.isTrusted===false&&this instanceof HTMLAnchorElement&&!linkOk(this))return false;}catch(e){}
  return de.apply(this,arguments);
 };
}catch(e){}
try{
 var fs=HTMLFormElement.prototype.submit;
 HTMLFormElement.prototype.submit=function(){
  try{
   var tg=String(this.target||'').toLowerCase();
   if((tg==='_blank'||tg==='_new')&&!decide(this.action||location.href))return;
  }catch(e){}
  return fs.apply(this,arguments);
 };
}catch(e){}

/* Remove scripted cross-origin <meta http-equiv="refresh"> ad redirects injected without a tap. */
try{
 var mo=new MutationObserver(function(ms){
  if((T()-tap.t)<2500)return;
  for(var i=0;i<ms.length;i++){
   var a=ms[i].addedNodes;
   for(var j=0;j<a.length;j++){
    var n=a[j];
    if(n&&n.nodeType===1&&n.tagName==='META'&&/^refresh$/i.test(n.getAttribute('http-equiv')||'')){
     var c=n.getAttribute('content')||'';
     var m=/url\s*=\s*['"]?([^'";\s]+)/i.exec(c);
     if(m&&m[1]&&!sameOrigin(m[1])){try{n.remove();note(1);}catch(e){}}
    }
   }
  }
 });
 mo.observe(document.documentElement,{childList:true,subtree:true});
 setTimeout(function(){try{mo.disconnect();}catch(e){}},15000);
}catch(e){}

/* History trap: a page that stacks history entries by itself so Back never leaves. */
try{
 var ps=history.pushState,hb=[];
 history.pushState=function(){
  try{
   var t=T();
   hb=hb.filter(function(x){return t-x<3000;});
   if(t-tap.t>2000){
    hb.push(t);
    if(hb.length>5)return history.replaceState.apply(history,arguments);
   }
  }catch(e){}
  return ps.apply(history,arguments);
 };
}catch(e){}
}catch(e){}})();

;(function(){
if(window.__orbitPopup)return;window.__orbitPopup=1;
var AD=/(doubleclick|googlesyndication|googleadservices|adservice\.google|ads\.youtube|popads|popcash|propellerads|exoclick|adsterra|onclickads|clickadu|hilltopads|adcash|popmyads|trafficjunky|juicyads|tsyndicate|adsterra)\./i;
try{
  var open=window.open;
  window.open=function(u,n,f){
    try{
      var s=String(u||'');
      var ua=navigator.userActivation;
      var active=ua?ua.isActive:false;
      // No gesture means no new window. Advertising URLs are never allowed.
      if(!active)return null;
      if(AD.test(s))return null;
      return open.apply(window,arguments);
    }catch(e){return null;}
  };
}catch(e){}
document.addEventListener('click',function(e){
  try{
    var a=e.target&&e.target.closest?e.target.closest('a[href]'):null;
    if(!a||!a.href)return;
    if(AD.test(a.href)||/\/click\?|\/clk\?|aff_id=|affid=/i.test(a.href)){
      e.preventDefault();e.stopPropagation();
    }
  }catch(e){}
},true);
document.addEventListener('click',function(e){
  try{
    var t=e.target;
    if(!t||t===document.body||t===document.documentElement||!t.tagName)return;
    var tag=t.tagName;
    if(tag!=='A'&&tag!=='IFRAME'&&tag!=='DIV'&&tag!=='SPAN')return;
    var cs=getComputedStyle(t);
    if(cs.position!=='fixed'&&cs.position!=='absolute')return;
    if((parseInt(cs.zIndex,10)||0)<2000000000)return;
    var r=t.getBoundingClientRect();
    if(r.width<innerWidth*0.8||r.height<innerHeight*0.8)return;
    var clear=parseFloat(cs.opacity)<0.08||cs.backgroundColor==='rgba(0, 0, 0, 0)'||cs.backgroundColor==='transparent';
    if(clear&&!(t.innerText||'').trim()&&!t.querySelector('video,img,input,button')){
      e.preventDefault();e.stopPropagation();t.remove();
    }
  }catch(x){}
},true);
document.addEventListener('auxclick',function(e){
  try{
    var a=e.target&&e.target.closest?e.target.closest('a[href]'):null;
    if(a&&a.href&&AD.test(a.href)){e.preventDefault();e.stopPropagation();}
  }catch(e){}
},true);
})()
