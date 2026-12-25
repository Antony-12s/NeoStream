/*
 * NeoStream Zero-TCP X11 SHM Framebuffer + Direct Input Bridge (neostream_x11bridge)
 *
 * Replaces Xvnc + Matchbox WM + xdotool completely:
 *  - Connects to headless Xvfb over local AF_UNIX X11 socket (Zero TCP).
 *  - Reads Xvfb's mmap-backed XWD framebuffer. Xvfb runs with -fbdir, but libneostream_shim.so
 *    (NEOSTREAM_XWD_MEMFD=1 in the Xvfb env) turns "Xvfb_screen0" into a RAM-only memfd; the bridge
 *    re-opens that memfd through /proc/<xvfb>/fd (same UID) -> no framebuffer bytes hit /data flash.
 *  - Blits BGRX -> ARGB_8888 (RGBA byte order) into its own RAM-only memfd "neostream_fb0"
 *    (NSHM header v1). The app receives that fd over the input socket ({"cmd":"fb_fd"} -> SCM_RIGHTS).
 *  - Tear-free capture: XGrabServer + round-trip freezes Xvfb (no client PutImage can land) while the
 *    XDamage bounding box is copied, then XUngrabServer + XFlush immediately (P1-1 seqlock kept).
 *  - Uses XDamage for event-driven low-CPU capture (up to 60 FPS).
 *  - Listens on AF_UNIX socket $NEOSTREAM_ROOT/tmp/neostream_input.sock for direct
 *    mousedown/mousemove/mouseup/scroll/key/text/history_back/reload/viewport commands
 *    and dispatches them via XTest with sub-millisecond latency.
 *  - Auto-maximizes Firefox kiosk windows to fill (0, 0, W, H) and hides X11 cursor via XFixes.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <arm_neon.h>
#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/keysym.h>
#include <X11/extensions/XTest.h>
#include <X11/extensions/Xdamage.h>
#include <X11/extensions/Xfixes.h>

#define SHM_MAGIC        0x4E53484Du /* "NSHM" */
#define SHM_HEADER_BYTES 48u
#define MAX_CLIENTS      8
#define LINE_BUF_SIZE    4096

typedef struct {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t seq;
    uint64_t timestamp_ms;
    uint32_t left, top, right, bottom; /* relative to previous published frame */
} NeoShmHeader;

_Static_assert(sizeof(NeoShmHeader) == SHM_HEADER_BYTES, "NeoShmHeader must be 48 bytes");

typedef struct {
    int fd;
    char buf[LINE_BUF_SIZE];
    size_t len;
} InputClient;

static volatile sig_atomic_t g_running = 1;
/* false while PlayerActivity is stopped (background): no XWD -> SHM blits, no heartbeat. */
static bool g_capture_enabled = true;

static void handle_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static uint64_t now_mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static uint64_t now_mono_ms(void) {
    return now_mono_ns() / 1000000ULL;
}

static uint64_t frame_interval_ns = 33333333ULL;
#define HEARTBEAT_INTERVAL_NS 1000000000ULL /* 1000 ms idle heartbeat (P1-12: was 350 ms) */

static uint32_t read_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static int x_error_handler(Display *dpy, XErrorEvent *err) {
    (void)dpy;
    (void)err;
    return 0; /* Never abort on transient X11 window-destroyed races */
}

/* Simple JSON value extractors for flat command lines */
static bool json_get_string(const char *json, const char *key, char *out, size_t out_sz) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\":\"", key);
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += strlen(pat);
    size_t i = 0;
    while (*p && *p != '"' && i + 1 < out_sz) {
        if (*p == '\\' && p[1]) {
            p++;
            if (*p == 'n') out[i++] = '\n';
            else if (*p == 'r') out[i++] = '\r';
            else if (*p == 't') out[i++] = '\t';
            else out[i++] = *p;
        } else {
            out[i++] = *p;
        }
        p++;
    }
    out[i] = '\0';
    return true;
}

static bool json_get_double(const char *json, const char *key, double *out) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\":", key);
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += strlen(pat);
    while (*p == ' ') p++;
    char *end = NULL;
    double v = strtod(p, &end);
    if (end == p) return false;
    *out = v;
    return true;
}

static void maximize_all_top_windows(Display *dpy, Window root, int w, int h) {
    Window r_ret, p_ret;
    Window *children = NULL;
    unsigned int nchildren = 0;
    if (!XQueryTree(dpy, root, &r_ret, &p_ret, &children, &nchildren)) return;
    for (unsigned int i = 0; i < nchildren; ++i) {
        XWindowAttributes attr;
        if (XGetWindowAttributes(dpy, children[i], &attr) &&
            attr.map_state == IsViewable && !attr.override_redirect) {
            if (attr.x != 0 || attr.y != 0 || attr.width != w || attr.height != h) {
                XMoveResizeWindow(dpy, children[i], 0, 0, (unsigned int)w, (unsigned int)h);
                XRaiseWindow(dpy, children[i]);
                XSetInputFocus(dpy, children[i], RevertToPointerRoot, CurrentTime);
            }
        }
    }
    if (children) XFree(children);
}

static void hide_x11_cursor(Display *dpy, Window root) {
    int ev_base = 0, err_base = 0;
    if (XFixesQueryExtension(dpy, &ev_base, &err_base)) {
        XFixesHideCursor(dpy, root);
    }
    char zero = 0;
    Pixmap blank = XCreateBitmapFromData(dpy, root, &zero, 1, 1);
    if (blank != None) {
        XColor black;
        memset(&black, 0, sizeof(black));
        Cursor cur = XCreatePixmapCursor(dpy, blank, blank, &black, &black, 0, 0);
        XDefineCursor(dpy, root, cur);
        XFreeCursor(dpy, cur);
        XFreePixmap(dpy, blank);
    }
}

static void send_keysym(Display *dpy, KeySym ks, bool with_shift, bool with_ctrl, bool with_alt) {
    KeyCode shift_kc = XKeysymToKeycode(dpy, XK_Shift_L);
    KeyCode ctrl_kc = XKeysymToKeycode(dpy, XK_Control_L);
    KeyCode alt_kc = XKeysymToKeycode(dpy, XK_Alt_L);
    KeyCode kc = XKeysymToKeycode(dpy, ks);

    /* Dynamically map unmapped Unicode / special KeySyms into an unused spare keycode */
    bool temp_mapped = false;
    if (kc == 0 && ks != NoSymbol) {
        int min_kc = 0, max_kc = 0;
        XDisplayKeycodes(dpy, &min_kc, &max_kc);
        KeyCode spare = (KeyCode)(max_kc - 1);
        KeySym map_syms[2] = {ks, ks};
        XChangeKeyboardMapping(dpy, spare, 2, map_syms, 1);
        XSync(dpy, False);
        kc = spare;
        temp_mapped = true;
    }
    if (kc == 0) return;

    if (with_ctrl && ctrl_kc) XTestFakeKeyEvent(dpy, ctrl_kc, True, CurrentTime);
    if (with_alt && alt_kc) XTestFakeKeyEvent(dpy, alt_kc, True, CurrentTime);
    if (with_shift && shift_kc) XTestFakeKeyEvent(dpy, shift_kc, True, CurrentTime);

    XTestFakeKeyEvent(dpy, kc, True, CurrentTime);
    XTestFakeKeyEvent(dpy, kc, False, CurrentTime);

    if (with_shift && shift_kc) XTestFakeKeyEvent(dpy, shift_kc, False, CurrentTime);
    if (with_alt && alt_kc) XTestFakeKeyEvent(dpy, alt_kc, False, CurrentTime);
    if (with_ctrl && ctrl_kc) XTestFakeKeyEvent(dpy, ctrl_kc, False, CurrentTime);
    XFlush(dpy);
    if (temp_mapped) {
        /* Spare keycode is re-mapped for every Unicode (Thai) code point: wait until the X server and
         * the client have consumed the key press before the keycode is re-used for the next code point,
         * otherwise a late MappingNotify can turn two different letters into the same / doubled glyph. */
        XSync(dpy, False);
        usleep(6000);
    }
}

/* Window-geometry guard: a viewable top-level window must always be (0,0,vp_w,vp_h). */
static bool enforce_window_geometry(Display *dpy, Window w, int vp_w, int vp_h) {
    XWindowAttributes attr;
    if (!XGetWindowAttributes(dpy, w, &attr)) return false;
    if (attr.map_state != IsViewable || attr.override_redirect) return false;
    if (attr.x == 0 && attr.y == 0 && attr.width == vp_w && attr.height == vp_h) return false;
    XMoveResizeWindow(dpy, w, 0, 0, (unsigned int)vp_w, (unsigned int)vp_h);
    XFlush(dpy);
    return true;
}

static void send_utf8_text(Display *dpy, const char *utf8) {
    const unsigned char *p = (const unsigned char *)utf8;
    while (*p) {
        uint32_t cp = 0;
        if (*p < 0x80) {
            cp = *p++;
        } else if ((*p & 0xE0) == 0xC0 && p[1]) {
            cp = ((uint32_t)(p[0] & 0x1F) << 6) | (p[1] & 0x3F);
            p += 2;
        } else if ((*p & 0xF0) == 0xE0 && p[1] && p[2]) {
            cp = ((uint32_t)(p[0] & 0x0F) << 12) | ((uint32_t)(p[1] & 0x3F) << 6) | (p[2] & 0x3F);
            p += 3;
        } else if ((*p & 0xF8) == 0xF0 && p[1] && p[2] && p[3]) {
            cp = ((uint32_t)(p[0] & 0x07) << 18) | ((uint32_t)(p[1] & 0x3F) << 12) |
                 ((uint32_t)(p[2] & 0x3F) << 6) | (p[3] & 0x3F);
            p += 4;
        } else {
            p++;
            continue;
        }

        if (cp == '\n' || cp == '\r') {
            send_keysym(dpy, XK_Return, false, false, false);
        } else if (cp == '\b' || cp == 0x7F) {
            send_keysym(dpy, XK_BackSpace, false, false, false);
        } else if (cp == '\t') {
            send_keysym(dpy, XK_Tab, false, false, false);
        } else if (cp >= 0x20 && cp < 0x7F) {
            KeySym ks = (KeySym)cp;
            KeyCode kc = XKeysymToKeycode(dpy, ks);
            bool need_shift = false;
            if (kc != 0) {
                int syms_per_kc = 0;
                KeySym *syms = XGetKeyboardMapping(dpy, kc, 1, &syms_per_kc);
                if (syms) {
                    if (syms_per_kc >= 2 && syms[0] != ks && syms[1] == ks) {
                        need_shift = true;
                    }
                    XFree(syms);
                }
            }
            send_keysym(dpy, ks, need_shift, false, false);
        } else if (cp >= 0x80) {
            /* Standard X11 Unicode KeySym: 0x01000000 | codepoint (supports Thai UTF-8!) */
            send_keysym(dpy, (KeySym)(0x01000000u | cp), false, false, false);
        }
    }
}

/* Modifiers for the "key" command: "mods":"ctrl+alt+shift" (any order / separator) and/or "ctrl":1 ... */
static void parse_key_modifiers(const char *line, bool *ctrl, bool *alt, bool *shift) {
    char mods[64] = {0};
    if (json_get_string(line, "mods", mods, sizeof(mods))) {
        for (char *p = mods; *p; ++p) *p = (char)tolower((unsigned char)*p);
        if (strstr(mods, "ctrl") || strstr(mods, "control")) *ctrl = true;
        if (strstr(mods, "alt")) *alt = true;
        if (strstr(mods, "shift")) *shift = true;
    }
    double v = 0.0;
    if (json_get_double(line, "ctrl", &v) && v >= 0.5) *ctrl = true;
    v = 0.0;
    if (json_get_double(line, "alt", &v) && v >= 0.5) *alt = true;
    v = 0.0;
    if (json_get_double(line, "shift", &v) && v >= 0.5) *shift = true;
}

/* Named keys + single ASCII letters / digits / punctuation (letters always sent as lower-case keysyms;
 * use "shift" for the upper-case variant, e.g. Ctrl+Alt+Shift+D). */
static KeySym keysym_from_name(const char *name) {
    static const struct { const char *name; KeySym ks; } table[] = {
        {"Backspace", XK_BackSpace}, {"Enter", XK_Return}, {"Escape", XK_Escape}, {"Space", XK_space},
        {"Left", XK_Left}, {"Right", XK_Right}, {"Up", XK_Up}, {"Down", XK_Down},
        {"Tab", XK_Tab}, {"Delete", XK_Delete}, {"Home", XK_Home}, {"End", XK_End},
        {"PageUp", XK_Prior}, {"PageDown", XK_Next},
    };
    for (size_t i = 0; i < sizeof(table) / sizeof(table[0]); ++i) {
        if (strcmp(name, table[i].name) == 0) return table[i].ks;
    }
    if ((name[0] == 'F' || name[0] == 'f') && isdigit((unsigned char)name[1])) {
        int n = atoi(name + 1);
        if (n >= 1 && n <= 12) return (KeySym)(XK_F1 + (unsigned long)(n - 1));
    }
    if (name[0] != '\0' && name[1] == '\0') {
        unsigned char c = (unsigned char)name[0];
        if (c >= 0x20 && c < 0x7F) return (KeySym)tolower(c);
    }
    return NoSymbol;
}

static void handle_command_line(
    Display *dpy,
    Window root,
    int canvas_w,
    int canvas_h,
    int *vp_w,
    int *vp_h,
    bool *button1_down,
    bool *force_capture,
    const char *line
) {
    char type[64] = {0};
    char cmd[64] = {0};
    int cur_w = *vp_w;
    int cur_h = *vp_h;

    if (json_get_string(line, "type", type, sizeof(type))) {
        double nx = 0.0, ny = 0.0;
        json_get_double(line, "nx", &nx);
        json_get_double(line, "ny", &ny);
        if (nx < 0.0) nx = 0.0;
        if (nx > 1.0) nx = 1.0;
        if (ny < 0.0) ny = 0.0;
        if (ny > 1.0) ny = 1.0;
        int x = (int)(nx * (cur_w - 1));
        int y = (int)(ny * (cur_h - 1));

        if (strcmp(type, "tap") == 0) {
            XTestFakeMotionEvent(dpy, -1, x, y, CurrentTime);
            XTestFakeButtonEvent(dpy, 1, True, CurrentTime);
            XTestFakeButtonEvent(dpy, 1, False, CurrentTime);
            *button1_down = false;
            XFlush(dpy);
        } else if (strcmp(type, "mousedown") == 0) {
            XTestFakeMotionEvent(dpy, -1, x, y, CurrentTime);
            XTestFakeButtonEvent(dpy, 1, True, CurrentTime);
            *button1_down = true;
            XFlush(dpy);
        } else if (strcmp(type, "mousemove") == 0) {
            XTestFakeMotionEvent(dpy, -1, x, y, CurrentTime);
            XFlush(dpy);
        } else if (strcmp(type, "mouseup") == 0) {
            XTestFakeMotionEvent(dpy, -1, x, y, CurrentTime);
            if (*button1_down) {
                XTestFakeButtonEvent(dpy, 1, False, CurrentTime);
                *button1_down = false;
            }
            XFlush(dpy);
        } else if (strcmp(type, "cancel") == 0) {
            if (*button1_down) {
                XTestFakeButtonEvent(dpy, 1, False, CurrentTime);
                *button1_down = false;
                XFlush(dpy);
            }
        }
        return;
    }

    if (json_get_string(line, "cmd", cmd, sizeof(cmd))) {
        if (strcmp(cmd, "history_back") == 0) {
            send_keysym(dpy, XK_Left, false, false, true);
        } else if (strcmp(cmd, "reload") == 0) {
            send_keysym(dpy, XK_r, false, true, false);
        } else if (strcmp(cmd, "seek_by") == 0) {
            double delta = 0.0;
            if (json_get_double(line, "delta", &delta)) {
                send_keysym(dpy, (delta < 0.0) ? XK_Left : XK_Right, false, false, false);
            }
        } else if (strcmp(cmd, "set_paused") == 0) {
            send_keysym(dpy, XK_space, false, false, false);
        } else if (strcmp(cmd, "ui_scale") == 0) {
            double pct = 100.0;
            json_get_double(line, "percent", &pct);
            send_keysym(dpy, XK_0, false, true, false);
            if (pct >= 145.0) {
                for (int i = 0; i < 4; ++i) send_keysym(dpy, XK_equal, false, true, false);
            } else if (pct >= 120.0) {
                for (int i = 0; i < 2; ++i) send_keysym(dpy, XK_equal, false, true, false);
            } else if (pct <= 85.0) {
                send_keysym(dpy, XK_minus, false, true, false);
            }
        } else if (strcmp(cmd, "resize") == 0) {
            double dw = (double)cur_w, dh = (double)cur_h;
            json_get_double(line, "w", &dw);
            json_get_double(line, "h", &dh);
            int nw = ((int)dw) & ~1;
            int nh = ((int)dh) & ~1;
            if (nw < 320) nw = 320;
            if (nh < 320) nh = 320;
            if (nw > canvas_w) nw = canvas_w;
            if (nh > canvas_h) nh = canvas_h;
            if (nw != *vp_w || nh != *vp_h) {
                *vp_w = nw;
                *vp_h = nh;
                maximize_all_top_windows(dpy, root, *vp_w, *vp_h);
                XFlush(dpy);
                *force_capture = true;
                fprintf(stderr, "[neostream_x11bridge] RESIZE -> %dx%d (canvas=%dx%d)\n",
                        *vp_w, *vp_h, canvas_w, canvas_h);
                fflush(stderr);
            }
        } else if (strcmp(cmd, "frame_limit") == 0) {
            double fps = 30.0;
            if (json_get_double(line, "fps", &fps))
                frame_interval_ns = (fps == 20 || fps == 24 || fps == 25 || fps == 30 || fps == 50 || fps == 60)
                    ? 1000000000ULL / (unsigned)fps : 33333333ULL;
        } else if (strcmp(cmd, "capture") == 0) {
            /* Lifecycle: {"cmd":"capture","enabled":0|1}. Input/commands keep flowing while off. */
            double en = 1.0;
            json_get_double(line, "enabled", &en);
            bool want = en >= 0.5;
            if (want != g_capture_enabled) {
                g_capture_enabled = want;
                if (want) *force_capture = true;
                fprintf(stderr, "[neostream_x11bridge] CAPTURE -> %s\n", want ? "on" : "off");
                fflush(stderr);
            }
        } else if (strcmp(cmd, "mobile_ui") == 0) {
            /* Zero-TCP toggle of the Responsive Mobile-Touch CSS: Ctrl+Alt+M handled by content.js */
            send_keysym(dpy, XK_m, false, true, true);
        } else if (strcmp(cmd, "edit") == 0) {
            /* Atomic IME edit: N x BackSpace then UTF-8 suffix (Composing-Text Diffing result) */
            double bs = 0.0;
            json_get_double(line, "bs", &bs);
            int nbs = (int)bs;
            if (nbs > 64) nbs = 64;
            for (int i = 0; i < nbs; ++i) send_keysym(dpy, XK_BackSpace, false, false, false);
            char text[1024] = {0};
            if (json_get_string(line, "text", text, sizeof(text)) && text[0] != '\0') {
                send_utf8_text(dpy, text);
            }
        } else if (strcmp(cmd, "text") == 0) {
            char text[1024] = {0};
            if (json_get_string(line, "text", text, sizeof(text))) {
                send_utf8_text(dpy, text);
            }
        } else if (strcmp(cmd, "key") == 0) {
            /* {"cmd":"key","name":"D","mods":"ctrl+alt+shift"} or {"cmd":"key","name":"s","ctrl":1,"alt":1,"shift":1} */
            char keyname[64] = {0};
            if (json_get_string(line, "name", keyname, sizeof(keyname))) {
                bool m_ctrl = false, m_alt = false, m_shift = false;
                parse_key_modifiers(line, &m_ctrl, &m_alt, &m_shift);
                KeySym ks = keysym_from_name(keyname);
                if (ks != NoSymbol) send_keysym(dpy, ks, m_shift, m_ctrl, m_alt);
            }
        } else if (strcmp(cmd, "scroll") == 0) {
            double nx = 0.5, ny = 0.5, dx = 0.0, dy = 0.0;
            json_get_double(line, "nx", &nx);
            json_get_double(line, "ny", &ny);
            json_get_double(line, "dx", &dx);
            json_get_double(line, "dy", &dy);
            if (nx < 0.0) nx = 0.0;
            if (nx > 1.0) nx = 1.0;
            if (ny < 0.0) ny = 0.0;
            if (ny > 1.0) ny = 1.0;
            int x = (int)(nx * (cur_w - 1));
            int y = (int)(ny * (cur_h - 1));
            XTestFakeMotionEvent(dpy, -1, x, y, CurrentTime);

            int iy = (int)dy;
            if (iy != 0) {
                unsigned int btn = (iy > 0) ? 4u : 5u;
                int count = (iy > 0) ? iy : -iy;
                if (count > 12) count = 12;
                for (int i = 0; i < count; ++i) {
                    XTestFakeButtonEvent(dpy, btn, True, CurrentTime);
                    XTestFakeButtonEvent(dpy, btn, False, CurrentTime);
                }
            }
            int ix = (int)dx;
            if (ix != 0) {
                unsigned int btn = (ix > 0) ? 6u : 7u;
                int count = (ix > 0) ? ix : -ix;
                if (count > 12) count = 12;
                for (int i = 0; i < count; ++i) {
                    XTestFakeButtonEvent(dpy, btn, True, CurrentTime);
                    XTestFakeButtonEvent(dpy, btn, False, CurrentTime);
                }
            }
            XFlush(dpy);
        } else if (strcmp(cmd, "maximize") == 0) {
            maximize_all_top_windows(dpy, root, *vp_w, *vp_h);
        }
    }
}

static int create_unix_server(const char *sock_path) {
    unlink(sock_path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        close(fd);
        return -1;
    }
    strcpy(addr.sun_path, sock_path);
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(sock_path) + 1);
    if (bind(fd, (struct sockaddr *)&addr, len) < 0) {
        close(fd);
        return -1;
    }
    chmod(sock_path, 0660);
    if (listen(fd, 8) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

typedef struct {
    int fd;
    uint8_t *map;
    size_t map_size;
    int width;
    int height;
    uint32_t seq;
    int history[2][4];
} OutShm;

/* RAM-only anonymous file (tmpfs-backed, never written to /data). Raw syscall: no glibc 2.27 symbol needed. */
static int neo_memfd_create(const char *name) {
#ifdef SYS_memfd_create
    return (int)syscall(SYS_memfd_create, name, 1u /* MFD_CLOEXEC */);
#else
    (void)name;
    errno = ENOSYS;
    return -1;
#endif
}

static bool init_out_shm(OutShm *out, int w, int h) {
    size_t sz = SHM_HEADER_BYTES + (size_t)w * (size_t)h * 12u;
    int fd = neo_memfd_create("neostream_fb0");
    if (fd < 0) return false;
    if (ftruncate(fd, (off_t)sz) < 0) {
        close(fd);
        return false;
    }
    uint8_t *m = (uint8_t *)mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) {
        close(fd);
        return false;
    }
    NeoShmHeader *hdr = (NeoShmHeader *)m;
    hdr->magic = SHM_MAGIC;
    hdr->version = 3;
    memset(out->history, 0, sizeof(out->history));
    hdr->width = (uint32_t)w;
    hdr->height = (uint32_t)h;
    hdr->stride = (uint32_t)(w * 4);
    hdr->seq = 0;
    __atomic_store_n(&hdr->timestamp_ms, now_mono_ms(), __ATOMIC_RELEASE);

    out->fd = fd;
    out->map = m;
    out->map_size = sz;
    out->width = w;
    out->height = h;
    out->seq = 0;
    return true;
}

/* Send the output memfd to the app: one reply line + SCM_RIGHTS ancillary fd (android.net.LocalSocket). */
static bool send_fd_reply(int sock, int fd_to_send, const char *msg) {
    struct iovec iov;
    iov.iov_base = (void *)msg;
    iov.iov_len = strlen(msg);
    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } u;
    memset(&u, 0, sizeof(u));
    struct msghdr mh;
    memset(&mh, 0, sizeof(mh));
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    mh.msg_control = u.buf;
    mh.msg_controllen = sizeof(u.buf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd_to_send, sizeof(int));
    for (int tries = 0; tries < 50; ++tries) {
        ssize_t n = sendmsg(sock, &mh, MSG_NOSIGNAL);
        if (n >= 0) return true;
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
            usleep(1000);
            continue;
        }
        return false;
    }
    return false;
}

/* Convert a BGRX (X11 little-endian 0x00RRGGBB) rectangle -> RGBA byte order (Android ARGB_8888) */
static inline void blit_bgrx_rect_to_rgba(
    uint32_t * __restrict dst_base,
    int dst_stride_px,
    const uint8_t * __restrict src_base,
    int src_stride,
    int x0,
    int y0,
    int w,
    int h
) {
    for (int y = y0; y < y0 + h; ++y) {
        const uint32_t *src = (const uint32_t *)(src_base + (size_t)y * (size_t)src_stride) + x0;
        uint32_t *row = dst_base + (size_t)y * (size_t)dst_stride_px + x0;
        // Little-endian B,G,R,X -> X,R,G,B -> R,G,B,255. No reads beyond damage bounds.
        const uint32x4_t opaque = vdupq_n_u32(0xff000000u);
        int x = 0;
        for (; x + 4 <= w; x += 4) {
            uint8x16_t rev = vrev32q_u8(vreinterpretq_u8_u32(vld1q_u32(src + x)));
            vst1q_u32(row + x, vsriq_n_u32(opaque, vreinterpretq_u32_u8(rev), 8));
        }
        for (; x < w; ++x) {
            uint32_t p = src[x];
            row[x] = 0xFF000000u | ((p & 0x000000FFu) << 16) | (p & 0x0000FF00u) | ((p & 0x00FF0000u) >> 16);
        }
    }
}

typedef struct {
    int fd;
    const uint8_t *map;
    size_t map_size;
    size_t pixel_offset;
    int width;
    int height;
    int stride;
} XwdFb;

/* XWD source of the current mapping (reported in the log / GRAB_STATS). */
static const char *g_xwd_source = "none";

/* Maps an already-open XWD framebuffer fd (takes ownership of fd on success). */
static bool try_map_xwd_fd(XwdFb *fb, int fd) {
    memset(fb, 0, sizeof(*fb));
    fb->fd = -1;
    struct stat st;
    if (fstat(fd, &st) < 0 || st.st_size < 100) return false;
    const uint8_t *m = (const uint8_t *)mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) return false;
    uint32_t hdr_size = read_be32(m + 0);
    uint32_t file_ver = read_be32(m + 4);
    uint32_t width = read_be32(m + 16);
    uint32_t height = read_be32(m + 20);
    uint32_t bpp = read_be32(m + 44);
    uint32_t bpl = read_be32(m + 48);
    uint32_t ncolors = read_be32(m + 76);

    if (file_ver != 7 || bpp != 32 || width == 0 || height == 0 || width > 4096 || height > 2160) {
        munmap((void *)m, (size_t)st.st_size);
        return false;
    }
    size_t pix_off = (size_t)hdr_size + (size_t)ncolors * 12u;
    if (pix_off + (size_t)bpl * (size_t)height > (size_t)st.st_size) {
        munmap((void *)m, (size_t)st.st_size);
        return false;
    }

    fb->fd = fd;
    fb->map = m;
    fb->map_size = (size_t)st.st_size;
    fb->pixel_offset = pix_off;
    fb->width = (int)width;
    fb->height = (int)height;
    fb->stride = (int)bpl;
    return true;
}

/*
 * Receives the RAM-only memfd "Xvfb_screen0" from libneostream_shim.so inside our Xvfb over
 * $NEOSTREAM_ROOT/tmp/neostream_xwd.sock (SCM_RIGHTS). Re-opening it via /proc/<pid>/fd is denied
 * by Android SELinux (EACCES, measured on SM-G781B Android 13), fd passing is allowed.
 * Returns an fd or -1.
 */
static int open_xvfb_memfd(void) {
    static uint64_t last_fail_log_ns = 0;
    const char *root = getenv("NEOSTREAM_ROOT");
    if (!root) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    int n = snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/tmp/neostream_xwd.sock", root);
    if (n <= 0 || (size_t)n >= sizeof(addr.sun_path)) return -1;
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    int result = -1;
    if (connect(s, (struct sockaddr *)&addr, (socklen_t)sizeof(addr)) == 0) {
        struct timeval tv = { 0, 500000 };
        setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        char data[16];
        struct iovec iov = { data, sizeof(data) };
        union {
            char buf[CMSG_SPACE(sizeof(int))];
            struct cmsghdr align;
        } u;
        memset(&u, 0, sizeof(u));
        struct msghdr mh;
        memset(&mh, 0, sizeof(mh));
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        mh.msg_control = u.buf;
        mh.msg_controllen = sizeof(u.buf);
        ssize_t r = recvmsg(s, &mh, MSG_CMSG_CLOEXEC);
        if (r > 0) {
            for (struct cmsghdr *cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm)) {
                if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                    memcpy(&result, CMSG_DATA(cm), sizeof(int));
                    break;
                }
            }
        }
        if (result >= 0) {
            fprintf(stderr, "[neostream_x11bridge] XWD memfd received over neostream_xwd.sock (SCM_RIGHTS)\n");
            fflush(stderr);
        }
    } else {
        uint64_t now = now_mono_ns();
        if (now - last_fail_log_ns > 5000000000ULL) {
            last_fail_log_ns = now;
            fprintf(stderr, "[neostream_x11bridge] XWD fd socket not ready: %s\n", strerror(errno));
            fflush(stderr);
        }
    }
    close(s);
    return result;
}

/*
 * Attaches to the Xvfb framebuffer: RAM memfd first (normal case), the legacy -fbdir file only if
 * the shim could not create a memfd (logged loudly as a flash fallback, never silent).
 */
static bool try_open_xwd_fb(XwdFb *fb, const char *legacy_path) {
    int fd = open_xvfb_memfd();
    if (fd >= 0) {
        if (try_map_xwd_fd(fb, fd)) {
            g_xwd_source = "memfd";
            return true;
        }
        close(fd); /* header not written yet: retry later */
        return false;
    }
    if (legacy_path) {
        fd = open(legacy_path, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            if (try_map_xwd_fd(fb, fd)) {
                g_xwd_source = "file";
                fprintf(stderr, "[neostream_x11bridge] WARNING XWD source=file %s (memfd unavailable -> flash backed)\n",
                        legacy_path);
                return true;
            }
            close(fd);
        }
    }
    return false;
}

/* ---- XGrabServer hold-time statistics (logged every 10 s) ---- */
#define GRAB_RING 512
#define STATS_LOG_INTERVAL_NS 10000000000ULL
typedef struct {
    uint64_t frames;
    uint64_t full_frames;
    uint64_t partial_frames;
    uint64_t empty_frames;
    uint64_t xgetimage_frames;
    uint64_t grab_ns_sum;
    uint64_t grab_ns_max;
    uint64_t area_px_sum;
    uint64_t vp_px_sum;
    uint32_t ring_us[GRAB_RING];
    uint32_t ring_n;
    uint64_t last_log_ns;
} GrabStats;
static GrabStats g_stats;

static int cmp_u32(const void *a, const void *b) {
    uint32_t x = *(const uint32_t *)a, y = *(const uint32_t *)b;
    return (x > y) - (x < y);
}

static void maybe_log_grab_stats(void) {
    uint64_t now = now_mono_ns();
    if (g_stats.last_log_ns == 0) {
        g_stats.last_log_ns = now;
        return;
    }
    if (now - g_stats.last_log_ns < STATS_LOG_INTERVAL_NS) return;
    double secs = (double)(now - g_stats.last_log_ns) / 1e9;
    uint32_t n = g_stats.ring_n < GRAB_RING ? g_stats.ring_n : GRAB_RING;
    double p50 = 0.0, p95 = 0.0;
    if (n > 0) {
        uint32_t sorted[GRAB_RING];
        memcpy(sorted, g_stats.ring_us, n * sizeof(uint32_t));
        qsort(sorted, n, sizeof(uint32_t), cmp_u32);
        p50 = sorted[(n * 50u) / 100u] / 1000.0;
        p95 = sorted[(n * 95u) / 100u < n ? (n * 95u) / 100u : n - 1] / 1000.0;
    }
    uint64_t grabbed = g_stats.full_frames + g_stats.partial_frames + g_stats.empty_frames;
    fprintf(stderr,
            "[neostream_x11bridge] GRAB_STATS src=%s window=%.1fs published=%llu (%.1f/s) grabs=%llu full=%llu partial=%llu empty=%llu xgetimage=%llu "
            "grab_avg=%.2fms grab_p50=%.2fms grab_p95=%.2fms grab_max=%.2fms grab_duty=%.2f%% copied_area=%.1f%%\n",
            g_xwd_source, secs, (unsigned long long)g_stats.frames, g_stats.frames / secs,
            (unsigned long long)grabbed, (unsigned long long)g_stats.full_frames,
            (unsigned long long)g_stats.partial_frames, (unsigned long long)g_stats.empty_frames,
            (unsigned long long)g_stats.xgetimage_frames,
            grabbed ? (g_stats.grab_ns_sum / 1e6) / (double)grabbed : 0.0, p50, p95,
            g_stats.grab_ns_max / 1e6, (g_stats.grab_ns_sum / 1e9) / secs * 100.0,
            g_stats.vp_px_sum ? 100.0 * (double)g_stats.area_px_sum / (double)g_stats.vp_px_sum : 0.0);
    fflush(stderr);
    memset(&g_stats, 0, sizeof(g_stats));
    g_stats.last_log_ns = now;
}

/*
 * Publishes one frame into the output memfd. Returns true when the header seq advanced.
 *  - XWD path: XGrabServer -> XDamageSubtract(parts) -> XFixesFetchRegionAndBounds (a round trip, so
 *    the server has executed the grab: no other client request - e.g. Firefox (Shm)PutImage - can touch
 *    the framebuffer) -> copy damage bounding box (or the full viewport) -> XUngrabServer + XFlush.
 *  - XGetImage fallback (no XWD map yet): a single request is already atomic server-side.
 */
static bool capture_frame(Display *dpy, Window root, XwdFb *xwd, OutShm *out, int vp_w, int vp_h,
                          Damage damage, XserverRegion parts, bool want_full, bool heartbeat) {
    if (vp_w <= 0 || vp_h <= 0) return false;
    if (vp_w > out->width) vp_w = out->width;
    if (vp_h > out->height) vp_h = out->height;

    /* Even sequence 2 selects slot 0, 4 selects slot 1. The displayed slot stays intact
       until the next complete upload. Only metadata publication needs an odd sequence. */
    size_t slot = (out->seq >> 1) % 3u;
    uint32_t *dst_pixels = (uint32_t *)(out->map + SHM_HEADER_BYTES) + slot * out->width * out->height;
    NeoShmHeader *hdr = (NeoShmHeader *)out->map;
    /* Partial updates are only valid on top of a complete frame with the same geometry. */
    if ((int)hdr->width != vp_w || (int)hdr->height != vp_h || out->seq == 0) want_full = true;

    /*
     * Seqlock (P1-1): seq is odd while pixels / geometry are being written and even once the
     * frame is complete. The reader (ShmFramePipeline) skips odd values and re-reads seq after
     * its copy, dropping the frame if it changed -> a half-written frame is never drawn.
     */
    if (xwd->map != NULL && xwd->width >= vp_w && xwd->height >= vp_h) {
        const uint8_t *src = xwd->map + xwd->pixel_offset;
        uint64_t t0 = now_mono_ns();
        XGrabServer(dpy);
        int x0 = 0, y0 = 0, x1 = vp_w, y1 = vp_h;
        bool have_rect = true;
        if (damage != None && parts != None) {
            XDamageSubtract(dpy, damage, None, parts);
            int nrects = 0;
            XRectangle bounds;
            memset(&bounds, 0, sizeof(bounds));
            XRectangle *rects = XFixesFetchRegionAndBounds(dpy, parts, &nrects, &bounds); /* round trip */
            if (rects) XFree(rects);
            if (!want_full) {
                if (nrects <= 0 || bounds.width == 0 || bounds.height == 0) {
                    have_rect = false;
                } else {
                    x0 = bounds.x < 0 ? 0 : bounds.x;
                    y0 = bounds.y < 0 ? 0 : bounds.y;
                    x1 = (int)bounds.x + (int)bounds.width;
                    y1 = (int)bounds.y + (int)bounds.height;
                    if (x1 > vp_w) x1 = vp_w;
                    if (y1 > vp_h) y1 = vp_h;
                    if (x1 <= x0 || y1 <= y0) have_rect = false;
                }
            }
        } else {
            XSync(dpy, False); /* no XDamage: plain round trip so the grab is in effect */
        }

        bool published = false;
        if (!have_rect && heartbeat) {
            // Signal liveness without advancing the pixel sequence or waking the display.
            __atomic_store_n(&hdr->timestamp_ms, now_mono_ms(), __ATOMIC_RELEASE);
        }
        if (have_rect) {
            /* A slot is three publications old. Merge the two intervening
               rectangles. Clip old bounds after a viewport shrink. */
            int left=x0, top=y0, right=x1, bottom=y1;
            for (int i=0; i<2; ++i) {
                const int *r=out->history[i];
                if (r[0]<left) left=r[0];
                if (r[1]<top) top=r[1];
                if (r[2]>right) right=r[2];
                if (r[3]>bottom) bottom=r[3];
            }
            if (right>vp_w) right=vp_w;
            if (bottom>vp_h) bottom=vp_h;
            memcpy(out->history[1],out->history[0],sizeof(out->history[0]));
            memcpy(out->history[0],(int[]){x0,y0,x1,y1},sizeof(out->history[0]));
            blit_bgrx_rect_to_rgba(dst_pixels, vp_w, src, xwd->stride, left, top, right-left, bottom-top);
            ++out->seq;
            __atomic_store_n(&hdr->seq, out->seq, __ATOMIC_RELAXED);
            __atomic_thread_fence(__ATOMIC_SEQ_CST);
            hdr->left=x0; hdr->top=y0; hdr->right=x1; hdr->bottom=y1;
            hdr->width = (uint32_t)vp_w;
            hdr->height = (uint32_t)vp_h;
            hdr->stride = (uint32_t)(vp_w * 4);
            __atomic_store_n(&hdr->timestamp_ms, now_mono_ms(), __ATOMIC_RELEASE);
            ++out->seq;                                         /* -> even: frame complete */
            __atomic_store_n(&hdr->seq, out->seq, __ATOMIC_RELEASE);
            published = true;
        }
        XUngrabServer(dpy);
        XFlush(dpy);

        uint64_t held = now_mono_ns() - t0;
        g_stats.grab_ns_sum += held;
        if (held > g_stats.grab_ns_max) g_stats.grab_ns_max = held;
        g_stats.ring_us[g_stats.ring_n % GRAB_RING] = (uint32_t)(held / 1000ULL);
        g_stats.ring_n++;
        if (!have_rect) {
            g_stats.empty_frames++;
        } else if (want_full || (x0 == 0 && y0 == 0 && x1 == vp_w && y1 == vp_h)) {
            g_stats.full_frames++;
        } else {
            g_stats.partial_frames++;
        }
        if (have_rect) g_stats.area_px_sum += (uint64_t)(x1 - x0) * (uint64_t)(y1 - y0);
        g_stats.vp_px_sum += (uint64_t)vp_w * (uint64_t)vp_h;
        if (published) g_stats.frames++;
        maybe_log_grab_stats();
        return published;
    }

    if (damage != None) XDamageSubtract(dpy, damage, None, None);
    bool published = false;
    XImage *img = XGetImage(dpy, root, 0, 0, (unsigned int)vp_w, (unsigned int)vp_h, AllPlanes, ZPixmap);
    if (img && img->bits_per_pixel == 32 && img->data != NULL) {
        blit_bgrx_rect_to_rgba(dst_pixels, vp_w, (const uint8_t *)img->data, img->bytes_per_line, 0, 0, vp_w, vp_h);
        memcpy(out->history[1],out->history[0],sizeof(out->history[0]));
        memcpy(out->history[0],(int[]){0,0,vp_w,vp_h},sizeof(out->history[0]));
        ++out->seq;
        __atomic_store_n(&hdr->seq, out->seq, __ATOMIC_RELAXED);
        __atomic_thread_fence(__ATOMIC_SEQ_CST);
        hdr->left=hdr->top=0; hdr->right=vp_w; hdr->bottom=vp_h;
        hdr->width = (uint32_t)vp_w;
        hdr->height = (uint32_t)vp_h;
        hdr->stride = (uint32_t)(vp_w * 4);
        __atomic_store_n(&hdr->timestamp_ms, now_mono_ms(), __ATOMIC_RELEASE);
        ++out->seq;
        __atomic_store_n(&hdr->seq, out->seq, __ATOMIC_RELEASE);
        published = true;
        g_stats.frames++;
        g_stats.xgetimage_frames++;
    }
    if (img) XDestroyImage(img);
    maybe_log_grab_stats();
    return published;
}

int main(int argc, char **argv) {
    (void)argc;
    (void)argv;

    signal(SIGINT, handle_signal);
    signal(SIGTERM, handle_signal);
    signal(SIGPIPE, SIG_IGN);

    const char *shm_fb_path = getenv("NEOSTREAM_SHM_FB");
    const char *input_sock_path = getenv("NEOSTREAM_INPUT_SOCK");
    const char *xwd_fb_path = getenv("NEOSTREAM_XWD_FB");
    if (!input_sock_path) {
        fprintf(stderr, "[neostream_x11bridge] Missing NEOSTREAM_INPUT_SOCK\n");
        return 1;
    }
    /* Flash I/O: the output framebuffer is a RAM memfd now; drop any stale file from older builds. */
    if (shm_fb_path && unlink(shm_fb_path) == 0) {
        fprintf(stderr, "[neostream_x11bridge] Removed stale flash framebuffer %s\n", shm_fb_path);
    }

    Display *dpy = NULL;
    for (int tries = 0; tries < 80 && g_running; ++tries) {
        dpy = XOpenDisplay(NULL);
        if (dpy) break;
        usleep(100000);
    }
    if (!dpy) {
        fprintf(stderr, "[neostream_x11bridge] Failed to open X11 display %s\n",
                getenv("DISPLAY") ? getenv("DISPLAY") : "(null)");
        return 2;
    }

    XSetErrorHandler(x_error_handler);
    int screen = DefaultScreen(dpy);
    Window root = RootWindow(dpy, screen);
    int screen_w = DisplayWidth(dpy, screen);
    int screen_h = DisplayHeight(dpy, screen);
    int vp_w = screen_w;
    int vp_h = screen_h;
    const char *vp_env = getenv("NEOSTREAM_VIEWPORT");
    if (vp_env) {
        int ew = 0, eh = 0;
        if (sscanf(vp_env, "%dx%d", &ew, &eh) == 2 && ew >= 320 && eh >= 320) {
            vp_w = (ew <= screen_w) ? (ew & ~1) : screen_w;
            vp_h = (eh <= screen_h) ? (eh & ~1) : screen_h;
        }
    }

    hide_x11_cursor(dpy, root);
    XSelectInput(dpy, root, SubstructureNotifyMask | StructureNotifyMask);

    int dmg_ev_base = 0, dmg_err_base = 0;
    Damage root_damage = None;
    bool has_damage = XDamageQueryExtension(dpy, &dmg_ev_base, &dmg_err_base);
    XserverRegion damage_parts = None;
    if (has_damage) {
        root_damage = XDamageCreate(dpy, root, XDamageReportNonEmpty);
        int fx_ev = 0, fx_err = 0;
        if (XFixesQueryExtension(dpy, &fx_ev, &fx_err)) {
            damage_parts = XFixesCreateRegion(dpy, NULL, 0);
        }
    }

    OutShm out_shm;
    if (!init_out_shm(&out_shm, screen_w, screen_h)) {
        fprintf(stderr, "[neostream_x11bridge] FATAL cannot create RAM memfd framebuffer: %s\n", strerror(errno));
        XCloseDisplay(dpy);
        return 3;
    }

    XwdFb xwd_fb;
    memset(&xwd_fb, 0, sizeof(xwd_fb));
    xwd_fb.fd = -1;
    if (try_open_xwd_fb(&xwd_fb, xwd_fb_path)) {
        fprintf(stderr, "[neostream_x11bridge] Zero-copy mmap attached src=%s (%dx%d)\n",
                g_xwd_source, xwd_fb.width, xwd_fb.height);
    } else {
        fprintf(stderr, "[neostream_x11bridge] XWD framebuffer not ready yet -> XGetImage until it appears (%dx%d)\n",
                screen_w, screen_h);
    }
    uint64_t last_xwd_probe_ns = now_mono_ns();
    bool need_full = true;

    int srv_fd = create_unix_server(input_sock_path);
    if (srv_fd < 0) {
        fprintf(stderr, "[neostream_x11bridge] Failed to bind input socket %s: %s\n",
                input_sock_path, strerror(errno));
    }

    InputClient clients[MAX_CLIENTS];
    for (int i = 0; i < MAX_CLIENTS; ++i) {
        clients[i].fd = -1;
        clients[i].len = 0;
    }

    bool button1_down = false;
    bool dirty = true;
    uint64_t last_capture_ns = 0;
    uint64_t next_capture_ns = 0;
    uint64_t settle_ns = 0;
    uint64_t last_wm_check_ms = 0;
    int x11_fd = ConnectionNumber(dpy);

    fprintf(stderr, "[neostream_x11bridge] READY canvas=%dx%d vp=%dx%d shm=memfd:neostream_fb0 (%zu bytes, RAM) xwd=%s damage_bbox=%s sock=%s\n",
            screen_w, screen_h, vp_w, vp_h, out_shm.map_size, g_xwd_source,
            damage_parts != None ? "on" : "off", input_sock_path);
    fflush(stderr);

    capture_frame(dpy, root, &xwd_fb, &out_shm, vp_w, vp_h, root_damage, damage_parts, true, true);
    if (xwd_fb.map != NULL) need_full = false;
    last_capture_ns = now_mono_ns();
    next_capture_ns = last_capture_ns + frame_interval_ns;

    while (g_running) {
        struct pollfd pfds[2 + MAX_CLIENTS];
        nfds_t nfds = 0;

        pfds[nfds].fd = x11_fd;
        pfds[nfds].events = POLLIN;
        nfds++;

        int srv_idx = -1;
        if (srv_fd >= 0) {
            srv_idx = (int)nfds;
            pfds[nfds].fd = srv_fd;
            pfds[nfds].events = POLLIN;
            nfds++;
        }

        int client_map[2 + MAX_CLIENTS];
        for (int i = 0; i < MAX_CLIENTS; ++i) {
            if (clients[i].fd >= 0) {
                client_map[nfds] = i;
                pfds[nfds].fd = clients[i].fd;
                pfds[nfds].events = POLLIN;
                nfds++;
            }
        }

        uint64_t poll_now_ns = now_mono_ns();
        int timeout_ms = 66;
        if (XEventsQueued(dpy, QueuedAlready) > 0) {
            timeout_ms = 0; /* events already read into Xlib's queue by a capture round trip */
        } else if (!g_capture_enabled) {
            timeout_ms = 1000; /* capture paused: wake only for input / X11 events */
        } else if (dirty) {
            uint64_t deadline = next_capture_ns > settle_ns ? next_capture_ns : settle_ns;
            if (poll_now_ns >= deadline) {
                timeout_ms = 0;
            } else {
                uint64_t rem_ms = (deadline - poll_now_ns + 999999ULL) / 1000000ULL;
                timeout_ms = (rem_ms > 34ULL) ? 34 : (int)rem_ms;
            }
        } else {
            uint64_t hb_deadline = last_capture_ns + HEARTBEAT_INTERVAL_NS;
            if (poll_now_ns >= hb_deadline) {
                timeout_ms = 0;
            } else {
                uint64_t rem_ms = (hb_deadline - poll_now_ns + 999999ULL) / 1000000ULL;
                timeout_ms = (int)rem_ms; /* poll wakes immediately on input or XDamage */
            }
        }
        int prc = poll(pfds, nfds, timeout_ms);
        if (prc < 0 && errno == EINTR) continue;

        /* Process X11 events (damage + auto-maximize newly mapped Firefox windows) */
        bool saw_window_event = false;
        while (XPending(dpy) > 0) {
            XEvent ev;
            XNextEvent(dpy, &ev);
            if (has_damage && ev.type == dmg_ev_base + XDamageNotify) {
                /* Capturing: the damage region is consumed (bounding box) inside capture_frame's grab.
                 * Paused / no XFixes region: just reset it so the next change notifies again. */
                if (!g_capture_enabled || damage_parts == None || xwd_fb.map == NULL) {
                    XDamageSubtract(dpy, root_damage, None, None);
                }
                // A Firefox paint may arrive in strips. Let Xvfb finish the burst before grabbing.
                // Anchor to the first damage so continuous updates cannot starve presentation.
                if (!dirty && g_capture_enabled) {
                    settle_ns = now_mono_ns() + (frame_interval_ns >= 33000000ULL ? 5000000ULL : 2000000ULL);
                }
                dirty = true;
            } else if (ev.type == ConfigureNotify) {
                saw_window_event = true;
                dirty = true;
                /* HTML5-Fullscreen / resize guard: snap any top-level window back to (0,0,vp_w,vp_h) */
                if (ev.xconfigure.event == root && ev.xconfigure.window != root &&
                    !ev.xconfigure.override_redirect &&
                    (ev.xconfigure.x != 0 || ev.xconfigure.y != 0 ||
                     ev.xconfigure.width != vp_w || ev.xconfigure.height != vp_h)) {
                    int bw = ev.xconfigure.width, bh = ev.xconfigure.height;
                    if (enforce_window_geometry(dpy, ev.xconfigure.window, vp_w, vp_h)) {
                        fprintf(stderr, "[neostream_x11bridge] FS_GUARD window 0x%lx %dx%d -> %dx%d\n",
                                (unsigned long)ev.xconfigure.window, bw, bh, vp_w, vp_h);
                        fflush(stderr);
                    }
                }
            } else if (ev.type == MapNotify || ev.type == CreateNotify) {
                saw_window_event = true;
                dirty = true;
            }
        }

        uint64_t now = now_mono_ms();
        if (saw_window_event || (now - last_wm_check_ms >= 1000ULL)) {
            maximize_all_top_windows(dpy, root, vp_w, vp_h);
            last_wm_check_ms = now;
        }

        /* Accept new AF_UNIX input clients */
        if (srv_idx >= 0 && (pfds[srv_idx].revents & POLLIN)) {
            int cfd = accept4(srv_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
            if (cfd >= 0) {
                bool placed = false;
                for (int i = 0; i < MAX_CLIENTS; ++i) {
                    if (clients[i].fd < 0) {
                        clients[i].fd = cfd;
                        clients[i].len = 0;
                        placed = true;
                        break;
                    }
                }
                if (!placed) close(cfd);
            }
        }

        /* Read JSON command lines from active input clients */
        for (nfds_t pi = (srv_idx >= 0 ? 2 : 1); pi < nfds; ++pi) {
            if (!(pfds[pi].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            int ci = client_map[pi];
            InputClient *c = &clients[ci];
            ssize_t n = read(c->fd, c->buf + c->len, sizeof(c->buf) - 1 - c->len);
            if (n <= 0) {
                if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
                close(c->fd);
                c->fd = -1;
                c->len = 0;
                continue;
            }
            c->len += (size_t)n;
            c->buf[c->len] = '\0';

            char *start = c->buf;
            char *nl = NULL;
            bool force_capture = false;
            while ((nl = strchr(start, '\n')) != NULL) {
                *nl = '\0';
                if (strstr(start, "\"cmd\":\"fb_fd\"") != NULL) {
                    /* ShmFramePipeline asks for the RAM framebuffer: reply + SCM_RIGHTS(memfd). */
                    char reply[160];
                    snprintf(reply, sizeof(reply), "{\"fb_fd\":1,\"size\":%zu,\"w\":%d,\"h\":%d,\"xwd\":\"%s\"}\n",
                             out_shm.map_size, out_shm.width, out_shm.height, g_xwd_source);
                    bool ok = send_fd_reply(c->fd, out_shm.fd, reply);
                    fprintf(stderr, "[neostream_x11bridge] FB_FD -> client %s (memfd %zu bytes)\n",
                            ok ? "sent" : "FAILED", out_shm.map_size);
                    fflush(stderr);
                } else if (*start != '\0') {
                    handle_command_line(dpy, root, screen_w, screen_h, &vp_w, &vp_h, &button1_down, &force_capture, start);
                    dirty = true;
                }
                start = nl + 1;
            }
            if (force_capture) need_full = true;
            if (force_capture && g_capture_enabled) {
                if (capture_frame(dpy, root, &xwd_fb, &out_shm, vp_w, vp_h, root_damage, damage_parts, true, true)) {
                    if (xwd_fb.map != NULL) need_full = false;
                }
                last_capture_ns = now_mono_ns();
                next_capture_ns = last_capture_ns + frame_interval_ns;
                dirty = false;
            }
            size_t rem = c->len - (size_t)(start - c->buf);
            if (rem > 0 && start != c->buf) {
                memmove(c->buf, start, rem);
            }
            c->len = (rem < sizeof(c->buf) - 1) ? rem : 0;
        }

        /* Capture on damage at the selected rate, with a 20 fps thermal limit. */
        uint64_t now_ns = now_mono_ns();
        if (g_capture_enabled &&
            ((dirty && now_ns >= next_capture_ns && now_ns >= settle_ns) ||
             (!dirty && now_ns - last_capture_ns >= HEARTBEAT_INTERVAL_NS))) {
            bool heartbeat = (now_ns - last_capture_ns >= HEARTBEAT_INTERVAL_NS);
            if (xwd_fb.map == NULL && now_ns - last_xwd_probe_ns >= 300000000ULL) {
                last_xwd_probe_ns = now_ns;
                if (try_open_xwd_fb(&xwd_fb, xwd_fb_path)) {
                    fprintf(stderr, "[neostream_x11bridge] Zero-copy mmap attached src=%s (%dx%d)\n",
                            g_xwd_source, xwd_fb.width, xwd_fb.height);
                    fflush(stderr);
                    need_full = true;
                    if (root_damage != None) XDamageSubtract(dpy, root_damage, None, None);
                }
            }
            bool published = capture_frame(dpy, root, &xwd_fb, &out_shm, vp_w, vp_h,
                                           root_damage, damage_parts, need_full, heartbeat);
            if (published && xwd_fb.map != NULL) need_full = false;
            uint64_t done_ns = now_mono_ns();
            if (published || heartbeat) last_capture_ns = done_ns;
            if (dirty) {
                // Preserve cadence after a late wakeup without adding copy time to every period.
                next_capture_ns += frame_interval_ns;
                if (next_capture_ns <= done_ns || next_capture_ns < now_ns + frame_interval_ns / 2)
                    next_capture_ns = now_ns + frame_interval_ns;
                settle_ns = 0;
            } else {
                next_capture_ns = done_ns + frame_interval_ns;
            }
            dirty = false;
        }
    }

    for (int i = 0; i < MAX_CLIENTS; ++i) {
        if (clients[i].fd >= 0) close(clients[i].fd);
    }
    if (srv_fd >= 0) {
        close(srv_fd);
        unlink(input_sock_path);
    }
    if (xwd_fb.map) munmap((void *)xwd_fb.map, xwd_fb.map_size);
    if (xwd_fb.fd >= 0) close(xwd_fb.fd);
    if (out_shm.map) munmap(out_shm.map, out_shm.map_size);
    if (out_shm.fd >= 0) close(out_shm.fd);
    if (damage_parts != None) XFixesDestroyRegion(dpy, damage_parts);
    if (root_damage != None) XDamageDestroy(dpy, root_damage);
    XCloseDisplay(dpy);
    return 0;
}
