"""Interpreted landscape, waterfronts and water-constrained transport geometry."""
def complete(D,feature,water,holes,corridors,land,resortland,R):
 import math,heapq
 from shapely.geometry import Point,Polygon,LineString,box
 from shapely.ops import unary_union,nearest_points
 from shapely.affinity import rotate
 hollows=unary_union([Point(x,y).buffer(r+10) for x,y,r in holes])
 dry=unary_union([land,resortland]).difference(water.buffer(8)).difference(hollows)
 buildings=[]
 import re
 for row in D['paths']:
  if row[5]!='building':continue
  pts=[(float(x),float(y)) for x,y in re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])]
  if len(pts)>2:buildings.append(Polygon(pts).buffer(0))
 occupied=unary_union(buildings).buffer(6)
 roads=unary_union(corridors)
 # Low-density land uses give the wide inland areas a role without extending the city everywhere.
 contexts=[('北部防护林',2530,180,230,130,'wood'),('东部林地',3630,370,130,115,'wood'),('卫非地山林',1640,970,170,90,'wood'),('北部物流园',3040,650,90,55,'yard'),('索恩生态园',2300,1850,235,95,'wood'),('南岸湿地',1910,1770,100,75,'wetland'),('雅努斯郊野公园',2500,980,100,60,'wood'),('东岬货运场',3580,900,70,45,'yard')]
 for idx,(name,x,y,w,h,kind) in enumerate(contexts):
  pts=[(x+math.cos(j*math.pi/8)*w*R.uniform(.8,1.1),y+math.sin(j*math.pi/8)*h*R.uniform(.8,1.1)) for j in range(16)]
  shape=Polygon(pts).buffer(7).buffer(-7).intersection(dry).difference(occupied).difference(roads.buffer(10))
  feature(shape,kind,0,0,'landuse')
  if shape.is_empty:continue
  for j in range(24):
   px,py=x+R.uniform(-w,w),y+R.uniform(-h,h)
   if not shape.contains(Point(px,py).buffer(6)):continue
   if kind=='yard':
    feature(rotate(box(px-5,py-2,px+5,py+2),-12,origin=(px,py)),'#dfe4e9',0,1,'building')
   else:feature(Point(px,py).buffer(R.uniform(2,5),7),'grove',0,1,'vegetation')
  p=shape.representative_point()
  add(D,'landscape-'+str(idx),name,p.x,p.y,'公共设施',name)
 # Sparse canyon washes and escarpments, kept outside the isolated town.
 desert=box(2900,1190,3761,1960).intersection(dry).difference(Point(3179,1429).buffer(100))
 for j in range(22):
  x,y=R.uniform(2990,3740),R.uniform(1230,1940)
  pts=[(x+math.sin(k*.9+j)*18+k*9,y+k*12) for k in range(R.randrange(4,9))]
  feature(LineString(pts).intersection(desert),'wash',R.uniform(1.5,3),0,'wash')
  feature(LineString([(a+5,b+2) for a,b in pts]).intersection(desert),'cliff',.8,1,'cliff')
 # Calm green wedges soften the edge of the real local districts.
 for i,(x,y,s,w,h) in enumerate(D['zones'][:8]):
  if i in (4,5):continue
  footprint=box(x,y,x+s*w,y+s*h)
  belt=footprint.buffer(11,join_style=1).difference(footprint).intersection(dry).difference(roads.buffer(7)).difference(occupied)
  feature(belt,'verge',0,0,'landuse')
 # Link existing local street endpoints to the regional road at short, clear approaches.
 streetlines=[]
 for row in list(D['paths']):
  if row[2]<=0 or row[5] not in ('lane','street','path'):continue
  pts=[(float(a),float(b)) for a,b in re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])]
  if len(pts)>1:streetlines.append(LineString(pts))
 for i,(x,y,s,w,h) in enumerate(D['zones']):
  if i==8:continue
  area=box(x-5,y-5,x+s*w+5,y+s*h+5)
  candidates=[l for l in streetlines if l.intersects(area)]
  if not candidates:continue
  a,b=nearest_points(unary_union(candidates),roads)
  link=LineString([a,b])
  if 1<link.length<65 and not link.buffer(2).intersects(occupied) and not link.intersects(hollows):
   feature(link,'#c4ccd3',4,0,'approach');feature(link,'#ffffff',2.8,0,'approach')
   crossing=link.intersection(water.buffer(1))
   feature(crossing,'#8799aa',5,0,'bridge');feature(crossing,'#ffffff',3.2,0,'bridge')
 # Waterfront terrace at the headland. Name and functional divisions follow the local snapshot.
 terrace=Polygon([(3170,1004),(3205,1004),(3207,1016),(3197,1021),(3170,1018)])
 feature(LineString([(3195,1018),(3198,1030)]),'quay',3,0,'pier')
 feature(terrace,'quay');feature(terrace.boundary,'shore',.8)
 feature(LineString([(3160,982),(3176,1003),(3188,1012)]),'#ffffff',2.8,0,'path')
 add(D,'head-entry','入口通道',3174,1001,'公共设施','热望角',basis='inferred')
 add(D,'head-leisure','休闲区域',3191,1013,'公共设施','热望角',basis='inferred')
 # Floating city outline is a deck edge, not a natural coastline.
 deck=Polygon([(155,151),(183,121),(319,121),(358,162),(358,246),(316,289),(199,289),(151,249)])
 feature(deck.boundary,'deckedge',2,0,'platform')
 # Docks sit on water edges. Hollow services stop beyond the exclusion boundary.
 dockspec={'厄匹斯港':(2260,1341),'维尔乌姆城区':(586,624),'宁息屿':(217,651),'莱姆尼安空洞外围':(1300,1460),'绮梦度假村':(2140,1580),'热望角':(3198,1028)}
 docks={}
 usable=water.difference(hollows)
 for name,xy in dockspec.items():
  p=Point(xy);q=nearest_points(p,usable)[1]
  # Locate a navigable anchor close to the waterfront marker.
  if usable.contains(p):q=p
  docks[name]=(q.x,q.y)
  if name!='莱姆尼安空洞外围':
   feature(LineString([p,q]),'quay',3.6,0,'pier')
  add(D,'dock-'+name,name+'码头',q.x,q.y,'交通',name)
 # A* through water cells, with every segment collision checked against land and hollows.
 step=14;cache={}
 def pt(n):return Point(n[0]*step,n[1]*step)
 def valid(n):
  if n not in cache:cache[n]=0<=n[0]*step<=3761 and 0<=n[1]*step<=1960 and usable.covers(pt(n))
  return cache[n]
 def nearby(xy):
  center=(round(xy[0]/step),round(xy[1]/step))
  candidates=[(center[0]+a,center[1]+b) for a in range(-5,6) for b in range(-5,6)]
  candidates=[n for n in candidates if valid(n) and usable.buffer(.2).covers(LineString([xy,(n[0]*step,n[1]*step)]))]
  return min(candidates,key=lambda n:pt(n).distance(Point(xy))) if candidates else None
 def route(a,b):
  start,end=nearby(a),nearby(b)
  if start is None or end is None:return None
  costs={start:0};parent={};queue=[(0,start)];done=set()
  while queue:
   _,n=heapq.heappop(queue)
   if n in done:continue
   done.add(n)
   if n==end:break
   for dx,dy in [(1,0),(-1,0),(0,1),(0,-1),(1,1),(1,-1),(-1,1),(-1,-1)]:
    m=(n[0]+dx,n[1]+dy)
    if not valid(m) or not usable.covers(LineString([pt(n),pt(m)])):continue
    cost=costs[n]+math.hypot(dx,dy)
    if cost>=costs.get(m,1e99):continue
    costs[m]=cost;parent[m]=n;heapq.heappush(queue,(cost+math.dist(m,end),m))
  if end not in costs:return None
  nodes=[end]
  while nodes[-1]!=start:nodes.append(parent[nodes[-1]])
  coords=[a]+[(n[0]*step,n[1]*step) for n in reversed(nodes)]+[b]
  # Visibility simplification retains only bends required to avoid land.
  out=[coords[0]];i=0
  while i<len(coords)-1:
   j=len(coords)-1
   while j>i+1 and not usable.buffer(.1).covers(LineString([coords[i],coords[j]])):j-=1
   out.append(coords[j]);i=j
  return out
 pairs=[('W1','厄匹斯港','维尔乌姆城区'),('W2','宁息屿','维尔乌姆城区'),('W3','厄匹斯港','莱姆尼安空洞外围'),('W4','厄匹斯港','绮梦度假村')]
 checks=[]
 for id,a,b in pairs:
  points=route(docks[a],docks[b])
  checks.append({'id':id,'from':a,'to':b,'connected':points is not None,'overLand':False if points else None})
  if points:
   overland=LineString(points).difference(usable.buffer(.3)).length
   checks[-1]['overLand']=overland>.1
   D['metro'].append(dict(id=id,name=a+'—'+b,color='#28a5b1',points=points,stations=[dict(name=n+'码头',x=docks[n][0],y=docks[n][1]) for n in (a,b)],basis='invented',mode='ferry',description='水上交通示意，未接入导航寻路。'))
 D['waterTransportAudit']=checks
 # District-level transfers describe the transport plan, without changing the walking graph.
 nodes={};links=[]
 for m in D['metro']:
  for station in m['stations']:
   key=station['name'].removesuffix('码头')
   if key=='莱姆尼安空洞外围':key='莱姆尼安空洞外围'
   nodes.setdefault(key,{'id':key,'services':[]})['services'].append(m['id'])
  for a,b in zip(m['stations'],m['stations'][1:]):
   links.append({'from':a['name'].removesuffix('码头'),'to':b['name'].removesuffix('码头'),'service':m['id'],'mode':m.get('mode','airbus' if m['id'].startswith('A') else 'bus' if m['id'].startswith('B') else 'metro'),'basis':'invented'})
 D['transportPlan']={'nodes':list(nodes.values()),'links':links,'scope':'district-level schematic connections, not walking or navigation data'}
 D['landscapeNotes']={'floatingCity':'compact platform footprint','headlandSource':'sources/原作点位数据.yml 入口通道/休闲区域. Geometry inferred.','ferryRouting':'14 map-unit grid A*, segments checked against water and hollow exclusions'}
def add(D,id,name,x,y,category,area,basis='invented'):
 D['pois'].append(dict(id=id,name=name,x=round(x,3),y=round(y,3),category=category,area=area,basis=basis,guide=name,address=area,phone='—',hours='—'))
