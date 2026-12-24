from playwright.sync_api import sync_playwright
from pathlib import Path
from PIL import Image
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');t=b.new_page(viewport={'width':1440,'height':960});t.on('pageerror',lambda e:print('ERROR',e));t.goto(Path('Navigator.html').resolve().as_uri());t.wait_for_timeout(200)
 t.screenshot(path='nav.png');t.evaluate("document.body.className='clean'")
 out=Image.new('RGB',(1440,960))
 for i in range(8):
  t.evaluate(f'focusArea({i})');t.screenshot(path=f'nav{i}.png');a=Image.open(f'nav{i}.png');a.thumbnail((480,320));out.paste(a,(i%3*480,i//3*320))
 out.save('compare.jpg',quality=90)
 b.close()
