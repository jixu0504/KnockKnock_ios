// Coordinates are local simulated metres. Temporary cuts never mutate ROADNET.
const Net=(()=>{
 const nodes=new Map(ROADNET.nodes.map(n=>[n.id,n])),doors=new Map(ROADNET.entrances.map(a=>[a.placeId,a.node]))
 const unit=ROADNET.distanceModel?.simulatedMetersPerUnit??1
 const xy=n=>[n.x,n.y],len=(a,b)=>unit*Math.hypot(a[0]-b[0],a[1]-b[1])
 const params={walk:1.25,stairs:.9,metro:12,bus:8,airbus:42,ferry:7,stop:25,wait:60,transfer:90,snap:12}
 const station=new Map()
 for(let m of D.metro)for(let s of m.stations)station.set([s.x,s.y].join(),s.name+'站')
 const lines=Object.fromEntries(D.metro.map(m=>[m.id,{...(ROADNET.lines?.[m.id]||{}),...m}]))
 const place=p=>({...p,node:doors.get(p.id)})
 const graph=new Map(),walk=[]
 function add(g,a,b,e,pts){
   if(!g.has(a))g.set(a,[])
   let shape=pts.filter((p,i)=>!i||len(p,pts[i-1])>1e-6)
   let dist=shape.reduce((s,p,i)=>s+(i?len(p,shape[i-1]):0),0)
   if(!dist&&String(e.type).startsWith('station'))dist=.5
   if(!dist)return
   g.get(a).push({a,b,id:e.id,deck:e.deck,shape,dist,line:e.line,type:e.type,uncertain:e.uncertain,
    sec:dist/(params[e.line?(lines[e.line]?.mode||'metro'):e.type]||params.walk)+(e.line?params.stop:0)})
 }
 function link(g,a,b,e,pts){
   if(['both','forward'].includes(e.direction))add(g,a,b,e,pts)
   if(['both','reverse','backward'].includes(e.direction))add(g,b,a,e,[...pts].reverse())
 }
 for(let e of ROADNET.edges){
   link(graph,e.from,e.to,e,e.geometry)
   if(e.type==='walk')walk.push(e)
 }
 let serial=0
 function snap(x,y,f=1){
   let best=params.snap,hit
   for(let e of walk){
     if(e.deck||(e.floor||1)!==f)continue
     const pts=e.geometry
     for(let i=1;i<pts.length;i++){
       let [a,b]=pts[i-1],dx=pts[i][0]-a,dy=pts[i][1]-b
       let t=Math.max(0,Math.min(1,((x-a)*dx+(y-b)*dy)/(dx*dx+dy*dy||1)))
       let q=[a+dx*t,b+dy*t],d=len([x,y],q)
       if(d>=best)continue
       best=d
       let node=len(q,pts[0])<.01?e.from:len(q,pts.at(-1))<.01?e.to:null
       hit={name:'地图选点 · '+f+'F',x:q[0],y:q[1],floor:f,node,cut:node?null:{e,q,i,t}}
     }
   }
   if(hit&&!hit.node)hit.node='pin'+(++serial)
   return hit
 }
 function solve(A,Z,rail){
   if(!A?.node||!Z?.node)return {error:'不可达 · 地点暂无通行入口'}
   if(A.node===Z.node||A.cut&&Z.cut&&A.cut.e===Z.cut.e&&len(A.cut.q,Z.cut.q)<.01)return {error:'起终点位于同一入口'}
   let extra=new Map(),split=new Map()
   for(let p of [A,Z])if(p.cut){
     let {e}=p.cut
     if(!split.has(e))split.set(e,[])
     split.get(e).push({...p.cut,node:p.node})
   }
   for(let [e,list] of split){
     let a=e.from,last=e.geometry[0],start=1
     for(let c of list.sort((u,v)=>u.i-v.i||u.t-v.t)){
       link(extra,a,c.node,e,[last,...e.geometry.slice(start,c.i),c.q])
       a=c.node;last=c.q;start=c.i
     }
     link(extra,a,e.to,e,[last,...e.geometry.slice(start)])
   }
   const heap=[],dist=new Map(),prev=new Map()
   function push(v){
     let i=heap.length
     while(i&&heap[(i-1)>>1].d>v.d){heap[i]=heap[(i-1)>>1];i=(i-1)>>1}
     heap[i]=v
   }
   function pop(){
     let v=heap[0],tail=heap.pop()
     if(heap.length){let i=0
       while(i*2+1<heap.length){let j=i*2+1;if(heap[j+1]?.d<heap[j].d)j++
         if(heap[j].d>=tail.d)break
         heap[i]=heap[j];i=j}
       heap[i]=tail
     }return v
   }
   const first=A.node+'|'
   push({n:A.node,key:first,d:0,line:''});dist.set(first,0)
   let end
   while(heap.length){
     let {n,key,d,line}=pop()
     if(d!==dist.get(key))continue
     if(n===Z.node&&(!rail||line)){end=key;break}
     if(n===Z.node)continue
     for(let e of (graph.get(n)||[]).concat(extra.get(n)||[])){
       if(e.b===A.node||e.line&&!rail||e.type==='entrance'&&n!==A.node&&e.b!==Z.node)continue
       if(prev.get(key)?.edge.a===e.b)continue
       // Changes of mode expand the state space. Never return to a visited physical node.
       if(rail&&line&&(e.line||line!=='foot'||dist.has(e.b+'|'))){
         let cursor=key,loop=false
         while(cursor!==first){const via=prev.get(cursor);if(via.edge.a===e.b){loop=true;break}cursor=via.key}
         if(loop)continue
       }
       let next=e.line||(line?'foot':''),k=e.b+'|'+next
       let delay=e.line&&e.line!==line?(line&&line!=='foot'?params.transfer:params.wait):0
       let cost=d+e.sec+delay
       if(cost>=(dist.get(k)??Infinity))continue
       dist.set(k,cost);prev.set(k,{key,edge:e,delay});push({key:k,n:e.b,d:cost,line:next})
     }
   }
   if(!end)return {error:rail?'不可达 · 没有可用的地铁组合':'不可达 · 步行路网未连通'}
   let edges=[]
   while(end!==first){let p=prev.get(end);edges.push({...p.edge,delay:p.delay});end=p.key}
   edges.reverse()
   // Reject detours whose only purpose is to include a train ride.
   if(rail&&new Set([A.node,...edges.map(e=>e.b)]).size<=edges.length)return {error:'没有合适的地铁组合，请选择步行'}
   return timeline(edges)
 }
 function timeline(edges){
   let parts=[],steps=[],legs=[],time=0,meters=0,angle,prior
   for(let e of edges){
     const rail=e.line,stair=e.type==='stairs',gate=e.type.startsWith('station')
     const mode=rail||(e.deck?'人行天桥':stair?'楼梯':'步行')
     let leg=legs.at(-1),name=p=>station.get(p.join())||'车站'
     if(leg?.mode!==mode){
       leg={mode,sec:0,dist:0,start:time,from:name(e.shape[0]),transfer:!!(rail&&prior?.line)}
       legs.push(leg)
     }
     leg.dist+=e.dist;leg.sec+=e.sec+e.delay;leg.to=name(e.shape.at(-1))
     function cue(icon,label){steps.push({icon,label,time,meters})}
     if(rail){
       const m=lines[rail],ss=m.stations,pp=m.points||ss,idx=p=>pp.findIndex(s=>s[0]===p[0]&&s[1]===p[1])
       const dest=idx(e.shape[0])<=idx(e.shape.at(-1))?ss.at(-1):ss[0]
       if(e.delay)cue('⇄',(prior?.line?'换乘 ':'乘坐 ')+(m.name||rail)+' · '+dest.name+'方向')
       else cue('▣',(m.name||rail)+' · 前往 '+(dest?.name||leg.to))
       leg.stops=(leg.stops||0)+1
     }else if(e.deck)cue('⇅',nodes.get(e.b)?.type==='bridge'?'走上人行天桥':'沿天桥下行')
     else if(stair)cue('⇅',(nodes.get(e.b).floor>nodes.get(e.a).floor?'上楼至 ':'下楼至 ')+nodes.get(e.b).floor+'F')
     else if(prior?.line)cue('↗',name(e.shape[0])+'下车')
     else if(gate&&!prior?.type.startsWith('station'))cue('▣','通过车站出入口')
     else if(!prior||prior.type==='stairs')cue('↑','沿步道前行')
     const wait=e.delay+(rail?params.stop:0)
     for(let i=1;i<e.shape.length;i++){
       let a=e.shape[i-1],b=e.shape[i],d=len(a,b),heading=Math.atan2(b[1]-a[1],b[0]-a[0])
       let delta=Math.atan2(Math.sin(heading-angle),Math.cos(heading-angle))
       if(!e.deck&&!rail&&!stair&&!gate&&!prior?.line&&prior?.type!=='stairs'&&Math.abs(delta)>.69&&meters-(steps.at(-1)?.meters||0)>3)
         cue(delta>0?'↱':'↰',Math.abs(delta)>2.6?'掉头':delta>0?'向右转':'向左转')
       let duration=d/(params[e.line?(lines[e.line]?.mode||'metro'):e.type]||params.walk)
       parts.push({a,b,heading,time,meters,d,duration,wait:i===1?wait:0,e})
       meters+=d;time+=duration+(i===1?wait:0);angle=heading
     }
     prior=e
   }
   steps.push({icon:'⚑',label:'到达目的地',time,meters})
   return {parts,steps,legs,time,meters,edges}
 }
 function at(r,t){
   let l=0,h=r.parts.length
   while(l+1<h){let m=(l+h)>>1;if(r.parts[m].time<=t)l=m;else h=m}
   let p=r.parts[l],f=Math.max(0,Math.min(1,(t-p.time-p.wait)/p.duration))
   return {...p,x:p.a[0]+(p.b[0]-p.a[0])*f,y:p.a[1]+(p.b[1]-p.a[1])*f,m:p.meters+p.d*f}
 }
 return {nodes,place,snap,solve,at,params,lines,station}
})()
