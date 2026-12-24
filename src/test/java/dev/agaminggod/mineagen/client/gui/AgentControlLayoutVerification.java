package dev.agaminggod.mineagen.client.gui;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import dev.agaminggod.mineagen.control.AgentControlCatalog;
import dev.agaminggod.mineagen.control.AgentControlModelOption;
import java.util.List;

public final class AgentControlLayoutVerification {
	private AgentControlLayoutVerification() {
	}

	public static int verify() {
		AgentControlLayout wide = AgentControlLayout.calculate(960, 540);
		assertTrue(wide.splitWorkspace(), "wide control center reserves a readable context rail");
		assertTrue(wide.canvasWidth() >= 420, "wide control center keeps a useful primary canvas");
		assertTrue(wide.contextWidth() >= 180, "wide control center context rail remains readable");
		assertTrue(wide.contentTop() - wide.panelTop() >= AgentControlLayout.HEADER_HEIGHT,
				"content starts below the header row");
		assertTrue(wide.contentBottom() < wide.footerY(), "wide content never collides with footer actions");
		assertTrue(wide.roomy(), "wide panels show page titles and field labels");
		assertTrue(wide.panelWidth() <= 760, "the panel stops growing so lines stay a readable length");

		AgentControlLayout compact = AgentControlLayout.calculate(320, 240);
		assertTrue(!compact.splitWorkspace(), "compact control center stacks context below the primary task");
		assertTrue(compact.canvasWidth() >= 276, "compact canvas stays wide enough for prompt and roster controls");
		assertTrue(compact.contentTop() > compact.headerBottom(), "compact content begins after the header");
		assertTrue(compact.footerY() + AgentControlLayout.CONTROL_HEIGHT <= compact.panelBottom(),
				"compact footer remains fully on screen");
		assertTrue(compact.minimumTargetHeight() >= 24, "custom controls meet the minimum target-height contract");
		assertTrue(!compact.roomy(), "short panels drop page titles to fit their controls");

		AgentControlLayout scaleThree = AgentControlLayout.calculate(640, 360);
		assertTrue(!scaleThree.splitWorkspace(), "a 1080p screen at GUI scale 3 avoids a cramped context rail");
		assertTrue(scaleThree.roomy(), "a 1080p screen at GUI scale 3 has room for page titles");
		assertTrue(scaleThree.formWidth() == scaleThree.contentWidth(), "narrow panels give forms the full width");

		// A 1280x720 window at scale 3 with Force Unicode Font becomes scale 4: 320x180. Smaller sizes must degrade, not crash.
		for (int[] size : new int[][] {{320, 180}, {319, 240}, {200, 150}, {1, 1}}) {
			AgentControlLayout tiny = AgentControlLayout.calculate(size[0], size[1]);
			assertTrue(tiny.panelRight() > tiny.panelLeft() && tiny.panelBottom() > tiny.panelTop(),
					"a " + size[0] + "x" + size[1] + " GUI still gets a panel");
			assertTrue(tiny.contentRight() > tiny.contentLeft() && tiny.contentBottom() >= tiny.contentTop()
					&& tiny.footerY() >= tiny.contentTop(), "a " + size[0] + "x" + size[1] + " GUI keeps its regions ordered");
			assertTrue(!tiny.roomy(), "a " + size[0] + "x" + size[1] + " GUI drops page titles");
		}
		AgentControlLayout unicode = AgentControlLayout.calculate(320, 180);
		assertTrue(unicode.footerY() + AgentControlLayout.CONTROL_HEIGHT <= unicode.panelBottom(),
				"the 320x180 footer stays fully on screen");

		try {
			AgentControlCatalog.installRuntimeCatalog(List.of(new AgentControlModelOption(
					"codex", "gpt-future", "GPT Future", List.of("medium"), List.of("priority")
			)));
			AgentControlScreen.CreateSelection normalized = AgentControlScreen.normalizeCreateSelection(
					"codex", "gpt-5.6-luna", "xhigh", "fast"
			);
			assertEquals("codex", normalized.provider(), "catalog refresh preserves an available provider");
			assertEquals("gpt-future", normalized.model(), "catalog refresh replaces a removed model");
			assertEquals("medium", normalized.reasoning(), "catalog refresh replaces removed reasoning");
			assertEquals("default", normalized.serviceTier(), "catalog refresh replaces removed speed mode");
			assertEquals("New agent, still looking for Codex and Claude Code", AgentControlScreen.createNarration("", ""),
					"create narration before the provider scan names no provider instead of throwing");
			assertEquals("New agent, still looking for Codex and Claude Code", AgentControlScreen.createNarration(null, null),
					"create narration with no remembered choice does not throw");
			assertEquals("New agent, Codex, GPT Future", AgentControlScreen.createNarration("codex", "gpt-future"),
					"create narration names a discovered provider and model");
			assertEquals("New agent, Codex", AgentControlScreen.createNarration("codex", "gpt-removed"),
					"create narration survives a model the catalog no longer offers");
		} finally {
			dev.agaminggod.mineagen.control.TestCatalog.install();
		}

		assertEquals("********", dev.agaminggod.mineagen.client.gui.widget.ConsoleEditBox.maskedText("fake-key"), "input masks every character");
		assertEquals("API key, hidden", dev.agaminggod.mineagen.client.gui.widget.ConsoleEditBox.secretNarration(), "narration never speaks input");
		dev.agaminggod.mineagen.control.AgentControlProvider planRow = new dev.agaminggod.mineagen.control.AgentControlProvider(
				"claude", "Claude Code", 0xD97757, true, "2.1.330", true, "player-name", "max", null, List.of(), "plan_percent", null, 0L);
		assertEquals("Max plan", AgentControlScreen.providerSignIn(planRow), "sign-in names the plan, never the account");
		dev.agaminggod.mineagen.control.AgentControlProvider accountOnly = new dev.agaminggod.mineagen.control.AgentControlProvider(
				"codex", "Codex CLI", 0x42D39B, true, "0.171.0", true, "player-name", null, null, List.of(), "plan_percent", null, 0L);
		assertEquals("Signed in", AgentControlScreen.providerSignIn(accountOnly), "an account name alone is never shown");
		assertEquals("API key saved", AgentControlScreen.providerSignIn(accountOnly.withApiKeySaved(true)),
				"a stored key shows only that it is saved");
		dev.agaminggod.mineagen.control.AgentControlProvider signedOut = new dev.agaminggod.mineagen.control.AgentControlProvider(
				"codex", "Codex", 0x42D39B, true, "0.171.0", false, null, null, null, List.of(), "plan_percent", null, 0L);
		assertTrue(AgentControlScreen.offersSignIn(signedOut, true, true), "the host signs in from the keys page");
		assertTrue(!AgentControlScreen.offersSignIn(signedOut, false, true), "a guest's press would open a browser on somebody else's screen");
		assertTrue(!AgentControlScreen.offersSignIn(signedOut, true, false), "a host who may only look can't sign in");
		assertTrue(!AgentControlScreen.offersSignIn(signedOut.withApiKeySaved(true), true, true), "a saved key needs no sign-in");
		assertTrue(!AgentControlScreen.offersSignIn(accountOnly, true, true), "a signed-in tool needs no sign-in");
		int narrow = AgentControlLayout.calculate(320, 240).formWidth();
		assertTrue(narrow - 104 - 8 - AgentControlScreen.signInWidth(narrow, 50) - 43 >= 80, "the row's text keeps its room on the narrowest page");
		verifyReviewFixes();
		verifyStatusBanner();
		verifyBannerCap();
		return 68 + verifyMissionBoard();
	}

	/** The first page at GUI scales 2, 3 and 4 of a 1080p screen and smaller: regions stay ordered and inside the frame. */
	private static int verifyMissionBoard() {
		int assertions = 0;
		for (int[] size : new int[][] {{960, 540}, {640, 360}, {480, 270}, {427, 240}, {320, 240}, {320, 180}, {200, 150}, {1, 1}}) {
			String at = " at " + size[0] + "x" + size[1];
			MissionBoardLayout board = MissionBoardLayout.calculate(size[0], size[1]);
			AgentControlLayout.Bounds frame = board.frame();
			for (AgentControlLayout.Bounds part : List.of(board.window(), board.who(), board.lower(), board.drawer(), board.taskRow())) {
				assertTrue(part.left() >= frame.left() && part.right() <= frame.right() && part.top() >= frame.top()
						&& part.bottom() <= frame.bottom() && part.width() >= 0 && part.height() >= 0, "every region lies inside the frame" + at);
			}
			assertTrue(frame.bottom() <= Math.max(size[1], 1) && frame.top() >= 0, "the frame stays on screen" + at);
			assertTrue(board.window().bottom() <= board.who().top() && board.who().bottom() <= board.lower().top()
					&& board.lower().bottom() <= board.taskRow().top(), "the regions follow each other without overlap" + at);
			assertTrue(board.drawer().bottom() <= board.taskRow().top(), "the drawer leaves the task box free" + at);
			assertions += 8;
		}
		for (int[] size : new int[][] {{960, 540}, {640, 360}, {480, 270}, {455, 256}, {420, 262}}) {
			String at = " at " + size[0] + "x" + size[1];
			MissionBoardLayout board = MissionBoardLayout.calculate(size[0], size[1]);
			assertTrue(board.window().height() >= MissionBoardLayout.WINDOW_MINIMUM, "there is a window on the bot" + at);
			assertTrue(board.lower().height() >= (size[1] < 266 ? MissionBoardLayout.LOWER_LEAST : MissionBoardLayout.LOWER_MINIMUM), "plan and activity keep their rows" + at);
			assertTrue(board.drawer().width() >= MissionBoardLayout.DRAWER_MINIMUM, "the drawer is wide enough for a sign-in button" + at);
			BoardLiveView.Vitals vitals = BoardLiveView.vitals(board.who(), board.who().right() - 60, true);
			assertTrue(vitals != null && vitals.hotbar(), "the hotbar fits between name and buttons" + at);
			BoardLiveView.Parts parts = BoardLiveView.parts(board.lower());
			assertTrue(parts.mission().right() < parts.activity().left(), "plan and activity stand side by side" + at);
			AgentControlLayout.Bounds message = board.message(3);
			assertTrue(message.top() >= board.window().top() && message.right() <= board.window().right(), "a message lies over the window" + at);
			assertions += 6;
		}
		MissionBoardLayout low = MissionBoardLayout.calculate(320, 180), pushed = MissionBoardLayout.calculate(320, 180, 20);
		assertEquals(0, low.window().height(), "a screen too low for a window has none");
		assertTrue(pushed.who().top() >= Math.min(pushed.message(1).bottom(), low.lower().bottom()), "without a window a message pushes the rest down");
		return assertions + 2 + verifyTabs() + verifyStates() + verifyRoad() + verifyRunsOn();
	}

	/** Names while they fit and there are at most five; faces from six on; the rest counted; the chosen bot always there. */
	private static int verifyTabs() {
		BoardTabs one = BoardTabs.calculate(List.of(24), 0, 14, 500);
		assertEquals(List.of(new BoardTabs.Tab(0, 14, 24 + BoardTabs.NAME_EXTRA, true)), one.tabs(), "one bot has one named tab");
		assertEquals(0, one.hidden(), "nothing is left out");
		BoardTabs none = BoardTabs.calculate(List.of(), -1, 14, 500);
		assertTrue(none.tabs().isEmpty() && none.plusX() == 14, "without bots only the new-bot tab stands");
		assertTrue(BoardTabs.calculate(java.util.Collections.nCopies(5, 30), 2, 0, 500).tabs().stream().allMatch(BoardTabs.Tab::named),
				"five bots keep their names");
		int assertions = 4;
		for (int count : new int[] {5, 6, 16, 40}) for (int right : new int[] {120, 300, 520, 900}) for (int selected : new int[] {0, 3, count - 1}) {
			String at = " with " + count + " bots in " + right;
			BoardTabs tabs = BoardTabs.calculate(java.util.Collections.nCopies(count, 40), selected, 0, right);
			assertTrue(tabs.tabs().stream().anyMatch(tab -> tab.index() == selected), "the chosen bot has a tab" + at);
			assertEquals(count, tabs.tabs().size() + tabs.hidden(), "every bot is shown or counted" + at);
			assertTrue(tabs.plusX() + BoardTabs.PLUS <= right, "the tabs end inside the row" + at);
			if (count > 5) assertTrue(tabs.tabs().stream().allMatch(tab -> tab.index() == selected || !tab.named()), "the others are faces" + at);
			int end = 0;
			for (BoardTabs.Tab tab : tabs.tabs()) {
				assertTrue(tab.x() >= end, "tabs do not overlap" + at);
				end = tab.x() + tab.width();
			}
			assertions += 5;
		}
		assertEquals(0, BoardTabs.calculate(java.util.Collections.nCopies(16, 24), 0, 14, 530).hidden(), "sixteen bots all show at GUI scale 3");
		return assertions + 1;
	}

	private static int verifyRoad() {
		for (String goal : List.of("Beat the game", "beat Minecraft", "Please finish the game for me", "Kill the Ender Dragon", "Beat Minecraft! Then dance.", "win this whole game", "beat the game quickly", "Beat the game while I'm away", "beat the game ASAP", "Beat Minecraft 26.3", "beat the game - alone", "beat the game right away", "beat the game all by yourself", "beat hardcore Minecraft", "beat Minecraft 26")) {
			assertTrue(BoardRoad.toDragon(goal), "\"" + goal + "\" leads to the dragon");
		}
		for (String goal : List.of("Build me a house", "Beat the zombie", "Finish the wall", "Build a dragon statue", "Finish the castle in my Minecraft world", "complete the game room", "complete the game-room", "finish the game's lobby", "win Minecraft 2 times a day", "")) {
			assertTrue(!BoardRoad.toDragon(goal), "\"" + goal + "\" does not lead to the dragon");
		}
		java.util.BitSet reached = new java.util.BitSet();
		assertEquals(BoardRoad.Mark.HERE, BoardRoad.dragon(reached).getFirst().mark(), "a new bot stands at the first stop");
		reached.set(0);
		reached.set(2);
		List<BoardRoad.Stop> road = BoardRoad.dragon(reached);
		assertEquals(9, road.size(), "the road has nine stops");
		assertEquals(BoardRoad.Mark.AHEAD, road.get(1).mark(), "a stop skipped on the way is not claimed");
		assertEquals(BoardRoad.Mark.HERE, road.get(3).mark(), "the bot stands at the first stop after its furthest");
		assertEquals(BoardRoad.Mark.AHEAD, road.get(4).mark(), "the rest lies ahead");
		reached.set(8);
		assertTrue(BoardRoad.dragon(reached).stream().noneMatch(stop -> stop.mark() == BoardRoad.Mark.HERE)
				&& BoardRoad.dragon(reached).getLast().mark() == BoardRoad.Mark.DONE, "with the dragon dead nothing is left to do");
		java.util.BitSet early = new java.util.BitSet();
		early.set(0, 3);
		early.set(6);
		List<BoardRoad.Stop> stumbled = BoardRoad.dragon(early);
		assertEquals(BoardRoad.Mark.HERE, stumbled.get(3).mark(), "a bot that stumbles into a stronghold still needs the Nether");
		assertEquals(BoardRoad.Mark.AHEAD, stumbled.get(5).mark(), "and has no blaze rod");
		early.set(3, 6);
		assertEquals(BoardRoad.Mark.HERE, BoardRoad.dragon(early).get(7).mark(), "with the rods too, the End is next");
		List<BoardLiveView.Step> mixed = new java.util.ArrayList<>();
		for (int step = 0; step < 12; step++) mixed.add(new BoardLiveView.Step("Step " + step, step == 1 ? "active" : step == 11 ? "complete" : "pending", "stone"));
		assertTrue(BoardRoad.stretch(BoardRoad.ofPlan(mixed), 448).stream().anyMatch(stop -> stop.mark() == BoardRoad.Mark.HERE),
				"the step the bot is at is in view even when a later one is done");
		assertEquals(9, BoardRoad.stretch(road, MissionBoardLayout.calculate(480, 270).lower().width()).size(), "the whole road fits at GUI scale 4 of a 1080p screen");
		AgentControlLayout.Bounds strip = new AgentControlLayout.Bounds(16, 0, 624, 43);
		assertTrue(BoardLiveView.leavesHotbar(strip, 440) && !BoardLiveView.leavesHotbar(new AgentControlLayout.Bounds(16, 0, 464, 34), 290),
				"Watch and Take over stand beside the hotbar only where it keeps the middle");
		assertEquals(36, BoardRoad.middles(strip, 9, 40)[0], "short names let the road run from edge to edge");
		int[] columns = BoardRoad.middles(strip, 4, 156);
		assertEquals(16 + 76, columns[0], "a long first name gets a column of its own");
		assertEquals(624 - 76, columns[3], "so does a long last one");
		List<BoardRoad.Stop> stretch = BoardRoad.stretch(road, 200);
		assertTrue(stretch.size() < 9 && stretch.stream().anyMatch(stop -> stop.mark() == BoardRoad.Mark.HERE),
				"on a narrow screen the stretch round the bot is shown");
		return 40;
	}

	private static int verifyStates() {
		BoardState ready = BoardState.of(stateAgent("IDLE", false), null, 90_000L);
		assertEquals("screen.mineagen.state.ready", ready.word(), "an idle bot is ready");
		assertEquals("screen.mineagen.state.ready.detail", ready.detail(), "and says what to do next");
		BoardState finished = BoardState.of(stateAgent("PLANNING", true), null, 0L);
		assertEquals("screen.mineagen.state.needs_you", finished.word(), "a bot that thinks it is done asks for a look");
		assertEquals(PixelMark.BANG, finished.mark().shape(), "with the mark that asks for attention");
		assertEquals("", BoardState.of(stateAgent("PLANNING", false), null, -1L).detail(), "no thinking time is made up when it is not known");
		assertEquals("screen.mineagen.state.away", BoardState.of(stateAgent("DISCONNECTED", false), null, 0L).word(), "a lost link reads as away");
		assertEquals("screen.mineagen.state.died.detail", BoardState.of(stateAgent("DEAD", false), null, 0L).detail(), "a dead bot names the way back");
		assertEquals("screen.mineagen.state.died", BoardState.of(stateAgent("DEAD", true), null, 0L).word(), "an old finished flag never hides a death");
		assertEquals("", BoardState.of(stateAgent("PAUSED", false), null, 0L).detail(), "a paused bot with nothing to carry on names no button");
		BoardNews walk = BoardNews.read(com.google.gson.JsonParser.parseString("""
				{"events":[{"stage":"live_tool","at":1,"message":"do_step {\\"verb\\":\\"travel_to\\",\\"target\\":{\\"x\\":4,\\"z\\":9},\\"why\\":\\"Head home.\\"}"}]}""").getAsJsonObject());
		BoardState walking = BoardState.of(stateAgent("ACTING", false), walk, 0L);
		assertEquals("Walking Head home.", walking.word() + " " + walking.detail(), "a walking bot says so, and why");
		assertEquals("start", AgentControlScreen.sendOperation(stateAgent("IDLE", false)), "Send starts a bot that has no task");
		assertEquals("steer", AgentControlScreen.sendOperation(stateAgent("ACTING", false)), "Send steers a bot at work");
		return 12;
	}

	private static dev.agaminggod.mineagen.control.AgentControlAgent stateAgent(String state, boolean finished) {
		return new dev.agaminggod.mineagen.control.AgentControlAgent("00000000-0000-4000-8000-000000000002", "00000000", "Brick",
				"Brick", "claude", "claude-opus-5-5", "medium", "Brick", 0, state, "", 0, "", "", true, true, finished);
	}

	private static int verifyRunsOn() {
		dev.agaminggod.mineagen.server.BoatAccount.Status signedIn = new dev.agaminggod.mineagen.server.BoatAccount.Status(
				"idle", true, "oauth", null, 0D, null);
		dev.agaminggod.mineagen.server.BoatAccount.Status signedOut = new dev.agaminggod.mineagen.server.BoatAccount.Status(
				"signed_out", false, "none", null, 0D, null);
		assertEquals(AgentControlScreen.RunsOnStep.ASK_CONSENT, AgentControlScreen.runsOnStep("boat", false, signedIn),
				"switching to boat asks for consent before anything is sent");
		assertEquals(AgentControlScreen.RunsOnStep.SIGN_IN_FIRST, AgentControlScreen.runsOnStep("boat", false, signedOut),
				"switching to boat while signed out asks for the boat sign-in first");
		assertEquals(AgentControlScreen.RunsOnStep.HOST_ONLY, AgentControlScreen.runsOnStep("boat", false, null),
				"off the host the switch cannot move agents");
		assertEquals(AgentControlScreen.RunsOnStep.SWITCH_LOCAL, AgentControlScreen.runsOnStep("local", true, signedIn),
				"switching back to this PC needs no consent");
		assertEquals(AgentControlScreen.RunsOnStep.NOTHING, AgentControlScreen.runsOnStep("boat", true, signedIn),
				"choosing the current place does nothing");
		List<String> sent = new java.util.ArrayList<>();
		assertTrue(AgentControlScreen.sendSwitchToBoat(action -> sent.add(action)), "an accepted consent switches to boat");
		assertEquals(List.of("consent:on", "runs_on:boat"), sent, "consent is sent before the switch");
		sent.clear();
		assertTrue(!AgentControlScreen.sendSwitchToBoat(action -> { sent.add(action); return false; }),
				"a refused consent reports failure");
		assertEquals(List.of("consent:on"), sent, "the switch is never sent when consent was not taken");
		assertTrue(AgentControlScreen.boatShapeChanged(signedIn, signedOut), "a sign-out rebuilds the rail");
		assertTrue(!AgentControlScreen.boatShapeChanged(new dev.agaminggod.mineagen.server.BoatAccount.Status("running", true, "oauth", "m", 0.01D, null),
				new dev.agaminggod.mineagen.server.BoatAccount.Status("running", true, "oauth", "m", 0.02D, null)),
				"the cost ticking up redraws in place without a rebuild");
		dev.agaminggod.mineagen.server.BoatAccount.Status failed = new dev.agaminggod.mineagen.server.BoatAccount.Status(
				"idle", true, "oauth", null, 0D, "quota reached");
		assertTrue(AgentControlScreen.newError(signedIn, failed), "a new machine error opens the drawer");
		assertTrue(!AgentControlScreen.newError(failed, failed), "the same error does not reopen a drawer the player closed");
		return 14 + verifyLiveViewData();
	}

	private static int verifyLiveViewData() {
		com.google.gson.JsonObject view = com.google.gson.JsonParser.parseString("""
				{"plan":{"steps":[{"label":"Find wood","status":"complete"},{"id":"craft","status":"active"},{"label":" "}]},
				 "events":[{"stage":"live_tool","message":"mine {\\"blockId\\":\\"minecraft:oak_log\\",\\"count\\":3}","at":5},
				   {"stage":"live_tool","message":"mine {\\"blockId\\":\\"minecraft:oak_log\\",\\"count\\":3}","at":7},
				   {"stage":"planner","message":"Planning request queued"},{"stage":"live_delta","message":"looking\nfor trees"},{"stage":"x","message":""}],
				 "decision":{"action":"do_step {\\"target\\":{\\"x\\":-96,\\"z\\":22,\\"stopWhenSeen\\":\\"minecraft:iron_ore\\"},\\"verb\\":\\"travel_to\\"}","purpose":"planks"}}""").getAsJsonObject();
		com.google.gson.JsonObject usage = new com.google.gson.JsonObject();
		usage.addProperty("inputTokens", 12_400);
		view.add("usage", usage);
		List<BoardLiveView.Step> steps = BoardLiveView.steps(view);
		assertEquals(2, steps.size(), "plan steps without any name are left out");
		assertEquals("craft", steps.get(1).label(), "a step with no label falls back to its id");
		List<BoardLiveView.Event> events = BoardLiveView.events(view);
		assertEquals(2, events.size(), "plumbing, unknown stages and empty messages are left out, and repeats fold");
		assertTrue(events.get(0).thought(), "events show newest first, the thought marked as one");
		assertEquals("looking for trees", events.get(0).message(), "a multi-line event reads as one line");
		assertEquals("Mining 3 oak log", events.get(1).message(), "a tool call reads as what the agent does");
		assertEquals(2, events.get(1).repeats(), "the same line back to back shows once with its count");
		assertEquals(7L, events.get(1).at(), "a folded line keeps its newest time");
		BoardNews news = BoardNews.read(view);
		assertTrue(news.next(view) == news, "the same live view is read only once");
		assertTrue(news.next(null) != news && news.next(null).steps().isEmpty(), "a lost live view leaves nothing behind");
		assertEquals("Mining 3 oak log", news.doing().message(), "what the bot does is its newest call");
		view.getAsJsonArray("events").asList().removeIf(event -> event.getAsJsonObject().get("stage").getAsString().equals("live_tool"));
		assertEquals(List.of("Walking until it sees iron ore", "looking for trees"), BoardNews.read(view).events().stream().map(BoardLiveView.Event::message).toList(),
				"the current call opens the list when the provider lists no calls");
		view.remove("events");
		assertEquals("Walking until it sees iron ore", BoardNews.read(view).doing().message(), "with no list the call still tells what it does, in words");
		assertEquals("Walking until it sees iron ore", AgentControlScreen.nowText(new dev.agaminggod.mineagen.control.AgentNowCard.Row(
				dev.agaminggod.mineagen.control.AgentNowCard.Kind.DECISION, "Last decision", BoardNews.read(view).now().decision(),
				dev.agaminggod.mineagen.control.AgentControlPresentation.StateTone.NEUTRAL)), "the all-agents page says it in the same words");
		assertEquals("Used {iron} twice", AgentControlScreen.nowText(new dev.agaminggod.mineagen.control.AgentNowCard.Row(
				dev.agaminggod.mineagen.control.AgentNowCard.Kind.DECISION, "Last decision", "Used {iron} twice",
				dev.agaminggod.mineagen.control.AgentControlPresentation.StateTone.NEUTRAL)), "a summary with a bracket stays as written");
		assertEquals("Notebook", AgentControlScreen.nowText(new dev.agaminggod.mineagen.control.AgentNowCard.Row(
				dev.agaminggod.mineagen.control.AgentNowCard.Kind.DECISION, "Last decision", "mcp__minecraft__notebook {}",
				dev.agaminggod.mineagen.control.AgentControlPresentation.StateTone.NEUTRAL)), "a call with no words of its own shows its plain name");
		com.google.gson.JsonObject onTheWay = com.google.gson.JsonParser.parseString("""
				{"events":[{"stage":"live_tool","message":"do_step {\\"verb\\":\\"travel_to\\",\\"target\\":{\\"x\\":-96,\\"z\\":22},\\"why\\":\\"get iron\\"}"},
				 {"stage":"live_tool","message":"observe {}"},{"stage":"live_tool","message":"task_plan {}"}],"decision":{"action":"travel_to {\\"x\\":-96,\\"z\\":22}"}}""").getAsJsonObject();
		assertEquals("Get iron", BoardNews.read(onTheWay).doing().message(), "a look or a plan on the way does not hide the walk");
		assertEquals("-96, 22", BoardNews.read(onTheWay).doing().spot(), "nor where it goes");
		assertEquals("Planning the task", BoardNews.read(onTheWay).events().getFirst().message(), "the list still opens with the plan");
		BoardNews going = BoardNews.read(onTheWay);
		assertEquals(List.of("Planning the task", "Looking around"), BoardLiveView.before(going, new BoardState(null, "Walking", "Get iron")).stream().map(BoardLiveView.Event::message).toList(),
				"the list leaves out what the line under the name says");
		assertEquals(going.events(), BoardLiveView.before(going, new BoardState(null, "Paused", "")), "with another line under the name the list tells it all");
		assertEquals("Carry the iron back", ConsoleText.atWord("Carry the iron back to the furnace", 21), "a long line ends at a whole word");
		assertEquals("Carry the iron back", ConsoleText.atWord("Carry the iron back, then rest", 20), "with no comma before the dots");
		assertEquals("Carry the iron", ConsoleText.atWord("Carry the iron back", 14), "a cut that falls between words loses none");
		assertEquals("Superlongbotna", ConsoleText.atWord("Superlongbotname", 14), "one long word is cut inside");
		onTheWay.getAsJsonObject("decision").addProperty("action", "task_plan {}");
		assertEquals("Planning the task", BoardNews.read(onTheWay).doing().message(), "once the walk is over, the plan is what it is at");
		assertTrue(BoardNews.read(null).doing() == null, "no live view means nothing is known");
		assertEquals("", BoardLiveView.usage(null), "no usage is left out, not shown as zero");
		assertEquals("12.4k", BoardLiveView.tokens(12_400), "token counts read in thousands");
		assertEquals("Nether", AgentBody.dimensionLabel("minecraft:the_nether"), "dimensions read by name");
		assertEquals("Deep dark", AgentBody.dimensionLabel("mod:deep_dark"), "a modded dimension reads in title case");
		return 29 + ActivityTextVerification.verify();
	}

	/** Pending feedback is neutral, and a long offline reason gets a measured banner that the Now card stays below. */
	private static void verifyStatusBanner() {
		assertEquals(dev.agaminggod.mineagen.control.AgentControlResult.Tone.PENDING, AgentControlScreen.feedbackTone(false, false),
				"a \"Sending...\" line the screen wrote itself is pending, not success");
		assertEquals(dev.agaminggod.mineagen.control.AgentControlResult.Tone.SUCCESS, AgentControlScreen.feedbackTone(false, true),
				"a line the server confirmed is a success");
		assertEquals(dev.agaminggod.mineagen.control.AgentControlResult.Tone.REFUSED, AgentControlScreen.feedbackTone(true, false),
				"an error line is a refusal");
		assertEquals(ConsoleTheme.MUTED, AgentControlScreen.toneColor(dev.agaminggod.mineagen.control.AgentControlResult.Tone.PENDING),
				"a command still on its way is drawn neutral grey");
		assertTrue(AgentControlScreen.toneColor(dev.agaminggod.mineagen.control.AgentControlResult.Tone.PENDING) != ConsoleTheme.SUCCESS,
				"a command still on its way is never drawn green");
		assertEquals(ConsoleTheme.SUCCESS, AgentControlScreen.toneColor(dev.agaminggod.mineagen.control.AgentControlResult.Tone.SUCCESS),
				"only a confirmed success is green");
		assertEquals(ConsoleTheme.ERROR, AgentControlScreen.toneColor(dev.agaminggod.mineagen.control.AgentControlResult.Tone.REFUSED),
				"a refusal is red");
		String reason = "Automation is offline: the coordinator stopped after restarting 5 times in 2 minutes. Check the server log, then reopen the world.";
		for (int[] size : new int[][] {{480, 270}, {640, 360}, {320, 240}}) {
			String at = " at " + size[0] + "x" + size[1];
			AgentControlLayout base = AgentControlLayout.calculate(size[0], size[1]);
			List<String> lines = dev.agaminggod.mineagen.control.AgentControlResult.wrap(
					reason, AgentControlScreen.bannerTextWidth(base), text -> text.length() * 6);
			assertTrue(lines.size() > 1, "the offline reason wraps onto more than one banner line" + at);
			assertEquals(reason, String.join(" ", lines), "the banner keeps the whole offline reason" + at);
			AgentControlLayout withBanner = AgentControlLayout.calculate(size[0], size[1], AgentControlScreen.bannerInset(lines.size()));
			AgentControlLayout.Bounds banner = AgentControlScreen.bannerBounds(withBanner, lines.size());
			assertTrue(banner.top() >= withBanner.headerBottom(), "the banner starts below the header" + at);
			assertTrue(banner.height() >= lines.size() * AgentControlScreen.BANNER_LINE, "the banner is tall enough for every line" + at);
			assertTrue(banner.bottom() < withBanner.contentTop(), "page content starts below the banner" + at);
			assertTrue(AgentControlScreen.bodyTop(withBanner) > banner.bottom(), "page controls start below the banner" + at);
			assertTrue(withBanner.contentBottom() >= withBanner.contentTop() && withBanner.footerY() + AgentControlLayout.CONTROL_HEIGHT
					<= withBanner.panelBottom(), "the footer stays on screen under a banner" + at);
			for (int agents : new int[] {1, 3}) {
				AgentControlLayout.Bounds now = AgentControlScreen.overviewNowBounds(withBanner, false, agents);
				assertTrue(now == null || now.top() > banner.bottom(), "the overview Now card stays below the banner" + at);
			}
			AgentControlLayout.Bounds manageNow = AgentControlScreen.manageNowBounds(withBanner);
			assertTrue(manageNow == null || manageNow.top() > banner.bottom(), "the Manage Now card stays below the banner" + at);
		}
	}

	/** The banner holds only as many lines as keep the Manage page's last row above the footer. */
	private static void verifyBannerCap() {
		java.util.function.ToIntFunction<String> measure = text -> text.length() * 6;
		List<String> four = List.of("one two", "three four", "five six", "seven eight");
		assertEquals(3, AgentControlScreen.capBannerLines(four, 3, 600, measure).size(), "a cap of three keeps three lines");
		assertEquals(List.of("one two", "three four five six seven eight..."), AgentControlScreen.capBannerLines(four, 2, 600, measure),
				"a cap of two keeps two lines and the last one carries the rest");
		assertTrue(AgentControlScreen.capBannerLines(four, 0, 600, measure).isEmpty(),
				"a cap of zero gives way to the shortened header line");
		assertTrue(AgentControlScreen.capBannerLines(four, 2, 60, measure).get(1).length() * 6 <= 60,
				"a shortened last line still fits its width");
		assertEquals(four.subList(0, 3), AgentControlScreen.capBannerLines(four.subList(0, 3), 3, 600, measure),
				"lines within the cap are kept as they are");
		for (int[] size : new int[][] {{320, 180}, {320, 240}, {427, 240}, {480, 270}, {640, 360}}) {
			String at = " at " + size[0] + "x" + size[1];
			int lines = AgentControlScreen.maxBannerLines(size[0], size[1]);
			assertTrue(lines >= 0 && lines <= 3, "the banner cap stays between 0 and 3" + at);
			AgentControlLayout withBanner = AgentControlLayout.calculate(size[0], size[1], AgentControlScreen.bannerInset(lines));
			assertTrue(lines == 0 || AgentControlScreen.manageRowsBottom(withBanner) <= withBanner.footerY(),
					"under the largest allowed banner the Manage page's last row ends above the footer" + at);
		}
		assertTrue(AgentControlScreen.maxBannerLines(640, 360) >= 2, "a 640x360 screen holds a multi-line banner");
	}

	private static void verifyReviewFixes() {
		List<dev.agaminggod.mineagen.control.AgentControlAgent> remaining = List.of(new dev.agaminggod.mineagen.control.AgentControlAgent(
				"00000000-0000-4000-8000-000000000002", "00000000", "Brick", "claude", "claude-opus-5-5", "medium",
				"Brick", 0, "IDLE", "", 0, "", "", true, true));
		assertTrue(AgentControlScreen.pageAgentGone("00000000-0000-4000-8000-000000000001", remaining),
				"a Remove page for an agent someone else removed closes instead of retargeting the next agent");
		assertTrue(!AgentControlScreen.pageAgentGone("00000000-0000-4000-8000-000000000002", remaining),
				"a page for an agent that is still there stays open");
		assertTrue(!AgentControlScreen.pageAgentGone("", remaining), "pages without an agent are never closed");
		try {
			dev.agaminggod.mineagen.control.TestCatalog.install();
			assertEquals("GPT 6 Luna", AgentControlScreen.safeDisplayName("codex", "gpt-6-luna"), "a known model shows its name");
			assertEquals("gpt-removed", AgentControlScreen.safeDisplayName("codex", "gpt-removed"),
					"a model the refreshed catalog dropped shows its id instead of throwing");
			assertEquals("x", AgentControlScreen.safeDisplayName("gone-provider", "x"),
					"a provider the refreshed catalog dropped shows the id instead of throwing");
		} finally {
			dev.agaminggod.mineagen.control.TestCatalog.install();
		}
		assertEquals(30, AgentControlScreen.scrollToReveal(0, 180, 202, 40, 172, 60),
				"tabbing to a control below the view scrolls just far enough to show it");
		assertEquals(10, AgentControlScreen.scrollToReveal(40, 50, 72, 40, 172, 60),
				"tabbing back to a control above the view scrolls up to it");
		assertEquals(60, AgentControlScreen.scrollToReveal(0, 300, 322, 40, 172, 60), "the scroll never passes its end");
		AgentControlScreen.HeldKey held = new AgentControlScreen.HeldKey();
		assertTrue(!held.ignores(257), "a key works while no panel has changed");
		held.changedPanel(257);
		assertTrue(held.ignores(257), "holding Enter after it opened a panel presses nothing in it");
		assertTrue(!held.ignores(258), "other keys go on working meanwhile");
		held.released(258);
		assertTrue(held.ignores(257), "letting go of another key changes nothing");
		held.released(257);
		assertTrue(!held.ignores(257), "once let go, the key works again");
		DeferredRebuild gate = new DeferredRebuild();
		assertTrue(gate.request(), "outside input a rebuild runs at once");
		gate.enter();
		assertTrue(!gate.request(), "a rebuild asked for inside a click waits until the click is handled");
		assertTrue(gate.exit(), "the waiting rebuild runs once the click finishes, so focus lands on the new widget");
		assertTrue(!gate.exit(), "nothing runs twice");
	}

	private static void assertThrows(Class<? extends Throwable> expected, Runnable action, String label) {
		try {
			action.run();
		} catch (Throwable thrown) {
			if (expected.isInstance(thrown)) return;
			throw new AssertionError(label + ": expected " + expected.getSimpleName()
					+ " but caught " + thrown.getClass().getSimpleName(), thrown);
		}
		throw new AssertionError(label + ": expected " + expected.getSimpleName());
	}
}
