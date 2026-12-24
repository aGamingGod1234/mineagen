import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Plays the named suites alone, for a quick answer while they are being written. */
public final class TrySuites {
	public static void main(String[] args) throws Exception {
		List<String> lines = new ArrayList<>();
		for (int index = 1; index < args.length; index++) {
			long start = System.nanoTime();
			String result;
			try {
				Class<?> suite = Class.forName("dev.agaminggod.mineagen." + args[index]);
				result = "PASS " + suite.getMethod("verify").invoke(null);
			} catch (java.lang.reflect.InvocationTargetException failure) {
				Throwable cause = failure.getCause();
				StringBuilder text = new StringBuilder("FAIL " + cause);
				for (int depth = 0; depth < Math.min(12, cause.getStackTrace().length); depth++) text.append(" < ").append(cause.getStackTrace()[depth]);
				result = text.toString();
			}
			lines.add(args[index] + "\t" + (System.nanoTime() - start) / 1_000_000L + " ms\t" + result.replace('\n', ' '));
		}
		Files.write(Path.of(args[0], "try.txt"), lines);
		System.exit(0);
	}
}
