import json, shutil
from pathlib import Path
p=Path('Eridu-vector.json')
d=json.loads(p.read_text())
# Keep all existing district images and local geometry. Add a subdued world context layer.
ctx=[
 ['M0,0 L900,0 L1030,270 L940,520 L620,650 L300,540 L0,620 Z','#eadfc9',0,0,0,'terrain',[0,0,1030,650]],
 ['M0,640 L300,540 L620,650 L780,1020 L590,1370 L210,1450 L0,1320 Z','#e8d4b6',0,0,0,'terrain',[0,540,780,910]],
 ['M0,1480 L420,1370 L780,1430 L1040,1700 L980,2380 L0,2380 Z','#eadfca',0,0,0,'terrain',[0,1370,1040,1010]],
 ['M1010,0 L1570,0 L1730,210 L1600,410 L1210,460 L980,280 Z','#e6eef0',0,0,0,'water',[980,0,750,460]],
 ['M1550,0 L3560,0 L3560,310 L3270,370 L2990,290 L2700,410 L2410,330 L2100,460 L1780,330 Z','#e9eef0',0,0,0,'water',[1550,0,2010,460]],
 ['M1080,610 L1480,470 L1900,540 L2240,720 L2190,980 L1790,1070 L1400,950 Z','#e3e9d9',0,0,0,'greenbelt',[1080,470,1160,600]],
 ['M430,1120 L760,980 L1080,1080 L1280,1370 L1180,1640 L830,1690 L530,1500 Z','#d9d0b9',0,0,0,'industrial',[430,980,850,710]],
 ['M2140,620 L2620,480 L3150,650 L3330,980 L3010,1150 L2570,1040 L2250,900 Z','#ded8cc',0,0,0,'terrain',[2140,480,1190,670]],
 ['M2370,1260 L2850,1140 L3390,1280 L3560,1540 L3560,2380 L2830,2380 L2520,2050 Z','#e5dbc7',0,0,0,'terrain',[2370,1140,1190,1240]],
]
# Insert after the first broad base layer so local districts and street detail stay on top.
idx=1
d['paths'][idx:idx]=ctx
# Macro labels are intentionally sparse and secondary to district labels.
labels=d.setdefault('labels',[])
for item in [(180,250,'罗斯凯利法','area',0,None),(280,880,'西侧荒地','area',0,None),(620,1530,'工业缓冲带','area',0,None),(1330,250,'北部水域','area',0,None),(2580,520,'东部丘陵','area',0,None),(3020,1980,'外环地带','area',0,None)]:
    if not any(len(x)>2 and x[2]==item[2] for x in labels): labels.append(list(item))
# Add a modest set of macro connectors for visual orientation only. They are not road data.
d['paths'].extend([
 ['M220,1040 C500,920 760,890 1040,950 S1510,1030 1810,920 S2360,820 2700,940 S3200,1060 3500,920','#d8a957',7,1,0,'arterial',[220,820,3280,260]],
 ['M730,2350 C830,2040 920,1750 1100,1460 S1420,1030 1600,730 S1900,430 2140,180','#cda4cf',5,1,0,'arterial',[730,180,1410,2170]],
 ['M300,420 C580,550 710,700 900,860 S1280,1110 1540,1240','#caa36b',5,1,0,'arterial',[300,420,1240,820]],
])
d['worldLayout']={'version':'world-context-1','source':'public-overview-and-inference','localDistrictsPreserved':True,'routingUnaffected':True}
p.write_text(json.dumps(d,ensure_ascii=False,separators=(',',':')))
