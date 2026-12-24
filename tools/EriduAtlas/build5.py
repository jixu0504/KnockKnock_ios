p=open('nav.py').read()
start=p.index('for g in parts(blocks):')
p=p[:start]+open('detail5.py').read()+'\n'+p[start:]
p=p.replace('else:lots(g)','else:district_lots(g)')
p=p.replace("s=''.join(path(a.coords)+'Z' for a in [g.exterior,*g.interiors])","s=''.join(path(a.coords)+'Z' for a in [g.exterior,*g.interiors])")
# Close existing unoccupied service plots with facilities rather than identical houses.
start=p.index('print(len(data)')
p=p[:start]+'''
exec(open('places5.py').read())
'''+p[start:]
p=p.replace('marks=marks)','marks=marks,pois=pois,metro=metro,neighborhoods=neighborhoods)')
p=p.replace("labels.append([x+a*s,y+b*s,t,k,z,f])","labels.append([x+a*s,y+b*s,t,k,z,f])")
# remove old game-style tiny labels. stairs remain.
open('nav5.py','w').write(p)
