from collections import Counter,defaultdict
from shapely import get_parts
from shapely.prepared import prep
import re
old=json.load(open('v7-final/Eridu-vector.json'))
names,zones,pois,metro,neighborhoods,streetLabels=[old[k] for k in ('names','zones','pois','metro','neighborhoods','streetLabels')]
streetLabels.extend([(1637,119,'青石街',-88),(1659,151,'辉瓷街',-9),(2153,217,'西埠街',0),(2264,193,'听潮路',-13)])
# Organize the campus, civic square and central gardens independently of the street plots.
for x0,y0,r0 in [(3030,315,37),(3190,315,17)]:
 add(Point(x0,y0).buffer(r0),park)
 for r1 in [r0*.45,r0*.78]:trail(Point(x0,y0).buffer(r1).boundary,2,1)
 for a in range(0,360,45):
  trail(rotate(LineString([(x0,y0),(x0+r0,y0)]),a,origin=(x0,y0)),2.3,1)
 add(Point(x0,y0).buffer(r0*.3),water)
 add(Point(x0,y0).buffer(3),'#c4ccd3')
for x0,y0 in [(2820,315),(3190,120),(3030,475),(3340,315),(2960,620)]:
 for j in [-1,1]:
  for k in range(6):
   add(box(x0+j*12-1,y0-6+2*k,x0+j*12+1,y0-5+2*k),'#d9dfe4',0,3)
# A small roadside service court in the outer canyon.
trail(LineString([(145,685),(168,754),(212,823),(214,881),(262,941),(360,925)]),6,0)
for x0,y0 in [(176,785),(225,806),(188,849),(238,861),(215,912)]:
 building(rotate(box(x0-10,y0-6,x0+10,y0+6),-12))
trail(isle.buffer(-7).boundary,2.7,1,'#fffcf4')
# Exact proximity to streets and unobstructed frontage.
roads8=[l for w,l in ar+new]+walks
roads8=[l for l in roads8 if not l.is_empty]
rt=STRtree(roads8)
facades=[g for g in facades if g.is_valid and g.area>48 and land.covers(g.representative_point()) and g.distance(Point(3030,315))>39]
tree=STRtree(facades)
access=[]
for idx,g in enumerate(facades):
 a=list(g.simplify(.55).exterior.coords)
 for u,v in zip(a,a[1:]):
  length=math.dist(u,v)
  if length<6:continue
  count=min(5,max(1,int(length/10)))
  for j in range(count):
   t=(j+.5)/count;pt=Point(u[0]*(1-t)+v[0]*t,u[1]*(1-t)+v[1]*t)
   road=roads8[rt.nearest(pt)]
   dist=pt.distance(road)
   if dist<.5 or dist>23:continue
   target=nearest_points(pt,road)[1]
   vec=(target.x-pt.x,target.y-pt.y)
   if abs((v[0]-u[0])*vec[0]+(v[1]-u[1])*vec[1])>.78*length*dist:continue
   if g.contains(Point(pt.x+vec[0]/dist,pt.y+vec[1]/dist)):continue
   line=LineString([pt,target])
   if any(h!=idx for h in tree.query(line,predicate='crosses')):continue
   if not land.contains(pt):continue
   access.append((idx,pt,dist,target))
print('footprints',len(facades),'frontage candidates',len(access))
source=STRtree([a[1] for a in access])
busy=defaultdict(list);counts=Counter()
def allowed(pt,gap=8):
 x,y=int(pt.x//10),int(pt.y//10)
 return all(math.dist((pt.x,pt.y),q)>gap for i in range(x-1,x+2) for j in range(y-1,y+2) for q in busy[i,j])
def reserve(x,y):busy[int(x//10),int(y//10)].append((x,y))
def snap(p,a):
 idx,pt,d,b=a
 p.update(x=round(pt.x,2),y=round(pt.y,2),front=idx,positionBasis='frontage')
 reserve(pt.x,pt.y);counts[idx]+=1
 # Entrance tick faces the street, not the interior.
 dx,dy=(b.x-pt.x)/d,(b.y-pt.y)/d
 add(LineString([(pt.x-1.25*dy,pt.y+1.25*dx),(pt.x+1.25*dy,pt.y-1.25*dx)]),'#adbac2',.68,4,0,'entry')
for p in pois:
 if p['category'] not in ['餐饮','商店','医疗','工业','公共服务','公共'] :
  reserve(p['x'],p['y']);continue
 pt=Point(p['x'],p['y'])
 ids=source.query(pt,predicate='dwithin',distance=39 if p['basis']=='invented' else 12)
 choices=[access[j] for j in ids if allowed(access[j][1],6)]
 if choices:snap(p,min(choices,key=lambda a:a[1].distance(pt)+a[2]*.18))
 else:reserve(pt.x,pt.y)
print('moved',sum(counts.values()))
centers=[(x+w*s/2,y+h*s/2,names[i]) for i,(x,y,s,w,h) in enumerate(zones[:8])]+[(x,y,n) for x,y,n,_ in neighborhoods]
def area8(x,y):
 if x>2520 and y<800:return cityname
 for i,a in enumerate(areas):
  if a.contains(Point(x,y)):return names[i]
 return min(centers,key=lambda a:(a[0]-x)**2+(a[1]-y)**2)[2]
prefix='麦田 雨巷 日升 早稻 糖心 森野 九月 青梅 晴空 朝夕 三川 远帆 弯月 百味 满记 顺兴 榆木 黄昏 松风 金穗 春芽 山樱 海角 新桥 木屋 小满 半日 千叶 四喜 青竹 沐光 乐町 阿七 赤豆 南门 东里 老徐 林记 大福 平野 若水 暖阳 大树 薄荷 茉莉 老方 果然 星野 白露 和风 鲜达 林间 好友 久安 常乐 连城 丰乐 向南 晓春 新源 海风 浮云 招财 北星 石榴 芽芽 小林 无忧 三和 半岛 青鸟 一品 小周 铁皮 拾壹 白塔 来记 河西 音匣 街口 豆丁 晚晴 联丰 大成 银杏 云杉 金橙 紫藤 白鸽 柳岸 老杨 阿婆 东升 五号 七里 云海 晴川 南瓜 大吉 造物 花田 潮汐 椰子 夜猫 银铃 秋叶 木槿 星光 三角 小桃 乐家 泰和 叮咚 岛屿 麦穗 花生 久味 松果 暮色 六月 原野 老街 北山 新月 小路'.split()
food='面包房 家常菜 煎饼铺 馄饨店 鱼丸店 果汁吧 炸鸡店 茶室 饭团铺 便当店 烧烤屋 甜品屋 汤面馆 冰室 烤鱼店 糕饼铺 牛肉饭 咖啡馆 糖水铺 早餐加盟'.replace('早餐加盟','早餐铺').split()
retail='花店 五金行 童装店 茶行 鞋店 书屋 生鲜超市 米行 服饰店 钟表行 眼镜店 玩具店 便利店 水果店 户外用品店 家居馆 文具店 杂货铺 面料行 电器行 烟具店'.replace('烟具店','唱片行').split()
service='照相馆 洗衣坊 缝纫铺 打印店 手机维修 寄存处 理发店 配钥匙 链条维修 宠物护理 皮具养护 电器维修 旅店 快递站'.split()
regional={'澄辉坪':'茶楼 瓷器铺 香料行 竹器铺 酥饼坊 绣坊','映诉湾':'船具行 海味铺 渔具行 海鲜排档 水产铺 潜水用品店','野火镇':'轮胎铺 汽修厂 零件行 皮具铺 工具行 公路餐厅','布亚斯特城区':'钟表行 发条工坊 精密仪表店 学院书店 机械玩具铺 铜器行','桐荫里':'针线铺 粥铺 美发店 粮油店 豆腐坊','厄匹斯港':'鱼市 冰鲜行 船具铺 渔具店'}
used={p['name'] for p in pois}
def shop8(a):
 idx,pt,d,target=a
 x,y=pt.coords[0];area=area8(x,y);n=len(pois)+1
 industrial=any(k in area for k in ['工业','船厂','工地','物流','仓储','机务','车场'])
 for _ in range(120):
  cat,opts=rng.choice([('餐饮',food)]*3+[('商店',retail)]*3+[('生活服务',service)]*2+[('医疗',['药房','牙科诊所','康复中心'])])
  if industrial and rng.random()<.68:cat,opts='工业','汽配行 劳保用品店 机修铺 货运站 轮胎行 仓储服务部 电焊铺'.split()
  if area in regional and rng.random()<.43:
   opts=regional[area].split();cat='商店'
  suffix=rng.choice(opts)
  if suffix in ['茶楼','粥铺','海鲜排档','酥饼坊','公路餐厅']:cat='餐饮'
  name=rng.choice(prefix)+suffix
  if name not in used:break
 else:return
 used.add(name)
 city=ros if area==cityname else '新艾利都'
 street='贝克福德街' if area==cityname and x>3100 else '齿轮街' if area==cityname else ''
 address=city+' · '+area+' · '+street+str((idx+13)%997+1)+' 号 '+chr(65+min(25,counts[idx]))+' 铺'
 hours={'餐饮':'07:00—22:00','商店':'09:00—21:00','生活服务':'09:30—19:30','医疗':'08:00—18:00','工业':'07:30—18:30'}[cat]
 if suffix in ['早餐铺','面包房','煎饼铺']:hours='06:00—14:00'
 if suffix in ['便利店','旅店']:hours='全天开放'
 if suffix in ['烧烤屋','海鲜排档']:hours='16:00—次日 01:00'
 direction=('东' if target.x>x else '西') if abs(target.x-x)>abs(target.y-y) else ('南' if target.y>y else '北')
 guide=area+'沿街'+suffix+'，入口在楼体'+direction+'侧。'
 p=dict(id=f'poi-{n:03}',name=name,area=area,category=cat,basis='invented',source='临街商铺补充',sourceUrl='',floor=0,description=guide,guide=guide,address=address,phone=f'ER-{n:04}',hours=hours,level=4,detailsSimulated=True,nameConfidence='invented',tier=rng.choice([1,2,2,3]))
 pois.append(p);snap(p,a)
groups=defaultdict(list)
for a in access:groups[a[0]].append(a)
for idx,group in groups.items():
 g=facades[idx];x,y=g.centroid.coords[0]
 central=any(a.contains(g.centroid) for a in areas) or isle.contains(g.centroid) or 390<x<1750 and 860<y<1650
 quota=min(5 if central else 3,1+int(g.length/(43 if central else 67)))
 if not central and rng.random()<.27:continue
 for a in sorted(group,key=lambda a:a[2]+rng.random()*5):
  if counts[idx]>=quota:break
  if allowed(a[1],8 if central else 12):shop8(a)
print('shops total',len(pois),'buildings with shops',len(counts),'multiple',sum(q>1 for q in counts.values()))
assert all(facades[p['front']].boundary.distance(Point(p['x'],p['y']))<.7 for p in pois if 'front' in p)
for n,x,y,c in [('赤砂峡谷',221,711,'峡谷'),('风蚀台地',135,111,'山地'),('双崖垭口',398,340,'山地'),('落日岩台',266,995,'山地'),('红石干谷',101,1164,'峡谷'),('长风岭',482,85,'山地'),('西坡观景台',102,742,'观景台'),('石拱营地',196,926,'营地')]:
 t=len(pois)+1
 pois.append(dict(id=f'poi-{t:03}',name=n,x=x,y=y,category=c,area='外环',guide='野火镇附近的'+c+'，沿砂岩台地与干谷分布。',description=n,basis='invented',source='外环地形补绘',sourceUrl='',address='新艾利都 · 外环 · '+n,phone=f'ER-{t:04}',hours='全天开放',floor=0,detailsSimulated=True,positionBasis='estimated',terrain=True))
