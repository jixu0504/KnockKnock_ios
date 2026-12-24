from pathlib import Path
p=Path('v7-final/viewer').read_text()
def rep(a,b):
 global p
 assert a in p,a[:140]
 p=p.replace(a,b,1)
def span(a,b,s):
 global p
 i=p.index(a);j=p.index(b,i);p=p[:i]+s+p[j:]
rep('<h1><i>↗</i> 敲敲地图 <small>城市导览</small></h1><div class="brand-meta"><span>KNOCKKNOCK / CITY GUIDE</span><span>///</span></div>','<header class="mapBrand"><span><i>↗</i> 敲敲地图</span><button id="overview" aria-label="查看全图" title="查看全图">⌂</button></header>')
a=p.index('<section><button id="home"')
p=p[:a]+'''<div id="categories" aria-label="查找周边">
<button class="selected" data-category="全部" aria-pressed="true">全部</button>
<button data-category="餐饮" aria-pressed="false">美食</button><button data-category="商店" aria-pressed="false">购物</button><button data-category="生活服务" aria-pressed="false">生活</button><button data-category="医疗" aria-pressed="false">医疗</button>
</div><div hidden aria-hidden="true">'''+p[a:]
rep('</p></details></aside>','</p></details></div></aside>')
rep('<button id="theme"', '''<button id="layers" aria-label="地图图层" aria-expanded="false" title="地图图层"><svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round"><path d="m3 8 9-5 9 5-9 5Z M3 12l9 5 9-5 M3 16l9 5 9-5"/></svg></button>
<div id="layerPanel" hidden role="dialog" aria-label="地图图层"><header>地图图层<button id="closeLayers" aria-label="关闭图层">×</button></header><p>公共交通</p><label class="switchRow" for="metroSwitch"><span><strong>地铁与空中巴士</strong><small>显示线路、车站与换乘点</small></span><input id="metroSwitch" type="checkbox" checked role="switch"></label><p>地图显示</p><div class="layerModes"><button id="modeLight">浅色</button><button id="modeDark">暗色</button></div><p>地图上的设施会随缩放逐级显示</p></div>
<button id="theme"''')
rep('<div>公共交通 <small>地铁 · 空中巴士</small></div>','<div id="transitKey" role="button" tabindex="0" aria-label="打开公共交通图层">公共交通 <small>4 条地铁 · 空中巴士</small></div>')
rep('</style>',"""
.mapBrand{display:flex;align-items:center;justify-content:space-between;font-size:15px;font-weight:600;margin-bottom:10px;line-height:1}
.mapBrand>span{display:flex;align-items:center;gap:8px}
.mapBrand i{font-style:normal;background:var(--electric);color:#0b0b0c;width:21px;height:25px;display:grid;place-items:center;clip-path:polygon(0 0,100% 0,100% 80%,75% 100%,0 100%)}
.mapBrand button{width:32px;height:32px;min-height:32px;padding:0;border-radius:50%;font-size:21px;background:var(--row);border:1px solid var(--stroke)}
aside{width:330px;padding:14px;border-radius:22px;max-height:calc(100dvh - 110px);border-width:1px}
.searchbox{background:var(--inset);border:1px solid var(--stroke2);border-radius:16px;margin-bottom:10px;min-height:46px}
#query{font-size:16px}#query::placeholder{font-size:13px}
#area{min-height:39px;border:0;background-color:var(--row);border-radius:12px;font-weight:500;font-size:12px;padding-left:12px}
#categories{display:flex;gap:6px;margin-top:11px;border-top:1px solid var(--stroke);padding-top:11px}
#categories button{flex:1;min-width:0;min-height:34px;font-size:12px;padding:5px 6px;border:1px solid transparent;background:var(--row);color:var(--secondary)}
#categories button.selected{background:var(--electric);color:#0b0b0c;font-weight:600}
#results{margin:0 -3px 8px;padding:0 3px;max-height:38dvh}
#results button{border-radius:13px;background:var(--inset);border-width:1px;margin:5px 0;padding:11px 12px}
#results small{line-height:1.65}
#layers{position:fixed;right:18px;top:130px;width:46px;height:46px;min-height:46px;display:grid;place-items:center;padding:0;background:var(--panel);border:1px solid var(--stroke2);z-index:5}
#layers[aria-expanded=true]{background:var(--electric);color:#0b0b0c}
#layerPanel{position:fixed;right:78px;top:130px;width:288px;max-height:calc(100dvh - 180px);overflow:auto;padding:17px;border-radius:22px;background:var(--panel);border:1px solid var(--stroke);z-index:7}
#layerPanel header{display:flex;align-items:center;justify-content:space-between;font-size:16px;font-weight:600}
#layerPanel header button{min-height:32px;width:32px;padding:0;border:0;font-size:22px}
#layerPanel p{font-size:11px;margin:16px 0 7px}
#layerPanel p:last-child{font-size:10px;border-top:1px solid var(--stroke);padding-top:12px;margin-bottom:0}
.switchRow{display:flex;align-items:center;justify-content:space-between;background:var(--row);padding:12px;border-radius:14px;gap:12px}
.switchRow strong{display:block;font-size:12px;font-weight:500}
.switchRow small{display:block;font-size:10px;margin-top:5px}
.switchRow input{appearance:none;width:37px;height:23px;flex-shrink:0;margin:0;background:var(--stroke2);border-radius:20px;cursor:pointer}
.switchRow input:before{content:"";display:block;width:17px;height:17px;background:var(--panel);border-radius:50%;margin:3px;transition:transform .15s}
.switchRow input:checked{background:var(--electric)}
.switchRow input:checked:before{transform:translateX(14px);background:#0b0b0c}
.layerModes{display:flex;background:var(--row);padding:4px;border:1px solid var(--stroke);border-radius:14px;gap:5px}
.layerModes button{flex:1;border:1px solid transparent;border-radius:10px;min-height:39px;font-size:12px}
:root[data-theme=light] #modeLight,:root[data-theme=dark] #modeDark{background:var(--panel);border-color:var(--stroke2);color:var(--text)}
#floor{top:187px}
#legend{left:18px;padding:9px 13px;border-width:1px;border-radius:14px;bottom:43px}
#legend>div{font-size:11px;gap:14px;cursor:pointer;min-height:22px}
#lineKeys{display:none}
#detail{border-width:1px;background:var(--panel);padding:22px}
#detail dl{border-width:1px}
#detail dd{font-weight:500}
#dcat{font-size:11px}
#focusPOI{min-height:48px}
footer{border-width:0;background:var(--panel);color:var(--secondary);font-size:9px;padding:3px 7px}
nav{border-width:1px}
#theme,#fold{border-width:1px}
@media(max-width:680px){
 aside{width:calc(100vw - 82px);max-width:330px;left:10px;padding:12px;border-radius:20px;max-height:calc(100dvh - 50px)}
 .mapBrand{margin-bottom:8px;font-size:14px}.mapBrand button{height:27px;min-height:27px;width:27px;font-size:19px}
 .searchbox{margin-bottom:8px;min-height:44px;border-radius:14px}
 #area{min-height:36px;font-size:11px}#categories{gap:4px;margin-top:9px;padding-top:9px}
 #categories button{font-size:11px;min-height:32px;padding:4px}
 #layers{right:10px;top:calc(max(10px,env(safe-area-inset-top)) + 104px);width:44px;height:44px;min-height:44px}
 #floor{top:calc(max(10px,env(safe-area-inset-top)) + 156px)}
 #layerPanel{right:10px;top:calc(max(10px,env(safe-area-inset-top)) + 156px);width:min(288px,calc(100vw - 20px));max-height:calc(100dvh - 200px)}
 #legend{left:10px;bottom:40px;max-width:calc(100vw - 86px);padding:7px 11px;border-radius:14px}
 #legend>div{font-size:10px;gap:9px}#legend small{font-size:9px}
 #detail{padding:18px;max-height:58dvh}
 #results{max-height:37dvh}
 body:has(#detail:not([hidden])) :is(#layers,#layerPanel){display:none}
 body:has(#layerPanel:not([hidden])) aside{visibility:hidden}
 body:has(#results:not([hidden])) #legend{display:none}
}
body.minimal #layerPanel,body.clean #layerPanel{display:none!important}
@media(max-height:560px){#layerPanel{top:18px;max-height:calc(100dvh - 36px)}}
</style>""")
rep('let dark=false,activePOI=null','let dark=false,activePOI=null,categoryFilter="全部"')
rep("for(let e of [document.querySelector('aside'),","for(let e of [$('layers'),$('layerPanel'),document.querySelector('aside'),")
rep("if(e.hidden||!e.offsetWidth)continue;","if(e.hidden||!e.offsetWidth||getComputedStyle(e).visibility==='hidden')continue;")
# Cull POIs before sorting and density checks.
rep("let candidates=D.pois.filter(p=>","let candidates=D.pois.filter(p=>p.x>=l-80/K&&p.x<=r+80/K&&p.y>=t-70/K&&p.y<=b+70/K&&(categoryFilter==='全部'||p.category===categoryFilter||p.id===activePOI?.id)&&!p.terrain&&")
rep("let threshold=p.basis==='invented'?.95:.68","let threshold=p.tier?(p.tier===1?1.45:p.tier===2?2.8:5.2):p.basis==='invented'?.95:.68")
rep("let sym=cat==='餐饮'", "let sym=cat==='餐饮'")
rep("if(activePOI){", """if($('texts').checked&&+$('opacity').value<.65)for(let p of D.pois.filter(p=>p.terrain)){
 let [u,v]=pointAt(p.x,p.y);if(z<1.6||u<-50||u>W+50||v<-30||v>H+30||blocked(u,v,90,22)||taken.some(([a,b,w,h])=>Math.abs(a-u)<w/2+50&&Math.abs(b-v)<h/2+14))continue
 ctx.font=(p.category==='峡谷'?'500 15px':'500 12px')+css;ctx.textAlign='center';ctx.strokeStyle=dark?'#383332':'#f6ecd9';ctx.lineWidth=3;ctx.strokeText(p.name,u,v);ctx.fillStyle=dark?'#c0a48b':'#997359';ctx.fillText(p.name,u,v);taken.push([u,v,90,26]);hitTargets.push({x:u,y:v,w:95,h:30,p})
}
 if(activePOI){""")
# Adaptive subtle facade anchors only at close range.
rep('  candidates.sort',"""  if(K>4.4){ctx.fillStyle=dark?'#798998':'#8d9daa';for(let p of candidates)if(p.front!==undefined){let [u,v]=pointAt(p.x,p.y);if(!blocked(u,v,4,4)){ctx.beginPath();ctx.arc(u,v,1.5,0,7);ctx.fill()}}}
  candidates.sort""")
rep("let width=ctx.measureText(name)","let width=ctx.measureText(name)")
rep("version:'7.0'","version:'8.0'")
rep("onresize=resize;", """function layersOpen(on){$('layerPanel').hidden=!on;$('layers').ariaExpanded=String(on);$('metroSwitch').checked=$('transit').checked;draw()}
$('layers').onclick=()=>layersOpen($('layerPanel').hidden)
$('closeLayers').onclick=()=>layersOpen(false)
$('transitKey').onclick=()=>layersOpen($('layerPanel').hidden)
$('transitKey').onkeydown=e=>{if(['Enter',' '].includes(e.key)){e.preventDefault();$('transitKey').click()}}
$('metroSwitch').onchange=()=>{$('transit').checked=$('metroSwitch').checked;$('legend').hidden=!$('transit').checked;draw()}
$('modeLight').onclick=()=>setTheme('light');$('modeDark').onclick=()=>setTheme('dark')
$('overview').onclick=()=>{$('home').click();layersOpen(false)}
for(let b of $('categories').children)b.onclick=()=>{categoryFilter=b.dataset.category;for(let c of $('categories').children){c.classList.toggle('selected',c===b);c.ariaPressed=String(c===b)}draw()}
document.addEventListener('keydown',e=>{if(e.key==='Escape')layersOpen(false)})
cv.addEventListener('pointerdown',()=>{if(!$('layerPanel').hidden)layersOpen(false)},{passive:true})
onresize=resize;""")
rep("draw()\n}\n$('theme').onclick", """if($('modeLight')){$('modeLight').ariaPressed=String(!dark);$('modeDark').ariaPressed=String(dark)}
 draw()
}
$('theme').onclick""")
# Hidden record tools remain available to test harness and API, never shown as user controls.
rep("function focusArea(i){selected=i;", "function focusArea(i){selected=i;")
rep("if(focus&&p.category==='地区'", "if(focus&&p.category==='地区'")
rep("let q=$('query').value", "let q=$('query').value")
rep("if(p.floor)F=p.floor;", "if(p.floor)F=p.floor;")
rep("const ai=D.names.indexOf(p.area)", "$('layerPanel').hidden=true;$('layers').ariaExpanded='false';const ai=D.names.indexOf(p.area)")
rep("const darkPalette={","const darkPalette={'#f2e5cd':'#3c3831','#efdbb3':'#514632','#edcdab':'#4b3c32','#f5dfbf':'#42382f','#ecd4b0':'#3e352d','#f6e6c8':'#39342d','#d4a98a':'#67503e','#d4ac85':'#66513c','#ebceaa':'#4a3b30','#eac199':'#594334','#c58e70':'#795640','#e5c59f':'#5b4935',")
rep(".switchRow input:checked:before{", ".switchRow input:checked:after{display:none}.switchRow input{display:block;place-items:initial;padding:0;border:0}.switchRow input:checked:before{")

rep('function showResults(){','let resultLimit=60;function showResults(extend=false){')
rep("let rows=D.pois.filter", "if(!extend)resultLimit=60;let rows=D.pois.filter")
rep("for(let p of rows){", "for(let p of rows.slice(0,resultLimit)){")
rep("$('query').oninput=showResults", "$('query').oninput=()=>showResults()")
rep("}\n$('query').oninput", """ if(rows.length>resultLimit){let more=document.createElement('button');more.textContent='显示更多 · 还有 '+(rows.length-resultLimit)+' 个结果';more.onclick=()=>{let sc=$('results').scrollTop;resultLimit+=60;showResults(true);$('results').scrollTop=sc};$('results').append(more)}
}
$('query').oninput""")
Path('viewer').write_text(p)
p=p.replace('</style>',"""#detail{display:flex;flex-direction:column;overflow:hidden}
#detail>*{flex-shrink:0}
#detail .detailBody{flex:1 1 auto;min-height:0;overflow:auto;overscroll-behavior:contain}
#focusPOI{flex-shrink:0}
@media(max-height:560px) and (min-width:681px){#detail{top:12px;max-height:calc(100dvh - 24px);padding:14px 16px}#detail:before{display:none}#dname{font-size:20px;margin:3px 0 9px}#detail #dcat{padding-right:28px}}
</style>""",1)
Path('viewer').write_text(p)

from pathlib import Path as _Path
_v=_Path('viewer').read_text()
_v=_v.replace('const D=/*DATA*/, sources=/*IMAGES*/,','const D=/*DATA*/, ROADNET=/*ROADNET*/, sources=/*IMAGES*/,')
_v=_v.replace('let dark=false,activePOI=null,categoryFilter=\"全部\"','let dark=false,activePOI=null,categoryFilter=\"全部\",routeDebug=false')
_v=_v.replace('<p>地图上的设施会随缩放逐级显示</p>','<div id=\"routeDebug\"><p>路网检查</p><label class=\"switchRow\" for=\"routeSwitch\"><span><strong>显示路网</strong><small>节点、路段、楼层连接和地点入口</small></span><input id=\"routeSwitch\" type=\"checkbox\" role=\"switch\"></label><div class=\"routeLegend\"><span><i style=\"background:#f2ff00\"></i>步行</span><span><i style=\"background:#ff9f43\"></i>楼梯</span><span><i style=\"background:#5bc0eb\"></i>地铁</span><span><i style=\"background:#ff4d6d\"></i>入口</span></div></div><p>地图上的设施会随缩放逐级显示</p>',1)
_v=_v.replace('</style>','#routeDebug{margin-top:10px;border-top:1px solid var(--stroke);padding-top:10px}#routeDebug .switchRow{margin-top:7px}.routeLegend{display:flex;gap:6px;flex-wrap:wrap;margin-top:8px}.routeLegend span{font-size:10px;color:var(--secondary);display:flex;align-items:center;gap:4px}.routeLegend i{display:inline-block;width:14px;height:3px;border-radius:2px}</style>',1)
_v=_v.replace('if(activePOI){','if(routeDebug)drawRouteDebug(l,t,K)\n if(activePOI){',1)
_debug="""function drawRouteDebug(l,t,k){
 const palette={walk:'#f2ff00',stairs:'#ff9f43',metro:'#5bc0eb','station-access':'#5bc0eb',entrance:'#ff4d6d'}
 ctx.save();ctx.globalAlpha=dark?.88:.82;ctx.lineCap='round';ctx.lineJoin='round'
 for(const e of ROADNET.edges){const pts=e.geometry;if(!pts||pts.length<2)continue;ctx.beginPath();pts.forEach((p,i)=>{const u=(p[0]-l)*k,v=(p[1]-t)*k;i?ctx.lineTo(u,v):ctx.moveTo(u,v)});ctx.strokeStyle=palette[e.type]||'#c084fc';ctx.lineWidth=e.type==='metro'?4:2.2;ctx.setLineDash(e.uncertain?[5,4]:[]);ctx.stroke()}
 ctx.setLineDash([])
 for(const n of ROADNET.nodes){const u=(n.x-l)*k,v=(n.y-t)*k;if(u<-8||u>W+8||v<-8||v>H+8)continue;const c=n.type==='entrance'?'#ff4d6d':n.type==='station'?'#5bc0eb':n.type==='stairs'?'#ff9f43':'#f2ff00';ctx.beginPath();ctx.arc(u,v,n.type==='junction'?3.2:4.2,0,Math.PI*2);ctx.fillStyle=c;ctx.fill();ctx.strokeStyle=dark?'#0a0a0a':'#ffffff';ctx.lineWidth=1;ctx.stroke()}
 ctx.restore()}
"""
_v=_v.replace("$('metroSwitch').onchange=",_debug+"$('routeSwitch').onchange=()=>{routeDebug=$('routeSwitch').checked;draw()}\n$('metroSwitch').onchange=",1)
_v=_v.replace('body.minimal #layerPanel,body.clean #layerPanel{display:none!important}','body.minimal #layerPanel,body.clean #layerPanel{display:none!important}body.minimal #routeDebug{display:none}',1)
_Path('viewer').write_text(_v)
