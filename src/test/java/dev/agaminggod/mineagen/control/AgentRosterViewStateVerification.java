package dev.agaminggod.mineagen.control;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class AgentRosterViewStateVerification {
	private AgentRosterViewStateVerification() {
	}

	public static int verify() {
		int assertions = 0;
		assertions += verifyEntryAndFilterNormalization();
		assertions += verifyFocus();
		assertions += verifyFilteredPage();
		assertions += verifyPagingAtRosterBounds();
		assertions += verifyReconciliationAndSnapshots();
		assertions += verifyInvalidAuthoritativeRostersAreAtomic();
		assertions += verifyUnavailableFocusReconciliation();
		return assertions;
	}

	private static int verifyEntryAndFilterNormalization() {
		AgentRosterEntry entry = new AgentRosterEntry(
				" agent-1 ", " Rook ", " Codex ", " Sol ", " Working ", true, null
		);

		assertEquals("agent-1", entry.id(), "entry IDs are canonicalized at the boundary");
		assertEquals("Rook", entry.name(), "entry names are trimmed without losing their display case");
		assertEquals("", entry.unavailableReason(), "missing unavailable reason becomes blank");
		assertTrue(AgentRosterFilter.all().matches(entry), "all filter includes every valid entry");
		assertTrue(new AgentRosterFilter("ook", "", "").matches(entry), "query searches display name");
		assertTrue(new AgentRosterFilter("CODEX", "", "").matches(entry), "query searches provider case-insensitively");
		assertTrue(new AgentRosterFilter("sol", "", "").matches(entry), "query searches model label");
		assertTrue(new AgentRosterFilter("", "codex", "working").matches(entry),
				"provider and state use exact canonical case-insensitive filters");
		assertTrue(!new AgentRosterFilter("", "code", "").matches(entry),
				"provider filter does not accept partial matches");
		expectFailure(
				() -> new AgentRosterEntry(" ", "Rook", "codex", "Sol", "Idle", true, ""),
				"blank roster ID"
		);
		return 10;
	}

	private static int verifyFocus() {
		AgentRosterViewState state = new AgentRosterViewState();
		state.reconcile(entries(8, Set.of("agent-6")));

		assertEquals("agent-1", state.focusedId(), "first reconciled entry receives focus");
		state.focus("agent-2");
		assertEquals("agent-2", state.focusedId(), "focus moves to a listed entry");
		state.focus("agent-6");
		assertEquals("agent-6", state.focusedId(), "focus may inspect an unavailable entry");
		state.focus("missing");
		assertEquals("agent-6", state.focusedId(), "an unknown entry does not take focus");
		return 4;
	}

	private static int verifyFilteredPage() {
		AgentRosterViewState state = new AgentRosterViewState();
		state.reconcile(entries(8, Set.of("agent-3")));
		state.setFilter(new AgentRosterFilter("", "gemini", ""));
		assertEquals(List.of("agent-2", "agent-4", "agent-6", "agent-8"),
				state.page(8).entries().stream().map(AgentRosterEntry::id).toList(), "provider filter preserves row-major order");
		return 1;
	}

	private static int verifyPagingAtRosterBounds() {
		AgentRosterViewState state = new AgentRosterViewState();
		state.reconcile(entries(16, Set.of()));

		AgentRosterPage all = state.page(16);
		assertEquals(List.of(1, 16, 16, 1, 1),
				List.of(all.firstIndex(), all.lastIndex(), all.totalFiltered(), all.page(), all.pageCount()),
				"sixteen entries fit one full page with user-facing indexes");
		state.setPage(2, 8);
		AgentRosterPage second = state.page(8);
		assertEquals(List.of("agent-9", "agent-10", "agent-11", "agent-12", "agent-13", "agent-14", "agent-15", "agent-16"),
				second.entries().stream().map(AgentRosterEntry::id).toList(), "eight-entry page exposes the second half");
		assertEquals(List.of(9, 16, 2, 2),
				List.of(second.firstIndex(), second.lastIndex(), second.page(), second.pageCount()),
				"second page has inclusive filtered indexes");
		state.nextPage(8);
		assertEquals(2, state.page(8).page(), "next page clamps at the final page");
		state.previousPage(8);
		assertEquals(1, state.page(8).page(), "previous page moves within bounds");
		state.setPage(99, 1);
		AgentRosterPage last = state.page(1);
		assertEquals(List.of("agent-16"), last.entries().stream().map(AgentRosterEntry::id).toList(),
				"one-entry paging clamps an oversized page request");
		assertEquals(16, last.page(), "one-entry paging reaches page sixteen");
		state.setFilter(new AgentRosterFilter("does-not-exist", "", ""));
		AgentRosterPage empty = state.page(1);
		assertEquals(List.of(0, 0, 0, 1, 1),
				List.of(empty.firstIndex(), empty.lastIndex(), empty.totalFiltered(), empty.page(), empty.pageCount()),
				"empty filters retain one bounded page and zero result indexes");
		expectUnsupported(() -> second.entries().clear(), "page entries are immutable");
		expectFailure(() -> state.page(0), "non-positive page size");
		return 10;
	}

	private static int verifyReconciliationAndSnapshots() {
		AgentRosterViewState state = new AgentRosterViewState();
		ArrayList<AgentRosterEntry> mutableRoster = new ArrayList<>(entries(4, Set.of()));
		state.reconcile(mutableRoster);
		state.focus("agent-1");
		state.setFilter(new AgentRosterFilter("", "", "working"));
		mutableRoster.clear();
		assertEquals(2, state.page(8).totalFiltered(), "caller mutation cannot change reconciled roster state");

		state.reconcile(List.of(
				entry(2, true),
				entry(3, true),
				entry(4, true)
		));
		assertEquals("agent-2", state.focusedId(), "removed focus falls back to first current filtered entry");
		state.reconcile(List.of(entry(1, false), entry(3, false)));
		assertEquals("agent-1", state.focusedId(),
				"focus falls back to the authoritative roster when the filter has no results");
		state.reconcile(List.of());
		assertEquals("", state.focusedId(), "empty authoritative roster clears focus");
		return 4;
	}

	private static int verifyUnavailableFocusReconciliation() {
		AgentRosterViewState state = new AgentRosterViewState();
		state.reconcile(List.of(entry(1, false), entry(2, true)));
		state.focus("agent-2");
		state.reconcile(List.of(entry(1, false), unavailableEntry(2)));
		assertEquals("agent-2", state.focusedId(),
				"unavailable focused entry remains inspectable after reconciliation");
		return 1;
	}

	private static int verifyInvalidAuthoritativeRostersAreAtomic() {
		AgentRosterViewState state = new AgentRosterViewState();
		state.reconcile(entries(3, Set.of()));
		state.focus("agent-2");
		AgentRosterPage before = state.page(8);
		AgentRosterEntry duplicate = new AgentRosterEntry(
				"agent-1", "Duplicate", "claude", "Opus 5.5", "Idle", true, ""
		);

		expectFailure(() -> state.reconcile(List.of(entry(1, false), duplicate)),
				"duplicate authoritative roster ID");
		assertEquals(before, state.page(8), "duplicate rejection preserves the previous roster page");
		assertEquals("agent-2", state.focusedId(), "duplicate rejection preserves focus");

		ArrayList<AgentRosterEntry> rosterWithNull = new ArrayList<>();
		rosterWithNull.add(entry(1, false));
		rosterWithNull.add(null);
		expectNullFailure(() -> state.reconcile(rosterWithNull), "null authoritative roster entry");
		assertEquals(before, state.page(8), "null-entry rejection preserves the previous roster page");
		assertEquals("agent-2", state.focusedId(), "null-entry rejection preserves focus");

		expectNullFailure(() -> state.reconcile(null), "null authoritative roster");
		assertEquals(before, state.page(8), "null-list rejection preserves the previous roster page");
		assertEquals("agent-2", state.focusedId(), "null-list rejection preserves focus");
		return 9;
	}

	private static List<AgentRosterEntry> entries(int count, Set<String> unavailableIds) {
		ArrayList<AgentRosterEntry> entries = new ArrayList<>();
		for (int index = 1; index <= count; index++) {
			AgentRosterEntry entry = entry(index, index % 2 == 0);
			if (unavailableIds.contains(entry.id())) {
				entry = new AgentRosterEntry(
						entry.id(), entry.name(), entry.provider(), entry.modelLabel(), entry.state(), false, "Disconnected"
				);
			}
			entries.add(entry);
		}
		return List.copyOf(entries);
	}

	private static AgentRosterEntry entry(int index, boolean working) {
		return new AgentRosterEntry(
				"agent-" + index,
				"Agent " + index,
				index % 2 == 0 ? "gemini" : "codex",
				index % 2 == 0 ? "3.1 Pro" : "Sol",
				working ? "Working" : "Idle",
				true,
				""
		);
	}

	private static AgentRosterEntry unavailableEntry(int index) {
		AgentRosterEntry entry = entry(index, false);
		return new AgentRosterEntry(
				entry.id(), entry.name(), entry.provider(), entry.modelLabel(), entry.state(), false, "Disconnected"
		);
	}

	private static void expectFailure(Runnable operation, String label) {
		try {
			operation.run();
			throw new AssertionError(label + " should fail");
		} catch (IllegalArgumentException expected) {
		}
	}

	private static void expectUnsupported(Runnable operation, String label) {
		try {
			operation.run();
			throw new AssertionError(label + " should fail");
		} catch (UnsupportedOperationException expected) {
		}
	}

	private static void expectNullFailure(Runnable operation, String label) {
		try {
			operation.run();
			throw new AssertionError(label + " should fail");
		} catch (NullPointerException expected) {
		}
	}

}
