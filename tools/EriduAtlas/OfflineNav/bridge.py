import math

def index(items):
    result={v['id']:v for v in items}
    if len(result)!=len(items) or any(not isinstance(k,str) or not k or '|' in k for k in result):
        raise ValueError('ID 重复或不合法')
    return result

def prepare(d,r,c):
    if str(r['version'])!=c['version'] or str(d.get('version',c['version']))!=c['version']:
        raise ValueError('地图包版本不一致')
    if not c.get('legacyMap') and 'version' not in d:
        raise ValueError('缺少底图版本')
    unit=r.get('distanceModel',{}).get('simulatedMetersPerUnit',1)
    if not math.isfinite(unit) or unit<=0: raise ValueError('无效比例尺')
    nodes=index(r['nodes'])
    seen=set()
    for edge in r['edges']:
        if edge['id'] in seen and c.get('repairDuplicateEdges'):
            edge['originalId']=edge['id']
            edge['id']+='@'+edge['from']+'-'+edge['to']
        seen.add(edge['id'])
    edges=index(r['edges'])
    places=index(d['pois']+c.get('extra',[]))
    lines=index(d['metro'])
    for b in c.get('bridges',[]):
        a,z=[edges[k] for k in b['edges']]
        n=nodes[b['crossing']]
        if not (a['to']==z['from']==n['id'] and [n['x'],n['y']]==b['xy'] and b['id'] not in nodes):
            raise ValueError('天桥配置过期')
        deck=dict(n,id=b['id'],type='bridge',floor=b['floor'],source='inferred',uncertain=True)
        nodes[b['id']]=deck
        r['nodes'].append(deck)
        a['to']=z['from']=b['id']
        for edge,side in [(a,'up'),(z,'down')]:
            edge.update(bridge=True,deck=side,uncertain=True,source='inferred')
        r.setdefault('nodeTypes',{})['bridge']='isolated deck'
        r.setdefault('routeChecks',{}).update(baseVersion=c['version'],baseBeforeDeckSplit=True)
    for e in edges.values():
        pts=e['geometry']
        if len(pts)<2 or any(len(p)!=2 or not all(map(math.isfinite,p)) for p in pts) or not any(p!=pts[0] for p in pts):
            raise ValueError('无效几何 '+e['id'])
        for k,p in [('from',pts[0]),('to',pts[-1])]:
            n=nodes[e[k]]
            if [n['x'],n['y']]!=p: raise ValueError('端点错位 '+e['id'])
        if e['direction'] not in ('both','forward','reverse','backward') or e['type'] not in ('entrance','stairs','station-access','walk','metro','station-interior'):
            raise ValueError('未知路段 '+e['id'])
        if e['type']=='metro':
            stations={(s['x'],s['y']) for s in lines[e['line']]['stations']}
            if not {tuple(pts[0]),tuple(pts[-1])}<=stations: raise ValueError('地铁站错位 '+e['id'])
        elif e.get('line'): raise ValueError('线路类型不匹配')
    doors={}
    for a in r['entrances']+c.get('extra',[]):
        key=a.get('placeId',a.get('id'))
        if key not in places or a['node'] not in nodes or key in doors: raise ValueError('入口引用错误 '+str(key))
        doors[key]=a['node']
    if c['homeId'] not in doors or not set(c.get('favorites',[]))<=places.keys(): raise ValueError('起点或收藏失效')
    for i in c['floorZones']: d['zones'][i]
    return r
