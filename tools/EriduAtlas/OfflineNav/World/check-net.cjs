const fs=require('fs'),D=require('../Eridu-world.json'),ROADNET=require('../Eridu-world-roadnet.json')
const Net=eval(fs.readFileSync('engine.js','utf8')+'\nNet')
const by=id=>Net.place(D.pois.find(p=>p.id===id)),home=by('poi-007')
const temple=D.pois.find(p=>p.name==='随便观')
const checks=[
 ['六分街短途步行',home,by('poi-001'),false],
 ['六分街至光映广场',home,by('poi-010'),false],
 ['T1/T2换乘至随便观',home,Net.place(temple),true],
 ['飞行巴士A1/A2',by('A1-布亚斯特城区'),by('A2-维尔乌姆城区'),true],
 ['港口至维尔乌姆水路',by('dock-厄匹斯港'),by('dock-维尔乌姆城区'),true],
 ['维尔乌姆至宁息屿',by('dock-维尔乌姆城区'),by('A3-宁息屿'),true]
]
for(const [label,a,b,transit] of checks){const r=Net.solve(a,b,transit);if(r.error)throw Error(label+': '+r.error);console.log(label,Math.round(r.meters)+' m · '+Math.round(r.time/60)+' min · '+r.legs.map(x=>x.mode).join(' → '))}
const disconnected=Net.solve(home,by('poi-030'),false);if(!disconnected.error)throw Error('Disconnected destination was not reported unreachable');console.log('断开目的地',disconnected.error)
const report=JSON.parse(fs.readFileSync('World/access-report.json'));console.log('unattached',report.noEntrance.length,'isolated from Random Play component',report.outsideHomeComponent.length)
