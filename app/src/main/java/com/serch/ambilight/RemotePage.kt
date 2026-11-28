package com.serch.ambilight

/**
 * Página del mando web. HTML/CSS/JS embebidos para no depender de assets ni
 * de conexión a Internet. Se sirve desde el propio TV Box.
 */
object RemotePage {

    val HTML: String = """
<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
<meta name="theme-color" content="#070B14">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="apple-mobile-web-app-title" content="SerchAmbilight">
<link rel="manifest" href="/manifest.webmanifest">
<link rel="icon" type="image/png" sizes="192x192" href="/icon-192.png">
<link rel="icon" type="image/png" sizes="512x512" href="/icon.png">
<link rel="apple-touch-icon" sizes="180x180" href="/apple-touch-icon.png">
<title>SerchAmbilight</title>
<style>
  *{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
  body{margin:0;font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;
       background:radial-gradient(1200px 600px at 50% -10%,#122036 0%,#070B14 55%);
       color:#E8EEF9;min-height:100vh;padding:16px;display:flex;justify-content:center}
  .app{width:100%;max-width:480px}
  header{display:flex;align-items:center;justify-content:space-between;margin:6px 2px 16px}
  .brand{font-weight:800;letter-spacing:2px;font-size:15px;color:#E8EEF9}
  .brand span{color:#38BDF8}
  .dot{width:9px;height:9px;border-radius:50%;background:#F87171;display:inline-block;margin-right:7px;
       box-shadow:0 0 10px currentColor;vertical-align:middle}
  .dot.on{background:#34D399}
  .pill{font-size:11px;color:#8FA3BF;border:1px solid #243247;background:#101827;
        padding:7px 11px;border-radius:999px}
  .card{background:linear-gradient(180deg,#111A2B,#0C1320);border:1px solid #1E2C42;
        border-radius:18px;padding:16px;margin-bottom:12px;box-shadow:0 18px 40px rgba(0,0,0,.35)}
  details.card{padding:0;overflow:hidden}
  details.card>summary{padding:16px;cursor:pointer;font-size:12px;font-weight:800;
        letter-spacing:.8px;text-transform:uppercase;color:#8FA3BF;list-style:none}
  details.card>summary::-webkit-details-marker{display:none}
  details.card>summary:after{content:"+";float:right;color:#38BDF8;font-size:16px;margin-top:-3px}
  details.card[open]>summary:after{content:"–"}
  .body{padding:0 16px 16px}
  .row{display:flex;align-items:center;justify-content:space-between;gap:10px}
  .label{font-size:12px;font-weight:700;letter-spacing:.6px;color:#8FA3BF;text-transform:uppercase}
  .value{font-size:12px;color:#38BDF8;font-weight:700}
  .power{width:100%;border:none;border-radius:16px;padding:18px;font-size:17px;font-weight:800;
         letter-spacing:1px;color:#04121A;background:linear-gradient(135deg,#38BDF8,#34D399);
         cursor:pointer;transition:.15s;box-shadow:0 10px 26px rgba(56,189,248,.25)}
  .power.off{background:linear-gradient(135deg,#243247,#1A2436);color:#8FA3BF;box-shadow:none}
  .power:active{transform:scale(.98)}
  input[type=range]{width:100%;height:30px;background:transparent;appearance:none;margin:4px 0 0}
  input[type=range]::-webkit-slider-runnable-track{height:8px;border-radius:8px;
        background:linear-gradient(90deg,#38BDF8,#8B5CF6)}
  input[type=range]::-webkit-slider-thumb{appearance:none;width:24px;height:24px;border-radius:50%;
        background:#E8EEF9;border:3px solid #38BDF8;margin-top:-8px;box-shadow:0 2px 10px rgba(0,0,0,.5)}
  input[type=range]::-moz-range-track{height:8px;border-radius:8px;background:#243247}
  input[type=range]::-moz-range-thumb{width:20px;height:20px;border-radius:50%;background:#E8EEF9;border:3px solid #38BDF8}
  .effects{display:grid;grid-template-columns:repeat(2,1fr);gap:8px;margin-top:10px}
  .fx{border:1px solid #243247;background:#0B1220;border-radius:13px;padding:11px 10px;
      color:#C7D5EA;font-size:13px;font-weight:700;text-align:left;cursor:pointer;transition:.15s}
  .fx small{display:block;font-size:10px;font-weight:500;color:#667C99;margin-top:3px}
  .fx.active{border-color:#38BDF8;background:linear-gradient(135deg,rgba(56,189,248,.16),rgba(139,92,246,.12));
             color:#fff;box-shadow:0 0 0 1px rgba(56,189,248,.35) inset}
  .fx:active{transform:scale(.98)}
  .chips{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}
  .chip{border:1px solid #243247;background:#0B1220;border-radius:11px;padding:9px 12px;
        color:#C7D5EA;font-size:12px;font-weight:700;cursor:pointer}
  .chip.acc{border-color:#38BDF8;color:#38BDF8}
  .chip.warn{border-color:#7f1d1d;color:#f87171}
  .colors{display:flex;gap:8px;margin-top:12px;flex-wrap:wrap}
  .sw{width:36px;height:36px;border-radius:12px;border:2px solid #243247;cursor:pointer}
  .sw.active{border-color:#fff;box-shadow:0 0 0 2px #38BDF8}
  .grid2{display:grid;grid-template-columns:1fr 1fr;gap:10px}
  .field{display:flex;flex-direction:column;gap:5px}
  .field span{font-size:11px;color:#667C99;font-weight:700;letter-spacing:.5px}
  input[type=number],input[type=text],select{width:100%;background:#0B1220;border:1px solid #243247;
        color:#E8EEF9;border-radius:10px;padding:9px 10px;font-size:13px;outline:none}
  input:focus,select:focus{border-color:#38BDF8}
  .check{display:flex;align-items:center;justify-content:space-between;padding:8px 0;
         font-size:12px;color:#C7D5EA;font-weight:600}
  .check input{width:18px;height:18px;accent-color:#38BDF8}
  .apply{width:100%;margin-top:12px;border:none;border-radius:12px;padding:12px;
         font-size:13px;font-weight:800;letter-spacing:.6px;background:#38BDF8;color:#04121A;cursor:pointer}
  .status{margin-top:12px;font-size:11px;color:#667C99;text-align:center;line-height:1.6}
  .status b{color:#8FA3BF}
  .hint{font-size:11px;color:#667C99;margin:10px 2px 0;line-height:1.5}
</style>
</head>
<body>
<div class="app">
  <header>
    <div class="brand">SERCH<span>AMBILIGHT</span></div>
    <div class="pill"><span id="dot" class="dot"></span><span id="ip">conectando</span></div>
  </header>

  <div class="card">
    <div class="row" style="margin-bottom:12px">
      <div>
        <div class="label">Estado</div>
        <div id="mode" style="font-size:18px;font-weight:800;margin-top:4px">—</div>
      </div>
      <div style="text-align:right">
        <div class="label">FPS</div>
        <div id="fps" class="value" style="font-size:20px">0</div>
      </div>
    </div>
    <button id="power" class="power" onclick="togglePower()">ENCENDIDO</button>
  </div>

  <div class="card">
    <div class="row"><div class="label">Brillo</div><div id="brightVal" class="value">80%</div></div>
    <input id="bright" type="range" min="0" max="100" value="80" oninput="onBright(this.value)">
    <div class="row" style="margin-top:12px"><div class="label">Velocidad</div><div id="speedVal" class="value">50</div></div>
    <input id="speed" type="range" min="1" max="100" value="50" oninput="onSpeed(this.value)">
  </div>

  <div class="card">
    <div class="label">Perfiles</div>
    <div id="presets" class="chips"></div>
    <div class="label" style="margin-top:16px">Efectos</div>
    <div id="effects" class="effects"></div>
  </div>

  <div class="card">
    <div class="label">Color</div>
    <div id="colors" class="colors"></div>
    <div class="hint">El color se usa en Color fijo, Respiración, Flash y Audio.</div>
  </div>

  <details class="card" id="ledCard">
    <summary>Instalación de LEDs</summary>
    <div class="body">
      <div class="grid2">
        <label class="field"><span>ARRIBA</span><input id="ledTop" type="number" min="0" max="600" step="1"></label>
        <label class="field"><span>DERECHA</span><input id="ledRight" type="number" min="0" max="600" step="1"></label>
        <label class="field"><span>ABAJO</span><input id="ledBottom" type="number" min="0" max="600" step="1"></label>
        <label class="field"><span>IZQUIERDA</span><input id="ledLeft" type="number" min="0" max="600" step="1"></label>
      </div>
      <div class="grid2" style="margin-top:10px">
        <label class="field"><span>ESQUINA INICIAL</span>
          <select id="corner">
            <option value="0">Sup. izquierda</option>
            <option value="1">Sup. derecha</option>
            <option value="2">Inf. derecha</option>
            <option value="3">Inf. izquierda</option>
          </select>
        </label>
        <label class="field"><span>CORRECCIÓN DE COLOR</span>
          <select id="order">
            <option>RGB</option><option>RBG</option><option>GRB</option>
            <option>GBR</option><option>BRG</option><option>BGR</option>
          </select>
        </label>
      </div>
      <div class="hint">Mantén RGB para una tira WS2812B estándar. Si el rojo y el
        verde salen intercambiados, prueba GRB.</div>
      <label class="check" style="margin-top:8px">Sentido horario
        <input id="clockwise" type="checkbox"></label>
      <div class="row" style="margin-top:8px"><div class="label">Banda de muestreo</div>
        <div id="bandVal" class="value">5.5%</div></div>
      <input id="band" type="range" min="15" max="140" step="5" oninput="onBand(this.value)">
      <button class="apply" onclick="applyLeds()">APLICAR INSTALACIÓN</button>
    </div>
  </details>

  <details class="card" id="imgCard">
    <summary>Imagen y rendimiento</summary>
    <div class="body">
      <div class="row"><div class="label">Gamma</div><div id="gammaVal" class="value">2.20</div></div>
      <input id="gamma" type="range" min="100" max="320" step="5" oninput="onGamma(this.value)">
      <div class="row" style="margin-top:10px"><div class="label">Saturación</div><div id="satVal" class="value">100%</div></div>
      <input id="sat" type="range" min="0" max="160" step="5" oninput="onSat(this.value)">
      <div class="row" style="margin-top:10px"><div class="label">Suavizado</div><div id="smoothVal" class="value">35%</div></div>
      <input id="smooth" type="range" min="0" max="95" step="5" oninput="onSmooth(this.value)">
      <div class="grid2" style="margin-top:12px">
        <label class="field"><span>FPS</span><input id="fpsIn" type="number" min="15" max="60"></label>
        <label class="field"><span>CALIDAD</span>
          <select id="quality"><option value="0">Bajo</option><option value="1">Medio</option><option value="2">Alto</option></select>
        </label>
      </div>
      <div class="grid2" style="margin-top:10px">
        <label class="field"><span>GANANCIA R</span><input id="gainR" type="number" min="50" max="150"></label>
        <label class="field"><span>GANANCIA G</span><input id="gainG" type="number" min="50" max="150"></label>
        <label class="field"><span>GANANCIA B</span><input id="gainB" type="number" min="50" max="150"></label>
        <label class="field"><span>RETARDO MS</span><input id="latency" type="number" min="0" max="250"></label>
      </div>
      <label class="field" style="margin-top:10px"><span>FUENTE DE CAPTURA</span>
        <select id="source">
          <option value="0">Proyección (fluido)</option>
          <option value="1">Accesibilidad (~3 FPS, lee vídeo hardware)</option>
        </select>
      </label>
      <label class="check" style="margin-top:8px">Detectar barras negras
        <input id="bars" type="checkbox"></label>
      <label class="check">Refuerzo en escenas oscuras
        <input id="autoBright" type="checkbox"></label>
      <label class="check">Modo compatible (superposiciones)
        <input id="compat" type="checkbox"></label>
      <label class="check">Superposición de captura (apps/reproductores)
        <input id="overlay" type="checkbox"></label>
      <div class="hint">El contenido protegido con DRM se verá en negro: Android no
        permite capturarlo sin privilegios de sistema.</div>
      <button class="apply" onclick="applyImage()">APLICAR IMAGEN</button>
    </div>
  </details>

  <details class="card">
    <summary>Pruebas y sistema</summary>
    <div class="body">
      <div class="chips">
        <button class="chip acc" onclick="test('INSTALL')">Instalación</button>
        <button class="chip" onclick="test('RED')">Rojo</button>
        <button class="chip" onclick="test('GREEN')">Verde</button>
        <button class="chip" onclick="test('BLUE')">Azul</button>
        <button class="chip" onclick="test('WHITE')">Blanco</button>
      </div>
      <div class="row" style="margin-top:12px">
        <input id="singleIdx" type="number" min="0" max="1499" placeholder="LED" style="max-width:110px">
        <button class="chip" onclick="single()">Probar LED</button>
      </div>
      <div class="chips" style="margin-top:14px">
        <button class="chip" onclick="send('discover','')">Buscar ESP32</button>
        <button class="chip" onclick="send('sync','')">Recargar</button>
        <button class="chip" onclick="send('capture','')">Activar captura</button>
        <button class="chip warn" onclick="send('stop','')">Detener servicio</button>
      </div>
      <div class="hint">El retardo compensa el tiempo que tarda la tira en mostrar el color. Empieza en 0 y sube de 10 en 10 ms.</div>
    </div>
  </details>

  <div class="status">
    LEDs <b id="leds">0</b> · Modo TV <b id="dmode">—</b> · Captura <b id="cap">—</b><br>
    <span id="error"></span>
  </div>
  <p class="hint">Mando local: no sale de tu red Wi-Fi. La app procesa la imagen en el TV Box.</p>
</div>

<script>
var NAMES={SCREEN:['Pantalla','Sincroniza la TV'],STATIC_COLOR:['Color fijo','Un solo tono'],
RAINBOW:['Arcoíris','Onda de color'],FIRE:['Fuego','Llamas vivas'],OCEAN:['Océano','Olas azules'],
AURORA:['Aurora','Cielo polar'],BREATHING:['Respiración','Pulso suave'],
GRADIENT:['Gradiente','Degradado'],AUDIO_REACTIVE:['Audio','Micrófono'],FLASH:['Flash','Estrobo']};
var PRESETS={CINE:['Cine','Barras + suave'],DEPORTES:['Deportes','Alta respuesta'],
MUSICA:['Música','Efecto audio'],NOCHE:['Noche','Brillo bajo']};
var COLORS=['#FFFFFF','#FF4D4D','#FFB020','#FFE066','#3DDC84','#38BDF8','#8B5CF6','#FF5FD2'];
var state={effect:'SCREEN',color:'#FFFFFF',effects:[],presets:[],config:{}};
var built=false;

/* --- Sincronización sin "rebotes" -----------------------------------------
   El mando refresca el estado cada 1.2 s. En el móvil un deslizador táctil no
   siempre queda como document.activeElement, así que el refresco le devolvía
   el valor viejo mientras lo movías. Ahora cada control recuerda cuándo lo
   tocaste y su valor pendiente: mientras esté "ocupado" el servidor no lo
   pisa. Los deslizadores de brillo/velocidad además envían en vivo (limitado)
   para que el TV Box y el mando vayan siempre con el mismo valor. */
var editUntil={};   // id -> instante hasta el que no se sobrescribe
var dirty={};       // cambios locales pendientes de "APLICAR"
var holdAll=0;      // mientras se arrastra, no se pisa ningún control
function lock(id,ms){editUntil[id]=Date.now()+(ms||2500);}
function isBusy(id){
  var el=document.getElementById(id);
  if(el&&el===document.activeElement)return true;
  if(dirty[id])return true;
  return Date.now()<holdAll||Date.now()<(editUntil[id]||0);
}
function setVal(id,v){if(isBusy(id))return;var e=document.getElementById(id);if(e)e.value=v;}
function setChk(id,v){if(isBusy(id))return;var e=document.getElementById(id);if(e)e.checked=!!v;}
function setRange(id,v,fn){if(isBusy(id))return;var e=document.getElementById(id);if(!e)return;e.value=v;fn(v);}

var pend={},pendT={};
function live(cmd,v){
  pend[cmd]=v;
  if(pendT[cmd])return;
  pendT[cmd]=setTimeout(function(){
    pendT[cmd]=null;
    var x=pend[cmd];delete pend[cmd];
    if(x!==undefined)send(cmd,x,true);
  },180);
}
function bind(id,cmd){
  var el=document.getElementById(id);
  if(!el)return;
  function down(){holdAll=Date.now()+1500;}
  function up(){holdAll=Date.now()+250;lock(id,2000);}
  ['pointerdown','touchstart','mousedown'].forEach(function(ev){
    el.addEventListener(ev,down,{passive:true});});
  ['pointerup','pointercancel','touchend','touchcancel','mouseup','blur'].forEach(function(ev){
    el.addEventListener(ev,up,{passive:true});});
  ['input','change','focus','keydown'].forEach(function(ev){
    el.addEventListener(ev,function(){
      lock(id,2500);
      if(cmd)live(cmd,el.value);else dirty[id]=true;
    });
  });
}
var CFG_IDS=['ledTop','ledRight','ledBottom','ledLeft','corner','order','clockwise',
  'band','gamma','sat','smooth','fpsIn','quality','gainR','gainG','gainB','latency',
  'bars','autoBright','compat','overlay','source'];
function bindAll(){
  bind('bright','brightness');
  bind('speed','speed');
  CFG_IDS.forEach(function(id){bind(id,null);});
}
function release(ids){
  ids.forEach(function(id){delete dirty[id];lock(id,2500);});
}

function send(a,v,quiet){fetch('/api/cmd?a='+encodeURIComponent(a)+'&v='+encodeURIComponent(v||''),{cache:'no-store'})
  .then(function(){if(!quiet)setTimeout(refresh,120)}).catch(function(){});}
function togglePower(){send('power',state.power?'off':'on');}
function onBright(v){document.getElementById('brightVal').textContent=v+'%';}
function onSpeed(v){document.getElementById('speedVal').textContent=v;}
function onBand(v){document.getElementById('bandVal').textContent=(v/10).toFixed(1)+'%';}
function onGamma(v){document.getElementById('gammaVal').textContent=(v/100).toFixed(2);}
function onSat(v){document.getElementById('satVal').textContent=v+'%';}
function onSmooth(v){document.getElementById('smoothVal').textContent=v+'%';}

function build(s){
  if(built)return; built=true;
  var pbox=document.getElementById('presets');
  (s.presets||[]).forEach(function(p){
    var n=PRESETS[p]||[p,''];
    var b=document.createElement('button');
    b.className='chip'; b.textContent=n[0]; b.title=n[1];
    b.onclick=function(){send('preset',p)};
    pbox.appendChild(b);
  });
  var box=document.getElementById('effects');
  s.effects.forEach(function(e){
    var n=NAMES[e]||[e,''];
    var b=document.createElement('button');
    b.className='fx'; b.id='fx_'+e;
    b.innerHTML='<span></span><small></small>';
    b.firstChild.textContent=n[0]; b.lastChild.textContent=n[1];
    b.onclick=function(){send('mode',e)};
    box.appendChild(b);
  });
  var cbox=document.getElementById('colors');
  COLORS.forEach(function(c){
    var d=document.createElement('div');
    d.className='sw'; d.style.background=c; d.dataset.c=c;
    d.onclick=function(){send('color',c)};
    cbox.appendChild(d);
  });
}

function fillConfig(c){
  if(!c)return;
  setVal('ledTop',c.top);
  setVal('ledRight',c.right);
  setVal('ledBottom',c.bottom);
  setVal('ledLeft',c.left);
  setVal('corner',String(c.corner));
  setVal('order',c.order);
  setChk('clockwise',c.clockwise);
  setRange('band',Math.round(c.band*1000),onBand);
  setRange('gamma',Math.round(c.gamma*100),onGamma);
  setRange('sat',Math.round(c.sat*100),onSat);
  setRange('smooth',Math.round(c.smooth*100),onSmooth);
  setVal('fpsIn',c.fps);
  setVal('quality',String(c.quality));
  setVal('gainR',c.gainR);
  setVal('gainG',c.gainG);
  setVal('gainB',c.gainB);
  setVal('latency',c.latency);
  setVal('source',String(c.source||0));
  setChk('bars',c.bars);
  setChk('autoBright',c.autoBright);
  setChk('compat',c.compat);
  setChk('overlay',c.overlay);
}

function applyLeds(){
  var v='top='+document.getElementById('ledTop').value+
        ';right='+document.getElementById('ledRight').value+
        ';bottom='+document.getElementById('ledBottom').value+
        ';left='+document.getElementById('ledLeft').value+
        ';corner='+document.getElementById('corner').value+
        ';clockwise='+(document.getElementById('clockwise').checked?'1':'0')+
        ';order='+document.getElementById('order').value+
        ';band='+(Number(document.getElementById('band').value)/1000);
  release(['ledTop','ledRight','ledBottom','ledLeft','corner','clockwise','order','band']);
  send('leds',v);
}

function applyImage(){
  var v='gamma='+(Number(document.getElementById('gamma').value)/100)+
        ';sat='+(Number(document.getElementById('sat').value)/100)+
        ';smooth='+(Number(document.getElementById('smooth').value)/100)+
        ';fps='+document.getElementById('fpsIn').value+
        ';quality='+document.getElementById('quality').value+
        ';gainR='+document.getElementById('gainR').value+
        ';gainG='+document.getElementById('gainG').value+
        ';gainB='+document.getElementById('gainB').value+
        ';latency='+document.getElementById('latency').value+
        ';bars='+(document.getElementById('bars').checked?'1':'0')+
        ';autobright='+(document.getElementById('autoBright').checked?'1':'0')+
        ';compat='+(document.getElementById('compat').checked?'1':'0')+
        ';source='+document.getElementById('source').value+
        ';overlay='+(document.getElementById('overlay').checked?'1':'0');
  release(['gamma','sat','smooth','fpsIn','quality','gainR','gainG','gainB','latency',
    'bars','autoBright','compat','overlay','source']);
  send('settings',v);
}

function test(t){send('test',t);}
function single(){
  var i=document.getElementById('singleIdx').value||'0';
  send('single',i);
}

function refresh(){
  fetch('/api/state',{cache:'no-store'}).then(function(r){return r.json()}).then(function(s){
    state=s; build(s);
    var dot=document.getElementById('dot');
    dot.className='dot'+(s.running?' on':'');
    document.getElementById('ip').textContent=s.ip||'sin IP';
    document.getElementById('mode').textContent=(NAMES[s.effect]||[s.effect])[0];
    document.getElementById('fps').textContent=s.fps||0;
    document.getElementById('leds').textContent=s.deviceLeds||0;
    document.getElementById('dmode').textContent=s.mode||'—';
    document.getElementById('cap').textContent=s.capturing?'activa':(s.paused?'en pausa':'parada');
    document.getElementById('error').textContent=s.error||'';
    var p=document.getElementById('power');
    var needCapture=s.running&&!s.capturing&&s.effect==='SCREEN';
    p.textContent=needCapture?'INICIAR SINCRONIZACIÓN':(s.power?'ENCENDIDO':'APAGADO');
    p.className='power'+((s.power||needCapture)?'':' off');
    if(!isBusy('bright')){document.getElementById('bright').value=s.brightness;onBright(s.brightness);}
    if(!isBusy('speed')){document.getElementById('speed').value=s.speed;onSpeed(s.speed);}
    document.querySelectorAll('.fx').forEach(function(x){
      x.classList.toggle('active',x.id==='fx_'+s.effect);
    });
    document.querySelectorAll('.sw').forEach(function(x){
      x.classList.toggle('active',(x.dataset.c||'').toUpperCase()===String(s.color).toUpperCase());
    });
    fillConfig(s.config||{});
  }).catch(function(){});
}
bindAll();
refresh(); setInterval(refresh,1200);
</script>
</body>
</html>
    """.trimIndent()
}
