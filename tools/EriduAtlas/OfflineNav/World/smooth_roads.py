"""Join overlapping road strokes into continuous filled road surfaces."""
from collections import defaultdict
from pathlib import Path
import json,re
from shapely.geometry import LineString,GeometryCollection,Point
from shapely.ops import unary_union,nearest_points
from shapely.strtree import STRtree
from geometry_quality import _serialize_polygon
target_path=Path('Eridu-world.json');D=json.loads(target_path.read_text()); groups=defaultdict(list); retained=[]
roadKinds={'street','urban-road','approach','lane'}
for row in D['paths']:
 if len(row)<7 or row[5] not in roadKinds or row[2]<=0 or row[1] not in {'#c4ccd3','#ffffff','#ffcf79','#bbc3cc'}:
  retained.append(row);continue
 s=row[0]
 if re.search(r'[CQASTcqast]',s):retained.append(row);continue
 for part in re.split('[Mm]',s):
  values=re.findall(r'[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?',part)
  if len(values)<4 or len(values)%2:continue
  pts=[(float(values[i]),float(values[i+1])) for i in range(0,len(values),2)]
  if len(pts)>=2:groups[(row[1],float(row[2]),row[3],row[4],row[5])].append(LineString(pts))
merged=0;joined=0;road_surfaces=[]
for (color,width,zoom,floor,kind),lines in groups.items():
 # Close small visible junction gaps by extending a dead-end to a nearby road centreline.
 # Connections are rejected when they cross water or a building footprint.
 obstacles=[]
 for row in D['paths']:
  if row[4]!=floor or row[2]:continue
  if row[5]=='building' or row[1] in ('water','#a6d5f3','#91c8ea'):
   from geometry_quality import _parse_polygon
   g=_parse_polygon(D,row[0])
   if g is not None:obstacles.append(g.buffer(.35))
 blocked=unary_union(obstacles) if obstacles else None
 tree=STRtree(lines)
 fixed=[]
 for i,line in enumerate(lines):
  coords=list(line.coords)
  for end in (0,-1):
   p=Point(coords[end]);best=None
   for j in tree.query(p.buffer(4.0)):
    j=int(j)
    if i==j:continue
    q=nearest_points(p,lines[j])[1];d=p.distance(q)
    if d<.35 or d>4.0:continue
    connector=LineString([p,q])
    if blocked is not None and blocked.intersects(connector):continue
    if best is None or d<best[0]:best=(d,q)
   if best:
    q=best[1]
    coords[end]=q.coords[0]
    joined+=1
  fixed.append(LineString(coords))
 geometry=unary_union(fixed).buffer(width/2,cap_style='round',join_style='round',quad_segs=4)
 parts=[geometry] if geometry.geom_type=='Polygon' else [g for g in getattr(geometry,'geoms',[]) if g.geom_type=='Polygon']
 for poly in parts:
  if poly.area<.01:continue
  road_surfaces.append([_serialize_polygon(poly),color,0,zoom,floor,kind,list(poly.bounds)])
  merged+=1
# Keep the dissolved road surfaces below buildings. The previous append-at-end
# order painted roads over footprints, causing visible edge conflicts. The
# source road strokes remain in place and use the same colors, while the
# unified surfaces remove cap-shaped seams at junctions.
first_building=next((i for i,row in enumerate(retained) if len(row)>5 and row[5]=='building'),len(retained))
D['paths']=retained[:first_building]+road_surfaces+retained[first_building:]
D['roadSmoothing']={'mergedSurfaces':merged,'junctionGapsClosed':joined,'method':'dissolved road stroke envelopes grouped by visual style and floor, drawn beneath building footprints','basis':'geometry-preserving cartographic cleanup'}
target_path.write_text(json.dumps(D,ensure_ascii=False,separators=(',',':')))
print('merged polygon surfaces',merged,'junction gaps closed',joined,'paths',len(retained))
