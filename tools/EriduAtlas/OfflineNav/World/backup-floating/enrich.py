"""Cartographic completion only. This module does not create routing permissions."""
def enrich(D,feature,corridors,water,holes,zones,R):
 from shapely.geometry import Point,LineString,Polygon,box
 from shapely.ops import unary_union,nearest_points
 from shapely.affinity import rotate
 import math
 exclusion=unary_union([box(x-8,y-8,x+s*w+8,y+s*h+8) for x,y,s,w,h in zones]+[Point(x,y).buffer(r+15) for x,y,r in holes]+[water.buffer(9)])
 roads=unary_union(corridors)
 # Irregular frontage rows following the regional corridors.
 # Vary generated residential footprints within their existing envelopes.
 import re
 buildings=[]
 for row in D['paths']:
  if row[5]!='building':continue
  vals=re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])
  if not vals:continue
  poly=Polygon([(float(a),float(b)) for a,b in vals]).buffer(0)
  if poly.geom_type!='Polygon':continue
  x,y,u,v=poly.bounds
  if len(vals)>5 and R.random()<.65:
   w,h=u-x,v-y;cut=min(w,h)*.18
   variants=[box(x,y,u,v),Polygon([(x+cut,y),(u-cut,y),(u,y+cut),(u,v-cut),(u-cut,v),(x+cut,v),(x,v-cut),(x,y+cut)]),Polygon([(x,y),(u,y),(u,v-cut),(x+w*.55,v),(x,v-cut)])]
   poly=R.choice(variants)
   row[0]='M'+' '.join(f'{a:.3f},{b:.3f}' for a,b in poly.exterior.coords)+'Z'
  buildings.append(poly)
 # Move local commercial markers to nearby facade edges.
 from shapely.strtree import STRtree
 tree=STRtree(buildings)
 for poi in D['pois']:
  if poi.get('category') not in ('商店','餐饮','医疗'):continue
  p=Point(poi['x'],poi['y']);g=buildings[tree.nearest(p)]
  if p.distance(g)>4:continue
  e=nearest_points(g.boundary,p)[0]
  poi['x'],poi['y']=round(e.x,3),round(e.y,3)
  poi['entrance']={'x':poi['x'],'y':poi['y'],'basis':'invented','uncertain':True}
 # Street frontage appears in compact neighborhoods, tapering to open country.
 # Avoid the former continuous parallel rows and detached rectangular subdivisions.
 occupied=[];count=0
 cores=[(3365,876,185),(2980,944,155),(2742,1038,110),(2540,1030,80),(2400,1150,95),(2230,1299,85),(1525,1044,80),(1800,1110,75),(1960,1040,65)]
 def density(x,y):
  return max(math.exp(-(((x-a)**2+(y-b)**2)**.5/r)**2*2) for a,b,r in cores)
 for ci,line in enumerate(corridors):
  if ci>=2:continue
  for distance in range(12,int(line.length)-12,13):
   p=line.interpolate(distance);q=line.interpolate(distance+2)
   angle=math.atan2(q.y-p.y,q.x-p.x);nx,ny=-math.sin(angle),math.cos(angle)
   for side in (-1,1):
    if R.random()>density(p.x,p.y)*.8:continue
    offset=R.uniform(12,19)
    x,y=p.x+nx*side*offset,p.y+ny*side*offset
    w,h=R.uniform(6,12),R.uniform(7,14)
    g=rotate(box(x-w/2,y-h/2,x+w/2,y+h/2),math.degrees(angle),origin=(x,y))
    if g.intersects(exclusion) or g.distance(roads)<5 or any(g.intersects(z) for z in occupied[-30:]):continue
    occupied.append(g);count+=1
    feature(g,'#dfe4e9',0,0,'building')
    # Brief pedestrian connection through the setback, with the marker at the facade.
    e=nearest_points(g.boundary,p)[0]
    feature(LineString([(e.x,e.y),(p.x,p.y)]),'#ffffff',1,1,'path')
    if count%3==0:
     district=min(D['worldLayout']['places'],key=lambda n:Point(D['worldLayout']['places'][n]).distance(p))
     D['pois'].append(dict(id=f'frontage-{count}',name=['街角面包房','便民药房','洗衣工坊','鲜果铺','茶饮铺','社区书屋'][count//3%6],x=round(e.x,2),y=round(e.y,2),area=district,category='商店',basis='invented',address=district+'沿街商铺',guide='沿街门店',phone='—',hours='—'))
 # Resort buildings follow the curved southern shore, with gaps for gardens.
 resortroad=LineString([(2010,1668),(2100,1635),(2190,1617),(2280,1610),(2370,1585)])
 feature(resortroad,'#c4ccd3',4.5,0,'street');feature(resortroad,'#ffffff',3,0,'street')
 # Two irregular clusters leave a central plaza and open landscape between villas.
 resortplots=[]
 for j,(fraction,offset,w,h) in enumerate([(0.10,19,15,9),(.18,25,11,8),(.26,19,19,10),(.35,28,12,9),(.44,22,16,13),(.58,24,22,13),(.67,28,13,8),(.78,19,18,10),(.88,27,11,8),(.95,20,16,10)]):
  d=resortroad.length*fraction;p=resortroad.interpolate(d);q=resortroad.interpolate(d+2)
  a=math.atan2(q.y-p.y,q.x-p.x);cx,cy=p.x-math.sin(a)*offset,p.y+math.cos(a)*offset
  g=box(cx-w/2,cy-h/2,cx+w/2,cy+h/2)
  if j in (2,5):g=g.difference(box(cx+1,cy+1,cx+w,cy+h))
  g=rotate(g,math.degrees(a)+R.uniform(-9,9),origin=(cx,cy))
  if g.intersects(water):continue
  garden=Polygon([(cx+math.cos(k*math.pi/4)*max(w,h)*R.uniform(.72,.95),cy+math.sin(k*math.pi/4)*max(w,h)*R.uniform(.55,.85)) for k in range(8)]).buffer(2).buffer(-2)
  feature(garden,'park');feature(g,'#dfe4e9',0,0,'building')
  e=nearest_points(g.boundary,p)[0]
  feature(LineString([(p.x,p.y),(e.x,e.y)]),'#ffffff',1.5,0,'path')
  resortplots.append(g)
 # A curved access road joins the inland road behind the resort buildings.
 access=LineString([(2190,1617),(2208,1640),(2208,1660),(2189,1680)])
 feature(access,'#c4ccd3',4,0,'street');feature(access,'#ffffff',2.8,0,'street')
 for name,x,y in [('度假村接待处',2190,1629),('商业街',2265,1620),('沙滩活动区',2120,1595)]:
  D['pois'].append(dict(id='resort-'+name,name=name,x=x,y=y,area='绮梦度假村',category='公共设施',basis='invented',address='绮梦度假村',guide='滨海度假设施，位置为地图补全',phone='—',hours='—'))
 # Transit is schematic creative infrastructure, independent of the old routing graph.
 defs=[('T1','雅努斯线','#3988ef',['斯科特哨站','黑雁工地旧址','星轨社区','六分街','光映广场','芭莱大厦前','杏林南苑','双湾新街','厄匹斯港']),('T2','卫非线','#db73b9',['澄辉坪','纸鸢坊','映诉湾','榆树坡','双湾新街','南堤剧场区','芭莱大厦前']),('B1','外环快线','#dc9b50',['光映广场','铜帆里','西风车场','野火镇']),('A1','空中巴士·北岛线','#9a80db',['布亚斯特城区','管制区·布亚斯特']),('A2','空中巴士·群岛线','#c778bd',['布亚斯特城区','维尔乌姆城区']),('A3','空中巴士·宁息线','#6ba6cd',['维尔乌姆城区','宁息屿'])]
 D['metro']=[]
 # Regional bus follows the external road corridor and its bridge alignment.
 routes={'B1':[[2980,944],[3070,1050],[3100,1170],[3040,1350],[3179,1429]],'A1':[[255,205],[370,205],[465,275],[515,335]],'A2':[[255,205],[115,240],[110,470],[300,725],[530,730],[586,624]],'A3':[[586,624],[510,790],[320,810],[217,651]],'F1':[[2248,1343],[2360,1370],[2510,1340],[2690,1245],[2890,1170],[3085,1110],[3188,1060]]}

 for id,name,color,names in defs:
  st=[dict(name=n,x=D['worldLayout']['places'][n][0],y=D['worldLayout']['places'][n][1]) for n in names]
  if id=='A1':st[-1].update(x=515,y=335)
  if id.startswith('A'):
   for station in st:
    D['pois'].append(dict(id=id+'-'+station['name'],name=station['name']+'飞行巴士站',x=station['x'],y=station['y'],area=station['name'],category='交通',basis='invented',guide=name+' · 示意站点',address=station['name'],phone='—',hours='—'))
  D['metro'].append(dict(id=id,name=name,color=color,points=routes.get(id,[[s['x'],s['y']] for s in st]),stations=st,basis='invented',description='地图创作交通示意，尚无可寻路连接。'))
 D['cartography']={'version':'flat-river-2','frontageBuildings':count,'transport':'schematic, invented, not routable','coast':'port and headland coastlines are creative completions'}
