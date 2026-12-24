p=open('v4/viewer').read()
p=p.replace('街区地图</small>','街区地图　05</small>')
p=p.replace('<select id="area"', '''<div class="searchbox"><span>⌕</span><input id="query" placeholder="搜索地点、商店、地铁站" autocomplete="off" aria-label="搜索地点"><button id="clearSearch" aria-label="清空搜索">×</button></div><div id="results" hidden></div>
<select id="area"''')
p=p.replace('<label>原图叠加','''<label><input id="transit" type="checkbox" checked> 地铁线路（推演）</label>
<label><input id="extras" type="checkbox" checked> 创作补充地点</label>
<label>原图叠加''')
p=p.replace('<div id="floor"', '''<button id="theme" aria-label="切换暗色浅色">☾</button>
<div id="legend"><div>轨道交通 <small>线路及站位均为推演</small></div><section id="lineKeys"></section></div>
<article id="detail" hidden role="dialog" aria-modal="false" aria-label="地点详情">
<button id="closeDetail" aria-label="关闭详情">×</button><div id="dcat"></div><h2 id="dname"></h2><div id="dbadges"></div><p id="ddesc"></p><dl><dt>地址 · 模拟门牌</dt><dd id="daddr"></dd><dt>联络编号 · 虚构，不可拨打</dt><dd id="dphone"></dd><dt>开放时间</dt><dd id="dhours"></dd></dl><div id="dlines"></div><p id="dsource"></p><button id="focusPOI">定位此处</button>
</article>
<div id="floor"''')
p=p.replace('footer>非官方推演','footer>非官方城市地图 · 原作与创作分层')
p=p.replace('</style>',open('style5').read()+'</style>')
p=p.replace('function draw(){','''const hitTargets=[]
let dark=false,activePOI=null
try{dark=localStorage.getItem('eridu.theme')==='dark'}catch{}
const darkPalette={'#a6d5f3':'#172e3d','#91c8ea':'#284655','#f6f5f0':'#242b35','#f5f4ef':'#242b35','#e0e3e7':'#3b4553','#dfe4e9':'#3b4553','#c4ccd3':'#495565','#bbc3cc':'#495565','#c9e7cb':'#294d42','#cfe9d2':'#294d42','#d0e8ce':'#294d42','#f4e5c9':'#383332','#f6ecd9':'#383332','#efe1c9':'#49413b','#d6d8d9':'#56616e','#ffffff':'#424d5c','#ffcf79':'#b29561','#ffe8ba':'#c1ab7e','#eeeae3':'#30343c','#e5eddf':'#2d3c36','#dcebd9':'#31473b','#d1dce4':'#445567','#eadaca':'#4c4239','#fff9ec':'#514e44','#c6cfd7':'#4e5b6b','#bfc6ca':'#5a6370','#fffcf4':'#6b7481','#eeeae2':'#323b46','#e8dbbf':'#4b4a3e','#efe9df':'#42433e','#ccdbce':'#3a564e','#95aeaf':'#60817f','#adbac2':'#697789','#afbbc3':'#6b7b89','#9faaba':'#697787','#aab6c2':'#697787','#d9dfe4':'#5f6f80','#fff6d4':'#ccb67c'}
function color(c){return dark?(darkPalette[c]||c):c}
function setTheme(v){
 dark=v==='dark';document.documentElement.dataset.theme=dark?'dark':'light';$('theme').textContent=dark?'☀':'☾'
 $('theme').ariaLabel=dark?'切换浅色地图':'切换暗色地图'
 try{localStorage.setItem('eridu.theme',v)}catch{}
 draw()
}
$('theme').onclick=()=>setTheme(dark?'light':'dark')
function draw(){''')
p=p.replace("ctx.fillStyle='#a6d5f3'","ctx.fillStyle=color('#a6d5f3')").replace('ctx.strokeStyle=c;ctx.lineWidth=w','ctx.strokeStyle=color(c);ctx.lineWidth=w').replace("ctx.fillStyle=c;ctx.fill(p","ctx.fillStyle=color(c);ctx.fill(p")
p=p.replace("let taken=[]","""let taken=[];hitTargets.length=0
function pointAt(x,y){return [(x-l)*K,(y-t)*K]}
function blocked(x,y,w=40,h=40){
 if(document.body.classList.contains('clean'))return false
 for(let e of [document.querySelector('aside'),$('detail'),$('floor'),$('theme'),$('legend')]){
 if(e.hidden)continue;let b=e.getBoundingClientRect();if(x+w/2>b.left&&x-w/2<b.right&&y+h/2>b.top&&y-h/2<b.bottom)return true
 }return false
}
""")
p=p.replace("ctx.strokeStyle='#fffffff5'","ctx.strokeStyle=dark?'#242b35':'#fffffff5'").replace("ctx.fillStyle=area?'#334d65':col","ctx.fillStyle=area?(dark?'#c3d1dd':'#334d65'):dark?'#b6c6d4':col")
# remove old generic title POIs to avoid double drawing
p=p.replace("if(level>=m&&","if(k==='area'&&level>=m&&")
hook=" if($('collect').checked)for"
idx=p.index(hook)
p=p[:idx]+open('draw5').read()+p[idx:]
p=p.replace("onresize=resize;resize()",open('events5').read()+"\nonresize=resize;resize();setTheme(dark?'dark':'light')")
p=p.replace('cv.onpointerdown=e=>{','let pointerStart=null,pointerTravel=0\ncv.onpointerdown=e=>{pointerStart=[e.clientX,e.clientY];pointerTravel=0;')
p=p.replace("let a=points.get(e.pointerId);","let a=points.get(e.pointerId);pointerTravel+=Math.hypot(e.clientX-a.clientX,e.clientY-a.clientY);")
p=p.replace("cv.onpointerup=cv.onpointercancel=e=>points.delete(e.pointerId)","""cv.onpointerup=e=>{if(points.size===1&&pointerTravel<7)pickPOI(e.clientX,e.clientY);points.delete(e.pointerId)}
cv.onpointercancel=e=>points.delete(e.pointerId)""")
p=p.replace("selected=i;areas.value=i","selected=i;areas.value=i")
open('viewer','w').write(p)
