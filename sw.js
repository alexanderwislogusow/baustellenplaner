const V='1.89.0';const C='bsp-'+V;const SHELL=['./','./index.html','./bericht.html','./rundgang.html','./version.js','./tag.js','./plan-eigen.js','./status.js','./buero.html','./buero-import.js','./buero-rechnen.js','./manifest.json','./icon.svg','./qr.js','./geraete-bilder.js','./cramer.css','./cramer-logo.png','./cramer-c.svg','./farbband.webp'];
self.addEventListener('install',e=>{e.waitUntil(caches.open(C).then(c=>c.addAll(SHELL.map(u=>new Request(u,{cache:'reload'})))))});
self.addEventListener('message',e=>{if(e.data==='SKIP_WAITING')self.skipWaiting()});
self.addEventListener('activate',e=>{e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k!==C).map(k=>caches.delete(k)))).then(()=>self.clients.claim()))});
self.addEventListener('fetch',e=>{const r=e.request;if(r.method!=='GET')return;const u=new URL(r.url);const same=u.origin===location.origin;if(!(same||u.hostname==='www.gstatic.com'))return;
e.respondWith((same?fetch(r.url,{cache:'no-cache'}):fetch(r)).then(res=>{
  // Domain-Wechsel: leitet der Server auf eine andere Domain um (z. B. alte GitHub-Adresse -> rundgang.malercramer.gmbh),
  // Navigation dorthin schicken statt die fremde Antwort unter der alten Adresse zu cachen (das fror alte Versionen ein).
  if(res&&res.redirected&&res.url&&new URL(res.url).origin!==location.origin){
    if(r.mode==='navigate')return Response.redirect(res.url,302);
    return res;
  }
  if(res&&same&&!res.redirected&&res.ok){const cp=res.clone();caches.open(C).then(c=>c.put(r,cp))}
  return res;
}).catch(()=>caches.match(r).then(m=>m||caches.match('./index.html'))))});
