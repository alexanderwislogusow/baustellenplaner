/* Plantafel für Subunternehmer. Die Plantafel liegt in EINEM Dokument, das Subunternehmer nicht lesen dürfen
   (dort stehen alle Leute, Kunden und Adressen). Jeder Subunternehmer bekommt deshalb ein eigenes Dokument
   plantafelEigen/{uid} nur mit seinen Einsätzen. Der Abgleich läuft auf den Geräten der Admins. */
window.PLAN_EIGEN=(function(){
  var uhr=null,laeuft=false,nochmal=false;
  function eigene(eins,uid){return(eins||[]).filter(function(e){return e&&e.uid===uid&&!e.resId&&e.date})}
  async function abgleich(f,db){
    var r=await Promise.all([f.getDocsFromServer(f.collection(db,'users')),f.getDocFromServer(f.doc(db,'settings','plantafel')),f.getDocsFromServer(f.collection(db,'plantafelEigen'))]);
    var eins=r[1].exists()?r[1].data().einsaetze||[]:[],alt=new Map(r[2].docs.map(function(d){return[d.id,d.data().einsaetze||[]]})),b=f.writeBatch(db),n=0;
    r[0].docs.filter(function(d){return d.data().role==='sub'}).forEach(function(d){
      var neu=eigene(eins,d.id),da=alt.get(d.id);alt.delete(d.id);
      if(da&&JSON.stringify(da)===JSON.stringify(neu))return;
      b.set(f.doc(db,'plantafelEigen',d.id),{einsaetze:neu,updatedAt:Date.now()});n++});
    alt.forEach(function(_,id){b.delete(f.doc(db,'plantafelEigen',id));n++}); // kein Subunternehmer mehr
    if(n)await b.commit();
  }
  /* Kurz warten und zusammenfassen; klappt es nicht (offline, Regel fehlt noch), in einer Minute wieder. */
  function planen(f,db,istAdmin,ms){clearTimeout(uhr);uhr=setTimeout(async function(){
    if(!istAdmin())return;if(laeuft){nochmal=true;return}
    laeuft=true;var ok=false;try{await abgleich(f,db);ok=true}catch(e){console.warn('Plantafel für Subunternehmer nicht abgeglichen',e.code||e)}
    laeuft=false;if(!ok)planen(f,db,istAdmin,60000);else if(nochmal){nochmal=false;planen(f,db,istAdmin,300)}},ms||800)}
  return{eigene:eigene,planen:planen};
})();
