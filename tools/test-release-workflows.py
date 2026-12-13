#!/usr/bin/env python3
"""CI concurrency, release least privilege, and third-party Action pins."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"

# Tag commits verified against GitHub on 2026-12-13:
# pnpm/action-setup v5 and v5.0.0 -> fc06bc1257f339d1d5d8b3a19a8cae5388b55320
# android-actions/setup-android v4 and v4.0.4 -> be39fa834029ff78f1a44aa3bb0819b8fc2bd8fd
# googleapis/release-please-action v5 and v5.0.2 -> 668c1de704f17c706ec89857d41bc761a4835d9a
PINNED_THIRD_PARTY = {
    "pnpm/action-setup": ("fc06bc1257f339d1d5d8b3a19a8cae5388b55320", "v5.0.0"),
    "android-actions/setup-android": ("be39fa834029ff78f1a44aa3bb0819b8fc2bd8fd", "v4.0.4"),
    "googleapis/release-please-action": ("668c1de704f17c706ec89857d41bc761a4835d9a", "v5.0.2"),
}
USE_RE = re.compile(r"(?m)^[ \t]*(?:-[ \t]*)?uses:[ \t]+(\S+)(?:[ \t]+#[ \t]*(\S+))?[ \t]*$")


def job_body(text, job_name):
    lines = text.splitlines()
    start = None
    for index, line in enumerate(lines):
        if line == f"  {job_name}:":
            start = index + 1
            break
    if start is None:
        raise AssertionError(f"missing job {job_name}")
    body = []
    for line in lines[start:]:
        if re.match(r"^  [A-Za-z0-9_]+:\s*$", line):
            break
        body.append(line)
    return body


def permissions_map(lines, key_indent):
    prefix = " " * key_indent
    found = None
    for index, line in enumerate(lines):
        if line == f"{prefix}permissions:":
            found = index
            break
    if found is None:
        return None
    mapped = {}
    for line in lines[found + 1:]:
        if line.startswith(prefix + "  ") and not line.startswith(prefix + "   "):
            key, value = line.strip().split(":", 1)
            mapped[key] = value.strip()
            continue
        break
    return mapped


class ReleaseWorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ci = (WORKFLOWS / "ci.yml").read_text()
        cls.release = (WORKFLOWS / "release.yml").read_text()
        cls.pages = (WORKFLOWS / "pages.yml").read_text()

    def test_main_pushes_are_not_cancelled_and_pull_requests_still_are(self):
        self.assertIn(
            "group: ci-${{ github.workflow }}-${{ github.event.pull_request.number || github.ref }}",
            self.ci,
        )
        self.assertIn("cancel-in-progress: ${{ github.event_name == 'pull_request' }}", self.ci)
        self.assertNotIn("cancel-in-progress: true", self.ci)
        self.assertNotIn("cancel-in-progress: false", self.ci)

    def test_release_permissions_are_least_privilege_per_job(self):
        top = permissions_map(self.release.splitlines(), 0)
        self.assertEqual(top, {"contents": "read"})

        release_please = permissions_map(job_body(self.release, "release_please"), 4)
        self.assertEqual(release_please, {"contents": "write", "pull-requests": "write"})

        build_updates = permissions_map(job_body(self.release, "build_updates"), 4)
        self.assertEqual(build_updates, {"contents": "write"})
        build_body = "\n".join(job_body(self.release, "build_updates"))
        self.assertIn("SPARKLE_PRIVATE_KEY", build_body)
        self.assertIn("DISPLAYWEAVE_ANDROID_KEYSTORE_BASE64", build_body)
        self.assertNotIn("id-token:", build_body)
        self.assertNotIn("pages:", build_body)
        self.assertNotIn("pull-requests:", build_body)
        self.assertNotIn("actions:", build_body)

        deploy = permissions_map(job_body(self.release, "deploy_update_feeds"), 4)
        self.assertEqual(deploy, {"contents": "read", "pages": "write", "id-token": "write"})
        self.assertNotIn("SPARKLE_PRIVATE_KEY", "\n".join(job_body(self.release, "deploy_update_feeds")))
        self.assertNotIn("SPARKLE_PRIVATE_KEY", "\n".join(job_body(self.release, "release_please")))

        self.assertIn("cancel-in-progress: false", self.release)
        self.assertNotIn("cancel-in-progress: true", self.release)

    def test_third_party_actions_are_pinned_to_verified_commits(self):
        seen = set()
        for path in (WORKFLOWS / "ci.yml", WORKFLOWS / "release.yml", WORKFLOWS / "pages.yml"):
            for action_ref, comment in USE_RE.findall(path.read_text()):
                action, _, ref = action_ref.partition("@")
                if action.startswith("actions/"):
                    self.assertRegex(ref, r"^v\d+$", f"{path.name} {action_ref}")
                    continue
                self.assertIn(action, PINNED_THIRD_PARTY, f"unpinned third-party action in {path.name}: {action}")
                sha, version = PINNED_THIRD_PARTY[action]
                self.assertEqual(ref, sha, action)
                self.assertEqual(comment, version, action)
                self.assertNotRegex(ref, r"^v\d+")
                seen.add(action)
        self.assertEqual(seen, set(PINNED_THIRD_PARTY))

    def test_release_verification_uses_the_build_tools_lookup(self):
        self.assertIn("./tools/android-build-tools.sh apksigner", self.release)
        self.assertNotIn("36.1.0", self.release)
        self.assertIn("python tools/test-android-build-tools.py", self.ci)
        self.assertIn("python tools/test-release-workflows.py", self.ci)


if __name__ == "__main__":
    unittest.main()
