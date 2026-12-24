from pathlib import Path
from playwright.sync_api import sync_playwright
from PIL import Image
import json,base64
ROOT=Path.cwd()
with sync_playwright() as p:
 browser=p.chromium.launch(channel='chrome');page=browser.new_page(viewport={'width':1440,'height':960},device_scale_factor=1);errs=[]
 page.on('pageerror',lambda e:errs.append(str(e)));page.goto((ROOT/'Navigator.html').as_uri());page.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 page.evaluate("EriduMap.setTheme('light')");page.screenshot(path='V7-light.png')
 for theme in ['light','dark']:
  page.evaluate(f"EriduMap.setTheme('{theme}')");page.click('#home');page.screenshot(path=f'V7-{theme}.png')
  for i in range(21):
   page.select_option('#area',str(i));page.wait_for_timeout(40)
   assert page.evaluate('hitTargets.filter(h=>h.p.category!=="地区").length')>0,(theme,i)
   page.screenshot(path=f'v7/{theme}-{i}.png')
   if i in [2,3]:
    assert page.locator('#floor').is_visible()
    page.locator('#floor button').nth(1).click();assert page.evaluate('F')==2
    page.screenshot(path=f'v7/{theme}-{i}-2F.png');page.locator('#floor button').first.click()
  page.select_option('#area','0')
  target=page.evaluate('hitTargets.find(h=>h.p.name==="Random Play")')
  assert target
  page.mouse.click(target['x'],target['y']);assert page.locator('#dname').inner_text()=='Random Play'
  page.click('#closeDetail')
 page.fill('#query','德丰');page.locator('#results button').first.click();assert page.locator('#dname').inner_text()=='德丰大押'
 page.screenshot(path='V7-detail.png');page.click('#closeDetail');page.click('#clearSearch')
 page.click('summary');page.uncheck('#transit');assert page.locator('#legend').is_hidden();page.check('#transit')
 page.fill('#opacity','45');page.screenshot(path='v7/overlay.png');page.fill('#opacity','0')
 page.uncheck('#extras');page.check('#extras');page.click('summary')
 allp=page.evaluate('D.pois')
 for q in allp:
  assert q.get('source') and q.get('description') and q.get('basis') and q.get('id')
  assert q['phone'].startswith('ER-')
  assert page.evaluate('(id)=>EriduMap.focusPlace(id)',q['id'])
  assert page.locator('#dphone').inner_text().startswith('ER-')
 page.click('#closeDetail')
 page.set_viewport_size({'width':390,'height':844})
 for theme in ['light','dark']:
  page.evaluate(f"EriduMap.setTheme('{theme}')");page.select_option('#area','6');page.screenshot(path=f'V7-phone-{theme}.png')
  target=page.evaluate('hitTargets.find(h=>h.p.name==="德丰大押")||hitTargets.find(h=>h.p.basis==="verified")')
  if target:page.mouse.click(target['x'],target['y']);page.screenshot(path=f'V7-phone-detail-{theme}.png');page.click('#closeDetail')
 page.set_viewport_size({'width':2400,'height':1600});page.wait_for_function('W===2400&&H===1600');page.evaluate("document.body.classList.add('clean')")
 for theme in ['light','dark']:
  page.evaluate(f"EriduMap.setTheme('{theme}');focusArea(-1);ratio=3;cv.width=W*ratio;cv.height=H*ratio;draw()")
  Path(f'CityNav07-{theme}.png').write_bytes(base64.b64decode(page.evaluate("(()=>{ratio=3;cv.width=W*ratio;cv.height=H*ratio;draw();return cv.toDataURL().split(',')[1]})()")))
 page.evaluate("EriduMap.setTheme('light')")
 assert not errs,errs
 print(json.dumps({'pois':len(allp),'metroLines':page.evaluate('D.metro.length'),'stationCalls':page.evaluate('D.metro.reduce((n,m)=>n+m.stations.length,0)'),'uniqueStations':len(set(s['name'] for m in page.evaluate('D.metro') for s in m['stations'])),'detailsChecked':len(allp),'errors':errs},ensure_ascii=False))
 page.close();browser.close()
for f in ['V7-light','V7-dark','V7-detail']:
 Image.open(f+'.png').resize((960,640),Image.Resampling.LANCZOS).save(f+'-preview.png')
