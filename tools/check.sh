#!/usr/bin/env bash
set -euo pipefail

# Run the automated checks locally before pushing. Pull request CI runs only the --quick ones.
# Usage:
#   ./tools/check.sh            # run all checks (repo + relay + android)
#   ./tools/check.sh --quick    # fast checks only (repo + l10n + relay, no Gradle)
#   ./tools/check.sh --repo     # repo/l10n/manifest checks only
#   ./tools/check.sh --relay    # relay Node.js tests only
#   ./tools/check.sh --android  # Android unit tests, lint, and debug build only

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

run_repo=false
run_relay=false
run_android=false

if [[ $# -eq 0 ]]; then
    run_repo=true
    run_relay=true
    run_android=true
else
    for arg in "$@"; do
        case "$arg" in
            --quick)
                run_repo=true
                run_relay=true
                ;;
            --repo)
                run_repo=true
                ;;
            --relay)
                run_relay=true
                ;;
            --android)
                run_android=true
                ;;
            -h|--help)
                sed -n '4,11p' "$0" | sed 's/^# \{0,1\}//'
                exit 0
                ;;
            *)
                echo "Unknown option: $arg (use --help)" >&2
                exit 2
                ;;
        esac
    done
fi

if $run_repo; then
    echo "==> Repo, l10n, and AndroidManifest checks"
    python3 tools/ci/check_repo.py
    python3 -m unittest discover -s tools/ci -p "test_*.py" -v
    python3 -m unittest discover -s tools/l10n -p "test_*.py" -v
fi

if $run_relay; then
    echo "==> Push relay tests (node --test)"
    (cd relay && npm test)
fi

if $run_android; then
    echo "==> Android unit tests, lint, and debug build"
    ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --console=plain
fi

echo "==> All requested checks passed."
