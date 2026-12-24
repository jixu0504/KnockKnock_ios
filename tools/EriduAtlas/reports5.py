import json,csv,collections
from pathlib import Path
d=json.load(open('Eridu-vector.json'));P=d['pois']
counts=collections.Counter(p['basis'] for p in P);print(counts)
Path('Places05.json').write_text(json.dumps(P,ensure_ascii=False,indent=2))
Path('Metro05.json').write_text(json.dumps(d['metro'],ensure_ascii=False,indent=2))
with open('地点总表05.csv','w',encoding='utf-8-sig',newline='') as f:
 w=csv.writer(f);w.writerow(['ID','名称','地区','类别','名称依据','位置依据','简介','模拟地址','虚构联络编号','模拟开放时间','来源','来源链接'])
 for p in P:w.writerow([p['id'],p['name'],p['area'],p['category'],p['basis'],p.get('positionBasis'),p['description'],p['address'],p['phone'],p['hours'],p['source'],p.get('sourceUrl','')])
with open('虚构与推演清单05.md','w') as f:
 f.write('# V5 创作补充与推演清单\n\n以下为本地图创作，不代表游戏官方设定。原作名称与底图几何尽量保留，跨区方位和所有新街路仍属推演。\n\n')
 f.write('## 片区设计\n\n| 创作片区 | 依附地区 | 设计理由 |\n|---|---|---|\n')
 for row in d['neighborhoods']:
  x,y,n,desc=row;closest=min(P,key=lambda p:(p['x']-x)**2+(p['y']-y)**2);f.write(f'|{n}|{closest["area"]}|{desc}|\n')
 f.write('\n## 全部创作与描述性名称\n\n“描述性名称”指底图有相应设施，但名称由本图为导航阅读而补写。“分店设想”指原作品牌的新分店选址。\n\n| 名称 | 地区 | 性质 | 简介与选址理由 |\n|---|---|---|---|\n')
 for p in P:
  if p['basis']=='invented':
   kind='描述性名称' if p.get('nameConfidence')=='descriptive-label' else '分店设想' if p.get('nameConfidence')=='fictional-branch' else '创作补充'
   f.write(f'|{p["name"]}|{p["area"]}|{kind}|{p["description"]}|\n')
 f.write('\n## 地铁网络\n\n线路编号、颜色、走向、换乘关系、未确认站名与运营时间均为创作。六分街站与光映站的名称可在社区维护游戏数据中找到，图中站位与换乘关系仍属推演。\n\n|线路|推演停站顺序|\n|---|---|\n')
 for m in d['metro']:f.write('|'+m['id']+' '+m['name']+'|'+' → '.join(s['name'] for s in m['stations'])+'|\n')
with open('名称核对与来源05.md','w') as f:
 f.write('# V5 名称核对与来源\n\n此文件区分名称依据与坐标依据。核对名称并不等于验证了门牌、相邻关系或具体坐标。所有电话式联络编号、门牌、营业时间都为模拟。\n\n')
 f.write('## 主要来源\n\n')
 f.write('- 社区维护的游戏点位数据，已通过 GitHub Contents API 获取并保存快照。非官方发布资料。\n  https://github.com/OneDragon-Anything/ZenlessZoneZero-OneDragon/blob/b6e6a4c547bc163b0ba927e946aefc4b6549a324/assets/game_data/map_area.yml\n')
 f.write('- SenseOS 分区地图索引及手绘底图，2026-11-06 标记版本。其资源署名指向绳网情报站，地图和图标版权仍归原权利人。\n  https://senseos.gg/wiki/zenless-zone-zero/interactive-map/\n')
 f.write('- 项目已有的《绝区零_世界观与地区_敲敲导入版.md》，作为待核对线索。该文档声明部分条目未附原始链接，故未将这些名称自动视为已证实。\n')
 f.write('- 对未取得内容的页面未据此作确认。部分外部 Wiki 页面为空或连接失败，未作为有效依据。\n\n')
 f.write('## 名称记录\n\n|名称|地区|依据级别|落点依据|来源|\n|---|---|---|---|---|\n')
 kinds={'verified':'已交叉核对（社区地图资料）','map':'底图店招','record':'已有资料，尚待再次核对'}
 for p in P:
  if p['basis']!='invented':
   f.write(f'|{p["name"]}|{p["area"]}|{kinds[p["basis"]]}|{p.get("positionBasis","estimated")}|{p["source"]}|\n')
 f.write('\n注意：HIA 俱乐部与热望角在点位数据中各自作为独立区域列出，本地图邻接位置属于推演。澄辉坪和映诉湾仅能依据底图恢复通行空间轮廓，店面在这些轮廓上的精确位置尚未逐点确认。\n')
