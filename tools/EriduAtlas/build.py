from PIL import Image,ImageDraw,ImageFont
import glob,json,math
M=json.load(open('map'))['maps']
a=Image.new('RGB',(4200,3000),'#19252b');d=ImageDraw.Draw(a)
def label(x,y,t,s=40,c='#f0f4ee'):
 d.text((x,y),t,font=ImageFont.truetype(glob.glob('/System/Library/AssetsV2/*/*/AssetData/PingFang.ttc')[0],s),fill=c)
for x in range(0,4200,70):d.line((x,0,x,3000),'#233239',2)
for y in range(0,3000,70):d.line((0,y,4200,y),'#233239',2)
d.polygon([(0,315),(4200,315),(4200,2150),(3300,2000),(2800,1600),(2600,650),(0,575)],'#24536b')
lime='#daf764'
label(110,55,'绝区零   /   新艾利都街区拼接推演',95)
label(115,205,'黄虚线为假设连接    ·    蓝色为示意水域    ·    各图独立缩放，图上方向与距离未经测绘',42,lime)
label(1350,385,'滨 水 地 带    /    河 岸 与 港 区 的 连 续 性 待 核 实',44)
def route(*pts):
 for (x,y),(u,v) in zip(pts,pts[1:]):
  n=int(math.hypot(u-x,v-y)/40)
  for j in range(n):
   def at(k):return (x+(u-x)*k/n,y+(v-y)*k/n)
   d.line([at(j),at(j+.57)],lime,10)
route((420,1150),(420,2140),(1450,2140))
route((1550,2070),(1550,1450),(1950,1450),(1950,970),(2260,970))
route((2220,1010),(2220,1420))
route((1950,1450),(1080,1450),(1080,880))
route((2580,1560),(3060,1560))
route((3500,1700),(3500,2250))
N='六分街 光映广场 黑雁工地旧址 芭莱大厦前 野火镇 厄匹斯港 澄辉坪 映诉湾'.split()
for i,x,y,w in [(4,90,630,620),(2,825,660,800),(3,2050,525,660),(1,2070,1410,800),(0,1130,1770,900),(5,3050,1080,1000),(6,2690,2170,650),(7,3440,2170,650)]:
 b=Image.open(M[i]['id']+'.webp').convert('RGB');h=int(w*b.height/b.width)
 a.paste(b.resize((w,h)),(x,y));d.rectangle((x,y+h,x+w,y+h+78),'#0c151b')
 label(x+18,y+h+6,'%02d    '%(i+1)+N[i],42,lime)
label(100,1650,'外环',52)
label(105,1740,'野火镇单列于城区外围',32)
label(3000,640,'港区',52)
label(3000,730,'按码头朝水一侧摆放',35)
label(3000,795,'与卫非地之间仅示意跨区关系',35)
label(2940,2030,'卫非地   /   独立插图',43)
label(100,2830,'底图    绳网情报站  ×  SenseOS     /     © COGNOSPHERE                                     非官方推演    ·    不用于游戏内导航',38)
a.save('Eridu.png');a.resize((840,600)).save('test.jpg')
with open('Atlas.html','w') as f:
 print('<meta charset=utf-8><title>新艾利都图集</title><style>body{background:#19252b;color:white;font:18px system-ui;margin:3%}a{color:#daf764}img{width:100%}main{display:grid;grid-template-columns:repeat(auto-fit,minmax(320px,1fr));gap:24px}</style><h1>新艾利都 / 分区图集</h1>点击查看原尺寸 · 虚线均为推测。六分街按住宅街接入商业区，工地外接支路。芭莱与港口按水岸朝向排列，未证实共用一条河道。其余探索区缺少公共坐标，单独列出。<p><a href="https://senseos.gg/wiki/zenless-zone-zero/interactive-map/">SenseOS</a> · <a href="https://baike.mihoyo.com/zzz/wiki/channel/map/2/97">绳网情报站</a> © COGNOSPHERE</p><a href="Eridu.png"><img src="Eridu.png"></a><main>',file=f)
 for i,m in enumerate(M):
  p=m['id']+'.webp';print(f'<a href="{p}">{i+1:02}　{N[i] if i<8 else m["name"]} · {m["sub"]}<img src="{p}"></a>',file=f)
