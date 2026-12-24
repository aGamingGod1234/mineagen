package dev.agaminggod.mineagen.server.conversation;

import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentModelNames;
import dev.agaminggod.mineagen.agent.AgentProfile;
import dev.agaminggod.mineagen.server.Switches;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * chat.hearsName: whether a line in chat says a bot's name. A bot answers to its whole name (as shown or as its
 * Minecraft name) and to any single word of it that no other bot here shares, such as "sol" for GPT-6.1 Sol. With one
 * bot on the server "bot" means it too.
 */
public final class HeardName {
	private static final Set<String> GREETINGS = Set.of("hey", "hi", "hello", "yo", "ok", "okay", "oi");
	// Words of a model's name that say nothing about which bot is meant.
	private static final Set<String> TOO_COMMON = Set.of("gpt", "the", "mini", "auto", "review", "agent", "bot");

	private HeardName() {
	}

	public static boolean on() {
		return Switches.get("chat.hearsName");
	}

	/** The names {@code profile} answers to, each as lower-case words, given every other bot's profile. */
	public static Set<List<String>> names(AgentProfile profile, Collection<AgentProfile> others) {
		Objects.requireNonNull(profile, "profile must not be null");
		Set<List<String>> names = new LinkedHashSet<>(wholeNames(profile));
		Set<String> taken = new HashSet<>();
		for (AgentProfile other : others) for (List<String> name : wholeNames(other)) taken.addAll(name);
		for (List<String> name : List.copyOf(names)) {
			for (String word : name) {
				if (word.length() >= 3 && Character.isLetter(word.charAt(0)) && !TOO_COMMON.contains(word) && !taken.contains(word)) {
					names.add(List.of(word));
				}
			}
		}
		if (others.isEmpty()) names.add(List.of("bot"));
		return names;
	}

	private static Set<List<String>> wholeNames(AgentProfile profile) {
		Set<List<String>> names = new LinkedHashSet<>();
		names.add(words(AgentIdentity.displayNameTag(profile)));
		profile.userName().ifPresent(name -> names.add(words(name)));
		if (profile.userName().isEmpty()) names.add(words(AgentModelNames.displayName(profile.provider(), profile.model())));
		names.removeIf(List::isEmpty);
		return names;
	}

	/** True when the line says one of the names, as whole words and not only as part of a longer one of {@code others}. */
	public static boolean says(String text, Set<List<String>> names, Set<List<String>> others) {
		List<String> line = words(text);
		for (int[] said : places(line, names)) {
			if (places(line, others).stream().noneMatch(other -> other[0] <= said[0] && said[1] <= other[1] && other[1] - other[0] > said[1] - said[0])) return true;
		}
		return false;
	}

	private static List<int[]> places(List<String> line, Set<List<String>> names) {
		List<int[]> places = new java.util.ArrayList<>();
		for (List<String> name : names) {
			for (int at = 0; at + name.size() <= line.size(); at++) {
				if (line.subList(at, at + name.size()).equals(name)) places.add(new int[] { at, at + name.size() });
			}
		}
		return places;
	}

	/** The request without the name it opens with ("hey Sol, get wood" is "get wood"); the line itself when it opens otherwise. */
	public static String withoutName(String text, Set<List<String>> names) {
		String best = text;
		int start = 0;
		int[] first = word(text, 0);
		if (first != null && GREETINGS.contains(text.substring(first[0], first[1]).toLowerCase(Locale.ROOT))) start = first[1];
		for (List<String> name : names) {
			int at = start;
			boolean matches = true;
			for (String part : name) {
				int[] next = word(text, at);
				if (next == null || !text.substring(next[0], next[1]).toLowerCase(Locale.ROOT).equals(part)) {
					matches = false;
					break;
				}
				at = next[1];
			}
			if (!matches) continue;
			String rest = text.substring(at).replaceFirst("^[\\s,:;.!?-]+", "");
			if (!rest.isEmpty() && rest.length() < best.length()) best = rest;
		}
		return best;
	}

	/** Chat arrives as players see it, "&lt;Name&gt; text"; this is the text. */
	public static String withoutSpeaker(String line) {
		String said = line.replaceFirst("^<[^<>\\n]{1,64}> ", "");
		return said.isBlank() ? line : said;
	}

	private static List<String> words(String text) {
		List<String> words = new java.util.ArrayList<>();
		for (int[] at = word(text, 0); at != null; at = word(text, at[1])) words.add(text.substring(at[0], at[1]).toLowerCase(Locale.ROOT));
		return List.copyOf(words);
	}

	/** The next run of letters and digits from {@code from}, as start and end, or null. */
	private static int[] word(String text, int from) {
		int start = from;
		while (start < text.length() && !Character.isLetterOrDigit(text.charAt(start))) start++;
		if (start >= text.length()) return null;
		int end = start;
		while (end < text.length() && Character.isLetterOrDigit(text.charAt(end))) end++;
		return new int[] { start, end };
	}
}
