import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import javax.tools.*;

/**
 * Parse source with the shipping JDK, without resolving game dependencies or running processors.
 * Output is tab-separated (kind, file, method, name). Names in the index are identifiers or protocol types.
 */
public final class ArchitectureIndex extends TreeScanner<Void, Void> {
	private final String file;
	private String method = "";

	private ArchitectureIndex(String file) {
		this.file = file;
	}

	public static void main(String[] args) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		var diagnostics = new DiagnosticCollector<JavaFileObject>();
		try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
			var task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"), null,
					manager.getJavaFileObjectsFromStrings(List.of(args)));
			for (var unit : task.parse()) {
				var file = unit.getSourceFile().getName().replace('\\', '/');
				new ArchitectureIndex(file).scan(unit, null);
			}
		}
		for (var diagnostic : diagnostics.getDiagnostics()) {
			if (diagnostic.getKind() == Diagnostic.Kind.ERROR) throw new IllegalArgumentException(diagnostic.toString());
		}
	}

	private void emit(String kind, String name) {
		System.out.println(String.join("\t", kind, file, method, name));
	}

	private void literal(String kind, Tree node) {
		if (node instanceof LiteralTree text && text.getValue() instanceof String s && s.matches("[a-z_]+")) emit(kind, s);
	}

	@Override public Void visitMethod(MethodTree node, Void unused) {
		String prior = method;
		method = node.getName().toString();
		emit("declared", method);
		super.visitMethod(node, unused);
		method = prior;
		return null;
	}

	@Override public Void visitVariable(VariableTree node, Void unused) {
		if (node.getName().contentEquals("INBOUND_TYPES") && node.getInitializer() instanceof MethodInvocationTree set)
			for (var argument : set.getArguments()) literal("allowed", argument);
		return super.visitVariable(node, unused);
	}

	@Override public Void visitSwitch(SwitchTree node, Void unused) {
		// A case label alone still exists if a route starts calling the wrong handler.
		if (method.equals("routeAuthenticated") && node.getExpression().toString().equals("(envelope.type())")) {
			for (var route : node.getCases()) {
				if (!(route.getBody() instanceof ExpressionStatementTree statement)
						|| !(statement.getExpression() instanceof MethodInvocationTree call)) continue;
				String handler = call.getMethodSelect().toString();
				if (handler.contains(".")) handler = handler.substring(handler.lastIndexOf('.', handler.lastIndexOf('.') - 1) + 1);
				for (var key : route.getExpressions()) {
					if (key instanceof LiteralTree text && text.getValue() instanceof String type)
						emit("receive", handler + ":" + type);
				}
			}
		}
		return super.visitSwitch(node, unused);
	}

	@Override public Void visitNewClass(NewClassTree node, Void unused) {
		if (node.getIdentifier().toString().equals("BridgeEnvelope") && node.getArguments().size() > 3)
			literal("send", node.getArguments().get(3));
		return super.visitNewClass(node, unused);
	}

	private void verification(MethodInvocationTree node) {
		// A reference can name an unrelated suite. Require the method actually
		// passed to runSuite to belong to the class named in its result.
		var args = node.getArguments();
		if (args.size() != 2 || !(args.get(0) instanceof MemberSelectTree owner)
				|| !owner.getIdentifier().contentEquals("class")
				|| !(args.get(1) instanceof MemberReferenceTree callback)
				|| !callback.getName().contentEquals("verify")
				|| !owner.getExpression().toString().equals(callback.getQualifierExpression().toString()))
			throw new IllegalArgumentException("Invalid Java suite registration " + node);
		String name = owner.getExpression().toString();
		emit("verification", name.substring(name.lastIndexOf('.') + 1));
	}

	@Override public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
		var select = node.getMethodSelect();
		String call = select.toString();
		if (method.equals("main") && call.equals("verifyAll")) emit("entry", call);
		if (method.equals("verifyAll") && call.equals("runSuite")) verification(node);
		if (select instanceof MemberSelectTree member) {
			call = member.getIdentifier().toString();
			if (call.equals("equals") && node.getArguments().size() == 1 && node.getArguments().getFirst().toString().equals("envelope.type()"))
				literal("receive", member.getExpression());
		}
		int index = switch (call) {
			case "send" -> 0;
			case "publishPlanFacts", "publishProgressReceipt", "publishReceipt" -> 1;
			case "fromDecoded" -> 3;
			default -> -1;
		};
		if (index >= 0 && index < node.getArguments().size()) literal("send", node.getArguments().get(index));
		return super.visitMethodInvocation(node, unused);
	}
}
