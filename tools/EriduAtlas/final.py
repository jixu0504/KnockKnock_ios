from pathlib import Path
from playwright.sync_api import sync_playwright
from PIL import Image
import json
with sync_playwright() as p:
 b=p.chromium.launch(channel='chrome');t=b.new_page(viewport={'width':1440,'height':960});err=[];t.on('pageerror',lambda e:err.append(e));t.goto(Path('Navigator.html').resolve().as_uri());t.wait_for_function('imgs.every(x=>x[2].naturalWidth>0)')
 for i in range(8):
  t.select_option('#area',str(i));t.click('#ref');assert t.input_value('#opacity')=='100';t.click('#ref')
  if i in (2,3):
   t.click('#floor button:nth-child(2)');assert t.evaluate('F')==2;t.click('#floor button:first-child')
 t.click('summary');t.evaluate("$('opacity').value=45;draw()");t.evaluate("$('opacity').value=0;draw()");t.check('#collect');t.check('#bounds');t.uncheck('#bounds');t.uncheck('#collect');t.click('summary')
 t.select_option('#area','0');t.screenshot(path='Sixth.png')
 t.click('#plus');t.click('#minus')
 with t.expect_download() as dl:t.click('#exp')
 print(dl.value.suggested_filename)
 t.set_viewport_size({'width':390,'height':844});t.select_option('#area','1');t.screenshot(path='Phone.png')
 t.evaluate("document.body.className='clean'");t.set_viewport_size({'width':2400,'height':1600})
 t.evaluate('focusArea(-1);ratio=3;cv.width=W*ratio;cv.height=H*ratio;draw()')
 import base64
 Path('CityNav.png').write_bytes(base64.b64decode(t.evaluate("(()=>{focusArea(-1);ratio=3;cv.width=W*ratio;cv.height=H*ratio;draw();return cv.toDataURL().split(',')[1]})()")))
 t.evaluate('ratio=1;cv.width=W;cv.height=H;draw()')
 for i in range(8):
  t.evaluate(f'focusArea({i})');t.screenshot(path='nav'+str(i)+'.png')
 print('errors',err);b.close()
Image.open('Sixth.png').resize((960,640)).save('Preview.png')
