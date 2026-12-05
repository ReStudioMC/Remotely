import os
import sys
import tempfile
from collections import deque
from pathlib import Path


def main():
    packager, output, *classpath = sys.argv[1:]
    sys.path.insert(0, packager)
    from controller import ReferenceCache, load_inputs, put, write_zip

    classes, resources, _, _ = load_inputs(classpath, [])
    app = "redxax/oxy/remotely/sunscreen/"
    shared = app + "api/"
    product = ("redxax/", "restudio/")
    libraries = ("com/google/gson/", "org/joml/", "net/querz/", "org/jetbrains/annotations/")
    jdk = ("java/", "javax/", "jdk/", "sun/", "com/sun/", "org/w3c/dom/", "org/xml/sax/", "org/ietf/jgss/")
    native_backends = {
        "restudio/rescreen/platform/input/GlfwInputTranslator.class",
        "redxax/restudio/Remodel/graphics/NativeGraphics.class",
        "redxax/restudio/Remodel/graphics/NativeInstancePass.class",
        "redxax/restudio/Remodel/graphics/NativeInstancePass$NativeRows.class",
    }
    entries = {}
    pending = deque(sorted(name for name in classes if name.startswith(app) and not name.startswith(shared)))
    if app + "SunscreenApplication.class" not in pending:
        raise ValueError("Missing SunscreenApplication entry point")
    target = Path(output)
    cache = ReferenceCache(target.parent / "references")
    try:
        while pending:
            name = pending.popleft()
            if name in entries:
                continue
            owners = classes.get(name, ())
            if len(owners) != 1:
                raise ValueError("Expected one presentation class owner for " + name)
            data = next(iter(owners))
            put(entries, name, data)
            for reference in cache.read(data):
                if reference.startswith(jdk) or reference.startswith(shared):
                    continue
                if reference.startswith("org/lwjgl/") and name in native_backends:
                    continue
                dependency = reference + ".class"
                if dependency not in classes or not reference.startswith(product + libraries):
                    raise ValueError(name + " references unpackaged " + dependency)
                if reference.startswith(product) and dependency not in entries:
                    pending.append(dependency)
    finally:
        cache.close()

    for name in sorted(classes):
        if name.startswith(libraries):
            for content in classes[name]:
                put(entries, name, content)

    for name in sorted(resources):
        if name == "worldmap/block_colors.json" or name.startswith(("assets/", "server-settings/", "restudio/resync/", "minecraft/")) or name.endswith(".bbmodel"):
            for content in resources[name]:
                put(entries, name, content)
        elif name.startswith("META-INF/") and name.rsplit("/", 1)[-1].upper().startswith(("LICENSE", "NOTICE", "COPYING")):
            for index, content in enumerate(sorted(resources[name])):
                put(entries, f"META-INF/remotely/licenses/{index}/{name}", content)

    with tempfile.TemporaryDirectory(dir=target.parent) as stage:
        archive = Path(stage, target.name)
        write_zip(archive, entries)
        os.replace(archive, target)


if __name__ == "__main__":
    main()
