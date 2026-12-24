#!/usr/bin/env python3
"""Create/update a Gitee Release for an existing tag and upload the signed APK.

Idempotent: re-running skips an existing release with the same tag and an
existing attachment with the same file name and size.
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from uuid import uuid4

API = "https://gitee.com/api/v5/repos"
TAG_WAIT_ROUNDS = 30
TAG_WAIT_SECONDS = 30


def safe(text, token):
    return str(text).replace(token, "***") if token else str(text)


def http_json(url, token, method="GET", form=None):
    data = None
    headers = {"Accept": "application/json", "User-Agent": "AutoSlide-ReleaseSync/1.0"}
    if form is not None:
        data = urllib.parse.urlencode(form).encode("utf-8")
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return json.loads(raw) if raw.strip() else None
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {exc.code}: {safe(detail[:400], token)}") from None
    except Exception as exc:
        raise RuntimeError(safe(exc, token)) from None


def api_url(repo, path, token, extra=None):
    params = {"access_token": token}
    if extra:
        params.update(extra)
    return f"{API}/{repo}{path}?{urllib.parse.urlencode(params)}"


def wait_for_tag(repo, tag, token):
    for attempt in range(1, TAG_WAIT_ROUNDS + 1):
        for page in (1, 2, 3):
            tags = http_json(
                api_url(repo, "/tags", token, {"per_page": 100, "page": page}), token
            )
            if not isinstance(tags, list) or not tags:
                break
            if any(item.get("name") == tag for item in tags):
                print(f"Gitee tag {tag} is ready (checked {attempt} times)", flush=True)
                return
        if attempt < TAG_WAIT_ROUNDS:
            print(
                f"Waiting for Gitee mirror to sync tag {tag} "
                f"({attempt}/{TAG_WAIT_ROUNDS}, {TAG_WAIT_SECONDS}s)",
                flush=True,
            )
            time.sleep(TAG_WAIT_SECONDS)
    raise RuntimeError(
        f"Gitee mirror did not sync tag {tag} in time; "
        "check the mirror settings or trigger the workflow again."
    )


def find_or_create_release(repo, tag, name, body, token, target_commitish="main"):
    for page in (1, 2, 3):
        releases = http_json(
            api_url(repo, "/releases", token, {"per_page": 100, "page": page}), token
        )
        if not isinstance(releases, list) or not releases:
            break
        for rel in releases:
            if rel.get("tag_name") == tag:
                print(f"Found existing Gitee release #{rel.get('id')} for {tag}", flush=True)
                return rel
    created = http_json(
        api_url(repo, "/releases", token),
        token,
        method="POST",
        form={
            "access_token": token,
            "tag_name": tag,
            "name": name or tag,
            "body": body or name or tag,
            "description": body or name or tag,
            "target_commitish": target_commitish,
            "prerelease": "false",
        },
    )
    if not isinstance(created, dict) or not created.get("id"):
        raise RuntimeError(f"Failed to create Gitee release: {created}")
    print(f"Created Gitee release #{created['id']} for {tag}", flush=True)
    return created


def upload_apk(repo, release_id, apk_path, token):
    file_name = os.path.basename(apk_path)
    file_size = os.path.getsize(apk_path)
    attach_url = api_url(
        repo, f"/releases/{release_id}/attach_files", token, {"per_page": 100}
    )
    attachments = http_json(attach_url, token)
    if isinstance(attachments, list):
        for item in attachments:
            if item.get("name") == file_name:
                existing_size = int(item.get("size") or 0)
                if existing_size == 0 or existing_size == file_size:
                    print(
                        f"Attachment {file_name} already present "
                        f"({existing_size or file_size} bytes), skipping upload",
                        flush=True,
                    )
                    return
                print(
                    f"Attachment {file_name} size differs "
                    f"({existing_size} vs {file_size}), re-uploading",
                    flush=True,
                )

    boundary = "----AutoSlideBoundary" + uuid4().hex
    parts = bytearray()
    for key, value in (("access_token", token),):
        parts += (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{key}"\r\n\r\n'
            f"{value}\r\n"
        ).encode("utf-8")
    parts += (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{file_name}"\r\n'
        "Content-Type: application/vnd.android.package-archive\r\n\r\n"
    ).encode("utf-8")
    with open(apk_path, "rb") as fh:
        parts += fh.read()
    parts += f"\r\n--{boundary}--\r\n".encode("utf-8")

    req = urllib.request.Request(
        api_url(repo, f"/releases/{release_id}/attach_files", token),
        data=bytes(parts),
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=600) as resp:
            result = json.loads(resp.read().decode("utf-8", errors="replace"))
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(
            f"Upload failed HTTP {exc.code}: {safe(detail[:400], token)}"
        ) from None
    except Exception as exc:
        raise RuntimeError(safe(exc, token)) from None
    if not result:
        raise RuntimeError("Upload returned empty response")
    print(f"Uploaded {file_name} ({file_size} bytes) -> Gitee release #{release_id}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True, help="Gitee owner/repo")
    parser.add_argument("--tag", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--name", default="")
    parser.add_argument("--body", default="")
    parser.add_argument("--token", required=True)
    parser.add_argument("--target-commitish", default="main")
    args = parser.parse_args()

    if not os.path.isfile(args.apk):
        raise SystemExit(f"APK not found: {args.apk}")
    wait_for_tag(args.repo, args.tag, args.token)
    rel = find_or_create_release(
        args.repo, args.tag, args.name, args.body, args.token, args.target_commitish
    )
    upload_apk(args.repo, rel["id"], args.apk, args.token)
    print(f"Done: https://gitee.com/{args.repo}/releases/tag/{args.tag}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except Exception as err:
        print(f"::error::{safe(err, os.environ.get('GITEE_TOKEN', ''))}", flush=True)
        sys.exit(1)
