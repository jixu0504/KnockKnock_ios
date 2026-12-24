from playwright.sync_api import sync_playwright
from pathlib import Path
from PIL import Image
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');t=b.new_page(viewport={'width':1440,'height':960});errs=[]
 t.on('pageerror',lambda e:errs.append(str(e)));t.goto(Path('Navigator.html').resolve().as_uri());t.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 t.screenshot(path='V5-light.png')
 t.click('#theme');t.screenshot(path='V5-dark.png')
 t.select_option('#area','6');t.screenshot(path='V5-failume.png')
 t.fill('#query','光映');t.locator('#results button').first.click();t.screenshot(path='V5-detail.png')
 print('data',t.evaluate('({pois:D.pois.length,paths:D.paths.length,stations:D.metro.reduce((n,m)=>n+m.stations.length,0),hits:hitTargets.length})'));print('errors',errs)
 b.close()
