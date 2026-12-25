"""Exercise the exact AArch64 damage history and blit code against a full-copy oracle."""
import random, subprocess, sys
from pathlib import Path
sys.path.insert(0, "build/check-tools")
from unicorn import Uc, UC_ARCH_ARM64, UC_MODE_ARM
from unicorn.arm64_const import UC_ARM64_REG_X0, UC_ARM64_REG_LR, UC_ARM64_REG_SP
bin_dir = Path(sys.argv[1]) / "toolchains/llvm/prebuilt/windows-x86_64/bin"
src = Path("native/bridge/neostream_x11bridge.c").read_text(encoding="utf8")
begin = src.index("static inline void blit_bgrx_rect_to_rgba")
blit = src[begin:src.index("\n}",begin)+2]
begin = src.index("            /* A slot is three")
body = src[begin:src.index("            ++out->seq;",begin)]
code = """#include <arm_neon.h>
#include <stddef.h>
#define memcpy __builtin_memcpy
typedef struct {int history[2][4];} State;
typedef struct {int stride;} Xwd;
""" + blit + """
void test(State *out, uint32_t *dst_pixels, const uint8_t *src, int *p) {
    int vp_w=p[0], vp_h=p[1], x0=p[2], y0=p[3], x1=p[4], y1=p[5];
    Xwd layout={vp_w*4};
    Xwd *xwd=&layout;
""" + body + "}"
Path("build/slots.c").write_text(code)
subprocess.run([bin_dir/"clang.exe","--target=aarch64-none-elf","-O2","-ffreestanding","-c","build/slots.c","-o","build/slots.o"],check=True)
subprocess.run([bin_dir/"llvm-objcopy.exe","-O","binary","--only-section=.text","build/slots.o","build/slots.bin"],check=True)
u=Uc(UC_ARCH_ARM64, UC_MODE_ARM)
u.mem_map(0x10000,0x80000)
u.mem_write(0x10000,Path("build/slots.bin").read_bytes())
import struct
rng=random.Random(140)
for n in range(300):
    if n%17 in (0,1,5):
        w,h=rng.randrange(12,100),rng.randrange(10,64)
        pixels=bytearray(rng.randbytes(w*h*4))
        x,y,r,b=0,0,w,h
    else:
        x,y=rng.randrange(w),rng.randrange(h)
        r,b=rng.randint(x+1,w),rng.randint(y+1,h)
        for row in range(y,b):
            pixels[4*(row*w+x):4*(row*w+r)]=rng.randbytes(4*(r-x))
    dst=0x40000+n%3*0x10000
    u.mem_write(0x20000,bytes(pixels))
    u.mem_write(0x30000,struct.pack("<6i",w,h,x,y,r,b))
    for j,arg in enumerate([0x31000,dst,0x20000,0x30000]):
        u.reg_write(UC_ARM64_REG_X0+j,arg)
    u.reg_write(UC_ARM64_REG_SP,0x8fff0)
    u.reg_write(UC_ARM64_REG_LR,0x18000)
    u.emu_start(0x10000,0x18000,count=1000000)
    expected=pixels.copy()
    expected[0::4],expected[2::4]=pixels[2::4],pixels[0::4]
    expected[3::4]=bytes([255])*(w*h)
    assert u.mem_read(dst,w*h*4)==expected,n
print("300 ARM64 slot checks passed")
