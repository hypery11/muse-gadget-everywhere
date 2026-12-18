"""Tests for scripts/build_native.py: pins, source lists, link flags and the failure paths.

Tests that compare the script with upstream's build.sh read the vendor/
submodule and skip when it is not checked out (the public-content CI job).
"""
import hashlib
import pathlib
import re
import shlex
import subprocess
import tempfile
import unittest

import build_native

ROOT = pathlib.Path(__file__).resolve().parents[1]
UPSTREAM_BUILD_SH = ROOT / 'vendor/muse-gadget-sdk/linux/wakeword/build.sh'
NOTICES = ROOT / 'app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt'
needs_vendor = unittest.skipUnless(
    UPSTREAM_BUILD_SH.is_file(), 'vendor/muse-gadget-sdk is not checked out (no submodule)')

MINI_CMAKE = '''\
set(ET_CORE_SRCS
    "src/executorch/runtime/core/tag.cpp"
    "src/executorch/runtime/platform/log.cpp" # trailing text
)
set(ET_OTHER_SRCS
    "src/not/this/one.cpp"
)
set(ET_ESPNN_SRCS
    "src/espnn/espnn_backend.cpp" "src/espnn/int8_interpreter.cpp"
    "src/espnn/xts3_graph.cpp"
)
'''


def upstream_array(name):
    """One bash array from build.sh, joined across continuation lines and split like the shell does."""
    text = UPSTREAM_BUILD_SH.read_text()
    match = re.search(r'^%s=\((.*?)\)$' % name, text, re.S | re.M)
    assert match, name
    return shlex.split(match.group(1).replace('\\\n', ' '))


class PinTests(unittest.TestCase):
    def test_archive_with_wrong_sha_is_refused_and_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            deps, cache = tmp / 'deps', tmp / 'cache'
            deps.mkdir()
            (deps / 'thing.zip').write_bytes(b'not the pinned bytes')
            pin = build_native.Archive('a/thing', '1', 'thing.zip', hashlib.sha256(b'pinned').hexdigest(),
                                       'https://example.invalid/thing.zip')
            with self.assertRaises(build_native.NativeBuildError) as raised:
                build_native.fetch(pin, cache, deps=deps, offline=True)
            self.assertIn("doesn't match its SHA-256", str(raised.exception))
            self.assertFalse((cache / 'thing.zip').exists())

    def test_archive_with_the_pinned_sha_is_copied_from_deps(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            deps, cache = tmp / 'deps', tmp / 'cache'
            deps.mkdir()
            (deps / 'thing.zip').write_bytes(b'pinned')
            pin = build_native.Archive('a/thing', '1', 'thing.zip', hashlib.sha256(b'pinned').hexdigest(),
                                       'https://example.invalid/thing.zip')
            self.assertEqual((cache / 'thing.zip'), build_native.fetch(pin, cache, deps=deps, offline=True))
            self.assertEqual(b'pinned', (cache / 'thing.zip').read_bytes())

    def test_offline_without_deps_fails_clearly(self):
        with tempfile.TemporaryDirectory() as tmp:
            pin = build_native.Archive('a/thing', '1', 'thing.zip', '0' * 64, 'https://example.invalid/thing.zip')
            with self.assertRaises(build_native.NativeBuildError) as raised:
                build_native.fetch(pin, pathlib.Path(tmp) / 'cache', deps=None, offline=True)
            message = str(raised.exception)
            self.assertIn('thing.zip', message)
            self.assertIn('--offline', message)

    def test_every_pin_is_a_sha256_and_the_opus_pin_is_the_published_one(self):
        for pin in build_native.ARCHIVES:
            self.assertRegex(pin.sha256, r'^[0-9a-f]{64}$', pin.file)
        # xiph SHA256SUMS.txt, the xiph download and the GitHub v1.5.2 release asset agree on this value.
        self.assertEqual('65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1',
                         build_native.OPUS.sha256)
        self.assertEqual('opus-1.5.2.tar.gz', build_native.OPUS.file)

    @needs_vendor
    def test_pins_match_upstream_build_sh(self):
        upstream = [tuple(entry.split('|')) for entry in upstream_array('ARCHIVES')]
        ours = [(a.name, a.version, a.file, a.sha256) for a in build_native.ARCHIVES]
        self.assertEqual(upstream, ours)

    @needs_vendor
    def test_compile_flags_match_upstream_build_sh(self):
        self.assertEqual(upstream_array('COMMON'), build_native.COMMON)
        self.assertEqual(upstream_array('ETDEF'), build_native.ETDEF)
        self.assertEqual(upstream_array('CXXONLY'), build_native.CXXONLY)

    @needs_vendor
    def test_exports_match_upstream_map(self):
        text = UPSTREAM_BUILD_SH.read_text()
        body = re.search(r"cat > \"\$OBJ/exports.map\" <<'EOF'\n(.*?)\nEOF", text, re.S).group(1)
        symbols = re.search(r'global:(.*?)local:', body, re.S).group(1)
        self.assertEqual([s.strip() for s in symbols.split(';') if s.strip()], build_native.EXPORTS)


class SourceListTests(unittest.TestCase):
    def test_executorch_source_lists_are_read_like_upstream(self):
        with tempfile.TemporaryDirectory() as tmp:
            cmake = pathlib.Path(tmp) / 'et_generated.cmake'
            cmake.write_text(MINI_CMAKE)
            for name in ('ET_CORE_SRCS', 'ET_ESPNN_SRCS'):
                # The exact pipeline build.sh uses.
                script = (r"sed -n '/^set(%s/,/^)/p' %s | grep -o '\"src/[^\"]*\"' | tr -d '\"'"
                          % (name, shlex.quote(str(cmake))))
                expected = subprocess.run(['sh', '-c', script], check=True, capture_output=True,
                                          text=True).stdout.split()
                self.assertTrue(expected)
                self.assertEqual(expected, build_native.parse_source_list(MINI_CMAKE, name))

    def test_missing_list_is_empty(self):
        self.assertEqual([], build_native.parse_source_list(MINI_CMAKE, 'ET_MISSING_SRCS'))


class LinkTests(unittest.TestCase):
    def test_64bit_abis_link_with_16k_pages(self):
        flag = '-Wl,-z,max-page-size=16384'
        map_file = pathlib.Path('exports.map')
        for abi in ('arm64-v8a', 'x86_64'):
            self.assertIn(flag, build_native.link_args(abi, map_file), abi)
            opus = build_native.opus_cmake_args(abi, pathlib.Path('ndk'), pathlib.Path('src'),
                                                pathlib.Path('build'), [])
            self.assertTrue(any(flag in arg for arg in opus), abi)
        for abi in ('armeabi-v7a', 'x86'):
            self.assertNotIn(flag, build_native.link_args(abi, map_file), abi)

    def test_link_hardens_and_avoids_a_shared_libcxx(self):
        args = build_native.link_args('arm64-v8a', pathlib.Path('exports.map'))
        for expected in ('-static-libstdc++', '-Wl,-z,defs', '-Wl,-z,noexecstack', '-Wl,-z,relro,-z,now',
                         '-Wl,--version-script=exports.map'):
            self.assertIn(expected, args)

    def test_opus_is_a_shared_library_built_from_the_library_alone(self):
        args = build_native.opus_cmake_args('arm64-v8a', pathlib.Path('/ndk'), pathlib.Path('/src'),
                                            pathlib.Path('/build'), [])
        for expected in ('-DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake',
                         '-DANDROID_ABI=arm64-v8a', '-DANDROID_PLATFORM=android-24', '-DBUILD_SHARED_LIBS=ON',
                         '-DOPUS_BUILD_TESTING=OFF', '-DOPUS_BUILD_PROGRAMS=OFF',
                         '-DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF', '-DOPUS_INSTALL_CMAKE_CONFIG_MODULE=OFF'):
            self.assertIn(expected, args)


class NdkTests(unittest.TestCase):
    def test_ndk_with_another_revision_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            ndk = pathlib.Path(tmp)
            (ndk / 'source.properties').write_text('Pkg.Desc = Android NDK\nPkg.Revision = 27.0.12077973\n')
            with self.assertRaises(build_native.NativeBuildError) as raised:
                build_native.check_ndk(ndk)
            self.assertIn(build_native.NDK_REVISION, str(raised.exception))
            self.assertIn('27.0.12077973', str(raised.exception))

    def test_ndk_with_the_pinned_revision_is_accepted(self):
        with tempfile.TemporaryDirectory() as tmp:
            ndk = pathlib.Path(tmp)
            (ndk / 'source.properties').write_text('Pkg.Revision = %s\n' % build_native.NDK_REVISION)
            build_native.check_ndk(ndk)

    def test_ndk_is_found_from_the_sdk_location(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = pathlib.Path(tmp)
            ndk = sdk / 'ndk' / build_native.NDK_REVISION
            ndk.mkdir(parents=True)
            self.assertEqual(ndk, build_native.find_ndk(None, environ={'ANDROID_HOME': str(sdk)}))
            self.assertEqual(pathlib.Path('/explicit'), build_native.find_ndk('/explicit', environ={}))

    def test_job_count_is_capped_at_eight(self):
        self.assertEqual(8, build_native.job_count(64, requested=None))
        self.assertEqual(3, build_native.job_count(64, requested=3))
        self.assertEqual(2, build_native.job_count(None, requested=None))
        self.assertEqual(8, build_native.job_count(64, requested=100))


class LeakTests(unittest.TestCase):
    def test_a_library_that_names_a_local_path_is_a_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            library = pathlib.Path(tmp) / 'libx.so'
            library.write_bytes(b'\x7fELF\0assert failed at /Volumes/disk/work/src/a.cpp\0')
            with self.assertRaises(build_native.NativeBuildError) as raised:
                build_native.check_no_local_paths(library, ['/some/work/dir'])
            self.assertIn('libx.so', str(raised.exception))
            self.assertNotIn('/disk/work', str(raised.exception))

    def test_the_work_directory_is_a_leak_too(self):
        with tempfile.TemporaryDirectory() as tmp:
            library = pathlib.Path(tmp) / 'libx.so'
            library.write_bytes(b'\x7fELF\0/private/tmp/abc123/src/a.cpp\0')
            with self.assertRaises(build_native.NativeBuildError):
                build_native.check_no_local_paths(library, ['/private/tmp/abc123'])

    def test_a_clean_library_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            library = pathlib.Path(tmp) / 'libx.so'
            library.write_bytes(b'\x7fELF\0src/executorch/runtime/core/tag.cpp\0')
            build_native.check_no_local_paths(library, ['/some/work/dir'])


class CacheTests(unittest.TestCase):
    def test_inputs_hash_follows_the_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            (tmp / 'a.c').write_text('one')
            (tmp / 'sub').mkdir()
            (tmp / 'sub' / 'b.c').write_text('two')
            first = build_native.inputs_hash('arm64-v8a', [tmp], b'script')
            self.assertEqual(first, build_native.inputs_hash('arm64-v8a', [tmp], b'script'))
            self.assertNotEqual(first, build_native.inputs_hash('x86', [tmp], b'script'))
            self.assertNotEqual(first, build_native.inputs_hash('arm64-v8a', [tmp], b'script v2'))
            (tmp / 'sub' / 'b.c').write_text('changed')
            self.assertNotEqual(first, build_native.inputs_hash('arm64-v8a', [tmp], b'script'))


class NoticesTests(unittest.TestCase):
    def test_notices_name_everything_that_is_linked_in(self):
        text = NOTICES.read_text()
        for needle in ('ExecuTorch', 'esp-nn', 'esp-micro-speech-features', 'Opus', 'FlatBuffers', 'KissFFT',
                       'TensorFlow', 'libc++', 'hey_muse'):
            self.assertIn(needle, text)
        for pin in build_native.ARCHIVES + [build_native.OPUS]:
            self.assertIn(pin.version, text, pin.name)
            self.assertIn(pin.sha256, text, pin.name)


if __name__ == '__main__':
    unittest.main()
