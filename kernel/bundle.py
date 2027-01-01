# SPDX-License-Identifier: GPL-2.0-only
"""Install only ABI-1 ACol modules, keyed by Android KMI and page size."""
from pathlib import Path
import hashlib
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
MODULES = ROOT / 'modules'
KMI = re.compile(r'(\d+\.\d+)\.\d+-(android\d+-\d+)(?:-|$)')


def check(data):
    if len(data) > 2**21 or data[:6] != b'\x7fELF\x02\x01' or data[16:20] != b'\x01\x00\xb7\x00':
        raise ValueError('Expected an ARM64 ELF module under 2 MiB')
    if b'name=acol_charge\0' not in data or b'acol_abi=1\0' not in data:
        raise ValueError('Wrong module or ABI')
    vermagic = re.search(rb'vermagic=([^ \0]+)', data)
    if not vermagic:
        raise ValueError('No vermagic')
    release = vermagic[1].decode('ascii')
    match = KMI.match(release)
    if not match:
        raise ValueError('Unknown Android KMI in ' + release)
    return '-'.join(match.groups())


def validate(kdir):
    if not (kdir / '.config').is_file() or not (kdir / 'Module.symvers').is_file() or not (kdir / 'Module.symvers').stat().st_size:
        raise ValueError('Set KDIR to a built Android ARM64 kernel output tree with .config and Module.symvers')
    config = (kdir / '.config').read_text().splitlines()
    for feature in ('ARM64', 'KPROBES', 'MODULES', 'MODULE_UNLOAD'):
        if f'CONFIG_{feature}=y' not in config:
            raise ValueError(f'Requires CONFIG_{feature}=y')
    pages = [s for s in (4, 16, 64) if f'CONFIG_ARM64_{s}K_PAGES=y' in config]
    if len(pages) != 1:
        raise ValueError('Unrecognized page size')
    return pages[0]


def build(kdir, llvm):
    kdir = kdir.resolve()
    validate(kdir)
    # Kbuild splits M on spaces. Keep the external module path separate from the project.
    with tempfile.TemporaryDirectory(prefix='acol-kbuild-', dir='/tmp') as tmp:
        for name in ('Makefile', 'hooks.h', 'acol_charge.c'):
            shutil.copyfile(ROOT / name, Path(tmp) / name)
        subprocess.run(['make', '-C', str(kdir), 'M=' + tmp, 'ARCH=arm64', 'LLVM=' + llvm,
                        'modules'], check=True)
        module = Path(tmp) / 'acol_charge.ko'
        if not module.read_bytes().endswith(b'~Module signature appended~\n'):
            strip = (llvm if llvm.endswith('/') else '') + 'llvm-strip' + (llvm if llvm.startswith('-') else '')
            subprocess.run([strip, '--strip-debug', str(module)], check=True)
        stage(kdir, module)


def stage(kdir, module):
    page = validate(kdir)
    data = module.read_bytes()
    key = f'{check(data)}-{page}k'
    MODULES.mkdir(exist_ok=True)
    (MODULES / (key + '.ko')).write_bytes(data)
    print(key, hashlib.sha256(data).hexdigest())


def bundle(dest):
    with zipfile.ZipFile(dest, 'w') as archive:
        index = ['acol_charge 1']
        for file in sorted(MODULES.glob('*.ko')):
            data = file.read_bytes()
            if file.stem not in [f'{check(data)}-{size}k' for size in (4, 16, 64)]:
                raise ValueError('Mismatched module ' + file.name)
            index.append(file.stem + ' ' + hashlib.sha256(data).hexdigest())
            archive.writestr(zipfile.ZipInfo(file.name), data)
        archive.writestr(zipfile.ZipInfo('index'), '\n'.join(index) + '\n')
    if dest.stat().st_size > 8 * 1024 * 1024:
        raise ValueError('Advanced payload exceeds RuntimePayload per-file limit')


if __name__ == '__main__':
    if len(sys.argv) == 4 and sys.argv[1] == '--build':
        build(Path(sys.argv[2]), sys.argv[3])
    elif len(sys.argv) == 4 and sys.argv[1] == '--stage':
        stage(Path(sys.argv[2]), Path(sys.argv[3]))
    elif len(sys.argv) == 2:
        bundle(Path(sys.argv[1]))
    else:
        raise SystemExit('bundle.py --build KDIR LLVM | bundle.py --stage KDIR module.ko | bundle.py output.zip')
