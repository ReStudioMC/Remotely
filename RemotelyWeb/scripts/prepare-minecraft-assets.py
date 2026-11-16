#!/usr/bin/env python3

import argparse
import hashlib
import json
import re
import sys
import zipfile
import time
import urllib.request
from pathlib import Path


ASSET_PATH = re.compile(r"assets/[a-z0-9_.-]+/(?:textures/[a-z0-9_./-]+\.png(?:\.mcmeta)?|(?:items|models|blockstates|equipment|font)/[a-z0-9_./-]+\.json|font/[a-z0-9_./-]+\.zip|lang/en_us\.json)")


def read_assets(archives):
    assets = {}
    for archive in archives:
        with zipfile.ZipFile(archive) as source:
            for entry in source.infolist():
                name = entry.filename.lower()
                if not ASSET_PATH.fullmatch(name) or any(part in ("", ".", "..") for part in name.split("/")):
                    continue
                if entry.file_size < (2 if name.endswith((".json", ".mcmeta")) else 24) or entry.file_size > 8 * 1024 * 1024:
                    raise ValueError(f"Invalid Texture Size: {entry.filename}")
                data = source.read(entry)
                if name.endswith(".zip"):
                    assets[name[7:]] = (data, 0, 0)
                    continue
                if name.endswith("/lang/en_us.json"):
                    language = json.loads(data)
                    if not isinstance(language, dict) or not all(isinstance(key, str) and isinstance(value, str) for key, value in language.items()):
                        raise ValueError(f"Invalid Minecraft Language: {entry.filename}")
                    assets[name[7:]] = (data, 0, 0)
                    continue
                if name.endswith((".json", ".mcmeta")):
                    if not isinstance(json.loads(data), dict):
                        raise ValueError(f"Invalid Minecraft Definition: {entry.filename}")
                    assets[name[7:]] = (data, 0, 0)
                    continue
                if data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
                    raise ValueError(f"Invalid PNG: {entry.filename}")
                width = int.from_bytes(data[16:20], "big")
                height = int.from_bytes(data[20:24], "big")
                if not (0 < width <= 8192 and 0 < height <= 8192):
                    raise ValueError(f"Invalid PNG Dimensions: {entry.filename}")
                assets[name[7:]] = (data, width, height)
    if not assets or "minecraft/textures/gui/container/generic_54.png" not in assets:
        raise ValueError("Minecraft Client Textures Are Missing")
    return assets


def catalog_script(identity, version, rows):
    payload = json.dumps(rows, separators=(",", ":"))
    return """(() => {
    const index = new Map(ROWS);
    const root = new URL('assets/minecraft/IDENTITY/', document.baseURI).href;
    const key = path => String(path || '').toLowerCase();
    const catalog = {
        identity: 'IDENTITY',
        version: 'VERSION',
        contains: path => index.has(key(path)),
        source: path => index.has(key(path)) ? root + key(path) : '',
        pixelated: url => String(url || '').startsWith(root),
        width: path => index.get(key(path))?.[0] || 0,
        height: path => index.get(key(path))?.[1] || 0,
        list: (namespace, prefix, suffix) => {
            const start = key(namespace || 'minecraft') + '/' + key(prefix);
            const end = key(suffix);
            return Array.from(index.keys()).filter(path => path.startsWith(start) && path.endsWith(end)).join('\\n');
        }
    };
    window.__reScreenMinecraftAssets = window.ReScreenMinecraftAssets.install(catalog, index, root);
})();
""".replace("ROWS", payload).replace("IDENTITY", identity).replace("VERSION", version)


def prepare(destination, version, client, mods):
    if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,64}", version):
        raise ValueError("Unsafe Minecraft Version")
    archives = [client, *mods]
    assets = read_assets(archives)
    digest = hashlib.sha256()
    digest.update(version.encode())
    records = []
    rows = []
    for path, (data, width, height) in sorted(assets.items()):
        asset_hash = hashlib.sha256(data).hexdigest()
        digest.update(path.encode())
        digest.update(bytes.fromhex(asset_hash))
        records.append({"path": path, "sha256": asset_hash, "size": len(data), "width": width, "height": height})
        rows.append([path, [width, height, asset_hash, len(data)]])
    identity = digest.hexdigest()
    asset_root = destination / "assets" / "minecraft"
    version_root = asset_root / identity
    for path, (data, _, _) in assets.items():
        target = version_root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    catalog = catalog_script(identity, version, rows)
    asset_root.mkdir(parents=True, exist_ok=True)
    (asset_root / "catalog.js").write_text(catalog, encoding="utf-8")
    (asset_root / "manifest.json").write_text(json.dumps({"schema": 1, "identity": identity, "version": version, "assets": records}, separators=(",", ":")), encoding="utf-8")
    verify(destination)
    print(json.dumps({"version": version, "identity": identity, "textures": len(records), "bytes": sum(record["size"] for record in records)}))


def verify(destination):
    root = destination / "assets" / "minecraft"
    manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
    identity = manifest["identity"]
    if not re.fullmatch(r"[0-9a-f]{64}", identity) or manifest["schema"] != 1:
        raise ValueError("Invalid Minecraft Asset Manifest")
    catalog = (root / "catalog.js").read_text(encoding="utf-8")
    if f"identity: '{identity}'" not in catalog or f"assets/minecraft/{identity}/" not in catalog:
        raise ValueError("Minecraft Asset Catalog Identity Mismatch")
    digest = hashlib.sha256()
    digest.update(manifest["version"].encode())
    previous = ""
    for record in manifest["assets"]:
        path = record["path"]
        if not ASSET_PATH.fullmatch("assets/" + path) or path <= previous:
            raise ValueError("Invalid Minecraft Asset Path Order")
        data = (root / identity / path).read_bytes()
        asset_hash = hashlib.sha256(data).hexdigest()
        if len(data) != record["size"] or asset_hash != record["sha256"]:
            raise ValueError(f"Minecraft Asset Changed: {path}")
        digest.update(path.encode())
        digest.update(bytes.fromhex(asset_hash))
        previous = path
    if digest.hexdigest() != identity:
        raise ValueError("Minecraft Asset Set Changed")
    return manifest


def download_client(cache, version):
    cache.mkdir(parents=True, exist_ok=True)
    manifest_file = cache / "version-manifest.json"
    if not manifest_file.exists() or time.time() - manifest_file.stat().st_mtime > 21600:
        with urllib.request.urlopen("https://launchermeta.mojang.com/mc/game/version_manifest_v2.json", timeout=30) as response:
            manifest = response.read(4 * 1024 * 1024 + 1)
        if len(manifest) > 4 * 1024 * 1024:
            raise ValueError("Minecraft Version Manifest Is Too Large")
        json.loads(manifest)
        temporary = manifest_file.with_suffix(".tmp")
        temporary.write_bytes(manifest)
        temporary.replace(manifest_file)
    manifest = json.loads(manifest_file.read_bytes())
    selected = manifest["latest"]["release"] if version == "latest-release" else version
    entry = next((entry for entry in manifest["versions"] if entry["id"] == selected), None)
    if entry is None:
        raise ValueError("Minecraft Version Is Unavailable")
    descriptor = cache / (entry["sha1"] + ".json")
    if not descriptor.exists() or hashlib.sha1(descriptor.read_bytes()).hexdigest() != entry["sha1"]:
        if not entry["url"].startswith("https://piston-meta.mojang.com/"):
            raise ValueError("Minecraft Descriptor Origin Is Invalid")
        with urllib.request.urlopen(entry["url"], timeout=30) as response:
            data = response.read(4 * 1024 * 1024 + 1)
        if len(data) > 4 * 1024 * 1024 or hashlib.sha1(data).hexdigest() != entry["sha1"]:
            raise ValueError("Minecraft Descriptor Changed")
        descriptor.write_bytes(data)
    client = json.loads(descriptor.read_bytes())["downloads"]["client"]
    if not client["url"].startswith("https://piston-data.mojang.com/") or not 0 < client["size"] <= 512 * 1024 * 1024:
        raise ValueError("Minecraft Client Origin Or Size Is Invalid")
    archive = cache / (client["sha1"] + ".jar")
    if not archive.exists() or archive.stat().st_size != client["size"] or hashlib.sha1(archive.read_bytes()).hexdigest() != client["sha1"]:
        temporary = archive.with_suffix(".tmp")
        digest = hashlib.sha1()
        length = 0
        try:
            with urllib.request.urlopen(client["url"], timeout=60) as response, temporary.open("wb") as output:
                while chunk := response.read(65536):
                    length += len(chunk)
                    if length > client["size"]:
                        raise ValueError("Minecraft Client Is Too Large")
                    digest.update(chunk)
                    output.write(chunk)
            if length != client["size"] or digest.hexdigest() != client["sha1"]:
                raise ValueError("Minecraft Client Changed")
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    return selected, archive


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version")
    parser.add_argument("--client-jar", type=Path)
    parser.add_argument("--cache", type=Path)
    parser.add_argument("--mod-jar", type=Path, action="append", default=[])
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    if args.verify:
        print(json.dumps({"identity": verify(args.output)["identity"]}))
    elif args.version and (args.client_jar or args.cache):
        version, archive = (args.version, args.client_jar) if args.client_jar else download_client(args.cache, args.version)
        prepare(args.output, version, archive, args.mod_jar)
    else:
        parser.error("--version and --client-jar or --cache are required unless --verify is used")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        print(error, file=sys.stderr)
        raise SystemExit(1)
