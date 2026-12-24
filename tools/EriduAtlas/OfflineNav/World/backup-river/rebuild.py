import json,re,random,math
from pathlib import Path
from shapely.geometry import Polygon,Point,box,LineString
from shapely.ops import unary_union
from shapely.affinity import rotate
R=random.Random(90)
root=Path(__file__).resolve().parent.parent
old=json.loads((root/'Eridu-vector.v8.3-before-world.json').read_text())
D={k:[] for k in old};D['version']='9.0-world'
W,H=3761,1960
def feature(g,fill,width=0,level=0,kind='land'):
 if g.is_empty:return
 if hasattr(g,'geoms'):
  for q in g.geoms:feature(q,fill,width,level,kind)
  return
 if g.geom_type not in ('Polygon','LineString'):return
 def ring(q):return 'M'+' '.join(f'{x:.1f},{y:.1f}' for x,y in q.coords)
 p=ring(g.exterior)+'Z'+''.join(ring(q)+'Z' for q in g.interiors) if g.geom_type=='Polygon' else ring(g)
 D['paths'].append([p,fill,width,level,0,kind,[round(v,2) for v in g.bounds]])
targets=[(3365,876),(2980,944),(3229,621),(2742,1038),(3179,1429),(2230,1299),(1525,1044),(1800,1110),(255,205),(3040,1350),(2540,1030),(1670,990),(1960,1040),(2640,1160),(3000,804),(3160,964),(3620,900),(2400,1150),(3490,1000),(2360,1250),(3390,738)]
holes=[(2296,365,283),(372,452,145),(1380,1326,123),(3185,1634,124),(1925,661,57),(3140,518,66),(3412,503,124),(3306,681,38),(3531,749,28),(2794,1106,23),(2191,1448,75)]
names=D['names']=old['names']
places=dict(zip(names,targets))
places.update({'布亚斯特城区':(255,205),'管制区·布亚斯特':(471,381),'宁息屿':(217,651),'维尔乌姆城区':(586,624),'航天城':(1387,1274),'斯科特哨站':(2879,547),'星环':(2915,811),'热望角':(3188,1009),'HAND总部':(2618,1409),'奥蒙德研究站':(3185,1583),'绮梦度假村':(2189,1617)})
major={'罗斯凯利法':(255,120),'斯卡莫空洞':(350,620),'零号空洞':(2310,654),'大裂谷':(2619,680),'卫非地':(1758,1041),'雅努斯区':(2409,1091),'地峡':(2175,1159),'外环地带':(3524,1331),'索恩区':(2141,1769),'莱姆尼安空洞':(1361,1478),'帕帕戈空洞':(3188,1777)}
meta=dict(canvas=[3761,1960],origin='top left, reference pixels',places=places,major=major,holes=holes,inferred=names[7:8]+names[9:],terrain='brightness bands, interpreted relief, not surveyed elevations')
D['worldLayout']=meta
(root/'World/world-layout.json').write_text(json.dumps(meta,ensure_ascii=False,indent=2))
des=Polygon([(2830,1340),(2920,1210),(3500,1170),(3800,1030),(3800,2000),(3090,2000),(3000,1650)])
# Flat cartography. Relief is used only as a broad footprint, never as elevation bands.
relief=json.loads((root/'World/relief.json').read_text())
land=unary_union([Polygon(q).buffer(0) for v,q in relief if v==18]).buffer(12).buffer(-12)
port_land=Polygon([(2090,1210),(2390,1210),(2435,1300),(2380,1320),(2250,1320),(2170,1300),(2110,1270)])
rose_land=Point(255,205).buffer(145,64)
land=unary_union([land,port_land,rose_land])
feature(land,'ground')
feature(land.intersection(des),'desert')
# Creative coastal completion aligned to the visible port and headland landmarks.
coast=Polygon([(2000,1360),(2110,1310),(2170,1300),(2250,1320),(2380,1320),(2435,1300),(2500,1330),(2560,1430),(2630,1540),(2590,1700),(2400,1800),(2000,1800)])
headwater=Polygon([(3050,1070),(3170,1036),(3220,1015),(3270,1030),(3380,1060),(3500,1060),(3761,1045),(3761,1185),(3450,1190),(3200,1180),(3070,1140)])
coast=coast.buffer(35).buffer(-35).difference(Point(2618,1409).buffer(105)).difference(Point(2189,1617).buffer(65))
headwater=headwater.buffer(18).buffer(-18)
water=unary_union([coast,headwater])
feature(water,'water')
feature(water.boundary,'shore',1.6)
# Riverside green buffer and promenades along the headland.
for pts in [[(3055,1063),(3170,1029),(3220,1008),(3270,1023),(3380,1053),(3500,1053),(3750,1038)],[(2110,1305),(2170,1295),(2250,1315),(2380,1315)]]:
 line=LineString(pts)
 feature(line.buffer(5),'park')
 feature(line,'#ffffff',1.8)
for x,y,r in holes:
 g=Point(x,y).buffer(r,96)
 feature(g,'haze');feature(g,'rim',3)
 for i in range(-int(r),int(r),12):
  feature(LineString([(x-r,y+i*1.42-r),(x+r,y+i*1.42+r)]).intersection(g),'hatch',.8)
centers=[];sc=[]
for i,(x,y,s,w,h) in enumerate(old['zones']):
 a,b=targets[i];k=[.41,.4,.29,.36,.32,.26,.46,.39,.19][i] if i<9 else .23
 centers.append((x+s*w/2,y+s*h/2));sc.append(k)
 D['zones'].append([a-s*k*w/2,b-s*k*h/2,s*k,w,h])
def idx(x,y):
 return min(range(21),key=lambda i:math.dist((x,y),centers[i]))
def mv(x,y,i):
 a,b=targets[i];u,v=centers[i]
 if i==5:
  u,v=1919.6,635.5
  return round(a-(x-u)*sc[i],3),round(b-(y-v)*sc[i],3)
 return round(a+(x-u)*sc[i],3),round(b+(y-v)*sc[i],3)
# Regional cartographic corridors, without routing permissions.
roads=[[6,11,7,12,(2110,1100),17,10,3,1,15,0,16],[5,19,17,13,3,14,2,20,0,18,16],[14,1,(3070,1050),(3100,1170),9,4,(3320,1470),(3420,1620),(3480,1960)],[17,(2310,970),(2430,950),(2580,900),14,(2980,645),(2879,547)],[19,(2480,1330),(2618,1409),(2560,1580),(2390,1660),(2189,1617),(1960,1700),(1790,1890)],[8,(500,255),(590,345),(670,470),(586,624)]]
corridors=[]
for seq in roads:
 pts=[targets[p] if isinstance(p,int) else p for p in seq]
 for _ in range(3):pts=[pts[0]]+[(x*t+a*(1-t),y*t+b*(1-t)) for (x,y),(a,b) in zip(pts,pts[1:]) for t in (.75,.25)]+[pts[-1]]
 line=LineString(pts)
 corridors.append(line)
 for x,y,s,w,h in D['zones']:line=line.difference(box(x,y,x+s*w,y+s*h).buffer(-4))
 feature(line,'#bbc3cc',5);feature(line,'#ffcf79',3.3)
for p,c,w,l,f,t,bb in old['paths']:
 x,y,u,v=bb;a,b=(x+u)/2,(y+v)/2;i=idx(a,b)
 X,Y,s,W,H=old['zones'][i]
 if not X-32<a<X+s*W+32 or not Y-32<b<Y+s*H+32 or max(u-x,v-y)>max(W,H)*s*1.35:continue
 if i==8 and c in ('#91c8ea','#a6d5f3') and max(u-x,v-y)>150:continue
 if not w and c in ('#f6f5f0','#f5f4ef','#eeeae3','#eeeae2') and max(u-x,v-y)>110:continue
 p=re.sub(r'(-?[\d.]+),(-?[\d.]+)',lambda m:','.join(map(str,mv(float(m[1]),float(m[2]),i))),p)
 D['paths'].append([p,c,w*sc[i],max(0,l-1),f,t,[min(mv(x,y,i)[0],mv(u,v,i)[0]),min(mv(x,y,i)[1],mv(u,v,i)[1]),max(mv(x,y,i)[0],mv(u,v,i)[0]),max(mv(x,y,i)[1],mv(u,v,i)[1])]])
# Extend quay fingers south into the harbor without changing inland paths.
for x in (2248,2274,2302):
 feature(box(x,1316,x+5,1345),'quay')
 feature(LineString([(x+2.5,1317),(x+2.5,1343)]),'#ffffff',1)
for p in old['pois']:
 x,y=p['x'],p['y'];i=idx(x,y);X,Y,s,w,h=old['zones'][i]
 if i==6 and math.dist((x,y),(1704.4,31))<42 and p['category'] in ('餐饮','商店','医疗'):continue
 if p['category'] in ('地铁','地区') or p.get('lines') or not X-32<x<X+s*w+32 or not Y-32<y<Y+s*h+32:continue
 a,b=mv(x,y,i);D['pois'].append(dict(p,x=a,y=b))
for x,y,*r in old['marks']:D['marks'].append([*mv(x,y,idx(x,y)),*r])
for n,(x,y) in {**major,**places}.items():
 D['pois'].append(dict(name=n,x=x,y=y,id='world-'+n,area=n,category='地区',basis='inferred' if n in meta['inferred'] else 'map',guide=n+' · 新艾利都全域地图',address=n,phone='—',hours='—'))
from enrich import enrich
enrich(D,feature,corridors,water,holes,D['zones'],R)
(root/'Eridu-world.json').write_text(json.dumps(D,ensure_ascii=False,separators=(',',':')))
print(len(D['paths']),len(D['pois']))
