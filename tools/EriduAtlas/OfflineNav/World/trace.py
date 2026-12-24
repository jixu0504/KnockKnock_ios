from pathlib import Path
import cv2 as c,json,numpy as np
d=Path(__file__).resolve().parent
a=c.imread(str(d/'reference.png'),0)
for x,y,w,h in [(70,20,100,65),(1640,0,260,90),(3400,0,270,90),(700,1860,550,80),(2490,1860,560,80),(3580,1850,120,90)]:
 a[y:y+h,x:x+w]=a[y+h:y+h*2,x:x+w] if y<100 else a[y-h:y,x:x+w]
a=c.GaussianBlur(c.medianBlur(c.resize(a,(1881,980)),11),(0,0),4)
out=[]
for level in [18,29,43,58,74,91,110,132,155]:
 for p in c.findContours((a>=level).astype('uint8'),c.RETR_EXTERNAL,c.CHAIN_APPROX_SIMPLE)[0]:
  if c.contourArea(p)>350:out.append([level,(c.approxPolyDP(p,1.1,True)[:,0]*2).tolist()])
(d/'relief.json').write_text(json.dumps(out))
