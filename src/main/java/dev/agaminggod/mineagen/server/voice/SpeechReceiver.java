package dev.agaminggod.mineagen.server.voice;

/** Who gets the sound of a player's microphone to turn it into text. A player agrees to one of these, not to microphones in general. */
public enum SpeechReceiver {
	OPENAI("goes to OpenAI, which turns it into text"),
	/** The coordinator's older setting: Deepgram when a key for it is set, first or as a fallback, else the local speech program. */
	DEEPGRAM_OR_LOCAL("goes to Deepgram, which turns it into text, or stays on the server's own computer if the server has no Deepgram key"),
	/** The owner started the coordinator or the speech service by hand, so its settings are not known here. */
	UNKNOWN("goes to the speech service this server's owner set up, such as OpenAI or Deepgram");

	private final String sentence;

	SpeechReceiver(String sentence) { this.sentence = sentence; }

	/** The rest of a sentence that starts with "What you say near them". */
	public String sentence() { return sentence; }
}
