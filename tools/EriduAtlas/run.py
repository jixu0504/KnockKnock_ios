from PIL import Image,ImageDraw,ImageFont
import math,random,glob,sys
from shapely.geometry import Polygon,LineString,box,Point
from shapely.ops import unary_union,split
from shapely.affinity import rotate
R=random.Random(33);pick=R.choice
S=int(sys.argv[1]);W,H=2400,1600
im=Image.new('RGB',(W*S,H*S),'#164451');d=ImageDraw.Draw(im)
def xy(p):return tuple(round(t*S) for t in p)
def line(p,c,w=1):d.line([xy(t) for t in p],c,max(1,round(w*S)),joint='curve')
def poly(p,c):d.polygon([xy(t) for t in p],c)
def rect(x,y,u,v,c):d.rectangle((xy((x,y)),xy((u,v))),c)
def dot(x,y,r,c):d.ellipse((xy((x-r,y-r)),xy((x+r,y+r))),c)
def parts(g):
 if g.is_empty:return
 if g.geom_type=='Polygon':yield g
 elif hasattr(g,'geoms'):
  for h in g.geoms:yield from parts(h)
def fill(g,c):
 for a in parts(g):poly(a.exterior.coords,c)
ink='#101419';lime='#d7ff39';cream='#f5f2dd';orange='#ff8441'
for x in range(0,W,40):line([(x,0),(x,H)],'#20505d',.7)
for y in range(0,H,40):line([(0,y),(W,y)],'#20505d',.7)
for i in range(3100):
 x=R.randrange(W);y=R.randrange(H);line([(x,y),(x+R.randrange(3,23),y)],pick(['#276673','#1d5966','#123b47']),1)
coast=Polygon([(-50,-50),(745,-50),(805,235),(860,325),(1050,470),(1410,470),(1650,650),(2020,650),(2220,875),(2450,905),(2450,1700),(-50,1700)])
pen=Polygon([(1460,-50),(1500,126),(1590,216),(1770,216),(1860,305),(2100,305),(2250,455),(2450,455),(2450,-50)])
land=coast.union(pen)
for b,c in [(51,'#1a5360'),(49,'#216070'),(30,'#277183'),(15,'#378693'),(6,ink),(3,'#abbab1'),(0,'#535b61')]:fill(land.buffer(b),c)
des=Polygon([(-10,-10),(570,-10),(555,240),(500,430),(370,645),(395,890),(310,1190),(150,1410),(126,1620),(-10,1620)])
fill(des,'#805342')
for i in range(40):
 for a in parts(des.buffer(-i*10)):
  line(a.exterior.coords,'#99684d' if i%4 else '#bc8159',1.4)
for i in range(120):
 x=R.randrange(570);y=R.randrange(H)
 if des.contains(Point(x,y).buffer(32)):
  b=rotate(box(x,y,x+R.randrange(4,28),y+R.randrange(3,15)),R.randrange(180));fill(b.buffer(2),'#704435');fill(b,pick(['#ab7954','#916043']))
roads=[]
def rd(w,*p):roads.append((w,LineString(p)))
rd(34,(-20,320),(210,320),(374,360),(490,485),(675,700),(950,700),(1160,720),(1380,740),(1570,870),(2180,870),(2420,1090))
rd(27,(1070,1620),(1070,1200),(1120,1100),(1240,1100),(1310,1030),(1260,835),(1380,740),(1398,535),(1410,470))
rd(24,(830,1620),(830,1010),(950,890),(950,503),(764,333),(710,0))
rd(24,(160,1620),(405,1340),(630,1210),(830,1210),(1070,1200),(1490,1200),(1730,1030),(2070,1030),(2420,1390))
rd(24,(1510,1630),(1510,1400),(1490,1200),(1510,980),(1570,870),(1660,735),(2030,735),(2180,870))
rd(26,(1860,1620),(1860,870),(1860,680))
rd(19,(710,0),(622,130),(605,332),(490,485),(380,705),(380,925),(265,1195),(105,1390),(-20,1420))
rd(19,(605,332),(765,333))
rd(18,(950,503),(1040,535),(1398,535),(1660,735))
rd(16,(490,485),(748,485),(950,503))
rd(17,(380,925),(560,925),(650,1010),(830,1010),(1070,1010),(1160,920),(1282,920))
rd(18,(380,705),(675,700),(675,1210))
rd(17,(405,1340),(595,1400),(1070,1400),(1510,1400),(1860,1400),(2200,1400),(2410,1580))
rd(14,(520,1630),(595,1400),(630,1210),(554,1110),(560,925),(560,704))
rd(14,(747,485),(755,700),(755,1080),(675,1080))
rd(15,(830,1100),(1120,1100))
rd(12,(830,1280),(1070,1280))
rd(12,(958,1010),(958,1100),(958,1400))
rd(12,(830,1150),(958,1150))
rd(14,(1070,1010),(1060,830),(1010,700),(1040,535))
rd(14,(950,890),(1260,835))
rd(16,(1160,720),(1170,535))
rd(13,(1300,535),(1288,731))
rd(14,(1310,1030),(1510,980),(1730,1030),(1730,1400))
rd(14,(1380,740),(1450,856),(1400,1008),(1400,1200))
rd(15,(1570,870),(1570,1139))
rd(12,(675,840),(950,840))
rd(13,(435,925),(435,1150),(554,1110),(675,1110))
rd(15,(265,1195),(435,1150),(405,1340))
rd(18,(630,1210),(630,1630))
for x in [1220,1350,1650,2030,2200,2330]:rd(13,(x,1620),(x,1200 if x<1500 else 1030 if x<2100 else 1290))
rd(15,(1860,1210),(2200,1210),(2420,1140))
rd(15,(2030,735),(2030,1030))
rd(16,(2200,1400),(2200,1210),(2290,980))
rd(14,(1660,735),(1660,870))
rd(12,(1770,735),(1770,870))
rd(13,(830,1520),(1860,1520))
rd(14,(1730,1200),(1860,1200))
rd(18,(1550,-20),(1580,100),(1660,164),(1810,164),(1900,247),(2090,247),(2240,390),(2430,390))
rd(19,(1740,-20),(1720,100),(1810,164),(1940,90),(2430,90))
rd(14,(1580,100),(1720,100))
rd(15,(1940,90),(1900,247))
rd(16,(2090,247),(2140,90),(2140,-20))
rd(13,(2240,390),(2270,90))
rd(14,(2130,285),(2420,285))
rd(12,(2350,90),(2350,390))
rd(12,(50,320),(90,430),(295,430),(374,360))
rd(12,(90,430),(55,565),(270,565),(295,430))
rd(12,(210,320),(195,430),(195,565))
town=box(48,332,300,576).buffer(15)
blocks=land.buffer(-12).difference(des.difference(town)).difference(unary_union([l.buffer(w/2+4) for w,l in roads]))
def tree(x,y):
 dot(x+1,y+2,5,'#233333');dot(x,y,4,pick(['#59816a','#719174','#487967']));dot(x-1,y-1,2,'#829879')
def house(g):
 if g.area<90:return
 x,y,u,v=g.bounds
 if min(u-x,v-y)<6:return
 fill(g.buffer(1.4),ink);fill(g,pick(['#353c46','#303844','#404753','#414952','#353d48','#293442']))
 line(g.exterior.coords,'#747d82',.9)
 if g.area>410:
  fill(g.buffer(-3),'#242d37');fill(g.buffer(-4),pick(['#46505c','#39424c','#505863','#303b48']))
  for i in range(min(6,int(g.area/520))):
   a=R.uniform(x,u);b=R.uniform(y,v)
   if g.contains(Point(a,b).buffer(8)):
    rect(a-4,b-3,a+4,b+3,ink);rect(a-4,b-4,a+3,b+1,'#79818a')
def subdiv(g):
 if g.area<130:return
 x,y,u,v=g.bounds
 if g.area< R.randrange(1050,3400) or max(u-x,v-y)<42:
  for h in parts(g.buffer(-2,join_style=2)):house(h)
  return
 k=R.uniform(.37,.63);a=x+k*(u-x);b=y+k*(v-y)
 l=LineString([(a,y-1),(a,v+1)] if u-x>v-y else [(x-1,b),(u+1,b)])
 for h in split(g,l).geoms:subdiv(h)
for g in parts(blocks):
 fill(g,'#899196');fill(g.buffer(-2),'#646d72')
 x,y,u,v=g.bounds
 if g.area>4400 and R.random()<.12:
  fill(g.buffer(-4),'#375b51')
  for j in range(int(g.area/94)):
   a=R.uniform(x,u);b=R.uniform(y,v)
   if g.contains(Point(a,b).buffer(5)):tree(a,b)
 else:
  for h in parts(g.buffer(-5)):subdiv(h)
for off,c in [(5,ink),(3,'#c4c6b9'),(1,'#414850'),(0,'#858d90')]:
 for w,l in roads:line(l.coords,c,w+off*2)
for w,l in roads:
 for j in range(10,int(l.length)-10,16):
  line([l.interpolate(i).coords[0] for i in (j,j+7)],'#e6d694' if w>=20 else '#b8bdbc',1.3)
 if w>=20:
  for s in [1,-1]:
   h=l.offset_curve(s*(w/2-3))
   if h.geom_type=='LineString':line(h.coords,'#d6d9cc',1)
im.resize((1200,800)).save('city.jpg',quality=92)
