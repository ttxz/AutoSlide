"""Transfer the exact GitHub release asset through the dedicated Git mirror."""
import hashlib
import io
import ssl
import zipfile
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import tempfile

REF = "refs/heads/apk-mirror"
GITEE = "https://gitee.com/ttxz/auto-slide.git"
CERT = "c91596c614510c3723da3046583b7d9ab18e2ff8abe2a659ac2aee3207da7afc"
FIRST = "v1.0.28"
FIRST_SHA = "3e4e5c204e42e99048a88b2cd9e074a571001e3c6803a43a502f6b0964630a3a"


def git(*args, data=None):
    return subprocess.check_output(["git", *args], input=data)


def version(tag):
    if not re.fullmatch(r"v[0-9]+[.][0-9]+[.][0-9]+", tag):
        raise ValueError("Expected a stable release tag")
    return tuple(map(int, tag[1:].split(".")))


def validate(info, apk=None):
    tag, name = info["tag"], info["file"]
    if version(tag) < version(FIRST) or not re.fullmatch(rf"AutoSlide-{re.escape(tag)}-b[0-9]+-release\.apk", name):
        raise ValueError("Unexpected release version or file")
    if not re.fullmatch("[a-f0-9]{40}", info["commit"]) or not re.fullmatch("[a-f0-9]{64}", info["sha256"]):
        raise ValueError("Invalid release metadata")
    if tag == FIRST and info["sha256"] != FIRST_SHA:
        raise ValueError("Original APK changed")
    if apk is not None and (len(apk) != info["size"] or hashlib.sha256(apk).hexdigest() != info["sha256"]):
        raise ValueError("APK size or SHA-256 mismatch")


def tag_commit(remote, tag):
    ref = "refs/tags/" + tag
    lines = git("ls-remote", "--tags", remote, ref, ref + "^{}").decode().splitlines()
    refs = {name: sha for sha, name in (line.split() for line in lines)}
    return refs.get(ref + "^{}", refs.get(ref))


def write_mirror(info, apk):
    # An independent root commit keeps APK history out of main and the mirror tip.
    validate(info, apk)
    if tag_commit("origin", info["tag"]) != info["commit"]:
        raise RuntimeError("GitHub tag moved")
    remote = git("ls-remote", "--heads", "origin", REF).decode().split()
    old = remote[0] if remote else ""
    if old:
        git("fetch", "--no-tags", "--depth=1", "origin", REF)
        previous = json.loads(git("show", old + ":release.json"))
        validate(previous)
        if previous == info or version(previous["tag"]) > version(info["tag"]):
            print("Mirror is already current or newer")
            return
        if previous["tag"] == info["tag"]:
            raise RuntimeError("Conflicting mirror for the same tag")
    files = {info["file"]: apk, "release.json": (json.dumps(info, sort_keys=True) + "\n").encode()}
    entries = []
    for name, content in sorted(files.items()):
        blob = git("hash-object", "-w", "--stdin", data=content).decode().strip()
        entries.append(f"100644 blob {blob}\t{name}\n")
    tree = git("mktree", data="".join(entries).encode()).decode().strip()
    head = git("-c", "user.name=github-actions[bot]", "-c",
               "user.email=41898282+github-actions[bot]@users.noreply.github.com",
               "commit-tree", tree, "-m", "Mirror signed AutoSlide " + info["tag"]).decode().strip()
    git("push", f"--force-with-lease={REF}:{old}", "origin", head + ":" + REF)
    print("Published mirror", head, info)


def stage():
    # Always read back the published asset, including on an Actions re-run.
    tag = os.environ["TAG"]
    version(tag)
    release = json.loads(subprocess.check_output(["gh", "api", "repos/ttxz/AutoSlide/releases/tags/" + tag]))
    if release["tag_name"] != tag or release["draft"] or release["prerelease"]:
        raise RuntimeError("Only published stable releases can be mirrored")
    asset, = [a for a in release["assets"] if a["name"].endswith(".apk")]
    apk = subprocess.check_output(["gh", "api", "-H", "Accept: application/octet-stream",
                                    f"repos/ttxz/AutoSlide/releases/assets/{int(asset['id'])}"])
    info = dict(tag=tag, file=asset["name"], size=asset["size"],
                commit=git("rev-parse", "HEAD").decode().strip(),
                sha256=asset["digest"].removeprefix("sha256:"))
    validate(info, apk)
    # The published asset may predate a rerun; verify that file, too.
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / info["file"]
        path.write_bytes(apk)
        tools = Path(os.environ["BUILD_TOOLS"])
        certs = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", path]).decode()
        if f"Signer #1 certificate SHA-256 digest: {CERT}" not in certs.splitlines():
            raise RuntimeError("Signing certificate mismatch")
        package = subprocess.check_output([tools / "aapt", "dump", "badging", path]).decode().splitlines()[0]
        code = info["file"].split("-b")[1].split("-")[0]
        if not package.startswith(f"package: name='com.ttxz.autoslide' versionCode='{code}' versionName='{tag[1:]}'"):
            raise RuntimeError("Package or version mismatch")
    write_mirror(info, apk)

def api(path):
    return json.loads(subprocess.check_output([
        "curl", "-fsS", "--connect-timeout", "10", "--max-time", "30", "--retry", "2",
        "https://gitee.com/api/v5/repos/ttxz/auto-slide/releases/" + path,
    ]))


def output(ready, info):
    values = dict(AS_READY=ready, AS_TAG=info["tag"], AS_FILE=info["file"], AS_DIGEST=info["sha256"])
    params = "".join(f"{k}={v}\n" for k, v in values.items())
    print(params)
    Path("dist/status.txt").write_text(params)
    with open("GITEE_PARAMS", "a") as stream:
        stream.write(params)


def prepare():
    Path("dist").mkdir(exist_ok=True)
    git("fetch", "--depth=1", "--no-tags", GITEE, REF)
    head = git("rev-parse", "FETCH_HEAD").decode().strip()
    info = json.loads(git("show", head + ":release.json"))
    validate(info)
    tag, name = info["tag"], info["file"]
    print("Mirror", head, tag)
    # A tag push can arrive minutes before GitHub finishes signing.
    tags = git("tag", "--points-at", "HEAD").decode().splitlines()
    newer = [t for t in tags if re.fullmatch(r"v[0-9]+[.][0-9]+[.][0-9]+", t) and version(t) > version(tag)]
    if newer:
        print("Waiting for signed release", newer)
        for _ in range(10):
            time.sleep(30)
            if git("ls-remote", "--heads", GITEE, REF).decode().split()[0] != head:
                git("fetch", "--depth=1", "--no-tags", GITEE, REF)
                head = git("rev-parse", "FETCH_HEAD").decode().strip()
                info = json.loads(git("show", head + ":release.json"))
                validate(info)
                tag, name = info["tag"], info["file"]
                break
        else:
            return output("no", info)
    commit = tag_commit(GITEE, tag)
    if not commit:
        print("Waiting for Gitee tag")
        return output("no", info)
    if info["commit"] != commit:
        raise RuntimeError("Tag commit mismatch")
    latest = api("latest")
    if latest and version(latest["tag_name"]) > version(tag):
        raise RuntimeError("Refusing a downgrade")
    release = api("tags/" + tag)
    if release is not None:
        if release["tag_name"] != tag or release["prerelease"]:
            raise RuntimeError("Existing release conflicts")
        files = api(f"{int(release['id'])}/attach_files?per_page=100")
        apks = [a for a in files if a["name"].endswith(".apk")]
        if (len(apks) != 1 or apks[0]["name"] != name
                or int(apks[0]["size"]) != info["size"] or info["sha256"] not in release["body"]):
            raise RuntimeError("Missing or conflicting attachment; refusing to overwrite")
        print("Already published", tag)
        return output("no", info)
    apk = git("show", head + ":" + name)
    validate(info, apk)
    # The signed file is verified by apksigner on GitHub. Additionally pin
    # the v1 signer certificate on Gitee without installing an Android SDK.
    with zipfile.ZipFile(io.BytesIO(apk)) as archive:
        archive.getinfo("AndroidManifest.xml")
        archive.getinfo("classes.dex")
        block, = [p for p in archive.namelist() if re.fullmatch(r"META-INF/[^/]+[.]RSA", p)]
        pem = subprocess.check_output(["openssl", "pkcs7", "-inform", "DER", "-print_certs"],
                                      input=archive.read(block)).decode()
        cert, = re.findall(r"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", pem, re.S)
        if hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert)).hexdigest() != CERT:
            raise RuntimeError("APK certificate mismatch")
        print("Matched signing certificate", CERT)
    path = Path("dist") / name
    path.write_bytes(apk)
    output("yes", info)


if __name__ == "__main__":
    {"stage": stage, "prepare": prepare}[sys.argv[1]]()
