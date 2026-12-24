from pathlib import Path
from playwright.sync_api import sync_playwright
from PIL import Image
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');q=b.new_page(viewport={'width':1440,'height':960});errs=[];q.on('pageerror',lambda e:errs.append(str(e)));q.goto(Path('Navigator.html').resolve().as_uri());q.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 for theme in ['light','dark']:
  q.evaluate(f"EriduMap.setTheme('{theme}')")
  for n,x,y,k in [('city',600,1390,3.2),('failume',1682,104,4.2),('sailume',2220,203,4.4),('ros',3045,320,2),('canyon',260,340,1.55),('overview',1780,1120,.4)]:
   q.evaluate(f"X={x};Y={y};K={k};draw()");q.screenshot(path=f'V8-{n}-{theme}.png')
   a=Image.open(f'V8-{n}-{theme}.png');a.thumbnail((1000,700));a.save(f'V8-{n}-{theme}-preview.png')
 q.set_viewport_size({'width':390,'height':844});q.evaluate("EriduMap.setTheme('light');X=2220;Y=203;K=3.4;draw()");q.screenshot(path='V8-phone.png');q.click('#layers');q.screenshot(path='V8-phone-layers.png')
 print('errors',errs)
 q.evaluate("EriduMap.focusPlace(D.pois.find(p=>p.front!==undefined&&p.area==='桐荫里').id)")
 q.screenshot(path='V8-phone-detail.png')
 print(q.evaluate("(()=>{let t=performance.now();for(let i=0;i<12;i++)draw();return (performance.now()-t)/12})()"))
 b.close()
