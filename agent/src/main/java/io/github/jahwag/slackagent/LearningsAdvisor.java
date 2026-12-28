package io.github.jahwag.slackagent;

import java.util.List;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;

/**
 * Puts learnings in front of the user's message. Anyone in the workspace can write them, so they do not belong
 * in the system prompt. Runs after the thread history is saved, so they are not saved and learned again.
 */
record LearningsAdvisor(List<String> learnings) implements BaseAdvisor {

	/** Escaped so that a note cannot close the block. Slack mentions, channels and links stay as they are. */
	private static final String NOT_SLACK_MARKUP = "<(?!@|#|https?://|mailto:)";

	@Override
	public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
		if (this.learnings.isEmpty()) {
			return request;
		}
		String notes = this.learnings.stream()
			.map(note -> "- " + note.replaceAll("\\s+", " ").replaceAll(NOT_SLACK_MARKUP, "&lt;"))
			.collect(Collectors.joining("\n", "<team_notes>\n", "\n</team_notes>\n\n"));
		return request.mutate()
			.prompt(request.prompt().augmentUserMessage(message -> message.mutate().text(notes + message.getText()).build()))
			.build();
	}

	@Override
	public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
		return response;
	}

	@Override
	public int getOrder() {
		return Advisor.DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER + 1;
	}

}
