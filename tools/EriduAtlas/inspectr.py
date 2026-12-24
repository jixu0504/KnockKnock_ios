from shapely.affinity import rotate
import json,cv2,base64,math,random
from shapely.geometry import Polygon,LineString,box,Point
from shapely.ops import unary_union,split
from shapely.affinity import translate,scale
from PIL import Image
M=json.load(open('map'))['maps'][:8]
names='六分街 光映广场 黑雁工地旧址 芭莱大厦前 野火镇 厄匹斯港 澄辉坪 映诉湾'.split()
zones=[[750,1020,.5,540,540],[1220,634,.53,603,540],[387,724,.42,620,535],[1274,346,.4,593,540],[43,287,.67,446,540],[1600,407,.68,620,431],[1550,-5,.4,620,535],[2080,95,.42,620,535]]
data=[];labels=[];images=[];marks=[]
exec(open('city.py').read().split('for x in range(0,W,40)')[0].split('im=')[0].replace('S=int(sys.argv[1]);',''))
src=open('city.py').read()
exec(src[src.index('def parts'):src.index('def fill')])
exec(src[src.index('coast='):src.index('for b,c')])
exec(src[src.index('des='):src.index('fill(des')])
exec(src[src.index('roads=[]'):src.index('town=')])
def fmt(n):return str(round(float(n),3)).rstrip('0').rstrip('.')
def path(p):return 'M'+' '.join(fmt(x)+','+fmt(y) for x,y in p)
def add(g,c,w=0,z=0,fl=0,kind=''):
 if g.is_empty:return
 if g.geom_type.startswith('Multi') or g.geom_type=='GeometryCollection':
  for h in g.geoms:add(h,c,w,z,fl,kind)
  return
 if g.geom_type=='Polygon':s=''.join(path(a.coords)+'Z' for a in [g.exterior,*g.interiors])
 elif g.geom_type in ['LineString','LinearRing']:s=path(g.coords)
 else:return
 data.append([s,c,round(w,3),z,fl,kind,[round(f,2) for f in g.bounds]])
water='#a6d5f3';ground='#f5f4ef';roof='#e0e3e7';border='#bbc3cc';park='#c9e7cb';sand='#f4e5c9';high='#ffce76';white='#ffffff'
add(land.buffer(5), '#84c1eb');add(land,ground);add(des,sand)
for i in range(10,260,21):add(des.buffer(-i),'#e9d6b7',.8)
areas=[box(x,y,x+s*w,y+s*h) for x,y,s,w,h in zones]
limits=unary_union(areas)
# extend local street axes beyond reference extent
rd(12,(859,975),(859,1330),(830,1400))
rd(10,(750,1168),(675,1168))
rd(10,(1020,1118),(1092,1118))
rd(12,(1220,733),(1160,720))
rd(29,(1540,756),(1570,783),(1620,799),(1660,799))
rd(12,(1385,634),(1398,535))
rd(16,(1511,529),(1550,650))
rd(14,(1600,649),(1560,650),(1550,650))
rd(15,(0,320),(43,315))
rd(13,(342,320),(374,360))
rd(15,(0,636),(342,636),(443,555))
rd(19,(950,503),(950,438),(1025,363),(1300,190),(1450,100),(1550,100))
rd(12,(1790,43),(1880,80),(1940,90))
rd(12,(2010,247),(2080,211))
# replace earlier alignments that would stop at walls
ar=[]
for w,l in roads:
 h=l.difference(limits.buffer(w/2*.15))
 for r in getattr(h,'geoms',[h]):
  if r.length>6:ar.append((w,r))
town=areas[4]
blocks=land.buffer(-6).difference(des).difference(limits.buffer(2)).difference(unary_union([l.buffer(w/2+2.5) for w,l in ar]))
for i,A in enumerate(areas):
 print(i)
 for w,l in ar:
  for e in [0,-1]:
   if A.distance(Point(l.coords[e]))<8:print(w,tuple(round(t) for t in l.coords[e]),tuple(round(t) for t in l.coords[e-1 if e<0 else 1]))
