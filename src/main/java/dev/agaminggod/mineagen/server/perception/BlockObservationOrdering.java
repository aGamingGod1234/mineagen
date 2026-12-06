package dev.agaminggod.mineagen.server.perception;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

public final class BlockObservationOrdering {
	private static final Comparator<Candidate> ORDER = (a, b) -> {
		long da = a.distanceSquared();
		long db = b.distanceSquared();
		int cmp = Long.compare(da, db);
		if (cmp != 0) return cmp;
		cmp = Integer.compare(Math.abs(a.y()), Math.abs(b.y()));
		if (cmp != 0) return cmp;
		cmp = Integer.compare(a.y(), b.y());
		if (cmp != 0) return cmp;
		cmp = Integer.compare(a.x(), b.x());
		if (cmp != 0) return cmp;
		cmp = Integer.compare(a.z(), b.z());
		if (cmp != 0) return cmp;
		return a.blockId().compareTo(b.blockId());
	};

	private BlockObservationOrdering() {
	}

	public static List<Candidate> select(List<Candidate> candidates, int maximumEntries, int maximumPerBlockType) {
		return select(candidates, maximumEntries, maximumPerBlockType, candidate -> true);
	}

	public static List<Candidate> select(
			List<Candidate> candidates,
			int maximumEntries,
			int maximumPerBlockType,
			Predicate<Candidate> admissible
	) {
		return selectOrdered(ordered(candidates), maximumEntries, maximumPerBlockType, admissible);
	}

	static List<Candidate> selectOrdered(
			List<Candidate> ordered,
			int maximumEntries,
			int maximumPerBlockType,
			Predicate<Candidate> admissible
	) {
		return selectOrderedWithVisibilityBudget(
				ordered, maximumEntries, maximumPerBlockType,
				Integer.MAX_VALUE, Integer.MAX_VALUE, admissible);
	}

	static List<Candidate> selectOrderedWithVisibilityBudget(
			List<Candidate> ordered,
			int maximumEntries,
			int maximumPerBlockType,
			int maximumVisibilityChecks,
			int maximumVisibilityChecksPerBlockType,
			Predicate<Candidate> admissible
	) {
		return selectOrderedWithVisibilityBudget(
				ordered, maximumEntries, maximumPerBlockType,
				maximumVisibilityChecks, maximumVisibilityChecksPerBlockType,
				candidate -> true, admissible);
	}

	static List<Candidate> selectOrderedWithVisibilityBudget(
			List<Candidate> ordered,
			int maximumEntries,
			int maximumPerBlockType,
			int maximumVisibilityChecks,
			int maximumVisibilityChecksPerBlockType,
			Predicate<Candidate> eligibleWithoutVisibilityCheck,
			Predicate<Candidate> admissible
	) {
		Objects.requireNonNull(ordered, "ordered must not be null");
		Objects.requireNonNull(eligibleWithoutVisibilityCheck, "eligibleWithoutVisibilityCheck must not be null");
		Objects.requireNonNull(admissible, "admissible must not be null");
		if (maximumEntries <= 0 || maximumPerBlockType <= 0
				|| maximumVisibilityChecks <= 0 || maximumVisibilityChecksPerBlockType <= 0) {
			throw new IllegalArgumentException("observation limits must be positive");
		}
		int n = ordered.size();
		if (n == 0) return List.of();
		ArrayList<Candidate> selected = new ArrayList<>(Math.min(maximumEntries, n));
		Object2IntOpenHashMap<String> counts = new Object2IntOpenHashMap<>(32);
		Object2IntOpenHashMap<String> visibilityChecksByType = new Object2IntOpenHashMap<>(32);
		int visibilityChecks = 0;
		for (int i = 0; i < n; i++) {
			Candidate candidate = ordered.get(i);
			String blockId = candidate.blockId();
			int count = counts.getInt(blockId);
			if (count >= maximumPerBlockType) continue;
			if (!eligibleWithoutVisibilityCheck.test(candidate)) continue;
			if (visibilityChecks >= maximumVisibilityChecks) break;
			int typeChecks = visibilityChecksByType.getInt(blockId);
			if (typeChecks >= maximumVisibilityChecksPerBlockType) continue;
			visibilityChecks++;
			visibilityChecksByType.put(blockId, typeChecks + 1);
			if (!admissible.test(candidate)) continue;
			selected.add(candidate);
			counts.put(blockId, count + 1);
			if (selected.size() >= maximumEntries) break;
		}
		return List.copyOf(selected);
	}

	static int[] scanRanks(int radius, int verticalRadius) {
		int width = 2 * radius + 1;
		ArrayList<Candidate> cells = new ArrayList<>();
		for (int y = -verticalRadius; y <= verticalRadius; y++) {
			for (int x = -radius; x <= radius; x++) {
				for (int z = -radius; z <= radius; z++) cells.add(new Candidate(x, y, z, "minecraft:air"));
			}
		}
		cells.sort(ORDER);
		int[] ranks = new int[cells.size()];
		for (int rank = 0; rank < cells.size(); rank++) {
			Candidate cell = cells.get(rank);
			ranks[((cell.y() + verticalRadius) * width + (cell.x() + radius)) * width + (cell.z() + radius)] = rank;
		}
		return ranks;
	}

	static List<Candidate> orderedByRank(List<Candidate> candidates, int[] ranks, int radius, int verticalRadius) {
		int width = 2 * radius + 1;
		Candidate[] slots = new Candidate[ranks.length];
		for (int i = 0, n = candidates.size(); i < n; i++) {
			Candidate candidate = candidates.get(i);
			if (Math.abs(candidate.x()) > radius || Math.abs(candidate.y()) > verticalRadius || Math.abs(candidate.z()) > radius) return ordered(candidates);
			int slot = ranks[((candidate.y() + verticalRadius) * width + (candidate.x() + radius)) * width + (candidate.z() + radius)];
			if (slots[slot] != null) return ordered(candidates);
			slots[slot] = candidate;
		}
		Candidate[] compacted = new Candidate[candidates.size()];
		int count = 0;
		for (Candidate candidate : slots) if (candidate != null) compacted[count++] = candidate;
		return List.of(compacted);
	}

	public static List<Candidate> ordered(List<Candidate> candidates) {
		Objects.requireNonNull(candidates, "candidates must not be null");
		int n = candidates.size();
		if (n == 0) return List.of();
		Candidate[] arr = candidates.toArray(new Candidate[n]);
		Arrays.sort(arr, ORDER);
		return List.of(arr);
	}

	public record Candidate(int x, int y, int z, String blockId) {
		public Candidate {
			blockId = Objects.requireNonNull(blockId, "blockId must not be null");
			if (blockId.isBlank()) throw new IllegalArgumentException("blockId must not be blank");
		}

		private long distanceSquared() {
			long dx = x;
			long dy = y;
			long dz = z;
			return dx * dx + dy * dy + dz * dz;
		}
	}
}
