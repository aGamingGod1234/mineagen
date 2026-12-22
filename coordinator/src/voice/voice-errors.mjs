export function typedError(code, message) {
	const error = new Error(message);
	error.code = code;
	return error;
}

export function abortError(message) {
	const error = new Error(message);
	error.name = 'AbortError';
	return error;
}

export function timeoutError(code, message) {
	const error = typedError(code, message);
	error.name = 'TimeoutError';
	return error;
}

/** Waiting that an abort signal can end; `cancelled` is the message when the signal carries no error of its own. */
export function abortHelpers(cancelled) {
	const abortReason = (signal) => signal?.reason instanceof Error ? signal.reason : abortError(cancelled);
	const awaitAbortable = (value, signal) => {
		if (signal === undefined) return value;
		if (signal.aborted) return Promise.reject(abortReason(signal));
		return new Promise((resolve, reject) => {
			let settled = false;
			const finish = (operation, result) => {
				if (settled) return;
				settled = true;
				signal.removeEventListener('abort', onAbort);
				operation(result);
			};
			const onAbort = () => finish(reject, abortReason(signal));
			signal.addEventListener('abort', onAbort, { once: true });
			Promise.resolve(value).then(
				(result) => signal.aborted ? onAbort() : finish(resolve, result),
				(error) => finish(reject, error),
			);
		});
	};
	return { abortReason, awaitAbortable };
}

export function voiceFailureCode(error) {
	const value = error?.code;
	return typeof value === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(value) ? value : 'VOICE_UNAVAILABLE';
}
