function openPOI(p){window.showPlace?.(p)}
;(()=>{
const dock=$('dock'),sheet=$('sheet'),term=$('term'),root=document.documentElement
const all=D.pois.map(Net.place)
for(const entry of MAP_CONFIG.extra||[])all.push({...Net.nodes.get(entry.node),...entry})
const byId=new Map(all.map(p=>[p.id,p]))
const home=byId.get(MAP_CONFIG.homeId)
document.title='敲敲导航 · '+MAP_CONFIG.name
let start=home,finish=null,card=null,mode=0,routes=[],trip=null,playing=false,paused=false,arrived=false,follow=true,time=0,rate=1,last=0,frame=0,field='',results=[],timer,hold,showTop=true,host=false
const esc=s=>String(s??'').replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const origin=p=>p.cut||p.name.startsWith('地图选点')?'选点':p.basis==='invented'?'推演':p.basis==='record'?'资料':'原作'
const dist=d=>d>=1000?(d/1000).toFixed(2)+' 公里':Math.ceil(d)+' 米'
function duration(s){
 const n=Math.max(0,Math.ceil(s))
 if(n<60)return n+' 秒'
 if(n<3600)return Math.floor(n/60)+' 分 '+String(n%60).padStart(2,'0')+' 秒'
 return Math.floor(n/3600)+' 小时 '+Math.floor(n%3600/60)+' 分'
}
const btn=(id,label,cls='')=>'<button id="'+id+'" class="'+cls+'">'+label+'</button>'
const note=t=>'<div class="note">'+t+'</div>'
function toast(t){$('notice').textContent=t;$('notice').hidden=false;clearTimeout(timer);timer=setTimeout(()=>$('notice').hidden=true,2300)}
function measure(){if(!dock.hidden)root.style.setProperty('--dockH',dock.offsetHeight+'px')}
new ResizeObserver(measure).observe(dock)
function center(p,k=K){
 K=Math.max(B,k);X=p.x;Y=p.y+(H-dock.getBoundingClientRect().top-(playing?$('guide').getBoundingClientRect().bottom:70))/2/K
}
const anchor=p=>Net.nodes.get(p.node)||p
function fit(){
 if(!trip?.parts)return
 let pts=trip.parts.flatMap(p=>[p.a,p.b]),xs=pts.map(p=>p[0]),ys=pts.map(p=>p[1]),u=Math.min(...xs),v=Math.min(...ys),dx=Math.max(...xs)-u,dy=Math.max(...ys)-v
 let top=Math.max(84,$('layers').getBoundingClientRect().bottom+31),bottom=dock.getBoundingClientRect().top-38
 K=Math.max(.03,Math.min(10,(W-130)/Math.max(1,dx),Math.max(42,bottom-top)/Math.max(1,dy)))
 X=u+dx/2;Y=v+dy/2+(H-top-bottom)/2/K;F=anchor(start).floor||1;draw()
}
function plan(auto=true){
 routes=finish?[Net.solve(start,finish,false),Net.solve(start,finish,true)]:[]
 if(auto)mode=routes[0]?.error&&!routes[1]?.error?1:0
 trip=routes[mode];card=null;activePOI=null;dock.classList.remove('mini');render();fit()
}
function choose(p,key){
 if(key==='start')start=p;else finish=p
 F=anchor(start).floor||1
 plan();if(!trip?.parts){center(anchor(p),3.5);draw()}
}
function show(p){
 if(!p||playing)return
 card=p;activePOI=p;dock.classList.remove('mini');layersOpen(false);render()
 F=p.floor||1;center(p,Math.max(K,p.category==='地区'?1.2:3.6));draw()
}
window.showPlace=p=>show(Net.place(p))
function endpoint(p,key){
 return '<button class="endpt" id="'+key+'"><em>'+(key==='start'?'起点':'终点')+'</em><span>'+esc(p?.name||'搜索地点或长按地图')+'</span>'+(p?'<small>'+origin(p)+'</small>':'')+'</button>'
}
function summary(){
 if(!trip?.parts)return '<div role="status" class="error">'+esc(trip?.error)+'</div>'+note('可切换出行方式，或重新选择起终点。')
 return '<div class="stats"><div><b>'+duration(trip.time)+'</b>　'+dist(trip.meters)+'</div>'+btn('allRoute','全程 ↗','statLink')+'</div>'
}
function legs(){
 return trip.legs.map(l=>'<div class="leg"><i class="'+(Net.lines[l.mode]?(Net.lines[l.mode].mode||'metro'):'')+'">'+(Net.lines[l.mode]?(Net.lines[l.mode].name||l.mode):l.mode==='楼梯'?'⇅':'↗')+'</i><div>'+ (l.stops?(l.transfer?'换乘 · ':'')+l.from+' → '+l.to+'<small>'+Net.lines[l.mode].name+' · '+l.stops+' 站，含候车</small>':l.mode+' · '+dist(l.dist))+'</div><small>'+duration(l.sec)+'</small></div>').join('')
}
function render(){
 $('mast').hidden=!showTop||playing;$('guide').hidden=!playing
 document.body.classList.toggle('playing',playing)
 $('locate').innerHTML=playing?(follow?'◎ 跟随中':'◎ 恢复跟随'):locIcon
 $('locate').ariaLabel=playing?'恢复跟随':'回到起点';$('locate').title=$('locate').ariaLabel
 let h=''
 if(playing){
   h='<div class="stats"><div><b id="timeLeft"></b>　<span id="metersLeft"></span></div><small id="floorNow"></small></div><div id="progress"><div></div></div><div class="actions">'+(arrived?btn('done','完成','primary'):btn('stop','退出')+btn('speed',rate+'×')+btn('pause',paused?'▶ 继续':'Ⅱ 暂停','primary wide'))+'</div>'
 }else if(card){
   h='<div class="row head"><div><small>'+esc(card.area||'已吸附到步道')+' · '+origin(card)+'</small><h2>'+esc(card.name)+'</h2></div>'+btn('dismiss','×','small')+'</div><div class="actions">'+btn('asStart','设为起点')+btn('asEnd','导航到这里 ↗','primary wide')+'</div><div class="more">'+note(esc(card.category||'')+(card.node?'':' · 暂无入口'))+'<div class="cardInfo">'+[card.guide,card.address,card.hours,card.phone].filter(Boolean).map(v=>'<p>'+esc(v)+'</p>').join('')+'</div></div>'
 }else{
   if(finish)h+='<div class="row head"><h3 class="truncate">'+esc(finish.name)+'</h3>'+btn('reset','×','small')+'</div>'
   else h+='<div class="row head"><h3><span class="slash"></span>去哪里？</h3><small>'+esc(MAP_CONFIG.name)+' · 离线模拟</small></div>'
   h+='<div class="row chooser"><div>'+endpoint(start,'start')+endpoint(finish,'finish')+'</div>'+btn('swap','⇅','small')+'</div>'
   if(!finish)h+='<div class="actions">'+btn('search','搜索目的地　↗','primary')+'</div>'
   else{
    h+='<div class="modes more">'+['步行','步行 + 公共交通'].map((m,i)=>'<button id="mode'+i+'" aria-pressed="'+(i===mode)+'">'+m+'</button>').join('')+'</div>'+summary()
    if(trip?.parts)h+='<div class="actions">'+btn('begin','开始模拟导航　↗','primary')+'</div><div class="more">'+legs()+(trip.edges.some(e=>e.uncertain)?note('含推测通道，距离与时间均为模拟值。'):'')+'</div>'
   }
 }
 sheet.innerHTML=h;sheet.scrollTop=0
 if($('swap')){$('swap').ariaLabel='交换起终点';$('swap').disabled=!finish}
 measure();draw()
}
const locIcon=$('locate').innerHTML
function search(key){
 field=key;layersOpen(false);$('find').hidden=false;dock.hidden=true;$('locate').hidden=true
 term.placeholder=key==='start'?'搜索起点':'搜索目的地';term.value='';list();term.focus()
}
function closeSearch(){term.blur();$('find').hidden=true;dock.hidden=false;$('locate').hidden=false;measure()}
function list(){
 const q=term.value.toLowerCase().trim(),norm=p=>p.name.toLowerCase()
 results=q?all.filter(p=>(p.name+' '+p.area+' '+p.category).toLowerCase().includes(q)).sort((a,b)=>score(a)-score(b)):(MAP_CONFIG.favorites||[home.id]).map(id=>byId.get(id))
 function score(p){return norm(p)===q?0:norm(p).startsWith(q)?1:norm(p).includes(q)?2:3}
 limit=50;rows()
}
let limit=50
function rows(){
 $('matches').innerHTML=note(term.value?'找到 '+results.length+' 个地点':'常用地点')+results.slice(0,limit).map((p,i)=>'<button class="result" data-i="'+i+'"><div><b>'+esc(p.name)+'</b><small>'+esc(p.area)+' · '+esc(p.category)+(p.node?'':' · 暂无入口')+'</small></div><span class="tag">'+origin(p)+'</span></button>').join('')+(results.length>limit?btn('moreResults','显示更多'):'')
}
term.oninput=list;term.onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing&&results.length)$('matches').querySelector('.result').click()}
$('matches').onclick=e=>{let b=e.target.closest('button');if(!b)return;if(b.id==='moreResults'){limit+=50;rows();return}let p=results[+b.dataset.i];closeSearch();if(field==='browse')show(p);else choose(p,field)}
$('cancel').onclick=closeSearch
function keyboard(){let v=window.visualViewport;if(v){root.style.setProperty('--vh',v.height+'px');root.style.setProperty('--kb',Math.max(0,innerHeight-v.height-v.offsetTop)+'px')}}
window.visualViewport?.addEventListener('resize',keyboard);window.visualViewport?.addEventListener('scroll',keyboard);keyboard()
function reset(){finish=card=activePOI=trip=null;routes=[];dock.classList.remove('mini');render();F=anchor(start).floor||1;center(anchor(start),3.6);draw()}
function back(){
 if(!$('find').hidden)closeSearch()
 else if(!$('layerPanel').hidden)layersOpen(false)
 else if(playing)stop()
 else if(card){card=activePOI=null;render();fit()}
 else if(finish)reset()
 else return false
 return true
}
function notify(type){window.webkit?.messageHandlers?.eriduNav?.postMessage({type});window.dispatchEvent(new CustomEvent('eriduNav',{detail:{type}}))}
$('back').onclick=()=>{if(!back())host?notify('back'):reset()}
$('exitHost').onclick=()=>{if(host)notify('close');else{start=home;reset();toast('已回到默认起点')}} 
document.addEventListener('keydown',e=>{if(e.key==='Escape')back()})
const rates=[1,2,5,10,30,60]
sheet.onclick=e=>{
 let b=e.target.closest('button');if(!b)return
 switch(b.id){
 case 'search':search('browse');break
 case 'start':case 'finish':search(b.id);break
 case 'swap':[start,finish]=[finish,start];plan(false);break
 case 'dismiss':case 'reset':back();break
 case 'asStart':choose(card,'start');break
 case 'asEnd':choose(card,'finish');break
 case 'mode0':case 'mode1':mode=+b.id.at(-1);trip=routes[mode];render();fit();break
 case 'allRoute':fit();break
 case 'begin':begin();break
 case 'stop':stop();break
 case 'done':stop();reset();break
 case 'pause':pause(!paused);break
 case 'speed':rate=rates[(rates.indexOf(rate)+1)%rates.length];b.textContent=rate+'×';break
 }
}
let drag
const grip=$('grip')
grip.onpointerdown=e=>{e.preventDefault();grip.setPointerCapture(e.pointerId);drag=e.clientY}
grip.onpointermove=e=>{if(drag!=null)dock.style.transform='translate(-50%,'+Math.max(-15,Math.min(90,e.clientY-drag))+'px)'}
function collapse(v){dock.style.transform='';drag=null;if(playing)return;dock.classList.toggle('mini',v);measure();if(!card)fit();else{center(card);draw()}}
grip.onpointerup=e=>{let dy=e.clientY-drag;if(Math.abs(dy)<8){dock.style.transform='';drag=null;return}collapse(dy>0)}
grip.onpointercancel=()=>{drag=null;dock.style.transform=''}
grip.onclick=e=>{collapse(!dock.classList.contains('mini'))}
function release(){if(playing&&follow){follow=false;$('locate').textContent='◎ 恢复跟随'}}
cv.oncontextmenu=e=>e.preventDefault()
cv.addEventListener('pointerdown',e=>{
 clearTimeout(hold)
 if(playing||points.size!==1)return
 const x=e.clientX,y=e.clientY
 hold=setTimeout(()=>{
   if(points.size!==1||pointerTravel>=7)return
   pointerTravel=100
   let p=Net.snap(X+(x-W/2)/K,Y+(y-H/2)/K,F)
   if(p)show(p);else toast('附近没有同层步道，请靠近道路选点')
 },520)
})
cv.addEventListener('pointermove',()=>{if(pointerTravel>=7&&points.size){clearTimeout(hold);release()}})
for(let k of ['pointerup','pointercancel'])cv.addEventListener(k,()=>clearTimeout(hold))
cv.addEventListener('wheel',release)
$('locate').onclick=()=>{if(playing){follow=true;$('locate').textContent='◎ 跟随中';update()}else{if(card)back();F=anchor(start).floor||1;center(anchor(start),4);draw()}}
function begin(){
 if(!trip?.parts)return
 layersOpen(false);playing=follow=true;paused=arrived=false;time=0;rate=1;last=0;dock.classList.remove('mini')
 render();update();frame=requestAnimationFrame(tick)
}
function pause(on){
 paused=on;last=0;cancelAnimationFrame(frame);$('pause').textContent=on?'▶ 继续':'Ⅱ 暂停';if(!on)frame=requestAnimationFrame(tick)
}
function stop(){cancelAnimationFrame(frame);playing=arrived=paused=false;time=0;render();fit()}
function tick(now){
 if(!playing||paused||arrived)return
 if(last)time=Math.min(trip.time,time+Math.min(250,now-last)*rate/1000)
 last=now
 if(time>=trip.time){arrived=true;render()}
 update()
 if(!arrived)frame=requestAnimationFrame(tick)
}
document.addEventListener('visibilitychange',()=>{if(document.hidden&&playing&&!paused&&!arrived)pause(true)})
function update(){
 let p=Net.at(trip,time),r=trip.steps,idx=r.length-1;while(idx>0&&r[idx].time>time+.001)idx--;let cur=r[idx],next=r[idx+1]
 let waiting=time<p.time+p.wait&&!arrived,showCurrent=waiting||p.e.line||p.e.type==='stairs'||time-cur.time<Math.min(2,8/rate)||!next
 let step=showCurrent?cur:next
 if(p.e.line&&!waiting&&!arrived){
   const endOfRide=r.slice(idx+1).find(s=>s.icon!=='▣'||!s.label.startsWith(p.e.line))
   const action=endOfRide?.label.startsWith('换乘')?'换乘':'下车'
   const stop=Net.station.get(p.e.shape.at(-1).join())||'下一站'
   step={icon:'▣',label:p.e.line+' · '+stop,meters:p.m}
   $('cueSub').textContent=dist(Math.max(0,(endOfRide?.meters??trip.meters)-p.m))+' 后'+action
 }
 $('turn').textContent=step.icon;$('cue').textContent=step.label
 if(!p.e.line||waiting||arrived)$('cueSub').textContent=arrived?finish.name:waiting?'候车与停靠 · '+duration(p.time+p.wait-time):p.e.line?'下一站 · '+(Net.station.get(p.e.shape.at(-1).join())||'下车'):(showCurrent?'当前路段':dist(Math.max(0,step.meters-p.m))+' 后')+' · '+finish.name
 $('timeLeft').textContent=arrived?'已到达':duration(trip.time-time);$('metersLeft').textContent=dist(Math.max(0,trip.meters-p.m))
 const level=Net.nodes.get(arrived?p.e.b:p.e.a)?.floor??(p.e.a===start.node?start.floor:finish.floor)
 F=level===2?2:1
 if(follow)center(p,p.e.line?1.4:5)
 $('floorNow').textContent=p.e.line||(p.e.deck?'人行天桥':F+'F · 模拟')
 $('progress').firstChild.style.width=100*time/trip.time+'%';draw()
}
window.paintTrip=()=>{
 const style=getComputedStyle(root),color=k=>style.getPropertyValue('--nav-'+k).trim()
 function pt(x,y){return [(x-X)*K+W/2,(y-Y)*K+H/2]}
 ctx.save();ctx.lineCap=ctx.lineJoin='round'
 function pin(q,label,c){
   let [x,y]=pt(q.x,q.y);ctx.beginPath();ctx.arc(x,y,12,0,7);ctx.fillStyle=c;ctx.fill();ctx.lineWidth=2.5;ctx.strokeStyle=color('halo');ctx.stroke()
   ctx.fillStyle=color('halo');ctx.font='bold 12px'+css;ctx.textAlign='center';ctx.textBaseline='middle';ctx.fillText(label,x,y)
 }
 let cur=playing?Net.at(trip,time):null
 if(trip?.parts&&!card){
   for(let halo of [true,false]){
     for(let part of trip.parts){
       let {a,b,e}=part,done=playing&&time>=part.time+part.wait+part.duration
       ctx.strokeStyle=halo?color('halo'):done?'#92969f':color(e.line?'rail':e.type==='stairs'||e.deck?'stair':'walk')
       ctx.lineWidth=halo?10:6;ctx.beginPath();ctx.moveTo(...pt(...a));ctx.lineTo(...pt(...b));ctx.stroke()
     }
   }
   for(let e of trip.edges)if(e.line){for(let a of [e.shape[0],e.shape.at(-1)]){ctx.beginPath();ctx.arc(...pt(...a),4,0,7);ctx.fillStyle=color('halo');ctx.fill();ctx.lineWidth=2;ctx.strokeStyle=color('rail');ctx.stroke()}}
   pin(anchor(finish),'终',color('end'))
 }
 if(!card&&!playing)pin(anchor(start),'起',color('walk'))
 if(card)pin(anchor(card),'•',color('end'))
 if(cur&&!arrived){
   ctx.beginPath();ctx.moveTo(...pt(...cur.a));ctx.lineTo(...pt(cur.x,cur.y));ctx.strokeStyle='#92969f';ctx.lineWidth=6;ctx.stroke()
   ctx.translate(...pt(cur.x,cur.y));ctx.rotate(cur.heading);ctx.beginPath();ctx.moveTo(17,0);ctx.lineTo(-12,-12);ctx.lineTo(-6,0);ctx.lineTo(-12,12);ctx.closePath();ctx.lineWidth=4;ctx.strokeStyle=color('halo');ctx.stroke();ctx.fillStyle=color(cur.e.line?'rail':'walk');ctx.fill()
 }
 ctx.restore()
}
window.KnockNav=Object.freeze({
 configure(o={}){
   if(['dark','light'].includes(o.theme))setTheme(o.theme)
   if(typeof o.topBar==='boolean')showTop=o.topBar
   if(typeof o.host==='boolean')host=o.host
   $('mast').hidden=!showTop||playing
   for(const [k,v] of Object.entries(o.colors||{}))if(/^[a-z-]+$/.test(k)&&CSS.supports('color',v))root.style.setProperty('--nav-'+k,v)
   draw()
 },back,close:()=>notify('close')
})
window.addEventListener('pageshow',()=>{if(playing&&!paused&&!arrived)pause(true)})
window.addEventListener('resize',()=>{if(!playing&&!card&&trip?.parts)requestAnimationFrame(fit)})
reset();window.KnockNav.configure(window.KnockNavSettings||{});notify('ready')
})()
