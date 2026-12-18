"""Black-box tests for the APK trust-store check, using synthetic packages."""
import io
import pathlib
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile

# The real public root, so the test fails if the recorded fingerprint is wrong.
EMSIGN_ECC_G3 = """\
-----BEGIN CERTIFICATE-----
MIICTjCCAdOgAwIBAgIKPPYHqWhwDtqLhDAKBggqhkjOPQQDAzBrMQswCQYDVQQG
EwJJTjETMBEGA1UECxMKZW1TaWduIFBLSTElMCMGA1UEChMcZU11ZGhyYSBUZWNo
bm9sb2dpZXMgTGltaXRlZDEgMB4GA1UEAxMXZW1TaWduIEVDQyBSb290IENBIC0g
RzMwHhcNMTgwMjE4MTgzMDAwWhcNNDMwMjE4MTgzMDAwWjBrMQswCQYDVQQGEwJJ
TjETMBEGA1UECxMKZW1TaWduIFBLSTElMCMGA1UEChMcZU11ZGhyYSBUZWNobm9s
b2dpZXMgTGltaXRlZDEgMB4GA1UEAxMXZW1TaWduIEVDQyBSb290IENBIC0gRzMw
djAQBgcqhkjOPQIBBgUrgQQAIgNiAAQjpQy4LRL1KPOxst3iAhKAnjlfSU2fySU0
WXTsuwYc58Byr+iuL+FBVIcUqEqy6HyC5ltqtdyzdc6LBtCGI79G1Y4PPwT01xyS
fvalY8L1X44uT6EYGQIrMgqCZH0Wk9GjQjBAMB0GA1UdDgQWBBR8XQKEE9TMipuB
zhccLikenEhjQjAOBgNVHQ8BAf8EBAMCAQYwDwYDVR0TAQH/BAUwAwEB/zAKBggq
hkjOPQQDAwNpADBmAjEAvvNhzwIQHWSVB7gYboiFBS+DCBeQyh+KTOgNG3qxrdWB
CUfvO6wIBHxcmbHtRwfSAjEAnbpV/KlK6O3t5nYBQnvI+GDZjVGLVTv7jHvrZQnD
+JbNR6iC8hZVdyR+EhCVBCyj
-----END CERTIFICATE-----
"""
# Any other certificate body: the check compares fingerprints, not contents.
OTHER_ROOT = """\
-----BEGIN CERTIFICATE-----
c3ludGhldGljIGNlcnRpZmljYXRlIGJvZHk=
-----END CERTIFICATE-----
"""


def elf64(machine=183):
    """A minimal 64-bit library with one 16 KiB-aligned load segment."""
    header = b'\x7fELF' + bytes([2, 1, 1]) + bytes(9) + struct.pack(
        '<HHIQQQIHHHHHH', 3, machine, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    return header + struct.pack('<IIQQQQQQ', 1, 5, 0, 0, 0, 0, 0, 16384)


def archive(files):
    content = io.BytesIO()
    with zipfile.ZipFile(content, 'w') as package:
        for name, data in files.items():
            package.writestr(name, data)
    return content.getvalue()


class TrustStoreTest(unittest.TestCase):
    def check(self, files):
        with tempfile.TemporaryDirectory() as directory:
            apk = pathlib.Path(directory, 'app.apk')
            apk.write_bytes(archive({'lib/arm64-v8a/libfixture.so': elf64(), **files}))
            return subprocess.run(
                [sys.executable, pathlib.Path(__file__).with_name('check_apk.py'), apk],
                capture_output=True, text=True)

    def test_unaffected_roots_are_accepted(self):
        result = self.check({'assets/chaquopy/cacert.pem': OTHER_ROOT})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_compromised_root_in_the_runtime_bundle_is_rejected(self):
        result = self.check({'assets/chaquopy/cacert.pem': OTHER_ROOT + EMSIGN_ECC_G3})
        self.assertEqual(result.returncode, 1)
        self.assertIn('emSign ECC Root CA - G3', result.stdout)

    def test_compromised_root_in_a_nested_package_is_rejected(self):
        requirements = archive({'certifi/cacert.pem': EMSIGN_ECC_G3})
        result = self.check({
            'assets/chaquopy/cacert.pem': OTHER_ROOT,
            'assets/chaquopy/requirements-common.imy': requirements,
        })
        self.assertEqual(result.returncode, 1)
        self.assertIn('requirements-common.imy!certifi/cacert.pem', result.stdout)

    def test_missing_bundle_is_not_reported_as_clean(self):
        self.assertEqual(self.check({}).returncode, 1)


class RequiredLibrariesTest(unittest.TestCase):
    REQUIRED = 'libmuse_wakeword.so,libopus.so'

    def check(self, files, require=REQUIRED):
        with tempfile.TemporaryDirectory() as directory:
            apk = pathlib.Path(directory, 'app.apk')
            apk.write_bytes(archive({'assets/chaquopy/cacert.pem': OTHER_ROOT, **files}))
            return subprocess.run(
                [sys.executable, pathlib.Path(__file__).with_name('check_apk.py'), apk, '--require-libs', require],
                capture_output=True, text=True)

    MACHINES = {'arm64-v8a': 183, 'x86_64': 62}

    def both(self, abi):
        return {'lib/%s/%s' % (abi, name): elf64(self.MACHINES[abi]) for name in ('libmuse_wakeword.so', 'libopus.so')}

    def test_every_abi_with_both_libraries_is_accepted(self):
        result = self.check({**self.both('arm64-v8a'), **self.both('x86_64')})
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_an_abi_without_one_of_them_is_rejected_by_name(self):
        files = {**self.both('arm64-v8a'), 'lib/x86_64/libopus.so': elf64(62)}
        result = self.check(files)
        self.assertEqual(result.returncode, 1)
        self.assertIn('lib/x86_64/libmuse_wakeword.so', result.stdout)

    def test_an_empty_or_garbage_library_is_rejected(self):
        for damaged in (b'', b'\x00\x01\x02\x03'):
            files = {**self.both('arm64-v8a'), 'lib/arm64-v8a/libopus.so': damaged}
            result = self.check(files)
            self.assertEqual(result.returncode, 1, damaged)
            self.assertIn('lib/arm64-v8a/libopus.so', result.stdout)

    def test_a_library_for_another_abi_is_rejected(self):
        files = {**self.both('arm64-v8a'), 'lib/arm64-v8a/libopus.so': elf64(62)}
        self.assertEqual(self.check(files).returncode, 1)

    def test_a_cut_off_library_is_rejected(self):
        # A header that promises a section table the file no longer has.
        whole = bytearray(elf64())
        struct.pack_into('<Q', whole, 40, 100000)
        struct.pack_into('<HH', whole, 58, 64, 10)
        files = {**self.both('arm64-v8a'), 'lib/arm64-v8a/libopus.so': bytes(whole)}
        self.assertEqual(self.check(files).returncode, 1)

    def test_a_package_without_native_libraries_is_rejected(self):
        self.assertEqual(self.check({}).returncode, 1)

    def test_libraries_are_not_required_unless_asked(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = pathlib.Path(directory, 'app.apk')
            apk.write_bytes(archive({'assets/chaquopy/cacert.pem': OTHER_ROOT, 'lib/arm64-v8a/libfixture.so': elf64()}))
            result = subprocess.run([sys.executable, pathlib.Path(__file__).with_name('check_apk.py'), apk],
                                    capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
