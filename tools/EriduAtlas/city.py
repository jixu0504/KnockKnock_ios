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
# pedestrian crossings
for x,y,angles in [(1380,740,[184,277,34,142]),(950,700,[180,270,5,90]),(830,1210,[0,90,180,270]),(1070,1200,[0,90,180,297]),(1860,870,[0,90,180,270]),(675,700,[180,230,0,90]),(1570,870,[0,118,214,304]),(2030,870,[0,90,180,270]),(958,1100,[0,90,180,270])]:
 for angle in angles:
  a=math.radians(angle);u,v=math.cos(a),math.sin(a)
  for k in range(-10,11,4):
   t=37 if x==1380 else 23
   line([(x+i*u-k*v,y+i*v+k*u) for i in (t,t+9)],cream,2)
# pier
for x,y in [(1730,397),(1920,423)]:
 for k,c in [(30,ink),(25,'#c4bba0'),(19,'#736d60')]:
  line([(x,672),(x,y)],c,k)
  for i in range(3):line([(x-66,y+29+i*73),(x+66,y+29+i*73)],c,k-7)
 for i in range(3):
  for j in [-1,1]:
   a=x+j*42;b=y+6+i*73
   poly([(a-29,b),(a-17,b-7),(a+22,b-7),(a+22,b+7),(a-17,b+7)],'#dcdad0');rect(a-9,b-5,a+13,b+4,'#566474')
rect(1660,650,2010,711,'#90948b')
for i in range(13):
 for j in range(3):
  x=1668+i*26;y=659+15*j
  if abs(x-1860)>20:rect(x,y,x+21,y+10,ink);rect(x+1,y+1,x+20,y+8,pick(['#c97348','#2e6571','#a4b9ac','#ac9148']))
for x in [1695,1810,1960]:
 dot(x,670,10,ink);line([(x,670),(x-29,632)],ink,9);line([(x,670),(x-29,632)],'#ffbf42',5)
# ballet
for w,c in [(78,ink),(74,'#b6b7a9'),(69,'#787d80')]:
 line([(1400,496),(1400,397)],c,w)
 poly([(1400+math.sin(math.pi*(i+.5)/4)*w,392+math.cos(math.pi*(i+.5)/4)*w) for i in range(8)],c)
for r,c in [(42,'#a1a599'),(31,'#353b43'),(24,'#64777c'),(16,ink),(10,'#ffd866')]:dot(1400,392,r,c)
for x in [1308,1450]:
 house(box(x,440,x+43,502))
 for i in range(5):line([(x,508+i*3),(x+43,508+i*3)],cream,1)
# worksite
rect(398,724,540,903,ink);rect(401,727,537,900,'#988571')
for i in range(0,130,12):line([(402+i,736),(409+i,727)],'#f7c246',5)
for i in range(5):rect(432+i*4,764+i*4,529-i*4,861-i*4,['#54483e','#866e55','#524b45','#84634e','#373739'][i])
for x in [406,447,488]:house(box(x,873,x+37,896))
for i in range(8):rect(408,753+i*13,425,762+i*13,'#414446')
dot(436,782,12,ink);line([(419,770),(505,834)],ink,12);line([(419,770),(505,834)],'#ffbb2b',7)
for i in range(9):dot(428+i*8,777+i*6,2,ink)
# civic compound
for g in [Polygon([(1295,849),(1381,780),(1420,840),(1386,902),(1310,911)]),box(1747,1230,1838,1376)]:
 fill(g,ink);fill(g.buffer(-2),'#90999a')
house(Polygon([(1310,854),(1377,801),(1390,824),(1328,870)]))
house(box(1347,866,1384,895))
for i in range(7):line([(1315+4*i,883),(1315+4*i,901)],cream,1)
for y in [1260,1339]:
 for r,c in [(28,ink),(26,'#b0bbb7'),(20,'#7f9294'),(16,'#abb0ac'),(6,'#505b65')]:dot(1792,y,r,c)
# sports field
g=LineString([(1100,1461),(1188,1461)])
for r,c in [(48,ink),(45,'#889498'),(40,'#ad6347'),(37,'#edd7b5'),(36,'#aa664c'),(32,'#315f55')]:fill(g.buffer(r),c)
for i in range(10):rect(1097+i*9,1437,1105+i*9,1485,['#548468','#639574'][i%2])
line([(1097,1437),(1187,1437),(1187,1485),(1097,1485),(1097,1437)],cream)
dot(1142,1461,10,cream);dot(1142,1461,9,'#578969');line([(1142,1437),(1142,1485)],cream)
# freight
for x in [1882,1954]:
 for y in [895,953]:
  house(box(x,y,x+54,y+47))
  for j in range(6):line([(x+7+j*8,y+5),(x+7+j*8,y+41)],'#82898b',3)

# bridge
p=[(950,503),(950,438),(1025,363),(1300,190),(1450,100),(1580,100)]
for w,c in [(44,ink),(39,'#ddd4ac'),(34,'#454e56'),(26,'#91989a'),(3,'#393d41')]:line(p,c,w)
for t in [195,220,480,505]:
 x,y=LineString(p).interpolate(t).coords[0]
 for k in [-1,1]:dot(x+k*11,y+k*18,8,ink);dot(x+k*11,y+k*18,5,orange)
# rail
p=[(-30,1000),(142,1000),(304,836),(304,732),(352,684),(538,684),(646,792),(709,881),(709,1290),(758,1339),(1340,1339),(1540,1139),(2030,1139),(2200,1309),(2450,1309)]
for w,c in [(21,ink),(16,'#67707a'),(11,'#202730'),(5,'#95988f'),(3,'#272d33')]:line(p,c,w)
l=LineString(p)
for i in range(0,int(l.length),8):
 a,b=l.interpolate(i).coords[0];x,y=l.interpolate(i+5).coords[0];line([(a+y-b,b-x+a),(a-y+b,b+x-a)],'#a5b0ac',1)
for x,y in [(478,684),(915,1339),(1290,1339),(1810,1139)]:
 rect(x-48,y-15,x+48,y+15,ink);rect(x-43,y-11,x+43,y+11,'#b4bab6');rect(x-41,y-7,x+41,y+7,'#38899a')
 for i in range(7):rect(x-38+i*11,y-4,x-30+i*11,y+4,'#15313e')
# city details
for g in parts(blocks):
 if g.area<1300:continue
 l=g.exterior
 for i in range(8,int(l.length),26):
  a,b=l.interpolate(i).coords[0]
  if 390<a<550 and 720<b<909:continue
  if R.random()<.36:tree(a,b)
for w,l in roads:
 if w<17:continue
 for j in range(55,int(l.length)-50,51):
  if R.random()<.6:continue
  x,y=l.interpolate(j).coords[0];a,b=l.interpolate(j+6).coords[0];k=pick([-1,1])
  line([(x+k*(y-b),y+k*(a-x)),(a+k*(y-b),b+k*(a-x))],pick([cream,ink,orange,'#b7dcde']),4)
# bayside waves
for x,y in [(1150,380),(1550,340),(2110,540),(2260,710),(1950,355),(1250,102)]:
 for j in range(3):line([(x+4*i,y+j*6+2*math.sin(i*1.57)) for i in range(10)],'#69a8af',1.5)
im.save('Terrain.png')
font=glob.glob('/System/Library/AssetsV2/*/*/AssetData/PingFang.ttc')[0]
def txt(x,y,s,size=24,c=cream,edge=0,anchor='mm'):
 d.text(xy((x,y)),s,font=ImageFont.truetype(font,size*S),fill=c,stroke_width=round(edge*S),stroke_fill=ink,anchor=anchor)
def tag(x,y,s,en,n,col=lime):
 w=max(len(s)*34+88,len(en)*12+70)
 x-=w/2
 for dy,c in [(5,col),(0,ink)]:
  poly([(x+12,y-32+dy),(x+w,y-32+dy),(x+w-12,y+32+dy),(x,y+32+dy)],c)
 dot(x+36,y,21,col);txt(x+36,y,n,21,ink)
 txt(x+66,y-11,s,29,cream,0,'lm');txt(x+66,y+16,en,13,col,0,'lm')
tag(183,491,'野火镇','BLAZEWOOD','05',orange)
tag(483,618,'黑雁工地旧址','BRANT STREET','03',orange)
tag(920,1262,'六分街','SIXTH STREET','01')
tag(1306,646,'光映广场','LUMINA SQUARE','02')
tag(1388,274,'芭莱大厦前','BALLET TWINS','04')
tag(1825,781,'厄匹斯港','PORT ELPIS','06','#6be5ec')
tag(1680,71,'澄辉坪','FAILUME HEIGHTS','07','#6be5ec')
tag(2225,214,'映诉湾','SAILUME BAY','08','#6be5ec')
def pin(x,y,t,c=lime):
 poly([(x-13,y-18),(x+13,y-18),(x,y+3)],ink)
 dot(x,y-20,17,ink);dot(x,y-20,12,c);dot(x,y-20,5,ink)
 txt(x+21,y-21,t,18,cream,2.7,'lm')
pin(867,1088,'Random Play');pin(980,1188,'咖啡店');pin(1354,855,'治安局');pin(1400,391,'广场雕像');pin(1860,704,'码头');pin(1780,183,'随便观');pin(159,397,'餐厅',orange)
for x,y in [(478,684),(915,1339),(1290,1339),(1810,1139)]:
 dot(x,y,17,ink);dot(x,y,13,'#59dbe6');txt(x,y,'M',19,ink)
txt(1090,120,'近  海  水  域',32,'#8fcbd1');txt(1090,161,'C O A S T A L    W A T E R S',17,'#82bbc1')
txt(143,819,'外   环',36,'#ffca92',3)
poly([(28,32),(575,32),(537,165),(28,165)],ink)
for i in range(3):poly([(465+26*i,48),(481+26*i,48),(460+26*i,104),(444+26*i,104)],lime)
txt(54,81,'新艾利都',64,cream,0,'lm');txt(55,135,'NEW ERIDU    /    城市全图      02',23,lime,0,'lm')
rect(27,1486,802,1573,ink)
txt(47,1512,'非官方地理推演    /    街区轮廓参考游戏地图，区间道路与建筑为补绘',21,cream,0,'lm')
txt(47,1548,'●  地标       M  轨道站       //  跨海桥与轨道为设想线路       ·  非等比例',19,lime,0,'lm')
im.save('NewEridu.png');im.resize((1440,960),Image.Resampling.LANCZOS).save('overview.jpg',quality=94)
