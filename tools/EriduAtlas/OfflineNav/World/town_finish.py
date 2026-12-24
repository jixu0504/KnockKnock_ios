"""Resolve oversized generated town roofs and finish service lanes within the town."""
def finish(D,feature,water,R):
 import re,math
 from shapely.geometry import Polygon,LineString,Point,box
 from shapely.ops import unary_union,nearest_points
 x,y,s,w,h=D['zones'][4];town=box(x,y,x+s*w,y+s*h)
 # Generated roof strips can represent multiple buildings. Split them into actual small premises.
 additions=[]
 for row in D['paths']:
  if row[5]!='building' or not town.intersects(box(*row[6])):continue
  pts=[(float(a),float(b)) for a,b in re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])]
  if len(pts)<3:continue
  g=Polygon(pts).buffer(0);a,b,u,v=g.bounds
  if g.area<100:continue
  cuts=[]
  if u-a>18:
   for xx in range(int(a+10),int(u-3),11):cuts.append(box(xx-.65,b-1,xx+.65,v+1))
  if v-b>22:
   for yy in range(int(b+12),int(v-3),13):cuts.append(box(a-1,yy-.65,u+1,yy+.65))
  if not cuts:continue
  result=g.difference(unary_union(cuts));row[0]='M0,0 0,0 0,0Z';row[6]=[0,0,0,0]
  for q in getattr(result,'geoms',[result]):
   if q.geom_type=='Polygon' and q.area>8:additions.append(q)
 for g in additions:feature(g,'#dfe4e9',0,0,'building')
 # Thin canyon trails use muted lines and rounded endings, not city-road width.
 for row in D['paths']:
  if row[1]=='#ffcf79' and row[5]=='path' and box(*row[6]).intersects(town):row[1]='#d1b48c';row[2]=min(row[2],1.4)
 # Complete short lane stubs against the nearby perimeter, avoiding roofs and cliff faces.
 roofs=[];streets=[]
 for row in D['paths']:
  if not box(*row[6]).intersects(town.buffer(5)):continue
  pts=[(float(a),float(b)) for a,b in re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])]
  if row[5]=='building' and len(pts)>2:roofs.append(Polygon(pts).buffer(0))
  elif row[2] and row[5] in ('path','street','lane') and len(pts)>1:streets.append(LineString(pts))
 mask=unary_union(roofs).buffer(.4)
 added=[]
 for line in streets:
  for p in (Point(line.coords[0]),Point(line.coords[-1])):
   if not town.buffer(-2).contains(p):continue
   others=[q for q in streets if q.distance(p)>.4]
   if not others:continue
   q=nearest_points(p,unary_union(others))[1];link=LineString([p,q])
   if 1<link.length<16 and town.covers(link) and not link.buffer(.7).intersects(mask):
    feature(link,'#d6d8d9',1.9,0,'path');feature(link,'#ffffff',1.2,0,'path');added.append(link)
 # Roof edge strokes and muted earth tones distinguish small-town construction.
 for row in list(D['paths']):
  if row[5]!='building' or not box(*row[6]).intersects(town):continue
  row[1]='townroof'
  pts=[(float(a),float(b)) for a,b in re.findall(r'(-?[\d.]+),(-?[\d.]+)',row[0])]
  if len(pts)>2:
   g=Polygon(pts).buffer(0)
   if g.geom_type=='Polygon' and g.area>12:feature(g.boundary,'townroofedge',.22,1,'roof-edge')
 D['townFinish']={'roofPieces':len(additions),'shortLaneConnections':len(added),'townFootprintUnchanged':True}
