from playwright.sync_api import sync_playwright
from pathlib import Path
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');q=b.new_page(viewport={'width':390,'height':844},is_mobile=True,has_touch=True,offline=True);q.on('pageerror',lambda e:print(e.stack));q.goto(Path('KnockNav.html').resolve().as_uri());q.screenshot(path='home.png')
 print(q.evaluate("""()=>{let p=n=>Net.place(D.pois.find(x=>x.name===n));return [['Random Play','141 杂货店'],['Random Play','煮釜火锅店'],['机务街站','映诉湾站'],['Random Play','贝克福德街']].map(([a,b])=>[a,b,...[false,true].map(t=>{let r=Net.solve(p(a),p(b),t);return r.error||[r.meters,r.legs.map(x=>x.mode)]})])}"""))
 q.set_default_timeout(2000);q.tap('#finish');q.tap('.result[data-i="1"]');q.screenshot(path='preview.png');q.tap('#begin');q.screenshot(path='play.png')
