"""Measure Android app UID CPU (100% = one busy CPU) and busiest thread via adb."""
import argparse,subprocess,time,re,json,collections
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial',required=True)
parser.add_argument('--port',default='5037')
parser.add_argument('--package',default='com.neostream.app.test')
parser.add_argument('--seconds',default=60,type=int)
args=parser.parse_args()
if not re.fullmatch(r'[a-zA-Z0-9_.]+',args.package):parser.error('invalid package')
def shell(cmd):
    return subprocess.check_output(['adb','-P',args.port,'-s',args.serial,'shell',cmd],timeout=15,text=True)
pid=shell('pidof '+args.package).strip().split()[0]
uid=re.search(r'Uid:\s+(\d+)',shell('cat /proc/'+pid+'/status'))[1]
def snapshot():
    data=shell("cat /proc/uptime; ps -AT -o UID,PID,TID,PSR,TIME+,NAME | grep -E '^ *"+uid+" '").splitlines()
    rows={}
    for line in data[1:]:
        u,p,t,c,s,n=line.split(None,5)
        rows[(p,t,n)]=(c,sum(float(v)*60**i for i,v in enumerate(reversed(s.split(':')))))
    if not rows: raise RuntimeError('No app threads')
    return float(data[0].split()[0]),rows
start,prev=snapshot()
now=start
busy=collections.Counter()
cores=collections.defaultdict(set)
peak=0
while now-start<args.seconds:
    time.sleep(1)
    last=now
    now,rows=snapshot()
    for k,(core,t) in rows.items():
        if k not in prev:continue
        dt=t-prev[k][1]
        if dt<=0:continue
        busy[k]+=dt
        cores[k].add(core)
        peak=max(peak,dt/(now-last))
    prev=rows
elapsed=now-start
if pid not in shell('pidof '+args.package).split():raise RuntimeError('App restarted, discard sample')
print(json.dumps(dict(package=args.package,seconds=round(elapsed,2),
    totalCpuPct=round(100*sum(busy.values())/elapsed,2),
    peakThreadPct=round(100*peak,2),
    threads=[dict(pid=k[0],tid=k[1],process=k[2],avgCpuPct=round(100*v/elapsed,2),
        lastCpusObserved=sorted(cores[k])) for k,v in busy.most_common(10)]),indent=2))

