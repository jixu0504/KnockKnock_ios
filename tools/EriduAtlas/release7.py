from pathlib import Path
import json,csv,zipfile,collections
D=json.load(open('Eridu-vector.json'));old=json.load(open('v6-final/Eridu-vector.json'))
Path('Places07.json').write_text(json.dumps(D['pois'],ensure_ascii=False,indent=2))
Path('Metro07.json').write_text(json.dumps(D['metro'],ensure_ascii=False,indent=2))
with open('地点总表07.csv','w',encoding='utf-8-sig') as f:
 w=csv.writer(f);w.writerow(['编号','名称','地区','类别','地址','营业时间','联络编号','坐标X','坐标Y','名称依据','依据链接','位置依据'])
 for p in D['pois']:w.writerow([p[k] for k in ['id','name','area','category','address','hours','phone','x','y','basis','sourceUrl','positionBasis']])
lines=['# 扩建与新增设施清单','',
'地图界面按日常导航方式展示。此表单独保留名称与布局的来源，供后续内容维护。','',
f'点位由 {len(old["pois"])} 个增加至 {len(D["pois"])} 个。原有点位坐标保留。总览范围由 2400×1600 扩大到 3560×2380，约为原来的 2.2 倍。这里的面积是画布范围，没有对应真实距离。','',
'## 新增街区','',
'| 街区 | 功能特色 | 部分新设施 |','|---|---|---|']
for x,y,n,desc in D['neighborhoods'][12:]:
 names=[p['name'] for p in D['pois'][210:] if p['area']==n and p['category']!='街区'][:5]
 lines.append('|'+n+'|'+desc+'|'+'、'.join(names)+'|')
lines+=['','## 罗斯凯利法的补入','',
'前版把地图索引固定截取为前 8 张地图，未纳入罗斯凯利法和布亚斯特资料，属于整理范围遗漏。原有资料快照包含布亚斯特的传送点名称。','',
'官方 3.0 说明称罗斯凯利法为空域机密特区，又称天之算枢。此版本补入布亚斯特城区的学院、公园、研究室、街道、算理中枢局、能源区和商铺。画面上的岛状轮廓、跨区方向、街道路网、建筑与坐标均为导航场景创作，没有原作测绘依据。跨区交通使用空中巴士虚线，没有把该区域作为现实地理关系绘制。','',
'官方说明 https://zenless.hoyoverse.com/zh-cn/news/164775','',
'社区点位快照见 sources/原作点位数据.yml。布亚斯特的部分名称仅有社区数据依据，保留在数据字段中，不作为官方确认。','',
'## 街边店与公共设施','',
'原有街区补入餐馆、杂货、洗衣、修理、药房、邮务、书店、理发等设施。新增区分别增加货车服务、剧团舞美、果蔬批发、陶艺与船舶维修等业务。连锁分店位置属于创作。','',
'## 交互修复','',
'- 收起及恢复控件时保留视角与缩放，保留唯一恢复按钮。M 快捷键在文字输入时停用。','- 调整窗口尺寸保留地图中心与缩放。','- 修复两指手势结束后误触地点。','- 地名绘制移到地铁线路上方，修复部分标签互相遮盖。','- 搜索支持别名、地址以及全部匹配结果，精确名称优先。','- 搜索设施后自动显示相应图层。','- 手机详情正文可滚动，定位按钮固定。点击定位后关闭详情展示地图。','- 同步楼层按钮选中态。','- 补齐旧主路进入扩建区的连接。','- 导出时临时隐藏控件，让被控件遮挡的文字可以显示。','',
'## 验证与范围','',
'Chrome 浏览器自动检查全部地点详情、明暗主题、21 个地区入口、楼层、搜索、收起、恢复、窗口变化、320 像素手机宽度和横屏布局。无脚本异常。旧版 210 个点位坐标均保留。','',
'原图对照仍覆盖最初 8 区，罗斯凯利法采用名称资料补绘。地图没有真实地理坐标和可用于导航的完整道路拓扑。联络编号不是真实电话号码。此版仍是独立 HTML，未接入 iOS 工程，未进行真机验收。','']
Path('扩建与新增设施清单07.md').write_text('\n'.join(lines))
Path('读我07.txt').write_text('敲敲地图 V7\n\n打开 Navigator.html 即可使用，可离线运行。刷新已打开页面可载入新版。\n\n右上角第二个按钮一键收起及恢复控件，电脑端也可按 M。收起后只保留恢复按钮，地图仍可拖动缩放。\n\n搜索支持罗斯凯利法、天之算枢、商店、地区与地址。原图对照覆盖最初 8 区。\n\n点位共 668 个，地图保留敲敲明暗两套控件风格。详情按日常导航方式展示，来源记录另见地点总表07.csv 和扩建与新增设施清单07.md。\n\n未接入敲敲工程，Integration 中的包装示例需要在实际工程内集成和真机测试。\n所有版权归原作和素材权利人。街道布局与联络资料为世界内创作，不能用于现实导航。\n')
files=['Navigator.html','Eridu-vector.json','Places07.json','Metro07.json','地点总表07.csv','扩建与新增设施清单07.md','读我07.txt','CityNav07-light.png','CityNav07-dark.png','Overview07-preview.png','Roscaelifer07-preview.png','Phone07-light.png','Phone07-dark.png','Integration/接入敲敲.md','Integration/EriduMapView.swift','sources/原作点位数据.yml']
with zipfile.ZipFile('Navigation07.zip','w',zipfile.ZIP_DEFLATED) as z:
 for f in files:z.write(f)
assert zipfile.ZipFile('Navigation07.zip').testzip() is None
print(len(D['pois']),len(D['paths']),Path('Navigation07.zip').stat().st_size)
