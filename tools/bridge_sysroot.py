"""Build-only ARM64 headers and link inputs. Never execute package scripts."""
import hashlib,lzma,re,tarfile,io,urllib.request,concurrent.futures,pathlib
root=pathlib.Path('build/bridge-sdk')
root.mkdir(exist_ok=True,parents=True)
def get(url):
    with urllib.request.urlopen('https://deb.debian.org/debian/'+url,timeout=90) as r:return r.read()
def fetch(entry):
    name,url,sha=entry
    blob=get(url)
    if hashlib.sha256(blob).hexdigest()!=sha: raise ValueError(name)
    i=8
    while i<len(blob):
        n=int(blob[i+48:i+58])
        if blob[i:i+8]==b'data.tar':
            with tarfile.open(fileobj=io.BytesIO(blob[i+60:i+60+n])) as tf:
                for f in tf:
                    p=pathlib.PurePosixPath(f.name)
                    if p.is_absolute() or '..' in p.parts:raise ValueError(p)
                    if not f.isfile() or not str(p).startswith(('usr/include/','lib/aarch64-linux-gnu/','usr/lib/aarch64-linux-gnu/')):continue
                    dest=root/p
                    dest.parent.mkdir(parents=True,exist_ok=True)
                    dest.write_bytes(tf.extractfile(f).read())
                    if re.match(r'libX.*\.so\.\d+\.',p.name):
                        dest.with_name(re.match(r'libX.*\.so\.\d+',p.name)[0]).write_bytes(dest.read_bytes())
            print(name,flush=True)
            return
        i+=60+n+(n%2)
    raise ValueError(name)
packages=set("libc6 libc6-dev linux-libc-dev libx11-dev libx11-6 libxext-dev libxext6 libxtst-dev libxtst6 libxfixes-dev libxfixes3 libxdamage-dev libxdamage1 libxi-dev x11proto-dev xtrans-dev".split())
idx=lzma.decompress(get('dists/bookworm/main/binary-arm64/Packages.xz')).decode()
entries=[]
for para in idx.split('\n\n'):
    name=para.split('\n',1)[0][9:]
    if name in packages:
        d=dict(x.split(': ',1) for x in para.splitlines() if ': ' in x)
        entries.append((name,d['Filename'],d['SHA256']))
assert len(entries)==len(packages)
with concurrent.futures.ThreadPoolExecutor(5) as pool:list(pool.map(fetch,entries))
