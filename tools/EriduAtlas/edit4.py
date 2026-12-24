p=open('v3/nav.py').read()
def replace(a,b,v):
 global p
 j=p.index(a);p=p[:j]+v+p[p.index(b,j):]
replace('# extend local','town=',open('road4').read())
replace('add(land.buffer','areas=',"""roof='#dfe4e9';border='#c4ccd3';ground='#f6f5f0';sand='#f6ecd9';park='#cfe9d2';high='#ffcf79'
coast=Polygon([(-2000,-2000),(660,-2000),(745,-70),(805,235),(860,325),(1050,470),(1170,467),(1238,434),(1286,418),(1490,418),(1540,447),(1589,601),(1630,648),(1820,655),(1873,623),(2000,650),(2220,875),(2640,941),(5000,1100),(5000,3500),(-2000,3500)])
land=coast.buffer(28).buffer(-28).buffer(-17).buffer(17).union(pen.buffer(-19).buffer(19))
des=Polygon([(-1000,-1000),(550,-1000),(578,150),(532,352),(470,451),(458,533),(360,704),(341,952),(297,1112),(250,1300),(129,1465),(130,2500),(-1000,2500)]).buffer(65).buffer(-65)
add(land.buffer(2),'#91c8ea');add(land,ground);add(des,sand)
for i in range(27,490,44):add(des.buffer(-i).boundary,'#efe1c9',.55,1)
""")
p=p.replace('limits=unary_union(areas)','''limits=unary_union([g.buffer(-13).buffer(15) for g in areas[:3]]+[box(1287,395,1514,542),box(1600,400,2010,693),Polygon([(1550,20),(1653,-25),(1745,10),(1809,40),(1790,82),(1721,87),(1710,157),(1630,207),(1549,220)]),Polygon([(2072,135),(2160,134),(2282,144),(2340,172),(2309,198),(2301,263),(2150,280),(2078,263)])])''')
p=p.replace("a=g.buffer(-2.3,join_style=2)","a=g.buffer(-2.5,join_style=2).buffer(-1.8).buffer(1.8,quad_segs=2)").replace('if a.area>28','if a.area>68')
p=p.replace("add(g,park);","g=g.buffer(-3).buffer(3);add(g,park);")
replace('for i in [0,1,2]:','def local',"""for w,l in ar:
 add(l,high if w>=24 else white,w*.7,0,0,'inferred')
""")
p=p.replace("g=LineString(p);shape(g,'#d2d6da',w+1.5,z,f,k);shape(g,c,w,z,f,k)","g=LineString(p);shape(g,c,w,z,f,k)")
p=p.replace("if c=='house':building(local(g),0,fl,'#d9dfe5')","""if c=='house':
   if g.area<330 or min(g.bounds[2]-g.bounds[0],g.bounds[3]-g.bounds[1])<11:continue
   if i==3 and g.centroid.y<178 and 190<g.centroid.x<410:continue
   if i==0 and g.centroid.x>400 and 320<g.centroid.y<440:continue
   if i==1 and 156<g.centroid.y<256:continue
   if i==2 and (g.centroid.x<120 and g.centroid.y>260 and g.centroid.y<376 or 162<g.centroid.x<272 and 375<g.centroid.y<423):continue
   g=g.buffer(-3.4).buffer(3.4).simplify(1)
   if g.area>210:building(local(g),0,fl,roof)""")
p=p.replace("else:shape(g,c,0,0,fl,'surface');shape(g,'#b5c2ce',.8,1,fl)","""else:
   if g.area<200:continue
   g=g.buffer(1.6).buffer(-1.6).simplify(.85)
   shape(g.buffer(13).simplify(2),roof,0,0,fl,'building')
   shape(g,c,0,0,fl,'surface');shape(g,'#c6cfd7',.6,2,fl)""")
p=p.replace('shape(box(0,0,w,180),water,0,0,f);shape(box(0,180,w,hgt),ground,0,0,f)','pass').replace("else:shape(box(0,0,w,hgt),ground if i!=4 else '#f4e9d6',0,0,f)","").replace("shape(box(0,0,w,hgt),'#e6e9e9')","").replace("shape(box(0,0,620,334),water)","").replace("[(0,189),(85,203),(75,270),(58,346),(5,474),(0,474)]),'#ebce95'","[(-200,190),(85,203),(75,270),(58,346),(5,474),(-200,580)]).buffer(-14).buffer(14),'#efdbb3'")
replace('  for u,v in [(145,54)','  for j in range(18)','')
p=p.replace("[(218,544),(218,72),(225,69),(283,69),(283,-11)],32","[(218,544),(218,72),(225,69),(283,69),(283,-11)],28").replace('[(218,72),(218,0),(216,-18)],7','[(218,72),(218,0)],21,high').replace("[(218,73),(464,73)]","[(218,73),(464,73)]").replace('[(218,197),(540,197)],18','[(218,197),(541,197)],19').replace("[(218,435),(139,435),(139,464)]","[(218,435),(139,435),(139,464)]")
p=p.replace("route([(-7,191),(275,210),(603,231)],64,high)","route([(-7,191),(275,210),(603,231)],58,high)").replace("route([(311,0),(300,174),(275,210)],21)","route([(311,0),(300,174),(275,210)],21)")
p=p.replace('[(0,262),(109,262),(145,262)]','[(0,262),(109,262),(145,262)]').replace("lab(577,170,'VR','poi',3)","").replace("lab(319,147,'雕像','poi',2)","").replace("[(596,203),(640,203)]","[(596,203),(650,203)]")
replace('# draw local streets','print(len(data)',"""# Merge edge and interior roads into a single system
streets=[v for v in data if v[5] in ('inferred','path') and v[1]!= '#fffcf4']
over=[v for v in data if v[5]=='path' and v[1]=='#fffcf4' or v[3]>=2 and v[5]!='path']
data=[v for v in data if v[5] not in ('path','inferred') and v[3]<2]
for p,c,w,z,f,k,bb in streets:data.append([p,'#d6d8d9',w+.85,z,f,k,bb])
for v in sorted(streets,key=lambda item:item[1]==high):data.append(v)
for p,c,w,z,f,k,bb in streets:
 if c==high and w>12:data.append([p,'#ffe8ba',.72,1,f,'median',bb])
for v in over:
 if v[5]=='path':data.append([v[0],'#bfc6ca',v[2]+1,*v[3:]])
 data.append(v)
""")
open('nav.py','w').write(p)
