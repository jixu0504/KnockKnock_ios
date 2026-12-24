from pathlib import Path
import json,math,collections
from shapely.geometry import LineString,Point
from shapely.ops import unary_union
from shapely.strtree import STRtree
D=json.load(open('Eridu-vector.json'))
# Coordinate system is the same local canvas coordinate system as Eridu-vector.json.
# One map unit is a drawing unit. Distances below are simulated walking units.
raw=[]
for idx,v in enumerate(D['paths']):
    p,c,w,z,f,k,bb=v
    if not (k in ('lane','inferred','path') or (not k and c in ('#ffffff','#ffcf79') and w>=8)) or not w or c in ('#d6d8d9','#bfc6ca'): continue
    pts=[]
    for token in p[1:].split('Z')[0].strip().split():
        try:x,y=token.split(',');pts.append((float(x),float(y)))
        except ValueError:pass
    if len(pts)>=2:
        raw.append({'id':f'geo-{idx:05}','points':pts,'floor':0 if f==1 else int(f or 0),'kind':k,'source':'map-visible' if k=='lane' else 'inferred','width':float(w)})
from shapely.geometry import Polygon
from shapely.ops import nearest_points
def polygon(s):
    rings=[[tuple(map(float,v.split(','))) for v in part.strip(' Z').split()] for part in s.split('M')[1:]]
    return Polygon(rings[0],rings[1:]).buffer(0)
land=unary_union([polygon(p) for p,c,w,z,f,k,b in D['paths'] if c=='#f6f5f0' and not w])
water=unary_union([polygon(p) for p,c,w,z,f,k,b in D['paths'] if c=='#a6d5f3' and not w])
walls=STRtree([polygon(p).buffer(-.05) for p,c,w,z,f,k,b in D['paths'] if k=='building' and f in (0,1)])
import shapely
shapely.prepare(land);shapely.prepare(water)
def blocked(g):
    return len(walls.query(g,predicate='intersects'))>0 or water.intersects(g) or not land.covers(g)
def xy(g):return tuple(round(a,2) for a in g.coords[0])
# Complete short gaps between cul-de-sacs and the centre of adjoining streets.
# Eastern stairs in district 2, local coordinates transformed by its zone scale.
def site(u,v):return (387+.42*u,724+.42*v)
def path82(coords,f):
    raw.append(dict(points=[site(*p) for p in coords],floor=f,kind='gap',width=2,source='inferred'))
path82([(137,416),(156,398),(168,398)],0)
path82([(268,398),(268,364)],2)
# Short bypass along the unobstructed south side of the workshop.
raw.append(dict(points=[site(137,416),(452,885),(488.64,885),site(242,364)],floor=0,kind='gap',width=1,source='inferred'))
raw.append(dict(points=[(427.74,776.5),(427.74,759),(464.7,759),(464.7,766)],floor=0,kind='gap',width=1,source='inferred'))
lines=[LineString(r['points']) for r in raw]
idx=STRtree(lines)
links={}
for i,g in enumerate(lines):
    r=raw[i]
    if g.is_closed or r['floor']:continue
    for pt in (g.coords[0],g.coords[-1]):
        a=Point(pt)
        choices=[]
        for j in idx.query(a.buffer(20)):
            if j==i or raw[j]['floor']!=r['floor']:continue
            b=lines[j].interpolate(lines[j].project(a))
            d=a.distance(b)
            if d<.01:choices=[];break
            if d<=min(20,7+raw[j]['width']/2+r['width']/2):
                choices.append((d,int(j),b))
        for d,j,b in sorted(choices):
            if blocked(LineString([a,b])):continue
            keypair=tuple(sorted([xy(a),xy(b)]))
            links[keypair]=dict(points=[pt,b.coords[0]],floor=r['floor'],kind='gap',source='inferred',width=1)
            break
raw.extend(links.values())

# Add intersections by splitting each line against every same-floor line. This is small enough for the local map.
byfloor=collections.defaultdict(list)
for r in raw:byfloor[r['floor']].append(r)
nodes={}; node_meta={}
def key(f,x,y):return (int(f),round(x,2),round(y,2))
def add_node(f,x,y,typ='junction',source='map-visible',uncertain=False):
    k=key(f,x,y)
    if k not in nodes:
        nid=f'n-{len(nodes)+1:05}'
        nodes[k]=nid;node_meta[nid]={'id':nid,'x':round(x,2),'y':round(y,2),'floor':int(f),'type':typ,'source':source,'uncertain':bool(uncertain)}
    else:
        n=node_meta[nodes[k]]
        if n['type']!='junction' and typ=='junction':n['type']=typ
        n['uncertain']=n['uncertain'] or bool(uncertain)
    return nodes[k]
segments=[]
for f,items in byfloor.items():
    geoms=[LineString(x['points']) for x in items]
    from shapely.ops import substring
    tree=STRtree(geoms)
    cuts=[set([0.0,1.0]) for _ in geoms]
    for i,a in enumerate(geoms):
        for j in sorted(map(int,tree.query(a))):
            if j<=i:continue
            b=geoms[j]
            if not a.bounds[2]>=b.bounds[0] or not b.bounds[2]>=a.bounds[0] or not a.bounds[3]>=b.bounds[1] or not b.bounds[3]>=a.bounds[1]:continue
            inter=a.intersection(b)
            geoms_i=[]
            if inter.is_empty:continue
            for g in getattr(inter,'geoms',[inter]):
                if g.geom_type=='LineString':
                    for pt in map(Point,[g.coords[0],g.coords[-1]]):cuts[i].add(a.project(pt)/a.length);cuts[j].add(b.project(pt)/b.length)
                if g.geom_type=='Point':
                    cuts[i].add(a.project(g)/a.length);cuts[j].add(b.project(g)/b.length)
                elif g.geom_type=='MultiPoint':
                    for pt in g.geoms:cuts[i].add(a.project(pt)/a.length);cuts[j].add(b.project(pt)/b.length)
    for r,g,cut in zip(items,geoms,cuts):
        vals=sorted(cut)
        for a,b in zip(vals,vals[1:]):
            if (b-a)*g.length<1e-7:continue
            pa=g.interpolate(a*g.length);pb=g.interpolate(b*g.length)
            if xy(pa)==xy(pb):continue
            na=add_node(f,pa.x,pa.y,'endpoint' if a in (0,1) else 'junction',r['source'])
            nb=add_node(f,pb.x,pb.y,'endpoint' if b in (0,1) else 'junction',r['source'])
            if na!=nb:segments.append((na,nb,list(substring(g,a,b,normalized=True).coords),r))
# Merge close nodes on the same floor only. Existing key rounding is intentional to avoid vertical joins.
# Attach points to nearest walking segment. The edge is marked uncertain when there is no explicit frontage.
walklines=[LineString(s[2]) for s in segments]
walktree=STRtree(walklines)
edge=[]
segment_splits=collections.defaultdict(list)
def point_on_segment(si,pt,kind,source,uncertain=False):
    line=walklines[si];q=line.interpolate(line.project(pt));seg=segments[si]
    nid=add_node(seg[3]['floor'],q.x,q.y,kind,source,uncertain)
    pos=line.project(q)
    segment_splits[si].append((pos,nid,(node_meta[nid]['x'],node_meta[nid]['y'])))
    return nid,q
def line_slice(line,start,end):
    coords=[line.interpolate(start).coords[0]]
    offset=0.0
    for u,v in zip(line.coords,line.coords[1:]):
        length=distance(u,v);offset2=offset+length
        if start+1e-5 < offset2 < end-1e-5:coords.append(v)
        offset=offset2
    coords.append(line.interpolate(end).coords[0])
    return [[round(x,2),round(y,2)] for x,y in coords]
def distance(a,b):return math.hypot(a[0]-b[0],a[1]-b[1])
def add_edge(a,b,pts,typ,source,uncertain=False,level=None,mode=None):
    if a==b:return
    pts=list(pts)
    pts[0],pts[-1]=[(node_meta[n]['x'],node_meta[n]['y']) for n in (a,b)]
    d=sum(distance(x,y) for x,y in zip(pts,pts[1:]))
    edge.append({'id':f'e-{len(edge)+1:05}','from':a,'to':b,'geometry':[[round(x,2),round(y,2)] for x,y in pts],'type':typ,'mode':mode or typ,'floor':level if level is not None else node_meta[a]['floor'],'distance':round(d,2),'time':round(d/(1.25 if typ=='walk' else .9),1),'direction':'both','source':source,'uncertain':bool(uncertain)})
# Connect every venue to the frontage or closest walk graph, preserving its floor.
# The attachment point becomes a real graph node. The road segment is split there,
# so multiple storefronts do not all route through an unrelated segment endpoint.
def approach(pp,q):
    # Move label anchors inside a building out to its facade facing the approach.
    if pp.distance(q)<.01:return pp
    ray=LineString([pp,q])
    for j in walls.query(pp,predicate='intersects'):
        hit=ray.intersection(walls.geometries[j])
        if hit.is_empty:continue
        part=min(getattr(hit,'geoms',[hit]),key=lambda g:g.distance(pp))
        pp=ray.interpolate(min(ray.length,part.length+.08))
    return Point(xy(pp))
entrances=[]
for p in D['pois']:
    if p.get('category') in ('地区','山地','峡谷') or p.get('terrain'):continue
    x,y=float(p['x']),float(p['y']);f=int(p.get('floor') or 0)
    pp=Point(x,y); candidates=[]
    for si in walktree.query(pp.buffer(90)):
        a,b,pts,r=segments[int(si)]
        if r['floor']!=f:continue
        g=walklines[int(si)];q=g.interpolate(g.project(pp));d=q.distance(pp)
        if d<90:candidates.append((d,int(si),q))
    if not candidates:continue
    candidates.sort(key=lambda v:v[:2])
    for d,si,q in candidates:
        if d>max(40,candidates[0][0]+19):break
        door=approach(pp,q)
        if door.distance(pp)>48 or blocked(LineString([door,xy(q)])):continue
        break
    else:continue
    if blocked(LineString([door,xy(q)])) or door.distance(pp)>48 or d>max(40,candidates[0][0]+19):continue
    moved=door.distance(pp)>.01
    x,y=door.coords[0];d=door.distance(q)
    entry=add_node(f,x,y,'entrance',p.get('basis','invented'),(d>24 or moved))
    snap,q=point_on_segment(si,pp,'junction','inferred',(d>24 or moved))
    add_edge(entry,snap,[[x,y],[node_meta[snap]['x'],node_meta[snap]['y']]],'entrance',p.get('basis','invented'),(d>24 or moved),f,'walk')
    entrances.append({'shift':round(door.distance(pp),2),'placeId':p['id'],'node':entry,'source':p.get('basis','invented'),'uncertain':(d>24 or moved),'distanceToRoad':round(d,2)})
# Explicit metro paths and station nodes. Their geometry is kept from the map data.
metro_nodes={}
for line in D['metro']:
    pts=line['points'];f=0
    prev=None
    for st in line['stations']:
        n=add_node(f,st['x'],st['y'],'station','inferred',False);metro_nodes[(line['id'],st['name'])]=n
    track=LineString(pts)
    for a,b in zip(line['stations'],line['stations'][1:]):
        na=metro_nodes[(line['id'],a['name'])];nb=metro_nodes[(line['id'],b['name'])]
        start=track.project(Point(a['x'],a['y']));end=track.project(Point(b['x'],b['y']))
        if end+1e-5<start:
            geom=list(substring(track,start,end).coords)
        else:
            geom=[[a['x'],a['y']],*line_slice(track,start,end),[b['x'],b['y']]]
        add_edge(na,nb,geom,'metro','inferred',True,0,'metro')
        edge[-1]['line']=line['id']
        edge[-1]['time']=round(edge[-1]['distance']/12+25,2)
# Walking access to stations. Attach at the nearest projected road point and split
# that road just like a storefront connector.
for n in sorted(set(metro_nodes.values())):
    node_meta[n]['type']='station'
    nmeta=node_meta[n];pt=Point(nmeta['x'],nmeta['y']);best=None
    for si in walktree.query(pt.buffer(150)):
        a,b,pts,r=segments[int(si)]
        if r['floor']!=0:continue
        g=walklines[int(si)];q=g.interpolate(g.project(pt));d=q.distance(pt)
        if d<60 and (best is None or d<best[0]):
            gate=approach(pt,q)
            if gate.distance(pt)<15 and not blocked(LineString([gate,xy(q)])):best=(d,si,q,gate)
    if best and best[0]<150:
        d,si,q,gate=best;snap,q=point_on_segment(si,pt,'junction','inferred',d>35)
        if gate.distance(pt)>.01:
            outside=add_node(0,gate.x,gate.y,'station','inferred',True)
            add_edge(n,outside,[pt.coords[0],gate.coords[0]],'station-interior','inferred',True,0,'walk')
            n=outside
        add_edge(n,snap,[[nmeta['x'],nmeta['y']],[node_meta[snap]['x'],node_meta[snap]['y']]],'station-access','inferred',d>35,0,'walk')
# Rebuild walking lines with all entrance and station projections as graph nodes.
for si,(a,b,pts,r) in enumerate(segments):
    line=LineString(pts)
    cuts=[(0.0,a),(line.length,b)]
    cuts += [(pos,node) for pos,node,_ in segment_splits.get(si,[])]
    ordered=[]
    for pos,node in sorted(cuts,key=lambda x:x[0]):
        # Keep distinct nodes even when their projections nearly coincide.
        # Merging here without remapping their connector edges strands entrances.
        if not ordered or node!=ordered[-1][1]:ordered.append((pos,node))
    for (start,na),(end,nb) in zip(ordered,ordered[1:]):
        if na!=nb and end-start>1e-5:
            add_edge(na,nb,line_slice(line,start,end),'walk',r['source'],r['kind']=='gap',r['floor'],'walk')
a,b=[add_node(f,*site(v,398),'stairs','inferred',True) for f,v in [(0,168),(2,268)]]
add_edge(a,b,[site(168,398),site(268,398)],'stairs','inferred',True)
# Keep floors separate. No explicit, reliable stair footprints are present in
# the current map data, so inferred vertical shortcuts would create false routes.
review=[]
kept=[]
for e in edge:
    g=LineString(e['geometry'])
    e['time']=max(.01,e['time'])
    if (e['floor']==2 and any(polygon(p).buffer(-.05).intersects(g) for p,c,w,z,f,k,b in D['paths'] if k=='building' and f==2)) or (e['type'] not in ('metro','station-interior') and e['floor']==0 and blocked(g)):
        if e['type']=='walk' and g.length>500 and not land.covers(g) and not len(walls.query(g,predicate='intersects')):
            e.update(bridge=True,uncertain=True)
        else:
            review.append(e);continue
    kept.append(e)
edge=kept
# Join disconnected street ends only across short, unobstructed gaps.
parents={}
def root(n):
    while n in parents:n=parents[n]
    return n
def merge(a,b):
    a,b=root(a),root(b)
    if a==b:return False
    parents[b]=a
    return True
degree=collections.Counter()
for e in edge:
    if e['type']=='walk' and not e['floor']:
        merge(e['from'],e['to'])
        degree.update([e['from'],e['to']])
ids=list(degree)
points=[Point(node_meta[n]['x'],node_meta[n]['y']) for n in ids]
tree=STRtree(points)
opts=[]
for i,n in enumerate(ids):
    if degree[n]!=1:continue
    for j in tree.query(points[i],predicate='dwithin',distance=16):
        if root(n)!=root(ids[j]):opts.append((points[i].distance(points[j]),i,int(j)))
for d,i,j in sorted(opts):
    g=LineString([points[i],points[j]])
    if not blocked(g) and merge(ids[i],ids[j]):
        add_edge(ids[i],ids[j],list(g.coords),'walk','inferred',True)

used={e[k] for e in edge for k in ('from','to')}
node_meta={n:v for n,v in node_meta.items() if n in used}
entrances=[e for e in entrances if e['node'] in used]
# Components with an iterative BFS. This makes broken regions visible to the checker.
adj=collections.defaultdict(set)
for e in edge:adj[e['from']].add(e['to']);adj[e['to']].add(e['from'])
components=[];seen=set()
for n in node_meta:
    if n in seen:continue
    q=[n];seen.add(n);comp=[]
    while q:
        a=q.pop();comp.append(a)
        for b in adj[a]:
            if b not in seen:seen.add(b);q.append(b)
    components.append(comp)
network={'version':'8.1','coordinateSystem':{'name':'Eridu local canvas','units':'map-units','origin':'top-left of the generated canvas','xAxis':'east/right','yAxis':'south/down','floorPolicy':'nodes and edges are keyed by floor, identical x/y on different floors never connect automatically'},'distanceModel':{'mapUnit':'one generated drawing unit','simulatedMetersPerUnit':1.0,'walkSpeedMapUnitsPerSecond':1.25,'stairsSpeedMapUnitsPerSecond':0.9,'metroTime':'edge time is simulated and excludes waiting'},'nodeTypes':{'endpoint':'visible road endpoint','junction':'road intersection or snapped access point','entrance':'place or facility entrance','station':'metro station position','transfer':'future transfer node'},'edgeTypes':{'walk':'walkable road or path','entrance':'place entrance connector to its local road projection','stairs':'explicit floor connector','station-access':'station to walking network projection','metro':'metro line segment following route geometry'},'nodes':list(node_meta.values()),'edges':edge,'entrances':entrances,'routeChecks':{'components':len(components),'largestComponent':max((len(x) for x in components),default=0),'isolatedNodes':[x for x in node_meta if not adj[x]],'componentSizes':sorted([len(x) for x in components],reverse=True),'entrancesOver24Units':sum(x['distanceToRoad']>24 for x in entrances),'entrancesOver45Units':sum(x['distanceToRoad']>45 for x in entrances),'unconnectedPois':sorted(set(p['id'] for p in D['pois'] if p.get('category') not in ('地区','山地','峡谷') and not p.get('terrain'))-set(x['placeId'] for x in entrances))},'sourcePolicy':{'map-visible':'visible map road or channel','verified':'place name from maintained game data, connector position follows current map','inferred':'derived from visible openings and existing route geometry','invented':'created street or facility connector'},'debug':{'defaultVisible':False,'displayToggle':'Navigator.html map layer panel'}}
network['version']='8.3'
network['edgeTypes']['station-interior']='indoor platform to gate, inferred'
network['distanceModel']['metroTime']='12 m/s + 25 seconds per segment, excludes waiting'
network['nodeTypes']['stairs']='stair landing'
for n in (e for e in edge if e['type']=='stairs'):
    for k in ['from','to']:node_meta[n[k]]['type']='stairs'
network['routeChecks']['excluded']=len(review)
Path('excluded83.json').write_text(json.dumps(review,ensure_ascii=False,indent=2))
Path('Eridu-roadnet.json').write_text(json.dumps(network,ensure_ascii=False,indent=2))
print(json.dumps({'nodes':len(network['nodes']),'edges':len(edge),'entrances':len(entrances),'components':len(components),'isolated':len(network['routeChecks']['isolatedNodes'])},ensure_ascii=False))
