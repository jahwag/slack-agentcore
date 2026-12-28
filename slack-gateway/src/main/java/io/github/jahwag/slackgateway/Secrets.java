package io.github.jahwag.slackgateway;

import java.time.Duration;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

/** Fields of the app secret, cached for 5 minutes. */
final class Secrets {

	private static final Duration MAX_AGE = Duration.ofMinutes(5);

	private final Supplier<String> loader;

	private final Runnable primer;

	private JsonNode cached;

	private long loadedAt;

	Secrets(Supplier<String> loader, Runnable primer) {
		this.loader = loader;
		this.primer = primer;
	}

	static Secrets fromSecretsManager(SecretsManagerClient client) {
		String arn = System.getenv("SECRET_ARN");
		return new Secrets(() -> client.getSecretValue(r -> r.secretId(arn)).secretString(),
				() -> client.describeSecret(r -> r.secretId(arn)));
	}

	synchronized String get(String field) throws Exception {
		long now = System.currentTimeMillis();
		if (this.cached == null || now - this.loadedAt > MAX_AGE.toMillis()) {
			this.cached = new ObjectMapper().readTree(this.loader.get());
			this.loadedAt = now;
		}
		return this.cached.path(field).asText("");
	}

	/** Warms up the client with a call that returns no secret values. */
	void prime() {
		this.primer.run();
	}

	synchronized void clear() {
		this.cached = null;
	}

}
