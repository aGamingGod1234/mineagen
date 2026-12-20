// Paired sequential verdicts for an A/B test: the test card, the stop rule and its exact error rates.
//
// A card fixes the question, the metric, the bar and the most runs before any run plays. Runs come in pairs that share
// what can be shared (a room copy played side by side, a save point with one loot salt, a seed). Each pair is a win for
// the new arm, a loss, or a tie. The rule reads only wins and losses, so the same rule judges pass/fail rooms, counts
// such as deaths, and milestone times.
//
// The rule is Wald's sequential probability ratio test on the pairs that differ (a sequential sign test): under "no
// change" a differing pair favours either arm with probability 1/2; at the bar it favours the new arm with probability
// theta1. It stops with PASS when the evidence for the bar reaches (1 - beta) / alpha, and with FAIL when it falls to
// beta / (1 - alpha). A second stop, HOPELESS, ends a test whose new arm cannot be winning enough pairs to reach the bar
// (the one-sided upper bound on its share of pairs won is below the bar), so a change that makes no difference stops
// even when nearly every pair ties. At the most pairs with neither stop reached, the verdict is INCONCLUSIVE.
//
// operating() computes the rule's real error rates and run counts exactly, by summing over every path of wins, losses
// and ties, with looks only at minPairs and every wave after it, so a card states its false-pass rate and expected runs before it plays.

import { createHash } from 'node:crypto';

export const CARD_RULE = 'paired-sprt-v1';

const DEFAULTS = { alpha: 0.05, beta: 0.2, minPairs: 1, wave: 1, hopelessAlpha: 0.05 };

/**
 * The share of differing pairs the new arm wins when the two arms pass independently at base and base + bar. Kept in
 * [0.6, 0.95]: a bar of a few points would ask for thousands of pairs, and a base of 0 would make one lost pair final.
 */
export function thetaForBar(base, bar) {
	const p0 = clamp01(base), p1 = clamp01(base + bar);
	const win = p1 * (1 - p0), loss = p0 * (1 - p1);
	const theta = win + loss > 0 ? win / (win + loss) : 0.95;
	return Math.min(0.95, Math.max(0.6, theta));
}

/**
 * The old arm's rate of the outcome the bar raises: the pass rate, or, for a count where lower is better (deaths), the
 * share of runs without the counted event (1 - base), so the bar is a drop of the event from base to base - bar.
 */
export function goodBase(card) {
	return card.metric?.kind === 'count' && card.metric?.better === 'lower' ? 1 - card.base : card.base;
}

/** The stop rule a card asks for, with every number filled in. */
export function makeRule(card = {}) {
	const alpha = card.alpha ?? DEFAULTS.alpha, beta = card.beta ?? DEFAULTS.beta, hopelessAlpha = card.hopelessAlpha ?? DEFAULTS.hopelessAlpha;
	// A share written as a percentage (alpha 5) or a pair of error rates that overlap would turn the stops around.
	for (const [name, value] of [['alpha', alpha], ['beta', beta], ['hopelessAlpha', hopelessAlpha]]) {
		if (!(Number.isFinite(value) && value > 0 && value < 1)) throw new Error(`card.${name}: a chance between 0 and 1 (0.05 = 5%), got ${value}`);
	}
	if (!(alpha + beta < 1)) throw new Error(`card.alpha + card.beta must be below 1, got ${alpha} + ${beta}`);
	if (card.theta1 !== undefined && !(Number.isFinite(card.theta1) && card.theta1 > 0.5 && card.theta1 < 1)) throw new Error(`card.theta1: the share of differing pairs the new arm wins at the bar, above 0.5 and below 1, got ${card.theta1}`);
	for (const name of ['minPairs', 'wave']) if (card[name] !== undefined && !(Number.isInteger(card[name]) && card[name] >= 1)) throw new Error(`card.${name}: a whole number of 1 or more, got ${card[name]}`);
	if (!(card.bar > 0 && card.bar < 1)) throw new Error('card.bar: the smallest gain worth having, as a share of runs (0.25 = 25 points)');
	if (!(card.base >= 0 && card.base <= 1)) throw new Error('card.base: the pass rate (or rate of the counted event) expected on the old arm, 0 to 1');
	if (!Number.isInteger(card.maxPairs) || card.maxPairs < 1) throw new Error('card.maxPairs: the most pairs the test may play');
	if (card.unknownShare !== undefined && !(Number.isFinite(card.unknownShare) && card.unknownShare >= 0 && card.unknownShare < 1)) throw new Error(`card.unknownShare: the share of each arm's runs expected to come back unknown (INVALID, lost, unscored), 0 or more and below 1, got ${card.unknownShare}`);
	const theta1 = card.theta1 ?? thetaForBar(goodBase(card), card.bar);
	const minPairs = Math.min(card.maxPairs, card.minPairs ?? DEFAULTS.minPairs);
	return {
		rule: CARD_RULE, alpha, beta, theta1: round(theta1, 4), bar: card.bar, base: card.base,
		upper: Math.log((1 - beta) / alpha), lower: Math.log(beta / (1 - alpha)),
		win: Math.log(theta1 / 0.5), loss: Math.log((1 - theta1) / 0.5),
		minPairs, maxPairs: card.maxPairs, wave: Math.max(1, card.wave ?? DEFAULTS.wave),
		hopelessAlpha, unknownShare: card.unknownShare ?? 0,
	};
}

/**
 * The verdict after `pairs` decided pairs with `wins` and `losses` (ties are the rest).
 * PASS: the bar is met. FAIL: the evidence says no gain of the bar's size (WORSE when it says the old arm is ahead by
 * the bar). HOPELESS: even the most the new arm could be winning is below the bar. CONTINUE, or INCONCLUSIVE at the most
 * pairs.
 */
export function decide(rule, { pairs, wins, losses }) {
	const llr = wins * rule.win + losses * rule.loss;
	const base = { pairs, wins, losses, ties: pairs - wins - losses, llr: round(llr, 3) };
	if (pairs >= rule.minPairs) {
		if (llr >= rule.upper) return { ...base, verdict: 'PASS', why: `the new arm won ${wins} of the ${wins + losses} pairs that differed: evidence for the bar reached ${round(Math.exp(llr), 1)} to 1 (needs ${round(Math.exp(rule.upper), 1)})` };
		const worse = wins * rule.loss + losses * rule.win;
		if (worse >= rule.upper) return { ...base, verdict: 'WORSE', why: `the new arm lost ${losses} of the ${wins + losses} pairs that differed` };
		if (llr <= rule.lower) return { ...base, verdict: 'FAIL', why: `the new arm won ${wins} of the ${wins + losses} pairs that differed: no gain of the bar's size (evidence ${round(Math.exp(-llr), 1)} to 1 against it)` };
		const most = clopperPearsonUpper(wins, pairs, rule.hopelessAlpha);
		if (most < rule.bar) return { ...base, verdict: 'HOPELESS', why: `the new arm won ${wins} of ${pairs} pairs: at most ${pct(most)} of pairs, under the bar of ${pct(rule.bar)}` };
	}
	if (pairs >= rule.maxPairs) return { ...base, verdict: 'INCONCLUSIVE', why: `${pairs} pairs, the most the card allows, and neither stop reached` };
	return { ...base, verdict: 'CONTINUE', why: null };
}

/** Looks: at minPairs, then every wave pairs after it, and at maxPairs. */
export const isLook = (rule, pairs) => pairs >= rule.maxPairs || (pairs >= rule.minPairs && (pairs - rule.minPairs) % rule.wave === 0);

/** True when a verdict ends the test. */
export const stopped = verdict => verdict !== 'CONTINUE';
/** Verdicts that mean "do not merge on this evidence". */
export const NOT_A_GAIN = new Set(['FAIL', 'WORSE', 'HOPELESS']);

/**
 * Exact operating characteristics of a rule when each pair is a win with probability pWin and a loss with probability
 * pLoss: the chance of each verdict, and the pairs played (mean, and the 90th percentile). Looks happen at every wave
 * end and at maxPairs.
 */
export function operating(rule, { pWin, pLoss }) {
	const n = rule.maxPairs, size = n + 1, pTie = Math.max(0, 1 - pWin - pLoss);
	let alive = new Float64Array(size * size), next = new Float64Array(size * size);
	alive[0] = 1;
	const out = { PASS: 0, FAIL: 0, WORSE: 0, HOPELESS: 0, INCONCLUSIVE: 0 };
	let meanPairs = 0;
	const stopAt = new Float64Array(size);
	for (let k = 1; k <= n; k++) {
		next.fill(0);
		for (let w = 0; w < k; w++) for (let l = 0; w + l < k; l++) {
			const p = alive[w * size + l];
			if (!p) continue;
			next[(w + 1) * size + l] += p * pWin;
			next[w * size + l + 1] += p * pLoss;
			next[w * size + l] += p * pTie;
		}
		[alive, next] = [next, alive];
		if (!isLook(rule, k)) continue;
		for (let w = 0; w <= k; w++) for (let l = 0; w + l <= k; l++) {
			const p = alive[w * size + l];
			if (!p) continue;
			const { verdict } = decide(rule, { pairs: k, wins: w, losses: l });
			if (verdict === 'CONTINUE') continue;
			out[verdict] += p; meanPairs += p * k; stopAt[k] += p;
			alive[w * size + l] = 0;
		}
	}
	let cumulative = 0, p90 = n;
	for (let k = 1; k <= n; k++) { cumulative += stopAt[k]; if (cumulative >= 0.9) { p90 = k; break; } }
	return { ...Object.fromEntries(Object.entries(out).map(([key, value]) => [key, round(value, 4)])), meanPairs: round(meanPairs, 1), p90Pairs: p90 };
}

/** Win and loss chances per pair when the arms pass independently at p0 (old) and p1 (new). */
export const independentPair = (p0, p1) => ({ pWin: clamp01(p1) * (1 - clamp01(p0)), pLoss: clamp01(p0) * (1 - clamp01(p1)) });

/**
 * Win and loss chances per pair when the arms' outcomes are correlated (rho, the phi coefficient of a pair): pairing on
 * a shared start lowers the chance that a pair differs. rho is clipped to what the two rates allow.
 */
export function correlatedPair(p0, p1, rho = 0) {
	const a = clamp01(p0), b = clamp01(p1);
	const sd = Math.sqrt(a * (1 - a) * b * (1 - b));
	let both = a * b + rho * sd;
	both = Math.min(Math.max(both, Math.max(0, a + b - 1)), Math.min(a, b));
	return { pWin: b - both, pLoss: a - both };
}

/**
 * Runs per arm a one-time two-sided Fisher test needs for the given power at p0 against p1 (the old way: fix the count,
 * play it all, test once). Searched exactly with the binomial distribution, up to max.
 */
export function fixedSampleSize(p0, p1, { alpha = 0.05, power = 0.8, max = 400, fisherTest } = {}) {
	for (let n = 2; n <= max; n++) {
		if (fixedPower(p0, p1, n, alpha, fisherTest) >= power) return n;
	}
	return null;
}

function fixedPower(p0, p1, n, alpha, fisherTest) {
	const b0 = binomial(n, p0), b1 = binomial(n, p1);
	let power = 0;
	for (let x = 0; x <= n; x++) {
		if (b0[x] < 1e-9) continue;
		for (let y = 0; y <= n; y++) {
			if (b1[y] < 1e-9) continue;
			if (y > x && fisherTest(x, n - x, y, n - y) < alpha) power += b0[x] * b1[y];
		}
	}
	return power;
}

function binomial(n, p) {
	const out = new Float64Array(n + 1);
	for (let k = 0; k <= n; k++) out[k] = Math.exp(logChoose(n, k) + (k ? k * Math.log(p) : 0) + (n - k ? (n - k) * Math.log(1 - p) : 0));
	return out;
}

const logFactorial = (() => { const cache = [0]; return n => { for (let i = cache.length; i <= n; i++) cache[i] = cache[i - 1] + Math.log(i); return cache[n]; }; })();
const logChoose = (n, k) => logFactorial(n) - logFactorial(k) - logFactorial(n - k);

/** One-sided upper Clopper-Pearson bound on a binomial share: the largest p with P(X <= k | n, p) >= alpha. */
export function clopperPearsonUpper(k, n, alpha = 0.05) {
	if (n === 0) return 1;
	if (k >= n) return 1;
	let lo = k / n, hi = 1;
	for (let i = 0; i < 60; i++) {
		const mid = (lo + hi) / 2;
		if (binomialCdf(k, n, mid) >= alpha) lo = mid; else hi = mid;
	}
	return lo;
}

function binomialCdf(k, n, p) {
	let total = 0;
	for (let i = 0; i <= k; i++) total += Math.exp(logChoose(n, i) + (i ? i * Math.log(p) : 0) + (n - i ? (n - i) * Math.log(1 - p) : 0));
	return total;
}

/** Two-sided exact sign test p on the pairs that differ (for reading beside the verdict; the verdict does not use it). */
export function signTestP(wins, losses) {
	const n = wins + losses;
	if (!n) return 1;
	const k = Math.min(wins, losses);
	return Math.min(1, 2 * binomialCdf(k, n, 0.5));
}

/**
 * One pair's outcome from the two arms' values: 1 the new arm did better, -1 worse, 0 a tie, null when either side is
 * unknown (an invalid, lost or unscored run is never a pass and never a tie). The verdict counts pairs with
 * countedOutcome, which counts a new arm's unknown run as its worst result.
 * metric.kind: 'pass' (true/1 better), 'count' (metric.better 'lower' or 'higher'), 'time' (earlier is better; null
 * means never reached in the window, which loses to any time).
 */
export function pairOutcome(metric, newValue, oldValue) {
	if (newValue === undefined || oldValue === undefined) return null;
	if (metric.kind === 'time') {
		const n = newValue === null ? Infinity : newValue, o = oldValue === null ? Infinity : oldValue;
		if (!Number.isFinite(n) && !Number.isFinite(o)) return 0;
		return n < o ? 1 : n > o ? -1 : 0;
	}
	if (newValue === null || oldValue === null) return null;
	if (metric.kind === 'pass') return Number(Boolean(newValue)) - Number(Boolean(oldValue));
	const better = metric.better === 'lower' ? -1 : 1;
	return Math.sign((newValue - oldValue) * better);
}

/**
 * The outcome a pair counts as under the card's rule, unknown runs included. undefined is an unknown run (INVALID, lost,
 * unscored); on a time card null is a real result (never reached).
 *
 * When only the new arm's run is unknown, it counts as the worst result the metric has: a fail, never reached, or (on a
 * count) worse than any count. So the pair is a loss, or a tie where the old arm did no better (it failed too, or never
 * reached the goal either). Dropping the pair instead would let a build choose its own pairs: one that hangs, crashes or
 * goes unexercised on the hard cases makes exactly those runs unknown, and the rule would judge only the cases it got
 * through (40 of 46 runs INVALID and the other 6 won read as PASS).
 * Why this keeps the false-pass rate: the worst result is never better than the result the run would have had, so every
 * counted pair is at most what it would be with that run scored, and the rule (which passes only on wins and stops on
 * losses) passes no more often than it would on the scored runs. A build no better than the old one still passes at most
 * at the card's rate, whichever of its runs it loses; a limit on the share of unknown runs would not hold that below the
 * limit. It costs less power than counting every such pair as a loss: on a pass card where the old arm fails most runs,
 * an unknown new run is mostly a tie.
 * When only the old arm's run is unknown the pair is not counted: its best result would make an unknown run a pass for
 * the new arm (the old arm is the build already in use, whose unknown runs are flakes, not a choice of the change). A pair
 * with both runs unknown is not counted either.
 */
export function countedOutcome(metric, newValue, oldValue) {
	if (newValue === undefined && oldValue !== undefined) return pairOutcome(metric, worstValue(metric), oldValue);
	return pairOutcome(metric, newValue, oldValue);
}
/** The worst result a metric has: a fail, never reached, or a count beyond any real one. */
export const worstValue = metric => metric.kind === 'pass' ? false : metric.kind === 'time' ? null : metric.better === 'lower' ? Infinity : -Infinity;

/**
 * Win and loss chances per counted pair when each arm's run is unknown with chance u, apart from its result, and the
 * unknown runs count as countedOutcome counts them: a pair counts unless the old arm's run is unknown (share 1 - u); of
 * those, a new-only unknown is a loss where the old arm's run was good (oldGood: its pass or reach rate; 1 on a count,
 * where any count beats the worst one) and a tie otherwise.
 */
export const withUnknownRuns = ({ pWin, pLoss }, u = 0, oldGood = 1) => (u > 0 ? { pWin: (1 - u) * pWin, pLoss: (1 - u) * pLoss + u * oldGood } : { pWin, pLoss });

/**
 * Runs the rule over pair outcomes in their planned order (copy or repeat number, never the order they finished, which
 * short or lucky runs would choose). It judges only at the card's looks, the same looks operating() counts, so judging a
 * batch after every finished pair has the planned error rates. Returns the verdict at the first stop, the pairs it
 * counted, `consumed` (every outcome read up to that stop, unknown ones included: they were played and paid for), and
 * the trace of every look. When the outcomes run out before a stop it returns RUNNING with the counts at the last look.
 */
export function judgeSequence(rule, outcomes) {
	let pairs = 0, wins = 0, losses = 0, consumed = 0;
	let atLook = { pairs: 0, wins: 0, losses: 0, consumed: 0 };
	const trace = [];
	for (const outcome of outcomes) {
		consumed++;
		if (outcome === null || outcome === undefined) continue;
		if (!Number.isFinite(outcome)) throw new Error(`a pair outcome must be 1, 0, -1 or null, got ${outcome}`);
		pairs++;
		if (outcome > 0) wins++; else if (outcome < 0) losses++;
		if (!isLook(rule, pairs)) continue;
		const result = decide(rule, { pairs, wins, losses });
		trace.push(result);
		atLook = { pairs, wins, losses, consumed };
		if (stopped(result.verdict)) return { ...result, consumed, trace, signP: round(signTestP(wins, losses), 4) };
	}
	// The outcomes ran out between looks: no verdict until the next look. The counts are those of the last look.
	const next = pairs >= rule.maxPairs ? rule.maxPairs : pairs < rule.minPairs ? rule.minPairs : rule.minPairs + Math.ceil((pairs - rule.minPairs + 1) / rule.wave) * rule.wave;
	return { verdict: 'RUNNING', why: `${pairs} pairs counted so far; the next look is at ${Math.min(next, rule.maxPairs)} pairs`, pairs: atLook.pairs, wins: atLook.wins,
		losses: atLook.losses, ties: atLook.pairs - atLook.wins - atLook.losses, consumed: atLook.consumed, read: { pairs, wins, losses, consumed },
		trace, signP: round(signTestP(atLook.wins, atLook.losses), 4), ranOut: true };
}

/** sha256 of the card with sorted keys: printed with every verdict, so the rule is the one fixed before the runs. */
export function cardHash(card) {
	const canonical = value => Array.isArray(value) ? value.map(canonical)
		: value && typeof value === 'object' ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value;
	return createHash('sha256').update(JSON.stringify(canonical(card))).digest('hex').slice(0, 16);
}

/** Checks a card has what it must state before it runs. Returns a list of problems (empty when it is complete). */
export function cardProblems(card) {
	const problems = [];
	if (!card || typeof card !== 'object') return ['the card is not a JSON object'];
	if (!String(card.question ?? '').trim()) problems.push('question: one sentence, in game terms, that the test answers');
	if (!['pass', 'count', 'time'].includes(card.metric?.kind)) problems.push("metric.kind: 'pass', 'count' or 'time'");
	if (card.metric?.kind === 'count' && !['lower', 'higher'].includes(card.metric?.better)) problems.push("metric.better: 'lower' or 'higher' for a count");
	if (!String(card.pairing ?? '').trim()) problems.push('pairing: what the two runs of a pair share (room copy side by side, save point and loot salt, seed)');
	if (!String(card.stage ?? '').trim()) problems.push('stage: where in the game the test starts (the stage the change touches)');
	try {
		const rule = makeRule(card);
		// The Wald stops meet alpha only roughly; with a wide beta, few pairs a look or a small minPairs they can pass two
		// identical arms more often. The worst case over how often a pair differs (no ties is the most) is checked exactly.
		const falsePass = Math.max(...[0.1, 0.25, 0.5, 0.75, 1].map(d => operating(rule, { pWin: d / 2, pLoss: d / 2 }).PASS));
		if (falsePass > rule.alpha) problems.push(`this card's rule passes two identical arms ${round(100 * falsePass, 1)}% of the time at worst, above its alpha ${round(100 * rule.alpha, 1)}%: lower beta`);
	} catch (error) { problems.push(error.message); }
	if (!card.perRun || !Number.isFinite(card.perRun.minutes) || !Number.isFinite(card.perRun.calls)) problems.push('perRun: { minutes, calls } one run costs (machine minutes; model calls, 0 for a body-only room)');
	if (card.perRun?.calls > 0 && !Number.isFinite(card.budget?.calls)) problems.push('budget.calls: the most model calls the test may spend (it needs the OK of whoever owns the model spend)');
	return problems;
}

/** What a card costs at its rule's mean and worst case, from its per-run cost. Two runs per pair. */
export function cost(card, pairs) {
	const runs = 2 * pairs;
	return { runs, machineHours: round(runs * card.perRun.minutes / 60, 1), calls: Math.round(runs * card.perRun.calls) };
}

function clamp01(x) { return Math.min(1, Math.max(0, Number(x) || 0)); }
function round(x, digits) { const f = 10 ** digits; return Math.round(x * f) / f; }
function pct(x) { return `${Math.round(x * 100)}%`; }
