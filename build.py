#!/usr/bin/env python3
"""Build unsigned broker APK and Termux DEX on any host with JDK and Android SDK."""
import argparse
from hashlib import sha256

import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
from tempfile import TemporaryDirectory
from urllib.request import urlopen
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / 'build'
API = 36
MIN_API = 31
BUILD_TOOLS = '36.0.0'
PROJECT_LICENSE = 'META-INF/LICENSE-android-usb-serial-bridge.txt'
UPSTREAM = 'e1018ab31c118b7d2e15fc7c2e9c5b19f33eb1f1'
DRIVER = ('https://codeload.github.com/mik3y/usb-serial-for-android/zip/' + UPSTREAM,
          'fd41a5212dc6927bede0af0f5f817c4478c9f9230f5f3b7eaf2663b5b32e83c3')
ANNOTATION = ('https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-jvm/1.9.0/annotation-jvm-1.9.0.jar',
              '3236e1e44c41da378c1ac9b515bee0501d8dc512991465100acb4dfe64059a4e')


def acquire(name, record, supplied):
    url, expected = record
    dest = BUILD / 'deps' / name
    dest.parent.mkdir(parents=True, exist_ok=True)
    if supplied:
        data = supplied.read_bytes()
    elif dest.exists():
        data = dest.read_bytes()
    else:
        with urlopen(url, timeout=35) as stream:
            data = stream.read(16_000_000)
    digest = sha256(data).hexdigest()
    if digest != expected:
        raise SystemExit(f'{name}: SHA-256 mismatch ({digest}); no unverified dependency was used.')
    if not dest.is_file() or dest.read_bytes() != data:
        path = dest.with_suffix('.verified.tmp')
        path.write_bytes(data)
        path.replace(dest)
    print(f'{name}: SHA-256 verified', flush=True)
    return dest


def vendor(archive):
    out = BUILD / 'upstream'
    sources = []
    notice = None
    with ZipFile(archive) as z:
        for name in z.namelist():
            path = PurePosixPath(name)
            if not path.parts or '..' in path.parts or path.is_absolute():
                raise SystemExit('Unexpected archive path')
            info = path.parts[1:]
            if info in (('LICENSE',), ('LICENSE.txt',)):
                notice = z.read(name)
            if not name.endswith('.java') or info[:4] != ('usbSerialForAndroid', 'src', 'main', 'java'):
                continue
            file = out.joinpath(*info[4:])
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(z.read(name))
            sources.append(file)
    if not sources or not notice or not (out / 'com/hoho/android/usbserial/driver/UsbSerialProber.java').is_file():
        raise SystemExit('Pinned upstream serial driver or license not found')
    # Upstream Gradle generates this flag; release drivers never interpret debug-only baud encodings.
    config = out / 'com/hoho/android/usbserial/BuildConfig.java'
    config.write_text('package com.hoho.android.usbserial;\n'
                      'public final class BuildConfig { public static final boolean DEBUG = false; }\n',
                      encoding='ascii')
    sources.append(config)
    return sources, notice


def run(*args):
    subprocess.run(list(map(str, args)), check=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--sdk', type=Path)
    p.add_argument('--annotation', type=Path, help='pre-downloaded pinned JAR')
    p.add_argument('--driver', type=Path, help='pre-downloaded pinned source archive')
    slice_ = p.add_mutually_exclusive_group()
    slice_.add_argument('--deps-only', action='store_true')
    slice_.add_argument('--clients-only', action='store_true', help='build both clients without Android driver dependencies')
    slice_.add_argument('--probe-only', action='store_true', help='build the separate Android acceptance APK')
    a = p.parse_args()
    annotation = None
    drivers, notice = [], b''
    if not (a.clients_only or a.probe_only):
        drivers, notice = vendor(acquire('mik3y.zip', DRIVER, a.driver))
        annotation = acquire('annotation-jvm.jar', ANNOTATION, a.annotation)
    if a.deps_only:
        print(f'{len(drivers)} driver sources and MIT notice verified')
        return
    android_home = a.sdk or os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')
    if not android_home:
        p.error('set ANDROID_SDK_ROOT or pass --sdk')
    sdk = Path(android_home).resolve(strict=True)
    api = sdk / f'platforms/android-{API}/android.jar'
    tools = sdk / 'build-tools' / BUILD_TOOLS
    exe = '.exe' if os.name == 'nt' else ''
    aapt2 = tools / f'aapt2{exe}'
    zipalign = tools / f'zipalign{exe}'
    r8 = tools / 'lib/d8.jar'
    for path in (api, aapt2, zipalign, r8):
        if not path.is_file():
            raise SystemExit(f'Install Android API {API} and Build Tools {BUILD_TOOLS}: missing {path}')

    build_out = BUILD / 'work'
    build_out.mkdir(parents=True, exist_ok=True)
    dist = BUILD / 'dist'
    dist.mkdir(exist_ok=True)
    common = sorted((ROOT / 'common/src/main/java').rglob('*.java'))
    app = sorted((ROOT / 'app/src/main/java').rglob('*.java'))
    cli = sorted((ROOT / 'termux/src/main/java').rglob('*.java'))
    sample = sorted((ROOT / 'examples/android/src/main/java').rglob('*.java'))
    if not (common and cli and sample):
        raise SystemExit('Common interface, Termux CLI and Android example sources are all required')

    def jar_for(kind, sources, classpath):
        classes = build_out / f'{kind}-classes'
        if classes.is_dir():
            shutil.rmtree(classes)
        classes.mkdir()
        args = build_out / (kind + '.javac.args')
        # JDK argfiles also avoid Windows CreateProcess command-line limits.
        args.write_text('\n'.join('"' + Path(v).as_posix() + '"' for v in sources), encoding='utf-8')
        run('javac', '--release', '8', '-Xlint:-options', '-cp', os.pathsep.join(map(str, classpath)),
            '-d', classes, '@' + str(args))
        if kind == 'sample':
            return None
        dictionary = build_out / f'{kind}.jar'
        dictionary.unlink(missing_ok=True)
        bytecode = build_out / (kind + '-classes.jar')
        with ZipFile(bytecode, 'w', ZIP_DEFLATED) as archive:
            for path in sorted(classes.rglob('*.class')):
                archive.write(path, path.relative_to(classes).as_posix())
        d8cp = ['--classpath', annotation] if annotation in classpath else []
        run('java', '-cp', r8, 'com.android.tools.r8.D8', '--release', '--min-api', MIN_API,
            '--lib', api, *d8cp, '--output', dictionary, bytecode)
        if kind == 'termux':
            with ZipFile(dictionary, 'a', ZIP_DEFLATED) as archive:
                archive.writestr(PROJECT_LICENSE, (ROOT / 'LICENSE').read_bytes())
        return dictionary

    def assemble_apk(kind, manifest, bytecode, output, extra=None):
        base = build_out / (kind + '-resources.apk')
        version = ['--version-code', 3, '--version-name', '0.3.0'] if kind == 'broker' else []
        run(aapt2, 'link', '-I', api, '--manifest', manifest, '--min-sdk-version', MIN_API,
            '--target-sdk-version', API, *version, '-o', base)
        unaligned = build_out / (kind + '-unaligned.apk')
        with ZipFile(base) as resources, ZipFile(bytecode) as dex, ZipFile(unaligned, 'w', ZIP_DEFLATED) as archive:
            for info in resources.infolist():
                archive.writestr(info, resources.read(info))
            for name in dex.namelist():
                if name.endswith('.dex'):
                    archive.writestr(name, dex.read(name))
            for name, data in (extra or {}).items():
                archive.writestr(name, data)
        run(zipalign, '-f', '-P', '16', '4', unaligned, output)
        run(zipalign, '-c', '-P', '16', '4', output)
        run(aapt2, 'dump', 'badging', output)

    if a.probe_only:
        probe = ROOT / 'tests/android-probe'
        sources = sorted((probe / 'src/main/java').rglob('*.java'))
        if not sources:
            raise SystemExit('Separate Android acceptance probe not found')
        probe_dex = jar_for('probe', [*common, *sample, *sources], [api])
        if probe_dex is None:
            raise SystemExit('Acceptance probe DEX not generated')
        output = BUILD / 'usb-serial-probe-unsigned.apk'
        with TemporaryDirectory(prefix='.probe-stage-', dir=BUILD) as running:
            checked = Path(running) / output.name
            assemble_apk('probe', probe / 'AndroidManifest.xml', probe_dex, checked,
                         {PROJECT_LICENSE: (ROOT / 'LICENSE').read_bytes()})
            checked.replace(output)
        print(output)
        return

    cli_dex = jar_for('termux', [*common, *cli], [api])
    jar_for('sample', [*common, *sample], [api])
    if cli_dex is None:
        raise SystemExit('Termux DEX was not generated')
    if a.clients_only:
        with ZipFile(cli_dex) as archive:
            if not archive.read('classes.dex').startswith(b'dex\n'):
                raise SystemExit('Expected Android DEX from the Termux client build')
        print(f'Termux client DEX: {cli_dex}; native example compiled')
        return
    if not app or annotation is None:
        raise SystemExit('Broker app sources and dependencies are required')
    apk_dex = jar_for('broker', [*common, *app, *drivers], [api, annotation])
    if apk_dex is None:
        raise SystemExit('Application DEX was not generated')
    manifest = ROOT / 'app/src/main/AndroidManifest.xml'
    with TemporaryDirectory(prefix='.bundle-stage-', dir=BUILD) as running:
        staged = Path(running)
        apk = staged / 'usb-serial-bridge-unsigned.apk'
        assemble_apk('broker', manifest, apk_dex, apk, {
            'META-INF/LICENSE-usb-serial-for-android.txt': notice,
            PROJECT_LICENSE: (ROOT / 'LICENSE').read_bytes(),
        })
        jar = staged / 'usb-serial-binder.jar'
        shutil.copyfile(cli_dex, jar)
        receipt = staged / 'SHA256.json'
        hashes = {p.name: sha256(p.read_bytes()).hexdigest() for p in (apk, jar)}
        receipt.write_text(json.dumps(hashes, indent=2) + '\n', encoding='utf-8')
        # Keep the previous bundle during compilation. Once publishing starts,
        # no old receipt may attest to an interrupted mix of old and new files.
        (dist / receipt.name).unlink(missing_ok=True)
        apk.replace(dist / apk.name)
        jar.replace(dist / jar.name)
        receipt.replace(dist / receipt.name)
    print(dist)


if __name__ == '__main__':
    main()
