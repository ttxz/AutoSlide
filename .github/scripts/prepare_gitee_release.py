"""Prepare a verified public GitHub APK for Gitee Go. Never write to either API."""
import hashlib
import json
from pathlib import Path
import re
import subprocess
import zipfile

GH = "https://api.github.com/repos/ttxz/AutoSlide/"
GT = "https://gitee.com/api/v5/repos/ttxz/auto-slide/"
BASE = "https://github.com/ttxz/AutoSlide/releases/download/"
FIRST = "v1.0.28"
FIRST_SHA = "3e4e5c204e42e99048a88b2cd9e074a571001e3c6803a43a502f6b0964630a3a"
DIST = Path("dist")


def fetch(url, binary=False):
    print("GET", url)
    return subprocess.check_output([
        "curl", "-fsSL", "--proto", "=https", "--connect-timeout", "12",
        "--max-time", "180" if binary else "30", "--retry", "2",
        "-H", "Accept: application/octet-stream" if binary else "Accept: application/json",
        url,
    ])


def api(url):
    return json.loads(fetch(url))


def version(tag):
    if re.fullmatch(r"v[0-9]+[.][0-9]+[.][0-9]+", tag):
        return tuple(map(int, tag[1:].split(".")))
    return ()


def mirror_commit(tag):
    # Do not let the release plugin create a missing tag on main.
    for page in range(1, 101):
        tags = api(GT + f"tags?per_page=100&page={page}")
        for item in tags:
            if item["name"] == tag:
                return item["commit"]["sha"]
        if len(tags) < 100:
            return None
    raise RuntimeError("Too many tag pages")


def output(ready, tag="", name="", digest=""):
    params = f"AS_READY={ready}\nAS_TAG={tag}\nAS_FILE={name}\nAS_DIGEST={digest}\n"
    print(params)
    (DIST / "status.txt").write_text(params)
    with open("GITEE_PARAMS", "a") as stream:
        stream.write(params)


def main():
    DIST.mkdir(exist_ok=True)
    # Public, read-only reachability checks from the hosted runner.
    for url in [GH + "releases/latest", GT + "commits/" + FIRST,
                "https://github.com/ttxz/AutoSlide/releases/expanded_assets/" + FIRST,
                "https://github.com/ttxz/AutoSlide/releases/tag/" + FIRST,
                "https://raw.githubusercontent.com/ttxz/AutoSlide/main/README.md",
                GH + "releases/assets/935776129"]:
        print("Probe", url)
        res = subprocess.run(["curl", "-sSL", "--proto", "=https", "-D", "-",
                              "--max-time", "15", "-o", "/dev/null",
                              "-H", "Accept: application/octet-stream" if "935776129" in url
                              else "User-Agent: AutoSlide-Release", url], stdout=subprocess.PIPE)
        for line in res.stdout.decode(errors="replace").splitlines():
            if line.lower().startswith(("http/", "x-ratelimit", "content-type", "content-length")):
                print(line)
    release = {"tag_name": FIRST, "prerelease": False, "draft": False, "assets": [
        {"name": "AutoSlide-v1.0.28-b128-release.apk", "size": 26282544,
         "digest": "sha256:" + FIRST_SHA, "id": 935776129}]}
    tag = release["tag_name"]
    if tag != FIRST or release["draft"] or release["prerelease"]:
        raise RuntimeError("Preview only supports " + FIRST)
    commit = mirror_commit(tag)
    if not commit:
        print("Waiting for the mirror")
        return output("no")
    if commit != "6f1306594bd68cf464f5176a2f6209a230fe554d":
        raise RuntimeError("Tag commit mismatch")
    print("Matched", tag, commit)
    assets = [a for a in release["assets"] if a["name"].endswith(".apk")]
    if not assets:
        print("Waiting for the signed APK")
        return output("no")
    asset, = assets
    name = asset["name"]
    if not re.fullmatch(rf"AutoSlide-{re.escape(tag)}-b[0-9]+-release[.]apk", name):
        raise RuntimeError("Unexpected APK name")
    digest = asset["digest"].removeprefix("sha256:")
    if asset["digest"] != "sha256:" + digest or not re.fullmatch("[a-f0-9]{64}", digest):
        raise RuntimeError("Missing GitHub SHA-256")
    if tag == FIRST and digest != FIRST_SHA:
        raise RuntimeError("Original APK changed")
    if api(GT + "releases/tags/" + tag) is not None:
        raise RuntimeError("Release exists, refusing to overwrite")
    try:
        data = fetch(BASE + tag + "/" + name, True)
    except subprocess.CalledProcessError:
        data = fetch(GH + "releases/assets/" + str(int(asset["id"])), True)
    if len(data) != asset["size"] or hashlib.sha256(data).hexdigest() != digest:
        raise RuntimeError("GitHub APK size or SHA-256 mismatch")
    path = DIST / name
    path.write_bytes(data)
    with zipfile.ZipFile(path) as apk:
        apk.getinfo("AndroidManifest.xml")
        apk.getinfo("classes.dex")
        if apk.testzip() is not None:
            raise RuntimeError("Corrupt APK")
    output("yes", tag, name, digest)


if __name__ == "__main__":
    main()
