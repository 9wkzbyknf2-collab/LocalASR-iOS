#!/usr/bin/env python3
"""Fetch the exact pinned archives that the mobile runtime validates."""
from pathlib import Path
import hashlib
import re
import subprocess
import sys

root = Path(__file__).resolve().parent
source = root / "app/src/main/java/org/localasr/android/NpuModels.kt"
dest = root / "app/build/bundled-assets/models"
entries = re.findall(r'NpuPack\("([^"]+)","[^"]+","([^"]+)","([^"]+)","([a-f0-9]{64})",(\d+),listOf', source.read_text())
assert len(entries) == 5 and len({e[0] for e in entries}) == 5
dest.mkdir(parents=True, exist_ok=True)
def digest(f):
    with f.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()
def verify(f, size, sha):
    return f.is_file() and f.stat().st_size == size and digest(f) == sha
if len(sys.argv)>1 and sys.argv[1]=="verify-apk":
    import zipfile
    with zipfile.ZipFile(sys.argv[2]) as apk:
        for name,tag,archive,sha,size in entries:
            info=apk.getinfo("assets/models/"+archive)
            assert info.file_size==int(size) and info.compress_type==zipfile.ZIP_STORED, info.filename
            with apk.open(info) as stream:
                assert hashlib.file_digest(stream, "sha256").hexdigest()==sha, archive
            print("Verified bundled model:", name, size, flush=True)
    sys.exit(0)
for name, tag, archive, sha, size in entries:
    size=int(size)
    f=dest/archive
    if verify(f,size,sha):
        print("Already verified:", name, flush=True)
        continue
    temp=f.with_suffix(f.suffix+".partial")
    temp.unlink(missing_ok=True)
    url=f"https://github.com/k2-fsa/sherpa-onnx/releases/download/{tag}/{archive}"
    subprocess.run(["curl","--fail","--location","--retry","5","--retry-all-errors","--connect-timeout","30","--output",str(temp),url],check=True)
    if not verify(temp,size,sha):
        temp.unlink(missing_ok=True)
        raise RuntimeError("Invalid source model: "+name)
    temp.replace(f)
    print("Downloaded and verified:", name, size, flush=True)
print("Total model archive bytes:", sum(int(e[4]) for e in entries), flush=True)
