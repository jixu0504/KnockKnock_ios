from pathlib import Path
from playwright.sync_api import sync_playwright
import json
from PIL import Image
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');q=b.new_page(viewport={'width':1440,'height':960});errors=[];q.on('pageerror',lambda e:errors.append(str(e)));q.goto(Path('Navigator.html').resolve().as_uri());q.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 q.select_option('#area','8');q.screenshot(path='Roscaelifer07.png')
 q.fill('#query','天之算枢');assert q.locator('#results button').count()==1;q.locator('#results button').click();assert q.locator('#dname').inner_text()=='罗斯凯利法';q.click('#closeDetail');q.click('#clearSearch')
 q.fill('#query','餐饮');assert q.locator('#results button').count()>30;q.click('#clearSearch')
 q.select_option('#area','8');v=q.evaluate('[X,Y,K,F]');q.click('#fold');assert q.locator('aside').is_hidden() and q.locator('#theme').is_hidden()
 assert q.evaluate('[X,Y,K,F]')==v
 assert q.locator('#fold').is_visible()
 q.screenshot(path='Minimal07.png');q.keyboard.press('m');assert q.locator('aside').is_visible();assert q.evaluate('[X,Y,K,F]')==v
 q.set_viewport_size({'width':1280,'height':840});assert q.evaluate('[X,Y,K]')==v[:3]
 q.evaluate('EriduMap.setControlsVisible(false)');assert q.locator('#fold').is_hidden();q.evaluate('EriduMap.setControlsVisible(true)');assert q.locator('#fold').is_visible()
 q.click('summary');q.uncheck('#extras');q.click('summary');q.fill('#query','赤陶');q.locator('#results button').first.click();assert q.locator('#extras').is_checked();q.click('#closeDetail');q.click('#clearSearch')
 q.set_viewport_size({'width':390,'height':844})
 for theme in ['light','dark']:
  q.evaluate(f"EriduMap.setTheme('{theme}')")
  q.fill('#query','吼吼饼铺');q.locator('#results button').click();q.screenshot(path=f'Phone07-{theme}.png')
  r=q.locator('#focusPOI').bounding_box();assert r['y']+r['height']<=844
  q.click('#focusPOI');assert q.locator('#detail').is_hidden()
  pt=q.evaluate('({x:(activePOI.x-X)*K+W/2,y:(activePOI.y-Y)*K+H/2})');assert 0<pt['x']<390 and 0<pt['y']<844
  q.click('#fold');q.screenshot(path=f'Phone07-minimal-{theme}.png');q.click('#fold')
  q.click('#clearSearch')
 for w,h in [(320,568),(844,390),(1920,1080)]:
  q.set_viewport_size({'width':w,'height':h});q.evaluate("EriduMap.focusPlace(D.pois.find(p=>p.name==='吼吼饼铺').id)")
  assert q.locator('#fold').is_visible();q.click('#closeDetail')
 q.set_viewport_size({'width':1440,'height':960});q.click('#home');q.evaluate("EriduMap.setTheme('light')");q.screenshot(path='Overview07.png')
 assert not errors,errors
 print('PASS search aliases >30 results, minimize/restore viewport, resize, phone positioning, layers, small screens',errors)
 b.close()
for n in ['Roscaelifer07','Overview07','Minimal07']:
 a=Image.open(n+'.png');a.thumbnail((1000,700));a.save(n+'-preview.png')
d=json.load(open('Eridu-vector.json'));old=json.load(open('v6-final/Eridu-vector.json'))
assert d['pois'][:210]!=old['pois'] # presentation fields changed, original locations retained
assert [(p['name'],p['x'],p['y']) for p in d['pois'][:210]]==[(p['name'],p['x'],p['y']) for p in old['pois']]
assert len(set(p['id'] for p in d['pois']))==len(d['pois'])
assert len(set((p['name'],p['area']) for p in d['pois']))==len(d['pois']),[p['name'] for p in d['pois'] if sum(x['name']==p['name'] for x in d['pois'])>1]
print('original POI coordinates preserved, names unique within each area, IDs unique',len(d['pois']))
