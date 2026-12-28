package io.github.jahwag.slackgateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClient;

/** Runs the worker against a local stand-in for the Slack API. */
class WorkerHandlerTest {

	private static final int REPORTING_TIME_MS = (int) WorkerHandler.REPORTING_TIME.toMillis();

	/** Slack calls in order, for example "reactions.add eyes". */
	private final List<String> calls = new CopyOnWriteArrayList<>();

	private final List<String> prompts = new CopyOnWriteArrayList<>();

	private final Queue<String> postResponses = new ArrayDeque<>();

	private String channelInfo = "{\"ok\":true,\"channel\":{\"is_channel\":true}}";

	private int failedLookups;

	private HttpServer slack;

	@BeforeEach
	void startSlack() throws IOException {
		this.slack = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.slack.createContext("/", exchange -> {
			String method = exchange.getRequestURI().getPath().substring(1);
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			String response = "{\"ok\":true}";
			if (method.equals("conversations.info")) {
				response = this.failedLookups-- > 0 ? "{\"ok\":false,\"error\":\"internal_error\"}" : this.channelInfo;
			}
			else {
				var json = new ObjectMapper().readTree(body);
				this.calls.add(method + " " + json.path("name").asText(json.path("text").asText()));
				if (method.equals("chat.postMessage") && !this.postResponses.isEmpty()) {
					response = this.postResponses.poll();
				}
			}
			int status = response.equals("429") ? 429 : 200;
			exchange.sendResponseHeaders(status, 0);
			exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
			exchange.close();
		});
		this.slack.start();
	}

	@AfterEach
	void stopSlack() {
		this.slack.stop(0);
	}

	@Test
	void postsTheAnswerAndTellsTheAgentWhoCanReadTheChannel() throws Exception {
		handle(() -> "\"hello\"", 60_000);

		assertEquals(List.of("reactions.add eyes", "chat.postMessage hello", "reactions.add white_check_mark",
				"reactions.remove eyes"), this.calls);
		assertTrue(this.prompts.getFirst().contains("\"visibility\":\"PUBLIC\""), this.prompts.getFirst());
	}

	@Test
	void treatsTheChannelAsExternalWhenSlackDoesNotSay() throws Exception {
		this.channelInfo = "{\"ok\":false,\"error\":\"missing_scope\"}";
		handle(() -> "hello", 60_000);
		assertTrue(this.prompts.getFirst().contains("\"visibility\":\"EXTERNAL\""), this.prompts.getFirst());
	}

	@Test
	void asksSlackAgainWhenTheChannelLookupFails() throws Exception {
		this.failedLookups = 1;
		handle(() -> "hello", 60_000);
		assertTrue(this.prompts.getFirst().contains("\"visibility\":\"PUBLIC\""), this.prompts.getFirst());
	}

	@Test
	void leavesTheMentionOnTheQueueWhenSlackIsDown() {
		this.failedLookups = 3;
		assertThrows(IllegalStateException.class, () -> handle(() -> "hello", 60_000));
		assertTrue(this.prompts.isEmpty());
	}

	/** A second call would make the agent answer twice. */
	@Test
	void doesNotCallTheAgentAgainAfterATimeout() throws Exception {
		var calls = new AtomicInteger();
		withAgentCore(exchange -> calls.incrementAndGet(),
				agent -> assertThrows(SdkClientException.class, () -> agent.invoke("session", "{}")));
		assertEquals(1, calls.get());
	}

	@Test
	void doesNotCallTheAgentAgainAfterAServerError() throws Exception {
		var calls = new AtomicInteger();
		withAgentCore(exchange -> {
			calls.incrementAndGet();
			respond(exchange, 500, "InternalServerException", "{}");
		}, agent -> assertThrows(AwsServiceException.class, () -> agent.invoke("session", "{}")));
		assertEquals(1, calls.get());
	}

	@Test
	void callsTheAgentAgainWhenAgentCoreWasTooBusyToStart() throws Exception {
		var errors = new ArrayDeque<>(List.of("ThrottlingException", "RetryableConflictException"));
		withAgentCore(exchange -> {
			String error = errors.poll();
			respond(exchange, error == null ? 200 : error.startsWith("Throttling") ? 429 : 409, error, "hello");
		}, agent -> assertEquals("hello", agent.invoke("session", "{}")));
	}

	@Test
	void doesNotClaimSuccessWhenSlackRejectsTheAnswer() throws Exception {
		this.postResponses.add("{\"ok\":false,\"error\":\"msg_too_long\"}");
		handle(() -> "hello", 60_000);

		assertFalse(this.calls.contains("reactions.add white_check_mark"), this.calls.toString());
		assertTrue(this.calls.contains("reactions.add x"), this.calls.toString());
	}

	@Test
	void waitsWhenSlackIsRateLimiting() throws Exception {
		this.postResponses.add("429");
		handle(() -> "hello", 60_000);
		assertTrue(this.calls.contains("reactions.add white_check_mark"), this.calls.toString());
	}

	@Test
	void reportsAFailingAgent() throws Exception {
		handle(() -> {
			throw new IllegalStateException("model unavailable");
		}, 60_000);

		assertTrue(this.calls.get(1).contains("something went wrong"), this.calls.toString());
		assertEquals(List.of("reactions.add x", "reactions.remove eyes"), this.calls.subList(2, 4));
	}

	@Test
	void reportsASlowAgentBeforeTheLambdaTimesOut() throws Exception {
		handle(() -> {
			try {
				Thread.sleep(20_000);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return "too late";
		}, REPORTING_TIME_MS + 200);

		assertTrue(this.calls.get(1).contains("took too long"), this.calls.toString());
	}

	@Test
	void leavesTheMentionOnTheQueueWhenTheTokenCannotBeRead() {
		var handler = new WorkerHandler(new Secrets(() -> {
			throw new IllegalStateException("no access");
		}, () -> {
		}), new SlackApi("http://unused/"), (session, payload) -> "hello");

		assertThrows(IllegalStateException.class, () -> handler.handleRequest(event(), context(60_000)));
	}

	@Test
	void unwrapsJsonStrings() throws Exception {
		assertEquals("hi \"there\"", WorkerHandler.unwrap("\"hi \\\"there\\\"\""));
		assertEquals("plain", WorkerHandler.unwrap("plain"));
		assertEquals("\"", WorkerHandler.unwrap("\""));
	}

	private interface AgentCheck {

		void run(WorkerHandler.Agent agent) throws Exception;

	}

	/** Runs the check with the real client settings against a local stand-in for AgentCore. */
	private static void withAgentCore(HttpHandler behaviour, AgentCheck check) throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/", behaviour);
		server.start();
		try {
			check.run(WorkerHandler.agentCore(BedrockAgentCoreClient.builder()
				.region(Region.EU_WEST_1)
				.credentialsProvider(AnonymousCredentialsProvider.create())
				.endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort())), "runtime",
					Duration.ofMillis(500)));
		}
		finally {
			server.stop(0);
		}
	}

	private static void respond(HttpExchange exchange, int status, String error, String body) throws IOException {
		if (error != null) {
			exchange.getResponseHeaders().add("X-Amzn-ErrorType", error);
		}
		exchange.sendResponseHeaders(status, body.length());
		exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
		exchange.close();
	}

	private void handle(Supplier<String> agent, int remainingMs) throws Exception {
		String url = "http://127.0.0.1:" + this.slack.getAddress().getPort() + "/";
		new WorkerHandler(new Secrets(() -> "{\"botToken\":\"xoxb\"}", () -> {
		}), new SlackApi(url), (session, payload) -> {
			this.prompts.add(payload);
			return agent.get();
		}).handleRequest(event(), context(remainingMs));
	}

	private static Map<String, Object> event() throws Exception {
		String body = new ObjectMapper().writeValueAsString(Mention.from(MentionTest.event("")));
		return Map.of("Records", List.of(Map.of("body", body)));
	}

	private static Context context(int remainingMs) {
		return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] { Context.class },
				(proxy, method, args) -> method.getName().equals("getRemainingTimeInMillis") ? remainingMs : null);
	}

}
