from roadnet8 import *
print(sorted(map(len,components),reverse=True)[:6],len(review))
main=set(max(components,key=len));en={x['placeId']:x['node'] for x in entrances}
print('main',sum(n in main for n in en.values()))
for p in D['pois']:
 if p['name'] in ('Random Play','煮釜火锅店','工地升降平台','141 杂货店','工人食堂','随便观','缆车-澄辉坪站','金手指电玩店','光映站','劳保物资站','仓储区'):
  n=en.get(p['id']);print(p['name'],n,n in main)
print('stairs',[(e['geometry'],e['from'] in main) for e in edge if e['type']=='stairs'])
print('reject',[(e['type'],e['geometry'][:1]) for e in review if e['type']!='walk'][:6])
