"""Extract Android client resources only. Never package a server credential."""
import base64
import json
import os
from pathlib import Path
import xml.etree.ElementTree as ET

raw = os.environ.get("ANDROID_CONFIG", "")
if raw:
    data = json.loads(base64.b64decode(raw, validate=True))
    client, = [entry for entry in data["client"] if entry["client_info"]["android_client_info"]["package_name"]
               == "com.umedjon.livetranslator"]
    project = data["project_info"]
    values = dict(google_app_id=client["client_info"]["mobilesdk_app_id"],
                  google_api_key=client["api_key"][0]["current_key"],
                  gcm_defaultSenderId=project["project_number"], project_id=project["project_id"])
    root = ET.Element("resources")
    for key, value in values.items():
        if not value:
            raise ValueError("Incomplete Firebase registration")
        ET.SubElement(root, "string", name=key, translatable="false").text = value
    dest = Path("app/src/push/res/values/firebase.xml")
    dest.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(root).write(dest,encoding="utf-8")
    print("Firebase Android client configured")
else:
    print("GitHub update notifications enabled without Firebase")
