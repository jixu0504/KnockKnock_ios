from pathlib import Path
import base64,json
d=Path(__file__).resolve().parent
s=(d/'viewer').read_text().replace('W/3560,H/2380','W/3761,H/1960').replace('X=1780;Y=1120','X=1880.5;Y=980').replace("color('#a6d5f3')","color('sea')").replace('85*B','450*B').replace('Math.max(25,','Math.max(90,')
s=s.replace('</style>','''#legend{display:none!important}
#compare{position:fixed;bottom:max(14px,env(safe-area-inset-bottom));left:50%;transform:translateX(-50%);background:#101113ee;color:white;border-radius:32px;display:flex;align-items:center;gap:12px;padding:11px 18px;font-size:13px;white-space:nowrap}#compare input{accent-color:#f2ff00;width:min(32vw,170px)}.clean #compare,.minimal #compare{display:none}
</style>''').replace('<canvas','<label id="compare">原图对照<input type="range" id="blend" value="0"></label><canvas',1)
s=s.replace('id="transit" type="checkbox" checked','id="transit" type="checkbox"').replace('function color(c){',"""const refWorld=new Image()
refWorld.onload=()=>draw()
refWorld.src='data:image/png;base64,"""+base64.b64encode((d/'World/reference.png').read_bytes()).decode()+"""'
$('blend').oninput=draw
const tones={townroof:['#c5b6a0','#796e5c'],townroofedge:['#a29178','#a29178'],wood:['#c6dbca','#214c43'],wetland:['#c2dcd2','#235750'],yard:['#d6dce0','#405063'],grove:['#abcdb6','#2c5b4b'],verge:['#d7e3d9','#344e49'],wash:['#cbb28e','#716049'],cliff:['#b49a78','#8d775b'],deckedge:['#94acc3','#7d99bb'],beach:['#f2e2ba','#6d604a'],ground:['#e6ebed','#37475a'],desert:['#e5d4b9','#51483d'],water:['#9fc9ec','#203c7b'],shore:['#85adbf','#41678d'],park:['#bfdccb','#075f55'],quay:['#d2dbe2','#607b98'],sea:['#9fc9ec','#203c7b'],haze:['#c9bedf','#38314f'],rim:['#8366b5','#b498fc'],hatch:['#b6a7d0','#514669']}
;[18,29,43,58,74,91,110,132,155].forEach((v,i)=>{
tones['r'+v]=['#dce1e4 #e3e7e9 #e9ecee #d9e2df #cdded5 #bed5ca #b0cebf #a1c4b2 #91bba5'.split(' ')[i],'#344457 #38495c #3b4d60 #294b50 #20534f #165b52 #106354 #096b58 #08735c'.split(' ')[i]]
tones['d'+v]=['#f1e3cd #eed6b7 #e9cca6 #e4c19a #dcb48c #d5a67f #cf9a71 #c18d63 #b58058'.split(' ')[i],'#3a3434 #463b37 #574639 #655041 #715945 #866049 #956d4e #aa7955 #bb8862'.split(' ')[i]]
})
// Semantic colors are shared by all local districts. The darker lowland background is water, as confirmed by the user.
Object.assign(tones,{
 '#a6d5f3':['#9fc9ec','#203c7b'], '#91c8ea':['#82b4df','#294a8b'],
 '#f6f5f0':['#e9edf0','#37475a'], '#f5f4ef':['#e9edf0','#37475a'],
 '#eeeae3':['#e3e8ed','#37475a'], '#eeeae2':['#e3e8ed','#37475a'],
 '#dfe4e9':['#c8d4df','#465f7e'], '#e0e3e7':['#c5d1dd','#496380'],
 '#c4ccd3':['#b7c5d2','#52647b'], '#bbc3cc':['#b2bfcd','#4b5d73'],
 '#ffffff':['#ffffff','#8196ad'], '#d6d8d9':['#d4dce3','#6d8299'],
 '#adbac2':['#a4b4c2','#60768e'], '#d9dfe4':['#d4dfe7','#536d89'],
 '#c9e7cb':['#b6dbc5','#075f55'], '#cfe9d2':['#bfdfcd','#075f55'],
 '#d0e8ce':['#b6dbc5','#086759'], '#dcebd9':['#c8e3d3','#0b6357'],
 '#e5eddf':['#cde5d7','#185e54'], '#ccdbce':['#bfd8cb','#185e54'],
 '#a7c7a6':['#93bda6','#08705a'], '#ffcf79':['#ffe3aa','#b7a77e']
})
function color(c){if(tones[c])return tones[c][+dark];""")
s=s.replace('if(routeDebug)drawRouteDebug(l,t,K)',"""if(routeDebug)drawRouteDebug(l,t,K);if($('texts').checked&&z<9){
const m=D.worldLayout
for(const [n,[x,y]] of Object.entries(m.places)){
 if(n==='罗斯凯利法'||(m.inferred.includes(n)&&z<2))continue
 let [u,v]=pointAt(x,y);if(blocked(u,v,75,25))continue
 ctx.beginPath();ctx.arc(u,v,4,0,7);ctx.strokeStyle='white';ctx.lineWidth=2;ctx.stroke();ctx.fillStyle='#236799';ctx.fill()
 title(x,y+16/K,n,'district')
}
for(const [n,[x,y]] of Object.entries(m.major))if(!blocked(...pointAt(x,y),90,25))title(x,y,n,'area')
}
if(+$('blend').value&&refWorld.naturalWidth){ctx.save();ctx.globalAlpha=+$('blend').value/100;ctx.drawImage(refWorld,-l*K,-t*K,3761*K,1960*K);ctx.restore()}""")
s=s.replace('dark=false,activePOI', 'dark=false,activePOI')
s=s.replace('onresize=resize;','onresize=resize;').replace("resize();setTheme(dark?", "resize();setTheme(dark?").replace('K<threshold','K<threshold*3').replace('Math.max(B*6,2.6)','Math.max(B*18,9)')
s=s.replace("try{dark=localStorage.getItem('eridu.theme')==='dark'}catch{}","dark=false")
s=s.replace('.minimal #compare{display:none}','.clean #compare{display:none}').replace('<label id="compare">','<label style="z-index:100" id="compare">')
s=s.replace("dark&&k==='surface'?'#526678':color(c)","k==='surface'?(dark?'#607b98':'#d7e0e8'):color(c)")
s=s.replace('[[2430,390,2670,390],[2960,702,2960,1012]]','[]')
s=s.replace('公共交通','公共交通示意')
s=s.replace("ctx.lineJoin=ctx.lineCap='round'\n   ctx.strokeStyle","ctx.lineJoin=ctx.lineCap='round';ctx.setLineDash((m.id.startsWith('F')||m.id.startsWith('A')||m.id.startsWith('W'))?[5,5]:m.id.startsWith('B')?[7,3]:[])\n   ctx.strokeStyle")
s=s.replace('地铁与空中巴士','轨道、公交、飞行巴士与水路').replace('显示线路、车站与换乘点','显示创作交通示意与站点')
s=s.replace('id="metroSwitch" type="checkbox" checked','id="metroSwitch" type="checkbox"')
s=s.replace("walk:'#f2ff00'","walk:dark?'#f2ff00':'#168657'").replace('节点、路段、楼层连接和地点入口','步道、入口、轨道和站内通道').replace('background:#f2ff00"></i>步行','background:#168657"></i>步行')
template=s
for k,v in [('DATA','Eridu-world.json'),('IMAGES','images.json'),('ROADNET','Eridu-world-roadnet.json')]:s=s.replace('/*'+k+'*/',(d/v).read_text() if v else '{}')
(d/'WorldPreview.html').write_text(s)
def read(n):return (d/n).read_text()
s=template.replace('maximum-scale=1','maximum-scale=1,viewport-fit=cover').replace('<label style="z-index:100" id="compare">','<label style="display:none" id="compare">')
s=s.replace('</style>',read('nav.css')+'</style>').replace('<script>',read('panel.html')+'<script>',1)
s=s.replace('if(routeDebug)drawRouteDebug(l,t,K);','if(routeDebug)drawRouteDebug(l,t,K);window.paintTrip?.();').replace('function openPOI(', 'function oldOpenPOI(')
s=s.replace('const D=',"""const MAP_CONFIG={homeId:'poi-007',name:'新艾利都',favorites:['poi-007','poi-001']}, D=""")
s=s.replace('</script>', '\n'+read('engine.js')+'\n'+read('nav.js').replace('center(anchor(start),3.6)','center(anchor(start),6)')+'\n</script>')
for k,v in [('DATA','Eridu-world.json'),('IMAGES','images.json'),('ROADNET','Eridu-world-roadnet.json')]:
 s=s.replace('/*'+k+'*/',read(v).replace('</','<\\/'))
(d/'WorldNav.html').write_text(s)
(d/'Navigator.html').write_text(s)

# Keep the WKWebView delivery synchronized with the standalone page.
(d.parent/'Integration').mkdir(exist_ok=True)
(d.parent/'Integration/Navigator.html').write_text(s)
