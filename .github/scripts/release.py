import hashlib
import json
import re
import sys
from pathlib import Path
from zipfile import ZipFile

apk = Path(sys.argv[1])
info = Path(sys.argv[2]).read_text()
cert = Path(sys.argv[3]).read_text()
pkg, code, name = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",info).groups()
assert pkg == 'com.umedjon.livetranslator' and name == sys.argv[4]
assert "sdkVersion:'29'" in info and "targetSdkVersion:'37'" in info
fingerprint = re.search(r'certificate SHA-256 digest: ([a-f0-9]{64})',cert)[1]
assert fingerprint == Path('.github/signing.sha256').read_text().strip()
assert Path('app/build/outputs/mapping/release/mapping.txt').stat().st_size > 0
with ZipFile(apk) as z:
    dex = b''.join(z.read(n) for n in z.namelist() if re.fullmatch(r'classes\d*.dex',n))
    for token in [b'MainActivity;',b'LiveService;',b'UpdateDownloadService;',b'AudioPlaybackCaptureConfiguration',b'excludeUid',
                  b'setAllowedCapturePolicy',b'gemini-4-live-translate',b'translationConfig',b'BidiGenerateContent']:
        assert token in dex, token
    assert not any(n.endswith(('.p12','.jks','.session','.env')) for n in z.namelist())
notes=json.loads(Path('changelog.json').read_text())
meta=dict(versionName=name,versionCode=int(code),packageName=pkg,minSdk=29,
          apkUrl=f'https://github.com/UMEDJON12/live-translator-updates/releases/download/v{name}/{apk.name}',
          sha256=hashlib.sha256(apk.read_bytes()).hexdigest(),certificateSha256=fingerprint,
          changelog=notes['ru'],changelogs=notes)
Path('update.json').write_text(json.dumps(meta,ensure_ascii=False,indent=2)+'\n')
print('Post-R8 manifest, DEX, signing certificate and package verified.')
