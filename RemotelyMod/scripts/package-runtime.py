import argparse
import base64
import hashlib
import io
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


def put(jar, path, content):
    jar.writestr(ZipInfo(path), content)


def pack_asset(name):
    return name.startswith("assets/") and any(folder in name for folder in ("/font/", "/shaders/"))


MANIFEST = "META-INF/MANIFEST.MF"
JARJAR = "META-INF/jarjar/metadata.json"
SHARED = {"rescreen", "rebase", "remodel", "resynccore"}
PLATFORM = ("net/minecraft/", "net/fabricmc/", "net/neoforged/", "com/mojang/", "org/lwjgl/", "com/sun/jna/",
            "com/google/gson/", "com/google/common/", "org/objectweb/asm/", "org/slf4j/", "org/joml/")
RESERVED = ("redxax/oxy/remotely/universal/", "redxax/oxy/remotely/shell/", "restudio/distribution/")


def files(jar):
    names = [name for name in jar.namelist() if not name.endswith("/")]
    if len(set(names)) != len(names):
        raise ValueError(f"Duplicate entries in {jar.filename}")
    return names


def members(jar):
    return set(files(jar)) - {MANIFEST, "fabric.mod.json"}


def same_rtc(left, right):
    with ZipFile(io.BytesIO(left)) as current, ZipFile(io.BytesIO(right)) as prior:
        jars = current.namelist()
        if not jars or jars != prior.namelist() or len(set(jars)) != len(jars):
            return False
        for path in jars:
            if not path.endswith(".jar"):
                return False
            first, second = current.read(path), prior.read(path)
            if first == second:
                continue
            with ZipFile(io.BytesIO(first)) as a, ZipFile(io.BytesIO(second)) as b:
                names = set(files(a))
                if not names or names != set(files(b)):
                    return False
                if any(a.read(name) != b.read(name) for name in names):
                    return False
    return True


def same_entry(name, current, prior):
    return current == prior or name == "reproxy/rtc/runtime.zip" and same_rtc(current, prior)


def project(args, source, pinned=None):
    with ZipFile(args.application) as app, ZipFile(args.network) as network:
        payload = {name: app.read(name) for name in members(app)}
        if "redxax/oxy/remotely/RemotelyClient.class" not in payload:
            raise ValueError("Expected the thin Remotely application JAR")
        for name in members(network):
            if name in payload:
                raise ValueError(f"NetworkCore overlaps application at {name}")
            payload[name] = network.read(name)
    if pinned is None:
        missing = {name for name in payload if name.endswith(".class")} - set(source.namelist())
        if missing:
            raise ValueError(f"Application classes missing from universal archive: {sorted(missing)[:3]}")
    neo = json.loads(source.read(JARJAR))
    paths = {item["path"] for item in neo["jars"]}
    move = {item["path"] for item in neo["jars"] if item["identifier"]["artifact"] in SHARED}
    if len(move) != len(SHARED):
        raise ValueError("Missing or duplicate shared libraries")
    if pinned is None:
        fabric = {item["file"] for item in json.loads(source.read("fabric.mod.json"))["jars"]}
        if not move <= fabric:
            raise ValueError("Inconsistent shared library metadata")
        paths.update(fabric)
    else:
        pinned_paths = {item["path"] for item in json.loads(pinned.read(JARJAR))["jars"]}
        if not pinned_paths <= paths - move:
            raise ValueError("Host dependency removed or transferred to the runtime")
        move.update(paths - pinned_paths)
    removed = set()
    retained = set()
    for path in sorted(paths):
        with ZipFile(io.BytesIO(source.read(path))) as library:
            names = members(library)
            if path in move:
                for name in sorted(names):
                    if name.endswith("module-info.class"):
                        continue
                    if name in payload or name.startswith(("META-INF/services/", "META-INF/versions/")) or name.endswith((".dll", ".so", ".dylib")):
                        raise ValueError(f"Cannot merge {path} at {name}")
                    payload[name] = library.read(name)
            elif not any(n.endswith(".class") for n in names & payload.keys()):
                if pinned is not None:
                    with ZipFile(io.BytesIO(pinned.read(path))) as prior:
                        if names != members(prior) or any(not same_entry(name, library.read(name), prior.read(name)) for name in names):
                            raise ValueError(f"Host dependency changed: {path}")
                retained.update(n for n in names if n.endswith(".class"))
                continue
            elif not path.startswith("META-INF/jars/") or not names <= payload.keys() or any(library.read(n) != payload[n] for n in names):
                raise ValueError(f"Conflicting nested dependency {path}")
            removed.add(path)
    for name in payload:
        if name.endswith(".class") and name.startswith(PLATFORM):
            raise ValueError(f"Runtime overlaps Minecraft at {name}")
    for name in retained | payload.keys():
        if name.startswith(RESERVED):
            raise ValueError(f"Bootstrap class supplied outside shell: {name}")
    duplicates = retained & payload.keys()
    if duplicates:
        raise ValueError(f"Classes present in both runtime and host: {sorted(duplicates)[:3]}")
    return payload, removed


def write_runtime(path, payload, version, previous=None):
    if not re.fullmatch(r"[0-9][a-zA-Z0-9._+-]{0,49}", version):
        raise ValueError("Invalid Remotely version")
    attribute = f"Implementation-Version: {version}"
    if len(attribute) > 72:
        attribute = attribute[:72] + "\r\n " + attribute[72:]
    with ZipFile(path, "w") as runtime:
        put(runtime, MANIFEST, f"Manifest-Version: 1.0\r\nMain-Class: redxax.oxy.remotely.RemotelyInit\r\n{attribute}\r\n\r\n".encode("ascii"))
        if previous is not None:
            from core.desktop_runtime import write_payload
            write_payload(runtime, payload, payload.__getitem__, previous)
        else:
            for name in sorted(payload):
                runtime.writestr(ZipInfo(name), payload[name], compress_type=ZIP_DEFLATED)


def split(args, adapter, runtime_path):
    with ZipFile(args.universal) as source, ZipFile(adapter, "w") as target:
        payload, removed = project(args, source)
        mod = json.loads(source.read("fabric.mod.json"))
        neo = json.loads(source.read(JARJAR))
        mod["jars"] = [item for item in mod["jars"] if item["file"] not in removed]
        neo["jars"] = [item for item in neo["jars"] if item["path"] not in removed]
        metadata = {"fabric.mod.json": mod, JARJAR: neo}
        for entry in source.infolist():
            name = entry.filename
            if entry.is_dir() or name in removed:
                continue
            content = json.dumps(metadata[name]).encode() if name in metadata else source.read(entry)
            if name in payload:
                if payload[name] != content:
                    raise ValueError(f"Application differs from universal archive at {name}")
                if not pack_asset(name):
                    continue
                del payload[name]
            if name.endswith(".class") and not name.startswith("redxax/oxy/remotely/universal/"):
                raise ValueError(f"Unexpected class left in adapter at {name}")
            target.writestr(ZipInfo(name), content, compress_type=ZIP_DEFLATED)
        write_runtime(runtime_path, payload, mod["version"])
        return mod


def check(args, adapter, runtime, bootstrap):
    with ZipFile(adapter) as archive:
        index = archive.getinfo("remotely-variants.properties")
        if not 0 < index.file_size <= 262144:
            raise ValueError("Invalid Minecraft variant index size")
        targets = set()
        for line in archive.read(index).decode().splitlines():
            if not line.strip() or line.startswith("#") or re.match(r"v[0-9]+\.", line):
                continue
            match = re.fullmatch(r"(fabric|neoforge)\.([0-9][A-Za-z0-9._-]{0,62})=v[0-9]+", line)
            if not match:
                raise ValueError(f"Invalid Minecraft target: {line}")
            target = "-".join(match.groups())
            if target in targets:
                raise ValueError(f"Duplicate Minecraft target: {target}")
            targets.add(target)
        if not 0 < len(targets) <= 1024:
            raise ValueError("Invalid Minecraft target count")
        print("Minecraft targets:", ", ".join(sorted(targets)))
    checker = Path(__file__).with_name("VariantCheck.java")
    subprocess.run([args.java, "-Djava.io.tmpdir=" + tempfile.gettempdir(), "--class-path", args.asm,
                    checker, adapter, runtime, bootstrap], check=True)


def check_published(args, candidate):
    with tempfile.TemporaryDirectory() as work, ZipFile(args.host) as host, ZipFile(candidate) as runtime:
        members(host)
        adapter = Path(work) / "adapter.jar"
        data = host.read("META-INF/remotely/adapter.jar")
        properties = dict(line.split("=", 1) for line in host.read("META-INF/restudio/distribution.properties").decode().splitlines())
        if hashlib.sha256(data).hexdigest() != properties["hostContract"]:
            raise ValueError("Adapter digest differs from the host contract")
        seed_info = host.getinfo("META-INF/remotely/application.jar")
        if not 0 < seed_info.file_size <= 512 << 20 or str(seed_info.file_size) != properties.get("size"):
            raise ValueError("Host seed size does not match the descriptor")
        with host.open(seed_info) as seed:
            if file_digest(seed) != properties["sha256"]:
                raise ValueError("Host seed does not match the descriptor")
        adapter.write_bytes(data)
        with ZipFile(adapter) as source:
            members(source)
            if source.read("remotely-variants.properties") != host.read("remotely-variants.properties"):
                raise ValueError("Host and adapter target indexes differ")
            owned = set(source.namelist()) | set(host.namelist())
            for path in source.namelist():
                if path.startswith(("META-INF/jarjar/", "META-INF/jars/")) and path.endswith(".jar"):
                    with ZipFile(io.BytesIO(source.read(path))) as library:
                        owned.update(library.namelist())
            if "fabric.mod.json" in runtime.NameToInfo or "META-INF/neoforge.mods.toml" in runtime.NameToInfo:
                raise ValueError("The application cannot register another mod")
            if MANIFEST in runtime.NameToInfo and re.search(rb"(?im)^Class-Path:", runtime.read(MANIFEST)):
                raise ValueError("The Minecraft runtime cannot introduce an external class path")
            for name in members(runtime):
                if name.startswith(("META-INF/versions/", "META-INF/restudio/", "META-INF/remotely/")) or name in ("remotely-variants.properties", JARJAR):
                    raise ValueError(f"Reserved runtime entry {name}")
                if name.endswith(".class") and (name in owned or name.startswith(RESERVED + PLATFORM)):
                    raise ValueError(f"Runtime overlaps Minecraft host at {name}")
        check(args, adapter, candidate, args.host)


def publish_files(candidate, target, descriptor):
    sidecar = candidate.with_suffix(".json")
    sidecar.write_bytes((json.dumps(descriptor, sort_keys=True) + "\n").encode())
    os.replace(candidate, target)
    os.replace(sidecar, str(target) + ".json")


def file_digest(stream):
    digest = hashlib.sha256()
    while block := stream.read(1024 * 1024):
        digest.update(block)
    return digest.hexdigest()


def runtime_candidate(args, candidate, *, previous=None, development_controller=None):
    with ZipFile(args.host) as host, ZipFile(args.dependencies) as dependencies:
        descriptor = dict(line.split("=", 1) for line in host.read("META-INF/restudio/distribution.properties").decode().splitlines())
        with ZipFile(io.BytesIO(host.read("META-INF/remotely/adapter.jar"))) as adapter:
            payload, _ = project(args, dependencies, adapter)
            for name in list(payload):
                if pack_asset(name):
                    if name not in adapter.NameToInfo or adapter.read(name) != payload.pop(name):
                        raise ValueError(f"Minecraft resource requires a new host: {name}")
            if development_controller:
                from core.desktop_runtime import controller_assets, controller_bundle, pin_controller
                assets = controller_assets(previous, minecraft=True) if previous is not None else controller_bundle(host, descriptor)
                with ZipFile(development_controller) as development:
                    names = pin_controller(development.read, payload, assets, True)
                payload = {name: payload[name] for name in names - assets.keys()}
                payload.update(assets)
            write_runtime(candidate, payload, args.version, previous)
    with candidate.open("rb") as stream:
        digest = file_digest(stream)
    descriptor.update(version=args.version, java=21, sha256=digest, size=candidate.stat().st_size)
    return descriptor


def runtime_only(args):
    with args.host.open("rb") as stream:
        if file_digest(stream) != args.host_sha256:
            raise ValueError("Unexpected Minecraft host SHA-256")
    args.runtime.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.runtime.parent) as work:
        candidate = Path(work) / "application.jar"
        descriptor = runtime_candidate(args, candidate)
        check_published(args, candidate)
        publish_files(candidate, args.runtime, descriptor)


def fabric_resources(adapter, metadata):
    mod = json.loads(adapter.read("fabric.mod.json"))
    metadata.update({key: mod[key] for key in ("name", "description", "authors", "contact", "license", "icon")})
    return {"fabric.mod.json": json.dumps(metadata).encode(), mod["icon"]: adapter.read(mod["icon"])}


def assemble(args):
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.runtime.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as work:
        adapter = Path(work) / "adapter.jar"
        runtime = Path(work) / "application.jar"
        shell = Path(work) / "shell.jar"
        mod = split(args, adapter, runtime)
        check(args, adapter, runtime, args.bootstrap)
        version = mod["version"]
        package = "redxax.oxy.remotely.shell."
        resource = "META-INF/remotely/"
        metadata = dict(schemaVersion=1, id="remotely_shell", version=version,
                        depends=mod["depends"], jars=[dict(file=resource + "adapter.jar")],
                        entrypoints=dict(preLaunch=[package + "FabricRuntime"]))
        with ZipFile(shell, "w") as jar, ZipFile(args.bootstrap) as bootstrap:
            put(jar, "META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\r\nAutomatic-Module-Name: dev.restudio.remotely.shell\r\n\r\n")
            put(jar, "META-INF/services/net.neoforged.neoforgespi.locating.IModFileCandidateLocator", (package + "NeoForgeRuntime\n").encode())
            with ZipFile(adapter) as source:
                for name, data in fabric_resources(source, metadata).items():
                    put(jar, name, data)
                put(jar, "remotely-variants.properties", source.read("remotely-variants.properties"))
            for path in sorted(args.classes.rglob("*.class")):
                put(jar, path.relative_to(args.classes).as_posix(), path.read_bytes())
            for name in sorted(bootstrap.namelist()):
                if name.startswith("restudio/distribution/") and not name.endswith("/"):
                    put(jar, name, bootstrap.read(name))
            for name in ("FabricRuntime", "NeoForgeRuntime", "RuntimeFiles"):
                jar.getinfo(package.replace(".", "/") + name + ".class")
            jar.getinfo("restudio/distribution/MinecraftRuntime.class")
            if args.keys:
                keys = args.keys.read_bytes()
                if not keys.strip() or len(keys) > 16384:
                    raise ValueError("Invalid publisher key list")
                for line in keys.splitlines():
                    if line.strip():
                        key = base64.b64decode(line, validate=True)
                        if len(key) != 44 or not key.startswith(bytes.fromhex("302a300506032b6570032100")):
                            raise ValueError("Expected Ed25519 SPKI keys")
                put(jar, "META-INF/restudio/distribution.keys", keys)
            digests = {}
            for path in (adapter, runtime):
                data = path.read_bytes()
                digest = hashlib.sha256(data)
                digests[path.stem] = digest.hexdigest()
                put(jar, resource + path.name, data)
                print(f"{path.stem} {digest.hexdigest()} {len(data)} bytes")
            descriptor = dict(product="remotely", channel=args.channel, target="minecraft", hostContract=digests["adapter"],
                              version=version, sha256=digests["application"], java=21, size=runtime.stat().st_size)
            put(jar, "META-INF/restudio/distribution.properties", "".join(f"{key}={value}\n" for key, value in descriptor.items()).encode())
        publish_files(runtime, args.runtime, descriptor)
        os.replace(shell, args.output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Package the Remotely universal host and its bundled application")
    parser.add_argument("--host", type=Path, help="Check a runtime against an existing host without assembling")
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--dependencies", type=Path, help="Build a runtime for --host from normalized Minecraft dependencies")
    parser.add_argument("--host-sha256")
    parser.add_argument("--version")
    for option in ("universal", "application", "network", "classes", "bootstrap", "asm", "output", "keys"):
        parser.add_argument("--" + option, type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--channel", choices=("stable", "beta", "alpha", "dev"))
    args = parser.parse_args()
    if not args.asm:
        cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
        args.asm = next(cache.glob("org.ow2.asm/asm/9.9.1/*/asm-9.9.1.jar"), None)
        if not args.asm:
            parser.error("Provide the ASM core JAR with --asm")
    if args.dependencies:
        if not all((args.host, args.host_sha256, args.application, args.network, args.version)) or not re.fullmatch(r"[0-9][A-Za-z0-9._+-]{0,127}", args.version):
            parser.error("Runtime packaging requires --host --host-sha256 --application --network --version")
        if args.runtime.resolve() in {path.resolve() for path in (args.host, args.dependencies, args.application, args.network)}:
            parser.error("Use a separate runtime output")
        runtime_only(args)
    elif args.host:
        check_published(args, args.runtime)
    else:
        if not all((args.universal, args.application, args.network, args.classes, args.bootstrap, args.output, args.channel)):
            parser.error("Packaging requires --universal --application --network --classes --bootstrap --output --channel")
        inputs = {path.resolve() for path in (args.universal, args.application, args.bootstrap, args.network, args.asm, args.keys) if path}
        outputs = [args.output.resolve(), args.runtime.resolve(), Path(str(args.runtime) + ".json").resolve()]
        if inputs.intersection(outputs) or len(set(outputs)) != len(outputs):
            parser.error("Use distinct output paths separate from input archives")
        assemble(args)
