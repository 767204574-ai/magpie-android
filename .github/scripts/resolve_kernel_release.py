#!/usr/bin/env python3
"""Resolve the kernel source ref/version and whether an automatic build is needed.

Scheduled runs compare the official manifest version with existing kernel-prebuild-v*
GitHub releases.  Manual runs may pass explicit values or leave "auto".
Prints GitHub Actions output key=value lines to stdout.
"""
import json
import os
import re
import sys
import urllib.request

TIMEOUT = 25


def fetch_json(url, token=None):
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "magpie-android-kernel-ci"}
    if token:
        headers["Authorization"] = "Bearer " + token
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=TIMEOUT) as r:
        return json.load(r)


def latest_manifest():
    return fetch_json("https://usemagpie.ai/api/latest")


def put(v):
    print(str(v).replace("\n", " ").replace("\r", " "))


def main():
    event = os.environ.get("GITHUB_EVENT_NAME", "")
    manual_ref = (os.environ.get("INPUT_UPSTREAM_REF") or "").strip()
    manual_ver = (os.environ.get("INPUT_VERSION") or "").strip()
    manual = event == "workflow_dispatch" and (manual_ref not in ("", "auto") or manual_ver not in ("", "auto"))
    try:
        if manual:
            ref = manual_ref if manual_ref not in ("", "auto") else None
            ver = manual_ver if manual_ver not in ("", "auto") else None
            if ver is None and ref and re.match(r"^v?\d+(\.\d+)+$", ref):
                ver = ref.lstrip("v")
            if ref is None:
                raise RuntimeError("workflow_dispatch needs upstream_ref when version is explicit")
            print("should_build=true")
            print("upstream_ref=" + ref)
            print("version=" + (ver or ref.lstrip("v")))
            print("reason=manual")
            return
        manifest = latest_manifest()
        version = str(manifest.get("version", "")).strip()
        if not re.match(r"^\d+(\.\d+)+$", version):
            raise RuntimeError("bad manifest version")
        ref = "v" + version
        # Check whether a complete prebuild already exists.  Drafts do not count.
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
        if not repo:
            raise RuntimeError("GITHUB_REPOSITORY missing")
        rels = fetch_json("https://api.github.com/repos/%s/releases?per_page=100" % repo, token)
        for r in rels:
            if r.get("draft") or r.get("tag_name") != "kernel-prebuild-v" + version:
                continue
            if any(a.get("name") == "magpie-bun.bin" for a in r.get("assets", [])):
                print("should_build=false")
                print("version=" + version)
                print("reason=already-prebuild")
                return
        print("should_build=true")
        print("upstream_ref=" + ref)
        print("version=" + version)
        print("reason=new-version")
    except Exception as e:
        # A flaky check must not start a build. A scheduled run fails softly and retries in 4h.
        print("should_build=false", file=sys.stdout)
        print("reason=check-failed:" + str(e).splitlines()[0][:120], file=sys.stdout)
        if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch":
            raise


if __name__ == "__main__":
    main()
