package dev.agaminggod.mineagen.voiceaddon;

/** Detects speech activity after Opus decoding, before an utterance enters STT. */
final class DecodedPcmSpeechDetector {
	/* Opus can encode frames as short as 2.5 ms at the 48 kHz capture rate. */
	private static final int MIN_VALID_OPUS_FRAME_SAMPLES = 120;
	/* Matches Simple Voice Chat's default -50 dB voice activation threshold closely. */
	private static final int MIN_SPEECH_PEAK = 96;
	private static final int MIN_SPEECH_RMS = 32;
	private static final int ACTIVE_SAMPLE_PERCENT = 1;
	private static final int MIN_ACTIVE_SAMPLES = 2;

	private DecodedPcmSpeechDetector() {
	}

	static boolean hasSpeech(short[] samples) {
		if (samples == null) return false;
		int len = samples.length;
		if (len == 0) return false;
		if (len < MIN_VALID_OPUS_FRAME_SAMPLES) {
			/* Alternate decoders may expose a partial frame. */
			for (int i = 0; i < len; i++) {
				if (samples[i] != 0) return true;
			}
			return false;
		}
		long minimumEnergy = (long) (MIN_SPEECH_RMS * MIN_SPEECH_RMS) * len;
		int minimumActiveSamples = Math.max(
				MIN_ACTIVE_SAMPLES,
				(len * ACTIVE_SAMPLE_PERCENT + 99) / 100
		);
		int activeSamples = 0;
		long energy = 0L;
		int i = 0;
		int limit4 = len - 3;
		for (; i < limit4; i += 4) {
			int s0 = samples[i];
			int s1 = samples[i + 1];
			int s2 = samples[i + 2];
			int s3 = samples[i + 3];
			if ((s0 | s1 | s2 | s3) == 0) continue;
			energy += (long) (s0 * s0) + (long) (s1 * s1) + (long) (s2 * s2) + (long) (s3 * s3);
			if (s0 >= MIN_SPEECH_PEAK || s0 <= -MIN_SPEECH_PEAK) activeSamples++;
			if (s1 >= MIN_SPEECH_PEAK || s1 <= -MIN_SPEECH_PEAK) activeSamples++;
			if (s2 >= MIN_SPEECH_PEAK || s2 <= -MIN_SPEECH_PEAK) activeSamples++;
			if (s3 >= MIN_SPEECH_PEAK || s3 <= -MIN_SPEECH_PEAK) activeSamples++;
			if (activeSamples >= minimumActiveSamples && energy >= minimumEnergy) return true;
		}
		for (; i < len; i++) {
			int s = samples[i];
			if (s == 0) continue;
			energy += (long) (s * s);
			if (s >= MIN_SPEECH_PEAK || s <= -MIN_SPEECH_PEAK) activeSamples++;
		}
		return activeSamples >= minimumActiveSamples && energy >= minimumEnergy;
	}
}
