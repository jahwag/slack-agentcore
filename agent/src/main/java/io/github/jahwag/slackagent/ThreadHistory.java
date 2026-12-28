package io.github.jahwag.slackagent;

import java.util.LinkedList;
import java.util.List;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/**
 * The messages of one Slack thread (AgentCore short-term memory).
 * <p>
 * Bedrock rejects a conversation that does not alternate between user and assistant. The stored messages do not
 * when an answer failed or came late, so messages of the same side in a row are joined.
 * <p>
 * spring-ai-agentcore 3 replaces this ChatMemory storage with its Session API.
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
		LinkedList<Message> turns = new LinkedList<>();
		for (Message message : stored) {
			MessageType side = message.getMessageType();
			if (turns.isEmpty() ? side == MessageType.USER : side != turns.getLast().getMessageType()) {
				turns.add(message);
			}
			else if (!turns.isEmpty()) {
				String joined = turns.removeLast().getText() + "\n\n" + message.getText();
				turns.add(side == MessageType.USER ? new UserMessage(joined) : new AssistantMessage(joined));
			}
		}
		// The next question follows, so an unanswered one at the end has to go.
		if (!turns.isEmpty() && turns.getLast().getMessageType() == MessageType.USER) {
			turns.removeLast();
		}
		return turns;
	}

	@Override
	public void clear(String conversationId) {
		this.events.deleteByConversationId(conversationId);
	}

}
