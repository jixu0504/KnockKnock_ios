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
   # Consume the original random draw, keeping unrelated parcels stable.
   r=rng.random()
   a,b,U,V=h.bounds;dx=U-a;dy=V-b
   def rect(l,t,r,bottom):return box(a+l*dx,b+t*dy,a+r*dx,b+bottom*dy)
   if r<.17:cut=rect(.56,.53,1.1,1.1)
   elif r<.34:cut=rect(.31,-.1,.69,.45)
   elif r<.47:cut=rect(.24,.32,.76,.68) if min(dx,dy)>18 else rect(-.1,.35,.29,.65)
   elif r<.60:cut=rect(-.1,.42,.29,1.1).union(rect(.71,.42,1.1,1.1))
   elif r<.72:cut=rect(-.1,-.1,.33,.33).union(rect(.67,.67,1.1,1.1))
   elif r<.84:cut=rect(.45,-.1,.55,1.1) if dx>dy else rect(-.1,.45,1.1,.55)
   else:cut=Polygon()
   choice=h.difference(rotate(cut,90*(int(abs(a*7+b*11))%4),origin=((a+U)/2,(b+V)/2)))
   if choice.area>.49*h.area and all(t.area>50 for t in parts(choice)):h=choice
  building(h.buffer(-.8).buffer(.8,quad_segs=1))
def quarter(i):
 global land
 def world(g):return local(g)
 def street(pts,width):
  l=world(LineString(pts));trail(l,width*s,0);return l.buffer(width*s/2+1)
 if i==6:
  # Reference pixel coordinates from 6.png. Keep the central void and the north ridge.
  roads6=[]
  def way(w,*p):roads6.append((list(p),w))
  way(16,(113,139),(153,108),(185,89),(207,122),(241,103),(276,86),(300,89),(338,82),(387,95),(412,105),(466,118),(515,130),(552,137),(585,150))
  way(13,(185,89),(166,49),(184,37),(242,11),(266,37))
  way(10,(153,108),(164,91),(139,49))
  way(12,(338,82),(364,25))
  way(13,(466,118),(483,58))
  way(10,(552,137),(560,100))
  way(10,(585,150),(581,170))
  way(29,(387,95),(399,119),(377,200),(358,236),(309,286),(250,292),(204,290))
  way(24,(377,200),(390,221),(375,262),(358,236))
  way(20,(113,139),(130,186),(137,254),(179,254),(204,290),(207,392),(202,433),(183,443),(183,493),(166,517))
  way(22,(207,122),(211,190),(218,254),(204,290))
  way(10,(211,190),(222,164),(272,164),(280,145),(261,113))
  way(15,(130,186),(166,193))
  way(15,(137,254),(173,281),(204,290))
  way(22,(309,286),(309,326),(328,327),(344,327),(344,387),(282,392),(207,392))
  way(12,(250,292),(250,326),(282,326),(309,326))
  way(13,(282,326),(282,392),(256,400),(256,437))
  for yy in [327,352,376]:way(12,(344,yy),(386,yy))
  way(18,(344,387),(378,399),(378,418))
  way(13,(207,392),(138,389),(129,356),(160,365),(207,365))
  way(12,(207,365),(181,340),(140,325))
  way(13,(202,433),(134,441))
  way(9,(29,472),(56,442),(63,408),(90,412),(100,343))
  way(7,(90,412),(116,391),(138,389))
  way(9,(0,262),(110,262),(137,254))
  way(8,(585,150),(605,130),(640,130))
  way(8,(328,225),(358,236))
  envelope=Polygon([(29,464),(62,334),(134,316),(111,255),(94,133),(129,105),(143,20),(247,0),(282,34),(332,51),(385,4),(395,68),(464,75),(498,25),(521,78),(597,90),(602,188),(472,165),(423,170),(412,271),(410,427),(351,431),(322,397),(247,429),(221,522),(170,520),(166,439),(72,433)])
  steps=[(377,200,12),(328,327,90),(250,292,90),(85,367,10)]
  gardens=[(286,211,44,34),(173,223,21,16),(314,356,11,15)]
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
 if i==6:
  precinct=world(Polygon([(333,35),(427,35),(431,126),(407,200),(349,200),(357,136),(330,107)]))
  add(precinct.difference(unary_union(gaps)),'#dcebd9');gaps.append(precinct)
  for a,b,u,v in [(346,114,368,130),(370,109,377,138),(419,119,425,145),(360,157,370,179),(409,153,415,174)]:
   building(world(box(a,b,u,v)))
  for a,b,rx,ry in [(387,95,21,11),(399,131,19,27),(204,290,36,32),(581,162,12,15),(375,262,14,13)]:
   plaza=world(box(a-rx,b-ry,a+rx,b+ry).buffer(3))
   add(plaza,'#fffcf4');gaps.append(plaza.buffer(.7))
  for a,b,u,v in [(365,56,400,75),(354,61,362,78),(402,61,412,78),(564,175,593,187)]:
   wing=world(box(a,b,u,v));building(wing);gaps.append(wing.buffer(1))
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
