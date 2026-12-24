from pathlib import Path
s=Path('backup82/front8.py').read_text().replace('v7-final','backup82')
s=s[:s.index('for p in pois:')]+"""temple=Polygon([(1684,13),(1719,13),(1718,38),(1711,68),(1694,70),(1689,45)])
anchors={'随便观':(387,95),'随便观外庭':(399,131),'缆车-澄辉坪站':(581,169),'览海道':(241,103),'饮茶仙':(173,281)}
for p in pois:
 original=p.pop('front',None)
 if p['name'] in anchors:
  u,v=anchors[p['name']];p.update(x=1550+.4*u,y=-5+.4*v,positionBasis='reference-traced')
  reserve(p['x'],p['y']);continue
 pt=Point(p['x'],p['y'])
 if original is None and not temple.covers(pt):
  reserve(p['x'],p['y']);continue
 for radius,gap in [(3,5),(15,5),(32,4),(65,3),(150,2)]:
  choices=[access[j] for j in source.query(pt,predicate='dwithin',distance=radius) if allowed(access[j][1],gap) and not temple.intersects(LineString([access[j][1],access[j][3]])) and not temple.intersects(facades[access[j][0]])]
  if choices:
   a=min(choices,key=lambda a:a[1].distance(pt)+a[2]*.05)
   snap(p,a)
   dx,dy=a[3].x-a[1].x,a[3].y-a[1].y
   direction=('东' if dx>0 else '西') if abs(dx)>abs(dy) else ('南' if dy>0 else '北')
   for field in ['description','guide']:
    if field in p:p[field]=re.sub('楼体[东西南北]侧','楼体'+direction+'侧',p[field])
   break
 else:raise ValueError(p['name'])
print('shops',len(pois),len(counts))
assert all(facades[p['front']].boundary.distance(Point(p['x'],p['y']))<.7 for p in pois if 'front' in p)
"""
Path('front8.py').write_text(s)
