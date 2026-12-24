package dev.agaminggod.mineagen.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The server's gameplay switches: every server or both-side file in coordinator/src/switches/, which the build joins into
 * the jar as {@link #RESOURCE}. coordinator/src/switches.mjs reads the same files, and coordinator/test/switches.test.mjs
 * checks that both give the same values. A missing or unreadable list stops the server: a switch never goes off quietly.
 * Java and JS trim and fold case alike for ASCII values only.
 */
public final class Switches {
	private Switches() {
	}

	/**
	 * Raw text matching {@code token} means {@code meansOn}, anything else the opposite; with {@code list}, on when the
	 * comma list holds the token.
	 */
	public record Flag(String token, boolean meansOn, boolean trim, boolean anyCase, boolean list) {
		public boolean parse(String raw) {
			if (list) {
				for (String word : raw.split(",", -1)) {
					if (word.trim().equals(token)) return true;
				}
				return false;
			}
			String text = trim ? raw.trim() : raw;
			boolean hit = anyCase ? text.equalsIgnoreCase(token) : text.equals(token);
			return hit == meansOn;
		}
	}

	/** One switch: env and property may each be null (not both); a two-source switch is on when either source is. */
	public record Switch(String name, String env, String property, String side, boolean defaultValue, Flag parser, Flag propertyParser, String status) {
	}

	/** A resolved value and where it came from: default, env or property. */
	public record Resolved(boolean value, String source) {
	}

	static final String RESOURCE = "/mineagen-switches.txt";
	private static final String ON_WORD = "on-if:on/trim/any-case";
	private static final String GET_BOOLEAN = "on-if:true/any-case";
	private static final Pattern TWO_WAY = Pattern.compile("(on|off)-if:([^|/]+)(/trim)?(/any-case)?");
	private static final Pattern LIST_HAS = Pattern.compile("list-has:(.+)");
	private static final Pattern LINE = Pattern.compile("([a-z ]+): (.*\\S)\\s*");
	private static final Set<String> KEYS = Set.of("side", "default", "status", "env", "property", "reads", "property reads", "why", "reader",
			"retire by", "retire test");
	private static final List<String> NEEDED = List.of("side", "default", "status", "why", "reader");
	private static final Pattern READ = Pattern.compile("(?:Switches\\.get|getSwitch)\\(\\s*[\"']([\\w.]+)[\"']");
	private static final Pattern HEADER = Pattern.compile("\\[([\\w.]+)]");

	/** Server and both-side switches by name; the reason, numbers and readers for each are in its file. */
	public static final List<Switch> ALL = load();

	private static List<Switch> load() {
		try (InputStream in = Switches.class.getResourceAsStream(RESOURCE)) {
			if (in == null) throw new IllegalStateException("the mod has no switch list " + RESOURCE);
			return parseAll(new String(in.readAllBytes(), StandardCharsets.UTF_8));
		} catch (IOException error) {
			throw new IllegalStateException("cannot read the switch list " + RESOURCE, error);
		}
	}

	/** The joined switch files: a [name] line before the lines of each file. */
	private static Map<String, Map<String, String>> files(String text) {
		Map<String, Map<String, String>> files = new LinkedHashMap<>();
		Map<String, String> lines = null;
		String name = null;
		for (String line : text.split("\\r?\\n")) {
			if (line.isBlank() || line.startsWith("#")) continue;
			Matcher header = HEADER.matcher(line);
			if (header.matches()) {
				name = header.group(1);
				lines = new LinkedHashMap<>();
				if (files.put(name, lines) != null) throw new IllegalStateException("switch names must be unique: " + name);
				continue;
			}
			Matcher row = LINE.matcher(line);
			if (lines == null || !row.matches() || !KEYS.contains(row.group(1))) throw new IllegalStateException("switch " + name + ": cannot read the line " + line);
			if (lines.put(row.group(1), row.group(2)) != null && !row.group(1).equals("reader")) {
				throw new IllegalStateException("switch " + name + ": two lines for " + row.group(1));
			}
		}
		files.forEach((file, rows) -> {
			for (String key : NEEDED) needed(file, rows, key);
		});
		return files;
	}

	static List<Switch> parseAll(String text) {
		List<Switch> all = new ArrayList<>();
		for (Map.Entry<String, Map<String, String>> file : files(text).entrySet()) {
			String side = needed(file.getKey(), file.getValue(), "side");
			if (side.equals("server") || side.equals("both")) all.add(parse(file.getKey(), side, file.getValue()));
			else if (!side.equals("coordinator")) throw new IllegalStateException("switch " + file.getKey() + ": side " + side);
		}
		if (all.isEmpty()) throw new IllegalStateException("the switch list is empty");
		return List.copyOf(all);
	}

	private static Switch parse(String name, String side, Map<String, String> lines) {
		String env = lines.getOrDefault("env", "MINEAGEN_" + name.replaceAll("([A-Z])", "_$1").replace('.', '_').toUpperCase(Locale.ROOT));
		String property = lines.getOrDefault("property", "mineagen." + name);
		if (env.equals("none")) env = null;
		if (property.equals("none")) property = null;
		if (env == null && property == null) throw new IllegalStateException("switch " + name + ": needs an env var or a property");
		String value = needed(name, lines, "default");
		if (!value.equals("on") && !value.equals("off")) throw new IllegalStateException("switch " + name + ": default must be on or off");
		Flag parser = flag(name, lines.getOrDefault("reads", env == null ? GET_BOOLEAN : ON_WORD));
		Flag propertyParser = env == null || property == null ? null : flag(name, lines.getOrDefault("property reads", GET_BOOLEAN));
		return new Switch(name, env, property, side, value.equals("on"), parser, propertyParser, needed(name, lines, "status"));
	}

	private static String needed(String name, Map<String, String> lines, String key) {
		String value = lines.get(key);
		if (value == null) throw new IllegalStateException("switch " + name + ": no line for " + key);
		return value;
	}

	private static Flag flag(String name, String id) {
		Matcher twoWay = TWO_WAY.matcher(id);
		if (twoWay.matches()) return new Flag(twoWay.group(2), twoWay.group(1).equals("on"), twoWay.group(3) != null, twoWay.group(4) != null, false);
		Matcher listed = LIST_HAS.matcher(id);
		if (listed.matches()) return new Flag(listed.group(1), true, false, false, true);
		throw new IllegalStateException("switch " + name + ": the mod cannot read " + id);
	}

	private static final Map<String, Switch> BY_NAME = byName();

	private static Map<String, Switch> byName() {
		Map<String, Switch> names = new LinkedHashMap<>();
		for (Switch item : ALL) {
			if (names.put(item.name(), item) != null) throw new IllegalStateException("switch names must be unique: " + item.name());
		}
		return Collections.unmodifiableMap(names);
	}

	/** Read now from the environment and system properties, on every call. */
	public static boolean get(String name) {
		Switch item = BY_NAME.get(name);
		if (item == null) throw new IllegalArgumentException("unknown switch " + name);
		return resolve(item, item.env() == null ? null : System.getenv(item.env()), item.property() == null ? null : System.getProperty(item.property())).value();
	}

	static Resolved resolve(Switch item, Map<String, String> env, Map<String, String> properties) {
		return resolve(item, item.env() == null ? null : env.get(item.env()), item.property() == null ? null : properties.get(item.property()));
	}

	static Resolved resolve(Switch item, String raw, String propertyRaw) {
		Boolean fromEnv = raw == null ? null : item.parser().parse(raw);
		Flag propertyParser = item.env() == null ? item.parser() : item.propertyParser();
		Boolean fromProperty = propertyRaw == null ? null : propertyParser.parse(propertyRaw);
		if (item.property() == null) return fromEnv == null ? new Resolved(item.defaultValue(), "default") : new Resolved(fromEnv, "env");
		if (item.env() == null) return fromProperty == null ? new Resolved(item.defaultValue(), "default") : new Resolved(fromProperty, "property");
		// Two sources: on when either is, as the readers OR them.
		if (Boolean.TRUE.equals(fromEnv)) return new Resolved(true, "env");
		if (Boolean.TRUE.equals(fromProperty)) return new Resolved(true, "property");
		if (fromEnv != null) return new Resolved(false, "env");
		if (fromProperty != null) return new Resolved(false, "property");
		return new Resolved(item.defaultValue(), "default");
	}

	public static Map<String, Resolved> resolve(Map<String, String> env, Map<String, String> properties) {
		Map<String, Resolved> resolved = new LinkedHashMap<>();
		for (Switch item : ALL) resolved.put(item.name(), resolve(item, env, properties));
		return Collections.unmodifiableMap(resolved);
	}

	public static Map<String, Resolved> current() {
		Properties system = System.getProperties();
		Map<String, String> properties = new LinkedHashMap<>();
		for (String key : system.stringPropertyNames()) properties.put(key, system.getProperty(key));
		return resolve(System.getenv(), properties);
	}

	/** The same line as describeSwitches in coordinator/src/switches.mjs: {@code switches name=on name=off@property ...}. */
	public static String describe(Map<String, Resolved> resolved) {
		StringBuilder line = new StringBuilder("switches");
		for (Map.Entry<String, Resolved> entry : resolved.entrySet()) {
			Resolved value = entry.getValue();
			line.append(' ').append(entry.getKey()).append('=').append(value.value() ? "on" : "off");
			if (!"default".equals(value.source())) line.append('@').append(value.source());
		}
		return line.toString();
	}

	public static String describe() {
		return describe(current());
	}

	/** The build's check (checkSwitchFiles in build.gradle): every file can be read, and every switch the code names has one. */
	public static void main(String[] sourceFolders) throws IOException {
		Set<String> names;
		try (InputStream in = Switches.class.getResourceAsStream(RESOURCE)) {
			names = files(new String(in.readAllBytes(), StandardCharsets.UTF_8)).keySet();
		}
		List<String> missing = new ArrayList<>();
		for (String folder : sourceFolders) {
			try (Stream<Path> paths = Files.walk(Path.of(folder))) {
				for (Path path : (Iterable<Path>) paths.filter(file -> file.toString().matches(".*\\.(java|mjs)"))::iterator) {
					Matcher read = READ.matcher(Files.readString(path));
					while (read.find()) if (!names.contains(read.group(1))) missing.add(read.group(1) + " (" + path.getFileName() + ")");
				}
			}
		}
		if (!missing.isEmpty()) throw new IllegalStateException("no file in coordinator/src/switches/ for " + String.join(", ", missing));
		System.out.println("Switch files read: " + names.size());
	}
}
