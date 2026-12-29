/* „Passt dein Tag?“ – gemeinsame Logik für Startseite (index.html) und Zeiterfassung (bericht.html).
   Grundlage ist die Plantafel: vergangene Einsätze der letzten Tage, zu denen es noch keine Zeit gibt. */
window.TAG=(function(){
  var TAGE=5;
  function p2(n){return String(n).padStart(2,'0')}
  function iso(d){return d.getFullYear()+'-'+p2(d.getMonth()+1)+'-'+p2(d.getDate())}
  function min(t){var p=String(t||'').split(':');return p.length===2?(+p[0])*60+(+p[1]):0}
  function arbeit(e){var t=e.typ||'baustelle';return t==='baustelle'||t==='werkstatt'}
  function weg(uid){try{return new Set(JSON.parse(localStorage.getItem('tagWeg_'+uid)||'[]'))}catch(e){return new Set()}}
  function ausblenden(uid,ids){try{var l=[].concat(Array.from(weg(uid)),ids).slice(-200);localStorage.setItem('tagWeg_'+uid,JSON.stringify(l))}catch(e){}}
  /* Heute zählt erst, wenn der letzte geplante Einsatz vorbei ist. */
  function kandidaten(eins,uid,jetzt){
    var ab=new Date(jetzt);ab.setDate(ab.getDate()-TAGE);var von=iso(ab),heute=iso(jetzt),nm=jetzt.getHours()*60+jetzt.getMinutes(),aus=weg(uid),by={};
    (eins||[]).forEach(function(e){if(e.uid===uid&&!e.resId&&arbeit(e)&&e.date>=von&&e.date<=heute&&e.von&&e.bis&&e.bis>e.von)(by[e.date]=by[e.date]||[]).push(e)});
    return Object.keys(by).sort().reverse().filter(function(d){return d<heute||Math.max.apply(null,by[d].map(function(e){return min(e.bis)}))<=nm})
      .map(function(d){return{date:d,list:by[d].filter(function(e){return!e.zeitId&&!aus.has(e.id)}).sort(function(a,b){return a.von.localeCompare(b.von)})}})
      .filter(function(t){return t.list.length});
  }
  /* lade(pid,date) liefert die eigenen Zeiten eines Projekts an dem Tag. Werkstatt kann jeder Baustelle zugeordnet sein. */
  async function offen(tage,aktiv,lade){
    var out=[];
    for(var i=0;i<tage.length;i++){
      var t=tage[i],frei=t.list.some(function(e){return!e.projectId});
      var pids=Array.from(new Set(t.list.map(function(e){return e.projectId}).filter(Boolean).concat(frei?aktiv:[])));
      var z=[].concat.apply([],await Promise.all(pids.map(function(p){return lade(p,t.date).catch(function(){return[]})})));
      var l=t.list.filter(function(e){return!z.some(function(x){return x.plantafelId===e.id||(min(x.from)<min(e.bis)&&min(e.von)<min(x.to))})});
      if(l.length)out.push({date:t.date,list:l});
    }
    return out;
  }
  return{kandidaten:kandidaten,offen:offen,ausblenden:ausblenden,min:min};
})();
