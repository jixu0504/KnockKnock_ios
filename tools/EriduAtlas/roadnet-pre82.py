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
    if k not in ('lane','inferred','path') or not w or c in ('#d6d8d9','#bfc6ca'): continue
    pts=[]
    for token in p[1:].split('Z')[0].strip().split():
        try:x,y=token.split(',');pts.append((float(x),float(y)))
        except ValueError:pass
    if len(pts)>=2:
        raw.append({'id':f'geo-{idx:05}','points':pts,'floor':int(f or 0),'kind':k,'source':'map-visible' if k=='lane' else 'inferred','width':float(w)})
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
                if g.geom_type=='Point':
                    cuts[i].add(a.project(g)/a.length);cuts[j].add(b.project(g)/b.length)
                elif g.geom_type=='MultiPoint':
                    for pt in g.geoms:cuts[i].add(a.project(pt)/a.length);cuts[j].add(b.project(pt)/b.length)
    for r,g,cut in zip(items,geoms,cuts):
        vals=sorted(cut)
        for a,b in zip(vals,vals[1:]):
            if (b-a)*g.length<1e-7:continue
            pa=g.interpolate(a*g.length);pb=g.interpolate(b*g.length)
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
from shapely.geometry import Polygon
def polygon(s):
    rings=[[tuple(map(float,v.split(','))) for v in part.strip(' Z').split()] for part in s.split('M')[1:]]
    return Polygon(rings[0],rings[1:]).buffer(0)
walls=STRtree([polygon(p).buffer(-.05) for p,c,w,z,f,k,b in D['paths'] if k=='building' and f in (0,1)])
def blocked(g):
    return len(walls.query(g,predicate='intersects'))>0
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
    d,si,q=next((v for v in candidates if v[0]<=candidates[0][0]+12 and not blocked(LineString([pp,v[2]]))),candidates[0])
    entry=add_node(f,x,y,'entrance',p.get('basis','invented'),d>24)
    snap,q=point_on_segment(si,pp,'junction','inferred',d>24)
    add_edge(entry,snap,[[x,y],[node_meta[snap]['x'],node_meta[snap]['y']]],'entrance',p.get('basis','invented'),d>24,f,'walk')
    entrances.append({'placeId':p['id'],'node':entry,'source':p.get('basis','invented'),'uncertain':d>24,'distanceToRoad':round(d,2)})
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
        if best is None or d<best[0]:best=(d,si,q)
    if best and best[0]<150:
        d,si,q=best;snap,q=point_on_segment(si,pt,'junction','inferred',d>35)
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
            add_edge(na,nb,line_slice(line,start,end),'walk',r['source'],False,r['floor'],'walk')
# Keep floors separate. No explicit, reliable stair footprints are present in
# the current map data, so inferred vertical shortcuts would create false routes.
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
Path('Eridu-roadnet.json').write_text(json.dumps(network,ensure_ascii=False,indent=2))
print(json.dumps({'nodes':len(network['nodes']),'edges':len(edge),'entrances':len(entrances),'components':len(components),'isolated':len(network['routeChecks']['isolatedNodes'])},ensure_ascii=False))
