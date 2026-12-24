// Keep a planned walk within the active goal's own tolerance, including nested predicates.
export function constrainGoalBoundNavigation(tool, goalSpec) {
	if (tool?.kind === 'sequence') {
		return { ...tool, actions: tool.actions.map((action) => constrainNavigationAction(action, goalSpec)) };
	}
	if (tool?.kind === 'action') return constrainNavigationAction(tool, goalSpec);
	return tool;
}

export function constrainNavigationAction(action, goalSpec) {
	if (action?.actionType !== 'navigate_to') return action;
	const args = action.arguments ?? {};
	const radius = matchingPositionRadius(goalSpec?.predicate, args);
	if (radius === undefined) return action;
	if (radius < 0.01) {
		throw Object.assign(new Error('The active position goal radius is below the navigation tool minimum'), { code: 'GOAL_TOLERANCE_UNREPRESENTABLE' });
	}
	if (args.tolerance <= radius) return action;
	return { ...action, arguments: { ...args, tolerance: radius } };
}

function matchingPositionRadius(predicate, args) {
	if (predicate?.type === 'position_within') {
		return args.x === predicate.x && args.y === predicate.y && args.z === predicate.z
			? predicate.radius
			: undefined;
	}
	const children = (predicate?.predicates ?? []).map((child) => matchingPositionRadius(child, args));
	// any_of is met by any one branch. Only when every branch bounds this same destination is there a mandatory bound,
	// the loosest; a branch elsewhere or of another kind may already be satisfied, so it imposes none.
	if (predicate?.type === 'any_of') return children.length > 0 && children.every((radius) => radius !== undefined) ? Math.max(...children) : undefined;
	// all_of needs every matching bound, so the tightest wins.
	const bounds = children.filter((radius) => radius !== undefined);
	return bounds.length === 0 ? undefined : Math.min(...bounds);
}
