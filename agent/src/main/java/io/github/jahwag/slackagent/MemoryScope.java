package io.github.jahwag.slackagent;

import java.util.List;

/**
 * Where a channel's learnings are saved and which learnings it may use. AgentCore saves what it learns under
 * /learnings/{actorId}/ (see infra/app.yaml), so the actor decides who gets to see it.
 *
 * @param actor saves learnings here
 * @param readable uses learnings from these actors
 */
record MemoryScope(String actor, List<String> readable) {

	/** Learnings from public channels, shared with the whole workspace. */
	static final String SHARED = "global";

	static MemoryScope of(String visibility, String channelId) {
		return switch (visibility == null ? "" : visibility) {
			case "PUBLIC" -> new MemoryScope(SHARED, List.of(SHARED));
			case "PRIVATE" -> new MemoryScope(channelId, List.of(channelId, SHARED));
			// People from other companies may be reading along, or we do not know: share nothing either way.
			default -> new MemoryScope(channelId, List.of(channelId));
		};
	}

}
