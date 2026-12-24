from pathlib import Path
s=Path('roadnet8.py').read_text().replace("'floor':int(f or 0)","'floor':0 if f==1 else int(f or 0)")
s=s.replace('lines=[LineString',"""# Eastern stairs in district 2, local coordinates transformed by its zone scale.
def site(u,v):return (387+.42*u,724+.42*v)
def path82(coords,f):
    raw.append(dict(points=[site(*p) for p in coords],floor=f,kind='gap',width=2,source='inferred'))
path82([(554,136),(553.5,154)],0)
path82([(553.5,201),(559,224)],2)
path82([(553.5,201),(526,201),(526,177)],2)
lines=[LineString""")
s=s.replace("if g.is_closed:continue","if g.is_closed or r['floor']:continue").replace("5.5+raw","7+raw")
s=s.replace("na=add_node(f,pa", "if xy(pa)==xy(pb):continue\n            na=add_node(f,pa")
s=s.replace("entrances=[]","""def approach(pp,q):
    # Move label anchors inside a building out to its facade facing the approach.
    if pp.distance(q)<.01:return pp
    ray=LineString([pp,q])
    for j in walls.query(pp,predicate='intersects'):
        hit=ray.intersection(walls.geometries[j])
        if hit.is_empty:continue
        part=min(getattr(hit,'geoms',[hit]),key=lambda g:g.distance(pp))
        pp=ray.interpolate(min(ray.length,part.length+.08))
    return Point(xy(pp))
entrances=[]""")
a=s.index('    d,si,q=next')
b=s.index('    entry=add_node',a)
s=s[:a]+"""    for d,si,q in candidates:
        if d>max(35,candidates[0][0]+15):break
        door=approach(pp,q)
        if door.distance(pp)>20 or blocked(LineString([door,xy(q)])):continue
        break
    else:continue
    if blocked(LineString([door,xy(q)])) or door.distance(pp)>20 or d>max(35,candidates[0][0]+15):continue
    moved=door.distance(pp)>.01
    x,y=door.coords[0];d=door.distance(q)
"""+s[b:]
s=s.replace("d>24","(d>24 or moved)").replace("entrances.append({'placeId'","entrances.append({'shift':round(door.distance(pp),2),'placeId'")
s=s.replace("# Keep floors separate.", """a,b=[add_node(f,*site(553.5,v),'stairs','inferred',True) for f,v in [(0,154),(2,201)]]
add_edge(a,b,[site(553.5,154),site(553.5,201)],'stairs','inferred',True)
# Keep floors separate.""")
s=s.replace('# Components with',"""review=[]
kept=[]
for e in edge:
    g=LineString(e['geometry'])
    e['time']=max(.01,e['time'])
    if e['type']!='metro' and e['floor']==0 and blocked(g):
        if e['type']=='walk' and g.length>500 and not land.covers(g) and not len(walls.query(g,predicate='intersects')):
            e.update(bridge=True,uncertain=True)
        else:
            review.append(e);continue
    kept.append(e)
edge=kept
used={e[k] for e in edge for k in ('from','to')}
node_meta={n:v for n,v in node_meta.items() if n in used}
entrances=[e for e in entrances if e['node'] in used]
# Components with""")
Path('roadnet8.py').write_text(s)
