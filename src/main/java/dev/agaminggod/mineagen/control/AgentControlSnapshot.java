package dev.agaminggod.mineagen.control;

import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentRecord;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

public record AgentControlSnapshot(
		int schemaVersion,
		boolean canControl,
		boolean automationAvailable,
		String automationStatus,
		long generatedAtEpochMs,
		List<AgentControlAgent> agents,
		List<AgentControlModelOption> catalog,
		List<AgentControlProvider> providers,
		AgentControlResult result
) {
	/** Schema 8 adds {@code result}: what the server did with this viewer's latest control command, or null. */
	public static final int SCHEMA_VERSION = 8;
	public static final int MAX_AGENTS = AgentConstants.DEFAULT_AGENT_LIMIT;

	public AgentControlSnapshot(boolean canControl, long generatedAtEpochMs, List<AgentControlAgent> agents) {
		this(SCHEMA_VERSION, canControl, true, "Automation ready", generatedAtEpochMs, agents,
				AgentControlCatalog.currentOptions());
	}

	public AgentControlSnapshot(
			boolean canControl,
			boolean automationAvailable,
			String automationStatus,
			long generatedAtEpochMs,
			List<AgentControlAgent> agents
	) {
		this(SCHEMA_VERSION, canControl, automationAvailable, automationStatus, generatedAtEpochMs, agents,
				AgentControlCatalog.currentOptions());
	}

	public AgentControlSnapshot(
			int schemaVersion, boolean canControl, boolean automationAvailable, String automationStatus,
			long generatedAtEpochMs, List<AgentControlAgent> agents, List<AgentControlModelOption> catalog
	) {
		this(schemaVersion, canControl, automationAvailable, automationStatus, generatedAtEpochMs, agents, catalog,
				AgentControlCatalog.providerRows());
	}

	public AgentControlSnapshot(
			int schemaVersion, boolean canControl, boolean automationAvailable, String automationStatus,
			long generatedAtEpochMs, List<AgentControlAgent> agents, List<AgentControlModelOption> catalog,
			List<AgentControlProvider> providers
	) {
		this(schemaVersion, canControl, automationAvailable, automationStatus, generatedAtEpochMs, agents, catalog,
				providers, null);
	}

	/** This snapshot with each agent's confirmation wait as {@code awaiting} reports it. */
	public AgentControlSnapshot withAwaitingConfirmation(Predicate<AgentId> awaiting) {
		Objects.requireNonNull(awaiting, "awaiting must not be null");
		List<AgentControlAgent> marked = agents.stream()
				.map(agent -> agent.withAwaitingConfirmation(awaiting.test(AgentId.parse(agent.agentId()))))
				.toList();
		return new AgentControlSnapshot(schemaVersion, canControl, automationAvailable, automationStatus,
				generatedAtEpochMs, marked, catalog, providers, result);
	}

	/** This snapshot carrying {@code nextResult}, the viewer's latest command result (null for none). */
	public AgentControlSnapshot withResult(AgentControlResult nextResult) {
		return new AgentControlSnapshot(schemaVersion, canControl, automationAvailable, automationStatus,
				generatedAtEpochMs, agents, catalog, providers, nextResult);
	}

	public AgentControlSnapshot {
		if (schemaVersion != SCHEMA_VERSION) {
			throw new IllegalArgumentException("Unsupported control snapshot schema: " + schemaVersion);
		}
		if (generatedAtEpochMs <= 0L) {
			throw new IllegalArgumentException("generatedAtEpochMs must be positive");
		}
		automationStatus = Objects.requireNonNull(automationStatus, "automationStatus must not be null");
		if (automationStatus.isBlank() || automationStatus.length() > 160) {
			throw new IllegalArgumentException("automationStatus must contain 1 to 160 characters");
		}
		agents = List.copyOf(Objects.requireNonNull(agents, "agents must not be null"));
		catalog = List.copyOf(Objects.requireNonNull(catalog, "catalog must not be null"));
		providers = List.copyOf(providers == null ? List.of() : providers);
		if (agents.size() > MAX_AGENTS) {
			throw new IllegalArgumentException("Control snapshot exceeds the supported agent limit");
		}
		if (providers.size() > AgentControlProvider.MAX_PROVIDERS
				|| providers.stream().mapToInt(row -> row.freeModels().size()).sum() > AgentControlModelOption.MAX_OPTIONS) {
			throw new IllegalArgumentException("Control snapshot has too many provider rows");
		}
		if (catalog.size() > AgentControlModelOption.MAX_OPTIONS) {
			throw new IllegalArgumentException("Control snapshot catalog has an invalid item count");
		}
		catalog = catalog.stream().filter(option -> dev.agaminggod.mineagen.agent.AgentValidators.providerEnabled(option.provider())).toList();
		providers = providers.stream().filter(row -> dev.agaminggod.mineagen.agent.AgentValidators.providerEnabled(row.id())).toList();
	}

	public static AgentControlSnapshot fromRecords(
			boolean canControl,
			long generatedAtEpochMs,
			List<AgentRecord> records
	) {
		return projectRecords(canControl, generatedAtEpochMs, records, record -> record.entityUuid().isPresent());
	}

	/** Live publishers must supply observed presence; a durable attachment can outlive its body. */
	public static AgentControlSnapshot fromRecords(
			boolean canControl,
			long generatedAtEpochMs,
			List<AgentRecord> records,
			Predicate<AgentId> entityPresent
	) {
		Objects.requireNonNull(entityPresent, "entityPresent must not be null");
		return projectRecords(canControl, generatedAtEpochMs, records, record -> entityPresent.test(record.agentId()));
	}

	private static AgentControlSnapshot projectRecords(
			boolean canControl,
			long generatedAtEpochMs,
			List<AgentRecord> records,
			Predicate<AgentRecord> entityPresent
	) {
		Objects.requireNonNull(records, "records must not be null");
		List<AgentControlAgent> agents = records.stream()
				.sorted(Comparator.comparingLong(AgentRecord::createdAtEpochMs).thenComparing(record -> record.agentId().toString()))
				.map(record -> fromRecord(record, entityPresent.test(record)))
				.toList();
		return new AgentControlSnapshot(canControl, generatedAtEpochMs, agents);
	}

	public static AgentControlSnapshot fromRecords(
			boolean canControl,
			boolean automationAvailable,
			String automationStatus,
			long generatedAtEpochMs,
			List<AgentRecord> records
	) {
		AgentControlSnapshot ready = fromRecords(canControl, generatedAtEpochMs, records);
		return new AgentControlSnapshot(
				canControl, automationAvailable, automationStatus, generatedAtEpochMs, ready.agents()
		);
	}

	public static AgentControlSnapshot fromRecords(
			boolean canControl,
			boolean automationAvailable,
			String automationStatus,
			long generatedAtEpochMs,
			List<AgentRecord> records,
			List<AgentControlModelOption> catalog
	) {
		AgentControlSnapshot ready = fromRecords(canControl, generatedAtEpochMs, records);
		return new AgentControlSnapshot(
				SCHEMA_VERSION, canControl, automationAvailable, automationStatus,
				generatedAtEpochMs, ready.agents(), catalog
		);
	}

	public static AgentControlSnapshot fromRecords(
			boolean canControl,
			boolean automationAvailable,
			String automationStatus,
			long generatedAtEpochMs,
			List<AgentRecord> records,
			List<AgentControlModelOption> catalog,
			Predicate<AgentId> entityPresent
	) {
		return fromRecords(canControl, automationAvailable, automationStatus, generatedAtEpochMs, records, catalog,
				AgentControlCatalog.providerRows(), entityPresent);
	}

	public static AgentControlSnapshot fromRecords(
			boolean canControl,
			boolean automationAvailable,
			String automationStatus,
			long generatedAtEpochMs,
			List<AgentRecord> records,
			List<AgentControlModelOption> catalog,
			List<AgentControlProvider> providers,
			Predicate<AgentId> entityPresent
	) {
		AgentControlSnapshot ready = fromRecords(canControl, generatedAtEpochMs, records, entityPresent);
		return new AgentControlSnapshot(
				SCHEMA_VERSION, canControl, automationAvailable, automationStatus,
				generatedAtEpochMs, ready.agents(), catalog, providers
		);
	}

	private static AgentControlAgent fromRecord(AgentRecord record, boolean entityPresent) {
		Objects.requireNonNull(record, "records must not contain null");
		String displayName = AgentIdentity.displayNameTag(record.profile());
		String currentGoal = record.currentGoal().map(goal -> goal.prompt()).orElse("");
		return new AgentControlAgent(
				record.agentId().toString(),
				record.agentId().shortValue(),
				AgentControlAgent.truncate(displayName, AgentControlAgent.MAX_DISPLAY_NAME_LENGTH),
				record.profile().userName().orElse(""),
				record.profile().provider(),
				record.profile().model(),
				record.profile().reasoning(),
				AgentIdentity.playerName(record.agentId(), record.profile()),
				record.profile().visualIdentity().individualVariant(),
				record.state().name(),
				AgentControlAgent.truncate(currentGoal, AgentControlAgent.MAX_CURRENT_GOAL_LENGTH),
				record.queuedGoals().size(),
				AgentControlAgent.truncate(record.lastSummary(), AgentControlAgent.MAX_LAST_SUMMARY_LENGTH),
				AgentControlAgent.truncate(record.lastError(), AgentControlAgent.MAX_LAST_ERROR_LENGTH),
				record.automaticProgress(),
				entityPresent
		);
	}
}
