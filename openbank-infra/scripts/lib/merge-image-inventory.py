"""Offline experiment for inventories from the same verified image subject."""

import copy


def merge_libraries(scanned, embedded, packaged, file_hashes):
    for inventory in (scanned, embedded):
        if inventory.get("bomFormat") != "CycloneDX" or not isinstance(inventory.get("components"), list):
            raise ValueError("Expected a CycloneDX component inventory")

    result = copy.deepcopy(scanned)
    coordinates = {}
    for entry in result["components"]:
        coordinates.setdefault(entry.get("purl"), []).append(entry)
    references = {entry.get("bom-ref") for entry in result["components"]}
    expected = set(packaged)
    available = {}
    for entry in embedded["components"]:
        identity = (entry.get("name"), entry.get("version"))
        if not (identity[0] or "").startswith("openbank-libs"):
            continue
        if identity not in expected:
            raise ValueError("Embedded internal library was not found in the image")
        if identity in available:
            raise ValueError("Ambiguous embedded library identity")
        if not (entry.get("purl") or "").startswith("pkg:maven/") or not entry.get("bom-ref"):
            raise ValueError("Missing embedded library coordinates")
        filename = f"{identity[0]}-{identity[1]}.jar"
        valid_names = {filename, f"{entry.get('group')}.{filename}"}
        observed = [
            digest for path, digest in file_hashes.items()
            if path.rsplit("/", 1)[-1] in valid_names
        ]
        declared = [
            item["content"].lower() for item in entry.get("hashes", [])
            if item.get("alg") == "SHA-256"
        ]
        if len(observed) != 1 or declared != observed:
            raise ValueError("Embedded library does not match exactly one packaged JAR")
        available[identity] = entry
    if set(available) != expected:
        raise ValueError("Packaged library missing from embedded inventory")

    for identity in sorted(expected):
        entry = available[identity]
        if entry["purl"] in coordinates:
            expected_hash = next(h["content"].lower() for h in entry["hashes"] if h["alg"] == "SHA-256")
            for existing in coordinates[entry["purl"]]:
                hashes = existing.setdefault("hashes", [])
                sha256 = [checksum["content"].lower() for checksum in hashes if checksum.get("alg") == "SHA-256"]
                if any(digest != expected_hash for digest in sha256):
                    raise ValueError("Scanned library hash contradicts the verified packaged file")
                if not sha256:
                    hashes.append({"alg": "SHA-256", "content": expected_hash})
            continue
        if entry["bom-ref"] in references:
            raise ValueError("Conflicting CycloneDX component reference")
        result["components"].append(copy.deepcopy(entry))
        coordinates[entry["purl"]] = [entry]
        references.add(entry["bom-ref"])
    return result


def read_image_inventory(stream):
    import hashlib
    import json
    import re
    import tarfile

    embedded = None
    packaged = set()
    file_hashes = {}
    with tarfile.open(fileobj=stream, mode="r|*") as archive:
        for member in archive:
            path = member.name.removeprefix("./")
            if path == "app/sbom/bom.json":
                if embedded is not None or not member.isfile() or member.size > 20_000_000:
                    raise ValueError("Invalid embedded inventory archive entry")
                embedded = json.load(archive.extractfile(member))
            if not path.startswith("app/lib/main/"):
                continue
            library = re.fullmatch(r"(?:[^/]+\.)?(openbank-libs[^/]*?)-(\d[^/]*)\.jar", path.rsplit("/", 1)[-1])
            if not library:
                continue
            if not member.isfile() or path in file_hashes:
                raise ValueError("Invalid packaged library archive entry")
            packaged.add(library.groups())
            digest = hashlib.sha256()
            with archive.extractfile(member) as jar:
                for chunk in iter(lambda: jar.read(1024 * 1024), b""):
                    digest.update(chunk)
            file_hashes[path] = digest.hexdigest()
    stream.read()
    if embedded is None:
        raise ValueError("Missing embedded build inventory")
    return embedded, packaged, file_hashes


def main():
    import argparse
    import json
    import sys
    from pathlib import Path

    parser = argparse.ArgumentParser(description="Supplement a scanned inventory from an image archive on stdin")
    parser.add_argument("scanned", type=Path)
    args = parser.parse_args()
    with args.scanned.open() as source:
        scanned = json.load(source)
    merged = merge_libraries(scanned, *read_image_inventory(sys.stdin.buffer))
    json.dump(merged, sys.stdout)
    sys.stdout.write("\n")


if __name__ == "__main__":
    main()
