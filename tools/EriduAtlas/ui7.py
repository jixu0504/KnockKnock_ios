from pathlib import Path
p=Path('v6-final/viewer').read_text()
def sub(a,b):
 global p
 assert a in p,a
 p=p.replace(a,b)
def cut(a,b,v):
 global p
 i=p.index(a);j=p.index(b,i);p=p[:i]+v+p[j:]
sub('</style>',"""#fold{position:fixed;top:calc(max(18px,env(safe-area-inset-top)) + 56px);right:max(18px,env(safe-area-inset-right));width:46px;height:46px;padding:0;display:grid;place-items:center;background:var(--panel);z-index:6}
#floor{top:calc(max(18px,env(safe-area-inset-top)) + 112px);flex-direction:column}
body.minimal>*:not(canvas):not(#fold){display:none!important}
body.minimal #fold{top:max(18px,env(safe-area-inset-top));background:var(--electric);color:#0b0b0c}
#fold svg{width:21px;height:21px}
#dbadges:empty,#dsource:empty,#dlines:empty{display:none}
#clearSearch{visibility:hidden}.searchbox:has(input:not(:placeholder-shown)) #clearSearch{visibility:visible}
#query{font-size:16px}#query::placeholder{font-size:13px}
#dlines .badge{font-size:12px}
@media(max-width:680px){
 #fold{right:10px;width:44px;height:44px;top:calc(max(10px,env(safe-area-inset-top)) + 52px)}
 #floor{top:calc(max(10px,env(safe-area-inset-top)) + 104px)}
 body.minimal #fold{top:max(10px,env(safe-area-inset-top))}
 aside{max-height:calc(100dvh - 36px)}
 #results{max-height:36dvh}
 #detail{max-height:58dvh}
}
@media(max-height:560px){#legend{display:none}aside{max-height:calc(100dvh - 40px)}#detail{max-height:calc(100dvh - 48px)}}
</style>""")
sub('<button id="theme"',"""<button id="fold" aria-label="收起全部控件" title="收起全部控件 (M)" aria-pressed="false"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="2"><path d="M9 3v6H3m12-6v6h6M3 15h6v6m6 0v-6h6"/></svg></button>
<button id="theme" """)
sub('新艾利都 · 街区地图','敲敲地图 · 新艾利都与罗斯凯利法')
sub('敲敲地图 <small>新艾利都','敲敲地图 <small>双城导览')
sub('全城','全图')
sub('地铁线路（推演）','地铁线路')
sub('创作补充地点','更多街边设施')
sub('线路及站位均为推演','新艾利都')
sub('地址 · 模拟门牌','地址');sub('联络编号 · 虚构，不可拨打','联络编号')
sub('原作与创作分层 · 非实测导航','敲敲地图')
cut('蓝框内按','</p>','原图对照覆盖新艾利都的八个街区。按 M 收起或恢复控件。')
cut('function resize()', 'function focusArea',"""function resize(){
 let old=B;W=innerWidth;H=innerHeight;ratio=Math.min(3,devicePixelRatio);B=Math.min(W/3560,H/2380);cv.width=W*ratio;cv.height=H*ratio
 if(!old){focusArea(-1);return}
 K=Math.max(B,K*B/old);if(activePOI&&W<=680)centerCard(activePOI);draw()
}
function centerCard(p){X=p.x;Y=p.y+(H-$('detail').getBoundingClientRect().top)/(2*K)}
function minimal(on){
 document.body.classList.toggle('minimal',on)
 let b=$('fold');b.ariaPressed=String(on);b.ariaLabel=on?'恢复全部控件':'收起全部控件';b.title=b.ariaLabel+' (M)'
 b.querySelector('path').setAttribute('d',on?'M3 9V3h6m6 0h6v6M3 15v6h6m6 0h6v-6':'M9 3v6H3m12-6v6h6M3 15h6v6m6 0v-6h6')
 draw()
}
$('fold').onclick=()=>minimal(!document.body.classList.contains('minimal'))
document.addEventListener('keydown',e=>{if(e.key.toLowerCase()==='m'&&!e.metaKey&&!e.ctrlKey&&!e.altKey&&!e.repeat&&!e.target.matches('input,select,textarea'))$('fold').click()})
""")
sub('X=1200;Y=800;K=B','X=1780;Y=1120;K=B')
sub('for(let [x,y,s,w,h] of D.zones)','for(let [x,y,s,w,h] of D.zones.slice(0,8))')
sub("$('floor').hidden=!hasFloor","$('floor').hidden=!hasFloor;[...$('floor').children].forEach((b,i)=>b.classList.toggle('on',F===i+1))")
sub("if(document.body.classList.contains('clean'))return false","if(document.body.classList.contains('clean'))return false;if(document.body.classList.contains('minimal'))return x>W-60-w/2&&y<64+h/2")
sub("$('theme'),$('legend')","$('theme'),$('fold'),$('legend'),document.querySelector('nav')")
sub('if(e.hidden)continue;','if(e.hidden||!e.offsetWidth)continue;')
a=p.index(" if($('texts').checked&&alpha<.65)");b=p.index(' // Transit',a)
block=p[a:b];p=p[:a]+p[b:]
sub(' // Existing district',block+' // Existing district')
sub('if(z<2.8){','if(z<2.55){')
sub("title(x,y,n,'area');let poi","if(blocked((x-l)*K,(y-t)*K,105,32))continue;let poi")
sub("if(poi)hitTargets.push({x:u,y:v,w:100,h:28,p:poi})","if(poi)title(x,y,n,'area')")
sub('taken.push([u,v,width,h])',"""taken.push([u,v,width,h])
 if(area){let p=D.pois.find(p=>p.name===name);if(p)hitTargets.push({x:u,y:v,w:width,h,p})}""")
cut('  if(z<2.55){','  // Neighborhood','')
sub("if(blocked(u,v,65,20))continue","if(blocked(u,v,65,20)||taken.some(([a,b,w,h])=>Math.abs(u-a)<w/2+35&&Math.abs(v-b)<h/2+27))continue;taken.push([u,v,68,34])")
sub("1.5:1.05","1.12:.84")
sub('65*B','Math.max(25,85*B)')
sub('if(points.size===1&&pointerTravel<7)',"if(points.size===1&&pointerTravel<7&&!document.body.matches('.minimal,.clean'))")
sub('pointerTravel=0;cv','pointerTravel=points.size?10:0;cv')
sub("$('home').onclick=()=>focusArea(-1)","$('home').onclick=()=>{$('detail').hidden=true;activePOI=null;focusArea(-1)}")
sub('a.href=cv.toDataURL();a.click()',"""let clean=document.body.classList.contains('clean');document.body.classList.add('clean');draw();a.href=cv.toDataURL();document.body.classList.toggle('clean',clean);draw();a.click()""")
cut(" $('dbadges').append", " $('dlines').replaceChildren()", """ setText('ddesc',p.guide);setText('daddr',p.address);setText('dphone',p.phone);setText('dhours',p.hours)
""")
sub("let rows=D.pois.filter(p=>(p.name+' '+p.area+' '+p.category).toLowerCase().includes(q)).slice(0,30)", """let rows=D.pois.filter(p=>(p.name+' '+p.area+' '+p.category+' '+p.address).toLowerCase().includes(q))
 const rank=p=>p.name.toLowerCase()===q?0:p.name.toLowerCase().startsWith(q)?1:p.name.toLowerCase().includes(q)?2:3
 rows.sort((a,b)=>rank(a)-rank(b));$('results').scrollTop=0""")
sub("+(p.basis==='invented'?' · 创作补充':'')",'')
sub("if(p.floor)F=p.floor","if(p.floor)F=p.floor;if(p.basis==='invented')$('extras').checked=true;if(p.category==='地铁'){$('transit').checked=true;$('legend').hidden=false};$('texts').checked=true;$('opacity').value=0;$('ref').classList.remove('on')")
sub('B*5.5','Math.max(B*6,2.6)')
sub("if(focus){K=", "if(focus&&p.category==='地区'){focusArea(ai)}else if(focus){K=")
sub("if(W<=680){X=p.x;Y=p.y+(H-$('detail').getBoundingClientRect().top)/(2*K)}","if(W<=680)centerCard(p)")
cut("$('focusPOI').onclick=", 'function showResults',"""$('focusPOI').onclick=()=>{if(activePOI){let p=activePOI;K=Math.max(K,3,B*8);X=p.x;Y=p.y;if(W<=680){$('detail').hidden=true}else X+=75/K;draw()}}
""")
sub("version:'5.0'","version:'7.0'")
sub("toggle('clean',!value);resize()","toggle('clean',!value);draw()")
sub("if(i<0){X=", "if(i>=8){$('opacity').value=0;$('ref').classList.remove('on');$('extras').checked=true}if(i<0){X=")
sub("if(i>=8){$('opacity')","if(i>=8){$('opacity')")
Path('viewer').write_text(p)
sub('双城导览','城市导览')
sub('轨道交通 <small>新艾利都','公共交通 <small>地铁 · 空中巴士')
sub('> 地铁线路','> 地铁与空中巴士')
sub('   const ps=m.points','   const ps=m.points')
sub('  const done=new Set()',"""  ctx.save()
  ctx.strokeStyle=dark?'#91d3e7':'#3c88af';ctx.lineWidth=2;ctx.setLineDash([5,5])
  for(let [x,y,a,b] of [[2430,390,2670,390],[2960,702,2960,1012]]){
    let [u,v]=pointAt(x,y),[j,k]=pointAt(a,b)
    ctx.beginPath();ctx.moveTo(u,v);ctx.lineTo(j,k);ctx.stroke()
    if(Math.hypot(j-u,k-v)>95){ctx.save();ctx.translate((u+j)/2,(v+k)/2);ctx.rotate(Math.atan2(k-v,j-u));ctx.fillStyle=color('#a6d5f3');ctx.fillRect(-36,-8,72,16);ctx.fillStyle=dark?'#bce2f9':'#245672';ctx.textAlign='center';ctx.font='600 11px'+css;ctx.fillText('空中巴士',0,4);ctx.restore()}
  }
  ctx.restore()
  const done=new Set()""")
sub("p.category+' '+p.address","p.category+' '+p.address+' '+(p.aliases||[]).join(' ')")
sub('if(z>1.5&&z<5','if(z<5')
sub("if(blocked((x-l)*K,(y-t)*K,105,32))","if((z<1.5&&y<1650&&x<2500)||blocked((x-l)*K,(y-t)*K,105,32))")
sub("let area=k==='area',small=", "let area=k==='area'||k==='district',small=")
sub("size=area?", "size=k==='district'?(W<=680?11:14):area?")
sub("if(poi)title(x,y,n,'area')","if(poi)title(x,y,n,'district')")
sub("p.basis==='invented'?1.12:.84","p.basis==='invented'?.95:.68")
sub("let threshold=p.basis", "let threshold=p.basis")
sub("if((K<threshold||z<2.2)", "if((K<threshold&&!(selected===8&&p.basis==='verified')||z<2.2)")
sub("if(focus&&p.category==='地区')", "if(focus&&p.category==='地区'&&ai>=0)")
sub("if(i>=8){$('opacity')","if(i>=8){$('opacity')")
sub("if(i<0){X=1780;Y=1120;K=B}", "if(i<0){X=1780;Y=1120;K=B}")
sub("if(i>=8){$('opacity')", "if(i>=8){$('opacity')")
sub("function openPOI(p,focus=false){","function openPOI(p,focus=false){")
sub("if(W<=680)centerCard(p)","if(W<=680)centerCard(p)")
sub("let q=$('query').value", "let q=$('query').value")
sub("let old=B;","let old=B;")
sub("K=Math.max(B,K*B/old);", "K=Math.abs(K-old)<.00001?B:Math.max(B,K);")
sub("if(activePOI&&W<=680)", "if(activePOI&&!$('detail').hidden&&W<=680&&!document.body.matches('.minimal,.clean'))")
sub("if(p.floor)F=p.floor;", "if(p.floor)F=p.floor;")
sub("setText('ddesc',p.guide)", "setText('ddesc',p.guide)")
sub("if(poi)hitTargets.push({x:u,y:v,w:24,h:24,p:poi})","if(poi)hitTargets.push({x:u,y:v,w:24,h:24,p:poi})")
Path('viewer').write_text(p)
sub('if(Math.hypot(j-u,k-v)>95)', 'if(Math.hypot(j-u,k-v)>135)')
sub('if(i>=8){',"""$('ref').disabled=i>=8;$('ref').title=i>=8?'此区域暂无对照图':'显示原图'
 if(i>=8){""")
sub('</style>',"""button:disabled{color:var(--tertiary);cursor:default}
@media(max-width:680px){#legend{bottom:calc(38px + env(safe-area-inset-bottom))}aside:has(details[open])~#legend,aside:has(#results:not([hidden]))~#legend{display:none}}
</style>""")
sub("if(focus&&p.category==='地区'&&ai>=0){focusArea(ai)}","if(focus&&p.category==='地区'&&ai>=0){focusArea(ai);if(W>680){X=p.x+40/K;Y=p.y}}")
sub("if(p.basis==='invented')$('extras')","$('ref').disabled=p.area==='布亚斯特城区'||ai>=8;if(p.basis==='invented')$('extras')")
sub("if(W<=680){$('detail').hidden=true}","if(W<=680){$('detail').hidden=true}")
sub("if(W<=680)centerCard(p)","if(W<=680)centerCard(p)")
p='\n'.join(p.splitlines())
Path('viewer').write_text(p)
sub("cat==='交通'?'P'", "cat==='交通'?(/空港|布亚斯特西站/.test(p.name)?'✈':/停车/.test(p.name)?'P':'车')")
sub("if(ai>=0){selected=ai;areas.value=ai}","if(ai>=0){selected=ai;areas.value=ai}else if(p.area==='布亚斯特城区'){selected=8;areas.value=8}else{selected=-1;areas.value=-1}")
sub("if(!p)return\n activePOI", "if(!p)return\n activePOI")
Path('viewer').write_text(p)
