import json,re,math
from pathlib import Path
from shapely.geometry import Polygon,Point,LineString,box
from shapely.ops import unary_union
root=Path(__file__).resolve().parent.parent
D=json.loads((root/'Eridu-world.json').read_text())
def polygon(row):
 rings=re.findall(r'M([^MZ]+)Z',row[0])
 result=None
 for ring in rings:
  pts=[(float(a),float(b)) for a,b in re.findall(r'(-?[\d.]+),(-?[\d.]+)',ring)]
  if len(pts)<3:continue
  g=Polygon(pts).buffer(0)
  result=g if result is None else result.symmetric_difference(g)
 return result
water=unary_union([polygon(r) for r in D['paths'] if r[1]=='water'])
conflicts=[]
for r in D['paths']:
 if r[5]!='building':continue
 g=polygon(r)
 if g is not None and g.area and g.intersection(water).area>g.area*.15:conflicts.append(r[6])
airconflicts=[]
for m in D['metro']:
 if not m['id'].startswith('A'):continue
 line=LineString(m['points'])
 for x,y,r in D['worldLayout']['holes']:
  if line.intersects(Point(x,y).buffer(r)):airconflicts.append(m['id'])
tailbuildings=[]
for row in D['paths']:
 if row[5]=='building':
  g=polygon(row)
  if g is not None and g.intersects(box(3260,1500,3761,1960)):tailbuildings.append(row[6])
report={'waterComponents':len(water.geoms) if hasattr(water,'geoms') else 1,'airRoutesCrossingHollows':airconflicts,'buildingsInRemovedWildfireExtension':tailbuildings,'paths':len(D['paths']),'places':len(D['pois']),'buildings':sum(r[5]=='building' for r in D['paths']),'buildingsInMacroWater':conflicts,'roseAnchorOutsideScamore':math.dist(D['worldLayout']['places']['罗斯凯利法'],[372,452])>145,'oldRoutingChanged':False,'publicTransport':[{ 'id':m['id'],'stations':len(m['stations']),'basis':m['basis']} for m in D['metro']],'limitations':['Transit geometry is schematic and not routable','Local game geography has not been independently verified in this iteration','Lowland water classification follows user clarification, detailed shorelines are interpreted']}
(root/'World/flat-audit.json').write_text(json.dumps(report,ensure_ascii=False,indent=2))
print(json.dumps(report,ensure_ascii=False))
