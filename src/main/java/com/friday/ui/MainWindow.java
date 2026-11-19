package com.friday.ui;

import com.friday.assistant.AssistantStateController;
import com.friday.command.CommandCoordinator;
import com.friday.command.CommandEngine;
import com.friday.command.CommandStatus;
import com.friday.ui.actions.GreetingAndActionsPanel;
import com.friday.ui.dock.BottomDock;
import com.friday.ui.header.HeaderArea;
import com.friday.ui.hologram.HologramAssistantView;
import com.friday.ui.navigation.LeftNavigationBar;
import com.friday.ui.panels.NotesPanel;
import com.friday.ui.panels.StateControlBar;
import com.friday.ui.panels.SystemStatusPanel;
import com.friday.ui.panels.TasksPanel;
import com.friday.ui.panels.WaveformMicPanel;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

/**
 * Main HUD Window Layout bringing together the full-screen futuristic holographic
 * assistant interface.
 *
 * The {@link AssistantStateController} is created here and passed down to all
 * components that need real state/amplitude data.  Call {@link #shutdown()} when
 * the stage is closing so audio resources are released cleanly.
 */
public final class MainWindow extends BorderPane {

    /** Shared controller — owns the state machine and audio services. */
    private final AssistantStateController stateController;
    private final CommandCoordinator commandCoordinator;

    /** Hold a reference so we can call shutdown(). */
    private final HologramAssistantView hologramView;
    private final SystemStatusPanel systemStatusPanel;

    /**
     * Confirmation bar — shown when a sensitive command is awaiting approval.
     * Hidden when no confirmation is pending. Runs all actions on the FX thread.
     */
    private HBox confirmBar;
    private Button confirmButton;
    private Button cancelButton;

    public MainWindow(Stage stage) {
        getStyleClass().add("window-root");

        // ── Create the shared controller first ──────────────────────────────
        stateController = new AssistantStateController();
        commandCoordinator = new CommandCoordinator(stateController, new CommandEngine());

        // ── Wire confirmation bar buttons ────────────────────────────────────
        // Buttons are created here so createCenterHudLayout() can embed them.
        // Actions run on the FX thread (Button.onAction fires on FX thread by contract).
        confirmButton = new Button("✓ Confirm");
        confirmButton.getStyleClass().add("confirm-btn");
        cancelButton = new Button("✗ Cancel");
        cancelButton.getStyleClass().add("cancel-btn");

        confirmButton.setOnAction(e -> {
            commandCoordinator.confirm();
            setConfirmBarVisible(false);
        });
        cancelButton.setOnAction(e -> {
            commandCoordinator.cancel();
            setConfirmBarVisible(false);
        });

        confirmBar = new HBox(12, confirmButton, cancelButton);
        confirmBar.setAlignment(Pos.CENTER);
        confirmBar.getStyleClass().add("confirm-bar");
        setConfirmBarVisible(false); // hidden until a REQUIRES_CONFIRMATION result arrives

        // Result listener — called on the FX thread by CommandCoordinator.
        // Shows the bar when a sensitive command requires approval; hides it on any other outcome.
        commandCoordinator.addResultListener(result -> {
            if (result != null && result.getStatus() == CommandStatus.REQUIRES_CONFIRMATION) {
                setConfirmBarVisible(true);
            } else {
                setConfirmBarVisible(false);
            }
        });

        // ── 1. Top Section: Title Bar + HUD Header ───────────────────────────
        VBox topContainer = new VBox();
        TitleBar titleBar = new TitleBar(stage);
        HeaderArea headerArea = new HeaderArea();
        topContainer.getChildren().addAll(titleBar, headerArea);
        setTop(topContainer);

        // ── 2. Left Section: Vertical Navigation Pills ───────────────────────
        LeftNavigationBar leftNav = new LeftNavigationBar();
        setLeft(leftNav);

        // ── 3. Center HUD Workspace (hologram + side panels) ─────────────────
        hologramView = new HologramAssistantView(stateController);
        StackPane centerStack = createCenterHudLayout(hologramView);
        setCenter(centerStack);

        // ── 4. Bottom Section: System Status + Dock + Waveform Mic ───────────
        systemStatusPanel = new SystemStatusPanel();
        HBox bottomBar = createBottomBar();
        setBottom(bottomBar);

        // ── 5. Wire stage close → resource cleanup ────────────────────────────
        stage.setOnCloseRequest(e -> shutdown());
    }

    /** Called on window close. Stops animations, background polling, and releases audio resources. */
    public void shutdown() {
        hologramView.shutdown();
        stateController.shutdown();
        if (systemStatusPanel != null) {
            systemStatusPanel.shutdown();
        }
        if (commandCoordinator != null) {
            commandCoordinator.shutdown();
        }
    }

    /** Returns the active command coordinator for the HUD. */
    public CommandCoordinator getCommandCoordinator() {
        return commandCoordinator;
    }

    // Package-private accessors for confirmation UI inspection and tests
    HBox getConfirmBar() {
        return confirmBar;
    }

    Button getConfirmButton() {
        return confirmButton;
    }

    Button getCancelButton() {
        return cancelButton;
    }

    boolean isConfirmBarVisible() {
        return confirmBar != null && confirmBar.isVisible();
    }

    // ── Private layout builders ───────────────────────────────────────────────

    /**
     * Shows or hides the confirmation bar in the center HUD.
     * When hidden, the bar is removed from layout flow ({@code setManaged(false)}) so it
     * does not push other controls. Must be called on the JavaFX Application Thread.
     */
    private void setConfirmBarVisible(boolean visible) {
        if (confirmBar != null) {
            confirmBar.setVisible(visible);
            confirmBar.setManaged(visible);
        }
    }

    private StackPane createCenterHudLayout(HologramAssistantView hv) {
        StackPane stack = new StackPane();
        stack.getStyleClass().add("center-hud-workspace");
        stack.setPadding(new Insets(6, 16, 6, 12));
        stack.setMinSize(0, 0);

        // Layer 0 — Hologram Canvas
        StackPane.setAlignment(hv, Pos.CENTER);

        // Layer 1 — HUD Panel overlay (picks on specific children only)
        BorderPane hudPanelsLayout = new BorderPane();
        hudPanelsLayout.setPickOnBounds(false);
        hudPanelsLayout.setMinSize(0, 0);

        // Left Side: Greeting & Quick Actions
        GreetingAndActionsPanel actionsPanel = new GreetingAndActionsPanel(stateController);
        actionsPanel.setPickOnBounds(true);
        BorderPane.setAlignment(actionsPanel, Pos.TOP_LEFT);
        BorderPane.setMargin(actionsPanel, new Insets(4, 12, 4, 4));
        hudPanelsLayout.setLeft(actionsPanel);

        // Right Side: Tasks & Notes
        VBox rightSide = new VBox(14);
        rightSide.setPickOnBounds(true);
        TasksPanel tasksPanel = new TasksPanel();
        NotesPanel notesPanel = new NotesPanel();
        rightSide.getChildren().addAll(tasksPanel, notesPanel);
        rightSide.setMinWidth(220);
        rightSide.setMaxWidth(260);
        BorderPane.setAlignment(rightSide, Pos.TOP_RIGHT);
        BorderPane.setMargin(rightSide, new Insets(4, 4, 4, 12));
        hudPanelsLayout.setRight(rightSide);

        // Bottom Centre: Confirm/Cancel bar (hidden until needed) + State Control Bar
        StateControlBar stateBar = new StateControlBar(stateController);
        VBox bottomControls = new VBox(4, confirmBar, stateBar);
        bottomControls.setAlignment(Pos.BOTTOM_CENTER);
        BorderPane.setAlignment(bottomControls, Pos.BOTTOM_CENTER);
        BorderPane.setMargin(bottomControls, new Insets(0, 0, 6, 0));
        hudPanelsLayout.setBottom(bottomControls);

        stack.getChildren().addAll(hv, hudPanelsLayout);
        return stack;
    }

    private HBox createBottomBar() {
        HBox bottomBox = new HBox(12);
        bottomBox.getStyleClass().add("hud-bottom-bar");
        bottomBox.setAlignment(Pos.CENTER);
        bottomBox.setPadding(new Insets(4, 16, 12, 16));
        bottomBox.setMinSize(0, 0);

        // Bottom Left: System Status Gauges (uses field initialized in constructor)

        Region spacerLeft = new Region();
        HBox.setHgrow(spacerLeft, Priority.ALWAYS);

        // Center: Futuristic App Dock
        BottomDock bottomDock = new BottomDock();

        Region spacerRight = new Region();
        HBox.setHgrow(spacerRight, Priority.ALWAYS);

        // Bottom Right: Waveform & Microphone Status — wired to the controller
        WaveformMicPanel waveformMicPanel = new WaveformMicPanel(stateController);

        bottomBox.getChildren().addAll(systemStatusPanel, spacerLeft, bottomDock, spacerRight, waveformMicPanel);
        return bottomBox;
    }
}
