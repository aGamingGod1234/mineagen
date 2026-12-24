import { deathEvidence } from './damage-counter.mjs';

// A crystal action skips the idle step. Checking the same idle counter on
// every action used to reopen a blocked cage indefinitely on a retry pass.
export function crystalTargets(waitPasses) {
	let retryAt = null;
	return (crystals, idlePasses) => {
		const left = [...crystals].filter(c => !c.gone);
		const ready = left.filter(c => !c.gaveUp);
		if (ready.length || !left.length) {
			retryAt = null;
			return ready;
		}
		retryAt ??= idlePasses + waitPasses;
		if (idlePasses < retryAt) return [];
		retryAt = null;
		for (const c of left) Object.assign(c, { gaveUp: false, tries: 0, spot: 0, cageTries: 0 });
		return left;
	};
}

// One scripted turn can issue several commands. Once the scoreboard confirms a death,
// unwind the turn before it can address a missing or respawned body. Each guard belongs
// to one fight so it cannot swallow an unrelated exception or another fight's stop.
export function fightLifecycle(deathsBefore, readDeaths) {
	const stopped = Symbol('death during fight action');
	return {
		async afterAction(result) {
			if (result?.state !== 'CANCELLED' && !/^STALE_/.test(String(result?.reasonCode ?? ''))) return;
			const now = await readDeaths().catch(() => null);
			if (deathEvidence(deathsBefore, now).deaths > 0) throw stopped;
		},
		isDeath(error) { return error === stopped; },
	};
}
