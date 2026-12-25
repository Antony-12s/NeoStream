"""Check compiled AArch64 NEON output, including row padding and partial damage."""
import sys, subprocess, random
from pathlib import Path
sys.path.insert(0, "build/check-tools")
from unicorn import Uc, UC_ARCH_ARM64, UC_MODE_ARM
from unicorn.arm64_const import UC_ARM64_REG_X0, UC_ARM64_REG_LR, UC_ARM64_REG_SP
bin_dir = Path(sys.argv[1]) / "toolchains/llvm/prebuilt/windows-x86_64/bin"
src = Path("native/bridge/neostream_x11bridge.c").read_text(encoding="utf8")
begin = src.index("static inline void blit_bgrx_rect_to_rgba")
code = src[begin:src.index("\n}",begin)+2].replace("static inline void","void")
Path("build/test.c").write_text("#include <arm_neon.h>\n#include <stddef.h>\n"+code)
subprocess.run([bin_dir/"clang.exe","--target=aarch64-none-elf","-O2","-ffreestanding","-c","build/test.c","-o","build/test.o"],check=True)
subprocess.run([bin_dir/"llvm-objcopy.exe","-O","binary","--only-section=.text","build/test.o","build/test.bin"],check=True)
op=Path("build/test.bin").read_bytes()
rng=random.Random(12)
u=Uc(UC_ARCH_ARM64, UC_MODE_ARM)
u.mem_map(0x10000,0x70000)
u.mem_write(0x10000,op)
for i in range(160):
    w=i+1 if i<128 else rng.choice([719,720,1280,1440,1919,1920])
    h=4
    x,y=rng.randrange(8),1
    src_stride=w+11
    dst_stride=w+17
    raw=rng.randbytes(4*src_stride*(h+2))
    expected=bytearray(b'X'*(4*dst_stride*(h+2)))
    u.mem_write(0x20000,raw)
    u.mem_write(0x40000,bytes(expected))
    for j,arg in enumerate([0x40000,dst_stride,0x20000,src_stride*4,x,y,w,h]):
        u.reg_write(UC_ARM64_REG_X0+j,arg)
    u.reg_write(UC_ARM64_REG_SP,0x7fff0)
    u.reg_write(UC_ARM64_REG_LR,0x18000)
    u.emu_start(0x10000,0x18000,count=1000000)
    for row in range(y,y+h):
        for col in range(x,x+w):
            a=4*(row*src_stride+col)
            b=4*(row*dst_stride+col)
            expected[b:b+4]=raw[a:a+3][::-1]+b'\xff'
    assert u.mem_read(0x40000,len(expected))==expected,(i,w,x)
print('160 ARM64 blit checks passed')

