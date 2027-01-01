"""Offline tests for GKI selection. Only synthetic bytes in a temporary directory."""
from pathlib import Path
import hashlib
import sys
import tempfile
import unittest
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(root / 'kernel'))
import bundle

image = (b'\x7fELF\x02\x01' + bytes(10) + b'\x01\x00\xb7\x00' + bytes(50)
         + b'name=acol_charge\0acol_abi=1\0vermagic=6.6.118-android15-8-test SMP\0')
config = 'CONFIG_ARM64=y\nCONFIG_KPROBES=y\nCONFIG_MODULES=y\nCONFIG_MODULE_UNLOAD=y\nCONFIG_ARM64_4K_PAGES=y\n'


class TestBundle(unittest.TestCase):
    def setUp(self):
        d = tempfile.TemporaryDirectory()
        self.addCleanup(d.cleanup)
        self.base = Path(d.name)
        bundle.MODULES = self.base / 'modules'
        self.dest = self.base / 'test.zip'
        self.ko = self.base / 'test.ko'
        self.ko.write_bytes(image)
        (self.base / 'Module.symvers').write_text('test')
        (self.base / '.config').write_text(config)

    def test_empty(self):
        bundle.bundle(self.dest)
        with ZipFile(self.dest) as arc:
            self.assertEqual(arc.namelist(), ['index'])
            self.assertEqual(arc.read('index'), b'acol_charge 1\n')

    def test_pages(self):
        for page in [4, 16]:
            (self.base / '.config').write_text(config.replace('4K', f'{page}K'))
            bundle.stage(self.base, self.ko)
        bundle.bundle(self.dest)
        with ZipFile(self.dest) as arc:
            for page in [4, 16]:
                key = f'6.6-android15-8-{page}k'
                self.assertEqual(arc.read(key + '.ko'), image)
                self.assertIn(key + ' ' + hashlib.sha256(image).hexdigest(), arc.read('index').decode().splitlines())

    def test_mismatch(self):
        for bad in (image[:64], image.replace(b'\xb7', b'\x3e'), image.replace(b'abi=1', b'abi=2'),
                    image.replace(b'android', b'gki'), image.replace(b'vermagic', b'foo')):
            self.assertRaises(ValueError, bundle.check, bad)
        bundle.MODULES.mkdir()
        (bundle.MODULES / '5.15-android13-8-4k.ko').write_bytes(image)
        self.assertRaises(ValueError, bundle.bundle, self.dest)

    def test_kernel(self):
        for key in ['KPROBES', 'MODULE_UNLOAD', 'ARM64_4K_PAGES']:
            (self.base / '.config').write_text(config.replace(key, 'ABSENT'))
            self.assertRaises(ValueError, bundle.validate, self.base)
        (self.base / '.config').write_text(config)
        (self.base / 'Module.symvers').write_text('')
        self.assertRaises(ValueError, bundle.validate, self.base)


if __name__ == '__main__':
    unittest.main()
