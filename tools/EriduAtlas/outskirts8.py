from shapely.ops import nearest_points
import re
R=random.Random(72)
ros='罗斯凯利法'
cityname='布亚斯特城区'
isle=Polygon([(2570,160),(2720,35),(3090,-60),(3430,10),(3560,280),(3460,570),(3160,752),(2980,745),(2890,627),(2700,573),(2560,395)]).buffer(-60).buffer(60)
add(isle.buffer(3),'#91c8ea');add(isle,ground)
land=land.union(isle)
south=box(10,940,3510,2310).intersection(land.buffer(-12)).difference(des).difference(box(-100,-100,2484,1674))
region=south.union(isle.buffer(-10))
new=[]
def lane(w,*pts):new.append((w,smooth(LineString(pts))))
for i,x in enumerate([100,520,630,830,1070,1220,1350,1650,2030,2200,2330,2560,2740,2960,3190,3400]):
 y=1700 if x<2500 else 975+(x-2500)*.08
 dx=[65,-32,23,0][i%4]
 lane(14 if i%3 else 21,(x,y),(x,1800),(x+dx,2010),(x+dx,2290))
for i,y in enumerate([1760,1890,2070,2220]):
 lane(21 if i%2==0 else 12,(36,y),(510,y),(745,y+53),(1410,y+53),(1690,y-36),(2440,y-36),(2710,y+22),(3480,y+22))
for y,dy in [(1110,5),(1164,116),(1620,-87)]:
 lane(22 if y==1164 else 17,(2500,y),(2660,y+dy),(2970,y+dy),(3170,y+dy+50),(3480,y+dy+50))
lane(24,(2500,1470),(2630,1470),(2740,1520),(2960,1520))
lane(23,(1510,1700),(1510,1781),(1650,1890))
lane(23,(1860,1700),(1860,1854),(1900,2034))
lane(17,(1070,1710),(1350,1943),(1650,2070),(2200,2184))
lane(18,(2690,180),(2830,315),(3410,315))
lane(20,(2670,390),(2710,390),(2810,475),(3030,475),(3190,315),(3190,8))
lane(17,(2960,702),(3050,565),(3030,475),(3030,0))
lane(13,(2650,264),(2830,120),(3110,120),(3360,165),(3460,310),(3380,525),(3150,650),(2960,620),(2690,514),(2650,264))
lane(12,(2820,50),(2820,575));lane(13,(3340,70),(3340,540),(3110,720))
for radius in [92,182]:
 new.append((10,Point(3030,315).buffer(radius).boundary))
for n in range(8):
 a=n*math.pi/4
 new.append((8,LineString([(3030+math.cos(a)*r,315+math.sin(a)*r) for r in (92,250)])))
for xx,yy,r in [(1830,1900,120),(2830,1520,155),(775,2080,98)]:
 new.append((12,Point(xx,yy).buffer(r).boundary))
# Subdivide the extension with pedestrian lanes, following each irregular parcel.
specialGround=precincts8()
plots=region.difference(specialGround.buffer(1)).difference(unary_union([l.buffer(w/2+2) for w,l in ar+new]))
lanes=[]
def subdiv(g):
 if g.area<100:return
 if g.area>5000:
  x,y,u,v=g.bounds;cx,cy=g.centroid.coords[0];s=R.uniform(-.35,.35)
  line=LineString([(cx+(t-cy)*s,t) for t in (y-10,v+10)] if u-x>v-y else [(t,cy+(t-cx)*s) for t in (x-10,u+10)])
  cut=g.difference(line.buffer(3))
  if cut.area<g.area-40:
   lanes.append(line.intersection(g.buffer(3)))
   for h in parts(cut):subdiv(h)
   return
 if R.random()<.13:
  add(g,park);add(g.buffer(-6).boundary,white,1.6,2)
 elif g.centroid.x>2500 and g.centroid.y<850:
  inner=g.buffer(-11)
  if g.area>1500 and not inner.is_empty and rng.random()<.22:
   add(inner,'#dcebd9');building(g.buffer(-2).difference(inner).difference(box(g.centroid.x-4,g.centroid.y,g.centroid.x+4,g.bounds[3]+1)))
  else:block8(g)
 else:district_lots(g)
for h in parts(plots):subdiv(h)
for l in lanes:trail(l,3.6,1)
for w,l in new:add(l,'#d6d8d9',w+1)
for w,l in sorted(new,key=lambda t:t[0]):add(l,high if w>=20 else white,w)
for x,y,r in [(3030,315,40),(2960,852,8),(3190,315,19)]:
 if y==852:continue
 add(Point(x,y).buffer(r),white);add(Point(x,y).buffer(r-5),park)
add(Point(3030,315).buffer(14),'#a6d5f3')
streetLabels=[];streetLabels.extend([(2865,315,'齿轮街',0),(3190,168,'贝克福德街',-90),(1160,1813,'杏林路',0),(2130,2034,'南堤大道',0),(2740,1390,'铜帆路',-90)])
