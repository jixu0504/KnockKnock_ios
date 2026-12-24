from pathlib import Path
import json,csv,zipfile,collections,hashlib
D=json.load(open('Eridu-vector.json'));old=json.load(open('v7-final/Eridu-vector.json'))
assert [p['id'] for p in D['pois'][:668]]==[p['id'] for p in old['pois']]
assert [p['name'] for p in D['pois'][:668]]==[p['name'] for p in old['pois']]
Path('Places08.json').write_text(json.dumps(D['pois'],ensure_ascii=False,indent=2))
Path('Metro08.json').write_text(json.dumps(D['metro'],ensure_ascii=False,indent=2))
with open('地点总表08.csv','w',encoding='utf-8-sig') as f:
 w=csv.writer(f);w.writerow(['编号','名称','地区','类别','地址','营业时间','联络编号','坐标X','坐标Y','名称依据','依据链接','位置依据','建筑索引'])
 for p in D['pois']:w.writerow([p.get(k,'') for k in ['id','name','area','category','address','hours','phone','x','y','basis','sourceUrl','positionBasis','front']])
counts=collections.Counter(p['front'] for p in D['pois'] if 'front' in p)
summary=f'''# 敲敲地图 08

| 数据 | 数量 |
|---|---:|
| 地点总数 | {len(D['pois'])} |
| 较上一版增加 | {len(D['pois'])-668} |
| 沿建筑边缘定位的店铺与服务点 | {sum(counts.values())} |
| 带门头的建筑 | {len(counts)} |
| 多门头建筑 | {sum(n>1 for n in counts.values())} |
| 原有点位移至沿街一侧 | {sum('front' in p for p in D['pois'][:668])} |

## 变化

原版 668 个地点的编号和名称全部保留。移除整块地平行斜条住宅布局，使用小巷、院落、绿地与分栋建筑。商铺沿建筑外侧布置，按缩放层级与屏幕碰撞显示。门头以建筑索引归组，可在地点表内按索引查阅。建筑索引仅针对本版。

澄辉坪与映诉湾依据已有分区参考图中可通行区域的形状推导巷道、阶梯和周边建筑。映诉湾增加港池与泊位。罗斯凯利法补绘环形绿地、学院、研究设施与设备场。外环补绘砂岩台地、侵蚀陡坎、干沟与观景点。

## 操作

用浏览器打开 Navigator.html。左上角可搜索、选择地区或按分类筛选。右侧从上至下为明暗切换、收起控件、图层设置。按 M 可收起或恢复。点击地图标识打开详情。双指或滚轮缩放，拖动平移。原图对照、收集物、导出等工具已从常用界面移除。

## 资料边界

这是游戏世界的导航界面设计。地点命名、街道布局和营业信息包含创作。门头仅根据几何距离、可见街巷和建筑边缘推断，不代表游戏内实测出入口。参考图未覆盖的细节与峡谷地貌属于补绘。联络编号不能拨打。未进行真实路径规划，也未接入 iOS 工程。地点来源与坐标依据分列于地点总表。原作及底图版权归原权利人。原始资料索引见名称核对与来源05.md。

浏览器测试覆盖全部地点详情、21 个区域入口、明暗模式、手机横竖屏、楼层切换、分类、搜索、图层设置、点选门头、最小化与恢复。
'''
Path('街区更新08.md').write_text(summary)
files=['Navigator.html','Eridu-vector.json','Places08.json','Metro08.json','地点总表08.csv','街区更新08.md','CityNav08-light.png','CityNav08-dark.png','V8-city-dark-preview.png','V8-canyon-light-preview.png','V8-failume-light-preview.png','V8-sailume-light-preview.png','V8-ros-light-preview.png','V8-phone.png','Phone08-detail-dark.png','Integration/接入敲敲.md','Integration/EriduMapView.swift','sources/原作点位数据.yml','名称核对与来源05.md']
with zipfile.ZipFile('Navigation08.zip','w',zipfile.ZIP_DEFLATED) as z:
 for f in files:z.write(f)
with zipfile.ZipFile('Navigation08.zip') as z:
 assert z.testzip() is None and z.read('Navigator.html')==Path('Navigator.html').read_bytes()
print(summary[:210],Path('Navigation08.zip').stat().st_size)
