package io.github.jahwag.slackgateway;

import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One @mention of the bot, as queued between the two Lambdas. Only the fields that are needed are kept.
 *
 * @param text the message without the mention of the bot itself; mentions of other people are kept
 * @param threadTs the thread to answer in; the message itself when it is not in a thread yet
 */
record Mention(String eventId, String teamId, String channel, String user, String ts, String threadTs, String text) {

	private static final Pattern LEADING_MENTION = Pattern.compile("^\\s*<@[A-Z0-9]+(\\|[^>]*)?>");

	static boolean isMention(JsonNode payload) {
		JsonNode event = payload.path("event");
		boolean fromBot = event.hasNonNull("bot_id") || event.hasNonNull("subtype");
		return "event_callback".equals(payload.path("type").asText())
				&& "app_mention".equals(event.path("type").asText()) && !fromBot;
	}

	static Mention from(JsonNode payload) {
		JsonNode event = payload.path("event");
		String channel = event.path("channel").asText();
		String ts = event.path("ts").asText();
		String botUserId = payload.path("authorizations").path(0).path("user_id").asText();
		return new Mention(payload.path("event_id").asText(channel + "-" + ts), payload.path("team_id").asText(), channel,
				event.path("user").asText(), ts, event.path("thread_ts").asText(ts),
				withoutBot(event.path("text").asText(), botUserId));
	}

	/** Removes the bot's own mention only: "@bot @anna is on call" must stay "@anna is on call". */
	static String withoutBot(String text, String botUserId) {
		Pattern bot = botUserId.isBlank() ? LEADING_MENTION
				: Pattern.compile("<@" + Pattern.quote(botUserId) + "(\\|[^>]*)?>");
		return bot.matcher(text).replaceAll("").trim();
	}

	/** One AgentCore session per Slack thread. AgentCore requires 33 to 256 characters. */
	String sessionId() {
		String id = ("slack-" + this.teamId + "-" + this.channel + "-" + this.threadTs).replaceAll("[^A-Za-z0-9-]", "-");
		while (id.length() < 33) {
			id = id + "-0";
		}
		return id;
	}

}
