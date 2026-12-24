import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.objectweb.asm.*;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Breaks one spot of the compiled mod at a time and reports which Java suite notices.
 * main:  BreakLines plan OUT_DIR SEED PER_CLASS CLASS_REGEX      coverage of every suite, then the list of breaks
 *        BreakLines work OUT_DIR WORKER WORKERS DEADLINE_SECONDS  plays this worker's share, resumes where it stopped
 *        BreakLines blunt OUT_DIR WORKER WORKERS DEADLINE_SECONDS for each suite, breaks in lines it runs until it notices one
 */
public final class BreakLines {
	static final String MOD = "dev.agaminggod.mineagen.";
	static final Map<String, byte[]> CLASSES = new HashMap<>();
	static final Map<String, Boolean> PRODUCT = new HashMap<>();
	static List<Path> dirs = new ArrayList<>();
	static PrintStream out = System.out;

	record Break(int id, String cls, String method, String desc, int line, int insn, String op, String detail) {
		String row() { return String.join("\t", "" + id, cls, method, desc, "" + line, "" + insn, op, detail); }
		static Break of(String row) {
			String[] p = row.split("\t", -1);
			return new Break(Integer.parseInt(p[0]), p[1], p[2], p[3], Integer.parseInt(p[4]), Integer.parseInt(p[5]), p[6], p[7]);
		}
	}

	/** Loads the mod's and the tests' classes itself, everything else (Minecraft, libraries, Hits) from the parent. */
	static final class ModLoader extends URLClassLoader {
		final Map<String, byte[]> replaced;
		ModLoader(Map<String, byte[]> replaced) throws Exception {
			super(urls(), BreakLines.class.getClassLoader());
			this.replaced = replaced;
		}
		static URL[] urls() throws Exception {
			List<URL> urls = new ArrayList<>();
			for (Path dir : dirs) urls.add(dir.toUri().toURL());
			return urls.toArray(URL[]::new);
		}
		@Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (!CLASSES.containsKey(name)) return super.loadClass(name, resolve);
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded == null) {
					byte[] bytes = replaced.getOrDefault(name, CLASSES.get(name));
					try {
						loaded = defineClass(name, bytes, 0, bytes.length,
								new java.security.ProtectionDomain(new java.security.CodeSource(home(name).toUri().toURL(), (java.security.cert.Certificate[]) null), null));
					} catch (MalformedURLException impossible) {
						throw new ClassNotFoundException(name, impossible);
					}
				}
				return loaded;
			}
		}
	}

	static Path home(String name) {
		String file = name.replace('.', '/') + ".class";
		for (Path dir : dirs) if (Files.exists(dir.resolve(file))) return dir;
		throw new IllegalStateException(name);
	}

	static void readClasses() throws Exception {
		for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
			Path dir = Path.of(entry).toAbsolutePath();
			if (!Files.isDirectory(dir) || !dir.toString().contains("build")) continue;
			dirs.add(dir);
			if (!dir.toString().contains("classes")) continue;
			boolean product = !dir.toString().endsWith("test");
			try (var files = Files.walk(dir)) {
				for (Path file : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".class"))::iterator) {
					String name = dir.relativize(file).toString().replace(File.separatorChar, '.').replaceAll("\\.class$", "");
					if (!name.startsWith(MOD)) continue;
					CLASSES.put(name, Files.readAllBytes(file));
					PRODUCT.put(name, product);
				}
			}
		}
		out.println("read " + CLASSES.size() + " classes from " + dirs);
	}

	/** The suites in the order VerificationMain runs them: "Class#method". */
	static List<String> suites() throws Exception {
		String main = Files.readString(Path.of("src/test/java/dev/agaminggod/mineagen/verification/VerificationMain.java"));
		Map<String, String> imports = new HashMap<>();
		Matcher imported = Pattern.compile("import ([\\w.]+\\.(\\w+));").matcher(main);
		while (imported.find()) imports.put(imported.group(2), imported.group(1));
		LinkedHashSet<String> found = new LinkedHashSet<>();
		Matcher called = Pattern.compile("([\\w.]*Verification)(?:::|\\.)(verify|main)\\b").matcher(main);
		while (called.find()) {
			String name = called.group(1);
			if (!name.contains(".")) name = imports.getOrDefault(name, MOD + "verification." + name);
			if (CLASSES.containsKey(name)) found.add(name + "#" + called.group(2));
			else out.println("no class for suite " + name);
		}
		Matcher own = Pattern.compile("\\n\\tprivate static void (verify(?!All)\\w+)\\(\\)").matcher(main);
		while (own.find()) found.add(MOD + "verification.VerificationMain#" + own.group(1));
		return new ArrayList<>(found);
	}

	static void prepare(ClassLoader loader) throws Exception {
		call(loader, MOD + "verification.VerificationMain", "configureExplicitNodeForVerification");
		call(loader, MOD + "control.TestCatalog", "install");
	}

	static Object call(ClassLoader loader, String cls, String method) throws Exception {
		Class<?> type = Class.forName(cls, true, loader);
		for (Method m : type.getDeclaredMethods()) {
			if (!m.getName().equals(method) || !Modifier.isStatic(m.getModifiers())) continue;
			boolean args = method.equals("main") && m.getParameterCount() == 1;
			if (m.getParameterCount() != 0 && !args) continue;
			m.setAccessible(true);
			return args ? m.invoke(null, (Object) new String[0]) : m.invoke(null);
		}
		throw new NoSuchMethodException(cls + "#" + method);
	}

	/** Null when the suite passes, "TIMEOUT" when it never ends, else the first words of what it said. */
	static String play(ClassLoader loader, String suite, long limitMs) throws Exception {
		String[] parts = suite.split("#");
		String[] said = new String[1];
		Thread thread = new Thread(() -> {
			try {
				Thread.currentThread().setContextClassLoader(loader);
				Object count = call(loader, parts[0], parts[1]);
				if (count instanceof Integer number && number <= 0) said[0] = "returned " + number;
			} catch (InvocationTargetException wrapped) {
				said[0] = words(wrapped.getCause());
			} catch (Throwable other) {
				said[0] = words(other);
			}
		}, "suite");
		thread.setDaemon(true);
		thread.start();
		thread.join(limitMs);
		if (thread.isAlive()) return "TIMEOUT";
		return said[0];
	}

	static String words(Throwable failure) {
		String text = failure.getClass().getSimpleName() + ": " + failure.getMessage();
		text = text.replaceAll("[\\t\\r\\n]+", " ");
		return text.length() > 6000 ? text.substring(0, 6000) : text;
	}

	// ---- breaks ----------------------------------------------------------------------------------------------------

	static boolean skipClass(ClassNode node) {
		return !PRODUCT.getOrDefault(node.name.replace('/', '.'), false) || (node.access & Opcodes.ACC_SYNTHETIC) != 0
				|| node.name.contains("/mixin/") || node.name.contains("/fixture/");
	}

	static boolean skipMethod(ClassNode node, MethodNode method) {
		if ((method.access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_ABSTRACT)) != 0) return true;
		if ((method.access & Opcodes.ACC_SYNTHETIC) != 0 && !method.name.startsWith("lambda$")) return true;
		if ((node.access & Opcodes.ACC_ENUM) != 0 && (method.name.equals("values") || method.name.equals("valueOf") || method.name.equals("$values"))) return true;
		return method.name.equals("toString") || method.name.equals("hashCode") || method.name.equals("<clinit>");
	}

	static int flip(int opcode) {
		return switch (opcode) {
			case Opcodes.IFEQ -> Opcodes.IFNE; case Opcodes.IFNE -> Opcodes.IFEQ;
			case Opcodes.IFLT -> Opcodes.IFGE; case Opcodes.IFGE -> Opcodes.IFLT;
			case Opcodes.IFGT -> Opcodes.IFLE; case Opcodes.IFLE -> Opcodes.IFGT;
			case Opcodes.IF_ICMPEQ -> Opcodes.IF_ICMPNE; case Opcodes.IF_ICMPNE -> Opcodes.IF_ICMPEQ;
			case Opcodes.IF_ICMPLT -> Opcodes.IF_ICMPGE; case Opcodes.IF_ICMPGE -> Opcodes.IF_ICMPLT;
			case Opcodes.IF_ICMPGT -> Opcodes.IF_ICMPLE; case Opcodes.IF_ICMPLE -> Opcodes.IF_ICMPGT;
			case Opcodes.IF_ACMPEQ -> Opcodes.IF_ACMPNE; case Opcodes.IF_ACMPNE -> Opcodes.IF_ACMPEQ;
			case Opcodes.IFNULL -> Opcodes.IFNONNULL; case Opcodes.IFNONNULL -> Opcodes.IFNULL;
			default -> -1;
		};
	}

	static int math(int opcode) {
		return switch (opcode) {
			case Opcodes.IADD -> Opcodes.ISUB; case Opcodes.ISUB -> Opcodes.IADD;
			case Opcodes.LADD -> Opcodes.LSUB; case Opcodes.LSUB -> Opcodes.LADD;
			case Opcodes.FADD -> Opcodes.FSUB; case Opcodes.FSUB -> Opcodes.FADD;
			case Opcodes.DADD -> Opcodes.DSUB; case Opcodes.DSUB -> Opcodes.DADD;
			case Opcodes.IMUL -> Opcodes.IDIV; case Opcodes.DMUL -> Opcodes.DDIV; case Opcodes.DDIV -> Opcodes.DMUL;
			case Opcodes.FMUL -> Opcodes.FDIV; case Opcodes.FDIV -> Opcodes.FMUL;
			default -> -1;
		};
	}

	static Object bigger(Object constant) {
		if (constant instanceof Double d && d != 0 && Double.isFinite(d)) return d * 2;
		if (constant instanceof Float f && f != 0 && Float.isFinite(f)) return f * 2;
		if (constant instanceof Integer i && i > 2) return i * 2;
		if (constant instanceof Long l && l > 2) return l * 2;
		return null;
	}

	static Integer pushed(AbstractInsnNode insn) {
		return insn instanceof IntInsnNode push && push.getOpcode() != Opcodes.NEWARRAY && push.operand > 2 ? push.operand : null;
	}

	static List<Break> breaksOf(ClassNode node) {
		List<Break> found = new ArrayList<>();
		if (skipClass(node)) return found;
		String cls = node.name.replace('/', '.');
		for (MethodNode method : node.methods) {
			if (skipMethod(node, method)) continue;
			int line = -1, at = -1;
			Type returns = Type.getReturnType(method.desc);
			for (AbstractInsnNode insn : method.instructions) {
				at++;
				if (insn instanceof LineNumberNode number) { line = number.line; continue; }
				if (line < 0) continue;
				int op = insn.getOpcode();
				if (insn instanceof JumpInsnNode && flip(op) >= 0) found.add(new Break(0, cls, method.name, method.desc, line, at, "opposite", "condition turned round"));
				else if (math(op) >= 0) found.add(new Break(0, cls, method.name, method.desc, line, at, "math", "+ for -, * for / or the reverse"));
				else if (insn instanceof LdcInsnNode ldc && bigger(ldc.cst) != null) found.add(new Break(0, cls, method.name, method.desc, line, at, "number", ldc.cst + " doubled"));
				else if (pushed(insn) != null) found.add(new Break(0, cls, method.name, method.desc, line, at, "number", pushed(insn) + " doubled"));
				else if (op == Opcodes.IRETURN && returns.getSort() == Type.BOOLEAN) {
					// "return true" turned into yes is no break. A joined answer (a && b) has a label before the return.
					int before = insn.getPrevious() == null ? -1 : insn.getPrevious().getOpcode();
					if (before != Opcodes.ICONST_1) found.add(new Break(0, cls, method.name, method.desc, line, at, "yes", "always answers yes"));
					if (before != Opcodes.ICONST_0) found.add(new Break(0, cls, method.name, method.desc, line, at, "no", "always answers no"));
				} else if (insn instanceof MethodInsnNode call && call.desc.endsWith(")V") && !call.name.equals("<init>")
						&& !call.name.equals("close") && !call.name.equals("addSuppressed") && !call.owner.contains("/slf4j/"))
					found.add(new Break(0, cls, method.name, method.desc, line, at, "skip", "call to " + call.name + " left out"));
			}
		}
		return found;
	}

	static byte[] broken(Break b) {
		if (b.op.equals("control")) return CLASSES.get(b.cls);
		ClassNode node = new ClassNode();
		new ClassReader(CLASSES.get(b.cls)).accept(node, 0);
		for (MethodNode method : node.methods) {
			if (!method.name.equals(b.method) || !method.desc.equals(b.desc)) continue;
			AbstractInsnNode insn = method.instructions.get(b.insn);
			InsnList extra = new InsnList();
			switch (b.op) {
				case "opposite" -> ((JumpInsnNode) insn).setOpcode(flip(insn.getOpcode()));
				case "math" -> method.instructions.set(insn, new InsnNode(math(insn.getOpcode())));
				case "number" -> {
					Object old = insn instanceof LdcInsnNode ldc ? ldc.cst : pushed(insn);
					method.instructions.set(insn, new LdcInsnNode(bigger(old)));
				}
				case "yes", "no" -> {
					extra.add(new InsnNode(Opcodes.POP));
					extra.add(new InsnNode(b.op.equals("yes") ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
					method.instructions.insertBefore(insn, extra);
				}
				case "skip" -> {
					MethodInsnNode call = (MethodInsnNode) insn;
					Type[] args = Type.getArgumentTypes(call.desc);
					for (int i = args.length - 1; i >= 0; i--) extra.add(new InsnNode(args[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
					if (call.getOpcode() != Opcodes.INVOKESTATIC) extra.add(new InsnNode(Opcodes.POP));
					if (extra.size() == 0) extra.add(new InsnNode(Opcodes.NOP));
					method.instructions.insertBefore(insn, extra);
					method.instructions.remove(insn);
				}
				default -> throw new IllegalStateException(b.op);
			}
		}
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		node.accept(writer);
		return writer.toByteArray();
	}

	// ---- plan ------------------------------------------------------------------------------------------------------

	static void plan(Path dir, long seed, int perClass, Pattern wanted) throws Exception {
		List<String> lines = new ArrayList<>();
		Map<String, byte[]> probed = new HashMap<>();
		for (String name : new TreeSet<>(CLASSES.keySet())) {
			if (!PRODUCT.get(name)) continue;
			ClassNode node = new ClassNode();
			new ClassReader(CLASSES.get(name)).accept(node, 0);
			for (MethodNode method : node.methods) {
				for (AbstractInsnNode insn : method.instructions.toArray()) {
					if (!(insn instanceof LineNumberNode number)) continue;
					InsnList hit = new InsnList();
					hit.add(new LdcInsnNode(lines.size()));
					hit.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "Hits", "hit", "(I)V", false));
					AbstractInsnNode after = insn;
					while (after.getNext() instanceof FrameNode || after.getNext() instanceof LabelNode) after = after.getNext();
					// A frame names an unfinished object by the label on its NEW, so nothing may slip in between the two.
					if (after.getNext() != null && after.getNext().getOpcode() == Opcodes.NEW) after = after.getNext();
					// A line that starts inside "new X" before its constructor call is still legal here: only an int goes on the stack.
					method.instructions.insert(after, hit);
					lines.add(name + "\t" + method.name + method.desc + "\t" + number.line);
				}
			}
			ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
			node.accept(writer);
			probed.put(name, writer.toByteArray());
		}
		Hits.seen = new boolean[lines.size()];
		List<String> suites = suites();
		out.println(suites.size() + " suites, " + lines.size() + " line starts");
		ModLoader plain = new ModLoader(Map.of());
		prepare(plain);
		ModLoader loader = new ModLoader(probed);
		prepare(loader);
		Map<String, List<Integer>> coveredBy = new HashMap<>();
		try (PrintWriter suiteFile = new PrintWriter(dir.resolve("suites.tsv").toFile(), "UTF-8")) {
			for (int s = 0; s < suites.size(); s++) {
				String suite = suites.get(s);
				Arrays.fill(Hits.seen, false);
				String first = play(loader, suite, 120_000);
				int hits = 0;
				for (int i = 0; i < lines.size(); i++) if (Hits.seen[i]) {
					hits++;
					coveredBy.computeIfAbsent(lines.get(i), k -> new ArrayList<>()).add(s);
				}
				// Second play on the unchanged classes: is it repeatable in this process, and how long does it take?
				long start = System.nanoTime();
				ModLoader fresh = new ModLoader(Map.of());
				prepare(fresh);
				String second = play(fresh, suite, 120_000);
				long ms = (System.nanoTime() - start) / 1_000_000;
				String state = first == null && second == null ? (ms > 15_000 ? "SLOW" : "OK") : "UNUSABLE";
				suiteFile.println(String.join("\t", "" + s, suite, state, "" + ms, "" + hits, "" + first, "" + second));
				suiteFile.flush();
				if (!state.equals("OK")) out.println(state + " " + suite + " " + ms + " ms: " + first + " / " + second);
			}
		}
		try (PrintWriter coverage = new PrintWriter(dir.resolve("coverage.tsv").toFile(), "UTF-8")) {
			for (String line : new LinkedHashSet<>(lines)) {
				List<Integer> by = coveredBy.getOrDefault(line, List.of());
				coverage.println(line + "\t" + String.join(",", by.stream().distinct().map(String::valueOf).toList()));
			}
		}
		Random random = new Random(seed);
		int id = 0, all = 0, untouched = 0;
		try (PrintWriter breaks = new PrintWriter(dir.resolve("breaks.tsv").toFile(), "UTF-8")) {
			List<Break> chosen = new ArrayList<>();
			for (String name : new TreeSet<>(CLASSES.keySet())) {
				if (!wanted.matcher(name).find()) continue;
				ClassNode node = new ClassNode();
				new ClassReader(CLASSES.get(name)).accept(node, 0);
				List<Break> touched = new ArrayList<>();
				for (Break b : breaksOf(node)) {
					all++;
					if (coveredBy.containsKey(b.cls + "\t" + b.method + b.desc + "\t" + b.line)) touched.add(b);
					else untouched++;
				}
				Collections.shuffle(touched, random);
				chosen.addAll(touched.subList(0, Math.min(perClass, touched.size())));
			}
			Collections.shuffle(chosen, random);
			// Controls change nothing: any of them "noticed" is a suite that fails by itself.
			for (int i = 0, controls = Math.min(150, chosen.size() / 10); i < controls; i++) {
				Break b = chosen.get(i);
				chosen.add(new Break(0, b.cls, b.method, b.desc, b.line, b.insn, "control", "nothing changed"));
			}
			Collections.shuffle(chosen, random);
			for (Break b : chosen) breaks.println(new Break(id++, b.cls, b.method, b.desc, b.line, b.insn, b.op, b.detail).row());
		}
		out.println("possible breaks " + all + ", in lines no suite runs " + untouched + ", chosen " + id);
	}

	// ---- work ------------------------------------------------------------------------------------------------------

	record Suite(int id, String name, String state, long ms) { }

	static List<Suite> readSuites(Path dir) throws Exception {
		List<Suite> suites = new ArrayList<>();
		for (String row : Files.readAllLines(dir.resolve("suites.tsv"))) {
			String[] p = row.split("\t", -1);
			suites.add(new Suite(Integer.parseInt(p[0]), p[1], p[2], Long.parseLong(p[3])));
		}
		return suites;
	}

	static Map<String, int[]> readCoverage(Path dir) throws Exception {
		Map<String, int[]> coverage = new HashMap<>();
		for (String row : Files.readAllLines(dir.resolve("coverage.tsv"))) {
			String[] p = row.split("\t", -1);
			if (!p[3].isEmpty()) coverage.put(p[0] + "\t" + p[1] + "\t" + p[2], Arrays.stream(p[3].split(",")).mapToInt(Integer::parseInt).toArray());
		}
		return coverage;
	}

	static ModLoader loaderFor(Break b) throws Exception {
		ModLoader loader = new ModLoader(b == null ? Map.of() : Map.of(b.cls, broken(b)));
		return loader;
	}

	/** Plays the suites that run this line, quickest first, until one notices. */
	static String judge(Break b, List<Suite> suites, int[] by) throws Exception {
		List<Suite> usable = new ArrayList<>();
		boolean unsure = false;
		for (int s : by) {
			if (suites.get(s).state.equals("OK")) usable.add(suites.get(s));
			else unsure = true;
		}
		usable.sort(Comparator.comparingLong(Suite::ms));
		ModLoader loader = loaderFor(b);
		try {
			prepare(loader);
		} catch (Throwable broken) {
			return "NOTICED\tpreparation\t" + words(broken instanceof InvocationTargetException t ? t.getCause() : broken);
		}
		List<String> before = new ArrayList<>();
		for (Suite suite : usable) {
			String said = play(loader, suite.name, suite.ms * 5 + 5_000);
			before.add(suite.name);
			if (said == null) continue;
			if (said.equals("TIMEOUT") || passesUnbroken(before, suite)) return "NOTICED\t" + suite.name + "\t" + said;
			unsure = true; // it fails in this company without any break: no evidence
		}
		return (unsure ? "UNSURE" : "SURVIVED") + "\t" + usable.size() + " suites passed\t";
	}

	static final Map<String, Boolean> UNBROKEN = new HashMap<>();

	/** Whether this suite passes on the unbroken code after the same suites before it. */
	static boolean passesUnbroken(List<String> names, Suite last) throws Exception {
		String key = String.join(",", names);
		Boolean known = UNBROKEN.get(key);
		if (known != null) return known;
		ModLoader loader = loaderFor(null);
		prepare(loader);
		String said = null;
		for (String name : names) said = play(loader, name, 60_000);
		UNBROKEN.put(key, said == null);
		return said == null;
	}

	static void work(Path dir, int worker, int workers, long deadline, boolean blunt) throws Exception {
		List<Suite> suites = readSuites(dir);
		Map<String, int[]> coverage = readCoverage(dir);
		Path results = dir.resolve((blunt ? "blunt-" : "results-") + worker + ".tsv");
		Set<String> done = new HashSet<>();
		if (Files.exists(results)) for (String row : Files.readAllLines(results)) done.add(row.split("\t", 2)[0]);
		int played = 0;
		try (PrintWriter file = new PrintWriter(new FileWriter(results.toFile(), true), true)) {
			if (blunt) {
				Map<Integer, List<Break>> perSuite = new HashMap<>();
				for (String name : new TreeSet<>(CLASSES.keySet())) {
					ClassNode node = new ClassNode();
					new ClassReader(CLASSES.get(name)).accept(node, 0);
					for (Break b : breaksOf(node)) for (int s : coverage.getOrDefault(b.cls + "\t" + b.method + b.desc + "\t" + b.line, new int[0]))
						perSuite.computeIfAbsent(s, k -> new ArrayList<>()).add(b);
				}
				for (Suite suite : suites) {
					if (suite.id % workers != worker || done.contains("" + suite.id) || !suite.state.equals("OK")) continue;
					if (System.currentTimeMillis() > deadline) return;
					List<Break> breaks = perSuite.getOrDefault(suite.id, new ArrayList<>());
					Collections.shuffle(breaks, new Random(suite.id));
					int tried = 0, noticed = 0;
					String example = "";
					long until = System.currentTimeMillis() + 60_000;
					for (Break b : breaks) {
						if (tried >= 60 || System.currentTimeMillis() > until || noticed >= 3) break;
						tried++;
						String said;
						try {
							ModLoader loader = loaderFor(b);
							prepare(loader);
							said = play(loader, suite.name, suite.ms * 5 + 5_000);
						} catch (Throwable other) {
							continue;
						}
						if ("TIMEOUT".equals(said)) { noticed++; break; }
						if (said != null) { noticed++; example = b.row().replace('\t', ' ') + " -> " + said; }
					}
					file.println(suite.id + "\t" + suite.name + "\t" + breaks.size() + "\t" + tried + "\t" + noticed + "\t" + example);
				}
				return;
			}
			for (String row : Files.readAllLines(dir.resolve("breaks.tsv"))) {
				Break b = Break.of(row);
				if (b.id % workers != worker || done.contains("" + b.id)) continue;
				if (System.currentTimeMillis() > deadline) return;
				if (played > 0 && played % 150 == 0) Runtime.getRuntime().halt(75); // a fresh process: old loaders pile up
				String verdict;
				try {
					verdict = judge(b, suites, coverage.get(b.cls + "\t" + b.method + b.desc + "\t" + b.line));
				} catch (Throwable other) {
					verdict = "INVALID\t\t" + words(other);
				}
				file.println(row.replaceFirst("\t.*", "") + "\t" + verdict + "\t" + row);
				played++;
				if (verdict.contains("TIMEOUT")) Runtime.getRuntime().halt(75); // its thread still runs
			}
		}
	}

	public static void main(String[] args) throws Exception {
		System.setOut(new PrintStream(OutputStream.nullOutputStream()));
		if (!Boolean.getBoolean("break.err")) System.setErr(new PrintStream(OutputStream.nullOutputStream()));
		readClasses();
		Path dir = Path.of(args[1]);
		Files.createDirectories(dir);
		try {
			net.minecraft.SharedConstants.tryDetectVersion();
			net.minecraft.server.Bootstrap.bootStrap();
			if (args[0].equals("plan")) plan(dir, Long.parseLong(args[2]), Integer.parseInt(args[3]), Pattern.compile(args[4]));
			else work(dir, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Long.parseLong(args[4]) * 1000, args[0].equals("blunt"));
		} catch (Throwable failure) {
			failure.printStackTrace(out);
			out.flush();
			Runtime.getRuntime().halt(1);
		}
		out.flush();
		Runtime.getRuntime().halt(0);
	}
}
