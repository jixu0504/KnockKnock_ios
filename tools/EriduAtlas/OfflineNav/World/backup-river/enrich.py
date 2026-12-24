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
 occupied=[];count=0
 for ci,line in enumerate(corridors):
  for step in range(18,int(line.length)-18,16):
   p=line.interpolate(step);q=line.interpolate(step+1)
   angle=math.degrees(math.atan2(q.y-p.y,q.x-p.x));nx,ny=-(q.y-p.y),q.x-p.x
   norm=math.hypot(nx,ny);nx/=norm;ny/=norm
   for side in (-1,1):
    x,y=p.x+side*nx*13,p.y+side*ny*13
    w,h=R.uniform(7,12),R.uniform(7,14)
    shape=count%5
    coords=[(-w/2,-h/2),(w/2,-h/2),(w/2,h/2),(-w/2,h/2)]
    if shape==1:coords=[(-w/2,-h/2),(w/2-2,-h/2),(w/2,-h/2+2),(w/2,h/2),(-w/2,h/2)]
    if shape==2:coords=[(-w/2,-h/2),(w/2,-h/2),(w/2,h/2-2),(0,h/2),(-w/2,h/2-2)]
    g=rotate(Polygon([(x+a,y+b) for a,b in coords]),angle,origin=(x,y))
    if g.intersects(exclusion) or g.distance(roads)<4 or any(g.intersects(z) for z in occupied[-30:]):continue
    occupied.append(g);count+=1
    feature(g,'#dfe4e9',0,0,'building')
    if count%7==0:
     feature(g.buffer(3).difference(g),'park',0,1)
    if count%3==0:
     e=nearest_points(g.boundary,p)[0]
     name=['街角面包房','便民药房','洗衣工坊','鲜果铺','修理铺','茶饮铺','社区书屋','小食堂'][count//3%8]
     district=min(D['worldLayout']['places'],key=lambda n:Point(D['worldLayout']['places'][n]).distance(p))
     D['pois'].append(dict(id=f'frontage-{count}',name=name,x=round(e.x,2),y=round(e.y,2),area=district,category='餐饮' if count%2 else '商店',basis='invented',address=district+'沿街商铺',guide='沿街门店',phone='—',hours='—',entrance={'x':e.x,'y':e.y}))
 # Secondary neighborhood streets and blocks extend the district transition areas.
 protected=unary_union(occupied) if occupied else Point(-999,-999)
 for ci,line in enumerate(corridors[:5]):
  for distance in range(60,int(line.length)-40,65):
   p=line.interpolate(distance);q=line.interpolate(distance+2)
   a=math.atan2(q.y-p.y,q.x-p.x);nx,ny=-math.sin(a),math.cos(a)
   for side in (-1,1):
    cx,cy=p.x+nx*side*48,p.y+ny*side*48
    envelope=rotate(box(cx-24,cy-22,cx+24,cy+22),math.degrees(a),origin=(cx,cy))
    if envelope.intersects(exclusion) or envelope.intersects(protected):continue
    # A short access street joins the regional road, with a perimeter street.
    perimeter=envelope.exterior
    feature(LineString([(p.x,p.y),(cx,cy)]),'#c4ccd3',3.8,0,'street')
    feature(LineString([(p.x,p.y),(cx,cy)]),'#ffffff',2.4,0,'street')
    feature(perimeter,'#ffffff',2.2,0,'street')
    for dx,dy in [(-14,-12),(0,-12),(14,-12),(-14,10),(0,10),(14,10)]:
     g=rotate(box(cx+dx-4,cy+dy-5,cx+dx+4,cy+dy+5),math.degrees(a),origin=(cx,cy))
     if R.random()<.17:feature(g.buffer(2),'park',0,0)
     else:feature(g,'#dfe4e9',0,0,'building')
 # Transit is schematic creative infrastructure, independent of the old routing graph.
 defs=[('T1','雅努斯线','#3988ef',['斯科特哨站','黑雁工地旧址','星轨社区','六分街','光映广场','芭莱大厦前','杏林南苑','双湾新街','厄匹斯港']),('T2','卫非线','#db73b9',['澄辉坪','纸鸢坊','映诉湾','榆树坡','双湾新街','南堤剧场区','芭莱大厦前']),('B1','外环快线','#dc9b50',['光映广场','铜帆里','西风车场','野火镇']),('F1','港湾渡轮','#44bfc4',['厄匹斯港','热望角'])]
 D['metro']=[]
 # Regional bus follows the external road corridor and its bridge alignment.
 routes={'B1':[[2980,944],[3070,1050],[3100,1170],[3040,1350],[3179,1429]],'F1':[[2248,1343],[2360,1370],[2510,1340],[2690,1245],[2890,1170],[3085,1110],[3188,1060]]}

 for id,name,color,names in defs:
  st=[dict(name=n,x=D['worldLayout']['places'][n][0],y=D['worldLayout']['places'][n][1]) for n in names]
  D['metro'].append(dict(id=id,name=name,color=color,points=routes.get(id,[[s['x'],s['y']] for s in st]),stations=st,basis='invented',description='地图创作交通示意，尚无可寻路连接。'))
 D['cartography']={'version':'flat-1','frontageBuildings':count,'transport':'schematic, invented, not routable','coast':'port and headland coastlines are creative completions'}
