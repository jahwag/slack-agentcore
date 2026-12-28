package io.github.jahwag.slackgateway;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.crac.Core;
import org.crac.Resource;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * Receives Slack events on the Function URL: verifies the signature, answers url_verification, and queues
 * mentions for {@link WorkerHandler} so Slack gets its answer within 3 seconds.
 */
public class IngressHandler implements RequestHandler<Map<String, Object>, Map<String, Object>>, Resource {

	private static final ObjectMapper JSON = new ObjectMapper();

	private final Secrets secrets;

	private final SqsClient sqs;

	private final String queueUrl;

	public IngressHandler() {
		var http = UrlConnectionHttpClient.builder()
			.connectionTimeout(Duration.ofSeconds(2))
			.socketTimeout(Duration.ofSeconds(5))
			.build();
		this.secrets = Secrets.fromSecretsManager(SecretsManagerClient.builder().httpClient(http).build());
		this.sqs = SqsClient.builder().httpClient(http).build();
		this.queueUrl = System.getenv("QUEUE_URL");
		Core.getGlobalContext().register(this);
	}

	IngressHandler(Secrets secrets, SqsClient sqs, String queueUrl) {
		this.secrets = secrets;
		this.sqs = sqs;
		this.queueUrl = queueUrl;
	}

	@Override
	public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
		try {
			return receive(event);
		}
		catch (Exception ex) {
			// Slack retries on a 500, so a mention that could not be queued is not lost.
			System.out.println(WorkerHandler.FAILURE_MARKER + " could not accept the Slack event: " + ex);
			ex.printStackTrace(System.out);
			return http(500, "error");
		}
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> receive(Map<String, Object> event) throws Exception {
		Map<String, String> headers = lowerCase((Map<String, String>) event.getOrDefault("headers", Map.of()));
		String body = (String) event.getOrDefault("body", "");
		if (Boolean.TRUE.equals(event.get("isBase64Encoded")) && body != null) {
			body = new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8);
		}

		if (!SlackSignature.isValid(this.secrets.get("signingSecret"), headers.get("x-slack-request-timestamp"),
				headers.get("x-slack-signature"), body, System.currentTimeMillis() / 1000)) {
			return http(401, "invalid signature");
		}

		JsonNode payload = JSON.readTree(body);
		if ("url_verification".equals(payload.path("type").asText())) {
			return http(200, payload.path("challenge").asText());
		}
		if (Mention.isMention(payload)) {
			queue(Mention.from(payload));
		}
		return http(200, "ok");
	}

	/**
	 * The queue is FIFO: the event id drops Slack's retries of an event that is already queued, and the
	 * session id keeps mentions in one thread in order while other threads run in parallel.
	 */
	private void queue(Mention mention) throws Exception {
		String body = JSON.writeValueAsString(mention);
		this.sqs.sendMessage(r -> r.queueUrl(this.queueUrl)
			.messageBody(body)
			.messageDeduplicationId(mention.eventId())
			.messageGroupId(mention.sessionId()));
	}

	private static Map<String, Object> http(int status, String body) {
		return Map.of("statusCode", status, "headers", Map.of("Content-Type", "text/plain"), "body", body);
	}

	private static Map<String, String> lowerCase(Map<String, String> headers) {
		Map<String, String> out = new HashMap<>();
		headers.forEach((k, v) -> out.put(k.toLowerCase(Locale.ROOT), v));
		return out;
	}

	/** SnapStart: warm up class loading, TLS and signing. The snapshot must not contain secret values. */
	@Override
	public void beforeCheckpoint(org.crac.Context<? extends Resource> context) {
		try {
			JSON.writeValueAsString(Mention.from(JSON.readTree("{\"event\":{\"type\":\"app_mention\"}}")));
			SlackSignature.isValid("prime", "0", "v0=00", "{}", 0);
			this.secrets.prime();
			this.sqs.getQueueAttributes(r -> r.queueUrl(this.queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN));
		}
		catch (Exception ex) {
			System.out.println("Priming failed (continuing): " + ex);
		}
		this.secrets.clear();
	}

	@Override
	public void afterRestore(org.crac.Context<? extends Resource> context) {
		this.secrets.clear();
	}

}
