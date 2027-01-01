"""Run the ACol kernel command/state tests against a C host shim, never a live kernel."""
from pathlib import Path
import os
import re
import subprocess
import tempfile
root = Path(__file__).resolve().parents[1]
work = root / "build/advanced-kernel-test"
(work / "linux").mkdir(parents=True, exist_ok=True)
for file in ("acol_charge.c", "hooks.h"):
    src = (root / "kernel" / file).read_text(encoding="utf-8")
    for name in re.findall(r"#include <linux/(\w+\.h)>", src):
        (work / "linux" / name).touch()
exe = work / ("verify.exe" if os.name == "nt" else "verify")
subprocess.run([os.environ.get("CC", "gcc"), "-std=gnu11", "-I", work,
    "-Werror=implicit-function-declaration", "-Werror=incompatible-pointer-types",
    "-Wno-pointer-to-int-cast", "-Wno-int-to-pointer-cast", "-o", exe,
    root / "tests/AdvancedKernelTest.c"], check=True)
for protocol in ("8", "15", "14"):
    subprocess.run([exe, protocol], check=True)

watch = work / ("watch.exe" if os.name == "nt" else "watch")
subprocess.run([os.environ.get("CC", "gcc"), "-std=gnu11", "-Wall", "-Werror",
                "-o", watch, root / "tests/AdvancedWatchdogTest.c"], check=True)
with tempfile.TemporaryDirectory(dir=work) as fixtures:
    subprocess.run([watch], cwd=fixtures, check=True)
