import heapq
from roadnet8 import *
groups={n:i for i,c in enumerate(sorted(components,key=len,reverse=True)) for n in c}
P={p['id']:p for p in D['pois']}
places={P[x['placeId']]['name']:x['node'] for x in reversed(entrances)}
graph=collections.defaultdict(list)
for e in edge:
    a,b=e['from'],e['to']
    for n,p in [(a,e['geometry'][0]),(b,e['geometry'][-1])]:
        assert p==[node_meta[n]['x'],node_meta[n]['y']]
    assert e['type']=='stairs' or node_meta[a]['floor']==node_meta[b]['floor']
    if e['type'] in ['walk','entrance','station-access','stairs'] and not e.get('bridge') and not e['floor']:assert not blocked(LineString(e['geometry']))
    graph[a].append((b,e));graph[b].append((a,e))
assert len(graph)==len(node_meta)
def test(label,a,b,mode='walk'):
    q=[(0,a)];dist={a:0};prev={}
    while q:
        d,n=heapq.heappop(q)
        if n==b:break
        if d!=dist[n]:continue
        for m,e in graph[n]:
            if mode=='rail' and e['type']!='metro' or mode=='walk' and e['type']=='metro':continue
            if e['type']=='entrance' and a not in (n,m) and b not in (n,m):continue
            t=d+e['time']
            if t<dist.get(m,1e20):dist[m]=t;prev[m]=(n,e);heapq.heappush(q,(t,m))
    out=[]
    if b in dist:
        while b!=a:b,e=prev[b];out.append(e)
    out.reverse()
    print(label,len(out),round(sum(e['distance'] for e in out)),sorted(set(e['line'] for e in out if 'line' in e)))
    return dict(name=label,mode=mode,reachable=bool(out),edges=[e['id'] for e in out],uncertain=sum(e['uncertain'] for e in out))
tests=[test(a+' → '+b,places[a],places[b],m) for a,b,m in [('Random Play','141 杂货店','walk'),('Random Play','煮釜火锅店','all'),('仓储区','工人食堂','walk'),('随便观','缆车-澄辉坪站','walk')]]
tests.append(test('工地升降平台 → 2F 通道',places['工地升降平台'],next(n for n,v in node_meta.items() if v['floor']==2 and v['type']!='stairs')))
tests.append(test('机务街 → 六分街换乘 → 映诉湾',metro_nodes['M1','机务街'],metro_nodes['M3','映诉湾'],'rail'))
def describe(i):return [i,P[i]['area'],P[i]['name']]
report=dict(checks=tests,missing=[describe(i) for i in network['routeChecks']['unconnectedPois']],outsideMain=[[groups[x['node']],*describe(x['placeId'])] for x in entrances if groups[x['node']]],components=[dict(group=i,size=len(c),sample=c[0]) for i,c in enumerate(sorted(components,key=len,reverse=True))],bridges=[e['id'] for e in edge if e.get('bridge')],review=[e['id'] for e in edge if e['uncertain']])
Path('QA83.json').write_text(json.dumps(report,ensure_ascii=False,indent=2))
p=Path('Navigator.html');s=Path('stage83.html').read_text()
a=s.index(', ROADNET=')+len(', ROADNET=');b=s.index(', sources=',a)
s=s[:a]+json.dumps(network,ensure_ascii=False,separators=(',',':'))+s[b:]
s=s.replace("const palette={walk:", "const palette={'station-interior':'#5bc0eb',walk:").replace("of ROADNET.edges){const pts","of ROADNET.edges){if(e.floor===2 && F!==2)continue;const pts").replace("of ROADNET.nodes){const u","of ROADNET.nodes){if(n.floor===2 && F!==2)continue;const u")
p.write_text(s)
