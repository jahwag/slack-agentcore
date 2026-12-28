package io.github.jahwag.slackgateway;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.crac.Core;
import org.crac.Resource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.retries.DefaultRetryStrategy;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClient;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClientBuilder;
import software.amazon.awssdk.services.bedrockagentcore.model.RetryableConflictException;
import software.amazon.awssdk.services.bedrockagentcore.model.ThrottlingException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

/**
 * Takes mentions from the queue, asks the agent, and posts the answer in the Slack thread.
 * <p>
 * Once the agent has been called, a failure is reported to the user and the mention is done: retrying could post
 * twice. If this function crashes, or Slack is unavailable before that, the queue delivers the mention again and
 * finally moves it to the dead-letter queue.
 */
public class WorkerHandler implements RequestHandler<Map<String, Object>, Void>, Resource {

	/** infra/app.yaml counts log lines starting with this and raises an alarm. */
	static final String FAILURE_MARKER = "MENTION_FAILED";

	/** Time kept free before the Lambda timeout, enough for the slowest way to report a failure in Slack. */
	static final Duration REPORTING_TIME = Duration.ofSeconds(45);

	private static final ObjectMapper JSON = new ObjectMapper();

	private final ExecutorService agentCalls = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());

	private final Secrets secrets;

	private final SlackApi slack;

	private final Agent agent;

	/** Calls the AgentCore runtime with a JSON payload and returns the raw response. */
	interface Agent {

		String invoke(String sessionId, String payload) throws Exception;

	}

	public WorkerHandler() {
		this.secrets = Secrets.fromSecretsManager(SecretsManagerClient.builder()
			.httpClient(UrlConnectionHttpClient.builder().socketTimeout(Duration.ofSeconds(5)).build())
			.build());
		this.slack = new SlackApi("https://slack.com/api/");
		this.agent = agentCore(BedrockAgentCoreClient.builder(), System.getenv("AGENT_RUNTIME_ARN"),
				Duration.ofSeconds(160));
		Core.getGlobalContext().register(this);
	}

	/**
	 * Tries again only when AgentCore did not start on the call. After a timeout the agent may still be working on
	 * it, and would answer twice.
	 */
	static Agent agentCore(BedrockAgentCoreClientBuilder builder, String runtimeArn, Duration readTimeout) {
		BedrockAgentCoreClient client = builder
			.httpClient(UrlConnectionHttpClient.builder()
				.connectionTimeout(Duration.ofSeconds(5))
				.socketTimeout(readTimeout)
				.build())
			.overrideConfiguration(o -> o.retryStrategy(DefaultRetryStrategy.standardStrategyBuilder()
				.useClientDefaults(false)
				.retryOnException(ThrottlingException.class)
				.retryOnException(RetryableConflictException.class)
				.treatAsThrottling(ThrottlingException.class::isInstance)
				.build()))
			.build();
		return (sessionId, payload) -> client
			.invokeAgentRuntimeAsBytes(r -> r.agentRuntimeArn(runtimeArn)
				.runtimeSessionId(sessionId)
				.contentType("application/json")
				.accept("application/json")
				.payload(SdkBytes.fromUtf8String(payload)))
			.asUtf8String();
	}

	WorkerHandler(Secrets secrets, SlackApi slack, Agent agent) {
		this.secrets = secrets;
		this.slack = slack;
		this.agent = agent;
	}

	@Override
	@SuppressWarnings("unchecked")
	public Void handleRequest(Map<String, Object> event, Context context) {
		for (Map<String, Object> message : (List<Map<String, Object>>) event.get("Records")) {
			try {
				answer(JSON.readValue((String) message.get("body"), Mention.class), context);
			}
			catch (Exception ex) {
				throw new IllegalStateException("Mention not handled, leaving it on the queue", ex);
			}
		}
		return null;
	}

	private void answer(Mention mention, Context context) throws Exception {
		String token = this.secrets.get("botToken");
		this.slack.react(token, mention.channel(), mention.ts(), "eyes", true);
		// Before the agent is called it is safe to fail and let the queue try again.
		Visibility visibility = this.slack.visibility(token, mention.channel());
		String outcome = "white_check_mark";
		try {
			String answer = ask(mention, visibility, context);
			this.slack.postInThread(token, mention.channel(), mention.threadTs(),
					answer.isBlank() ? "_(no answer)_" : answer);
		}
		catch (Exception ex) {
			outcome = "x";
			System.out.println(FAILURE_MARKER + " event=" + mention.eventId() + " channel=" + mention.channel() + " " + ex);
			ex.printStackTrace(System.out);
			apologize(token, mention, ex);
		}
		this.slack.react(token, mention.channel(), mention.ts(), outcome, true);
		this.slack.react(token, mention.channel(), mention.ts(), "eyes", false);
	}

	private String ask(Mention mention, Visibility visibility, Context context) throws Exception {
		String payload = JSON.writeValueAsString(Map.of("prompt", mention.text().isEmpty() ? "Hi!" : mention.text(),
				"userId", mention.user(), "channelId", mention.channel(), "threadTs", mention.threadTs(), "visibility",
				visibility.name()));
		// A blocking read cannot be interrupted, so the wait is limited here and not by the SDK timeout.
		var call = this.agentCalls.submit(() -> this.agent.invoke(mention.sessionId(), payload));
		try {
			long wait = context.getRemainingTimeInMillis() - REPORTING_TIME.toMillis();
			return unwrap(call.get(wait, TimeUnit.MILLISECONDS));
		}
		finally {
			call.cancel(true);
		}
	}

	private void apologize(String token, Mention mention, Exception cause) {
		String text = cause instanceof TimeoutException
				? ":warning: Sorry, that took too long. Try asking for something smaller."
				: ":warning: Sorry, something went wrong and I could not answer. Please try again.";
		try {
			this.slack.postInThread(token, mention.channel(), mention.threadTs(), text);
		}
		catch (Exception ex) {
			System.out.println("Could not report the failure in Slack: " + ex);
		}
	}

	/** The runtime returns the answer either as plain text or as a JSON string. */
	static String unwrap(String raw) throws Exception {
		String s = raw == null ? "" : raw.trim();
		return s.length() > 1 && s.startsWith("\"") && s.endsWith("\"") ? JSON.readTree(s).asText() : s;
	}

	/** SnapStart: warm up without putting secret values in the snapshot. */
	@Override
	public void beforeCheckpoint(org.crac.Context<? extends Resource> context) {
		try {
			this.secrets.prime();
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
