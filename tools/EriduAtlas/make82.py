from pathlib import Path
s=Path('base82.py').read_text().replace("if k not in ('lane','inferred','path')","if not (k in ('lane','inferred','path') or (not k and c in ('#ffffff','#ffcf79') and w>=8))")
s=s[:s.index('from shapely.geometry import Polygon')]+s[s.index('entrances=[]'):]
s=s.replace('# Add intersections',Path('prepare82.py').read_text()+'\n# Add intersections')
s=s.replace('if na!=nb:segments','if na!=nb:segments').replace("if not candidates:continue","if not candidates:continue")
s=s.replace("False,r['floor'],'walk')","r['kind']=='gap',r['floor'],'walk')")
s=s.replace("if g.geom_type=='Point':","if g.geom_type=='LineString':\n                    for pt in map(Point,[g.coords[0],g.coords[-1]]):cuts[i].add(a.project(pt)/a.length);cuts[j].add(b.project(pt)/b.length)\n                if g.geom_type=='Point':")
s=s.replace("if (b-a)*g.length<1e-7","if (b-a)*g.length<1e-7")
Path('roadnet8.py').write_text(s)
