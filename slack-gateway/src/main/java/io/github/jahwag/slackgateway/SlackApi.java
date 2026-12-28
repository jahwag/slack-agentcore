package io.github.jahwag.slackgateway;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Minimal Slack Web API client. */
final class SlackApi {

	private static final ObjectMapper JSON = new ObjectMapper();

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	private static final Set<String> TEMPORARY_ERRORS = Set.of("fatal_error", "internal_error", "ratelimited",
			"request_timeout", "service_unavailable");

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

	private final String baseUrl;

	SlackApi(String baseUrl) {
		this.baseUrl = baseUrl;
	}

	/** Posts a reply. Throws if Slack does not accept the message. */
	void postInThread(String token, String channel, String threadTs, String text) throws Exception {
		requireOk("chat.postMessage", sendPatiently(post(token, "chat.postMessage", Map.of("channel", channel,
				"thread_ts", threadTs, "text", text, "unfurl_links", false, "unfurl_media", false))));
	}

	/** Reactions are only status hints, so a failure is logged and otherwise ignored. */
	void react(String token, String channel, String ts, String name, boolean add) {
		String method = add ? "reactions.add" : "reactions.remove";
		try {
			requireOk(method, send(post(token, method, Map.of("channel", channel, "timestamp", ts, "name", name))));
		}
		catch (Exception ex) {
			System.out.println("Slack reaction failed: " + ex);
		}
	}

	/**
	 * Decides who may share what is learned in a channel. If Slack refuses to tell, the channel is treated as
	 * external, which keeps its learnings to itself. Throws if Slack is unavailable: guessing would switch the
	 * thread to another memory.
	 */
	Visibility visibility(String token, String channel) throws Exception {
		HttpRequest request = request(token,
				"conversations.info?channel=" + URLEncoder.encode(channel, StandardCharsets.UTF_8))
			.GET()
			.build();
		for (int attempt = 1;; attempt++) {
			try {
				return Visibility.of(requireOk("conversations.info", sendPatiently(request)).path("channel"));
			}
			catch (Refused ex) {
				System.out.println("Treating channel " + channel + " as external, its learnings are not shared. "
						+ "On missing_scope: add channels:read and groups:read to the Slack app and reinstall it. " + ex);
				return Visibility.EXTERNAL;
			}
			catch (IOException ex) {
				if (attempt == 3) {
					throw ex;
				}
				Thread.sleep(Duration.ofSeconds(1));
			}
		}
	}

	private HttpRequest post(String token, String method, Map<String, Object> body) throws IOException {
		return request(token, method).header("Content-Type", "application/json; charset=utf-8")
			.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
			.build();
	}

	private HttpRequest.Builder request(String token, String path) {
		return HttpRequest.newBuilder(URI.create(this.baseUrl + path))
			.timeout(TIMEOUT)
			.header("Authorization", "Bearer " + token);
	}

	private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
		return this.http.send(request, HttpResponse.BodyHandlers.ofString());
	}

	/** Waits and tries once more if Slack is rate limiting. */
	private HttpResponse<String> sendPatiently(HttpRequest request) throws IOException, InterruptedException {
		HttpResponse<String> response = send(request);
		if (response.statusCode() != 429) {
			return response;
		}
		long wait = response.headers().firstValueAsLong("Retry-After").orElse(1);
		Thread.sleep(Duration.ofSeconds(Math.min(wait, 5)));
		return send(request);
	}

	private static JsonNode requireOk(String method, HttpResponse<String> response) throws IOException {
		if (response.statusCode() != 200) {
			throw new IOException("Slack " + method + " failed: HTTP " + response.statusCode());
		}
		JsonNode body = JSON.readTree(response.body());
		if (!body.path("ok").asBoolean(false)) {
			String error = body.path("error").asText("unknown error");
			String message = "Slack " + method + " failed: " + error;
			throw TEMPORARY_ERRORS.contains(error) ? new IOException(message) : new Refused(message);
		}
		return body;
	}

	/** Slack understood the request and said no, so trying again does not help. */
	private static final class Refused extends IOException {

		Refused(String message) {
			super(message);
		}

	}

}
