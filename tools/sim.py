"""Drives the simulator by what is on screen, for example: tools/sim.py tap:About wait:1 show: shot:/tmp/a.png"""
import subprocess,sys,time,re,os
import xml.etree.ElementTree as T
ADB=[os.path.expanduser('~/Android/Sdk/platform-tools/adb'),'-s','emulator-5554']
def sh(*a,t=30): return subprocess.run(ADB+['shell',*a],capture_output=True,text=True,timeout=t).stdout
def nodes():
    sh('uiautomator','dump','/sdcard/u.xml'); x=sh('cat','/sdcard/u.xml')
    try: r=T.fromstring(x[x.index('<?xml'):])
    except Exception: return []
    o=[]
    for n in r.iter('node'):
        b=list(map(int,re.findall(r'\d+',n.get('bounds'))))
        o.append((n.get('text') or n.get('content-desc') or '',n.get('class').split('.')[-1],(b[0]+b[2])//2,(b[1]+b[3])//2,b))
    return o
def show(): print(' | '.join(f'{t}' if c!='EditText' else f'[field:{t}]' for t,c,*_ in nodes() if t or c=='EditText'))
def tap(label,nth=0,wait=8):
    end=time.time()+wait
    while time.time()<end:
        m=[n for n in nodes() if n[0]==label] or [n for n in nodes() if label.lower() in n[0].lower()]
        if len(m)>nth: sh('input','tap',str(m[nth][2]),str(m[nth][3])); time.sleep(.8); return True
        time.sleep(.4)
    print('!! no',label); return False
def field(i,text):
    f=[n for n in nodes() if n[1]=='EditText'][i]; sh('input','tap',str(f[2]),str(f[3])); time.sleep(.3)
    sh('input','keycombination','113','29'); sh('input','text',text); time.sleep(.2)
def shot(name): open(name,'wb').write(subprocess.run(ADB+['exec-out','screencap','-p'],capture_output=True,timeout=30).stdout)
for step in sys.argv[1:]:
    k,_,v=step.partition(':')
    if k=='tap': tap(*( [v.split('#')[0],int(v.split('#')[1])] if '#' in v else [v]))
    elif k=='field': i,_,t=v.partition('='); field(int(i),t)
    elif k=='wait': time.sleep(float(v))
    elif k=='shot': shot(v)
    elif k=='show': show()
    elif k=='key': sh('input','keyevent',v)
