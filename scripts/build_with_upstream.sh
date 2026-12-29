#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

UPSTREAM_REPO="https://github.com/jasonwu1994/Gboard-patches.git"
UPSTREAM_TAG=""
UPSTREAM_DIR=""
WORK_DIR="${REPO_ROOT}/build/upstream"
OUTPUT_DIR="${REPO_ROOT}/build/dist"
REPO_SLUG="${GITHUB_REPOSITORY:-}"
VERSION_OVERRIDE=""
RELEASE_TAG=""
SKIP_GRADLE=0

usage() {
    cat <<'EOF'
Usage: scripts/build_with_upstream.sh [OPTIONS]

Options:
  --upstream-tag <tag>         Clone this tag from jasonwu1994/Gboard-patches (e.g. v5.1.1)
  --upstream-dir <dir>         Use an existing upstream checkout instead of cloning
  --upstream-repo <url>        Upstream Git URL (default: https://github.com/jasonwu1994/Gboard-patches.git)
  --repo-slug <owner/repo>     GitHub repository slug for patches-bundle.json & Morphe metadata
  --version-override <ver>     Optional version override for gradle.properties & patches-bundle.json
  --release-tag <tag>          Optional GitHub Release tag (default: v<version>)
  --work-dir <dir>             Clone working directory when using --upstream-tag (default: build/upstream)
  --output-dir <dir>           Output directory for .mpp, patches-bundle.json, patches-list.json (default: build/dist)
  --skip-gradle                Apply overlay only; skip ./gradlew build (for dry runs without JDK)
  -h, --help                   Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --upstream-tag)
            UPSTREAM_TAG="$2"
            shift 2
            ;;
        --upstream-dir)
            UPSTREAM_DIR="$2"
            shift 2
            ;;
        --upstream-repo)
            UPSTREAM_REPO="$2"
            shift 2
            ;;
        --repo-slug)
            REPO_SLUG="$2"
            shift 2
            ;;
        --version-override)
            VERSION_OVERRIDE="$2"
            shift 2
            ;;
        --release-tag)
            RELEASE_TAG="$2"
            shift 2
            ;;
        --work-dir)
            WORK_DIR="$2"
            shift 2
            ;;
        --output-dir)
            OUTPUT_DIR="$2"
            shift 2
            ;;
        --skip-gradle)
            SKIP_GRADLE=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

if [[ -z "${UPSTREAM_DIR}" && -z "${UPSTREAM_TAG}" ]]; then
    echo "Error: either --upstream-tag or --upstream-dir is required." >&2
    exit 2
fi

if [[ -z "${REPO_SLUG}" ]]; then
    echo "Error: --repo-slug (or GITHUB_REPOSITORY env var) is required." >&2
    exit 2
fi

if [[ -z "${UPSTREAM_DIR}" ]]; then
    rm -rf "${WORK_DIR}"
    mkdir -p "$(dirname "${WORK_DIR}")"
    echo "Cloning ${UPSTREAM_REPO} at tag ${UPSTREAM_TAG} into ${WORK_DIR}..."
    git clone --depth 1 --branch "${UPSTREAM_TAG}" "${UPSTREAM_REPO}" "${WORK_DIR}"
    UPSTREAM_DIR="${WORK_DIR}"
fi

APPLY_ARGS=(
    --upstream-dir "${UPSTREAM_DIR}"
    --overlay-dir "${REPO_ROOT}/overlay"
    --repo-slug "${REPO_SLUG}"
)
if [[ -n "${VERSION_OVERRIDE}" ]]; then
    APPLY_ARGS+=(--version-override "${VERSION_OVERRIDE}")
fi
if [[ -n "${RELEASE_TAG}" ]]; then
    APPLY_ARGS+=(--release-tag "${RELEASE_TAG}")
fi
if [[ -n "${UPSTREAM_TAG}" ]]; then
    APPLY_ARGS+=(--upstream-tag "${UPSTREAM_TAG}")
fi

python3 "${REPO_ROOT}/scripts/apply_overlay.py" "${APPLY_ARGS[@]}"

mkdir -p "${OUTPUT_DIR}"

if [[ "${SKIP_GRADLE}" -eq 1 ]]; then
    cp "${UPSTREAM_DIR}/patches-bundle.json" "${OUTPUT_DIR}/patches-bundle.json"
    echo "Skipped Gradle build (--skip-gradle). Prepared overlay at ${UPSTREAM_DIR}."
    exit 0
fi

chmod +x "${UPSTREAM_DIR}/gradlew"
GRADLE_TMP_DIR="$(cd "$(mktemp -d)" && pwd)"
trap 'rm -rf "${GRADLE_TMP_DIR}"' EXIT
GRADLE_LOG="${GRADLE_TMP_DIR}/gradle.log"

run_gradle_with_log() {
    local init_script="${1:-}"
    (
        cd "${UPSTREAM_DIR}" || exit $?
        if [[ -n "${init_script}" ]]; then
            ./gradlew --init-script "${init_script}" test :patches:buildAndroid generatePatchesList
        else
            ./gradlew test :patches:buildAndroid generatePatchesList
        fi
    ) 2>&1 | tee "${GRADLE_LOG}"
}

gradle_status=0
run_gradle_with_log || gradle_status=$?
if [[ "${gradle_status}" -ne 0 ]]; then
    if grep -Eq 'MavenArtifactFetcher|MavenDependencyResolver' "${GRADLE_LOG}"; then
        ROBOLECTRIC_MIRROR_URL="https://maven-central.storage-download.googleapis.com/maven2/"
        ROBOLECTRIC_INIT_SCRIPT="${GRADLE_TMP_DIR}/robolectric-mirror.init.gradle"
        cat > "${ROBOLECTRIC_INIT_SCRIPT}" <<GRADLE
allprojects {
    tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
        systemProperty("robolectric.dependency.repo.url", "${ROBOLECTRIC_MIRROR_URL}")
        systemProperty("robolectric.dependency.repo.id", "google-maven-central")
    }
}
GRADLE
        echo "Robolectric dependency fetch failed against default Maven Central; retrying with ${ROBOLECTRIC_MIRROR_URL}..." >&2
        run_gradle_with_log "${ROBOLECTRIC_INIT_SCRIPT}"
    else
        exit "${gradle_status}"
    fi
fi

cp "${UPSTREAM_DIR}/patches-bundle.json" "${OUTPUT_DIR}/patches-bundle.json"
cp "${UPSTREAM_DIR}/patches-list.json" "${OUTPUT_DIR}/patches-list.json"

shopt -s nullglob
MPP_FILES=()
for candidate in "${UPSTREAM_DIR}"/patches/build/libs/patches-*.mpp; do
    base="$(basename "${candidate}")"
    if [[ "${base}" == *sources* || "${base}" == *javadoc* ]]; then
        continue
    fi
    MPP_FILES+=("${candidate}")
    cp "${candidate}" "${OUTPUT_DIR}/${base}"
done
shopt -u nullglob

if [[ "${#MPP_FILES[@]}" -eq 0 ]]; then
    echo "Error: no built patches-*.mpp artifact found under ${UPSTREAM_DIR}/patches/build/libs/" >&2
    exit 1
fi

echo "Build complete. Artifacts copied to ${OUTPUT_DIR}:"
ls -lh "${OUTPUT_DIR}"
