package io.github.jahwag.slackgateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class MentionTest {

	private static final ObjectMapper JSON = new ObjectMapper();

	@Test
	void keepsMentionsOfOtherPeople() {
		assertEquals("<@UANNA> is on call", Mention.withoutBot("<@UBOT> <@UANNA> is on call", "UBOT"));
		assertEquals("ask <@UANNA|anna>", Mention.withoutBot("<@UBOT|agentcore> ask <@UANNA|anna>", "UBOT"));
	}

	@Test
	void removesOnlyTheLeadingMentionWhenTheBotIdIsUnknown() {
		assertEquals("<@UANNA> is on call", Mention.withoutBot("<@UBOT> <@UANNA> is on call", ""));
	}

	@Test
	void readsTheSlackEventAndSurvivesTheQueue() throws Exception {
		Mention mention = Mention.from(event("\"thread_ts\":\"1.0\","));

		assertEquals(new Mention("Ev1", "T1", "C1", "U1", "2.0", "1.0", "hi <@U2>"), mention);
		assertEquals(mention, JSON.readValue(JSON.writeValueAsString(mention), Mention.class));
	}

	@Test
	void startsAThreadAtTheMessageWhenThereIsNone() throws Exception {
		assertEquals("2.0", Mention.from(event("")).threadTs());
	}

	@Test
	void ignoresBots() throws Exception {
		assertTrue(Mention.isMention(event("")));
		assertFalse(Mention.isMention(event("\"bot_id\":\"B1\",")));
	}

	@Test
	void sessionIdIsAcceptedByAgentCoreAndByTheQueue() throws Exception {
		String id = Mention.from(event("")).sessionId();
		assertTrue(id.matches("[A-Za-z0-9-]{33,128}"), id);
	}

	@Test
	void visibilityFailsClosed() throws Exception {
		assertEquals(Visibility.PUBLIC, Visibility.of(JSON.readTree("{\"is_channel\":true,\"is_private\":false}")));
		assertEquals(Visibility.PRIVATE, Visibility.of(JSON.readTree("{\"is_channel\":true,\"is_private\":true}")));
		assertEquals(Visibility.EXTERNAL, Visibility.of(JSON.readTree("{\"is_channel\":true,\"is_ext_shared\":true}")));
		assertEquals(Visibility.EXTERNAL,
				Visibility.of(JSON.readTree("{\"is_private\":true,\"is_pending_ext_shared\":true}")));
		assertEquals(Visibility.EXTERNAL, Visibility.of(JSON.readTree("{}")));
	}

	static JsonNode event(String extraEventFields) throws Exception {
		return JSON.readTree("""
				{"type":"event_callback","event_id":"Ev1","team_id":"T1",
				 "authorizations":[{"team_id":"T1","user_id":"UBOT","is_bot":true}],
				 "event":{"type":"app_mention",%s"channel":"C1","user":"U1","ts":"2.0","text":"<@UBOT> hi <@U2>"}}
				""".formatted(extraEventFields));
	}

}
