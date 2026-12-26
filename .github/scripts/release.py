import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

apk = Path(sys.argv[1])
info = Path(sys.argv[2]).read_text()
cert = Path(sys.argv[3]).read_text()
pkg, code, name = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",info).groups()
assert pkg == 'com.umedjon.livetranslator' and name == sys.argv[4]
manifest = ET.parse(Path(sys.argv[2]).with_name("manifest.xml")).getroot()
android = "{http://schemas.android.com/apk/res/android}"
sdk = manifest.find("uses-sdk")
assert sdk is not None
for attr, expected in [("minSdkVersion", 29), ("targetSdkVersion", 37)]:
    actual = sdk.attrib[android + attr]
    assert re.fullmatch(str(expected) + r"(?:\.0)?", actual), (attr, actual)
permissions = {node.attrib[android+"name"] for node in manifest.findall("uses-permission")}
assert "android.permission.RECORD_AUDIO" in permissions
assert "android.permission.ACCESS_NETWORK_STATE" in permissions
assert "android.permission.FOREGROUND_SERVICE_MICROPHONE" not in permissions
assert all(node.get(android+"permission") != "android.permission.BIND_ACCESSIBILITY_SERVICE"
           for node in manifest.findall("application/service"))
assert any(node.get(android+"foregroundServiceType") in ("mediaProjection", "32", "0x20", "0x00000020")
           for node in manifest.findall("application/service"))
start = next(node for node in manifest.findall("application/activity")
             if node.attrib[android+"name"].endswith(".StartActivity"))
assert start.attrib[android+"exported"] == "false"
assert start.attrib[android+"excludeFromRecents"] == "true"
assert start.attrib[android+"taskAffinity"] == ""
assert android+"theme" in start.attrib
provider = next(node for node in manifest.findall("application/provider")
                if node.get(android+"authorities") == pkg+".diagnostics")
assert provider.get(android+"exported") == "false"
assert provider.get(android+"grantUriPermissions") == "true"
assert not permissions.intersection({"android.permission.READ_EXTERNAL_STORAGE","android.permission.WRITE_EXTERNAL_STORAGE","android.permission.MANAGE_EXTERNAL_STORAGE"})
fingerprint = re.search(r'certificate SHA-256 digest: ([a-f0-9]{64})',cert)[1]
assert fingerprint == Path('.github/signing.sha256').read_text().strip()
assert Path('app/build/outputs/mapping/release/mapping.txt').stat().st_size > 0
with ZipFile(apk) as z:
    dex = b''.join(z.read(n) for n in z.namelist() if re.fullmatch(r'classes\d*.dex',n))
    assert b"FirebaseMessagingService" not in dex
    assert b"com.google.firebase.MESSAGING_EVENT" not in Path(sys.argv[2]).with_name("manifest.xml").read_bytes()
    for token in [b'MainActivity;',b'StartActivity;',b'LiveService;',b'audioStreamEnd',b'UpdateDownloadService;',b'AudioPlaybackCaptureConfiguration',b'excludeUid',
                  b'gemini-3.8-flash-lite-tts',b'gemini-2.5-flash-tts',b'generateContent',b'display_name',
                  b'OutputVoiceGate',b'requestAudioFocus',b'abandonAudioFocusRequest',b'setPlaybackParams',b'setPitch',b'setSpeed',b'speechSpeed',b'autoSpeed',
                  b'registerDefaultNetworkCallback',b'unregisterNetworkCallback',b'getActivePlaybackConfigurations',b'getUnderrunCount',b'setDefaultUncaughtExceptionHandler',b'android.intent.action.CREATE_DOCUMENT',
                  b'android.intent.action.SEND',b'TTFA',b'updates/stable.json',b'Content-Range',b'Download/Live Translator',b'setAllowedCapturePolicy',b'gemini-4-live-translate',b'translationConfig',b'BidiGenerateContent']:
        assert token in dex, token
    assert not any(n.endswith(('.p12','.jks','.session','.env')) for n in z.namelist())
notes=json.loads(Path('changelog.json').read_text())
meta=dict(versionName=name,versionCode=int(code),packageName=pkg,minSdk=29,size=apk.stat().st_size,
          apkUrl=f'https://github.com/UMEDJON12/live-translator-updates/releases/download/v{name}/{apk.name}',
          sha256=hashlib.sha256(apk.read_bytes()).hexdigest(),certificateSha256=fingerprint,
          changelog=notes['ru'],changelogs=notes)
Path('update.json').write_text(json.dumps(meta,ensure_ascii=False,indent=2)+'\n')
print('Post-R8 manifest, DEX, signing certificate and package verified.')
