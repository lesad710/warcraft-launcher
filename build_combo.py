#!/usr/bin/env python3
"""Packs the combined Warcraft launcher APK (World of Warcraft + Warcraft III).

Inputs, all built beforehand:
  - WoWee's Android build (src/android: ./gradlew assembleDebug) - libwowee.so,
    libSDL3.so, libc++_shared.so, its resources and staged assets;
  - OpenRealm's Warcraft III natives built against SDL2 renamed to
    org.libsdl2.app (cmake packaging/android -> wc3-native/);
  - WoWee's asset extractor for Android (extractor/build/libwowee_extract.so).

Java (both SDLs, both games, the hub) is compiled here, then aapt2 / d8 /
zipalign / apksigner make the APK, the way OpenRealm's build_probe.py does.

  JAVA_HOME=... python3 build_combo.py [--install SERIAL]
"""
import argparse
import os
import shutil
import subprocess
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
WOW = HERE.parent / "src"
WC3 = HERE.parent / "warcraft3/open-realm"
SDK = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk"))
TOOLS = SDK / "build-tools/35.0.0"
ANDROID_JAR = SDK / "platforms/android-35/android.jar"
NDK = SDK / "ndk/28.2.13676358"
STRIP = NDK / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"


def run(*args, **kw):
    args = [str(a) for a in args]
    print("+", " ".join(args[:6]) + (" ..." if len(args) > 6 else ""), flush=True)
    subprocess.run(args, check=True, **kw)


def find_one(root: Path, name: str) -> Path:
    hits = sorted(root.rglob(name), key=lambda p: p.stat().st_mtime, reverse=True)
    if not hits:
        raise SystemExit(f"missing {name} under {root}")
    return hits[0]


def make_kiln_runtime(out: Path) -> Path:
    """Kiln's Python side for the phone, unpacked by the launcher into files/kiln:
    py/stdlib.zip, py/lib-dynload, py/site-packages (numpy, Pillow and their native
    libraries from Chaquopy) and kiln/ (kiln.py, kilnlib, the bakers)."""
    kn = HERE / "kiln-native"
    kiln = HERE.parent / "kiln"
    dst = out / "kiln-runtime.zip"
    skip_dirs = {"__pycache__", "build", "tests", "src", "gui", "packaging", ".git"}
    with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as z:
        z.write(kn / "../deps/pydl/target-3.13.16-0-stdlib.zip", "py/stdlib.zip")
        for root, prefix in ((kn / "py/lib-dynload/arm64-v8a", "py/lib-dynload"),
                             (kn / "stage/py/site-packages", "py/site-packages")):
            for f in sorted(root.rglob("*")):
                if f.is_file() and "__pycache__" not in f.parts:
                    z.write(f, f"{prefix}/{f.relative_to(root).as_posix()}")
        z.write(kiln / "kiln.py", "kiln/kiln.py")
        for top in ("kilnlib", "bakers"):
            for f in sorted((kiln / top).rglob("*")):
                rel = f.relative_to(kiln)
                if f.is_file() and not (set(rel.parts[:-1]) & skip_dirs) and f.suffix != ".pyc":
                    z.write(f, f"kiln/{rel.as_posix()}")
    return dst


OFFLINE = HERE.parent / "offline"
# The offline server (AzerothCore + MariaDB, built by offline/tools/build-android.sh): the
# launcher runs these as child processes, so they ship as lib*.so too.
OFFLINE_EXES = {"mariadbd": "libmariadbd.so", "mariadb": "libmariadbcli.so", "authserver": "libacauth.so",
                "worldserver": "libacworld.so", "map_extractor": "libac_mapextract.so",
                "vmap4_extractor": "libac_vmapextract.so", "vmap4_assembler": "libac_vmapassemble.so"}


def make_offline_runtime(out: Path) -> Path:
    """MariaDB's share files and system-table bootstrap, the server configs' templates
    (unpacked by the launcher into files/offline/runtime)."""
    st = OFFLINE / "stage"
    ac = OFFLINE / "src/ac-repack"  # the repack build's core, when present
    if not ac.is_dir():
        ac = OFFLINE / "src/ac-bots"
    repack_conf = st / "repack-conf"
    dst = out / "offline-runtime.zip"
    with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted((st / "db").rglob("*")):
            if f.is_file():
                z.write(f, f"db/{f.relative_to(st / 'db').as_posix()}")
        auth_conf = repack_conf / "authserver.conf"
        world_conf = repack_conf / "worldserver.conf"
        if not auth_conf.is_file():
            auth_conf = ac / "src/server/apps/authserver/authserver.conf.dist"
        if not world_conf.is_file():
            world_conf = ac / "src/server/apps/worldserver/worldserver.conf.dist"
        z.write(auth_conf, "conf/authserver.conf.dist")
        z.write(world_conf, "conf/worldserver.conf.dist")
        # mod-playerbots: config template and the one-shot SQL bundle for its own database
        bots = ac / "modules/mod-playerbots"
        if not bots.is_dir():
            bots = OFFLINE / "src/ac-bots/modules/mod-playerbots"
        if (bots / "conf/playerbots.conf.dist").is_file():
            z.write(bots / "conf/playerbots.conf.dist", "conf/playerbots.conf.dist")
        if (st / "bots-setup.sql").is_file():
            z.write(st / "bots-setup.sql", "bots-setup.sql")
        # A ready solo plugin, installed on the first launch if the player has no plugin yet.
        if (HERE / "mods/solo.conf").is_file():
            z.write(HERE / "mods/solo.conf", "plugins/solo.conf")
    return dst


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--install", metavar="SERIAL", help="adb install on this device")
    ap.add_argument("--music", action="store_true", help="include WoWee's original music assets")
    ap.add_argument("--without-offline", action="store_true", help="build without offline server executables")
    args = ap.parse_args()
    java_home = Path(os.environ["JAVA_HOME"])
    out = HERE / "out"
    if out.exists():
        shutil.rmtree(out)
    (out / "classes").mkdir(parents=True)
    (out / "dex").mkdir()
    (out / "lib").mkdir()

    # ---- native libraries
    wow_obj = WOW / "android/app/build/intermediates"
    # All WoWee libraries must come from one release variant. Picking each by
    # newest mtime could mix debug and release objects from interleaved builds.
    wow_release = wow_obj / "merged_native_libs/release"
    libs = {
        "libwowee.so": find_one(wow_release, "libwowee.so"),
        "libSDL3.so": find_one(wow_release, "libSDL3.so"),
        "libc++_shared.so": find_one(wow_release, "libc++_shared.so"),
        "libSDL2.so": HERE / "wc3-native/sdl/libSDL2.so",
        "libwowee_extract.so": HERE / "extractor/build/libwowee_extract.so",
        "libwowpsp.so": HERE.parent / "ambernic-port/build-android/libwowpsp.so",
        "libd2recomp.so": HERE.parent / "d2recomp/build-android/libd2recomp.so",
        "libdevilutionx.so": HERE.parent / "devilutionx/build-android/libdevilutionx.so",
    }
    for name in ("warcraft3", "realm_shared", "realm_sheet", "realm_jass", "realm_renderer", "realm_game", "realm_menu", "mpqcheck"):
        libs[f"lib{name}.so"] = HERE / f"wc3-native/lib{name}.so"
    # Kiln on the phone (the light version's data from the player's own MPQs): its
    # converters and a python executable are run as child processes, so they ship as
    # lib*.so (the only files Android lets an app execute); Chaquopy's libpython next to them.
    kn = HERE / "kiln-native"
    for exe in sorted((kn / "out/bin").iterdir()):
        libs[f"libkiln_{exe.name}.so"] = exe
    libs["libkilnpython.so"] = kn / "py/kilnpython"
    for so in sorted((kn / "py/jniLibs/arm64-v8a").glob("*.so")):
        libs[so.name] = so
    if not args.without_offline:
        missing = [exe for exe in OFFLINE_EXES if not (OFFLINE / "stage" / exe).is_file()]
        if missing:
            raise SystemExit("missing offline executables: " + ", ".join(missing) + " (or pass --without-offline)")
        for exe, name in OFFLINE_EXES.items():
            libs[name] = OFFLINE / "stage" / exe
    for name, src in libs.items():
        dst = out / "lib" / name
        run(STRIP, "--strip-debug", "-o", dst, src)
    kiln_zip = make_kiln_runtime(out)
    offline_zip = make_offline_runtime(out)

    # ---- java
    sources = sorted((HERE / "java").rglob("*.java"))
    boot = os.pathsep.join(map(str, (TOOLS / "core-lambda-stubs.jar", ANDROID_JAR)))
    run(java_home / "bin/javac", "-source", "8", "-target", "8", "-nowarn", "-Xlint:-options",
        "-bootclasspath", boot, "-cp", ANDROID_JAR, "-d", out / "classes", *sources)
    jar = out / "classes.jar"
    with zipfile.ZipFile(jar, "w") as z:
        for p in sorted((out / "classes").rglob("*.class")):
            z.write(p, p.relative_to(out / "classes"))
    run(TOOLS / "d8", "--lib", ANDROID_JAR, "--min-api", "30", "--output", out / "dex", jar)

    # ---- resources (WoWee's icons, strings and fullscreen style)
    compiled = out / "res.zip"
    run(TOOLS / "aapt2", "compile", "--dir", HERE / "res", "-o", compiled)
    unsigned = out / "unsigned.apk"
    # VERSION: "<versionCode> <versionName>"; the launcher's updater compares versionCode
    # with the latest GitHub release's tag (v<versionCode>)
    code, name = (HERE / "VERSION").read_text().split()[:2]
    run(TOOLS / "aapt2", "link", "-I", ANDROID_JAR, "--manifest", HERE / "AndroidManifest.xml",
        "--version-code", code, "--version-name", name, "--replace-version",
        "-R", compiled, "--auto-add-overlay", "-o", unsigned)

    # ---- dex, libs, assets
    staged = WOW / "android/app/build/staged-assets"
    staged_music = WOW / "android/app/build/staged-music"
    with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as apk:
        apk.write(out / "dex/classes.dex", "classes.dex")
        for name in libs:
            apk.write(out / "lib" / name, f"lib/arm64-v8a/{name}")
        apk.write(kiln_zip, "assets/kiln-runtime.zip", compress_type=zipfile.ZIP_STORED)
        apk.write(offline_zip, "assets/offline-runtime.zip", compress_type=zipfile.ZIP_STORED)
        apk.write(HERE / "psp/wowee.cfg", "assets/psp-wowee.cfg")
        roots = [staged] + ([staged_music] if args.music else [])
        for root in roots:
            for p in sorted(root.rglob("*")):
                if p.is_file():
                    apk.write(p, f"assets/{p.relative_to(root).as_posix()}")
        for src_dir, target in ((WC3 / "share", "share"), (WC3 / "games/warcraft-3/share", "share/warcraft-3")):
            for p in sorted(src_dir.rglob("*")):
                if p.is_file():
                    apk.write(p, f"assets/{target}/{p.relative_to(src_dir).as_posix()}")
        # DevilutionX's own UI art, fonts and translations, read from the APK root through SDL's asset paths
        d1 = HERE.parent / "devilutionx/android-project/app/src/main/assets"
        for p in sorted(d1.rglob("*")):
            if p.is_file():
                apk.write(p, f"assets/{p.relative_to(d1).as_posix()}")
        # the patched common.j for 1.24+ maps (DotA), installed the same way as the desktop Makefile's install-share
        apk.write(WC3 / "games/warcraft-3/game/common.txt", "assets/share/warcraft-3/Scripts/OpenRealmCommon.j")

    aligned = out / "aligned.apk"
    run(TOOLS / "zipalign", "-f", "-P", "16", "4", unsigned, aligned)
    key = HERE / "debug.keystore"
    if not key.exists():
        run(java_home / "bin/keytool", "-genkeypair", "-keystore", key, "-storepass", "android", "-keypass",
            "android", "-alias", "androiddebugkey", "-dname", "CN=Warcraft Launcher Debug", "-keyalg", "RSA",
            "-validity", "10000")
    apk = HERE / "Blizz4A.apk"
    run(TOOLS / "apksigner", "sign", "--ks", key, "--ks-pass", "pass:android", "--out", apk, aligned)
    print(f"APK: {apk} ({apk.stat().st_size / 1048576:.1f} MB)")
    if args.install:
        run(SDK / "platform-tools/adb", "-s", args.install, "install", "-r", apk)


if __name__ == "__main__":
    main()
