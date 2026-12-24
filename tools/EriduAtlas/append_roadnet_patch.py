from pathlib import Path
p=Path('ui8.py').read_text()
append="""
from pathlib import Path as _Path
_v=_Path('viewer').read_text()
_v=_v.replace('const D=/*DATA*/, sources=/*IMAGES*/,','const D=/*DATA*/, ROADNET=/*ROADNET*/, sources=/*IMAGES*/,')
_v=_v.replace('let dark=false,activePOI=null,categoryFilter=\\\"全部\\\"','let dark=false,activePOI=null,categoryFilter=\\\"全部\\\",routeDebug=false')
_v=_v.replace('<p>地图上的设施会随缩放逐级显示</p>','<div id=\\\"routeDebug\\\"><p>路网检查</p><label class=\\\"switchRow\\\" for=\\\"routeSwitch\\\"><span><strong>显示路网</strong><small>节点、路段、楼层连接和地点入口</small></span><input id=\\\"routeSwitch\\\" type=\\\"checkbox\\\" role=\\\"switch\\\"></label><div class=\\\"routeLegend\\\"><span><i style=\\\"background:#f2ff00\\\"></i>步行</span><span><i style=\\\"background:#ff9f43\\\"></i>楼梯</span><span><i style=\\\"background:#5bc0eb\\\"></i>地铁</span><span><i style=\\\"background:#ff4d6d\\\"></i>入口</span></div></div><p>地图上的设施会随缩放逐级显示</p>',1)
_v=_v.replace('</style>','#routeDebug{margin-top:10px;border-top:1px solid var(--stroke);padding-top:10px}#routeDebug .switchRow{margin-top:7px}.routeLegend{display:flex;gap:6px;flex-wrap:wrap;margin-top:8px}.routeLegend span{font-size:10px;color:var(--secondary);display:flex;align-items:center;gap:4px}.routeLegend i{display:inline-block;width:14px;height:3px;border-radius:2px}</style>',1)
_v=_v.replace('if(activePOI){','if(routeDebug)drawRouteDebug(l,t,K)\\n if(activePOI){',1)
_debug=\"\"\"function drawRouteDebug(l,t,k){
 const palette={walk:'#f2ff00',stairs:'#ff9f43',metro:'#5bc0eb','station-access':'#5bc0eb',entrance:'#ff4d6d'}
 ctx.save();ctx.globalAlpha=dark?.88:.82;ctx.lineCap='round';ctx.lineJoin='round'
 for(const e of ROADNET.edges){const pts=e.geometry;if(!pts||pts.length<2)continue;ctx.beginPath();pts.forEach((p,i)=>{const u=(p[0]-l)*k,v=(p[1]-t)*k;i?ctx.lineTo(u,v):ctx.moveTo(u,v)});ctx.strokeStyle=palette[e.type]||'#c084fc';ctx.lineWidth=e.type==='metro'?4:2.2;ctx.setLineDash(e.uncertain?[5,4]:[]);ctx.stroke()}
 ctx.setLineDash([])
 for(const n of ROADNET.nodes){const u=(n.x-l)*k,v=(n.y-t)*k;if(u<-8||u>W+8||v<-8||v>H+8)continue;const c=n.type==='entrance'?'#ff4d6d':n.type==='station'?'#5bc0eb':n.type==='stairs'?'#ff9f43':'#f2ff00';ctx.beginPath();ctx.arc(u,v,n.type==='junction'?3.2:4.2,0,Math.PI*2);ctx.fillStyle=c;ctx.fill();ctx.strokeStyle=dark?'#0a0a0a':'#ffffff';ctx.lineWidth=1;ctx.stroke()}
 ctx.restore()}
\"\"\"
_v=_v.replace(\"$('metroSwitch').onchange=\",_debug+\"$('routeSwitch').onchange=()=>{routeDebug=$('routeSwitch').checked;draw()}\\n$('metroSwitch').onchange=\",1)
_v=_v.replace('body.minimal #layerPanel,body.clean #layerPanel{display:none!important}','body.minimal #layerPanel,body.clean #layerPanel{display:none!important}body.minimal #routeDebug{display:none}',1)
_Path('viewer').write_text(_v)
"""
# the generated text is valid Python and executes after the original ui8 writer
with open('ui8.py','a') as f:f.write(append)
