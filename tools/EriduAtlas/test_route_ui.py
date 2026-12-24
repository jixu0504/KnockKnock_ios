from pathlib import Path
from playwright.sync_api import sync_playwright
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');q=b.new_page(viewport={'width':1440,'height':960});errs=[];q.on('pageerror',lambda e:errs.append(str(e)));q.goto(Path('Navigator.html').resolve().as_uri());q.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 assert q.locator('#routeSwitch').is_visible() is False
 q.click('#layers');assert q.locator('#routeSwitch').is_visible()
 q.check('#routeSwitch');assert q.evaluate('routeDebug') is True
 q.screenshot(path='Roadnet08-preview.png')
 q.uncheck('#routeSwitch');assert q.evaluate('routeDebug') is False
 q.click('#closeLayers');q.evaluate("focusArea(-1)");assert not errs,errs
 print({'nodes':q.evaluate('ROADNET.nodes.length'),'edges':q.evaluate('ROADNET.edges.length'),'errors':errs})
 b.close()
