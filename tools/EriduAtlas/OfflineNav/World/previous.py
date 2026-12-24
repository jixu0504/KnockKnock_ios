import json,re,random,math
from pathlib import Path
from shapely.geometry import Polygon,Point,box,LineString
from shapely.ops import unary_union
from shapely.affinity import rotate
R=random.Random(90)
root=Path('..')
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
def shape(coords,smooth=0):
 q=list(zip(coords[::2],coords[1::2]))
 g=Polygon(q).buffer(0)
 return g.buffer(smooth).buffer(-smooth*1.7).buffer(smooth*.7).simplify(1.5)
def oval(x,y,a,b):
 return rotate(Point(x,y).buffer(1,resolution=60).buffer(0),0) if False else Point(x,y).buffer(1,resolution=60).scale if False else __import__('shapely').affinity.scale(Point(x,y).buffer(1,resolution=60),a,b)
# Full view uses the same left-to-right orientation as the supplied overview.
# Western island, central ridge, main east city, southern outer belt.
rose_land=shape([0,-120,690,-120,820,40,970,108,1050,238,1190,300,1260,450,1200,570,1050,620,990,760,820,806,690,725,560,708,460,620,300,650,130,585,0,620],45)
westland=shape([0,610,210,600,340,696,590,720,780,865,1010,914,1120,1070,1335,1138,1520,1240,1630,1420,1570,1605,1410,1665,1260,1800,1040,1880,740,1810,530,1680,390,1500,170,1370,0,1380],55)
ridge=shape([1250,-110,1780,-100,1950,90,2050,280,2180,410,2330,475,2460,595,2620,590,2740,710,2900,770,3030,730,3120,610,3290,550,3490,540,3761,430,3761,0],65)
eastland=shape([2660,600,2850,560,3050,465,3250,410,3480,430,3761,360,3761,1420,3570,1540,3430,1690,3260,1850,3000,1960,2590,1960,2620,1740,2730,1570,2680,1400,2550,1250,2550,1010,2630,860],45)
southeast=shape([1220,1180,1460,1090,1680,1120,1860,1210,2050,1190,2230,1260,2420,1320,2610,1280,2740,1390,2800,1610,2720,1820,2600,1990,1320,1990,1370,1790,1280,1620],55)
continent=unary_union([rose_land,westland,ridge,eastland,southeast])
# Main coastline and soft cartographic land colors.
feature(continent.buffer(25),'#d2e5eb')
feature(continent.buffer(12),'#b6d9e3')
feature(continent,'#e9ece8')
feature(rose_land,'#d6d0c7')
for g,colors,spacing in [
 (rose_land,['#353844','#393b46','#41434d','#4b4d56','#54565f'],20),
 (westland,['#dbd4c2','#e4ddcc','#ede6d5','#f2ead9','#e9e0ce'],27),
 (ridge,['#d8d9d5','#e1e2de','#e8e9e5','#eff0ec','#e6e7e2'],26),
 (eastland,['#d9ddd8','#e1e5df','#e8ebe4','#eff1eb','#e7eae2'],24),
 (southeast,['#dedbcf','#e7e3d6','#efebdd','#e7e2d4','#d8dfd6'],25)]:
 for i,c in enumerate(colors):feature(g.buffer(-i*spacing),c)
# Coastline and watershed contours.
for cx,cy,a,b,n,base in [
 (2290,350,460,350,11,'#a39caf'),(2580,675,320,220,9,'#9c9c9b'),
 (3220,610,210,115,7,'#b6b3a8'),(670,390,390,260,8,'#8b8b91'),
 (3390,1540,300,210,7,'#b6aa96'),(1530,1480,240,160,6,'#aab0a6')]:
 for i in range(n):
  rx=a-i*18;ry=b-i*14
  if rx>20 and ry>18:feature(oval(cx,cy,rx,ry),'#a7a9aa' if base=='#a39caf' else base,1.1 if i%3==0 else .65,0,'contour')
# Major hollows and craters shown in the overview.
holes=[(2290,350,282,'零号空洞'),(370,450,143,'斯卡莫空洞'),(1375,1325,122,'莱姆尼安空洞'),
       (3180,1640,124,'帕帕戈空洞'),(1930,660,58,''),(3410,510,130,''),(3130,520,65,''),
       (3310,680,38,''),(3530,760,28,''),(2175,1450,75,''),(2785,1110,26,'')]
for x,y,r,n in holes:
 for s,c,w in [(1.11,'#8768c1',.7),(1.06,'#5c4c8d',1.3),(1,'#6c51a0',2.2),(.96,'#7463a5',1.1),(.9,'#777888',.7),(.84,'#888b92',.7),(.77,'#96999d',.5)]:
  feature(Point(x,y).buffer(r*s,resolution=72),c,w,0,'hollow')
# The rift is a long geological divide that separates sparse western terrain from the eastern basin.
rift=LineString([(2425,565),(2520,610),(2605,655),(2680,705),(2760,750),(2820,790),(2890,827),(2965,850),(3030,842)])
for n in range(7):
 feature(rift.buffer(18+n*15,cap_style='round',join_style='round'),['#ada9a4','#bcb8b0','#cac6ba','#d5d0c4','#dbd7cd','#e4e0d7','#e8e5df'][n],.6,0,'rift')
# Irregular desert shelves around Wildfire and the outer ring.
desert=shape([3000,1120,3170,1090,3330,1140,3480,1090,3761,1040,3761,1960,2900,1960,2990,1790,2930,1620,3000,1490,2940,1340],30)
for i,c in enumerate(['#ead1a0','#e1c28a','#d9b77e','#d2ad75','#c9a16a','#e6cb9b']):
 feature(desert.buffer(-i*18),c,0,0,'desert')
# Sinuous dry washes and erosion lines.
for pts in [
 [(3070,1200),(3140,1260),(3105,1340),(3200,1410),(3160,1500),(3260,1580),(3220,1690),(3320,1780),(3290,1900)],
 [(3420,1150),(3370,1230),(3440,1310),(3390,1400),(3470,1500),(3430,1610),(3520,1730),(3490,1870)],
 [(3660,1090),(3600,1200),(3680,1310),(3610,1430),(3700,1530),(3670,1660),(3740,1770)]]:
 feature(LineString(pts),'#b68e61',2.2,1,'wash')
# Explicit transport corridors only as light world-map arteries.
highways=[
 [(600,305),(820,360),(1010,470),(1180,570),(1420,654),(1660,680),(1880,660),(2070,520),(2290,350)],
 [(1100,950),(1320,1020),(1540,1050),(1780,1020),(2010,960),(2220,890),(2450,850),(2640,860),(2820,900),(3000,920),(3220,895),(3430,870),(3660,850)],
 [(1775,690),(1910,760),(2050,835),(2200,900),(2400,850),(2580,810),(2760,780),(2940,760)],
 [(3555,630),(3550,770),(3510,880),(3500,1000),(3550,1100),(3630,1220),(3570,1390),(3540,1570),(3570,1760)],
 [(2360,100),(2460,250),(2550,400),(2680,510),(2800,560),(2920,650)],
 [(2200,1200),(2350,1280),(2500,1390),(2610,1510),(2690,1670),(2660,1850)],
 [(3180,1020),(3250,1120),(3330,1210),(3410,1300),(3500,1400),(3580,1500)]]
for pts in highways:
 line=LineString(pts).difference(unary_union([Point(x,y).buffer(r+28) for x,y,r,n in holes]))
 feature(line.buffer(11,cap_style='round',join_style='round'),'#bfc6c9')
 feature(line.buffer(7,cap_style='round',join_style='round'),'#f8f5ed')
# District anchors are traced to the relative positions in the supplied overview.
targets=[(3500,1110),(3360,1060),(3520,640),(1750,690),(3510,1740),(1450,770),(2360,80),(2790,115),(385,220),
         (3170,1330),(3280,1510),(3085,1245),(3040,1630),(3340,1460),(3410,1320),(3500,1630),
         (3540,850),(3430,1260),(3580,1810),(3600,990),(3510,1480)]
targetLabels=['六分街','光映广场','黑雁工地旧址','芭莱大厦前','野火镇','厄匹斯港','澄辉坪','映诉湾','罗斯凯利法',
              '西风车场','杏林南苑','纸鸢坊','榆树坡','南堤剧场区','鲜集南市','铜帆里','东岬船厂','双湾新街','赤陶园','白沙埠','星轨社区']
# Source windows associate each existing detail cluster with its destination. The image interiors remain intact.
source=old['zones']
sourceCenters=[]
for i,z in enumerate(source):
 x,y,s,w,h=z
 sourceCenters.append((x+s*w/2,y+s*h/2))
def nearest(x,y):
 return min(range(len(sourceCenters)),key=lambda i:(x-sourceCenters[i][0])**2+(y-sourceCenters[i][1])**2)
trans=[]
for i,z in enumerate(source):
 x,y,s,w,h=z
 tx,ty=targets[i]
 trans.append((tx-(x+s*w/2),ty-(y+s*h/2)))
def move(x,y,index=None):
 i=nearest(x,y) if index is None else index
 dx,dy=trans[i]
 return x+dx,y+dy
def transform_path(item,i):
 p,c,w,l,f,t,bb=item
 dx,dy=trans[i]
 p=re.sub(r'(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)',lambda m:f'{float(m[1])+dx:.2f},{float(m[2])+dy:.2f}',p)
 return [p,c,w,l,f,t,[bb[0]+dx,bb[1]+dy,bb[2]+dx,bb[3]+dy]]
# Reinsert only local detail geometry. Large pre-existing urban backdrop was the source of the incorrect full-city grid.
for item in old['paths']:
 x1,y1,x2,y2=item[6];cx=(x1+x2)/2;cy=(y1+y2)/2;i=nearest(cx,cy)
 z=source[i];sx,sy,scale0,ww,hh=z
 if item[5] in ('inferred','median') or x2-x1>340 or y2-y1>340:continue
 margin=70
 if not (sx-margin<=cx<=sx+scale0*ww+margin and sy-margin<=cy<=sy+scale0*hh+margin):continue
 D['paths'].append(transform_path(item,i))
# Translate district image rectangles without altering image content scale.
for i,z in enumerate(source):
 x,y,s,w,h=z;dx,dy=trans[i]
 D['zones'].append([x+dx,y+dy,s,w,h])
 D['names'].append(targetLabels[i])
# Relocate every POI consistently with its source neighborhood or named district.
zoneByName={n:i for i,n in enumerate(targetLabels)}
oldNameToIndex={n:i for i,n in enumerate(old['names'])}
for p in old['pois']:
 q=dict(p)
 name=q.get('area')
 i=zoneByName.get(name)
 if i is None and name in oldNameToIndex:i=oldNameToIndex[name]
 if i is None:i=nearest(q['x'],q['y'])
 q['x'],q['y']=move(q['x'],q['y'],i)
 D['pois'].append(q)
# Keep neighborhoods, local map labels and POI pins anchored to their source map locations.
for field in ('labels','marks','streetLabels','neighborhoods'):
 for row in old[field]:
  if field=='labels':
   x,y,*rest=row
   if len(rest)>1 and rest[1]=='area':continue
   i=nearest(x,y);xx,yy=move(x,y,i);D[field].append([xx,yy,*rest])
  elif field=='marks':
   x,y,*rest=row;i=nearest(x,y);xx,yy=move(x,y,i);D[field].append([xx,yy,*rest])
  elif field=='streetLabels':
   x,y,*rest=row;i=nearest(x,y);xx,yy=move(x,y,i);D[field].append([xx,yy,*rest])
  else:
   x,y,*rest=row;i=nearest(x,y);xx,yy=move(x,y,i);D[field].append([xx,yy,*rest])
# World headings and district labels are explicitly separated from invented POI detail.
for i,(x,y) in enumerate(targets[:9]):
 name=targetLabels[i]
 if i==8:name='罗斯凯利法'
 D['labels'].append([x,y,name,'area',0,None])
for x,y,name in [(345,200,'罗斯凯利法'),(2290,350,'零号空洞'),(2550,678,'大裂谷'),(370,450,'斯卡莫空洞'),
                 (1375,1325,'莱姆尼安空洞'),(3180,1640,'帕帕戈空洞'),(1520,1100,'地峡'),(1850,1070,'雅努斯区'),
                 (2250,1200,'索恩区'),(2820,680,'星环'),(3410,590,'黑雁工地旧址'),(3570,1760,'野火镇'),
                 (1200,700,'布亚斯特城区'),(750,800,'维尔乌姆城区'),(500,300,'宁息屿')]:
 D['labels'].append([x,y,name,'area',0,None])
# Preserve area as a searchable map POI when labels have no corresponding record.
for x,y,name in [(345,200,'罗斯凯利法'),(2290,350,'零号空洞'),(2550,678,'大裂谷'),(1850,1070,'雅努斯区'),
                 (2250,1200,'索恩区'),(2820,680,'星环'),(500,300,'宁息屿'),(750,800,'维尔乌姆城区')]:
 if not any(p['name']==name for p in D['pois']):
  D['pois'].append(dict(id='world-'+str(len(D['pois'])),name=name,x=x,y=y,area=name,category='地区',basis='inferred',guide='根据俯瞰图与公开地图资料整理的区域位置。'))
# Compress and reconstruct four purely visual transit lines from the new macro corridors.
D['metro']=old['metro']
for line in D['metro']:
 # Map every station via the nearest original district, preserving order and line identity.
 for st in line['stations']:
  i=nearest(st['x'],st['y']);st['x'],st['y']=move(st['x'],st['y'],i)
 line['points']=[[move(x,y)[0],move(x,y)[1]] for x,y in line.get('points',[])]
D['worldLayout']={'source':'user-provided panoramic map, public sources and inferred filling','orientation':'matches reference left-west/right-east','canvas':[W,H],'districtTargets':dict(zip(targetLabels,targets))}
(root/'Eridu-world.json').write_text(json.dumps(D,ensure_ascii=False,separators=(',',':')))
print('written',len(D['paths']),'paths,',len(D['pois']),'places',len(D['zones']),'zones')
