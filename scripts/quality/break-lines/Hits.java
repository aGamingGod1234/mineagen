/** Lines seen by the suite that is playing. */
public final class Hits {
	public static boolean[] seen;
	private Hits() { }
	public static void hit(int line) { seen[line] = true; }
}
