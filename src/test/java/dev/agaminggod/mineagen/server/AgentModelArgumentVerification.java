package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.StringReader;

public final class AgentModelArgumentVerification {
	private AgentModelArgumentVerification() {
	}

	public static int verify() throws Exception {
		StringReader reader = new StringReader("example-org/model-1 high");
		String model = AgentModelArgumentType.model().parse(reader);
		if (!"example-org/model-1".equals(model)) throw new AssertionError("slash model token was not preserved: " + model);
		if (reader.getCursor() != "example-org/model-1".length()) throw new AssertionError("model parser consumed the reasoning token");
		StringReader quotedReader = new StringReader("\"example-org/model-1\" high");
		String quotedModel = AgentModelArgumentType.model().parse(quotedReader);
		if (!"example-org/model-1".equals(quotedModel)) throw new AssertionError("quoted model token was not unwrapped: " + quotedModel);
		if (quotedReader.getCursor() != "\"example-org/model-1\"".length()) throw new AssertionError("quoted model parser consumed the reasoning token");
		if (!dev.agaminggod.mineagen.compat.ModelArgument.travels()) {
			throw new AssertionError("model argument has no network form a client can read back");
		}
		return 5;
	}
}
