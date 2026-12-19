#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern const char *neostream_remap_path(const char *path, char *out, size_t out_sz);

static void assert_remap(const char *root, const char *input, const char *expected) {
    setenv("NEOSTREAM_ROOT", root, 1);
    char buf[4096];
    const char *actual = neostream_remap_path(input, buf, sizeof(buf));
    if (strcmp(actual, expected) != 0) {
        fprintf(stderr, "FAIL: root=%s input=%s\n  expected: %s\n  actual:   %s\n",
                root, input, expected, actual);
        exit(1);
    }
}

int main(void) {
    /* Geely EX5 Multi-User 11 dynamic root */
    const char *user11_root = "/data/user/11/com.neostream.app/files/micro_runtime";
    assert_remap(user11_root, "/etc/resolv.conf",
                 "/data/user/11/com.neostream.app/files/micro_runtime/etc/resolv.conf");
    assert_remap(user11_root, "/etc/hosts",
                 "/data/user/11/com.neostream.app/files/micro_runtime/etc/hosts");
    assert_remap(user11_root, "/etc/fonts/fonts.conf",
                 "/data/user/11/com.neostream.app/files/micro_runtime/etc/fonts/fonts.conf");
    assert_remap(user11_root, "/etc/ssl/certs/ca-certificates.crt",
                 "/data/user/11/com.neostream.app/files/micro_runtime/etc/ssl/certs/ca-certificates.crt");
    assert_remap(user11_root, "/usr/lib/firefox-esr/firefox-esr",
                 "/data/user/11/com.neostream.app/files/micro_runtime/usr/lib/firefox-esr/firefox-esr");
    assert_remap(user11_root, "/lib/aarch64-linux-gnu/libc.so.6",
                 "/data/user/11/com.neostream.app/files/micro_runtime/lib/aarch64-linux-gnu/libc.so.6");
    assert_remap(user11_root, "/tmp/neostream_input.sock",
                 "/data/user/11/com.neostream.app/files/micro_runtime/tmp/neostream_input.sock");
    assert_remap(user11_root, "/dev/shm/neostream_fb0.shm",
                 "/data/user/11/com.neostream.app/files/micro_runtime/dev/shm/neostream_fb0.shm");

    /* Idempotency check: already-remapped path must NOT be prefixed twice */
    assert_remap(user11_root,
                 "/data/user/11/com.neostream.app/files/micro_runtime/tmp/neostream_input.sock",
                 "/data/user/11/com.neostream.app/files/micro_runtime/tmp/neostream_input.sock");

    /* Work Profile User 10 dynamic root */
    const char *user10_root = "/data/user/10/com.neostream.app/files/micro_runtime";
    assert_remap(user10_root, "/etc/resolv.conf",
                 "/data/user/10/com.neostream.app/files/micro_runtime/etc/resolv.conf");

    /* Untouched kernel / Android system paths */
    assert_remap(user11_root, "/proc/self/exe", "/proc/self/exe");
    assert_remap(user11_root, "/dev/urandom", "/dev/urandom");
    assert_remap(user11_root, "relative/path.txt", "relative/path.txt");

    printf("All NeoStream C shim path-remapping assertions passed!\n");
    return 0;
}
