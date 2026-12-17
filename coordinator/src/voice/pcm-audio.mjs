import { endianness } from 'node:os';

/**
 * Longest speech audio any part of the path keeps. Nine gpt-4o-mini-tts calls ran 0.061 to 0.086 s per character at
 * speed 1, so the longest legal line (280 code points at speed 0.5) is about 34 to 48 s; a lower ceiling discards a
 * line after the provider has been paid for it.
 */
export const MAX_TTS_AUDIO_SECONDS = 60;
const IS_LITTLE_ENDIAN = endianness() === 'LE';

export function resampleS16leMono(input, sourceRate = 44_100, targetRate = 48_000, maxSeconds = 20) {
	if (!Buffer.isBuffer(input)) throw new TypeError('PCM input must be a Buffer');
	if (input.length % 2 !== 0) throw new TypeError('PCM input must contain complete signed 16-bit samples');
	if (!Number.isSafeInteger(sourceRate) || sourceRate <= 0) throw new TypeError('sourceRate must be positive');
	if (!Number.isSafeInteger(targetRate) || targetRate <= 0) throw new TypeError('targetRate must be positive');
	if (!Number.isFinite(maxSeconds) || maxSeconds <= 0) throw new TypeError('maxSeconds must be positive');
	const sourceSamples = Math.min(input.length / 2, Math.floor(sourceRate * maxSeconds));
	if (sourceSamples === 0) return Buffer.alloc(0);
	const targetSamples = Math.min(
		Math.floor(targetRate * maxSeconds),
		Math.max(1, Math.floor(sourceSamples * targetRate / sourceRate)),
	);
	if (sourceRate === targetRate) {
		const byteLength = targetSamples * 2;
		const output = Buffer.allocUnsafe(byteLength);
		input.copy(output, 0, 0, byteLength);
		return output;
	}
	const output = Buffer.allocUnsafe(targetSamples * 2);
	if (IS_LITTLE_ENDIAN && (output.byteOffset & 1) === 0) {
		let src;
		if ((input.byteOffset & 1) === 0) {
			src = new Int16Array(input.buffer, input.byteOffset, sourceSamples);
		} else {
			const aligned = Buffer.allocUnsafe(sourceSamples * 2);
			input.copy(aligned, 0, 0, sourceSamples * 2);
			src = new Int16Array(aligned.buffer, aligned.byteOffset, sourceSamples);
		}
		const dst = new Int16Array(output.buffer, output.byteOffset, targetSamples);
		if (targetRate === sourceRate * 2) {
			// Exact 2x upsample (e.g. 24 kHz TTS -> 48 kHz voice chat): matches Math.round((left + right) / 2) bit-for-bit.
			const pairCount = Math.min(sourceSamples - 1, targetSamples >> 1);
			for (let i = 0; i < pairCount; i += 1) {
				const left = src[i];
				const right = src[i + 1];
				const outIndex = i << 1;
				dst[outIndex] = left;
				dst[outIndex + 1] = (left + right + 1) >> 1;
			}
			for (let index = pairCount << 1; index < targetSamples; index += 1) {
				const leftIndex = Math.min(sourceSamples - 1, index >> 1);
				const rightIndex = Math.min(sourceSamples - 1, leftIndex + 1);
				dst[index] = (index & 1) === 0 ? src[leftIndex] : (src[leftIndex] + src[rightIndex] + 1) >> 1;
			}
			return output;
		}
		const maxSourceIndex = sourceSamples - 1;
		for (let index = 0; index < targetSamples; index += 1) {
			const sourcePosition = index * sourceRate / targetRate;
			const leftIndex = sourcePosition >= maxSourceIndex ? maxSourceIndex : Math.floor(sourcePosition);
			const rightIndex = leftIndex < maxSourceIndex ? leftIndex + 1 : maxSourceIndex;
			const fraction = sourcePosition - leftIndex;
			const left = src[leftIndex];
			const right = src[rightIndex];
			const sample = Math.round(left + (right - left) * fraction);
			dst[index] = sample < -32_768 ? -32_768 : sample > 32_767 ? 32_767 : sample;
		}
		return output;
	}
	for (let index = 0; index < targetSamples; index += 1) {
		const sourcePosition = index * sourceRate / targetRate;
		const leftIndex = Math.min(sourceSamples - 1, Math.floor(sourcePosition));
		const rightIndex = Math.min(sourceSamples - 1, leftIndex + 1);
		const fraction = sourcePosition - leftIndex;
		const left = input.readInt16LE(leftIndex * 2);
		const right = input.readInt16LE(rightIndex * 2);
		const sample = Math.max(-32_768, Math.min(32_767, Math.round(left + (right - left) * fraction)));
		output.writeInt16LE(sample, index * 2);
	}
	return output;
}
