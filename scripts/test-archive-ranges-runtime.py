#!/usr/bin/env python3
"""Generated large RAR fixture; actual Folder APK DEX/native reader under Android ART."""
from pathlib import Path
import os,struct,zlib,zipfile,subprocess,shutil
root=Path(__file__).resolve().parents[1]
work=root/'build/archive-ranges-runtime';work.mkdir(parents=True,exist_ok=True)
def header(kind,flags,body):
 raw=struct.pack('<BHH',kind,flags,len(body)+7)+body
 return struct.pack('<H',zlib.crc32(raw)&65535)+raw
payload=bytes((i*17)&255 for i in range(256))*(16*1024*1024//256)
cue=b'FILE "disc.bin" BINARY\n TRACK 01 MODE1/2048\n INDEX 01 00:00:00\n'
(work/'disc.cue').write_bytes(cue)
def rar(damage=False):
 result=bytearray(b'Rar!\x1a\x07\x00')+header(0x73,0,bytes(6))
 for name,data in [(b'disc.bin',payload),(b'disc.cue',cue)]:
  body=struct.pack('<IIBIIBBHI',len(data),len(data),3,zlib.crc32(data),0,20,0x30,len(name),0o100644)+name
  result+=header(0x74,0x8000,body)
  if damage and name==b'disc.bin':data=data[:-1]+bytes([data[-1]^1])
  result+=data
 return result+header(0x7b,0,b'')
(work/'large.rar').write_bytes(rar());(work/'damaged.rar').write_bytes(rar(True))
(work/'00-disc.img').write_bytes(payload)
(work/'99-disc.ccd').write_text('[CloneCD]\nVersion=3\n')
solid=work/'solid.7z'
if solid.exists():solid.unlink()
subprocess.run(['7zz','a','-t7z','-m0=LZMA:d=16m:lc=4','-ms=on','-mqs=off',
                solid.name,'00-disc.img','99-disc.ccd'],cwd=work,check=True,capture_output=True)
layout=subprocess.check_output(['7zz','l','-slt',str(solid)],text=True)
assert 'Blocks = 1' in layout and layout.index('Path = 00-disc.img') < layout.index('Path = 99-disc.ccd')
apk=work/'runtime.apk'
if apk.exists():apk.chmod(0o600)
shutil.copyfile(root/'app-debug.apk',apk);apk.chmod(0o444)
native=work/'native';native.mkdir(exist_ok=True)
with zipfile.ZipFile(apk) as z:
 for name in z.namelist():
  if name.startswith('lib/arm64-v8a/') and '7-Zip' in name:
   (native/Path(name).name).write_bytes(z.read(name))
env=os.environ.copy();env['CLASSPATH']=str(apk)
env.pop('LD_PRELOAD',None);env.pop('LD_LIBRARY_PATH',None)
result=subprocess.run(['/system/bin/app_process64','-Djava.library.path='+str(native),'/system/bin','com.infinifolder.ArchiveRangeSmoke',str(work)],env=env,text=True,capture_output=True,timeout=120)
(work/'runtime.log').write_text(result.stdout+result.stderr)
print('ART exit:',result.returncode)
print(result.stdout)
if result.returncode:print(result.stderr)
assert result.returncode==0 and result.stdout.endswith('COMPLETE\n'),'Archive range runtime probe failed'
