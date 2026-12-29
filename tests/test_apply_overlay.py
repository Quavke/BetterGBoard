#!/usr/bin/env python3
"""Unit & integration tests for BetterGBoard assets catalog, overlay integrator, and CI metadata."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
OVERLAY_DIR = REPO_ROOT / "overlay"
CATALOG_PATH = OVERLAY_DIR / "extensions/yandex-t9/src/main/assets/yandex_t9/assets-catalog.json"
DEFAULT_SCRATCH_DIR = Path(
    "/home/qvkk/.gemini/antigravity/brain/9b3b87f3-b807-4614-85c5-6819c15e5e70/scratch"
)
SCRATCH_DIR = Path(os.environ.get("BETTERGBOARD_SCRATCH_DIR", str(DEFAULT_SCRATCH_DIR)))

sys.path.insert(0, str(SCRIPTS_DIR))
import apply_overlay  # noqa: E402

HEX_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
HEX_MD5_RE = re.compile(r"^[0-9a-f]{32}$")
FORBIDDEN_BINARY_EXTENSIONS = {".so", ".apk", ".gguf", ".zip", ".mpp", ".rve"}
EXPECTED_NEUROCORRECT_LIBS = [
    "libggml-base.so",
    "libggml-cpu.so",
    "libggml.so",
    "libllama.so",
    "libnative-lib.so",
]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


class AssetsCatalogTest(unittest.TestCase):
    def setUp(self) -> None:
        self.raw_bytes = CATALOG_PATH.read_bytes()
        self.assertFalse(
            self.raw_bytes.startswith(b"\xef\xbb\xbf"),
            "assets-catalog.json must not contain a UTF-8 BOM",
        )
        self.catalog = json.loads(self.raw_bytes.decode("utf-8"))

    def _assert_asset_entry(self, entry: dict, label: str) -> None:
        self.assertEqual(
            set(entry.keys()),
            {"url", "md5", "download_size", "unpacked_size", "executable_file", "is_zip"},
            f"Unexpected keys in {label}",
        )
        self.assertTrue(entry["url"].startswith("https://"), f"Non-HTTPS URL in {label}")
        self.assertRegex(entry["md5"], HEX_MD5_RE, f"Invalid MD5 in {label}")
        self.assertIsInstance(entry["download_size"], int)
        self.assertGreater(entry["download_size"], 0, f"Invalid download_size in {label}")
        self.assertIsInstance(entry["unpacked_size"], int)
        self.assertGreater(entry["unpacked_size"], 0, f"Invalid unpacked_size in {label}")
        self.assertTrue(entry["executable_file"], f"Empty executable_file in {label}")
        self.assertEqual(entry["is_zip"], entry["url"].endswith(".zip"), f"is_zip mismatch in {label}")

    def test_schema_and_contents(self) -> None:
        self.assertEqual(self.catalog["schema_version"], 1)

        apk_source = self.catalog["apk_source"]
        self.assertEqual(apk_source["tag"], "v9")
        self.assertTrue(apk_source["url"].endswith("/Yuri_Keyboard_122.6_v9.apk"))
        self.assertGreater(apk_source["size"], 0)
        self.assertRegex(apk_source["sha256"], HEX_SHA256_RE)

        native_libs = self.catalog["native_libs"]
        self.assertEqual([e["filename"] for e in native_libs["t9"]], ["libjni_ykeyboard3.so"])
        self.assertEqual(
            [e["filename"] for e in native_libs["neurocorrect"]],
            EXPECTED_NEUROCORRECT_LIBS,
        )
        for group_name in ("t9", "neurocorrect"):
            for entry in native_libs[group_name]:
                self.assertEqual(entry["apk_entry"], f"lib/arm64-v8a/{entry['filename']}")
                self.assertIsInstance(entry["size"], int)
                self.assertGreater(entry["size"], 0)
                self.assertRegex(entry["sha256"], HEX_SHA256_RE)

        shared = self.catalog["shared"]
        self.assertEqual(set(shared.keys()), {"multi_autocc", "whitelist", "neurocorrect"})
        for key, entry in shared.items():
            self._assert_asset_entry(entry, f"shared.{key}")
        self.assertEqual(
            shared["neurocorrect"]["executable_file"],
            "90M_rc_v3_punct-Space-92M-90M_rc_v3_punct-space-Q8_0.gguf",
        )

        languages = self.catalog["languages"]
        self.assertNotIn("shared", languages)
        self.assertGreaterEqual(len(languages), 85)
        self.assertIn("ru", languages)
        self.assertIn("en", languages)
        self.assertIsNotNone(languages["ru"]["blacklist"])
        self.assertIsNotNone(languages["en"]["blacklist"])

        self.assertNotIn("speech_recognizer", self.raw_bytes.decode("utf-8"))
        for lang, pack in languages.items():
            self.assertEqual(set(pack.keys()), {"main", "blacklist"})
            self._assert_asset_entry(pack["main"], f"languages.{lang}.main")
            if pack["blacklist"] is not None:
                self._assert_asset_entry(pack["blacklist"], f"languages.{lang}.blacklist")

    def test_zero_proprietary_binaries_in_repo(self) -> None:
        excluded_dirs = {".git", ".gortex", "build", ".gradle", "__pycache__"}
        offenders = []
        for root, dirs, files in os.walk(REPO_ROOT):
            dirs[:] = [d for d in dirs if d not in excluded_dirs]
            for filename in files:
                p = Path(root) / filename
                if p.suffix.lower() in FORBIDDEN_BINARY_EXTENSIONS:
                    offenders.append(str(p.relative_to(REPO_ROOT)))
        self.assertEqual(offenders, [], f"Forbidden binary files found in repo: {offenders}")

    def test_sha256_matches_local_yuri_artifacts(self) -> None:
        so_dir = SCRATCH_DIR / "yuri_apk_inspect/lib/arm64-v8a"
        apk_path = SCRATCH_DIR / "Yuri_Keyboard_122.6_v9.apk"
        if not so_dir.is_dir() or not apk_path.is_file():
            self.skipTest(f"Local YuriKeyboard scratch artifacts not present at {SCRATCH_DIR}")

        apk_source = self.catalog["apk_source"]
        self.assertEqual(apk_path.stat().st_size, apk_source["size"])
        self.assertEqual(sha256_file(apk_path), apk_source["sha256"])

        for group_name in ("t9", "neurocorrect"):
            for entry in self.catalog["native_libs"][group_name]:
                so_path = so_dir / entry["filename"]
                self.assertTrue(so_path.is_file(), f"Missing {so_path}")
                self.assertEqual(so_path.stat().st_size, entry["size"], entry["filename"])
                self.assertEqual(sha256_file(so_path), entry["sha256"], entry["filename"])


class RepoMetadataAndWorkflowTest(unittest.TestCase):
    def test_upstream_state_and_bundle_placeholder(self) -> None:
        state_bytes = (REPO_ROOT / ".upstream-state.json").read_bytes()
        self.assertFalse(state_bytes.startswith(b"\xef\xbb\xbf"))
        state = json.loads(state_bytes.decode("utf-8"))
        self.assertEqual(
            set(state.keys()),
            {"upstream_tag", "overlay_revision", "overlay_sha", "published_version"},
        )

        bundle_bytes = (REPO_ROOT / "patches-bundle.json").read_bytes()
        self.assertFalse(bundle_bytes.startswith(b"\xef\xbb\xbf"))
        bundle = json.loads(bundle_bytes.decode("utf-8"))
        self.assertEqual(
            set(bundle.keys()),
            {"created_at", "description", "download_url", "signature_download_url", "version"},
        )
        self.assertEqual(bundle["signature_download_url"], "")

    def test_sync_release_workflow_and_shell_script(self) -> None:
        wf_path = REPO_ROOT / ".github/workflows/sync-release.yml"
        wf_text = wf_path.read_text(encoding="utf-8")
        for needle in (
            "cron: '17 */6 * * *'",
            "workflow_dispatch:",
            "upstream_tag:",
            "force_rebuild:",
            "MORPHE_PACKAGES_TOKEN",
            "actions/cache@v4",
            "~/.m2/repository",
            "softprops/action-gh-release",
            "[skip ci]",
            "scripts/build_with_upstream.sh",
        ):
            self.assertIn(needle, wf_text)

        try:
            import yaml  # type: ignore
        except ImportError:
            yaml = None
        if yaml is not None:
            parsed = yaml.safe_load(wf_text)
            self.assertIsInstance(parsed, dict)
            self.assertIn("jobs", parsed)

        proc = subprocess.run(
            ["bash", "-n", str(SCRIPTS_DIR / "build_with_upstream.sh")],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_build_with_upstream_robolectric_mirror_fallback(self) -> None:
        helper = ApplyOverlaySyntheticTest()
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)

            # Case 1: MavenArtifactFetcher failure triggers mirror retry with init script.
            upstream_retry = tmp_path / "upstream_retry"
            out_retry = tmp_path / "dist_retry"
            helper._create_mock_upstream(upstream_retry)
            calls_log = tmp_path / "retry_calls.log"
            init_dump = tmp_path / "captured_init.gradle"
            gradlew_retry = upstream_retry / "gradlew"
            gradlew_retry.write_text(
                "#!/usr/bin/env bash\n"
                "set -euo pipefail\n"
                f'echo "$*" >> "{calls_log}"\n'
                'if [[ "${1:-}" != "--init-script" ]]; then\n'
                '    echo "EditorActionSessionTest > test FAILED"\n'
                '    echo "    java.lang.AssertionError at MavenArtifactFetcher.java:129"\n'
                "    exit 1\n"
                "fi\n"
                f'cp "$2" "{init_dump}"\n'
                "mkdir -p patches/build/libs\n"
                'printf "mpp" > patches/build/libs/patches-5.1.1.1.mpp\n'
                'printf \'{"patches":[]}\\n\' > patches-list.json\n',
                encoding="utf-8",
            )
            gradlew_retry.chmod(0o755)

            proc_retry = subprocess.run(
                [
                    "bash",
                    str(SCRIPTS_DIR / "build_with_upstream.sh"),
                    "--upstream-dir",
                    str(upstream_retry),
                    "--repo-slug",
                    "example/BetterGBoard",
                    "--version-override",
                    "5.1.1.1",
                    "--release-tag",
                    "v5.1.1.1",
                    "--output-dir",
                    str(out_retry),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc_retry.returncode, 0, proc_retry.stderr + proc_retry.stdout)
            calls = calls_log.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(calls), 2, calls)
            self.assertEqual(calls[0], "test :patches:buildAndroid generatePatchesList")
            self.assertTrue(calls[1].startswith("--init-script "), calls[1])
            self.assertTrue(
                calls[1].endswith(" test :patches:buildAndroid generatePatchesList"),
                calls[1],
            )
            init_text = init_dump.read_text(encoding="utf-8")
            self.assertIn("org.gradle.api.tasks.testing.Test", init_text)
            self.assertIn(
                'systemProperty("robolectric.dependency.repo.url", '
                '"https://maven-central.storage-download.googleapis.com/maven2/")',
                init_text,
            )
            self.assertTrue((out_retry / "patches-5.1.1.1.mpp").is_file())
            self.assertTrue((out_retry / "patches-list.json").is_file())
            self.assertFalse(Path(calls[1].split()[1]).parent.exists())

            # Case 2: Non-Robolectric failure exits immediately without retrying.
            upstream_fail = tmp_path / "upstream_fail"
            out_fail = tmp_path / "dist_fail"
            helper._create_mock_upstream(upstream_fail)
            fail_calls_log = tmp_path / "fail_calls.log"
            gradlew_fail = upstream_fail / "gradlew"
            gradlew_fail.write_text(
                "#!/usr/bin/env bash\n"
                "set -euo pipefail\n"
                f'echo "$*" >> "{fail_calls_log}"\n'
                'echo "RealUnitTest > broken FAILED"\n'
                "exit 2\n",
                encoding="utf-8",
            )
            gradlew_fail.chmod(0o755)

            proc_fail = subprocess.run(
                [
                    "bash",
                    str(SCRIPTS_DIR / "build_with_upstream.sh"),
                    "--upstream-dir",
                    str(upstream_fail),
                    "--repo-slug",
                    "example/BetterGBoard",
                    "--version-override",
                    "5.1.1.1",
                    "--release-tag",
                    "v5.1.1.1",
                    "--output-dir",
                    str(out_fail),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc_fail.returncode, 2, proc_fail.stderr + proc_fail.stdout)
            self.assertEqual(len(fail_calls_log.read_text(encoding="utf-8").splitlines()), 1)

            # Case 3: Retry failure propagates non-zero exit status after exactly 2 attempts.
            upstream_retry_fail = tmp_path / "upstream_retry_fail"
            out_retry_fail = tmp_path / "dist_retry_fail"
            helper._create_mock_upstream(upstream_retry_fail)
            retry_fail_calls_log = tmp_path / "retry_fail_calls.log"
            gradlew_retry_fail = upstream_retry_fail / "gradlew"
            gradlew_retry_fail.write_text(
                "#!/usr/bin/env bash\n"
                "set -euo pipefail\n"
                f'echo "$*" >> "{retry_fail_calls_log}"\n'
                'if [[ "${1:-}" != "--init-script" ]]; then\n'
                '    echo "    java.lang.AssertionError at MavenDependencyResolver.java:99"\n'
                "    exit 1\n"
                "fi\n"
                'echo "Mirror also failed"\n'
                "exit 3\n",
                encoding="utf-8",
            )
            gradlew_retry_fail.chmod(0o755)

            proc_retry_fail = subprocess.run(
                [
                    "bash",
                    str(SCRIPTS_DIR / "build_with_upstream.sh"),
                    "--upstream-dir",
                    str(upstream_retry_fail),
                    "--repo-slug",
                    "example/BetterGBoard",
                    "--version-override",
                    "5.1.1.1",
                    "--release-tag",
                    "v5.1.1.1",
                    "--output-dir",
                    str(out_retry_fail),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(
                proc_retry_fail.returncode, 3, proc_retry_fail.stderr + proc_retry_fail.stdout
            )
            self.assertEqual(
                len(retry_fail_calls_log.read_text(encoding="utf-8").splitlines()), 2
            )


class ApplyOverlaySyntheticTest(unittest.TestCase):
    def _create_mock_upstream(self, root: Path) -> None:
        root.mkdir(parents=True, exist_ok=True)
        (root / "settings.gradle.kts").write_text(
            'rootProject.name = "gboard-patches"\nplugins {\n    id("app.morphe.patches") version "2.1.2"\n}\n',
            encoding="utf-8",
        )
        (root / "gradle.properties").write_text("version = 5.1.1\n", encoding="utf-8")
        (root / "patches-bundle.json").write_text(
            json.dumps(
                {
                    "created_at": "2026-12-22T01:12:00",
                    "description": "### Upstream Fixes\n\n* Fixed clipboard bug.",
                    "download_url": "https://github.com/jasonwu1994/Gboard-patches/releases/download/v5.1.1/patches-5.1.1.mpp",
                    "signature_download_url": "",
                    "version": "5.1.1",
                },
                indent=2,
            )
            + "\n",
            encoding="utf-8",
        )

        (root / "patches").mkdir(parents=True)
        (root / "patches/build.gradle.kts").write_text(
            'val syncExtensionTasks = listOf(\n'
            '    project(":extensions:extension").tasks.named("syncExtension"),\n'
            '    project(":extensions:calculator").tasks.named("syncExtension"),\n'
            ')\n\n'
            'patches {\n'
            '    about {\n'
            '        name = "Gboard Patches"\n'
            '        description = "Morphe patches for Gboard."\n'
            '        source = "https://github.com/jasonwu1994/gboard-patches"\n'
            '        author = "Jason Wu"\n'
            '        contact = "https://github.com/jasonwu1994/gboard-patches/issues"\n'
            '        website = "https://github.com/jasonwu1994/gboard-patches"\n'
            '        license = "GPLv3"\n'
            '    }\n'
            '}\n',
            encoding="utf-8",
        )

        abi_path = (
            root
            / "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt"
        )
        abi_path.parent.mkdir(parents=True)
        abi_path.write_text(
            'package dev.jason.gboardpatches.patches.gboard.shared.runtimeabi\n\n'
            'internal enum class RuntimeCallId(internal val encodedAbi: String) {\n'
            '    CALCULATOR_RUNTIME_ON_INPUT_WINDOW_HIDDEN("Ldev/jason/gboardpatches/extension/calculator/GboardCalculatorLifecycleRuntime;->onInputWindowHidden()V"),\n'
            '}\n\n'
            'internal object RuntimeAbiCatalog {\n'
            '}\n',
            encoding="utf-8",
        )

        reg_path = root / apply_overlay.REGISTRY_REL_PATH
        reg_path.parent.mkdir(parents=True)
        reg_path.write_text(
            'package dev.jason.gboardpatches.patches.gboard.registry\n\n'
            'import dev.jason.gboardpatches.patches.gboard.features.calculator.gboardCalculatorLifecyclePatch\n'
            'import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD\n\n'
            '@Suppress("unused")\n'
            'val gboardSimpleCalculatorPatch = gboardPublicResourcePatch(\n'
            '    featureId = "simple_calculator",\n'
            '    name = "Simple Calculator",\n'
            '    description = "Calc",\n'
            '    default = true,\n'
            ') {\n'
            '    compatibleWith(COMPATIBILITY_GBOARD)\n'
            '}\n\n'
            'object GboardPublishedPatchCatalog {\n'
            '    val morpheRegistrations: Set<Patch> = linkedSetOf(\n'
            '        gboardSimpleCalculatorPatch,\n'
            '    ).filterTo(linkedSetOf()) { patch -> patch.name != null }\n'
            '}\n',
            encoding="utf-8",
        )

        catalog_path = root / "patches/src/main/resources/gboard/gboard-port-product-catalog.json"
        catalog_path.parent.mkdir(parents=True)
        mock_catalog = {
            "$schema": "gboard-port-product-catalog.schema.json",
            "format": "gboard-port-product-catalog.v1",
            "catalog_version": "1.26.0",
            "composition": {"selected_only_call_chain": True, "runtime_feature_mask": False},
            "binding_contracts": {
                "calculator_hidden": "method",
                "calculator_input_start": "method",
                "calculator_input_view": "field",
                "calculator_selection": "method",
                "clipboard_select_all_touch": "method",
                "editing_ap_onfinishinputview": "method",
                "swipe_dismiss_header_dispatch": "method",
            },
            "anchor_families": ["dedicated_bytecode"],
            "features": [
                {
                    "feature_id": "web_clipboard",
                    "public_patch_name": "Web Clipboard",
                    "feature_marker": "dev.jason.gboardpatches.feature.web_clipboard",
                    "target_family_ids": ["webclipboard"],
                    "migration_scope": "version-sensitive",
                    "consumer_files": [apply_overlay.REGISTRY_REL_PATH],
                    "contributions": [],
                },
                {
                    "feature_id": "zhuyin_bottom_row_key_sizes",
                    "public_patch_name": "Zhuyin Bottom Row Key Sizes",
                    "feature_marker": "dev.jason.gboardpatches.feature.zhuyin_bottom_row_weight",
                    "target_family_ids": ["zhuyinbottomrow"],
                    "migration_scope": "version-sensitive",
                    "consumer_files": [apply_overlay.REGISTRY_REL_PATH],
                    "contributions": [],
                },
            ],
        }
        catalog_path.write_text(json.dumps(mock_catalog, indent=2) + "\n", encoding="utf-8")
        (root / "patches/src/main/resources/gboard/gboard-port-product-catalog.sha256").write_text(
            "0" * 64 + "\n",
            encoding="utf-8",
        )

        contract_test_path = (
            root
            / "patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardPortProductCatalogContractTest.kt"
        )
        contract_test_path.parent.mkdir(parents=True)
        contract_test_path.write_text(
            'class GboardPortProductCatalogContractTest {\n'
            '    private companion object {\n'
            '        val EXPECTED_MIGRATION_SCOPES = mapOf(\n'
            '            "web_clipboard" to "version-sensitive",\n'
            '            "zhuyin_bottom_row_key_sizes" to "version-sensitive",\n'
            '        )\n'
            '    }\n'
            '}\n',
            encoding="utf-8",
        )

        settings_reg_path = (
            root
            / "extensions/extension/src/main/java/dev/jason/gboardpatches/extension/settings/GboardPatchesSettingsFeatureRegistry.java"
        )
        settings_reg_path.parent.mkdir(parents=True)
        settings_reg_path.write_text(
            "package dev.jason.gboardpatches.extension.settings;\n\n"
            "import java.util.Arrays;\n"
            "import java.util.Collections;\n"
            "import java.util.List;\n"
            "import dev.jason.gboardpatches.extension.languagemodels.GboardLanguageModelSettingsFeature;\n\n"
            "public final class GboardPatchesSettingsFeatureRegistry {\n"
            "    public static List<GboardPatchesSettingsContract.Feature> allFeatures(Context context) {\n"
            "        return Collections.unmodifiableList(Arrays.asList(\n"
            "                new GboardAiVoiceSettingsGroupFeature(context),\n"
            "                new GboardLanguageModelSettingsFeature(context),\n"
            "                new GboardKeyboardToolsSettingsGroupFeature(context),\n"
            "                new GboardKeyboardLayoutSettingsGroupFeature(context),\n"
            "                new GboardClipboardSettingsFeature(),\n"
            "                new GboardMoreSettingsGroupFeature(context)));\n"
            "    }\n"
            "}\n",
            encoding="utf-8",
        )

    def _snapshot_files(self, root: Path, rel_paths: list[str]) -> dict[str, bytes]:
        return {rel: (root / rel).read_bytes() for rel in rel_paths}

    def test_synthetic_apply_overlay_is_idempotent(self) -> None:
        tracked = [
            "gradle.properties",
            "patches-bundle.json",
            "patches/build.gradle.kts",
            "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt",
            apply_overlay.REGISTRY_REL_PATH,
            "patches/src/main/resources/gboard/gboard-port-product-catalog.json",
            "patches/src/main/resources/gboard/gboard-port-product-catalog.sha256",
            "patches/src/main/resources/yandex-t9-assets/assets-catalog.json",
            "patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardPortProductCatalogContractTest.kt",
            "extensions/extension/src/main/java/dev/jason/gboardpatches/extension/settings/GboardPatchesSettingsFeatureRegistry.java",
            "extensions/yandex-t9/build.gradle.kts",
            "extensions/yandex-t9/src/main/AndroidManifest.xml",
            "extensions/yandex-t9/src/main/assets/yandex_t9/assets-catalog.json",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            upstream = Path(tmp) / "upstream"
            self._create_mock_upstream(upstream)

            res1 = apply_overlay.apply_overlay(
                upstream_dir=upstream,
                overlay_dir=OVERLAY_DIR,
                repo_slug="example/BetterGBoard",
                version_override="5.1.1.1",
                release_tag="v5.1.1.1",
                upstream_tag="v5.1.1",
            )
            snap1 = self._snapshot_files(upstream, tracked)

            res2 = apply_overlay.apply_overlay(
                upstream_dir=upstream,
                overlay_dir=OVERLAY_DIR,
                repo_slug="example/BetterGBoard",
                version_override="5.1.1.1",
                release_tag="v5.1.1.1",
                upstream_tag="v5.1.1",
            )
            snap2 = self._snapshot_files(upstream, tracked)

            self.assertEqual(res1, res2)
            self.assertEqual(snap1, snap2, "Second apply_overlay run mutated files (not idempotent)")

            catalog_bytes = snap1["patches/src/main/resources/gboard/gboard-port-product-catalog.json"]
            self.assertNotIn(b"\r\n", catalog_bytes)
            self.assertFalse(catalog_bytes.startswith(b"\xef\xbb\xbf"))
            expected_sha = hashlib.sha256(catalog_bytes).hexdigest()
            self.assertEqual(
                snap1["patches/src/main/resources/gboard/gboard-port-product-catalog.sha256"].decode("utf-8").strip(),
                expected_sha,
            )

            catalog = json.loads(catalog_bytes.decode("utf-8"))
            feature_ids = [f["feature_id"] for f in catalog["features"]]
            self.assertEqual(feature_ids, ["web_clipboard", "yandex_t9", "zhuyin_bottom_row_key_sizes"])

            bundle = json.loads(snap1["patches-bundle.json"].decode("utf-8"))
            self.assertEqual(bundle["version"], "5.1.1.1")
            self.assertEqual(
                bundle["download_url"],
                "https://github.com/example/BetterGBoard/releases/download/v5.1.1.1/patches-5.1.1.1.mpp",
            )
            self.assertEqual(bundle["signature_download_url"], "")
            self.assertEqual(bundle["description"].count(apply_overlay.BUNDLE_HEADER_MARKER), 1)
            self.assertIn("Fixed clipboard bug.", bundle["description"])

            self.assertEqual(
                snap1["patches/src/main/resources/yandex-t9-assets/assets-catalog.json"],
                CATALOG_PATH.read_bytes(),
            )

            abi_text = snap1[
                "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt"
            ].decode("utf-8")
            self.assertIn(
                'YANDEX_T9_RUNTIME_ON_INPUT_VIEW_STARTED('
                '"Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;'
                '->onInputViewStarted(Ljava/lang/Object;Landroid/view/View;Landroid/view/inputmethod/EditorInfo;Z)V")',
                abi_text,
            )
            self.assertIn(
                'YANDEX_T9_RUNTIME_INTERCEPT_HEADER_TOUCH('
                '"Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;'
                '->interceptHeaderTouch(Landroid/view/View;Landroid/view/MotionEvent;)Z")',
                abi_text,
            )
            yandex_synth = next(f for f in catalog["features"] if f["feature_id"] == "yandex_t9")
            self.assertIn(
                "swipe_dismiss_header_dispatch",
                yandex_synth["contributions"][0]["required_bindings"],
            )
            self.assertIn(
                "YANDEX_T9_RUNTIME_INTERCEPT_HEADER_TOUCH",
                yandex_synth["contributions"][0]["runtime_calls"],
            )

            contract_test_src = (
                OVERLAY_DIR
                / "patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9/GboardYandexT9PatchContractTest.kt"
            ).read_text(encoding="utf-8")
            for name, abi in apply_overlay.RUNTIME_CALL_ENTRIES:
                descriptor = abi.split("->", 1)[1].split("(", 1)[1]
                self.assertIn(f"RuntimeCallId.{name}", contract_test_src)
                self.assertIn(f"({descriptor}", contract_test_src)

            manifest_patch_src = (
                OVERLAY_DIR
                / "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9/GboardYandexT9ManifestPatch.kt"
            ).read_text(encoding="utf-8")
            self.assertIn('"@android:style/Theme.DeviceDefault"', manifest_patch_src)
            self.assertNotIn("Theme.DeviceDefault.DayNight", manifest_patch_src)

    def test_patch_runtime_abi_upgrades_stale_entry_idempotently(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            upstream = Path(tmp) / "upstream"
            self._create_mock_upstream(upstream)
            abi_path = (
                upstream
                / "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt"
            )
            abi_path.write_text(
                'package dev.jason.gboardpatches.patches.gboard.shared.runtimeabi\n\n'
                'internal enum class RuntimeCallId(internal val encodedAbi: String) {\n'
                '    CALCULATOR_RUNTIME_ON_INPUT_WINDOW_HIDDEN("Ldev/jason/gboardpatches/extension/calculator/GboardCalculatorLifecycleRuntime;->onInputWindowHidden()V"),\n'
                '    YANDEX_T9_RUNTIME_ON_INPUT_VIEW_STARTED("Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;->onInputViewStarted(Ljava/lang/Object;Landroid/view/inputmethod/EditorInfo;Z)V"),\n'
                '}\n',
                encoding="utf-8",
            )

            apply_overlay.patch_runtime_abi(upstream)
            first = abi_path.read_text(encoding="utf-8")
            apply_overlay.patch_runtime_abi(upstream)
            second = abi_path.read_text(encoding="utf-8")

            self.assertEqual(first, second)
            for name, descriptor in apply_overlay.RUNTIME_CALL_ENTRIES:
                self.assertEqual(first.count(f'{name}("{descriptor}")'), 1)
            self.assertNotIn(
                "->onInputViewStarted(Ljava/lang/Object;Landroid/view/inputmethod/EditorInfo;Z)V",
                first,
            )


class ApplyOverlayRealUpstreamTest(unittest.TestCase):
    def test_real_upstream_v511_idempotency_and_contracts(self) -> None:
        upstream_src = SCRATCH_DIR / "Gboard-patches"
        if not upstream_src.is_dir():
            self.skipTest(f"Local upstream snapshot not present at {upstream_src}")

        with tempfile.TemporaryDirectory() as tmp:
            upstream = Path(tmp) / "Gboard-patches"
            shutil.copytree(
                upstream_src,
                upstream,
                ignore=shutil.ignore_patterns(".git", ".gradle", "build"),
            )

            cmd = [
                sys.executable,
                str(SCRIPTS_DIR / "apply_overlay.py"),
                "--upstream-dir",
                str(upstream),
                "--overlay-dir",
                str(OVERLAY_DIR),
                "--repo-slug",
                "demo/BetterGBoard",
                "--upstream-tag",
                "v5.1.1",
            ]
            run1 = subprocess.run(cmd, capture_output=True, text=True, check=False)
            self.assertEqual(run1.returncode, 0, run1.stderr + run1.stdout)

            tracked = [
                "settings.gradle.kts",
                "gradle.properties",
                "patches-bundle.json",
                "patches/build.gradle.kts",
                "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt",
                apply_overlay.REGISTRY_REL_PATH,
                "patches/src/main/resources/gboard/gboard-port-product-catalog.json",
                "patches/src/main/resources/gboard/gboard-port-product-catalog.sha256",
                "patches/src/main/resources/yandex-t9-assets/assets-catalog.json",
                "patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardPortProductCatalogContractTest.kt",
                "extensions/extension/src/main/java/dev/jason/gboardpatches/extension/settings/GboardPatchesSettingsFeatureRegistry.java",
                "extensions/yandex-t9/build.gradle.kts",
                "extensions/yandex-t9/src/main/AndroidManifest.xml",
                "extensions/yandex-t9/src/main/assets/yandex_t9/assets-catalog.json",
            ]
            snap1 = {rel: (upstream / rel).read_bytes() for rel in tracked}

            run2 = subprocess.run(cmd, capture_output=True, text=True, check=False)
            self.assertEqual(run2.returncode, 0, run2.stderr + run2.stdout)
            snap2 = {rel: (upstream / rel).read_bytes() for rel in tracked}

            self.assertEqual(snap1, snap2, "apply_overlay.py is not idempotent on real upstream v5.1.1")

            # 1. settings.gradle.kts untouched (app.morphe.patches auto-discovers extensions/*)
            self.assertEqual(
                snap1["settings.gradle.kts"],
                (upstream_src / "settings.gradle.kts").read_bytes(),
            )

            # 2. patches/build.gradle.kts
            build_text = snap1["patches/build.gradle.kts"].decode("utf-8")
            self.assertEqual(build_text.count('project(":extensions:yandex-t9").tasks.named("syncExtension")'), 1)
            self.assertIn('name = "BetterGBoard Patches"', build_text)
            self.assertIn('source = "https://github.com/demo/BetterGBoard"', build_text)
            self.assertIn('contact = "https://github.com/demo/BetterGBoard/issues"', build_text)
            self.assertIn('website = "https://github.com/demo/BetterGBoard"', build_text)

            # 3. RuntimeAbi.kt
            abi_text = snap1[
                "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt"
            ].decode("utf-8")
            for name, descriptor in apply_overlay.RUNTIME_CALL_ENTRIES:
                self.assertEqual(abi_text.count(f'{name}("{descriptor}")'), 1)

            # 4. GboardPatchRegistry.kt
            reg_text = snap1[apply_overlay.REGISTRY_REL_PATH].decode("utf-8")
            self.assertEqual(reg_text.count("val gboardYandexT9Patch = gboardPublicResourcePatch("), 1)
            self.assertIn('featureId = "yandex_t9"', reg_text)
            self.assertIn('name = "Yandex T9 Prediction"', reg_text)
            public_blocks = [
                block
                for block in reg_text.split('@Suppress("unused")')
                if re.search(r"val\s+gboard[A-Za-z0-9]+Patch\s*=\s*gboardPublicResourcePatch\(", block)
            ]
            for block in public_blocks:
                self.assertEqual(
                    len(re.findall(r"compatibleWith\s*\(\s*COMPATIBILITY_GBOARD\s*\)", block)),
                    1,
                )

            # 5. gboard-port-product-catalog.json & sha256 & 237 authoritative bindings invariant
            catalog_bytes = snap1["patches/src/main/resources/gboard/gboard-port-product-catalog.json"]
            catalog = json.loads(catalog_bytes.decode("utf-8"))
            feature_ids = [f["feature_id"] for f in catalog["features"]]
            self.assertEqual(feature_ids, sorted(feature_ids))
            self.assertEqual(len(feature_ids), len(public_blocks))
            idx = feature_ids.index("yandex_t9")
            self.assertEqual(feature_ids[idx - 1], "web_clipboard")
            self.assertEqual(feature_ids[idx + 1], "zhuyin_bottom_row_key_sizes")

            yandex = catalog["features"][idx]
            self.assertEqual(yandex["public_patch_name"], "Yandex T9 Prediction")
            self.assertEqual(yandex["feature_marker"], "dev.jason.gboardpatches.feature.yandex_t9")
            self.assertEqual(yandex["migration_scope"], "version-sensitive")
            self.assertEqual(yandex["consumer_files"], sorted(yandex["consumer_files"]))
            self.assertIn(apply_overlay.REGISTRY_REL_PATH, yandex["consumer_files"])
            self.assertIn(apply_overlay.CATALOG_ASSET_PATCH_RES_REL, yandex["consumer_files"])
            for consumer in yandex["consumer_files"]:
                self.assertTrue(
                    (upstream / consumer).is_file(),
                    f"Declared consumer_file missing in overlaid upstream: {consumer}",
                )

            bindings_profile = json.loads(
                (upstream / "patches/src/main/resources/gboard/gboard-version-bindings.json").read_text(
                    encoding="utf-8"
                )
            )
            authoritative_keys = set(bindings_profile["bindings"].keys())
            contrib = yandex["contributions"][0]
            self.assertEqual(contrib["contribution_id"], "yandex_t9.lifecycle")
            self.assertEqual(contrib["anchor_family_id"], "dedicated_bytecode")
            self.assertEqual(contrib["phase"], "dedicated")
            self.assertEqual(contrib["order"], 1950)
            self.assertTrue(set(contrib["required_bindings"]).issubset(authoritative_keys))
            self.assertIn("swipe_dismiss_header_dispatch", contrib["required_bindings"])
            self.assertIn("YANDEX_T9_RUNTIME_INTERCEPT_HEADER_TOUCH", contrib["runtime_calls"])
            self.assertEqual(
                contrib["runtime_calls"],
                sorted(name for name, _ in apply_overlay.RUNTIME_CALL_ENTRIES),
            )

            expected_digest = hashlib.sha256(
                catalog_bytes.decode("utf-8").lstrip("\ufeff").replace("\r\n", "\n").encode("utf-8")
            ).hexdigest()
            self.assertEqual(
                snap1["patches/src/main/resources/gboard/gboard-port-product-catalog.sha256"]
                .decode("utf-8")
                .strip(),
                expected_digest,
            )

            # 6. GboardPortProductCatalogContractTest.kt
            contract_text = snap1[
                "patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardPortProductCatalogContractTest.kt"
            ].decode("utf-8")
            self.assertEqual(contract_text.count('"yandex_t9" to "version-sensitive"'), 1)

            # 7. GboardPatchesSettingsFeatureRegistry.java preserves upstream ordering
            settings_text = snap1[
                "extensions/extension/src/main/java/dev/jason/gboardpatches/extension/settings/GboardPatchesSettingsFeatureRegistry.java"
            ].decode("utf-8")
            self.assertEqual(settings_text.count(apply_overlay.SETTINGS_FEATURE_IMPORT), 1)
            self.assertEqual(settings_text.count(apply_overlay.SETTINGS_FEATURE_INSTANCE), 1)
            ordered_upstream = [
                "new GboardAiVoiceSettingsGroupFeature(context)",
                "new GboardLanguageModelSettingsFeature(context)",
                "new GboardKeyboardToolsSettingsGroupFeature(context)",
                "new GboardKeyboardLayoutSettingsGroupFeature(context)",
                "new GboardClipboardSettingsFeature()",
                "new GboardMoreSettingsGroupFeature(context)",
            ]
            positions = [settings_text.index(item) for item in ordered_upstream]
            self.assertEqual(positions, sorted(positions))

            # 8. patches-bundle.json
            bundle = json.loads(snap1["patches-bundle.json"].decode("utf-8"))
            self.assertEqual(bundle["version"], "5.1.1")
            self.assertEqual(
                bundle["download_url"],
                "https://github.com/demo/BetterGBoard/releases/download/v5.1.1/patches-5.1.1.mpp",
            )
            self.assertEqual(bundle["signature_download_url"], "")
            self.assertEqual(bundle["description"].count(apply_overlay.BUNDLE_HEADER_MARKER), 1)
            self.assertIn("Backup & Restore", bundle["description"])


if __name__ == "__main__":
    unittest.main()
