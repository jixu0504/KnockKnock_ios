"""Continuous urban extensions derived from connected street grids and polygonized blocks."""
def expand(D,feature,water,holes,corridors,land,resortland,R):
 import math,re,json
 from shapely.geometry import Point,Polygon,LineString,box
 from shapely.ops import unary_union,polygonize,nearest_points
 from shapely.affinity import rotate
 from shapely.strtree import STRtree
 exclusion=unary_union([water.buffer(7)]+[Point(x,y).buffer(r+15) for x,y,r in holes])
 # Preserve detailed original neighborhoods and the isolated western islands and town.
 originals=unary_union([box(x-3,y-3,x+s*w+3,y+s*h+3) for x,y,s,w,h in D['zones']])
 coverage=unary_union([line.buffer(100 if i<2 else 64) for i,line in enumerate(corridors[:4])])
 coverage=coverage.intersection(unary_union([land,resortland])).difference(exclusion).difference(box(0,0,1000,1960)).difference(box(2800,1200,3761,1960))
 # Connect broad continuous urban fields, following the direction of the historic districts.
 sectors=[(box(1410,900,2070,1195),-8,48,33,'卫非'),(box(2235,865,2890,1300),12,47,34,'雅努斯'),(box(2830,720,3720,1080),-7,45,32,'东城')]
 generated=[];newroads=[]
 for region,angle,sx,sy,label in sectors:
  field=coverage.intersection(region).difference(originals.buffer(2))
  if field.is_empty:continue
  bounds=field.bounds;cx,cy=region.centroid.coords[0]
  lines=[]
  for x in range(-650,651,sx):
   pts=[(cx+x+math.sin(y/160+x/90)*5,cy+y) for y in range(-550,551,55)]
   lines.append(rotate(LineString(pts),angle,origin=(cx,cy)))
  for y in range(-550,551,sy):
   pts=[(cx+x,cy+y+math.sin(x/180+y/100)*5) for x in range(-650,651,55)]
   lines.append(rotate(LineString(pts),angle,origin=(cx,cy)))
  full=unary_union(lines+[l for l in corridors if l.intersects(region)])
  roadshape=full.buffer(2.4)
  for cell in polygonize(full):
   if cell.area<300 or cell.area>7000:continue
   cell=cell.intersection(field).buffer(-3.5)
   if cell.is_empty:continue
   parts=[cell] if cell.geom_type=='Polygon' else list(cell.geoms)
   for part in parts:
    if part.area<100:continue
    if R.random()<.075:
     feature(part,'park',0,0,'urban-park');continue
    # Buildings are fitted to street blocks using setback and gaps, not overlapping stamps.
    local=rotate(part,-angle,origin=(cx,cy));x,y,u,v=local.bounds
    perimeter=[]
    count=max(1,int((u-x)/10));step=(u-x)/count
    for j in range(count):
     for north in (True,False):
      xx=x+j*step;depth=min((v-y)*.40,R.uniform(9,14))
      base=box(xx+1.0,y+1 if north else v-depth,xx+step-1.0,y+depth if north else v-1)
      if R.random()<.22:base=base.difference(box(xx+step-4,y+depth-3 if north else v-depth,xx+step,y+depth+1 if north else v-depth+3))
      g=rotate(base,angle,origin=(cx,cy)).intersection(part)
      if g.geom_type!='Polygon' or g.area<16:continue
      feature(g,'#dfe4e9',0,0,'building');generated.append(g)
      if R.random()<.35:
       p=nearest_points(g.boundary,full)[0]
       name=label+['便利店','烘焙坊','维修铺','茶饮铺','洗衣店','药房','面馆','书屋'][len(generated)%8]
       D['pois'].append(dict(id='urban-shop-'+str(len(generated)),name=name,x=round(p.x,3),y=round(p.y,3),category='商店',area=label,guide='沿街门店',address=label+'街区',phone='—',hours='—',basis='invented'))
  # Internal grids continue into adjacent existing neighborhoods, stopping only at water or exclusion edges.
  allowed=coverage.intersection(region).difference(exclusion).difference(originals.buffer(-1))
  for line in lines:
   geom=line.intersection(allowed)
   parts=[geom] if geom.geom_type=='LineString' else list(getattr(geom,'geoms',[]))
   for segment in parts:
    if segment.geom_type!='LineString' or segment.length<14:continue
    newroads.append(segment)
    feature(segment,'#c4ccd3',3.8,0,'street');feature(segment,'#ffffff',2.5,0,'street')
 # Join clipped grid ends to the nearest existing visible road where the gap is modest and clear.
 existing=[]
 for row in D['paths']:
  if row[2]<=0 or row[5] not in ('street','lane','approach'):continue
  pts=[(float(a),float(b)) for a,b in re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])]
  if len(pts)>1:existing.append(LineString(pts))
 allroads=unary_union(existing+corridors);buildingmask=unary_union(generated).buffer(.6)
 joined=0;caps=0;seenlinks=set()
 for line in newroads:
  for coords in (line.coords[0],line.coords[-1]):
   p=Point(coords)
   other=[g for g in existing+corridors if not g.equals(line) and g.distance(p)>.25]
   if not other:continue
   near=unary_union(other)
   if near.is_empty:continue
   q=nearest_points(p,near)[1];link=LineString([p,q])
   if .25<link.length<36 and not link.buffer(1.3).intersects(buildingmask) and not link.intersects(exclusion):
    key=tuple(sorted([(round(a,1),round(b,1)) for a,b in link.coords]))
    if key in seenlinks:continue
    seenlinks.add(key)
    feature(link,'#c4ccd3',3.8,0,'street');feature(link,'#ffffff',2.5,0,'street');joined+=1
   elif link.length>=36:
    feature(p.buffer(2.8,16),'#ffffff',0,0,'turnaround');caps+=1
 D['urbanExpansion']={'buildings':len(generated),'streetSegments':len(newroads),'shortConnections':joined,'turnarounds':caps,'basis':'invented','notes':'Original local areas preserved; infill fitted to polygonized street blocks.'}
