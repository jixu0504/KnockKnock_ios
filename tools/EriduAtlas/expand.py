from shapely.ops import nearest_points
import re
R=random.Random(72)
ros='罗斯凯利法'
cityname='布亚斯特城区'
isle=Polygon([(2570,160),(2720,35),(3090,-60),(3430,10),(3560,280),(3460,570),(3160,752),(2980,745),(2890,627),(2700,573),(2560,395)]).buffer(-60).buffer(60)
add(isle.buffer(3),'#91c8ea');add(isle,ground)
land=land.union(isle)
south=box(10,940,3510,2310).intersection(land.buffer(-12)).difference(des).difference(box(-100,-100,2484,1674))
region=south.union(isle.buffer(-10))
new=[]
def lane(w,*pts):new.append((w,smooth(LineString(pts))))
for i,x in enumerate([100,520,630,830,1070,1220,1350,1650,2030,2200,2330,2560,2740,2960,3190,3400]):
 y=1700 if x<2500 else 975+(x-2500)*.08
 dx=[65,-32,23,0][i%4]
 lane(14 if i%3 else 21,(x,y),(x,1800),(x+dx,2010),(x+dx,2290))
for i,y in enumerate([1760,1890,2070,2220]):
 lane(21 if i%2==0 else 12,(36,y),(510,y),(745,y+53),(1410,y+53),(1690,y-36),(2440,y-36),(2710,y+22),(3480,y+22))
for y,dy in [(1110,5),(1164,116),(1620,-87)]:
 lane(22 if y==1164 else 17,(2500,y),(2660,y+dy),(2970,y+dy),(3170,y+dy+50),(3480,y+dy+50))
lane(24,(2500,1470),(2630,1470),(2740,1520),(2960,1520))
lane(23,(1510,1700),(1510,1781),(1650,1890))
lane(23,(1860,1700),(1860,1854),(1900,2034))
lane(17,(1070,1710),(1350,1943),(1650,2070),(2200,2184))
lane(18,(2690,180),(2830,315),(3410,315))
lane(20,(2670,390),(2710,390),(2810,475),(3030,475),(3190,315),(3190,8))
lane(17,(2960,702),(3050,565),(3030,475),(3030,0))
lane(13,(2650,264),(2830,120),(3110,120),(3360,165),(3460,310),(3380,525),(3150,650),(2960,620),(2690,514),(2650,264))
lane(12,(2820,50),(2820,575));lane(13,(3340,70),(3340,540),(3110,720))
for radius in [92,182]:
 new.append((10,Point(3030,315).buffer(radius).boundary))
for n in range(8):
 a=n*math.pi/4
 new.append((8,LineString([(3030+math.cos(a)*r,315+math.sin(a)*r) for r in (92,250)])))
for xx,yy,r in [(1830,1900,120),(2830,1520,155),(775,2080,98)]:
 new.append((12,Point(xx,yy).buffer(r).boundary))
# Subdivide the extension with pedestrian lanes, following each irregular parcel.
plots=region.difference(unary_union([l.buffer(w/2+2) for w,l in ar+new]))
lanes=[]
def subdiv(g):
 if g.area<100:return
 if g.area>6100:
  x,y,u,v=g.bounds;cx,cy=g.centroid.coords[0];s=R.uniform(-.35,.35)
  line=LineString([(cx+(t-cy)*s,t) for t in (y-10,v+10)] if u-x>v-y else [(t,cy+(t-cx)*s) for t in (x-10,u+10)])
  cut=g.difference(line.buffer(3))
  if cut.area<g.area-40:
   lanes.append(line.intersection(g.buffer(3)))
   for h in parts(cut):subdiv(h)
   return
 if R.random()<.13:
  add(g,park);add(g.buffer(-6).boundary,white,1.6,2)
 elif g.centroid.x>2500 and g.centroid.y<850:
  inner=g.buffer(-11)
  if g.area>1500 and not inner.is_empty:
   add(inner,'#dcebd9');building(g.buffer(-2).difference(inner).difference(box(g.centroid.x-4,g.centroid.y,g.centroid.x+4,g.bounds[3]+1)))
  else:lots(g)
 else:district_lots(g)
for h in parts(plots):subdiv(h)
for l in lanes:add(l,white,3.6,1)
for w,l in new:add(l,'#d6d8d9',w+1)
for w,l in sorted(new,key=lambda t:t[0]):add(l,high if w>=20 else white,w)
for x,y,r in [(3030,315,40),(2960,852,8),(3190,315,19)]:
 if y==852:continue
 add(Point(x,y).buffer(r),white);add(Point(x,y).buffer(r-5),park)
add(Point(3030,315).buffer(14),'#a6d5f3')
streetLabels.extend([(2865,315,'齿轮街',0),(3190,168,'贝克福德街',-90),(1160,1813,'杏林路',0),(2130,2034,'南堤大道',0),(2740,1390,'铜帆路',-90)])
official='https://zenless.hoyoverse.com/zh-cn/news/164775'
def put(name,x,y,area,cat,desc,road,src=''):
 n=len(pois)+1
 city=ros if area in (ros,cityname) else '新艾利都'
 basis='verified' if src else 'invented'
 source='官方版本说明' if src==official else '社区游戏点位表' if src else '街区功能推演，非原作店址'
 hours={'餐饮':'07:00—22:00','商店':'09:00—21:00','医疗':'08:00—18:00','工业':'08:00—17:30','公共服务':'09:00—17:00'}.get(cat,'全天开放')
 pois.append(dict(id=f'poi-{n:03}',name=name,x=round(x,2),y=round(y,2),area=area,category=cat,basis=basis,source=source,sourceUrl=src,floor=0,description=desc,address=f'{city} · {road} {n%97+1} 号',phone=f'ER-{n:04}',hours=hours+'（模拟）',level=2,detailsSimulated=True,positionBasis='estimated',nameConfidence='publisher' if src==official else 'community' if src else 'invented'))
names.append(ros);zones.append([2540,-40,1,990,820])
labels.append([3030,315,ros,'area',0,0])
put(ros,3030,315,ros,'地区','空域机密特区。此处以布亚斯特城区为中心，海岸、路网与跨城距离均为创作示意。',cityname,official)
for line in '''布亚斯特城区 3020 380 地标
未来邦布研究室 3290 190 科研
吼吼饼铺 2910 350 餐饮
片刻闲 2880 265 商店
录像店营业点 2980 205 商店
布联邦雕像 3030 315 地标
齿轮街 2785 315 地标
贝克福德街 3190 235 地标
奥蕾莉亚学院 3210 110 教育
渡口哨站 2960 698 交通
艾玫尔中央公园 3040 287 公园
算枢广场 3190 315 地标
算枢局 3270 353 科研
能源区 3380 322 工业'''.splitlines():
 name,x,y,cat=line.split()
 src=official if name in ['布亚斯特城区','未来邦布研究室','吼吼饼铺','片刻闲','录像店营业点','算枢局','能源区'] else VERIFIED
 put(name,int(x),int(y),cityname,cat,('管制区域。' if name in ['算枢局','能源区'] else '')+'名称见'+('游戏版本说明' if src==official else '社区传送点记录')+'。图中位置与周边关系为推演。','齿轮街' if int(x)<3100 else '贝克福德街',src)
extra=[
(395,1945,'西风车场','长途货车在此补给，旧车厢改成沿街铺面。','扳手巷'),
(870,2020,'杏林南苑','环形住宅街与社区门诊围绕绿地展开。','杏林路'),
(1230,1810,'纸鸢坊','印刷与手工艺小店聚集的街区。','版画街'),
(1420,2140,'榆树坡','坡道两侧以小型公寓与日常零售为主。','榆树西路'),
(1820,1895,'南堤剧场区','小剧团和舞台工坊围绕环路分布。','幕场路'),
(2160,2120,'鲜集南市','清晨开市的果蔬与食品集散地。','南堤大道'),
(2490,1840,'铜帆里','旧船具仓库改建的家居与修理街。','铜帆南路'),
(2780,1210,'东岬船厂','渡桥南侧的船舶检修和货运区。','铜帆路'),
(2880,1590,'双湾新街','桥头通勤商业与公寓混合街区。','双湾街'),
(3120,2050,'赤陶园','窑厂、展厅和陶艺工作室沿弯道排布。','窑火路'),
(3300,1320,'白沙埠','沿岸渔获市场与冷链仓库。','鱼行街'),
(3330,1730,'星轨社区','东部住宅区，设有运动场和青年活动站。','星轨东路')]
for x,y,n,d,rdname in extra:
 neighborhoods.append([x,y,n,d]);put(n,x,y,n,'街区',d,rdname)
 names.append(n);zones.append([x-215,y-165,1,430,330])
# Choose real footprint interiors, with one address per shop and separate shopfronts on long buildings.
pool=[]
for pathstr,c,w,z,f,k,bb in data:
 if k!='building' or f==2:continue
 try:
  g=Polygon([tuple(map(float,t.split(','))) for t in pathstr[1:].split('Z')[0].split()]).buffer(0)
  if g.area<34:continue
  for a in [g.representative_point(),g.centroid]:
   if g.contains(a) and land.contains(a):pool.append((round(a.x,2),round(a.y,2)))
 except ValueError:pass
pool=list(dict.fromkeys(pool))
used=[(p['x'],p['y']) for p in pois]
def place(cx,cy,limit,count):
 opts=[p for p in pool if math.dist(p,(cx,cy))<limit and all(math.dist(p,q)>13 for q in used if abs(p[0]-q[0])<14)]
 R.shuffle(opts);opts.sort(key=lambda p:math.dist(p,(cx,cy))*.7+R.random()*limit*.46)
 out=[]
 for p in opts:
  if all(math.dist(p,q)>24 for q in out):
   used.append(p);out.append(p)
   if len(out)==count:break
 return out
themes=['磁带 旧片 放映机 黑胶','霓虹 天台 露台 光影','铆钉 工装 龙门吊 铁锤','幕间 圆舞曲 琴弦 足尖','红砂 柴油 荒原 摩托','灯塔 远航 渔船 海风','竹笼 云茶 山泉 石阶','潮音 蚌壳 晚渡 风帆','发条 齿轮 黄铜 钟塔','桐叶 里弄 老井 旧巷','课间 白栎 铅笔 书页','机油 铁轨 道岔 检修','北坡 山风 登高 石板','风铃 铃兰 雨巷 晨风','浪花 海盐 白帆 潮汐','南港 木箱 货栈 起重机','灯影 长桥 夜灯 金街','绿茵 河畔 跑道 看台','青禾 麦穗 新芽 稻香','旅人 路标 黄沙 车轮','岬角 托盘 货运 物流','重卡 车轴 砂砾 车厢','杏花 林荫 草本 杏仁','纸鸢 油墨 铅字 版画','榆树 坡顶 松果 树影','谢幕 舞美 聚光 排练','鲜集 果篮 晨市 豆苗','铜帆 船锚 舵手 帆布','东岬 铆焊 船坞 缆绳','双湾 桥头 白浪 通勤','赤陶 窑火 釉色 黏土','白沙 鱼篓 海鲜 冰船','星轨 彗星 天文 星云']
special='录像带修复室 潮牌寄卖店 安全帽专营店 舞鞋工坊 摩托改装铺 船用电台维修 茶具行 渡船票亭 精密钟表行 裁缝铺 二手书店 轴承行 登山装备店 花艺教室 观潮书屋 叉车租赁 夜间唱片行 球拍穿线店 鲜花店 轮胎行 货物托运处 卡车维修站 理疗室 活字印刷社 木工坊 戏服租赁 果蔬批发部 帆布修补厂 船舶配件行 通勤车站 陶艺教室 水产行 天文社'.split()
groups=[(x+w*s/2,y+h*s/2,names[i],names[i]+'支路',max(w,h)*s*.63) for i,(x,y,s,w,h) in enumerate(zones[:8])]+[(3030,320,cityname,'齿轮街',360)]+[(x,y,n,n+'路',165) for x,y,n,d in neighborhoods[:12]]+[(x,y,n,road,235) for x,y,n,d,road in extra]
cats=[('餐饮','汤面馆 烤饼摊 煎饺铺 豆花店 早茶铺'),('商店','洗衣坊 眼镜行 生鲜店 干货铺 五金店'),('餐饮','咖喱屋 鱼丸铺 炖菜馆 饭团铺 快餐店'),('医疗','药房 牙科诊所 社区门诊'),('公共服务','包裹站 服务中心 公共阅览室 邮务所'),('商店','文具铺 照相馆 花店 旧物店 理发室'),('餐饮','咖啡馆 糖水铺 面包房 冰室 茶座'),('交通','自行车租赁点 停车场 充电站'),('商店','钥匙铺 报刊亭 便利店 果品行'),('工业','电器维修部 零件行 修车铺'),('住宅','公寓 青年旅舍 客栈'),('餐饮','烧烤屋 宵夜档 烩饭馆'),('商店','玩具铺 衣料行 鞋店'),('公共服务','托管中心 消防分站 社区图书馆')]
for i,(x,y,n,road,radius) in enumerate(groups):
 roots=themes[i].split()
 locs=place(x,y,radius,16 if i>=21 else 12 if i!=8 else 42)
 print(n,len(locs),end=' ')
 for j,(xx,yy) in enumerate(locs):
  cat,types=cats[(j-1)%len(cats)]
  suffix=R.choice(types.split())
  if not j:cat,suffix='商店',special[i]
  label=roots[j%4]+suffix
  if j==10 and i in [1,5,9,10,16,18,22,29,32]:label='141 杂货店·'+n+'店';cat='商店'
  if j and j!=10:
   label=['小满','拂晓','久安','南风','三叶','常青','阿吉','燕子','满仓','日和','松子','小麦','灯下','初见','远山','长乐','半夏','合记','来福','白桃','四季','知行','银河','雨后','阿木','小圆','飞鸟','春和','金鱼','新月','向阳','山猫','桥边','福来','木棉','好邻','阿婆','青鸟','白鹭','石榴','一角','小丘','八方','风车','栖木','小鹿','丰年','云朵','七点','丰登','同心','老街','小熊','拾光','橘子','乐活','轻舟','明记','双喜','青石','早安','老陈','福满','常来','小巷','秋实','歇脚','点点','小路','平安','开元','周记'][(j*17+i*11)%72]+suffix
  if i==8:road='贝克福德街' if xx>3100 else '齿轮街'
  if any(p['name']==label for p in pois):label=label+'·'+n+'店'
  put(label,xx,yy,n,cat,{'餐饮':'供应街坊常点的简餐与外带餐点。','医疗':'为附近居民提供日常健康服务。','交通':'方便居民短途换乘与出行。','公共服务':'面向周边住户及通勤人群开放。','工业':'为附近商户提供配件和维修服务。','住宅':'沿街入口通往居住及短租空间。'}.get(cat,'位于'+n+'的沿街商铺。')+'店名与位置为创作补充。',road)
print(len(pois))
guides=dict(zip('六分街 光映广场 黑雁工地旧址 芭莱大厦前 野火镇 厄匹斯港 澄辉坪 映诉湾 罗斯凯利法 布亚斯特城区 未来邦布研究室 吼吼饼铺 片刻闲 录像店营业点 布联邦雕像 齿轮街 贝克福德街 奥蕾莉亚学院 渡口哨站 艾玫尔中央公园 算枢广场 算枢局 能源区'.split(),'录像店、咖啡馆和街机厅聚集的老街。|商场、影院与地铁站环绕的商业中心。|重型机械与施工平台分布在上下两层。|双子塔前的滨水广场，可切换楼层查看通道。|外环公路旁的补给小镇。|沿着码头步道可前往仓库与渔货摊位。|卫非地的山城街区，沿石阶可探访茶铺和药堂。|海湾边的街市与临水步道。|以布亚斯特为中心的特区，沿环路可达学院与算枢广场。|从齿轮街向东穿过公园，即可到达算枢广场。|提供邦布研究与技术服务。|街角饼铺，供应现烤点心。|在街边歇脚，享用饮品和小食。|提供录像带租借及归还服务。|中央公园内的会合地标。|沿街分布着小型修理铺与餐馆。|通往学院和算枢广场的南北向街道。|教学楼与研究设施集中在城区北侧。|渡口附近的出入检查站。|环形步道环绕喷泉与布联邦雕像。|贝克福德街旁的公共广场。|管制区域，访客请先登记。|能源设施集中区，限制通行。'.split('|')))
for p in pois:
 p['address']=p['address'].replace('示意街段 ','').replace('拓展城区','轨道交通' if p['category']=='地铁' else '城区')
 p['hours']=p['hours'].replace('（模拟）','')
 a=p['description'].split('。')[0]
 if re.search('虚构|推|原|创作|门牌|依据|核对|地图|游戏|设想|估计|资料|名称|点位|补绘|模拟|示意|设定|参考|底图|现有|官方|假设',a) or not a:
  a={'地铁':'可搭乘'+'、'.join(p.get('lines',[]))+'线路列车','餐饮':'提供堂食及外带服务','商店':'提供日常零售与到店服务','医疗':'提供健康咨询和基础诊疗服务','交通':'街区公共交通服务点'}.get(p['category'],p['name']+'位于'+p['area']+'，可点击下方按钮查看周边街道')
 p['guide']=guides.get(p['name'],a+'。')
for n,x,y,a in [('望潮居空港',2430,390,'望潮居'),('布亚斯特西站',2670,390,cityname),('渡口空港',2960,702,cityname),('东岬空港',2960,1012,'东岬船厂')]:
 put(n,x,y,a,'交通','空中巴士乘降点。','航站路')
 pois[-1].update(hours='06:00—23:30',guide='空中巴士乘降点，提供跨区接驳服务。')
for p in pois:
 if p['name']==ros:p.update(guide='独立于新艾利都市区的空域机密特区，又称天之算枢。',aliases=['天之算枢','空域机密特区'])
 if p['name']=='吼吼饼铺':p['guide']='吼吼先生经营的饼铺，每日可抽取零食盲盒。'
 if p['name']=='算枢局':p.update(name='算理中枢局',aliases=['算枢局'])
 if p['name']=='布联邦雕像':p.update(name='布连邦雕像',aliases=['布联邦雕像'])
 if p['name']=='磁带录像带修复室':p['name']='拾光录像带修复室'
 if p['name']=='随便观':p['guide']='澄辉坪的道观，拾级而上可俯瞰街市。'
 if p['name']=='片刻闲':p['category']='餐饮'
 if p['name']=='渡口哨站':p['x'],p['y']=2950,653
 if p['name']=='布亚斯特城区':p['category']='街区'
print([(p['name'],round(land.distance(Point(p['x'],p['y'])))) for p in pois[210:] if land.distance(Point(p['x'],p['y']))>0])
