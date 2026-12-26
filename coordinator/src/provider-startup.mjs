/** Each provider may release its bots early. The last provider and any errors still go through the full roster check. */
export class ProviderStartup {
	#gates = new Map();
	#announced = new Set();
	#early = [];
	#failure = null;
	#current;
	#waiting;
	#publish;
	#announce;

	constructor({ current, waiting, publish, announce }) {
		this.#current = current;
		this.#waiting = waiting;
		this.#publish = publish;
		this.#announce = announce;
	}

	begin(planner, snapshot, providerOnly) {
		const options = { recovery: true, onProvider: this.#onProvider };
		if (providerOnly) options.providerOnly = true;
		const started = planner.beginReconcile(snapshot, options);
		const records = started.registry?.records ?? snapshot;
		const providers = new Set(records.map(({ provider }) => provider ?? 'codex'));
		if (providers.size > 1) for (const provider of providers) this.#gates.set(provider, Promise.withResolvers());
		return started;
	}

	wait(provider) { return this.#gates.get(provider)?.promise; }

	/** A replacement connection or a completed roster check releases every remaining waiter. */
	release() {
		for (const gate of this.#gates.values()) gate.resolve();
	}

	#onProvider = (result) => {
		if (!this.#current()) return;
		for (const entry of [...result.valid, ...result.invalid]) this.#announced.add(agentId(entry));
		this.#early.push(this.#startProvider(result).catch((error) => { this.#failure ??= error; }));
	};

	async #startProvider(result) {
		// Minecraft checks a dead bot's respawn against the catalog. Send its models first, marked partial.
		if (result.valid.some(this.#waiting)) await this.#publish(result.catalog, { partial: true });
		if (await this.#announce(result)) this.#gates.get(result.provider)?.resolve();
	}

	settled() { return Promise.all(this.#early); }

	async finish(complete, service, snapshot) {
		// A disconnect can end our work before we await the final provider.
		Promise.resolve(complete).catch(() => {});
		if (!this.#current()) return null;
		if (typeof service.bootstrapCatalog === 'function') {
			const catalog = await service.bootstrapCatalog(snapshot);
			if (!this.#current()) return null;
			await this.#publish(catalog);
		}
		const result = await complete;
		if (!this.#current()) return null;
		const { catalog, valid, invalid } = result.providers ?? result.codex;
		await this.#publish(catalog);
		await this.settled();
		if (this.#failure !== null) throw this.#failure;
		const rest = (entries) => entries.filter((entry) => !this.#announced.has(agentId(entry)));
		return await this.#announce({ valid: rest(valid), invalid: rest(invalid) }) ? result : null;
	}
}

function agentId(entry) { return entry.agentId ?? entry.profile?.agentId; }

/** Only retry providers that still have a waiting bot and are due for another attempt. */
export function providerProbeDue(service, waiting, now) {
	let recovery;
	try { recovery = service.recoverySnapshot?.(); }
	catch { return true; }
	if (!Array.isArray(recovery)) return true;
	for (const provider of new Set(waiting.map(({ provider }) => provider ?? 'codex'))) {
		const record = recovery.find((entry) => entry?.provider === provider);
		if (record?.state !== 'degraded' || record.nextProbeAtEpochMs === null || now === null || now >= record.nextProbeAtEpochMs) return true;
	}
	return false;
}
