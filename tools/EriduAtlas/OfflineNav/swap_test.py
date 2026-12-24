from pathlib import Path
import tempfile,subprocess,json,sys
from playwright.sync_api import sync_playwright
with tempfile.TemporaryDirectory() as tmp, sync_playwright() as pw:
    base=Path(tmp)
    def save(name,obj): (base/name).write_text(json.dumps(obj))
    cfg=dict(name='测试港',version='test',map='map.json',network='net.json',images='images.json',
             view=[300,300,600,600],floorZones=[],homeId='pier')
    save('config.json',cfg)
    save('images.json',[])
    d={key:[] for key in 'zones names labels marks metro neighborhoods streetLabels'.split()}
    d.update(version='test',paths=[['M0 0H600V600H0Z','#f6f5f0',0,0,0,'land',[0,0,600,600]],
             ['M250 250H350V350','#ffffff',10,0,0,'road',[250,250,350,350]]],pois=[])
    r=dict(version='test',distanceModel=dict(simulatedMetersPerUnit=1.5),nodes=[],edges=[],entrances=[])
    for k,name,x in [('pier','测试码头',250),('park','港口公园',350)]:
        d['pois'].append(dict(id=k,name=name,x=x,y=x,area='测试港',category='公园',basis='invented'))
        r['nodes'].append(dict(id='pt-'+k,x=x,y=x,floor=1,type='endpoint'))
        r['entrances'].append(dict(placeId=k,node='pt-'+k))
    r['edges'].append({'id':'trail','from':'pt-pier','to':'pt-park','geometry':[[250,250],[350,250],[350,350]],'direction':'forward','type':'walk','floor':1})
    save('map.json',d)
    save('net.json',r)
    cmd=[sys.executable,'build.py',base/'config.json',base/'page.html']
    subprocess.run(cmd,check=True)
    b=pw.chromium.launch(channel='chrome')
    q=b.new_page(offline=True,viewport=dict(width=390,height=844))
    errors=[]
    q.on('pageerror',lambda e:errors.append(str(e)))
    q.goto((base/'page.html').as_uri())
    q.set_default_timeout(2500)
    assert not errors,errors
    assert '测试码头' in q.inner_text('#start')
    q.click('#finish');q.fill('#term','港口公园');q.click('.result')
    assert '300 米' in q.inner_text('#sheet')
    q.click('#begin');q.wait_for_timeout(400);q.click('#stop');q.click('#swap')
    assert '不可达' in q.inner_text('#sheet') and not errors,errors
    b.close()
    r['nodes'][0]['x']+=1
    save('net.json',r)
    bad=subprocess.run(cmd,capture_output=True,text=True)
    assert bad.returncode and '端点错位' in bad.stderr
    print('PASS replacement map, new IDs, turn, playback, one-way, invalid geometry rejected')
