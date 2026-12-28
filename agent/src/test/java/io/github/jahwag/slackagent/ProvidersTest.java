package io.github.jahwag.slackagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.ai.bedrock.converse.BedrockProxyChatModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

/** The application starts with either model provider. */
class ProvidersTest {

	@Nested
	@SpringBootTest(properties = "AGENTCORE_MEMORY_ID=memory-1")
	class Bedrock {

		@MockitoBean
		BedrockAgentCoreClient agentCore;

		@Test
		void isTheDefault(@Autowired ChatModel model) {
			assertThat(model).isInstanceOf(BedrockProxyChatModel.class);
		}

	}

	@Nested
	@SpringBootTest(properties = { "AGENTCORE_MEMORY_ID=memory-1", "LLM_PROVIDER=anthropic", "SECRET_ARN=secret-1" })
	class Anthropic {

		static final List<String> KEYS = new CopyOnWriteArrayList<>();

		static HttpServer api;

		@MockitoBean
		BedrockAgentCoreClient agentCore;

		@MockitoBean
		SecretsManagerClient secrets;

		@DynamicPropertySource
		static void anthropicApi(DynamicPropertyRegistry registry) throws Exception {
			api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			api.createContext("/", exchange -> {
				KEYS.addAll(exchange.getRequestHeaders().get("X-Api-Key"));
				byte[] body = """
						{"id":"m1","type":"message","role":"assistant","model":"claude","stop_reason":"end_turn",
						 "content":[{"type":"text","text":"hello"}],"usage":{"input_tokens":1,"output_tokens":1}}
						""".getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().add("Content-Type", "application/json");
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
				exchange.close();
			});
			api.start();
			registry.add("spring.ai.anthropic.base-url", () -> "http://127.0.0.1:" + api.getAddress().getPort());
		}

		@AfterAll
		static void stop() {
			api.stop(0);
		}

		@Test
		void readsTheKeyOnTheFirstRequestAndNotAtStartup(@Autowired ChatModel model) {
			verifyNoInteractions(this.secrets);
			when(this.secrets.getSecretValue(any(Consumer.class)))
				.thenReturn(GetSecretValueResponse.builder().secretString("{\"anthropicApiKey\":\"sk-real\"}").build());

			assertThat(model.call("hi")).isEqualTo("hello");
			assertThat(KEYS).containsExactly("sk-real");
		}

	}

}
