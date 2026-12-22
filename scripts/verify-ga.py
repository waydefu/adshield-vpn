#!/usr/bin/env python3
"""Check the owner-recorded acceptance of the source and payload about to be published."""
import hashlib
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

MARKER = "adshield-ga-acceptance-v1"
DEVICE_GATES = (
    "f8Install", "inPlaceUpgrade", "pss", "idleCpu", "battery24h", "stability72h",
    "androidMatrix", "appMatrix", "networkAndLifecycle", "dohVsDot",
)
ANDROID = "{http://schemas.android.com/apk/res/android}"
# Signed APK ideal and hard limit, in exact bytes. W5.7 (#25) set 153,600; the owner raised it on 2026-12-22 for the 3D core (#26).
APK_IDEAL_BYTES = 120_000
APK_HARD_LIMIT_BYTES = 160_000
# W5.8 (#26, 3D core) is deferred out of v2.0.0 by owner decision recorded on #10 (2026-12-12).
# It stays open and is not a GA prerequisite. v2.0.0 ships the static home core.
ENGINEERING_ISSUES = (18, 23, 25)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*command):
    return subprocess.check_output(command, text=True).strip()


def api(repo, path, *flags):
    return json.loads(run("gh", "api", f"repos/{repo}/{path}", *flags))


def hex_value(value, size):
    return isinstance(value, str) and re.fullmatch(f"[0-9a-f]{{{size}}}", value) is not None


def payload_digest(apk):
    # ZIP timestamps and the v2/v3 signature block can vary. Hash every runtime entry by name and contents.
    with ZipFile(apk) as archive:
        names = sorted(archive.namelist())
        require(len(set(names)) == len(names), "duplicate APK entries")
        entries = [(name, hashlib.sha256(archive.read(name)).hexdigest()) for name in names]
    return hashlib.sha256(json.dumps(entries, separators=(",", ":")).encode()).hexdigest()


def check_apk_size(size):
    """Fails above the 160,000-byte hard limit; returns a note when over the 120,000-byte ideal."""
    require(type(size) is int and 0 < size <= APK_HARD_LIMIT_BYTES,
            f"signed APK {size} bytes exceeds the {APK_HARD_LIMIT_BYTES:,}-byte hard limit")
    if size > APK_IDEAL_BYTES:
        return f"signed APK {size} bytes is {size - APK_IDEAL_BYTES} bytes over the {APK_IDEAL_BYTES:,}-byte ideal"
    return f"signed APK {size} bytes within the {APK_IDEAL_BYTES:,}-byte ideal"


def manifest(commit):
    return ET.fromstring(run("git", "show", f"{commit}:AndroidManifest.xml"))


def verify(repo, owner, tag, apk, apk_info):
    require(re.fullmatch(r"v\d+\.\d+\.\d+", tag), "invalid GA tag")
    for number in (*ENGINEERING_ISSUES, 10):
        issue = api(repo, f"issues/{number}")
        require(issue["state"] == "closed" and issue["state_reason"] == "completed",
                f"#{number} does not have completed status")

    pages = api(repo, "issues/10/comments?per_page=100", "--paginate", "--slurp")
    decisions = [item for page in pages for item in page
                 if item["user"]["login"].casefold() == owner.casefold()
                 and item["body"].split("\n", 1)[0].strip() == MARKER]
    require(decisions, "owner acceptance record missing on #10")
    decision = json.loads(max(decisions, key=lambda item: item["id"])["body"].split("\n", 1)[1])
    require(decision["status"] == "PASS", "latest owner decision is not PASS")
    candidate, release = decision["candidate"], decision["release"]
    require(all(candidate["checks"].get(gate) == "PASS" for gate in DEVICE_GATES), "device gate unverified")
    rc, ga = candidate["commit"], release["commit"]
    require(hex_value(rc, 40) and hex_value(ga, 40) and rc != ga, "invalid source commits")
    require(ga == run("git", "rev-parse", "HEAD") and release["tag"] == tag, "release commit/tag mismatch")
    require(hex_value(candidate["apkSha256"], 64) and hex_value(candidate["certSha256"], 64),
            "candidate APK digest or certificate missing")
    check_apk_size(candidate["apkBytes"])
    check_apk_size(Path(apk).stat().st_size)
    require(type(candidate["report"]) is int and candidate["report"] > 0, "invalid candidate report ID")
    report = api(repo, f"issues/comments/{candidate['report']}")
    require(report["issue_url"].endswith(f"/repos/{repo}/issues/10")
            and rc in report["body"] and candidate["apkSha256"] in report["body"]
            and candidate["certSha256"] in report["body"], "candidate test report does not identify the measured APK")
    for number in ENGINEERING_ISSUES:
        reviewed = decision["engineering"][str(number)]
        require(hex_value(reviewed, 40), f"#{number} reviewed commit missing")
        run("git", "merge-base", "--is-ancestor", reviewed, rc)
    run("git", "merge-base", "--is-ancestor", rc, ga)
    run("git", "diff", "--exit-code", rc, ga, "--", ".", ":(exclude)docs/**",
        ":(exclude)README.md", ":(exclude)AndroidManifest.xml")
    old, new = manifest(rc), manifest(ga)
    rc_version = old.attrib.pop(ANDROID + "versionName")
    require(re.fullmatch(re.escape(tag[1:]) + r"-(rc|alpha|beta)[.-]?\d*", rc_version),
            "tested source is not a prerelease of this GA version")
    old_code = int(old.attrib.pop(ANDROID + "versionCode"))
    version = new.attrib.pop(ANDROID + "versionName")
    code = int(new.attrib.pop(ANDROID + "versionCode"))
    require(version == tag[1:] and code > old_code and ET.tostring(old) == ET.tostring(new),
            "GA manifest differs outside the approved version bump")

    require(type(release["ciRun"]) is int and release["ciRun"] > 0, "invalid CI run ID")
    ci = api(repo, f"actions/runs/{release['ciRun']}")
    require(ci["path"] == ".github/workflows/ci.yml" and ci["event"] == "push" and ci["head_branch"] == "main"
            and ci["head_sha"] == ga and ci["status"] == "completed" and ci["conclusion"] == "success",
            "required CI did not pass on the GA commit")
    info = dict(line.split("=", 1) for line in Path(apk_info).read_text().splitlines())
    require(info["package"] == new.attrib["package"] and info["versionName"] == version
            and info["versionCode"] == str(code) and info["certSha256"] == candidate["certSha256"]
            and info["signedMode"] == "release", "signed GA APK identity mismatch")
    require(payload_digest(apk) == release["payloadSha256"], "GA payload differs from the reviewed artifact")
    print(f"GA acceptance verified for {ga}, APK SHA-256 {hashlib.sha256(Path(apk).read_bytes()).hexdigest()}")


if __name__ == "__main__":
    try:
        if len(sys.argv) == 3 and sys.argv[1] == "--payload-sha256":
            print(payload_digest(sys.argv[2]))
        elif len(sys.argv) == 3 and sys.argv[1] == "--apk-size":
            print(check_apk_size(Path(sys.argv[2]).stat().st_size))
        else:
            verify(*sys.argv[1:])
    except Exception as error:
        sys.exit(f"GA release blocked: {error}")
