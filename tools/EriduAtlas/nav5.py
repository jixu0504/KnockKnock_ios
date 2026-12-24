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
roof='#dfe4e9';border='#c4ccd3';ground='#f6f5f0';sand='#f6ecd9';park='#cfe9d2';high='#ffcf79'
coast=Polygon([(-2000,-2000),(660,-2000),(745,-70),(805,235),(860,325),(1050,470),(1170,467),(1238,434),(1286,418),(1296,391),(1342,391),(1348,418),(1463,418),(1468,393),(1501,393),(1506,419),(1540,447),(1589,601),(1630,648),(1820,655),(1873,623),(2000,650),(2220,875),(2640,941),(5000,1100),(5000,3500),(-2000,3500)])
land=coast.buffer(28).buffer(-28).buffer(-17).buffer(17).union(pen.buffer(-19).buffer(19))
des=Polygon([(-1000,-1000),(550,-1000),(578,150),(532,352),(470,451),(458,533),(360,704),(341,952),(297,1112),(250,1300),(129,1465),(130,2500),(-1000,2500)]).buffer(65).buffer(-65)
add(land.buffer(2),'#91c8ea');add(land,ground);add(des,sand)
for i in range(27,490,44):add(des.buffer(-i).boundary,'#efe1c9',.55,1)
areas=[box(x,y,x+s*w,y+s*h) for x,y,s,w,h in zones]
limits=unary_union([g.buffer(-13).buffer(15) for g in areas[:3]]+[box(1287,395,1514,542),box(1600,400,2010,693),Polygon([(1550,20),(1653,-25),(1745,10),(1809,40),(1790,82),(1721,87),(1710,157),(1630,207),(1549,220)]),Polygon([(2072,135),(2160,134),(2282,144),(2340,172),(2309,198),(2301,263),(2150,280),(2078,263)])])
# Join the approach streets at actual street openings.
roads=[]
rd(33,(-100,352),(43,315))
rd(28,(342,324),(396,337),(490,485),(675,700),(950,700),(1160,720),(1220,735))
rd(32,(1539,756),(1576,759),(1640,870),(2180,870),(2500,1164))
rd(25,(1070,1710),(1070,1200),(1120,1100),(1240,1100),(1310,1030),(1303,966),(1210,902),(1180,839),(1160,720))
rd(19,(1180,839),(1220,842))
rd(23,(830,1700),(830,1356),(859,1290))
rd(20,(859,1020),(859,980),(950,890),(950,503),(764,333),(710,-100))
rd(20,(100,1700),(405,1340),(630,1210),(699,1210),(735,1175),(750,1175))
rd(16,(1020,1118),(1055,1118),(1070,1200))
rd(24,(1070,1200),(1490,1200),(1730,1030),(2070,1030),(2500,1470))
rd(24,(1510,1700),(1510,1400),(1490,1200),(1510,980),(1640,870),(1660,735),(2030,735),(2180,870))
rd(23,(1860,1700),(1860,870),(1860,735))
rd(17,(710,-40),(622,130),(605,332),(490,485),(369,705),(360,925),(265,1195),(105,1390),(-100,1430))
rd(15,(605,332),(765,333))
rd(18,(950,503),(1040,535),(1160,535),(1274,529))
rd(18,(1510,529),(1548,549),(1575,649),(1600,649))
rd(16,(1385,634),(1388,580),(1388,529))
rd(15,(490,485),(748,485),(950,503))
rd(16,(360,925),(408,973),(603,973),(650,1001),(810,1001),(859,980),(1070,980),(1180,839))
rd(17,(369,705),(675,700),(675,1210))
rd(17,(405,1340),(595,1400),(1070,1400),(1510,1400),(1860,1400),(2200,1400),(2500,1620))
rd(14,(520,1700),(595,1400),(630,1210),(554,1110),(560,973))
rd(14,(747,485),(755,700),(755,1001))
rd(12,(675,1110),(718,1110),(750,1110))
rd(12,(942,1290),(946,1340),(995,1355),(1070,1355))
rd(11,(890,1020),(890,997),(925,980))
rd(14,(1070,1200),(1070,980),(1060,830),(1010,700),(1040,535))
rd(14,(950,890),(1060,830),(1180,839))
rd(16,(1160,720),(1160,535))
rd(14,(1310,1030),(1510,980),(1730,1030),(1730,1400))
rd(14,(1400,1200),(1400,953),(1510,953),(1576,759))
rd(12,(1575,649),(1580,702),(1660,735))
rd(13,(675,840),(950,840))
rd(12,(381,899),(361,899),(360,925),(413,978),(435,1012),(435,1150),(554,1110),(675,1110))
rd(14,(265,1195),(435,1150),(405,1340))
rd(18,(630,1210),(630,1700))
rd(12,(646,875),(675,875))
for j in [1220,1350,1650,2030,2200,2330]:rd(13,(j,1700),(j,1200 if j<1500 else 1030 if j<2100 else 1290))
rd(15,(1860,1210),(2200,1210),(2500,1110))
rd(15,(2030,735),(2030,1030))
rd(16,(2200,1400),(2200,1210),(2290,980))
rd(12,(1770,735),(1770,870))
rd(13,(830,1520),(1860,1520))
rd(14,(1730,1200),(1860,1200))
rd(17,(950,503),(950,438),(1025,363),(1300,190),(1450,100),(1550,100))
rd(17,(1790,47),(1850,63),(1940,90),(2500,90))
rd(16,(1830,-60),(1830,164),(1900,247),(2000,247),(2080,211))
rd(14,(1940,90),(1900,247))
rd(15,(2000,247),(2100,299),(2220,380),(2510,390))
rd(15,(2140,90),(2140,-90))
rd(13,(2350,385),(2350,90))
rd(12,(2331,180),(2500,180))
rd(24,(-50,636),(43,636))
rd(24,(342,636),(374,627),(490,485))
rd(12,(342,559),(411,591))
rd(11,(-50,440),(43,400))
def smooth(l):
 p=list(l.coords);out=[p[0]]
 for a,b,c in zip(p,p[1:],p[2:]):
  t=min(17,math.dist(a,b)*.24,math.dist(b,c)*.24)
  def near(u):return [b[j]+(u[j]-b[j])*t/math.dist(u,b) for j in range(2)]
  left,right=near(a),near(c)
  for j in range(9):
   k=j/8;out.append(tuple((1-k)**2*left[n]+2*k*(1-k)*b[n]+k*k*right[n] for n in range(2)))
 return LineString(out+[p[-1]])
ar=[(w,smooth(l)) for w,l in roads]
town=areas[4]
blocks=land.intersection(box(-75,-80,2490,1680)).buffer(-6).difference(des).difference(limits.buffer(2)).difference(unary_union([l.buffer(w/2+2.5) for w,l in ar]))
def building(g,z=0,fl=0,color=roof):
 if g.area<.01:return
 add(g,color,0,z,fl,'building');add(g,border,.28 if not z else .17,max(2,z),fl)
def lots(g):
 if g.area<40:return
 x,y,u,v=g.bounds
 if g.area<R.randrange(700,2150) or max(u-x,v-y)<33:
  a=g.buffer(-2.5,join_style=2).buffer(-1.8).buffer(1.8,quad_segs=2)
  if a.area>68:building(a,0)
  return
 t=R.uniform(.35,.65);a=x+(u-x)*t;b=y+(v-y)*t
 l=LineString([(a,y-2),(a,v+2)] if u-x>v-y else [(x-2,b),(u+2,b)])
 for h in split(g,l).geoms:lots(h)
# additional detailed urban patterns
def district_lots(g):
 if g.area<130:return
 x,y,u,v=g.bounds;cx,cy=g.centroid.coords[0];dx,dy=u-x,v-y
 if g.area<2100:
  lots(g);return
 # long industrial halls around freight yards
 if cx>1840 and cy>880 or (cx<735 and 500<cy<970):
  add(g,'#eeeae3')
  for yy in range(int(y)+7,int(v)-15,28):
   for xx in range(int(x)+7,int(u)-22,65):
    h=box(xx,yy,xx+54,yy+18).intersection(g.buffer(-3))
    if h.area>160:building(h.buffer(-1.2).buffer(1.2),0)
  return
 # curved apartment slabs and courtyards
 if g.area>3100 and int(cx+cy)%5==0:
  add(g,'#e5eddf')
  for off in [8,25]:
   ring=g.buffer(-off)
   for h in parts(ring):
    if h.area<120:continue
    line=LineString(list(h.exterior.coords)[:max(3,len(h.exterior.coords)-1)])
    building(line.buffer(5,cap_style=2,join_style=2).intersection(g),0)
  return
 # perimeter blocks with green interior courts
 if g.area>2500 and int(cx*3+cy)%4==0:
  inner=g.buffer(-12)
  building(g.buffer(-3).difference(inner).difference(box(cx-3,cy,cx+3,v+5)),0)
  if not inner.is_empty:add(inner.buffer(-2),'#dcebd9')
  return
 # fanned, angled housing slabs
 if int(cx+2*cy)%4==0 and min(dx,dy)>40:
  for xx in range(int(x)-45,int(u),22):
   h=rotate(box(xx,y-20,xx+10,v+20),-18,origin=(cx,cy)).intersection(g.buffer(-4))
   for p in parts(h):
    if p.area>60:building(p,0)
  return
 lots(g)

for g in parts(blocks):
 if g.area>4000 and R.random()<.14:
  g=g.buffer(-3).buffer(3);add(g,park);x,y,u,v=g.bounds
  for p in [[(x,y),(u,v)],[(x,v),(u,y)]]:add(LineString(p).intersection(g),white,1.7,2)
 else:district_lots(g)
# landscaped buffers beside parkways and waterfront
for w,l in ar:
 add(l,high if w>=24 else white,w*.7,0,0,'inferred')
def local(g):
 return translate(scale(g,s,s,origin=(0,0)),x,y)
def shape(g,c,w=0,z=0,f=0,k=''):add(local(g),c,w*s,z,f,k)
def route(p,w=6,c=white,z=0,f=0,k='path'):
 g=LineString(p);shape(g,c,w,z,f,k)
def lab(a,b,t,k='poi',z=2,f=0):labels.append([x+a*s,y+b*s,t,k,z,f])
def vector(mask,c,fl,cut=20):
 cs,hs=cv2.findContours(mask.astype('uint8'),cv2.RETR_CCOMP,cv2.CHAIN_APPROX_SIMPLE)
 def ring(a):return cv2.approxPolyDP(a,1.2,True).reshape(-1,2)
 for j,h in enumerate(hs[0]):
  if h[3]!=-1 or cv2.contourArea(cs[j])<cut:continue
  holes=[];k=h[2]
  while k>=0:
   if cv2.contourArea(cs[k])>(8000 if i==0 else 290 if i>=6 else 1000) and len(ring(cs[k]))>=3:holes.append(ring(cs[k]))
   k=hs[0,k][0]
  if len(ring(cs[j]))<3:continue
  g=scale(Polygon(ring(cs[j]),holes).buffer(0),w/img.shape[1],hgt/img.shape[0],origin=(0,0))
  if c=='house':
   if g.area<330 or min(g.bounds[2]-g.bounds[0],g.bounds[3]-g.bounds[1])<11:continue
   if i==3 and (g.centroid.y<110 or (190<g.centroid.x<410 and g.centroid.y<188) or g.area<850):continue
   if i==0 and (g.area<510 or (145<g.centroid.y<192 and 125<g.centroid.x<201)):continue
   if i==0 and g.centroid.x>400 and 320<g.centroid.y<440:continue
   if i==1 and (156<g.centroid.y<256 or g.area<680):continue
   if i==4 and g.area<610:continue
   if i==2 and (g.area<730 or g.centroid.x<120 and g.centroid.y>260 and g.centroid.y<376 or 162<g.centroid.x<272 and 375<g.centroid.y<423):continue
   g=g.buffer(-3.4).buffer(3.4).simplify(1)
   if g.area>210:building(local(g),0,fl,roof)
  else:
   if g.area<360:continue
   g=g.buffer(3.5).buffer(-3.5).simplify(1.2)
   shape(g.buffer(14).simplify(2),roof,0,0,fl,'building')
   shape(g,c,0,0,fl,'surface');shape(g,'#c6cfd7',.6,2,fl)
for i,(x,y,s,w,hgt) in enumerate(zones):
 a=M[i];lab(w/2,hgt/2,names[i],'area',0)
 for f in ([1,2] if i in (2,3) else [0]):
  file=a['id']+'.webp' if f!=2 else str(i)+'F.webp'
  images.append([i,f,base64.b64encode(open(file,'rb').read()).decode()])
  img=cv2.imread(file);b,g,r=cv2.split(img)
  if i in (0,1,2,3,4):
   if i==3:
    pass
    shape(Polygon([(230,115),(278,65),(360,65),(408,115),(408,180),(360,232),(278,232),(230,180)]),'#efe9df',0,0,f)
   
   if i==4:shape(Polygon([(-200,190),(85,203),(75,270),(58,346),(5,474),(-200,580)]).buffer(-14).buffer(14),'#efdbb3')
   if i==2:
    shape(box(260,150,520,334).difference(unary_union([box(298,169,343,210),box(298,242,344,310),box(405,242,483,308)])),'#eadaca' if f==1 else '#fff9ec',0,0,f)
   cutoff=146 if f!=2 else (122 if i==2 else 168)
   mask=(r<cutoff)&(abs(r.astype(int)-b)<30)
   mask=cv2.morphologyEx(mask.astype('uint8'),cv2.MORPH_CLOSE,cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(5,5)))
   vector(mask,'house',f,48)
  if i>=6:
   
   vector((r<125)&(b<125),white,0,110)
 for m in a.get('markers',[])+sum([v.get('markers',[]) for v in a.get('versions',[])],[]):
  k=int(m.get('floor','0f')[0]);u,v=m['at'];p,q=a['base']['size']
  marks.append([round(x+u*w*s/p,3),round(y+v*hgt*s/q,3),m['cat'],k,m['id']])
 if i==0:
  for p,t in [([(218,544),(218,72)],28),([(218,73),(453,73)],22),([(218,197),(541,197)],22),([(66,158),(66,295),(218,295)],19),([(218,324),(359,324),(359,194)],15),([(358,309),(475,309),(475,451),(383,451),(383,540)],11),([(361,325),(361,368),(384,380),(384,452)],8),([(466,197),(469,147),(483,147),(483,185),(540,185)],6),([(66,158),(45,158),(45,181),(0,181)],6),([(218,435),(139,435),(139,464)],7),([(218,186),(196,184),(196,145)],5),([(218,310),(160,310),(160,341)],6),([(218,384),(245,384),(245,409),(307,409)],7),([(359,260),(373,260),(373,302)],5),([(453,73),(465,73),(465,130),(495,130),(495,170)],5)]:
   route(p,t,white,0 if t>9 else 2)
  for u,v,t in [(157,127,'141 杂货店'),(332,115,'盒玩店'),(266,158,'COFF CAFE'),(162,251,'电玩店'),(270,277,'拉面店'),(137,365,'音像店'),(330,363,'Random Play'),(270,475,'改装店'),(176,328,'报刊亭')]:lab(u,v,t,'poi',2 if t=='Random Play' else 3)
  lab(452,403,'P','park',3);lab(275,406,'楼梯','stairs',4)
  for j in range(12):shape(box(252+4*j,405,253+4*j,414),'#9faaba',0,3)
 if i==1:
  route([(18,192),(275,210),(582,230)],55,high);route([(-5,191),(33,193)],39,high);route([(565,229),(606,231)],43,high)
  route([(311,0),(300,174),(275,210)],21)
  route([(275,210),(246,250),(274,361),(226,402),(0,392)],28)
  route([(0,392),(0,457),(151,468)],9)
  route([(242,404),(235,460),(311,477)],9)
  route([(463,260),(595,273)],12)
  for a1,b1,a2,b2 in [(0,191,202,205),(357,215,603,232)]:shape(LineString([(a1,b1),(a2,b2)]),'#fff6d4',4,1)
  for u,v,ang,n in [(220,205,4,9),(333,212,4,9),(301,152,95,4),(263,217,53,12),(276,208,-35,10)]:
   for j in range(n):shape(rotate(box(u-7,v-1.8,u+7,v+1.8),ang,origin=(u,v)) if False else translate(rotate(box(u-7,v-1.8,u+7,v+1.8),ang,origin=(u,v)),-math.sin(math.radians(ang))*(j-n/2)*7,math.cos(math.radians(ang))*(j-n/2)*7),white,0,2)
  route([(478,176),(539,181),(532,273),(469,268)],11,'#fffcf4',1)
  lab(534,220,'人行天桥','stairs',3);lab(94,435,'P','park',3)
 if i==2:
  for p in [[(137,416),(136,284),(185,232),(185,100),(488,100),(554,136)],[(136,400),(156,364),(311,364),(559,364),(559,224)],[(559,364),(559,400)],[(242,364),(242,275),(246,275)]]:route(p,9,white,1,1)
  for u,v,ww,hh in [(63,271,47,104),(168,375,100,46),(543,154,21,47),(579,72,19,47)]:
   shape(box(u,v,u+ww,v+hh),white,0,1)
   for j in range(1,16):
    shape(LineString([(u+j*ww/16,v),(u+j*ww/16,v+hh)] if ww>hh else [(u,v+j*hh/16),(u+ww,v+j*hh/16)]),'#adbac2',1.8,2)
  lab(563,448,'P','park',3)
  for u,v in [(286,142),(495,341),(245,314),(526,177)]:lab(u,v,'楼梯','stairs',3)
 if i==3:
  route([(-4,457),(593,457)],22);route([(34,457),(34,218)],16)
  shape(Point(319,147).buffer(33),'#ccdbce');shape(Point(319,147).buffer(15),'#95aeaf')
  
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
  
  for u,v,xx,yy in [(108,314,368,335),(136,100,159,320),(111,68,182,117),(21,159,144,182),(148,207,245,230),(21,266,146,289),(396,67,420,289),(326,98,488,121),(390,276,509,298)]:
   shape(box(u,v,xx,yy).buffer(-2).buffer(2),'#e8dbbf')
  shape(Polygon([(0,335),(353,335),(391,281),(508,292),(580,298),(610,339),(610,375),(580,414),(397,414),(365,376),(0,376)]),'#eeeae2')
  route([(-12,355),(375,355),(407,338),(546,338)],16)
  route([(354,327),(390,285),(493,285)],9)
  for j in range(18):shape(box(420+4*j,378,422+4*j,418),'#afbbc3',0,2)
  shape(Point(566,337).buffer(16),'#9bd8cb');lab(460,398,'楼梯','stairs',3)
 if i==6:
  route([(0,262),(109,262),(162,262)],9);route([(586,130),(640,130)],8);lab(386,90,'随便观','poi',2)
  for u,v in [(250,292),(329,327),(378,200),(85,364)]:lab(u,v,'通道','stairs',4)
 if i==7:
  route([(-4,276),(14,276)],12);route([(596,203),(650,203)],9)
 if i==2:
  route([(137,415),(137,417),(-21,417)],9);route([(559,402),(559,360),(643,360)],10)
 if i==0:
  route([(-24,310),(2,310),(52,310),(66,295)],10)
  route([(383,537),(383,565)],10)
  route([(218,72),(218,0)],26,white);route([(283,70),(283,-10)],14)
  for u,v in [(199,196),(219,294),(361,197)]:
   for j in range(5):shape(box(u-7+j*3,v-5,u-6+j*3,v+5),'#d9dfe4',0,3)
 if i==5:
  route([(470,351),(470,374)],10)
# Merge edge and interior roads into a single system
streets=[v for v in data if v[5] in ('inferred','path') and v[1]!= '#fffcf4']
over=[v for v in data if v[5]=='path' and v[1]=='#fffcf4' or v[3]>=2 and v[5]!='path' and v[1] not in (border,'#c6cfd7')]
data=[v for v in data if v[5] not in ('path','inferred') and (v[3]<2 or v[1] in (border,'#c6cfd7'))]
for p,c,w,z,f,k,bb in streets:data.append([p,'#d6d8d9',w+.85,z,f,k,bb])
for v in sorted(streets,key=lambda item:item[1]==high):data.append(v)
for p,c,w,z,f,k,bb in streets:
 if c==high and w>12 and k!='path':data.append([p,'#ffe8ba',.72,1,f,'median',bb])
for v in over:
 if v[5]=='path':data.append([v[0],'#bfc6ca',v[2]+1,*v[3:]])
 data.append(v)

exec(open('places5.py').read())
exec(open('evidence5.py').read())
print("New-location shoreline audit",[(p["name"],round(Point(p["x"],p["y"]).distance(land),1)) for p in pois if p["basis"]=="invented" and not any(a.contains(Point(p["x"],p["y"])) for a in areas) and Point(p["x"],p["y"]).distance(land)>2])
print(len(data),len(marks),set(m[2] for m in marks))
js=json.dumps(dict(zones=zones,names=names,paths=data,labels=labels,marks=marks,pois=pois,metro=metro,neighborhoods=neighborhoods,streetLabels=streetLabels),ensure_ascii=False,separators=(',',':'))
open('Eridu-vector.json','w').write(js)
open('Navigator.html','w').write(open('viewer').read().replace('/*DATA*/',js).replace('/*IMAGES*/',json.dumps(images)))
