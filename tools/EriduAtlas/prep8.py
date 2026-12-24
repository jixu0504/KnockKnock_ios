from pathlib import Path
p=Path('nav7.py').read_text()
def cut(a,b,v):
 global p
 p=p[:p.index(a)]+v+p[p.index(b,p.index(a)):]
cut('for i in range(27,490','areas=[','')
p=p.replace('limits=unary_union','exec(open("land8.py").read())\ncanyon()\nlimits=unary_union').replace('def building(g,z=0,fl=0,color=roof):','def building(g,z=0,fl=0,color=roof):\n if fl!=2:facades.extend(a for a in parts(g) if a.area>45)')
cut(' # long industrial','for g in parts(blocks):',' block8(g)\n')
p=p.replace('if g.area>4000 and R.random()<.14:', 'if 4000<g.area<17000 and R.random()<.12:')
p=p.replace('  shape(g.buffer(14).simplify(2),roof,0,0,fl,\'building\')','  shape(g.buffer(14).simplify(2),roof,0,0,fl,\'building\')')
cut('   vector((r<125)',' for m in a.get','   quarter(i)\n')
p=p.replace('g=LineString(p);shape(g,c,w,z,f,k)','g=LineString(p);shape(g,c,w,z,f,k)\n if f!=2:walks.append(local(g))')
cut("exec(open('places5.py')","print(len(data)",'''exec(open('outskirts8.py').read())
exec(open('front8.py').read())
''')
Path('nav8.py').write_text(p)
s=Path('expand.py').read_text().split('official=')[0]
s=s.replace('if g.area>6100:', 'if g.area>5000:').replace('if g.area>1500 and not inner.is_empty:', 'if g.area>1500 and not inner.is_empty and rng.random()<.22:').replace('else:lots(g)','else:block8(g)').replace('for l in lanes:add(l,white,3.6,1)','for l in lanes:trail(l,3.6,1)')
s=s.replace('streetLabels.extend','streetLabels=[];streetLabels.extend')
Path('outskirts8.py').write_text(s)
