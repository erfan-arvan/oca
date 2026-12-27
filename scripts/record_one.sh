#!/usr/bin/env bash
# Records E2E cases with real LLM calls: the answers go to src/test/cassettes/, the results to
# src/test/resources/daikonpp-pipeline/<case>/expected/. A case is run exactly as PipelineE2ETest
# replays it: with its config.json, and without the DP_* settings of the shell.
# Prompts that already have an answer for the same model and settings are not sent again.
#
# Usage: ./scripts/record_one.sh <case> [<case> ...]     e.g. 00-baseline
# Needs OPENAI_API_KEY. To record all cases, use ./scripts/record_all.sh
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo "Usage: $0 <case> [<case> ...]   (e.g., 00-baseline)"
  exit 1
fi
if [[ -z "${OPENAI_API_KEY:-}" ]]; then
  echo "ERROR: Set OPENAI_API_KEY"
  exit 1
fi

cd "$(dirname "${BASH_SOURCE[0]}")/.."
for CASE in "$@"; do
  if [[ ! -d "src/test/resources/daikonpp-pipeline/$CASE/input" ]]; then
    echo "ERROR: No input folder for case: $CASE"
    exit 2
  fi
done

CASES="$(IFS=,; echo "$*")"
./gradlew recordE2e "-Pcases=$CASES"
echo "Recorded $CASES. Review the changes with git diff, then replay with ./gradlew e2e"
