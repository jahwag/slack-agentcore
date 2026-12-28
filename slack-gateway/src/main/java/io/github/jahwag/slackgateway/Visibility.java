package io.github.jahwag.slackgateway;

import com.fasterxml.jackson.databind.JsonNode;

/** Who can read a Slack channel. The agent uses this to decide which learnings to use and share. */
enum Visibility {

	/** Everyone in the workspace. */
	PUBLIC,
	/** Invited members only. */
	PRIVATE,
	/** Also people from other companies (Slack Connect), or unknown. */
	EXTERNAL;

	/** Maps the channel object returned by conversations.info. */
	static Visibility of(JsonNode channel) {
		if (channel.path("is_ext_shared").asBoolean() || channel.path("is_pending_ext_shared").asBoolean()) {
			return EXTERNAL;
		}
		if (channel.path("is_private").asBoolean() || channel.path("is_im").asBoolean()
				|| channel.path("is_mpim").asBoolean()) {
			return PRIVATE;
		}
		return channel.path("is_channel").asBoolean() ? PUBLIC : EXTERNAL;
	}

}
