VERIFIED='https://github.com/OneDragon-Anything/ZenlessZoneZero-OneDragon/blob/b6e6a4c547bc163b0ba927e946aefc4b6549a324/assets/game_data/map_area.yml'
aliases={'邦巢':'邦巢柜','光映地铁口':'光映站','工地设备区':'机械维修区'}
for p in pois:
 if p['name'] in aliases:p['name']=aliases[p['name']]
 if p['name']=='HIA俱乐部':
  p['x'],p['y']=1144,604;p['area']='HIA俱乐部'
 if p['name']=='热望角':
  p['x'],p['y']=2029,666;p['area']='热望角';p['description']='游戏中独立列出的休闲区域。本图将其邻接港区布置，属于地理推演。'
# Name verification never certifies the exact projected position.
confirmed={0:['报刊亭'],1:['治安局办事处','三Z设计工作室','煮釜火锅店','光映站'],2:['黑雁工地旧址','机械维修区'],4:['芝托邦餐厅'],6:['随便观','饮茶仙','德丰大押','不掩小铺','邦巢柜']}
new={0:[('404演播厅',444,485,'公共'),('噪点水吧',462,467,'餐饮'),('六分街站',218,513,'交通')],
1:[('咖啡店',353,357,'餐饮'),('报刊亭',234,370,'商店'),('拉面店',397,423,'餐饮'),('杂货店',565,461,'商店'),('花店',48,431,'商店'),('步行区域',298,453,'公园')],
2:[('仓储区',97,125,'工业')],
3:[('广场步道',317,330,'公园')],
4:[('上层区域',213,114,'地标'),('下层区域',244,356,'地标')],
5:[('港口步道',266,352,'公园'),('近海石礁',196,386,'地标')],
6:[('汀曼咖啡',491,115,'餐饮'),('好物铺',269,356,'商店'),('邦巢柜',307,289,'公共'),('缆车-澄辉坪站',579,169,'交通'),('览海道',197,98,'公园'),('随便观外庭',401,163,'公园'),('回声室',122,394,'公共')]}
for i,rows in new.items():
 for n,x,y,c in rows:
  if any(p['name']==n and p['area']==names[i] for p in pois):continue
  place(n,x,y,i,c,basis='record')
  confirmed.setdefault(i,[]).append(n)
for p in pois:
 i=names.index(p['area']) if p['area'] in names else -1
 if p['name'] in confirmed.get(i,[]) or p['name'] in ['HIA俱乐部','热望角']:
  p.update(basis='verified',source='社区维护的游戏地图传送点数据（非官方发布）',sourceUrl=VERIFIED,sourceExcerpt=f'{p["area"]} / {p["name"]}',positionBasis='estimated',nameConfidence='cross-checked')
  p['description']=f'名称见社区维护的游戏点位数据。图中位置是依据街区关系估计，尚未核对到原作的精确坐标。'+(' 此处为游戏中独立区域，本图邻接关系为推演。' if p['name'] in ['HIA俱乐部','热望角'] else '')
 if p['basis']=='map':p.update(positionBasis='reference-traced',nameConfidence='reference-sign')
 if p['basis']=='record':p.update(positionBasis='estimated',nameConfidence='local-research-only')
 if p['basis']=='invented':p.update(positionBasis='invented',nameConfidence='invented')
 # Every detail panel keeps invented contact fields separate.
 p['detailsSimulated']=True
# Themeable street names are authored. They label inferred road geometry only.
streetLabels=[(683,1165,'桐荫路',-43),(1069,1470,'学园南路',-90),(1450,1400,'灯桥大道',0),(1920,1200,'南港货运路',0),(2159,1105,'岬湾路',45),(1925,90,'北岸环路',0),(1840,1458,'文体路',-90),(715,700,'环城北路',0),(2188,868,'滨海东路',0)]

# Clickable district labels cover names shown at city zoom.
for i,n in enumerate(names):
 if any(p['name']==n and p['category']=='地区' for p in pois):continue
 place(n,zones[i][3]/2,zones[i][4]/2,i,'地区',M[i]['about'],basis='record')
 pois[-1]['description']='游戏原有地区，街区内部轮廓参考原地图。与其他地区的方位、距离和交通连接均为推演。'
# Region-specific additions favor a small number of unique businesses.
specials=[
 ('桐荫针线社',516,1383,0,'商店','为老居民修补衣物的沿街小铺，门前小院连接背巷。'),
 ('旧影修复室',592,1381,0,'公共','收整老照片与家庭录像的社区工作室，与录像店文化相呼应。'),
 ('白栎中学',912,1460,0,'公共','配有操场与缓冲庭院的学校，是住宅区补绘的一部分。'),
 ('白栎体育场',975,1478,0,'公共','面向社区的跑道球场，入口连接学校南侧步道。'),
 ('青禾夜读屋',882,819,0,'公共','住宅区中的小型阅读空间，沿支路设置安静出入口。'),
 ('黑雁液压工坊',602,544,2,'工业','为附近工地设备提供液压管线和工具维护。'),
 ('齿轨零件行',510,602,2,'商店','面向机械维修片区销售零件与劳保物资。'),
 ('车辙补给铺',194,844,4,'商店','面向外环车队供应密封食品、饮水和随车工具。'),
 ('落日轮胎屋',247,792,4,'工业','沿外环公路布置的轮胎修补棚，留出车辆掉头场地。'),
 ('长途车队休息院',164,785,4,'住宅','供长途驾驶员短住的院落与停车区。'),
 ('海雾船具行',2074,1064,5,'商店','为港区提供缆绳、雨具和小型船具。'),
 ('潮汐冷链仓',2181,1111,5,'工业','港区后方的冷藏与短驳仓储设施。'),
 ('岬湾转运中心',2266,1445,5,'工业','连接货运支路的仓配中转场。'),
 ('北岸茶器作坊',1839,217,6,'商店','依照卫非地茶馆与旧城气质补充的小型茶器店。'),
 ('听风石阶',1911,211,6,'公园','沿坡地串联住宅与山门方向的步行台阶。'),
 ('风铃竹编铺',1972,115,6,'商店','为高地旧城生活提供篮具与小型编织品。'),
 ('望潮鱼汤铺',2295,429,7,'餐饮','临海住宅区的家常鱼汤铺，早市与港口班次相呼应。'),
 ('归帆灯具修理',2360,368,7,'工业','为沿湾住户与小船维修防潮灯具。'),
 ('灯桥旧书集',1413,1320,1,'商店','商住混合区的二手书铺与周末小集。'),
 ('海风展览馆',1071,571,3,'公共','滨水文化街区的小型城市记忆展馆。'),
 ('海堤剧场',1144,549,3,'公共','连接步行绿地与沿海支路的社区演出空间。')]
for n,px,py,a,c,d in specials:place(n,px,py,a,c,d,local=False)
# Sports and civic footprints use distinct geometry and remain explicitly inferred.
field=box(940,1444,1015,1490).buffer(-18).buffer(18)
add(field,'#dfb89f',0,1,0,'sports')
add(field.buffer(-4),'#f8ead9',0,2,0,'sports')
add(field.buffer(-5),'#dca98b',0,2,0,'sports')
add(box(951,1453,1004,1481),'#a7c7a6',0,1,0,'sports')
add(LineString([(977,1454),(977,1481)]),'#f6fff4',.7,2,0,'sports')
add(Point(977,1467).buffer(5).boundary,'#f6fff4',.7,2,0,'sports')
for g in [box(885,1440,929,1452),box(885,1455,897,1492),Point(1064,566).buffer(12).difference(Point(1064,566).buffer(5))]:
 building(g,0,color='#c4d2df')
for p in pois:
 if 'positionBasis' not in p:p.update(positionBasis='invented',nameConfidence='invented',detailsSimulated=True)
# Consistent station names, single detail record per station.
for m in metro:
 for st in m['stations']:
  if st['name']=='光映广场':st['name']='光映'
for p in pois:
 if p['name']=='光映广场站':p['name']='光映站'
seen=set();dedup=[]
for p in pois:
 key=p['name']
 # Keep one district card for each city area and remove redundant landmark cards.
 if p['category']=='地区':
  twin=next((v for v in dedup if v['name']==p['name']),None)
  if twin:
   twin['category']='地区';twin['description']=p['description'];continue
 if key in ['六分街站','光映站','邦巢柜']:
  if key in seen:continue
 seen.add(key);dedup.append(p)
pois=dedup
for m in metro:
 for st in m['stations']:
  p=next(p for p in pois if p['name']==st['name']+'站')
  p.update(x=st['x'],y=st['y'],category='地铁',lines=[l['id'] for l in metro if any(s['name']==st['name'] for s in l['stations'])])
  if st['name'] in ['六分街','光映']:
   p.update(basis='verified',source='社区维护的游戏地图点位数据（站名）',sourceUrl=VERIFIED,positionBasis='estimated',description='原作已有站名。此处站位、线路连接与运营信息均为推演，实际出入口位置尚未精确核对。')
# Metro line membership appears in the integration data and the detail panel.
# Mark descriptive names accurately instead of implying they are canonical place names.
descriptive=['光映广场停车场','工地升降平台','施工管理用房','芭莱临水广场','芭莱广场雕像','芭莱东侧步梯','芭莱西侧步梯','野火镇升降梯','野火镇停车场','厄匹斯港西栈桥','厄匹斯港东栈桥','港区储物柜']
for p in pois:
 if p['name'] in names:
  p.update(basis='verified',source='SenseOS 分区地图索引与底图',sourceUrl=SOURCE_MAP,positionBasis='reference-traced')
 if p['name'] in descriptive:
  p.update(basis='invented',nameConfidence='descriptive-label',positionBasis='reference-traced',source='原图可见设施，本图采用描述性名称')
  p['description']='根据原图或现有地区资料中的设施，以功能作描述性命名，不代表游戏正式名称。门牌、开放时间与联络编号均为模拟。'
 if p['category']=='地铁':p['hours']='06:00—23:30（全线模拟时刻）'
 if p['category']=='地区':p['hours']='区域概览，无营业时间'
for n,px,py,a,c,d in [
 ('141 杂货店·南港分店',2085,1145,5,'商店','采用原作 141 杂货店品牌设想的港口分店，服务仓储工人与夜班司机。原作品牌名称有依据，此分店与选址为创作。'),
 ('141 杂货店·灯桥分店',1468,1328,1,'商店','采用原作 141 品牌补设的通勤便利店。分店和位置为创作。'),
 ('141 杂货店·青禾分店',920,812,0,'商店','采用原作 141 品牌设想的社区门店，面向周边住户。分店和位置为创作。')]:
 place(n,px,py,a,c,d,local=False)
 pois[-1].update(positionBasis='invented',nameConfidence='fictional-branch',detailsSimulated=True,brandSource=SOURCE_MAP)
for n,p in enumerate(pois,1):
 p['id']=f'poi-{n:03}';p['phone']=f'ER-{n:04}'
