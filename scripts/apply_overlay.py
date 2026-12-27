#!/usr/bin/env python3
"""Deterministic, idempotent integrator applying BetterGBoard's overlay onto upstream Gboard-patches."""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import re
import shutil
import sys
from pathlib import Path

YANDEX_T9_FEATURE_ID = "yandex_t9"
YANDEX_T9_PATCH_NAME = "Yandex T9 Prediction"
YANDEX_T9_FEATURE_MARKER = "dev.jason.gboardpatches.feature.yandex_t9"
YANDEX_T9_EXTENSION_PROJECT = ":extensions:yandex-t9"
YANDEX_T9_SYNC_TASK_LINE = '    project(":extensions:yandex-t9").tasks.named("syncExtension"),'

RUNTIME_CALL_ENTRIES: list[tuple[str, str]] = [
    (
        "YANDEX_T9_RUNTIME_ON_INPUT_VIEW_STARTED",
        "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        "->onInputViewStarted(Ljava/lang/Object;Landroid/view/View;Landroid/view/inputmethod/EditorInfo;Z)V",
    ),
    (
        "YANDEX_T9_RUNTIME_ON_SELECTION_UPDATED",
        "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        "->onSelectionUpdated(Ljava/lang/Object;Landroid/view/View;II)V",
    ),
    (
        "YANDEX_T9_RUNTIME_ON_FINISH_INPUT_VIEW",
        "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        "->onFinishInputView()V",
    ),
    (
        "YANDEX_T9_RUNTIME_ON_INPUT_WINDOW_HIDDEN",
        "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        "->onInputWindowHidden()V",
    ),
    (
        "YANDEX_T9_RUNTIME_INTERCEPT_SOFT_KEYBOARD_TOUCH",
        "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        "->interceptSoftKeyboardTouch(Landroid/view/View;Landroid/view/MotionEvent;)Z",
    ),
    (
        "YANDEX_T9_RUNTIME_INTERCEPT_HEADER_TOUCH",
        "Ldev/jason/gboardpatches/extension/yandext9/GboardYandexT9LifecycleRuntime;"
        "->interceptHeaderTouch(Landroid/view/View;Landroid/view/MotionEvent;)Z",
    ),
]

REQUIRED_BINDINGS: list[str] = [
    "calculator_hidden",
    "calculator_input_start",
    "calculator_input_view",
    "calculator_selection",
    "clipboard_select_all_touch",
    "editing_ap_onfinishinputview",
    "swipe_dismiss_header_dispatch",
]

CANONICAL_FEATURE_KT_FILES: list[str] = [
    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9/GboardYandexT9ExtensionPatch.kt",
    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9/GboardYandexT9FeatureMarkerPatch.kt",
    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9/GboardYandexT9LifecyclePatch.kt",
    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9/GboardYandexT9ManifestPatch.kt",
]

REGISTRY_REL_PATH = (
    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardPatchRegistry.kt"
)
CATALOG_ASSET_SRC_REL = (
    "extensions/yandex-t9/src/main/assets/yandex_t9/assets-catalog.json"
)
CATALOG_ASSET_PATCH_RES_REL = (
    "patches/src/main/resources/yandex-t9-assets/assets-catalog.json"
)

PATCH_REGISTRY_IMPORTS: list[str] = [
    "import dev.jason.gboardpatches.patches.gboard.features.yandext9.gboardYandexT9FeatureMarkerPatch",
    "import dev.jason.gboardpatches.patches.gboard.features.yandext9.gboardYandexT9LifecyclePatch",
    "import dev.jason.gboardpatches.patches.gboard.features.yandext9.gboardYandexT9ManifestPatch",
]

PATCH_REGISTRY_DECLARATION = '''@Suppress("unused")
val gboardYandexT9Patch = gboardPublicResourcePatch(
    featureId = "yandex_t9",
    name = "Yandex T9 Prediction",
    description = "Офлайн-предикт, автозамена, свайпы, автоисправление раскладки (multi_autocc) и опциональный нейрокорректор пунктуации на движке Яндекс Клавиатуры.\\n" +
        "Offline Yandex T9 predictions, autocorrect, swipe typing, cross-layout correction (multi_autocc), and optional GGUF neurocorrect.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_GBOARD)

    dependsOn(
        gboardPatchesSettingsPatch,
        gboardYandexT9FeatureMarkerPatch,
        gboardYandexT9ManifestPatch,
        gboardYandexT9LifecyclePatch,
    )
}
'''

SETTINGS_FEATURE_IMPORT = (
    "import dev.jason.gboardpatches.extension.yandext9.GboardYandexT9SettingsFeature;"
)
SETTINGS_FEATURE_INSTANCE = "new GboardYandexT9SettingsFeature(context)"

BUNDLE_HEADER_MARKER = "### BetterGBoard — Yandex T9 Prediction"


def read_text_lf(path: Path) -> str:
    return path.read_text(encoding="utf-8").lstrip("\ufeff").replace("\r\n", "\n")


def write_text_lf(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    normalized = text.lstrip("\ufeff").replace("\r\n", "\n")
    with path.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write(normalized)


def merge_tree_files(src_dir: Path, dst_dir: Path) -> int:
    """Copy all regular files from src_dir into dst_dir without deleting unrelated files."""
    if not src_dir.is_dir():
        return 0
    copied = 0
    for src_file in sorted(src_dir.rglob("*")):
        if src_file.is_dir():
            continue
        rel = src_file.relative_to(src_dir)
        dst_file = dst_dir / rel
        dst_file.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src_file, dst_file)
        copied += 1
    return copied


def copy_overlay_files(overlay_dir: Path, upstream_dir: Path) -> None:
    yandex_ext_src = overlay_dir / "extensions" / "yandex-t9"
    yandex_ext_dst = upstream_dir / "extensions" / "yandex-t9"
    if yandex_ext_src.is_dir():
        if yandex_ext_dst.exists():
            shutil.rmtree(yandex_ext_dst)
        shutil.copytree(yandex_ext_src, yandex_ext_dst)

    merge_tree_files(
        overlay_dir / "extensions" / "extension",
        upstream_dir / "extensions" / "extension",
    )
    merge_tree_files(
        overlay_dir / "patches",
        upstream_dir / "patches",
    )

    catalog_src = overlay_dir / CATALOG_ASSET_SRC_REL
    if catalog_src.is_file():
        catalog_patch_dst = upstream_dir / CATALOG_ASSET_PATCH_RES_REL
        catalog_patch_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(catalog_src, catalog_patch_dst)


def patch_settings_gradle(upstream_dir: Path) -> None:
    settings_path = upstream_dir / "settings.gradle.kts"
    if not settings_path.is_file():
        return
    content = read_text_lf(settings_path)
    # app.morphe.patches automatically discovers extensions/* subdirectories.
    # Only touch settings.gradle.kts if upstream switches to explicit include(":extensions:calculator").
    if '":extensions:calculator"' in content and f'"{YANDEX_T9_EXTENSION_PROJECT}"' not in content:
        updated = content.replace(
            '":extensions:calculator"',
            f'":extensions:calculator", "{YANDEX_T9_EXTENSION_PROJECT}"',
            1,
        )
        write_text_lf(settings_path, updated)


def patch_patches_build_gradle(upstream_dir: Path, repo_slug: str) -> None:
    build_path = upstream_dir / "patches" / "build.gradle.kts"
    content = read_text_lf(build_path)

    if YANDEX_T9_EXTENSION_PROJECT not in content:
        pattern = re.compile(
            r'(val\s+syncExtensionTasks\s*=\s*listOf\s*\(\n)(.*?)(\n\))',
            re.DOTALL,
        )
        match = pattern.search(content)
        if not match:
            raise RuntimeError(f"Could not locate syncExtensionTasks in {build_path}")
        body = match.group(2)
        if not body.rstrip().endswith(","):
            body = body.rstrip() + ","
        new_body = body + "\n" + YANDEX_T9_SYNC_TASK_LINE
        content = content[: match.start()] + match.group(1) + new_body + match.group(3) + content[match.end() :]

    repo_url = f"https://github.com/{repo_slug}"
    about_block = (
        "patches {\n"
        "    about {\n"
        '        name = "BetterGBoard Patches"\n'
        '        description = "Morphe patches for Gboard with Yandex T9 Prediction & Neurocorrect."\n'
        f'        source = "{repo_url}"\n'
        '        author = "BetterGBoard (upstream: Jason Wu)"\n'
        f'        contact = "{repo_url}/issues"\n'
        f'        website = "{repo_url}"\n'
        '        license = "GPLv3"\n'
        "    }\n"
        "}"
    )
    about_pattern = re.compile(r"patches\s*\{\s*about\s*\{.*?\}\s*\}", re.DOTALL)
    if not about_pattern.search(content):
        raise RuntimeError(f"Could not locate patches {{ about {{ ... }} }} block in {build_path}")
    content = about_pattern.sub(lambda _: about_block, content, count=1)

    write_text_lf(build_path, content)


def patch_runtime_abi(upstream_dir: Path) -> None:
    abi_path = (
        upstream_dir
        / "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/runtimeabi/RuntimeAbi.kt"
    )
    content = read_text_lf(abi_path)

    enum_pattern = re.compile(
        r"(internal\s+enum\s+class\s+RuntimeCallId\s*\([^)]*\)\s*\{\n)(.*?)(\n\})",
        re.DOTALL,
    )
    match = enum_pattern.search(content)
    if not match:
        raise RuntimeError(f"Could not locate RuntimeCallId enum in {abi_path}")

    body = match.group(2)
    updated_body = body
    missing_lines = []
    for name, abi in RUNTIME_CALL_ENTRIES:
        entry_pattern = re.compile(
            rf'(^[ \t]*{re.escape(name)}\s*\(\s*")([^"]*)("\s*\)\s*,?)',
            re.MULTILINE,
        )
        if entry_pattern.search(updated_body):
            updated_body = entry_pattern.sub(
                lambda m, target=abi: f"{m.group(1)}{target}{m.group(3)}",
                updated_body,
                count=1,
            )
            continue
        missing_lines.append(f'    {name}("{abi}"),')

    if missing_lines:
        stripped = updated_body.rstrip()
        if stripped and not stripped.endswith(","):
            stripped += ","
        updated_body = stripped + "\n" + "\n".join(missing_lines)

    if updated_body != body:
        content = content[: match.start()] + match.group(1) + updated_body + match.group(3) + content[match.end() :]
        write_text_lf(abi_path, content)


def patch_gboard_patch_registry(upstream_dir: Path) -> None:
    registry_path = upstream_dir / REGISTRY_REL_PATH
    content = read_text_lf(registry_path)

    missing_imports = [imp for imp in PATCH_REGISTRY_IMPORTS if imp not in content]
    if missing_imports:
        import_matches = list(re.finditer(r"^import\s+[^\n]+$", content, re.MULTILINE))
        if not import_matches:
            raise RuntimeError(f"Could not locate import statements in {registry_path}")
        insert_pos = import_matches[-1].end()
        content = (
            content[:insert_pos]
            + "\n"
            + "\n".join(missing_imports)
            + content[insert_pos:]
        )

    if "val gboardYandexT9Patch =" not in content:
        anchor = "object GboardPublishedPatchCatalog {"
        idx = content.find(anchor)
        if idx < 0:
            raise RuntimeError(f"Could not locate '{anchor}' in {registry_path}")
        content = content[:idx] + PATCH_REGISTRY_DECLARATION + "\n" + content[idx:]

    reg_pattern = re.compile(
        r"(val\s+morpheRegistrations\s*:\s*Set<Patch>\s*=\s*linkedSetOf\s*\(\n)(.*?)(\n\s*\)\.filterTo)",
        re.DOTALL,
    )
    reg_match = reg_pattern.search(content)
    if not reg_match:
        raise RuntimeError(f"Could not locate morpheRegistrations in {registry_path}")
    reg_body = reg_match.group(2)
    if "gboardYandexT9Patch" not in reg_body:
        stripped = reg_body.rstrip()
        if stripped and not stripped.endswith(","):
            stripped += ","
        new_reg_body = stripped + "\n        gboardYandexT9Patch,"
        content = (
            content[: reg_match.start()]
            + reg_match.group(1)
            + new_reg_body
            + reg_match.group(3)
            + content[reg_match.end() :]
        )

    write_text_lf(registry_path, content)


def patch_product_catalog(upstream_dir: Path) -> str:
    catalog_path = upstream_dir / "patches/src/main/resources/gboard/gboard-port-product-catalog.json"
    digest_path = upstream_dir / "patches/src/main/resources/gboard/gboard-port-product-catalog.sha256"

    catalog = json.loads(read_text_lf(catalog_path))
    binding_contracts = catalog.get("binding_contracts", {})
    missing_bindings = [b for b in REQUIRED_BINDINGS if b not in binding_contracts]
    if missing_bindings:
        raise RuntimeError(
            f"Upstream catalog is missing required bindings for yandex_t9: {missing_bindings}"
        )

    feature_kt_dir = (
        upstream_dir
        / "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/yandext9"
    )
    discovered_kt = []
    if feature_kt_dir.is_dir():
        discovered_kt = [
            p.relative_to(upstream_dir).as_posix()
            for p in sorted(feature_kt_dir.glob("*.kt"))
            if p.is_file()
        ]
    kt_consumers = discovered_kt if discovered_kt else list(CANONICAL_FEATURE_KT_FILES)
    consumer_files = set(kt_consumers)
    consumer_files.add(REGISTRY_REL_PATH)
    if (upstream_dir / CATALOG_ASSET_PATCH_RES_REL).is_file():
        consumer_files.add(CATALOG_ASSET_PATCH_RES_REL)

    yandex_feature = {
        "feature_id": YANDEX_T9_FEATURE_ID,
        "public_patch_name": YANDEX_T9_PATCH_NAME,
        "feature_marker": YANDEX_T9_FEATURE_MARKER,
        "target_family_ids": [
            "yandext9.lifecycle",
        ],
        "migration_scope": "version-sensitive",
        "consumer_files": sorted(consumer_files),
        "contributions": [
            {
                "contribution_id": "yandex_t9.lifecycle",
                "anchor_family_id": "dedicated_bytecode",
                "phase": "dedicated",
                "order": 1950,
                "required_bindings": sorted(REQUIRED_BINDINGS),
                "runtime_calls": sorted(name for name, _ in RUNTIME_CALL_ENTRIES),
            }
        ],
    }

    features = [f for f in catalog["features"] if f.get("feature_id") != YANDEX_T9_FEATURE_ID]
    features.append(yandex_feature)
    features.sort(key=lambda item: item["feature_id"])
    catalog["features"] = features

    rendered = json.dumps(catalog, indent=2, ensure_ascii=False) + "\n"
    write_text_lf(catalog_path, rendered)

    normalized_bytes = rendered.lstrip("\ufeff").replace("\r\n", "\n").encode("utf-8")
    digest = hashlib.sha256(normalized_bytes).hexdigest()
    write_text_lf(digest_path, digest + "\n")
    return digest


def patch_catalog_contract_test(upstream_dir: Path) -> None:
    test_path = (
        upstream_dir
        / "patches/src/test/kotlin/dev/jason/gboardpatches/patches/gboard/registry/GboardPortProductCatalogContractTest.kt"
    )
    if not test_path.is_file():
        return
    content = read_text_lf(test_path)

    scope_pattern = re.compile(
        r"(val\s+EXPECTED_MIGRATION_SCOPES\s*=\s*mapOf\s*\(\n)(.*?)(\n\s*\))",
        re.DOTALL,
    )
    match = scope_pattern.search(content)
    if not match:
        raise RuntimeError(f"Could not locate EXPECTED_MIGRATION_SCOPES in {test_path}")

    body = match.group(2)
    entry_line = '            "yandex_t9" to "version-sensitive",'
    if '"yandex_t9"' not in body:
        zhuyin_anchor = '            "zhuyin_bottom_row_key_sizes"'
        idx = body.find(zhuyin_anchor)
        if idx >= 0:
            new_body = body[:idx] + entry_line + "\n" + body[idx:]
        else:
            stripped = body.rstrip()
            if stripped and not stripped.endswith(","):
                stripped += ","
            new_body = stripped + "\n" + entry_line
        content = content[: match.start()] + match.group(1) + new_body + match.group(3) + content[match.end() :]
        write_text_lf(test_path, content)


def patch_settings_feature_registry(upstream_dir: Path) -> None:
    reg_path = (
        upstream_dir
        / "extensions/extension/src/main/java/dev/jason/gboardpatches/extension/settings/GboardPatchesSettingsFeatureRegistry.java"
    )
    content = read_text_lf(reg_path)

    if SETTINGS_FEATURE_IMPORT not in content:
        import_matches = list(re.finditer(r"^import\s+[^\n]+;$", content, re.MULTILINE))
        if not import_matches:
            raise RuntimeError(f"Could not locate imports in {reg_path}")
        insert_pos = import_matches[-1].end()
        content = content[:insert_pos] + "\n" + SETTINGS_FEATURE_IMPORT + content[insert_pos:]

    if SETTINGS_FEATURE_INSTANCE not in content:
        list_pattern = re.compile(
            r"(allFeatures\s*\(\s*Context\s+context\s*\)\s*\{.*?Arrays\.asList\s*\(\n)(.*?)(\)\)\s*;)",
            re.DOTALL,
        )
        match = list_pattern.search(content)
        if not match:
            raise RuntimeError(f"Could not locate allFeatures Arrays.asList in {reg_path}")
        body = match.group(2)
        lang_anchor = "new GboardLanguageModelSettingsFeature(context),"
        if lang_anchor in body:
            new_body = body.replace(
                lang_anchor,
                lang_anchor + f"\n                {SETTINGS_FEATURE_INSTANCE},",
                1,
            )
        else:
            stripped = body.rstrip()
            if stripped and not stripped.endswith(","):
                stripped += ","
            new_body = stripped + f"\n                {SETTINGS_FEATURE_INSTANCE}"
        content = content[: match.start()] + match.group(1) + new_body + match.group(3) + content[match.end() :]

    write_text_lf(reg_path, content)


def update_gradle_properties_version(upstream_dir: Path, version_override: str | None) -> str:
    props_path = upstream_dir / "gradle.properties"
    content = read_text_lf(props_path)
    pattern = re.compile(r"(?m)^(\s*version\s*=\s*)([^\r\n#]+?)(\s*)$")
    match = pattern.search(content)
    if not match:
        raise RuntimeError(f"Could not locate version property in {props_path}")

    current_version = match.group(2).strip()
    if version_override:
        effective_version = version_override.strip()
        if effective_version != current_version:
            content = pattern.sub(
                lambda m: f"{m.group(1)}{effective_version}{m.group(3)}",
                content,
                count=1,
            )
            write_text_lf(props_path, content)
        return effective_version
    return current_version


def build_bundle_description(existing_description: str, upstream_tag: str | None) -> str:
    cleaned = existing_description.strip()
    if cleaned.startswith(BUNDLE_HEADER_MARKER):
        return cleaned

    header_lines = [
        BUNDLE_HEADER_MARKER,
        "",
        "* **BetterGBoard:** Includes **Yandex T9 Prediction** (offline C++ T9, autocorrect, swipe typing, RU+EN `multi_autocc`, 85+ downloadable dictionaries, and optional `neurocorrect` GGUF punctuation/grammar corrector).",
    ]
    if upstream_tag:
        header_lines.append(
            f"* **Upstream base:** `jasonwu1994/Gboard-patches` `{upstream_tag}`."
        )
    header = "\n".join(header_lines)
    if not cleaned:
        return header
    return header + "\n\n---\n\n" + cleaned


def update_patches_bundle(
    upstream_dir: Path,
    repo_slug: str,
    effective_version: str,
    release_tag: str,
    upstream_tag: str | None,
    created_at_override: str | None,
) -> None:
    bundle_path = upstream_dir / "patches-bundle.json"
    existing: dict = {}
    if bundle_path.is_file():
        existing = json.loads(read_text_lf(bundle_path))

    download_url = (
        f"https://github.com/{repo_slug}/releases/download/"
        f"{release_tag}/patches-{effective_version}.mpp"
    )
    description = build_bundle_description(str(existing.get("description", "")), upstream_tag)

    if created_at_override:
        created_at = created_at_override
    elif (
        existing.get("version") == effective_version
        and existing.get("download_url") == download_url
        and existing.get("signature_download_url", "") == ""
        and existing.get("description") == description
        and existing.get("created_at")
    ):
        created_at = str(existing["created_at"])
    else:
        created_at = dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")

    bundle = {
        "created_at": created_at,
        "description": description,
        "download_url": download_url,
        "signature_download_url": "",
        "version": effective_version,
    }
    write_text_lf(bundle_path, json.dumps(bundle, indent=2, ensure_ascii=False) + "\n")


def validate_repo_slug(repo_slug: str) -> str:
    slug = repo_slug.strip().strip("/")
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", slug):
        raise ValueError(f"Invalid --repo-slug (expected 'owner/repo'): {repo_slug!r}")
    return slug


def apply_overlay(
    upstream_dir: Path,
    overlay_dir: Path,
    repo_slug: str,
    version_override: str | None = None,
    release_tag: str | None = None,
    upstream_tag: str | None = None,
    created_at: str | None = None,
) -> dict[str, str]:
    repo_slug = validate_repo_slug(repo_slug)
    upstream_dir = upstream_dir.resolve()
    overlay_dir = overlay_dir.resolve()

    if not upstream_dir.is_dir():
        raise FileNotFoundError(f"Upstream directory does not exist: {upstream_dir}")
    if not overlay_dir.is_dir():
        raise FileNotFoundError(f"Overlay directory does not exist: {overlay_dir}")

    copy_overlay_files(overlay_dir, upstream_dir)
    patch_settings_gradle(upstream_dir)
    patch_patches_build_gradle(upstream_dir, repo_slug)
    patch_runtime_abi(upstream_dir)
    patch_gboard_patch_registry(upstream_dir)
    catalog_sha256 = patch_product_catalog(upstream_dir)
    patch_catalog_contract_test(upstream_dir)
    patch_settings_feature_registry(upstream_dir)

    effective_version = update_gradle_properties_version(upstream_dir, version_override)
    effective_tag = release_tag.strip() if release_tag else f"v{effective_version}"
    update_patches_bundle(
        upstream_dir=upstream_dir,
        repo_slug=repo_slug,
        effective_version=effective_version,
        release_tag=effective_tag,
        upstream_tag=upstream_tag,
        created_at_override=created_at,
    )

    return {
        "version": effective_version,
        "release_tag": effective_tag,
        "catalog_sha256": catalog_sha256,
    }


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    default_overlay = Path(__file__).resolve().parent.parent / "overlay"
    parser = argparse.ArgumentParser(
        description="Apply BetterGBoard overlay cleanly and idempotently onto an upstream Gboard-patches checkout."
    )
    parser.add_argument("--upstream-dir", required=True, type=Path, help="Path to upstream Gboard-patches checkout.")
    parser.add_argument("--overlay-dir", default=default_overlay, type=Path, help="Path to BetterGBoard overlay/ dir.")
    parser.add_argument("--repo-slug", required=True, help="GitHub owner/repo slug (e.g. user/BetterGBoard).")
    parser.add_argument("--version-override", default=None, help="Optional Gradle/Morphe patch version override.")
    parser.add_argument("--release-tag", default=None, help="Optional GitHub Release tag (defaults to v<version>).")
    parser.add_argument("--upstream-tag", default=None, help="Optional upstream Gboard-patches release tag for notes.")
    parser.add_argument("--created-at", default=None, help="Optional UTC ISO-8601 timestamp for patches-bundle.json.")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    result = apply_overlay(
        upstream_dir=args.upstream_dir,
        overlay_dir=args.overlay_dir,
        repo_slug=args.repo_slug,
        version_override=args.version_override,
        release_tag=args.release_tag,
        upstream_tag=args.upstream_tag,
        created_at=args.created_at,
    )
    print(
        f"Applied BetterGBoard overlay: version={result['version']} "
        f"tag={result['release_tag']} catalog_sha256={result['catalog_sha256']}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
