"""Build a navigation-style, source-aligned atlas from the supplied overview."""
from pathlib import Path
import json
import cv2
import numpy as np
from PIL import Image
ROOT=Path(__file__).resolve().parent
SRC=ROOT/'reference.png';CROP=ROOT/'reference-crop.png';OUT=ROOT/'reference-styled.png'
W,H=3761,1740;TOP=108
src=cv2.imread(str(SRC),cv2.IMREAD_COLOR)
if src is None or src.shape[:2]!=(1960,3761):raise RuntimeError('reference.png must be 3761 x 1960')
bgr=src[TOP:TOP+H].copy();gray=cv2.cvtColor(bgr,cv2.COLOR_BGR2GRAY)
cv2.imwrite(str(CROP),bgr,[cv2.IMWRITE_PNG_COMPRESSION,3])
# OCR-guided masks remove original UI labels while leaving nearby topography intact.
boxes=[(257,180,432,229),(317,224,377,251),(262,599,438,646),(159,661,284,687),(574,677,711,704),(1323,1283,1449,1322),(1252,1457,1471,1503),(1301,1501,1416,1529),(1700,1021,1815,1065),(1689,1065,1820,1092),(2236,633,2383,677),(3176,633,3258,661),(2558,661,2673,705),(2334,1065,2482,1114),(2351,1108,2471,1141),(2137,1136,2214,1179),(2192,1310,2269,1338),(3449,1310,3597,1354),(3466,1354,3581,1382),(3132,1594,3242,1622),(2110,1627,2242,1661),(2083,1747,2198,1791),(3094,1752,3280,1798),(2885,827,2985,860),(2940,956,3020,984),(3160,1028,3220,1065),(3336,889,3394,927),(2690,1058,2790,1092),(3190,1445,3250,1482),(1490,1065,1565,1100)]
mask=np.zeros((H,W),np.uint8)
for x1,y1,x2,y2 in boxes:
 y1-=TOP;y2-=TOP
 x1=max(0,x1-4);y1=max(0,y1-4);x2=min(W,x2+4);y2=min(H,y2+4)
 roi=gray[y1:y2,x1:x2]
 # Glyph interiors are bright and small. Large terrain highlights are excluded by component size.
 _,bw=cv2.threshold(roi,178,255,cv2.THRESH_BINARY)
 count,lab,stats,_=cv2.connectedComponentsWithStats(bw,8)
 for i in range(1,count):
  x,y,w,h,area=stats[i]
  if 5<=area<=650 and w<=52 and h<=45 and (w/h<8 if h else False):
   mask[y1:y2,x1:x2][lab==i]=255
mask=cv2.dilate(mask,cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(5,5)),iterations=1)
clean=cv2.inpaint(bgr,mask,5,cv2.INPAINT_TELEA)
gray=cv2.cvtColor(clean,cv2.COLOR_BGR2GRAY)
knots=np.array([0,8,18,30,44,58,74,92,112,138,168,202,232,255],np.float32)
colors=np.array([[31,36,40],[39,44,48],[51,57,60],[70,76,78],[96,102,102],[128,133,130],[159,163,157],[185,188,180],[207,209,200],[226,226,217],[239,238,228],[247,245,236],[251,249,242],[254,252,246]],np.float32)
# Dark unexplored space stays charcoal. Terrain and city relief rise to warm map-gray.
v=np.arange(256,dtype=np.float32);lut=np.stack([np.interp(v,knots,colors[:,i]) for i in range(3)],axis=1).astype(np.uint8)
rgb=lut[gray]
src_rgb=cv2.cvtColor(clean,cv2.COLOR_BGR2RGB).astype(np.float32);mx=src_rgb.max(2);mn=src_rgb.min(2)
purple=(src_rgb[:,:,0]>src_rgb[:,:,1]*1.22)&(src_rgb[:,:,2]>src_rgb[:,:,1]*1.16)&((mx-mn)>22)&(gray<170)
rgb[purple]=(rgb[purple].astype(np.float32)*.76+np.array([120,113,139])*.24).astype(np.uint8)
Image.fromarray(rgb,'RGB').save(OUT,optimize=True)
labels=[('罗斯凯利法',344,203,'district'),('布亚斯特城区',370,337,'district'),('斯卡莫空洞',350,620,'hollow'),('宁息屿',221,675,'district'),('维尔乌姆城区',586,650,'district'),('航天城',1386,1302,'hollow'),('莱姆尼安空洞',1361,1480,'hollow'),('澄辉坪',1525,1073,'district'),('卫非地',1758,1043,'district'),('零号空洞',2310,654,'hollow'),('大裂谷',2619,680,'landform'),('斯科特哨站',2881,573,'facility'),('黑雁工地旧址',3230,649,'district'),('星环',2914,838,'district'),('兴海广场',2980,969,'facility'),('六分街',3365,902,'district'),('热塑角',3188,1039,'district'),('芭莱大厦前',2742,1067,'facility'),('雅努斯区',2409,1091,'district'),('地峡',2175,1159,'landform'),('厄匹斯港',2231,1327,'facility'),('外环地带',3524,1331,'district'),('野火镇',3179,1456,'district'),('HAND总部',2616,1437,'facility'),('奥蒙德研究站',3183,1609,'facility'),('缪萝度假村',2171,1645,'facility'),('索恩区',2141,1769,'district'),('帕帕戈空洞',3188,1777,'hollow')]
meta={'version':'world-reference-3','canvas':[W,H],'coordinateSystem':'preview pixel coordinates; origin top-left; x right/east, y down/south; source screenshot y = preview y + 108','sourceCanvas':[3761,1960],'cropTop':TOP,'orientation':'matches user overview, no flip or rotation','labels':[{'name':n,'x':x,'y':y-TOP,'sourceY':y,'kind':k} for n,x,y,k in labels],'images':{'source':'reference.png','cropped':'reference-crop.png','styled':'reference-styled.png'},'note':'Large-scale terrain and region positions come directly from the user overview. Neighborhood detail and routing data are left unchanged pending map approval.'}
(ROOT/'world-layout.json').write_text(json.dumps(meta,ensure_ascii=False,indent=2))
print(f'created {OUT.name} and {CROP.name}; {len(labels)} source-aligned labels')
