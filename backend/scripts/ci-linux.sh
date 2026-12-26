#!/usr/bin/env sh
# Fallback POSIX sh pour les agents Jenkins Linux sans pwsh installe.
# Execute les memes controles CI que les scripts PowerShell equivalents.
set -eu

CMD="${1:-}"
shift || true

case "$CMD" in
  prereqs)
    SKIP_DOCKER="${1:-false}"
    echo "=== Verification des prerequis Linux CI SmartCampus ==="
    echo "[PASS] agent_identity : OS=Linux user=$(id -un) uid=$(id -u)"
    git --version
    JAVA_VER="$(java -version 2>&1 | head -n 1)"
    echo "Java: $JAVA_VER"
    echo "$JAVA_VER" | grep -E 'version "21\.' >/dev/null || { echo "[FAIL] JDK 21 requis" >&2; exit 1; }
    (cd backend/demo && chmod +x ./mvnw && ./mvnw -version | head -n 1)
    if [ "$SKIP_DOCKER" != "true" ]; then
      docker version --format 'client={{.Client.Version}} server={{.Server.Version}}'
      docker info --format 'os={{.OperatingSystem}} ostype={{.OSType}}'
      docker compose version
    else
      echo "[INFO] Controles Docker ignores (mode PR non fiable)"
    fi
    kubectl version --client 2>/dev/null || echo "[INFO] kubectl absent"
    terraform version 2>/dev/null | head -n 1 || echo "[INFO] terraform binaire absent"
    if [ -f "frontend/package.json" ] || [ -f "package.json" ]; then
      echo "[INFO] Module frontend detecte"
    else
      echo "[INFO] Aucun module frontend Next.js present dans le depot (SC-95 reste ouvert)"
    fi
    ;;

  verify-junit)
    TARGET_DIR="${1:-backend/demo/target}"
    REQUIRE_FAILSAFE="${2:-true}"
    python3 - "$TARGET_DIR" "$REQUIRE_FAILSAFE" <<'PY'
import glob, os, sys, xml.etree.ElementTree as ET, json

target_dir, req_fs = sys.argv[1], sys.argv[2].lower() == "true"

def read_dir(path):
    if not os.path.isdir(path):
        return {"present": False, "files": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0, "classes": []}
    files = sorted(glob.glob(os.path.join(path, "TEST-*.xml")))
    t = f = e = s = 0
    classes = []
    for p in files:
        root = ET.parse(p).getroot()
        t += int(root.attrib.get("tests", 0))
        f += int(root.attrib.get("failures", 0))
        e += int(root.attrib.get("errors", 0))
        s += int(root.attrib.get("skipped", 0))
        classes.append(root.attrib.get("name", ""))
    return {"present": True, "files": len(files), "tests": t, "failures": f, "errors": e, "skipped": s, "classes": classes}

sf = read_dir(os.path.join(target_dir, "surefire-reports"))
fs = read_dir(os.path.join(target_dir, "failsafe-reports"))
overlap = set(sf["classes"]).intersection(fs["classes"])
errs = []
if not sf["present"] or sf["files"] == 0 or sf["tests"] < 1:
    errs.append("Rapports Surefire manquants ou vides")
if req_fs and (not fs["present"] or fs["files"] == 0 or fs["tests"] < 1):
    errs.append("Rapports Failsafe manquants ou vides")
if overlap:
    errs.append(f"Double comptage detecte: {sorted(overlap)}")
if sf["failures"] + fs["failures"] > 0 or sf["errors"] + fs["errors"] > 0:
    errs.append("Suite rouge : echecs ou erreurs detectes")
if sf["skipped"] + fs["skipped"] > 0:
    errs.append("Suite incomplete : tests ignores detectes")

print(f"Surefire={sf['tests']} Failsafe={fs['tests']} Total={sf['tests']+fs['tests']}")
os.makedirs("ci-artifacts", exist_ok=True)
with open("ci-artifacts/junit-summary.json", "w", encoding="utf-8") as fh:
    json.dump({"passed": not errs, "surefire": sf, "failsafe": fs, "errors": errs}, fh, indent=2)
if errs:
    for err in errs:
        print(f"ERROR: {err}", file=sys.stderr)
    sys.exit(1)
PY
    ;;

  build-verify-image)
    IMAGE_NAME="$1"
    VCS_REF="$2"
    BUILD_DATE="$3"
    IMAGE_TAG="sha-${VCS_REF}"
    IMAGE_REF="${IMAGE_NAME}:${IMAGE_TAG}"
    DOCKER_BUILDKIT=1 docker build \
      -f backend/Dockerfile \
      --build-arg "VCS_REF=${VCS_REF}" \
      --build-arg "IMAGE_VERSION=${IMAGE_TAG}" \
      --build-arg "BUILD_DATE=${BUILD_DATE}" \
      -t "${IMAGE_REF}" \
      .
    IMG_ID="$(docker image inspect --format '{{.Id}}' "${IMAGE_REF}")"
    LBL_REV="$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "${IMAGE_REF}")"
    LBL_VER="$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.version"}}' "${IMAGE_REF}")"
    [ "${LBL_REV}" = "${VCS_REF}" ] || { echo "Label revision mismatch" >&2; exit 1; }
    [ "${LBL_VER}" = "${IMAGE_TAG}" ] || { echo "Label version mismatch" >&2; exit 1; }
    echo "[PASS] Image ${IMAGE_REF} (${IMG_ID})"
    ;;

  compose-cleanup)
    PROJECT_NAME="$1"
    ENV_FILE="${2:-}"
    case "$PROJECT_NAME" in
      smartcampus-ci-*) ;;
      *) echo "REFUS DE NETTOYAGE: $PROJECT_NAME" >&2; exit 1 ;;
    esac
    if [ -n "$ENV_FILE" ] && [ -f "$ENV_FILE" ]; then
      docker compose -f compose.yaml -p "$PROJECT_NAME" --env-file "$ENV_FILE" down -v --remove-orphans || true
      rm -f "$ENV_FILE" "${ENV_FILE}.missing-pw.tmp"
    else
      POSTGRES_PASSWORD="cleanup-placeholder" docker compose -f compose.yaml -p "$PROJECT_NAME" down -v --remove-orphans || true
    fi
    ;;

  *)
    echo "Usage: $0 {prereqs|verify-junit|build-verify-image|compose-cleanup} ..." >&2
    exit 2
    ;;
esac
