import numpy as np
from shapely import STRtree
from shapely.ops import nearest_points
rng=random.Random(873)
facades=[];walks=[];relief=[]
def trail(g,width=2.5,z=2,c=white):
 add(g,c,width,z,0,'lane')
 walks.extend([a for a in getattr(g,'geoms',[g]) if a.geom_type=='LineString' and a.length>1])
def ridge(cx,cy,rx,ry,ang):
 phase=rng.random()*7
 points=[]
 for i in range(126):
  a=math.tau*i/126
  d=1+.14*math.sin(3*a+phase)+.088*math.sin(7*a)+.051*math.cos(13*a+phase)+.023*math.sin(29*a)
  points.append((cx+rx*math.cos(a)*d,cy+ry*math.sin(a)*d))
 return rotate(Polygon(points),ang,origin=(cx,cy)).buffer(0)
def canyon():
 import numpy as np
 mask=des.intersection(box(-450,-450,610,1850)).difference(Polygon([(73,337),(155,302),(272,320),(340,390),(296,477),(336,535),(309,611),(236,650),(129,622),(68,575),(119,474),(92,417)]).buffer(12))
 for j in range(10):
  q=ridge(rng.uniform(0,510),rng.uniform(-20,1450),rng.randint(55,160),rng.randint(40,120),rng.randint(-50,50))
  add(q.intersection(mask),'#f2e5cd')
 # dendritic washes cut into sandstone benches
 core=LineString([(-120,-150),(215,-18),(265,65),(440,178),(395,300),(413,406),(330,591),(210,689),(261,769),(175,890),(182,1004),(69,1180),(-44,1270)])
 branches=[core]
 for j in range(19):
  origin=core.interpolate((j+1)*core.length/21);x,y=origin.coords[0]
  sign=1 if j%2 else -1
  q=[(x,y)]
  for k in range(6):
   x+=sign*rng.randint(20,61);y+=rng.randint(-60,28);q.append((x,y))
  branches.append(LineString(q))
 def meander(line):
  p=list(line.coords)
  for _ in range(4):
   out=[p[0]]
   for a,b in zip(p,p[1:]):
    d=rng.uniform(-.26,.26)
    out.extend([((a[0]+b[0])/2+d*(b[1]-a[1]),(a[1]+b[1])/2+d*(a[0]-b[0])),b])
   p=out
  return LineString(p).intersection(mask)
 rivers=[meander(a) for a in branches]
 for w,c in [(60,'#efdbb3'),(41,'#edcdab'),(33,'#dfb89f'),(26,'#f5dfbf'),(15,'#ecd4b0'),(8,'#f6e6c8')]:
  g=unary_union([v.buffer(w*(1 if j==0 else .42),quad_segs=2) for j,v in enumerate(rivers)]).intersection(mask).simplify(1.3)
  add(g,c);add(g.boundary,'#d4a98a',.5,2)
 for j,v in enumerate(rivers):add(v,'#d4ac85',1.1 if not j else .65,1 if not j else 2)
 for cx,cy,rx,ry,ang in [(108,109,116,67,25),(482,68,109,44,-10),(191,239,130,39,6),(225,482,78,89,-18),(39,764,100,57,-26),(286,937,78,127,18),(43,1010,44,111,13),(168,1193,76,53,-33),(71,1385,71,125,18),(525,262,41,95,20)]:
  g=ridge(cx,cy,rx,ry,ang).intersection(mask)
  for j,c in enumerate(['#ebceaa','#dfb89f','#eac199','#dca98b','#efdbb3']):
   h=g.buffer(-j*5,quad_segs=2).simplify(.85)
   add(h,c);add(h.boundary,'#c58e70',.58,1)
  for p in parts(g):
   l=p.exterior
   for d in range(0,int(l.length),8):
    u=l.interpolate(d);v=l.interpolate(d+1)
    a=math.atan2(v.y-u.y,v.x-u.x)+math.pi/2
    add(LineString([u,(u.x+math.cos(a)*rng.uniform(3,8),u.y+math.sin(a)*rng.uniform(3,8))]),'#d4a98a',.65,3)
 for cx,cy,rx,ry,ang in [(57,493,85,128,13),(194,430,59,35,16),(278,560,41,34,23),(340,346,40,24,12),(96,649,69,25,34)]:
  mesa=ridge(cx,cy,rx,ry,ang)
  for j,c in enumerate(['#efdbb3','#ebceaa','#dfb89f','#eac199','#efdbb3']):
   h=mesa.buffer(-j*3.5,quad_segs=2).simplify(.65)
   add(h,c);add(h.boundary,'#d4a98a',.42,1)
 for j in range(195):
  x=rng.randint(-20,515);y=rng.randint(5,1440)
  if mask.contains(Point(x,y)) and not areas[4].contains(Point(x,y)):
   add(ridge(x,y,rng.randint(2,7),rng.randint(1,4),35).simplify(.7),'#e5c59f',0,3)
def block8(g,depth=0):
 if g.area<70:return
 x,y,u,v=g.bounds
 if g.area>3450 or max(u-x,v-y)>93:
  a,b=g.centroid.coords[0];m=rng.uniform(-.16,.16)
  l=LineString([(a+(k-b)*m,k) for k in [y-8,v+8]] if u-x>v-y else [(k,b+(k-a)*m) for k in [x-8,u+8]])
  cut=g.difference(l.buffer(2.6))
  if depth<8 and cut.area<g.area-50:
   trail(l.intersection(g.buffer(4)),3.3,1)
   for t in parts(cut):block8(t,depth+1)
   return
 if g.area>950 and rng.random()<.17:
  add(g,'#dcebd9');trail(g.buffer(-5).boundary,1.6);return
 if g.area<700:
  h=g.buffer(-2.1,join_style=2)
  if h.area>50:building(h)
  return
 a,b=g.centroid.coords[0];wide=u-x>v-y
 line=LineString([(a,y-3),(a,v+3)] if wide else [(x-3,b),(u+3,b)])
 trail(line.intersection(g),1.7,3)
 for t in parts(g.difference(line.buffer(1.7))):
  h=t.buffer(-2,join_style=2)
  if h.area<45:continue
  if h.area>350:
   a,b=h.centroid.coords[0];x,y,u,v=h.bounds
   h=h.difference(box(a,b,u+1,v+1) if rng.random()<.6 else box(x-1,b,a,v+1))
  building(h.buffer(-.8).buffer(.8,quad_segs=1))
def quarter(i):
 global land
 def world(g):return local(g)
 def street(pts,width):
  l=world(LineString(pts));trail(l,width*s,0);return l.buffer(width*s/2+1)
 if i==6:
  roads6=[([(0,262),(147,262),(216,301),(265,304),(327,289),(375,244),(393,195),(413,111),(472,110),(584,146),(640,130)],14), ([(168,262),(122,239),(115,140),(203,107),(279,85),(340,83),(413,111)],13), ([(211,510),(211,393),(212,330),(219,264),(222,155),(203,107),(162,41)],15), ([(388,196),(373,284),(330,319),(305,377),(211,393),(122,394),(74,367),(42,467)],12), ([(211,360),(142,360),(142,328),(105,328),(74,367)],9), ([(219,264),(267,264),(321,263),(375,244)],9), ([(305,377),(376,377),(376,321),(330,319)],10), ([(219,153),(280,153),(266,108)],9), ([(282,85),(259,25),(214,43),(203,107)],9), ([(479,109),(494,53)],10), ([(340,83),(362,21)],10), ([(373,284),(395,284),(395,322),(376,322)],9)]
  envelope=Polygon([(29,464),(62,334),(134,316),(111,255),(94,133),(129,105),(143,20),(247,0),(282,34),(332,51),(385,4),(395,68),(464,75),(498,25),(521,78),(597,90),(602,188),(472,165),(423,170),(412,271),(410,427),(351,431),(322,397),(247,429),(221,522),(170,520),(166,439),(72,433)])
  steps=[(218,280,0),(330,291,49),(391,195,12),(140,356,90),(213,417,0),(482,101,10)]
  gardens=[(300,205,52,46),(162,201,22,33),(346,348,13,18)]
 else:
  roads6=[([(-8,276),(90,276),(117,291),(244,291),(294,268),(393,251),(482,233),(524,202),(594,203),(642,203)],17), ([(100,142),(100,217),(117,291),(107,373)],14), ([(117,291),(119,230),(205,230),(244,217),(244,291),(244,376),(162,376)],11), ([(150,291),(150,341),(205,341),(205,380)],10), ([(276,281),(296,205),(344,196),(393,251),(450,315),(520,337)],13), ([(343,196),(422,196),(487,161),(527,164),(524,202),(519,337)],10), ([(294,268),(274,324),(338,346),(393,251)],10), ([(393,251),(464,281),(519,287)],10), ([(594,183),(594,246)],8)]
  envelope=Polygon([(6,246),(61,220),(72,126),(124,125),(163,193),(219,190),(270,150),(292,177),(348,148),(410,191),(466,138),(531,138),(541,359),(468,345),(417,332),(354,375),(291,356),(272,410),(143,404),(135,366),(76,398),(57,316),(6,309)])
  gardens=[(303,224,19,19),(364,226,15,13),(193,315,24,13)]
  steps=[(112,266,-10),(213,290,90),(244,317,0),(294,266,55),(459,238,74)]
 region=world(envelope).intersection(land)
 if i==7:
  basin=world(Polygon([(284,352),(339,323),(384,331),(410,323),(451,329),(508,350),(540,368),(538,436),(454,445),(355,438),(289,428)])).buffer(-3).buffer(3)
  channel=world(LineString([(512,411),(585,423),(700,475),(855,593)])).buffer(6)
  harbor=basin.union(channel)
  land=land.difference(harbor);region=region.difference(harbor)
  add(harbor.buffer(1.1),'#91c8ea');add(harbor,water)
 add(region,ground)
 if i==6:
  for j in range(4):
   edge=region.buffer((4-j)*2.1).boundary
   add(edge,'#cfe9d2',1.8,0)
 gaps=[street(line,w) for line,w in roads6]
 for a,b,rx,ry in gardens:
  h=world(scale(Point(a,b).buffer(1),rx,ry)).intersection(region);add(h,park);trail(h.buffer(-1.7).boundary,1.1);gaps.append(h.buffer(1))
 for h in parts(region.difference(unary_union(gaps))):block8(h)
 for a,b,angle in steps:
  for j in range(-4,5):add(world(rotate(box(a-6,b+2*j,a+6,b+2*j+1),angle,origin=(a,b))),'#adbac2',0,3)
 if i==7:
  for a in [317,367,424,488]:
   h=world(LineString([(a,336),(a+8,388),(a+8,414)]))
   add(h,'#c4ccd3',5);trail(h,3.7,1,'#fffcf4')
   add(world(box(a-6,409,a+22,416)),'#e8dbbf')
   for k in [361,381,400]:
    add(world(box(a-6,k-6,a-2,k+6)).buffer(.4),'#f6f5f0')
    add(world(box(a-5,k-4,a-3,k+4)),'#c4ccd3')
  for a,b in [(486,254),(330,309),(149,202)]:
   add(world(box(a-8,b-6,a+8,b+6)),'#dcebd9',0,2)
def precincts8():
 # Campus precinct with two teaching wings, an enclosed garden and a forecourt.
 campus=box(3201,43,3298,163).difference(unary_union([l.buffer(w/2+1) for w,l in new]))
 grounds=campus
 add(campus,'#e5eddf')
 for shape0 in [box(3210,53,3260,65),box(3277,55,3290,141),box(3210,139,3263,151)]:
  g=shape0.intersection(campus)
  if g.area>60:building(g)
 g=box(3222,84,3259,119).intersection(campus)
 add(g,park);trail(g.boundary,2.4)
 trail(LineString([(3201,106),(3268,106),(3268,145)]).intersection(campus),4,0)
 for x0 in [3215,3223,3231,3239,3247,3255,3263]:
  add(Point(x0,128).buffer(2),'#cfe9d2')
 # Research and utility yards use compact halls with service courts.
 for cx,cy in [(3284,209),(3380,318)]:
  yard=box(cx-34,cy-24,cx+34,cy+24).intersection(isle).difference(unary_union([l.buffer(w/2+1) for w,l in new]))
  grounds=grounds.union(yard)
  add(yard,'#eeeae3')
  for dy in [-17,9]:
   building(box(cx-27,cy+dy,cx+26,cy+dy+10).intersection(yard),color='#d1dce4')
  trail(LineString([(cx-30,cy),(cx+37,cy)]).intersection(yard),4.5,1)
 return grounds
