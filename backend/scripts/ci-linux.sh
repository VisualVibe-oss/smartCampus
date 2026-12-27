#!/usr/bin/env sh
# Utilitaire POSIX Linux pour la verification des prerequis (exigeant pwsh sur Linux),
# la validation JUnit alignee sur junit-baseline.json et le nettoyage verifie Docker Compose.
# Remarque : l'execution complete sous Linux reste a valider sur un agent Linux reel.
set -eu

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
CMD="${1:-}"
shift || true

case "$CMD" in
  prereqs)
    echo "=== Verification des prerequis Linux CI SmartCampus ==="
    echo "[PASS] agent_identity : OS=Linux user=$(id -un) uid=$(id -u)"
    if ! command -v pwsh >/dev/null 2>&1; then
      echo "[FAIL] pwsh (PowerShell 7+) est obligatoire sur les agents Linux pour executer les scripts CI communs backend/scripts/ci-*.ps1" >&2
      exit 1
    fi
    echo "[PASS] pwsh : $(pwsh --version)"
    git --version
    JAVA_VER="$(java -version 2>&1 | head -n 1)"
    echo "Java: $JAVA_VER"
    echo "$JAVA_VER" | grep -E 'version "21\.' >/dev/null || { echo "[FAIL] JDK 21 requis" >&2; exit 1; }
    (cd backend/demo && chmod +x ./mvnw && ./mvnw -version | head -n 1)
    docker version --format 'client={{.Client.Version}} server={{.Server.Version}}'
    docker info --format 'os={{.OperatingSystem}} ostype={{.OSType}}'
    docker compose version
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
    BASELINE_FILE="${3:-${SCRIPT_DIR}/junit-baseline.json}"
    python3 - "$TARGET_DIR" "$REQUIRE_FAILSAFE" "$BASELINE_FILE" <<'PY'
import glob, json, os, sys, xml.etree.ElementTree as ET

target_dir, req_fs, baseline_path = sys.argv[1], sys.argv[2].lower() == "true", sys.argv[3]

if not os.path.isfile(baseline_path):
    print(f"ERROR: Fichier de reference JUnit introuvable: {baseline_path}", file=sys.stderr)
    sys.exit(1)

with open(baseline_path, "r", encoding="utf-8") as bf:
    baseline = json.load(bf)

min_sf = int(baseline["minSurefireTests"])
min_fs = int(baseline["minFailsafeTests"])
min_total = int(baseline["minTotalTests"])
errs = []

def read_dir(path):
    if not os.path.isdir(path):
        return {"present": False, "files": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0, "classes": []}
    files = sorted(glob.glob(os.path.join(path, "TEST-*.xml")))
    t = f = e = s = 0
    classes = []
    for p in files:
        name = os.path.basename(p)
        try:
            with open(p, "r", encoding="utf-8") as fh:
                raw = fh.read()
            if not raw.strip():
                errs.append(f"Fichier JUnit XML vide: {name}")
                continue
            root = ET.fromstring(raw)
        except Exception as ex:
            errs.append(f"Fichier JUnit XML invalide ({name}): {ex}")
            continue
        if root.tag != "testsuite":
            errs.append(f"Balise racine <testsuite> absente dans {name}")
            continue
        try:
            t += int(root.attrib["tests"])
            f += int(root.attrib["failures"])
            e += int(root.attrib["errors"])
            s += int(root.attrib["skipped"])
        except Exception as ex:
            errs.append(f"Attributs JUnit invalides dans {name}: {ex}")
            continue
        classes.append(root.attrib.get("name", name).strip() or name)
    return {"present": True, "files": len(files), "tests": t, "failures": f, "errors": e, "skipped": s, "classes": classes}

sf = read_dir(os.path.join(target_dir, "surefire-reports"))
fs = read_dir(os.path.join(target_dir, "failsafe-reports"))
overlap = set(sf["classes"]).intersection(fs["classes"])
total = sf["tests"] + fs["tests"]

if not sf["present"] or sf["files"] == 0:
    errs.append("Rapports Surefire manquants")
elif sf["tests"] == 0:
    errs.append("Suite Surefire vide (0 test)")
elif sf["tests"] < min_sf:
    errs.append(f"Regression Surefire sous la reference: {sf['tests']} < {min_sf}")

if req_fs:
    if not fs["present"] or fs["files"] == 0:
        errs.append("Rapports Failsafe manquants")
    elif fs["tests"] == 0:
        errs.append("Suite Failsafe vide (0 test)")
    elif fs["tests"] < min_fs:
        errs.append(f"Regression Failsafe sous la reference: {fs['tests']} < {min_fs}")
    if total < min_total:
        errs.append(f"Regression du total sous la reference: {total} < {min_total}")

if overlap:
    errs.append(f"Double comptage detecte: {sorted(overlap)}")
if len(sf["classes"]) != len(set(sf["classes"])):
    errs.append("Double comptage interne dans Surefire")
if len(fs["classes"]) != len(set(fs["classes"])):
    errs.append("Double comptage interne dans Failsafe")
if sf["failures"] + fs["failures"] > 0 or sf["errors"] + fs["errors"] > 0:
    errs.append("Suite rouge : echecs ou erreurs detectes")
if sf["skipped"] + fs["skipped"] > 0:
    errs.append("Suite incomplete : tests ignores detectes")

print(f"Reference: Surefire>={min_sf} Failsafe>={min_fs} Total>={min_total}")
print(f"Obtenu   : Surefire={sf['tests']} Failsafe={fs['tests']} Total={total}")
os.makedirs("ci-artifacts", exist_ok=True)
with open("ci-artifacts/junit-summary.json", "w", encoding="utf-8") as fh:
    json.dump({"passed": not errs, "baseline": baseline, "surefire": sf, "failsafe": fs, "errors": errs}, fh, indent=2)
if errs:
    for err in errs:
        print(f"ERROR: {err}", file=sys.stderr)
    sys.exit(1)
PY
    ;;

  compose-cleanup)
    PROJECT_NAME="${1:-}"
    ENV_FILE="${2:-}"
    case "$PROJECT_NAME" in
      smartcampus-ci-*) ;;
      *) echo "REFUS DE NETTOYAGE: '$PROJECT_NAME' n'est pas un projet CI ephemere" >&2; exit 1 ;;
    esac

    cleanup_tmp() {
      if [ -n "$ENV_FILE" ]; then
        rm -f "$ENV_FILE" "${ENV_FILE}.missing-pw.tmp"
      fi
    }
    trap cleanup_tmp EXIT

    rc=0
    if [ -n "$ENV_FILE" ] && [ -f "$ENV_FILE" ]; then
      docker compose -f compose.yaml -p "$PROJECT_NAME" --env-file "$ENV_FILE" down -v --remove-orphans || rc=$?
    else
      POSTGRES_PASSWORD="cleanup-placeholder" docker compose -f compose.yaml -p "$PROJECT_NAME" down -v --remove-orphans || rc=$?
    fi

    rem_c="$(docker ps -aq --filter "label=com.docker.compose.project=${PROJECT_NAME}")"
    rem_v="$(docker volume ls -q --filter "label=com.docker.compose.project=${PROJECT_NAME}")"
    rem_n="$(docker network ls -q --filter "label=com.docker.compose.project=${PROJECT_NAME}")"

    if [ "$rc" -ne 0 ] || [ -n "$rem_c" ] || [ -n "$rem_v" ] || [ -n "$rem_n" ]; then
      echo "ERROR: Nettoyage Compose incomplet pour ${PROJECT_NAME} (down_rc=${rc}, containers='${rem_c}', volumes='${rem_v}', networks='${rem_n}')" >&2
      exit 1
    fi
    echo "[PASS] Nettoyage Compose verifie pour ${PROJECT_NAME}"
    ;;

  *)
    echo "Usage: $0 {prereqs|verify-junit|compose-cleanup} ..." >&2
    exit 2
    ;;
esac
