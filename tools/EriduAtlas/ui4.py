p=open('v3/viewer').read()
def rep(a,b):
 global p
 p=p.replace(a,b)
rep('街区地图　03','街区地图')
rep('</style>',"""
aside{width:288px;border-radius:18px;padding:12px;background:#fffffff5;backdrop-filter:blur(12px)}
h1{margin:0 3px 10px;font-size:17px;letter-spacing:.4px}h1 i{font-size:15px;transform:rotate(-40deg);background:transparent;color:#247be4;padding:0 3px}
small{font-size:12px;color:#718095}
select{background:#eef3f8;border-radius:12px;padding:11px;color:#213349;outline-color:#2e79dc}
section{margin:8px 0 0;gap:0}section button{background:none;color:#246bc1;padding:5px 3px;font-size:13px}
details{margin-top:7px;padding:9px 4px 0;border-top:1px solid #e7edf2;color:#405772;font-size:13px}
summary{color:#60758b}
nav{right:16px;bottom:46px;border-radius:13px;padding:2px}
nav button{font-size:22px;color:#314764}
nav button+button{border-top:1px solid #e8eef3}
footer{box-shadow:none;padding:4px 8px;background:#ffffffcf;color:#596c7b}
@media(max-width:680px){aside{width:min(235px,65vw);padding:8px}h1{display:none}section button{font-size:12px;padding:3px 1px}details{padding-top:5px}details[open]{max-height:48vh;overflow:auto}nav{right:9px}}
</style>""")
rep("const paths=", """const feathered=imgs.map(([i,f,a])=>{
 let tile=document.createElement('canvas')
 function init(){
 const size=Math.min(1,1600/a.naturalWidth);let w=tile.width=Math.round(a.naturalWidth*size),h=tile.height=Math.round(a.naturalHeight*size)
 let c=tile.getContext('2d');c.drawImage(a,0,0,w,h);c.globalCompositeOperation='destination-in'
 for(let axis of [0,1]){let grad=c.createLinearGradient(0,0,axis?0:w,axis?h:0)
 for(let [p,v] of [[0,0],[.035,.34],[.085,.9],[.12,1],[.88,1],[.915,.9],[.965,.34],[1,0]])grad.addColorStop(p,'rgba(0,0,0,'+v+')')
 c.fillStyle=grad;c.fillRect(0,0,w,h)}
 }
 if(a.complete&&a.naturalWidth)init();else a.addEventListener('load',init)
 return [i,f,tile]})
const paths=""")
rep("if(alpha)for(let [i,f,img] of imgs)","if(alpha)for(let [i,f,img] of (alpha===1?imgs:feathered))")
rep("&&img.naturalWidth)","&&(img.naturalWidth||img.width))")
rep("if(i<0){X=1200;Y=800;K=B}","if(i<0){X=1200;Y=800;K=B;if(W<660)K=Math.max(B,W/2200)}")
rep("top=W<=750?160:0","top=W<=750?100:0")
rep("if(z>1.4&&x<r&&x+w*s>l&&y<b&&y+h*s>t)","if(z>1.4&&x<r&&x+w*s>l&&y<b&&y+h*s>t&&(selected===i||Math.abs(X-x-w*s/2)<w*s*.62&&Math.abs(Y-y-h*s/2)<h*s*.62))")
rep("let area=k==='area',small=k==='stairs',size=area?(W<620?14:Math.min(27,19+z)):small?12:14","let area=k==='area',small=k==='stairs',size=area?(W<620?14:Math.min(23,17+z)):small?11:13")
rep('let width=ctx.measureText(name).width+10,h=size+7','let width=ctx.measureText(name).width+(area?14:23),h=area?size+8:small?25:49')
a=p.index(' if(!area&&!small)');b=p.index("\n }\n if($('texts')",a)
p=p[:a]+""" let col='#566879'
 if(!area&&!small){
 let park=k==='park',food=/COFF|拉面|随便/.test(name),shop=/店|报刊/.test(name)
 col=park?'#347cce':food?'#cc6925':shop?'#2e7eb0':'#7859b5'
 let color=park?'#3986dc':food?'#f18c39':shop?'#49a0c8':'#9073d4'
 ctx.save();ctx.translate(u,v)
 ctx.beginPath();ctx.arc(0,0,9,0,Math.PI*2);ctx.fillStyle=color;ctx.fill();ctx.strokeStyle='white';ctx.lineWidth=1.7;ctx.stroke()
 ctx.lineWidth=1.4;ctx.lineCap='round';ctx.lineJoin='round';ctx.fillStyle='white'
 if(park){ctx.font='bold 12px Arial';ctx.fillText('P',0,1)}
 else if(food){ctx.stroke(new Path2D('M-4 -4V0H-1V-4 M-2.5 -4V4 M3 4V-4Q0 -1 3 1'))}
 else if(shop){ctx.stroke(new Path2D('M-4 -2H4L4.5 4H-4.5Z M-2 -2V-3A2 2 0 0 1 2 -3V-2'))}
 else ctx.fill(new Path2D('M-2.5 -4L4 0L-2.5 4Z'))
 ctx.restore()
 if(park)return
 v+=19
 }
 ctx.lineWidth=area?4:3.6;ctx.lineJoin='round';ctx.strokeStyle='#fffffff5';ctx.strokeText(name,u,v);ctx.fillStyle=area?'#334d65':col;ctx.fillText(name,u,v)
""" +p[b:]
rep("if(level>=m&&(!f||F==f)&&(k!='area'||z<2.55))","if(level>=m&&(!f||F==f)&&(k!='area'||z<2.55)&&(k!='stairs'||K>2.9)&&(k!='poi'||K>1.25||n=='Random Play'))")
rep("if($('texts').checked&&alpha<.8)","if($('texts').checked&&alpha<.65)")
rep('原图透明度','原图叠加')
rep('蓝色为小卡格车','叠加到 100% 可查看完整原图，其他比例会柔化边缘。蓝色为小卡格车')
rep("if(!W)return","if(!W)return")
rep("const z=K/B","const z=K/B")
rep("ctx.save();ctx.scale(K,K);","ctx.save();ctx.scale(K,K);")
rep("const alpha=+", "const alpha=+")
rep("if(n>level||","if(n>level||")
rep("let X=1200","let X=1200")
rep("if(i<0){X=1200;Y=800;K=B;if(W<660)K=Math.max(B,W/2200)}","if(i<0){X=1200;Y=800;K=B}")
open('viewer','w').write(p)
