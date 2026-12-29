package dev.agaminggod.mineagen.client.gui;

import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentModelNames;
import dev.agaminggod.mineagen.agent.AgentVisualIdentity;
import dev.agaminggod.mineagen.client.compat.McClientCompat;
import dev.agaminggod.mineagen.client.compat.McScreen;
import dev.agaminggod.mineagen.client.control.AgentControlClient;
import dev.agaminggod.mineagen.client.gui.widget.BoardTab;
import dev.agaminggod.mineagen.client.gui.widget.ComputePill;
import dev.agaminggod.mineagen.client.gui.widget.ConsoleButton;
import dev.agaminggod.mineagen.client.gui.widget.ConsoleChoiceCard;
import dev.agaminggod.mineagen.client.gui.widget.ConsoleDropdown;
import dev.agaminggod.mineagen.client.gui.widget.ConsoleSegmented;
import dev.agaminggod.mineagen.client.gui.widget.ConsoleCycleButton;
import dev.agaminggod.mineagen.client.gui.widget.ConsoleEditBox;
import dev.agaminggod.mineagen.control.AgentControlActions;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import dev.agaminggod.mineagen.control.AgentControlCatalog;
import dev.agaminggod.mineagen.control.AgentControlCommandBuilder;
import dev.agaminggod.mineagen.control.AgentControlPresentation;
import dev.agaminggod.mineagen.control.AgentControlSelectionState;
import dev.agaminggod.mineagen.control.AgentControlResult;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import dev.agaminggod.mineagen.control.AgentNowCard;
import dev.agaminggod.mineagen.control.AgentRosterEntry;
import dev.agaminggod.mineagen.control.AgentRosterFilter;
import dev.agaminggod.mineagen.control.AgentRosterPage;
import dev.agaminggod.mineagen.control.AgentRosterViewState;
import dev.agaminggod.mineagen.server.BoatAccount;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import com.mojang.blaze3d.platform.InputConstants;

public final class AgentControlScreen extends McScreen {
	private static final int PANEL = ConsoleTheme.PANEL;
	private static final int BACKDROP = ConsoleTheme.BACKDROP;
	private static final int TEXT = ConsoleTheme.TEXT;
	private static final int MUTED = ConsoleTheme.MUTED;
	private static final int ACCENT = ConsoleTheme.ACCENT;
	private static final int SUCCESS = ConsoleTheme.SUCCESS;
	private static final int ERROR = ConsoleTheme.ERROR;
	private static final int ROW_HEIGHT = AgentControlLayout.CONTROL_HEIGHT;
	private static final int GAP = 6;

	private AgentControlSnapshot snapshot;
	private final Screen parent;
	private String editingKeyProvider = "";
	private String keyDraft = "";
	private ConsoleEditBox keyInput;
	private static final int PROVIDER_KEY_ROW_HEIGHT = 44;
	private static final int KEY_BUTTON_GAP = 8;
	private static final int TITLE_BLOCK = 44;
	private static final int FORM_GAP = 10;
	private static final int LABEL_HEIGHT = 12;
	// The Now card: one row per line of what the agent is doing.
	static final int NOW_ROW = 12;
	static final int NOW_PAD = 5;
	static final int NOW_GAP = 6;
	static final int NOW_MAX_ROWS = 4;
	/** Placed with the roster grid at build, so a snapshot during a deferred rebuild can't overlap a stale grid. */
	private AgentControlLayout.Bounds overviewNow;
	/** How long each agent has been in its state while this client watched. */
	private static final dev.agaminggod.mineagen.control.AgentStateClock STATE_CLOCK = new dev.agaminggod.mineagen.control.AgentStateClock();
	private static final String WAKING = "Your agents are still waking up.";
	private static final String CANNOT_THINK = "Your agents can't think right now.";
	private static final String NO_AI = "To play, an agent needs Codex or Claude Code on the computer running this world. "
			+ "Get one at openai.com/codex or claude.com/claude-code, then press Rescan.";
	private static final String LOOK_ONLY = "You can only look. Ask whoever runs this world to make you an operator.";
	private static final String CHECKING = "Looking for Codex and Claude Code...";
	private static final String SIGN_IN_FIRST = "No AI is signed in yet. Press Sign-in & keys below, then sign in there or add an API key.";
	private static final String SIGN_IN_THERE = "No AI is signed in yet. Sign in to Codex or Claude Code on the computer running this world, then press Rescan.";
	private static final String KEYS_NOTE = "How your agents' AI signs in, on the computer running this world.";
	private static final String KEY_BILLING_NOTE = "With an API key you pay for what it uses. Without one, it uses the plan you're signed in to.";
	private ConsoleDropdown<String> modelDropdown;
	private boolean animateProviderPick;
	/** Nonzero only when the New agent form is taller than the panel (small GUIs). */
	private int createScroll;
	private int createScrollMaximum;
	private final java.util.Set<AbstractWidget> createBodyWidgets = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
	private final List<FormLabel> formLabels = new ArrayList<>();
	private final AgentControlSelectionState managementSelection = new AgentControlSelectionState();
	private final AgentRosterViewState rosterState = new AgentRosterViewState();
	private AgentRosterFilter rosterFilter = AgentRosterFilter.all();
	private List<AgentRosterEntry> rosterEntries = List.of();
	private Map<String, AgentVisualIdentity.Resolved> rosterVisuals = Map.of();
	private AgentRosterGrid rosterGrid;
	private String provider;
	private String model;
	private String reasoning;
	private String serviceTier = "priority";
	private AgentGameMode gameMode = AgentGameMode.SURVIVAL;
	private String name = "";
	private String prompt = "";
	private String feedback = "";
	private boolean feedbackError;
	/** Only a server-confirmed result is a success; a sent command's "Sending..." line is pending. */
	private boolean feedbackConfirmed;
	/** The newest server result shown (or found on open), so each shows once. */
	private long seenResultSequence;
	/** Banner height reserved at the last widget build; {@link #layout()} pushes content below it. */
	private int builtBannerInset;
	private final SingleSubmissionGate summonSubmission = new SingleSubmissionGate();
	private boolean shownPlanWindowEnabled, shownTerminalEnabled;
	private ConsoleMutationState mutationState = ConsoleMutationState.initial(0L);
	private Page page = Page.OVERVIEW;
	private ConsoleEditBox nameInput;
	private MultiLineEditBox promptInput;
	private boolean widgetRefreshPending;
	private final DeferredRebuild inputRebuild = new DeferredRebuild();
	/** Task, Manage and Remove pages close instead of retargeting when this agent goes. */
	private String pageAgentId = "";

	public AgentControlScreen() {
		this(null);
	}

	public AgentControlScreen(Screen parent) {
		this(parent, Page.OVERVIEW);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	private AgentControlScreen(Screen parent, Page initialPage) {
		super(Minecraft.getInstance(), Minecraft.getInstance().font,
				Component.translatable("screen.mineagen.controls.title"));
		this.parent = parent;
		this.page = initialPage;
		// Only provider and model are remembered; thinking depth and speed restart at the catalog defaults.
		AgentControlClient.Preferences preferences = AgentControlClient.preferences();
		CreateSelection normalized = normalizeCreateSelection(preferences.provider(), preferences.model());
		provider = normalized.provider();
		model = normalized.model();
		reasoning = normalized.reasoning();
		serviceTier = normalized.serviceTier();
		AgentControlClient.snapshot().ifPresent(this::replaceSnapshot);
	}

	public void acceptSnapshot(
			AgentControlSnapshot nextSnapshot,
			long acknowledgedMutationId,
			boolean contentChanged
	) {
		AgentControlSnapshot checkedSnapshot = Objects.requireNonNull(nextSnapshot, "nextSnapshot must not be null");
		if (!mutationState.accepts(checkedSnapshot.generatedAtEpochMs())) return;
		acceptSnapshotContent(checkedSnapshot, acknowledgedMutationId, contentChanged);
		// After the content pass, which clears a pending line: the server's answer replaces it.
		AgentControlResult result = checkedSnapshot.result();
		if (result != null && result.sequence() > seenResultSequence) {
			seenResultSequence = result.sequence();
			feedback = result.message();
			feedbackError = !result.accepted();
			feedbackConfirmed = result.accepted();
			if (!result.accepted() && prompt.isBlank() && !sentPrompt.isBlank()) {
				prompt = sentPrompt;
				if (taskInput != null) taskInput.setValue(prompt);
			}
			sentPrompt = "";
		}
	}

	private void acceptSnapshotContent(AgentControlSnapshot checkedSnapshot, long acknowledgedMutationId, boolean contentChanged) {
		contentChanged = contentChanged || snapshot == null || !snapshot.agents().equals(checkedSnapshot.agents())
				|| !snapshot.catalog().equals(checkedSnapshot.catalog());
		boolean mutationWasPending = mutationState.mutationPending();
		boolean catalogChanged = snapshot == null || !snapshot.catalog().equals(checkedSnapshot.catalog());
		mutationState = mutationState.accept(checkedSnapshot.generatedAtEpochMs(), acknowledgedMutationId);
		if (!contentChanged) {
			snapshot = checkedSnapshot;
			if (mutationWasPending && !mutationState.mutationPending()) {
				// The server's answer may arrive a snapshot before this acknowledgement; keep it rather than blank it.
				if (!feedbackError && !feedbackConfirmed) feedback = "";
				requestWidgetRefresh();
			}
			return;
		}
		AgentControlSnapshot previous = snapshot;
		normalizeCreateSelection();
		List<AgentRosterEntry> candidateEntries = rosterEntries(checkedSnapshot);
		Map<String, AgentVisualIdentity.Resolved> candidateVisuals = rosterVisuals(checkedSnapshot);
		managementSelection.reconcile(checkedSnapshot.agents());
		rosterState.reconcile(candidateEntries);
		snapshot = checkedSnapshot;
		dev.agaminggod.mineagen.client.control.LiveAgentWindows.select(selectedAgent());
		rosterEntries = candidateEntries;
		rosterVisuals = candidateVisuals;
		if (previous != null && snapshot.generatedAtEpochMs() > previous.generatedAtEpochMs() && !feedbackError) {
			feedback = "";
		}
		if (!AgentControlLayout.rosterFiltersVisible(snapshot.agents().size())) {
			setRosterFilterWithoutRebuild(AgentRosterFilter.all());
		} else {
			normalizeRosterFilterOptions();
		}
		rosterState.focus(managementSelection.selectedAgentId());
		if (isAgentPage(page) && pageAgentGone(pageAgentId, snapshot.agents())) {
			// Another operator removed this agent; staying would retarget the page (and a pending Remove).
			page = Page.OVERVIEW;
			pageAgentId = "";
			setFeedback("Someone else removed that agent, so nothing was changed.", true);
			widgetRefreshPending = true;
			rebuildWidgets();
			return;
		}
		if (catalogChanged && page == Page.CREATE) {
			// Rebuild even while Name is focused, so no widget holds an id the new catalog dropped.
			widgetRefreshPending = true;
			rebuildWidgets();
			return;
		}
		requestWidgetRefresh();
	}

	/**
	 * Tab order for a New agent form taller than the panel. Vanilla Tab skips hidden (scrolled-out) widgets,
	 * so the screen walks the order itself and scrolls the next control into view.
	 */
	private boolean tabThroughScrolledForm(int direction) {
		List<AbstractWidget> ring = children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
				.filter(widget -> widget.active).toList();
		if (ring.isEmpty()) return false;
		int current = getFocused() instanceof AbstractWidget focused ? ring.indexOf(focused) : -1;
		int nextIndex = current < 0 ? (direction > 0 ? 0 : ring.size() - 1) : Math.floorMod(current + direction, ring.size());
		AbstractWidget next = ring.get(nextIndex);
		AgentControlLayout layout = layout();
		int target = createBodyWidgets.contains(next)
				? scrollToReveal(createScroll, next.getY() + createScroll, next.getBottom() + createScroll,
						layout.contentTop(), layout.contentBottom(), createScrollMaximum)
				: createScroll;
		if (target != createScroll) {
			String identity = ConsoleFocusIdentity.of(next);
			createScroll = target;
			rebuildWidgets();
			children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
					.filter(widget -> ConsoleFocusIdentity.of(widget).equals(identity)).findFirst().ifPresent(this::setInitialFocus);
		} else {
			setInitialFocus(next);
		}
		return true;
	}

	/** The strip with the arrow at the foot of a drawer that goes on below. */
	private static final int MORE_BELOW = 11;

	/** Tab inside a drawer taller than its frame scrolls the next row into view; false lets Tab go on as usual. */
	private boolean tabThroughDrawer(int direction) {
		int next = drawerWidgets.indexOf(getFocused());
		if (next < 0 || board == null || board.railScrollMaximum() == 0) return false;
		do next += direction; while (next >= 0 && next < drawerWidgets.size() && !drawerWidgets.get(next).active);
		if (next < 0 || next >= drawerWidgets.size()) return false;
		focusInDrawer(next);
		return true;
	}

	/** Tab into the drawer from outside: its first button, or its last one going backwards, scrolled into view. */
	private void enterDrawer(boolean backwards) {
		for (int step = 0; step < drawerWidgets.size(); step++) {
			int index = backwards ? drawerWidgets.size() - 1 - step : step;
			if (!drawerWidgets.get(index).active) continue;
			focusInDrawer(index);
			return;
		}
	}

	private void focusInDrawer(int next) {
		AbstractWidget widget = drawerWidgets.get(next);
		int target = scrollToReveal(railScroll, widget.getY() + railScroll, widget.getBottom() + railScroll,
				board.railView().top(), board.railView().bottom() - MORE_BELOW, board.railScrollMaximum());
		if (target != railScroll) {
			railScroll = target;
			rebuildWidgets();
		}
		if (next < drawerWidgets.size()) setInitialFocus(drawerWidgets.get(next));
	}

	/** Smallest scroll change that brings {@code top..bottom} (unscrolled y) fully into view. */
	static int scrollToReveal(int scroll, int top, int bottom, int viewTop, int viewBottom, int maximum) {
		int next = scroll;
		if (top - next < viewTop) next = top - viewTop;
		else if (bottom - next > viewBottom) next = bottom - viewBottom;
		return Math.clamp(next, 0, Math.max(0, maximum));
	}

	private static boolean isAgentPage(Page page) {
		return page == Page.TASK || page == Page.MANAGE || page == Page.REMOVE_CONFIRM;
	}

	static boolean pageAgentGone(String pageAgentId, List<AgentControlAgent> agents) {
		if (pageAgentId == null || pageAgentId.isBlank()) return false;
		return agents.stream().noneMatch(agent -> agent.agentId().equals(pageAgentId));
	}

	private AgentControlAgent pageAgent() {
		if (snapshot == null || pageAgentId.isBlank()) return null;
		return snapshot.agents().stream().filter(agent -> agent.agentId().equals(pageAgentId)).findFirst().orElse(null);
	}

	private void requestWidgetRefresh() {
		// Take model updates now, but keep the live editor until focus leaves it.
		widgetRefreshPending = true;
		if (minecraft != null && !textEditorFocused()) rebuildWidgets();
	}

	private boolean textEditorFocused() {
		return getFocused() instanceof ConsoleEditBox || getFocused() instanceof MultiLineEditBox;
	}

	private void replaceSnapshot(AgentControlSnapshot nextSnapshot) {
		List<AgentRosterEntry> candidateEntries = rosterEntries(nextSnapshot);
		Map<String, AgentVisualIdentity.Resolved> candidateVisuals = rosterVisuals(nextSnapshot);
		managementSelection.reconcile(nextSnapshot.agents());
		rosterState.reconcile(candidateEntries);
		rosterState.focus(managementSelection.selectedAgentId());
		snapshot = nextSnapshot;
		// A result already in the snapshot on open answers an older command; do not replay it.
		if (nextSnapshot.result() != null) seenResultSequence = nextSnapshot.result().sequence();
		dev.agaminggod.mineagen.client.control.LiveAgentWindows.select(selectedAgent());
		mutationState = ConsoleMutationState.initial(nextSnapshot.generatedAtEpochMs());
		rosterEntries = candidateEntries;
		rosterVisuals = candidateVisuals;
	}

	@Override
	protected void init() {
		widgetRefreshPending = false;
		if (computeOpenPending) {
			computeOpen = true;
			menuOpen = false;
		}
		computeOpenPending = false;
		builtBannerInset = shownInset();
		overviewNow = null;
		nameInput = null;
		promptInput = null;
		taskInput = null;
		laterButton = null;
		sendButton = null;
		board = null;
		rosterGrid = null;
		modelDropdown = null;
		formLabels.clear();
		switch (page) {
			case OVERVIEW -> initBoard();
			case ROSTER -> initOverview();
			case CREATE -> initCreate();
			case KEYS -> initKeys();
			case TASK -> initTask();
			case MANAGE -> initManage();
			case REMOVE_CONFIRM -> initRemoveConfirm();
		}
	}

	@Override
	public void tick() {
		super.tick();
		if (shownInset() != builtBannerInset) widgetRefreshPending = true;
		pollBoard();
		updateTaskButtons();
		// A message that needs its own row must not wait until the player stops typing.
		boolean messageWaits = page == Page.OVERVIEW && shownInset() != builtBannerInset;
		if (widgetRefreshPending && minecraft != null && (messageWaits || !textEditorFocused())) {
			ConsoleEditBox typing = page == Page.OVERVIEW && textEditorFocused() ? taskInput : null;
			rebuildWidgets();
			if (typing != null && taskInput != null) taskInput.continueFrom(typing);
		}
		if (page == Page.MANAGE && (shownPlanWindowEnabled != dev.agaminggod.mineagen.client.control.LiveAgentWindows.planEnabled()
				|| shownTerminalEnabled != dev.agaminggod.mineagen.client.control.LiveAgentWindows.terminalEnabled())) rebuildWidgets();
	}

	@Override
	public Component getNarrationMessage() {
		MutableComponent narration = getTitle().copy();
		if (snapshot == null) {
			appendNarration(narration, Component.literal(AgentControlClient.snapshotError()
					.orElse("Loading your agents...")));
		} else if (!snapshot.canControl()) {
			appendNarration(narration, Component.literal(lookOnly()));
		}
		switch (page) {
			case OVERVIEW, ROSTER -> appendAgentNarration(narration, selectedAgent(), true);
			case CREATE -> appendNarration(narration, Component.literal(createNarration(provider, model)));
			case KEYS -> appendNarration(narration, Component.literal(KEYS_NOTE));
			case TASK, MANAGE, REMOVE_CONFIRM -> appendAgentNarration(narration, selectedAgent(), false);
		}
		if (!feedback.isBlank()) appendNarration(narration, Component.literal(feedback));
		return narration;
	}

	// Nothing to name until the provider scan picks a provider and model; the catalog throws on an unknown provider.
	static String createNarration(String provider, String model) {
		boolean known = provider != null && model != null && !model.isBlank()
				&& AgentControlCatalog.providers().contains(provider.toLowerCase(Locale.ROOT));
		if (!known) return "New agent, still looking for Codex and Claude Code";
		try {
			return "New agent, " + capitalize(provider) + ", " + AgentControlCatalog.displayName(provider, model);
		} catch (IllegalArgumentException unknownModel) {
			return "New agent, " + capitalize(provider);
		}
	}

	private void appendAgentNarration(MutableComponent narration, AgentControlAgent agent, boolean detailed) {
		if (agent == null) return;
		String identity = detailed
				? agent.displayName() + ", " + AgentControlPresentation.profileLabel(agent)
				: agent.displayName();
		appendNarration(narration, Component.literal(identity + ", "
				+ AgentControlPresentation.stateLabel(agent)));
		if (!detailed) return;
		appendNarration(narration, Component.literal(agent.currentGoal().isBlank()
				? "No current task" : "Task: " + agent.currentGoal()));
		if (!agent.lastError().isBlank()) {
			appendNarration(narration, Component.literal("Needs you: " + agent.lastError()));
		}
	}


	private static void appendNarration(MutableComponent narration, Component context) {
		if (context == null || context.getString().isBlank()) return;
		narration.append(". ").append(context);
	}

	@Override
	protected void rebuildWidgets() {
		if (!inputRebuild.request()) return;
		String focusKey = getFocused() instanceof AbstractWidget widget ? ConsoleFocusIdentity.of(widget) : "";
		boolean inMenu = menuWidgets.contains(getFocused()), inDrawer = drawerWidgets.contains(getFocused());
		super.rebuildWidgets();
		boolean takesFocus = panelTakesFocus;
		panelTakesFocus = false;
		List<AbstractWidget> panel = menuOpen ? menuWidgets : computeOpen ? drawerWidgets : List.of();
		if (takesFocus && !panel.isEmpty()) {
			panel.stream().filter(widget -> widget.active && McClientCompat.visible(widget)).findFirst().ifPresent(this::setInitialFocus);
			return;
		}
		AbstractWidget opener = inMenu && !menuOpen ? menuButton : inDrawer && !computeOpen ? computePill : null;
		if (page == Page.OVERVIEW && opener != null) {
			setInitialFocus(opener);
			return;
		}
		if (focusKey.isBlank()) return;
		children().stream()
				.filter(AbstractWidget.class::isInstance)
				.map(AbstractWidget.class::cast)
				.filter(widget -> ConsoleFocusIdentity.of(widget).equals(focusKey))
				.findFirst()
				.ifPresent(this::setInitialFocus);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		// Keeps the selected agent's live view coming while the screen is open.
		dev.agaminggod.mineagen.client.control.LiveAgentWindows.watch();
		// Every agent, so switching back does not show a duration it never watched.
		if (snapshot != null) STATE_CLOCK.observe(snapshot.agents(), System.currentTimeMillis());
		AgentControlLayout layout = layout();
		graphics.fill(0, 0, width, height, BACKDROP);
		if (page == Page.OVERVIEW) {
			AgentControlLayout.Bounds frame = MissionBoardLayout.calculate(width, height).frame();
			ConsoleDraw.frame(graphics, frame.left(), frame.top(), frame.width(), frame.height());
		} else {
			ConsoleDraw.frame(graphics, layout.panelLeft(), layout.panelTop(), layout.panelWidth(), layout.panelBottom() - layout.panelTop());
			renderShell(graphics);
			renderBanner(graphics);
			renderHeader(graphics);
		}
		renderInputSurfaces(graphics);
		switch (page) {
			case OVERVIEW -> renderBoard(graphics);
			case ROSTER -> renderOverview(graphics);
			case CREATE -> renderCreate(graphics);
			case KEYS -> renderKeys(graphics);
			case TASK -> renderTask(graphics);
			case MANAGE -> renderManage(graphics);
			case REMOVE_CONFIRM -> renderRemoveConfirm(graphics);
		}
		for (FormLabel label : formLabels) {
			ConsoleText.text(graphics, font, label.text(), label.x(), label.y(), MUTED);
		}
		if (rosterGrid != null) rosterGrid.extractRenderState(graphics);
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
		if (page == Page.OVERVIEW) {
			renderBoardMessage(graphics);
			renderDrawer(graphics, mouseX, mouseY, partialTick);
			renderMenu(graphics, mouseX, mouseY, partialTick);
		}
		if (modelDropdown != null) modelDropdown.renderPopup(graphics, mouseX, mouseY);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
		if (modelDropdown != null && modelDropdown.popupClick(event)) return true;
		if (page == Page.OVERVIEW && menuOpen && board != null && !inside(board.menu(), event.x(), event.y())
				&& (menuButton == null || !menuButton.isMouseOver(event.x(), event.y()))) {
			menuOpen = false;
			rebuildWidgets();
			return true;
		}
		if (page == Page.OVERVIEW && computeOpen && board != null && !inside(board.layout().drawer(), event.x(), event.y())
				&& (computePill == null || !computePill.isMouseOver(event.x(), event.y()))) {
			computeOpen = false;
			rebuildWidgets();
			return true;
		}
		inputRebuild.enter();
		try {
			return super.mouseClicked(event, doubled);
		} finally {
			if (inputRebuild.exit()) rebuildWidgets();
		}
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
		if (modelDropdown != null && modelDropdown.popupScroll(verticalAmount)) return true;
		if (page == Page.CREATE && createScrollMaximum > 0 && verticalAmount != 0) {
			createScroll = Math.clamp(createScroll - (int) Math.signum(verticalAmount) * 24, 0, createScrollMaximum);
			rebuildWidgets();
			return true;
		}
		if (page == Page.OVERVIEW && board != null && boardScrolled(mouseX, mouseY, verticalAmount)) return true;
		if (page == Page.ROSTER && rosterGrid != null
				&& rosterGrid.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount)) {
			rebuildWidgets();
			return true;
		}
		return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (event.key() == InputConstants.KEY_TAB && page == Page.CREATE && createScrollMaximum > 0) {
			return tabThroughScrolledForm(event.hasShiftDown() ? -1 : 1);
		}
		if (event.key() == InputConstants.KEY_TAB && page == Page.OVERVIEW && computeOpen && tabThroughDrawer(event.hasShiftDown() ? -1 : 1)) return true;
		if (heldKey.ignores(event.key())) return true;
		boolean menu = menuOpen, drawer = computeOpen, question = consentPending, inDrawer = drawerWidgets.contains(getFocused());
		boolean handled;
		inputRebuild.enter();
		try {
			handled = dispatchKey(event);
		} finally {
			if (menu != menuOpen || drawer != computeOpen || question != consentPending) heldKey.changedPanel(event.key());
			if (inputRebuild.exit()) rebuildWidgets();
		}
		if (event.key() == InputConstants.KEY_TAB && page == Page.OVERVIEW && computeOpen && !inDrawer && drawerWidgets.contains(getFocused())) {
			enterDrawer(event.hasShiftDown());
		}
		return handled;
	}

	/** A key held down that opened, closed or changed a panel must not press the button it lands on, such as "Switch to boat". */
	static final class HeldKey {
		private static final int NONE = Integer.MIN_VALUE;
		private int key = NONE;

		boolean ignores(int pressed) { return pressed == key; }

		void changedPanel(int pressed) { key = pressed; }

		void released(int released) { if (released == key) key = NONE; }
	}

	@Override
	public boolean keyReleased(KeyEvent event) {
		heldKey.released(event.key());
		return super.keyReleased(event);
	}

	private boolean dispatchKey(KeyEvent event) {
		if (event.key() == InputConstants.KEY_ESCAPE) {
			if (modelDropdown != null && modelDropdown.isOpen()) {
				modelDropdown.close();
				return true;
			}
			if (page == Page.OVERVIEW && menuOpen) {
				menuOpen = false;
				rebuildWidgets();
				return true;
			}
			if (page == Page.OVERVIEW && computeOpen) {
				computeOpen = false;
				rebuildWidgets();
				return true;
			}
			if (page == Page.OVERVIEW) return super.keyPressed(event);
			navigateBack();
			return true;
		}
		return super.keyPressed(event);
	}

	private void navigateBack() {
		if (page == Page.REMOVE_CONFIRM) {
			show(Page.MANAGE);
			return;
		}
		if (page == Page.KEYS) {
			show(keysReturn);
			return;
		}
		show(Page.OVERVIEW);
	}


	@Override
	public void onClose() {
		clearKeyDraft();
		if (minecraft != null && parent != null) dev.agaminggod.mineagen.client.compat.McClientCompat.setScreen(minecraft, parent);
		else super.onClose();
	}

	private void initOverview() {
		AgentControlLayout layout = layout();
		boolean filtersVisible = filtersVisible();
		int top = bodyTop();
		addRosterFilters(layout.canvasLeft(), top, layout.canvasWidth());
		if (layout.splitWorkspace()) {
			addRosterGrid(overviewRosterBounds(layout, filtersVisible));
			addOverviewActions(layout.contextLeft(), top, layout.contextWidth());
			addOverviewFooter();
		} else {
			int shown = rosterState.page(1).totalFiltered();
			overviewNow = overviewNowBounds(layout, filtersVisible, shown);
			addRosterGrid(overviewRosterBounds(layout, filtersVisible, shown));
			addCompactOverviewActions(layout.contentLeft(), layout.footerY(), layout.contentWidth());
		}
	}

	// ---- First page: tabs, window, hearts and hotbar, plan and activity, task row ----

	/** Tests and the local preview harness swap these. */
	static java.util.function.Supplier<BoatAccount.Status> boatStatusSource = AgentControlClient::boatStatus;
	static java.util.function.Supplier<BoatAccount.Settings> boatSettingsSource = AgentControlClient::boatSettings;
	static java.util.function.Predicate<String> boatActionSink = AgentControlClient::sendBoatAction;
	/** The boat status is a file read; every half second is plenty. */
	private static final int BOAT_POLL_TICKS = 10;
	/** How long a just-sent Runs on choice shows before the settings file is trusted again. */
	private static final long RUNS_ON_PENDING_MS = 8_000L;

	/** {@code idle} and {@code dead} are what the widgets were built for; a change of either rebuilds. */
	private record Board(MissionBoardLayout layout, AgentControlLayout.Bounds railView, Rail rail, int railScrollMaximum,
			AgentControlLayout.Bounds menu, List<String> menuLines, int buttonsLeft, boolean idle, boolean dead) {
	}

	/** 11px lines and a 3px title gap so title, detail and spec read as separate lines. */
	private static final int MACHINE_LINE = 11;
	private static final int MACHINE_TITLE_GAP = 3;

	/** Placed once per build so drawing and widgets read the same numbers; absent parts are -1. */
	record Rail(int left, int width, int top, int consentY, List<String> consentLines, int machineY, int machineHeight,
			BoatPanelPresentation.Machine machine, List<String> head, int titleLines, int costY, int progressY, int errorY, List<String> errors,
			int actionY, int providersY, List<BoatPanelPresentation.ProviderRow> providers, int bottom) {
		int switchY() {
			return top + LABEL_HEIGHT - 2;
		}
	}

	private Page keysReturn = Page.CREATE;
	private BoatAccount.Status boatStatus;
	private BoatAccount.Settings boatSettings = new BoatAccount.Settings(false, false);
	private boolean boatRead;
	private int boatPollCountdown;
	private Boolean runsOnPending;
	private long runsOnPendingAt;
	private boolean consentPending;
	private AgentBody body;
	private BoardLiveView liveView;
	private final BoardRoad road = new BoardRoad();
	private BoardNews news = BoardNews.NONE;
	/** The compute drawer scrolls on its own when its rows are taller than it. */
	private int railScroll;
	/** Open from the header pill; Escape or a click outside closes it. */
	private boolean computeOpen;
	// A new machine error opens the drawer at the next rebuild, so it never shows stale rows.
	private boolean computeOpenPending;
	private ComputePill computePill;
	private final List<AbstractWidget> drawerWidgets = new ArrayList<>();
	/** Behind the "..." button: details and the actions a player needs less often. */
	private boolean menuOpen;
	private final HeldKey heldKey = new HeldKey();
	private ConsoleButton menuButton;
	private final List<AbstractWidget> menuWidgets = new ArrayList<>();
	/** The menu or drawer was opened by keyboard: the next rebuild moves focus into it. */
	private boolean panelTakesFocus;
	private ConsoleEditBox taskInput;
	private ConsoleButton laterButton;
	private ConsoleButton sendButton;
	/** Comes back into the box when the server refuses it. */
	private String sentPrompt = "";
	private Board board;

	static String tr(String key, Object... args) {
		return Component.translatable(key, args).getString();
	}

	private void readBoat() {
		boatRead = true;
		try {
			boatStatus = boatStatusSource.get();
		} catch (RuntimeException failure) {
			boatStatus = null;
		}
		try {
			BoatAccount.Settings read = boatSettingsSource.get();
			boatSettings = read == null ? new BoatAccount.Settings(false, false) : read;
		} catch (RuntimeException failure) {
			boatSettings = new BoatAccount.Settings(false, false);
		}
	}

	/** A change of phase, sign-in, error or setting rebuilds the rail. */
	private void pollBoard() {
		if (page != Page.OVERVIEW) return;
		if (boatRead && --boatPollCountdown > 0) return;
		boatPollCountdown = BOAT_POLL_TICKS;
		BoatAccount.Status before = boatStatus;
		BoatAccount.Settings settingsBefore = boatSettings;
		readBoat();
		if (runsOnPending != null && (runsOnPending == boatSettings.runsOnBoat()
				|| System.currentTimeMillis() - runsOnPendingAt > RUNS_ON_PENDING_MS)) {
			runsOnPending = null;
			widgetRefreshPending = true;
		}
		if (boatShapeChanged(before, boatStatus) || !settingsBefore.equals(boatSettings)) widgetRefreshPending = true;
		if (newError(before, boatStatus)) {
			computeOpenPending = true;
			widgetRefreshPending = true;
		}
		AgentControlAgent shown = selectedAgent();
		body = AgentBody.read(minecraft, shown);
		if (shown != null) road.read(minecraft, shown);
	}

	/** True for an error the machine did not have before; the drawer opens once to show it. */
	static boolean newError(BoatAccount.Status before, BoatAccount.Status after) {
		boolean had = before != null && before.error() != null && !before.error().isBlank();
		boolean has = after != null && after.error() != null && !after.error().isBlank();
		return has && (!had || !Objects.equals(before.error(), after.error()));
	}

	/** Only a layout change rebuilds; the ticking cost redraws in place. */
	static boolean boatShapeChanged(BoatAccount.Status before, BoatAccount.Status after) {
		if (before == null || after == null) return before != after;
		return !Objects.equals(before.phase(), after.phase()) || before.signedIn() != after.signedIn()
				|| !Objects.equals(before.via(), after.via()) || !Objects.equals(before.error(), after.error());
	}

	private boolean shownRunsOnBoat() {
		return runsOnPending != null ? runsOnPending : boatSettings.runsOnBoat();
	}

	private void initBoard() {
		// A question the player closed is not agreed to: it must be asked again.
		if (!computeOpen) consentPending = false;
		if (!boatRead) readBoat();
		drawerWidgets.clear();
		menuWidgets.clear();
		menuButton = null;
		MissionBoardLayout layout = MissionBoardLayout.calculate(width, height, builtBannerInset);
		AgentControlAgent agent = selectedAgent();
		if (body == null) body = AgentBody.read(minecraft, agent);
		List<AgentControlAgent> agents = snapshot == null ? List.of() : snapshot.agents();

		// The compute drawer comes first, so an open drawer takes clicks first.
		AgentControlLayout.Bounds frameBounds = layout.frame();
		int tabsLeft = frameBounds.left() + 6;
		int facesRoom = agents.isEmpty() ? BoardTabs.PLUS : BoardTabs.FACE * 2 + BoardTabs.MORE + BoardTabs.PLUS + 60;
		computePill = new ComputePill(font, frameBounds.right(), frameBounds.top() - 18, 16,
				Math.max(0, frameBounds.width() - 6 - Math.max(facesRoom, tabsWidth(agents))), this::pillLook, () -> computeOpen, () -> {
			computeOpen = !computeOpen;
			menuOpen = false;
			panelTakesFocus = computeOpen && minecraft.getLastInputType().isKeyboard();
			railScroll = 0;
			rebuildWidgets();
		});
		computePill.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("screen.mineagen.board.compute_hint")));
		AgentControlLayout.Bounds drawer = layout.drawer();
		AgentControlLayout.Bounds railView = new AgentControlLayout.Bounds(drawer.left(), Math.min(drawer.bottom(), drawer.top() + DRAWER_HEADER),
				drawer.right(), Math.max(Math.min(drawer.bottom(), drawer.top() + DRAWER_HEADER), drawer.bottom() - 6));
		int railWidth = Math.max(40, drawer.width() - DRAWER_PAD * 2);
		int railScrollMaximum = Math.max(0, buildRail(0, 0, railWidth).bottom() + 16 - railView.height());
		railScroll = Math.clamp(railScroll, 0, railScrollMaximum);
		Rail rail = buildRail(drawer.left() + DRAWER_PAD, railView.top() + 2 - railScroll, railWidth);
		if (computeOpen) {
			addRailWidgets(rail);
			for (AbstractWidget widget : drawerWidgets) McClientCompat.setVisible(widget, widget.getY() >= railView.top() && widget.getBottom() <= railView.bottom());
		}
		addTabs(agents, tabsLeft, computePill.getX() - 6, frameBounds.top());
		addRenderableWidget(computePill);

		int underStart = children().size();
		BoardLiveView.Frame frame = agent == null ? null : frame(agent, layout.who().right());
		boolean idle = frame != null && BoardLiveView.idle(frame);
		int buttonsLeft = layout.who().right();
		AgentControlLayout.Bounds menu = new AgentControlLayout.Bounds(0, 0, 0, 0);
		List<String> menuLines = List.of();
		if (agent == null) menuOpen = false;
		if (agent != null) {
			buttonsLeft = addMainButtons(agent, layout.who());
			menuLines = new ArrayList<>(menuLines(agent));
			while (menuOpen && menuLines.size() < menuRows) menuLines.add("");
			menuRows = menuOpen ? menuLines.size() : 0;
			menu = menuBounds(layout, menuLines);
			if (menuOpen) addMenu(menu, menuLines.size());
		}
		if (idle) addIdeas(layout.lower());
		if (agents.isEmpty() && snapshot != null) {
			String label = tr("screen.mineagen.board.create_first");
			int w = ConsoleButton.fittedWidth(font, label, true);
			ConsoleButton first = primaryButton(label, (layout.window().left() + layout.window().right() - w) / 2, emptyStateTop(layout) + 63
					+ 11 * emptyDetail(firstStep(), layout.window().width()).size(), w,
					MissionBoardLayout.ROW, () -> show(Page.CREATE)).withIcon(PixelMark.PLUS);
			first.active = canControl();
			addRenderableWidget(first);
		}
		addTaskRow(layout.taskRow(), agent);
		// What lies under an open drawer or menu neither draws over it nor takes its clicks.
		for (int index = underStart; index < children().size(); index++) {
			if (menuWidgets.contains(children().get(index))) continue;
			if (children().get(index) instanceof AbstractWidget widget
					&& (computeOpen && overlaps(widget, drawer) || menuOpen && overlaps(widget, menu))) McClientCompat.setVisible(widget, false);
		}
		if (computeOpen) for (var child : children()) {
			if (child instanceof ConsoleButton button && !drawerWidgets.contains(button) && overlaps(button, drawer)) McClientCompat.setVisible(button, false);
		}
		board = new Board(layout, railView, rail, railScrollMaximum, menu, menuLines, buttonsLeft, idle, frame != null && frame.dead());
	}

	private int tabsWidth(List<AgentControlAgent> agents) {
		if (agents.size() > 5) return 0;
		int width = BoardTabs.PLUS + 6;
		for (AgentControlAgent agent : agents) width += ConsoleText.width(font, agent.displayName()) + BoardTabs.NAME_EXTRA + BoardTabs.GAP;
		return width;
	}

	private void addTabs(List<AgentControlAgent> agents, int left, int right, int frameTop) {
		int selected = -1;
		List<Integer> names = new ArrayList<>(agents.size());
		for (int index = 0; index < agents.size(); index++) {
			names.add(ConsoleText.width(font, agents.get(index).displayName()));
			if (agents.get(index).agentId().equals(managementSelection.selectedAgentId())) selected = index;
		}
		BoardTabs tabs = BoardTabs.calculate(names, selected, left, right);
		for (BoardTabs.Tab tab : tabs.tabs()) {
			AgentControlAgent agent = agents.get(tab.index());
			boolean chosen = tab.index() == selected;
			String state = BoardState.of(agent, null, -1L).word();
			addRenderableWidget(new BoardTab(font, tab.x(), frameTop, tab.width(),
					dev.agaminggod.mineagen.client.render.AgentPlayerSkins.textureFor(
							AgentVisualIdentity.resolve(agent.provider(), agent.model(), agent.skinVariant())),
					agentMark(agent), tab.named() ? agent.displayName() : "", chosen, agent.displayName() + ", " + state, agent.agentId(), () -> {
						selectAgent(agent.agentId());
						menuOpen = false;
						body = AgentBody.read(minecraft, selectedAgent());
						rebuildWidgets();
					}, () -> {
						selectAgent(agent.agentId());
						show(Page.MANAGE);
					}));
		}
		if (tabs.hidden() > 0) {
			addRenderableWidget(new BoardTab(font, tabs.moreX(), frameTop, BoardTabs.MORE, null, null, "+" + tabs.hidden(), false,
					tr("screen.mineagen.board.all_agents"), "more", () -> show(Page.ROSTER), null));
		}
		BoardTab create = new BoardTab(font, tabs.plusX(), frameTop, BoardTabs.PLUS, null, BoardTab.plus(), "", false,
				tr("screen.mineagen.board.new_agent"), "new", () -> show(Page.CREATE), null);
		create.active = canControl();
		addRenderableWidget(create);
	}

	private static ConsoleDraw.StateMark agentMark(AgentControlAgent agent) {
		return BoardState.of(agent, null, -1L).mark();
	}

	static final int DRAWER_HEADER = 34;
	static final int DRAWER_PAD = 12;

	private <T extends AbstractWidget> T addDrawer(T widget) {
		drawerWidgets.add(widget);
		addWidget(widget);
		return widget;
	}

	private static boolean overlaps(AbstractWidget widget, AgentControlLayout.Bounds bounds) {
		return widget.getRight() > bounds.left() && widget.getX() < bounds.right()
				&& widget.getBottom() > bounds.top() && widget.getY() < bounds.bottom();
	}

	/** Read each frame so the cost ticks without a rebuild. */
	private ComputePill.Look pillLook() {
		BoatPanelPresentation.Pill pill = BoatPanelPresentation.pill(boatStatus, boatSettings,
				BoatPanelPresentation.providerRows(AgentControlCatalog.providerRows(), boatStatus));
		String text = pill.arg().isEmpty() ? tr(pill.key()) : tr(pill.key(), pill.arg());
		boolean here = pill.key().equals("screen.mineagen.boat.pill_local");
		return new ComputePill.Look(here ? tr("screen.mineagen.board.runs_here") : text, text,
				pill.tone() == BoatPanelPresentation.Tone.MUTED ? ConsoleTheme.BOAT : boatToneColor(pill.tone()), pill.attention());
	}

	private BoardLiveView.Frame frame(AgentControlAgent agent, int buttonsLeft) {
		news = news.next(dev.agaminggod.mineagen.client.control.LiveAgentWindows.liveView(agent));
		long stateMs = stateMs(agent);
		var attention = AgentNowCard.rows(agent, stateMs, news.now()).stream()
				.filter(row -> row.kind() == AgentNowCard.Kind.WARNING || row.kind() == AgentNowCard.Kind.ERROR)
				.findFirst();
		return new BoardLiveView.Frame(agent, body, news, BoardState.of(agent, news, stateMs),
				attention.map(row -> row.label() + ": " + row.text()).orElse(""),
				attention.map(row -> ConsoleTheme.stateColor(row.tone())).orElse(ConsoleTheme.WARNING), buttonsLeft, road.stops(agent, news));
	}

	/** What the bot can do next, one at a time, and "..." for the rest; returns where they start. */
	private int addMainButtons(AgentControlAgent agent, AgentControlLayout.Bounds who) {
		int y = who.top() + 9;
		int x = who.right() - MissionBoardLayout.ROW;
		menuButton = consoleButton(Component.literal("..."), x, y, MissionBoardLayout.ROW, MissionBoardLayout.ROW, false, () -> {
			menuOpen = !menuOpen;
			computeOpen = false;
			panelTakesFocus = menuOpen && minecraft.getLastInputType().isKeyboard();
			rebuildWidgets();
		});
		menuButton.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.translatable("screen.mineagen.board.menu")));
		String operation = AgentControlActions.supports(agent, "respawn") ? "respawn"
				: !AgentControlActions.supports(agent, "stop") && AgentControlActions.supports(agent, "resume") ? "resume" : "stop";
		String label = tr("screen.mineagen." + operation);
		int w = ConsoleButton.fittedWidth(font, label, false);
		x -= 3 + w;
		ConsoleButton main = consoleButton(Component.literal(label), x, y, w, MissionBoardLayout.ROW, false, () -> submitBoardOperation(operation));
		main.active = canControl() && AgentControlActions.supports(agent, operation) && (!operation.equals("resume") || canUseAutomation());
		String takeLabel = tr("screen.mineagen.board.take_over"), watchLabel = tr("screen.mineagen.board.watch");
		int takeWidth = ConsoleButton.fittedWidth(font, takeLabel, false), watchWidth = ConsoleButton.fittedWidth(font, watchLabel, false);
		viewsInMenu = !BoardLiveView.leavesHotbar(who, x - 6 - takeWidth - watchWidth);
		if (!viewsInMenu) {
			x -= 3 + takeWidth;
			ConsoleButton take = viewButton(takeLabel, "takeover", x, y, takeWidth);
			x -= 3 + watchWidth;
			addRenderableWidget(viewButton(watchLabel, "spectate", x, y, watchWidth));
			addRenderableWidget(take);
		}
		addRenderableWidget(main);
		addRenderableWidget(menuButton);
		return x;
	}

	/** Watch and Take over are in the "..." menu, because beside the others they would push the hotbar out. */
	private boolean viewsInMenu;

	private ConsoleButton viewButton(String label, String operation, int x, int y, int width) {
		ConsoleButton button = consoleButton(Component.literal(label), x, y, width, MissionBoardLayout.ROW, false, () -> enterView(operation));
		button.active = canControl();
		return button;
	}

	/** The same command a player can type; the server answers in chat, so the screen makes way for the view. */
	private void enterView(String operation) {
		AgentControlAgent agent = selectedAgent();
		if (agent == null || minecraft.getConnection() == null) return;
		minecraft.getConnection().sendCommand(AgentControlCommandBuilder.agent(operation, agent.agentId()));
		clearKeyDraft();
		// Not onClose: the screen it was opened from would cover the view.
		dev.agaminggod.mineagen.client.compat.McClientCompat.setScreen(minecraft, null);
	}

	private static final int MENU_LINE = 11;
	private static final int MENU_PAD = 9;
	private static final int MENU_TASK = 220;

	private List<String> menuLines(AgentControlAgent agent) {
		List<String> lines = new ArrayList<>();
		lines.add(AgentControlPresentation.profileLabel(agent));
		if (!agent.currentGoal().isBlank()) lines.addAll(menuTask(agent.currentGoal()));
		if (body != null) {
			String place = tr("screen.mineagen.board.coords", body.x(), body.y(), body.z());
			String dimension = body.dimensionLabel();
			lines.add(dimension.isEmpty() ? place : place + "  " + dimension);
			BoardLiveView.Event doing = news.doing();
			if (doing != null && !doing.spot().isEmpty()
					&& AgentControlPresentation.stateCue(agent.state()) == AgentControlPresentation.StateCue.WORKING) {
				lines.add(tr("screen.mineagen.board.going", doing.spot()));
			}
			String level = body.level() > 0 ? tr("screen.mineagen.board.level", body.level()) : "";
			String armor = body.armor() > 0 ? tr("screen.mineagen.board.armor", body.armor()) : "";
			if (!level.isEmpty() || !armor.isEmpty()) lines.add((level + "  " + armor).strip());
		}
		long stateMs = stateMs(agent);
		if (stateMs >= 0) lines.add(tr("screen.mineagen.board.in_state", ago(stateMs)));
		String usage = BoardLiveView.usage(dev.agaminggod.mineagen.client.control.LiveAgentWindows.liveView(agent));
		if (!usage.isEmpty()) lines.add(tr("screen.mineagen.board.tokens", usage));
		return List.copyOf(lines);
	}

	/** The most lines the open menu has had: it never shrinks, so its buttons stay under the mouse. */
	private int menuRows;
	private String menuTaskOf = "";
	private List<String> menuTask = List.of();

	/** The whole task as far as three lines go, or one on a very low screen; wrapped once. */
	private List<String> menuTask(String goal) {
		int most = height < 230 ? 1 : 3;
		if (!(most + goal).equals(menuTaskOf)) {
			menuTaskOf = most + goal;
			String text = goal.length() > 400 ? goal.substring(0, 400) : goal;
			menuTask = List.copyOf(capBannerLines(wrap(tr("screen.mineagen.board.task", text), MENU_TASK), most, MENU_TASK, value -> ConsoleText.width(font, value)));
		}
		return menuTask;
	}

	/** Under the "..." button, moved up as far as it must to stay inside the frame. */
	private AgentControlLayout.Bounds menuBounds(MissionBoardLayout layout, List<String> lines) {
		int widest = Math.max(120, 2 * ConsoleButton.fittedWidth(font, tr("screen.mineagen.board.all_agents"), false) + 3);
		for (String line : lines) widest = Math.max(widest, ConsoleText.width(font, line));
		int w = Math.min(layout.who().width(), widest + MENU_PAD * 2);
		int h = MENU_PAD * 2 + lines.size() * MENU_LINE + 3 + MissionBoardLayout.ROW + (viewsInMenu ? MissionBoardLayout.ROW + 3 : 0);
		int right = layout.who().right();
		int top = Math.max(layout.shell().panelTop(), Math.min(layout.who().top() + 9 + MissionBoardLayout.ROW + 2, layout.frame().bottom() - 4 - h));
		return new AgentControlLayout.Bounds(right - w, top, right, top + h);
	}

	private void addMenu(AgentControlLayout.Bounds menu, int lines) {
		int y = menu.top() + MENU_PAD + lines * MENU_LINE + 3;
		int left = menu.left() + MENU_PAD, w = (menu.width() - MENU_PAD * 2 - 3) / 2;
		List<ConsoleButton> buttons = new ArrayList<>();
		if (viewsInMenu) {
			buttons.add(viewButton(tr("screen.mineagen.board.watch"), "spectate", left, y, w));
			buttons.add(viewButton(tr("screen.mineagen.board.take_over"), "takeover", menu.right() - MENU_PAD - w, y, w));
			y += MissionBoardLayout.ROW + 3;
		}
		ConsoleButton manage = consoleButton(Component.translatable("screen.mineagen.board.manage"), left, y, w, MissionBoardLayout.ROW, false,
				() -> show(Page.MANAGE));
		manage.active = canControl();
		ConsoleButton all = consoleButton(Component.translatable("screen.mineagen.board.all_agents"), menu.right() - MENU_PAD - w, y, w,
				MissionBoardLayout.ROW, false, () -> show(Page.ROSTER));
		buttons.addAll(List.of(manage, all));
		for (ConsoleButton button : buttons) {
			menuWidgets.add(button);
			addWidget(button);
		}
	}

	private void renderMenu(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		Board current = board;
		AgentControlAgent agent = selectedAgent();
		if (current == null || agent == null || !menuOpen || menuWidgets.isEmpty()) return;
		List<String> lines = menuLines(agent);
		// Above the bot's body and hotbar items, which draw in their own pass.
		graphics.nextStratum();
		AgentControlLayout.Bounds menu = current.menu();
		ConsoleDraw.frame(graphics, menu.left(), menu.top(), menu.width(), menu.height());
		int y = menu.top() + MENU_PAD;
		int room = menu.width() - MENU_PAD * 2;
		// Fresh every frame; the menu grows at the next tick.
		if (lines.size() > current.menuLines().size()) widgetRefreshPending = true;
		for (String line : lines.subList(0, Math.min(lines.size(), current.menuLines().size()))) {
			if (ConsoleText.width(font, line) > room && menu.width() < current.layout().who().width()) widgetRefreshPending = true;
			ConsoleText.text(graphics, font, ConsoleText.fit(font, line, room), menu.left() + MENU_PAD, y, MUTED);
			y += MENU_LINE;
		}
		for (AbstractWidget widget : menuWidgets) McClientCompat.draw(widget, graphics, mouseX, mouseY, partialTick);
	}

	/** Three task ideas for an idle bot; a click fills the task box. */
	private void addIdeas(AgentControlLayout.Bounds lower) {
		int x = lower.left();
		int y = BoardLiveView.ideasTop(lower);
		for (String key : List.of("screen.mineagen.board.idea.wood", "screen.mineagen.board.idea.iron", "screen.mineagen.board.idea.beat")) {
			String label = tr(key);
			int w = Math.min(lower.width(), ConsoleButton.fittedWidth(font, label, false));
			if (x > lower.left() && x + w > lower.right()) {
				x = lower.left();
				y += MissionBoardLayout.ROW + 3;
			}
			if (y + MissionBoardLayout.ROW > lower.bottom()) break;
			ConsoleButton idea = consoleButton(Component.literal(label), x, y, w, MissionBoardLayout.ROW, false, () -> {
				prompt = label;
				if (taskInput != null) {
					taskInput.setValue(label);
					setFocused(taskInput);
				}
			});
			idea.active = canUseAutomation();
			addRenderableWidget(idea);
			x += w + 3;
		}
	}

	private static int emptyStateTop(MissionBoardLayout layout) {
		int top = layout.window().top(), bottom = layout.lower().bottom();
		return top + Math.max(0, (bottom - top) / 2 - 52);
	}

	/** Later puts a task behind the one under way; Send starts it now, or steers the one under way. */
	private void addTaskRow(AgentControlLayout.Bounds row, AgentControlAgent agent) {
		String send = tr("screen.mineagen.board.send"), later = tr("screen.mineagen.board.later");
		int sendWidth = ConsoleButton.fittedWidth(font, send, false) + 8, laterWidth = ConsoleButton.fittedWidth(font, later, false);
		int boxWidth = Math.max(40, row.width() - sendWidth - laterWidth - 3 - 8);
		taskInput = new ConsoleEditBox(font, row.left(), row.top(), boxWidth, MissionBoardLayout.ROW,
				Component.translatable("screen.mineagen.prompt"), agent == null
						? Component.translatable("screen.mineagen.board.task_hint_none")
						: Component.translatable("screen.mineagen.board.task_hint", agent.displayName()), "board-task");
		taskInput.setMaxLength(AgentConstants.MAX_PROMPT_LENGTH);
		taskInput.setValue(prompt);
		taskInput.setResponder(value -> prompt = value);
		// Send and Later show that nothing can be sent now; a started text may still be finished.
		taskInput.setEditable(agent != null && (canUseAutomation() || !prompt.isEmpty()));
		addRenderableWidget(taskInput);
		ConsoleButton queue = consoleButton(later, row.left() + boxWidth + 8, row.top(), laterWidth, MissionBoardLayout.ROW, false,
				() -> submitBoardPrompt("queue"));
		addRenderableWidget(queue);
		ConsoleButton go = primaryButton(send, row.left() + boxWidth + 8 + laterWidth + 3, row.top(), sendWidth, MissionBoardLayout.ROW,
				() -> submitBoardPrompt(sendOperation(selectedAgent())));
		addRenderableWidget(go);
		laterButton = queue;
		sendButton = go;
		updateTaskButtons();
	}

	/** Also between rebuilds, which wait while the task box has focus. */
	private void updateTaskButtons() {
		if (page != Page.OVERVIEW || sendButton == null) return;
		AgentControlAgent agent = selectedAgent();
		boolean ready = agent != null && canUseAutomation();
		laterButton.active = ready && AgentControlActions.supports(agent, "queue");
		sendButton.active = ready && AgentControlActions.supports(agent, sendOperation(agent));
	}

	/** A bot never takes both: it starts a task when it has none, and is steered while it has one. */
	static String sendOperation(AgentControlAgent agent) {
		return agent == null || AgentControlActions.supports(agent, "start") ? "start" : "steer";
	}

	/** Measured with top 0 first so a folded column knows how far it scrolls. */
	private Rail buildRail(int left, int top, int width) {
		int inner = Math.max(24, width);
		int y = top + LABEL_HEIGHT - 2 + MissionBoardLayout.ROW + 8;
		int consentY = -1;
		List<String> consent = List.of();
		if (consentPending) {
			consentY = y;
			consent = wrap(tr(BoatPanelPresentation.CONSENT_KEY), width - 10);
			y += consent.size() * 10 + 4 + MissionBoardLayout.ROW + 8;
		}
		BoatPanelPresentation.Machine machine = BoatPanelPresentation.machine(boatStatus, boatSettings);
		List<String> head = new ArrayList<>(wrap(tr(machine.titleKey()), inner));
		int titleLines = head.size();
		if (!machine.detailKey().isEmpty()) head.addAll(wrap(tr(machine.detailKey()), inner));
		if (machine.specShown()) head.addAll(wrap(tr("screen.mineagen.boat.spec", BoatAccount.MACHINE_SIZE, perHour()), inner));
		int machineY = y;
		int height = 6 + head.size() * MACHINE_LINE + (head.size() > titleLines ? MACHINE_TITLE_GAP : 0);
		int costY = -1, progressY = -1, errorY = -1, actionY = -1;
		if (machine.costShown()) {
			costY = machineY + height + 2;
			height += 2 + MACHINE_LINE;
		}
		if (machine.progress()) {
			progressY = machineY + height + 2;
			height += 8;
		}
		List<String> errors = machine.error() == null ? List.of()
				: capBannerLines(wrap(tr("screen.mineagen.boat.error", machine.error()), inner), 2, inner, value -> ConsoleText.width(font, value));
		if (!errors.isEmpty()) {
			errorY = machineY + height;
			height += errors.size() * 10;
		}
		if (machine.action() != BoatPanelPresentation.Action.NONE) {
			actionY = machineY + height + 4;
			height += 4 + 18;
		}
		height += 6;
		y = machineY + height + 8;
		int providersY = y;
		// Boat signs in in the machine section above, so skip its provider row.
		List<BoatPanelPresentation.ProviderRow> providers = BoatPanelPresentation.providerRows(AgentControlCatalog.providerRows(), boatStatus)
				.stream().filter(row -> !"boat".equals(row.id())).toList();
		y += 12 + providers.size() * 22 - 2;
		return new Rail(left, width, top, consentY, consent, machineY, height, machine, List.copyOf(head), titleLines,
				costY, progressY, errorY, errors, actionY, providersY, providers, y);
	}

	private List<String> wrap(String text, int width) {
		return AgentControlResult.wrap(text, Math.max(8, width), value -> ConsoleText.width(font, value));
	}

	private static String perHour() {
		return tr("screen.mineagen.boat.per_hour", BoatPanelPresentation.dollars(BoatAccount.DOLLARS_PER_HOUR));
	}

	private void addRailWidgets(Rail rail) {
		boolean host = boatStatus != null && serverCanControl();
		String notHost = boatStatus != null ? lookOnly() : tr("screen.mineagen.boat.local_only");
		ConsoleSegmented<String> runsOn = new ConsoleSegmented<>(font, rail.left(), rail.switchY(), rail.width(), MissionBoardLayout.ROW,
				tr("screen.mineagen.board.runs_on"), List.of("local", "boat"), shownRunsOnBoat() ? "boat" : "local",
				value -> value.equals("boat") ? tr("screen.mineagen.board.boat") : tr("screen.mineagen.board.this_pc"), this::changeRunsOn);
		runsOn.active = host && !consentPending;
		if (!host) runsOn.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(notHost)));
		addDrawer(runsOn);
		if (rail.consentY() >= 0) {
			int y = rail.consentY() + rail.consentLines().size() * 10 + 4;
			int half = (rail.width() - GAP) / 2;
			addDrawer(primaryButton(tr("screen.mineagen.boat.consent_accept"), rail.left(), y, half, MissionBoardLayout.ROW,
					this::acceptBoatConsent));
			addDrawer(ghostButton(tr("screen.mineagen.boat.consent_cancel"), rail.left() + half + GAP, y,
					rail.width() - half - GAP, MissionBoardLayout.ROW, () -> {
						consentPending = false;
						rebuildWidgets();
					}));
		}
		BoatPanelPresentation.Machine machine = rail.machine();
		if (rail.actionY() >= 0) {
			String label = tr(machine.actionKey());
			int x = rail.left(), w = rail.width();
			ConsoleButton action = switch (machine.action()) {
				case STOP_MACHINE -> dangerButton(label, x, rail.actionY(), w, 18, () -> boatRailAction(machine.action().command(),
						tr("screen.mineagen.boat.stopping_sent")));
				case SIGN_OUT -> ghostButton(label, x - 6, rail.actionY(), ConsoleButton.fittedWidth(font, label, false), 18,
						() -> boatRailAction(machine.action().command(), tr("screen.mineagen.boat.signing_out")));
				default -> consoleButton(Component.literal(label), x, rail.actionY(), w, 18, false,
						() -> boatRailAction(machine.action().command(), tr("screen.mineagen.boat.opening", tr("screen.mineagen.provider.boat"))));
			};
			action.active = host;
			addDrawer(action);
		}
		String keys = tr("screen.mineagen.board.keys");
		int keysWidth = ConsoleButton.fittedWidth(font, keys, true);
		ConsoleButton keysLink = ghostButton(keys, rail.left() + rail.width() - keysWidth + 8, rail.providersY(), keysWidth, 12, () -> {
			keysReturn = Page.OVERVIEW;
			show(Page.KEYS);
		}).withIcon(PixelMark.KEY);
		addDrawer(keysLink);
		for (int index = 0; index < rail.providers().size(); index++) {
			BoatPanelPresentation.ProviderRow row = rail.providers().get(index);
			if (!row.signIn()) continue;
			int y = rail.providersY() + 12 + index * 22;
			String label = tr(row.signInKey());
			int nameRoom = providerNameLeft(row.id(), 0) + ConsoleText.width(font, tr(row.nameKey())) + 8;
			int w = Math.max(40, Math.min(ConsoleButton.fittedWidth(font, label, false), rail.width() - nameRoom));
			ConsoleButton signIn = consoleButton(Component.literal(label), rail.left() + rail.width() - w, y + 1, w, 18, false,
					() -> boatRailAction(row.signInAction(), tr("screen.mineagen.boat.opening", tr(row.nameKey()))));
			signIn.active = host;
			signIn.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(
					tr(row.statusKey()) + (host ? "" : ". " + notHost))));
			addDrawer(signIn);
		}
	}

	/** Switching to Boat always asks consent first, since Boat receives the model sign-in. */
	enum RunsOnStep { NOTHING, ASK_CONSENT, SIGN_IN_FIRST, HOST_ONLY, SWITCH_LOCAL }

	static RunsOnStep runsOnStep(String value, boolean shownBoat, BoatAccount.Status status) {
		if ("boat".equals(value)) {
			if (shownBoat) return RunsOnStep.NOTHING;
			if (status == null) return RunsOnStep.HOST_ONLY;
			return status.signedIn() ? RunsOnStep.ASK_CONSENT : RunsOnStep.SIGN_IN_FIRST;
		}
		return shownBoat ? RunsOnStep.SWITCH_LOCAL : RunsOnStep.NOTHING;
	}

	/** The switch is sent only if consent was taken. */
	static boolean sendSwitchToBoat(java.util.function.Predicate<String> sink) {
		return sink.test("consent:on") && sink.test("runs_on:boat");
	}

	private void changeRunsOn(String value) {
		RunsOnStep step = runsOnStep(value, shownRunsOnBoat(), boatStatus);
		consentPending = step == RunsOnStep.ASK_CONSENT;
		switch (step) {
			case SIGN_IN_FIRST -> setFeedback(tr("screen.mineagen.boat.sign_in_first"), true);
			case HOST_ONLY -> setFeedback(tr("screen.mineagen.boat.local_only"), true);
			case SWITCH_LOCAL -> {
				if (boatAction("runs_on:local")) {
					runsOnPending = false;
					runsOnPendingAt = System.currentTimeMillis();
					setFeedback(tr("screen.mineagen.boat.switching_local"), false);
				} else {
					setFeedback(tr("screen.mineagen.boat.local_only"), true);
				}
			}
			case NOTHING, ASK_CONSENT -> { }
		}
		rebuildWidgets();
	}

	private void acceptBoatConsent() {
		consentPending = false;
		if (sendSwitchToBoat(AgentControlScreen::boatAction)) {
			runsOnPending = true;
			runsOnPendingAt = System.currentTimeMillis();
			setFeedback(tr("screen.mineagen.boat.switching_boat"), false);
		} else {
			setFeedback(tr("screen.mineagen.boat.local_only"), true);
		}
		rebuildWidgets();
	}

	private void boatRailAction(String action, String pending) {
		if (boatAction(action)) setFeedback(pending, false);
		else setFeedback(tr("screen.mineagen.boat.local_only"), true);
		boatPollCountdown = 2;
		rebuildWidgets();
	}

	private static boolean boatAction(String action) {
		try {
			return boatActionSink.test(action);
		} catch (RuntimeException failure) {
			return false;
		}
	}

	private void submitBoardPrompt(String operation) {
		AgentControlAgent agent = selectedAgent();
		if (agent == null || rejectPendingMutation()) return;
		if (!canUseAutomation()) {
			setFeedback(cannotThink(snapshot, "Try again in a few seconds."), true);
			return;
		}
		try {
			String text = taskInput == null ? prompt : taskInput.getValue();
			String command = AgentControlCommandBuilder.prompt(operation, agent.agentId(), text);
			if (send(command, "Sending task...")) {
				prompt = "";
				if (taskInput != null) taskInput.setValue("");
				sentPrompt = text;
			}
		} catch (IllegalArgumentException exception) {
			setFeedback(exception.getMessage(), true);
		}
	}

	private void submitBoardOperation(String operation) {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) return;
		send(AgentControlCommandBuilder.agent(operation, agent.agentId()), "Updating " + agent.displayName() + "...");
	}

	private boolean boardScrolled(double mouseX, double mouseY, double amount) {
		if (amount == 0) return false;
		Board current = board;
		int step = (int) Math.signum(amount);
		if (computeOpen && inside(current.layout().drawer(), mouseX, mouseY)) {
			if (current.railScrollMaximum() > 0) {
				railScroll = Math.clamp(railScroll - step * 24, 0, current.railScrollMaximum());
				rebuildWidgets();
			}
			return true;
		}
		return false;
	}

	private static boolean inside(AgentControlLayout.Bounds bounds, double x, double y) {
		return x >= bounds.left() && x < bounds.right() && y >= bounds.top() && y < bounds.bottom();
	}

	private void renderBoard(GuiGraphicsExtractor graphics) {
		Board current = board;
		if (current == null) return;
		MissionBoardLayout layout = current.layout();
		if (snapshot == null || snapshot.agents().isEmpty()) {
			Optional<String> error = snapshot == null ? AgentControlClient.snapshotError() : Optional.empty();
			String title = snapshot != null ? tr("screen.mineagen.board.empty.title")
					: error.isPresent() ? tr("screen.mineagen.board.unreachable") : tr("screen.mineagen.board.loading");
			String detail = snapshot != null ? firstStep() : error.orElse("");
			renderEmptyStateAt(graphics, layout.window().left(), layout.window().right(), emptyStateTop(layout), title, detail,
					error.isPresent() ? ERROR : MUTED);
			return;
		}
		AgentControlAgent agent = selectedAgent();
		if (agent == null) return;
		BoardLiveView.Frame frame = frame(agent, current.buttonsLeft());
		// Idle ideas and the Respawn button are placed at build; a change of either rebuilds the board.
		if (BoardLiveView.idle(frame) != current.idle() || frame.dead() != current.dead()) widgetRefreshPending = true;
		if (liveView == null) liveView = new BoardLiveView(font);
		liveView.render(graphics, layout, frame);
	}

	/** News from the server or a refusal, over the window's top; nothing while all is well. */
	private void renderBoardMessage(GuiGraphicsExtractor graphics) {
		if (board == null) return;
		Status status = status();
		if (quiet(status)) return;
		MissionBoardLayout layout = board.layout();
		// Without a window, room for the message is kept only by a rebuild.
		if (layout.window().height() == 0 && builtBannerInset == 0) return;
		List<String> lines = bannerLines();
		AgentControlLayout.Bounds area = layout.message(lines.size());
		graphics.nextStratum();
		ConsoleDraw.surface(graphics, area.left(), area.top(), area.width(), area.height(),
				status.danger() ? ConsoleTheme.DANGER_SURFACE : ConsoleTheme.SURFACE);
		for (int index = 0; index < lines.size(); index++) {
			ConsoleText.text(graphics, font, lines.get(index), area.left() + BANNER_PAD + 2, area.top() + BANNER_PAD + 1 + index * BANNER_LINE,
					status.danger() ? TEXT : status.color());
		}
	}

	private static boolean quiet(Status status) {
		return status.color() == SUCCESS && "Online".equals(status.text());
	}

	/** The drawer over the live view's right side: where agents run, the machine, and each tool's sign-in. */
	private void renderDrawer(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		Board current = board;
		if (current == null || !computeOpen) return;
		AgentControlLayout.Bounds drawer = current.layout().drawer();
		if (drawer.height() <= 0) return;
		// Above the hero's body and hotbar items, which draw in their own pass.
		graphics.nextStratum();
		ConsoleDraw.frame(graphics, drawer.left(), drawer.top(), drawer.width(), drawer.height());
		int left = drawer.left() + DRAWER_PAD;
		graphics.text(font, ConsoleText.component(fitStrong(tr("screen.mineagen.board.compute"), drawer.width() - DRAWER_PAD * 2)), left, drawer.top() + 10, TEXT, true);
		ConsoleText.text(graphics, font, fitLabel(tr("screen.mineagen.board.compute_hint"), drawer.width() - DRAWER_PAD * 2), left, drawer.top() + 22,
				MUTED);
		AgentControlLayout.Bounds view = current.railView();
		graphics.enableScissor(view.left(), view.top(), view.right(), view.bottom());
		try {
			renderRail(graphics, current);
			for (AbstractWidget widget : drawerWidgets) McClientCompat.draw(widget, graphics, mouseX, mouseY, partialTick);
		} finally {
			graphics.disableScissor();
		}
		if (railScroll < current.railScrollMaximum()) {
			// A clear strip, so the arrow never sits on a name.
			graphics.fill(drawer.left() + 2, view.bottom() - MORE_BELOW, drawer.right() - 3, view.bottom(), ConsoleTheme.POPUP);
			PixelMark.DOWN.draw(graphics, (view.left() + view.right()) / 2 - 3, view.bottom() - 7, MUTED);
		}
	}

	private void renderRail(GuiGraphicsExtractor graphics, Board current) {
		Rail rail = current.rail();
		int left = rail.left(), width = rail.width();
		ConsoleText.text(graphics, font, tr("screen.mineagen.board.runs_on"), left, rail.top(), MUTED);
		if (!rail.consentLines().isEmpty()) {
			int y = rail.consentY();
			graphics.fill(left, y - 1, left + 2, y + rail.consentLines().size() * 10 - 1, ConsoleTheme.WARNING);
			for (int index = 0; index < rail.consentLines().size(); index++) {
				graphics.text(font, ConsoleText.component(rail.consentLines().get(index)), left + 8, y + index * 10, TEXT, true);
			}
		}
		BoatPanelPresentation.Machine machine = rail.machine();
		int tone = boatToneColor(machine.tone());
		ConsoleDraw.hairline(graphics, left, left + width, rail.machineY(), ConsoleTheme.HAIRLINE);
		ConsoleDraw.hairline(graphics, left, left + width, rail.machineY() + rail.machineHeight(), ConsoleTheme.HAIRLINE);
		int mark = BrandMarks.draw(graphics, BrandMarks.Mark.BOAT, left, rail.machineY() + 4, BrandMarks.SMALL);
		for (int index = 0; index < rail.head().size(); index++) {
			String line = rail.head().get(index);
			int y = rail.machineY() + 6 + index * MACHINE_LINE + (index >= rail.titleLines() ? MACHINE_TITLE_GAP : 0);
			if (index < rail.titleLines()) {
				int x = left + (index == 0 && mark > 0 ? mark + 5 : 0);
				graphics.text(font, ConsoleText.component(line), x, y, TEXT, true);
				if (index == 0) {
					int dotX = x + ConsoleText.width(font, line) + 6;
					if (dotX + 5 <= left + width - 6) ConsoleDraw.surface(graphics, dotX, y + 2, 5, 5, tone);
				}
			} else {
				graphics.text(font, ConsoleText.component(line), left, y, index == rail.head().size() - 1 && machine.specShown() ? MUTED : MUTED, true);
			}
		}
		if (rail.costY() >= 0 && boatStatus != null) {
			graphics.text(font, ConsoleText.component(fit(tr("screen.mineagen.boat.cost", BoatPanelPresentation.dollars(boatStatus.costDollars())),
					width)), left, rail.costY(), TEXT, true);
		}
		if (rail.progressY() >= 0) {
			int track = width;
			graphics.fill(left, rail.progressY() + 1, left + track, rail.progressY() + 3, ConsoleTheme.TRACK);
			// The runner reports no percentage while a machine starts, so the bar sweeps.
			int segment = Math.max(8, track / 3);
			int offset = (int) ((System.currentTimeMillis() / 12L) % (track + segment)) - segment;
			int from = Math.max(0, offset), to = Math.min(track, offset + segment);
			if (to > from) graphics.fill(left + from, rail.progressY() + 1, left + to, rail.progressY() + 3, ConsoleTheme.WARNING);
		}
		for (int index = 0; index < rail.errors().size(); index++) {
			graphics.text(font, ConsoleText.component(rail.errors().get(index)), left, rail.errorY() + index * 10, ERROR, true);
		}
		ConsoleText.text(graphics, font, tr("screen.mineagen.board.found"), left, rail.providersY() + 2, MUTED);
		for (int index = 0; index < rail.providers().size(); index++) {
			BoatPanelPresentation.ProviderRow row = rail.providers().get(index);
			int y = rail.providersY() + 12 + index * 22;
			if (index > 0) ConsoleDraw.hairline(graphics, left, left + width, y, ConsoleTheme.HAIRLINE);
			int nameLeft = providerNameLeft(row.id(), left - 8);
			BrandMarks.draw(graphics, BrandMarks.forProvider(row.id()), left, y + 5, BrandMarks.SMALL);
			String name = tr(row.nameKey());
			graphics.text(font, ConsoleText.component(name), nameLeft, y + 6, TEXT, true);
			if (!row.signIn()) {
				String status = tr(row.statusKey());
				int room = width - (nameLeft - left) - ConsoleText.width(font, name) - 10;
				String shown = fitLabel(status, Math.max(12, room));
				int statusColor = row.tone() == BoatPanelPresentation.Tone.SUCCESS ? MUTED : boatToneColor(row.tone());
				ConsoleText.text(graphics, font, shown, left + width - ConsoleText.width(font, shown), y + 7, statusColor);
			}
		}
	}

	private static int providerNameLeft(String id, int left) {
		int mark = BrandMarks.width(BrandMarks.forProvider(id), BrandMarks.SMALL);
		return left + 8 + (mark > 0 ? mark + 5 : 0);
	}

	static int boatToneColor(BoatPanelPresentation.Tone tone) {
		return switch (tone) {
			case BOAT -> ConsoleTheme.BOAT;
			case WARNING -> ConsoleTheme.WARNING;
			case ERROR -> ConsoleTheme.ERROR;
			case SUCCESS -> ConsoleTheme.SUCCESS;
			case MUTED -> ConsoleTheme.MUTED;
		};
	}

	private void addRosterFilters(int x, int y, int width) {
		if (!filtersVisible()) return;
		int controlWidth = (width - GAP * 2) / 3;
		ConsoleEditBox query = new ConsoleEditBox(font, x, y, controlWidth, ROW_HEIGHT,
				Component.translatable("screen.mineagen.roster.search"),
				Component.translatable("screen.mineagen.roster.search_hint"), "roster-query");
		query.setMaxLength(80);
		query.setValue(rosterFilter.query());
		query.setResponder(value -> applyRosterFilter(
				new AgentRosterFilter(value, rosterFilter.provider(), rosterFilter.state())));
		addRenderableWidget(query);

		List<String> providers = providerOptions();
		addRenderableWidget(new ConsoleCycleButton<>(
				font, x + controlWidth + GAP, y, controlWidth, ROW_HEIGHT,
				Component.translatable("screen.mineagen.roster.filter.provider"),
				providers, rosterFilter.provider(), value -> value.isBlank()
						? Component.translatable("screen.mineagen.roster.filter.all_providers")
						: Component.literal(capitalize(value)),
				value -> applyRosterFilter(new AgentRosterFilter(rosterFilter.query(), value, rosterFilter.state()))));
		List<String> states = stateOptions();
		int stateX = x + (controlWidth + GAP) * 2;
		addRenderableWidget(new ConsoleCycleButton<>(
				font, stateX, y, x + width - stateX, ROW_HEIGHT,
				Component.translatable("screen.mineagen.roster.filter.status"),
				states, rosterFilter.state(), value -> value.isBlank()
						? Component.translatable("screen.mineagen.roster.filter.all_statuses")
						: Component.literal(value),
				value -> applyRosterFilter(new AgentRosterFilter(rosterFilter.query(), rosterFilter.provider(), value))));
	}

	private void addRosterGrid(AgentControlLayout.Bounds region) {
		if (snapshot == null || region.width() < 24 || region.height() < 24) return;
		AgentRosterPage probe = rosterState.page(1);
		AgentRosterGridLayout gridLayout;
		try {
			gridLayout = AgentRosterGridLayout.calculate(region.left(), region.top(), region.right(), region.bottom(),
					probe.totalFiltered());
		} catch (IllegalArgumentException tooSmall) {
			return;
		}
		AgentRosterPage rosterPage = rosterState.page(Math.max(1, gridLayout.pageSize()));
		rosterGrid = new AgentRosterGrid(
				font,
				rosterPage,
				gridLayout,
				id -> id.equals(rosterState.focusedId()),
				id -> rosterVisuals.get(id),
				new AgentRosterGrid.Actions() {
					@Override
					public void focus(String id) {
						selectAgent(id);
						focusRosterWidget(id);
					}

					@Override
					public void open(String id) {
						selectAgent(id);
						show(Page.MANAGE);
					}

					@Override
					public void changePage(int delta) {
						if (delta < 0) rosterState.previousPage(Math.max(1, gridLayout.pageSize()));
						else if (delta > 0) rosterState.nextPage(Math.max(1, gridLayout.pageSize()));
						rebuildWidgets();
					}
				});
		for (AbstractWidget widget : rosterGrid.widgets()) addRenderableWidget(widget);
	}

	private void focusRosterWidget(String id) {
		String identity = "agent-tile:" + id;
		children().stream()
				.filter(AbstractWidget.class::isInstance)
				.map(AbstractWidget.class::cast)
				.filter(widget -> ConsoleFocusIdentity.of(widget).equals(identity))
				.findFirst()
				.ifPresent(this::setInitialFocus);
	}

	private void addOverviewActions(int x, int y, int width) {
		ConsoleButton create = consoleButton("New agent", x, y, width, ROW_HEIGHT, false, () -> show(Page.CREATE))
				.withIcon(PixelMark.PLUS);
		create.active = canControl();
		addRenderableWidget(create);
		ConsoleButton task = consoleButton("Give a task", x, y + 30, width, ROW_HEIGHT, false, () -> show(Page.TASK))
				.withIcon(PixelMark.LIST);
		task.active = canUseAutomation() && selectedAgent() != null;
		addRenderableWidget(task);
		ConsoleButton manage = consoleButton("Manage", x, y + 60, width, ROW_HEIGHT, false,
				() -> show(Page.MANAGE)).withIcon(PixelMark.PERSON);
		manage.active = canControl() && selectedAgent() != null;
		addRenderableWidget(manage);
	}

	private void addCompactOverviewActions(int x, int y, int width) {
		int buttonWidth = (width - GAP * 2) / 3;
		ConsoleButton manage = consoleButton("Manage", x, y, buttonWidth, ROW_HEIGHT,
				false, () -> show(Page.MANAGE)).withIcon(PixelMark.PERSON);
		manage.active = canControl() && selectedAgent() != null;
		addRenderableWidget(manage);
		ConsoleButton task = consoleButton("Give task", x + buttonWidth + GAP, y, buttonWidth, ROW_HEIGHT,
				false, () -> show(Page.TASK)).withIcon(PixelMark.LIST);
		task.active = canUseAutomation() && selectedAgent() != null;
		addRenderableWidget(task);
		ConsoleButton create = consoleButton("New agent", x + (buttonWidth + GAP) * 2, y, width - (buttonWidth + GAP) * 2,
				ROW_HEIGHT, false, () -> show(Page.CREATE)).withIcon(PixelMark.PLUS);
		create.active = canControl();
		addRenderableWidget(create);
	}

	private int bodyTop() {
		return bodyTop(layout());
	}

	static int bodyTop(AgentControlLayout layout) {
		return layout.contentTop() + (layout.roomy() ? TITLE_BLOCK : 2);
	}

	/** Shared with the layout tests so they measure the real thing. */
	static AgentControlLayout.Bounds overviewRosterBounds(AgentControlLayout layout, boolean filtersVisible) {
		return layout.rosterBounds(bodyTop(layout), filtersVisible, false);
	}

	static AgentControlLayout.Bounds overviewRosterBounds(AgentControlLayout layout, boolean filtersVisible, int shownAgents) {
		AgentControlLayout.Bounds full = overviewRosterBounds(layout, filtersVisible);
		AgentControlLayout.Bounds now = overviewNowBounds(layout, filtersVisible, shownAgents);
		return now == null ? full : new AgentControlLayout.Bounds(full.left(), full.top(), full.right(), Math.max(full.top(), now.top() - NOW_GAP));
	}

	/**
	 * A narrow overview's Now strip across the bottom of the roster: as many rows (up to {@link #NOW_MAX_ROWS})
	 * as keep the grid's rows and readable tiles. Null on a wide overview (the rail carries it) or when no row fits.
	 */
	static AgentControlLayout.Bounds overviewNowBounds(AgentControlLayout layout, boolean filtersVisible, int shownAgents) {
		if (layout.splitWorkspace() || shownAgents <= 0) return null;
		AgentControlLayout.Bounds full = overviewRosterBounds(layout, filtersVisible);
		AgentRosterGridLayout alone = grid(full, full.bottom(), shownAgents);
		if (alone == null) return null;
		for (int rows = NOW_MAX_ROWS; rows >= 1; rows--) {
			int height = rows * NOW_ROW + NOW_PAD * 2;
			AgentRosterGridLayout shared = grid(full, full.bottom() - height - NOW_GAP, shownAgents);
			boolean keepsRoster = shared != null && shared.rows() == alone.rows()
					&& shared.tileHeight() >= Math.min(alone.tileHeight(), READABLE_TILE_HEIGHT);
			if (keepsRoster || rows == 1 && shared != null) {
				return new AgentControlLayout.Bounds(full.left(), full.bottom() - height, full.right(), full.bottom());
			}
		}
		return null;
	}

	/** Tiles this tall keep the portrait, name and model line. */
	private static final int READABLE_TILE_HEIGHT = 48;

	private static AgentRosterGridLayout grid(AgentControlLayout.Bounds region, int bottom, int entries) {
		if (bottom <= region.top()) return null;
		try {
			return AgentRosterGridLayout.calculate(region.left(), region.top(), region.right(), bottom, entries);
		} catch (IllegalArgumentException tooSmall) {
			return null;
		}
	}

	/** Below the Manage page's three control rows, down to the footer; null when no row fits. */
	static AgentControlLayout.Bounds manageNowBounds(AgentControlLayout layout) {
		int top = bodyTop(layout) + 3 * (LABEL_HEIGHT + ROW_HEIGHT + FORM_GAP) - FORM_GAP + NOW_GAP;
		int bottom = Math.min(layout.contentBottom(), top + NOW_MAX_ROWS * NOW_ROW + NOW_PAD * 2);
		if (bottom - top < NOW_ROW + NOW_PAD * 2) return null;
		return new AgentControlLayout.Bounds(layout.contentLeft(), top, layout.contentRight(), bottom);
	}

	static int nowRowCapacity(int height) {
		return Math.max(0, (height - NOW_PAD * 2) / NOW_ROW);
	}

	private void addFormLabel(String text, int x, int y) {
		formLabels.add(new FormLabel(text, x, y));
	}

	private void initCreate() {
		int bodyStart = children().size();
		// A form rebuilt after a catalog change can be shorter than the old scroll; then it restarts once.
		if (createBody(bodyStart)) return;
		addCreateFooter();
	}

	/** Returns true when it restarted the page with a smaller scroll offset. */
	private boolean createBody(int bodyStart) {
		AgentControlLayout layout = layout();
		int x = layout.formLeft();
		int width = layout.formWidth();
		int half = (width - FORM_GAP) / 2;
		int y = bodyTop() - createScroll;
		boolean pickAnimated = animateProviderPick;
		animateProviderPick = false;
		if (!AgentControlCatalog.isEmpty()) normalizeCreateSelection();

		// Brain: one card per model tool found on the server machine.
		addFormLabel("Brain", x, y + 1);
		addRescanButton(x + width, y - 3);
		y += LABEL_HEIGHT;
		List<dev.agaminggod.mineagen.control.AgentControlProvider> rows = AgentControlCatalog.providerRows();
		int perRow = width >= 360 ? 2 : 1;
		int cardWidth = perRow == 2 ? half : width;
		int cardHeight = 34;
		for (int index = 0; index < rows.size(); index++) {
			var row = rows.get(index);
			int cardX = x + (index % perRow) * (cardWidth + FORM_GAP);
			int cardY = y + (index / perRow) * (cardHeight + 6);
			boolean offered = AgentControlCatalog.providers().contains(row.id());
			boolean chosen = offered && row.id().equals(provider);
			ConsoleChoiceCard card = new ConsoleChoiceCard(font, cardX, cardY, cardWidth, cardHeight,
					providerTitle(row), providerStatus(row), providerStatusColor(row), providerDetail(row),
					ConsoleTheme.providerColor(row.id()), chosen, () -> chooseProvider(row.id())).withMark(providerMark(row.id())).withBrand(BrandMarks.forProvider(row.id()));
			if (chosen && pickAnimated) card.animateSelection();
			card.active = canControl() && offered;
			addRenderableWidget(card);
		}
		int cardRows = Math.max(1, (rows.size() + perRow - 1) / perRow);
		y += cardRows * (cardHeight + 6) - 6 + FORM_GAP;
		if (AgentControlCatalog.isEmpty()) {
			emptyCreateTop = y;
			String reason = noAiReason(rows, AgentControlClient.canSaveProviderApiKey());
			return finishCreateBody(bodyStart, y + Math.max(30, font.split(ConsoleText.component(reason), width).size() * 9 + 3));
		}

		addFormLabel("Model", x, y);
		addFormLabel("Thinking", x + half + FORM_GAP, y);
		y += LABEL_HEIGHT;
		List<String> models = AgentControlCatalog.models(provider);
		String dropdownProvider = provider;
		modelDropdown = new ConsoleDropdown<>(font, x, y, half, 22, "Model", models, model,
				value -> safeDisplayName(dropdownProvider, value), value -> {
					model = value;
					reasoning = AgentControlCatalog.defaultReasoning(provider, model);
					serviceTier = AgentControlCatalog.defaultServiceTier(provider, model);
					rememberPreferences();
					rebuildWidgets();
				}, this.width, height);
		modelDropdown.active = canControl();
		addRenderableWidget(modelDropdown);
		addChoice(x + half + FORM_GAP, y, width - half - FORM_GAP, "Thinking", AgentControlCatalog.reasoningEfforts(provider, model),
				reasoning, AgentControlScreen::capitalize, value -> reasoning = value, true, canControl());
		y += 22 + FORM_GAP;

		addFormLabel("Speed", x, y);
		addFormLabel("Plays in", x + half + FORM_GAP, y);
		y += LABEL_HEIGHT;
		if (AgentControlCatalog.hasSpeedMode(provider, model)) {
			String speedProvider = provider;
			addChoice(x, y, half, "Speed", AgentControlCatalog.serviceTiers(provider, model), serviceTier,
					value -> AgentControlPresentation.speedLabel(speedProvider, value), value -> serviceTier = value, true, canControl());
		} else {
			ConsoleSegmented<String> speed = new ConsoleSegmented<>(font, x, y, half, 22, "Speed", List.of("normal"), "normal",
					value -> "Normal", value -> { });
			speed.active = false;
			speed.setTooltip(net.minecraft.client.gui.components.Tooltip.create(
					Component.translatable("screen.mineagen.speed_unavailable")));
			addRenderableWidget(speed);
		}
		addChoice(x + half + FORM_GAP, y, width - half - FORM_GAP, "Game mode", List.of(AgentGameMode.values()), gameMode,
				AgentGameMode::displayName, value -> gameMode = value, false, canControl());
		y += 22 + FORM_GAP;

		addFormLabel("Name", x, y);
		y += LABEL_HEIGHT;
		nameInput = consoleEditBox(x, y, width, 22, "agent-name", Component.literal("Leave it empty and it gets one"));
		nameInput.setMaxLength(AgentConstants.MAX_USER_NAME_LENGTH);
		nameInput.setValue(name);
		nameInput.setResponder(value -> name = value);
		addRenderableWidget(nameInput);
		return finishCreateBody(bodyStart, y + 22);
	}

	/** On GUIs too short for the form the body scrolls; controls outside the content area hide. */
	private boolean finishCreateBody(int bodyStart, int formBottom) {
		AgentControlLayout layout = layout();
		createScrollMaximum = Math.max(0, formBottom + createScroll - layout.contentBottom());
		if (createScroll > createScrollMaximum) {
			createScroll = createScrollMaximum;
			rebuildWidgets();
			return true;
		}
		createBodyWidgets.clear();
		for (var child : children().subList(bodyStart, children().size())) {
			if (child instanceof AbstractWidget widget) {
				McClientCompat.setVisible(widget, widget.getY() >= layout.contentTop() && widget.getBottom() <= layout.contentBottom());
				createBodyWidgets.add(widget);
			}
		}
		formLabels.removeIf(label -> label.y() < layout.contentTop() || label.y() + 8 > layout.contentBottom());
		return false;
	}

	/** Falls back to a cycle control when labels don't fit their segments, so they never overlap a neighbour. */
	private <T> void addChoice(int x, int y, int width, String label, List<T> values, T current,
			java.util.function.Function<T, String> formatter, java.util.function.Consumer<T> changed, boolean ranked, boolean active) {
		AbstractWidget widget;
		if (ConsoleSegmented.fits(font, width, values, formatter)) {
			widget = new ConsoleSegmented<>(font, x, y, width, 22, label, values, current, formatter, changed);
		} else if (ranked) {
			widget = ConsoleCycleButton.ranked(font, x, y, width, 22, Component.literal(label), values, current,
					value -> Component.literal(formatter.apply(value)), changed);
		} else {
			widget = new ConsoleCycleButton<>(font, x, y, width, 22, Component.literal(label), values, current,
					value -> Component.literal(formatter.apply(value)), changed);
		}
		widget.active = active;
		addRenderableWidget(widget);
	}

	/** Falls back to the id once a catalog refresh drops the model, so an old widget never throws. */
	static String safeDisplayName(String provider, String model) {
		try {
			return AgentControlCatalog.displayName(provider, model);
		} catch (IllegalArgumentException missing) {
			return model;
		}
	}

	private int emptyCreateTop;

	private void chooseProvider(String id) {
		if (id.equals(provider)) return;
		provider = id;
		model = AgentControlCatalog.defaultModel(provider);
		reasoning = AgentControlCatalog.defaultReasoning(provider, model);
		serviceTier = AgentControlCatalog.defaultServiceTier(provider, model);
		rememberPreferences();
		animateProviderPick = true;
		rebuildWidgets();
	}

	private void addRescanButton(int right, int y) {
		int width = ConsoleButton.fittedWidth(font, "Rescan", true);
		// Unscrolled, keep the button inside the content top so compact layouts never clip it;
		// once the form scrolls it scrolls away like any other control.
		int top = createScroll == 0 ? Math.max(layout().contentTop(), y) : y;
		ConsoleButton rescan = ghostButton("Rescan", right - width + 8, top, width, 14, () -> {
			AgentControlClient.requestProviderRescan();
			setFeedback("Looking for Codex and Claude Code...", false);
		}).withIcon(PixelMark.TURNING);
		rescan.active = canControl();
		rescan.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(
				"Look again for Codex and Claude Code. This costs nothing.")));
		addRenderableWidget(rescan);
	}


	private void initKeys() {
		AgentControlLayout layout = layout();
		int x = layout.formLeft();
		int width = layout.formWidth();
		int y = bodyTop();
		boolean localKeys = AgentControlClient.canSaveProviderApiKey();
		addRescanButton(x + width, y - 3);
		y += LABEL_HEIGHT + 2;
		for (var row : AgentControlCatalog.providerRows()) {
			String id = row.id();
			boolean editing = editingKeyProvider.equals(id);
			ConsoleButton action = consoleButton(editing ? "Cancel" : row.apiKeySaved() ? "Remove key" : "Add API key",
					x + width - 104, y + 9, 96, 22, false, () -> {
						if (editing) { clearKeyDraft(); rebuildWidgets(); }
						else if (row.apiKeySaved()) submitProviderKey(id, "");
						else { clearKeyDraft(); editingKeyProvider = id; rebuildWidgets(); }
					});
			// A missing tool can't use a new key, but a key saved earlier must stay removable.
			action.active = canControl() && (editing || localKeys)
					&& (row.apiKeySaved() || !Boolean.FALSE.equals(row.installed()));
			action.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(keyStatusLine(row) + ". " + (localKeys
					? "If the computer already has a key set for all programs, that one is used first."
					: AgentControlClient.LOCAL_KEY_ONLY_REASON + " On a dedicated server, use the tool's own login or environment variables there."))));
			if (offersSignIn(row, localKeys, serverCanControl())) {
				int signInWidth = signInWidth(width, ConsoleButton.fittedWidth(font, "Sign in", false));
				String name = tr("screen.mineagen.provider." + id);
				ConsoleButton signIn = consoleButton(Component.literal("Sign in"), x + width - 104 - KEY_BUTTON_GAP - signInWidth, y + 9, signInWidth, 22,
						false, () -> boatRailAction("sign_in:" + id, tr("screen.mineagen.boat.opening", name)));
				signIn.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(
						"Opens your browser to sign in to " + name + ". It uses the plan you already have.")));
				addRenderableWidget(signIn);
			}
			addRenderableWidget(action);
			if (editing) {
				keyInput = new ConsoleEditBox(font, x + 8, y + 42, width - 90, 22,
						Component.literal("API key"), Component.literal("Paste API key"), "provider-api-key");
				keyInput.maskSecret();
				keyInput.setMaxLength(512);
				keyInput.setValue(keyDraft);
				keyInput.setEditable(canControl());
				addRenderableWidget(keyInput);
				ConsoleButton save = primaryButton("Save", x + width - 76, y + 42, 68, 22, () -> submitProviderKey(id, keyDraft));
				// An empty save would remove the key and read as success.
				save.active = canControl() && localKeys && !keyDraft.isBlank();
				keyInput.setResponder(value -> {
					keyDraft = value;
					save.active = canControl() && localKeys && !value.isBlank();
				});
				addRenderableWidget(save);
			}
			y += PROVIDER_KEY_ROW_HEIGHT + (editing ? 30 : 0);
		}
		addBackFooter();
	}

	/** The browser opens on the computer running the world, so only its own player, and only when allowed to change things, gets the button. */
	static boolean offersSignIn(dev.agaminggod.mineagen.control.AgentControlProvider row, boolean host, boolean allowed) {
		return host && allowed && List.of("codex", "claude").contains(row.id()) && BoatPanelPresentation.modelRow(row.id(), row).signIn();
	}

	/** On a narrow page the button is only as wide as its word, so the row's own text keeps its room. */
	static int signInWidth(int pageWidth, int fitted) {
		return pageWidth < 360 ? fitted : Math.max(70, fitted);
	}

	private void clearKeyDraft() {
		if (keyInput != null) keyInput.setValue("");
		keyInput = null;
		keyDraft = "";
		editingKeyProvider = "";
	}

	private void submitProviderKey(String id, String value) {
		boolean local = AgentControlClient.canSaveProviderApiKey();
		boolean sent = local && AgentControlClient.setProviderApiKey(id, value.strip());
		clearKeyDraft();
		setFeedback(sent ? value.isBlank() ? "Removing the key..." : "Saving the key..."
				: local ? "The key wasn't changed. Try again." : AgentControlClient.LOCAL_KEY_ONLY_REASON, !sent);
		rebuildWidgets();
	}

	private static String providerTitle(dev.agaminggod.mineagen.control.AgentControlProvider row) {
		return row.label();
	}

	/** How the tool signs in. The reported account name is never shown: the plan or a saved key says enough. */
	static String providerSignIn(dev.agaminggod.mineagen.control.AgentControlProvider row) {
		if (row.apiKeySaved()) return "API key saved";
		if (Boolean.FALSE.equals(row.installed()) || Boolean.FALSE.equals(row.signedIn())) return "";
		if (row.plan() != null && !row.plan().isBlank()) return capitalize(row.plan()) + " plan";
		return Boolean.TRUE.equals(row.signedIn()) ? "Signed in" : "";
	}

	static String keyStatusLine(dev.agaminggod.mineagen.control.AgentControlProvider row) {
		if (Boolean.FALSE.equals(row.installed())) return "Not installed. A key alone isn't enough, so install it first";
		if (Boolean.FALSE.equals(row.signedIn()) && !row.apiKeySaved()) return AgentControlClient.canSaveProviderApiKey()
				? "Not signed in"
				: "Not signed in. That's done on the computer running this world";
		String signIn = providerSignIn(row);
		return providerStatus(row) + (signIn.isBlank() ? "" : "  ·  " + signIn);
	}

	private String fitLabel(String value, int available) {
		if (ConsoleText.width(font, value) <= available) return value;
		int end = value.length();
		while (end > 0 && ConsoleText.width(font, value.substring(0, end) + "...") > available) end--;
		return value.substring(0, end) + "...";
	}

	private static String providerDetail(dev.agaminggod.mineagen.control.AgentControlProvider row) {
		List<String> parts = new ArrayList<>();
		String signIn = providerSignIn(row);
		if (!signIn.isBlank()) parts.add(signIn);
		if (row.version() != null) parts.add("v" + row.version());
		return String.join("  ·  ", parts);
	}

	private static String providerStatus(dev.agaminggod.mineagen.control.AgentControlProvider row) {
		if (Boolean.FALSE.equals(row.installed())) return "Not installed";
		if (row.installed() == null) return "Checking...";
		return Boolean.FALSE.equals(row.signedIn()) ? "Not signed in" : "Ready";
	}

	private static int providerStatusColor(dev.agaminggod.mineagen.control.AgentControlProvider row) {
		if (Boolean.FALSE.equals(row.installed())) return ERROR;
		if (row.installed() == null) return MUTED;
		return Boolean.FALSE.equals(row.signedIn()) ? ConsoleTheme.WARNING : SUCCESS;
	}

	/** Two tools that share an initial still read apart. */
	private static PixelMark providerMark(String id) {
		return switch (id) {
			case "codex" -> PixelMark.PROMPT;
			case "claude" -> PixelMark.SPARK;
			default -> null;
		};
	}

	private void renderProviderMark(GuiGraphicsExtractor graphics, String id, String title, int x, int y, int size) {
		int mark = ConsoleTheme.providerColor(id);
		// The bare logo; the tinted glyph square is only the fallback when no logo ships.
		int brandWidth = BrandMarks.width(BrandMarks.forProvider(id), BrandMarks.LARGE);
		if (brandWidth > 0) {
			BrandMarks.draw(graphics, BrandMarks.forProvider(id), x + (size - brandWidth) / 2, y + (size - BrandMarks.LARGE) / 2, BrandMarks.LARGE);
			return;
		}
		PixelMark icon = providerMark(id);
		if (icon != null) {
			icon.drawIn(graphics, x, y, size, mark);
			return;
		}
		Component initial = ConsoleText.component(title.isEmpty() ? "?" : title.substring(0, 1));
		graphics.text(font, initial, x + (size - font.width(initial)) / 2 + 1, y + (size - 8) / 2, mark, true);
	}

	private void renderKeys(GuiGraphicsExtractor graphics) {
		AgentControlLayout layout = layout();
		int x = layout.formLeft();
		int width = layout.formWidth();
		int y = bodyTop();
		ConsoleText.text(graphics, font, "On the computer running this world", x, y + 1, MUTED);
		y += LABEL_HEIGHT + 2;
		if (AgentControlCatalog.providerRows().isEmpty()) {
			y += 4;
			for (String line : wrap(aiAway() ? cannotThink(snapshot, "Codex and Claude Code show up here in a moment.") : NO_AI, width)) {
				ConsoleText.text(graphics, font, line, x, y, MUTED);
				y += 11;
			}
			y += 9;
		}
		for (var row : AgentControlCatalog.providerRows()) {
			boolean editing = editingKeyProvider.equals(row.id());
			int rowHeight = PROVIDER_KEY_ROW_HEIGHT - 4 + (editing ? 30 : 0);
			ConsoleDraw.hairline(graphics, x, x + width, y + rowHeight, ConsoleTheme.HAIRLINE);
			renderProviderMark(graphics, row.id(), row.label(), x + 8, y + 10, 20);
			String title = row.label() + (row.version() == null ? "" : "  v" + row.version());
			int signInRoom = offersSignIn(row, AgentControlClient.canSaveProviderApiKey(), serverCanControl())
					? KEY_BUTTON_GAP + signInWidth(width, ConsoleButton.fittedWidth(font, "Sign in", false)) : 0;
			graphics.text(font, ConsoleText.component(fit(title, width - 150 - signInRoom)), x + 36, y + 9, TEXT, true);
			ConsoleDraw.surface(graphics, x + 36, y + 24, 4, 4, providerStatusColor(row));
			// The button's tooltip carries the full sentence.
			ConsoleText.text(graphics, font, fitLabel(keyStatusLine(row), width - 43 - 112 - signInRoom), x + 43, y + 22, MUTED);
			y += PROVIDER_KEY_ROW_HEIGHT + (editing ? 30 : 0);
		}
		// Off the host machine a key cannot be saved, so that reason replaces the billing note.
		String note = AgentControlClient.canSaveProviderApiKey()
				? KEY_BILLING_NOTE + " If the computer already has a key set for all programs, that one is used first."
				: AgentControlClient.LOCAL_KEY_ONLY_REASON;
		int lineY = y + 6;
		for (String line : wrap(note, width)) {
			ConsoleText.text(graphics, font, line, x, lineY, MUTED);
			lineY += 11;
		}
	}

	private static String ago(long elapsedMs) {
		long seconds = Math.max(0L, elapsedMs / 1000L);
		if (seconds < 90L) return seconds + " s";
		if (seconds < 5400L) return (seconds / 60L) + " min";
		return (seconds / 3600L) + " h";
	}

	private void initTask() {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) {
			show(Page.OVERVIEW);
			return;
		}
		AgentControlLayout layout = layout();
		int x = layout.contentLeft();
		int width = layout.contentWidth();
		// The editor sits 6 px inside its drawn surface (renderInputSurfaces).
		int promptY = bodyTop() + 6;
		// Without its AI, a line under the box says why the buttons are off.
		int promptHeight = Math.max(40, layout.contentBottom() - promptY - ROW_HEIGHT - 6 - FORM_GAP - (aiAway() ? 12 : 0));
		promptInput = multiLineInput(x + 6, promptY, width - 12, promptHeight, "Agent task",
				"Say what you want, like: Build a safe shelter before night");
		addRenderableWidget(promptInput);
		int buttonWidth = (width - GAP * 2) / 3;
		int actionY = layout.contentBottom() - ROW_HEIGHT;
		for (int index = 0; index < 3; index++) {
			String operation = List.of("start", "queue", "steer").get(index);
			String label = List.of("Do it now", "Add to its list", "Change what it's doing").get(index);
			if (index == 2 && ConsoleButton.fittedWidth(font, label, true) > buttonWidth) label = "Change its task";
			ConsoleButton action = index == 0
					? primaryButton(label,
							x + index * (buttonWidth + GAP), actionY, buttonWidth, ROW_HEIGHT,
							() -> submitPrompt(operation)).withIcon(PixelMark.ARROW)
					: consoleButton(label,
							x + index * (buttonWidth + GAP), actionY, buttonWidth, ROW_HEIGHT, false,
							() -> submitPrompt(operation)).withIcon(index == 1 ? PixelMark.PLUS : PixelMark.LIST);
			action.active = canUseAutomation() && AgentControlActions.supports(agent, operation);
			addRenderableWidget(action);
		}
		addBackFooter();
	}

	private void initRemoveConfirm() {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) {
			show(Page.OVERVIEW);
			return;
		}
		AgentControlLayout layout = layout();
		int buttonWidth = Math.min(148, (layout.contentWidth() - GAP) / 2);
		int y = layout.footerY();
		addRenderableWidget(consoleButton("Keep agent", layout.contentLeft(), y, buttonWidth, ROW_HEIGHT,
				false, () -> show(Page.MANAGE)));
		ConsoleButton remove = dangerButton("Remove for good", layout.contentRight() - buttonWidth, y,
				buttonWidth, ROW_HEIGHT, this::submitConfirmedRemove).withIcon(PixelMark.BIN);
		remove.active = canControl();
		addRenderableWidget(remove);
	}

	/** The short form is for the smallest screens, where the long one would lose its On or Off. */
	private String progressLabel(boolean on, int room) {
		String label = "Tells you what it's doing: " + (on ? "On" : "Off");
		return ConsoleButton.fittedWidth(font, label, false) <= room ? label : "Tells you: " + (on ? "On" : "Off");
	}

	private void initManage() {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) {
			show(Page.OVERVIEW);
			return;
		}
		shownPlanWindowEnabled = dev.agaminggod.mineagen.client.control.LiveAgentWindows.planEnabled();
		shownTerminalEnabled = dev.agaminggod.mineagen.client.control.LiveAgentWindows.terminalEnabled();
		AgentControlLayout layout = layout();
		int x = layout.contentLeft();
		int width = layout.contentWidth();
		int top = bodyTop();
		int buttonWidth = (width - GAP * 2) / 3;
		int half = (width - GAP) / 2;
		// The one destructive action sits apart in the footer.
		addFormLabel("Work", x, top);
		int windowsTop = top + LABEL_HEIGHT + ROW_HEIGHT + FORM_GAP;
		addFormLabel("Live windows", x, windowsTop);
		int behaviourTop = windowsTop + LABEL_HEIGHT + ROW_HEIGHT + FORM_GAP;
		addFormLabel("Between tasks", x, behaviourTop);
		top += LABEL_HEIGHT;
		for (int index = 0; index < 3; index++) {
			String operation = List.of("stop", "resume", "respawn").get(index);
			String label = List.of("Pause", "Resume", "Respawn").get(index);
			ConsoleButton action = consoleButton(label,
					x + index * (buttonWidth + GAP), top, buttonWidth, ROW_HEIGHT, false,
					() -> submitAgentOperation(operation))
					.withIcon(List.of(PixelMark.BARS, PixelMark.ARROW, PixelMark.TURNING).get(index));
			action.active = canControl()
					&& (!operation.equals("resume") || canUseAutomation())
					&& AgentControlActions.supports(agent, operation);
			addRenderableWidget(action);
		}
		ConsoleButton automatic = consoleButton(
				progressLabel(agent.automaticProgress(), half),
				x, behaviourTop + LABEL_HEIGHT, half, ROW_HEIGHT, agent.automaticProgress(),
				() -> submitAgentOperation("auto"));
		automatic.active = canControl();
		addRenderableWidget(automatic);
		int removeWidth = ConsoleButton.fittedWidth(font, "Remove agent...", true) + 8;
		ConsoleButton remove = dangerButton("Remove agent...", layout.contentRight() - removeWidth, layout.footerY(),
				removeWidth, ROW_HEIGHT, this::confirmRemove).withIcon(PixelMark.BIN);
		remove.active = canControl();
		addRenderableWidget(remove);
		ConsoleButton planWindow = consoleButton("Plan window: " + (dev.agaminggod.mineagen.client.control.LiveAgentWindows.planEnabled() ? "On" : "Off"),
				x, windowsTop + LABEL_HEIGHT, half, ROW_HEIGHT,
				dev.agaminggod.mineagen.client.control.LiveAgentWindows.planEnabled(), () -> {
					if (!dev.agaminggod.mineagen.client.control.LiveAgentWindows.togglePlan(agent)) setFeedback("Desktop windows are unavailable in a headless client", true);
					rebuildWidgets();
				});
		planWindow.withIcon(PixelMark.MAP);
		planWindow.active = canControl();
		planWindow.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal("See its whole plan in its own window. Closing that doesn't stop it.")));
		addRenderableWidget(planWindow);
		ConsoleButton terminalWindow = consoleButton("Model terminal: " + (dev.agaminggod.mineagen.client.control.LiveAgentWindows.terminalEnabled() ? "On" : "Off"),
				x + half + GAP, windowsTop + LABEL_HEIGHT, half, ROW_HEIGHT,
				dev.agaminggod.mineagen.client.control.LiveAgentWindows.terminalEnabled(), () -> {
					if (!dev.agaminggod.mineagen.client.control.LiveAgentWindows.toggleTerminal(agent)) setFeedback("Desktop windows are unavailable in a headless client", true);
					rebuildWidgets();
				});
		terminalWindow.withIcon(PixelMark.PROMPT);
		terminalWindow.active = canControl();
		terminalWindow.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal("See everything it thinks and does, as it happens. Looking costs nothing.")));
		addRenderableWidget(terminalWindow);
		addBackFooter();
	}

	private void addOverviewFooter() {
		int y = layout().footerY();
		addRenderableWidget(ghostButton("Refresh", contentLeft() - 8, y, ConsoleButton.fittedWidth(font, "Refresh", true),
				ROW_HEIGHT, AgentControlClient::requestSnapshot).withIcon(PixelMark.TURNING));
		int backWidth = ConsoleButton.fittedWidth(font, "Back", true);
		addRenderableWidget(ghostButton("Back", contentRight() - backWidth + 8, y, backWidth, ROW_HEIGHT, this::navigateBack)
				.withIcon(PixelMark.BACK));
	}

	private void addCreateFooter() {
		int y = layout().footerY();
		int backWidth = ConsoleButton.fittedWidth(font, "Back", true);
		addRenderableWidget(ghostButton("Back", contentLeft() - 8, y, backWidth, ROW_HEIGHT, this::navigateBack)
				.withIcon(PixelMark.BACK));
		addRenderableWidget(ghostButton("Sign-in & keys", contentLeft() - 8 + backWidth + 8, y,
				ConsoleButton.fittedWidth(font, "Sign-in & keys", true), ROW_HEIGHT, () -> {
					keysReturn = Page.CREATE;
					show(Page.KEYS);
				})
				.withIcon(PixelMark.KEY));
		ConsoleButton create = primaryButton("Create agent", contentRight() - 124, y, 124, ROW_HEIGHT, this::submitSummon)
				.withIcon(PixelMark.SPARK);
		create.active = canControl() && !summonSubmission.claimed() && !AgentControlCatalog.isEmpty();
		addRenderableWidget(create);
	}

	private void addBackFooter() {
		int y = layout().footerY();
		addRenderableWidget(ghostButton("Back", contentLeft() - 8, y, ConsoleButton.fittedWidth(font, "Back", true),
				ROW_HEIGHT, this::navigateBack).withIcon(PixelMark.BACK));
	}

	/** Header row: mark and name left, the page's name where no page title has room; status and compute pill right. */
	private void renderShell(GuiGraphicsExtractor graphics) {
		AgentControlLayout layout = layout();
		int left = layout.contentLeft();
		int middle = layout.panelTop() + AgentControlLayout.HEADER_HEIGHT / 2 + 2;
		int x = left;
		graphics.text(font, ConsoleText.component("Mineagen"), x, middle - 4, TEXT, true);
		x += ConsoleText.width(font, "Mineagen");
		String crumb = crumb(layout);
		if (!crumb.isEmpty()) {
			ConsoleDraw.vhairline(graphics, x + 8, middle - 5, middle + 5, ConsoleTheme.HAIRLINE);
			graphics.text(font, ConsoleText.component(crumb), x + 16, middle - 4, MUTED, true);
			x += 16 + ConsoleText.width(font, crumb);
		}
		int right = layout.contentRight();
		renderStatus(graphics, x + 12, right, middle);
		ConsoleDraw.hairline(graphics, layout.panelLeft(), layout.panelRight(), layout.headerBottom(), ConsoleTheme.HAIRLINE);
	}

	/** None on the board, none where the page shows its own title. */
	private String crumb(AgentControlLayout layout) {
		if (page == Page.OVERVIEW || layout.roomy() && page != Page.ROSTER) return "";
		AgentControlAgent agent = selectedAgent();
		String name = agent == null ? "Agent" : agent.displayName();
		return switch (page) {
			case OVERVIEW -> "";
			case ROSTER -> tr("screen.mineagen.board.all_agents");
			case CREATE -> "New agent";
			case KEYS -> "Sign-in & keys";
			case TASK -> name;
			case MANAGE -> name;
			case REMOVE_CONFIRM -> "Remove " + name;
		};
	}

	private void renderHeader(GuiGraphicsExtractor graphics) {
		AgentControlLayout layout = layout();
		// The board names the selected agent in its live view.
		if (!layout.roomy() || page == Page.OVERVIEW) return;
		AgentControlAgent agent = selectedAgent();
		String title = switch (page) {
			case OVERVIEW, ROSTER -> "Your agents";
			case CREATE -> "New agent";
			case KEYS -> "Sign-in & keys";
			case TASK -> agent == null ? "Give a task" : "Give " + agent.displayName() + " a task";
			case MANAGE -> agent == null ? "Manage agent" : agent.displayName();
			case REMOVE_CONFIRM -> agent == null ? "Remove agent" : "Remove " + agent.displayName() + "?";
		};
		String help = switch (page) {
			case OVERVIEW, ROSTER -> snapshot == null || snapshot.agents().isEmpty()
					? "Agents play the game for you. Press New agent to bring one in."
					: snapshot.agents().size() + (snapshot.agents().size() == 1 ? " agent" : " agents") + ". Pick one to give it a task or manage it.";
			case CREATE -> "Pick its AI, give it a name, and drop it into your world.";
			case KEYS -> "How your agents' AI signs in.";
			case TASK -> agent == null ? "" : AgentControlPresentation.stateLabel(agent) + ". Ask for one thing at a time; you can add more after it.";
			case MANAGE -> agent == null ? "" : AgentControlPresentation.profileLabel(agent) + "  ·  " + AgentControlPresentation.stateLabel(agent);
			case REMOVE_CONFIRM -> "";
		};
		int x = page == Page.CREATE || page == Page.KEYS ? layout.formLeft() : layout.contentLeft();
		int available = page == Page.CREATE || page == Page.KEYS ? layout.formWidth() : layout.contentWidth();
		ConsoleDraw.title(graphics, font, fitStrong(title, Math.round(available / ConsoleDraw.TITLE_SIZE)), x, layout.contentTop() + 6, TEXT);
		graphics.text(font, ConsoleText.component(fit(help, available)), x, layout.contentTop() + 24, MUTED, true);
	}

	private String fitStrong(String value, int available) {
		if (ConsoleText.width(font, value) <= available) return value;
		int end = value.length();
		while (end > 0 && ConsoleText.width(font, value.substring(0, end) + "...") > available) end--;
		return value.substring(0, end) + "...";
	}

	private void renderOverview(GuiGraphicsExtractor graphics) {
		AgentControlLayout layout = layout();
		int top = bodyTop();
		if (snapshot == null) {
			Optional<String> error = AgentControlClient.snapshotError();
			renderEmptyState(graphics, layout.canvasLeft(), layout.canvasRight(), top,
					error.isPresent() ? tr("screen.mineagen.board.unreachable") : tr("screen.mineagen.board.loading"),
					error.orElse(""), error.isPresent() ? ERROR : MUTED);
			return;
		}
		if (snapshot.agents().isEmpty()) {
			renderEmptyState(graphics, layout.canvasLeft(), layout.canvasRight(), top, tr("screen.mineagen.board.empty.title"),
					firstStep(), MUTED);
			return;
		}
		AgentControlAgent selected = selectedAgent();
		if (selected == null) return;
		if (layout.splitWorkspace()) {
			int x = layout.contextLeft();
			int width = layout.contextWidth();
			int detailTop = top + 96;
			int detailBottom = layout.contentBottom();
			if (detailBottom - detailTop < 60) return;
			ConsoleDraw.vhairline(graphics, x, detailTop, detailBottom, ConsoleTheme.HAIRLINE);
			int inner = x + 12;
			ConsoleText.text(graphics, font, "Now", inner, detailTop + 10, MUTED);
			graphics.text(font, ConsoleText.component(fit(selected.displayName(), width - 24)), inner, detailTop + 23, TEXT, true);
			ConsoleText.text(graphics, font, AgentControlPresentation.profileLabel(selected), inner, detailTop + 36, MUTED);
			renderNowRows(graphics, selected, inner, detailTop + 48, x + width - 12, detailBottom - NOW_PAD, false, true);
			return;
		}
		if (overviewNow != null) renderNowCard(graphics, selected, overviewNow, true);
	}

	private void renderNowCard(GuiGraphicsExtractor graphics, AgentControlAgent agent, AgentControlLayout.Bounds area, boolean named) {
		ConsoleDraw.hairline(graphics, area.left(), area.right(), area.top(), ConsoleTheme.HAIRLINE);
		renderNowRows(graphics, agent, area.left() + 10, area.top() + NOW_PAD, area.right() - 10, area.bottom() - NOW_PAD, named, false);
	}

	/** The last decision comes as the bot's call itself, so it is put into words like the activity; a summary stays as written. */
	static String nowText(AgentNowCard.Row row) {
		if (row.kind() != AgentNowCard.Kind.DECISION || !row.text().matches("(?s)\\w+ \\{[\"}].*")) return row.text();
		ActivityText.Line line = ActivityText.of("tool", row.text());
		String name = line == null ? ActivityText.words(ActivityText.toolName(row.text())) : line.text();
		return name == null ? "" : name;
	}

	/** One line per row, or in the narrow context rail a label over up to two lines. */
	private void renderNowRows(GuiGraphicsExtractor graphics, AgentControlAgent agent, int left, int top, int right, int bottom,
			boolean named, boolean stacked) {
		List<AgentNowCard.Row> rows = AgentNowCard.rows(agent, stateMs(agent),
				AgentNowCard.Live.from(dev.agaminggod.mineagen.client.control.LiveAgentWindows.liveView(agent)));
		int labelColumn = 0;
		for (AgentNowCard.Row row : rows) labelColumn = Math.max(labelColumn, ConsoleText.width(font, row.label()));
		labelColumn += 6;
		int width = right - left;
		int y = top;
		for (AgentNowCard.Row row : rows) {
			int color = row.tone() == AgentControlPresentation.StateTone.NEUTRAL ? TEXT : ConsoleTheme.stateColor(row.tone());
			if (row.kind() == AgentNowCard.Kind.STATE) {
				if (y + NOW_ROW > bottom) return;
				ConsoleDraw.StateMark mark = ConsoleDraw.stateMark(agent.state());
				mark.shape().drawIn(graphics, left, y + 1, ConsoleDraw.STATE_MARK_SIZE, mark.color());
				String text = named ? agent.displayName() + " · " + row.text() : row.text();
				graphics.text(font, ConsoleText.component(fit(text, width - 16)), left + 16, y + 2, color, true);
				y += NOW_ROW + (stacked ? 4 : 0);
				continue;
			}
			if (stacked) {
				List<String> lines = twoLines(nowText(row), width);
				if (y + 9 + lines.size() * 10 > bottom) return;
				ConsoleText.text(graphics, font, row.label(), left, y, MUTED);
				for (int index = 0; index < lines.size(); index++) {
					graphics.text(font, ConsoleText.component(lines.get(index)), left, y + 9 + index * 10, color, true);
				}
				y += 9 + lines.size() * 10 + 3;
				continue;
			}
			if (y + NOW_ROW > bottom) return;
			ConsoleText.text(graphics, font, row.label(), left, y + 3, MUTED);
			graphics.text(font, ConsoleText.component(fit(nowText(row), width - labelColumn)), left + labelColumn, y + 2, color, true);
			y += NOW_ROW;
		}
	}

	/** Broken at a space where one fits; the rest cut with "...". */
	private List<String> twoLines(String text, int width) {
		if (font.width(text) <= width) return List.of(text);
		String first = font.plainSubstrByWidth(text, width);
		int space = first.lastIndexOf(' ');
		if (space > first.length() / 2) first = first.substring(0, space);
		return List.of(first, fit(text.substring(first.length()).trim(), width));
	}

	/** -1 when not known. */
	private static long stateMs(AgentControlAgent agent) {
		return STATE_CLOCK.durationMs(agent.agentId(), agent.state(), System.currentTimeMillis());
	}

	private void renderEmptyState(GuiGraphicsExtractor graphics, int left, int right, int top, String title, String detail, int detailColor) {
		renderEmptyStateAt(graphics, left, right, top + Math.max(16, (layout().contentBottom() - top) / 2 - 30), title, detail, detailColor);
	}

	private List<String> emptyDetail(String detail, int room) {
		return capBannerLines(wrap(detail, room), 2, room, value -> ConsoleText.width(font, value));
	}

	private void renderEmptyStateAt(GuiGraphicsExtractor graphics, int left, int right, int y, String title, String detail, int detailColor) {
		int center = (left + right) / 2;
		ConsoleDraw.well(graphics, center - 9, y + 14, 18, 18, ConsoleTheme.TRACK);
		PixelMark.PERSON.drawIn(graphics, center - 9, y + 14, 18, MUTED);
		Component heading = ConsoleText.component(title);
		graphics.text(font, heading, center - font.width(heading) / 2, y + 42, TEXT, true);
		if (detail.isBlank()) return;
		List<String> lines = emptyDetail(detail, right - left);
		for (int index = 0; index < lines.size(); index++) ConsoleText.centered(graphics, font, lines.get(index), center, y + 56 + index * 11, detailColor);
	}

	private void renderCreate(GuiGraphicsExtractor graphics) {
		AgentControlLayout scrollLayout = layout();
		if (createScroll < createScrollMaximum) {
			PixelMark.DOWN.draw(graphics, (scrollLayout.contentLeft() + scrollLayout.contentRight()) / 2 - 3, scrollLayout.contentBottom(), MUTED);
		}
		if (!AgentControlCatalog.isEmpty()) return;
		AgentControlLayout layout = layout();
		int x = layout.formLeft();
		int width = layout.formWidth();
		int y = emptyCreateTop;
		// With the coordinator down nothing can scan, so its own reason is the answer,
		// not "no tool found", which sends a player with working tools to the wrong place.
		if (snapshot != null && status().danger() && !snapshot.automationAvailable() && bannerHoldsAll()) return;
		String message = snapshot != null && !snapshot.automationAvailable() ? cannotThink(snapshot, "Codex and Claude Code show up here in a moment.")
				: noAiReason(AgentControlCatalog.providerRows(), AgentControlClient.canSaveProviderApiKey());
		int color = snapshot != null && !snapshot.automationAvailable() && !snapshot.automationStarting() ? ERROR : MUTED;
		graphics.textWithWordWrap(font, ConsoleText.component(message), x, y, width, color);
	}

	private void renderTask(GuiGraphicsExtractor graphics) {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) return;
		AgentControlLayout layout = layout();
		if (aiAway()) {
			boolean waking = snapshot == null || snapshot.automationStarting();
			String text = waking ? WAKING + " You can give them a task in a moment." : CANNOT_THINK;
			if (ConsoleText.width(font, text) > layout.contentWidth()) text = WAKING;
			graphics.text(font, ConsoleText.component(text), contentLeft(),
					layout.contentBottom() - ROW_HEIGHT - 14, waking ? MUTED : ERROR, true);
		}
	}

	private void renderManage(GuiGraphicsExtractor graphics) {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) return;
		AgentControlLayout layout = layout();
		// Short panels show no title; the breadcrumb names the agent.
		AgentControlLayout.Bounds now = manageNowBounds(layout);
		if (now != null) renderNowCard(graphics, agent, now, false);
	}

	private void renderRemoveConfirm(GuiGraphicsExtractor graphics) {
		AgentControlAgent agent = selectedAgent();
		if (agent == null) return;
		AgentControlLayout layout = layout();
		int left = layout.contentLeft();
		int top = bodyTop();
		int width = layout.contentWidth();
		ConsoleDraw.surface(graphics, left, top, width, 60, ConsoleTheme.DANGER_SURFACE);
		PixelMark.BIN.drawIn(graphics, left + 14, top + 12, 12, ERROR);
		graphics.text(font, ConsoleText.component("Remove " + fit(agent.displayName(), width - 60)), left + 34, top + 14, TEXT, true);
		// On the smallest screens the first sentence takes both lines.
		List<String> lines = new ArrayList<>(wrap("It leaves your world for good, and its saved progress goes too.", width - 34 - 8));
		lines.add("Press Keep agent if you've changed your mind.");
		for (int index = 0; index < 2; index++) ConsoleText.text(graphics, font, lines.get(index), left + 34, top + 30 + index * 12, MUTED);
	}

	private void renderInputSurfaces(GuiGraphicsExtractor graphics) {
		if (promptInput == null) return;
		int x = promptInput.getX() - 6;
		int y = promptInput.getY() - 6;
		int w = promptInput.getWidth() + 12;
		int h = promptInput.getHeight() + 12;
		ConsoleDraw.well(graphics, x, y, w, h, ConsoleTheme.TRACK);
		if (promptInput.isFocused()) ConsoleDraw.ring(graphics, x, y, w, h, ConsoleTheme.FOCUS);
	}

	/** The short text is what the header shows while the banner holds the full text. */
	record Status(String text, int color, String shortText, boolean danger) {
	}

	private Status status() {
		if (!feedback.isBlank()) {
			AgentControlResult.Tone tone = feedbackTone(feedbackError, feedbackConfirmed);
			String shortText = switch (tone) {
				case REFUSED -> "Not done";
				case SUCCESS -> "Done";
				case PENDING -> "Working...";
			};
			return new Status(feedback, toneColor(tone), shortText, feedbackError);
		}
		if (mutationState.mutationPending()) {
			return new Status("Waiting for your world...", toneColor(AgentControlResult.Tone.PENDING), "Waiting...", false);
		}
		if (snapshot == null) return new Status("Connecting", ConsoleTheme.WARNING, "Connecting", false);
		if (!snapshot.canControl()) {
			return new Status(lookOnly(), ConsoleTheme.WARNING, "View only", false);
		}
		if (!snapshot.automationAvailable()) return automationStatus(snapshot);
		return new Status("Online", SUCCESS, "Online", false);
	}

	/** The host of a world without cheats is an operator nowhere, so that word would send them nowhere. */
	private static String lookOnly() {
		return AgentControlClient.canSaveProviderApiKey() ? "Cheats are off, so you can only look. "
				+ dev.agaminggod.mineagen.client.compat.McClientCompat.allowCheats(AgentControlClient.hardcoreWorld()) : LOOK_ONLY;
	}

	/** Why no AI can be picked, and the way to one. {@code host}: this player's own computer runs the world. */
	static String noAiReason(List<dev.agaminggod.mineagen.control.AgentControlProvider> rows, boolean host) {
		if (rows.isEmpty()) return NO_AI;
		if (rows.stream().anyMatch(row -> row.installed() == null)) return CHECKING;
		if (rows.stream().allMatch(row -> Boolean.FALSE.equals(row.installed()))) return NO_AI;
		return host ? SIGN_IN_FIRST : SIGN_IN_THERE;
	}

	/** The first page without agents: the first step this player has to take. */
	static String firstStepKey(List<dev.agaminggod.mineagen.control.AgentControlProvider> rows, boolean anyReady, boolean host) {
		if (anyReady || rows.isEmpty() || rows.stream().anyMatch(row -> row.installed() == null)) return "screen.mineagen.board.empty.detail";
		if (rows.stream().allMatch(row -> Boolean.FALSE.equals(row.installed()))) return "screen.mineagen.board.empty.install";
		return host ? "screen.mineagen.board.empty.sign_in" : "screen.mineagen.board.empty.sign_in_there";
	}

	private static String firstStep() {
		return tr(firstStepKey(AgentControlCatalog.providerRows(), !AgentControlCatalog.isEmpty(), AgentControlClient.canSaveProviderApiKey()));
	}

	/** Red only when automation has failed; while it starts, the same tone as connecting to the server. */
	static Status automationStatus(AgentControlSnapshot snapshot) {
		return snapshot.automationStarting()
				? new Status("Starting", ConsoleTheme.WARNING, "Starting", false)
				: new Status(cannotThink(snapshot, ""), ERROR, "Away", true);
	}

	/** Why the agents can't take a task: still waking up, followed by {@code whenWaking}, or away with what to do about it. */
	static String cannotThink(AgentControlSnapshot snapshot, String whenWaking) {
		if (snapshot == null || snapshot.automationStarting()) return WAKING + " " + whenWaking;
		if (!snapshot.canControl()) return lookOnly();
		return CANNOT_THINK + " " + plainReason(snapshot.automationStatus().replaceFirst("^Automation is offline[.:] *", ""));
	}

	private static final String LOG = "the reason is in logs/mineagen-coordinator-error.log or logs/latest.log.";
	private static final java.util.regex.Pattern STOPPED_OFTEN = java.util.regex.Pattern.compile("^Coordinator stopped repeatedly; retrying every (\\d+ minutes)\\..*");

	/** The server's reason in a player's words. One that names what is missing, such as Node.js, stays as it is. */
	private static String plainReason(String reason) {
		var often = STOPPED_OFTEN.matcher(reason);
		if (often.matches()) return "They stopped several times in a row, so they try again every " + often.group(1) + "; " + LOG;
		if (reason.startsWith("Minecraft is set not to start the coordinator")) return "This Minecraft is set not to start them on its own.";
		// The bridge could not open, which leaves nothing in the log.
		if (reason.startsWith("Restart Minecraft after checking the bridge")) return "Restart Minecraft to wake them up.";
		return reason.isBlank() || reason.startsWith("Restart Minecraft after") ? "Restart Minecraft to wake them up; if that doesn't help, " + LOG : reason;
	}

	/** Only a server-confirmed line is a success; a line the screen wrote itself is pending. */
	static AgentControlResult.Tone feedbackTone(boolean error, boolean confirmed) {
		return error ? AgentControlResult.Tone.REFUSED : confirmed ? AgentControlResult.Tone.SUCCESS : AgentControlResult.Tone.PENDING;
	}

	static int toneColor(AgentControlResult.Tone tone) {
		return switch (tone) {
			case PENDING -> MUTED;
			case SUCCESS -> ConsoleTheme.SUCCESS;
			case REFUSED -> ConsoleTheme.ERROR;
		};
	}

	private int headerStatusLeft(AgentControlLayout layout) {
		int x = layout.contentLeft() + ConsoleText.width(font, "Mineagen");
		String crumb = crumb(layout);
		if (!crumb.isEmpty()) x += 16 + ConsoleText.width(font, crumb);
		return x + 12;
	}

	private int headerStatusRight(AgentControlLayout layout) {
		return layout.contentRight();
	}

	/** None when the text fits on the header line. */
	private List<String> bannerLines() {
		if (font == null) return List.of();
		AgentControlLayout base = AgentControlLayout.calculate(width, height);
		if (page == Page.OVERVIEW) {
			Status status = status();
			if (quiet(status)) return List.of();
			int room = Math.max(24, MissionBoardLayout.calculate(width, height).window().width() - BANNER_PAD * 2 - 6);
			java.util.function.ToIntFunction<String> wide = value -> ConsoleText.width(font, value);
			return capBannerLines(AgentControlResult.wrap(status.text(), room, wide), 3, room, wide);
		}
		String text = status().text();
		int headerRoom = Math.max(24, headerStatusRight(base) - headerStatusLeft(base) - 10);
		if (ConsoleText.width(font, text) <= headerRoom) return List.of();
		java.util.function.ToIntFunction<String> measure = value -> ConsoleText.width(font, value);
		return capBannerLines(AgentControlResult.wrap(text, bannerTextWidth(base), measure), maxBannerLines(width, height),
				bannerTextWidth(base), measure);
	}

	/** What a rebuild would reserve: nothing on the first page while its window can carry the message. */
	private int shownInset() {
		if (page == Page.OVERVIEW && MissionBoardLayout.calculate(width, height).window().height() > 0) return 0;
		return bannerInset(bannerLines().size());
	}

	/** The Manage page is the tallest fixed page. */
	static int manageRowsBottom(AgentControlLayout layout) {
		return bodyTop(layout) + 3 * (LABEL_HEIGHT + ROW_HEIGHT + FORM_GAP) - FORM_GAP;
	}

	/** Most banner lines (up to 3) that keep the Manage page above the footer; 0 means no banner. */
	static int maxBannerLines(int screenWidth, int screenHeight) {
		for (int lines = 3; lines > 0; lines--) {
			AgentControlLayout with = AgentControlLayout.calculate(screenWidth, screenHeight, bannerInset(lines));
			if (manageRowsBottom(with) <= with.footerY()) return lines;
		}
		return 0;
	}

	/** The last kept line carries the rest, shortened with "...". */
	static List<String> capBannerLines(List<String> lines, int max, int width, java.util.function.ToIntFunction<String> measure) {
		if (lines.size() <= max) return lines;
		if (max == 0) return List.of();
		List<String> kept = new java.util.ArrayList<>(lines.subList(0, max - 1));
		String rest = String.join(" ", lines.subList(max - 1, lines.size()));
		int end = rest.length();
		while (end > 0 && measure.applyAsInt(rest.substring(0, end) + "...") > width) end--;
		kept.add(ConsoleText.atWord(rest, end) + "...");
		return List.copyOf(kept);
	}

	static final int BANNER_LINE = 10;
	static final int BANNER_PAD = 5;

	static int bannerTextWidth(AgentControlLayout layout) {
		return Math.max(1, layout.contentWidth() - BANNER_PAD * 2);
	}

	/** Includes the 4-pixel gap to the content. */
	static int bannerInset(int lines) {
		return lines <= 0 ? 0 : lines * BANNER_LINE + BANNER_PAD * 2 + 4;
	}

	static AgentControlLayout.Bounds bannerBounds(AgentControlLayout layout, int lines) {
		int top = layout.headerBottom() + 4;
		return new AgentControlLayout.Bounds(layout.contentLeft(), top, layout.contentRight(), top + Math.max(0, bannerInset(lines) - 4));
	}

	private void renderBanner(GuiGraphicsExtractor graphics) {
		List<String> lines = bannerLines();
		if (!bannerHolds(lines)) return;
		Status status = status();
		AgentControlLayout layout = layout();
		int shown = lines.size();
		AgentControlLayout.Bounds area = bannerBounds(layout, shown);
		ConsoleDraw.surface(graphics, area.left(), area.top(), area.width(), area.height(),
				status.danger() ? ConsoleTheme.DANGER_SURFACE : ConsoleTheme.SURFACE);
		for (int index = 0; index < shown; index++) {
			graphics.text(font, ConsoleText.component(lines.get(index)), area.left() + BANNER_PAD,
					area.top() + BANNER_PAD + index * BANNER_LINE, status.danger() ? TEXT : status.color(), true);
		}
	}

	/** While a focused text box defers the rebuild, the header shows the text shortened instead. */
	/** False too when a small screen cut the text short. */
	private boolean bannerHoldsAll() {
		List<String> lines = bannerLines();
		return bannerHolds(lines) && lines.equals(AgentControlResult.wrap(status().text(), bannerTextWidth(AgentControlLayout.calculate(width, height)),
				value -> ConsoleText.width(font, value)));
	}

	private boolean bannerHolds(List<String> lines) {
		return !lines.isEmpty() && builtBannerInset >= bannerInset(lines.size());
	}

	private int renderStatus(GuiGraphicsExtractor graphics, int minimumX, int right, int middle) {
		Status status = status();
		int room = Math.max(24, right - minimumX - 10);
		// Text too long for the header shows whole in the banner; the header names only its kind.
		String shown = bannerHolds(bannerLines()) ? fit(status.shortText(), room) : fit(status.text(), room);
		int textWidth = ConsoleText.width(font, shown);
		// All well is a muted word; only news takes the status colour.
		boolean quiet = status.color() == SUCCESS && "Online".equals(status.text());
		graphics.text(font, ConsoleText.component(shown), right - textWidth, middle - 4, quiet ? MUTED : status.color(), true);
		ConsoleDraw.surface(graphics, right - textWidth - 8, middle - 2, 4, 4, status.color());
		return right - textWidth - 8;
	}

	private void submitSummon() {
		String command;
		try {
			name = nameInput.getValue();
			command = AgentControlCommandBuilder.summon(
					provider, model, reasoning, serviceTier, name, gameMode);
		} catch (IllegalArgumentException exception) {
			setFeedback(exception.getMessage(), true);
			return;
		}
		dispatchSummonOnce(
				summonSubmission,
				() -> send(command, "Creating agent..."),
				() -> {
					rememberPreferences();
					onClose();
				}
		);
	}

	private void submitPrompt(String operation) {
		AgentControlAgent agent = pageAgent();
		if (agent == null) return;
		if (rejectPendingMutation()) return;
		if (!canUseAutomation()) {
			setFeedback(cannotThink(snapshot, "Try again in a few seconds."), true);
			return;
		}
		try {
			prompt = promptInput.getValue();
			send(AgentControlCommandBuilder.prompt(operation, agent.agentId(), prompt), "Sending task...");
		} catch (IllegalArgumentException exception) {
			setFeedback(exception.getMessage(), true);
		}
	}

	private void submitAgentOperation(String operation) {
		AgentControlAgent agent = pageAgent();
		if (agent == null) return;
		send(AgentControlCommandBuilder.agent(operation, agent.agentId()), "Updating " + agent.displayName() + "...");
	}

	private void confirmRemove() {
		if (selectedAgent() != null) show(Page.REMOVE_CONFIRM);
	}

	private void submitConfirmedRemove() {
		AgentControlAgent agent = pageAgent();
		if (agent == null) {
			show(Page.OVERVIEW);
			setFeedback("That agent is already gone. Nothing was removed.", true);
			return;
		}
		page = Page.OVERVIEW;
		rebuildWidgets();
		send(AgentControlCommandBuilder.agent("remove", agent.agentId()),
				"Removing " + agent.displayName() + "...");
	}

	private boolean send(String command, String pendingMessage) {
		if (rejectPendingMutation()) return false;
		if (!serverCanControl()) {
			setFeedback(lookOnly(), true);
			return false;
		}
		OptionalLong receipt = AgentControlClient.sendCommandWithReceipt(command);
		if (receipt.isPresent()) {
			mutationState = mutationState.beginMutation(receipt.getAsLong());
			setFeedback(pendingMessage, false);
			rebuildWidgets();
			return true;
		}
		setFeedback("This server doesn't have a matching Mineagen, so there's nothing to control.", true);
		return false;
	}

	private boolean rejectPendingMutation() {
		if (!mutationState.mutationPending()) return false;
		setFeedback("Hang on, your last change is still going through.", true);
		return true;
	}

	private void show(Page next) {
		Page destination = next;
		clearKeyDraft();
		createScroll = 0;
		consentPending = false;
		pageAgentId = isAgentPage(destination) ? managementSelection.selectedAgentId() : "";
		page = destination;
		menuOpen = false;
		feedback = "";
		rebuildWidgets();
	}

	private void setFeedback(String message, boolean error) {
		feedback = Objects.requireNonNullElse(message, "");
		feedbackError = error;
		feedbackConfirmed = false;
	}

	private void rememberPreferences() {
		AgentControlClient.rememberPreferences(provider, model);
	}

	/** Re-validates against a refreshed catalog without discarding live choices. */
	private void normalizeCreateSelection() {
		if (AgentControlCatalog.isEmpty()) return;
		CreateSelection normalized = normalizeCreateSelection(provider, model, reasoning, serviceTier);
		provider = normalized.provider();
		model = normalized.model();
		reasoning = normalized.reasoning();
		serviceTier = normalized.serviceTier();
		if (AgentControlClient.catalogAuthoritative()) rememberPreferences();
	}

	/** Remembered provider and model when still offered; catalog defaults for thinking depth and speed. */
	static CreateSelection normalizeCreateSelection(String provider, String model) {
		// Nothing discovered yet: keep the remembered choice until a catalog can confirm it.
		if (AgentControlCatalog.isEmpty()) return new CreateSelection(provider, model, "", "");
		List<String> providers = AgentControlCatalog.providers();
		String normalizedProvider = providers.contains(provider) ? provider : providers.getFirst();
		List<String> models = AgentControlCatalog.models(normalizedProvider);
		String normalizedModel = models.contains(model)
				? model : AgentControlCatalog.defaultModel(normalizedProvider);
		return new CreateSelection(normalizedProvider, normalizedModel,
				AgentControlCatalog.defaultReasoning(normalizedProvider, normalizedModel),
				AgentControlCatalog.defaultServiceTier(normalizedProvider, normalizedModel));
	}

	static CreateSelection normalizeCreateSelection(
			String provider,
			String model,
			String reasoning,
			String serviceTier
	) {
		CreateSelection defaults = normalizeCreateSelection(provider, model);
		if (AgentControlCatalog.isEmpty()) return new CreateSelection(provider, model, reasoning, serviceTier);
		List<String> efforts = AgentControlCatalog.reasoningEfforts(defaults.provider(), defaults.model());
		List<String> tiers = AgentControlCatalog.serviceTiers(defaults.provider(), defaults.model());
		return new CreateSelection(defaults.provider(), defaults.model(),
				efforts.contains(reasoning) ? reasoning : defaults.reasoning(),
				tiers.contains(serviceTier) ? serviceTier : defaults.serviceTier());
	}

	private AgentControlAgent selectedAgent() {
		if (snapshot == null || managementSelection.selectedAgentId().isBlank()) return null;
		AgentControlAgent selected = snapshot.agents().stream()
				.filter(agent -> agent.agentId().equals(managementSelection.selectedAgentId())).findFirst().orElse(null);
		return selected;
	}

	private void selectAgent(String agentId) {
		if (snapshot == null) return;
		managementSelection.select(agentId, snapshot.agents());
		rosterState.focus(managementSelection.selectedAgentId());
		AgentControlAgent shown = selectedAgent();
		dev.agaminggod.mineagen.client.control.LiveAgentWindows.select(shown);
		if (shown != null && minecraft != null) road.read(minecraft, shown);
	}

	private boolean filtersVisible() {
		return snapshot != null && AgentControlLayout.rosterFiltersVisible(snapshot.agents().size());
	}

	private List<String> providerOptions() {
		List<String> options = new ArrayList<>();
		options.add("");
		for (AgentRosterEntry entry : rosterEntries) {
			if (options.stream().noneMatch(value -> value.equalsIgnoreCase(entry.provider()))) {
				options.add(entry.provider());
			}
		}
		return List.copyOf(options);
	}

	private List<String> stateOptions() {
		List<String> options = new ArrayList<>();
		options.add("");
		for (AgentRosterEntry entry : rosterEntries) {
			if (options.stream().noneMatch(value -> value.equalsIgnoreCase(entry.state()))) {
				options.add(entry.state());
			}
		}
		return List.copyOf(options);
	}

	private void applyRosterFilter(AgentRosterFilter filter) {
		setRosterFilterWithoutRebuild(filter);
		selectAgent(rosterState.focusedId());
		rebuildWidgets();
	}

	private void setRosterFilterWithoutRebuild(AgentRosterFilter filter) {
		AgentRosterFilter nextFilter = Objects.requireNonNull(filter, "roster filter must not be null");
		int currentPage = rosterState.page(1).page();
		int nextPage = AgentControlLayout.rosterPageAfterFilterUpdate(rosterFilter, nextFilter, currentPage);
		rosterFilter = nextFilter;
		rosterState.setFilter(rosterFilter);
		if (nextPage != currentPage) rosterState.setPage(nextPage, 1);
		boolean focusVisible = rosterEntries.stream()
				.anyMatch(entry -> entry.id().equals(rosterState.focusedId()) && rosterFilter.matches(entry));
		if (!focusVisible) {
			rosterEntries.stream().filter(rosterFilter::matches).findFirst()
					.ifPresent(entry -> rosterState.focus(entry.id()));
		}
	}

	private void normalizeRosterFilterOptions() {
		String provider = providerOptions().stream()
				.anyMatch(value -> value.equalsIgnoreCase(rosterFilter.provider())) ? rosterFilter.provider() : "";
		String state = stateOptions().stream()
				.anyMatch(value -> value.equalsIgnoreCase(rosterFilter.state())) ? rosterFilter.state() : "";
		setRosterFilterWithoutRebuild(new AgentRosterFilter(rosterFilter.query(), provider, state));
	}

	/** Each entry carries the agent's raw lifecycle state beside its label. */
	static List<AgentRosterEntry> rosterEntries(AgentControlSnapshot snapshot) {
		List<AgentRosterEntry> entries = new ArrayList<>();
		for (AgentControlAgent agent : snapshot.agents()) {
			entries.add(new AgentRosterEntry(
					agent.agentId(),
					agent.displayName(),
					agent.provider(),
					AgentModelNames.shortLabel(agent.provider(), agent.model()),
					AgentControlPresentation.stateLabel(agent),
					true,
					"",
					agent.state()
			));
		}
		return List.copyOf(entries);
	}

	private static Map<String, AgentVisualIdentity.Resolved> rosterVisuals(AgentControlSnapshot snapshot) {
		Map<String, AgentVisualIdentity.Resolved> visuals = new LinkedHashMap<>();
		for (AgentControlAgent agent : snapshot.agents()) {
			AgentVisualIdentity.Resolved previous = visuals.put(
					agent.agentId(),
					AgentVisualIdentity.resolve(agent.provider(), agent.model(), agent.skinVariant())
			);
			if (previous != null) throw new IllegalArgumentException("Duplicate agent roster ID: " + agent.agentId());
		}
		return Map.copyOf(visuals);
	}

	private MultiLineEditBox multiLineInput(
			int x,
			int y,
			int width,
			int height,
			String narration,
			String placeholder
	) {
		MultiLineEditBox input = MultiLineEditBox.builder()
				.setX(x)
				.setY(y)
				.setPlaceholder(Component.literal(placeholder))
				.setTextColor(TEXT)
				.setTextShadow(false)
				.setCursorColor(ACCENT)
				.setShowBackground(false)
				.setShowDecorations(false)
				.build(font, width, height, Component.literal(narration));
		input.setCharacterLimit(AgentConstants.MAX_PROMPT_LENGTH);
		input.setLineLimit(Math.max(2, height / 12));
		input.setValue(prompt);
		input.setValueListener(value -> prompt = value);
		return input;
	}

	private ConsoleEditBox consoleEditBox(
			int x,
			int y,
			int width,
			int height,
			String identity,
			Component placeholder
	) {
		return new ConsoleEditBox(font, x, y, width, height,
				Component.translatable("screen.mineagen.name"), placeholder, identity);
	}

	private ConsoleButton consoleButton(
			String label,
			int x,
			int y,
			int width,
			int height,
			boolean selected,
			Runnable action
	) {
		return consoleButton(Component.literal(label), x, y, width, height, selected, action);
	}

	private ConsoleButton consoleButton(
			Component label, int x, int y, int width, int height, boolean selected, Runnable action
	) {
		return new ConsoleButton(font, x, y, width, height, label, selected, ACCENT, action);
	}

	private ConsoleButton primaryButton(
			String label, int x, int y, int width, int height, Runnable action
	) {
		return new ConsoleButton(font, x, y, width, height, Component.literal(label), false, ACCENT,
				ConsoleButton.Tone.PRIMARY, action);
	}

	private ConsoleButton ghostButton(
			String label, int x, int y, int width, int height, Runnable action
	) {
		return new ConsoleButton(font, x, y, width, height, Component.literal(label), false, ACCENT,
				ConsoleButton.Tone.GHOST, action);
	}

	private ConsoleButton dangerButton(
			String label, int x, int y, int width, int height, Runnable action
	) {
		return new ConsoleButton(font, x, y, width, height, Component.literal(label), false, ACCENT,
				ConsoleButton.Tone.DANGER, action);
	}

	private boolean canControl() {
		return serverCanControl() && !mutationState.mutationPending();
	}

	private boolean serverCanControl() {
		return snapshot != null && snapshot.canControl();
	}

	/** The AI side is starting or down. An order on its way, or only being allowed to look, is not that. */
	private boolean aiAway() {
		return snapshot == null || !snapshot.automationAvailable();
	}

	private boolean canUseAutomation() {
		return canControl() && snapshot.automationAvailable();
	}

	private int contentLeft() {
		return layout().contentLeft();
	}

	private int contentRight() {
		return layout().contentRight();
	}

	private AgentControlLayout layout() {
		return page == Page.OVERVIEW ? AgentControlLayout.calculateBoard(width, height, builtBannerInset)
				: AgentControlLayout.calculate(width, height, builtBannerInset);
	}

	private static String capitalize(String value) {
		if (value == null || value.isBlank()) return "";
		return Character.toUpperCase(value.charAt(0)) + value.substring(1).toLowerCase(Locale.ROOT);
	}

	private String fit(String value, int available) {
		return ConsoleText.fit(font, value, available);
	}

	record CreateSelection(String provider, String model, String reasoning, String serviceTier) {
	}

	static boolean dispatchSummonOnce(
			SingleSubmissionGate gate,
			BooleanSupplier dispatch,
			Runnable onAccepted
	) {
		Objects.requireNonNull(gate, "gate must not be null");
		Objects.requireNonNull(dispatch, "dispatch must not be null");
		Objects.requireNonNull(onAccepted, "accepted callback must not be null");
		if (!gate.tryClaim()) return false;
		if (!dispatch.getAsBoolean()) {
			gate.release();
			return false;
		}
		onAccepted.run();
		return true;
	}

	static final class SingleSubmissionGate {
		private final AtomicBoolean claimed = new AtomicBoolean();

		boolean tryClaim() {
			return claimed.compareAndSet(false, true);
		}

		boolean claimed() {
			return claimed.get();
		}

		void release() {
			claimed.set(false);
		}
	}

	private record FormLabel(String text, int x, int y) {
	}

	private enum Page {
		OVERVIEW,
		/** The board's "All" link opens it. */
		ROSTER,
		CREATE,
		KEYS,
		TASK,
		MANAGE,
		REMOVE_CONFIRM
	}
}
