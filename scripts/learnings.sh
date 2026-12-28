#!/usr/bin/env bash
# Save what the bot has learned to a file, or put it back into a new installation.
# Usage: scripts/learnings.sh export learnings.json [memory-id]
#        scripts/learnings.sh import learnings.json
# Import only once, also if it stops halfway: what is restored already would be added again.
# The memory id defaults to the memory of the installed stack.
set -euo pipefail
export AWS_REGION="${REGION:-eu-west-1}"
ACTION="${1:-}"; FILE="${2:-}"
if [[ ! "$ACTION" =~ ^(export|import)$ || -z "$FILE" ]]; then sed -n '2,6s/^# //p' "$0" >&2; exit 2; fi
MEMORY_ID="${3:-$(aws cloudformation describe-stacks --stack-name "${PREFIX:-slack-agentcore}-app" \
  --query "Stacks[0].Outputs[?OutputKey=='MemoryId'].OutputValue" --output text)}"

if [ "$ACTION" = export ]; then
  if [ -e "$FILE" ]; then echo "$FILE exists already, not overwriting it." >&2; exit 1; fi
  # --namespace-path includes everything below /learnings/. --namespace may match that exact name only.
  DATA=$(aws bedrock-agentcore list-memory-records --memory-id "$MEMORY_ID" --namespace-path /learnings/ --output json)
  COUNT=$(python3 -c 'import json,sys; print(len(json.load(sys.stdin)["memoryRecordSummaries"]))' <<< "$DATA")
  if [ "$COUNT" = 0 ]; then echo "No learnings found in $MEMORY_ID, nothing saved." >&2; exit 1; fi
  printf '%s\n' "$DATA" > "$FILE"
  echo "$COUNT learnings saved to $FILE"
  exit
fi

STRATEGY_ID=$(aws bedrock-agentcore-control get-memory --memory-id "$MEMORY_ID" \
  --query 'memory.strategies[0].strategyId' --output text)
MEMORY_ID="$MEMORY_ID" STRATEGY_ID="$STRATEGY_ID" python3 - "$FILE" <<'PY'
import json, os, subprocess, sys

records = [
    {
        "requestIdentifier": r["memoryRecordId"],
        "namespaces": r["namespaces"],
        "content": {"text": r["content"]["text"]},
        "timestamp": r["createdAt"],
        "memoryStrategyId": os.environ["STRATEGY_ID"],
    }
    for r in json.load(open(sys.argv[1]))["memoryRecordSummaries"]
]
failed = []
for i in range(0, len(records), 50):
    out = subprocess.run(
        ["aws", "bedrock-agentcore", "batch-create-memory-records", "--memory-id", os.environ["MEMORY_ID"],
         "--records", json.dumps(records[i:i + 50]), "--output", "json"],
        check=True, stdout=subprocess.PIPE).stdout
    failed += json.loads(out).get("failedRecords", [])
print(len(records) - len(failed), "of", len(records), "learnings restored")
if failed:
    sys.exit("Not restored: " + json.dumps(failed, indent=2))
PY
