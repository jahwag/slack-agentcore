package io.github.jahwag.slackagent;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClient;
import software.amazon.awssdk.services.bedrockagentcore.model.MemoryRecordSummary;

/** Finds what the bot has learned earlier (AgentCore long-term memory). */
@Component
class Learnings {

	private static final Logger log = LoggerFactory.getLogger(Learnings.class);

	private final BedrockAgentCoreClient client;

	private final String memoryId;

	private final int topK;

	private final double minScore;

	Learnings(BedrockAgentCoreClient client, @Value("${agentcore.memory.memory-id}") String memoryId,
			@Value("${learnings.top-k}") int topK, @Value("${learnings.min-score}") double minScore) {
		this.client = client;
		this.memoryId = memoryId;
		this.topK = topK;
		this.minScore = minScore;
	}

	/** The most relevant learnings first. Without memory the bot can still answer, so failures are only logged. */
	List<String> search(MemoryScope scope, String question) {
		return scope.readable()
			.stream()
			.flatMap(actor -> search(actor, question))
			.filter(found -> found.score() != null && found.score() >= this.minScore)
			.sorted(Comparator.comparing(MemoryRecordSummary::score).reversed())
			.limit(this.topK)
			.map(found -> found.content().text())
			.distinct()
			.toList();
	}

	private Stream<MemoryRecordSummary> search(String actor, String question) {
		try {
			return this.client
				.retrieveMemoryRecords(r -> r.memoryId(this.memoryId)
					.namespace("/learnings/" + actor + "/")
					.searchCriteria(c -> c.searchQuery(question).topK(this.topK)))
				.memoryRecordSummaries()
				.stream();
		}
		catch (Exception ex) {
			log.warn("Answering without the learnings of {}", actor, ex);
			return Stream.empty();
		}
	}

}
