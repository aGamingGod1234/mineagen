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
