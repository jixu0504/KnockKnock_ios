from pathlib import Path
import re
p=Path('v5-final/viewer').read_text()
p=re.sub(r'<style>.*?</style>','<style>\n'+Path('knock-map.css').read_text()+'\n</style>',p,flags=re.S)
p=p.replace('<h1><i>➤</i> 新艾利都 <small>街区地图　05</small></h1>','<h1><i>↗</i> 敲敲地图 <small>新艾利都</small></h1><div class="brand-meta"><span>KNOCKKNOCK / CITY GUIDE</span><span>///</span></div>')
p=p.replace('<span>⌕</span>','<span aria-hidden="true"><svg width="16" height="16" viewBox="0 0 20 20" fill="none"><circle cx="8.5" cy="8.5" r="5.5" stroke="currentColor" stroke-width="1.6"/><path d="m13 13 4 4" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg></span>')
# SVG icons change only interface chrome, leaving canvas drawing untouched.
p=p.replace("$('theme').textContent=dark?'☀':'☾'", """$('theme').innerHTML=dark?'<svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="4"/><path d="M12 2v3m0 14v3M2 12h3m14 0h3M5 5l2 2m10 10 2 2M5 19l2-2M17 7l2-2"/></svg>':'<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><path d="M20 14.2A8.5 8.5 0 0 1 9.8 4 8.5 8.5 0 1 0 20 14.2Z"/></svg>'""")
p=p.replace('<button id="home">全城</button>','<button id="home" aria-label="查看全城">全城</button>')
Path('viewer').write_text(p)
p=p.replace('<div id="dbadges">','<div class="detailBody"><div id="dbadges">').replace('<button id="focusPOI">','</div><button id="focusPOI">').replace("$('detail').hidden=false","$('detail').hidden=false;document.querySelector('.detailBody').scrollTop=0")
Path('viewer').write_text(p)
p=p.replace(' draw()\n try{window.webkit',' if(W<=680){X=p.x;Y=p.y+(H-$(\'detail\').getBoundingClientRect().top)/(2*K)}\n draw()\n try{window.webkit').replace('K=Math.max(K,B*7);draw()',"""K=Math.max(K,B*7);if(W<=680)Y=p.y+(H-$('detail').getBoundingClientRect().top)/(2*K);draw()""")
Path('viewer').write_text(p)
