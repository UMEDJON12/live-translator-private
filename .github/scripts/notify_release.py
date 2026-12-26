"""Validate an already published Live Translator release with FCM. Sending is opt-in."""
import argparse
import json
import re
import subprocess
import urllib.request
import urllib.error

def main():
    p = argparse.ArgumentParser()
    p.add_argument("--project", required=True)
    p.add_argument("--send-published-version")
    args = p.parse_args()
    if not re.fullmatch("[a-z][a-z0-9-]{4,29}", args.project):
        p.error("Invalid project ID")
    repo = "UMEDJON12/live-translator-updates"
    def github(endpoint):
        return json.loads(subprocess.check_output(["gh","api",f"repos/{repo}/releases/{endpoint}",
                                                   "-H","Accept: application/octet-stream" if endpoint.startswith("assets/") else "Accept: application/vnd.github+json"]))
    release = github("latest")
    if release["draft"] or release["prerelease"] or not release["published_at"]:
        p.error("Only published releases are eligible")
    apk, = [a for a in release["assets"] if a["name"].endswith(".apk")]
    manifest, = [a for a in release["assets"] if a["name"] == "update.json"]
    data = github("assets/"+str(manifest["id"]))
    version = data["versionName"]
    if (release["tag_name"] != "v"+version or data["packageName"] != "com.umedjon.livetranslator"
        or apk["browser_download_url"] != data["apkUrl"] or apk["digest"] != "sha256:"+data["sha256"]):
        p.error("Release mismatch")
    if args.send_published_version is not None and args.send_published_version != version:
        p.error("Published version mismatch")
    payload = {"validate_only":args.send_published_version is None,
               "message":{"topic":"live-translator-releases","data":{"versionCode":str(data["versionCode"]),"packageName":data["packageName"]}}}
    token = subprocess.check_output(["gcloud","auth","print-access-token"],text=True).strip()
    request = urllib.request.Request(f"https://fcm.googleapis.com/v1/projects/{args.project}/messages:send",
        data=json.dumps(payload).encode(), headers={"Authorization":"Bearer "+token,"Content-Type":"application/json"})
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *args):
            return None
    try:
        with urllib.request.build_opener(NoRedirect).open(request,timeout=20) as response:
            print("Validated" if payload["validate_only"] else "Sent", version, response.status)
    except urllib.error.HTTPError as error:
        raise SystemExit(f"FCM request failed ({error.code})") from None

if __name__ == "__main__":
    main()
