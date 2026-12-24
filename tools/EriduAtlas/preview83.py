from pathlib import Path
from playwright.sync_api import sync_playwright
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');q=b.new_page(viewport={'width':1100,'height':800});q.goto(Path('Navigator.html').resolve().as_uri());q.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 for name,x,y,k in [('观',1704,48,9),('坪',1674,102,3.45),('住宅',1150,490,4)]:
  q.evaluate(f"document.body.classList.add('clean');X={x};Y={y};K={k};draw()")
  q.screenshot(path=name+'83.png')
 b.close()
