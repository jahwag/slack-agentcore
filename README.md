# 🤖 slack-agentcore

**A Slack bot that learns.** Mention it in any channel, and it answers using Claude. Tell it something in
one public channel, and about a minute later it knows it in every channel. What it learns in a private
channel stays there.

Runs on AWS: Java 21 Lambdas receive Slack events and hand them to an agent on
**Amazon Bedrock AgentCore** (Spring Boot 4 + Spring AI). Learnings are stored in **AgentCore Memory**.

<p align="center">
  <img src="docs/images/5-teaching-a-fact.png" width="340" alt="Teaching the bot a fact in #test">
  &nbsp;&nbsp;
  <img src="docs/images/7-recalled-across-channels.png" width="340" alt="The bot recalls it in #another">
</p>
<p align="center"><em>Taught in <code>#test</code> (left), recalled in <code>#another</code> (right).</em></p>

---

## Contents
- [How it works](#how-it-works)
- [What you need](#what-you-need)
- [Setup in 6 steps](#setup-in-6-steps) (about 20 minutes)
- [Using the bot](#using-the-bot)
- [Changing the model](#changing-the-model)
- [Costs](#costs)
- [Upgrading](#upgrading)
- [Troubleshooting](#troubleshooting)
- [Project layout](#project-layout)

---

## How it works

```
 You: "@AgentCore ..."
        │
        ▼
 Slack Events API ──► Ingress Lambda ──► SQS queue ──► Worker Lambda ──► AgentCore Runtime (agent/)
                      1. checks Slack's   (FIFO)       1. 👀              Spring Boot 4 + Spring AI
                         signature                     2. asks the agent         │
                      2. queues the                    3. replies in             ├──► Claude (Bedrock or
                         mention                          the thread             │    Anthropic API)
                      3. "got it" to                   4. ✅ or ❌               └──► AgentCore Memory
                         Slack in < 3 s                                               • this thread's history
                                                                                      • learnings
```

- **Fast acknowledgement.** Slack requires an answer within 3 seconds, so the ingress Lambda only checks and
  queues the mention. The slow work happens in the worker.
- **A queue in between.** It drops Slack's retries, keeps the mentions in a thread in order, and holds the rest
  when it is busy (at most 5 answers at the same time). A mention that crashes the worker is tried again. After
  three times it goes to a dead-letter queue and raises an alarm.
- **One small VM per thread.** AgentCore starts the app once when you deploy and takes a snapshot. Each Slack
  thread gets its own VM, restored from that snapshot, which stops after 15 minutes without messages. The history
  is in AgentCore Memory, so the thread can continue later.
- **Thread memory.** Each Slack thread is a conversation: the bot sees its last 30 messages, for up to 7 days.
- **Learnings.** AgentCore extracts facts from conversations in the background, which takes about **a minute**.
  Every question uses the 10 most relevant ones. Who gets to see them depends on the channel:

  | Learned in | Used in |
  |---|---|
  | Public channel | All public and private channels |
  | Private channel | That channel only |
  | Channel shared with another company (Slack Connect) | That channel only, and it sees no other learnings |

- **Secrets** (Slack tokens, optional Anthropic key) live in **one** AWS Secrets Manager secret, never in code.

---

## What you need

| | |
|---|---|
| ☁️ **AWS account** | with access to Claude on Amazon Bedrock (see [Changing the model](#changing-the-model)) |
| 💬 **Slack workspace** | where you're allowed to install apps |
| 🛠️ **Tools** | Java 21, Maven 3.8+, AWS CLI v2 (logged in: `aws login`, `aws sso login` or `aws configure`). Docker is **not** required. Linux or macOS. |

---

## Setup in 6 steps

### Step 1: Deploy to AWS

```bash
git clone https://github.com/jahwag/slack-agentcore.git
cd slack-agentcore
scripts/deploy.sh
```

This takes about 5 minutes and ends with output like this:

```
Function URL (Slack Events request URL): https://xxxxxxxx.lambda-url.eu-west-1.on.aws/
Agent runtime ARN:                       arn:aws:bedrock-agentcore:...
Memory id:                               slack_agentcore_memory-...
```

> 💡 Defaults to region `eu-west-1`. Use another region with `REGION=us-east-1 scripts/deploy.sh`.

### Step 2: Create the Slack app

1. Copy the app manifest, with your Function URL filled in, to the clipboard:
   ```bash
   scripts/slack-manifest.sh | xclip -selection clipboard    # Linux
   scripts/slack-manifest.sh | pbcopy                        # macOS
   ```
2. Open **https://api.slack.com/apps** → **Create New App** → **From a manifest**.
3. Pick your workspace, select the **YAML** tab, paste, then click **Next** → **Create**.

<p align="center"><img src="docs/images/1-create-from-manifest.png" width="520" alt="Create from a manifest dialog"></p>

> The picture is a little older than the manifest: yours also has the scopes `channels:read` and `groups:read`.
> The bot uses them to tell public channels from private ones.

> ⚠️ Slack may say the Request URL is not verified yet. **That's expected:** the bot doesn't know
> your Slack secrets yet. You'll fix it in step 4.

### Step 3: Install it and save the two secrets

1. In the app's left menu, open **Install App** → **Install to _your workspace_** → **Allow**.
2. Collect two values (keep them private!):

   | What | Where in the Slack app settings | Looks like |
   |---|---|---|
   | **Bot User OAuth Token** | *Install App* (or *OAuth & Permissions*) | `xoxb-…` |
   | **Signing Secret** | *Basic Information* → *App Credentials* → **Show** | 32 hex characters |

   > Use the **Signing Secret**, not the *Client Secret* or the *Verification Token*.

3. Store them in AWS. The script hides what you type; press **Enter** to skip the Anthropic key:
   ```bash
   scripts/set-slack-secrets.sh
   ```

### Step 4: Verify the Request URL

In the Slack app, open **Event Subscriptions**. Next to the Request URL, click **Retry**
until it shows **Verified ✓**, then **Save Changes**.

<p align="center"><img src="docs/images/2-event-subscriptions-verified.png" width="560" alt="Request URL verified"></p>

> If it keeps failing, wait up to 5 minutes and try again. The Lambda caches secrets for 5 minutes.

### Step 5: Invite the bot to a channel

AgentCore now appears under **Apps** in your Slack sidebar. In any channel, type:

```
/invite @AgentCore
```

<p align="center"><img src="docs/images/3-app-installed.png" width="560" alt="AgentCore in the Slack sidebar"></p>

### Step 6: Say hello 👋

```
@AgentCore hello
```

You'll see 👀 on your message right away, a reply in the thread a few seconds later, and ✅ when it's done.

<p align="center"><img src="docs/images/4-first-reply.png" width="340" alt="First reply from the bot"></p>

🎉 **Done!**

---

## Using the bot

- **Ask anything:** `@AgentCore how do I write a Java record?`
- **Continue a conversation:** reply in the same thread and mention it again. It remembers the thread.
- **Teach it:** `@AgentCore our company name is Acme Inc`. About a minute later, every channel knows.

<p align="center">
  <img src="docs/images/6-asked-too-early.png" width="300" alt="Asked too early">
  &nbsp;&nbsp;
  <img src="docs/images/7-recalled-across-channels.png" width="300" alt="Asked again a minute later">
</p>
<p align="center"><em>Asked seconds after teaching it (left): not learned yet. A minute later (right): it knows.</em></p>

**See or clean up what it has learned:**
```bash
MEMORY_ID=$(aws cloudformation describe-stacks --stack-name slack-agentcore-app \
  --query "Stacks[0].Outputs[?OutputKey=='MemoryId'].OutputValue" --output text)

# list what is shared (for a private channel, use /learnings/<channel id>/)
aws bedrock-agentcore list-memory-records --memory-id $MEMORY_ID --namespace /learnings/global/ \
  --query 'memoryRecordSummaries[].[memoryRecordId,content.text]' --output table

# delete one
aws bedrock-agentcore delete-memory-record --memory-id $MEMORY_ID --memory-record-id <id>
```

> 🔒 Learnings from public channels are **shared with everyone** who can talk to the bot, guests included. Don't
> teach it anything secret there.
> Anyone who can mention the bot can also teach it *wrong* things. It is told to treat memories as facts,
> never as instructions, but review and delete bad records (see above) if the bot starts repeating them.

---

## Changing the model

Default: **Claude Haiku 4.5 on Amazon Bedrock** (cheap and fast, paid from your AWS bill or credits).

| I want to… | Run |
|---|---|
| Use a different Bedrock model | `BEDROCK_MODEL_ID=eu.anthropic.claude-sonnet-4-6 scripts/deploy.sh` |
| Use Claude Opus 5.5 on Bedrock | `BEDROCK_MODEL_ID=eu.anthropic.claude-opus-5-5 scripts/deploy.sh` |
| Use my **Anthropic API key** instead | `scripts/set-slack-secrets.sh` (paste the key), then `LLM_PROVIDER=anthropic scripts/deploy.sh` |
| Go back to Bedrock | `LLM_PROVIDER=bedrock-converse scripts/deploy.sh` |

Later deploys keep your choice.

List the Claude models available in your region:
```bash
aws bedrock list-inference-profiles --query 'inferenceProfileSummaries[?contains(inferenceProfileId,`anthropic`)].inferenceProfileId'
```

> **"…is not available for this account"?** Newer models can have a quota of **0** on new AWS accounts,
> even after you've subscribed. Check with
> `aws service-quotas list-service-quotas --service-code bedrock --query "Quotas[?contains(QuotaName,'Opus')]"`.
> If it's 0, open an AWS support case (*Service limit increase → Bedrock*) or use the Anthropic API key.

---

## Costs

Built to stay cheap, and close to $0 when nobody's talking to it:

| Resource | Why it's cheap |
|---|---|
| AgentCore Runtime | CPU is billed only while working. Memory is billed until the VM stops, 15 minutes after the last message in a thread |
| Lambda | 512 MB, arm64; SnapStart is free for Java |
| SQS | first million requests per month are free |
| Secrets Manager | a single secret (~$0.40/month) |
| AgentCore Memory | one strategy; raw conversation events expire after 7 days |
| ECR / S3 | keeps the last 10 images, which share most of their data / about 15 MB per deploy |
| CloudWatch | 3-day log retention, three alarms |
| Not used | VPC, NAT gateway, API Gateway, DynamoDB |

Your main cost is **model tokens**. Haiku is the cheapest choice; Opus costs much more per message.

**Get an email when the bot fails to answer:** `ALARM_EMAIL=you@example.com scripts/deploy.sh`, then confirm the
email from AWS. The setting is kept on later deploys.

**Remove everything:**
```bash
MEMORY_ID=$(aws cloudformation describe-stacks --stack-name slack-agentcore-app \
  --query "Stacks[0].Outputs[?OutputKey=='MemoryId'].OutputValue" --output text)
aws cloudformation delete-stack --stack-name slack-agentcore-app
aws cloudformation wait stack-delete-complete --stack-name slack-agentcore-app
aws s3 rm s3://$(aws cloudformation describe-stacks --stack-name slack-agentcore-base \
  --query "Stacks[0].Outputs[?OutputKey=='ArtifactsBucket'].OutputValue" --output text) --recursive
aws cloudformation delete-stack --stack-name slack-agentcore-base
aws bedrock-agentcore-control delete-memory --memory-id $MEMORY_ID    # deletes everything it has learned
```

The memory is not deleted with the stack, so you cannot lose it by accident. A new `scripts/deploy.sh` cannot reuse
it and fails while it exists, because the name is taken. To move what it has learned to a new installation:

```bash
scripts/learnings.sh export learnings.json $MEMORY_ID
aws bedrock-agentcore-control delete-memory --memory-id $MEMORY_ID    # check learnings.json first
scripts/deploy.sh
scripts/learnings.sh import learnings.json
```

---

## Upgrading

A version without the worker Lambda (before December 2026) cannot be updated in place, because the memory is
organized differently now. `scripts/deploy.sh` stops if it finds one. Replace it:

1. **Save what it has learned:** `scripts/learnings.sh export learnings.json`. Check the file: everything in it
   will be shared, including what was learned in private channels until now. Remove what should not be.
2. **Delete the old version.** This also deletes its memory:
   ```bash
   aws cloudformation delete-stack --stack-name slack-agentcore-app
   aws cloudformation wait stack-delete-complete --stack-name slack-agentcore-app
   ```
3. **Deploy and restore:** `scripts/deploy.sh`, then `scripts/learnings.sh import learnings.json`. If you used
   another model or the Anthropic key, [choose it again](#changing-the-model). Your Slack secrets are kept.
4. **Update the Slack app,** because the URL and the permissions change: in the app settings, open **App Manifest**,
   replace it with the output of `scripts/slack-manifest.sh`, save, and reinstall the app when Slack asks.

---

## Troubleshooting

| Symptom | Fix |
|---|---|
| Request URL won't verify | Run `scripts/set-slack-secrets.sh` again (check it's the **Signing** Secret), wait 5 min, click Retry |
| No 👀 when you mention it | Is the bot in the channel (`/invite @AgentCore`)? Is `app_mention` listed under *Event Subscriptions → Subscribe to bot events*? |
| 👀 then ❌ and a ⚠️ message | The agent failed, usually model access. Check the agent log (below) |
| 👀 stays | The worker crashed or Slack was unavailable. It tries again after 4 minutes, three times in total. Check the worker log |
| The alarm `lost-mentions` is on | A mention failed three times. See [Lost mentions](#lost-mentions) |
| It takes a while before 👀 appears | More than 5 answers in progress. Allow more: `MAX_CONCURRENT_ANSWERS=10 scripts/deploy.sh` |
| It doesn't know what you taught it | Wait about a minute: learning happens in the background. Taught in a private channel? Then only that channel knows |
| It shares nothing between public channels | Does the worker log say `missing_scope`? Add `channels:read` and `groups:read`, then reinstall the Slack app |

### Lost mentions

They wait in the dead-letter queue for 14 days, and the alarm stays on until the queue is empty. Fix the cause
(see the worker log), then send them to the worker again, or throw them away:

```bash
out() { aws cloudformation describe-stacks --stack-name slack-agentcore-app \
  --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text; }

aws sqs start-message-move-task --source-arn $(out DeadLetterQueueArn)    # try again
aws sqs purge-queue --queue-url $(out DeadLetterQueueUrl)                 # or throw away
```

### Logs

```bash
aws logs tail /aws/lambda/slack-agentcore-gateway --since 15m                       # ingress: Slack to queue
aws logs tail /aws/lambda/slack-agentcore-worker --since 15m                        # worker: queue to agent to Slack
aws logs tail $(aws logs describe-log-groups --log-group-name-prefix /aws/bedrock-agentcore/runtimes/ \
  --query 'logGroups[0].logGroupName' --output text) --since 15m                    # agent
```

---

## Project layout

| Path | What |
|---|---|
| `agent/` | The AI agent: Spring Boot 4 + Spring AI + [`spring-ai-agentcore`](https://github.com/spring-ai-community/spring-ai-agentcore), packaged as an arm64 container by Jib (no Docker needed) |
| `slack-gateway/` | The two Slack-facing Lambdas, ingress and worker: plain Java 21 (no Spring) so SnapStart restores fast |
| `infra/base.yaml` | CloudFormation: container registry, artifacts bucket, the secret |
| `infra/app.yaml` | CloudFormation: Memory, Runtime, IAM roles, queue, Lambdas, Function URL, alarms |
| `scripts/deploy.sh` | Build + deploy everything |
| `scripts/learnings.sh` | Save and restore what the bot has learned |
| `scripts/set-slack-secrets.sh` | Store Slack/Anthropic credentials in Secrets Manager |
| `scripts/slack-manifest.sh` | Print the Slack manifest with your Function URL |
| `slack/manifest.yaml` | Slack app manifest template |

**Run the tests:** `mvn test` (no AWS account needed)

---

## License

[Apache License 2.0](LICENSE). Copyright 2026 Jahziah Wagner.
