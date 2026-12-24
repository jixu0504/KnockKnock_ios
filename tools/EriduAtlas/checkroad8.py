import json,math,collections
D=json.load(open('Eridu-roadnet.json')); P={p['id']:p for p in json.load(open('Eridu-vector.json'))['pois']}; E=D['edges']; N={n['id']:n for n in D['nodes']}
adj=collections.defaultdict(list)
for e in E:adj[e['from']].append((e['to'],e));adj[e['to']].append((e['from'],e))
def route(a,b):
 sa=D['entrances']; src=next((x['node'] for x in sa if x['placeId']==a),None); dst=next((x['node'] for x in sa if x['placeId']==b),None)
 if not src or not dst:return None,'missing entrance'
 q=collections.deque([src]);prev={src:None};via={}
 while q:
  x=q.popleft()
  if x==dst:break
  for y,e in adj[x]:
   if y not in prev:prev[y]=x;via[y]=e;q.append(y)
 if dst not in prev:return None,'disconnected'
 out=[];x=dst
 while prev[x] is not None:out.append(via[x]);x=prev[x]
 out.reverse();return out,'ok'
find=lambda n:next(p['id'] for p in P.values() if p['name']==n)
for a,b in [('Random Play','煮釜火锅店'),('Random Play','随便观'),('随便观','缆车-澄辉坪站'),('Random Play','德丰大押'),('六分街','随便观')]:
 try: aa=find(a);bb=find(b)
 except: continue
 r,s=route(aa,bb);print(a,b,s, len(r or []), round(sum(x['distance'] for x in r or []),1))
# same-floor edge intersection against building paths is deliberately conservative and reported by geometric sampling.
print('components',D['routeChecks']['components'],'largest',D['routeChecks']['largestComponent'],'entrances',len(D['entrances']))
