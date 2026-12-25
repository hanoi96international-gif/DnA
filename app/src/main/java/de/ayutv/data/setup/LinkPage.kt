package de.ayutv.data.setup

import java.security.MessageDigest
import kotlin.io.encoding.Base64

/**
 * Seiten für den Browser im Heimnetz (Fernbedienung, Einrichten): Die Seite selbst enthält nichts Persönliches, alles Weitere
 * läuft über die verschlüsselte Verbindung [LocalLink]. Die PIN steht hinter „#“ in der Adresse – diesen Teil schickt ein Browser
 * nie ins Netz – oder wird auf der Seite eingegeben.
 */
object LinkPage {
    /**
     * Rechnung wie in [LocalLink] (SHA-256, HMAC, HKDF, AES-256-CTR, SRP-6a), weil Browser ihre eingebaute auf http-Seiten sperren.
     * Nur Sprachmittel, die auch die Tests ausführen können. `rnd(n)` liefert n Zufallsbytes.
     */
    internal const val CRYPTO = """
var DnaLink=(function(){
'use strict';
var K=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
function rr(x,n){return x>>>n|x<<32-n}
function sha(m){
 var h=[0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
 var n=m.length,t=((n+8>>6)+1)*64,b=new Uint8Array(t),w=new Int32Array(64),i,p;
 b.set(m);b[n]=128;
 for(var bits=n*8,j=1;j<=8;j++){b[t-j]=bits%256;bits=Math.floor(bits/256)}
 for(p=0;p<t;p+=64){
  for(i=0;i<16;i++)w[i]=b[p+4*i]<<24|b[p+4*i+1]<<16|b[p+4*i+2]<<8|b[p+4*i+3];
  for(;i<64;i++){var x=w[i-15],y=w[i-2];w[i]=(rr(x,7)^rr(x,18)^x>>>3)+(rr(y,17)^rr(y,19)^y>>>10)+w[i-7]+w[i-16]|0}
  var a=h[0]|0,c=h[1]|0,d=h[2]|0,e=h[3]|0,f=h[4]|0,g=h[5]|0,q=h[6]|0,r=h[7]|0;
  for(i=0;i<64;i++){
   var u=r+(rr(f,6)^rr(f,11)^rr(f,25))+(f&g^~f&q)+K[i]+w[i]|0,v=(rr(a,2)^rr(a,13)^rr(a,22))+(a&c^a&d^c&d)|0;
   r=q;q=g;g=f;f=e+u|0;e=d;d=c;c=a;a=u+v|0
  }
  h[0]=h[0]+a|0;h[1]=h[1]+c|0;h[2]=h[2]+d|0;h[3]=h[3]+e|0;h[4]=h[4]+f|0;h[5]=h[5]+g|0;h[6]=h[6]+q|0;h[7]=h[7]+r|0
 }
 var o=new Uint8Array(32);
 for(i=0;i<32;i++)o[i]=h[i>>2]>>>24-8*(i%4)&255;
 return o
}
function cat(){
 var n=0,i;for(i=0;i<arguments.length;i++)n+=arguments[i].length;
 var o=new Uint8Array(n);n=0;
 for(i=0;i<arguments.length;i++){o.set(arguments[i],n);n+=arguments[i].length}
 return o
}
function hmac(k,m){
 var a=new Uint8Array(64),b=new Uint8Array(64),i;if(k.length>64)k=sha(k);
 for(i=0;i<64;i++){a[i]=(k[i]||0)^54;b[i]=(k[i]||0)^92}
 return sha(cat(b,sha(cat(a,m))))
}
function hkdf(secret,info,salt){return hmac(hmac(salt,secret),cat(utf(info),new Uint8Array([1])))}
function utf(s){
 var t=unescape(encodeURIComponent(s)),o=new Uint8Array(t.length);
 for(var i=0;i<t.length;i++)o[i]=t.charCodeAt(i);
 return o
}
function text(b){
 var s='';for(var i=0;i<b.length;i+=8192)s+=String.fromCharCode.apply(null,Array.prototype.slice.call(b,i,Math.min(i+8192,b.length)));
 return decodeURIComponent(escape(s))
}
var AB='ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
function b64(b){
 var s='',i;for(i=0;i<b.length;i+=3){var v=b[i]<<16|(b[i+1]||0)<<8|(b[i+2]||0);
  s+=AB.charAt(v>>18)+AB.charAt(v>>12&63)+(i+1<b.length?AB.charAt(v>>6&63):'')+(i+2<b.length?AB.charAt(v&63):'')}
 return s
}
function un64(s){
 s=s.replace(/[^A-Za-z0-9_-]/g,'');var o=new Uint8Array(Math.floor(s.length*3/4)),v=0,n=0,p=0;
 for(var i=0;i<s.length;i++){v=v<<6|AB.indexOf(s.charAt(i));n+=6;if(n>=8){n-=8;o[p++]=v>>n&255;v&=(1<<n)-1}}
 return o
}
var S=new Uint8Array(256),T=[[],[],[],[]];
(function(){
 var d=[],i,x=0,y=0;for(i=0;i<256;i++)d[i]=i<128?i<<1:i<<1^283;
 for(i=0;i<256;i++){
  var s=y^y<<1^y<<2^y<<3^y<<4;s=s>>>8^s&255^99;S[x]=s;
  var t=d[s]*257^s*16843008;T[0][x]=t<<24|t>>>8;T[1][x]=t<<16|t>>>16;T[2][x]=t<<8|t>>>24;T[3][x]=t|0;
  var a=d[x],b=d[a],c=d[b];if(!x)x=y=1;else{x=a^d[d[d[c^a]]];y^=d[d[y]]}
 }
})();
function sub(t){return S[t>>>24]<<24|S[t>>>16&255]<<16|S[t>>>8&255]<<8|S[t&255]}
function expand(k){
 var w=[],r=[0,1,2,4,8,16,32,64];
 for(var i=0;i<60;i++){
  if(i<8){w[i]=k[4*i]<<24|k[4*i+1]<<16|k[4*i+2]<<8|k[4*i+3];continue}
  var t=w[i-1];if(i%8===0)t=sub(t<<8|t>>>24)^r[i/8]<<24;else if(i%8===4)t=sub(t);
  w[i]=w[i-8]^t
 }
 return w
}
function ctr(k,num,data){
 var w=expand(k),o=new Uint8Array(data.length),hi=Math.floor(num/4294967296)|0,lo=num|0;
 for(var p=0,n=0;p<data.length;p+=16,n++){
  var a=hi^w[0],b=lo^w[1],c=w[2],d=n^w[3],j=4;
  for(var r=1;r<14;r++){
   var e=T[0][a>>>24]^T[1][b>>>16&255]^T[2][c>>>8&255]^T[3][d&255]^w[j],f=T[0][b>>>24]^T[1][c>>>16&255]^T[2][d>>>8&255]^T[3][a&255]^w[j+1],
    g=T[0][c>>>24]^T[1][d>>>16&255]^T[2][a>>>8&255]^T[3][b&255]^w[j+2],h=T[0][d>>>24]^T[1][a>>>16&255]^T[2][b>>>8&255]^T[3][c&255]^w[j+3];
   a=e;b=f;c=g;d=h;j+=4
  }
  var q=[S[a>>>24]<<24|S[b>>>16&255]<<16|S[c>>>8&255]<<8|S[d&255],S[b>>>24]<<24|S[c>>>16&255]<<16|S[d>>>8&255]<<8|S[a&255],
   S[c>>>24]<<24|S[d>>>16&255]<<16|S[a>>>8&255]<<8|S[b&255],S[d>>>24]<<24|S[a>>>16&255]<<16|S[b>>>8&255]<<8|S[c&255]];
  for(var i=0;i<16&&p+i<data.length;i++)o[p+i]=data[p+i]^(q[i>>2]^w[56+(i>>2)])>>>24-8*(i%4)&255
 }
 return o
}
var N=BigInt('0x@N@'),G=BigInt(5),SIZE=384;
function num(b){var s='0x0';for(var i=0;i<b.length;i++)s+=(b[i]<16?'0':'')+b[i].toString(16);return BigInt(s)}
function pad(n){var s=n.toString(16),o=new Uint8Array(SIZE);while(s.length<SIZE*2)s='0'+s;for(var i=0;i<SIZE;i++)o[i]=parseInt(s.substr(2*i,2),16);return o}
function pow(b,e){
 var r=BigInt(1),s=e.toString(2);b=b%N;
 for(var i=0;i<s.length;i++){r=r*r%N;if(s.charAt(i)==='1')r=r*b%N}
 return r
}
var MUL=num(sha(cat(pad(N),pad(G))));
function same(a,b){var d=a.length^b.length;for(var i=0;i<a.length;i++)d|=a[i]^b[i];return d===0}
function count(n){var o=new Uint8Array(8);for(var i=7;i>=0;i--){o[i]=n%256;n=Math.floor(n/256)}return o}
function seal(key,mac,head,n,plain){var s=cat(head,count(n),ctr(key,n,plain));return cat(s,hmac(mac,s))}
function open(key,mac,frame){
 var e=frame.length-32;if(e<8||!same(hmac(mac,frame.subarray(0,e)),frame.subarray(e)))return null;
 var n=0;for(var i=0;i<8;i++)n=n*256+frame[i];
 return{n:n,plain:ctr(key,n,frame.subarray(8,e))}
}
function begin(name,secret,rnd){
 var a=num(rnd(32)),A=pad(pow(G,a));
 return{hello:name+'.'+b64(A),answer:function(t){
  var p=t.split('.'),salt=un64(p[1]),B=num(un64(p[2]));if(B%N===BigInt(0))throw new Error('B');
  var u=num(sha(cat(A,pad(B)))),x=num(sha(cat(salt,sha(cat(utf(name),utf(':'),secret)))));
  var s=pow(((B-MUL*pow(G,x))%N+N)%N,a+u*x),k=sha(pad(s)),z=sha(cat(A,pad(B)));
  var m1=hmac(k,cat(utf('client'),A,pad(B),salt,utf(name))),m2=hmac(k,cat(utf('server'),m1));
  function part(q){return hkdf(k,'dna-tv link '+q,z)}
  var id=un64(p[0]),ck=part('request'),cm=part('request mac'),sk=part('reply'),sm=part('reply mac'),next=0;
  return{proof:p[0]+'.'+b64(m1),check:function(t){return same(un64(t),m2)},
   seal:function(path,body){var n=next++;return{n:n,frame:seal(ck,cm,id,n,cat(utf(path+'\n'),body))}},
   open:function(n,frame){
    var r=open(sk,sm,frame);if(!r||r.n!==n)return null;
    var i=r.plain.indexOf(10);return{code:parseInt(text(r.plain.subarray(0,i)),10),bytes:r.plain.subarray(i+1)}}}
 }}
}
return{begin:begin,utf:utf,text:text,sha:sha,hmac:hmac,ctr:ctr,b64:b64,un64:un64}
})();
"""

    /** Verbinden (PIN aus der Adresse oder vom Nutzer) und Anfragen: `Dna.call(pfad, inhalt)` → {code, bytes}. */
    private const val LINK = """
var Dna=(function(){
'use strict';
var link=null,pending=null,pin=decodeURIComponent(location.hash.slice(1)).replace(/\D/g,'');
function rnd(n){var b=new Uint8Array(n);crypto.getRandomValues(b);return b}
async function post(p,b){var r=await fetch(p,{method:'POST',body:b});return{code:r.status,bytes:new Uint8Array(await r.arrayBuffer())}}
async function open(){
 var s=DnaLink.begin('pin',DnaLink.utf(pin),rnd),r=await post('/l1',s.hello);
 if(r.code!==200)throw new Error('Der Fernseher antwortet nicht ('+r.code+')');
 var l=s.answer(DnaLink.text(r.bytes));r=await post('/l2',l.proof);
 if(r.code===401){pin='';throw new Error('Falsche PIN')}
 if(r.code!==200||!l.check(DnaLink.text(r.bytes)))throw new Error('Verbindung nicht möglich ('+r.code+')');
 return l
}
function ask(message){return new Promise(function(done){
 var f=document.getElementById('dna-pin'),i=document.getElementById('dna-pin-in');
 document.getElementById('dna-pin-text').textContent=message;f.hidden=false;document.getElementById('dna').hidden=true;i.value='';i.focus();
 f.onsubmit=function(e){e.preventDefault();var v=i.value.replace(/\D/g,'');if(v.length<4)return;pin=v;f.hidden=true;document.getElementById('dna').hidden=false;done()}
})}
async function connect(){
 var why='PIN vom Bildschirm eingeben';
 for(;;){
  if(!pin)await ask(why);
  try{link=await open();history.replaceState(null,'','#'+pin);return link}
  catch(e){if(pin)throw e;why=e.message+' – bitte die PIN vom Bildschirm eingeben'}
 }
}
function ready(){if(!pending)pending=connect().finally(function(){pending=null});return pending}
async function call(path,body){
 for(var i=0;i<2;i++){
  var l=link||await ready(),m=l.seal(path,typeof body==='string'?DnaLink.utf(body):body||new Uint8Array(0)),r=await post('/l',m.frame);
  if(r.code===410){if(link===l)link=null;continue}
  if(r.code!==200)throw new Error('Der Fernseher antwortet mit '+r.code);
  var a=l.open(m.n,r.bytes);if(!a)throw new Error('Antwort verfälscht');
  return a
 }
 throw new Error('Keine Verbindung')
}
return{call:call,text:function(a){return DnaLink.text(a.bytes)}}
})();
"""

    private const val ENTRY = """<form id=dna-pin hidden><p id=dna-pin-text></p><input id=dna-pin-in inputmode=numeric autocomplete=one-time-code maxlength=8 placeholder=PIN><button>Verbinden</button></form>"""

    /** Ganze Seite. [body] steht erst da, wenn die PIN bekannt ist; [script] benutzt `Dna.call`. */
    fun html(title: String, style: String, body: String, script: String): String =
        """<!doctype html><html lang=de><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>$title</title>""" +
            "<style>[hidden]{display:none!important}$style</style></head><body>$ENTRY<div id=dna>$body</div><script>${code(script)}</script></body></html>"

    private fun code(script: String): String = CRYPTO.replace("@N@", LocalLink.N.toString(16)) + LINK + script

    internal val crypto: String get() = CRYPTO.replace("@N@", LocalLink.N.toString(16))

    /** Kopfzeilen dazu: Nur genau dieses Skript darf laufen, und reden darf es nur mit dem Fernseher selbst. */
    fun headers(script: String): Map<String, String> = mapOf(
        "Cache-Control" to "no-store",
        "X-Content-Type-Options" to "nosniff",
        "X-Frame-Options" to "DENY",
        "Referrer-Policy" to "no-referrer",
        "Content-Security-Policy" to "default-src 'none'; connect-src 'self'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; " +
            "script-src 'sha256-${Base64.encode(MessageDigest.getInstance("SHA-256").digest(code(script).toByteArray()))}'",
    )
}
