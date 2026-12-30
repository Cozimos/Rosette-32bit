(function(){try{
if(window.__orbitBlob)return;
var B=window.OrbitBlob;
if(!B||typeof B.begin!=='function')return;
window.__orbitBlob=true;
var CH=393216;
function nm(a,u){
 var n=a&&a.getAttribute&&a.getAttribute('download');
 if(n)return n;
 try{var p=decodeURIComponent(new URL(u).pathname.split('/').pop()||'');if(p)return p;}catch(e){}
 return 'download';
}
function part(b,o){
 return new Promise(function(res,rej){
  var f=new FileReader();
  f.onload=function(){var s=String(f.result);res(s.substring(s.indexOf(',')+1));};
  f.onerror=function(){rej(f.error);};
  f.readAsDataURL(b.slice(o,o+CH));
 });
}
async function push(b,name,asImage){
 var type=b.type||'application/octet-stream';
 var id=String(Date.now())+String(Math.floor(Math.random()*1e6));
 if(!B.begin(id,name,type))return false;
 for(var o=0;o<b.size;o+=CH){B.chunk(id,await part(b,o));}
 if(asImage){B.endImage(id,name,type);}else{B.end(id,name,type);}
 return true;
}
async function save(url,name,asImage){
 try{
  var r=await fetch(url);
  return await push(await r.blob(),name,asImage);
 }catch(e){try{B.fail(String(e&&e.message||e));}catch(x){}return false;}
}
/* Save image: the picture the page has already decoded (an <img> on screen), not a new download. */
function drawn(img,type){
 return new Promise(function(res){
  try{
   var c=document.createElement('canvas');
   c.width=img.naturalWidth;c.height=img.naturalHeight;
   c.getContext('2d').drawImage(img,0,0);
   c.toBlob(function(b){res(b);},type,0.95);
  }catch(e){res(null);} /* a picture from another site that did not allow reading */
 });
}
function again(url,type){
 return new Promise(function(res){
  if(!/^https?:/i.test(url)){res(null);return;}
  var im=new Image();im.crossOrigin='anonymous';
  im.onload=function(){drawn(im,type).then(res);};
  im.onerror=function(){res(null);};
  im.src=url;
 });
}
function findImage(url){
 var best=null,area=-1,vw=innerWidth,vh=innerHeight,list=document.images;
 for(var i=0;i<list.length;i++){
  var im=list[i];
  if(im.currentSrc!==url&&im.src!==url)continue;
  var r=im.getBoundingClientRect();
  var w=Math.max(0,Math.min(r.right,vw)-Math.max(r.left,0));
  var h=Math.max(0,Math.min(r.bottom,vh)-Math.max(r.top,0));
  if(w*h>area){best=im;area=w*h;}
 }
 return best;
}
async function saveRendered(src){
 try{
  var el=null,url='';
  if(src&&src.nodeType===1){el=src;url=src.currentSrc||src.src||'';}
  else{url=String(src||'');el=findImage(url);}
  if(!el||!el.naturalWidth){B.imageFail('notfound');return false;}
  var type=/^data:image\/jpe?g|\.jpe?g($|[?#])/i.test(url)?'image/jpeg':'image/png';
  var blob=await drawn(el,type);
  if(!blob)blob=await again(url,type);
  if(blob)return await push(blob,'image',true);
  /* Last resort: what is on the screen (only the visible part, at screen size). */
  var r=el.getBoundingClientRect(),d=window.devicePixelRatio||1,vv=window.visualViewport;
  var s=vv?vv.scale:1,ox=vv?vv.offsetLeft:0,oy=vv?vv.offsetTop:0;
  B.imageCapture(Math.round((r.left-ox)*s*d),Math.round((r.top-oy)*s*d),Math.round(r.width*s*d),Math.round(r.height*s*d));
  return true;
 }catch(e){try{B.imageFail(String(e&&e.message||e));}catch(x){}return false;}
}
window.__orbitBlobSave=function(u,n){return save(u,n||nm(null,u));};
window.__orbitSaveRendered=function(u){return saveRendered(u);};
function grab(a){
 try{
  if(!a||!a.hasAttribute||!a.hasAttribute('download'))return false;
  var h=a.href;
  if(!/^blob:/i.test(h))return false;
  save(h,nm(a,h));
  return true;
 }catch(e){return false;}
}
var oc=HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click=function(){if(grab(this))return;return oc.apply(this,arguments);};
document.addEventListener('click',function(e){
 var t=e.target,a=t&&t.closest?t.closest('a[download]'):null;
 if(a&&/^blob:/i.test(a.href)){e.preventDefault();e.stopImmediatePropagation();save(a.href,nm(a,a.href));}
},true);
}catch(e){}})();
