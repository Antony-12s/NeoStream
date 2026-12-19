/*
 * NeoStream LD_PRELOAD Path-Remapping, DNS Fallback & Exec-Trampoline Shim (libneostream_shim.so)
 *
 * Architecture:
 *  - Zero proot, zero ptrace, zero Debian chroot, zero su, zero hardcoded user paths.
 *  - Dynamically remaps standard Linux paths (/etc/..., /usr, /lib, /lib64, /bin, /sbin,
 *    /tmp, /dev/shm, /var/..., /run, /opt/...) into $NEOSTREAM_ROOT derived from Android
 *    context.filesDir (works identically on User 0, User 10 Work Profile, User 11 Geely EX5).
 *  - Virtualizes /proc/self/exe via NEOSTREAM_SELF_EXE so binaries executed through
 *    libneostream_ld.so (ld-linux-aarch64.so.1) still resolve sibling libs (libxul.so, omni.ja).
 *  - Provides /proc/{stat,loadavg,uptime,vmstat,version} EACCES fallback for non-root Android 10-14.
 *  - Provides built-in UDP DNS resolver fallback inside getaddrinfo() reading
 *    $NEOSTREAM_ROOT/etc/resolv.conf & $NEOSTREAM_ROOT/etc/hosts when host /etc/resolv.conf is absent.
 *  - Intercepts execve/execv/execvp/execvpe/posix_spawn/posix_spawnp to trampoline ARM64 glibc ELF
 *    binaries & #! scripts through $NEOSTREAM_LD_SO --argv0 <arg0> --library-path $NEOSTREAM_LIB_PATH
 *    while preserving LD_PRELOAD, NEOSTREAM_SELF_EXE, and Mozilla sandbox-disable flags.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <arpa/inet.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netdb.h>
#include <netinet/in.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <ucontext.h>
#include <unistd.h>

extern char **environ;

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

#define RESOLVE_REAL(var, name)                                     \
    do {                                                            \
        if (!__atomic_load_n(&(var), __ATOMIC_ACQUIRE)) {           \
            void *_sym = dlsym(RTLD_NEXT, (name));                  \
            __atomic_store_n(&(var), _sym, __ATOMIC_RELEASE);       \
        }                                                           \
    } while (0)

/* =========================================================================
 * Android App Seccomp-BPF (SECCOMP_RET_TRAP -> SIGSYS) Graceful ENOSYS Fallback
 * ========================================================================= */

static void write_sigsys_notice(int nr) {
    static volatile int logged_count = 0;
    int prev = __atomic_fetch_add(&logged_count, 1, __ATOMIC_RELAXED);
    if (prev >= 12) return;

    char msg[64];
    const char *prefix = "[neostream_shim] SIGSYS syscall=";
    size_t pos = 0;
    while (prefix[pos]) { msg[pos] = prefix[pos]; pos++; }
    if (nr < 0) {
        msg[pos++] = '-';
        nr = -nr;
    }
    char digits[16];
    int d = 0;
    if (nr == 0) {
        digits[d++] = '0';
    } else {
        while (nr > 0 && d < 15) {
            digits[d++] = (char)('0' + (nr % 10));
            nr /= 10;
        }
    }
    while (d > 0) msg[pos++] = digits[--d];
    const char *suffix = " -> ENOSYS\n";
    for (size_t i = 0; suffix[i] && pos < sizeof(msg); ++i) msg[pos++] = suffix[i];
    ssize_t ignored = write(STDERR_FILENO, msg, pos);
    (void)ignored;
}

static void neostream_sigsys_handler(int sig, siginfo_t *info, void *uctx_void) {
    (void)sig;
    int nr = info ? info->si_syscall : -1;
    write_sigsys_notice(nr);
#if defined(__aarch64__)
    if (uctx_void) {
        ucontext_t *uc = (ucontext_t *)uctx_void;
        /* Return -ENOSYS in x0 so glibc/Xvfb/Firefox cleanly takes its fallback syscall */
        uc->uc_mcontext.regs[0] = (unsigned long long)(-(long long)ENOSYS);
    }
#endif
}

__attribute__((constructor))
static void neostream_install_sigsys_handler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = neostream_sigsys_handler;
    sa.sa_flags = SA_SIGINFO | SA_NODEFER;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSYS, &sa, NULL);
}

/* Prefix table eligible for dynamic remapping into $NEOSTREAM_ROOT */
static const char *const kRemapPrefixes[] = {
    "/etc/resolv.conf",
    "/etc/hosts",
    "/etc/fonts",
    "/etc/ssl",
    "/etc/ca-certificates",
    "/etc/nsswitch.conf",
    "/etc/localtime",
    "/etc/passwd",
    "/etc/group",
    "/etc/firefox",
    "/etc/firefox-esr",
    "/etc/X11",
    "/etc/pulse",
    "/etc/alsa",
    "/etc/gtk-3.0",
    "/etc/pango",
    "/etc/xdg",
    "/etc/machine-id",
    "/etc/gai.conf",
    "/etc/services",
    "/etc/protocols",
    "/etc/ld.so.cache",
    "/usr",
    "/lib64",
    "/lib",
    "/bin",
    "/sbin",
    "/tmp",
    "/dev/shm",
    "/var/cache",
    "/var/tmp",
    "/var/lib/dbus",
    "/run",
    "/opt/neostream",
    "/opt/drmview",
    NULL
};

static const char *get_neostream_root(void) {
    const char *root = getenv("NEOSTREAM_ROOT");
    if (root == NULL || root[0] == '\0') {
        return NULL;
    }
    return root;
}

static bool has_path_prefix(const char *path, const char *prefix) {
    size_t len = strlen(prefix);
    if (strncmp(path, prefix, len) != 0) {
        return false;
    }
    return path[len] == '\0' || path[len] == '/';
}

static bool is_proc_self_exe(const char *path) {
    if (!path) return false;
    if (strcmp(path, "/proc/self/exe") == 0) return true;
    char pid_exe[64];
    snprintf(pid_exe, sizeof(pid_exe), "/proc/%d/exe", (int)getpid());
    return strcmp(path, pid_exe) == 0;
}

static const char *get_proc_fake_path(const char *path, char *out, size_t out_sz) {
    if (!path || !out || out_sz == 0) return NULL;
    const char *root = get_neostream_root();
    if (!root) return NULL;

    static const char *const kFakeNames[] = {
        "stat", "loadavg", "uptime", "vmstat", "version", NULL
    };
    if (strncmp(path, "/proc/", 6) != 0) return NULL;
    const char *name = path + 6;
    for (size_t i = 0; kFakeNames[i] != NULL; ++i) {
        if (strcmp(name, kFakeNames[i]) == 0) {
            int n = snprintf(out, out_sz, "%s/etc/proc_fakes/%s", root, name);
            if (n > 0 && (size_t)n < out_sz) {
                return out;
            }
            return NULL;
        }
    }
    return NULL;
}

/*
 * Remaps `path` into `out` when eligible.
 * Returns `out` if remapped, or the original `path` pointer if no remapping applies.
 */
const char *neostream_remap_path(const char *path, char *out, size_t out_sz) {
    if (path == NULL || out == NULL || out_sz == 0 || path[0] != '/') {
        return path;
    }

    if (is_proc_self_exe(path)) {
        const char *self_exe = getenv("NEOSTREAM_SELF_EXE");
        if (self_exe && self_exe[0] == '/') {
            size_t slen = strlen(self_exe);
            if (slen + 1 <= out_sz) {
                memcpy(out, self_exe, slen + 1);
                return out;
            }
        }
        return path;
    }

    const char *root = get_neostream_root();
    if (root == NULL) {
        return path;
    }

    /* Idempotency: never double-prefix paths already inside $NEOSTREAM_ROOT */
    if (has_path_prefix(path, root)) {
        return path;
    }

    bool should_remap = false;
    for (size_t i = 0; kRemapPrefixes[i] != NULL; ++i) {
        if (has_path_prefix(path, kRemapPrefixes[i])) {
            should_remap = true;
            break;
        }
    }

    if (!should_remap) {
        return path;
    }

    size_t root_len = strlen(root);
    while (root_len > 1 && root[root_len - 1] == '/') {
        root_len--;
    }

    size_t path_len = strlen(path);
    if (root_len + path_len + 1 > out_sz) {
        return path;
    }

    memcpy(out, root, root_len);
    memcpy(out + root_len, path, path_len + 1);
    return out;
}

/* =========================================================================
 * Filesystem, Dynamic Linker & SHM Interceptors
 * ========================================================================= */

typedef int (*real_open_fn)(const char *, int, ...);
typedef int (*real_openat_fn)(int, const char *, int, ...);
typedef int (*real_creat_fn)(const char *, mode_t);
typedef int (*real_stat_fn)(const char *, struct stat *);
typedef int (*real_xstat_fn)(int, const char *, struct stat *);
typedef int (*real_fstatat_fn)(int, const char *, struct stat *, int);
typedef int (*real_fxstatat_fn)(int, int, const char *, struct stat *, int);
typedef int (*real_statx_fn)(int, const char *, int, unsigned int, struct statx *);
typedef int (*real_access_fn)(const char *, int);
typedef int (*real_faccessat_fn)(int, const char *, int, int);
typedef FILE *(*real_fopen_fn)(const char *, const char *);
typedef FILE *(*real_freopen_fn)(const char *, const char *, FILE *);
typedef ssize_t (*real_readlink_fn)(const char *, char *, size_t);
typedef ssize_t (*real_readlinkat_fn)(int, const char *, char *, size_t);
typedef char *(*real_realpath_fn)(const char *, char *);
typedef char *(*real_canon_fn)(const char *);
typedef DIR *(*real_opendir_fn)(const char *);
typedef int (*real_mkdir_fn)(const char *, mode_t);
typedef int (*real_mkdirat_fn)(int, const char *, mode_t);
typedef int (*real_path_only_fn)(const char *);
typedef int (*real_unlinkat_fn)(int, const char *, int);
typedef int (*real_two_path_fn)(const char *, const char *);
typedef int (*real_renameat_fn)(int, const char *, int, const char *);
typedef int (*real_renameat2_fn)(int, const char *, int, const char *, unsigned int);
typedef int (*real_chmod_fn)(const char *, mode_t);
typedef int (*real_fchmodat_fn)(int, const char *, mode_t, int);
typedef int (*real_chown_fn)(const char *, uid_t, gid_t);
typedef int (*real_fchownat_fn)(int, const char *, uid_t, gid_t, int);
typedef int (*real_symlinkat_fn)(const char *, int, const char *);
typedef int (*real_linkat_fn)(int, const char *, int, const char *, int);
typedef int (*real_truncate_fn)(const char *, off_t);
typedef void *(*real_dlopen_fn)(const char *, int);
typedef int (*real_sockop_fn)(int, const struct sockaddr *, socklen_t);

/*
 * Flash-wear guard (Xvfb only, NEOSTREAM_XWD_MEMFD=1 in its environment): Xvfb -fbdir creates
 * "<fbdir>/Xvfb_screen<N>", extends it with write() and mmap(MAP_SHARED)s it, then rewrites it at
 * 30 fps. Redirect that create-open to a RAM-only memfd (same name) so no framebuffer byte reaches
 * /data; neostream_x11bridge re-opens it via /proc/<xvfb>/fd. unlink() of that path becomes a no-op.
 * If memfd_create is unavailable the real file is used and a WARNING is printed (never silent).
 */
static bool neostream_xwd_memfd_enabled(void) {
    const char *v = getenv("NEOSTREAM_XWD_MEMFD");
    return v && v[0] == '1';
}

static bool neostream_is_xwd_screen_path(const char *pathname) {
    if (!pathname) return false;
    const char *base = strrchr(pathname, '/');
    base = base ? base + 1 : pathname;
    return strncmp(base, "Xvfb_screen", 11) == 0;
}

/*
 * Android SELinux forbids re-opening another process' memfd through /proc/<pid>/fd (EACCES), but
 * passing the fd itself over AF_UNIX (SCM_RIGHTS) is allowed. A tiny detached thread inside Xvfb
 * serves the screen memfd on $NEOSTREAM_ROOT/tmp/neostream_xwd.sock (0600, same UID only).
 */
static int g_xwd_memfd = -1;

static void neostream_shim_log(const char *msg) {
    (void)!write(STDERR_FILENO, msg, strlen(msg));
}

static void *neostream_xwd_fd_server(void *arg) {
    int srv = (int)(intptr_t)arg;
    /* Keep Xvfb's signals (SIGALRM / SIGIO ...) on the main thread; SIGSYS stays deliverable so the
     * seccomp handler still works for syscalls made on this thread. */
    sigset_t set;
    sigfillset(&set);
    sigdelset(&set, SIGSYS);
    sigdelset(&set, SIGSEGV);
    sigdelset(&set, SIGBUS);
    pthread_sigmask(SIG_BLOCK, &set, NULL);
    for (;;) {
        int c = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
        if (c < 0) {
            if (errno == EINTR || errno == ECONNABORTED) continue;
            usleep(100000);
            continue;
        }
        int fd = __atomic_load_n(&g_xwd_memfd, __ATOMIC_ACQUIRE);
        char reply[] = "XWD\n";
        struct iovec iov = { reply, sizeof(reply) - 1 };
        union {
            char buf[CMSG_SPACE(sizeof(int))];
            struct cmsghdr align;
        } u;
        memset(&u, 0, sizeof(u));
        struct msghdr mh;
        memset(&mh, 0, sizeof(mh));
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        if (fd >= 0) {
            mh.msg_control = u.buf;
            mh.msg_controllen = sizeof(u.buf);
            struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
            cm->cmsg_level = SOL_SOCKET;
            cm->cmsg_type = SCM_RIGHTS;
            cm->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(cm), &fd, sizeof(int));
        }
        (void)sendmsg(c, &mh, MSG_NOSIGNAL);
        close(c);
    }
    return NULL;
}

static void neostream_start_xwd_fd_server(int memfd) {
    __atomic_store_n(&g_xwd_memfd, memfd, __ATOMIC_RELEASE);
    static int started = 0;
    if (__atomic_exchange_n(&started, 1, __ATOMIC_ACQ_REL)) return;
    const char *root = get_neostream_root();
    if (!root) return;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    int n = snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/tmp/neostream_xwd.sock", root);
    if (n <= 0 || (size_t)n >= sizeof(addr.sun_path)) {
        neostream_shim_log("[neostream_shim] WARNING XWD fd socket path too long\n");
        return;
    }
    int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (srv < 0) return;
    (void)syscall(SYS_unlinkat, AT_FDCWD, addr.sun_path, 0);
    if (syscall(SYS_bind, srv, (struct sockaddr *)&addr, (socklen_t)sizeof(addr)) < 0 ||
        listen(srv, 4) < 0) {
        neostream_shim_log("[neostream_shim] WARNING XWD fd socket bind/listen failed\n");
        close(srv);
        return;
    }
    (void)syscall(SYS_fchmodat, AT_FDCWD, addr.sun_path, 0600);
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, 64 * 1024);
    pthread_t th;
    if (pthread_create(&th, &attr, neostream_xwd_fd_server, (void *)(intptr_t)srv) != 0) {
        neostream_shim_log("[neostream_shim] WARNING XWD fd server thread failed\n");
        close(srv);
    } else {
        neostream_shim_log("[neostream_shim] XWD memfd served on tmp/neostream_xwd.sock (SCM_RIGHTS)\n");
    }
    pthread_attr_destroy(&attr);
}

/* Returns a memfd, or -2 when the open is not an Xvfb screen create (or memfd is unavailable). */
static int neostream_xwd_memfd_open(int dirfd, const char *pathname, int flags) {
    if (!(flags & O_CREAT)) return -2;
    if (dirfd != AT_FDCWD && (!pathname || pathname[0] != '/')) return -2;
    if (!neostream_is_xwd_screen_path(pathname) || !neostream_xwd_memfd_enabled()) return -2;
    const char *base = strrchr(pathname, '/');
    base = base ? base + 1 : pathname;
#ifdef SYS_memfd_create
    unsigned int mfd_flags = (flags & O_CLOEXEC) ? 1u /* MFD_CLOEXEC */ : 0u;
    int fd = (int)syscall(SYS_memfd_create, base, mfd_flags);
    if (fd >= 0) {
        char msg[256];
        int n = snprintf(msg, sizeof(msg), "[neostream_shim] XWD %s -> memfd fd=%d (RAM, no flash I/O)\n", base, fd);
        if (n > 0) (void)!write(STDERR_FILENO, msg, (size_t)n);
        neostream_start_xwd_fd_server(fd);
        return fd;
    }
    {
        char msg[256];
        int n = snprintf(msg, sizeof(msg), "[neostream_shim] WARNING memfd_create(%s) failed errno=%d -> flash file fallback\n",
                         base, errno);
        if (n > 0) (void)!write(STDERR_FILENO, msg, (size_t)n);
    }
#endif
    return -2;
}

int open(const char *pathname, int flags, ...) {
    static real_open_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "open");
    {
        int mfd = neostream_xwd_memfd_open(AT_FDCWD, pathname, flags);
        if (mfd != -2) return mfd;
    }
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int fd;
    if (flags & O_CREAT
#ifdef O_TMPFILE
        || (flags & O_TMPFILE) == O_TMPFILE
#endif
    ) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
        fd = real_fn(mapped, flags, mode);
    } else {
        fd = real_fn(mapped, flags);
    }
    if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        char fake_buf[PATH_MAX];
        const char *fake = get_proc_fake_path(pathname, fake_buf, sizeof(fake_buf));
        if (fake) {
            fd = real_fn(fake, O_RDONLY | (flags & O_CLOEXEC));
        }
    }
    return fd;
}

int open64(const char *pathname, int flags, ...) {
    static real_open_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "open64");
    if (!real_fn) RESOLVE_REAL(real_fn, "open");
    {
        int mfd = neostream_xwd_memfd_open(AT_FDCWD, pathname, flags);
        if (mfd != -2) return mfd;
    }
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int fd;
    if (flags & O_CREAT
#ifdef O_TMPFILE
        || (flags & O_TMPFILE) == O_TMPFILE
#endif
    ) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
        fd = real_fn(mapped, flags, mode);
    } else {
        fd = real_fn(mapped, flags);
    }
    if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        char fake_buf[PATH_MAX];
        const char *fake = get_proc_fake_path(pathname, fake_buf, sizeof(fake_buf));
        if (fake) {
            fd = real_fn(fake, O_RDONLY | (flags & O_CLOEXEC));
        }
    }
    return fd;
}

int openat(int dirfd, const char *pathname, int flags, ...) {
    static real_openat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "openat");
    {
        int mfd = neostream_xwd_memfd_open(dirfd, pathname, flags);
        if (mfd != -2) return mfd;
    }
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int fd;
    if (flags & O_CREAT
#ifdef O_TMPFILE
        || (flags & O_TMPFILE) == O_TMPFILE
#endif
    ) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
        fd = real_fn(dirfd, mapped, flags, mode);
    } else {
        fd = real_fn(dirfd, mapped, flags);
    }
    if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        char fake_buf[PATH_MAX];
        const char *fake = get_proc_fake_path(pathname, fake_buf, sizeof(fake_buf));
        if (fake) {
            fd = real_fn(AT_FDCWD, fake, O_RDONLY | (flags & O_CLOEXEC));
        }
    }
    return fd;
}

int openat64(int dirfd, const char *pathname, int flags, ...) {
    static real_openat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "openat64");
    if (!real_fn) RESOLVE_REAL(real_fn, "openat");
    {
        int mfd = neostream_xwd_memfd_open(dirfd, pathname, flags);
        if (mfd != -2) return mfd;
    }
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int fd;
    if (flags & O_CREAT
#ifdef O_TMPFILE
        || (flags & O_TMPFILE) == O_TMPFILE
#endif
    ) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
        fd = real_fn(dirfd, mapped, flags, mode);
    } else {
        fd = real_fn(dirfd, mapped, flags);
    }
    if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        char fake_buf[PATH_MAX];
        const char *fake = get_proc_fake_path(pathname, fake_buf, sizeof(fake_buf));
        if (fake) {
            fd = real_fn(AT_FDCWD, fake, O_RDONLY | (flags & O_CLOEXEC));
        }
    }
    return fd;
}

int creat(const char *pathname, mode_t mode) {
    static real_creat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "creat");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
}

int creat64(const char *pathname, mode_t mode) {
    static real_creat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "creat64");
    if (!real_fn) RESOLVE_REAL(real_fn, "creat");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
}

int stat(const char *pathname, struct stat *statbuf) {
    static real_stat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "stat");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), statbuf);
}

int __xstat(int ver, const char *pathname, struct stat *statbuf) {
    static real_xstat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "__xstat");
    char buf[PATH_MAX];
    return real_fn(ver, neostream_remap_path(pathname, buf, sizeof(buf)), statbuf);
}

int lstat(const char *pathname, struct stat *statbuf) {
    static real_stat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "lstat");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), statbuf);
}

int __lxstat(int ver, const char *pathname, struct stat *statbuf) {
    static real_xstat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "__lxstat");
    char buf[PATH_MAX];
    return real_fn(ver, neostream_remap_path(pathname, buf, sizeof(buf)), statbuf);
}

int fstatat(int dirfd, const char *pathname, struct stat *statbuf, int flags) {
    static real_fstatat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "fstatat");
    char buf[PATH_MAX];
    return real_fn(dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), statbuf, flags);
}

int __fxstatat(int ver, int dirfd, const char *pathname, struct stat *statbuf, int flags) {
    static real_fxstatat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "__fxstatat");
    char buf[PATH_MAX];
    return real_fn(ver, dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), statbuf, flags);
}

int statx(int dirfd, const char *pathname, int flags, unsigned int mask, struct statx *statxbuf) {
    static real_statx_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "statx");
    char buf[PATH_MAX];
    return real_fn(dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), flags, mask, statxbuf);
}

int access(const char *pathname, int mode) {
    static real_access_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "access");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
}

int faccessat(int dirfd, const char *pathname, int mode, int flags) {
    static real_faccessat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "faccessat");
    char buf[PATH_MAX];
    return real_fn(dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), mode, flags);
}

FILE *fopen(const char *pathname, const char *mode) {
    static real_fopen_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "fopen");
    char buf[PATH_MAX];
    FILE *fp = real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
    if (!fp && (errno == EACCES || errno == EPERM)) {
        char fake_buf[PATH_MAX];
        const char *fake = get_proc_fake_path(pathname, fake_buf, sizeof(fake_buf));
        if (fake) fp = real_fn(fake, mode);
    }
    return fp;
}

FILE *fopen64(const char *pathname, const char *mode) {
    static real_fopen_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "fopen64");
    if (!real_fn) RESOLVE_REAL(real_fn, "fopen");
    char buf[PATH_MAX];
    FILE *fp = real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
    if (!fp && (errno == EACCES || errno == EPERM)) {
        char fake_buf[PATH_MAX];
        const char *fake = get_proc_fake_path(pathname, fake_buf, sizeof(fake_buf));
        if (fake) fp = real_fn(fake, mode);
    }
    return fp;
}

FILE *freopen(const char *pathname, const char *mode, FILE *stream) {
    static real_freopen_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "freopen");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode, stream);
}

DIR *opendir(const char *name) {
    static real_opendir_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "opendir");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(name, buf, sizeof(buf)));
}

int mkdir(const char *pathname, mode_t mode) {
    static real_mkdir_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "mkdir");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
}

int mkdirat(int dirfd, const char *pathname, mode_t mode) {
    static real_mkdirat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "mkdirat");
    char buf[PATH_MAX];
    return real_fn(dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), mode);
}

int rmdir(const char *pathname) {
    static real_path_only_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "rmdir");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)));
}

int chdir(const char *path) {
    static real_path_only_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "chdir");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(path, buf, sizeof(buf)));
}

int unlink(const char *pathname) {
    static real_path_only_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "unlink");
    if (neostream_is_xwd_screen_path(pathname) && neostream_xwd_memfd_enabled()) {
        return 0; /* memfd-backed Xvfb screen: nothing exists on disk */
    }
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)));
}

int unlinkat(int dirfd, const char *pathname, int flags) {
    static real_unlinkat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "unlinkat");
    if ((dirfd == AT_FDCWD || pathname[0] == '/') && !(flags & AT_REMOVEDIR) &&
        neostream_is_xwd_screen_path(pathname) && neostream_xwd_memfd_enabled()) {
        return 0; /* memfd-backed Xvfb screen: nothing exists on disk */
    }
    char buf[PATH_MAX];
    return real_fn(dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), flags);
}

int remove(const char *pathname) {
    static real_path_only_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "remove");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)));
}

int rename(const char *oldpath, const char *newpath) {
    static real_two_path_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "rename");
    char b1[PATH_MAX], b2[PATH_MAX];
    return real_fn(
        neostream_remap_path(oldpath, b1, sizeof(b1)),
        neostream_remap_path(newpath, b2, sizeof(b2))
    );
}

int renameat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    static real_renameat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "renameat");
    char b1[PATH_MAX], b2[PATH_MAX];
    return real_fn(
        olddirfd, neostream_remap_path(oldpath, b1, sizeof(b1)),
        newdirfd, neostream_remap_path(newpath, b2, sizeof(b2))
    );
}

int renameat2(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, unsigned int flags) {
    static real_renameat2_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "renameat2");
    char b1[PATH_MAX], b2[PATH_MAX];
    return real_fn(
        olddirfd, neostream_remap_path(oldpath, b1, sizeof(b1)),
        newdirfd, neostream_remap_path(newpath, b2, sizeof(b2)),
        flags
    );
}

int chmod(const char *pathname, mode_t mode) {
    static real_chmod_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "chmod");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(pathname, buf, sizeof(buf)), mode);
}

int fchmodat(int dirfd, const char *pathname, mode_t mode, int flags) {
    static real_fchmodat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "fchmodat");
    char buf[PATH_MAX];
    return real_fn(dirfd, neostream_remap_path(pathname, buf, sizeof(buf)), mode, flags);
}

int chown(const char *pathname, uid_t owner, gid_t group) {
    static real_chown_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "chown");
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int rc = real_fn(mapped, owner, group);
    if (rc < 0 && errno == EPERM && mapped != pathname) return 0;
    return rc;
}

int lchown(const char *pathname, uid_t owner, gid_t group) {
    static real_chown_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "lchown");
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int rc = real_fn(mapped, owner, group);
    if (rc < 0 && errno == EPERM && mapped != pathname) return 0;
    return rc;
}

int fchownat(int dirfd, const char *pathname, uid_t owner, gid_t group, int flags) {
    static real_fchownat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "fchownat");
    char buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, buf, sizeof(buf));
    int rc = real_fn(dirfd, mapped, owner, group, flags);
    if (rc < 0 && errno == EPERM && mapped != pathname) return 0;
    return rc;
}

int symlink(const char *target, const char *linkpath) {
    static real_two_path_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "symlink");
    char b2[PATH_MAX];
    return real_fn(target, neostream_remap_path(linkpath, b2, sizeof(b2)));
}

int symlinkat(const char *target, int newdirfd, const char *linkpath) {
    static real_symlinkat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "symlinkat");
    char b2[PATH_MAX];
    return real_fn(target, newdirfd, neostream_remap_path(linkpath, b2, sizeof(b2)));
}

static int copy_file_excl_fallback(const char *src_path, const char *dst_path) {
    static real_open_fn real_open_sym = NULL;
    RESOLVE_REAL(real_open_sym, "open");
    if (!real_open_sym) { errno = EACCES; return -1; }

    int sfd = real_open_sym(src_path, O_RDONLY | O_CLOEXEC);
    if (sfd < 0) return -1;

    int dfd = real_open_sym(dst_path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
    if (dfd < 0) {
        int saved = errno;
        close(sfd);
        errno = saved;
        return -1;
    }

    char buf[4096];
    ssize_t n;
    while ((n = read(sfd, buf, sizeof(buf))) > 0) {
        ssize_t off = 0;
        while (off < n) {
            ssize_t w = write(dfd, buf + off, (size_t)(n - off));
            if (w <= 0) {
                int saved = errno;
                close(sfd);
                close(dfd);
                unlink(dst_path);
                errno = saved;
                return -1;
            }
            off += w;
        }
    }
    close(sfd);
    close(dfd);
    return 0;
}

int link(const char *oldpath, const char *newpath) {
    static real_two_path_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "link");
    char b1[PATH_MAX], b2[PATH_MAX];
    const char *m1 = neostream_remap_path(oldpath, b1, sizeof(b1));
    const char *m2 = neostream_remap_path(newpath, b2, sizeof(b2));
    int rc = real_fn(m1, m2);
    if (rc < 0 && (errno == EACCES || errno == EPERM)) {
        return copy_file_excl_fallback(m1, m2);
    }
    return rc;
}

int linkat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, int flags) {
    static real_linkat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "linkat");
    char b1[PATH_MAX], b2[PATH_MAX];
    const char *m1 = neostream_remap_path(oldpath, b1, sizeof(b1));
    const char *m2 = neostream_remap_path(newpath, b2, sizeof(b2));
    int rc = real_fn(olddirfd, m1, newdirfd, m2, flags);
    if (rc < 0 && (errno == EACCES || errno == EPERM) && olddirfd == AT_FDCWD && newdirfd == AT_FDCWD) {
        return copy_file_excl_fallback(m1, m2);
    }
    return rc;
}

int truncate(const char *path, off_t length) {
    static real_truncate_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "truncate");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(path, buf, sizeof(buf)), length);
}

int truncate64(const char *path, off_t length) {
    static real_truncate_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "truncate64");
    if (!real_fn) RESOLVE_REAL(real_fn, "truncate");
    char buf[PATH_MAX];
    return real_fn(neostream_remap_path(path, buf, sizeof(buf)), length);
}

ssize_t readlink(const char *pathname, char *buf, size_t bufsiz) {
    static real_readlink_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "readlink");
    if (is_proc_self_exe(pathname)) {
        const char *self_exe = getenv("NEOSTREAM_SELF_EXE");
        if (self_exe && self_exe[0] == '/' && bufsiz > 0) {
            size_t len = strlen(self_exe);
            if (len > bufsiz) len = bufsiz;
            memcpy(buf, self_exe, len);
            return (ssize_t)len;
        }
    }
    char mapped_buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, mapped_buf, sizeof(mapped_buf));
    return real_fn(mapped, buf, bufsiz);
}

ssize_t readlinkat(int dirfd, const char *pathname, char *buf, size_t bufsiz) {
    static real_readlinkat_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "readlinkat");
    if (is_proc_self_exe(pathname)) {
        const char *self_exe = getenv("NEOSTREAM_SELF_EXE");
        if (self_exe && self_exe[0] == '/' && bufsiz > 0) {
            size_t len = strlen(self_exe);
            if (len > bufsiz) len = bufsiz;
            memcpy(buf, self_exe, len);
            return (ssize_t)len;
        }
    }
    char mapped_buf[PATH_MAX];
    const char *mapped = neostream_remap_path(pathname, mapped_buf, sizeof(mapped_buf));
    return real_fn(dirfd, mapped, buf, bufsiz);
}

char *realpath(const char *path, char *resolved_path) {
    static real_realpath_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "realpath");
    char mapped_buf[PATH_MAX];
    const char *mapped = neostream_remap_path(path, mapped_buf, sizeof(mapped_buf));
    return real_fn(mapped, resolved_path);
}

char *canonicalize_file_name(const char *path) {
    static real_canon_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "canonicalize_file_name");
    char mapped_buf[PATH_MAX];
    const char *mapped = neostream_remap_path(path, mapped_buf, sizeof(mapped_buf));
    return real_fn(mapped);
}

void *dlopen(const char *filename, int flags) {
    static real_dlopen_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "dlopen");
    if (filename && filename[0] == '/') {
        char mapped_buf[PATH_MAX];
        const char *mapped = neostream_remap_path(filename, mapped_buf, sizeof(mapped_buf));
        return real_fn(mapped, flags);
    }
    return real_fn(filename, flags);
}

int shm_open(const char *name, int oflag, mode_t mode) {
    static real_open_fn real_open_sym = NULL;
    RESOLVE_REAL(real_open_sym, "open");
    const char *root = get_neostream_root();
    if (!root || !name) {
        errno = EINVAL;
        return -1;
    }
    while (*name == '/') name++;
    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/dev/shm/%s", root, name);
    if (n <= 0 || (size_t)n >= sizeof(path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    return real_open_sym(path, oflag | O_NOFOLLOW | O_CLOEXEC, mode);
}

int shm_unlink(const char *name) {
    static real_path_only_fn real_unlink_sym = NULL;
    RESOLVE_REAL(real_unlink_sym, "unlink");
    const char *root = get_neostream_root();
    if (!root || !name) {
        errno = EINVAL;
        return -1;
    }
    while (*name == '/') name++;
    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/dev/shm/%s", root, name);
    if (n <= 0 || (size_t)n >= sizeof(path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    return real_unlink_sym(path);
}

static int remap_unix_sockop(
    real_sockop_fn real_fn,
    int sockfd,
    const struct sockaddr *addr,
    socklen_t addrlen
) {
    if (addr != NULL && addr->sa_family == AF_UNIX && addrlen > sizeof(sa_family_t)) {
        const struct sockaddr_un *un = (const struct sockaddr_un *)addr;
        /* Abstract namespace sockets start with '\0'; only remap filesystem paths */
        if (un->sun_path[0] == '/') {
            char mapped_buf[PATH_MAX];
            const char *mapped = neostream_remap_path(un->sun_path, mapped_buf, sizeof(mapped_buf));
            if (mapped != un->sun_path) {
                struct sockaddr_un patched;
                memset(&patched, 0, sizeof(patched));
                patched.sun_family = AF_UNIX;
                size_t len = strlen(mapped);
                if (len < sizeof(patched.sun_path)) {
                    memcpy(patched.sun_path, mapped, len + 1);
                    socklen_t new_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);
                    return real_fn(sockfd, (const struct sockaddr *)&patched, new_len);
                }
            }
        }
    }
    return real_fn(sockfd, addr, addrlen);
}

int connect(int sockfd, const struct sockaddr *addr, socklen_t addrlen) {
    static real_sockop_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "connect");
    return remap_unix_sockop(real_fn, sockfd, addr, addrlen);
}

int bind(int sockfd, const struct sockaddr *addr, socklen_t addrlen) {
    static real_sockop_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "bind");
    return remap_unix_sockop(real_fn, sockfd, addr, addrlen);
}

/* =========================================================================
 * Built-in Non-Root DNS Fallback (reads $NEOSTREAM_ROOT/etc/resolv.conf & hosts)
 * ========================================================================= */

typedef int (*real_getaddrinfo_fn)(
    const char *, const char *,
    const struct addrinfo *, struct addrinfo **
);

static const char *map_common_service_port(const char *service) {
    if (!service) return NULL;
    if (strcmp(service, "http") == 0) return "80";
    if (strcmp(service, "https") == 0) return "443";
    if (strcmp(service, "domain") == 0) return "53";
    return service;
}

static bool lookup_neostream_hosts(const char *node, char *ip_out, size_t ip_sz) {
    const char *root = get_neostream_root();
    if (!root || !node) return false;
    char path[PATH_MAX];
    snprintf(path, sizeof(path), "%s/etc/hosts", root);
    static real_fopen_fn real_fopen_sym = NULL;
    RESOLVE_REAL(real_fopen_sym, "fopen");
    if (!real_fopen_sym) return false;
    FILE *fp = real_fopen_sym(path, "r");
    if (!fp) return false;

    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), fp)) {
        char *hash = strchr(line, '#');
        if (hash) *hash = '\0';
        char *saveptr = NULL;
        char *ip = strtok_r(line, " \t\r\n", &saveptr);
        if (!ip) continue;
        for (char *alias = strtok_r(NULL, " \t\r\n", &saveptr); alias; alias = strtok_r(NULL, " \t\r\n", &saveptr)) {
            if (strcasecmp(alias, node) == 0) {
                snprintf(ip_out, ip_sz, "%s", ip);
                found = true;
                break;
            }
        }
        if (found) break;
    }
    fclose(fp);
    return found;
}

static int load_nameservers(char servers[4][64]) {
    int count = 0;
    const char *root = get_neostream_root();
    static real_fopen_fn real_fopen_sym = NULL;
    RESOLVE_REAL(real_fopen_sym, "fopen");
    if (root && real_fopen_sym) {
        char path[PATH_MAX];
        snprintf(path, sizeof(path), "%s/etc/resolv.conf", root);
        FILE *fp = real_fopen_sym(path, "r");
        if (fp) {
            char line[256];
            while (count < 4 && fgets(line, sizeof(line), fp)) {
                char *p = line;
                while (*p == ' ' || *p == '\t') p++;
                if (strncmp(p, "nameserver", 10) == 0 && (p[10] == ' ' || p[10] == '\t')) {
                    p += 10;
                    while (*p == ' ' || *p == '\t') p++;
                    char *end = p;
                    while (*end && *end != ' ' && *end != '\t' && *end != '\r' && *end != '\n' && *end != '#') end++;
                    *end = '\0';
                    struct in_addr test4;
                    if (inet_pton(AF_INET, p, &test4) == 1) {
                        snprintf(servers[count++], 64, "%s", p);
                    }
                }
            }
            fclose(fp);
        }
    }
    if (count == 0) {
        snprintf(servers[count++], 64, "1.1.1.1");
        snprintf(servers[count++], 64, "8.8.8.8");
    }
    return count;
}

static int dns_skip_name(const uint8_t *pkt, size_t pkt_len, size_t offset) {
    size_t pos = offset;
    int jumps = 0;
    while (pos < pkt_len && jumps < 16) {
        uint8_t len = pkt[pos];
        if (len == 0) return (int)(pos + 1);
        if ((len & 0xC0) == 0xC0) {
            if (pos + 1 >= pkt_len) return -1;
            return (int)(pos + 2);
        }
        pos += 1 + len;
        jumps++;
    }
    return -1;
}

static int dns_read_name(const uint8_t *pkt, size_t pkt_len, size_t offset, char *out, size_t out_sz) {
    size_t pos = offset;
    size_t out_pos = 0;
    int jumps = 0;
    while (pos < pkt_len && jumps < 16) {
        uint8_t len = pkt[pos];
        if (len == 0) break;
        if ((len & 0xC0) == 0xC0) {
            if (pos + 1 >= pkt_len) return -1;
            pos = ((size_t)(len & 0x3F) << 8) | pkt[pos + 1];
            jumps++;
            continue;
        }
        pos++;
        if (pos + len > pkt_len) return -1;
        if (out_pos > 0 && out_pos + 1 < out_sz) out[out_pos++] = '.';
        for (uint8_t i = 0; i < len && out_pos + 1 < out_sz; ++i) {
            out[out_pos++] = (char)pkt[pos + i];
        }
        pos += len;
    }
    if (out_pos < out_sz) out[out_pos] = '\0';
    return (int)out_pos;
}

static int dns_udp_query_once(
    const char *nameserver,
    const char *host,
    uint16_t qtype,
    char ips_out[8][INET6_ADDRSTRLEN],
    char cname_out[256]
) {
    uint8_t req[512];
    memset(req, 0, sizeof(req));
    static uint32_t tx_seq = 0x4E53;
    uint16_t txid = (uint16_t)(__atomic_add_fetch(&tx_seq, 1, __ATOMIC_RELAXED) ^ (uint32_t)getpid());
    req[0] = (uint8_t)(txid >> 8);
    req[1] = (uint8_t)(txid & 0xFF);
    req[2] = 0x01; /* RD=1 */
    req[3] = 0x00;
    req[5] = 0x01; /* QDCOUNT=1 */

    size_t pos = 12;
    const char *p = host;
    while (*p) {
        const char *dot = strchr(p, '.');
        size_t llen = dot ? (size_t)(dot - p) : strlen(p);
        if (llen == 0) {
            if (dot) { p = dot + 1; continue; }
            break;
        }
        if (llen > 63 || pos + 1 + llen + 5 >= sizeof(req)) return 0;
        req[pos++] = (uint8_t)llen;
        memcpy(req + pos, p, llen);
        pos += llen;
        if (!dot) break;
        p = dot + 1;
    }
    req[pos++] = 0;
    req[pos++] = (uint8_t)(qtype >> 8);
    req[pos++] = (uint8_t)(qtype & 0xFF);
    req[pos++] = 0x00;
    req[pos++] = 0x01; /* IN */

    int sock = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (sock < 0) return 0;

    struct timeval tv;
    tv.tv_sec = 1;
    tv.tv_usec = 500000;
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_in dst;
    memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    dst.sin_port = htons(53);
    if (inet_pton(AF_INET, nameserver, &dst.sin_addr) != 1) {
        close(sock);
        return 0;
    }

    if (sendto(sock, req, pos, 0, (struct sockaddr *)&dst, sizeof(dst)) < 0) {
        close(sock);
        return 0;
    }

    uint8_t resp[1500];
    ssize_t rlen = recvfrom(sock, resp, sizeof(resp), 0, NULL, NULL);
    close(sock);
    if (rlen < 12) return 0;
    if (resp[0] != req[0] || resp[1] != req[1]) return 0;
    if ((resp[3] & 0x0F) != 0) return 0; /* non-zero RCODE */

    uint16_t qdcount = (uint16_t)((resp[4] << 8) | resp[5]);
    uint16_t ancount = (uint16_t)((resp[6] << 8) | resp[7]);
    size_t off = 12;
    for (uint16_t i = 0; i < qdcount; ++i) {
        int next = dns_skip_name(resp, (size_t)rlen, off);
        if (next < 0 || (size_t)next + 4 > (size_t)rlen) return 0;
        off = (size_t)next + 4;
    }

    int found = 0;
    cname_out[0] = '\0';
    for (uint16_t i = 0; i < ancount && found < 8; ++i) {
        int next = dns_skip_name(resp, (size_t)rlen, off);
        if (next < 0 || (size_t)next + 10 > (size_t)rlen) break;
        off = (size_t)next;
        uint16_t rtype = (uint16_t)((resp[off] << 8) | resp[off + 1]);
        uint16_t rdlen = (uint16_t)((resp[off + 8] << 8) | resp[off + 9]);
        off += 10;
        if (off + rdlen > (size_t)rlen) break;

        if (rtype == 1 && rdlen == 4 && qtype == 1) {
            if (inet_ntop(AF_INET, resp + off, ips_out[found], INET6_ADDRSTRLEN)) {
                found++;
            }
        } else if (rtype == 28 && rdlen == 16 && qtype == 28) {
            if (inet_ntop(AF_INET6, resp + off, ips_out[found], INET6_ADDRSTRLEN)) {
                found++;
            }
        } else if (rtype == 5 && cname_out[0] == '\0') {
            dns_read_name(resp, (size_t)rlen, off, cname_out, 256);
        }
        off += rdlen;
    }
    return found;
}

static int dns_resolve_ips(const char *host, uint16_t qtype, char ips_out[8][INET6_ADDRSTRLEN]) {
    char servers[4][64];
    int n_srv = load_nameservers(servers);
    char current[256];
    snprintf(current, sizeof(current), "%s", host);

    for (int depth = 0; depth < 4; ++depth) {
        char cname[256] = {0};
        for (int s = 0; s < n_srv; ++s) {
            int n = dns_udp_query_once(servers[s], current, qtype, ips_out, cname);
            if (n > 0) return n;
            if (cname[0] != '\0') break;
        }
        if (cname[0] == '\0') break;
        snprintf(current, sizeof(current), "%s", cname);
    }
    return 0;
}

int getaddrinfo(
    const char *node,
    const char *service,
    const struct addrinfo *hints,
    struct addrinfo **res
) {
    static real_getaddrinfo_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "getaddrinfo");

    const char *mapped_svc = map_common_service_port(service);

    /* Fast path: NULL node, numeric host, or localhost */
    if (!node || !node[0] || (hints && (hints->ai_flags & AI_NUMERICHOST))) {
        return real_fn(node, mapped_svc, hints, res);
    }
    struct in_addr a4;
    struct in6_addr a6;
    if (inet_pton(AF_INET, node, &a4) == 1 || inet_pton(AF_INET6, node, &a6) == 1) {
        return real_fn(node, mapped_svc, hints, res);
    }
    if (strcasecmp(node, "localhost") == 0) {
        struct addrinfo num_hints;
        memset(&num_hints, 0, sizeof(num_hints));
        if (hints) num_hints = *hints;
        num_hints.ai_flags |= AI_NUMERICHOST;
        const char *lo = (num_hints.ai_family == AF_INET6) ? "::1" : "127.0.0.1";
        return real_fn(lo, mapped_svc, &num_hints, res);
    }

    /* Check remapped $NEOSTREAM_ROOT/etc/hosts */
    char host_ip[INET6_ADDRSTRLEN];
    if (lookup_neostream_hosts(node, host_ip, sizeof(host_ip))) {
        struct addrinfo num_hints;
        memset(&num_hints, 0, sizeof(num_hints));
        if (hints) num_hints = *hints;
        num_hints.ai_flags |= AI_NUMERICHOST;
        return real_fn(host_ip, mapped_svc, &num_hints, res);
    }

    /* If host /etc/resolv.conf exists (e.g. desktop Linux test), let real glibc try first */
    static real_access_fn real_access_sym = NULL;
    RESOLVE_REAL(real_access_sym, "access");
    if (real_access_sym && real_access_sym("/etc/resolv.conf", R_OK) == 0) {
        int rc = real_fn(node, mapped_svc, hints, res);
        if (rc == 0) return 0;
    }

    /* Direct UDP DNS query using $NEOSTREAM_ROOT/etc/resolv.conf (Zero-proot Android DNS!) */
    int req_family = hints ? hints->ai_family : AF_UNSPEC;
    char ips[8][INET6_ADDRSTRLEN];
    int count = 0;
    if (req_family == AF_INET6) {
        count = dns_resolve_ips(node, 28, ips);
    } else {
        count = dns_resolve_ips(node, 1, ips);
        if (count == 0 && req_family == AF_UNSPEC) {
            count = dns_resolve_ips(node, 28, ips);
        }
    }
    if (count <= 0) {
        return EAI_NONAME;
    }

    struct addrinfo num_hints;
    memset(&num_hints, 0, sizeof(num_hints));
    if (hints) num_hints = *hints;
    num_hints.ai_flags |= AI_NUMERICHOST;
    num_hints.ai_flags &= ~AI_CANONNAME;

    struct addrinfo *head = NULL;
    struct addrinfo *tail = NULL;
    for (int i = 0; i < count; ++i) {
        struct addrinfo *part = NULL;
        if (real_fn(ips[i], mapped_svc, &num_hints, &part) == 0 && part) {
            if (!head) {
                head = part;
                tail = part;
            } else {
                tail->ai_next = part;
            }
            while (tail->ai_next) tail = tail->ai_next;
        }
    }
    if (!head) return EAI_NONAME;
    *res = head;
    return 0;
}

/* =========================================================================
 * Exec / Spawn Trampoline (Dynamic glibc Loader + #! Scripts + Sandbox Disable)
 * ========================================================================= */

typedef int (*real_execve_fn)(const char *, char *const[], char *const[]);
typedef int (*real_posix_spawn_fn)(
    pid_t *, const char *,
    const posix_spawn_file_actions_t *,
    const posix_spawnattr_t *,
    char *const[], char *const[]
);

static bool is_elf_binary(const char *path) {
    static real_open_fn real_open_sym = NULL;
    RESOLVE_REAL(real_open_sym, "open");
    if (!real_open_sym || !path) return false;
    int fd = real_open_sym(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    unsigned char magic[4] = {0};
    ssize_t n = read(fd, magic, sizeof(magic));
    close(fd);
    return n == 4 && magic[0] == 0x7f && magic[1] == 'E' && magic[2] == 'L' && magic[3] == 'F';
}

static bool parse_shebang(const char *path, char *interp_out, size_t interp_sz, char *arg_out, size_t arg_sz) {
    static real_open_fn real_open_sym = NULL;
    RESOLVE_REAL(real_open_sym, "open");
    if (!real_open_sym || !path) return false;
    int fd = real_open_sym(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char line[256];
    ssize_t n = read(fd, line, sizeof(line) - 1);
    close(fd);
    if (n < 3 || line[0] != '#' || line[1] != '!') return false;
    line[n] = '\0';
    char *nl = strpbrk(line, "\r\n");
    if (nl) *nl = '\0';
    char *p = line + 2;
    while (*p == ' ' || *p == '\t') p++;
    if (*p == '\0') return false;
    char *end = p;
    while (*end && *end != ' ' && *end != '\t') end++;
    size_t ilen = (size_t)(end - p);
    if (ilen == 0 || ilen >= interp_sz) return false;
    memcpy(interp_out, p, ilen);
    interp_out[ilen] = '\0';

    arg_out[0] = '\0';
    while (*end == ' ' || *end == '\t') end++;
    if (*end) {
        snprintf(arg_out, arg_sz, "%s", end);
    }
    return true;
}

static bool env_key_matches(const char *entry, const char *key) {
    size_t klen = strlen(key);
    return strncmp(entry, key, klen) == 0 && entry[klen] == '=';
}

static bool env_has_key(char *const envp[], const char *key) {
    if (!envp || !key) return false;
    for (size_t i = 0; envp[i] != NULL; ++i) {
        if (env_key_matches(envp[i], key)) return true;
    }
    return false;
}

static char *make_env_entry(const char *key, const char *val) {
    if (!key || !val) return NULL;
    size_t len = strlen(key) + 1 + strlen(val) + 1;
    char *entry = (char *)malloc(len);
    if (!entry) return NULL;
    snprintf(entry, len, "%s=%s", key, val);
    return entry;
}

/*
 * Builds an augmented envp:
 * - When `trampoline_target != NULL`: ensures LD_PRELOAD, NEOSTREAM_* variables,
 *   NEOSTREAM_SELF_EXE=<trampoline_target>, and Mozilla sandbox-disable flags survive.
 * - When `strip_preload_for_host == true` (e.g. exec of Android /system/bin/...):
 *   removes LD_PRELOAD so Android Bionic linker64 never tries to load glibc shim.
 */
static char **build_propagated_envp(
    char *const envp[],
    const char *trampoline_target,
    bool strip_preload_for_host,
    size_t *out_extra_count,
    char ***out_allocated
) {
    size_t count = 0;
    if (envp) {
        while (envp[count] != NULL) count++;
    }

    static const char *const kForcedEnvKeys[] = {
        "NEOSTREAM_ROOT",
        "NEOSTREAM_LD_SO",
        "NEOSTREAM_LIB_PATH",
        "NEOSTREAM_SHIM_SO",
        "LD_PRELOAD",
        "GLIBC_TUNABLES",
        NULL
    };

    static const char *const kSandboxVars[][2] = {
        {"MOZ_DISABLE_CONTENT_SANDBOX", "1"},
        {"MOZ_DISABLE_GMP_SANDBOX", "1"},
        {"MOZ_DISABLE_RDD_SANDBOX", "1"},
        {"MOZ_DISABLE_UTILITY_SANDBOX", "1"},
        {NULL, NULL}
    };

    size_t max_new = count + 20;
    char **merged = (char **)calloc(max_new, sizeof(char *));
    char **allocs = (char **)calloc(20, sizeof(char *));
    if (!merged || !allocs) {
        free(merged);
        free(allocs);
        return NULL;
    }

    size_t idx = 0;
    size_t alloc_idx = 0;
    for (size_t i = 0; i < count; ++i) {
        if (strip_preload_for_host && env_key_matches(envp[i], "LD_PRELOAD")) {
            continue;
        }
        if (trampoline_target && env_key_matches(envp[i], "NEOSTREAM_SELF_EXE")) {
            continue; /* replaced below with new target */
        }
        merged[idx++] = envp[i];
    }

    if (!strip_preload_for_host) {
        for (size_t i = 0; kForcedEnvKeys[i] != NULL; ++i) {
            if (!env_has_key(envp, kForcedEnvKeys[i])) {
                const char *val = getenv(kForcedEnvKeys[i]);
                if (val && val[0] != '\0') {
                    char *entry = make_env_entry(kForcedEnvKeys[i], val);
                    if (entry) {
                        merged[idx++] = entry;
                        allocs[alloc_idx++] = entry;
                    }
                }
            }
        }

        for (size_t i = 0; kSandboxVars[i][0] != NULL; ++i) {
            if (!env_has_key(envp, kSandboxVars[i][0])) {
                char *entry = make_env_entry(kSandboxVars[i][0], kSandboxVars[i][1]);
                if (entry) {
                    merged[idx++] = entry;
                    allocs[alloc_idx++] = entry;
                }
            }
        }

        if (trampoline_target) {
            char *entry = make_env_entry("NEOSTREAM_SELF_EXE", trampoline_target);
            if (entry) {
                merged[idx++] = entry;
                allocs[alloc_idx++] = entry;
            }
        }
    }

    merged[idx] = NULL;
    *out_extra_count = alloc_idx;
    *out_allocated = allocs;
    return merged;
}

static void free_propagated_envp(char **merged, char **allocs, size_t extra_count) {
    if (allocs) {
        for (size_t i = 0; i < extra_count; ++i) {
            free(allocs[i]);
        }
        free(allocs);
    }
    free(merged);
}

static bool should_trampoline_via_ldso(const char *mapped_target, const char *ld_so) {
    if (!mapped_target || !ld_so || ld_so[0] == '\0') {
        return false;
    }
    if (strcmp(mapped_target, ld_so) == 0) {
        return false;
    }
    const char *root = get_neostream_root();
    if (!root || !has_path_prefix(mapped_target, root)) {
        return false;
    }
    return is_elf_binary(mapped_target);
}

static char **build_ldso_argv(
    const char *ld_so,
    const char *lib_path,
    const char *mapped_target,
    const char *argv0_override,
    char *const argv[]
) {
    size_t argc = 0;
    if (argv) {
        while (argv[argc] != NULL) argc++;
    }

    const char *eff_argv0 = (argv0_override && argv0_override[0]) ? argv0_override :
        ((argc > 0 && argv[0] && argv[0][0]) ? argv[0] : mapped_target);
    bool has_lib_path = (lib_path != NULL && lib_path[0] != '\0');
    size_t prefix_args = has_lib_path ? 6 : 4; /* ld.so --argv0 X [--library-path Y] target */
    size_t tail_args = (argc > 1) ? (argc - 1) : 0;

    char **new_argv = (char **)calloc(prefix_args + tail_args + 1, sizeof(char *));
    if (!new_argv) return NULL;

    size_t idx = 0;
    new_argv[idx++] = (char *)ld_so;
    new_argv[idx++] = (char *)"--argv0";
    new_argv[idx++] = (char *)eff_argv0;
    if (has_lib_path) {
        new_argv[idx++] = (char *)"--library-path";
        new_argv[idx++] = (char *)lib_path;
    }
    new_argv[idx++] = (char *)mapped_target;
    for (size_t i = 1; i < argc; ++i) {
        new_argv[idx++] = argv[i];
    }
    new_argv[idx] = NULL;
    return new_argv;
}

int execve(const char *filename, char *const argv[], char *const envp[]) {
    static real_execve_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "execve");

    char mapped_buf[PATH_MAX];
    const char *mapped = neostream_remap_path(filename, mapped_buf, sizeof(mapped_buf));

    const char *ld_so = getenv("NEOSTREAM_LD_SO");
    const char *lib_path = getenv("NEOSTREAM_LIB_PATH");
    const char *root = get_neostream_root();

    /* Handle #! scripts inside $NEOSTREAM_ROOT */
    char shebang_interp[PATH_MAX];
    char shebang_arg[256];
    char mapped_interp_buf[PATH_MAX];
    if (root && has_path_prefix(mapped, root) && !is_elf_binary(mapped) &&
        parse_shebang(mapped, shebang_interp, sizeof(shebang_interp), shebang_arg, sizeof(shebang_arg))) {
        const char *mapped_interp = neostream_remap_path(shebang_interp, mapped_interp_buf, sizeof(mapped_interp_buf));
        size_t argc = 0;
        char *const *volatile argv_v = argv;
        if (argv_v) while (argv_v[argc]) argc++;
        size_t s_argc = 2 + (shebang_arg[0] ? 1 : 0) + (argc > 1 ? argc - 1 : 0);
        char **s_argv = (char **)calloc(s_argc + 1, sizeof(char *));
        if (s_argv) {
            size_t k = 0;
            s_argv[k++] = (char *)mapped_interp;
            if (shebang_arg[0]) s_argv[k++] = shebang_arg;
            s_argv[k++] = (char *)mapped;
            for (size_t i = 1; i < argc; ++i) s_argv[k++] = argv[i];
            s_argv[k] = NULL;
            int rc = execve(mapped_interp, s_argv, envp);
            int saved = errno;
            free(s_argv);
            errno = saved;
            return rc;
        }
    }

    bool trampoline = should_trampoline_via_ldso(mapped, ld_so);
    bool is_android_host_bin = (strncmp(mapped, "/system/", 8) == 0 || strncmp(mapped, "/vendor/", 8) == 0);

    size_t extra_count = 0;
    char **allocs = NULL;
    char **new_envp = build_propagated_envp(
        envp ? envp : environ,
        trampoline ? mapped : NULL,
        is_android_host_bin,
        &extra_count,
        &allocs
    );
    char *const *effective_envp = new_envp ? (char *const *)new_envp : envp;

    int rc;
    if (trampoline) {
        char **new_argv = build_ldso_argv(ld_so, lib_path, mapped, NULL, argv);
        if (new_argv) {
            rc = real_fn(ld_so, new_argv, effective_envp);
            free(new_argv);
        } else {
            rc = real_fn(mapped, argv, effective_envp);
        }
    } else {
        rc = real_fn(mapped, argv, effective_envp);
    }

    int saved_errno = errno;
    free_propagated_envp(new_envp, allocs, extra_count);
    errno = saved_errno;
    return rc;
}

int execv(const char *pathname, char *const argv[]) {
    return execve(pathname, argv, environ);
}

int execl(const char *pathname, const char *arg, ...) {
    va_list ap;
    size_t cap = 16;
    char **argv = (char **)malloc(cap * sizeof(char *));
    if (!argv) { errno = ENOMEM; return -1; }
    size_t n = 0;
    argv[n++] = (char *)arg;
    const char *volatile arg_v = arg;
    va_start(ap, arg);
    while (arg_v != NULL) {
        const char *next = va_arg(ap, const char *);
        if (n + 1 >= cap) {
            cap *= 2;
            char **tmp = (char **)realloc(argv, cap * sizeof(char *));
            if (!tmp) { va_end(ap); free(argv); errno = ENOMEM; return -1; }
            argv = tmp;
        }
        argv[n++] = (char *)next;
        if (next == NULL) break;
    }
    va_end(ap);
    int rc = execve(pathname, argv, environ);
    int saved = errno;
    free(argv);
    errno = saved;
    return rc;
}

int execle(const char *pathname, const char *arg, ...) {
    va_list ap;
    size_t cap = 16;
    char **argv = (char **)malloc(cap * sizeof(char *));
    if (!argv) { errno = ENOMEM; return -1; }
    size_t n = 0;
    argv[n++] = (char *)arg;
    const char *volatile arg_v = arg;
    va_start(ap, arg);
    while (arg_v != NULL) {
        const char *next = va_arg(ap, const char *);
        if (n + 1 >= cap) {
            cap *= 2;
            char **tmp = (char **)realloc(argv, cap * sizeof(char *));
            if (!tmp) { va_end(ap); free(argv); errno = ENOMEM; return -1; }
            argv = tmp;
        }
        argv[n++] = (char *)next;
        if (next == NULL) break;
    }
    char *const *envp = va_arg(ap, char *const *);
    va_end(ap);
    int rc = execve(pathname, argv, envp);
    int saved = errno;
    free(argv);
    errno = saved;
    return rc;
}

static int execvpe_impl(const char *file, char *const argv[], char *const envp[]);

int execlp(const char *file, const char *arg, ...) {
    va_list ap;
    size_t cap = 16;
    char **argv = (char **)malloc(cap * sizeof(char *));
    if (!argv) { errno = ENOMEM; return -1; }
    size_t n = 0;
    argv[n++] = (char *)arg;
    const char *volatile arg_v = arg;
    va_start(ap, arg);
    while (arg_v != NULL) {
        const char *next = va_arg(ap, const char *);
        if (n + 1 >= cap) {
            cap *= 2;
            char **tmp = (char **)realloc(argv, cap * sizeof(char *));
            if (!tmp) { va_end(ap); free(argv); errno = ENOMEM; return -1; }
            argv = tmp;
        }
        argv[n++] = (char *)next;
        if (next == NULL) break;
    }
    va_end(ap);
    int rc = execvpe_impl(file, argv, environ);
    int saved = errno;
    free(argv);
    errno = saved;
    return rc;
}

static int execvpe_impl(const char *file, char *const argv[], char *const envp[]) {
    const char *volatile file_ptr = file;
    if (file_ptr == NULL) {
        errno = EINVAL;
        return -1;
    }
    if (strchr(file, '/') != NULL) {
        return execve(file, argv, envp);
    }
    const char *path_env = getenv("PATH");
    if (!path_env || path_env[0] == '\0') {
        path_env = "/usr/bin:/bin";
    }
    char *copy = strdup(path_env);
    if (!copy) {
        errno = ENOMEM;
        return -1;
    }
    char *saveptr = NULL;
    for (char *dir = strtok_r(copy, ":", &saveptr); dir != NULL; dir = strtok_r(NULL, ":", &saveptr)) {
        char candidate[PATH_MAX];
        snprintf(candidate, sizeof(candidate), "%s/%s", dir, file);
        char mapped_buf[PATH_MAX];
        const char *mapped = neostream_remap_path(candidate, mapped_buf, sizeof(mapped_buf));
        if (access(mapped, X_OK) == 0) {
            free(copy);
            return execve(mapped, argv, envp);
        }
    }
    free(copy);
    errno = ENOENT;
    return -1;
}

int execvp(const char *file, char *const argv[]) {
    return execvpe_impl(file, argv, environ);
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
    return execvpe_impl(file, argv, envp);
}

int posix_spawn(
    pid_t *pid,
    const char *path,
    const posix_spawn_file_actions_t *file_actions,
    const posix_spawnattr_t *attrp,
    char *const argv[],
    char *const envp[]
) {
    static real_posix_spawn_fn real_fn = NULL;
    RESOLVE_REAL(real_fn, "posix_spawn");

    char mapped_buf[PATH_MAX];
    const char *mapped = neostream_remap_path(path, mapped_buf, sizeof(mapped_buf));

    const char *ld_so = getenv("NEOSTREAM_LD_SO");
    const char *lib_path = getenv("NEOSTREAM_LIB_PATH");
    bool trampoline = should_trampoline_via_ldso(mapped, ld_so);
    bool is_android_host_bin = (strncmp(mapped, "/system/", 8) == 0 || strncmp(mapped, "/vendor/", 8) == 0);

    size_t extra_count = 0;
    char **allocs = NULL;
    char **new_envp = build_propagated_envp(
        envp ? envp : environ,
        trampoline ? mapped : NULL,
        is_android_host_bin,
        &extra_count,
        &allocs
    );
    char *const *effective_envp = new_envp ? (char *const *)new_envp : envp;

    int rc;
    if (trampoline) {
        char **new_argv = build_ldso_argv(ld_so, lib_path, mapped, NULL, argv);
        if (new_argv) {
            rc = real_fn(pid, ld_so, file_actions, attrp, new_argv, effective_envp);
            free(new_argv);
        } else {
            rc = real_fn(pid, mapped, file_actions, attrp, argv, effective_envp);
        }
    } else {
        rc = real_fn(pid, mapped, file_actions, attrp, argv, effective_envp);
    }

    free_propagated_envp(new_envp, allocs, extra_count);
    return rc;
}

int posix_spawnp(
    pid_t *pid,
    const char *file,
    const posix_spawn_file_actions_t *file_actions,
    const posix_spawnattr_t *attrp,
    char *const argv[],
    char *const envp[]
) {
    const char *volatile file_v = file;
    if (!file_v) return EINVAL;
    if (strchr(file, '/') != NULL) {
        return posix_spawn(pid, file, file_actions, attrp, argv, envp);
    }
    const char *path_env = getenv("PATH");
    if (!path_env || path_env[0] == '\0') path_env = "/usr/bin:/bin";
    char *copy = strdup(path_env);
    if (!copy) return ENOMEM;
    char *saveptr = NULL;
    for (char *dir = strtok_r(copy, ":", &saveptr); dir != NULL; dir = strtok_r(NULL, ":", &saveptr)) {
        char candidate[PATH_MAX];
        snprintf(candidate, sizeof(candidate), "%s/%s", dir, file);
        char mapped_buf[PATH_MAX];
        const char *mapped = neostream_remap_path(candidate, mapped_buf, sizeof(mapped_buf));
        if (access(mapped, X_OK) == 0) {
            free(copy);
            return posix_spawn(pid, mapped, file_actions, attrp, argv, envp);
        }
    }
    free(copy);
    return ENOENT;
}
