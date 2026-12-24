package dev.agaminggod.mineagen.verification;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LocalVariable;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.StoreInstruction;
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

	private final Map<String, ClassModel> classes = new HashMap<>();
	private final Map<String, Body> bodies = new LinkedHashMap<>();
	private final Map<String, Set<String>> below = new HashMap<>();
	private final Map<String, List<Call>> lambdasByShape = new HashMap<>();
	/** Parameters ("method#index") that a method passes on to another thread. */
	private final Set<String> passedOn = new HashSet<>();
	/** Parameters that a method keeps in a list or queue, for whoever empties it. */
	private final Set<String> kept = new HashSet<>();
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
		Map<Integer, Integer> slots = new HashMap<>();
		Map<Integer, String> locals = new HashMap<>();
		for (int index = 0, slot = isStatic ? 0 : 1; index < type.parameterCount(); index++) {
			ClassDesc parameter = type.parameterType(index);
			slots.put(slot, index);
			locals.put(slot, parameter.descriptorString());
			slot += parameter.equals(ClassDesc.ofDescriptor("J")) || parameter.equals(ClassDesc.ofDescriptor("D")) ? 2 : 1;
		}
		List<Call> calls = new ArrayList<>();
		List<Handed> handed = new ArrayList<>();
		List<Held> held = new ArrayList<>();
		Map<Integer, Held> open = new LinkedHashMap<>(); // by the last instruction that gives the lock back
		if (method.flags().has(AccessFlag.SYNCHRONIZED)) held.add(new Held(owner + (isStatic ? ".class" : ""), calls, handed));
		String object = null;
		List<Object[]> waiting = new ArrayList<>(); // {lambda or null, parameter index or -1, type descriptor, instruction}
		List<CodeElement> code = method.code().get().elementList();
		Map<Integer, Integer> releases = releases(code);
		Map<Integer, String> names = new HashMap<>();
		for (CodeElement element : code) if (element instanceof LocalVariable local) {
			locals.put(local.slot(), local.typeSymbol().descriptorString());
			names.put(local.slot(), local.name().stringValue());
		}
		Map<Integer, Object[]> stored = new HashMap<>(); // a lambda in a local variable
		String pushed = ""; // the type of the value made last, where the code tells it
		int before = -1; // the instruction that made it
		for (int at = 0; at < code.size(); at++) {
			CodeElement element = code.get(at);
			open.remove(at);
			switch (element) {
				case InvokeDynamicInstruction dynamic -> {
					if (dynamic.bootstrapMethod().owner().displayName().equals("LambdaMetafactory")
							&& dynamic.bootstrapArgs().get(1) instanceof DirectMethodHandleDesc handle) {
						String shape = dynamic.typeSymbol().returnType().descriptorString();
						waiting.add(new Object[] {new Lambda(new Call(internal(handle.owner()), handle.methodName(), handle.lookupDescriptor()), shape), -1, shape, at});
					}
				}
				case FieldInstruction field -> {
					String type2 = field.type().stringValue();
					object = lock(type2, field.owner().asInternalName() + '.' + field.name().stringValue());
					if (type2.startsWith("L") && (field.opcode() == Opcode.GETSTATIC || field.opcode() == Opcode.GETFIELD)) waiting.add(new Object[] {null, -1, type2, at});
					if (field.opcode() == Opcode.GETSTATIC || field.opcode() == Opcode.PUTSTATIC) firstUse(field.owner().asInternalName(), owner, calls, open.values());
				}
				case NewObjectInstruction made -> firstUse(made.className().asInternalName(), owner, calls, open.values());
				case ConstantInstruction constant when constant.constantValue() instanceof ClassDesc type2 -> object = internal(type2) + ".class";
				case MonitorInstruction monitor when monitor.opcode() == Opcode.MONITORENTER -> {
					Held taken = new Held(String.valueOf(object), new ArrayList<>(), new ArrayList<>());
					held.add(taken);
					open.put(releases.get(at), taken);
				}
				case StoreInstruction store -> {
					Object[] last = waiting.isEmpty() ? null : waiting.getLast();
					stored.remove(store.slot());
					if (last != null && (int) last[3] == before && last[0] != null) stored.put(store.slot(), waiting.removeLast());
				}
				case LoadInstruction load -> {
					String shape = locals.getOrDefault(load.slot(), "");
					object = load.slot() == 0 && !isStatic ? owner : lock(shape, owner + '.' + names.getOrDefault(load.slot(), "local " + load.slot()));
					if (stored.containsKey(load.slot())) {
						Object[] value = stored.get(load.slot());
						waiting.add(new Object[] {value[0], -1, value[2], at});
					} else if (shape.startsWith("L")) waiting.add(new Object[] {null, slots.getOrDefault(load.slot(), -1), shape, at});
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
							boolean fits = waiting.get(each)[2].equals(shape)
									|| shape.equals("Ljava/lang/Object;") && takesAnyLambda(call)
									&& (waiting.get(each)[0] != null || (int) waiting.get(each)[1] >= 0 && (int) waiting.get(each)[3] == before && runnable((String) waiting.get(each)[2]));
							if (!fits) continue;
							Object[] value = waiting.remove(each);
							if (value[0] == null && (int) value[1] < 0) break; // from a field or another call: nobody knows which
							Handed given = new Handed((Lambda) value[0], (int) value[1], call, index, toTheGame);
							handed.add(given);
							for (Held lock : open.values()) lock.handed.add(given);
							break;
						}
					}
					// The object the call is made on is used up too: a lambda run here is this method's own work.
					if (invoke.opcode() != Opcode.INVOKESTATIC) for (int each = waiting.size() - 1; each >= 0; each--) {
						if (!waiting.get(each)[2].equals('L' + call.owner + ';')) continue;
						Object[] value = waiting.remove(each);
						if (value[0] == null) break;
						Handed run = new Handed((Lambda) value[0], -1, null, -1, false);
						handed.add(run);
						for (Held lock : open.values()) lock.handed.add(run);
						break;
					}
					String made = takes.returnType().descriptorString();
					if (made.startsWith("L")) waiting.add(new Object[] {null, -1, made, at});
				}
				default -> { }
			}
			if (!(element instanceof Instruction)) continue;
			before = at;
			pushed = switch (element) {
				case LoadInstruction load -> locals.getOrDefault(load.slot(), "");
				case FieldInstruction field -> field.type().stringValue();
				case InvokeInstruction invoke -> invoke.typeSymbol().returnType().descriptorString();
				default -> "";
			};
		}
		for (Object[] value : waiting) if (value[0] != null) handed.add(new Handed((Lambda) value[0], -1, null, -1, false));
		bodies.put(self.id(), new Body(self, calls, handed, held));
	}

	/**
	 * For each place that takes a lock, the last one that gives it back. The compiler keeps the lock in a slot of its own and
	 * writes an exit for every way out, so a block with an early return has several.
	 */
	private static Map<Integer, Integer> releases(List<CodeElement> code) {
		Map<Integer, Integer> found = new HashMap<>(), taken = new HashMap<>();
		int stored = -1, loaded = -1;
		for (int at = 0; at < code.size(); at++) {
			switch (code.get(at)) {
				case StoreInstruction store -> stored = store.slot();
				case LoadInstruction load -> loaded = load.slot();
				case MonitorInstruction monitor when monitor.opcode() == Opcode.MONITORENTER -> {
					taken.put(stored, at);
					found.put(at, code.size() + at);
				}
				case MonitorInstruction ignored -> { if (taken.containsKey(loaded)) found.put(taken.get(loaded), at); }
				default -> { }
			}
		}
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

	/** The first use of a class runs its static set-up, on the thread that uses it. */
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
	 * Work that is not done where it is made, but by the game's thread: given to the server as its executor, or put in a list
	 * or queue. Nothing tells who empties a queue, so each is taken for the game's.
	 */
	private boolean runsLater(Handed handed) {
		if (handed.taker == null) return false;
		if (handed.toTheGame || keeps(handed.taker)) return true;
		if (ofTheGame(handed.taker.owner)) return handed.taker.name.equals("submit") || handed.taker.name.startsWith("execute");
		return targets(handed.taker).stream().anyMatch(target -> kept.contains(target + '#' + handed.position));
	}

	private boolean leavesTheThread(Handed handed) {
		if (handed.taker == null || runsLater(handed)) return false;
		if (startsElsewhere(handed.taker)) return true;
		return targets(handed.taker).stream().anyMatch(target -> passedOn.contains(target + '#' + handed.position));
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
		for (String owner = call.owner; owner != null && classes.containsKey(owner);
				owner = classes.get(owner).superclass().map(parent -> parent.asInternalName()).orElse(null)) {
			String id = owner + '.' + call.name + call.type;
			if (!bodies.containsKey(id)) continue;
			found.add(id);
			break;
		}
		if (found.isEmpty()) inherited(call.owner, call.name + call.type, found);
		if (call.name.equals("<init>") || call.name.equals("<clinit>")) return found;
		ArrayDeque<String> open = new ArrayDeque<>(below.getOrDefault(call.owner, Set.of()));
		Set<String> seen = new HashSet<>();
		while (!open.isEmpty()) {
			String owner = open.poll();
			if (!seen.add(owner)) continue;
			if (bodies.containsKey(owner + '.' + call.name + call.type)) found.add(owner + '.' + call.name + call.type);
			open.addAll(below.getOrDefault(owner, Set.of()));
		}
		ClassModel owner = classes.get(call.owner);
		if (owner != null && owner.flags().has(AccessFlag.INTERFACE)) {
			// An abstract method of one of the mod's own interfaces also ends in every lambda of that shape.
			boolean unwritten = owner.methods().stream().anyMatch(method -> method.methodName().stringValue().equals(call.name) && method.code().isEmpty());
			if (unwritten) lambdasByShape.getOrDefault('L' + call.owner + ';', List.of()).forEach(body -> found.add(body.id()));
		}
		return found;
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
			if (handed.lambda == null || handed.lambda.shape.startsWith('L' + MOD) || runsLater(handed) || leavesTheThread(handed)) continue;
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
			if (handed.lambda != null && !handed.lambda.body.owner.startsWith(MOD) && !leavesTheThread(handed)) calls.add(handed.lambda.body);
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
