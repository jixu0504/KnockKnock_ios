from pathlib import Path
import json
def read(p):return Path(p).read_text()
from bridge import prepare
import sys
config=Path(sys.argv[1] if len(sys.argv)>1 else 'map-config.json').resolve()
out=Path(sys.argv[2] if len(sys.argv)>2 else 'KnockNav.html').resolve()
c=json.loads(read(config))
def data(key):return json.loads(read(config.parent/c[key]))
d=data('map')
r=prepare(d,data('network'),c)
s=read('viewer').replace('maximum-scale=1','maximum-scale=1,viewport-fit=cover').replace('敲敲地图 · 新艾利都与罗斯凯利法','敲敲导航 · 新艾利都')
s=s.replace('</style>',read('nav.css')+'</style>').replace('<script>',read('panel.html')+'<script>',1)
s=s.replace('if(routeDebug)drawRouteDebug(l,t,K)','if(routeDebug)drawRouteDebug(l,t,K);window.paintTrip?.()')
s=s.replace('function openPOI(', 'function oldOpenPOI(')
s=s.replace("if(e.key.toLowerCase()==='m'", "if(false&&e.key.toLowerCase()==='m'")
s=s.replace("of ROADNET.edges){const pts","of ROADNET.edges){if(e.floor===2 && F!==2)continue;const pts").replace("of ROADNET.nodes){const u","of ROADNET.nodes){if(n.floor===2 && F!==2)continue;const u")
s=s.replace("const palette={walk:","const palette={'station-interior':'#5bc0eb',walk:")
s=s.replace('</script>', '\n'+read('engine.js')+'\n'+read('nav.js')+'\n</script>')
s=s.replace('const D=','const MAP_CONFIG=/*CONFIG*/, D=')
s=s.replace('W/3560,H/2380','W/MAP_CONFIG.view[2],H/MAP_CONFIG.view[3]').replace('X=1780;Y=1120','X=MAP_CONFIG.view[0];Y=MAP_CONFIG.view[1]').replace('of [2,3]','of MAP_CONFIG.floorZones')
for k,v in [('CONFIG',c),('DATA',d),('ROADNET',r),('IMAGES',data('images'))]:
 s=s.replace('/*'+k+'*/',json.dumps(v,ensure_ascii=False,separators=(',',':'),allow_nan=False).replace('</','<\\/'))
out.parent.mkdir(parents=True,exist_ok=True)
out.with_name('routing.json').write_text(json.dumps(r,ensure_ascii=False,separators=(',',':')))
out.write_text(s)
