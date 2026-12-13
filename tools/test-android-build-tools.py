#!/usr/bin/env python3
"""Android build-tools lookup prefers a project pin, then the highest installed SDK."""
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HELPER = ROOT / "tools" / "android-build-tools.sh"


def clean_env(**overrides):
    env = {
        "PATH": os.environ["PATH"],
        "HOME": overrides.pop("HOME", os.environ.get("HOME", "/tmp")),
        "LANG": "C",
        "LC_ALL": "C",
    }
    env.update(overrides)
    return env


def write_tool(directory, name, executable=True):
    path = directory / name
    path.write_text("#!/bin/sh\nexit 0\n")
    mode = stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH
    if executable:
        mode |= stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH
    path.chmod(mode)
    return path


def sdk_with(root, versions, tools=("apksigner", "aapt"), executable=True):
    build_tools = root / "build-tools"
    for version in versions:
        directory = build_tools / version
        directory.mkdir(parents=True)
        for tool in tools:
            write_tool(directory, tool, executable=executable)
    return build_tools


def resolve(repo, *tools, env):
    return subprocess.run(
        [
            "bash",
            "-c",
            'set -euo pipefail; source "$HELPER"; resolve_android_build_tools_dir "$REPO_ROOT" "$@"',
            "bash",
            *tools,
        ],
        env={**env, "HELPER": str(HELPER), "REPO_ROOT": str(repo)},
        text=True,
        capture_output=True,
        timeout=10,
    )


class AndroidBuildToolsTests(unittest.TestCase):
    def test_highest_stable_version_is_numeric_and_ignores_prerelease(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["9.0.0", "35.9.0", "35.10.0", "36.1.0"])
            (sdk / "build-tools" / "40.0.0-rc1").mkdir()
            write_tool(sdk / "build-tools" / "40.0.0-rc1", "apksigner")
            write_tool(sdk / "build-tools" / "40.0.0-rc1", "aapt")
            result = resolve(root / "repo", "apksigner", "aapt", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "36.1.0"))
            self.assertEqual(result.stderr, "")

    def test_version_without_every_tool_is_skipped(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["36.1.0"], tools=("apksigner",))
            sdk_with(sdk, ["35.10.0"], tools=("apksigner", "aapt"))
            result = resolve(root / "empty", "apksigner", "aapt", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "35.10.0"))

    def test_non_executable_tool_is_not_selected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["36.1.0"], executable=False)
            sdk_with(sdk, ["35.0.0"])
            result = resolve(root / "empty", "apksigner", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "35.0.0"))

    def test_android_build_tools_overrides_higher_installed_and_project_pin(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["35.9.0", "36.1.0"])
            gradle = root / "AndroidReceiver" / "app"
            gradle.mkdir(parents=True)
            (gradle / "build.gradle.kts").write_text('android {\n    buildToolsVersion = "36.1.0"\n}\n')
            result = resolve(
                root,
                "apksigner",
                env=clean_env(ANDROID_SDK_ROOT=str(sdk), ANDROID_BUILD_TOOLS="35.9.0"),
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "35.9.0"))

    def test_project_pin_beats_higher_installed_version(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["35.0.0", "36.1.0"])
            gradle = root / "AndroidReceiver" / "app"
            gradle.mkdir(parents=True)
            (gradle / "build.gradle.kts").write_text(
                '// buildToolsVersion = "30.0.0"\n'
                'buildToolsVersion = "35.0.0"\n'
            )
            result = resolve(root, "aapt", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "35.0.0"))

    def test_comment_only_pin_falls_through_to_highest(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["34.0.0", "36.1.0"])
            gradle = root / "AndroidReceiver"
            gradle.mkdir()
            (gradle / "gradle.properties").write_text("# android.buildToolsVersion=34.0.0\n")
            result = resolve(root, "apksigner", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "36.1.0"))

    def test_missing_project_pin_does_not_silently_substitute(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["36.1.0"])
            app = root / "AndroidReceiver" / "app"
            app.mkdir(parents=True)
            (app / "build.gradle.kts").write_text('buildToolsVersion("34.0.0")\n')
            result = resolve(root, "apksigner", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")
            self.assertIn("configures build-tools 34.0.0", result.stderr)
            self.assertIn("ANDROID_BUILD_TOOLS", result.stderr)
            self.assertIn("36.1.0", result.stderr)
            self.assertNotIn("build-tools/36.1.0", result.stdout)

    def test_ambiguous_project_pins_fail(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["35.0.0", "36.1.0"])
            app = root / "AndroidReceiver" / "app"
            app.mkdir(parents=True)
            (app / "build.gradle.kts").write_text(
                'buildToolsVersion = "36.1.0"\nbuildToolsVersion = "35.0.0"\n'
            )
            result = resolve(root, "apksigner", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")
            self.assertIn("more than one buildToolsVersion", result.stderr)
            self.assertIn("35.0.0", result.stderr)
            self.assertIn("36.1.0", result.stderr)

    def test_missing_sdk_reports_the_searched_directory(self):
        with tempfile.TemporaryDirectory() as d:
            missing = Path(d) / "missing-sdk"
            result = resolve(Path(d) / "repo", "apksigner", env=clean_env(ANDROID_SDK_ROOT=str(missing)))
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")
            self.assertIn(f"not found: {missing}/build-tools", result.stderr)
            self.assertIn("ANDROID_SDK_ROOT or ANDROID_HOME", result.stderr)

    def test_sdk_root_precedes_android_home_and_home_fallback(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            preferred = root / "preferred"
            other = root / "other"
            home = root / "home"
            sdk_with(preferred, ["36.1.0"])
            sdk_with(other, ["35.0.0"])
            sdk_with(home / "Library" / "Android" / "sdk", ["34.0.0"])
            preferred_result = resolve(
                root / "repo",
                "apksigner",
                env=clean_env(
                    HOME=str(home),
                    ANDROID_SDK_ROOT=str(preferred),
                    ANDROID_HOME=str(other),
                ),
            )
            self.assertEqual(preferred_result.returncode, 0, preferred_result.stderr)
            self.assertEqual(preferred_result.stdout.strip(), str(preferred / "build-tools" / "36.1.0"))

            home_result = resolve(
                root / "repo",
                "apksigner",
                env=clean_env(HOME=str(home)),
            )
            self.assertEqual(home_result.returncode, 0, home_result.stderr)
            self.assertEqual(
                home_result.stdout.strip(),
                str(home / "Library" / "Android" / "sdk" / "build-tools" / "34.0.0"),
            )

    def test_explicit_pin_missing_tool_names_the_path(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["35.0.0"], tools=("apksigner",))
            sdk_with(sdk, ["36.1.0"])
            result = resolve(
                root / "repo",
                "apksigner",
                "aapt",
                env=clean_env(ANDROID_SDK_ROOT=str(sdk), ANDROID_BUILD_TOOLS="35.0.0"),
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")
            self.assertIn("ANDROID_BUILD_TOOLS=35.0.0", result.stderr)
            self.assertIn(str(sdk / "build-tools" / "35.0.0" / "aapt"), result.stderr)

    def test_invalid_pin_and_tool_name_are_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            sdk = root / "sdk"
            sdk_with(sdk, ["36.1.0"])
            pinned = resolve(
                root / "repo",
                "apksigner",
                env=clean_env(ANDROID_SDK_ROOT=str(sdk), ANDROID_BUILD_TOOLS="../36.1.0"),
            )
            self.assertNotEqual(pinned.returncode, 0)
            self.assertIn("stable X.Y.Z", pinned.stderr)
            unsafe = resolve(root / "repo", "../apksigner", env=clean_env(ANDROID_SDK_ROOT=str(sdk)))
            self.assertNotEqual(unsafe.returncode, 0)
            self.assertIn("invalid build tool name", unsafe.stderr)

    def test_cli_usage_and_real_repository_have_no_hardcoded_release_path(self):
        usage = subprocess.run(["bash", str(HELPER)], text=True, capture_output=True, timeout=10)
        self.assertEqual(usage.returncode, 64)
        self.assertIn("usage:", usage.stderr)

        with tempfile.TemporaryDirectory() as d:
            sdk = Path(d) / "sdk"
            sdk_with(sdk, ["35.0.0", "36.1.0"])
            result = subprocess.run(
                ["bash", str(HELPER), "apksigner"],
                env=clean_env(ANDROID_SDK_ROOT=str(sdk)),
                text=True,
                capture_output=True,
                timeout=10,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), str(sdk / "build-tools" / "36.1.0"))

        for relative in (
            "tools/package-release.sh",
            "tools/generate-android-update-manifest.sh",
            "tools/verify-update-release.sh",
            "tools/android-build-tools.sh",
            ".github/workflows/release.yml",
        ):
            text = (ROOT / relative).read_text()
            self.assertNotIn("build-tools/36.1.0", text, relative)
            self.assertNotIn("36.1.0", text, relative)


if __name__ == "__main__":
    unittest.main()
