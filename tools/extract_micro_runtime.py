#!/usr/bin/env python3
"""
NeoStream Micro-Runtime Extractor (Zero-Debian, Zero-proot, Zero-Xvnc, Zero-TCP)

Performs recursive ELF64 DT_NEEDED dependency tracing directly from an ARM64
rootfs tarball (e.g. drmview_rootfs_arm64_prebuilt.tar.gz) plus official Debian
Bookworm Xvfb + dash binaries, and packs ONLY the minimal runtime needed for
Micro-Firefox ESR + Widevine CDM 4.10.3112.0 + Thai fonts + CA certs + Xvfb +
Zero-TCP PulseAudio into:
  app/src/main/assets/neostream_micro_runtime_arm64.tar.xz
and updates:
  app/src/main/assets/micro_runtime/runtime_manifest.json

Strictly NEVER reads or copies cookies.sqlite, login credentials, apt, dpkg,
python, perl, man/doc, Xvnc/Xtigervnc, matchbox, Mesa/LLVM, or TCP audio modules.
"""

import collections
import hashlib
import io
import json
import lzma
import os
import posixpath
import struct
import sys
import tarfile
import time
import urllib.request

DEFAULT_XVFB_DEB_URL = (
    "https://deb.debian.org/debian/pool/main/x/xorg-server/"
    "xvfb_21.1.7-3+deb12u12_arm64.deb"
)
DEFAULT_DASH_DEB_URL = (
    "https://deb.debian.org/debian/pool/main/d/dash/"
    "dash_0.5.12-2_arm64.deb"
)

BANNED_SUBSTRINGS = (
    "cookies.sqlite",
    "logins.json",
    "key4.db",
    "places.sqlite",
    "libLLVM",
    "libMesa",
    "libgallium",
    "libswrast",
    "swrast_dri",
    "zink_dri",
    "libpython",
    "libperl",
    "Xtigervnc",
    "Xvnc",
    "matchbox",
    "usr/share/doc/",
    "usr/share/man/",
    "var/lib/apt",
    "var/lib/dpkg",
    "module-native-protocol-tcp",
    "module-simple-protocol-tcp",
)

LIB_SEARCH_DIRS = [
    "/usr/lib/aarch64-linux-gnu",
    "/usr/lib/firefox-esr",
    "/usr/lib/aarch64-linux-gnu/pulseaudio",
    "/usr/lib/pulse-16.1+dfsg1/modules",
    "/usr/lib/aarch64-linux-gnu/nss",
    "/usr/lib",
]


def parse_elf64_needed(data: bytes) -> list[str]:
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        return []
    (e_shoff,) = struct.unpack_from("<Q", data, 40)
    e_shentsize, e_shnum, _ = struct.unpack_from("<HHH", data, 58)
    if e_shoff == 0 or e_shnum == 0:
        return []
    dyn_off = dyn_sz = dyn_link = 0
    shdrs = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        if off + 64 > len(data):
            break
        sh = struct.unpack_from("<IIQQQQIIQQ", data, off)
        shdrs.append(sh)
        if sh[1] == 6:  # SHT_DYNAMIC
            dyn_off, dyn_sz, dyn_link = sh[4], sh[5], sh[6]
    if not dyn_off or dyn_link >= len(shdrs):
        return []
    str_off, str_sz = shdrs[dyn_link][4], shdrs[dyn_link][5]
    strtab = data[str_off : str_off + str_sz]
    needed = []
    for pos in range(dyn_off, dyn_off + dyn_sz, 16):
        d_tag, d_val = struct.unpack_from("<qQ", data, pos)
        if d_tag == 0:
            break
        if d_tag == 1:  # DT_NEEDED
            end = strtab.find(b"\x00", d_val)
            if end != -1:
                needed.append(strtab[d_val:end].decode("utf-8", "replace"))
    return needed


def extract_file_from_deb(deb_path: str, suffix: str) -> bytes:
    with open(deb_path, "rb") as f:
        magic = f.read(8)
        if magic != b"!<arch>\n":
            raise RuntimeError(f"Invalid .deb ar header: {deb_path}")
        while True:
            hdr = f.read(60)
            if len(hdr) < 60:
                break
            fname = hdr[:16].decode("ascii", "replace").strip().rstrip("/")
            fsize = int(hdr[48:58].decode("ascii").strip())
            payload = f.read(fsize)
            if fsize % 2 == 1:
                f.read(1)
            if fname.startswith("data.tar"):
                mode = (
                    "r:xz"
                    if fname.endswith(".xz")
                    else ("r:gz" if fname.endswith(".gz") else "r:")
                )
                with tarfile.open(fileobj=io.BytesIO(payload), mode=mode) as tf:
                    for m in tf.getmembers():
                        if m.isfile() and m.name.endswith(suffix):
                            return tf.extractfile(m).read()
    raise RuntimeError(f"Could not find {suffix} inside {deb_path}")


def ensure_deb_binary(cache_dir: str, deb_name: str, url: str, suffix: str) -> bytes:
    os.makedirs(cache_dir, exist_ok=True)
    deb_path = os.path.join(cache_dir, deb_name)
    if not os.path.exists(deb_path):
        print(f"  Downloading {deb_name} from Debian Bookworm ARM64...")
        urllib.request.urlretrieve(url, deb_path)
    return extract_file_from_deb(deb_path, suffix)


def is_banned(path: str) -> bool:
    low = path.lower()
    for b in BANNED_SUBSTRINGS:
        if b.lower() in low:
            return True
    return False


def main() -> int:
    if len(sys.argv) < 2:
        print(f"Usage: {sys.argv[0]} <drmview_rootfs_arm64_prebuilt.tar.gz> [output.tar.xz]")
        return 1

    input_tar = os.path.abspath(sys.argv[1])
    script_dir = os.path.dirname(os.path.abspath(__file__))
    project_root = os.path.dirname(script_dir)
    out_archive = (
        os.path.abspath(sys.argv[2])
        if len(sys.argv) >= 3
        else os.path.join(
            project_root, "app", "src", "main", "assets", "neostream_micro_runtime_arm64.tar.xz"
        )
    )
    manifest_path = os.path.join(
        project_root, "app", "src", "main", "assets", "micro_runtime", "runtime_manifest.json"
    )
    deb_cache = os.path.join(project_root, "build", "tmp_deb")

    if not os.path.isfile(input_tar):
        print(f"[ERROR] Input rootfs not found: {input_tar}")
        return 1

    t0 = time.time()
    print("[1/5] Loading official Debian Bookworm Xvfb + dash ARM64 binaries...")
    xvfb_bytes = ensure_deb_binary(deb_cache, "xvfb.deb", DEFAULT_XVFB_DEB_URL, "/usr/bin/Xvfb")
    dash_bytes = ensure_deb_binary(deb_cache, "dash.deb", DEFAULT_DASH_DEB_URL, "/bin/dash")
    print(f"      Xvfb={len(xvfb_bytes)/1024:.1f} KB, dash={len(dash_bytes)/1024:.1f} KB")

    print(f"[2/5] Single-pass indexing & ELF DT_NEEDED scan of {os.path.basename(input_tar)}...")
    by_path: dict[str, tuple[str, int, int, str]] = {}  # norm -> (kind, size, mode, linkname)
    needed_map: dict[str, list[str]] = {}
    with tarfile.open(input_tar, "r|gz") as tf:
        for m in tf:
            norm = "/" + m.name.lstrip("./")
            if norm == "/" or norm.startswith("/root/") or norm.startswith("/home/"):
                continue
            if is_banned(norm):
                continue
            kind = "f" if m.isfile() else ("s" if m.issym() else ("d" if m.isdir() else "o"))
            if kind == "o":
                continue
            by_path[norm] = (kind, m.size, m.mode & 0o777, m.linkname)
            if kind == "f" and m.size >= 64 and (
                ".so" in norm or "/bin/" in norm or "/firefox-esr/" in norm or "widevine" in norm
            ):
                ef = tf.extractfile(m)
                if ef is not None:
                    raw = ef.read()
                    if raw[:4] == b"\x7fELF":
                        needed_map[norm] = parse_elf64_needed(raw)

    print(f"      Indexed {len(by_path)} clean entries ({len(needed_map)} ELFs) in {time.time()-t0:.1f}s")

    def resolve_path(path: str) -> str | None:
        cands = [path]
        if path.startswith("/lib/"):
            cands.append("/usr" + path)
        elif path.startswith("/bin/"):
            cands.append("/usr" + path)
        elif path.startswith("/sbin/"):
            cands.append("/usr" + path)
        for c in cands:
            if c in by_path:
                return c
        return None

    selected: set[str] = set()
    visited_sonames: set[str] = set()
    missing_libs: list[tuple[str, str]] = []
    queue: collections.deque[str] = collections.deque()

    def add_with_symlinks(path: str, depth: int = 0) -> str | None:
        if depth > 12:
            return None
        real = resolve_path(path)
        if real is None or is_banned(real):
            return None
        if real in selected:
            return real
        selected.add(real)
        kind, _, _, linkname = by_path[real]
        if kind == "s":
            target = linkname
            if not target.startswith("/"):
                target = posixpath.normpath(posixpath.join(posixpath.dirname(real), target))
            return add_with_symlinks(target, depth + 1)
        return real

    def find_lib(soname: str) -> str | None:
        for d in LIB_SEARCH_DIRS:
            cand = f"{d}/{soname}"
            if resolve_path(cand):
                return cand
        return None

    def trace_needed(label: str, libs: list[str]) -> None:
        for lib in libs:
            if is_banned(lib):
                continue
            if lib in visited_sonames:
                continue
            visited_sonames.add(lib)
            found = find_lib(lib)
            if not found:
                missing_libs.append((label, lib))
            else:
                fk = add_with_symlinks(found)
                if fk:
                    queue.append(fk)

    print("[3/5] Tracing recursive DT_NEEDED + runtime data requirements...")
    trace_needed("Xvfb", parse_elf64_needed(xvfb_bytes))
    trace_needed("dash", parse_elf64_needed(dash_bytes))

    seed_paths = [
        "/usr/lib/firefox-esr/firefox-esr",
        "/usr/lib/firefox-esr/libxul.so",
        "/usr/lib/firefox-esr/plugin-container",
        "/opt/drmview/gmp/gmp-widevinecdm/system-installed/libwidevinecdm.so",
        "/opt/drmview/gmp/gmp-widevinecdm/system-installed/manifest.json",
        "/opt/drmview/gmp/gmp-widevinecdm/system-installed/manifest.orig.json",
        "/usr/bin/xkbcomp",
        "/usr/bin/dbus-daemon",
        "/usr/bin/pulseaudio",
        "/usr/lib/pulse-16.1+dfsg1/modules/libprotocol-native.so",
        "/usr/lib/pulse-16.1+dfsg1/modules/libprotocol-simple.so",
        "/usr/lib/pulse-16.1+dfsg1/modules/module-native-protocol-unix.so",
        "/usr/lib/pulse-16.1+dfsg1/modules/module-null-sink.so",
        "/usr/lib/pulse-16.1+dfsg1/modules/module-simple-protocol-unix.so",
        "/usr/lib/pulse-16.1+dfsg1/modules/module-pipe-sink.so",
        "/usr/lib/aarch64-linux-gnu/libavcodec.so.59",
        "/usr/lib/aarch64-linux-gnu/libavutil.so.57",
        "/usr/lib/aarch64-linux-gnu/libX11.so.6",
        "/usr/lib/aarch64-linux-gnu/libXtst.so.6",
        "/usr/lib/aarch64-linux-gnu/libXdamage.so.1",
        "/usr/lib/aarch64-linux-gnu/libXfixes.so.3",
        "/usr/lib/aarch64-linux-gnu/libXext.so.6",
        "/usr/lib/aarch64-linux-gnu/libXrandr.so.2",
        "/usr/lib/aarch64-linux-gnu/libnss_dns.so.2",
        "/usr/lib/aarch64-linux-gnu/libnss_files.so.2",
        "/usr/lib/aarch64-linux-gnu/libresolv.so.2",
        "/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/nsswitch.conf",
        "/etc/gai.conf",
        "/etc/localtime",
        "/etc/firefox-esr/firefox-esr.js",
        "/etc/pulse/daemon.conf",
        "/etc/pulse/client.conf",
        "/usr/share/glib-2.0/schemas/gschemas.compiled",
        "/usr/share/libthai/thbrk.tri",
        "/usr/share/mime/mime.cache",
        "/usr/share/dbus-1/session.conf",
    ]

    # Prefix trees required by Firefox ESR, GTK3, Xvfb/XKB, Thai fonts, Fontconfig, NSS
    include_prefixes = (
        "/usr/lib/firefox-esr/",
        "/usr/share/firefox-esr/",
        "/usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/",
        "/usr/lib/aarch64-linux-gnu/gtk-3.0/",
        "/usr/lib/aarch64-linux-gnu/nss/",
        "/usr/lib/aarch64-linux-gnu/gio/modules/",
        "/etc/fonts/",
        "/usr/share/fontconfig/",
        "/usr/share/fonts/truetype/tlwg/",
        "/usr/share/fonts/truetype/dejavu/",
        "/usr/share/X11/xkb/",
        "/usr/share/X11/locale/",
    )

    firefox_skip = ("crashreporter", "crashhelper", "pingsender", "minidump-analyzer")

    for k, (kind, _, _, _) in by_path.items():
        if kind == "d":
            continue
        if any(k.startswith(pref) for pref in include_prefixes):
            if k.startswith("/usr/lib/firefox-esr/"):
                base = posixpath.basename(k)
                if base in firefox_skip:
                    continue
                if base.endswith(".xpi") and not (
                    base.startswith("langpack-th") or base.startswith("langpack-en")
                ):
                    continue
            seed_paths.append(k)

    for sp in seed_paths:
        fk = add_with_symlinks(sp)
        if fk and fk in needed_map:
            queue.append(fk)

    traced: set[str] = set()
    while queue:
        key = queue.popleft()
        if key in traced:
            continue
        traced.add(key)
        if key in needed_map:
            trace_needed(key, needed_map[key])

    if missing_libs:
        print("[ERROR] Unresolved DT_NEEDED libraries:", missing_libs)
        return 2

    # Relocate Widevine CDM into Firefox ESR GMP path expected by RuntimePathResolver
    wv_prefix = "/opt/drmview/gmp/gmp-widevinecdm/system-installed/"
    wv_target_prefix = "/usr/lib/firefox-esr/gmp-widevinecdm/4.10.3112.0/"

    def map_dest_path(src_norm: str) -> str:
        if src_norm.startswith(wv_prefix):
            return wv_target_prefix + src_norm[len(wv_prefix) :]
        # Normalize Debian usrmerge /lib/... -> /usr/lib/... so top-level lib -> usr/lib symlink never conflicts
        if src_norm.startswith("/lib/"):
            return "/usr" + src_norm
        return src_norm

    print(f"[4/5] Streaming {len(selected)} selected entries into {out_archive} (LZMA2 preset=8)...")
    os.makedirs(os.path.dirname(out_archive), exist_ok=True)
    tmp_out = out_archive + ".tmp"
    t1 = time.time()

    written_paths: set[str] = set()
    total_uncompressed = 0
    file_count = 0
    symlink_count = 0

    def add_bytes_entry(out_tf: tarfile.TarFile, arcpath: str, payload: bytes, mode: int) -> None:
        nonlocal total_uncompressed, file_count
        arcpath = arcpath.lstrip("/")
        if arcpath in written_paths:
            return
        written_paths.add(arcpath)
        ti = tarfile.TarInfo(name=arcpath)
        ti.size = len(payload)
        ti.mode = mode
        ti.mtime = 1700000000
        ti.uid = 0
        ti.gid = 0
        ti.uname = ""
        ti.gname = ""
        out_tf.addfile(ti, io.BytesIO(payload))
        total_uncompressed += len(payload)
        file_count += 1

    def add_symlink_entry(out_tf: tarfile.TarFile, arcpath: str, target: str) -> None:
        nonlocal symlink_count
        arcpath = arcpath.lstrip("/")
        if arcpath in written_paths:
            return
        written_paths.add(arcpath)
        ti = tarfile.TarInfo(name=arcpath)
        ti.type = tarfile.SYMTYPE
        ti.linkname = target
        ti.mode = 0o777
        ti.mtime = 1700000000
        ti.uid = 0
        ti.gid = 0
        out_tf.addfile(ti)
        symlink_count += 1

    with lzma.open(tmp_out, "wb", preset=8) as xzf:
        with tarfile.open(fileobj=xzf, mode="w", format=tarfile.PAX_FORMAT) as out_tf:
            # Top-level Debian usrmerge symlinks so /lib/... and /lib64/... resolve identically to /usr/lib/...
            add_symlink_entry(out_tf, "lib", "usr/lib")
            add_symlink_entry(out_tf, "lib64", "usr/lib")

            # Official Debian Bookworm Xvfb + tiny dash /bin/sh
            add_bytes_entry(out_tf, "usr/bin/Xvfb", xvfb_bytes, 0o755)
            add_bytes_entry(out_tf, "bin/sh", dash_bytes, 0o755)
            add_symlink_entry(out_tf, "usr/bin/sh", "../../bin/sh")

            # Minimal clean /etc files
            add_bytes_entry(
                out_tf,
                "etc/passwd",
                b"root:x:0:0:root:/root:/bin/sh\nneostream:x:1000:1000:NeoStream:/home/neostream:/bin/sh\n",
                0o644,
            )
            add_bytes_entry(
                out_tf,
                "etc/group",
                b"root:x:0:\nneostream:x:1000:\n",
                0o644,
            )
            add_bytes_entry(
                out_tf,
                "etc/machine-id",
                b"4e656f53747265616d30303030303031\n",
                0o644,
            )
            add_bytes_entry(
                out_tf,
                "etc/services",
                b"http 80/tcp\nhttps 443/tcp\ndomain 53/udp\ndomain 53/tcp\n",
                0o644,
            )
            add_bytes_entry(
                out_tf,
                "etc/protocols",
                b"ip 0 IP\nicmp 1 ICMP\ntcp 6 TCP\nudp 17 UDP\n",
                0o644,
            )

            # Stream selected entries sequentially from input_tar
            with tarfile.open(input_tar, "r|gz") as in_tf:
                for m in in_tf:
                    norm = "/" + m.name.lstrip("./")
                    if norm not in selected:
                        continue
                    dest = map_dest_path(norm).lstrip("/")
                    if is_banned(dest):
                        raise RuntimeError(f"Banned file leaked into staging: {dest}")
                    if m.issym():
                        add_symlink_entry(out_tf, dest, m.linkname)
                    elif m.isfile():
                        ef = in_tf.extractfile(m)
                        if ef is None:
                            continue
                        payload = ef.read()
                        mode = m.mode & 0o777
                        if mode == 0:
                            mode = 0o644
                        add_bytes_entry(out_tf, dest, payload, mode)

    os.replace(tmp_out, out_archive)
    compressed_bytes = os.path.getsize(out_archive)
    sha256 = hashlib.sha256()
    with open(out_archive, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            sha256.update(chunk)
    digest = sha256.hexdigest()

    print(
        f"      Compressed in {time.time()-t1:.1f}s | "
        f"files={file_count}, symlinks={symlink_count} | "
        f"uncompressed={total_uncompressed/(1024*1024):.2f} MB -> "
        f"archive={compressed_bytes/(1024*1024):.2f} MB"
    )

    # Remove legacy placeholder archive if present
    placeholder = os.path.join(
        project_root, "app", "src", "main", "assets", "micro_runtime", "neostream-runtime-placeholder.tar.xz"
    )
    if os.path.exists(placeholder):
        os.remove(placeholder)
        print(f"      Removed legacy placeholder: {placeholder}")

    print(f"[5/5] Updating {manifest_path}...")
    manifest = {
        "schemaVersion": 2,
        "mode": "production",
        "architecture": "arm64-v8a",
        "engine": "micro-firefox-esr",
        "displayServer": "xvfb-shm-bridge",
        "audioBackend": "pulseaudio-unix-shm",
        "glibcVersion": "2.36",
        "widevineVersion": "4.10.3112.0",
        "archiveName": "neostream_micro_runtime_arm64.tar.xz",
        "archiveAssetPath": "neostream_micro_runtime_arm64.tar.xz",
        "archiveBytes": compressed_bytes,
        "uncompressedBytes": total_uncompressed,
        "fileCount": file_count,
        "symlinkCount": symlink_count,
        "sha256": digest,
        "zeroDebian": True,
        "zeroProot": True,
        "zeroXvnc": True,
        "zeroTcpMedia": True,
        "zeroFlagSecure": True,
        "notes": "Real ARM64 Micro-Runtime extracted from Debian Bookworm Firefox ESR + Official Google Widevine CDM 4.10.3112.0 + Xvfb SHM + Zero-TCP PulseAudio.",
    }
    os.makedirs(os.path.dirname(manifest_path), exist_ok=True)
    with open(manifest_path, "w", encoding="utf-8") as mf:
        json.dump(manifest, mf, indent=2)
        mf.write("\n")

    print("[DONE] Real NeoStream Micro-Runtime ready:", out_archive)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
