/* Büro: Dateien aus Plancraft (und anderen Programmen) lesen. Reine Lese-Logik ohne Datenbank.
   CSV (UTF-8 oder Windows), Excel (.xlsx, erstes Blatt) und GAEB-XML (X80–X86). */
window.BIMP=(function(){
  'use strict';
  function norm(v){return String(v==null?'':v).toLowerCase().replace(/ä/g,'ae').replace(/ö/g,'oe').replace(/ü/g,'ue').replace(/ß/g,'ss').replace(/[^a-z0-9]+/g,'')}
  function txt(v,n){return String(v==null?'':v).replace(/\r\n?/g,'\n').trim().slice(0,n||300)}
  function text(buf){
    var b=new Uint8Array(buf);
    if(b[0]===0xFF&&b[1]===0xFE)return new TextDecoder('utf-16le').decode(buf);
    try{return new TextDecoder('utf-8',{fatal:true}).decode(buf).replace(/^\uFEFF/,'')}catch(e){return new TextDecoder('windows-1252').decode(buf)}
  }
  function csv(t){
    t=t.replace(/^\uFEFF/,'').replace(/^sep=.\r?\n/i,'');
    /* Trennzeichen: das häufigste außerhalb von Anführungszeichen in der Kopfzeile. */
    var z={';':0,',':0,'\t':0},q=false,i,c;
    for(i=0;i<t.length;i++){c=t[i];if(c==='"')q=!q;else if(!q&&c==='\n')break;else if(!q&&c in z)z[c]++}
    var d=Object.keys(z).sort(function(a,b){return z[b]-z[a]})[0],rows=[],row=[],f='';q=false;
    for(i=0;i<t.length;i++){c=t[i];
      if(q){if(c==='"'){if(t[i+1]==='"'){f+='"';i++}else q=false}else f+=c}
      else if(c==='"'&&f==='')q=true;
      else if(c===d){row.push(f);f=''}
      else if(c==='\n'||c==='\r'){if(c==='\r'&&t[i+1]==='\n')i++;row.push(f);rows.push(row);row=[];f=''}
      else f+=c}
    if(f!==''||row.length){row.push(f);rows.push(row)}
    return leer(rows);
  }
  function leer(rows){return rows.filter(function(r){return r.some(function(x){return String(x==null?'':x).trim()!==''})})}
  async function zip(buf){
    var v=new DataView(buf),n=buf.byteLength,e=-1,i;
    for(i=n-22;i>=0&&i>n-66000;i--)if(v.getUint32(i,true)===0x06054b50){e=i;break}
    if(e<0)throw new Error('Das ist keine lesbare Excel-Datei.');
    var c=v.getUint16(e+10,true),p=v.getUint32(e+16,true),out={};
    for(i=0;i<c;i++){
      var m=v.getUint16(p+10,true),cs=v.getUint32(p+20,true),us=v.getUint32(p+24,true),nl=v.getUint16(p+28,true),xl=v.getUint16(p+30,true),kl=v.getUint16(p+32,true),o=v.getUint32(p+42,true);
      out[new TextDecoder().decode(new Uint8Array(buf,p+46,nl))]={m:m,cs:cs,us:us,o:o};p+=46+nl+xl+kl}
    return async function(name){
      var x=out[name];if(!x)return null;if(x.us>80e6)throw new Error('Die Excel-Datei ist zu groß.');
      var s=x.o+30+v.getUint16(x.o+26,true)+v.getUint16(x.o+28,true),d=new Uint8Array(buf,s,x.cs);
      if(x.m===0)return new TextDecoder().decode(d);
      if(typeof DecompressionStream==='undefined')throw new Error('Dieses Gerät kann Excel-Dateien nicht lesen. Bitte als CSV speichern.');
      return await new Response(new Blob([d]).stream().pipeThrough(new DecompressionStream('deflate-raw'))).text();
    };
  }
  function xml(t){var d=new DOMParser().parseFromString(t,'application/xml');if(d.getElementsByTagName('parsererror').length)throw new Error('Die Datei ist beschädigt oder nicht lesbar.');return d}
  function tags(n,name){return Array.prototype.slice.call(n.getElementsByTagNameNS('*',name))}
  async function xlsx(buf){
    var get=await zip(buf),wb=await get('xl/workbook.xml'),rel=await get('xl/_rels/workbook.xml.rels');
    if(!wb||!rel)throw new Error('Das ist keine lesbare Excel-Datei.');
    var sh=tags(xml(wb),'sheet')[0],rid=sh&&(sh.getAttribute('r:id')||sh.getAttributeNS('http://schemas.openxmlformats.org/officeDocument/2006/relationships','id'));
    var r=tags(xml(rel),'Relationship').filter(function(x){return x.getAttribute('Id')===rid})[0];
    var ziel=r?r.getAttribute('Target'):'worksheets/sheet1.xml';ziel=ziel.charAt(0)==='/'?ziel.slice(1):'xl/'+ziel;
    var ss=await get('xl/sharedStrings.xml'),str=ss?tags(xml(ss),'si').map(function(s){return tags(s,'t').filter(function(t){return t.parentNode.localName!=='rPh'}).map(function(t){return t.textContent}).join('')}):[];
    var bl=await get(ziel);if(!bl)throw new Error('Das erste Tabellenblatt fehlt.');
    return leer(tags(xml(bl),'row').map(function(z){var out=[];tags(z,'c').forEach(function(c){
      var ref=(c.getAttribute('r')||'').replace(/[0-9]/g,''),k=0,j;for(j=0;j<ref.length;j++)k=k*26+ref.charCodeAt(j)-64;k=ref?k-1:out.length;
      var t=c.getAttribute('t'),v=tags(c,'v')[0],w=v?v.textContent:'';
      if(t==='s')w=str[+w]||'';else if(t==='inlineStr')w=tags(c,'t').map(function(x){return x.textContent}).join('');else if((!t||t==='n')&&w!=='')w=Number(w);
      while(out.length<k)out.push('');out[k]=w});return out}));
  }
  /* Preis in Cent. „1.234,56“, „1234.56“, „12,50 €“; aus Excel kommt schon eine Zahl. null = kein Preis. */
  function cent(v){
    if(typeof v==='number')return isFinite(v)?Math.round(v*100):null;
    var s=String(v==null?'':v).replace(/[^0-9.,\-]/g,'');if(!/[0-9]/.test(s))return null;
    var k=s.lastIndexOf(','),p=s.lastIndexOf('.');
    if(k>=0&&p>=0)s=k>p?s.replace(/\./g,'').replace(',','.'):s.replace(/,/g,'');
    else if(k>=0)s=s.replace(/,(?=.*,)/g,'').replace(',','.');
    else if(p>=0&&(/^-?[1-9][0-9]{0,2}(\.[0-9]{3})+$/.test(s)))s=s.replace(/\./g,'');
    var n=Number(s);return isFinite(n)?Math.round(n*100):null;
  }
  var KF=[['kundennr','Kundennummer',['kundennummer','kundennr','kontaktnummer','debitor','nummer','customernumber']],['firma','Firma',['firma','firmenname','unternehmen','organisation','organisationsname','organization','organizationname','company']],['anrede','Anrede',['anrede','salutation']],['vorname','Vorname',['vorname','firstname','givenname']],['nachname','Nachname',['nachname','lastname','familyname','name','kontakt','kunde','displayname','ansprechpartner']],['strasse','Straße und Hausnummer',['strasse','strassehausnummer','strasseundhausnummer','strassenr','street','streetaddress','address1street','adresse','anschrift','businessstreet','homestreet']],['hausnr','Hausnummer (eigene Spalte)',['hausnummer','hausnr','housenumber']],['plz','PLZ',['plz','postleitzahl','zip','postalcode','zipcode','address1postalcode']],['ort','Ort',['ort','stadt','city','address1city','wohnort']],['land','Land',['land','country','address1country']],['email','E-Mail',['email','emailadresse','mail','emailaddress','email1value','rechnungsemail']],['telefon','Telefon',['telefon','telefonnummer','tel','phone','phone1value','festnetz','businessphone']],['mobil','Mobil',['mobil','mobiltelefon','handy','mobile','mobilephone','mobilnummer']],['ustId','USt-IdNr.',['ustid','ustidnr','umsatzsteuerid','umsatzsteueridentifikationsnummer','vatid','vat']],['leitwegId','Leitweg-ID',['leitwegid','leitweg']],['notiz','Notiz',['notiz','notizen','bemerkung','kommentar','notes','beschreibung']]];
  var LF=[['nr','Nummer',['nummer','nr','artikelnummer','artikelnr','leistungsnummer','artnr','positionsnummer','pos','sku']],['name','Bezeichnung',['bezeichnung','name','titel','kurztext','leistung','artikel','material','kurzbeschreibung','artikelname']],['text','Beschreibung',['beschreibung','langtext','text','details','beschreibungstext','leistungsbeschreibung']],['einheit','Einheit',['einheit','mengeneinheit','me','eh','unit']],['preis','Verkaufspreis netto',['preis','verkaufspreis','vk','vkpreis','einzelpreis','ep','nettopreis','einheitspreis','vknetto','verkaufspreisnetto','preisnetto','einzelpreisnetto','price']],['ek','Einkaufspreis netto',['einkaufspreis','ek','ekpreis','eknetto','einkaufspreisnetto','kosten','materialkosten']],['gruppe','Gruppe',['gruppe','kategorie','materialgruppe','warengruppe','leistungsgruppe','category']],['typ','Art (Leistung/Material)',['typ','art','type','positionsart']]];
  /* Spalten vorschlagen: exakte Treffer in der Reihenfolge der Begriffe, jede Spalte nur einmal. */
  function zuordnen(kopf,felder){
    var k=kopf.map(function(h){return norm(h)}),weg={},m={};
    felder.forEach(function(f){m[f[0]]=-1;for(var i=0;i<f[2].length;i++){var j=k.findIndex(function(h,x){return h===f[2][i]&&!weg[x]});if(j>=0){m[f[0]]=j;weg[j]=1;break}}});
    return m;
  }
  function kunde(r,m){
    var g=function(f,n){return m[f]>=0?txt(r[m[f]],n):''},x={};KF.forEach(function(f){x[f[0]]=g(f[0],f[0]==='notiz'?2000:200)});
    if(x.hausnr&&x.strasse)x.strasse+=' '+x.hausnr;delete x.hausnr;
    /* Ganze Anschrift in einer Spalte: „Musterweg 1, 76227 Karlsruhe“ */
    if(x.strasse&&!x.plz&&!x.ort){var a=x.strasse.match(/^([\s\S]*?)[,\n]\s*(?:D-)?(\d{5})\s+([^,\n]+)/);if(a){x.strasse=a[1].trim().replace(/\n/g,', ');x.plz=a[2];x.ort=a[3].trim()}}
    if(/^\d{4}$/.test(x.plz)&&(!x.land||/^(de|deutschland|germany)$/i.test(x.land)))x.plz='0'+x.plz;
    x.art=x.firma?'firma':'privat';return x;
  }
  function kname(x){return x.firma||[x.vorname,x.nachname].filter(Boolean).join(' ')}
  function leistung(r,m){
    var g=function(f,n){return m[f]>=0?txt(r[m[f]],n):''};var t=norm(g('typ'));
    var x={nr:g('nr',60),name:g('name',300),text:g('text',6000),einheit:g('einheit',20),gruppe:g('gruppe',100),typ:/material|artikel|produkt/.test(t)?'material':/leistung|lohn|arbeit/.test(t)?'leistung':''};
    if(!x.name&&x.text)x.name=x.text.split('\n')[0].slice(0,150);
    x.preisCt=m.preis>=0?cent(r[m.preis]):null;x.ekCt=m.ek>=0?cent(r[m.ek]):null;return x;
  }
  function gaeb(t){
    var d=xml(t);if(!tags(d,'GAEB').length)throw new Error('Das ist keine GAEB-XML-Datei. Bitte in Plancraft als X80 bis X86 exportieren.');
    var kind=function(n,name){return Array.prototype.filter.call(n.children,function(x){return x.localName===name})[0]};
    var lies=function(n){if(!n)return '';var ps=tags(n,'p');return txt((ps.length?ps.map(function(p){return p.textContent.replace(/\s+/g,' ').trim()}).join('\n'):n.textContent.replace(/[ \t]+/g,' ')),6000)};
    var zahl=function(n,name){var x=kind(n,name),v=x?Number(x.textContent.trim().replace(',','.')):NaN;return isFinite(v)?v:null};
    var pos=tags(d,'Item').map(function(it){
      var oz=[],titel='',p=it;while(p&&p.getAttribute){var o=p.getAttribute('RNoPart');if(o)oz.unshift(o.trim());if(p.localName==='BoQCtgy'&&!titel)titel=lies(kind(p,'LblTx'));p=p.parentNode}
      var ol=tags(it,'OutlineText')[0],de=tags(it,'DetailTxt')[0],kurz=lies(ol).replace(/\n+/g,' '),lang=lies(de),menge=zahl(it,'Qty'),up=zahl(it,'UP'),it2=zahl(it,'IT'),qu=kind(it,'QU');
      if(up==null&&it2!=null&&menge)up=it2/menge;
      return{oz:oz.join('.').slice(0,60),titel:titel.slice(0,200),name:(kurz||lang.split('\n')[0]||'Position ohne Text').slice(0,300),text:lang===kurz?'':lang,menge:menge,einheit:qu?txt(qu.textContent,20):'',preisCt:up==null?null:Math.round(up*100),summeCt:it2!=null?Math.round(it2*100):(up!=null&&menge!=null?Math.round(up*menge*100):null)};
    });
    if(!pos.length)throw new Error('In der Datei stehen keine Positionen.');
    var pi=tags(d,'PrjInfo')[0],nm=pi&&(kind(pi,'LblPrj')||kind(pi,'NamePrj'));
    return{name:nm?txt(nm.textContent,200):'',positionen:pos,summeCt:pos.reduce(function(a,x){return a+(x.summeCt||0)},0)};
  }
  /* Abgleich mit dem Bestand. Leere Felder aus der Datei überschreiben nie etwas. */
  function abgleich(neu,alt,key){
    var idx={},out={neu:[],anders:[],gleich:0},da={};
    alt.forEach(function(a){key(a).forEach(function(k){if(k&&!idx[k])idx[k]=a})});
    neu.forEach(function(x){
      var ks=key(x).filter(Boolean),a=null;ks.some(function(k){a=idx[k]||null;if(a&&a.kundennr&&x.kundennr&&norm(a.kundennr)!==norm(x.kundennr))a=null;return a});
      if(!a){if(ks.some(function(k){return da[k]})){out.gleich++;return}ks.forEach(function(k){da[k]=1});out.neu.push(x);return}
      var p={};Object.keys(x).forEach(function(f){var v=x[f];if(v===''||v==null||f==='art')return;if(a[f]!==v)p[f]=v});
      if(Object.keys(p).length)out.anders.push({id:a.id,alt:a,patch:p});else out.gleich++;
    });
    return out;
  }
  /* Gleicher Name allein reicht nicht: zwei Kunden können gleich heißen. */
  var kkey=function(x){return[x.kundennr?'n'+norm(x.kundennr):'','a'+norm(kname(x))+'|'+norm(x.plz)+'|'+norm(x.strasse)]};
  var lkey=function(x){return x.nr?['n'+norm(x.nr)]:['a'+norm(x.name)+'|'+norm(x.einheit)+'|'+norm(x.text).slice(0,200)]};
  return{text:text,csv:csv,xlsx:xlsx,gaeb:gaeb,cent:cent,norm:norm,KF:KF,LF:LF,zuordnen:zuordnen,kunde:kunde,kname:kname,leistung:leistung,abgleich:abgleich,kkey:kkey,lkey:lkey};
})();
