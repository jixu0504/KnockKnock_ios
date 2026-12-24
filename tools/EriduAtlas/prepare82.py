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
lines=[LineString(r['points']) for r in raw]
idx=STRtree(lines)
links={}
for i,g in enumerate(lines):
    r=raw[i]
    if g.is_closed:continue
    for pt in (g.coords[0],g.coords[-1]):
        a=Point(pt)
        choices=[]
        for j in idx.query(a.buffer(20)):
            if j==i or raw[j]['floor']!=r['floor']:continue
            b=lines[j].interpolate(lines[j].project(a))
            d=a.distance(b)
            if d<.01:choices=[];break
            if d<=min(20,5.5+raw[j]['width']/2+r['width']/2):
                choices.append((d,int(j),b))
        for d,j,b in sorted(choices):
            if blocked(LineString([a,b])):continue
            keypair=tuple(sorted([xy(a),xy(b)]))
            links[keypair]=dict(points=[pt,b.coords[0]],floor=r['floor'],kind='gap',source='inferred',width=1)
            break
raw.extend(links.values())
