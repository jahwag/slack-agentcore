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
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

/**
 * Takes mentions from the queue, asks the agent, and posts the answer in the Slack thread.
 * <p>
 * If the agent or Slack fails, the user is told and the mention is done: retrying could post twice. If this
 * function itself crashes, the queue delivers the mention again and finally moves it to the dead-letter queue.
 */
public class WorkerHandler implements RequestHandler<Map<String, Object>, Void>, Resource {

	/** infra/app.yaml counts log lines starting with this and raises an alarm. */
	static final String FAILURE_MARKER = "MENTION_FAILED";

	/** Time kept free before the Lambda timeout, to tell the user that the agent took too long. */
	private static final Duration REPORTING_TIME = Duration.ofSeconds(30);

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
		var http = UrlConnectionHttpClient.builder()
			.connectionTimeout(Duration.ofSeconds(5))
			.socketTimeout(Duration.ofSeconds(150))
			.build();
		String runtimeArn = System.getenv("AGENT_RUNTIME_ARN");
		BedrockAgentCoreClient agentCore = BedrockAgentCoreClient.builder().httpClient(http).build();
		this.secrets = Secrets.fromSecretsManager(SecretsManagerClient.builder().httpClient(http).build());
		this.slack = new SlackApi("https://slack.com/api/");
		this.agent = (sessionId, payload) -> agentCore
			.invokeAgentRuntimeAsBytes(r -> r.agentRuntimeArn(runtimeArn)
				.runtimeSessionId(sessionId)
				.contentType("application/json")
				.accept("application/json")
				.payload(SdkBytes.fromUtf8String(payload)))
			.asUtf8String();
		Core.getGlobalContext().register(this);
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
		String outcome = "white_check_mark";
		try {
			String answer = ask(mention, this.slack.visibility(token, mention.channel()), context);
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
		return unwrap(call.get(context.getRemainingTimeInMillis() - REPORTING_TIME.toMillis(), TimeUnit.MILLISECONDS));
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
