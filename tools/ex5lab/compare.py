"""Run the lab only on the disposable Android emulator. APK must already be built."""
from pathlib import Path
import csv, re, statistics, subprocess, time

root = Path(__file__).resolve().parent
def adb(*args):
    return subprocess.check_output(['adb','-s','emulator-5574',*args], timeout=40, encoding='utf8').strip()

def run():
    assert adb('shell','getprop','ro.kernel.qemu') == '1'
    assert adb('shell','getprop','ro.build.version.sdk') == '30'
    assert adb('shell','getprop','sys.boot_completed') == '1'
    assert '2560x1600' in adb('shell','wm','size').splitlines()[-1]
    assert '160' == adb('shell','wm','density').split()[-1]
    print(adb('install','-r',str(root/'build/outputs/apk/debug/ex5lab-debug.apk')),flush=True)
    results = []
    cadence()
    for fps,bands in [(24,True),(24,False),(60,False)]:
        adb('shell','am','start','-S','-W','-n','com.neostream.ex5lab/.Bench',
            '--ei','fps',str(fps),'--ez','bands',str(bands).lower())
        pid = adb('shell','pidof','com.neostream.ex5lab')
        if not pid.isdigit(): raise RuntimeError('lab process missing')
        for _ in range(45):
            time.sleep(1)
            log = adb('logcat','-d','--pid='+pid,'-s','Ex5Lab','AndroidRuntime')
            if 'FATAL EXCEPTION' in log: raise RuntimeError(log[-1800:])
            if 'DONE' in log: break
        rows = [dict(re.findall(r'(\w+)=([\w.]+)',line)) for line in log.splitlines() if 'baseline=' in line]
        assert 'DONE' in log and 'PIXELS_OK' in log and len(rows)==6, log[-1200:]
        assert all(r['enhanced']=='true' and r['output']=='1920x1080' and r['n']=='72' for r in rows)
        for flag in ['true','false']:
            group = [r for r in rows if r['baseline']==flag]
            assert len(group)==3
            print(fps,bands,flag,{k:round(statistics.mean(float(r[k]) for r in group),3)
                for k in ['uploadMs','presentMs','cpuMs','p95Ms']},sum(int(r['over']) for r in group),flush=True)
        results.extend(rows)
    with (root/'comparison-140.csv').open('w',newline='') as f:
        writer=csv.DictWriter(f,fieldnames=results[0].keys())
        writer.writeheader()
        writer.writerows(results)
def cadence():
    adb('shell','am','start','-S','-W','-n','com.neostream.ex5lab/.Bench','--ez','vsync','true')
    pid=adb('shell','pidof','com.neostream.ex5lab')
    for _ in range(20):
        time.sleep(1)
        for line in adb('logcat','-d','--pid='+pid,'-s','Ex5Lab').splitlines():
            if 'CADENCE' in line:
                print(line,flush=True)
                (root/'cadence.txt').write_text(line+'\n')
                return
    raise RuntimeError('no display callbacks')

if __name__=='__main__':
    run()
