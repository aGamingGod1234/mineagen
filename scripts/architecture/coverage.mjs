// Every system in docs/architecture/systems.json owns at least one required test file
// or Java suite. A question spans both halves of the game, even where a particular
// system runs on only one side. List shared tests once under their primary subject.
export const coverage = {
	goals: {
		question: 'Whose goal is active, and who can declare it complete?',
		systems: {
			order: { node: ['authoritative-goal-lifecycle', 'dm-task-adoption'], java: ['GoalControl', 'ModelTaskAdoption'] },
			translate: { node: ['goal-spec-translator', 'goal-spec'], java: ['GoalCompiler', 'GoalSpec'] },
			keep: { node: ['active-goal-supervisor', 'goal-early-start'], java: ['QueuedGoalRevalidation'] },
		},
	},
	eyes: {
		question: 'What is actually visible or in the inventory?',
		systems: {
			view: { node: ['observation-adapter', 'visible-appearance'], java: ['SightBlockers', 'PerceptionGate', 'BlockObservationOrdering', 'ObservedDrops'] },
			look: { node: ['arrival-facts'], java: ['PortalFrameSight', 'PlayerKnowledgeInspection', 'TargetSightline'] },
			ask: { node: ['inspection-client'], java: ['InspectionContractTruth'] },
			self: { node: ['wake-body-facts-e2e'], java: ['ServerObservationInventorySnapshot', 'InventoryObservationSlots', 'PlayerHudInspection'] },
		},
	},
	ears: {
		question: 'Which sounds and conversations reach the right player?',
		systems: {
			sound: { node: ['hearing', 'find-search-fortress', 'find-fortress-floor-runtime'], java: ['HearingPerception'] },
			chat: { node: ['chat-policy'], java: ['AgentConversationRouter', 'NativeAgentWhisperTargets'] },
			inbox: { node: ['dynamic-inbox-lifecycle', 'dynamic-inbox-storage', 'operator-message-goal'] },
		},
	},
	attention: {
		question: 'Which changes interrupt work, and which can wait?',
		systems: {
			change: { node: ['projectile-attention', 'movement-loop-delivery'], java: ['AttentionHazard', 'ThreatAttention', 'ProjectilePerception'] },
			filter: { node: ['wake-filter', 'step-wake-routing'] },
			interrupt: { node: ['newer-order-takes-over', 'danger-delivery', 'dynamic-pending-steering'] },
		},
	},
	planning: {
		question: 'Can the model choose and queue a legal next step?',
		systems: {
			think: { node: ['dynamic-planning-lifecycle', 'planning-scheduler'] },
			menu: { node: ['native-minecraft-tools', 'tool-contract-schema', 'tool-contract-runtime'], java: ['ToolContractTruth'] },
			plan: {
				node: ['stage-plan-progress', 'plan-count', 'plan-detail', 'plan-drop', 'plan-order', 'plan-placement', 'plan-progress', 'plan-salvage'],
				java: ['CombatPlanning', 'DigPlan', 'BuildPlan'],
			},
			knowhow: { node: ['skill-fits', 'minecraft-control-reference', 'minecraft-strategy-reference', 'need-sources'] },
			followup: { node: ['concurrent-plan', 'mine-on-arrival'] },
		},
	},
	focus: {
		question: 'Does the next decision still see the current objective and hazards?',
		systems: {
			message: {
				node: ['fortress-focus', 'live-task-view', 'intent-wake', 'native-event-input', 'wake-gameplay-tags', 'respawn-wake', 'dragon-fight-facts'],
				java: ['LiveTaskView', 'ObservationBudget', 'ObservationWirePipeline'],
			},
			talk: { node: ['conversation-memory', 'dynamic-native-context'] },
		},
	},
	memory: {
		question: 'Which places, plans and interrupted orders remain useful?',
		systems: {
			places: {
				node: ['observed-memory-store', 'fact-provenance', 'seen-resources', 'seen-resources-runtime', 'forest-memory'],
				java: ['WorldMemory', 'FurnaceMemory', 'PoolMemory', 'WorldMutationRevisions'],
			},
			progress: { node: ['task-memory-assets', 'task-memory-store', 'order-recovery', 'mine-after-danger', 'recovery-progress-wrap'] },
			notes: { node: ['model-notebook', 'runtime-memory-context'] },
			lessons: { node: ['experience-runtime', 'experience-store', 'experience-coordinator'] },
		},
	},
	habits: {
		question: 'Can the player gather, prepare, cross and recover between decisions?',
		systems: {
			obtain: {
				node: ['gather-tool', 'obtain', 'obtain-ore-memory', 'obtain-loops', 'obtain-loot', 'obtain-craft-space', 'obtain-cleanup-runtime',
					'obtain-under-body', 'obtain-station-capacity', 'obtain-placement-support', 'obtain-flooded-approach'],
				java: ['OwedDrops'],
			},
			search: {
				node: ['search-danger', 'find-search', 'find-livestock', 'find-sweep-k1', 'find-search-eyes', 'find-search-water-transition'],
				java: ['ForestHuntTick', 'SkipUnreachable'],
			},
			care: {
				node: ['system1-habits', 'kit-habit', 'kit-habit-runtime', 'kit-habit-spare-shield', 'kit-habit-iron-trip-armour',
					'kit-habit-iron-trip-runtime', 'portal-stock-gate', 'portal-entry-handback-runtime', 'inventory-repair', 'respawn-recovery', 'death-rekit-continuation'],
				java: ['DefaultEatRearming'],
			},
			steps: { node: ['portal-door', 'portal-bed-route', 'portal-entry-guidance'], java: ['ShelterPlan', 'RestSpot'] },
		},
	},
	checking: {
		question: 'What actually finished and what is still missing?',
		systems: {
			step: { node: ['order-evidence', 'step-status'], java: ['PlanProgressFacts'] },
			trouble: { node: ['failure-schema', 'failure-delivery-overlap', 'death-causes', 'death-trace'] },
			goal: { java: ['GoalVerificationRuntime', 'PendingDragonKill', 'GoalInventoryCapacity'] },
			action: {
				node: ['action-feedback', 'order-ledger', 'respawn-receipt'],
				java: ['RespawnContractTruth', 'ActionSuccessLedger', 'ProgramActionLedger', 'CombatResultContract'],
			},
		},
	},
	hands: {
		question: 'Can the body perform, stop and safely repeat an order?',
		systems: {
			order: {
				node: ['native-tool-runtime', 'body-overlap', 'body-overlap-progress', 'body-overlap-rejected-controls', 'body-overlap-sight-stop'],
				java: ['ServerActionExecutor', 'DetachedActionReservation'],
			},
			walk: { java: ['Travel', 'MinecraftNavigationWorld', 'TravelStops', 'StepDownFrontier'] },
			dig: { java: ['DigContinuation', 'DigFootprint', 'BreakSightline', 'VeinPlan', 'VeinSelectedToolInventory', 'VeinPickupLavaGap'] },
			fight: { java: ['FightWeaponBreak', 'CombatBailout'] },
			flee: { node: ['escape-step'], java: ['Escape', 'HazardExits', 'LeaveFireDouseRecovery'] },
			pickup: { java: ['ItemPickupProgress', 'PickupBudget', 'PickupRouteLimitTick'] },
			build: { java: ['BlockPlacementPostcondition', 'BlockPlacementAttemptPolicy', 'BucketUse'] },
			menus: { java: ['AdvancedInteractionRollback', 'RecipeAction', 'MenuCapabilityRegistry'] },
			keys: { java: ['VanillaMoveInput', 'InputState', 'UseTickPhase'] },
		},
	},
	alarm: {
		question: 'Does the body protect itself while the model is busy?',
		systems: {
			fear: { node: ['retreat-recovery', 'danger-contexts'], java: ['CreeperGuard', 'BurnEstimateContract'] },
			rules: { node: ['default-reflexes', 'reflex-respawn-rearm'], java: ['ModelOwnedDefaultRules'] },
			reflex: {
				node: ['reflexes'],
				java: ['ReflexBody', 'CoverFooting', 'BrinkGuard', 'ArrowDodge', 'DrawnBowShield', 'ReflexShield', 'RetreatEmergencyPriority', 'SwimUnderLedge'],
			},
		},
	},
	world: {
		question: 'Do the rules follow changes in terrain, dimensions and life?',
		systems: {
			game: {
				node: ['dimension-wake', 'explicit-frame-resume', 'respawn-rest-first', 'ore-leads'],
				java: ['LavaSpread', 'WaterAirFacts', 'DragonPerchSafety', 'EndBreathFloor', 'AgentSpawnPlacement', 'AgentDeathCapture'],
			},
		},
	},
	plumbing: {
		question: 'Do both halves exchange, validate and recover messages?',
		systems: {
			link: { node: ['protocol-v2', 'protocol-v2-outbound-priority', 'dynamic-bridge-recovery'], java: ['CoordinatorRecoveryFaultMatrix'] },
			bodyline: { java: ['MultiplexedServerBridge'] },
			desk: { node: ['switches', 'layer-rules'], java: ['AgentControlSync', 'AgentRegistry'] },
			body: { java: ['AgentLifecycle'] },
			start: { node: ['provider-cli-health', 'codex-app-server'], java: ['CoordinatorStartupSmoke'] },
			accounts: { node: ['account-failover'] },
			records: { node: ['provider-turn-recorder', 'decision-log', 'jsonl-audit'], java: ['InterventionAudit'] },
			voice: { node: ['voice-supervisor', 'voice-bootstrap'], java: ['CoordinatorVoiceEndpoint', 'VoiceSubsystem'] },
			screens: { node: ['hud-parity'], java: ['AgentControlLayout'] },
			lab: { node: ['decision-eval-schema', 'stage-score', 'game-counters', 'tool-contract-coverage', 'quality-finish'] },
		},
	},
};

export function systemSuites(areas = coverage) {
	const result = new Map();
	for (const [area, { question, systems }] of Object.entries(areas)) {
		const languages = new Set();
		for (const [name, { node = [], java = [] }] of Object.entries(systems)) {
			const id = area + '.' + name;
			if (!Array.isArray(node) || !Array.isArray(java) || !(node.length + java.length))
				throw new Error('Missing test coverage for ' + id);
			if (node.length) languages.add('node');
			if (java.length) languages.add('java');
			result.set(id, { node, java });
		}
		if (!question?.trim() || languages.size !== 2) throw new Error('Missing question, Node or Java coverage for ' + area);
	}
	return result;
}

export const javaSuites = [...systemSuites().values()].flatMap(({ java }) => java.map(name => name + 'Verification'));
