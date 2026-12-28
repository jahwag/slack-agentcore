package io.github.jahwag.slackagent;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.stereotype.Component;

/**
 * The messages of one Slack thread (AgentCore short-term memory).
 * <p>
 * Only answered questions are returned. A question whose answer failed stays in the store, and Bedrock rejects a
 * conversation that does not alternate between user and assistant, so one failure would break the whole thread.
 */
@Component
class ThreadHistory implements ChatMemory {

	private final ChatMemoryRepository events;

	ThreadHistory(ChatMemoryRepository events) {
		this.events = events;
	}

	/** AgentCore events are append-only, so the new messages are all that has to be saved. */
	@Override
	public void add(String conversationId, List<Message> messages) {
		this.events.saveAll(conversationId, messages);
	}

	@Override
	public List<Message> get(String conversationId) {
		List<Message> stored = this.events.findByConversationId(conversationId);
		List<Message> answered = new ArrayList<>();
		for (int i = 1; i < stored.size(); i++) {
			Message question = stored.get(i - 1);
			Message answer = stored.get(i);
			if (question.getMessageType() == MessageType.USER && answer.getMessageType() == MessageType.ASSISTANT) {
				answered.add(question);
				answered.add(answer);
			}
		}
		return answered;
	}

	@Override
	public void clear(String conversationId) {
		this.events.deleteByConversationId(conversationId);
	}

}
