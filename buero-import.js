/* Büro: Dateien aus Plancraft (und anderen Programmen) lesen. Reine Lese-Logik ohne Datenbank.
   CSV (UTF-8, Windows, DOS oder Mac), Excel (.xlsx, erstes Blatt) und GAEB-XML (X80–X86). */
window.BIMP=(function(){
  'use strict';
  function norm(v){return String(v==null?'':v).toLowerCase().replace(/ä/g,'ae').replace(/ö/g,'oe').replace(/ü/g,'ue').replace(/ß/g,'ss').replace(/[^a-z0-9]+/g,'')}
  function txt(v,n){return String(v==null?'':v).replace(/\r\n?/g,'\n').trim().slice(0,n||300)}
  /* Windows-1252: Zeichen, deren Code nicht gleich dem Byte ist (0x80–0x9F). */
  var W={};'€‚ƒ„…†‡ˆ‰Š‹ŒŽ‘’“”•–—˜™š›œžŸ'.split('').forEach(function(c,i){W[c]=[0x80,0x82,0x83,0x84,0x85,0x86,0x87,0x88,0x89,0x8A,0x8B,0x8C,0x8E,0x91,0x92,0x93,0x94,0x95,0x96,0x97,0x98,0x99,0x9A,0x9B,0x9C,0x9E,0x9F][i]});
  /* „MÃ¼ller“ -> „Müller“: UTF-8, das irgendwo als Windows-Text gelesen wurde. Nur Ã, Â und â€ als Anfang,
     die kommen in deutschen Texten so nicht vor; „Ä“ vor einem Anführungszeichen bleibt dadurch unberührt. */
  function umlaut(v){
    var t=String(v==null?'':v),i,n;
    for(i=0;i<3&&/[ÃÂâ]/.test(t);i++){
      n=t.replace(/[ÃÂ][\u0080-\u00BF€‚ƒ„…†‡ˆ‰Š‹ŒŽ‘’“”•–—˜™š›œžŸ]|â[€\u0080‚\u0082][\u0080-\u00BF€‚ƒ„…†‡ˆ‰Š‹ŒŽ‘’“”•–—˜™š›œžŸ]/g,function(m){
        try{return new TextDecoder('utf-8',{fatal:true}).decode(new Uint8Array(m.split('').map(function(c){return W[c]||c.charCodeAt(0)})))}catch(e){return m}});
      if(n===t)break;t=n}
    return t;
  }
  /* Ganze Datensätze (auch verschachtelt) prüfen; gibt nur die geänderten Felder zurück, sonst null. */
  function umlautTief(v){return typeof v==='string'?umlaut(v):Array.isArray(v)?v.map(umlautTief):v&&typeof v==='object'&&Object.getPrototypeOf(v)===Object.prototype?Object.keys(v).reduce(function(o,k){o[k]=umlautTief(v[k]);return o},{}):v}
  function umlautPatch(x){var p={},n=0;Object.keys(x).forEach(function(k){if(k==='id')return;var s=JSON.stringify(x[k]);if(!s||!/[ÃÂâ]/.test(s))return;var u=umlautTief(x[k]);if(JSON.stringify(u)!==s){p[k]=u;n++}});return n?p:null}
  /* Länge einer gültigen UTF-8-Folge (2–4 Byte) ab Stelle i, sonst 0. */
  function folge(b,i){var c=b[i],n=c>=0xC2&&c<=0xDF?2:c>=0xE0&&c<=0xEF?3:c>=0xF0&&c<=0xF4?4:0;if(!n||i+n>b.length)return 0;for(var j=1;j<n;j++)if((b[i+j]&0xC0)!==0x80)return 0;return n}
  function text(buf){
    var b=new Uint8Array(buf),i,n,gut=0,schlecht=0;
    if(b[0]===0xFF&&b[1]===0xFE)return new TextDecoder('utf-16le').decode(buf);
    if(b[0]===0xFE&&b[1]===0xFF)return new TextDecoder('utf-16be').decode(buf);
    try{return umlaut(new TextDecoder('utf-8',{fatal:true}).decode(buf).replace(/^\uFEFF/,''))}catch(e){}
    for(i=0;i<b.length;i++){if(b[i]<0x80)continue;n=folge(b,i);if(n){gut++;i+=n-1}else schlecht++}
    var win=new TextDecoder('windows-1252');
    /* Fast alles ist UTF-8, nur einzelne Zeichen sind kaputt: nur diese einzeln als Windows-Zeichen lesen. */
    if(gut>schlecht){
      var u=new TextDecoder('utf-8',{ignoreBOM:true}),out=[],ab=0;
      for(i=0;i<b.length;i++){if(b[i]<0x80)continue;n=folge(b,i);if(n){i+=n-1;continue}
        out.push(u.decode(b.subarray(ab,i)),win.decode(b.subarray(i,i+1)));ab=i+1}
      out.push(u.decode(b.subarray(ab)));return umlaut(out.join('').replace(/^\uFEFF/,''));
    }
    /* Sonst Windows, altes DOS (CP850) oder Mac: was ergibt mehr deutsche Umlaute? Bei Gleichstand Windows. */
    var T={dos:{0x84:'ä',0x94:'ö',0x81:'ü',0x8E:'Ä',0x99:'Ö',0x9A:'Ü',0xE1:'ß'},mac:{0x8A:'ä',0x9A:'ö',0x9F:'ü',0x80:'Ä',0x85:'Ö',0x86:'Ü',0xA7:'ß'},win:{0xE4:1,0xF6:1,0xFC:1,0xC4:1,0xD6:1,0xDC:1,0xDF:1}},z={dos:0,mac:0,win:0};
    function bu(c){return(c>=65&&c<=90)||(c>=97&&c<=122)}
    for(i=0;i<b.length;i++)if(b[i]>=0x80&&(bu(b[i-1])||bu(b[i+1])))for(var k in T)if(T[k][b[i]])z[k]++;
    if(z.mac>z.win&&z.mac>=z.dos&&z.mac>0)return new TextDecoder('macintosh').decode(buf);
    if(z.dos>z.win){var o=win.decode(buf).split('');for(i=0;i<b.length;i++)if(T.dos[b[i]])o[i]=T.dos[b[i]];return o.join('')}
    return win.decode(buf);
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
  var PF=[['nr','Projektnummer',['projektnummer','projektnr','nummer','nr']],['name','Projektname',['projektname','projekt','name','bezeichnung','baustelle','titel','bauvorhaben']],['kunde','Kunde',['kunde','kundenname','auftraggeber','kontakt']],['strasse','Straße oder ganze Adresse',['strasse','strassehausnummer','adresse','baustellenadresse','anschrift','projektadresse']],['plz','PLZ',['plz','postleitzahl']],['ort','Ort',['ort','stadt']],['status','Status',['status','projektstatus','phase']]];
  function pstatus(v){var t=norm(v);
    if(/abgelehnt|verloren|storn|absage/.test(t))return 'abgelehnt';
    if(/beendet|abgeschl|fertig|erledigt|abgerechnet|archiv|bezahlt/.test(t))return 'beendet';
    if(/inarbeit|laufend|aktiv|ausfuehrung|begonnen/.test(t))return 'inarbeit';
    if(/bestaetigt|beauftragt|auftragerteilt|angenommen|auftrag$/.test(t))return 'bestaetigt';return 'geplant'}
  function arr(v){return Array.isArray(v)?v.filter(function(x){return x&&typeof x==='object'}):[]}
  function projekt(o){
    var a=[txt(o.strasse,200),[txt(o.plz,10),txt(o.ort,100)].filter(Boolean).join(' ')].filter(Boolean).join(', ');
    return{nr:txt(o.nr,60),name:txt(o.name,200),kunde:txt(o.kunde,200),kundennr:txt(o.kundennr,60),adresse:a||txt(o.adresse,300),status:pstatus(o.status),
      raeume:arr(o.raeume).map(function(x){return{name:txt(x.name,160),aufgaben:(Array.isArray(x.aufgaben)?x.aufgaben:[]).map(function(t){return txt(typeof t==='object'&&t?t.name:t,500).replace(/\s+/g,' ')}).filter(Boolean).slice(0,300)}}).filter(function(x){return x.name}).slice(0,200)};
  }
  /* Abschnitte werden Räume, Positionen werden Aufgaben. Preise bleiben draußen, denn Projekte sehen auch Mitarbeiter. */
  function raeume(pos){
    var out=[],idx={};(pos||[]).forEach(function(p){var n=p.titel||'Allgemein';if(!idx[n]){idx[n]={name:n.slice(0,160),aufgaben:[]};out.push(idx[n])}
      idx[n].aufgaben.push((p.name+(p.menge!=null?' ('+p.menge.toLocaleString('de-DE')+(p.einheit?' '+p.einheit:'')+')':'')).slice(0,500))});return out;
  }
  var ARTEN={angebot:'Angebot',auftrag:'Auftragsbestätigung',rechnung:'Rechnung',abschlag:'Abschlagsrechnung',schluss:'Schlussrechnung',storno:'Storno',sonstiges:'Dokument'};
  function dart(v){var t=norm(v);return /storno|gutschrift/.test(t)?'storno':/abschlag|teilrechnung/.test(t)?'abschlag':/schluss/.test(t)?'schluss':/rechnung/.test(t)?'rechnung':/auftrag/.test(t)?'auftrag':/angebot|kostenvoranschlag|nachtrag/.test(t)?'angebot':'sonstiges'}
  function datum(v){var t=String(v==null?'':v).trim(),m=t.match(/^(\d{4})-(\d{2})-(\d{2})/);if(m)return m[1]+'-'+m[2]+'-'+m[3];m=t.match(/^(\d{1,2})\.(\d{1,2})\.(\d{4})/);return m?m[3]+'-'+('0'+m[2]).slice(-2)+'-'+('0'+m[1]).slice(-2):''}
  function zahl(v){if(typeof v==='number')return isFinite(v)?v:null;var t=String(v==null?'':v).replace(/[^0-9.,-]/g,'');if(!/[0-9]/.test(t))return null;if(t.indexOf(',')>=0)t=t.replace(/\./g,'').replace(',','.');var n=Number(t);return isFinite(n)?n:null}
  function dokument(o){
    var pos=arr(o.positionen).map(function(p){var m=zahl(p.menge),e=cent(p.preis),g=cent(p.summe);return{oz:txt(p.nr,60),titel:txt(p.titel,200),name:txt(p.name,300)||txt(p.text,150).split('\n')[0]||'Position ohne Text',text:txt(p.text,6000),menge:m,einheit:txt(p.einheit,20),preisCt:e,summeCt:g!=null?g:(e!=null&&m!=null?Math.round(e*m):null)}});
    var n=cent(o.netto),a=dart(o.art),nr=txt(o.nr,60);
    return{art:a,nr:nr,datum:datum(o.datum),name:txt(o.name,200)||[ARTEN[a],nr].filter(Boolean).join(' '),kunde:txt(o.kunde,200),projekt:txt(o.projekt,200),status:txt(o.status,60),positionen:pos,summeCt:n!=null?n:pos.reduce(function(x,p){return x+(p.summeCt||0)},0),bruttoCt:cent(o.brutto)};
  }
  function hash(t){var a=5381,b=52711,i;for(i=0;i<t.length;i++){a=(a*33^t.charCodeAt(i))>>>0;b=(b*31+t.charCodeAt(i))>>>0}return a.toString(36)+b.toString(36)}
  function bericht(o){return{projektnr:txt(o.projektnr,60),projekt:txt(o.projekt,200),d:{k:'bericht',art:txt(o.art,80)||'Bericht',nr:txt(o.nr,60),datum:datum(o.datum),titel:txt(o.titel,200),autor:txt(o.autor,120),text:txt(o.text,60000)}}}
  function chat(o){return{projektnr:txt(o.projektnr,60),projekt:txt(o.projekt,200),n:arr(o.nachrichten).map(function(m){var z=String(m.zeit||'').match(/^(\d{1,2}):(\d{2})/);return{d:datum(m.datum),z:z?('0'+z[1]).slice(-2)+':'+z[2]:'',n:txt(m.name,120),t:txt(m.text,8000)}}).filter(function(m){return m.t})}}
  /* Gleicher Bericht = gleiche Kennung, dann entsteht beim zweiten Einlesen nichts doppelt. */
  function bid(d){return 'b'+hash(norm(d.art)+'|'+d.datum+'|'+(d.nr?'n'+norm(d.nr):norm(d.titel)+'|'+norm(d.autor)+'|'+norm(d.text)))}
  function mkey(m){return m.d+'|'+m.z+'|'+norm(m.n)+'|'+hash(m.t)}
  /* Antwort von Claude lesen: JSON als Datei oder eingefügter Text, auch mehrere Blöcke hintereinander. */
  function paket(roh){
    var t=String(roh||'').replace(/^\uFEFF/,''),bl=[],i=0;
    while(i<t.length){var a=t.indexOf('{',i);if(a<0)break;var tief=0,q=false,e=-1,j;
      for(j=a;j<t.length;j++){var c=t[j];if(q){if(c==='\\')j++;else if(c==='"')q=false}else if(c==='"')q=true;else if(c==='{')tief++;else if(c==='}'&&--tief===0){e=j;break}}
      if(e<0){if(/"(kunden|leistungen|projekte|dokumente|berichte|chats)"/.test(t.slice(a)))throw new Error('Der Text ist abgeschnitten. Bitte Claude, die Daten auf kleinere Dateien aufzuteilen.');break}
      try{bl.push(JSON.parse(t.slice(a,e+1)))}catch(x){if(/"(kunden|leistungen|projekte|dokumente|berichte|chats)"/.test(t.slice(a,e+1)))throw new Error('Die Daten sind nicht lesbar. Bitte Claude um gültiges JSON als Datei.')}
      i=e+1}
    var out={kunden:[],leistungen:[],projekte:[],dokumente:[],berichte:[],chats:[]},da=false;
    bl.forEach(function(d){if(!d||typeof d!=='object')return;['kunden','leistungen','projekte','dokumente','berichte','chats'].forEach(function(k){if(Array.isArray(d[k]))da=true});
      arr(d.kunden).forEach(function(o){var m={},r=KF.map(function(f,n){m[f[0]]=n;return o[f[0]]}),x=kunde(r,m);if(kname(x))out.kunden.push(x)});
      arr(d.leistungen).forEach(function(o){var x={nr:txt(o.nr,60),name:txt(o.name,300)||txt(o.text,150).split('\n')[0],text:txt(o.text,6000),einheit:txt(o.einheit,20),gruppe:txt(o.gruppe,100),typ:/material|artikel/.test(norm(o.typ))?'material':'leistung',preisCt:cent(o.preis),ekCt:cent(o.ek)};if(x.name)out.leistungen.push(x)});
      arr(d.projekte).forEach(function(o){var x=projekt(o);if(x.name)out.projekte.push(x)});
      arr(d.berichte).forEach(function(o){var x=bericht(o);if(x.d.text||x.d.titel)out.berichte.push(x)});arr(d.chats).forEach(function(o){var x=chat(o);if(x.n.length)out.chats.push(x)});
      arr(d.dokumente).forEach(function(o){out.dokumente.push(dokument(o))})});
    if(!da)throw new Error('Darin stehen keine Daten für das Büro. Kopiere den Auftrag noch einmal und füge die ganze Antwort ein.');
    return out;
  }
  /* Passendes vorhandenes Projekt: sicher = gleiche Nummer oder gleicher Name, sonst nur ein Vorschlag. */
  function treffer(x,alt){
    var n=norm(x.name),ad=norm(x.adresse),f=function(g){return alt.filter(g)[0]};
    var a=x.nr&&f(function(p){return p.pcNr&&norm(p.pcNr)===norm(x.nr)})||f(function(p){return n&&norm(p.name)===n});if(a)return{p:a,sicher:true};
    var str=norm(String(x.adresse).split(',')[0]);
    a=/\d/.test(str)&&str.length>5&&f(function(p){return norm(String(p.adresse||'').split(',')[0])===str||norm(p.name).indexOf(str)>=0});
    if(!a&&n.length>5)a=f(function(p){var m=norm(p.name);return m.length>5&&(m.indexOf(n)>=0||n.indexOf(m)>=0)});
    return a?{p:a,sicher:false}:null;
  }
  return{bid:bid,mkey:mkey,PF:PF,pstatus:pstatus,projekt:projekt,raeume:raeume,ARTEN:ARTEN,dokument:dokument,datum:datum,paket:paket,treffer:treffer,text:text,umlaut:umlaut,umlautPatch:umlautPatch,csv:csv,xlsx:xlsx,gaeb:gaeb,cent:cent,norm:norm,KF:KF,LF:LF,zuordnen:zuordnen,kunde:kunde,kname:kname,leistung:leistung,abgleich:abgleich,kkey:kkey,lkey:lkey};
})();
