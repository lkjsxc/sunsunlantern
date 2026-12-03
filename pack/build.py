#!/usr/bin/env python3
import argparse
import json
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile, ZipInfo


def main():
    parser = argparse.ArgumentParser(description="Build the pinned Sunsun Lantern modpack.")
    parser.add_argument("output_dir", type=Path)
    output_dir = parser.parse_args().output_dir

    pack_dir = Path(__file__).resolve().parent
    manifest = pack_dir / "modrinth.index.json"
    version = json.loads(manifest.read_bytes())["versionId"]
    overrides = pack_dir / "client-overrides"
    entries = {
        path.relative_to(pack_dir).as_posix(): path
        for path in overrides.rglob("*")
        if path.is_file()
    }
    entries[manifest.name] = manifest
    for name in ("LICENSE", "NOTICE"):
        entries[f"client-overrides/licenses/sunsunlantern/{name}"] = pack_dir.parent / name

    output_dir.mkdir(parents=True, exist_ok=True)
    output = output_dir / f"sunsunlantern-{version}.mrpack"
    with ZipFile(output, "w") as archive:
        for name, path in sorted(entries.items()):
            entry = ZipInfo(name)
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, path.read_bytes(), compress_type=ZIP_STORED)
    print(output)


if __name__ == "__main__":
    main()
