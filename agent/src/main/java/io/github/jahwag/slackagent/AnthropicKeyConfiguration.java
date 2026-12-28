package io.github.jahwag.slackagent;

import java.time.Duration;
import java.time.Instant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.anthropic.http.okhttp.AnthropicHttpClientBuilderCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

/**
 * Reads the Anthropic API key from Secrets Manager when a request is made, not at startup. AgentCore may
 * snapshot the started application, and the key must not be in there. It also means a new key works within 5
 * minutes, without a deploy.
 */
@Configuration
@ConditionalOnProperty(name = "spring.ai.model.chat", havingValue = "anthropic")
class AnthropicKeyConfiguration {

	@Bean
	@ConditionalOnMissingBean
	SecretsManagerClient secretsManagerClient() {
		return SecretsManagerClient.create();
	}

	@Bean
	AnthropicHttpClientBuilderCustomizer anthropicKey(SecretsManagerClient client,
			@Value("${SECRET_ARN}") String secretArn) {
		Key key = new Key(client, secretArn);
		return http -> http.interceptor(
				chain -> chain.proceed(chain.request().newBuilder().header("X-Api-Key", key.value()).build()));
	}

	private static final class Key {

		private final SecretsManagerClient client;

		private final String secretArn;

		private String value;

		private Instant expires = Instant.MIN;

		Key(SecretsManagerClient client, String secretArn) {
			this.client = client;
			this.secretArn = secretArn;
		}

		synchronized String value() {
			if (Instant.now().isAfter(this.expires)) {
				this.value = load();
				this.expires = Instant.now().plus(Duration.ofMinutes(5));
			}
			return this.value;
		}

		private String load() {
			String key;
			try {
				String secret = this.client.getSecretValue(r -> r.secretId(this.secretArn)).secretString();
				key = new ObjectMapper().readTree(secret).path("anthropicApiKey").asText("");
			}
			catch (Exception ex) {
				throw new IllegalStateException("Could not read the Anthropic API key from Secrets Manager", ex);
			}
			if (key.isBlank() || key.startsWith("CHANGE_ME")) {
				throw new IllegalStateException("The Anthropic API key is not set. Run scripts/set-slack-secrets.sh");
			}
			return key;
		}

	}

}
