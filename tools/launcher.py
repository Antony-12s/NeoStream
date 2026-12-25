"""Generate Android launcher resources from original vector paths. Requires resvg-py."""
import sys
from pathlib import Path
sys.path.insert(0,'build/icon-tools')
import resvg_py
res=Path('app/src/main/res')
art=Path('branding')
art.mkdir(exist_ok=True)
aqua='M 31 35 C 31 26 44 26 44 35 L 44 64 L 57 56.5 L 70 64 L 42 80 C 36 83.5 31 80 31 74 Z'
fold='M 31 74 C 31 80 36 83.5 42 80 L 70 64 L 57 56.5 L 38 67.5 Q 31 71 31 74 Z'
gold='M 49 26.5 Q 49 24 51.4 25.4 L 80 42 Q 91 48.5 80 55 L 74 58.5 L 61 51 L 65.5 48.5 L 49 39 Z'
def svg(size,kind):
    mask='M0 0H108V108H0Z'
    if kind=='legacy':mask='M24 0H84Q108 0 108 24V84Q108 108 84 108H24Q0 108 0 84V24Q0 0 24 0Z'
    if kind=='round':mask='M54 0A54 54 0 1 0 54 108A54 54 0 1 0 54 0Z'
    bg='' if kind=='fg' else f'<path d="{mask}" fill="url(#bg)"/>'
    transform='' if kind=='fg' else 'translate(54 54) scale(1.19) translate(-54 -54)'
    return f"""<svg width="{size}" height="{size}" viewBox="0 0 108 108" xmlns="http://www.w3.org/2000/svg">
<defs>
<linearGradient id="bg" x1="15%" y1="0%" x2="80%" y2="100%"><stop stop-color="#162B45"/><stop offset="1" stop-color="#050B1A"/></linearGradient>
<linearGradient id="a" x2="0%" y2="100%"><stop stop-color="#98FFF1"/><stop offset=".62" stop-color="#1DDBD1"/><stop offset="1" stop-color="#05849E"/></linearGradient>
<linearGradient id="b" x1="0%" y1="80%" x2="100%" y2="20%"><stop stop-color="#22BCD8"/><stop offset="1" stop-color="#70FFDC"/></linearGradient>
<linearGradient id="c" x1="0%" y1="5%" x2="80%" y2="95%"><stop stop-color="#FFE787"/><stop offset=".55" stop-color="#FFA548"/><stop offset="1" stop-color="#FF6648"/></linearGradient>
</defs>{bg}
<g transform="{transform}"><path d="{aqua}" fill="url(#a)"/><path d="{fold}" fill="url(#b)"/><path d="{gold}" fill="url(#c)"/></g></svg>"""
def render(file,size,kind):
    file.write_bytes(resvg_py.svg_to_bytes(svg_string=svg(size,kind)))
(art/'LumaPlay.svg').write_text(svg(1024,'legacy'))
render(art/'LumaPlay.png',512,'legacy')
for density,px in zip(['mdpi','hdpi','xhdpi','xxhdpi','xxxhdpi'],[48,72,96,144,192]):
    directory=res/('mipmap-'+density)
    for suffix,kind in [('', 'legacy'),('_round','round'),('_foreground','fg')]:
        render(directory/('ic_launcher'+suffix+'.png'),px*9//4 if kind=='fg' else px,kind)
(res/'drawable/ic_launcher_background.xml').write_text('''<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
    <gradient android:startColor="#162B45" android:endColor="#050B1A" android:angle="315"/>
</shape>
''')
(res/'drawable/ic_launcher_mono.xml').write_text(f'''<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#FFFFFF" android:pathData="{aqua}"/>
    <path android:fillColor="#FFFFFF" android:pathData="{gold}"/>
</vector>
''')
v33=res/'mipmap-anydpi-v33'
v33.mkdir(exist_ok=True)
for file in (res/'mipmap-anydpi-v26').glob('ic_launcher*.xml'):
    (v33/file.name).write_text(file.read_text().replace('</adaptive-icon>', '    <monochrome android:drawable="@drawable/ic_launcher_mono" />\n</adaptive-icon>'))

