package io.github.jahwag.slackgateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs the worker against a local stand-in for the Slack API. */
class WorkerHandlerTest {

	private static final int REPORTING_TIME_MS = 30_000;

	/** Slack calls in order, for example "reactions.add eyes". */
	private final List<String> calls = new CopyOnWriteArrayList<>();

	private final List<String> prompts = new CopyOnWriteArrayList<>();

	private final Queue<String> postResponses = new ArrayDeque<>();

	private String channelInfo = "{\"ok\":true,\"channel\":{\"is_channel\":true}}";

	private HttpServer slack;

	@BeforeEach
	void startSlack() throws IOException {
		this.slack = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.slack.createContext("/", exchange -> {
			String method = exchange.getRequestURI().getPath().substring(1);
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			String response = "{\"ok\":true}";
			if (method.equals("conversations.info")) {
				response = this.channelInfo;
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
