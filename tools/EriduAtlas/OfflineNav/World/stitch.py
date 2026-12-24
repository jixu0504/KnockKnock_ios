"""Run from OfflineNav. Input is the unstitched world export."""
import json,re,math,random
from pathlib import Path
from collections import defaultdict,Counter
from shapely import *
from shapely.ops import unary_union,nearest_points,substring
from shapely.affinity import rotate
from geometry_quality import _parse_polygon,_serialize_polygon
D=json.load(open('World/pre-seams.json'))
rows=D['paths']
rng=random.Random(71)
def lines(g):
 if g.geom_type=='LineString':
  if g.length>.01: yield g
 else:
  for a in getattr(g,'geoms',[]):yield from lines(a)
def save(name,data):
 Path(name).write_text(json.dumps(data,ensure_ascii=False,separators=(',',':')))
blocks=[];wet=[];roads=[];bridges=[];piers=[];protect=[];local=[]
for s,c,w,z,f,k,b in rows:
 if f>1:continue
 if not w:
  if k=='building' or c in ('water','#a6d5f3','#91c8ea','park','grove','wood','quay'):
   g=_parse_polygon(D,s)
   if g is not None:
    (blocks if k=='building' else wet if c in ('water','#a6d5f3','#91c8ea') else protect).append(g)
  continue
 if k not in ['street','lane','path','bridge','inferred','promenade','pier'] and c!='#ffcf79':continue
 if c in ['#c4ccd3','#d6d8d9','#8799aa'] or re.search('[ZQCA]',s):continue
 for seg in s.split('M')[1:]:
  pts=re.findall(r'(-?[\d.]+),(-?[\d.]+)',seg)
  if len(pts)<2:continue
  g=LineString([(float(x),float(y)) for x,y in pts])
  roads.append((g,w))
  if k=='bridge':bridges.append(g)
  if k=='pier':piers.append(g)
  if k=='path':local.append(g)
water=unary_union(wet+[Point(x,y).buffer(r) for x,y,r in D['worldLayout']['holes']])
barrier=unary_union([water.difference(unary_union(bridges+piers).buffer(3)),*blocks])
prepare(barrier)
zones=[box(x,y,x+s*w,y+s*h) for x,y,s,w,h in D['zones']]
def draw(g,c,w,k):
 s='M'+' '.join('%.4f,%.4f'%p for p in g.coords) if w else _serialize_polygon(g)
 rows.append([s,c,w,0,0,k,list(g.bounds)])
def network():
 return list(lines(unary_union([g for g,w in roads]).difference(barrier.buffer(.015))))
# Public plaza promenades clipped around existing buildings.
for pts in [[(2704.2,1037),(2729.54,1037),(2745,1037),(2759,1037),(2780,1037)],[(2729.54,1065),(2729.54,1037),(2745,1020),(2759,1037),(2759,1065)],[(2745,1020),(2745,1037),(2745,1065)]]:
 for a in lines(LineString(pts).difference(barrier.buffer(1))):
  draw(a,'#ffffff',1.65,'approach');roads.append((a,1.65))
base=network()
tree=STRtree(base)
links=[]
# Continue towards a different street, preferring straight alignments at old district exits.
for g in sorted(base,key=lambda a:-a.length):
 for seq in (list(g.coords),list(g.coords)[::-1]):
  p=Point(seq[0]);u,v=seq[1];dx=p.x-u;dy=p.y-v;d=math.hypot(dx,dy)
  if not d or len(tree.query(p,predicate='dwithin',distance=.005))>1:continue
  near=min(t.boundary.distance(p) for t in zones)
  limit=34 if near<24 else 9
  choices=[]
  for j in tree.query(p.buffer(limit)):
   h=base[j]
   if h is g:continue
   q=nearest_points(p,h)[1];a=LineString([p,q])
   if not .01<a.length<limit:continue
   dot=((q.x-p.x)*dx+(q.y-p.y)*dy)/d/a.length
   if dot<-.32 and a.length>2:continue
   if barrier.intersects(a.buffer(min(.72,a.length*.15))):continue
   choices.append((a.length*(1.65-dot),a))
  if not choices:continue
  a=min(choices,key=lambda t:t[0])[1]
  if any(b.distance(p)<.25 or a.crosses(b) for b in links):continue
  links.append(a)
  w=1.3 if a.length<6 else 2.05
  draw(a,'#ffffff',w,'approach');roads.append((a,w))
# Fill shallow frontage gaps parallel to nearby roads, preserving public spaces.
reserved=unary_union([barrier,*protect]+[a.buffer(w/2+.9) for a,w in roads])
prepare(reserved)
adds=[]
for i,t in enumerate(zones):
 if i in (4,8,9):continue
 belt=t.buffer(50).difference(t.buffer(-5))
 for j in tree.query(belt):
  for g in lines(base[j].intersection(belt)):
   for step in range(4,int(g.length),9):
    p=g.interpolate(step);q=g.interpolate(step-2)
    ang=math.degrees(math.atan2(p.y-q.y,p.x-q.x))
    for sign in [-1,1]:
     for width,depth in [(rng.uniform(6,9),rng.uniform(7,11)),(5,5)]:
      a=box(p.x-width/2,p.y+sign*3.6,p.x+width/2,p.y+sign*(3.6+depth))
      if width>7:a=a.difference(box(a.bounds[0],a.bounds[1],a.bounds[0]+2,a.bounds[1]+2))
      a=rotate(a,ang,origin=p)
      if reserved.intersects(a) or any(b.distance(a)<1 for b in adds):continue
      adds.append(a)
      park=rng.random()<.18
      draw(a,'verge' if park else rng.choice(['#dfe4e9','#e0e3e7','#c4ccd3']),0,'urban-park' if park else 'building')
      if not park:blocks.append(a)
      break
D['seams']=dict(links=len(links),frontages=len(adds))
print(D['seams'],len(base),flush=True)
save('Eridu-world.json',D)
barrier=unary_union([barrier,*adds])
base=network()
tree=STRtree(base)
walls=unary_union(blocks).buffer(.001)
prepare(walls);prepare(water)
cuts=defaultdict(set);nodes={};edges=[];doors=[];missing=[];adj=defaultdict(set)
def xy(p):return tuple(round(v,4) for v in p)
def node(p,k='junction',f=1):
 key=(*xy(p),f)
 if key not in nodes:nodes[key]=dict(id='w'+str(len(nodes)),x=key[0],y=key[1],floor=f,type=k)
 return nodes[key]['id']
def edge(g,k='walk',line=None):
 pts=[xy(p) for p in g.coords]
 f=-1 if line else 1
 a=node(pts[0],f=f);b=node(pts[-1],f=f)
 if a==b:return
 adj[a].add(b);adj[b].add(a)
 edges.append(dict(id='r'+str(len(edges)),to=b,geometry=pts,type=k,direction='both',floor=f,line=line,meters=round(g.length*5,4),basis='inferred' if k=='entrance' else 'invented',uncertain=True,**{'from':a}))
def attach(p,limit,station=False):
 options=[]
 for j in tree.query(p,predicate='dwithin',distance=limit):
  h=base[int(j)];t=h.project(p);q=h.interpolate(t)
  options.append((p.distance(q),int(j),t,q))
 for dist,j,t,q in sorted(options,key=lambda v:v[0]):
  if not station:
   a=LineString([p,q])
   # Store destinations at the curb. This avoids invented paths cutting across roofs
   # and gives every snapped endpoint a direct split on its parent street.
   if water.intersects(a):continue
   if dist>4 and walls.intersection(a).length>.25:continue
  cuts[j].add(t)
  return q
 return None
for p in D['pois']:
 e=p.get('entrance') or p
 pt=Point(e['x'],e['y'])
 if pt.distance(Point(p['x'],p['y']))>8:pt=Point(p['x'],p['y'])
 # For a POI plotted inside its own footprint, use its nearest facade as the curb approach anchor.
 inside=next((b for b in blocks if b.covers(pt)),None)
 if inside is not None:pt=nearest_points(pt,inside.boundary)[0]
 limit=90 if p.get('category')=='地区' else 50
 q=attach(pt,limit)
 if q is None:missing.append([p['id'],p['area'],p['name']]);continue
 nid=node(q.coords[0]);nodes[(*xy(q.coords[0]),1)]['type']='entrance'
 doors.append(dict(placeId=p['id'],node=nid,basis='inferred',uncertain=True))
stations={}
line_meta={}
for m in D['metro']:
 mode='metro' if m['id'].startswith('T') else 'airbus' if m['id'].startswith('A') else 'bus' if m['id'].startswith('B') else 'ferry' if m['id'].startswith('W') else None
 if not mode:continue
 line_meta[m['id']]={k:m.get(k) for k in ('name','color','basis','description')};line_meta[m['id']]['mode']=mode
 m['description']=m.get('description') or ('模拟'+{'metro':'轨道交通','airbus':'飞行巴士','bus':'公交','ferry':'水路航线'}[mode]+' · 线路及站口为推演示意')
 points=m['points']
 named={ (s['x'],s['y']):s['name'] for s in m.get('stations',[]) }
 stops=[(s['x'],s['y']) for s in m.get('stations',[])] if mode in ('metro','airbus','bus') else [m['points'][0],m['points'][-1]]
 for i,v in enumerate(stops):
  v=tuple(v)
  if (m['id'],v) in stations:continue
  st=node(v,'station',-1);stations[(m['id'],v)]=st
  q=attach(Point(v),95 if mode in ('airbus','bus') else 50,True)
  if q is None:print('no station access',m['id'],i,v);continue
  gate=node(q.coords[0]);adj[gate].add(st);adj[st].add(gate)
  edges.append(dict(id='r'+str(len(edges)),to=st,geometry=[xy(q.coords[0]),v],type='station-access',direction='both',floor=-1,meters=round(q.distance(Point(v))*5,3),basis='invented',uncertain=True,**{'from':gate}))
 for a,b in zip(points,points[1:]):
  # Ferry and air routes retain their authored intermediate bends. Land transit follows the same schematic line.
  edge(LineString([a,b]),mode,m['id'])
# Link labelled transport POIs to their matching transit station node.
for p in D['pois']:
 if any(d['placeId']==p['id'] for d in doors):continue
 pos=(float(p['x']),float(p['y']))
 hit=next((n for n in nodes.values() if n['floor']==-1 and math.hypot(n['x']-pos[0],n['y']-pos[1])<.05),None)
 if hit:doors.append(dict(placeId=p['id'],node=hit['id'],basis='inferred',uncertain=True))
for j,g in enumerate(base):
 ts=sorted({0,g.length}|cuts[j])
 for a,b in zip(ts,ts[1:]):
  if b-a>.00001:edge(substring(g,a,b))
home=next(d['node'] for d in doors if d['placeId']=='poi-007')
seen={home};todo=[home]
while todo:
 for n in adj[todo.pop()]-seen:seen.add(n);todo.append(n)
off={d['placeId'] for d in doors if d['node'] not in seen}
isolated=[[p['id'],p['area'],p['name']] for p in D['pois'] if p['id'] in off]
print(len(nodes),len(edges),len(doors),len(missing),len(off),Counter(x[1] for x in isolated).most_common(10))
save('World/access-report.json',dict(noEntrance=missing,outsideHomeComponent=isolated))
save('Eridu-world-roadnet.json',dict(nodes=list(nodes.values()),edges=edges,entrances=doors,lines=line_meta,distanceModel=dict(simulatedMetersPerUnit=5),coordinates='3761x1960 px top left +x east +y south'))
save('Eridu-world.json',D)
dry=water.difference(unary_union(bridges+piers).buffer(3.01))
prepare(dry)
check=[(e,LineString(e['geometry'])) for e in edges if e['floor']==1]
print('conflicts',Counter((e['type'],walls.intersects(a),dry.intersects(a)) for e,a in check))
