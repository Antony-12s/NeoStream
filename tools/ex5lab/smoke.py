"""Only for the isolated read-only EX5 AVD at 2560x1600 / 160 dpi."""
from compare import adb, root
import time

def smoke():
    if adb('shell','getprop','ro.kernel.qemu') != '1' or adb('emu','avd','name').splitlines()[0]!='waze_ex5_lab':
        raise RuntimeError('wrong emulator')
    assert '2560x1600' in adb('shell','wm','size').splitlines()[-1]
    assert '160' == adb('shell','wm','density').split()[-1]
    package='com.neostream.app.test'
    apk=root.parents[1]/'app/build/outputs/apk/debug/LumaPlay-v1.4.0-debug.apk'
    assert 'Success' in adb('install','-r',str(apk))
    assert 'versionName=1.4.0' in adb('shell','dumpsys','package',package)
    rows=[]
    for service,x,y in [('Netflix',640,510),('Disney+',1880,510),('HBO Max',640,1110),('Prime Video',1860,1110)]:
        launch=adb('shell','am','start','-S','-W','-n',package+'/com.neostream.app.ui.MainActivity')
        assert 'Status: ok' in launch
        time.sleep(1.5)
        assert 'MainActivity' in adb('shell','dumpsys','window','windows')
        pid=adb('shell','pidof',package)
        adb('shell','input','tap',str(x),str(y))
        state='unresolved'
        for _ in range(70):
            time.sleep(1)
            log=adb('logcat','-d','--pid='+pid,'-s','NeoStreamRuntime','AndroidRuntime','NeoStreamPacing')
            if 'FATAL EXCEPTION' in log: raise RuntimeError('crash '+service)
            if 'Failed to start Micro-Runtime' in log:
                state='Xvfb ABI mismatch' if 'EM_AARCH64' in log and 'EM_X86_64' in log else 'startup failed'
                break
            if 'memfd framebuffer mapped' in log:
                state='framebuffer ready, playback not verified'
                break
        rows.append(service+': '+state)
        print(rows[-1],flush=True)
    (root/'smoke-140.txt').write_text('\n'.join(rows)+'\n')
    if any('ready' not in r for r in rows): raise SystemExit(2)
if __name__=='__main__':
    smoke()
