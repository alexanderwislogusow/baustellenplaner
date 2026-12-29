/* Büro: Rechnen und Nummerieren für Angebote (später auch Rechnungen). Alles in Cent, ohne Datenbank.
   zeilen: {k:'t',name} = Abschnitt, {k:'p',name,text,menge,einheit,preisCt,opt} = Position (opt = Bedarfsposition, zählt nicht mit). */
window.BRECH=(function(){
  'use strict';
  function menge(v){ // „1.234,5“ oder „12.5“ → Zahl mit höchstens 3 Nachkommastellen, sonst null
    var s=String(v==null?'':v).trim().replace(/\s/g,'');if(!/^-?[0-9.,]+$/.test(s)||!/[0-9]/.test(s))return null;
    if(s.indexOf(',')>=0)s=s.replace(/\./g,'').replace(',','.');else if(/^-?[1-9][0-9]{0,2}(\.[0-9]{3})+$/.test(s))s=s.replace(/\./g,'');
    var n=Number(s);return isFinite(n)?Math.round(n*1000)/1000:null;
  }
  /* Kaufmännisch runden, auch bei negativen Beträgen. */
  function rund(z,n){var a=Math.abs(z);return(z<0?-1:1)*Math.floor((2*a+n)/(2*n))}
  function zeile(p){return p.k!=='p'||p.menge==null||p.preisCt==null?null:rund(Math.round(p.menge*1000)*p.preisCt,1000)}
  function nummern(z){
    var mit=z.some(function(x){return x.k==='t'}),t=0,p=0;
    return z.map(function(x){if(x.k==='t'){t++;p=0;return String(t)}p++;return mit?(t||0)+'.'+p:String(p)});
  }
  function summe(d){
    var s=0,offen=0,ab=[],cur=null;
    (d.zeilen||[]).forEach(function(x){
      if(x.k==='t'){cur={name:x.name,ct:0};ab.push(cur);return}
      var c=zeile(x);if(c==null){offen++;return}if(x.opt)return;s+=c;if(cur)cur.ct+=c});
    var rp=Math.min(100,Math.max(0,Number(d.rabatt)||0)),r=rund(s*Math.round(rp*100),10000),n=s-r,st=d.steuer==='13b'?0:19,m=rund(n*st,100);
    return{positionen:s,rabattProzent:rp,rabatt:r,netto:n,satz:st,mwst:m,brutto:n+m,offen:offen,abschnitte:ab};
  }
  /* Gleiche Form wie eingelesene Angebote, damit Suche, Projekt anlegen und Sicherung damit arbeiten. */
  function positionen(z){
    var nr=nummern(z),t='';
    return z.map(function(x,i){if(x.k==='t'){t=x.name;return null}return{oz:nr[i],titel:t,name:x.name+(x.opt?' (Bedarfsposition)':''),text:x.text||'',menge:x.menge,einheit:x.einheit||'',preisCt:x.preisCt,summeCt:x.opt?null:zeile(x)}}).filter(Boolean);
  }
  function nummer(f,jahr){return String(f.nrVor||'').replace(/JJJJ/g,String(jahr))+String(Math.max(1,Math.round(+f.nrNaechste)||1)).padStart(3,'0')}
  return{menge:menge,rund:rund,zeile:zeile,nummern:nummern,summe:summe,positionen:positionen,nummer:nummer};
})();
