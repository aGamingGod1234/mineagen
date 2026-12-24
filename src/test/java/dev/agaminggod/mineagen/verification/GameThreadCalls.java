package dev.agaminggod.mineagen.verification;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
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
	private record Handed(Lambda lambda, int parameter, Call taker, int position) { }
	private record Body(Call self, List<Call> calls, List<Handed> handed, List<Held> held) { }
	/** A lock this method takes, and the calls it makes while it has it. */
	private record Held(String lock, List<Call> calls) { }

	private final Map<String, ClassModel> classes = new HashMap<>();
	private final Map<String, Body> bodies = new LinkedHashMap<>();
	private final Map<String, Set<String>> below = new HashMap<>();
	private final Map<String, List<Call>> lambdasByShape = new HashMap<>();
	/** Parameters ("method#index") that a method passes on to another thread. */
	private final Set<String> passedOn = new HashSet<>();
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
				if (handed.parameter >= 0 && leavesTheThread(handed)) grew |= passedOn.add(body.self.id() + '#' + handed.parameter);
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
		for (int index = 0, slot = isStatic ? 0 : 1; index < type.parameterCount(); index++) {
			ClassDesc parameter = type.parameterType(index);
			slots.put(slot, index);
			slot += parameter.equals(ClassDesc.ofDescriptor("J")) || parameter.equals(ClassDesc.ofDescriptor("D")) ? 2 : 1;
		}
		List<Call> calls = new ArrayList<>();
		List<Handed> handed = new ArrayList<>();
		List<Held> held = new ArrayList<>();
		List<Held> open = new ArrayList<>();
		if (method.flags().has(AccessFlag.SYNCHRONIZED)) held.add(new Held(owner + (isStatic ? ".class" : ""), calls));
		String object = null;
		List<Object[]> waiting = new ArrayList<>(); // {lambda or null, parameter index, type descriptor}
		for (CodeElement element : method.code().get()) {
			switch (element) {
				case InvokeDynamicInstruction dynamic -> {
					if (dynamic.bootstrapMethod().owner().displayName().equals("LambdaMetafactory")
							&& dynamic.bootstrapArgs().get(1) instanceof DirectMethodHandleDesc handle) {
						String shape = dynamic.typeSymbol().returnType().descriptorString();
						waiting.add(new Object[] {new Lambda(new Call(internal(handle.owner()), handle.methodName(), handle.lookupDescriptor()), shape), -1, shape});
					}
				}
				case FieldInstruction field -> object = field.owner().asInternalName() + '.' + field.name().stringValue();
				case ConstantInstruction constant when constant.constantValue() instanceof ClassDesc type2 -> object = internal(type2) + ".class";
				case LoadInstruction load when load.slot() == 0 && !isStatic -> object = owner;
				case MonitorInstruction monitor when monitor.opcode() == Opcode.MONITORENTER -> {
					Held taken = new Held(String.valueOf(object), new ArrayList<>());
					held.add(taken);
					open.add(taken);
				}
				// The compiler writes a second exit for the way out by an exception, after the first; the calls between the two are few.
				case MonitorInstruction ignored -> { if (!open.isEmpty()) open.removeLast(); }
				case LoadInstruction load when slots.containsKey(load.slot()) -> {
					String shape = type.parameterType(slots.get(load.slot())).descriptorString();
					if (shape.startsWith("L")) waiting.add(new Object[] {null, slots.get(load.slot()), shape});
				}
				case InvokeInstruction invoke -> {
					Call call = new Call(invoke.owner().asInternalName(), invoke.name().stringValue(), invoke.type().stringValue());
					calls.add(call);
					for (Held lock : open) lock.calls.add(call);
					MethodTypeDesc takes = invoke.typeSymbol();
					for (int index = takes.parameterCount() - 1; index >= 0; index--) {
						String shape = takes.parameterType(index).descriptorString();
						for (int at = waiting.size() - 1; at >= 0; at--) {
							// Fabric's Event.register takes a plain Object.
							boolean fits = waiting.get(at)[2].equals(shape) || shape.equals("Ljava/lang/Object;") && waiting.get(at)[0] != null;
							if (!fits) continue;
							Object[] value = waiting.remove(at);
							handed.add(new Handed((Lambda) value[0], (int) value[1], call, index));
							break;
						}
					}
				}
				default -> { }
			}
		}
		for (Object[] value : waiting) if (value[0] != null) handed.add(new Handed((Lambda) value[0], -1, null, -1));
		bodies.put(self.id(), new Body(self, calls, handed, held));
	}

	private static String internal(ClassDesc type) {
		String descriptor = type.descriptorString();
		return descriptor.startsWith("L") ? descriptor.substring(1, descriptor.length() - 1) : descriptor;
	}

	private boolean leavesTheThread(Handed handed) {
		if (handed.taker == null) return false;
		if (startsElsewhere(handed.taker)) return true;
		return targets(handed.taker).stream().anyMatch(target -> passedOn.contains(target + '#' + handed.position));
	}

	/** The Java library's ways to run something on another thread. */
	private static boolean startsElsewhere(Call call) {
		if (!call.owner.startsWith("java/") && !call.owner.startsWith("com/sun/net/")) return false;
		return switch (call.name) {
			case "execute", "submit", "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay", "startVirtualThread", "createContext" -> true;
			case "start", "unstarted" -> call.owner.startsWith("java/lang/Thread");
			case "<init>" -> call.owner.equals("java/lang/Thread");
			default -> call.name.endsWith("Async");
		};
	}

	/** Where the game itself calls the mod: a handler given to Fabric or Minecraft, a mixin, or an override of a game method. */
	private Map<String, String> entries() {
		Map<String, String> found = new LinkedHashMap<>();
		for (Body body : bodies.values()) for (Handed handed : body.handed) {
			if (handed.lambda == null || handed.taker == null || !ofTheGame(handed.taker.owner)) continue;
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
		return owner.startsWith("net/minecraft/") || owner.startsWith("net/fabricmc/") || owner.startsWith("com/mojang/") || owner.startsWith("carpet/");
	}

	/** The mod's own methods a call can end in: the named one, or any version of it in a class below. */
	private Collection<String> targets(Call call) {
		if (!call.owner.startsWith(MOD)) return List.of();
		Set<String> found = new LinkedHashSet<>();
		for (String owner = call.owner; owner != null && classes.containsKey(owner);
				owner = classes.get(owner).superclass().map(parent -> parent.asInternalName()).orElse(null)) {
			String id = owner + '.' + call.name + call.type;
			if (!bodies.containsKey(id)) continue;
			found.add(id);
			break;
		}
		if (call.name.equals("<init>")) return found;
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

	private Set<String> next(String id) {
		return nextCalls.computeIfAbsent(id, ignored -> {
			Body body = bodies.get(id);
			if (body == null) return Set.of();
			Set<String> next = new LinkedHashSet<>();
			for (Call call : body.calls) next.addAll(targets(call));
			for (Handed handed : body.handed) {
				// A lambda of the mod's own shape is followed where it is called.
				if (handed.lambda == null || handed.lambda.shape.startsWith('L' + MOD) || leavesTheThread(handed)) continue;
				next.addAll(targets(handed.lambda.body));
			}
			return next;
		});
	}

	/** What a method calls itself, with references straight to somebody else's method that stay on this thread. */
	private List<Call> calls(Body body) {
		List<Call> calls = new ArrayList<>(body.calls);
		for (Handed handed : body.handed) {
			if (handed.lambda != null && !handed.lambda.body.owner.startsWith(MOD) && !leavesTheThread(handed)) calls.add(handed.lambda.body);
		}
		return calls;
	}

	/** Every method reached from {@code open}, with the one it was first reached from. */
	private Map<String, String> reached(Collection<String> open, Set<String> notFollowed) {
		Map<String, String> from = new LinkedHashMap<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		for (String id : open) if (from.putIfAbsent(id, "") == null) queue.add(id);
		while (!queue.isEmpty()) {
			String id = queue.poll();
			if (notFollowed.contains(place(parse(id)))) continue;
			for (String to : next(id)) if (from.putIfAbsent(to, id) == null) queue.add(to);
		}
		return from;
	}

	/** Locks that another thread holds while it waits: the lock, and where that thread waits with it. */
	private Map<String, String> slowLocks(Predicate<Call> waits) {
		List<String> elsewhere = new ArrayList<>();
		for (Body body : bodies.values()) {
			for (Handed handed : body.handed) if (handed.lambda != null && leavesTheThread(handed)) elsewhere.addAll(targets(handed.lambda.body));
			if (body.self.name.equals("run") && body.self.type.equals("()V")) elsewhere.add(body.self.id());
		}
		Map<String, String> found = new TreeMap<>();
		for (String id : reached(elsewhere, Set.of()).keySet()) {
			Body body = bodies.get(id);
			if (body == null) continue;
			for (Held held : body.held) {
				if (found.containsKey(held.lock)) continue;
				Set<String> inside = new LinkedHashSet<>();
				for (Call call : held.calls) {
					if (waits.test(call)) found.putIfAbsent(held.lock, place(body.self) + " > " + call.shown());
					inside.addAll(targets(call));
				}
				for (String under : reached(inside, Set.of()).keySet()) {
					if (!bodies.containsKey(under)) continue;
					for (Call call : calls(bodies.get(under))) if (waits.test(call)) found.putIfAbsent(held.lock, place(body.self) + " > " + place(parse(under)) + " > " + call.shown());
				}
			}
		}
		return found;
	}

	/** Whether anything at or below this place can wait, so that naming it as allowed still means something. */
	boolean waitsBelow(String place, Predicate<Call> waits) {
		List<String> here = bodies.values().stream().filter(body -> place(body.self).equals(place)).map(body -> body.self.id()).toList();
		return reached(here, Set.of()).keySet().stream().anyMatch(id -> bodies.containsKey(id) && calls(bodies.get(id)).stream().anyMatch(waits));
	}

	/** Every call on the game's thread that {@code waits} names, once a place, by the shortest way there. */
	List<Find> find(Predicate<Call> waits, Predicate<Call> longWaits, Set<String> allowed) {
		Map<String, String> entries = entries();
		Map<String, String> slowLocks = slowLocks(longWaits);
		Map<String, String> from = reached(entries.keySet().stream().sorted().toList(), allowed);
		Map<String, Find> finds = new TreeMap<>();
		Set<String> locks = new HashSet<>();
		for (String id : from.keySet()) {
			Body body = bodies.get(id);
			if (body == null || allowed.contains(place(body.self))) continue;
			for (Call call : calls(body)) if (waits.test(call)) report(finds, id, call.shown(), from, entries);
			for (Held held : body.held) {
				String lock = "lock " + held.lock.substring(held.lock.lastIndexOf('/') + 1).replace('$', '.');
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
