package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.server.voice.SpeechReceiver;

public final class VoiceConsentCommandVerification {
	private VoiceConsentCommandVerification() {
	}

	public static int verify() {
		assertEquals(
				"Agents can now hear your microphone on this world, also after you rejoin. What you say near them goes to OpenAI, which turns it into text. Turn it off with /mineagen voice-consent off",
				AgentCommands.voiceConsentConfirmation(true, SpeechReceiver.OPENAI),
				"turning the microphone on says how long it lasts, where speech goes and how to stop it"
		);
		assertEquals(
				"Agents can't hear your microphone on this world.",
				AgentCommands.voiceConsentConfirmation(false, SpeechReceiver.OPENAI),
				"turning the microphone off is confirmed plainly"
		);
		assertEquals(
				"Agents can't hear your microphone. To let them, type /mineagen voice-consent on",
				AgentCommands.MICROPHONE_OFF_NOTICE,
				"the join line names the command that changes it"
		);
		assertEquals(
				"VOICE_UNAVAILABLE: Install and start the Mineagen Voice add-on with Simple Voice Chat",
				AgentCommands.voiceUnavailableMessage(),
				"missing optional voice components report an actionable error"
		);
		return 4;
	}

	private static void assertEquals(String expected, String actual, String label) {
		if (!expected.equals(actual)) {
			throw new AssertionError(label + ": expected " + expected + ", got " + actual);
		}
	}
}
