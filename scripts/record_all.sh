#!/usr/bin/env bash
# Records every E2E case that has an input/ folder. See record_one.sh.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
CASES=()
for d in src/test/resources/daikonpp-pipeline/*/input; do
  CASES+=("$(basename "$(dirname "$d")")")
done
./scripts/record_one.sh "${CASES[@]}"
