package dev.agaminggod.mineagen.server.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

public final class BridgeEnvelopeCodec {
	public static final int MAX_LINE_BYTES = 65_536;
	private static final int SMALL_FRAME_HINT = 512;
	private static final int MAX_POOLED_BUFFER = 131_072;
	// 256 queued specs: escaped 4096-character requests, 64 identifiers (256 chars),
	// 16 predicate leaves with 16 properties of 64+128 chars, plus current goal and metadata fit below this bound.
	static final int MAX_REGISTRY_ENTRY_BYTES = 128 * 1024 * 1024;
	static final int REGISTRY_FRAGMENT_BYTES = 24 * 1024;
	static final int MAX_REGISTRY_AGENTS = 1024;
	private static final Set<String> FRAGMENTED_TYPES = Set.of("registry_entry", "agent_registered", "goal_control", "conversation_wake");
	private static final Set<String> FIELDS = Set.of(
			"protocolVersion", "serverInstanceId", "agentId", "type", "messageId", "payload"
	);
	private static final Gson GSON = new GsonBuilder().serializeNulls().create();

	// Pre-encoded ASCII envelope field prefixes matching exact Gson field order.
	private static final byte[] PREFIX_PROTOCOL = "{\"protocolVersion\":".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] PREFIX_SERVER = ",\"serverInstanceId\":".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] PREFIX_AGENT = ",\"agentId\":".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] PREFIX_TYPE = ",\"type\":".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] PREFIX_MESSAGE = ",\"messageId\":".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] PREFIX_PAYLOAD = ",\"payload\":".getBytes(StandardCharsets.US_ASCII);
	private static final int ENVELOPE_FIXED_OVERHEAD = PREFIX_PROTOCOL.length + PREFIX_SERVER.length
			+ PREFIX_AGENT.length + PREFIX_TYPE.length + PREFIX_MESSAGE.length + PREFIX_PAYLOAD.length + 1;
	private static final byte[] NULL_BYTES = "null".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] TRUE_BYTES = "true".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] FALSE_BYTES = "false".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

	// HTML-safe escape table for ASCII < 128 matching Gson's default JsonWriter HTML_SAFE_REPLACEMENT_CHARS.
	private static final byte[][] ASCII_ESCAPES = new byte[128][];
	static {
		for (int i = 0; i < 0x20; i++) {
			ASCII_ESCAPES[i] = String.format("\\u%04x", i).getBytes(StandardCharsets.US_ASCII);
		}
		ASCII_ESCAPES['"'] = "\\\"".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\\'] = "\\\\".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\t'] = "\\t".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\b'] = "\\b".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\n'] = "\\n".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\r'] = "\\r".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\f'] = "\\f".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['<'] = "\\u003c".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['>'] = "\\u003e".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['&'] = "\\u0026".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['='] = "\\u003d".getBytes(StandardCharsets.US_ASCII);
		ASCII_ESCAPES['\''] = "\\u0027".getBytes(StandardCharsets.US_ASCII);
	}
	private static final byte[] ESC_2028 = "\\u2028".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] ESC_2029 = "\\u2029".getBytes(StandardCharsets.US_ASCII);

	private static final ThreadLocal<FastUtf8Writer> THREAD_WRITER = ThreadLocal.withInitial(() -> new FastUtf8Writer(4096));

	/** Size of the last observation frame plus slack, so the next one is written without regrowing its buffer. */
	private volatile int observationFrameHint = SMALL_FRAME_HINT;

	public BridgeEnvelope decode(String line) {
		if (line == null || utf8LengthExceeds(line, MAX_LINE_BYTES)) {
			throw new BridgeProtocolException("LINE_TOO_LARGE", "Protocol line exceeds " + MAX_LINE_BYTES + " bytes");
		}
		JsonElement parsed;
		try {
			parsed = FastJsonParser.parseStrict(line);
		} catch (BridgeProtocolException exception) {
			throw exception;
		} catch (RuntimeException exception) {
			throw new BridgeProtocolException("MALFORMED_JSON", "Protocol line is not valid JSON", exception);
		}
		if (!parsed.isJsonObject()) {
			throw new BridgeProtocolException("INVALID_ENVELOPE", "Protocol envelope must be an object");
		}
		JsonObject object = parsed.getAsJsonObject();
		for (String field : FIELDS) {
			if (!object.has(field)) {
				throw new BridgeProtocolException("MISSING_FIELD", "Missing envelope field: " + field);
			}
		}
		if (object.size() != FIELDS.size()) {
			for (String field : object.keySet()) {
				if (!FIELDS.contains(field)) {
					throw new BridgeProtocolException("INVALID_FIELD", "Unknown envelope field: " + field);
				}
			}
		}
		if (!object.get("payload").isJsonObject()) {
			throw new BridgeProtocolException("INVALID_FIELD", "payload must be an object");
		}
		return BridgeEnvelope.fromDecoded(
				requiredInteger(object, "protocolVersion"),
				requiredString(object, "serverInstanceId"),
				requiredString(object, "agentId"),
				requiredString(object, "type"),
				requiredString(object, "messageId"),
				object.getAsJsonObject("payload")
		);
	}

	private static boolean utf8LengthExceeds(String s, int limit) {
		int len = s.length();
		if (len * 3 <= limit) return false;
		if (len > limit) return true;
		int bytes = 0;
		for (int i = 0; i < len; i++) {
			char c = s.charAt(i);
			if (c < 0x80) {
				bytes++;
			} else if (c < 0x800) {
				bytes += 2;
			} else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
				bytes += 4;
				i++;
			} else if (Character.isSurrogate(c)) {
				bytes++;
			} else {
				bytes += 3;
			}
			if (bytes > limit) return true;
		}
		return false;
	}

	private static String requiredString(JsonObject object, String field) {
		JsonElement el = object.get(field);
		if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
			throw new BridgeProtocolException("INVALID_FIELD", field + " must be a JSON string");
		}
		return el.getAsString();
	}

	private static int requiredInteger(JsonObject object, String field) {
		JsonElement el = object.get(field);
		if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
			throw new BridgeProtocolException("INVALID_FIELD", field + " must be a JSON number");
		}
		Number num = el.getAsJsonPrimitive().getAsNumber();
		if (num instanceof Long l) {
			long v = l;
			if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
				throw new BridgeProtocolException("INVALID_FIELD", field + " must be an integer");
			}
			return (int) v;
		}
		if (num instanceof Integer i) return i;
		try {
			return el.getAsBigDecimal().intValueExact();
		} catch (ArithmeticException exception) {
			throw new BridgeProtocolException("INVALID_FIELD", field + " must be an integer", exception);
		}
	}

	public String encode(BridgeEnvelope envelope) {
		return encodeFrame(envelope).utf8();
	}

	/** Returns the exact UTF-8 wire size, including the newline frame delimiter. */
	public int encodedBytes(BridgeEnvelope envelope) {
		return encodedFrameUnchecked(envelope).byteLength();
	}

	/** Returns the exact UTF-8 JSON line size, excluding the newline frame delimiter. */
	public int encodedLineBytes(BridgeEnvelope envelope) {
		return encodedFrameUnchecked(envelope).byteLength() - 1;
	}

	/**
	 * Returns an exact UTF-8 JSON line size for a transient payload probe without allocating an
	 * envelope, defensive payload copy, or disposable newline frame. The metadata values are owned
	 * by the caller for the duration of this call; callers that need envelope validation should use
	 * {@link #encodedLineBytes(BridgeEnvelope)} instead.
	 */
	int encodedLineBytesForPayload(
			int protocolVersion,
			String serverInstanceId,
			String agentId,
			String type,
			String messageId,
			JsonObject payload
	) {
		Objects.requireNonNull(serverInstanceId, "serverInstanceId must not be null");
		Objects.requireNonNull(agentId, "agentId must not be null");
		Objects.requireNonNull(type, "type must not be null");
		Objects.requireNonNull(messageId, "messageId must not be null");
		Objects.requireNonNull(payload, "payload must not be null");
		return ENVELOPE_FIXED_OVERHEAD
				+ longDecimalLength(protocolVersion)
				+ quotedStringBytes(serverInstanceId)
				+ quotedStringBytes(agentId)
				+ quotedStringBytes(type)
				+ quotedStringBytes(messageId)
				+ elementBytes(payload);
	}

	/** Preflight logical publication before lifecycle commit; fragments consume one queue slot. */
	long publicationBytes(BridgeEnvelope envelope, boolean registryFragments) {
		if ("hello_ack".equals(envelope.type())) {
			JsonArray registry = envelope.payloadView().getAsJsonArray("registry");
			if (registry.size() > MAX_REGISTRY_AGENTS) throw new BridgeProtocolException("REGISTRY_CAP_EXCEEDED", "Registry exceeds configured protocol capacity");
			JsonObject header = registryHeader(envelope);
			long bytes = encodeFrame(new BridgeEnvelope(2, envelope.serverInstanceId(), "server", "hello_ack", envelope.messageId(), header)).byteLength();
			for (JsonElement entry : registry) {
				// Validate generated entry metadata before any snapshot frame becomes visible.
				JsonObject record = entry.getAsJsonObject();
				new BridgeEnvelope(2, envelope.serverInstanceId(), record.get("agentId").getAsString(), "registry_entry", "server-entry", new JsonObject());
				bytes += registryEntryBytes(entry).length;
			}
			bytes += Math.max(0, registry.size() - 1);
			if (!registryFragments && bytes - 1 > MAX_LINE_BYTES) throw capabilityRequired();
			if (registryFragments && bytes - 1 > MAX_LINE_BYTES) {
				header.addProperty("registryCount", registry.size());
				encodeFrame(new BridgeEnvelope(2, envelope.serverInstanceId(), "server", "hello_ack", envelope.messageId(), header));
			}
			return bytes;
		}
		if (FRAGMENTED_TYPES.contains(envelope.type())) {
			long bytes = registryEntryBytes(envelope.payloadView()).length
					+ encodeFrame(new BridgeEnvelope(2, envelope.serverInstanceId(), envelope.agentId(), envelope.type(), envelope.messageId(), new JsonObject())).byteLength() - 2L;
			if (!registryFragments && bytes - 1 > MAX_LINE_BYTES) throw capabilityRequired();
			return bytes;
		}
		return encodeFrame(envelope).byteLength();
	}

	void preflightRegistryEntry(String serverInstanceId, JsonObject payload) {
		new BridgeEnvelope(2, serverInstanceId, payload.get("agentId").getAsString(), "registry_entry", "server-entry", new JsonObject());
		registryEntryBytes(payload);
	}

	/** Keeps only a small legacy-hello candidate and one current registry entry in serialized form. */
	void writeRegistrySnapshot(BridgeEnvelope header, int count, Iterable<JsonObject> records,
			Supplier<String> nextId, OutputStream output) throws IOException {
		if (count < 0 || count > MAX_REGISTRY_AGENTS) throw new BridgeProtocolException("REGISTRY_CAP_EXCEEDED", "Registry exceeds configured protocol capacity");
		JsonArray candidate = new JsonArray();
		long bytes = encodeFrame(header).byteLength();
		var remaining = records.iterator();
		while (remaining.hasNext()) {
			JsonObject entry = remaining.next();
			bytes += registryEntryBytes(entry).length + (candidate.isEmpty() ? 0 : 1);
			candidate.add(entry);
			if (bytes - 1 > MAX_LINE_BYTES) break;
		}
		if (bytes - 1 <= MAX_LINE_BYTES) {
			JsonObject small = header.payload(); small.add("registry", candidate);
			output.write(encodeFrame(new BridgeEnvelope(2, header.serverInstanceId(), "server", "hello_ack", header.messageId(), small)).bytesView());
			return;
		}
		JsonObject begin = header.payload(); begin.addProperty("registryCount", count);
		output.write(encodeFrame(new BridgeEnvelope(2, header.serverInstanceId(), "server", "hello_ack", header.messageId(), begin)).bytesView());
		for (JsonElement entry : candidate) writeRegistryEntry(header.serverInstanceId(), entry.getAsJsonObject(), nextId, output);
		candidate = null;
		while (remaining.hasNext()) writeRegistryEntry(header.serverInstanceId(), remaining.next(), nextId, output);
		JsonObject complete = new JsonObject(); complete.addProperty("replyTo", header.messageId()); complete.addProperty("count", count);
		output.write(encodeFrame(new BridgeEnvelope(2, header.serverInstanceId(), "server", "registry_complete", nextId.get(), complete)).bytesView());
	}

	private void writeRegistryEntry(String serverInstanceId, JsonObject payload, Supplier<String> nextId, OutputStream output) throws IOException {
		writePublication(new BridgeEnvelope(2, serverInstanceId, payload.get("agentId").getAsString(), "registry_entry", nextId.get(), payload), true, nextId, output);
	}

	private static BridgeProtocolException capabilityRequired() {
		return new BridgeProtocolException("REGISTRY_FRAGMENT_CAPABILITY_REQUIRED", "Coordinator must negotiate registryFragments to receive this registry or goal queue");
	}

	private static JsonObject registryHeader(BridgeEnvelope envelope) {
		JsonObject header = new JsonObject();
		for (var entry : envelope.payloadView().entrySet()) {
			if (!"registry".equals(entry.getKey())) header.add(entry.getKey(), entry.getValue());
		}
		header.add("registry", new JsonArray());
		return header;
	}

	private static byte[] registryEntryBytes(JsonElement payload) {
		byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
		if (bytes.length > MAX_REGISTRY_ENTRY_BYTES) throw new BridgeProtocolException("REGISTRY_ENTRY_TOO_LARGE", "Registry entry exceeds the schema-derived byte bound");
		return bytes;
	}

	/** Stream one logical message completely before the writer takes the next publication. */
	void writePublication(BridgeEnvelope envelope, boolean registryFragments, Supplier<String> nextId, OutputStream output) throws IOException {
		long publicationBytes = publicationBytes(envelope, registryFragments);
		if ("hello_ack".equals(envelope.type()) && registryFragments && publicationBytes - 1 > MAX_LINE_BYTES) {
			JsonObject begin = registryHeader(envelope);
			JsonArray registry = envelope.payloadView().getAsJsonArray("registry");
			begin.addProperty("registryCount", registry.size());
			output.write(encodeFrame(new BridgeEnvelope(2, envelope.serverInstanceId(), "server", "hello_ack", envelope.messageId(), begin)).bytesView());
			for (JsonElement entry : registry) {
				JsonObject payload = entry.getAsJsonObject();
				BridgeEnvelope record = new BridgeEnvelope(2, envelope.serverInstanceId(), payload.get("agentId").getAsString(), "registry_entry", nextId.get(), payload);
				writePublication(record, true, nextId, output);
			}
			JsonObject complete = new JsonObject();
			complete.addProperty("replyTo", envelope.messageId());
			complete.addProperty("count", registry.size());
			output.write(encodeFrame(new BridgeEnvelope(2, envelope.serverInstanceId(), "server", "registry_complete", nextId.get(), complete)).bytesView());
			return;
		}
		if (publicationBytes - 1 <= MAX_LINE_BYTES) {
			output.write(encodeFrame(envelope).bytesView());
			return;
		}
		byte[] bytes = registryEntryBytes(envelope.payloadView());
		for (int offset = 0, index = 0; offset < bytes.length; offset += REGISTRY_FRAGMENT_BYTES, index++) {
			JsonObject part = new JsonObject();
			part.addProperty("messageId", envelope.messageId());
			part.addProperty("type", envelope.type());
			part.addProperty("index", index);
			part.addProperty("totalBytes", bytes.length);
			part.addProperty("data", Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + REGISTRY_FRAGMENT_BYTES))));
			output.write(encodeFrame(new BridgeEnvelope(2, envelope.serverInstanceId(), envelope.agentId(), "registry_fragment", nextId.get(), part)).bytesView());
		}
	}

	public EncodedFrame encodeFrame(BridgeEnvelope envelope) {
		EncodedFrame encoded = encodedFrameUnchecked(envelope);
		if (encoded.byteLength() - 1 > MAX_LINE_BYTES) {
			throw new BridgeProtocolException("LINE_TOO_LARGE", "Encoded protocol line exceeds " + MAX_LINE_BYTES + " UTF-8 bytes");
		}
		return encoded;
	}

	private EncodedFrame encodedFrameUnchecked(BridgeEnvelope envelope) {
		BridgeEnvelope checked = Objects.requireNonNull(envelope, "envelope must not be null");
		EncodedFrame cached = checked.encodedFrame();
		if (cached != null) return cached;
		boolean observation = "observation".equals(checked.type());
		FastUtf8Writer writer = THREAD_WRITER.get();
		writer.reset(observation ? observationFrameHint : SMALL_FRAME_HINT);
		writer.writeRaw(PREFIX_PROTOCOL);
		writer.writeLong(checked.protocolVersion());
		writer.writeRaw(PREFIX_SERVER);
		writer.writeQuotedString(checked.serverInstanceId());
		writer.writeRaw(PREFIX_AGENT);
		writer.writeQuotedString(checked.agentId());
		writer.writeRaw(PREFIX_TYPE);
		writer.writeQuotedString(checked.type());
		writer.writeRaw(PREFIX_MESSAGE);
		writer.writeQuotedString(checked.messageId());
		writer.writeRaw(PREFIX_PAYLOAD);
		writer.writeElement(checked.payloadView());
		writer.writeByte('}');
		writer.writeByte('\n');
		byte[] wireBytes = writer.copyAndTrim();
		if (observation) observationFrameHint = wireBytes.length + (wireBytes.length >> 3);
		EncodedFrame encoded = new EncodedFrame(wireBytes);
		checked.cacheEncodedFrame(encoded);
		return checked.encodedFrame();
	}

	// --- Zero-allocation exact Gson UTF-8 byte sizing ---

	public static int jsonElementUtf8Bytes(JsonElement el) {
		return elementBytes(el);
	}

	static int elementBytes(JsonElement el) {
		if (el == null || el.isJsonNull()) return 4;
		if (el instanceof JsonPrimitive p) return primitiveBytes(p);
		if (el instanceof JsonObject obj) {
			int size = obj.size();
			if (size == 0) return 2;
			int total = 2 + (size - 1);
			for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
				total += quotedStringBytes(e.getKey()) + 1 + elementBytes(e.getValue());
			}
			return total;
		}
		if (el instanceof JsonArray arr) {
			int size = arr.size();
			if (size == 0) return 2;
			int total = 2 + (size - 1);
			for (int i = 0; i < size; i++) total += elementBytes(arr.get(i));
			return total;
		}
		return 4;
	}

	private static int primitiveBytes(JsonPrimitive p) {
		if (p.isString()) return quotedStringBytes(p.getAsString());
		if (p.isBoolean()) return p.getAsBoolean() ? 4 : 5;
		Number num = p.getAsNumber();
		if (num instanceof Integer || num instanceof Long || num instanceof Short || num instanceof Byte) {
			return longDecimalLength(num.longValue());
		}
		if (num instanceof Double d) {
			double v = d;
			if (!Double.isFinite(v)) throw new IllegalArgumentException("Numeric values must be finite, but was " + v);
		} else if (num instanceof Float f) {
			float v = f;
			if (!Float.isFinite(v)) throw new IllegalArgumentException("Numeric values must be finite, but was " + v);
		}
		return num.toString().length();
	}

	private static int quotedStringBytes(String s) {
		int len = s.length();
		int extra = 2;
		for (int i = 0; i < len; i++) {
			char c = s.charAt(i);
			if (c >= 0x20 && c < 0x80) {
				if (c == '"' || c == '\\') extra += 1;
				else if (c == '<' || c == '>' || c == '&' || c == '=' || c == '\'') extra += 5;
			} else if (c < 0x20) {
				extra += (c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t') ? 1 : 5;
			} else if (c < 0x800) {
				extra += 1;
			} else if (c == '\u2028' || c == '\u2029') {
				extra += 5;
			} else if (Character.isHighSurrogate(c)) {
				if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
					extra += 2;
					i++;
				}
			} else if (!Character.isLowSurrogate(c)) {
				extra += 2;
			}
		}
		return len + extra;
	}

	private static int longDecimalLength(long v) {
		if (v == Long.MIN_VALUE) return 20;
		int len = 1;
		if (v < 0L) { len = 2; v = -v; }
		if (v >= 100_000_000L) { len += 8; v /= 100_000_000L; }
		if (v >= 10_000L) { len += 4; v /= 10_000L; }
		if (v >= 100L) { len += 2; v /= 100L; }
		if (v >= 10L) len += 1;
		return len;
	}

	// --- Direct UTF-8 JSON serializer matching Gson serializeNulls() + HTML-safe escaping byte-for-byte ---

	private static final class FastUtf8Writer {
		private byte[] buf;
		private int pos;
		private final byte[] numScratch = new byte[24];

		FastUtf8Writer(int initialCapacity) {
			this.buf = new byte[initialCapacity];
		}

		void reset(int hint) {
			this.pos = 0;
			if (buf.length < hint) buf = new byte[Math.max(hint, buf.length << 1)];
		}

		byte[] copyAndTrim() {
			byte[] result = Arrays.copyOf(buf, pos);
			if (buf.length > MAX_POOLED_BUFFER) buf = new byte[4096];
			return result;
		}

		private void ensure(int extra) {
			int needed = pos + extra;
			if (needed > buf.length) {
				int next = buf.length << 1;
				while (next < needed) next <<= 1;
				buf = Arrays.copyOf(buf, next);
			}
		}

		void writeByte(int b) {
			ensure(1);
			buf[pos++] = (byte) b;
		}

		void writeRaw(byte[] raw) {
			int n = raw.length;
			ensure(n);
			System.arraycopy(raw, 0, buf, pos, n);
			pos += n;
		}

		void writeAsciiString(String s) {
			int n = s.length();
			ensure(n);
			byte[] b = buf;
			int p = pos;
			for (int i = 0; i < n; i++) b[p++] = (byte) s.charAt(i);
			pos = p;
		}

		void writeLong(long v) {
			if (v == 0L) { writeByte('0'); return; }
			if (v == Long.MIN_VALUE) { writeAsciiString("-9223372036854775808"); return; }
			boolean neg = v < 0L;
			if (neg) v = -v;
			int idx = numScratch.length;
			while (v > 0L) {
				long q = v / 10L;
				numScratch[--idx] = (byte) ('0' + (v - q * 10L));
				v = q;
			}
			if (neg) numScratch[--idx] = '-';
			int len = numScratch.length - idx;
			ensure(len);
			System.arraycopy(numScratch, idx, buf, pos, len);
			pos += len;
		}

		void writeQuotedString(String s) {
			int len = s.length();
			ensure(len + 2);
			byte[] b = buf;
			int p = pos;
			b[p++] = '"';
			int i = 0;
			// Fast ASCII unescaped prefix/whole-string loop (covers >99% of JSON keys and IDs).
			for (; i < len; i++) {
				char c = s.charAt(i);
				if (c >= 0x20 && c < 0x80 && c != '"' && c != '\\' && c != '<' && c != '>' && c != '&' && c != '=' && c != '\'') {
					b[p++] = (byte) c;
				} else {
					break;
				}
			}
			if (i == len) {
				b[p++] = '"';
				pos = p;
				return;
			}
			pos = p;
			for (; i < len; i++) {
				char c = s.charAt(i);
				if (c < 0x80) {
					byte[] esc = ASCII_ESCAPES[c];
					if (esc == null) {
						ensure(1);
						buf[pos++] = (byte) c;
					} else {
						writeRaw(esc);
					}
				} else if (c < 0x800) {
					ensure(2);
					buf[pos++] = (byte) (0xC0 | (c >> 6));
					buf[pos++] = (byte) (0x80 | (c & 0x3F));
				} else if (c == '\u2028') {
					writeRaw(ESC_2028);
				} else if (c == '\u2029') {
					writeRaw(ESC_2029);
				} else if (Character.isHighSurrogate(c)) {
					if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
						int cp = Character.toCodePoint(c, s.charAt(++i));
						ensure(4);
						buf[pos++] = (byte) (0xF0 | (cp >> 18));
						buf[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
						buf[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
						buf[pos++] = (byte) (0x80 | (cp & 0x3F));
					} else {
						writeByte('?');
					}
				} else if (Character.isLowSurrogate(c)) {
					writeByte('?');
				} else {
					ensure(3);
					buf[pos++] = (byte) (0xE0 | (c >> 12));
					buf[pos++] = (byte) (0x80 | ((c >> 6) & 0x3F));
					buf[pos++] = (byte) (0x80 | (c & 0x3F));
				}
			}
			writeByte('"');
		}

		void writeElement(JsonElement el) {
			if (el == null || el.isJsonNull()) {
				writeRaw(NULL_BYTES);
				return;
			}
			if (el instanceof JsonPrimitive p) {
				if (p.isString()) {
					writeQuotedString(p.getAsString());
				} else if (p.isBoolean()) {
					writeRaw(p.getAsBoolean() ? TRUE_BYTES : FALSE_BYTES);
				} else {
					Number num = p.getAsNumber();
					if (num instanceof Integer || num instanceof Long || num instanceof Short || num instanceof Byte) {
						writeLong(num.longValue());
					} else {
						if (num instanceof Double d && !Double.isFinite(d)) {
							throw new IllegalArgumentException("Numeric values must be finite, but was " + d);
						}
						if (num instanceof Float f && !Float.isFinite(f)) {
							throw new IllegalArgumentException("Numeric values must be finite, but was " + f);
						}
						writeAsciiString(num.toString());
					}
				}
				return;
			}
			if (el instanceof JsonObject obj) {
				writeByte('{');
				boolean first = true;
				for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
					if (!first) writeByte(',');
					first = false;
					writeQuotedString(e.getKey());
					writeByte(':');
					writeElement(e.getValue());
				}
				writeByte('}');
				return;
			}
			if (el instanceof JsonArray arr) {
				writeByte('[');
				for (int i = 0, n = arr.size(); i < n; i++) {
					if (i > 0) writeByte(',');
					writeElement(arr.get(i));
				}
				writeByte(']');
				return;
			}
			writeRaw(NULL_BYTES);
		}
	}

	// --- Fast strict RFC-8259 JSON parser: zero StringReader/JsonReader/HashSet allocations, duplicate-key strict ---

	private static final class FastJsonParser {
		private final String s;
		private final int len;
		private int pos;
		private StringBuilder sb;

		private FastJsonParser(String s) {
			this.s = s;
			this.len = s.length();
		}

		static JsonElement parseStrict(String line) {
			FastJsonParser p = new FastJsonParser(line);
			p.skipWs();
			if (p.pos >= p.len) throw malformed("Empty JSON");
			JsonElement value = p.readValue(0);
			p.skipWs();
			if (p.pos != p.len) throw malformed("Protocol line has trailing content");
			return value;
		}

		private static BridgeProtocolException malformed(String msg) {
			return new BridgeProtocolException("MALFORMED_JSON", msg);
		}

		private void skipWs() {
			while (pos < len) {
				char c = s.charAt(pos);
				if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
				else break;
			}
		}

		private JsonElement readValue(int depth) {
			if (depth >= 64) return readValueIterative();
			skipWs();
			if (pos >= len) throw malformed("Unexpected end of JSON");
			return switch (s.charAt(pos)) {
				case '{' -> readObject(depth + 1);
				case '[' -> readArray(depth + 1);
				case '"' -> new JsonPrimitive(readString());
				case 't' -> readTrue();
				case 'f' -> readFalse();
				case 'n' -> readNull();
				case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> readNumber();
				default -> throw malformed("Protocol line has an invalid JSON token");
			};
		}

		// Iterative fallback for deeply nested JSON so valid lines within MAX_LINE_BYTES never fail with depth errors or StackOverflowError.
		private JsonElement readValueIterative() {
			java.util.ArrayList<JsonElement> stack = new java.util.ArrayList<>();
			java.util.ArrayList<String> keys = new java.util.ArrayList<>();
			while (true) {
				skipWs();
				if (pos >= len) throw malformed("Unexpected end of JSON");
				char c = s.charAt(pos);
				JsonElement value;
				if (c == '{') {
					pos++;
					JsonObject obj = new JsonObject();
					skipWs();
					if (pos < len && s.charAt(pos) == '}') {
						pos++;
						value = obj;
					} else {
						if (pos >= len || s.charAt(pos) != '"') throw malformed("Expected field name");
						String name = readString();
						skipWs();
						if (pos >= len || s.charAt(pos) != ':') throw malformed("Expected ':'");
						pos++;
						stack.add(obj);
						keys.add(name);
						continue;
					}
				} else if (c == '[') {
					pos++;
					JsonArray arr = new JsonArray();
					skipWs();
					if (pos < len && s.charAt(pos) == ']') {
						pos++;
						value = arr;
					} else {
						stack.add(arr);
						keys.add(null);
						continue;
					}
				} else {
					value = switch (c) {
						case '"' -> new JsonPrimitive(readString());
						case 't' -> readTrue();
						case 'f' -> readFalse();
						case 'n' -> readNull();
						case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> readNumber();
						default -> throw malformed("Protocol line has an invalid JSON token");
					};
				}
				while (true) {
					if (stack.isEmpty()) return value;
					int top = stack.size() - 1;
					JsonElement parent = stack.get(top);
					if (parent instanceof JsonObject obj) {
						String key = keys.get(top);
						if (obj.asMap().put(key, value) != null) {
							throw new BridgeProtocolException("DUPLICATE_FIELD", "Duplicate JSON field: " + key);
						}
						skipWs();
						if (pos >= len) throw malformed("Unterminated object");
						char next = s.charAt(pos++);
						if (next == '}') {
							stack.remove(top);
							keys.remove(top);
							value = obj;
							continue;
						}
						if (next != ',') throw malformed("Expected ',' or '}'");
						skipWs();
						if (pos >= len || s.charAt(pos) != '"') throw malformed("Expected field name");
						String nextKey = readString();
						skipWs();
						if (pos >= len || s.charAt(pos) != ':') throw malformed("Expected ':'");
						pos++;
						keys.set(top, nextKey);
						break;
					} else {
						JsonArray arr = (JsonArray) parent;
						arr.add(value);
						skipWs();
						if (pos >= len) throw malformed("Unterminated array");
						char next = s.charAt(pos++);
						if (next == ']') {
							stack.remove(top);
							keys.remove(top);
							value = arr;
							continue;
						}
						if (next != ',') throw malformed("Expected ',' or ']'");
						break;
					}
				}
			}
		}

		private JsonObject readObject(int depth) {
			pos++; // '{'
			JsonObject obj = new JsonObject();
			Map<String, JsonElement> map = obj.asMap();
			skipWs();
			if (pos < len && s.charAt(pos) == '}') {
				pos++;
				return obj;
			}
			while (true) {
				skipWs();
				if (pos >= len || s.charAt(pos) != '"') throw malformed("Expected field name");
				String name = readString();
				skipWs();
				if (pos >= len || s.charAt(pos) != ':') throw malformed("Expected ':'");
				pos++;
				JsonElement val = readValue(depth);
				if (map.put(name, val) != null) {
					throw new BridgeProtocolException("DUPLICATE_FIELD", "Duplicate JSON field: " + name);
				}
				skipWs();
				if (pos >= len) throw malformed("Unterminated object");
				char next = s.charAt(pos++);
				if (next == '}') return obj;
				if (next != ',') throw malformed("Expected ',' or '}'");
			}
		}

		private JsonArray readArray(int depth) {
			pos++; // '['
			JsonArray arr = new JsonArray();
			skipWs();
			if (pos < len && s.charAt(pos) == ']') {
				pos++;
				return arr;
			}
			while (true) {
				arr.add(readValue(depth));
				skipWs();
				if (pos >= len) throw malformed("Unterminated array");
				char next = s.charAt(pos++);
				if (next == ']') return arr;
				if (next != ',') throw malformed("Expected ',' or ']'");
			}
		}

		private String readString() {
			pos++; // '"'
			int start = pos;
			while (pos < len) {
				char c = s.charAt(pos);
				if (c == '"') return s.substring(start, pos++);
				if (c == '\\') return readEscapedString(start);
				if (c < 0x20) throw malformed("Unescaped control character in string");
				pos++;
			}
			throw malformed("Unterminated string");
		}

		private String readEscapedString(int start) {
			if (sb == null) sb = new StringBuilder(64);
			else sb.setLength(0);
			sb.append(s, start, pos);
			while (pos < len) {
				char c = s.charAt(pos++);
				if (c == '"') return sb.toString();
				if (c == '\\') {
					if (pos >= len) throw malformed("Unterminated escape");
					char esc = s.charAt(pos++);
					switch (esc) {
						case '"', '\\', '/' -> sb.append(esc);
						case 'b' -> sb.append('\b');
						case 'f' -> sb.append('\f');
						case 'n' -> sb.append('\n');
						case 'r' -> sb.append('\r');
						case 't' -> sb.append('\t');
						case 'u' -> {
							if (pos + 4 > len) throw malformed("Incomplete unicode escape");
							int code = (hexVal(s.charAt(pos)) << 12) | (hexVal(s.charAt(pos + 1)) << 8)
									| (hexVal(s.charAt(pos + 2)) << 4) | hexVal(s.charAt(pos + 3));
							pos += 4;
							sb.append((char) code);
						}
						default -> throw malformed("Invalid escape character");
					}
				} else if (c < 0x20) {
					throw malformed("Unescaped control character in string");
				} else {
					sb.append(c);
				}
			}
			throw malformed("Unterminated string");
		}

		private static int hexVal(char c) {
			if (c >= '0' && c <= '9') return c - '0';
			if (c >= 'a' && c <= 'f') return c - 'a' + 10;
			if (c >= 'A' && c <= 'F') return c - 'A' + 10;
			throw malformed("Invalid hex digit");
		}

		private JsonPrimitive readTrue() {
			if (pos + 4 <= len && s.charAt(pos + 1) == 'r' && s.charAt(pos + 2) == 'u' && s.charAt(pos + 3) == 'e') {
				pos += 4;
				return new JsonPrimitive(Boolean.TRUE);
			}
			throw malformed("Invalid literal");
		}

		private JsonPrimitive readFalse() {
			if (pos + 5 <= len && s.charAt(pos + 1) == 'a' && s.charAt(pos + 2) == 'l' && s.charAt(pos + 3) == 's' && s.charAt(pos + 4) == 'e') {
				pos += 5;
				return new JsonPrimitive(Boolean.FALSE);
			}
			throw malformed("Invalid literal");
		}

		private JsonNull readNull() {
			if (pos + 4 <= len && s.charAt(pos + 1) == 'u' && s.charAt(pos + 2) == 'l' && s.charAt(pos + 3) == 'l') {
				pos += 4;
				return JsonNull.INSTANCE;
			}
			throw malformed("Invalid literal");
		}

		private JsonPrimitive readNumber() {
			int start = pos;
			boolean neg = false;
			if (s.charAt(pos) == '-') {
				neg = true;
				pos++;
				if (pos >= len) throw malformed("Invalid number");
			}
			char first = s.charAt(pos);
			long intVal = 0L;
			int digits = 0;
			if (first == '0') {
				pos++;
				digits = 1;
				if (pos < len) {
					char after = s.charAt(pos);
					if (after >= '0' && after <= '9') throw malformed("Leading zero in number");
				}
			} else if (first >= '1' && first <= '9') {
				while (pos < len) {
					char c = s.charAt(pos);
					if (c < '0' || c > '9') break;
					if (digits < 18) intVal = intVal * 10L + (c - '0');
					digits++;
					pos++;
				}
			} else {
				throw malformed("Invalid number");
			}
			boolean fractionalOrExp = false;
			if (pos < len && s.charAt(pos) == '.') {
				fractionalOrExp = true;
				pos++;
				int fracDigits = 0;
				while (pos < len) {
					char c = s.charAt(pos);
					if (c < '0' || c > '9') break;
					fracDigits++;
					pos++;
				}
				if (fracDigits == 0) throw malformed("Missing fraction digits");
			}
			if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
				fractionalOrExp = true;
				pos++;
				if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
				int expDigits = 0;
				while (pos < len) {
					char c = s.charAt(pos);
					if (c < '0' || c > '9') break;
					expDigits++;
					pos++;
				}
				if (expDigits == 0) throw malformed("Missing exponent digits");
			}
			if (!fractionalOrExp && digits <= 18) {
				return new JsonPrimitive(neg ? -intVal : intVal);
			}
			return new JsonPrimitive(new com.google.gson.internal.LazilyParsedNumber(s.substring(start, pos)));
		}
	}

	public static final class EncodedFrame {
		private final byte[] bytes;
		private volatile String utf8;

		private EncodedFrame(byte[] bytes) {
			this.bytes = bytes;
		}

		public int byteLength() { return bytes.length; }
		public byte[] bytes() { return bytes.clone(); }
		byte[] bytesView() { return bytes; }
		public String utf8() {
			String value = utf8;
			if (value != null) return value;
			value = new String(bytes, StandardCharsets.UTF_8);
			utf8 = value;
			return value;
		}
	}
}
