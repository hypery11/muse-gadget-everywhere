"""Tests for scripts/build_native.py: pins, source lists, link flags and the failure paths.

Tests that compare the script with upstream's build.sh read the vendor/
submodule and skip when it is not checked out (the public-content CI job).
"""
import contextlib
import glob
import hashlib
import io
import json
import os
import pathlib
import re
import shlex
import subprocess
import tempfile
import unittest
from unittest import mock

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


FAKE_CMAKE = 'set(ET_CORE_SRCS\n' + ''.join('    "src/executorch/core/f%d.cpp"\n' % n for n in range(12)) + \
    ')\nset(ET_ESPNN_SRCS\n    "src/espnn/a.cpp"\n    "src/espnn/b.cpp"\n    "src/espnn/c.cpp"\n)\n'


def fake_sources(root):
    """The three unpacked archives, as empty files in the shapes build.sh globs."""
    for relative in ('executorch/et_generated.cmake', 'esp-nn/src/conv/k_ansi.c', 'esp-nn/src/pool/p_ansi.c',
                     'esp-micro-speech-features/src/one.c', 'esp-micro-speech-features/src/two.c'):
        path = root / 'src' / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(FAKE_CMAKE if relative.endswith('.cmake') else '')
    return {name: str(root / 'src' / name) for name in ('executorch', 'esp-nn', 'esp-micro-speech-features')}


def shell_array(text, name):
    match = re.search(r'^%s=\((.*?)\)$' % name, text, re.S | re.M)
    return shlex.split(match.group(1).replace('\\\n', ' '))


def expand(tokens, env, arrays):
    """The little bash build.sh uses: ${ARR[@]}, $VAR and globs."""
    out = []
    for token in tokens:
        whole = re.fullmatch(r'\$\{(\w+)\[@\]\}', token)
        if whole:
            out.extend(arrays[whole.group(1)])
            continue
        token = re.sub(r'\$\{?(\w+)\}?', lambda m: env[m.group(1)], token)
        out.extend(sorted(glob.glob(token)) if '*' in token else [token])
    return out


def upstream_jobs_and_link(text, sources):
    """(compile jobs, link flags, compile command shapes) as build.sh's own text says them."""
    text = text.replace('\\\n', ' ')
    env = {'ET': sources['executorch'], 'NN': sources['esp-nn'], 'MF': sources['esp-micro-speech-features'],
           'WW': str(build_native.WAKEWORD_DIR), 'HERE': str(build_native.LINUX_WAKEWORD_DIR), 'OBJ': '<obj>'}
    assert 'WW="$HERE/../../esp32/components/muse_wakeword"' in text
    arrays = {name: shell_array(text, name) for name in ('COMMON', 'ETDEF', 'CXXONLY', 'INC_ET', 'INC_NN', 'INC_MF')}
    for name in ('INC_ET', 'INC_NN', 'INC_MF'):
        arrays[name] = expand(arrays[name], env, arrays)
    cmake = (pathlib.Path(sources['executorch']) / 'et_generated.cmake').read_text()
    arrays['et_core'] = build_native.parse_source_list(cmake, 'ET_CORE_SRCS')
    arrays['et_espnn'] = build_native.parse_source_list(cmake, 'ET_ESPNN_SRCS')
    lines = [line.strip() for line in text.splitlines()]
    start = next(i for i, line in enumerate(lines) if line.startswith('for f in "${et_core[@]}"'))
    stop = next(i for i, line in enumerate(lines) if line.startswith('for pid in'))
    jobs, loop, i = [], None, start
    while i < stop:
        line = lines[i]
        header = re.fullmatch(r'for f in (.*); do', line)
        if header:
            loop = expand(shlex.split(header.group(1)), env, arrays)
        elif line == 'done':
            loop = None
        elif line.startswith('add '):
            words = shlex.split(line)[1:]
            for f in (loop if loop is not None else [None]):
                local = dict(env, f=f) if f is not None else env
                lang, source, *flags = expand(words, local, arrays)
                if source.endswith('hey_muse_pte.S'):
                    source = 'hey_muse_pte.S'
                jobs.append(('c++' if lang == 'c++' else 'c', source, tuple(flags)))
        i += 1
    link_line = next(line for line in lines if line.startswith('"$CXX" -shared'))
    link = []
    for token in shlex.split(link_line)[1:]:
        if token in ('-o', '${objs[@]}') or token.endswith('.so.part'):
            continue
        link.append(re.sub(r'(--version-script=).*', r'\1<map>', token))
    body = text[text.index('compile() {'):text.index('add() {')]
    shapes = {'c++': [t for t in re.search(r'"\$CXX" (.*?) -c', body).group(1).split()],
              'c': [t for t in re.search(r'"\$CC" (.*?) -c', body).group(1).split()]}
    return jobs, link, shapes


def upstream_differences(text):
    """What differs between build.sh's text and build_native.py, minus the differences documented in the script."""
    with tempfile.TemporaryDirectory() as tmp:
        sources = fake_sources(pathlib.Path(tmp))
        theirs, link, shapes = upstream_jobs_and_link(text, sources)
        ours = [(job.lang, 'hey_muse_pte.S' if job.source.endswith('hey_muse_pte.S') else job.source, tuple(job.flags))
                for job in build_native.wakeword_jobs(sources, pathlib.Path(tmp))]
    problems = []
    for item in sorted(set(theirs) ^ set(ours)):
        problems.append(('only upstream: ' if item in theirs and item not in ours else 'only here: ') + repr(item)[-160:])
    if sorted(theirs) != sorted(ours) and not problems:
        problems.append('a job is listed a different number of times')
    # Link: this script adds -static-libstdc++ and, for 64-bit ABIs, the 16 KiB flag; nothing else may differ.
    here = [re.sub(r'(--version-script=).*', r'\1<map>', a) for a in build_native.link_args('x86', pathlib.Path('m'))
            if a != '-static-libstdc++']
    if link != here:
        problems.append('link flags: %r vs %r' % (link, here))
    # Compiler command shape: tool, COMMON, then CXXONLY or -std=c11, then the per-file flags.
    for lang, tool in (('c++', 'CXX'), ('c', 'CC')):
        command = build_native.compile_command(lang, 'CC', 'CXX', [], ['$@'])
        expected = [tool] + [t for t in shapes[lang]]
        flat = []
        for token in expected:
            flat.extend(arrays_of(text, token))
        if command != flat:
            problems.append('compile command for %s: %r vs %r' % (lang, flat, command))
    return problems


def arrays_of(text, token):
    whole = re.fullmatch(r'"\$\{(\w+)\[@\]\}"', token)
    if whole:
        return shell_array(text.replace('\\\n', ' '), whole.group(1))
    return [token.strip('"').replace('$@', '$@')]


@needs_vendor
class UpstreamComparisonTests(unittest.TestCase):
    """C1 relies on these: when upstream's build.sh changes, this script has to follow."""

    def test_build_sh_and_this_script_compile_the_same_files_with_the_same_flags(self):
        self.assertEqual([], upstream_differences(UPSTREAM_BUILD_SH.read_text()))

    def mutated(self, old, new):
        text = UPSTREAM_BUILD_SH.read_text()
        self.assertIn(old, text)
        return upstream_differences(text.replace(old, new, 1))

    def test_a_changed_per_file_flag_is_noticed(self):
        self.assertTrue(self.mutated('"$WW/ww_frontend.c" -I"$WW" -I"$WW/include" "${INC_MF[@]}" -ffp-contract=off',
                                     '"$WW/ww_frontend.c" -I"$WW" -I"$WW/include" "${INC_MF[@]}"'))

    def test_a_changed_nn_define_is_noticed(self):
        self.assertTrue(self.mutated('-DCONFIG_NN_OPTIMIZED=1', '-DCONFIG_NN_OPTIMIZED=0'))

    def test_an_added_source_file_is_noticed(self):
        self.assertTrue(self.mutated('add cc "$WW/ww_detector.c"', 'add cc "$WW/ww_extra.c" -I"$WW"\nadd cc "$WW/ww_detector.c"'))

    def test_a_changed_link_flag_is_noticed(self):
        self.assertTrue(self.mutated('-Wl,-z,noexecstack', '-Wl,-z,execstack'))

    def test_a_changed_language_standard_is_noticed(self):
        self.assertTrue(self.mutated('-std=c11', '-std=c17'))

    def test_a_changed_common_flag_is_noticed(self):
        self.assertTrue(self.mutated('-O2 -fPIC', '-O3 -fPIC'))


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


class StampTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = pathlib.Path(self.tmp.name)
        self.libs = root / 'abi'
        self.libs.mkdir()
        for name in build_native.LIBRARY_NAMES:
            (self.libs / name).write_bytes(b'good ' + name.encode())
        self.stamp = root / 'abi.json'
        build_native.write_stamp(self.stamp, 'inputs-1', self.libs)

    def current(self, digest='inputs-1'):
        return build_native.stamp_current(self.stamp, digest, self.libs)

    def test_untouched_outputs_are_up_to_date(self):
        self.assertTrue(self.current())

    def test_changed_inputs_rebuild(self):
        self.assertFalse(self.current('inputs-2'))

    def test_an_emptied_library_rebuilds(self):
        (self.libs / 'libopus.so').write_bytes(b'')
        self.assertFalse(self.current())

    def test_a_replaced_library_rebuilds(self):
        (self.libs / 'libmuse_wakeword.so').write_bytes(b'\0\0\0\0')
        self.assertFalse(self.current())

    def test_a_missing_library_or_stamp_rebuilds(self):
        (self.libs / 'libopus.so').unlink()
        self.assertFalse(self.current())
        self.stamp.unlink()
        self.assertFalse(self.current())

    def test_an_unreadable_stamp_rebuilds(self):
        self.stamp.write_text('old format\n')
        self.assertFalse(self.current())


class FailureMessageTests(unittest.TestCase):
    def run_main(self, argv, **patches):
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.ExitStack() as stack:
            for name, value in patches.items():
                stack.enter_context(mock.patch.object(build_native, name, value))
            code = build_native.main(argv)
        return code, err.getvalue()

    def test_missing_submodule_is_explained_before_anything_is_fetched(self):
        def fetch_must_not_run(*args, **kwargs):
            raise AssertionError('fetch ran')
        with tempfile.TemporaryDirectory() as tmp:
            code, err = self.run_main(['--abis', 'arm64-v8a', '--out', tmp + '/out'], fetch=fetch_must_not_run,
                                      WAKEWORD_DIR=pathlib.Path(tmp) / 'absent')
        self.assertEqual(1, code)
        self.assertIn('native build failed: ', err)
        self.assertIn('git submodule update --init', err)
        self.assertNotIn('Traceback', err)

    def test_os_errors_end_as_one_line_without_local_paths(self):
        def refuse(*args, **kwargs):
            raise PermissionError(13, 'Permission denied', '/Users/someone/private/dir/thing.zip')
        with tempfile.TemporaryDirectory() as tmp:
            code, err = self.run_main(['--abis', 'arm64-v8a', '--out', tmp + '/out'], fetch=refuse,
                                      check_sources_present=lambda: None)
        self.assertEqual(1, code)
        self.assertEqual('native build failed: PermissionError (thing.zip)\n', err)

    def test_http_errors_are_reported_by_class(self):
        import http.client

        def broken(*args, **kwargs):
            raise http.client.IncompleteRead(b'')
        with tempfile.TemporaryDirectory() as tmp:
            code, err = self.run_main(['--abis', 'arm64-v8a', '--out', tmp + '/out'], fetch=broken,
                                      check_sources_present=lambda: None)
        self.assertEqual(1, code)
        self.assertEqual('native build failed: IncompleteRead\n', err)

    def test_a_download_that_breaks_off_is_a_build_failure(self):
        import http.client
        pin = build_native.Archive('a/thing', '1', 'thing.zip', '0' * 64, 'https://example.invalid/thing.zip')
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(build_native.urllib.request, 'urlopen', side_effect=http.client.IncompleteRead(b'')):
            with self.assertRaises(build_native.NativeBuildError):
                build_native.fetch(pin, pathlib.Path(tmp), deps=None, offline=False)


class NoticesTests(unittest.TestCase):
    def test_notices_name_everything_that_is_linked_in(self):
        text = NOTICES.read_text()
        for needle in ('ExecuTorch', 'esp-nn', 'esp-micro-speech-features', 'Opus', 'FlatBuffers', 'KissFFT',
                       'TensorFlow', 'libc++', 'hey_muse'):
            self.assertIn(needle, text)
        # c10 and torch/headeronly are verbatim PyTorch files: PyTorch's own LICENSE, at the commit the archive pins.
        self.assertIn('e91899ca45f99811049ac7d539820f92a9acddde', text)
        self.assertIn('Copyright (c) 2016-     Facebook, Inc            (Adam Paszke)', text)
        for pin in build_native.ARCHIVES + [build_native.OPUS]:
            self.assertIn(pin.version, text, pin.name)
            self.assertIn(pin.sha256, text, pin.name)


if __name__ == '__main__':
    unittest.main()
