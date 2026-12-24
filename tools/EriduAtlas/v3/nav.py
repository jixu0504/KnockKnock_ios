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
# edge streets and inferred approaches
rd(22,(675,1210),(731,1210),(738,1302),(1033,1302),(1033,1185),(1070,1185))
rd(15,(740,1210),(740,1008),(1032,1008),(1032,1201))
rd(16,(1212,733),(1212,929),(1549,929),(1549,755))
rd(14,(1212,733),(1212,624),(1549,624),(1549,755))
rd(14,(380,705),(380,956),(594,956),(655,893),(655,705))
rd(10,(434,956),(434,898))
rd(12,(655,893),(606,893))
rd(12,(395,704),(655,704))
rd(12,(1287,529),(1287,575),(1445,575),(1500,529))
rd(16,(1485,529),(1518,529))
rd(16,(1550,650),(1583,705),(1650,715),(1860,715))
rd(14,(1860,715),(1920,680))
rd(14,(1550,100),(1565,100),(1601,65))
rd(12,(1798,164),(1806,55),(1798,55))
rd(12,(2080,211),(2080,247),(2150,247),(2200,328),(2348,328),(2348,90))
rd(15,(2348,180),(2410,180))
rd(12,(342,557),(443,555))
rd(14,(342,320),(356,320),(356,397),(374,360))
rd(14,(342,322),(342,353))
rd(20,(1550,770),(1580,790),(1660,790),(1660,870))

ar=[]
for w,l in roads:
 h=l.difference(limits.buffer(w/2*.15))
 for r in getattr(h,'geoms',[h]):
  if r.length>6:
   pts=list(r.coords)
   for idx in (0,-1):
    a,b=pts[idx]
    if w==24 and 746<a<752 and 1200<b<1220:pts[idx]=(739,1210)
    if w==24 and 1019<a<1026 and 1195<b<1210:pts[idx]=(1033,1201)
    if w==24 and 825<a<835 and 1288<b<1296:pts[idx]=(830,1302)
    if w==24 and 825<a<835 and 1014<b<1021:pts[idx]=(830,1008)
    if w==27 and 1280<a<1290 and 915<b<925:pts[idx]=(1285,929)
   if LineString(pts).length>5:ar.append((w,LineString(pts)))
town=areas[4]
blocks=land.buffer(-6).difference(des).difference(limits.buffer(2)).difference(unary_union([l.buffer(w/2+2.5) for w,l in ar]))
def building(g,z=0,fl=0,color=roof):
 if g.area<.01:return
 add(g,color,0,z,fl,'building');add(g,border,.28 if not z else .17,max(2,z),fl)
def lots(g):
 if g.area<40:return
 x,y,u,v=g.bounds
 if g.area<R.randrange(700,2150) or max(u-x,v-y)<33:
  a=g.buffer(-2.3,join_style=2)
  if a.area>28:building(a,0)
  return
 t=R.uniform(.35,.65);a=x+(u-x)*t;b=y+(v-y)*t
 l=LineString([(a,y-2),(a,v+2)] if u-x>v-y else [(x-2,b),(u+2,b)])
 for h in split(g,l).geoms:lots(h)
for g in parts(blocks):
 if g.area>4000 and R.random()<.14:
  add(g,park);x,y,u,v=g.bounds
  for p in [[(x,y),(u,v)],[(x,v),(u,y)]]:add(LineString(p).intersection(g),white,1.7,2)
 else:lots(g)
for i in [0,1,2]:
 for w,l in sorted(ar,key=lambda a:a[0]):
  col=high if w>=24 else white
  if i==0:add(l,'#d7b475' if w>=24 else '#d1d6da',w*.67+1.35,0,0,'inferred')
  if i==1:add(l,col,w*.67,0,0,'inferred')
  if i==2 and w>=20:add(l,'#fff6dd',.7,2,0,'median')
def local(g):
 return translate(scale(g,s,s,origin=(0,0)),x,y)
def shape(g,c,w=0,z=0,f=0,k=''):add(local(g),c,w*s,z,f,k)
def route(p,w=6,c=white,z=0,f=0,k='path'):
 g=LineString(p);shape(g,'#d2d6da',w+1.5,z,f,k);shape(g,c,w,z,f,k)
def lab(a,b,t,k='poi',z=2,f=0):labels.append([x+a*s,y+b*s,t,k,z,f])
def vector(mask,c,fl,cut=20):
 cs,hs=cv2.findContours(mask.astype('uint8'),cv2.RETR_CCOMP,cv2.CHAIN_APPROX_SIMPLE)
 def ring(a):return cv2.approxPolyDP(a,1.2,True).reshape(-1,2)
 for j,h in enumerate(hs[0]):
  if h[3]!=-1 or cv2.contourArea(cs[j])<cut:continue
  holes=[];k=h[2]
  while k>=0:
   if cv2.contourArea(cs[k])>(8000 if i==0 else 26) and len(ring(cs[k]))>=3:holes.append(ring(cs[k]))
   k=hs[0,k][0]
  if len(ring(cs[j]))<3:continue
  g=scale(Polygon(ring(cs[j]),holes).buffer(0),w/img.shape[1],hgt/img.shape[0],origin=(0,0))
  if c=='house':building(local(g),0,fl,'#d9dfe5')
  else:shape(g,c,0,0,fl,'surface');shape(g,'#b5c2ce',.8,1,fl)
for i,(x,y,s,w,hgt) in enumerate(zones):
 a=M[i];lab(w/2,hgt/2,names[i],'area',0)
 for f in ([1,2] if i in (2,3) else [0]):
  file=a['id']+'.webp' if f!=2 else str(i)+'F.webp'
  images.append([i,f,base64.b64encode(open(file,'rb').read()).decode()])
  img=cv2.imread(file);b,g,r=cv2.split(img)
  if i in (0,1,2,3,4):
   if i==3:
    shape(box(0,0,w,180),water,0,0,f);shape(box(0,180,w,hgt),ground,0,0,f)
    shape(Polygon([(230,115),(278,65),(360,65),(408,115),(408,180),(360,232),(278,232),(230,180)]),'#efe9df',0,0,f)
   else:shape(box(0,0,w,hgt),ground if i!=4 else '#f4e9d6',0,0,f)
   if i==4:shape(Polygon([(0,189),(85,203),(75,270),(58,346),(5,474),(0,474)]),'#ebce95')
   if i==2:
    shape(box(260,150,520,334).difference(unary_union([box(298,169,343,210),box(298,242,344,310),box(405,242,483,308)])),'#eadaca' if f==1 else '#fff9ec',0,0,f)
   cutoff=146 if f!=2 else (122 if i==2 else 168)
   mask=(r<cutoff)&(abs(r.astype(int)-b)<30)
   mask=cv2.morphologyEx(mask.astype('uint8'),cv2.MORPH_CLOSE,cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(5,5)))
   vector(mask,'house',f,48)
  if i>=6:
   shape(box(0,0,w,hgt),'#e6e9e9')
   vector((r<125)&(b<125),white,0,110)
 for m in a.get('markers',[])+sum([v.get('markers',[]) for v in a.get('versions',[])],[]):
  k=int(m.get('floor','0f')[0]);u,v=m['at'];p,q=a['base']['size']
  marks.append([round(x+u*w*s/p,3),round(y+v*hgt*s/q,3),m['cat'],k,m['id']])
 if i==0:
  for p,t in [([(218,544),(218,72),(225,69),(283,69),(283,-11)],32),([(218,73),(464,73)],23),([(218,197),(540,197)],18),([(66,153),(66,295),(218,295)],19),([(218,324),(359,324),(359,194)],15),([(358,309),(475,309),(475,451),(383,451),(383,540)],11),([(361,325),(361,368),(384,380),(384,452)],8),([(466,197),(469,147),(483,147),(483,185),(540,185)],6),([(66,158),(39,158),(39,181),(0,181)],6),([(218,435),(139,435),(139,464)],7),([(219,185),(196,184),(196,145)],5),([(218,310),(160,310),(160,341)],6),([(218,384),(245,384),(245,409),(307,409)],7),([(359,260),(373,260),(373,302)],5),([(465,74),(465,130),(495,130),(495,170)],5)]:
   route(p,t,white,0 if t>9 else 2)
  for u,v,t in [(157,127,'141 杂货店'),(332,115,'盒玩店'),(266,158,'COFF CAFE'),(162,251,'电玩店'),(270,277,'拉面店'),(137,365,'音像店'),(330,363,'Random Play'),(270,475,'改装店'),(176,328,'报刊亭')]:lab(u,v,t,'poi',2 if t=='Random Play' else 3)
  lab(452,403,'P','park',3);lab(275,406,'2F','stairs',4)
  for j in range(12):shape(box(252+4*j,405,253+4*j,414),'#9faaba',0,3)
 if i==1:
  route([(-7,191),(275,210),(603,231)],64,high)
  route([(311,0),(300,174),(275,210)],21)
  route([(275,210),(246,250),(274,361),(226,402),(0,392)],28)
  route([(0,392),(0,457),(190,472)],9)
  route([(242,404),(235,460),(311,477)],9)
  route([(463,260),(595,273)],12)
  for a1,b1,a2,b2 in [(0,191,202,205),(357,215,603,232)]:shape(LineString([(a1,b1),(a2,b2)]),'#fff6d4',4,1)
  for u,v,ang,n in [(220,205,4,9),(333,212,4,9),(301,152,95,4),(263,217,53,12),(276,208,-35,10)]:
   for j in range(n):shape(rotate(box(u-7,v-1.8,u+7,v+1.8),ang,origin=(u,v)) if False else translate(rotate(box(u-7,v-1.8,u+7,v+1.8),ang,origin=(u,v)),-math.sin(math.radians(ang))*(j-n/2)*7,math.cos(math.radians(ang))*(j-n/2)*7),white,0,2)
  route([(478,176),(539,181),(532,273),(469,268)],11,'#fffcf4',1)
  lab(534,220,'人行天桥','stairs',3);lab(94,435,'P','park',3)
 if i==2:
  for p in [[(137,423),(136,284),(185,232),(185,100),(488,100),(554,136)],[(136,400),(311,400),(559,400),(559,224)],[(201,397),(200,275),(246,275)]]:route(p,9,white,1,1)
  for u,v,ww,hh in [(63,271,47,104),(168,375,100,46),(543,154,21,47),(579,72,19,47)]:
   shape(box(u,v,u+ww,v+hh),white,0,1)
   for j in range(1,16):
    shape(LineString([(u+j*ww/16,v),(u+j*ww/16,v+hh)] if ww>hh else [(u,v+j*hh/16),(u+ww,v+j*hh/16)]),'#adbac2',1.8,2)
  lab(563,448,'P','park',3)
  for u,v in [(286,142),(495,341),(245,314),(526,177)]:lab(u,v,'楼梯','stairs',3)
 if i==3:
  route([(-4,457),(593,457)],22);route([(34,457),(34,180)],16)
  shape(Point(319,147).buffer(33),'#ccdbce');shape(Point(319,147).buffer(15),'#95aeaf')
  lab(319,147,'雕像','poi',2)
  for u in [157,349]:
   shape(box(u,394,u+132,433),white,0,1)
   for j in range(26):shape(box(u+j*5,394,u+j*5+2,433),'#aab6c2',0,2)
  for u in [125,515]:lab(u,411,'楼梯','stairs',3)
 if i==4:
  route([(-5,41),(98,8),(298,17),(450,55)],19,high)
  route([(-5,520),(450,520)],24,high)
  route([(0,169),(79,162)],14)
  route([(79,162),(95,133),(204,141),(298,155),(296,179),(343,224),(394,227),(407,265),(407,360),(446,405)],6)
  route([(94,164),(90,262),(83,347),(63,376),(63,483),(200,483),(203,520)],6)
  for u,v in [(148,211),(180,386),(153,323),(88,67)]:lab(u,v,'楼梯','stairs',3)
  lab(150,129,'升降梯','stairs',2);lab(79,151,'P','park',3)
 if i==5:
  shape(box(0,0,620,334),water)
  for u,v,xx,yy in [(108,314,368,335),(136,100,159,320),(111,68,182,117),(21,159,144,182),(148,207,245,230),(21,266,146,289),(396,67,420,289),(326,98,488,121),(390,276,509,298)]:
   shape(box(u,v,xx,yy),'#ead8b7')
  shape(Polygon([(0,335),(353,335),(391,281),(508,292),(580,298),(610,339),(610,375),(580,414),(397,414),(365,376),(0,376)]),'#eeeae2')
  route([(-12,355),(375,355),(407,338),(546,338)],16)
  route([(354,327),(390,285),(493,285)],9)
  for u,v in [(145,54),(51,145),(207,194),(205,246),(348,143),(348,181)]:
   shape(Polygon([(u-38,v),(u-20,v-6),(u+32,v-6),(u+32,v+6),(u-20,v+6)]),'#f9fcff')
  for j in range(18):shape(box(420+4*j,378,422+4*j,418),'#afbbc3',0,2)
  shape(Point(566,337).buffer(16),'#9bd8cb');lab(460,398,'楼梯','stairs',3)
 if i==6:
  route([(0,262),(109,262),(145,262)],9);route([(598,130),(640,130)],8);lab(386,90,'随便观','poi',2);lab(577,170,'VR','poi',3)
  for u,v in [(250,292),(329,327),(378,200),(85,364)]:lab(u,v,'通道','stairs',4)
 if i==7:
  route([(-4,276),(14,276)],12);route([(596,203),(640,203)],9)
 if i==2:
  route([(113,416),(113,550)],9);route([(558,400),(643,400)],10)
 if i==0:
  route([(-24,295),(67,295)],15)
  route([(383,537),(383,565)],10)
  route([(218,72),(218,0),(216,-18)],7)
  for u,v in [(199,196),(219,294),(361,197)]:
   for j in range(5):shape(box(u-7+j*3,v-5,u-6+j*3,v+5),'#d9dfe4',0,3)
 if i==5:
  route([(470,351),(470,374)],10)
# draw local streets as a joined network before crossing symbols and stairs
for i in range(len(data)):
 if data[i][5]=='path' and data[i][1]=='#d2d6da':
  for j in range(i-1,max(-1,i-200),-1):
   if data[j][5]!='path':break
   if data[j][1]=='#d2d6da':break
   data[j],data[j+1]=data[j+1],data[j]
print(len(data),len(marks),set(m[2] for m in marks))
js=json.dumps(dict(zones=zones,names=names,paths=data,labels=labels,marks=marks),ensure_ascii=False,separators=(',',':'))
open('Eridu-vector.json','w').write(js)
open('Navigator.html','w').write(open('viewer').read().replace('/*DATA*/',js).replace('/*IMAGES*/',json.dumps(images)))
