package dev.agaminggod.mineagen.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows a path one name at a time to the real file behind it. The file counts only if it, every folder above it and
 * every folder a link on the way lies in belong to the system and nobody else can write there.
 */
final class SystemOwnedFile {
	private static final int MAX_STEPS = 128;

	private SystemOwnedFile() {
	}

	static Path resolve(Path place) throws Refused {
		return resolve(place, isWindows() ? new WindowsReader() : SystemOwnedFile::readPosix);
	}

	/** What {@link #resolve(Path)} says right now, for a watch that has to notice when it says something else. */
	static String standing(Path place) {
		return standing(place, isWindows() ? new WindowsReader() : SystemOwnedFile::readPosix);
	}

	static String standing(Path place, Reader reader) {
		try {
			return " leads to " + resolve(place, reader);
		} catch (Refused refused) {
			return " refused: " + refused.getMessage();
		}
	}

	static Path resolve(Path place, Reader reader) throws Refused {
		if (!place.isAbsolute()) throw new Refused(Reason.NOT_A_FILE, place);
		Path root = place.getRoot();
		Path at = root;
		Entry entry = check(root, reader);
		ArrayDeque<Path> ahead = new ArrayDeque<>();
		place.forEach(ahead::addLast);
		for (int step = 0; !ahead.isEmpty(); step++) {
			if (step >= MAX_STEPS) throw new Refused(Reason.TOO_MANY_LINKS, place);
			String name = ahead.removeFirst().toString();
			if (name.isEmpty() || name.equals(".")) continue;
			if (entry.kind() != Kind.FOLDER) throw new Refused(Reason.NOT_A_FILE, at);
			if (name.equals("..")) {
				// Every folder above was checked on the way down.
				at = at.getParent() == null ? at : at.getParent();
				continue;
			}
			Path next = at.resolve(name);
			Entry found = check(next, reader);
			if (found.kind() != Kind.LINK) {
				at = next;
				entry = found;
				continue;
			}
			Path target = found.target();
			if (target.getRoot() != null) {
				Path full = at.resolve(target);
				if (!root.equals(full.getRoot())) throw new Refused(Reason.NOT_THE_SYSTEMS, full);
				at = root;
				target = full;
			}
			for (int index = target.getNameCount() - 1; index >= 0; index--) ahead.addFirst(target.getName(index));
		}
		if (entry.kind() != Kind.FILE) throw new Refused(Reason.NOT_A_FILE, at);
		return at;
	}

	private static Entry check(Path path, Reader reader) throws Refused {
		Entry entry;
		try {
			entry = reader.read(path);
		} catch (NoSuchFileException missing) {
			throw new Refused(Reason.MISSING, path);
		} catch (IOException | RuntimeException unreadable) {
			throw new Refused(Reason.UNREADABLE, path);
		}
		if (entry.kind() == Kind.OTHER) throw new Refused(Reason.NOT_A_FILE, path);
		if (!entry.systemOwns()) throw new Refused(Reason.NOT_THE_SYSTEMS, path);
		if (entry.othersCanWrite()) throw new Refused(Reason.OTHERS_CAN_WRITE, path);
		return entry;
	}

	private static Entry readPosix(Path path) throws IOException {
		Map<String, Object> facts = Files.readAttributes(path, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
		int mode = (Integer) facts.get("mode");
		Kind kind = switch (mode & 0170000) {
			case 0040000 -> Kind.FOLDER;
			case 0100000 -> Kind.FILE;
			case 0120000 -> Kind.LINK;
			default -> Kind.OTHER;
		};
		// A link has no rights of its own: who may change it is decided by its folder. An access list that lets
		// somebody else write shows up in the group bits on Linux.
		return new Entry(kind, kind == Kind.LINK ? Files.readSymbolicLink(path) : null,
				((Integer) facts.get("uid")) == 0, kind != Kind.LINK && (mode & 0022) != 0);
	}

	static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
	}

	/**
	 * Windows gives account names in its own language, so "Administrators" can't be asked for by name. The accounts that own
	 * or may change the Windows folder itself are the system: TrustedInstaller, SYSTEM and the administrators.
	 */
	private static final class WindowsReader implements Reader {
		private static final Path WINDOWS = Path.of("C:\\Windows");
		private static final Set<AclEntryPermission> CHANGES = EnumSet.of(
				AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA, AclEntryPermission.WRITE_NAMED_ATTRS,
				AclEntryPermission.WRITE_ATTRIBUTES, AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD,
				AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER);
		private Set<UserPrincipal> system;

		@Override
		public Entry read(Path path) throws IOException {
			BasicFileAttributes facts = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			// A junction is neither a folder nor a link here, and is refused.
			Kind kind = facts.isSymbolicLink() ? Kind.LINK : facts.isOther() ? Kind.OTHER
					: facts.isDirectory() ? Kind.FOLDER : facts.isRegularFile() ? Kind.FILE : Kind.OTHER;
			if (system == null) {
				AclFileAttributeView windows = view(WINDOWS);
				Set<UserPrincipal> accounts = new HashSet<>(changers(windows.getAcl(), CHANGES));
				accounts.add(windows.getOwner());
				system = accounts;
			}
			AclFileAttributeView view = view(path);
			List<AclEntry> rights = view.getAcl();
			Set<AclEntryPermission> changes = EnumSet.copyOf(CHANGES);
			// Windows lets every account make new folders beside C:\Program Files. That changes nothing that is already there.
			if (path.getParent() == null) changes.remove(AclEntryPermission.APPEND_DATA);
			// No list at all means that everybody may do everything.
			boolean othersCanWrite = rights.isEmpty() || !system.containsAll(changers(rights, changes));
			return new Entry(kind, kind == Kind.LINK ? Files.readSymbolicLink(path) : null,
					system.contains(view.getOwner()), othersCanWrite);
		}

		private static AclFileAttributeView view(Path path) throws IOException {
			AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
			if (view == null) throw new IOException("No access list for " + path);
			return view;
		}

		private static Set<UserPrincipal> changers(List<AclEntry> rights, Set<AclEntryPermission> changes) {
			Set<UserPrincipal> accounts = new HashSet<>();
			for (AclEntry right : rights) {
				if (right.type() != AclEntryType.ALLOW || right.flags().contains(AclEntryFlag.INHERIT_ONLY)) continue;
				if (right.permissions().stream().anyMatch(changes::contains)) accounts.add(right.principal());
			}
			return accounts;
		}
	}

	enum Kind { FOLDER, FILE, LINK, OTHER }

	record Entry(Kind kind, Path target, boolean systemOwns, boolean othersCanWrite) {
	}

	@FunctionalInterface
	interface Reader {
		/** What lies at this path itself, without following a link. */
		Entry read(Path path) throws IOException;
	}

	enum Reason {
		MISSING("is not there"),
		NOT_A_FILE("is not a plain file or folder"),
		NOT_THE_SYSTEMS("does not belong to the system"),
		OTHERS_CAN_WRITE("can be changed by other accounts"),
		TOO_MANY_LINKS("leads through too many links"),
		UNREADABLE("could not be checked");

		private final String words;

		Reason(String words) {
			this.words = words;
		}
	}

	static final class Refused extends Exception {
		private final Reason reason;

		Refused(Reason reason, Path path) {
			super(path + " " + reason.words);
			this.reason = reason;
		}

		Reason reason() {
			return reason;
		}
	}
}
