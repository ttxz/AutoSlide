"""Prepare a verified public GitHub APK for Gitee Go. Never write to either API."""
import hashlib
import json
import os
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
        "-H", "Accept: application/octet-stream" if binary else "Accept: */*",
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


def github_release():
    # Hosted runners can share an exhausted anonymous GitHub API quota.
    try:
        release = api(GH + "releases/latest")
        tag = release["tag_name"]
        if not version(tag) or release["draft"] or release["prerelease"]:
            raise RuntimeError("Expected a stable GitHub release")
        return tag, api(GH + "commits/" + tag)["sha"], release["assets"]
    except (subprocess.CalledProcessError, json.JSONDecodeError):
        print("Using the public GitHub release page")

    base = "https://github.com/ttxz/AutoSlide/releases/"
    page = fetch(base + "latest").decode()
    tag, = re.findall(r'src="https://github.com/ttxz/AutoSlide/releases/expanded_assets/(v[0-9.]+)"', page)
    if not version(tag):
        raise RuntimeError("Invalid release tag")
    commit = re.search(r'data-hovercard-type="commit"[^>]* href="/ttxz/AutoSlide/commit/([a-f0-9]{40})"', page)
    if not commit:
        raise RuntimeError("GitHub release commit missing")
    html = fetch(base + "expanded_assets/" + tag).decode()
    assets = []
    for row in re.findall(r"<li\b[^>]*>(.*?)</li>", html, re.S):
        link = re.search(r'href="/ttxz/AutoSlide/releases/download/' + re.escape(tag) + r'/([^"/]+\.apk)"', row)
        if link:
            digest, = re.findall(r'value="(sha256:[a-f0-9]{64})"', row)
            assets.append({"name": link[1], "digest": digest})
    return tag, commit[1], assets


def existing(tag, name, digest):
    latest = api(GT + "releases/latest")
    if latest and version(latest["tag_name"]) > version(tag):
        raise RuntimeError("Refusing to roll back Gitee latest")
    release = api(GT + "releases/tags/" + tag)
    if release is None:
        return False
    if release["tag_name"] != tag or release["prerelease"]:
        raise RuntimeError("Gitee release conflict")
    files = api(GT + f"releases/{int(release['id'])}/attach_files?per_page=100")
    apks = [a for a in files if a["name"].endswith(".apk")]
    if len(apks) != 1 or apks[0]["name"] != name:
        raise RuntimeError("Existing release has missing or conflicting APK; will not overwrite")
    print("Already published", name)
    return True


def download(tag, asset):
    # The public CDN can be very slow from individual Gitee Go workers.
    # Resolve one short-lived URL, then retry only missing byte ranges.
    import concurrent.futures
    import http.client
    import time
    import urllib.request
    from urllib.parse import urlparse

    url = BASE + tag + "/" + asset["name"]
    print("Downloading", url)
    target = subprocess.check_output([
        "curl", "-fsS", "--proto", "=https", "--max-time", "30", "--retry", "2",
        "-o", os.devnull, "-w", "%{redirect_url}", url,
    ]).decode()
    parsed = urlparse(target)
    if parsed.scheme != "https" or parsed.hostname != "release-assets.githubusercontent.com":
        raise RuntimeError("Unexpected release download host")

    def part(start, end):
        for attempt in range(3):
            try:
                req = urllib.request.Request(target, headers={"Range": f"bytes={start}-{end}"})
                with urllib.request.urlopen(req, timeout=30) as response:
                    size = int(response.headers["Content-Range"].split("/")[-1])
                    last = min(end, size - 1)
                    expected = f"bytes {start}-{last}/{size}"
                    if response.status != 206 or response.headers["Content-Range"] != expected:
                        raise ValueError()
                    data = response.read()
                    if len(data) != last - start + 1:
                        raise ValueError()
                    return data, size
            except (OSError, ValueError, KeyError, TypeError, http.client.HTTPException):
                print("Retry range", start, end)
                time.sleep(2 + attempt)
        raise RuntimeError(f"Download failed at {start}") from None

    first, total = part(0, 65535)
    if total != asset.get("size", total) or not 0 < total <= 128 * 1024 * 1024:
        raise RuntimeError("Invalid APK size")
    chunk = 256 * 1024
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        jobs = [pool.submit(part, pos, min(pos + chunk, total) - 1)
                for pos in range(len(first), total, chunk)]
        parts = [first]
        for i, job in enumerate(jobs):
            parts.append(job.result()[0])
            if i % 8 == 0 or i + 1 == len(jobs):
                print("Downloaded", i + 1, "of", len(jobs))
    return b"".join(parts)


def main():
    DIST.mkdir(exist_ok=True)
    tag, sha, published = github_release()
    if tag != FIRST:
        raise RuntimeError("Preview only supports " + FIRST)
    commit = mirror_commit(tag)
    if not commit:
        print("Waiting for the mirror")
        return output("no")
    if commit != sha:
        raise RuntimeError("Tag commit mismatch")
    print("Matched", tag, commit)
    assets = [a for a in published if a["name"].endswith(".apk")]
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
    if existing(tag, name, digest):
        return output("no")
    data = download(tag, asset)
    if hashlib.sha256(data).hexdigest() != digest:
        raise RuntimeError("GitHub APK SHA-256 mismatch")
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
