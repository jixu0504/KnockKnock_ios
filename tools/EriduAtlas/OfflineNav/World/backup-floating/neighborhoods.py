"""Varied street blocks for the twelve invented districts, preserving game-map districts."""
def build(D,feature,water,holes,corridors,R):
 import math
 from shapely.geometry import Polygon,Point,LineString,box
 from shapely.affinity import rotate
 from shapely.ops import unary_union,nearest_points
 protected=unary_union([Point(x,y).buffer(r+8) for x,y,r in holes]+[water.buffer(7)])
 names=D['names'];stationary=[]
 for i in range(9,len(names)):
  name=names[i];cx,cy=D['worldLayout']['places'][name]
  # Workshop yards are sparse. Other neighborhoods use varied aligned or staggered blocks.
  industrial=i in (9,16)
  angle=[-12,4,19,-18,8,26,-9,5,-17,12,30,11][i-9]
  halfw,halfh=(43,30) if industrial else (49,38)
  xs=[-halfw,-halfw*.38,halfw*.22,halfw*.65,halfw]
  ys=[-halfh,-halfh*.24,halfh*.38,halfh]
  def warp(x,y):
   xx=cx+x+math.sin(y/34+i)*3.5
   yy=cy+y+math.sin(x/31+i)*3
   a=math.radians(angle)
   return (cx+(xx-cx)*math.cos(a)-(yy-cy)*math.sin(a),cy+(xx-cx)*math.sin(a)+(yy-cy)*math.cos(a))
  roads=[]
  for x in xs:
   line=LineString([warp(x,y) for y in ys]);roads.append(line)
  for y in ys:
   line=LineString([warp(x,y) for x in xs]);roads.append(line)
  for line in roads:
   safe=line.difference(protected)
   feature(safe,'#c4ccd3',3.2,0,'street');feature(safe,'#ffffff',2.2,0,'street')
  for u in range(len(xs)-1):
   for v in range(len(ys)-1):
    cell=Polygon([warp(xs[u],ys[v]),warp(xs[u+1],ys[v]),warp(xs[u+1],ys[v+1]),warp(xs[u],ys[v+1])]).buffer(-3)
    if cell.is_empty or cell.intersects(protected):continue
    if (u+2*v+i)%11==0:
     feature(cell,'park');continue
    x,y,a,b=cell.bounds
    if industrial:
     g=rotate(box((x+a)/2-8,(y+b)/2-5,(x+a)/2+8,(y+b)/2+5),angle,origin='center').intersection(cell)
     feature(g,'#dfe4e9',0,0,'building')
     continue
    # Offset pairs create courtyards, narrow row houses, and occasional larger premises.
    for j in range(3 if (u+v+i)%3 else 2):
     fraction=(j+.5)/(3 if (u+v+i)%3 else 2)
     p=cell.exterior.interpolate(cell.exterior.length*fraction)
     inner=cell.representative_point();t=.5
     bx,by=p.x*t+inner.x*(1-t),p.y*t+inner.y*(1-t)
     w,h=R.uniform(5,9),R.uniform(5,10)
     g=rotate(box(bx-w/2,by-h/2,bx+w/2,by+h/2),angle+R.uniform(-3,3),origin=(bx,by)).intersection(cell)
     if g.is_empty:continue
     feature(g,'#dfe4e9',0,0,'building')
     if j==0 and (u+v)%2==0:
      street=unary_union(roads);p=nearest_points(g.boundary,street)[0]
      category='餐饮' if (u+v+i)%2 else '商店'
      labels=['面包房','茶器铺','修理铺','生鲜铺','书店','小食堂','洗衣店','杂货铺']
      shop=name+labels[(i+u+v)%len(labels)]
      D['pois'].append(dict(id=f'block-{i}-{u}-{v}',name=shop,x=round(p.x,2),y=round(p.y,2),area=name,category=category,basis='invented',guide='街边门店',address=name,phone='—',hours='—'))
  # A brief access link connects the local street to a regional road where land allows.
  p=Point(warp(xs[len(xs)//2],ys[0]));q=nearest_points(p,unary_union(corridors))[1]
  link=LineString([p,q])
  if link.length<110 and not link.intersects(protected):
   feature(link,'#c4ccd3',3.4,0,'street');feature(link,'#ffffff',2.4,0,'street')
 # Surface bridges remain visible even with public transport hidden.
 for index,line in enumerate(corridors):
  crossing=line.intersection(water.buffer(1))
  if crossing.is_empty:continue
  feature(crossing,'#8799aa',6.8,0,'bridge')
  feature(crossing,'#f9f4e9',4.8,0,'bridge')
