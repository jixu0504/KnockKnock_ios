# additional detailed urban patterns
def district_lots(g):
 if g.area<130:return
 x,y,u,v=g.bounds;cx,cy=g.centroid.coords[0];dx,dy=u-x,v-y
 if g.area<2100:
  lots(g);return
 # long industrial halls around freight yards
 if cx>1840 and cy>880 or (cx<735 and 500<cy<970):
  add(g,'#eeeae3')
  for yy in range(int(y)+7,int(v)-15,28):
   for xx in range(int(x)+7,int(u)-22,65):
    h=box(xx,yy,xx+54,yy+18).intersection(g.buffer(-3))
    if h.area>160:building(h.buffer(-1.2).buffer(1.2),0)
  return
 # curved apartment slabs and courtyards
 if g.area>3100 and int(cx+cy)%5==0:
  add(g,'#e5eddf')
  for off in [8,25]:
   ring=g.buffer(-off)
   for h in parts(ring):
    if h.area<120:continue
    line=LineString(list(h.exterior.coords)[:max(3,len(h.exterior.coords)-1)])
    building(line.buffer(5,cap_style=2,join_style=2).intersection(g),0)
  return
 # perimeter blocks with green interior courts
 if g.area>2500 and int(cx*3+cy)%4==0:
  inner=g.buffer(-12)
  building(g.buffer(-3).difference(inner).difference(box(cx-3,cy,cx+3,v+5)),0)
  if not inner.is_empty:add(inner.buffer(-2),'#dcebd9')
  return
 # fanned, angled housing slabs
 if int(cx+2*cy)%4==0 and min(dx,dy)>40:
  for xx in range(int(x)-45,int(u),22):
   h=rotate(box(xx,y-20,xx+10,v+20),-18,origin=(cx,cy)).intersection(g.buffer(-4))
   for p in parts(h):
    if p.area>60:building(p,0)
  return
 lots(g)
