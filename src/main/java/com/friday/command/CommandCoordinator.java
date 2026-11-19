package com.friday.command;

import com.friday.assistant.AssistantState;
import com.friday.assistant.AssistantStateController;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
 *   <li>Supports deterministic headless testing through injectable dependencies, executors,
 *       schedulers, and FX dispatchers.</li>
 *   <li>Explicitly manages executor and scheduler ownership, ensuring only owned services are
 *       terminated on {@link #shutdown()}.</li>
 *   <li>Guarantees every accepted command's {@link CompletableFuture} completes exactly once,
 *       including commands queued when the owned executor is shut down with
 *       {@link ExecutorService#shutdownNow()}, and when the FX dispatcher itself throws.</li>
 * </ul>
 *
 * <p><b>Phase C3 — Secure Confirmation Workflow with Atomic Lifecycle:</b>
 * <ul>
 *   <li>Sensitive commands ({@link CommandHandler#isSensitive()} == {@code true}) are intercepted
 *       before the engine executes them. Their {@link CompletableFuture} is parked until the user
 *       explicitly calls {@link #confirm()} or {@link #cancel()}, or until TTL expiry occurs.</li>
 *   <li>Confirmation, cancellation, expiry, and shutdown compete for the same atomic lifecycle
 *       state transition on {@link ConfirmationState}. Exactly one transition succeeds; all losers
 *       are rejected safely.</li>
 *   <li>If expiry wins, the handler is guaranteed to execute zero times.</li>
 *   <li>If confirmation wins, execution proceeds even if the original TTL subsequently elapses.</li>
 *   <li>If shutdown occurs before confirmed execution starts, the confirmed task is aborted and
 *       the handler executes zero times.</li>
 *   <li>A new sensitive command is rejected immediately while another confirmation is already
 *       pending — it never silently supersedes the existing request.</li>
 * </ul>
 */
public final class CommandCoordinator {

    /** Default TTL for pending confirmation requests. */
    static final Duration DEFAULT_CONFIRMATION_TTL = Duration.ofSeconds(30);

    // ── Confirmation Lifecycle State Machine ──────────────────────────────────

    /**
     * Strict atomic lifecycle states for a sensitive command confirmation request.
     * Transitions out of {@link #PENDING} are atomic CAS operations where exactly one wins.
     */
    public enum ConfirmationState {
        /** Awaiting user approval or auto-expiry. */
        PENDING,
        /** Explicit user approval granted; queued for execution. */
        CONFIRMED,
        /** Confirmed work has begun executing on the background executor. */
        EXECUTING,
        /** Execution or rejection has completed. */
        COMPLETED,
        /** User cancelled the confirmation request. */
        CANCELLED,
        /** Confirmation TTL elapsed without user interaction. */
        EXPIRED,
        /** Coordinator shut down before confirmation or before confirmed execution started. */
        SHUTDOWN
    }

    /**
     * Binds a pending sensitive command to its matching handler, future, and atomic lifecycle state.
     */
    static final class ConfirmationToken {
        final long sequenceId;
        final CommandContext context;
        final CommandHandler handler;
        final CompletableFuture<CommandResult> future;
        final AtomicReference<ConfirmationState> state = new AtomicReference<>(ConfirmationState.PENDING);
        volatile ScheduledFuture<?> expiryFuture;

        ConfirmationToken(long sequenceId, CommandContext context,
                          CommandHandler handler, CompletableFuture<CommandResult> future) {
            this.sequenceId = sequenceId;
            this.context = context;
            this.handler = handler;
            this.future = future;
        }

        void cancelExpiryTask() {
            ScheduledFuture<?> task = this.expiryFuture;
            if (task != null) {
                task.cancel(false);
            }
        }
    }

    // ── Coordinator Fields ───────────────────────────────────────────────────

    private final AssistantStateController stateController;
    private final CommandEngine commandEngine;
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduler;
    private final Consumer<Runnable> fxDispatcher;
    private final boolean ownsExecutor;
    private final boolean ownsScheduler;
    private final Duration confirmationTtl;

    private final AtomicLong executionSequence = new AtomicLong(0);
    private final List<Consumer<CommandResult>> resultListeners = new CopyOnWriteArrayList<>();
    private final AtomicReference<ConfirmationToken> activeConfirmation = new AtomicReference<>(null);
    private final AtomicReference<ConfirmationState> lastConfirmationState = new AtomicReference<>(null);
    private volatile boolean isShutdown = false;

    // ── Constructors ─────────────────────────────────────────────────────────

    /**
     * Creates a {@code CommandCoordinator} with default managed daemon executor, scheduler,
     * and JavaFX dispatcher.
     *
     * @param stateController the assistant state controller (may be null in isolated testing)
     * @param commandEngine   the command engine (must not be null)
     */
    public CommandCoordinator(AssistantStateController stateController, CommandEngine commandEngine) {
        this(stateController, commandEngine,
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "friday-command-coordinator");
                    t.setDaemon(true);
                    return t;
                }),
                null, true, DEFAULT_CONFIRMATION_TTL, null);
    }

    /**
     * Creates a {@code CommandCoordinator} with explicitly injected dependencies and executor control.
     *
     * @param stateController the assistant state controller (may be null in isolated testing)
     * @param commandEngine   the command engine (must not be null)
     * @param executor        the background executor service (must not be null)
     * @param fxDispatcher    the dispatcher for JavaFX UI thread updates (null uses Platform.runLater
     *                        with headless fallback)
     */
    public CommandCoordinator(AssistantStateController stateController,
                              CommandEngine commandEngine,
                              ExecutorService executor,
                              Consumer<Runnable> fxDispatcher) {
        this(stateController, commandEngine, executor, fxDispatcher, false, DEFAULT_CONFIRMATION_TTL, null);
    }

    /**
     * Package-private constructor for testing — allows injecting a custom confirmation TTL.
     */
    CommandCoordinator(AssistantStateController stateController,
                       CommandEngine commandEngine,
                       ExecutorService executor,
                       Consumer<Runnable> fxDispatcher,
                       Duration confirmationTtl) {
        this(stateController, commandEngine, executor, fxDispatcher, false, confirmationTtl, null);
    }

    /**
     * Package-private constructor for testing — allows injecting custom TTL and custom scheduler.
     */
    CommandCoordinator(AssistantStateController stateController,
                       CommandEngine commandEngine,
                       ExecutorService executor,
                       Consumer<Runnable> fxDispatcher,
                       Duration confirmationTtl,
                       ScheduledExecutorService scheduler) {
        this(stateController, commandEngine, executor, fxDispatcher, false, confirmationTtl, scheduler);
    }

    private CommandCoordinator(AssistantStateController stateController,
                                CommandEngine commandEngine,
                                ExecutorService executor,
                                Consumer<Runnable> fxDispatcher,
                                boolean ownsExecutor,
                                Duration confirmationTtl,
                                ScheduledExecutorService scheduler) {
        this.commandEngine = Objects.requireNonNull(commandEngine, "commandEngine cannot be null");
        this.executor = Objects.requireNonNull(executor, "executor cannot be null");
        this.stateController = stateController;
        this.fxDispatcher = fxDispatcher;
        this.ownsExecutor = ownsExecutor;
        this.confirmationTtl = (confirmationTtl != null
                && !confirmationTtl.isNegative()
                && !confirmationTtl.isZero())
                ? confirmationTtl : DEFAULT_CONFIRMATION_TTL;

        if (scheduler != null) {
            this.scheduler = scheduler;
            this.ownsScheduler = false;
        } else {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "friday-confirmation-scheduler");
                t.setDaemon(true);
                return t;
            });
            this.ownsScheduler = true;
        }
    }

    // ── Submission API ───────────────────────────────────────────────────────

    /**
     * Evaluates and executes a command string asynchronously with {@link CommandSource#TEXT_INPUT}.
     */
    public CompletableFuture<CommandResult> submit(String input) {
        return submit(input, CommandSource.TEXT_INPUT);
    }

    /**
     * Evaluates and executes a command string asynchronously from a specified {@link CommandSource}.
     */
    public CompletableFuture<CommandResult> submit(String input, CommandSource source) {
        if (isShutdown) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command coordinator is shut down."));
        }

        CommandResult rawValidationResult = RawInputValidator.validate(input);
        if (rawValidationResult != null) {
            return CompletableFuture.completedFuture(rawValidationResult);
        }

        CommandContext context = CommandContext.of(input, source);
        if (context.getNormalizedInput().isBlank()) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command input contains no actionable alphanumeric characters."));
        }

        return submit(context);
    }

    /**
     * Evaluates and executes a pre-built {@link CommandContext} asynchronously.
     *
     * <p>If the first matching handler is {@link CommandHandler#isSensitive() sensitive}, the
     * returned future remains pending until {@link #confirm()} or {@link #cancel()} is called,
     * or until the confirmation TTL elapses.
     */
    public CompletableFuture<CommandResult> submit(CommandContext context) {
        if (isShutdown) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command coordinator is shut down."));
        }

        if (context == null) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command context cannot be null."));
        }

        CommandResult rawValidationResult = RawInputValidator.validate(context.getRawInput());
        if (rawValidationResult != null) {
            return CompletableFuture.completedFuture(rawValidationResult);
        }

        if (context.getNormalizedInput().isBlank()) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("Command input contains no actionable alphanumeric characters."));
        }

        long seq = executionSequence.incrementAndGet();

        // ── Sensitive-command pre-scan ────────────────────────────────────────
        CommandHandler sensitiveHandler = findFirstSensitiveHandler(context);
        if (sensitiveHandler != null) {
            return handleSensitiveCommand(context, seq, sensitiveHandler);
        }

        // ── Normal (non-sensitive) execution path ─────────────────────────────
        if (stateController != null && !stateController.isShutdown()) {
            dispatchToFx(() -> {
                if (!isShutdown && seq == executionSequence.get()) {
                    transitionTowardsThinking();
                }
            });
        }

        CompletableFuture<CommandResult> future = new CompletableFuture<>();

        Runnable work = () -> {
            try {
                if (isShutdown) {
                    future.complete(CommandResult.rejected("Coordinator shut down before command execution."));
                    return;
                }

                CommandResult result = commandEngine.execute(context);

                dispatchToFxSafe(future, () -> {
                    try {
                        if (isShutdown) {
                            future.complete(CommandResult.rejected(
                                    "Coordinator shut down before command result delivery."));
                            return;
                        }

                        if (seq == executionSequence.get()) {
                            if (stateController != null && !stateController.isShutdown()) {
                                applyResultToState(result);
                            }
                            notifyListeners(result);
                        }

                        future.complete(result);
                    } catch (Exception ex) {
                        future.complete(CommandResult.failed(
                                "Error during command result handling: " + ex.getMessage(), ex));
                    }
                });
            } catch (Exception ex) {
                dispatchToFxSafe(future, () -> {
                    if (!isShutdown && seq == executionSequence.get()) {
                        if (stateController != null && !stateController.isShutdown()
                                && stateController.canTransitionTo(AssistantState.ERROR)) {
                            stateController.transitionTo(AssistantState.ERROR, ex.getMessage());
                        }
                    }
                    future.complete(CommandResult.failed(
                            "Unexpected error during command execution: " + ex.getMessage(), ex));
                });
            }
        };

        try {
            executor.submit(work);
        } catch (RejectedExecutionException ree) {
            future.complete(CommandResult.rejected(
                    "Command coordinator executor rejected the submission: " + ree.getMessage()));
        }

        return future;
    }

    // ── Confirmation API ─────────────────────────────────────────────────────

    /**
     * Approves the pending sensitive command and schedules its execution on the background executor.
     *
     * <p><b>Atomic Lifecycle Guarantee:</b> Competes atomically via CAS for the
     * {@code PENDING -> CONFIRMED} state transition. If expiry, cancellation, or shutdown won the
     * race, this method immediately returns a {@link CommandStatus#REJECTED} result and the
     * command is guaranteed NEVER to execute.
     *
     * <p>If confirmation wins, execution is authorized and proceeds even if the original TTL
     * subsequently elapses.
     */
    public CompletableFuture<CommandResult> confirm() {
        ConfirmationToken token = activeConfirmation.get();
        if (token == null) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("No pending confirmation to confirm."));
        }

        // Atomically compete for the confirmation transition
        if (!token.state.compareAndSet(ConfirmationState.PENDING, ConfirmationState.CONFIRMED)) {
            // Lost race to expiry, cancellation, shutdown, or duplicate confirm
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("No pending confirmation to confirm."));
        }

        // Confirmation won! Cancel the scheduled expiry task so it does not fire
        token.cancelExpiryTask();

        if (isShutdown) {
            token.state.compareAndSet(ConfirmationState.CONFIRMED, ConfirmationState.SHUTDOWN);
            terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                    CommandResult.rejected("Command coordinator is shut down."));
            return token.future;
        }

        // Defense-in-depth: re-validate raw input before execution
        CommandResult validationResult = RawInputValidator.validate(token.context.getRawInput());
        if (validationResult != null) {
            if (token.state.compareAndSet(ConfirmationState.CONFIRMED, ConfirmationState.COMPLETED)) {
                terminateConfirmation(token, ConfirmationState.COMPLETED, validationResult);
            }
            return token.future;
        }

        if (stateController != null && !stateController.isShutdown()) {
            dispatchToFx(this::transitionTowardsThinking);
        }

        // Execution unit bound strictly to the confirmed token and handler
        Runnable confirmedWork = () -> {
            // Atomically transition from CONFIRMED -> EXECUTING.
            // If shutdown() ran while this task was waiting in the executor queue, state will be
            // SHUTDOWN and this CAS will fail, preventing handler execution!
            if (!token.state.compareAndSet(ConfirmationState.CONFIRMED, ConfirmationState.EXECUTING)) {
                terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                        CommandResult.rejected("Coordinator shut down before confirmed execution."));
                return;
            }

            try {
                if (isShutdown) {
                    token.state.compareAndSet(ConfirmationState.EXECUTING, ConfirmationState.SHUTDOWN);
                    terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                            CommandResult.rejected("Coordinator shut down before confirmed execution."));
                    return;
                }

                CommandResult result = token.handler.execute(token.context);
                if (token.state.compareAndSet(ConfirmationState.EXECUTING, ConfirmationState.COMPLETED)) {
                    lastConfirmationState.set(ConfirmationState.COMPLETED);
                }

                dispatchToFxSafe(token.future, () -> {
                    try {
                        if (isShutdown) {
                            terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                                    CommandResult.rejected("Coordinator shut down before confirmed result delivery."));
                            return;
                        }
                        if (stateController != null && !stateController.isShutdown()) {
                            applyResultToState(result);
                        }
                        token.future.complete(result);
                    } catch (Exception ex) {
                        token.future.complete(CommandResult.failed(
                                "Error during confirmed result handling: " + ex.getMessage(), ex));
                    }
                });
            } catch (Exception ex) {
                if (token.state.compareAndSet(ConfirmationState.EXECUTING, ConfirmationState.COMPLETED)) {
                    lastConfirmationState.set(ConfirmationState.COMPLETED);
                }
                dispatchToFxSafe(token.future, () -> {
                    if (!isShutdown && stateController != null && !stateController.isShutdown()
                            && stateController.canTransitionTo(AssistantState.ERROR)) {
                        stateController.transitionTo(AssistantState.ERROR, ex.getMessage());
                    }
                    token.future.complete(CommandResult.failed(
                            "Unexpected error during confirmed execution: " + ex.getMessage(), ex));
                });
            }
        };

        try {
            executor.submit(confirmedWork);
        } catch (RejectedExecutionException ree) {
            if (token.state.compareAndSet(ConfirmationState.CONFIRMED, ConfirmationState.COMPLETED)) {
                terminateConfirmation(token, ConfirmationState.COMPLETED,
                        CommandResult.rejected("Executor rejected the confirmed command submission: " + ree.getMessage()));
            }
        }

        return token.future;
    }

    /**
     * Cancels the pending sensitive command.
     *
     * <p><b>Atomic Lifecycle Guarantee:</b> Competes atomically via CAS for the
     * {@code PENDING -> CANCELLED} state transition. If confirmation, expiry, or shutdown won the
     * race, returns {@link CommandStatus#REJECTED} without altering the winning outcome.
     */
    public CompletableFuture<CommandResult> cancel() {
        ConfirmationToken token = activeConfirmation.get();
        if (token == null) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("No pending confirmation to cancel."));
        }

        // Atomically compete for the cancellation transition
        if (!token.state.compareAndSet(ConfirmationState.PENDING, ConfirmationState.CANCELLED)) {
            return CompletableFuture.completedFuture(
                    CommandResult.rejected("No pending confirmation to cancel."));
        }

        CommandResult cancelResult = CommandResult.rejected("Confirmation cancelled by user.");
        terminateConfirmation(token, ConfirmationState.CANCELLED, cancelResult);

        dispatchToFx(() -> {
            if (stateController != null && !stateController.isShutdown()
                    && stateController.canTransitionTo(AssistantState.IDLE)) {
                stateController.transitionTo(AssistantState.IDLE);
            }
        });

        return token.future;
    }

    /**
     * Returns {@code true} if a sensitive command is currently awaiting user confirmation.
     */
    public boolean hasPendingConfirmation() {
        ConfirmationToken token = activeConfirmation.get();
        return token != null && token.state.get() == ConfirmationState.PENDING;
    }

    /**
     * Package-private test seam: deterministically triggers expiry on the active confirmation token.
     */
    void triggerExpiryForTest() {
        ConfirmationToken token = activeConfirmation.get();
        if (token != null) {
            expireConfirmation(token);
        }
    }

    /**
     * Package-private test seam: returns the current or most recent confirmation lifecycle state.
     */
    ConfirmationState getActiveOrLastConfirmationState() {
        ConfirmationToken token = activeConfirmation.get();
        if (token != null) {
            return token.state.get();
        }
        return lastConfirmationState.get();
    }

    /**
     * Package-private test seam: directly installs an active confirmation token for testing edge-case races.
     */
    ConfirmationToken installTokenForTest(CommandContext context, CommandHandler handler) {
        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        ConfirmationToken token = new ConfirmationToken(executionSequence.incrementAndGet(), context, handler, future);
        activeConfirmation.set(token);
        return token;
    }

    // ── Listener API ─────────────────────────────────────────────────────────

    /**
     * Registers a listener to be notified of command execution results on the FX Application Thread.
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

    /** Whether this coordinator has been shut down. */
    public boolean isShutdown() {
        return isShutdown;
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    /**
     * Shuts down the coordinator, terminating owned background executors and rejecting future
     * submissions. Idempotent and thread-safe.
     *
     * <p>Atomically transitions any {@code PENDING} confirmation or unstarted {@code CONFIRMED}
     * task to {@link ConfirmationState#SHUTDOWN}, guaranteeing the handler will not execute.
     */
    public synchronized void shutdown() {
        if (isShutdown) {
            return;
        }
        isShutdown = true;

        // Drain active confirmation atomically
        ConfirmationToken token = activeConfirmation.getAndSet(null);
        if (token != null) {
            if (token.state.compareAndSet(ConfirmationState.PENDING, ConfirmationState.SHUTDOWN)) {
                terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                        CommandResult.rejected("Command coordinator shut down with a pending confirmation."));
            } else if (token.state.compareAndSet(ConfirmationState.CONFIRMED, ConfirmationState.SHUTDOWN)) {
                terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                        CommandResult.rejected("Coordinator shut down before confirmed execution."));
            } else if (token.state.compareAndSet(ConfirmationState.EXECUTING, ConfirmationState.SHUTDOWN)) {
                terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                        CommandResult.rejected("Coordinator shut down before confirmed execution."));
            }
        }

        if (ownsScheduler && scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdownNow();
        }

        if (ownsExecutor && executor != null && !executor.isShutdown()) {
            List<Runnable> drainedTasks = executor.shutdownNow();
            for (Runnable queued : drainedTasks) {
                try {
                    queued.run();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ── Private Helpers ──────────────────────────────────────────────────────

    private CommandHandler findFirstSensitiveHandler(CommandContext context) {
        for (CommandHandler h : commandEngine.getRegisteredHandlers()) {
            if (h.canHandle(context)) {
                return h.isSensitive() ? h : null;
            }
        }
        return null;
    }

    private CompletableFuture<CommandResult> handleSensitiveCommand(
            CommandContext context, long seq, CommandHandler handler) {

        CompletableFuture<CommandResult> future = new CompletableFuture<>();
        ConfirmationToken token = new ConfirmationToken(seq, context, handler, future);

        // Atomic installation: only succeeds if activeConfirmation is null.
        // If an earlier confirmation is PENDING, CONFIRMED, or EXECUTING, activeConfirmation is non-null,
        // so compareAndSet fails and the new sensitive command is rejected immediately.
        if (!activeConfirmation.compareAndSet(null, token)) {
            return CompletableFuture.completedFuture(CommandResult.rejected(
                    "A confirmation is already pending. "
                    + "Please confirm or cancel the current request first."));
        }

        // Schedule auto-expiry on the scheduler
        try {
            token.expiryFuture = scheduler.schedule(() -> expireConfirmation(token),
                    confirmationTtl.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ree) {
            // Scheduler rejected task submission (e.g. concurrent coordinator shutdown)
            token.state.compareAndSet(ConfirmationState.PENDING, ConfirmationState.SHUTDOWN);
            terminateConfirmation(token, ConfirmationState.SHUTDOWN,
                    CommandResult.rejected("Confirmation scheduler rejected task submission: " + ree.getMessage()));
            return token.future;
        }

        // Terminal cleanup hook: CAS-clear activeConfirmation and notify listeners on the FX thread
        future.whenComplete((result, ex) -> {
            activeConfirmation.compareAndSet(token, null);
            token.cancelExpiryTask();
            if (result != null) {
                dispatchToFx(() -> notifyListeners(result));
            }
        });

        // Prompt listener notification with REQUIRES_CONFIRMATION
        CommandResult requiresConfirmResult = CommandResult.requiresConfirmation(
                "Confirmation required: '" + handler.getCommandName()
                        + "' is a sensitive command. Confirm to proceed.",
                handler.getDescription()
        );

        dispatchToFx(() -> {
            if (stateController != null && !stateController.isShutdown()) {
                if (seq == executionSequence.get()) {
                    transitionTowardsThinking();
                }
                applyResultToState(requiresConfirmResult);
            }
            notifyListeners(requiresConfirmResult);
        });

        return future;
    }

    private void expireConfirmation(ConfirmationToken token) {
        // Atomically compete for the PENDING -> EXPIRED transition
        if (token.state.compareAndSet(ConfirmationState.PENDING, ConfirmationState.EXPIRED)) {
            terminateConfirmation(token, ConfirmationState.EXPIRED,
                    CommandResult.rejected("Confirmation request expired after " + confirmationTtl.toSeconds() + " seconds."));
        }
    }

    /**
     * Atomically and idempotently finalizes a confirmation token with a terminal state and result.
     * Guarantees that activeConfirmation is cleared, the expiry task is cancelled, lastConfirmationState
     * is updated, and token.future is completed with zero race window.
     */
    private void terminateConfirmation(ConfirmationToken token, ConfirmationState targetState, CommandResult result) {
        if (token == null) {
            return;
        }
        token.cancelExpiryTask();
        activeConfirmation.compareAndSet(token, null);
        lastConfirmationState.set(targetState);
        token.future.complete(result);
    }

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
            if (stateController.transitionTo(AssistantState.IDLE)) {
                if (stateController.canTransitionTo(AssistantState.THINKING)) {
                    stateController.transitionTo(AssistantState.THINKING);
                }
            }
        } else if (current == AssistantState.SPEAKING) {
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

    private void dispatchToFxSafe(CompletableFuture<CommandResult> future, Runnable action) {
        try {
            dispatchToFx(action);
        } catch (Exception dispatchEx) {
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
                action.run();
            }
        }
    }
}
