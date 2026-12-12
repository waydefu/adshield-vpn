import copy
import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

spec = importlib.util.spec_from_file_location("gate", Path(__file__).resolve().parents[1] / "scripts/verify-ga.py")
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)


class ReleaseGateTest(unittest.TestCase):
    def git(self, *args):
        return subprocess.check_output(["git", *args], text=True, stderr=subprocess.DEVNULL).strip()

    def setUp(self):
        original = Path.cwd()
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        os.chdir(temp.name)
        self.addCleanup(os.chdir, original)
        self.git("init", "-q")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.test")
        self.manifest = Path("AndroidManifest.xml")
        self.manifest.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                                 'package="com.waydefu.adshield" android:versionName="2.0.0-rc3" '
                                 'android:versionCode="6"><application /></manifest>')
        self.git("add", ".")
        self.git("commit", "-qm", "W5.5 fixture")
        w55 = self.git("rev-parse", "HEAD")
        self.git("commit", "--allow-empty", "-qm", "W5.7 fixture")
        w57 = self.git("rev-parse", "HEAD")
        self.git("commit", "--allow-empty", "-qm", "W5.6 candidate fixture")
        rc = self.git("rev-parse", "HEAD")
        self.manifest.write_text(self.manifest.read_text().replace('2.0.0-rc3', '2.0.0').replace('Code="6"', 'Code="7"'))
        self.git("add", ".")
        self.git("commit", "-qm", "GA fixture")
        ga = self.git("rev-parse", "HEAD")
        self.apk = Path("candidate.apk")
        with ZipFile(self.apk, "w") as archive:
            archive.writestr("classes.dex", b"fixture")
        self.metadata = Path("APK-INFO.txt")
        self.metadata.write_text("package=com.waydefu.adshield\nversionCode=7\nversionName=2.0.0\n"
                                 f"certSha256={'a'*64}\nsignedMode=release\n")
        self.decision = {
            "status": "PASS", "engineering": {"18": w55, "23": w55, "25": w57},
            "candidate": {"commit": rc, "apkSha256": "b"*64, "certSha256": "a"*64, "apkBytes": 98_977, "report": 11,
                          "checks": dict.fromkeys(gate.DEVICE_GATES, "PASS")},
            "release": {"commit": ga, "tag": "v2.0.0", "ciRun": 33, "payloadSha256": gate.payload_digest(self.apk)},
        }
        self.report = {"issue_url": "https://api.github.com/repos/owner/repo/issues/10", "body": f"{rc} {'b'*64} {'a'*64}"}
        self.ci = {"path": ".github/workflows/ci.yml", "event": "push", "head_branch": "main",
                   "head_sha": ga, "status": "completed", "conclusion": "success"}
        self.issues = dict.fromkeys(("issues/18", "issues/23", "issues/25", "issues/10"),
                                   {"state": "closed", "state_reason": "completed"})

    def verify(self, *, responses=None, author="owner", decision=True, tag="v2.0.0", seen=None):
        record = f"{gate.MARKER}\n{json.dumps(self.decision)}"
        data = {**self.issues, "issues/comments/11": self.report, "actions/runs/33": self.ci,
                "issues/10/comments?per_page=100": [[{"id": 12, "user": {"login": author}, "body": record}]] if decision else []}
        def api(repo, path, *flags):
            if seen is not None:
                seen.append(path)
            return (responses or {}).get(path, data[path])
        with patch.object(gate, "api", side_effect=api):
            gate.verify("owner/repo", "owner", tag, self.apk, self.metadata)

    def test_approved_candidate_and_ga(self):
        self.verify()

    def test_closed_alone_non_owner_and_unverified_are_insufficient(self):
        with self.assertRaisesRegex(ValueError, "owner acceptance"):
            self.verify(decision=False)
        with self.assertRaisesRegex(ValueError, "owner acceptance"):
            self.verify(author="other")
        self.decision["candidate"]["checks"]["battery24h"] = "NOT VERIFIED"
        with self.assertRaisesRegex(ValueError, "device gate unverified"):
            self.verify()

    def test_superseding_fail(self):
        failed = copy.deepcopy(self.decision)
        failed["status"] = "FAIL"
        comments = [[{"id": n, "user": {"login": "owner"}, "body": f"{gate.MARKER}\n{json.dumps(data)}"}]
                    for n, data in ((12, self.decision), (13, failed))]
        with self.assertRaisesRegex(ValueError, "not PASS"):
            self.verify(responses={"issues/10/comments?per_page=100": comments})

    def test_open_issue_and_api_failure(self):
        for path in self.issues:
            with self.subTest(path=path), self.assertRaisesRegex(ValueError, "completed status"):
                self.verify(responses={path: {"state": "open", "state_reason": None}})
        with patch.object(gate, "api", side_effect=subprocess.CalledProcessError(1, "gh api")):
            with self.assertRaises(subprocess.CalledProcessError):
                gate.verify("owner/repo", "owner", "v2.0.0", self.apk, self.metadata)

    def test_wrong_commit_report_ci_signer_or_payload(self):
        original = self.decision["release"]["commit"]
        self.decision["release"]["commit"] = "f"*40
        with self.assertRaisesRegex(ValueError, "commit/tag mismatch"):
            self.verify()
        self.decision["release"]["commit"] = original
        with self.assertRaisesRegex(ValueError, "test report"):
            self.verify(responses={"issues/comments/11": {**self.report, "body": "other APK"}})
        with self.assertRaisesRegex(ValueError, "CI did not pass"):
            self.verify(responses={"actions/runs/33": {**self.ci, "head_sha": "e"*40}})
        with ZipFile(self.apk, "a") as archive:
            archive.writestr("extra", "unexpected")
        with self.assertRaisesRegex(ValueError, "payload differs"):
            self.verify()
        self.metadata.write_text(self.metadata.read_text().replace("a"*64, "c"*64))
        with self.assertRaisesRegex(ValueError, "identity mismatch"):
            self.verify()

    def test_candidate_size_limit(self):
        for size in (120_000, 120_001, 153_600):
            with self.subTest(size=size):
                self.decision["candidate"]["apkBytes"] = size
                self.verify()
        self.decision["candidate"]["apkBytes"] = 153_601
        with self.assertRaisesRegex(ValueError, "exceeds the 153,600-byte hard limit"):
            self.verify()

    def test_apk_size_boundaries(self):
        self.assertIn("within", gate.check_apk_size(120_000))
        self.assertIn("1 bytes over the 120,000-byte ideal", gate.check_apk_size(120_001))
        self.assertIn("over the 120,000-byte ideal", gate.check_apk_size(153_600))
        for size in (153_601, 0, -1, 98_977.0):
            with self.subTest(size=size), self.assertRaisesRegex(ValueError, "hard limit"):
                gate.check_apk_size(size)

    def test_signed_apk_file_over_hard_limit(self):
        def write_apk(pad):
            with ZipFile(self.apk, "w") as archive:
                archive.writestr("classes.dex", b"x" * pad)
        write_apk(0)
        overhead = self.apk.stat().st_size  # stored entry: file size == overhead + payload
        write_apk(153_600 - overhead)
        self.assertEqual(self.apk.stat().st_size, 153_600)
        self.decision["release"]["payloadSha256"] = gate.payload_digest(self.apk)
        self.verify()
        write_apk(153_601 - overhead)
        self.assertEqual(self.apk.stat().st_size, 153_601)
        self.decision["release"]["payloadSha256"] = gate.payload_digest(self.apk)
        with self.assertRaisesRegex(ValueError, "153,600-byte hard limit"):
            self.verify()

    def test_w57_engineering_gate_required(self):
        with self.assertRaisesRegex(ValueError, "completed status"):
            self.verify(responses={"issues/25": {"state": "open", "state_reason": None}})
        del self.decision["engineering"]["25"]
        with self.assertRaises(KeyError):
            self.verify()

    def test_deferred_3d_core_is_not_a_ga_prerequisite(self):
        # The fixture has no "issues/26" entry: any read of #26 would fail with KeyError.
        seen = []
        self.verify(seen=seen)
        self.assertEqual({path for path in seen if path.startswith("issues/") and path.count("/") == 1},
                         {"issues/18", "issues/23", "issues/25", "issues/10"})
        self.assertNotIn(26, gate.ENGINEERING_ISSUES)

    def test_missing_or_foreign_device_report(self):
        for report in (None, 0, -1, "11"):
            with self.subTest(report=report):
                self.decision["candidate"]["report"] = report
                with self.assertRaisesRegex(ValueError, "invalid candidate report ID"):
                    self.verify()
        del self.decision["candidate"]["report"]
        with self.assertRaises(KeyError):
            self.verify()
        self.decision["candidate"]["report"] = 11
        other = {**self.report, "issue_url": "https://api.github.com/repos/owner/repo/issues/26"}
        with self.assertRaisesRegex(ValueError, "test report"):
            self.verify(responses={"issues/comments/11": other})
        for field in ("apkSha256", "certSha256"):
            with self.subTest(field=field):
                saved = self.decision["candidate"][field]
                self.decision["candidate"][field] = ""
                with self.assertRaisesRegex(ValueError, "digest or certificate missing"):
                    self.verify()
                self.decision["candidate"][field] = saved

    def test_every_device_gate_is_required(self):
        # Named here so that dropping a gate from verify-ga.py fails this test.
        self.assertEqual(set(gate.DEVICE_GATES), {
            "f8Install", "inPlaceUpgrade", "pss", "idleCpu", "battery24h", "stability72h",
            "androidMatrix", "appMatrix", "networkAndLifecycle", "dohVsDot"})
        self.assertEqual(len(gate.DEVICE_GATES), 10)
        for gate_name in gate.DEVICE_GATES:
            for value in (None, "NOT VERIFIED", "FAIL", "NOT APPLICABLE", "pass"):
                with self.subTest(gate=gate_name, value=value):
                    checks = dict.fromkeys(gate.DEVICE_GATES, "PASS")
                    if value is None:
                        del checks[gate_name]
                    else:
                        checks[gate_name] = value
                    self.decision["candidate"]["checks"] = checks
                    with self.assertRaisesRegex(ValueError, "device gate unverified"):
                        self.verify()

    def test_version_tag_and_apk_identity_mismatch(self):
        for tag in ("v2.0.0-rc11", "2.0.0", "v2.0"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "invalid GA tag"):
                self.verify(tag=tag)
        with self.assertRaisesRegex(ValueError, "commit/tag mismatch"):
            self.verify(tag="v2.0.1")
        original = self.metadata.read_text()
        for old, new in (("versionName=2.0.0", "versionName=2.0.0-rc11"), ("versionCode=7", "versionCode=6"),
                         ("signedMode=release", "signedMode=ci-debug"),
                         ("package=com.waydefu.adshield", "package=com.example.other")):
            with self.subTest(field=old):
                self.metadata.write_text(original.replace(old, new))
                with self.assertRaisesRegex(ValueError, "identity mismatch"):
                    self.verify()
        self.metadata.write_text(original)
        self.verify()

    def test_manifest_permission_and_code_change_require_new_candidate(self):
        Path("program.java").write_text("unexpected production change")
        self.git("add", "program.java")
        self.git("commit", "-qm", "code changed")
        self.decision["release"]["commit"] = self.git("rev-parse", "HEAD")
        with self.assertRaises(subprocess.CalledProcessError):
            self.verify()
        self.git("revert", "--no-edit", "HEAD")
        self.manifest.write_text(self.manifest.read_text().replace("<application />", "<application android:allowBackup=\"true\" />"))
        self.git("add", "AndroidManifest.xml")
        self.git("commit", "-qm", "manifest changed")
        self.decision["release"]["commit"] = self.git("rev-parse", "HEAD")
        with self.assertRaisesRegex(ValueError, "manifest differs"):
            self.verify()


if __name__ == "__main__":
    unittest.main(verbosity=2)
