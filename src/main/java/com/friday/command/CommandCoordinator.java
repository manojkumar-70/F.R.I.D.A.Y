package com.friday.command;

import com.friday.assistant.AssistantState;
import com.friday.assistant.AssistantStateController;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javafx.application.Platform;

/**
 * Coordinates asynchronous command evaluation and execution between the UI,
 * {@link AssistantStateController}, and {@link CommandEngine}.
 *
 * <p>Enforces critical concurrency and application lifecycle constraints:
 * <ul>
 *   <li>Submits command execution to a managed background executor, preventing blocking of the
 *       JavaFX Application Thread.</li>
 *   <li>Delivers state transitions and result callbacks on the JavaFX Application Thread.</li>
 *   <li>Suppresses stale results when newer commands supersede in-flight executions, preventing
 *       out-of-order state or UI corruption without falsely claiming execution cancellation.</li>
 *   <li>Respects the {@link AssistantStateController} transition matrix at all times.</li>
 *   <li>Differentiates non-fatal outcomes (e.g. unknown commands, input rejections, confirmation
 *       prompts) from fatal failures, returning safely to {@link AssistantState#IDLE}.</li>
 *   <li>Supports deterministic headless testing through injectable dependencies, executors, and
 *       FX dispatchers.</li>
 *   <li>Explicitly manages executor ownership, ensuring only owned executors are terminated on
 *       {@link #shutdown()}.</li>
 *   <li>Guarantees every accepted command's {@link CompletableFuture} completes exactly once,
 *       including commands queued when the owned executor is shut down with
 *       {@link ExecutorService#shutdownNow()}, and when the FX dispatcher itself throws.</li>
 * </ul>
 */
public final class CommandCoordinator {

    private final AssistantStateController stateController;
    private final CommandEngine commandEngine;
    private final ExecutorService executor;
    private final Consumer<Runnable> fxDispatcher;
    private final boolean ownsExecutor;

    private final AtomicLong executionSequence = new AtomicLong(0);
    private final List<Consumer<CommandResult>> resultListeners = new CopyOnWriteArrayList<>();
    private volatile boolean isShutdown = false;

    /**
     * Creates a {@code CommandCoordinator} with default managed daemon executor and JavaFX dispatcher.
     *
     * @param stateController the assistant state controller (may be null in isolated testing)
     * @param commandEngine the command engine (must not be null)
     */
    public CommandCoordinator(AssistantStateController stateController, CommandEngine commandEngine) {
        this(
                stateController,
                commandEngine,
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "friday-command-coordinator");
                    t.setDaemon(true);
                    return t;
                }),
                null,
                true
        );
    }

    /**
     * Creates a {@code CommandCoordinator} with explicitly injected dependencies and executor control.
     *
     * @param stateController the assistant state controller (may be null in isolated testing)
     * @param commandEngine the command engine (must not be null)
     * @param executor the background executor service (must not be null)
     * @param fxDispatcher the dispatcher for JavaFX UI thread updates (null uses Platform.runLater with headless fallback)
     */
    public CommandCoordinator(AssistantStateController stateController,
                              CommandEngine commandEngine,
                              ExecutorService executor,
                              Consumer<Runnable> fxDispatcher) {
        this(stateController, commandEngine, executor, fxDispatcher, false);
    }

    private CommandCoordinator(AssistantStateController stateController,
                               CommandEngine commandEngine,
                               ExecutorService executor,
                               Consumer<Runnable> fxDispatcher,
                               boolean ownsExecutor) {
        this.commandEngine = Objects.requireNonNull(commandEngine, "commandEngine cannot be null");
        this.executor = Objects.requireNonNull(executor, "executor cannot be null");
        this.stateController = stateController;
        this.fxDispatcher = fxDispatcher;
        this.ownsExecutor = ownsExecutor;
    }

    /**
     * Evaluates and executes a command string asynchronously with {@link CommandSource#TEXT_INPUT}.
     *
     * @param input the raw user command text
     * @return a {@link CompletableFuture} completing with the structured {@link CommandResult}
     */
    public CompletableFuture<CommandResult> submit(String input) {
        return submit(input, CommandSource.TEXT_INPUT);
    }

    /**
     * Evaluates and executes a command string asynchronously from a specified {@link CommandSource}.
     *
     * @param input the raw user command text
     * @param source the origin of the command
     * @return a {@link CompletableFuture} completing with the structured {@link CommandResult}
     */
    public CompletableFuture<CommandResult> submit(String input, CommandSource source) {
        if (isShutdown) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command coordinator is shut down.")
            );
        }

        // Validate raw input immediately before state transition or background queuing
        CommandResult rawValidationResult = RawInputValidator.validate(input);
        if (rawValidationResult != null) {
            return CompletableFuture.completedFuture(rawValidationResult);
        }

        CommandContext context = CommandContext.of(input, source);
        if (context.getNormalizedInput().isBlank()) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command input contains no actionable alphanumeric characters.")
            );
        }

        return submit(context);
    }

    /**
     * Evaluates and executes a pre-built {@link CommandContext} asynchronously.
     *
     * @param context the command context
     * @return a {@link CompletableFuture} completing with the structured {@link CommandResult}
     */
    public CompletableFuture<CommandResult> submit(CommandContext context) {
        if (isShutdown) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command coordinator is shut down.")
            );
        }

        if (context == null) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command context cannot be null.")
            );
        }

        // Validate raw input on the context
        CommandResult rawValidationResult = RawInputValidator.validate(context.getRawInput());
        if (rawValidationResult != null) {
            return CompletableFuture.completedFuture(rawValidationResult);
        }

        if (context.getNormalizedInput().isBlank()) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command input contains no actionable alphanumeric characters.")
            );
        }

        long seq = executionSequence.incrementAndGet();

        // Safely transition AssistantStateController towards THINKING on FX thread
        if (stateController != null && !stateController.isShutdown()) {
            dispatchToFx(() -> {
                if (!isShutdown && seq == executionSequence.get()) {
                    transitionTowardsThinking();
                }
            });
        }

        CompletableFuture<CommandResult> future = new CompletableFuture<>();

        // Build the work unit as a named Runnable so we can complete `future` if
        // shutdownNow() drains it from the queue before it ever starts.
        Runnable work = () -> {
            try {
                if (isShutdown) {
                    future.complete(CommandResult.rejected("Coordinator shut down before command execution."));
                    return;
                }

                // Execute the command synchronously on the background executor
                CommandResult result = commandEngine.execute(context);

                // Dispatch completion and UI updates to JavaFX Application Thread
                dispatchToFxSafe(future, () -> {
                    try {
                        if (isShutdown) {
                            future.complete(CommandResult.rejected("Coordinator shut down before command result delivery."));
                            return;
                        }

                        // Stale-result suppression: only update UI/state if this command is still latest
                        if (seq == executionSequence.get()) {
                            if (stateController != null && !stateController.isShutdown()) {
                                applyResultToState(result);
                            }
                            notifyListeners(result);
                        }

                        // Complete future with genuine result (not falsely claimed as cancelled)
                        future.complete(result);
                    } catch (Exception ex) {
                        future.complete(CommandResult.failed("Error during command result handling: " + ex.getMessage(), ex));
                    }
                });
            } catch (Exception ex) {
                dispatchToFxSafe(future, () -> {
                    if (!isShutdown && seq == executionSequence.get()) {
                        if (stateController != null && !stateController.isShutdown() && stateController.canTransitionTo(AssistantState.ERROR)) {
                            stateController.transitionTo(AssistantState.ERROR, ex.getMessage());
                        }
                    }
                    future.complete(CommandResult.failed("Unexpected error during command execution: " + ex.getMessage(), ex));
                });
            }
        };

        // ── Gap 1: Handle RejectedExecutionException from executor.submit() ───────
        // If the executor is already shut down (e.g. external executor shut down before
        // this submit() call raced past the isShutdown guard), submit() throws
        // RejectedExecutionException. We catch it and complete the future immediately
        // rather than letting the exception propagate to the caller.
        try {
            executor.submit(work);
        } catch (RejectedExecutionException ree) {
            future.complete(CommandResult.rejected(
                    "Command coordinator executor rejected the submission: " + ree.getMessage()));
        }

        return future;
    }

    /**
     * Registers a listener to be notified of command execution results on the FX Application Thread.
     * Stale results (superseded by newer submissions) are suppressed from listener notifications.
     */
    public void addResultListener(Consumer<CommandResult> listener) {
        if (listener != null) {
            resultListeners.add(listener);
        }
    }

    /**
     * Unregisters a previously added result listener.
     */
    public void removeResultListener(Consumer<CommandResult> listener) {
        if (listener != null) {
            resultListeners.remove(listener);
        }
    }

    /**
     * Whether this coordinator has been shut down.
     */
    public boolean isShutdown() {
        return isShutdown;
    }

    /**
     * Shuts down the coordinator, terminating owned background executors and rejecting future
     * submissions. Idempotent and thread-safe.
     *
     * <p>When the owned executor is shut down via {@link ExecutorService#shutdownNow()}, any tasks
     * still queued but not yet started are returned as a list of {@link Runnable}s. Each such
     * runnable wraps a {@link CompletableFuture}; this method completes those futures immediately
     * with a rejection result so callers are never left waiting indefinitely.
     */
    public synchronized void shutdown() {
        if (isShutdown) {
            return;
        }
        isShutdown = true;

        if (ownsExecutor && executor != null && !executor.isShutdown()) {
            // ── Gap 2: Complete futures for tasks drained by shutdownNow() ────────
            // shutdownNow() returns Runnables that were queued but never started.
            // Each such Runnable is the `work` lambda above, which captures `future`.
            // Running it now (with isShutdown = true) causes the lambda to immediately
            // complete the future with a rejection result.
            List<Runnable> drainedTasks = executor.shutdownNow();
            for (Runnable queued : drainedTasks) {
                try {
                    queued.run();
                } catch (Exception ignored) {
                    // Safety net: draining must never crash shutdown()
                }
            }
        }
    }

    // ── Internal Helpers ──────────────────────────────────────────────────────

    private void transitionTowardsThinking() {
        if (stateController == null || stateController.isShutdown()) {
            return;
        }

        AssistantState current = stateController.getState();
        if (current == AssistantState.THINKING) {
            return;
        }

        if (stateController.canTransitionTo(AssistantState.THINKING)) {
            stateController.transitionTo(AssistantState.THINKING);
        } else if (current == AssistantState.ERROR) {
            // ERROR can only transition to IDLE; reset to IDLE first, then transition to THINKING
            if (stateController.transitionTo(AssistantState.IDLE)) {
                if (stateController.canTransitionTo(AssistantState.THINKING)) {
                    stateController.transitionTo(AssistantState.THINKING);
                }
            }
        } else if (current == AssistantState.SPEAKING) {
            // SPEAKING can transition to IDLE, then to THINKING
            if (stateController.transitionTo(AssistantState.IDLE)) {
                if (stateController.canTransitionTo(AssistantState.THINKING)) {
                    stateController.transitionTo(AssistantState.THINKING);
                }
            }
        }
    }

    private void applyResultToState(CommandResult result) {
        if (stateController == null || stateController.isShutdown()) {
            return;
        }

        CommandStatus status = result.getStatus();
        switch (status) {
            case SUCCESS -> {
                if (stateController.canTransitionTo(AssistantState.IDLE)) {
                    stateController.transitionTo(AssistantState.IDLE);
                }
            }
            case FAILED -> {
                if (stateController.canTransitionTo(AssistantState.ERROR)) {
                    String errorMsg = result.getResponseText();
                    if (errorMsg == null || errorMsg.isBlank()) {
                        errorMsg = "Command execution failed";
                    }
                    stateController.transitionTo(AssistantState.ERROR, errorMsg);
                } else if (stateController.canTransitionTo(AssistantState.IDLE)) {
                    stateController.transitionTo(AssistantState.IDLE);
                }
            }
            case UNKNOWN_COMMAND, REQUIRES_CONFIRMATION, REJECTED -> {
                // Documented non-fatal semantic outcomes: safely return to IDLE
                if (stateController.canTransitionTo(AssistantState.IDLE)) {
                    stateController.transitionTo(AssistantState.IDLE);
                }
            }
        }
    }

    private void notifyListeners(CommandResult result) {
        for (Consumer<CommandResult> listener : resultListeners) {
            try {
                listener.accept(result);
            } catch (Exception ex) {
                System.err.println("[CommandCoordinator] Result listener exception: " + ex.getMessage());
            }
        }
    }

    /**
     * Dispatches {@code action} to the FX thread. If the dispatcher itself throws (Gap 3),
     * the future is completed immediately with a failure result so it cannot remain incomplete.
     *
     * @param future the future to guard against dispatcher failures
     * @param action the action to run on the FX thread
     */
    private void dispatchToFxSafe(CompletableFuture<CommandResult> future, Runnable action) {
        try {
            dispatchToFx(action);
        } catch (Exception dispatchEx) {
            // ── Gap 3: FX dispatcher threw — complete the future immediately ──────
            future.complete(CommandResult.failed(
                    "FX dispatcher failed during command result delivery: " + dispatchEx.getMessage(),
                    dispatchEx));
        }
    }

    private void dispatchToFx(Runnable action) {
        if (fxDispatcher != null) {
            fxDispatcher.accept(action);
        } else if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            try {
                Platform.runLater(action);
            } catch (IllegalStateException notRunning) {
                // JavaFX runtime not initialized (e.g. headless unit testing)
                action.run();
            }
        }
    }
}
