from playwright.sync_api import sync_playwright
from pathlib import Path
import json
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');print('Chrome',b.version)
 q=b.new_page(viewport={'width':390,'height':844},is_mobile=True,has_touch=True,offline=True)
 errs=[];q.on('pageerror',lambda e:errs.append(str(e)));q.on('request',lambda r:errs.append(r.url[:80]) if r.url.startswith('http') else None)
 q.set_default_timeout(4000)
 q.goto(Path('KnockNav.html').resolve().as_uri())
 tap=lambda id:q.locator('#'+id).tap()
 def choose(key,n):
  tap(key);q.fill('#term',n);q.locator('.result').first.tap()
 print(q.evaluate("""()=>{
 let p=n=>Net.place(D.pois.find(x=>x.name===n)),up={node:'n-11987'}
 let tests=[[p('Random Play'),p('141 杂货店'),false],[p('Random Play'),p('煮釜火锅店'),false],[p('机务街站'),p('映诉湾站'),true],[p('工地升降平台'),up,false],[up,p('工地升降平台'),false],[{node:'n-04857'},{node:'n-03428'},false],[p('Random Play'),p('贝克福德街'),false]]
 return tests.map(([a,b,t],i)=>{
 let r=Net.solve(a,b,t)
 if(i===6){if(!r.error)throw Error('unreachable');return r.error}
 if(!r.parts||r.parts.some((e,j)=>j&&e.a.join()!==r.parts[j-1].b.join()))throw Error('broken path '+i)
 if(i===2&&!r.legs.some(l=>l.transfer)||[3,4].includes(i)&&!r.edges.some(e=>e.type==='stairs')||i===5&&!r.edges.some(e=>e.deck))throw Error('mode '+i)
 return [Math.round(r.meters),Math.round(r.time),r.legs.map(l=>l.mode)]})
 }"""))
 assert q.evaluate("!routeDebug && !Net.snap(-500,-500,1)")
 tap('layers');tap('routeSwitch');assert q.evaluate('routeDebug');tap('routeSwitch');tap('modeDark');tap('closeLayers')
 choose('search','141 杂货店');tap('asEnd');tap('swap');assert '141' in q.inner_text('#start');tap('swap')
 q.screenshot(path='dark.png');tap('begin');q.wait_for_timeout(450);tap('pause')
 x=q.inner_text('#timeLeft');q.wait_for_timeout(350);assert x==q.inner_text('#timeLeft')
 c=q.context.new_cdp_session(q)
 def touch(k,*pts):c.send('Input.dispatchTouchEvent',{'type':'touch'+k,'touchPoints':[{'x':x,'y':y,'id':i} for i,(x,y) in enumerate(pts)]})
 def swipe(x,y,u,v):
  touch('Start',(x,y));touch('Move',(u,v));touch('End')
 swipe(110,270,170,320);assert '恢复' in q.inner_text('#locate');tap('locate')
 for _ in range(5):tap('speed')
 tap('pause');q.wait_for_selector('#done',timeout=9000);print('arrival',q.inner_text('#timeLeft'));tap('done')
 z=q.evaluate('K');touch('Start',(120,240),(240,240));touch('Move',(70,240),(290,240));touch('End');assert q.evaluate('K')>z
 r=q.locator('#grip').bounding_box();swipe(175,int(r['y']+11),175,int(r['y']+65));assert q.locator('#dock.mini').count()
 q.wait_for_timeout(250);tap('grip');q.wait_for_timeout(100);assert not q.is_visible('#find')
 q.evaluate('X=499.56;Y=884;F=2;K=6;draw()')
 touch('Start',(195,422));q.wait_for_timeout(650);touch('End');assert '地图选点' in q.inner_text('#sheet');tap('asEnd');assert '楼梯' in q.inner_text('#sheet')
 tap('reset');choose('finish','贝克福德街');assert '不可达' in q.inner_text('#sheet')
 tap('reset');choose('start','机务街站');choose('finish','映诉湾站');tap('mode1');assert '换乘' in q.inner_text('#sheet')
 q.screenshot(path='rail.png');tap('begin')
 for _ in range(5):tap('speed')
 q.wait_for_function("document.getElementById('cue').innerText.includes('换乘 M3')",timeout=8000)
 q.screenshot(path='transfer.png');q.wait_for_selector('#done',timeout=14000);print('M1 to M3 arrival confirmed')
 tap('done');choose('finish','映诉湾站');tap('mode1')
 q.set_viewport_size({'width':320,'height':568});q.evaluate("KnockNav.configure({theme:'light',topBar:false})");q.wait_for_timeout(300);q.screenshot(path='small.png');assert not q.is_visible('#mast');tap('begin');tap('stop');assert not errs,errs
 print('PASS offline, input, playback, views, gestures')
