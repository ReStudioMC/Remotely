import argparse
import hashlib
import os
import re
import sys
import tempfile
from collections import deque
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("packager", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("classpath", type=Path, nargs="+")
    roots_option = parser.add_mutually_exclusive_group(required=True)
    roots_option.add_argument("--roots", type=Path, action="append")
    roots_option.add_argument("--class", dest="library_roots", action="append")
    args = parser.parse_intermixed_args()
    sys.path.insert(0, str(args.packager))
    from controller import FORBIDDEN, load_inputs, put, symbols, write_zip

    owners = []
    if args.roots:
        terminal = [path for path in args.classpath if path.name.startswith("jediterm-core-") and path.suffix == ".jar"]
        if len(terminal) != 1:
            raise ValueError("Exactly One Jediterm Core Artifact Is Required")
        owners.append({"prefix": "com/jediterm/", "path": str(terminal[0]), "sha256": hashlib.sha256(terminal[0].read_bytes()).hexdigest()})
    classes, resources, _, owned = load_inputs([str(path) for path in args.classpath], owners)
    roots = {item.relative_to(root).as_posix() for root in args.roots or [] for item in root.rglob("*.class")}
    pending = deque()
    parents = {}
    entries = {}
    jdk = ("java/", "javax/", "jdk/", "sun/", "com/sun/net/httpserver/", "com/sun/management/", "com/sun/security/auth/",
           "com/sun/nio/file/", "org/ietf/jgss/", "org/w3c/dom/", "org/xml/sax/")
    game_libraries = ("com/google/gson/", "com/sun/jna/", "org/slf4j/", "org/apache/logging/log4j/")
    shared = {
        "redxax/oxy/remotely/servercontroller/MinecraftHost",
        "redxax/oxy/remotely/servercontroller/LinkService",
        "redxax/oxy/remotely/servercontroller/PlayerControllerSession",
    }
    forbidden = tuple(prefix for prefix in FORBIDDEN if prefix != "redxax/oxy/remotely/")

    def trace(name, owner):
        parts = [name]
        while owner is not None:
            parts.append(owner)
            owner = parents[owner]
        return " <- ".join(parts)

    def include(name, owner):
        if name in parents:
            return
        if name.startswith(forbidden) or name.rsplit("/", 1)[-1].startswith("Desktop"):
            raise ValueError("Headless Runtime Reaches " + trace(name, owner))
        candidates = owned.get(name) or classes.get(name, ())
        if len(candidates) != 1:
            raise ValueError(f"Expected One Class Owner, Found {len(candidates)}: " + trace(name, owner))
        parents[name] = owner
        pending.append(name)

    def inspect(name, data):
        for reference in sorted(symbols(data)):
            if reference.startswith(("javax/swing/", "javafx/", "java/awt/Window", "java/awt/Toolkit")):
                raise ValueError("Headless Runtime Reaches " + trace(reference, name))
            if not reference.startswith(jdk + game_libraries) and reference.split("$", 1)[0] not in shared:
                include(reference + ".class", name)

    for name in sorted(roots):
        parents[name] = None
        pending.append(name)
    for name in args.library_roots or []:
        include(name.replace(".", "/") + ".class", None)

    while pending:
        name = pending.popleft()
        if name in roots:
            data = next((root / name).read_bytes() for root in args.roots if (root / name).is_file())
        else:
            data = next(iter(owned.get(name) or classes[name]))
            put(entries, name, data)
        inspect(name, data)

    for name in sorted(resources if args.roots else ()):
        sqlite = name.startswith("org/sqlite/native/")
        zstd = re.fullmatch(r"(linux|darwin|win|freebsd|aix)/[^/]+/libzstd-jni-[\d.-]+\.(so|dylib|dll)", name)
        if sqlite or zstd:
            candidates = resources[name]
            if len(candidates) != 1:
                raise ValueError(f"Expected One Native Resource Owner: {name}")
            put(entries, name, next(iter(candidates)))
        if name.startswith("META-INF/") and name.rsplit("/", 1)[-1].upper().startswith(("LICENSE", "NOTICE", "COPYING")):
            for index, content in enumerate(sorted(resources[name])):
                put(entries, f"META-INF/remotely/licenses/{index}/{name}", content)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="runtime-", dir=args.output.parent) as directory:
        staged = Path(directory) / args.output.name
        write_zip(staged, entries)
        os.replace(staged, args.output)


if __name__ == "__main__":
    main()
