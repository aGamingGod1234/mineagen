package dev.agaminggod.mineagen.verification;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LocalVariable;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Follows the mod's compiled code from every place the game calls it, and lists the calls that can wait. Work handed to
 * another thread is not followed. It reads the code instead of running it, so a branch no test plays is seen too.
 */
final class GameThreadCalls {
	private static final String MOD = "dev/agaminggod/mineagen/";
	/** What Minecraft's Util.backgroundExecutor and Util.ioPool give: threads beside the game's. */
	private static final String WORKERS = "net/minecraft/TracingExecutor";

	record Call(String owner, String name, String type) {
		String id() { return owner + '.' + name + type; }
		String shown() { return owner.substring(owner.lastIndexOf('/') + 1) + '.' + name; }
	}

	/** One call that can wait: the mod's method it stands in, what it calls, and how the game gets there. */
	record Find(String place, String waits, List<String> path) {
		String key() { return place + " > " + waits; }
	}

	private record Lambda(Call body, String shape) { }
	/** A lambda, or a lambda-shaped parameter of the method (index), and the call that takes it, if one does. */
	private record Handed(Lambda lambda, int parameter, Call taker, int position, boolean toTheGame) { }
	private record Body(Call self, List<Call> calls, List<Handed> handed, List<Held> held) { }
	/** A lock this method takes, and what it calls and hands on while it has it. */
	private record Held(String lock, List<Call> calls, List<Handed> handed) { }
	/** What a value can be: a lambda, or a parameter of the method (index). */
	private record Value(Lambda lambda, int parameter) { }
	/** A value made by the instruction {@code at} and not used yet; nothing is known of one without {@code values}. */
	private record Made(List<Value> values, String shape, int at) { }
	/** A local variable, from its first to its last instruction. */
	private record Variable(int slot, int from, int to, String name, String type) {
		/** One set on both sides of an "if" is written down twice, with a range for each side. */
		String key() { return slot + " " + name + " " + type; }
	}

	private final Map<String, ClassModel> classes = new HashMap<>();
	private final Map<String, Body> bodies = new LinkedHashMap<>();
	private final Map<String, Set<String>> below = new HashMap<>();
	private final Map<String, List<Call>> lambdasByShape = new HashMap<>();
	/** Parameters ("method#index") that a method passes on to another thread. */
	private final Set<String> passedOn = new HashSet<>();
	/** Parameters that a method keeps in a list or queue, for whoever empties it. */
	private final Set<String> kept = new HashSet<>();
	/** Parameters that a method runs itself, or has run at once. A method can do that and pass the same one on. */
	private final Set<String> runHere = new HashSet<>();
	private final Map<String, Set<String>> nextCalls = new HashMap<>();

	/** Reads the classes below {@code root} whose name starts with {@code only}. */
	GameThreadCalls(Path root, String only) throws IOException {
		List<Path> files;
		try (var walk = Files.walk(root)) {
			files = walk.filter(file -> file.toString().endsWith(".class")
					&& root.relativize(file).toString().replace('\\', '/').startsWith(only)).sorted().toList();
		}
		for (Path file : files) {
			ClassModel model = ClassFile.of().parse(Files.readAllBytes(file));
			classes.put(model.thisClass().asInternalName(), model);
		}
		for (ClassModel model : classes.values()) {
			String name = model.thisClass().asInternalName();
			model.superclass().ifPresent(parent -> below.computeIfAbsent(parent.asInternalName(), ignored -> new LinkedHashSet<>()).add(name));
			model.interfaces().forEach(parent -> below.computeIfAbsent(parent.asInternalName(), ignored -> new LinkedHashSet<>()).add(name));
			for (MethodModel method : model.methods()) read(name, method);
		}
		for (Body body : bodies.values()) for (Handed handed : body.handed) {
			if (handed.lambda != null) lambdasByShape.computeIfAbsent(handed.lambda.shape, ignored -> new ArrayList<>()).add(handed.lambda.body);
		}
		for (boolean grew = true; grew;) {
			grew = false;
			for (Body body : bodies.values()) for (Handed handed : body.handed) {
				if (handed.parameter < 0) continue;
				if (runsLater(handed)) grew |= kept.add(body.self.id() + '#' + handed.parameter);
				else if (leavesTheThread(handed)) grew |= passedOn.add(body.self.id() + '#' + handed.parameter);
				if (runsHere(handed)) grew |= runHere.add(body.self.id() + '#' + handed.parameter);
			}
		}
	}

	int methods() {
		return bodies.size();
	}

	private void read(String owner, MethodModel method) {
		if (method.code().isEmpty()) return;
		Call self = new Call(owner, method.methodName().stringValue(), method.methodType().stringValue());
		MethodTypeDesc type = method.methodTypeSymbol();
		boolean isStatic = method.flags().has(AccessFlag.STATIC);
		List<CodeElement> code = method.code().get().elementList();
		Map<Integer, Variable> parameters = new HashMap<>();
		Map<String, List<Value>> values = new HashMap<>();
		List<Variable> variables = variables(code);
		for (int index = 0, slot = isStatic ? 0 : 1; index < type.parameterCount(); index++) {
			String shape = type.parameterType(index).descriptorString();
			parameters.put(slot, new Variable(slot, 0, code.size(), "parameter " + index, shape));
			if (shape.startsWith("L")) values.computeIfAbsent(variable(variables, parameters, slot, 0).key(), ignored -> new ArrayList<>()).add(new Value(null, index));
			slot += shape.equals("J") || shape.equals("D") ? 2 : 1;
		}
		Map<String, String> copies = new HashMap<>(); // the field a variable was filled from
		CodeElement previous = null;
		for (int at = 0; at < code.size(); at++) {
			if (!(code.get(at) instanceof Instruction)) continue;
			if (code.get(at) instanceof StoreInstruction store) {
				String variable = variable(variables, parameters, store.slot(), at).key();
				Lambda lambda = previous instanceof InvokeDynamicInstruction dynamic ? lambda(dynamic) : null;
				if (lambda != null) values.computeIfAbsent(variable, ignored -> new ArrayList<>()).add(new Value(lambda, -1));
				if (previous instanceof FieldInstruction field) copies.put(variable, field.owner().asInternalName() + '.' + field.name().stringValue());
			}
			previous = code.get(at);
		}
		List<Call> calls = new ArrayList<>();
		List<Handed> handed = new ArrayList<>();
		List<Held> held = new ArrayList<>();
		Map<Integer, Held> open = new LinkedHashMap<>(); // by the last instruction that gives the lock back
		Map<Integer, Held> left = new LinkedHashMap<>(); // given back on a way out that has not ended yet
		if (method.flags().has(AccessFlag.SYNCHRONIZED)) held.add(new Held(owner + (isStatic ? ".class" : ""), calls, handed));
		String object = null;
		List<Made> waiting = new ArrayList<>();
		Map<Label, List<Made>> either = new HashMap<>();
		Set<String> loaded = new HashSet<>();
		Map<Integer, Integer> releases = releases(code);
		String pushed = ""; // the type of the value made last, where the code tells it
		int before = -1; // the instruction that made it
		for (int at = 0; at < code.size(); at++) {
			CodeElement element = code.get(at);
			open.remove(at);
			if (element instanceof ReturnInstruction || element instanceof ThrowInstruction || element instanceof BranchInstruction branch && leaves(branch)) {
				for (var each : left.entrySet()) if (each.getKey() > at) open.put(each.getKey(), each.getValue());
				left.clear();
			}
			switch (element) {
				case InvokeDynamicInstruction dynamic -> {
					Lambda lambda = lambda(dynamic);
					if (lambda != null) waiting.add(new Made(List.of(new Value(lambda, -1)), lambda.shape, at));
				}
				case FieldInstruction field -> {
					String type2 = field.type().stringValue();
					object = lock(type2, field.owner().asInternalName() + '.' + field.name().stringValue());
					if (type2.startsWith("L") && (field.opcode() == Opcode.GETSTATIC || field.opcode() == Opcode.GETFIELD)) waiting.add(new Made(List.of(), type2, at));
					if (field.opcode() == Opcode.GETSTATIC || field.opcode() == Opcode.PUTSTATIC) firstUse(field.owner().asInternalName(), self.name.equals("<clinit>") ? owner : "", calls, open.values());
				}
				case NewObjectInstruction made -> firstUse(made.className().asInternalName(), owner, calls, open.values());
				case ConstantInstruction constant when constant.constantValue() instanceof ClassDesc type2 -> object = internal(type2) + ".class";
				case MonitorInstruction monitor when monitor.opcode() == Opcode.MONITORENTER -> {
					Held taken = new Held(String.valueOf(object), new ArrayList<>(), new ArrayList<>());
					held.add(taken);
					open.put(releases.get(at), taken);
				}
				case MonitorInstruction ignored -> {
					Held given = open.remove(releases.get(at));
					if (given != null) left.put(releases.get(at), given);
				}
				case StoreInstruction store -> {
					if (waiting.isEmpty() || waiting.getLast().at != before) break;
					List<Value> holds = values.computeIfAbsent(variable(variables, parameters, store.slot(), at).key(), ignored -> new ArrayList<>());
					for (Value value : waiting.removeLast().values) if (!holds.contains(value)) holds.add(value);
				}
				// Only asked whether it is there.
				case BranchInstruction branch when !leaves(branch) -> {
					if (!waiting.isEmpty() && waiting.getLast().at == before) waiting.removeLast();
				}
				// "a ? this : that": the first value waits where the second is made.
				case BranchInstruction branch -> {
					if (!waiting.isEmpty() && waiting.getLast().at == before) either.computeIfAbsent(branch.target(), ignored -> new ArrayList<>()).add(waiting.removeLast());
				}
				case LabelTarget target when either.containsKey(target.label()) -> {
					List<Made> choices = either.remove(target.label());
					if (!waiting.isEmpty() && waiting.getLast().at == before) choices.add(waiting.removeLast());
					waiting.add(new Made(choices.stream().flatMap(choice -> choice.values.stream()).toList(),
							choices.stream().filter(choice -> !choice.values.isEmpty()).findFirst().orElse(choices.getFirst()).shape, before));
				}
				case LoadInstruction load -> {
					Variable variable = variable(variables, parameters, load.slot(), at);
					List<Value> holds = values.getOrDefault(variable.key(), List.of());
					loaded.add(variable.key());
					String shape = !variable.type.isEmpty() ? variable.type : holds.stream().filter(one -> one.lambda != null).map(one -> one.lambda.shape).findFirst().orElse("");
					object = load.slot() == 0 && !isStatic ? owner : lock(shape, copies.getOrDefault(variable.key(), owner + '.' + variable.name));
					if (shape.startsWith("L")) waiting.add(new Made(holds, shape, at));
				}
				case InvokeInstruction invoke -> {
					Call call = new Call(invoke.owner().asInternalName(), invoke.name().stringValue(), invoke.type().stringValue());
					if (invoke.opcode() == Opcode.INVOKESTATIC) firstUse(call.owner, owner, calls, open.values());
					calls.add(call);
					for (Held lock : open.values()) lock.calls.add(call);
					MethodTypeDesc takes = invoke.typeSymbol();
					boolean toTheGame = call.type.contains("Ljava/util/concurrent/Executor;)") && ofTheGame(pushed.substring(Math.min(1, pushed.length())));
					for (int index = takes.parameterCount() - 1; index >= 0; index--) {
						String shape = takes.parameterType(index).descriptorString();
						for (int each = waiting.size() - 1; each >= 0; each--) {
							Made value = waiting.get(each);
							boolean lambda = value.values.stream().anyMatch(one -> one.lambda != null);
							boolean fits = value.shape.equals(shape) || shape.equals("Ljava/lang/Object;") && takesAnyLambda(call)
									&& (lambda || !value.values.isEmpty() && value.at == before && (runnable(value.shape) || !keeps(call)));
							if (!fits) continue;
							hand(waiting.remove(each), call, index, toTheGame, handed, open.values());
							break;
						}
					}
					// The object the call is made on is used up too: a lambda run here is this method's own work.
					if (invoke.opcode() != Opcode.INVOKESTATIC) for (int each = waiting.size() - 1; each >= 0; each--) {
						if (!waiting.get(each).shape.equals('L' + call.owner + ';')) continue;
						hand(waiting.remove(each), null, -1, false, handed, open.values());
						break;
					}
					String made = takes.returnType().descriptorString();
					if (made.startsWith("L")) waiting.add(new Made(List.of(), made, at));
				}
				default -> { }
			}
			if (!(element instanceof Instruction)) continue;
			before = at;
			pushed = switch (element) {
				case LoadInstruction load -> variable(variables, parameters, load.slot(), at).type;
				case FieldInstruction field -> field.type().stringValue();
				case InvokeInstruction invoke -> invoke.typeSymbol().returnType().descriptorString();
				default -> "";
			};
		}
		either.values().forEach(waiting::addAll);
		for (Made value : waiting) for (Value one : value.values) if (one.lambda != null) handed.add(new Handed(one.lambda, -1, null, -1, false));
		values.forEach((variable, holds) -> {
			if (!loaded.contains(variable)) for (Value one : holds) if (one.lambda != null) handed.add(new Handed(one.lambda, -1, null, -1, false));
		});
		bodies.put(self.id(), new Body(self, calls, handed, held));
	}

	private static void hand(Made value, Call taker, int position, boolean toTheGame, List<Handed> handed, Collection<Held> open) {
		for (Value one : value.values) {
			Handed given = new Handed(one.lambda, one.parameter, taker, position, toTheGame);
			handed.add(given);
			for (Held lock : open) lock.handed.add(given);
		}
	}

	private static Lambda lambda(InvokeDynamicInstruction dynamic) {
		if (!dynamic.bootstrapMethod().owner().displayName().equals("LambdaMetafactory")
				|| !(dynamic.bootstrapArgs().get(1) instanceof DirectMethodHandleDesc handle)) return null;
		return new Lambda(new Call(internal(handle.owner()), handle.methodName(), handle.lookupDescriptor()), dynamic.typeSymbol().returnType().descriptorString());
	}

	/** The variables as the compiler wrote them down: one slot can serve several, one after the other. */
	private static List<Variable> variables(List<CodeElement> code) {
		Map<Label, Integer> labels = new HashMap<>();
		for (int at = 0; at < code.size(); at++) if (code.get(at) instanceof LabelTarget target) labels.put(target.label(), at);
		List<Variable> found = new ArrayList<>();
		for (CodeElement element : code) if (element instanceof LocalVariable local) {
			found.add(new Variable(local.slot(), labels.getOrDefault(local.startScope(), 0), labels.getOrDefault(local.endScope(), code.size()),
					local.name().stringValue(), local.type().stringValue()));
		}
		return found;
	}

	/** The variable an instruction uses. The first store into one stands just before its first instruction. */
	private static Variable variable(List<Variable> variables, Map<Integer, Variable> parameters, int slot, int at) {
		Variable next = null;
		for (Variable each : variables) {
			if (each.slot != slot || each.to <= at) continue;
			if (each.from <= at) return each;
			if (next == null || each.from < next.from) next = each;
		}
		if (next != null) return next;
		return parameters.getOrDefault(slot, new Variable(slot, 0, Integer.MAX_VALUE, "local " + slot, ""));
	}

	private static boolean leaves(BranchInstruction branch) {
		return branch.opcode() == Opcode.GOTO || branch.opcode() == Opcode.GOTO_W;
	}

	/**
	 * For each place that takes a lock or gives it back, the last one that gives that lock back. The compiler keeps the lock in
	 * a slot of its own and writes an exit for every way out, so a block with an early return has several.
	 */
	private static Map<Integer, Integer> releases(List<CodeElement> code) {
		Map<Integer, Integer> found = new HashMap<>(), taken = new HashMap<>(), given = new HashMap<>();
		int stored = -1, loaded = -1;
		for (int at = 0; at < code.size(); at++) {
			switch (code.get(at)) {
				case StoreInstruction store -> stored = store.slot();
				case LoadInstruction load -> loaded = load.slot();
				case MonitorInstruction monitor when monitor.opcode() == Opcode.MONITORENTER -> {
					taken.put(stored, at);
					found.put(at, code.size() + at);
				}
				case MonitorInstruction ignored -> {
					if (!taken.containsKey(loaded)) break;
					given.put(at, taken.get(loaded));
					found.put(taken.get(loaded), at);
				}
				default -> { }
			}
		}
		given.forEach((at, from) -> found.put(at, found.get(from)));
		return found;
	}

	/** Fabric's Event.register and Java's lists and queues take a plain Object. */
	private static boolean takesAnyLambda(Call call) {
		return call.owner.equals("net/fabricmc/fabric/api/event/Event") && call.name.equals("register") || keeps(call);
	}

	private static boolean keeps(Call call) {
		return call.owner.startsWith("java/util/") && switch (call.name) {
			case "add", "addFirst", "addLast", "addIfAbsent", "offer", "offerFirst", "offerLast", "push", "put", "putIfAbsent", "set", "getAndSet" -> true;
			default -> false;
		};
	}

	private static boolean runnable(String shape) {
		return shape.startsWith("Ljava/util/function/") || shape.equals("Ljava/lang/Runnable;") || shape.equals("Ljava/util/concurrent/Callable;");
	}

	/** One of the mod's own objects is known by its class, as in its synchronized methods; any other by the field or variable it is in. */
	private static String lock(String type, String place) {
		return type.startsWith('L' + MOD) ? internal(ClassDesc.ofDescriptor(type)) : place;
	}

	/** The first use of a class runs its static set-up, on the thread that uses it; a lambda in a static field is met there too. */
	private static void firstUse(String used, String user, List<Call> calls, Collection<Held> open) {
		if (!used.startsWith(MOD) || used.equals(user)) return;
		Call setUp = new Call(used, "<clinit>", "()V");
		calls.add(setUp);
		for (Held lock : open) lock.calls.add(setUp);
	}

	private static String internal(ClassDesc type) {
		String descriptor = type.descriptorString();
		return descriptor.startsWith("L") ? descriptor.substring(1, descriptor.length() - 1) : descriptor;
	}

	/**
	 * Work that is not done where it is made, but by the game's thread: given to the server as its executor, registered for an event, or put in a list
	 * or queue. Nothing tells who empties a queue, so each is taken for the game's.
	 */
	private boolean runsLater(Handed handed) {
		if (handed.taker == null) return false;
		if (handed.toTheGame || keeps(handed.taker)) return true;
		if (ofTheGame(handed.taker.owner)) return handed.taker.name.equals("register") || handed.taker.name.equals("submit") || handed.taker.name.startsWith("execute");
		return targets(handed.taker).stream().anyMatch(target -> kept.contains(target + '#' + handed.position));
	}

	private boolean leavesTheThread(Handed handed) {
		if (handed.taker == null || runsLater(handed)) return false;
		if (startsElsewhere(handed.taker)) return true;
		return targets(handed.taker).stream().anyMatch(target -> passedOn.contains(target + '#' + handed.position));
	}

	private boolean runsHere(Handed handed) {
		if (handed.taker == null) return true;
		Collection<String> targets = targets(handed.taker);
		return targets.isEmpty() ? !runsLater(handed) && !leavesTheThread(handed) : targets.stream().anyMatch(target -> runHere.contains(target + '#' + handed.position));
	}

	/** Nothing of it is done by the method that hands it on. */
	private boolean onlyLater(Handed handed) {
		return (runsLater(handed) || leavesTheThread(handed)) && !runsHere(handed);
	}

	/** The Java library's ways to run something on another thread. */
	private static boolean startsElsewhere(Call call) {
		if (!call.owner.startsWith("java/") && !call.owner.equals(WORKERS) && !call.owner.startsWith("com/sun/net/")) return false;
		return switch (call.name) {
			case "execute", "submit", "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay", "startVirtualThread", "createContext" -> true;
			case "start", "unstarted" -> call.owner.startsWith("java/lang/Thread");
			case "<init>" -> call.owner.equals("java/lang/Thread");
			default -> call.name.endsWith("Async");
		};
	}

	/** Where the game itself calls the mod: a handler given to Fabric or Minecraft, work queued for its thread, a mixin, or an override of a game method. */
	private Map<String, String> entries() {
		Map<String, String> found = new LinkedHashMap<>();
		for (Body body : bodies.values()) for (Handed handed : body.handed) {
			if (handed.lambda == null || handed.taker == null || !ofTheGame(handed.taker.owner) && !runsLater(handed)) continue;
			found.putIfAbsent(handed.lambda.body.id(), "given to " + handed.taker.shown() + " in " + place(body.self));
		}
		for (ClassModel model : classes.values()) {
			String name = model.thisClass().asInternalName();
			boolean mixin = name.contains("/mixin/");
			boolean overrides = model.superclass().map(parent -> ofTheGame(parent.asInternalName())).orElse(false)
					|| model.interfaces().stream().anyMatch(parent -> ofTheGame(parent.asInternalName()));
			if (!mixin && !overrides) continue;
			for (MethodModel method : model.methods()) {
				if (!mixin && method.flags().has(AccessFlag.STATIC)) continue;
				String id = name + '.' + method.methodName().stringValue() + method.methodType().stringValue();
				if (bodies.containsKey(id) && !method.methodName().stringValue().equals("onInitialize")) found.putIfAbsent(id, mixin ? "a mixin" : "a game type");
			}
		}
		return found;
	}

	private static boolean ofTheGame(String owner) {
		if (owner.startsWith(WORKERS)) return false;
		return owner.startsWith("net/minecraft/") || owner.startsWith("net/fabricmc/") || owner.startsWith("com/mojang/") || owner.startsWith("carpet/");
	}

	/** The mod's own methods a call can end in: the named one, or any version of it in a class below. */
	private Collection<String> targets(Call call) {
		if (!call.owner.startsWith(MOD) && !below.containsKey(call.owner)) return List.of();
		Set<String> found = new LinkedHashSet<>();
		String method = call.name + call.type, own = written(call.owner, method);
		if (own != null) found.add(own);
		if (found.isEmpty()) inherited(call.owner, method, found);
		if (call.name.equals("<init>") || call.name.equals("<clinit>")) return found;
		ArrayDeque<String> open = new ArrayDeque<>(below.getOrDefault(call.owner, Set.of()));
		Set<String> seen = new HashSet<>();
		while (!open.isEmpty()) {
			String owner = open.poll();
			if (!seen.add(owner)) continue;
			String there = written(owner, method); // its own, or from a class above it that knows nothing of the interface
			if (there != null) found.add(there);
			open.addAll(below.getOrDefault(owner, Set.of()));
		}
		ClassModel owner = classes.get(call.owner);
		if (owner != null && owner.flags().has(AccessFlag.INTERFACE)) {
			// An abstract method of one of the mod's own interfaces also ends in every lambda of that shape.
			boolean unwritten = owner.methods().stream().anyMatch(each -> each.methodName().stringValue().equals(call.name) && each.code().isEmpty());
			if (unwritten) lambdasByShape.getOrDefault('L' + call.owner + ';', List.of()).forEach(body -> found.add(body.id()));
		}
		return found;
	}

	/** The method as the class or the nearest class above it writes it. */
	private String written(String owner, String method) {
		for (String at = owner; at != null && classes.containsKey(at); at = classes.get(at).superclass().map(parent -> parent.asInternalName()).orElse(null)) {
			if (bodies.containsKey(at + '.' + method)) return at + '.' + method;
		}
		return null;
	}

	/** A method with a body in an interface of the class or of a class above it. */
	private void inherited(String owner, String method, Set<String> found) {
		ClassModel model = classes.get(owner);
		if (model == null) return;
		if (model.flags().has(AccessFlag.INTERFACE) && bodies.containsKey(owner + '.' + method)) {
			found.add(owner + '.' + method);
			return;
		}
		model.interfaces().forEach(parent -> inherited(parent.asInternalName(), method, found));
		model.superclass().ifPresent(parent -> inherited(parent.asInternalName(), method, found));
	}

	private Set<String> next(String id) {
		return nextCalls.computeIfAbsent(id, ignored -> {
			Body body = bodies.get(id);
			if (body == null) return Set.of();
			return next(body.calls, body.handed);
		});
	}

	private Set<String> next(List<Call> calls, List<Handed> given) {
		Set<String> next = new LinkedHashSet<>();
		for (Call call : calls) next.addAll(targets(call));
		for (Handed handed : given) {
			// A lambda of the mod's own shape is followed where it is called.
			if (handed.lambda == null || handed.lambda.shape.startsWith('L' + MOD) || onlyLater(handed)) continue;
			next.addAll(targets(handed.lambda.body));
		}
		return next;
	}

	/** What a method calls itself, with references straight to somebody else's method that stay on this thread. */
	private List<Call> calls(Body body) {
		return calls(body.calls, body.handed);
	}

	private List<Call> calls(List<Call> made, List<Handed> given) {
		List<Call> calls = new ArrayList<>(made);
		for (Handed handed : given) {
			if (handed.lambda != null && !handed.lambda.body.owner.startsWith(MOD) && (!leavesTheThread(handed) || runsHere(handed))) calls.add(handed.lambda.body);
		}
		return calls;
	}

	/** Every method reached from {@code open}, with the one it was first reached from. */
	private Map<String, String> reached(Collection<String> open, Predicate<String> notFollowed) {
		Map<String, String> from = new LinkedHashMap<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		for (String id : open) if (from.putIfAbsent(id, "") == null) queue.add(id);
		while (!queue.isEmpty()) {
			String id = queue.poll();
			if (notFollowed.test(id)) continue;
			for (String to : next(id)) if (from.putIfAbsent(to, id) == null) queue.add(to);
		}
		return from;
	}

	/** The static set-up of a class, which runs once: a lock held during it is not a slow lock. */
	private static final Predicate<String> ONCE = id -> id.endsWith(".<clinit>()V");

	/** Locks that another thread holds while it waits: the lock, and where that thread waits with it. */
	private Map<String, String> slowLocks(Predicate<Call> waits) {
		List<String> elsewhere = new ArrayList<>();
		for (Body body : bodies.values()) {
			for (Handed handed : body.handed) if (handed.lambda != null && leavesTheThread(handed)) elsewhere.addAll(targets(handed.lambda.body));
			if (body.self.name.equals("run") && body.self.type.equals("()V")) elsewhere.add(body.self.id());
		}
		Map<String, String> found = new TreeMap<>();
		for (String id : reached(elsewhere, ONCE).keySet()) {
			Body body = bodies.get(id);
			if (body == null) continue;
			for (Held held : body.held) {
				if (found.containsKey(held.lock)) continue;
				for (Call call : calls(held.calls, held.handed)) if (waits.test(call)) found.putIfAbsent(held.lock, place(body.self) + " > " + call.shown());
				for (String under : reached(next(held.calls, held.handed), ONCE).keySet()) {
					if (!bodies.containsKey(under) || ONCE.test(under)) continue;
					for (Call call : calls(bodies.get(under))) if (waits.test(call)) found.putIfAbsent(held.lock, place(body.self) + " > " + place(parse(under)) + " > " + call.shown());
				}
			}
		}
		return found;
	}

	/** Whether an allowance (a place, "place > call" or "lock X") still covers something that can wait. */
	boolean stillWaits(String allowed, Predicate<Call> waits, Predicate<Call> longWaits) {
		if (allowed.startsWith("lock ")) return slowLocks(longWaits).keySet().stream().anyMatch(lock -> lockName(lock).equals(allowed));
		String place = allowed.split(" > ")[0];
		List<Body> here = bodies.values().stream().filter(body -> place(body.self).equals(place)).toList();
		if (allowed.contains(" > ")) return here.stream().flatMap(body -> calls(body).stream()).anyMatch(call -> waits.test(call) && allowed.equals(place + " > " + call.shown()));
		return reached(here.stream().map(body -> body.self.id()).toList(), id -> false).keySet().stream()
				.anyMatch(id -> bodies.containsKey(id) && calls(bodies.get(id)).stream().anyMatch(waits));
	}

	private static String lockName(String lock) {
		return "lock " + lock.substring(lock.lastIndexOf('/') + 1).replace('$', '.');
	}

	/** Every call on the game's thread that {@code waits} names, once a place, by the shortest way there. */
	List<Find> find(Predicate<Call> waits, Predicate<Call> longWaits, Set<String> allowed) {
		Map<String, String> entries = entries();
		Map<String, String> slowLocks = slowLocks(longWaits);
		Map<String, String> from = reached(entries.keySet().stream().sorted().toList(), id -> allowed.contains(place(parse(id))));
		Map<String, Find> finds = new TreeMap<>();
		Set<String> locks = new HashSet<>();
		for (String id : from.keySet()) {
			Body body = bodies.get(id);
			if (body == null || allowed.contains(place(body.self))) continue;
			for (Call call : calls(body)) if (waits.test(call)) report(finds, id, call.shown(), from, entries);
			for (Held held : body.held) {
				String lock = lockName(held.lock);
				if (!slowLocks.containsKey(held.lock) || allowed.contains(lock) || !locks.add(lock)) continue;
				report(finds, id, lock + ", which another thread holds during " + slowLocks.get(held.lock), from, entries);
			}
		}
		return finds.values().stream().filter(find -> !allowed.contains(find.key())).toList();
	}

	private void report(Map<String, Find> finds, String id, String waits, Map<String, String> from, Map<String, String> entries) {
		List<String> path = new ArrayList<>();
		String start = id;
		for (String at = id; !at.isEmpty(); at = from.get(at)) {
			start = at;
			path.addFirst(place(parse(at)));
		}
		path.addFirst(entries.get(start));
		Find find = new Find(place(parse(id)), waits, List.copyOf(path));
		finds.putIfAbsent(find.key(), find);
	}

	private static Call parse(String id) {
		int type = id.indexOf('('), name = id.lastIndexOf('.', type);
		return new Call(id.substring(0, name), id.substring(name + 1, type), id.substring(type));
	}

	/** Class and method as a person writes them; a lambda counts to the method it stands in. */
	static String place(Call call) {
		String owner = call.owner.substring(call.owner.lastIndexOf('/') + 1).replace('$', '.');
		String name = call.name;
		if (name.startsWith("lambda$")) name = name.substring(7, name.lastIndexOf('$'));
		return owner + '.' + name;
	}
}
