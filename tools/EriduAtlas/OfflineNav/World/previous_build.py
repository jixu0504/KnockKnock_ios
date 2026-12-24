from pathlib import Path
import json
base=Path(__file__).resolve().parent
viewer=(base/'viewer').read_text()
D=json.loads((base/'Eridu-world.json').read_text())
R=json.loads((base/'Eridu-roadnet.json').read_text())
I=json.loads((base/'images.json').read_text())
# Canvas bounds are the dimensions of the supplied landscape overview.
viewer=viewer.replace('W/3560,H/2380','W/3761,H/1960').replace('X=1780;Y=1120','X=1880.5;Y=980').replace("ctx.fillStyle=color('#a6d5f3')","ctx.fillStyle=dark?'#2b3038':'#e7e4dc'")
viewer=viewer.replace('<div id="routeDebug">','<div hidden id="routeDebug">')
viewer=viewer.replace('敲敲地图 · 新艾利都与罗斯凯利法','新艾利都 · 世界地图复构预览').replace('公共交通 <small>4 条地铁 · 空中巴士</small>','公共交通 <small>地图确认后校准</small>')
for k,v in [('DATA',D),('ROADNET',R),('IMAGES',I)]:
 viewer=viewer.replace('/*'+k+'*/',json.dumps(v,ensure_ascii=False,separators=(',',':'),allow_nan=False))
(base/'WorldPreview.html').write_text(viewer)
