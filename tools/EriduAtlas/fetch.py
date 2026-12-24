import json,subprocess,concurrent.futures
from PIL import Image
M=json.load(open('map'))['maps']
def get(x):
 for u in [x['base']['image'],x['pic']['src']]:
  f=x['id']+'.webp'
  subprocess.run(['curl','-fsL','--max-time','15','https://senseos.gg'+u,'-o',f])
  try:return Image.open(f).size
  except:pass
with concurrent.futures.ThreadPoolExecutor(12) as p:print(list(p.map(get,M)))
