/* Status für Projekte und Plantafel – gemeinsame Logik für index.html und bericht.html.
   Die Admins pflegen die Liste in der App; gespeichert wird sie in settings/roles, Feld statusListe.
   p = bei Projekten wählbar, t = in der Plantafel wählbar.
   Die festen Einträge lassen sich umbenennen und umfärben, aber nicht löschen, weil die App ihre Kennung braucht:
   geplant (Startwert), inarbeit (alte Projekte ohne Status), beendet (auch die Begleit-App blendet danach aus). */
window.STATUS=(function(){
  var FEST=['geplant','inarbeit','beendet'],MAX=20;
  var DEF=[
    {id:'geplant',name:'Geplant',farbe:'#64748b',p:true,t:true},
    {id:'bestaetigt',name:'Bestätigt',farbe:'#16a34a',p:true,t:true},
    {id:'inarbeit',name:'In Arbeit',farbe:'#facc15',p:true,t:true},
    {id:'beendet',name:'Beendet',farbe:'#0e7490',p:true,t:true},
    {id:'fertig',name:'Fertig & prüfen',farbe:'#7c3aed',p:false,t:true}];
  function fest(id){return FEST.indexOf(id)>=0}
  function farbe(f){return /^#[0-9a-f]{6}$/i.test(String(f||''))?String(f).toLowerCase():'#64748b'}
  function kopie(x){return{id:x.id,name:x.name,farbe:x.farbe,p:x.p,t:x.t}}
  function liste(roh){
    if(!Array.isArray(roh)||!roh.length)return DEF.map(kopie);
    var da={},out=[];
    roh.forEach(function(x){
      if(!x||!/^[a-z0-9]{1,30}$/.test(String(x.id||''))||da[x.id])return;
      da[x.id]=1;var f=fest(x.id);
      out.push({id:x.id,name:String(x.name||'').trim().slice(0,24)||x.id,farbe:farbe(x.farbe),p:f||!!x.p,t:!!x.t});
    });
    DEF.forEach(function(d){if(fest(d.id)&&!da[d.id])out.push(kopie(d))});
    return out;
  }
  function hat(l,id){return l.some(function(x){return x.id===id})}
  /* Unbekannte Kennung (z. B. gerade gelöscht): wie „geplant“ behandeln, damit nichts verschwindet. */
  function finde(l,id){return l.filter(function(x){return x.id===id})[0]||l.filter(function(x){return x.id==='geplant'})[0]}
  /* Einsatz in der Plantafel: folgt dem Projekt, außer jemand hat den Status selbst gewählt (stEigen).
     Vor 1.78 gab es das Kennzeichen nicht; „geplant“ und „bestaetigt“ kamen dort meist von der App. */
  function eigen(e){return !!e.stEigen||!!(e.status&&e.status!=='geplant'&&e.status!=='bestaetigt')}
  function einsatz(e,projekt){return !eigen(e)&&projekt&&(e.typ||'baustelle')==='baustelle'?projekt:(e.status||'geplant')}
  /* Schwarze oder weiße Schrift, je nachdem was auf der Farbe besser lesbar ist. */
  function schrift(f){
    var n=parseInt(farbe(f).slice(1),16),k=[n>>16&255,n>>8&255,n&255].map(function(v){v/=255;return v<=.03928?v/12.92:Math.pow((v+.055)/1.055,2.4)});
    var h=.2126*k[0]+.7152*k[1]+.0722*k[2];
    return 1.05/(h+.05)>=(h+.05)/.0556?'#ffffff':'#111111';
  }
  function stil(x){return 'background:'+farbe(x.farbe)+';color:'+schrift(x.farbe)+';border-color:'+farbe(x.farbe)}
  return{liste:liste,hat:hat,finde:finde,eigen:eigen,einsatz:einsatz,fest:fest,farbe:farbe,schrift:schrift,stil:stil,MAX:MAX};
})();
