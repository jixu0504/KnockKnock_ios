from collections import Counter,defaultdict
from shapely import get_parts
from shapely.prepared import prep
import re
old=json.load(open('backup82/Eridu-vector.json'))
names,zones,pois,metro,neighborhoods,streetLabels=[old[k] for k in ('names','zones','pois','metro','neighborhoods','streetLabels')]
streetLabels.extend([(1637,119,'青石街',-88),(1659,151,'辉瓷街',-9),(2153,217,'西埠街',0),(2264,193,'听潮路',-13)])
# Organize the campus, civic square and central gardens independently of the street plots.
for x0,y0,r0 in [(3030,315,37),(3190,315,17)]:
 add(Point(x0,y0).buffer(r0),park)
 for r1 in [r0*.45,r0*.78]:trail(Point(x0,y0).buffer(r1).boundary,2,1)
 for a in range(0,360,45):
  trail(rotate(LineString([(x0,y0),(x0+r0,y0)]),a,origin=(x0,y0)),2.3,1)
 add(Point(x0,y0).buffer(r0*.3),water)
 add(Point(x0,y0).buffer(3),'#c4ccd3')
for x0,y0 in [(2820,315),(3190,120),(3030,475),(3340,315),(2960,620)]:
 for j in [-1,1]:
  for k in range(6):
   add(box(x0+j*12-1,y0-6+2*k,x0+j*12+1,y0-5+2*k),'#d9dfe4',0,3)
# A small roadside service court in the outer canyon.
trail(LineString([(145,685),(168,754),(212,823),(214,881),(262,941),(360,925)]),6,0)
for x0,y0 in [(176,785),(225,806),(188,849),(238,861),(215,912)]:
 building(rotate(box(x0-10,y0-6,x0+10,y0+6),-12))
trail(isle.buffer(-7).boundary,2.7,1,'#fffcf4')
# Exact proximity to streets and unobstructed frontage.
roads8=[l for w,l in ar+new]+walks
roads8=[l for l in roads8 if not l.is_empty]
rt=STRtree(roads8)
facades=[g for g in facades if g.is_valid and g.area>48 and land.covers(g.representative_point()) and g.distance(Point(3030,315))>39]
tree=STRtree(facades)
access=[]
for idx,g in enumerate(facades):
 a=list(g.simplify(.55).exterior.coords)
 for u,v in zip(a,a[1:]):
  length=math.dist(u,v)
  if length<6:continue
  count=min(5,max(1,int(length/10)))
  for j in range(count):
   t=(j+.5)/count;pt=Point(u[0]*(1-t)+v[0]*t,u[1]*(1-t)+v[1]*t)
   road=roads8[rt.nearest(pt)]
   dist=pt.distance(road)
   if dist<.5 or dist>23:continue
   target=nearest_points(pt,road)[1]
   vec=(target.x-pt.x,target.y-pt.y)
   if abs((v[0]-u[0])*vec[0]+(v[1]-u[1])*vec[1])>.78*length*dist:continue
   if g.contains(Point(pt.x+vec[0]/dist,pt.y+vec[1]/dist)):continue
   line=LineString([pt,target])
   if any(h!=idx for h in tree.query(line,predicate='crosses')):continue
   if not land.contains(pt):continue
   access.append((idx,pt,dist,target))
print('footprints',len(facades),'frontage candidates',len(access))
source=STRtree([a[1] for a in access])
busy=defaultdict(list);counts=Counter()
def allowed(pt,gap=8):
 x,y=int(pt.x//10),int(pt.y//10)
 return all(math.dist((pt.x,pt.y),q)>gap for i in range(x-1,x+2) for j in range(y-1,y+2) for q in busy[i,j])
def reserve(x,y):busy[int(x//10),int(y//10)].append((x,y))
def snap(p,a):
 idx,pt,d,b=a
 p.update(x=round(pt.x,2),y=round(pt.y,2),front=idx,positionBasis='frontage')
 reserve(pt.x,pt.y);counts[idx]+=1
 # Entrance tick faces the street, not the interior.
 dx,dy=(b.x-pt.x)/d,(b.y-pt.y)/d
 add(LineString([(pt.x-1.25*dy,pt.y+1.25*dx),(pt.x+1.25*dy,pt.y-1.25*dx)]),'#adbac2',.68,4,0,'entry')
temple=box(1681,8,1724,76)
anchors={'随便观':(387,95),'随便观外庭':(399,131),'缆车-澄辉坪站':(581,169),'览海道':(241,103),'饮茶仙':(173,281)}
relocate=['poi-048', 'poi-051', 'poi-053', 'poi-055', 'poi-130', 'poi-1469', 'poi-195', 'poi-196', 'poi-276', 'poi-277', 'poi-288', 'poi-290', 'poi-293', 'poi-295', 'poi-3205', 'poi-385', 'poi-457', 'poi-481', 'poi-700']
for p in pois:
 original=p.pop('front',None)
 if p['name'] in anchors:
  u,v=anchors[p['name']];p.update(x=1550+.4*u,y=round(-5+.4*v,2),positionBasis='reference-traced')
  reserve(p['x'],p['y']);continue
 pt=Point(p['x'],p['y'])
 if original is None and not temple.covers(pt) and p['id'] not in relocate:
  reserve(p['x'],p['y']);continue
 for radius,gap in [(3,5),(15,5),(32,4),(65,3),(150,2)]:
  choices=[access[j] for j in source.query(pt,predicate='dwithin',distance=radius) if allowed(access[j][1],gap) and not temple.intersects(LineString([access[j][1],access[j][3]])) and not temple.intersects(facades[access[j][0]])]
  if p['id'] in relocate:
   choices=[a for a in choices if a[1].distance(pt)>1 and a[2]<15 and a[1].distance(pt)<32]
   if not choices and radius>=32 and original is None:
    reserve(pt.x,pt.y);break
  if choices:
   a=min(choices,key=lambda a:a[1].distance(pt)+a[2]*.05)
   snap(p,a)
   dx,dy=a[3].x-a[1].x,a[3].y-a[1].y
   direction=('东' if dx>0 else '西') if abs(dx)>abs(dy) else ('南' if dy>0 else '北')
   for field in ['description','guide']:
    if field in p:p[field]=re.sub('楼体[东西南北]侧','楼体'+direction+'侧',p[field])
   break
 else:raise ValueError(p['name'])
print('shops',len(pois),len(counts))
assert all(facades[p['front']].boundary.distance(Point(p['x'],p['y']))<.7 for p in pois if 'front' in p)
