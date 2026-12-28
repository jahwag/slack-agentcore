package io.github.jahwag.slackgateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

class IngressHandlerTest {

	private static final String SECRET = "signing-secret";

	private final List<SendMessageRequest> queued = new ArrayList<>();

	private boolean queueDown;

	private final IngressHandler handler = new IngressHandler(
			new Secrets(() -> "{\"signingSecret\":\"" + SECRET + "\"}", () -> {
			}), new FakeSqs(), "https://queue");

	@Test
	void queuesAMentionInThreadOrderAndDeduplicatedByEvent() throws Exception {
		assertEquals(200, post(MentionTest.event("").toString(), SECRET).get("statusCode"));

		SendMessageRequest message = this.queued.getFirst();
		assertEquals("Ev1", message.messageDeduplicationId());
		assertEquals("slack-T1-C1-2-0-0-0-0-0-0-0-0-0-0", message.messageGroupId());
		assertTrue(message.messageBody().contains("hi <@U2>"), message.messageBody());
	}

	@Test
	void rejectsAForgedRequest() throws Exception {
		assertEquals(401, post(MentionTest.event("").toString(), "wrong").get("statusCode"));
		assertTrue(this.queued.isEmpty());
	}

	@Test
	void answersTheUrlVerification() {
		assertEquals("abc", post("{\"type\":\"url_verification\",\"challenge\":\"abc\"}", SECRET).get("body"));
	}

	@Test
	void asksSlackToRetryWhenTheMentionCannotBeQueued() throws Exception {
		this.queueDown = true;
		assertEquals(500, post(MentionTest.event("").toString(), SECRET).get("statusCode"));
	}

	private Map<String, Object> post(String body, String secret) {
		String ts = String.valueOf(System.currentTimeMillis() / 1000);
		String signature = "v0=" + SlackSignature.hmacSha256Hex(secret, "v0:" + ts + ":" + body);
		return this.handler.handleRequest(Map.of("body", body, "headers",
				Map.of("X-Slack-Request-Timestamp", ts, "X-Slack-Signature", signature)), null);
	}

	private final class FakeSqs implements SqsClient {

		@Override
		public SendMessageResponse sendMessage(Consumer<SendMessageRequest.Builder> request) {
			if (IngressHandlerTest.this.queueDown) {
				throw new IllegalStateException("queue down");
			}
			var builder = SendMessageRequest.builder();
			request.accept(builder);
			IngressHandlerTest.this.queued.add(builder.build());
			return SendMessageResponse.builder().build();
		}

		@Override
		public String serviceName() {
			return "sqs";
		}

		@Override
		public void close() {
		}

	}

}
