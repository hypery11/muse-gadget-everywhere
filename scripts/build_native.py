#!/usr/bin/env python3
"""Build libmuse_wakeword.so and libopus.so for Android from pinned sources.

    python3 scripts/build_native.py --abis arm64-v8a,x86_64 --out DIR
            [--deps DIR] [--offline] [--ndk PATH] [--jobs N]

Libraries land in DIR/<abi>/. The wake word library mirrors upstream's
linux/wakeword/build.sh (same sources, same flags, same exported symbols),
compiled with the pinned NDK instead of the host compiler; Opus is built
from its release tarball with CMake. Every archive is checked against its
SHA-256 before it is unpacked. Archives are cached in
~/.cache/muse-gadget-native, or taken from --deps DIR (same file names).
Standard library only; Python 3.9 or later; macOS and Linux hosts.
"""
from __future__ import annotations

import argparse
import collections
import concurrent.futures
import hashlib
import http.client
import json
import os
import pathlib
import re
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile

NDK_REVISION = '28.2.13676358'
API_LEVEL = 24
MAX_JOBS = 8
ROOT = pathlib.Path(__file__).resolve().parents[1]
SDK_SOURCE = ROOT / 'vendor/muse-gadget-sdk'
WAKEWORD_DIR = SDK_SOURCE / 'esp32/components/muse_wakeword'
LINUX_WAKEWORD_DIR = SDK_SOURCE / 'linux/wakeword'
DEFAULT_CACHE = pathlib.Path.home() / '.cache' / 'muse-gadget-native'
REGISTRY = 'https://components-file.espressif.com/components'

Archive = collections.namedtuple('Archive', 'name version file sha256 url')


def _registry(name, version, file, sha256):
    return Archive(name, version, file, sha256, '%s/%s/%s/%s' % (REGISTRY, name, version, file))


# name, version, file and SHA-256 are the ones in upstream's build.sh (a test compares them).
ARCHIVES = [
    _registry('pytorch/executorch', '1.6.0-dev.20261112', 'pytorch__executorch-v1.6.0-dev.20261112.zip',
              '7885747a7a47fe81b72f52b52884c122439a3304b117d0774dc05af3e03ba312'),
    _registry('espressif/esp-nn', '1.5.0', 'espressif__esp-nn-v1.5.0.zip',
              '50bdc2b89b54c1fae5d308a5961bb7a261453bbcc4e384ff1c696dea7514e1ce'),
    _registry('esphome/esp-micro-speech-features', '1.2.3', 'esphome__esp-micro-speech-features-v1.2.3.zip',
              '052a8f32e7a82f49593bfdc067638a8cee6542443726d1a7e5b01b3bd9d67eac'),
]
# The value in xiph's SHA256SUMS.txt; the xiph download and the GitHub xiph/opus v1.5.2 release asset match it.
OPUS = Archive('xiph/opus', '1.5.2', 'opus-1.5.2.tar.gz',
               '65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1',
               'https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz')

TRIPLES = {
    'armeabi-v7a': 'armv7a-linux-androideabi',
    'arm64-v8a': 'aarch64-linux-android',
    'x86': 'i686-linux-android',
    'x86_64': 'x86_64-linux-android',
}
PAGE_SIZE_FLAG = '-Wl,-z,max-page-size=16384'
PAGE_SIZE_ABIS = ('arm64-v8a', 'x86_64')

# Compiler flags, as in upstream's build.sh.
COMMON = ['-O2', '-fPIC', '-ffunction-sections', '-fdata-sections', '-DNDEBUG', '-w']
ETDEF = ['-DC10_USING_CUSTOM_GENERATED_MACROS', '-DET_USE_BUILTIN_FUNCTION_NAME=0',
         '-DFLATBUFFERS_MAX_ALIGNMENT=1024', '-DET_ENABLE_PROGRAM_VERIFICATION=1',
         '-DET_LOG_ENABLED=0', '-DET_MIN_LOG_LEVEL=Error']
CXXONLY = ['-std=c++17', '-fno-exceptions', '-fno-rtti', '-fno-threadsafe-statics']

# The symbols upstream's exports.map keeps.
EXPORTS = ['ww_runner_create', 'ww_runner_destroy', 'ww_runner_reset', 'ww_runner_feed',
           'ww_runner_set_listening', 'ww_runner_set_suppressed', 'ww_runner_ok',
           'ww_runner_set_score_hook', 'muse_ww_resampler_create', 'muse_ww_resampler_destroy',
           'muse_ww_resampler_reset', 'muse_ww_resampler_feed']


# Bionic only declares aligned_alloc from API 28, and upstream's runner uses it (host/esp_heap_caps.h and
# ww_runner_espnn.cpp, which this build must not edit). Force-included into every compile, this maps it to
# posix_memalign, which API 17 has; blocks are released with free() as before.
COMPAT_HEADER = '''\
#pragma once
#ifndef __ASSEMBLER__
#include <stdlib.h>
#if defined(__ANDROID__) && __ANDROID_API__ < 28
#ifdef __cplusplus
extern "C" {
#endif
static inline void *muse_aligned_alloc(size_t alignment, size_t size) {
    void *block = 0;
    if (alignment < sizeof(void *)) alignment = sizeof(void *);
    return posix_memalign(&block, alignment, size) == 0 ? block : 0;
}
#ifdef __cplusplus
}
namespace std { using ::muse_aligned_alloc; }
#endif
#define aligned_alloc muse_aligned_alloc
#endif
#endif
'''


class NativeBuildError(Exception):
    pass


Job = collections.namedtuple('Job', 'lang source flags')


# --- archives ---------------------------------------------------------------

def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as handle:
        for block in iter(lambda: handle.read(1 << 20), b''):
            digest.update(block)
    return digest.hexdigest()


def fetch(pin, cache, deps=None, offline=False):
    """Return the cached archive for pin, after checking its SHA-256."""
    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / pin.file
    part = archive.with_name(archive.name + '.part')
    if deps is not None and (deps / pin.file).is_file():
        shutil.copyfile(str(deps / pin.file), str(part))
        os.replace(str(part), str(archive))
    elif not archive.is_file():
        if offline:
            raise NativeBuildError('%s is not in %s and --offline is set' % (
                pin.file, deps if deps is not None else cache))
        print('Downloading %s %s' % (pin.name, pin.version), flush=True)
        try:
            request = urllib.request.Request(pin.url, headers={'User-Agent': 'build-native'})
            with urllib.request.urlopen(request, timeout=120) as response, open(str(part), 'wb') as out:
                shutil.copyfileobj(response, out)
        except (OSError, http.client.HTTPException) as error:
            if part.exists():
                part.unlink()
            raise NativeBuildError("couldn't download %s %s (%s)" % (pin.name, pin.version, type(error).__name__))
        os.replace(str(part), str(archive))
    actual = sha256_file(archive)
    if actual != pin.sha256:
        archive.unlink()
        raise NativeBuildError("%s doesn't match its SHA-256 (got %s)" % (pin.file, actual))
    return archive


def _inside(base, name):
    target = (base / name).resolve()
    return target == base.resolve() or base.resolve() in target.parents


def unpack(archive, destination):
    """Unpack a verified archive; refuse members that would land outside destination."""
    destination.mkdir(parents=True, exist_ok=True)
    if archive.name.endswith('.zip'):
        with zipfile.ZipFile(str(archive)) as package:
            for name in package.namelist():
                if not _inside(destination, name):
                    raise NativeBuildError('%s has a member outside its directory' % archive.name)
            package.extractall(str(destination))
    else:
        with tarfile.open(str(archive)) as package:
            members = package.getmembers()
            for member in members:
                if not _inside(destination, member.name) or member.issym() or member.islnk() or member.isdev():
                    raise NativeBuildError('%s has an unexpected member' % archive.name)
            package.extractall(str(destination), members=members)


# --- toolchain --------------------------------------------------------------

def sdk_locations(environ=None, root=ROOT):
    environ = os.environ if environ is None else environ
    found = [environ.get(key) for key in ('ANDROID_SDK_ROOT', 'ANDROID_HOME')]
    properties = root / 'local.properties'
    if properties.is_file():
        for line in properties.read_text().splitlines():
            if line.startswith('sdk.dir='):
                found.append(line.split('=', 1)[1].strip())
    found += [str(pathlib.Path.home() / 'Library/Android/sdk'), str(pathlib.Path.home() / 'Android/Sdk')]
    return [pathlib.Path(path) for path in found if path]


def find_ndk(explicit, environ=None):
    if explicit:
        return pathlib.Path(explicit)
    for sdk in sdk_locations(environ):
        candidate = sdk / 'ndk' / NDK_REVISION
        if candidate.is_dir():
            return candidate
    raise NativeBuildError('NDK %s not found; install it with: sdkmanager "ndk;%s" (or pass --ndk)' % (
        NDK_REVISION, NDK_REVISION))


def check_ndk(ndk):
    properties = ndk / 'source.properties'
    revision = None
    if properties.is_file():
        match = re.search(r'^Pkg\.Revision\s*=\s*(\S+)', properties.read_text(), re.M)
        revision = match.group(1) if match else None
    if revision != NDK_REVISION:
        raise NativeBuildError('the NDK must be revision %s, but %s is %s' % (
            NDK_REVISION, ndk, revision or 'not an NDK'))


def toolchain_bin(ndk):
    found = sorted((ndk / 'toolchains/llvm/prebuilt').glob('*/bin'))
    if not found:
        raise NativeBuildError('no LLVM toolchain under %s' % ndk)
    return found[0]


def find_tool(name):
    path = shutil.which(name)
    if path:
        return path
    for sdk in sdk_locations():
        found = sorted(sdk.glob('cmake/*/bin/' + name))
        if found:
            return str(found[-1])
    raise NativeBuildError('%s is needed to build Opus (install CMake and Ninja, or the SDK package cmake;3.22.1)' % name)


def job_count(cpus, requested=None):
    limit = requested if requested else MAX_JOBS
    return max(1, min(limit, MAX_JOBS, cpus or 2))


# --- wake word --------------------------------------------------------------

def parse_source_list(text, name):
    """The "src/..." entries of set(NAME ... ), the way build.sh's sed|grep pipeline reads them."""
    found, inside = [], False
    for line in text.splitlines():
        if not inside:
            if not line.startswith('set(' + name):
                continue
            inside = True
        elif line.startswith(')'):
            inside = False
            continue
        found += re.findall(r'"(src/[^"]*)"', line)
    return found


def wakeword_jobs(sources, work):
    """Every compile of libmuse_wakeword.so, with upstream's per-file flags. Paths are strings."""
    et, nn, mf = sources['executorch'], sources['esp-nn'], sources['esp-micro-speech-features']
    ww, linux_ww = str(WAKEWORD_DIR), str(LINUX_WAKEWORD_DIR)
    inc_et = ['-I%s/include' % et, '-I%s/priv_include' % et]
    inc_nn = ['-I%s/include' % nn, '-I%s/src/common' % nn]
    inc_mf = ['-I%s/include' % mf]
    cmake = (pathlib.Path(et) / 'et_generated.cmake').read_text()
    core = parse_source_list(cmake, 'ET_CORE_SRCS')
    espnn = parse_source_list(cmake, 'ET_ESPNN_SRCS')
    if not (len(core) > 10 and len(espnn) == 3):
        raise NativeBuildError('unexpected ExecuTorch source lists')
    jobs = []
    for relative in core + espnn:
        jobs.append(Job('c++', '%s/%s' % (et, relative), ['-I%s/host' % ww] + inc_et + inc_nn + ETDEF))
    jobs.append(Job('c++', '%s/host/et_pal.cpp' % ww, inc_et + ETDEF))
    # esp-nn's portable C kernels; CONFIG_NN_OPTIMIZED picks its generic optimised C.
    nn_files = sorted(pathlib.Path(nn).glob('src/*/*_ansi.c'))
    nn_files += [pathlib.Path(nn, 'src/convolution/esp_nn_conv_opt.c'),
                 pathlib.Path(nn, 'src/convolution/esp_nn_depthwise_conv_opt.c'),
                 pathlib.Path(nn, 'src/softmax/esp_nn_softmax_opt.c'),
                 pathlib.Path(nn, 'src/common/esp_nn_multicore.c')]
    for path in nn_files:
        jobs.append(Job('c', str(path), ['-I%s/host' % ww] + inc_nn + ['-DCONFIG_NN_OPTIMIZED=1']))
    for path in sorted(pathlib.Path(mf).glob('src/*.c')):
        jobs.append(Job('c', str(path), inc_mf + ['-I%s/src' % mf]))
    jobs.append(Job('c', '%s/ww_frontend.c' % ww, ['-I' + ww, '-I%s/include' % ww] + inc_mf + ['-ffp-contract=off']))
    jobs.append(Job('c', '%s/ww_detector.c' % ww, ['-I' + ww, '-I%s/include' % ww]))
    jobs.append(Job('c++', '%s/ww_runner_espnn.cpp' % ww, ['-I' + ww, '-I%s/include' % ww] + inc_et + ETDEF))
    # The detector tap's 24 to 16 kHz resampler.
    jobs.append(Job('c', '%s/ww_resample.c' % linux_ww, ['-ffp-contract=off']))
    # The model, embedded 16-aligned as in the firmware.
    model = pathlib.Path(ww, 'models/hey_muse.pte')
    template = pathlib.Path(ww, 'hey_muse_pte.S.in').read_text()
    assembly = pathlib.Path(work, 'hey_muse_pte.S')
    assembly.write_text(template.replace('@HEY_MUSE_PTE_PATH@', str(model))
                        .replace('@HEY_MUSE_PTE_LEN@', str(model.stat().st_size)))
    jobs.append(Job('c', str(assembly), []))
    return jobs


def exports_map():
    return '{ global: %s; local: *; };\n' % '; '.join(EXPORTS)


def link_args(abi, version_script):
    args = ['-shared', '-static-libstdc++', '-Wl,--gc-sections', '-Wl,-O1',
            '-Wl,--version-script=%s' % version_script,
            '-Wl,-z,defs', '-Wl,-z,noexecstack', '-Wl,-z,relro,-z,now']
    if abi in PAGE_SIZE_ABIS:
        args.append(PAGE_SIZE_FLAG)
    return args + ['-lm']


def prefix_maps(mappings):
    return ['-ffile-prefix-map=%s=%s' % (path, label) for path, label in mappings]


def run(command, what):
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, universal_newlines=True)
    if result.returncode != 0:
        tail = '\n'.join(result.stdout.strip().splitlines()[-15:])
        raise NativeBuildError('%s failed:\n%s' % (what, tail))


def compile_command(lang, cc, cxx, extra, flags):
    """The compiler and flags for one file: upstream's compile() plus extra (prefix maps, compat header) before the per-file flags."""
    if lang == 'c++':
        return [cxx] + COMMON + CXXONLY + extra + flags
    return [cc] + COMMON + ['-std=c11'] + extra + flags


def compile_all(jobs, tools, maps, objdir, count):
    objdir.mkdir(parents=True, exist_ok=True)
    cc, cxx = tools

    def one(job):
        digest = hashlib.sha256(job.source.encode()).hexdigest()[:12]
        obj = objdir / ('%s-%s.o' % (digest, os.path.basename(job.source)))
        command = compile_command(job.lang, cc, cxx, maps, job.flags)
        run(command + ['-c', job.source, '-o', str(obj)], 'compiling %s' % os.path.basename(job.source))
        return obj

    with concurrent.futures.ThreadPoolExecutor(max_workers=count) as pool:
        futures = [pool.submit(one, job) for job in jobs]
        done = [future.result() for future in futures]
    return done


def check_no_local_paths(library, needles):
    """Fail when the library carries a build machine path. Never prints the path itself."""
    data = pathlib.Path(library).read_bytes()
    for needle in set(needles) | {'/Users/', '/Volumes/'}:
        if len(needle) >= 5 and needle.encode() in data:
            raise NativeBuildError('%s contains a local path (%s...)' % (
                os.path.basename(str(library)), needle[:5]))


# --- Opus -------------------------------------------------------------------

def opus_cmake_args(abi, ndk, source, build, maps):
    flags = ' '.join(shlex.quote(flag) for flag in maps)  # CMake puts these on a shell command line
    args = ['-S', str(source), '-B', str(build),
            '-DCMAKE_TOOLCHAIN_FILE=%s/build/cmake/android.toolchain.cmake' % ndk,
            '-DANDROID_ABI=%s' % abi, '-DANDROID_PLATFORM=android-%d' % API_LEVEL,
            '-DCMAKE_BUILD_TYPE=Release', '-DBUILD_SHARED_LIBS=ON',
            '-DOPUS_BUILD_TESTING=OFF', '-DOPUS_BUILD_PROGRAMS=OFF',
            '-DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF', '-DOPUS_INSTALL_CMAKE_CONFIG_MODULE=OFF',
            '-DCMAKE_C_FLAGS=%s' % flags]
    if abi in PAGE_SIZE_ABIS:
        args.append('-DCMAKE_SHARED_LINKER_FLAGS=%s' % PAGE_SIZE_FLAG)
    return args


# --- driver -----------------------------------------------------------------

LIBRARY_NAMES = ('libmuse_wakeword.so', 'libopus.so')


def write_stamp(stamp, digest, destination):
    """Record the inputs hash and the SHA-256 of each library, so a damaged output is never taken for a good one."""
    libraries = {name: sha256_file(destination / name) for name in LIBRARY_NAMES}
    stamp.write_text(json.dumps({'inputs': digest, 'libraries': libraries}, sort_keys=True) + '\n')


def stamp_current(stamp, digest, destination):
    try:
        recorded = json.loads(stamp.read_text())
        return recorded['inputs'] == digest and all(
            (destination / name).is_file() and sha256_file(destination / name) == recorded['libraries'][name]
            for name in LIBRARY_NAMES)
    except (OSError, ValueError, KeyError, TypeError):
        return False


def check_sources_present():
    for directory in (WAKEWORD_DIR, LINUX_WAKEWORD_DIR):
        if not directory.is_dir():
            raise NativeBuildError('the muse-gadget-sdk sources are missing; run: git submodule update --init')


def describe(error):
    """Class and file name only: messages must not carry local paths."""
    name = getattr(error, 'filename', None)
    return type(error).__name__ + (' (%s)' % os.path.basename(str(name)) if name else '')


def inputs_hash(abi, directories, script_bytes):
    digest = hashlib.sha256()
    digest.update(abi.encode() + b'\0' + NDK_REVISION.encode() + b'\0' + script_bytes)
    for directory in directories:
        for path in sorted(p for p in pathlib.Path(directory).rglob('*') if p.is_file()):
            digest.update(str(path.relative_to(directory)).encode() + b'\0')
            digest.update(path.read_bytes())
    return digest.hexdigest()


def build_abi(abi, ndk, work, sources, opus_source, out, cpus, cmake_tools):
    toolchain = toolchain_bin(ndk)
    triple = TRIPLES[abi]
    cc = str(toolchain / ('%s%d-clang' % (triple, API_LEVEL)))
    cxx = str(toolchain / ('%s%d-clang++' % (triple, API_LEVEL)))
    strip = str(toolchain / 'llvm-strip')
    maps = prefix_maps([(str(work), 'build'), (str(SDK_SOURCE), 'muse-gadget-sdk'), (str(ROOT), 'repo')])
    abi_work = pathlib.Path(work) / abi
    abi_work.mkdir(parents=True)
    compat = abi_work / 'muse_android_compat.h'
    compat.write_text(COMPAT_HEADER)
    destination = out / abi
    destination.mkdir(parents=True, exist_ok=True)
    needles = [str(work), str(ROOT), str(ndk), str(pathlib.Path.home())]

    jobs = wakeword_jobs(sources, abi_work)
    print('[%s] compiling %d wake word files' % (abi, len(jobs)), flush=True)
    objects = compile_all(jobs, (cc, cxx), maps + ['-include', str(compat)], abi_work / 'obj', cpus)
    version_script = abi_work / 'exports.map'
    version_script.write_text(exports_map())
    wake = abi_work / 'libmuse_wakeword.so'
    run([cxx] + ['-o', str(wake)] + [str(o) for o in objects] + link_args(abi, version_script), 'linking libmuse_wakeword.so')
    run([strip, '--strip-unneeded', str(wake)], 'stripping libmuse_wakeword.so')
    check_no_local_paths(wake, needles)

    print('[%s] building Opus' % abi, flush=True)
    cmake, ninja = cmake_tools
    build = abi_work / 'opus'
    run([cmake, '-G', 'Ninja', '-DCMAKE_MAKE_PROGRAM=%s' % ninja] + opus_cmake_args(abi, ndk, opus_source, build, maps),
        'configuring Opus')
    run([cmake, '--build', str(build), '--parallel', str(cpus)], 'building Opus')
    opus = build / 'libopus.so'
    if not opus.is_file():
        raise NativeBuildError('Opus did not produce libopus.so')
    run([strip, '--strip-unneeded', str(opus)], 'stripping libopus.so')
    check_no_local_paths(opus, needles)

    for library in (wake, opus):
        shutil.copyfile(str(library), str(destination / (library.name + '.part')))
        os.replace(str(destination / (library.name + '.part')), str(destination / library.name))
    print('[%s] libmuse_wakeword.so %d bytes, libopus.so %d bytes' % (
        abi, (destination / 'libmuse_wakeword.so').stat().st_size, (destination / 'libopus.so').stat().st_size),
        flush=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Build libmuse_wakeword.so and libopus.so for Android.')
    parser.add_argument('--abis', required=True, help='comma separated: %s' % ','.join(TRIPLES))
    parser.add_argument('--out', required=True, help='directory that gets <abi>/libmuse_wakeword.so and libopus.so')
    parser.add_argument('--deps', help='directory with the pinned archives (same file names)')
    parser.add_argument('--offline', action='store_true', help='never download')
    parser.add_argument('--ndk', help='NDK %s (default: from the Android SDK location)' % NDK_REVISION)
    parser.add_argument('--jobs', type=int, help='parallel compile jobs (at most %d)' % MAX_JOBS)
    args = parser.parse_args(argv)
    try:
        check_sources_present()
        abis = [abi for abi in args.abis.split(',') if abi]
        unknown = [abi for abi in abis if abi not in TRIPLES]
        if not abis or unknown:
            raise NativeBuildError('unknown ABI: %s' % (','.join(unknown) or '(none)'))
        out = pathlib.Path(args.out).resolve()
        deps = pathlib.Path(args.deps) if args.deps else None
        archives = {pin.file: fetch(pin, DEFAULT_CACHE, deps=deps, offline=args.offline)
                    for pin in ARCHIVES + [OPUS]}
        ndk = find_ndk(args.ndk)
        check_ndk(ndk)
        cmake_tools = (find_tool('cmake'), find_tool('ninja'))
        script_bytes = pathlib.Path(__file__).read_bytes()
        hash_inputs = [WAKEWORD_DIR, LINUX_WAKEWORD_DIR]
        stamps = out.with_name(out.name + '.stamps')
        stamps.mkdir(parents=True, exist_ok=True)
        pending = []
        for abi in abis:
            digest = inputs_hash(abi, hash_inputs, script_bytes)
            stamp = stamps / (abi + '.json')
            if stamp_current(stamp, digest, out / abi):
                print('[%s] up to date' % abi, flush=True)
            else:
                pending.append((abi, digest, stamp))
        if pending:
            work = tempfile.mkdtemp(prefix='muse-native-')
            try:
                sources = {}
                for pin in ARCHIVES:
                    sources[pin.name.split('/')[1]] = str(pathlib.Path(work) / 'src' / pin.name.split('/')[1])
                    unpack(archives[pin.file], pathlib.Path(sources[pin.name.split('/')[1]]))
                unpack(archives[OPUS.file], pathlib.Path(work) / 'opus')
                opus_source = pathlib.Path(work) / 'opus' / ('opus-%s' % OPUS.version)
                cpus = job_count(os.cpu_count(), args.jobs)
                for abi, digest, stamp in pending:
                    if stamp.exists():
                        stamp.unlink()
                    build_abi(abi, ndk, work, sources, opus_source, out, cpus, cmake_tools)
                    write_stamp(stamp, digest, out / abi)
            finally:
                shutil.rmtree(work, ignore_errors=True)
    except NativeBuildError as error:
        print('native build failed: %s' % error, file=sys.stderr)
        return 1
    except (OSError, http.client.HTTPException) as error:
        print('native build failed: %s' % describe(error), file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
