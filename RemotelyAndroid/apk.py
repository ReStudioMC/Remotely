import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace
from xml.etree import ElementTree as XML
from zipfile import ZIP_STORED, ZipFile, ZipInfo

WORKSPACE = Path(os.environ["REBUILT_WORKSPACE"])
sys.path.insert(0, str(WORKSPACE / "ReScreen/android"))
import build
from host import run_java, tool
from resolve import jdk

ROOT = Path(__file__).resolve().parent
MAIN = ROOT / "src/main"
PACKAGE = "redxax.oxy.remotely.android"
DESUGAR = "com.android.tools:desugar_jdk_libs:2.1.5"
CONFIG = "com.android.tools:desugar_jdk_libs_configuration:2.1.5"


def flag(name):
    value = os.getenv("RESTUDIO_ANDROID_" + name, "false").lower()
    if value not in ("true", "false", "0", "1"):
        raise ValueError(f"RESTUDIO_ANDROID_{name} requires true or false")
    return "true" if value in ("true", "1") else "false"


def context():
    lock = json.loads((build.ROOT / "dependencies.lock.json").read_bytes())
    product = json.loads((ROOT / "dependencies.lock.json").read_bytes())
    lock["artifacts"].update(product)
    lock["classpath"].extend(k for k in product if k not in (DESUGAR, CONFIG))
    return SimpleNamespace(cache=build.CACHE, lock=lock, stamps={}, digests={}, resolved={}, inputs=set(), jdks={})


def unpack(tmp, ctx, sdk):
    tools = sdk / "build-tools/36.0.0"
    platform = sdk / "platforms/android-36/android.jar"
    cli = sdk / "cmdline-tools/latest/lib"
    cmd = os.pathsep.join(map(str, (cli / "lint-classpath.jar", cli / "profgen-classpath.jar")))
    home = jdk(ctx, 21)
    aapt = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    helper = [tool(home, "java"), "-XX:ActiveProcessorCount=3", "-cp", cmd, ROOT / "AndroidTools.java"]
    manifests = []
    packages = set()
    resources = []
    natives = {}
    for spec in ctx.lock["classpath"]:
        if not spec.endswith("@aar"):
            continue
        folder = tmp / ("dep-" + str(len(manifests)))
        with ZipFile(ctx.artifacts[spec]) as aar:
            for name in aar.namelist():
                if name == "AndroidManifest.xml" or name.startswith("res/"):
                    aar.extract(name, folder)
                elif name.startswith("jni/") and name.endswith(".so"):
                    natives["lib/" + name[4:]] = aar.read(name)
            manifest = folder / "AndroidManifest.xml"
            manifests.append(manifest)
            if "R.txt" in aar.namelist() and aar.read("R.txt").strip():
                packages.add(XML.parse(manifest).getroot().get("package"))
        if (folder / "res").is_dir():
            resources.append(folder / "res")
    resources.append(MAIN / "res")
    source = XML.parse(MAIN / "AndroidManifest.xml").getroot()
    source.set("package", PACKAGE)
    ns = "{" + build.ANDROID + "}"
    code, name = "44", "0.1-canonical27"
    if personal := os.getenv("RESTUDIO_ANDROID_TEST_VERSION"):
        if not re.fullmatch("[0-9][0-9A-Za-z.+-]{0,95}", personal):
            raise ValueError("Invalid Android test version")
        name = personal
    if sys.argv[1:] == ["--direct"]:
        code = os.getenv("RESTUDIO_ANDROID_VERSION_CODE", "")
        name = os.getenv("RESTUDIO_ANDROID_VERSION_NAME", "")
        if not re.fullmatch("[1-9][0-9]{0,9}", code) or not 44 < int(code) <= 2100000000:
            raise ValueError("RESTUDIO_ANDROID_VERSION_CODE must increase beyond 44 and be at most 2100000000")
        if not re.fullmatch("[0-9][0-9A-Za-z.+-]{0,95}", name):
            raise ValueError("RESTUDIO_ANDROID_VERSION_NAME is required")
        direct = XML.parse(ROOT / "src/direct/AndroidManifest.xml").getroot()
        source.insert(0, direct.find("uses-permission"))
        source.find("application").extend(direct.find("application"))
    source.set(ns + "versionCode", code)
    source.set(ns + "versionName", name)
    initial = tmp / "source.xml"
    initial.write_bytes(XML.tostring(source, encoding="utf-8").replace(b"${diagnosticCaptures}", flag("CAPTURE").encode()))
    manifest = tmp / "AndroidManifest.xml"
    run_java([*helper, "manifest", initial, manifest, *manifests], check=True)
    symbols = tmp / "symbols"
    linked = tmp / "resources.apk"
    command = [aapt, "link", "-o", linked, "--java", symbols, "-I", platform, "--manifest", manifest,
               "--auto-add-overlay", "--extra-packages", ":".join(sorted(packages))]
    for i, folder in enumerate(resources):
        compiled = tmp / f"res-{i}.zip"
        subprocess.run([aapt, "compile", "--dir", folder, "-o", compiled], check=True)
        command.extend(["-R", compiled])
    subprocess.run(command, check=True)
    compiled = tmp / "symbols-classes"
    run_java([tool(home, "javac"), "-J-XX:ActiveProcessorCount=4", "-proc:none", "-d", compiled,
              *sorted(symbols.rglob("*.java"))], check=True)
    return linked, compiled, helper, natives


def run_dex(command):
    with tempfile.TemporaryFile(mode="w+t", encoding="utf-8", errors="replace") as log:
        process = run_java(command, stdout=log, stderr=subprocess.STDOUT)
        log.seek(0)
        lines = log.readlines()
        if len(lines) > 100:
            lines = [*lines[:30], f"... omitted {len(lines)-90} diagnostic lines ...\n", *lines[-60:]]
        sys.stderr.writelines(lines)
        process.check_returncode()


def dex(tmp, ctx, sdk, groups):
    d8 = sdk / "cmdline-tools/latest/lib/r8.jar"
    if not d8.is_file():
        d8 = d8.with_name("r8-classpath.jar")
    platform = sdk / "platforms/android-36/android.jar"
    tools = [tool(jdk(ctx, 21), "java"), "-Xmx4g", "-XX:ActiveProcessorCount=4", "-cp", d8]
    config = tmp / "desugar.json"
    with ZipFile(ctx.artifacts[CONFIG]) as jar:
        config.write_bytes(jar.read("META-INF/desugar/d8/desugar.json"))
    args = ["--release", "--min-api", "34", "--lib", platform, "--desugared-lib", config]
    program = tmp / "program.jar"
    with ZipFile(program, "w") as archive:
        for folder in groups:
            for file in sorted(folder.rglob("*.class")):
                archive.write(file, file.relative_to(folder).as_posix())
    result = tmp / "dex"
    libs = tmp / "desugared"
    result.mkdir()
    libs.mkdir()
    run_dex([*tools, "com.android.tools.r8.D8", *args, "--output", result, program, *ctx.runtime])
    run_dex([*tools, "com.android.tools.r8.L8", *args, "--output", libs, ctx.artifacts[DESUGAR], ctx.artifacts[CONFIG]])
    paths = sorted(result.glob("*.dex")) + sorted(libs.glob("*.dex"))
    if not paths or not (result / "classes.dex").is_file():
        raise ValueError("D8 produced no classes.dex")
    return paths


def content():
    for key, path in build.resources().items():
        if not key.startswith("minecraft/entities/"):
            yield "assets/" + key, path
        if build.java_resource(key, path):
            yield key, path
    for repo in ("Rebase", "Remotely"):
        resources = WORKSPACE / repo / "src/main/resources"
        for path in sorted(resources.rglob("*")):
            if not path.is_file():
                continue
            key = path.relative_to(resources).as_posix()
            if key.startswith(("assets/", "worldmap/" if repo == "Rebase" else "server-settings/")):
                yield key, path
            if (repo == "Remotely" and key != "agent/linux-amd64/remotely-agent") or key == "controller/install/unix.sh":
                yield "assets/" + key, path


def assemble(tmp, sdk, ctx, linked, natives, helper, dexes):
    raw = tmp / "unaligned.apk"
    shutil.copyfile(linked, raw)
    dex_names = []
    with ZipFile(raw, "a") as apk:
        for i, file in enumerate(dexes, 1):
            name = "classes.dex" if i == 1 else f"classes{i}.dex"
            apk.writestr(ZipInfo(name), file.read_bytes())
            dex_names.append(name)
        for key, data in sorted(natives.items()):
            apk.writestr(ZipInfo(key), data)
        entries = {}
        for name, file in content():
            if name in entries and entries[name].read_bytes() != file.read_bytes():
                raise ValueError(f"Android package has conflicting resources at {name}")
            entries[name] = file
        for key, file in entries.items():
            build.put(apk, key, file.read_bytes())
        for library in ctx.runtime:
            with ZipFile(library) as jar:
                for key in jar.namelist():
                    if key.endswith(("/", ".class")) or key.startswith("META-INF/") and not key.startswith("META-INF/services/"):
                        continue
                    if key not in apk.NameToInfo:
                        build.put(apk, key, jar.read(key))
    profiles = ["assets/art-profile/baseline.prof", "assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"]
    files = [tmp / f"profile-{i}" for i in range(len(profiles))]
    run_java([*helper, "profile", MAIN / "baseline-prof.txt", raw, *files], check=True)
    with ZipFile(raw, "a") as apk:
        for name, file in zip(profiles, files, strict=True):
            apk.writestr(ZipInfo(name), file.read_bytes(), compress_type=ZIP_STORED)
    target = build.OUT / "Remotely-android-unsigned.apk"
    align = sdk / "build-tools/36.0.0" / ("zipalign.exe" if os.name == "nt" else "zipalign")
    subprocess.run([align, "-P", "16", "4", raw, target], check=True)
    subprocess.run([align, "-c", "-P", "16", "4", target], check=True)
    print(f"Packaged {target.name} with {len(dex_names)} dex files and {len(natives)} native libraries")


def main():
    sdk = build.sdk_home()
    ctx = context()
    with tempfile.TemporaryDirectory(prefix="remotely-android-") as folder:
        tmp = Path(folder)
        publisher = os.getenv("RESTUDIO_ANDROID_STAGING_PUBLISHER", "")
        if publisher and (sys.argv[1:] != ["--direct"] or not re.fullmatch("[A-Za-z0-9+/]{43}=", publisher)):
            raise ValueError("Invalid Android staging publisher")
        channel = os.getenv("RESTUDIO_ANDROID_CHANNEL", "dev" if publisher else "stable")
        if channel not in (("dev", "alpha", "beta") if publisher else ("stable",)):
            raise ValueError("Invalid Android release channel")
        dev = "true" if channel == "dev" else "false" if publisher else flag("SSH_CONTROLLER_DEV")
        (tmp / "BuildConfig.java").write_text(f'package {PACKAGE}; public final class BuildConfig {{ public static final boolean SSH_CONTROLLER_DEV_RELEASES = {dev}; '
                                             f'public static final String RELEASE_CHANNEL = "{channel}"; public static final String STAGING_PUBLISHER = "{publisher}"; }}\n')
        build.resolve_files(ctx)
        linked, symbols, helper, natives = unpack(tmp, ctx, sdk)
        rtc, app = build.compile_sources(tmp, ctx, sdk, product=True)
        dexes = dex(tmp, ctx, sdk, (rtc, app, symbols))
        assemble(tmp, sdk, ctx, linked, natives, helper, dexes)


if __name__ == "__main__":
    build.run(main)
