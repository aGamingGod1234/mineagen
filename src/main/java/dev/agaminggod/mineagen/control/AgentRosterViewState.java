package dev.agaminggod.mineagen.control;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class AgentRosterViewState {
	private List<AgentRosterEntry> roster = List.of();
	private AgentRosterFilter filter = AgentRosterFilter.all();
	private String focusedId = "";
	private int currentPage = 1;

	public void reconcile(List<AgentRosterEntry> entries) {
		List<AgentRosterEntry> candidateRoster = List.copyOf(Objects.requireNonNull(entries, "entries"));
		Set<String> candidateIds = new HashSet<>();
		for (AgentRosterEntry entry : candidateRoster) {
			if (!candidateIds.add(entry.id())) {
				throw new IllegalArgumentException("Duplicate agent roster ID: " + entry.id());
			}
		}
		roster = candidateRoster;
		if (entryIndex(focusedId, roster) >= 0) {
			return;
		}
		List<AgentRosterEntry> filtered = filteredEntries();
		focusedId = !filtered.isEmpty()
				? filtered.getFirst().id()
				: roster.isEmpty() ? "" : roster.getFirst().id();
	}

	public void focus(String id) {
		if (entryIndex(id, roster) >= 0) {
			focusedId = id;
		}
	}

	public String focusedId() {
		return focusedId;
	}

	public void setFilter(AgentRosterFilter filter) {
		this.filter = Objects.requireNonNull(filter, "filter");
	}

	public AgentRosterPage page(int pageSize) {
		if (pageSize < 1) {
			throw new IllegalArgumentException("Roster page size must be positive");
		}
		List<AgentRosterEntry> filtered = filteredEntries();
		int pageCount = Math.max(1, (filtered.size() + pageSize - 1) / pageSize);
		currentPage = clamp(currentPage, 1, pageCount);
		int fromIndex = Math.min((currentPage - 1) * pageSize, filtered.size());
		int toIndex = Math.min(fromIndex + pageSize, filtered.size());
		List<AgentRosterEntry> pageEntries = filtered.subList(fromIndex, toIndex);
		int firstIndex = pageEntries.isEmpty() ? 0 : fromIndex + 1;
		int lastIndex = pageEntries.isEmpty() ? 0 : toIndex;
		return new AgentRosterPage(
				pageEntries,
				firstIndex,
				lastIndex,
				filtered.size(),
				currentPage,
				pageCount
		);
	}

	public void setPage(int page, int pageSize) {
		currentPage = page;
		page(pageSize);
	}

	public void nextPage(int pageSize) {
		currentPage++;
		page(pageSize);
	}

	public void previousPage(int pageSize) {
		currentPage--;
		page(pageSize);
	}

	private List<AgentRosterEntry> filteredEntries() {
		return roster.stream().filter(filter::matches).toList();
	}

	private static int entryIndex(String id, List<AgentRosterEntry> entries) {
		if (id == null || id.isEmpty()) {
			return -1;
		}
		for (int index = 0; index < entries.size(); index++) {
			if (entries.get(index).id().equals(id)) {
				return index;
			}
		}
		return -1;
	}

	private static int clamp(int value, int minimum, int maximum) {
		return Math.max(minimum, Math.min(value, maximum));
	}
}
