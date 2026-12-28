#!/usr/bin/env bash
# Build + deploy everything: base stack -> agent image (Jib, arm64) -> gateway jar -> app stack.
# Usage: scripts/deploy.sh
# Options (environment): REGION, and LLM_PROVIDER, BEDROCK_MODEL_ID, ANTHROPIC_MODEL_ID, ALARM_EMAIL,
# MAX_CONCURRENT_ANSWERS, which are kept on later deploys. The defaults are in infra/app.yaml.
set -euo pipefail
cd "$(dirname "$0")/.."

REGION="${REGION:-eu-west-1}"
PREFIX="${PREFIX:-slack-agentcore}"
export AWS_REGION="$REGION"

sha() { cat "$@" | if command -v sha256sum >/dev/null; then sha256sum; else shasum -a 256; fi | cut -c1-16; }
out() { aws cloudformation describe-stacks --stack-name "$1" --query "Stacks[0].Outputs[?OutputKey=='$2'].OutputValue" --output text; }

# Updating a version from before the worker Lambda in place could lose what the bot has learned.
if aws cloudformation describe-stacks --stack-name "$PREFIX-app" >/dev/null 2>&1 \
    && [ -z "$(aws cloudformation describe-stacks --stack-name "$PREFIX-app" --output text \
      --query "Stacks[0].Parameters[?ParameterKey=='GatewayRevision'].ParameterValue")" ]; then
  echo "An older version is installed. Follow \"Upgrading\" in README.md first." >&2
  exit 1
fi

echo "==> base stack"
aws cloudformation deploy --stack-name "$PREFIX-base" --template-file infra/base.yaml \
  --parameter-overrides Prefix="$PREFIX" --no-fail-on-empty-changeset
REPO_URI=$(out "$PREFIX-base" RepositoryUri)
REPO_ARN=$(out "$PREFIX-base" RepositoryArn)
BUCKET=$(out "$PREFIX-base" ArtifactsBucket)
SECRET_ARN=$(out "$PREFIX-base" SecretArn)

echo "==> build"
mvn -q -DskipTests=false package

echo "==> push agent image (linux/arm64)"
TAG="$(date +%Y%m%d%H%M%S)-$(sha agent/target/agent-*.jar | cut -c1-8)"
IMAGE="$REPO_URI:$TAG"
mvn -q -pl agent jib:build -Dimage="$IMAGE" \
  -Djib.to.auth.username=AWS -Djib.to.auth.password="$(aws ecr get-login-password)"

echo "==> upload gateway jar"
JAR=slack-gateway/target/slack-gateway.jar
KEY="gateway/$(sha "$JAR").jar"
aws s3 cp --quiet "$JAR" "s3://$BUCKET/$KEY"

echo "==> app stack"
aws cloudformation deploy --stack-name "$PREFIX-app" --template-file infra/app.yaml \
  --capabilities CAPABILITY_IAM --no-fail-on-empty-changeset \
  --parameter-overrides Prefix="$PREFIX" ImageUri="$IMAGE" RepositoryArn="$REPO_ARN" SecretArn="$SECRET_ARN" \
    ArtifactsBucket="$BUCKET" LambdaCodeKey="$KEY" GatewayRevision="$(sha "$JAR" infra/app.yaml)" \
    ${LLM_PROVIDER:+LlmProvider="$LLM_PROVIDER"} ${BEDROCK_MODEL_ID:+BedrockModelId="$BEDROCK_MODEL_ID"} \
    ${ANTHROPIC_MODEL_ID:+AnthropicModelId="$ANTHROPIC_MODEL_ID"} ${ALARM_EMAIL:+AlarmEmail="$ALARM_EMAIL"} \
    ${MAX_CONCURRENT_ANSWERS:+MaxConcurrentAnswers="$MAX_CONCURRENT_ANSWERS"}

# Runtime log groups are created by AgentCore itself; cap their retention (cost).
for lg in $(aws logs describe-log-groups --log-group-name-prefix /aws/bedrock-agentcore/runtimes/ \
    --query 'logGroups[?retentionInDays==`null`].logGroupName' --output text); do
  aws logs put-retention-policy --log-group-name "$lg" --retention-in-days 3
done

echo
echo "Function URL (Slack Events request URL): $(out "$PREFIX-app" FunctionUrl)"
echo "Agent runtime ARN:                       $(out "$PREFIX-app" AgentRuntimeArn)"
echo "Memory id:                               $(out "$PREFIX-app" MemoryId)"
