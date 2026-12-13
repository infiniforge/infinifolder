#!/usr/bin/env python3
"""Exercise cache recovery and eviction in the built APK on Android ART.

Run after ./build.sh from Termux. Uses isolated storage and in-memory preferences;
never opens or removes application/user cache files.
"""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'build/disk-cache'
SDK = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'android-sdk')))
ANDROID = SDK / 'platforms/android-36/android.jar'
CLASSES = OUT / 'classes'
DEX = OUT / 'apk-test-dex'
CLASSES.mkdir(parents=True, exist_ok=True)
DEX.mkdir(parents=True, exist_ok=True)
# Compile only the runner; reflection resolves DiskCache from the actual APK.
subprocess.run(['javac', '-classpath', str(ANDROID), '-d', str(CLASSES),
    str(ROOT / 'scripts/runtime/DiskCacheRuntimeCheck.java')], check=True)
dex_file = DEX / 'classes.dex'
if dex_file.exists():
    dex_file.chmod(0o644)
subprocess.run([str(SDK / 'build-tools/36.0.0/d8'), '--min-api', '26',
    '--lib', str(ANDROID), '--classpath', str(CLASSES), '--output', str(DEX),
    *[str(p) for p in CLASSES.glob('DiskCacheRuntimeCheck*.class')]], check=True)
dex_file.chmod(0o444)
apk = OUT / 'folder-runtime.apk'
if apk.exists():
    apk.chmod(0o644)
shutil.copyfile(ROOT / 'app/build/outputs/apk/debug/app-debug.apk', apk)
apk.chmod(0o444)
env = os.environ.copy()
env.pop('LD_LIBRARY_PATH', None)
env.pop('LD_PRELOAD', None)
env['CLASSPATH'] = str(dex_file) + ':' + str(apk)
log = OUT / 'apk-runtime.log'
with log.open('w') as output:
    result = subprocess.run(['/system/bin/app_process64', '/system/bin',
        'DiskCacheRuntimeCheck', str(OUT / 'isolated-cache')], env=env, stdout=output,
        stderr=subprocess.STDOUT, timeout=60)
print(log.read_text(), end='')
with apk.open('rb') as source:
    print('APK SHA-256: ' + hashlib.file_digest(source, 'sha256').hexdigest())
raise SystemExit(result.returncode)
