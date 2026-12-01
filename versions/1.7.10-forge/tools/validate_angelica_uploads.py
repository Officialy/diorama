#!/usr/bin/env python3
"""Check actual compiled GPU texture upload descriptors against Angelica 2.2.46.

Angelica redirects the LWJGL owner at runtime. Mesa GLSL tests alone cannot
detect linkage errors caused by a missing Java overload.
"""
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

root = Path(__file__).resolve().parents[1]
allowed = {
    "glTexSubImage2D": {"(IIIIIIIILjava/nio/ByteBuffer;)V", "(IIIIIIIILjava/nio/IntBuffer;)V", "(IIIIIIIIJ)V"},
    "glTexSubImage3D": {"(IIIIIIIIIILjava/nio/ByteBuffer;)V"},
    "glTexImage2D": {"(IIIIIIIILjava/nio/ByteBuffer;)V", "(IIIIIIIILjava/nio/IntBuffer;)V", "(IIIIIIIILjava/nio/FloatBuffer;)V", "(IIIIIIIILjava/nio/DoubleBuffer;)V", "(IIIIIIIIJ)V"},
    "glTexImage3D": {"(IIIIIIIIILjava/nio/ByteBuffer;)V", "(IIIIIIIIILjava/nio/IntBuffer;)V"},
}
pattern = re.compile(r"// Method [^\s:]+\.(glTex(?:Sub)?Image[23]D):(\S+)")
expected = {"LegacyGpuBaker": 1, "LegacyGpuVolume": 4}
seen = set()
with tempfile.TemporaryDirectory() as tmp:
    for jar in (root / "build/libs").glob("*.jar"):
        if any(x in jar.name for x in ("-dev", "-sources", "probe", "predowngrade")):
            continue
        with zipfile.ZipFile(jar) as archive:
            for entry in archive.namelist():
                name = Path(entry).stem
                if name not in expected or not entry.endswith(".class"):
                    continue
                target = Path(tmp) / (name + ".class")
                target.write_bytes(archive.read(entry))
                disassembly = subprocess.check_output(["javap", "-c", "-p", str(target)], text=True)
                calls = pattern.findall(disassembly)
                # A base MR stub has no texture calls; require the actual implementation too.
                if not calls:
                    continue
                for method, descriptor in calls:
                    assert descriptor in allowed[method], (jar.name, entry, method, descriptor)
                assert sum(method.startswith("glTexSub") for method, _ in calls) >= expected[name], (entry, calls)
                seen.add(name)
                print(f"{jar.name}: {entry}: {len(calls)} supported texture upload calls")
assert seen == set(expected), f"Missing compiled GPU implementations: {set(expected) - seen}"
