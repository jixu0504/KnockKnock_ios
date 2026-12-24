from pathlib import Path
def read(n):return Path('backup82/'+n+'.py').read_text()
s=read('land8')
s=s[:s.index('  if h.area>350:')]+Path('homes83').read_text()+s[s.index('  building(h.buffer(-.8)'):]
s=s[:s.index('  roads6=')]+Path('district83').read_text()+s[s.index('  envelope='):]
s=s[:s.index('  steps=[(218')]+"""  steps=[(377,200,12),(328,327,90),(250,292,90),(85,367,10)]
  gardens=[(286,211,44,34),(173,223,21,16),(314,356,11,15)]
"""+s[s.index(' else:\n  roads6='):]
s=s.replace(' for h in parts(region.difference',""" if i==6:
  for a,b,rx,ry in [(387,95,21,11),(399,131,19,27),(204,290,36,32),(581,162,12,15),(375,262,14,13)]:
   plaza=world(box(a-rx,b-ry,a+rx,b+ry).buffer(3))
   add(plaza,'#fffcf4');gaps.append(plaza.buffer(.7))
  for a,b,u,v in [(365,56,400,75),(354,61,362,78),(402,61,412,78),(564,175,593,187)]:
   wing=world(box(a,b,u,v));building(wing);gaps.append(wing.buffer(1))
 for h in parts(region.difference""")
Path('land8.py').write_text(s)
s=read('nav8').replace('route([(0,262),(109,262),(162,262)],9);route([(586,130),(640,130)],8);','').replace("open('Navigator.html','w')","open('stage83.html','w')")
Path('nav8.py').write_text(s)
