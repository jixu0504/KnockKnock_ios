from pathlib import Path
from playwright.sync_api import sync_playwright
from PIL import Image
import json,time,base64
D=json.load(open('Eridu-vector.json'));errors=[]
assert len(set(p['id'] for p in D['pois']))==len(D['pois'])
assert all(p.get('guide') and p.get('hours') and p.get('address') for p in D['pois'])
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome')
 q=b.new_page(viewport={'width':1440,'height':960});q.on('pageerror',lambda e:errors.append(str(e)))
 q.goto(Path('Navigator.html').resolve().as_uri());q.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 for theme in ['light','dark']:
  q.evaluate(f"EriduMap.setTheme('{theme}')")
  q.click('#overview')
  q.screenshot(path=f'Overview08-{theme}.png')
  for i in range(len(D['names'])):
   q.select_option('#area',str(i))
   assert q.evaluate('hitTargets.length')>0,(theme,i)
   if i in [2,3]:
    assert q.locator('#floor').is_visible()
    q.locator('#floor button').nth(1).click();assert q.evaluate('F')==2
    q.locator('#floor button').first.click();assert q.evaluate('F')==1
   if i in [0,4,6,7,8]:
    q.screenshot(path=f'District08-{i}-{theme}.png')
  q.click('#layers');q.uncheck('#metroSwitch');assert q.locator('#legend').is_hidden()
  q.check('#metroSwitch');assert q.locator('#legend').is_visible();q.click('#closeLayers')
  for cat in ['餐饮','商店','医疗','生活服务','全部']:
   q.locator(f'#categories button[data-category="{cat}"]').click()
   assert q.evaluate('categoryFilter')==cat
  q.fill('#query','天之算枢');q.locator('#results button').first.click()
  assert q.locator('#dname').inner_text()=='罗斯凯利法'
  q.click('#closeDetail');q.click('#clearSearch')
  q.fill('#query','新艾利都');assert q.locator('#results button').count()==61
  q.locator('#results button').last.click();assert q.locator('#results button').count()==121
  q.click('#clearSearch')
 q.fill('#query','吼吼饼铺');q.locator('#results button').first.click();assert q.locator('#dname').inner_text()=='吼吼饼铺';q.click('#focusPOI');q.click('#closeDetail');q.click('#clearSearch')
 q.evaluate('X=600;Y=1390;K=5;draw()')
 state=q.evaluate('[X,Y,K,F]');q.click('#fold')
 assert q.locator('aside').is_hidden() and q.locator('#layers').is_hidden()
 assert q.locator('#fold').is_visible();assert q.evaluate('[X,Y,K,F]')==state
 q.keyboard.press('m');assert q.locator('aside').is_visible();assert q.evaluate('[X,Y,K,F]')==state
 q.set_viewport_size({'width':1280,'height':800});assert q.evaluate('[X,Y,K,F]')==state
 q.evaluate('EriduMap.setControlsVisible(false)');assert q.locator('#fold').is_hidden();q.evaluate('EriduMap.setControlsVisible(true)')
 # Every venue can be opened without building thousands of result DOM nodes.
 checked=q.evaluate("""()=>{for(let p of D.pois){if(!EriduMap.focusPlace(p.id)||document.querySelector('#dname').textContent!==p.name||!document.querySelector('#ddesc').textContent)throw Error(p.id)}return D.pois.length}""")
 q.click('#closeDetail');q.fill('#query','')
 for w,h in [(390,844),(320,568),(844,390)]:
  q.set_viewport_size({'width':w,'height':h})
  for theme in ['light','dark']:
   q.evaluate(f"EriduMap.setTheme('{theme}')")
   q.click('#overview');q.click('#layers')
   assert q.locator('#layerPanel').is_visible()
   r=q.locator('#layerPanel').bounding_box();assert r['x']>=0 and r['x']+r['width']<=w+.5
   q.click('#modeDark' if theme=='dark' else '#modeLight');q.click('#closeLayers')
   q.fill('#query','吼吼饼铺');q.locator('#results button').first.click()
   r=q.locator('#focusPOI').bounding_box();assert r['y']+r['height']<=h,r
   if w==390:q.screenshot(path=f'Phone08-detail-{theme}.png')
   q.click('#focusPOI')
   if w<=680:assert q.locator('#detail').is_hidden()
   else:q.click('#closeDetail')
   q.click('#clearSearch');q.click('#fold');q.click('#fold')
 q.set_viewport_size({'width':1440,'height':960})
 q.wait_for_function("W===1440&&H===960");q.evaluate("categoryFilter=\"全部\"")
 q.evaluate("X=600;Y=1390;K=5;draw()")
 print(q.evaluate("({W,H,X,Y,K,categoryFilter,hits:hitTargets.length,targets:hitTargets.slice(0,2).map(a=>[a.x,a.y,a.p.name])})"))
 target=q.evaluate('hitTargets.find(h=>h.x>350&&h.x<W-120&&h.y>90&&h.y<H-100&&h.p.front!==undefined&&h.p.tier)')
 assert target;q.mouse.click(target['x'],target['y']);assert q.locator('#dname').inner_text()==target['p']['name']
 q.click('#closeDetail')
 performance=q.evaluate("(()=>{let t=performance.now();for(let i=0;i<30;i++)draw();return (performance.now()-t)/30})()")
 q.set_viewport_size({'width':2400,'height':1600});q.wait_for_function('W===2400');q.evaluate("document.body.classList.add('clean')")
 for theme in ['light','dark']:
  q.evaluate(f"setTheme('{theme}');focusArea(-1);draw()")
  Path(f'CityNav08-{theme}.png').write_bytes(base64.b64decode(q.evaluate("cv.toDataURL().split(',')[1]")))
 assert not errors,errors
 print(json.dumps({'placesChecked':checked,'frontagePois':sum('front' in p for p in D['pois']),'zones':len(D['names']),'avgDrawMs':round(performance,2),'errors':errors},ensure_ascii=False))
 b.close()
for f in Path('.').glob('District08-*.png'):
 a=Image.open(f);a.thumbnail((1000,700));a.save(f.with_name(f.stem+'-preview.png'))
for f in Path('.').glob('Overview08-*.png'):
 a=Image.open(f);a.thumbnail((1000,700));a.save(f.with_name(f.stem+'-preview.png'))
