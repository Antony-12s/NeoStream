/*
 * NeoStream Android-App-Seccomp Compatibility Interposer (libneostream_sec.so)
 *
 * Freestanding (no libc headers, no DT_NEEDED) ARM64 ELF preloaded together with
 * libneostream_shim.so via LD_PRELOAD="<sec.so>:<shim.so>" for glibc children of
 * libneostream_ld.so (Xvfb, PulseAudio, x11bridge, firefox-esr).
 *
 * Why: Android 13 app seccomp-BPF turns credential syscalls (setuid/setgid/setgroups/...)
 * into SIGSYS, and Xorg's OsInit() replaces the SIGSYS handler installed by
 * libneostream_shim.so with a fatal OsSigHandler ("Caught signal 31 (Bad system call)").
 * That killed the forked xkbcomp helper (Popen) and aborted Xvfb.
 *
 *  1. setuid/setgid/seteuid/setegid/setreuid/setregid/setresuid/setresgid:
 *     succeed without a syscall when the request equals the current ids (the app uid is
 *     immutable in the sandbox), otherwise fail with EPERM (never SIGSYS).
 *  2. setgroups/initgroups: report success without a syscall.
 *  3. sigaction()/signal() for SIGSYS: ignore guest registrations so the shim's
 *     SIGSYS -> -ENOSYS handler stays installed; all other signals are forwarded to glibc.
 */

typedef unsigned long usize;
typedef unsigned int uint;

#define EPERM 1
#define ENOSYS 38
#define SIGSYS 31
#define SIG_BLOCK 0
#define SIG_UNBLOCK 1
#define SIG_SETMASK 2
#define RTLD_NEXT ((void *)-1L)

extern void *dlsym(void *handle, const char *name);
extern int *__errno_location(void);

static inline long raw_syscall0(long nr) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0");
    __asm__ volatile("svc #0" : "=r"(x0) : "r"(x8) : "memory", "cc");
    return x0;
}

static uint cur_uid(void) { return (uint)raw_syscall0(174); } /* getuid  */
static uint cur_euid(void) { return (uint)raw_syscall0(175); } /* geteuid */
static uint cur_gid(void) { return (uint)raw_syscall0(176); } /* getgid  */
static uint cur_egid(void) { return (uint)raw_syscall0(177); } /* getegid */

static int fail_eperm(void) {
    *__errno_location() = EPERM;
    return -1;
}

#define NS_EXPORT __attribute__((visibility("default")))

NS_EXPORT int setuid(uint uid) { return (uid == cur_uid() || uid == cur_euid()) ? 0 : fail_eperm(); }
NS_EXPORT int seteuid(uint uid) { return (uid == cur_uid() || uid == cur_euid()) ? 0 : fail_eperm(); }
NS_EXPORT int setgid(uint gid) { return (gid == cur_gid() || gid == cur_egid()) ? 0 : fail_eperm(); }
NS_EXPORT int setegid(uint gid) { return (gid == cur_gid() || gid == cur_egid()) ? 0 : fail_eperm(); }

NS_EXPORT int setreuid(uint r, uint e) {
    if ((r != (uint)-1 && r != cur_uid() && r != cur_euid()) ||
        (e != (uint)-1 && e != cur_uid() && e != cur_euid())) return fail_eperm();
    return 0;
}
NS_EXPORT int setregid(uint r, uint e) {
    if ((r != (uint)-1 && r != cur_gid() && r != cur_egid()) ||
        (e != (uint)-1 && e != cur_gid() && e != cur_egid())) return fail_eperm();
    return 0;
}
NS_EXPORT int setresuid(uint r, uint e, uint s) {
    if ((r != (uint)-1 && r != cur_uid()) || (e != (uint)-1 && e != cur_uid()) ||
        (s != (uint)-1 && s != cur_uid())) return fail_eperm();
    return 0;
}
NS_EXPORT int setresgid(uint r, uint e, uint s) {
    if ((r != (uint)-1 && r != cur_gid()) || (e != (uint)-1 && e != cur_gid()) ||
        (s != (uint)-1 && s != cur_gid())) return fail_eperm();
    return 0;
}
NS_EXPORT int setgroups(usize n, const void *list) { (void)n; (void)list; return 0; }
NS_EXPORT int initgroups(const char *user, uint group) { (void)user; (void)group; return 0; }

/* ---- SIGSYS -> -ENOSYS handler (same semantics as libneostream_shim.so) ----------------
 *
 * Because this library is preloaded first, sigaction() calls made by libneostream_shim.so's
 * own constructor are routed through the guard below; so we install the identical handler here
 * with a raw rt_sigaction syscall (never goes through the guarded entry point).
 */

#define SA_SIGINFO_ 0x00000004UL
#define SA_RESTORER_ 0x04000000UL
#define SA_NODEFER_ 0x40000000UL
#define UCTX_X0_OFFSET 184 /* uc_mcontext.regs[0] on aarch64 */

struct ns_ksigaction {
    void *handler;
    unsigned long flags;
    void *restorer;
    unsigned long mask;
};

__asm__(
    ".text\n"
    ".type ns_sigreturn_tramp, %function\n"
    "ns_sigreturn_tramp:\n"
    "  mov x8, #139\n"
    "  svc #0\n");
extern void ns_sigreturn_tramp(void);

static long raw_syscall4(long nr, long a, long b, long c, long d) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory", "cc");
    return x0;
}

static int ns_should_log_nr(int nr) {
    static volatile int seen[32];
    static volatile int count = 0;
    int n = __atomic_load_n(&count, __ATOMIC_RELAXED);
    for (int i = 0; i < n && i < 32; ++i) {
        if (seen[i] == nr) return 0;
    }
    int idx = __atomic_fetch_add(&count, 1, __ATOMIC_RELAXED);
    if (idx < 32) {
        seen[idx] = nr;
        return 1;
    }
    return 0;
}

static void ns_sigsys_handler(int sig, void *info, void *uctx) {
    (void)sig;
    int nr = info ? *(volatile int *)((char *)info + 24) : -1; /* si_syscall */
    long ret = -ENOSYS;
    const char *tag = " -> ENOSYS\n";
    if (nr == 97) { /* unshare(2) */
        ret = -EPERM;
        tag = " -> EPERM\n";
    }
    if (ns_should_log_nr(nr)) {
        char msg[64];
        const char *p = "[neostream_sec] SIGSYS syscall=";
        int n = 0;
        while (p[n]) { msg[n] = p[n]; n++; }
        char dg[12]; int d = 0; unsigned v = nr < 0 ? 0 : (unsigned)nr;
        if (v == 0) dg[d++] = '0';
        while (v) { dg[d++] = (char)('0' + v % 10); v /= 10; }
        while (d) msg[n++] = dg[--d];
        for (int i = 0; tag[i]; i++) msg[n++] = tag[i];
        raw_syscall4(64, 2, (long)msg, n, 0); /* write(2, ...) */
    }
    if (uctx) {
        long *regs = (long *)((char *)uctx + UCTX_X0_OFFSET);
        if (nr == 202) { /* accept(2): not in the Android app seccomp allowlist -> emulate via accept4(…, 0) */
            regs[0] = raw_syscall4(242, regs[0], regs[1], regs[2], 0);
        } else {
            /* Handles unshare(97)->-EPERM, ioprio_set(30)/set_robust_list(99)/sched_setscheduler(119)/memfd_create(279)/clone3(435)->-ENOSYS */
            regs[0] = ret;
        }
    }
}

static void ns_write_hex(unsigned long v) {
    char buf[18];
    const char *hex = "0123456789abcdef";
    buf[0] = '0'; buf[1] = 'x';
    for (int i = 0; i < 16; ++i) buf[2 + i] = hex[(v >> (60 - i * 4)) & 0xf];
    raw_syscall4(64, 2, (long)buf, 18, 0);
}

typedef struct {
    const char *dli_fname;
    void *dli_fbase;
    const char *dli_sname;
    void *dli_saddr;
} ns_dl_info;
typedef int (*dladdr_fn)(const void *, ns_dl_info *);

static void ns_write_str(const char *s) {
    if (!s) return;
    int n = 0;
    while (s[n] && n < 256) n++;
    raw_syscall4(64, 2, (long)s, n, 0);
}

static void ns_sigsegv_diag(int sig, void *info, void *uctx) {
    (void)sig;
    unsigned long addr = info ? *(volatile unsigned long *)((char *)info + 16) : 0; /* si_addr */
    unsigned long pc = uctx ? *(volatile unsigned long *)((char *)uctx + UCTX_X0_OFFSET + 32 * 8) : 0;
    unsigned long lr = uctx ? *(volatile unsigned long *)((char *)uctx + UCTX_X0_OFFSET + 30 * 8) : 0;
    ns_write_str("[neostream_sec] SIGSEGV pc=");
    ns_write_hex(pc);
    ns_write_str(" lr=");
    ns_write_hex(lr);
    ns_write_str(" addr=");
    ns_write_hex(addr);
    static dladdr_fn p_dladdr;
    if (!p_dladdr) p_dladdr = (dladdr_fn)dlsym(RTLD_NEXT, "dladdr");
    if (p_dladdr && pc) {
        ns_dl_info dli;
        dli.dli_fname = 0; dli.dli_fbase = 0; dli.dli_sname = 0; dli.dli_saddr = 0;
        if (p_dladdr((const void *)pc, &dli)) {
            ns_write_str(" mod=");
            ns_write_str(dli.dli_fname ? dli.dli_fname : "?");
            ns_write_str("+");
            ns_write_hex(pc - (unsigned long)dli.dli_fbase);
            if (dli.dli_sname) {
                ns_write_str(" sym=");
                ns_write_str(dli.dli_sname);
            }
        }
    }
    ns_write_str("\n");
    /* Reset SIGSEGV to SIG_DFL so process exits with signal 11 */
    struct ns_ksigaction dfl;
    dfl.handler = (void *)0;
    dfl.flags = 0;
    dfl.restorer = (void *)0;
    dfl.mask = 0;
    raw_syscall4(134, 11, (long)&dfl, 0, 8);
}

__attribute__((constructor)) static void ns_install_sigsys(void) {
    struct ns_ksigaction sa;
    sa.handler = (void *)ns_sigsys_handler;
    sa.flags = SA_SIGINFO_ | SA_NODEFER_ | SA_RESTORER_;
    sa.restorer = (void *)ns_sigreturn_tramp;
    sa.mask = 0;
    raw_syscall4(134, SIGSYS, (long)&sa, 0, 8); /* rt_sigaction */
    struct ns_ksigaction sa_segv;
    sa_segv.handler = (void *)ns_sigsegv_diag;
    sa_segv.flags = SA_SIGINFO_ | SA_NODEFER_ | SA_RESTORER_;
    sa_segv.restorer = (void *)ns_sigreturn_tramp;
    sa_segv.mask = 0;
    raw_syscall4(134, 11, (long)&sa_segv, 0, 8); /* SIGSEGV diag */
    unsigned long unblock_mask = 1UL << (SIGSYS - 1);
    raw_syscall4(135, SIG_UNBLOCK, (long)&unblock_mask, 0, 8); /* rt_sigprocmask */
}

/* ---- accept() -> accept4(): plain accept (nr 202) is blocked by Android app seccomp -------- */

NS_EXPORT int accept(int fd, void *addr, unsigned *len) {
    long r = raw_syscall4(242, fd, (long)addr, (long)len, 0); /* accept4(fd, addr, len, 0) */
    if (r < 0 && r > -4096) {
        *__errno_location() = (int)-r;
        return -1;
    }
    return (int)r;
}

/* ---- SIGSYS handler protection ------------------------------------------------------- */

typedef int (*sigaction_fn)(int, const void *, void *);
typedef void (*sighandler_fn)(int);
typedef sighandler_fn (*signal_fn)(int, sighandler_fn);

#define GLIBC_SIGACTION_SIZE 152 /* sizeof(struct sigaction) on aarch64 glibc */

NS_EXPORT int sigaction(int sig, const void *act, void *oact) {
    if (sig == SIGSYS && act != (const void *)0) {
        if (oact != (void *)0) {
            volatile unsigned char *p = (volatile unsigned char *)oact;
            for (int i = 0; i < GLIBC_SIGACTION_SIZE; ++i) p[i] = 0;
        }
        return 0;
    }
    static sigaction_fn real;
    if (!real) real = (sigaction_fn)dlsym(RTLD_NEXT, "sigaction");
    return real ? real(sig, act, oact) : -1;
}

NS_EXPORT sighandler_fn signal(int sig, sighandler_fn handler) {
    if (sig == SIGSYS) return (sighandler_fn)0;
    static signal_fn real;
    if (!real) real = (signal_fn)dlsym(RTLD_NEXT, "signal");
    return real ? real(sig, handler) : (sighandler_fn)-1L;
}

/* ---- Prevent child threads from blocking SIGSYS (which forces kernel SIG_DFL -> exit=159) ---- */

typedef int (*sigmask_fn)(int, const void *, void *);

static void ns_strip_sigsys(const void *set, unsigned long *out) {
    const unsigned long *src = (const unsigned long *)set;
    for (int i = 0; i < 16; ++i) out[i] = src[i];
    out[0] &= ~(1UL << (SIGSYS - 1));
}

NS_EXPORT int sigprocmask(int how, const void *set, void *oldset) {
    unsigned long filtered[16];
    const void *effective = set;
    if (set != (const void *)0 && (how == SIG_BLOCK || how == SIG_SETMASK)) {
        ns_strip_sigsys(set, filtered);
        effective = filtered;
    }
    static sigmask_fn real;
    if (!real) real = (sigmask_fn)dlsym(RTLD_NEXT, "sigprocmask");
    if (real) return real(how, effective, oldset);
    long r = raw_syscall4(135, how, (long)effective, (long)oldset, 8);
    if (r < 0 && r > -4096) {
        *__errno_location() = (int)-r;
        return -1;
    }
    return 0;
}

NS_EXPORT int pthread_sigmask(int how, const void *set, void *oldset) {
    unsigned long filtered[16];
    const void *effective = set;
    if (set != (const void *)0 && (how == SIG_BLOCK || how == SIG_SETMASK)) {
        ns_strip_sigsys(set, filtered);
        effective = filtered;
    }
    static sigmask_fn real;
    if (!real) real = (sigmask_fn)dlsym(RTLD_NEXT, "pthread_sigmask");
    if (real) return real(how, effective, oldset);
    long r = raw_syscall4(135, how, (long)effective, (long)oldset, 8);
    return (r < 0 && r > -4096) ? (int)-r : 0;
}
