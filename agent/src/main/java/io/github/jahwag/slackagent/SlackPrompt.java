package io.github.jahwag.slackagent;

/**
 * Payload sent by the Slack worker Lambda to /invocations.
 *
 * @param visibility who can read the channel: PUBLIC, PRIVATE or EXTERNAL
 */
public record SlackPrompt(String prompt, String userId, String channelId, String threadTs, String visibility) {
}
