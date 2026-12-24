package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import static dev.agaminggod.mineagen.verification.Verify.deleteTree;

import dev.agaminggod.mineagen.server.NodeRuntimeLocator.LocatedNode;
import dev.agaminggod.mineagen.server.NodeRuntimeLocator.NodeRuntimeFailure;
import dev.agaminggod.mineagen.server.NodeRuntimeLocator.Probe;
import dev.agaminggod.mineagen.server.NodeRuntimeLocator.Source;
import dev.agaminggod.mineagen.server.SystemOwnedFile.Entry;
import dev.agaminggod.mineagen.server.SystemOwnedFile.Kind;
import dev.agaminggod.mineagen.server.SystemOwnedFile.Reason;
import dev.agaminggod.mineagen.server.SystemOwnedFile.Refused;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Which Node.js counts as the system's own, one check for each reason to pass one over. */
public final class SystemOwnedFileVerification {
	private static final Path ROOT = Path.of("").toAbsolutePath().getRoot();
	private static final Path PLACE = at("usr/local/bin/node");

	private final Map<Path, Entry> disk = new HashMap<>();
	private int checks;

	private SystemOwnedFileVerification() {
		folder("");
		folder("usr");
		folder("usr/local");
		folder("usr/local/bin");
		file("usr/local/bin/node");
	}

	public static int verify() throws Exception {
		return new SystemOwnedFileVerification().rules()
				+ new SystemOwnedFileVerification().links()
				+ new SystemOwnedFileVerification().thisComputer()
				+ new SystemOwnedFileVerification().choice();
	}

	private int rules() throws Exception {
		finds(PLACE, "a file that only the system can change");
		for (String above : List.of("", "usr", "usr/local", "usr/local/bin", "usr/local/bin/node")) {
			Entry good = disk.get(at(above));
			disk.put(at(above), new Entry(good.kind(), null, false, false));
			refuses(Reason.NOT_THE_SYSTEMS, "/" + above + " belongs to somebody else");
			disk.put(at(above), new Entry(good.kind(), null, true, true));
			refuses(Reason.OTHERS_CAN_WRITE, "/" + above + " can be changed by others");
			disk.put(at(above), good);
		}
		String trusted = SystemOwnedFile.standing(PLACE, this::read);
		disk.put(at("usr/local"), new Entry(Kind.FOLDER, null, true, true));
		assertTrue(!trusted.equals(SystemOwnedFile.standing(PLACE, this::read)), "new rights on a folder above change what the watch sees");
		folder("usr/local");
		assertEquals(trusted, SystemOwnedFile.standing(PLACE, this::read), "and taking them back is noticed too");
		folder("usr/local/bin/node");
		refuses(Reason.NOT_A_FILE, "a folder named node");
		put("usr/local/bin/node", Kind.OTHER, null);
		refuses(Reason.NOT_A_FILE, "neither a file nor a folder");
		disk.remove(PLACE);
		refuses(Reason.MISSING, "nothing there");
		file("usr/local/bin");
		refuses(Reason.NOT_A_FILE, "a file where a folder should be");
		disk.put(PLACE, null);
		folder("usr/local/bin");
		refuses(Reason.UNREADABLE, "rights that can't be read");
		try {
			SystemOwnedFile.resolve(Path.of("bin/node"), this::read);
			throw new AssertionError("a relative place must be refused");
		} catch (Refused refused) {
			assertEquals(Reason.NOT_A_FILE, refused.reason(), "a relative place");
		}
		return checks + 3;
	}

	private int links() throws Exception {
		folder("opt");
		folder("opt/node");
		folder("opt/node/bin");
		file("opt/node/bin/node");
		link("usr/local/bin/node", at("opt/node/bin/node"));
		finds(at("opt/node/bin/node"), "the real file behind a full link");
		link("usr/local/bin/node", Path.of("../../../opt/./node/bin/node"));
		finds(at("opt/node/bin/node"), "the real file behind a relative link");
		link("opt/current", Path.of("node"));
		link("usr/local/bin/node", at("opt/current/bin/node"));
		finds(at("opt/node/bin/node"), "the real file behind a linked folder");

		folder("home");
		disk.put(at("home/player"), new Entry(Kind.FOLDER, null, false, false));
		file("home/player/node");
		link("usr/local/bin/node", at("home/player/node"));
		refuses(Reason.NOT_THE_SYSTEMS, "a link into somebody's own folder");
		// The file at the end is the system's, but somebody else decides where the middle link leads.
		link("home/player/node", at("opt/node/bin/node"));
		refuses(Reason.NOT_THE_SYSTEMS, "a link that passes through somebody's own folder");
		link("usr/local/bin/node", at("opt/node/bin/node"));
		disk.put(at("opt/node/bin/node"), new Entry(Kind.FILE, null, true, true));
		refuses(Reason.OTHERS_CAN_WRITE, "a link to a file others can change");
		file("opt/node/bin/node");
		disk.put(at("opt/node"), new Entry(Kind.FOLDER, null, true, true));
		refuses(Reason.OTHERS_CAN_WRITE, "a link into a folder others can change");
		folder("opt/node");
		disk.put(PLACE, new Entry(Kind.LINK, at("opt/node/bin/node"), false, false));
		refuses(Reason.NOT_THE_SYSTEMS, "a link that belongs to somebody else");
		link("usr/local/bin/node", at("opt/node/bin/gone"));
		refuses(Reason.MISSING, "a link to nothing");
		link("usr/local/bin/node", PLACE);
		refuses(Reason.TOO_MANY_LINKS, "a link to itself");
		return checks;
	}

	/** The same rules with the real rights of the computer the test runs on. */
	private int thisComputer() throws Exception {
		Path own = Files.createTempDirectory("arena-system-owned");
		try {
			Path file = Files.writeString(own.resolve("node"), "fixture").toRealPath();
			try {
				SystemOwnedFile.resolve(file);
				throw new AssertionError("a file in the temporary folder is not the system's: " + file);
			} catch (Refused refused) {
				assertTrue(refused.reason() == Reason.NOT_THE_SYSTEMS || refused.reason() == Reason.OTHERS_CAN_WRITE,
						"a file in the temporary folder is refused for its rights: " + refused.getMessage());
			}
			List<Path> before = NodeRuntimeLocator.systemPlaces;
			String explicit = System.clearProperty(NodeRuntimeLocator.PROPERTY);
			String packageRoot = System.setProperty("mineagen.packageRoot", own.toString());
			try {
				NodeRuntimeLocator.systemPlaces = List.of(file);
				var resolver = new CoordinatorProcessSupervisor.DefaultDependencyResolver(own.resolve("game"), Map.of());
				String refusal = SystemOwnedFile.standing(file);
				assertTrue(refusal.startsWith(" refused: "), "a file others can change is refused: " + refusal);
				assertTrue(resolver.fingerprint().contains(refusal) && resolver.monitorFingerprint().contains(refusal),
						"the watch that runs every second sees who may change Node.js");
			} finally {
				NodeRuntimeLocator.systemPlaces = before;
				if (explicit != null) System.setProperty(NodeRuntimeLocator.PROPERTY, explicit);
				if (packageRoot == null) System.clearProperty("mineagen.packageRoot");
				else System.setProperty("mineagen.packageRoot", packageRoot);
			}
		} finally {
			deleteTree(own);
		}
		Path systems = Path.of(SystemOwnedFile.isWindows() ? "C:\\Windows\\System32\\cmd.exe" : "/bin/sh");
		assertTrue(Files.isRegularFile(SystemOwnedFile.resolve(systems)), "the system's own command line passes");
		return 4;
	}

	private int choice() throws Exception {
		Path root = Files.createTempDirectory("arena-node-choice");
		try {
			Path first = executable(root.resolve("first"));
			Path second = executable(root.resolve("second"));
			List<Path> places = List.of(first, second);
			List<Path> asked = new ArrayList<>();
			Map<Path, String> versions = new HashMap<>(Map.of(first, "v24.1.0", second, "v22.14.0"));
			Probe probe = node -> {
				asked.add(node);
				if (versions.get(node) == null) throw new IOException("did not start");
				return versions.get(node);
			};
			LocatedNode found = NodeRuntimeLocator.locate(root, "", probe, places, place -> place);
			assertEquals(first, found.executable(), "the first place that fits is taken");
			assertEquals(Source.SYSTEM_PLACE, found.source(), "a system place is reported");

			asked.clear();
			NodeRuntimeLocator.Trust onlySecond = place -> {
				if (place.equals(first)) throw new Refused(Reason.OTHERS_CAN_WRITE, place);
				return place;
			};
			assertEquals(second, NodeRuntimeLocator.locate(root, "", probe, places, onlySecond).executable(),
					"a refused place is passed over");
			assertEquals(List.of(second), asked, "a refused file is never run, not even for its version");
			assertEquals(second, NodeRuntimeLocator.locate(root, "", probe, List.of(first), place -> second).executable(),
					"the real file behind the place is the one that runs");

			versions.put(first, "v20.11.1");
			assertEquals(second, NodeRuntimeLocator.locate(root, "", probe, places, place -> place).executable(),
					"an old version is passed over");
			versions.put(first, "hello");
			assertEquals(second, NodeRuntimeLocator.locate(root, "", probe, places, place -> place).executable(),
					"something that is not Node.js is passed over");
			versions.put(first, null);
			assertEquals(second, NodeRuntimeLocator.locate(root, "", probe, places, place -> place).executable(),
					"a file that does not run is passed over");

			versions.put(second, "v18.0.0");
			NodeRuntimeFailure old = fails(root, "", probe, places, place -> place);
			assertEquals("NODE_RUNTIME_VERSION_UNSUPPORTED", old.code(), "only an old version has its own code");
			NodeRuntimeFailure refused = fails(root, "", probe, places, place -> {
				throw new Refused(Reason.NOT_THE_SYSTEMS, place);
			});
			assertEquals("NODE_RUNTIME_NOT_FOUND", refused.code(), "a refused Node.js is not found");
			assertTrue(refused.getMessage().contains("runtime") && refused.getMessage().contains("-Dmineagen.nodePath")
					&& refused.getMessage().contains(first + " does not belong to the system"),
					"the log says where to put it and why the installed one is not used: " + refused.getMessage());
			assertEquals("NODE_RUNTIME_NOT_FOUND", fails(root, "", probe, List.of(), place -> place).code(), "no places at all");

			versions.put(second, "v22.14.0");
			assertEquals("NODE_RUNTIME_EXPLICIT_INVALID",
					fails(root, root.resolve("gone").toString(), probe, places, place -> place).code(),
					"a wrong configured path is not covered up by an installed Node.js");
			Path bundled = root.resolve(SystemOwnedFile.isWindows()
					? "runtime/toolchains/node/node.exe" : "runtime/toolchains/node/bin/node");
			Files.createDirectories(bundled.getParent());
			executable(bundled);
			assertEquals("NODE_RUNTIME_BUNDLED_INVALID", fails(root, "", probe, places, place -> place).code(),
					"a broken packaged Node.js is not covered up by an installed one");
			versions.put(bundled, "v22.14.0");
			assertEquals(bundled, NodeRuntimeLocator.locate(root, "", probe, places, place -> place).executable(),
					"the packaged Node.js comes before an installed one");
			return 15;
		} finally {
			deleteTree(root);
		}
	}

	private static NodeRuntimeFailure fails(Path root, String explicit, Probe probe, List<Path> places,
			NodeRuntimeLocator.Trust trust) {
		LocatedNode found;
		try {
			found = NodeRuntimeLocator.locate(root, explicit, probe, places, trust);
		} catch (NodeRuntimeFailure expected) {
			return expected;
		}
		throw new AssertionError("must not be used: " + found);
	}

	private static Path executable(Path path) throws IOException {
		Files.writeString(path, "fixture");
		path.toFile().setExecutable(true);
		return path.toAbsolutePath().normalize();
	}

	private void finds(Path expected, String label) throws Refused {
		assertEquals(expected, SystemOwnedFile.resolve(PLACE, this::read), label);
		checks++;
	}

	private void refuses(Reason reason, String label) {
		Path found;
		try {
			found = SystemOwnedFile.resolve(PLACE, this::read);
		} catch (Refused refused) {
			assertEquals(reason, refused.reason(), label);
			checks++;
			return;
		}
		throw new AssertionError(label + " must be refused, found " + found);
	}

	private Entry read(Path path) throws IOException {
		if (!disk.containsKey(path)) throw new NoSuchFileException(path.toString());
		if (disk.get(path) == null) throw new IOException("no answer");
		return disk.get(path);
	}

	private void folder(String path) { put(path, Kind.FOLDER, null); }

	private void file(String path) { put(path, Kind.FILE, null); }

	private void link(String path, Path target) { put(path, Kind.LINK, target); }

	private void put(String path, Kind kind, Path target) { disk.put(at(path), new Entry(kind, target, true, false)); }

	private static Path at(String path) { return path.isEmpty() ? ROOT : ROOT.resolve(path); }
}
