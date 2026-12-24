pois=[];metro=[];neighborhoods=[]
SOURCE_MAP='https://senseos.gg/wiki/zenless-zone-zero/interactive-map/'
SOURCE_LOCAL='敲敲现有地区资料及绳网情报站底图'
def place(name,px,py,area,cat,desc='',basis='invented',floor=0,local=True):
 if local:
  ax,ay,ss,_,_=zones[area];px,py=ax+px*ss,ay+py*ss
 n=len(pois)+1
 source='原图店招' if basis=='map' else SOURCE_LOCAL if basis=='record' else '城市推演补充'
 detail=desc or {'餐饮':'提供日常餐食和短暂休息的街边店铺。','商店':'服务附近住户与来往旅客的零售店铺。','公园':'步行游憩空间，连接周边街巷。','交通':'供行人抵达与换乘的交通设施。','住宅':'沿支路布置的居住组团，内部庭院以步行为主。','医疗':'面向附近居民的社区医疗服务设施。','工业':'货运、仓储和设备维护用地。','公共':'面向街区居民的公共服务场所。','地标':'街区内便于识别与会合的位置。'}.get(cat,'为附近街区提供服务的城市设施。')
 pois.append(dict(id=f'poi-{n:03}',name=name,x=round(px,2),y=round(py,2),area=names[area] if area>=0 else '新艾利都',category=cat,basis=basis,source=source,sourceUrl=SOURCE_MAP if basis=='map' else '',floor=floor,description=detail,address=f'新艾利都 · {names[area] if area>=0 else "拓展城区"} · 示意街段 {n} 号',phone=f'ER-{n:04}',hours='全天开放（模拟）' if cat in ('公园','住宅','交通','地标') else '09:00—21:00（模拟）',level=2 if basis in ('map','record') else 3))
# Grounded names from visible shop signs and existing project research.
for n,x1,y1,c in [('141 杂货店',157,127,'商店'),('盒玩店',332,115,'商店'),('COFF CAFE',266,158,'餐饮'),('金手指电玩店',162,251,'商店'),('瀑汤谷-锦鲤',270,277,'餐饮'),('吟游唱针',137,365,'商店'),('Random Play',330,363,'商店'),('涡轮改装店',270,475,'商店'),('报刊亭',176,328,'商店')]:place(n,x1,y1,0,c,basis='map')
for i,records in {
1:[('煮釜火锅店',131,90,'餐饮'),('三Z设计工作室',418,92,'公共'),('引力电影院',398,294,'公共'),('治安局办事处',515,374,'公共'),('HIA俱乐部',84,293,'公共'),('光映地铁口',277,170,'交通'),('光映广场停车场',94,435,'交通')],
2:[('黑雁工地旧址',364,226,'工业'),('工地升降平台',543,180,'交通'),('工地设备区',80,219,'工业'),('施工管理用房',144,458,'公共')],
3:[('芭莱大厦',108,250,'地标'),('芭莱临水广场',319,249,'公园'),('芭莱广场雕像',319,147,'地标'),('芭莱东侧步梯',415,413,'交通'),('芭莱西侧步梯',210,413,'交通')],
4:[('芝托邦餐厅',165,403,'餐饮'),('野火镇升降梯',150,129,'交通'),('野火镇停车场',79,151,'交通')],
5:[('厄匹斯港',470,336,'交通'),('热望角',565,337,'地标'),('厄匹斯港西栈桥',147,181,'交通'),('厄匹斯港东栈桥',407,191,'交通'),('港区储物柜',441,311,'公共')],
6:[('随便观',386,90,'地标'),('饮茶仙',232,289,'餐饮'),('德丰大押',211,361,'商店'),('不掩小铺',184,172,'商店'),('辉瓷集市',328,397,'商店'),('邦巢',307,289,'住宅'),('平心堂',404,321,'餐饮')],
7:[('映诉湾',351,267,'地标')]
}.items():
 for n,a,b,c in records:place(n,a,b,i,c,basis='record')
# Generic facilities are inferred and openly marked as such, including those in reference areas.
for i,rows in {
1:[('光映东街公交站',468,251,'交通'),('城市书房',336,403,'公共'),('便民药房',54,428,'医疗'),('广场饮水点',256,334,'公共')],
2:[('工人食堂',419,39,'餐饮'),('劳保物资站',68,84,'商店')],
3:[('芭莱游客服务处',175,289,'公共'),('滨水茶歇',461,344,'餐饮')],
4:[('公路修车棚',353,204,'工业'),('车队补给站',283,313,'商店'),('野火镇诊所',116,278,'医疗')],
5:[('海风小食铺',493,333,'餐饮'),('港务值班室',537,372,'公共'),('渔具与绳索',381,324,'商店')],
6:[('青石巷便民铺',144,402,'商店'),('山门旅舍',221,117,'住宅')],
7:[('映诉湾观潮台',470,245,'地标'),('湾口茶摊',176,286,'餐饮'),('临湾修理铺',97,258,'工业'),('渡头候船亭',564,202,'交通')]
}.items():
 for n,a,b,c in rows:place(n,a,b,i,c)
# Inferred outer neighborhoods; each new name is an authored extension.
districts=[
 ('桐荫里',552,1398,0,'老城区的院落式住宅与小型公共服务街区。'),
 ('白栎学园片区',950,1495,0,'学校、球场与步行绿地围绕社区街路布置。'),
 ('环城机务片区',560,565,2,'靠近外环方向的设备维修与货运服务街区。'),
 ('北岸坡地',1865,190,6,'卫非地沿岸连接旧城的坡地街巷。'),
 ('风铃里',1991,152,6,'沿高地道路发展的低密度居住街区。'),
 ('望潮居',2315,405,7,'临湾住宅、口袋公园与滨水步道相接。'),
 ('南港仓储区',2130,1091,5,'港区后方的仓库、货场与配送设施。'),
 ('灯桥商圈',1453,1355,1,'围绕公共交通与城市支路发展的混合商住区。'),
 ('河畔文体区',1098,585,3,'临海主城边缘的文化设施与步行空间。'),
 ('青禾社区',915,855,0,'紧邻主城区的住宅、诊所和日常购物设施。'),
 ('外环驿路',213,824,4,'外环公路旁的补给、休息与维修节点。'),
 ('岬湾物流园',2258,1418,5,'面向港口交通的成组工业厂房与服务区。')
]
R5=random.Random(121)
patterns=[('社区公园','公园'),('综合门诊','医疗'),('邻里中心','公共'),('便利店','商店'),('社区食堂','餐饮'),('快递驿站','公共'),('便民停车场','交通'),('居民庭院','住宅')]
for j,(n,cx,cy,area,desc) in enumerate(districts):
 neighborhoods.append([cx,cy,n,desc])
 place(n,cx,cy,area,'住宅' if j not in (2,6,10,11) else '工业',desc,local=False)
 for k,(suffix,cat) in enumerate(patterns[:5 if j%2 else 6]):
  ang=(k*math.tau/6)+.4;px=cx+math.cos(ang)*(55+R5.random()*22);py=cy+math.sin(ang)*(48+R5.random()*20)
  p=Point(px,py)
  if not land.contains(p) or limits.contains(p):continue
  name=n.replace('片区','').replace('社区','')+suffix
  place(name,px,py,area,cat,local=False)
  if cat=='公园':
   g=p.buffer(17,quad_segs=5).intersection(land).difference(limits)
   add(g,'#d0e8ce',0,0,0,'park')
  elif cat in ('医疗','公共'):
   g=rotate(box(px-9,py-6,px+9,py+6),-10 if j%2 else 12,origin=(px,py)).difference(limits)
   building(g,0,color='#d1dce4')
# Lines have entirely inferred alignment and stop locations. IDs are fictional.
def met(line,name,color,pts,stops):
 metro.append(dict(id=line,name=name,color=color,points=pts,stations=[dict(name=n,x=a,y=b) for n,a,b in stops],basis='invented',description='全线站位、连接、编号、时刻与运营信息均为地图创作设定。'))
met('M1','环城线','#2477dd',[(390,973),(650,973),(850,1040),(850,1305),(1070,1400),(1510,1400),(1730,1200),(2030,1200)],[
 ('机务街',477,973),('六分街',850,1210),('白栎学园',1070,1400),('灯桥',1510,1400),('南港西',1730,1200),('南港货场',2030,1200)])
met('M2','滨海线','#e78a22',[(700,780),(950,890),(1150,770),(1390,780),(1570,800),(1795,730),(2010,730),(2200,980),(2350,1400)],[
 ('青禾里',950,890),('光映广场',1390,780),('滨海路',1570,800),('厄匹斯港',1795,730),('南港北',2010,730),('物流园',2350,1400)])
met('M3','卫非线','#31a27c',[(850,1210),(995,1070),(1150,770),(1360,570),(1480,450),(1530,145),(1680,85),(1850,90),(2100,180),(2235,180)],[
 ('六分街',850,1210),('光映西',1150,770),('芭莱广场',1360,570),('北岸',1530,145),('澄辉坪',1680,85),('风铃里',1850,90),('映诉湾',2235,180)])
met('M4','城南线','#a46bc7',[(310,1330),(630,1210),(850,1210),(1070,1200),(1350,1200),(1510,1400),(1860,1520),(2200,1520)],[
 ('城西客运',310,1330),('桐荫北',630,1210),('六分街',850,1210),('南城枢纽',1070,1200),('灯桥北',1350,1200),('灯桥',1510,1400),('文体南',1860,1520),('岬湾',2200,1520)])
for line in metro:
 for st in line['stations']:
  name=st['name']+'站'
  if any(p['name']==name for p in pois):continue
  place(name,st['x'],st['y'],-1,'地铁',line['description'],local=False)
  pois[-1]['lines']=[m['id'] for m in metro if any(s['name']==st['name'] for s in m['stations'])]
# Assign semantic layer for user-facing filtering and hit testing.
for p in pois:
 if p['basis']=='record':p['description']+=' 名称见现有地区资料，地图内精确落点为估计。'
 if p['basis']=='map':p['description']+=' 名称与相对位置参考底图店招。'
 if p['basis']=='invented':p['description']+=' 此地点为本地图创作补充。'
 p['description']+=' 门牌、营业时间与联络编号均为模拟资料。'
 p['detailsSimulated']=True
