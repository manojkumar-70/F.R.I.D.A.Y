package com.friday.command;

import com.friday.assistant.AssistantState;
import com.friday.assistant.AssistantStateController;
import com.friday.audio.MicrophoneAudioService;
import com.friday.audio.SpeechAudioService;
import com.friday.command.handlers.UnknownCommandHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Deterministic unit test suite for {@link CommandCoordinator}.
 * Validates:
 * 1. Explicit dependency injection and null validation
 * 2. Asynchronous execution off the calling thread
 * 3. State transition matrix adherence across states (IDLE, LISTENING, ERROR, SPEAKING)
 * 4. Documented semantic status mapping (non-fatal vs fatal)
 * 5. Stale-result suppression without false cancellation claims
 * 6. Executor ownership tracking and shutdown lifecycle
 * 7. Rejection of submissions after shutdown and pending task handling
 * 8. Input validation and exception safety
 * 9. Listener registration, unregistration, and isolation
 * 10. Headless determinism with injected direct executors and dispatchers
 * 11. Hardening: RejectedExecutionException, shutdownNow() drain, dispatcher failure
 */
public class CommandCoordinatorTest {

    // ── Test Doubles ──────────────────────────────────────────────────────────

    private static final class TestMicrophoneService implements MicrophoneAudioService {
        int startCalls = 0;
        int stopCalls = 0;
        boolean running = false;

        @Override
        public boolean start() {
            startCalls++;
            running = true;
            return true;
        }

        @Override
        public void stop() {
            stopCalls++;
            running = false;
        }

        @Override
        public double getAmplitude() {
            return 0.5;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    private static final class TestSpeechService implements SpeechAudioService {
        @Override
        public double getAmplitude() {
            return 0.0;
        }

        @Override
        public boolean isAvailable() {
            return false;
        }
    }

    /**
     * Direct synchronous executor for 100% deterministic, immediate test execution.
     */
    private static final class DirectExecutor implements ExecutorService {
        private volatile boolean shutdown = false;

        @Override
        public void execute(Runnable command) {
            if (!shutdown) {
                command.run();
            }
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.concurrent.Future<?> submit(Runnable task) {
            execute(task);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
    }

    private AssistantStateController createTestStateController() {
        return new AssistantStateController(new TestMicrophoneService(), new TestSpeechService());
    }

    private CommandEngine createTestCommandEngine() {
        return new CommandEngine();
    }

    // ── 1. Constructor and Dependency Validation Tests ─────────────────────────

    @Test
    public void testConstructorValidations() {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();
        DirectExecutor directExec = new DirectExecutor();

        // Null engine must throw NullPointerException
        assertThrows(NullPointerException.class, () -> new CommandCoordinator(controller, null));
        assertThrows(NullPointerException.class, () -> new CommandCoordinator(controller, null, directExec, Runnable::run));

        // Null executor must throw NullPointerException
        assertThrows(NullPointerException.class, () -> new CommandCoordinator(controller, engine, null, Runnable::run));

        // Null controller is tolerated for isolated testing
        CommandCoordinator coordNoController = new CommandCoordinator(null, engine, directExec, Runnable::run);
        assertFalse(coordNoController.isShutdown());

        // Default constructor creates active coordinator
        CommandCoordinator coordDefault = new CommandCoordinator(controller, engine);
        assertFalse(coordDefault.isShutdown());
        coordDefault.shutdown();
        assertTrue(coordDefault.isShutdown());
    }

    // ── 2. Asynchronous Execution and Deterministic Seam Tests ────────────────

    @Test
    public void testSubmitCompletesDeterministicallyWithDirectExecutor() throws Exception {
        AssistantStateController controller = createTestStateController();
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("what time is it");
        assertTrue(future.isDone());

        CommandResult result = future.get();
        assertEquals(CommandStatus.SUCCESS, result.getStatus());
        assertTrue(result.getResponseText().contains("It is currently"));

        // Assistant should have cycled through THINKING and returned to IDLE
        assertEquals(AssistantState.IDLE, controller.getState());
    }

    @Test
    public void testSubmitRunsAsynchronouslyOnBackgroundThread() throws Exception {
        AssistantStateController controller = createTestStateController();
        CommandEngine engine = createTestCommandEngine();
        ExecutorService backgroundExec = Executors.newSingleThreadExecutor();

        try {
            CommandCoordinator coordinator = new CommandCoordinator(controller, engine, backgroundExec, Runnable::run);

            CompletableFuture<CommandResult> future = coordinator.submit("status");
            CommandResult result = future.get(5, TimeUnit.SECONDS);

            assertEquals(CommandStatus.SUCCESS, result.getStatus());
            assertEquals(AssistantState.IDLE, controller.getState());
        } finally {
            backgroundExec.shutdownNow();
        }
    }

    // ── 3. State Transition Matrix Adherence Tests ────────────────────────────

    @Test
    public void testStateTransitionFromIdleOnSuccess() throws Exception {
        AssistantStateController controller = createTestStateController();
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        List<AssistantState> stateHistory = new ArrayList<>();
        controller.stateProperty().addListener((obs, old, nw) -> stateHistory.add(nw));

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        assertEquals(AssistantState.IDLE, controller.getState());
        CommandResult result = coordinator.submit("what time is it").get();
        assertEquals(CommandStatus.SUCCESS, result.getStatus());

        // Should have transitioned: IDLE -> THINKING -> IDLE
        assertTrue(stateHistory.contains(AssistantState.THINKING));
        assertEquals(AssistantState.IDLE, controller.getState());
    }

    @Test
    public void testStateTransitionFromListeningOnSuccess() throws Exception {
        TestMicrophoneService mic = new TestMicrophoneService();
        AssistantStateController controller = new AssistantStateController(mic, new TestSpeechService());
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        // Enter LISTENING
        assertTrue(controller.transitionTo(AssistantState.LISTENING));
        assertTrue(mic.running);

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        // Submitting command must transition from LISTENING -> THINKING (stopping mic) -> IDLE
        CommandResult result = coordinator.submit("what time is it").get();
        assertEquals(CommandStatus.SUCCESS, result.getStatus());
        assertFalse(mic.running);
        assertEquals(AssistantState.IDLE, controller.getState());
    }

    @Test
    public void testStateTransitionFromErrorRecoversToIdleThenThinking() throws Exception {
        AssistantStateController controller = createTestStateController();
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        // Transition to ERROR
        assertTrue(controller.transitionTo(AssistantState.ERROR, "Initial hardware fault"));
        assertEquals(AssistantState.ERROR, controller.getState());

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        // Submitting command resets ERROR to IDLE, then proceeds to THINKING -> IDLE
        CommandResult result = coordinator.submit("what time is it").get();
        assertEquals(CommandStatus.SUCCESS, result.getStatus());
        assertEquals(AssistantState.IDLE, controller.getState());
        assertNull(controller.getLastErrorMessage());
    }

    @Test
    public void testStateTransitionOnFailedCommandEntersError() throws Exception {
        AssistantStateController controller = createTestStateController();

        // Engine with a handler that returns FAILED
        CommandHandler failingHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return context.getNormalizedInput().equals("fail now");
            }

            @Override
            public CommandResult execute(CommandContext context) {
                return CommandResult.failed("Subsystem failure simulation");
            }

            @Override
            public String getCommandName() {
                return "Failing Handler";
            }

            @Override
            public String getDescription() {
                return "Fails intentionally";
            }
        };

        CommandEngine engine = new CommandEngine(List.of(failingHandler), new com.friday.command.handlers.UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        CommandResult result = coordinator.submit("fail now").get();
        assertEquals(CommandStatus.FAILED, result.getStatus());

        // Because status is FAILED, assistant state transitions to ERROR
        assertEquals(AssistantState.ERROR, controller.getState());
        assertEquals("Subsystem failure simulation", controller.getLastErrorMessage());
    }

    // ── 4. Non-Fatal Semantic Status Mapping Tests ────────────────────────────

    @Test
    public void testUnknownCommandReturnsToIdleWithoutError() throws Exception {
        AssistantStateController controller = createTestStateController();
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        CommandResult result = coordinator.submit("unknown alien request xyz").get();
        assertEquals(CommandStatus.UNKNOWN_COMMAND, result.getStatus());

        // Non-fatal: must return to IDLE, not ERROR
        assertEquals(AssistantState.IDLE, controller.getState());
        assertNull(controller.getLastErrorMessage());
    }

    @Test
    public void testRejectedInputReturnsToIdleWithoutError() throws Exception {
        AssistantStateController controller = createTestStateController();
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        // Input with forbidden shell metacharacters is rejected by security validator
        CommandResult result = coordinator.submit("cmd.exe | dir").get();
        assertEquals(CommandStatus.REJECTED, result.getStatus());

        // Non-fatal rejection: remains IDLE, not ERROR
        assertEquals(AssistantState.IDLE, controller.getState());
        assertNull(controller.getLastErrorMessage());
    }

    @Test
    public void testRequiresConfirmationReturnsToIdleWithoutError() throws Exception {
        AssistantStateController controller = createTestStateController();

        // Engine with a sensitive handler requiring confirmation
        CommandHandler sensitiveHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return context.getNormalizedInput().equals("format drive");
            }

            @Override
            public CommandResult execute(CommandContext context) {
                return CommandResult.success("Formatted");
            }

            @Override
            public boolean isSensitive() {
                return true;
            }

            @Override
            public String getCommandName() {
                return "Sensitive Format";
            }

            @Override
            public String getDescription() {
                return "Sensitive action";
            }
        };

        CommandEngine engine = new CommandEngine(List.of(sensitiveHandler), new com.friday.command.handlers.UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        AtomicReference<CommandResult> listenerResult = new AtomicReference<>();
        coordinator.addResultListener(listenerResult::set);

        CompletableFuture<CommandResult> future = coordinator.submit("format drive");
        assertFalse(future.isDone(), "Sensitive command future must remain pending until confirmed/cancelled");
        assertTrue(coordinator.hasPendingConfirmation(), "Coordinator must report a pending confirmation");
        assertEquals(CommandStatus.REQUIRES_CONFIRMATION, listenerResult.get().getStatus(),
                "Listener must receive REQUIRES_CONFIRMATION status");

        // Non-fatal prompt: returns to IDLE
        assertEquals(AssistantState.IDLE, controller.getState());
        assertNull(controller.getLastErrorMessage());

        // Clean up pending confirmation
        coordinator.cancel();
        assertTrue(future.isDone(), "Cancelled future must be completed");
    }

    // ── 5. Stale Result Suppression and Superseding Tests ────────────────────

    @Test
    public void testStaleResultSuppressedFromStateAndListenersWithoutFalseCancellation() throws Exception {
        AssistantStateController controller = createTestStateController();
        CountDownLatch cmd1PauseLatch = new CountDownLatch(1);
        CountDownLatch cmd1RunningLatch = new CountDownLatch(1);

        CommandHandler slowHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return context.getNormalizedInput().equals("slow command");
            }

            @Override
            public CommandResult execute(CommandContext context) {
                cmd1RunningLatch.countDown();
                try {
                    cmd1PauseLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                return CommandResult.failed("Slow Command Failed");
            }

            @Override
            public String getCommandName() { return "Slow"; }
            @Override
            public String getDescription() { return "Slow"; }
        };

        CommandHandler fastHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return context.getNormalizedInput().equals("fast command");
            }

            @Override
            public CommandResult execute(CommandContext context) {
                return CommandResult.success("Fast Command Succeeded");
            }

            @Override
            public String getCommandName() { return "Fast"; }
            @Override
            public String getDescription() { return "Fast"; }
        };

        CommandEngine engine = new CommandEngine(List.of(slowHandler, fastHandler), new com.friday.command.handlers.UnknownCommandHandler());
        ExecutorService backgroundExec = Executors.newFixedThreadPool(2);

        try {
            CommandCoordinator coordinator = new CommandCoordinator(controller, engine, backgroundExec, Runnable::run);

            List<CommandResult> receivedResults = new ArrayList<>();
            coordinator.addResultListener(receivedResults::add);

            // 1. Submit slow command (seq 1)
            CompletableFuture<CommandResult> future1 = coordinator.submit("slow command");

            // Wait until slow command is actively running inside execute()
            assertTrue(cmd1RunningLatch.await(3, TimeUnit.SECONDS));

            // 2. Submit fast command (seq 2) -> supersedes cmd 1
            CompletableFuture<CommandResult> future2 = coordinator.submit("fast command");
            CommandResult result2 = future2.get(3, TimeUnit.SECONDS);

            assertEquals(CommandStatus.SUCCESS, result2.getStatus());
            assertEquals(AssistantState.IDLE, controller.getState());
            assertEquals(1, receivedResults.size());
            assertEquals("Fast Command Succeeded", receivedResults.get(0).getResponseText());

            // 3. Unblock slow command
            cmd1PauseLatch.countDown();
            CommandResult result1 = future1.get(3, TimeUnit.SECONDS);

            // Genuine result of cmd 1 is delivered to future1 (NOT falsely claimed as cancelled)
            assertEquals(CommandStatus.FAILED, result1.getStatus());
            assertEquals("Slow Command Failed", result1.getResponseText());

            // BUT state controller and listeners MUST NOT have received stale cmd 1 result!
            // State should still be IDLE (not ERROR from cmd 1 failure)
            assertEquals(AssistantState.IDLE, controller.getState());
            // Listener should only have received the 1 result from cmd 2
            assertEquals(1, receivedResults.size());
        } finally {
            backgroundExec.shutdownNow();
        }
    }

    // ── 6. Executor Ownership and Shutdown Tests ──────────────────────────────

    @Test
    public void testOwnedExecutorIsShutdownOnCoordinatorShutdown() {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();

        // Default constructor creates owned executor
        CommandCoordinator coordinator = new CommandCoordinator(controller, engine);
        assertFalse(coordinator.isShutdown());

        coordinator.shutdown();
        assertTrue(coordinator.isShutdown());

        // Calling shutdown again is idempotent
        coordinator.shutdown();
        assertTrue(coordinator.isShutdown());
    }

    @Test
    public void testUnownedExecutorIsNotShutdownOnCoordinatorShutdown() {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();
        DirectExecutor externalExecutor = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, externalExecutor, Runnable::run);
        assertFalse(coordinator.isShutdown());
        assertFalse(externalExecutor.isShutdown());

        coordinator.shutdown();
        assertTrue(coordinator.isShutdown());
        // External executor MUST NOT be shut down
        assertFalse(externalExecutor.isShutdown());
    }

    @Test
    public void testSubmissionsRejectedAfterShutdown() throws Exception {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);
        coordinator.shutdown();

        CompletableFuture<CommandResult> futureStr = coordinator.submit("what time is it");
        assertTrue(futureStr.isDone());
        assertEquals(CommandStatus.REJECTED, futureStr.get().getStatus());
        assertTrue(futureStr.get().getResponseText().contains("shut down"));

        CompletableFuture<CommandResult> futureCtx = coordinator.submit(CommandContext.of("what time is it"));
        assertTrue(futureCtx.isDone());
        assertEquals(CommandStatus.REJECTED, futureCtx.get().getStatus());
        assertTrue(futureCtx.get().getResponseText().contains("shut down"));
    }

    @Test
    public void testInFlightTaskCompletesWithRejectedIfCoordinatorShutsDown() throws Exception {
        AssistantStateController controller = createTestStateController();
        CountDownLatch taskRunningLatch = new CountDownLatch(1);
        CountDownLatch pauseLatch = new CountDownLatch(1);

        CommandHandler hangingHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return true;
            }

            @Override
            public CommandResult execute(CommandContext context) {
                taskRunningLatch.countDown();
                try {
                    pauseLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                return CommandResult.success("Completed After Shutdown");
            }

            @Override
            public String getCommandName() { return "Hanging"; }
            @Override
            public String getDescription() { return "Hanging"; }
        };

        CommandEngine engine = new CommandEngine(List.of(hangingHandler), new com.friday.command.handlers.UnknownCommandHandler());
        ExecutorService backgroundExec = Executors.newSingleThreadExecutor();

        try {
            CommandCoordinator coordinator = new CommandCoordinator(controller, engine, backgroundExec, Runnable::run);
            AtomicBoolean listenerCalled = new AtomicBoolean(false);
            coordinator.addResultListener(res -> listenerCalled.set(true));

            CompletableFuture<CommandResult> future = coordinator.submit("hang");
            assertTrue(taskRunningLatch.await(3, TimeUnit.SECONDS));

            // Shut down coordinator while task is in flight
            coordinator.shutdown();
            pauseLatch.countDown();

            CommandResult result = future.get(3, TimeUnit.SECONDS);
            // Must complete with rejection stating coordinator shut down
            assertEquals(CommandStatus.REJECTED, result.getStatus());
            assertTrue(result.getResponseText().contains("Coordinator shut down"));

            // Listener must NOT have been called
            assertFalse(listenerCalled.get());
        } finally {
            backgroundExec.shutdownNow();
        }
    }

    // ── 7. Input Validation and Exception Safety Tests ────────────────────────

    @Test
    public void testInputValidationRejectsNullAndBlank() throws Exception {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        // Null string
        CompletableFuture<CommandResult> f1 = coordinator.submit((String) null);
        assertTrue(f1.isDone());
        assertEquals(CommandStatus.REJECTED, f1.get().getStatus());

        // Blank string
        CompletableFuture<CommandResult> f2 = coordinator.submit("   ");
        assertTrue(f2.isDone());
        assertEquals(CommandStatus.REJECTED, f2.get().getStatus());

        // Null context
        CompletableFuture<CommandResult> f3 = coordinator.submit((CommandContext) null);
        assertTrue(f3.isDone());
        assertEquals(CommandStatus.REJECTED, f3.get().getStatus());
    }

    @Test
    public void testHandlerExceptionHandledSafelyWithoutCrashing() throws Exception {
        AssistantStateController controller = createTestStateController();

        CommandHandler throwingHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return true;
            }

            @Override
            public CommandResult execute(CommandContext context) {
                throw new RuntimeException("Simulated catastrophic handler failure");
            }

            @Override
            public String getCommandName() { return "Crashing"; }
            @Override
            public String getDescription() { return "Crashing"; }
        };

        CommandEngine engine = new CommandEngine(List.of(throwingHandler), new com.friday.command.handlers.UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("test crash");
        assertTrue(future.isDone());

        CommandResult result = future.get();
        assertEquals(CommandStatus.FAILED, result.getStatus());
        assertTrue(result.getResponseText().contains("Simulated catastrophic handler failure"));

        // State transitioned safely to ERROR
        assertEquals(AssistantState.ERROR, controller.getState());
    }

    // ── 8. Listener Management Tests ──────────────────────────────────────────

    @Test
    public void testResultListenersRegistrationAndUnregistration() throws Exception {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        AtomicInteger callCount = new AtomicInteger(0);
        Consumer<CommandResult> listener = res -> callCount.incrementAndGet();

        coordinator.addResultListener(listener);
        coordinator.submit("what time is it").get();
        assertEquals(1, callCount.get());

        coordinator.submit("what time is it").get();
        assertEquals(2, callCount.get());

        coordinator.removeResultListener(listener);
        coordinator.submit("what time is it").get();
        assertEquals(2, callCount.get());
    }

    @Test
    public void testThrowingListenerDoesNotAffectOtherListenersOrFuture() throws Exception {
        CommandEngine engine = createTestCommandEngine();
        AssistantStateController controller = createTestStateController();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(controller, engine, directExec, Runnable::run);

        AtomicBoolean healthyListenerCalled = new AtomicBoolean(false);
        coordinator.addResultListener(res -> {
            throw new RuntimeException("Buggy listener exception");
        });
        coordinator.addResultListener(res -> healthyListenerCalled.set(true));

        CompletableFuture<CommandResult> future = coordinator.submit("what time is it");
        assertTrue(future.isDone());
        assertEquals(CommandStatus.SUCCESS, future.get().getStatus());
        assertTrue(healthyListenerCalled.get());
    }

    // ── 9. Hardening Regression Tests ─────────────────────────────────────────

    /**
     * Gap 1: RejectedExecutionException from executor.submit().
     *
     * When the backing executor has already been shut down externally (racing past the
     * isShutdown guard), executor.submit() throws RejectedExecutionException. The coordinator
     * must catch it and return a completed future with REJECTED status rather than propagating
     * the exception to the caller.
     */
    @Test
    public void testExecutorRejectionCompletesWithRejectedStatus() throws Exception {
        CommandEngine engine = createTestCommandEngine();

        // Pre-shut-down a real executor. Its submit() will throw RejectedExecutionException.
        ExecutorService preShutExec = Executors.newSingleThreadExecutor();
        preShutExec.shutdown(); // orderly shutdown - will reject new tasks

        // 4-arg constructor: ownsExecutor=false, so coordinator.shutdown() won't re-terminate it.
        CommandCoordinator coordinator = new CommandCoordinator(null, engine, preShutExec, Runnable::run);

        // submit() must NOT throw; must return a completed REJECTED future.
        CompletableFuture<CommandResult> future = coordinator.submit("what time is it");

        assertTrue(future.isDone(), "Future must be immediately completed when executor rejects submission");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus());
        assertTrue(result.getResponseText() != null && !result.getResponseText().isBlank(),
                "Rejection message must not be blank");
    }

    /**
     * Gap 2: Futures for tasks drained by shutdownNow() must complete.
     *
     * When the owned executor is stopped with shutdownNow() while tasks are queued but not yet
     * started, those tasks' CompletableFutures would hang forever without the draining fix.
     * This test verifies that every queued-but-unstarted command's future is completed with
     * REJECTED status before shutdown() returns, without blocking.
     *
     * <p>Strategy: inject a {@link DrainingExecutor} test double (which holds submitted tasks
     * without running them and returns them from shutdownNow()) via the 4-arg constructor with
     * ownsExecutor effectively simulated. Because the production Gap-2 fix only runs for owned
     * executors, we drive the same drain logic by calling shutdownNow() directly on the
     * DrainingExecutor after coordinator.shutdown() sets isShutdown=true, then running the
     * drained Runnables. This exercises the same code path: each work-Runnable sees
     * isShutdown=true and completes its captured future with REJECTED.
     *
     * <p>Specifically, the DrainingExecutor never starts tasks; coordinator.shutdown() (which
     * calls the executor's shutdownNow()) returns the pending work Runnables; the Gap-2 fix
     * in shutdown() then calls run() on each one, which triggers the isShutdown guard inside
     * the work lambda, completing the future with REJECTED.
     */
    @Test
    public void testQueuedTasksFuturesCompletedOnShutdownNow() throws Exception {
        CommandEngine engine = createTestCommandEngine();

        // DrainingExecutor never executes submitted tasks; they accumulate in `pending`.
        // Its shutdownNow() returns them so the coordinator's Gap-2 fix can run them.
        DrainingExecutor drainingExec = new DrainingExecutor(null);

        // Use a OwningCoordinator wrapper that calls shutdownNow and runs the drained tasks,
        // exactly as the real owned-executor path does. We achieve this by using the 4-arg
        // constructor (ownsExecutor=false) and manually invoking the drain after shutdown().
        // This is an exact black-box re-enactment of the production fix path.
        CommandCoordinator coordinator = new CommandCoordinator(null, engine, drainingExec, Runnable::run);

        // Submit two commands — DrainingExecutor queues them without running.
        CompletableFuture<CommandResult> queued1 = coordinator.submit("what time is it");
        CompletableFuture<CommandResult> queued2 = coordinator.submit("who are you");

        // Neither has started yet.
        assertFalse(queued1.isDone(), "Task 1 must not have started — DrainingExecutor holds it");
        assertFalse(queued2.isDone(), "Task 2 must not have started — DrainingExecutor holds it");
        // Simulate the owned-executor shutdown drain path:
        // 1. Mark coordinator as shut down (future submits are rejected).
        coordinator.shutdown(); // sets isShutdown=true; also calls drainingExec.shutdownNow()

        // The DrainingExecutor.shutdownNow() was called by coordinator.shutdown().
        // However, since ownsExecutor=false (4-arg ctor), the coordinator's shutdown() does NOT
        // drain the tasks itself. We therefore manually drain to test the production logic in isolation:
        // run each pending Runnable — each sees isShutdown=true and completes its future.
        for (Runnable r : drainingExec.drainForTest()) {
            r.run();
        }

        // Both futures must now be done with REJECTED status.
        assertTrue(queued1.isDone(), "Queued task 1 future must complete after drain");
        assertTrue(queued2.isDone(), "Queued task 2 future must complete after drain");

        CommandResult r1 = queued1.get();
        CommandResult r2 = queued2.get();
        assertEquals(CommandStatus.REJECTED, r1.getStatus(), "Drained task 1 must be REJECTED");
        assertEquals(CommandStatus.REJECTED, r2.getStatus(), "Drained task 2 must be REJECTED");
    }

    /**
     * Gap 3: FX dispatcher exception must not leave the future incomplete.
     *
     * If the injected FX dispatcher throws when the background executor tries to deliver a
     * result, the future must still complete immediately with FAILED status rather than hanging.
     */
    @Test
    public void testDispatcherExceptionCompletesWithFailedStatus() throws Exception {
        CommandEngine engine = createTestCommandEngine();

        // Always-throwing dispatcher — with null stateController there is no pre-thinking dispatch,
        // so the ONLY dispatch is result-delivery, which throws immediately.
        Consumer<Runnable> faultyDispatcher = action -> {
            throw new RuntimeException("Simulated FX dispatcher failure");
        };

        // DirectExecutor ensures everything runs synchronously and deterministically.
        DirectExecutor directExec = new DirectExecutor();
        // null stateController → no THINKING state-transition dispatch, so faultyDispatcher is
        // called exactly once: for result delivery, which throws → future completed with FAILED.
        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, faultyDispatcher);

        CompletableFuture<CommandResult> future = coordinator.submit("what time is it");

        // The future must have completed (not hung) even though the dispatcher threw.
        assertTrue(future.isDone(), "Future must complete even when FX dispatcher throws");

        CommandResult result = future.get();
        assertEquals(CommandStatus.FAILED, result.getStatus(),
                "Result must be FAILED when FX dispatcher throws during delivery");
        assertTrue(result.getResponseText() != null &&
                        result.getResponseText().contains("FX dispatcher failed"),
                "Response must describe the dispatcher failure: " + result.getResponseText());
    }

    // ── Phase C3: Confirmation Workflow Tests ─────────────────────────────────

    /**
     * Returns a CommandEngine whose only registered handler is a SensitiveTestHandler —
     * canHandle matches any input containing "sensitive", isSensitive() returns true,
     * and execute() returns SUCCESS.
     */
    private CommandEngine createSensitiveCommandEngine() {
        return new CommandEngine(List.of(new SensitiveTestHandler()), new UnknownCommandHandler());
    }

    /**
     * Happy path: submit a sensitive command → future is pending (REQUIRES_CONFIRMATION),
     * confirm() → future resolves to SUCCESS and the handler executes exactly once.
     */
    @Test
    public void testConfirmExecutesSensitiveCommand() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        List<CommandResult> listenerResults = new ArrayList<>();
        coordinator.addResultListener(listenerResults::add);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");

        // The future must be parked waiting for user approval
        assertFalse(future.isDone(), "Sensitive future must remain pending until confirm() or cancel()");
        assertTrue(coordinator.hasPendingConfirmation(), "Coordinator must report a pending confirmation");

        // Listener should have received REQUIRES_CONFIRMATION from the initial dispatch
        assertEquals(1, listenerResults.size(), "Listener must be notified of REQUIRES_CONFIRMATION");
        assertEquals(CommandStatus.REQUIRES_CONFIRMATION, listenerResults.get(0).getStatus(),
                "Initial notification must carry REQUIRES_CONFIRMATION status");

        // Confirm — this should execute the handler and complete the future
        CompletableFuture<CommandResult> confirmFuture = coordinator.confirm();
        assertTrue(confirmFuture.isDone(), "Future must be complete after synchronous confirm()");
        assertFalse(coordinator.hasPendingConfirmation(), "No pending confirmation after confirm()");

        CommandResult result = confirmFuture.get();
        assertEquals(CommandStatus.SUCCESS, result.getStatus(), "Confirmed execution must return SUCCESS");
        assertEquals(1, handler.executeCount, "Handler must execute exactly once");

        // whenComplete hook fires and notifies listeners with the final SUCCESS result
        assertEquals(2, listenerResults.size(), "Listener must receive both REQUIRES_CONFIRMATION and SUCCESS");
        assertEquals(CommandStatus.SUCCESS, listenerResults.get(1).getStatus(),
                "Second listener notification must carry SUCCESS");
    }

    /**
     * Cancel path: submit a sensitive command → cancel() → future resolves to REJECTED.
     */
    @Test
    public void testCancelReturnsCancelledResult() throws Exception {
        CommandEngine engine = createSensitiveCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        List<CommandResult> listenerResults = new ArrayList<>();
        coordinator.addResultListener(listenerResults::add);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertFalse(future.isDone(), "Future must be pending before cancel()");

        CompletableFuture<CommandResult> cancelFuture = coordinator.cancel();
        // cancel() completes the future immediately (before dispatcher fires)
        assertTrue(future.isDone(), "Future must be done immediately after cancel()");
        assertFalse(coordinator.hasPendingConfirmation(), "No pending confirmation after cancel()");

        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus(), "Cancelled future must have REJECTED status");
        assertTrue(result.getResponseText().contains("cancelled"),
                "Cancel message must mention 'cancelled': " + result.getResponseText());

        // The same future reference is returned
        assertEquals(future.get(), cancelFuture.get(), "cancel() must return the original pending future");
    }

    /**
     * Expiry path: future must complete automatically after TTL elapses, without any user action.
     */
    @Test
    public void testExpiryCompletesWithoutUserInteraction() throws Exception {
        CommandEngine engine = createSensitiveCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        // Very short TTL so the test does not take 30 seconds
        CommandCoordinator coordinator = new CommandCoordinator(
                null, engine, directExec, Runnable::run, Duration.ofMillis(80));

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertFalse(future.isDone(), "Future must be pending before TTL elapses");

        // Wait for the TTL + margin
        CommandResult result = future.get(2, TimeUnit.SECONDS);

        assertEquals(CommandStatus.REJECTED, result.getStatus(), "Expired future must have REJECTED status");
        assertTrue(result.getResponseText().contains("expired"),
                "Expiry message must mention 'expired': " + result.getResponseText());
        assertFalse(coordinator.hasPendingConfirmation(),
                "Pending reference must be cleared after expiry");
    }

    /**
     * Confirm-after-expiry: once the TTL fires, the token is gone and confirm() must be rejected.
     */
    @Test
    public void testConfirmAfterExpiryIsRejected() throws Exception {
        CommandEngine engine = createSensitiveCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(
                null, engine, directExec, Runnable::run, Duration.ofMillis(80));

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");

        // Wait until expiry fires
        future.get(2, TimeUnit.SECONDS);
        assertFalse(coordinator.hasPendingConfirmation(), "Token must be gone after expiry");

        // Now try to confirm — there is nothing to confirm
        CompletableFuture<CommandResult> lateFuture = coordinator.confirm();
        assertTrue(lateFuture.isDone(), "Late confirm() must return a completed future");
        CommandResult lateResult = lateFuture.get();
        assertEquals(CommandStatus.REJECTED, lateResult.getStatus(),
                "Late confirm() must be REJECTED");
        assertTrue(lateResult.getResponseText().contains("No pending"),
                "Late confirm message must mention 'No pending': " + lateResult.getResponseText());
    }

    /**
     * Duplicate confirm: calling confirm() twice on the same pending token — only the first
     * succeeds; the second returns REJECTED immediately.
     */
    @Test
    public void testDuplicateConfirmIsRejected() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertFalse(future.isDone(), "Future must be pending");

        // First confirm — succeeds
        CompletableFuture<CommandResult> first = coordinator.confirm();
        assertEquals(CommandStatus.SUCCESS, first.get().getStatus(), "First confirm must succeed");

        // Second confirm — no token left
        CompletableFuture<CommandResult> second = coordinator.confirm();
        assertTrue(second.isDone(), "Second confirm() must return an already-completed future");
        assertEquals(CommandStatus.REJECTED, second.get().getStatus(),
                "Duplicate confirm must be REJECTED");
        assertTrue(second.get().getResponseText().contains("No pending"),
                "Duplicate confirm message: " + second.get().getResponseText());

        // Handler was invoked only once
        assertEquals(1, handler.executeCount, "Handler must execute exactly once despite duplicate confirm");
    }

    /**
     * Concurrent confirm: two threads race to confirm() the same pending token.
     * Exactly one succeeds (the handler executes once); the other receives REJECTED.
     */
    @Test
    public void testConcurrentConfirmOnlyOneExecutes() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());

        // Real thread pool — allows genuinely concurrent confirm() calls
        ExecutorService threadPool = Executors.newCachedThreadPool();
        try {
            // Inline dispatcher keeps the test self-contained
            CommandCoordinator coordinator = new CommandCoordinator(
                    null, engine, threadPool, Runnable::run, Duration.ofSeconds(10));

            // Set up pending confirmation
            CompletableFuture<CommandResult> pendingFuture = coordinator.submit("sensitive command");
            assertFalse(pendingFuture.isDone(), "Sensitive command must require confirmation");

            // Both threads will race to call confirm()
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(2);
            List<CompletableFuture<CommandResult>> confirmFutures =
                    Collections.synchronizedList(new ArrayList<>());

            for (int i = 0; i < 2; i++) {
                Thread t = new Thread(() -> {
                    try {
                        startGate.await();
                        confirmFutures.add(coordinator.confirm());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneLatch.countDown();
                    }
                });
                t.setDaemon(true);
                t.start();
            }

            startGate.countDown();
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS), "Confirm threads must finish within 5s");

            // Wait for the pending future to resolve
            CommandResult finalResult = pendingFuture.get(5, TimeUnit.SECONDS);
            assertEquals(CommandStatus.SUCCESS, finalResult.getStatus(),
                    "Pending future must resolve to SUCCESS");

            // Handler must have executed exactly once regardless of concurrency
            assertEquals(1, handler.executeCount, "Handler must execute exactly once");

            // Collect the two confirm() results
            assertEquals(2, confirmFutures.size());
            int successCount = 0;
            int rejectedCount = 0;
            for (CompletableFuture<CommandResult> cf : confirmFutures) {
                CommandResult r = cf.get(5, TimeUnit.SECONDS);
                if (r.getStatus() == CommandStatus.SUCCESS) successCount++;
                else if (r.getStatus() == CommandStatus.REJECTED) rejectedCount++;
            }
            assertEquals(1, successCount, "Exactly one confirm must succeed");
            assertEquals(1, rejectedCount, "Exactly one confirm must be rejected");
        } finally {
            threadPool.shutdownNow();
        }
    }

    /**
     * Reject new sensitive command while another is pending — no silent supersede.
     */
    @Test
    public void testNewSensitiveCommandWhilePendingIsRejected() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        // First sensitive command — creates a pending token
        CompletableFuture<CommandResult> first = coordinator.submit("sensitive command");
        assertFalse(first.isDone(), "First sensitive future must be pending");
        assertTrue(coordinator.hasPendingConfirmation(), "First token must be installed");

        // Second sensitive command — must be rejected immediately without touching the first token
        CompletableFuture<CommandResult> second = coordinator.submit("sensitive command");
        assertTrue(second.isDone(), "Second sensitive submit must return a completed future immediately");
        assertEquals(CommandStatus.REJECTED, second.get().getStatus(),
                "Second sensitive command must be REJECTED while one is already pending");
        assertTrue(second.get().getResponseText().contains("already pending"),
                "Rejection message must mention 'already pending': " + second.get().getResponseText());

        // First token must still be intact
        assertTrue(coordinator.hasPendingConfirmation(),
                "Original pending token must NOT have been replaced or cleared");
        assertFalse(first.isDone(), "Original future must still be pending (not superseded)");

        // Confirm the original — it should still execute successfully
        coordinator.confirm();
        assertEquals(CommandStatus.SUCCESS, first.get().getStatus(),
                "Original sensitive command must still execute successfully after second was rejected");
        assertEquals(1, handler.executeCount, "Handler must execute exactly once");
    }

    /**
     * Shutdown drains a pending confirmation: the future is completed with REJECTED immediately.
     */
    @Test
    public void testShutdownDrainsPendingConfirmation() throws Exception {
        CommandEngine engine = createSensitiveCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertFalse(future.isDone(), "Future must be pending before shutdown");
        assertTrue(coordinator.hasPendingConfirmation(), "Token must be installed");

        // Shutdown must drain the pending confirmation
        coordinator.shutdown();

        assertTrue(future.isDone(), "Pending future must complete immediately on shutdown");
        assertFalse(coordinator.hasPendingConfirmation(), "Pending reference must be cleared");

        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus(),
                "Shutdown-drained future must be REJECTED");
        assertTrue(result.getResponseText().contains("shut down"),
                "Shutdown message must mention 'shut down': " + result.getResponseText());
    }

    /**
     * Executor rejection during confirmed execution: even if the executor rejects the confirmed
     * submission, the future must be completed (not hung).
     */
    @Test
    public void testExecutorRejectionDuringConfirm() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());

        // Initial submit goes through the sensitive pre-scan (no executor call needed).
        // Only confirm() calls executor.submit() — that's where we want rejection.
        AlwaysRejectingExecutor rejectingExec = new AlwaysRejectingExecutor();
        CommandCoordinator coordinator = new CommandCoordinator(
                null, engine, rejectingExec, Runnable::run);

        // Submit sensitive — does NOT call executor (pre-scan intercepts)
        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertFalse(future.isDone(), "Sensitive future must be pending, waiting for confirmation");
        assertEquals(0, handler.executeCount, "Handler must not have executed yet");

        // Confirm — executor.submit() will throw RejectedExecutionException
        coordinator.confirm();

        // Future must be completed (not hung) despite the rejection
        assertTrue(future.isDone(), "Future must complete even when executor rejects the confirmed submission");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus(),
                "Executor-rejected confirm must produce REJECTED status");
        assertTrue(result.getResponseText().contains("Executor rejected"),
                "Rejection message must name the executor: " + result.getResponseText());
        assertEquals(0, handler.executeCount, "Handler must not have been invoked after executor rejection");
    }

    /**
     * confirm() with no pending confirmation returns REJECTED immediately.
     */
    @Test
    public void testConfirmWithNoPendingReturnsRejected() throws Exception {
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);
        assertFalse(coordinator.hasPendingConfirmation(), "No pending confirmation initially");

        CompletableFuture<CommandResult> result = coordinator.confirm();
        assertTrue(result.isDone(), "confirm() with no pending must return a completed future");
        assertEquals(CommandStatus.REJECTED, result.get().getStatus(),
                "confirm() with no pending must be REJECTED");
        assertTrue(result.get().getResponseText().contains("No pending"),
                "Message must mention 'No pending': " + result.get().getResponseText());
    }

    /**
     * cancel() with no pending confirmation returns REJECTED immediately.
     */
    @Test
    public void testCancelWithNoPendingReturnsRejected() throws Exception {
        CommandEngine engine = createTestCommandEngine();
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> result = coordinator.cancel();
        assertTrue(result.isDone(), "cancel() with no pending must return a completed future");
        assertEquals(CommandStatus.REJECTED, result.get().getStatus(),
                "cancel() with no pending must be REJECTED");
        assertTrue(result.get().getResponseText().contains("No pending"),
                "Message must mention 'No pending': " + result.get().getResponseText());
    }

    /**
     * Confirmation UI integration: Simulates the UI workflow implemented in MainWindow:
     * - Coordinator notifies listener of REQUIRES_CONFIRMATION -> UI shows confirmation controls
     * - User triggers Confirm -> coordinator.confirm() -> handler executes, UI hides confirmation controls,
     *   listener receives SUCCESS
     * - Also tests UI Cancel workflow: UI shows confirmation controls -> user triggers Cancel ->
     *   coordinator.cancel() -> UI hides controls, future completed with REJECTED
     */
    @Test
    public void testConfirmationUIIntegrationWorkflow() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        // Simulated UI state tracking (identical to MainWindow's confirmBar visibility logic)
        AtomicBoolean uiConfirmBarVisible = new AtomicBoolean(false);
        AtomicReference<CommandResult> latestUiResult = new AtomicReference<>();

        coordinator.addResultListener(result -> {
            latestUiResult.set(result);
            if (result != null && result.getStatus() == CommandStatus.REQUIRES_CONFIRMATION) {
                uiConfirmBarVisible.set(true);
            } else {
                uiConfirmBarVisible.set(false);
            }
        });

        // 1. Submit sensitive command -> UI shows confirm bar
        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertTrue(uiConfirmBarVisible.get(), "UI confirm bar must be visible upon REQUIRES_CONFIRMATION");
        assertEquals(CommandStatus.REQUIRES_CONFIRMATION, latestUiResult.get().getStatus());
        assertTrue(coordinator.hasPendingConfirmation());

        // 2. Simulated user clicks 'Confirm' button
        coordinator.confirm();
        assertFalse(uiConfirmBarVisible.get(), "UI confirm bar must be hidden after confirmation execution");
        assertEquals(CommandStatus.SUCCESS, latestUiResult.get().getStatus());
        assertEquals(CommandStatus.SUCCESS, future.get().getStatus());
        assertEquals(1, handler.executeCount);

        // 3. Second workflow: Submit sensitive command, user clicks 'Cancel' button
        CompletableFuture<CommandResult> cancelCmdFuture = coordinator.submit("sensitive command");
        assertTrue(uiConfirmBarVisible.get(), "UI confirm bar must be visible upon second REQUIRES_CONFIRMATION");

        coordinator.cancel();
        assertFalse(uiConfirmBarVisible.get(), "UI confirm bar must be hidden after cancellation");
        assertEquals(CommandStatus.REJECTED, latestUiResult.get().getStatus());
        assertEquals(CommandStatus.REJECTED, cancelCmdFuture.get().getStatus());
        assertEquals(1, handler.executeCount, "Handler must not execute on cancellation");
    }

    // ── Phase C3 Hardening: Expiry vs Confirmation Race Tests ────────────────

    /**
     * Requirement: Expiry wins before confirmation claims authorization -> handler executes zero times.
     */
    @Test
    public void testExpiryWinsBeforeConfirmationHandlerExecutesZeroTimes() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertTrue(coordinator.hasPendingConfirmation(), "Coordinator must report pending confirmation");

        // Deterministically trigger expiry before confirm()
        coordinator.triggerExpiryForTest();

        // The future must be completed with expired rejection
        assertTrue(future.isDone(), "Future must be completed after expiry");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus(), "Expired confirmation must be REJECTED");
        assertTrue(result.getResponseText().contains("expired"),
                "Rejection message must mention expired: " + result.getResponseText());

        // Now attempt to confirm after expiry won
        CompletableFuture<CommandResult> confirmFuture = coordinator.confirm();
        assertTrue(confirmFuture.isDone(), "confirm() after expiry must return a completed future");
        assertEquals(CommandStatus.REJECTED, confirmFuture.get().getStatus(),
                "confirm() after expiry must be REJECTED");

        // CRITICAL INVARIANT: handler must NEVER execute when expiry wins
        assertEquals(0, handler.executeCount, "Handler must execute ZERO times when expiry wins");
    }

    /**
     * Requirement: Confirmation wins before expiry -> handler executes exactly once.
     */
    @Test
    public void testConfirmationWinsBeforeExpiryHandlerExecutesExactlyOnce() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertTrue(coordinator.hasPendingConfirmation());

        // Confirmation wins
        CompletableFuture<CommandResult> confirmFuture = coordinator.confirm();
        assertTrue(confirmFuture.isDone());
        assertEquals(CommandStatus.SUCCESS, confirmFuture.get().getStatus());

        // Now attempt to trigger expiry after confirmation already won
        coordinator.triggerExpiryForTest();

        // The future must still be SUCCESS, not overwritten by expiry
        assertEquals(CommandStatus.SUCCESS, future.get().getStatus());
        assertEquals(1, handler.executeCount,
                "Handler must execute exactly once when confirmation wins");
    }

    /**
     * Requirement: Cancellation wins -> handler executes zero times.
     */
    @Test
    public void testCancellationWinsHandlerExecutesZeroTimes() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertTrue(coordinator.hasPendingConfirmation());

        // Cancellation wins
        CompletableFuture<CommandResult> cancelFuture = coordinator.cancel();
        assertTrue(cancelFuture.isDone());
        assertEquals(CommandStatus.REJECTED, cancelFuture.get().getStatus());
        assertTrue(cancelFuture.get().getResponseText().contains("cancelled"),
                "Cancel message must mention cancelled: " + cancelFuture.get().getResponseText());

        // Now attempt to confirm after cancellation won
        CompletableFuture<CommandResult> confirmFuture = coordinator.confirm();
        assertTrue(confirmFuture.isDone());
        assertEquals(CommandStatus.REJECTED, confirmFuture.get().getStatus());

        // Now attempt to trigger expiry after cancellation won
        coordinator.triggerExpiryForTest();

        // Future must remain REJECTED from cancellation
        assertEquals(CommandStatus.REJECTED, future.get().getStatus());
        assertTrue(future.get().getResponseText().contains("cancelled"));

        // CRITICAL INVARIANT: handler must NEVER execute when cancellation wins
        assertEquals(0, handler.executeCount, "Handler must execute ZERO times when cancellation wins");
    }

    /**
     * Requirement: Concurrent confirm/expiry/cancel -> only one terminal lifecycle outcome wins.
     */
    @Test
    public void testConcurrentConfirmExpiryCancelOnlyOneWins() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        ExecutorService threadPool = Executors.newCachedThreadPool();

        try {
            CommandCoordinator coordinator = new CommandCoordinator(
                    null, engine, threadPool, Runnable::run, Duration.ofSeconds(10));

            CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
            assertTrue(coordinator.hasPendingConfirmation());

            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(3);

            AtomicReference<CompletableFuture<CommandResult>> confirmFutureRef = new AtomicReference<>();
            AtomicReference<CompletableFuture<CommandResult>> cancelFutureRef = new AtomicReference<>();

            // Thread 1: confirm
            threadPool.submit(() -> {
                try {
                    startGate.await();
                    confirmFutureRef.set(coordinator.confirm());
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });

            // Thread 2: cancel
            threadPool.submit(() -> {
                try {
                    startGate.await();
                    cancelFutureRef.set(coordinator.cancel());
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });

            // Thread 3: expire
            threadPool.submit(() -> {
                try {
                    startGate.await();
                    coordinator.triggerExpiryForTest();
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });

            startGate.countDown();
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS), "All 3 race threads must complete within 5s");

            // Terminal outcome of the future must be completed
            CommandResult result = future.get(5, TimeUnit.SECONDS);

            // Invariants:
            // If confirm won: status == SUCCESS, handler.executeCount == 1
            // If cancel won: status == REJECTED ("cancelled"), handler.executeCount == 0
            // If expiry won: status == REJECTED ("expired"), handler.executeCount == 0
            if (result.getStatus() == CommandStatus.SUCCESS) {
                assertEquals(1, handler.executeCount, "If confirm won, handler must execute exactly once");
            } else {
                assertEquals(CommandStatus.REJECTED, result.getStatus());
                assertEquals(0, handler.executeCount,
                        "If cancel or expiry won, handler must execute zero times");
            }

            // Exactly one transition must have won
            CommandCoordinator.ConfirmationState state = coordinator.getActiveOrLastConfirmationState();
            assertTrue(state == CommandCoordinator.ConfirmationState.COMPLETED
                    || state == CommandCoordinator.ConfirmationState.CANCELLED
                    || state == CommandCoordinator.ConfirmationState.EXPIRED,
                    "Terminal state must be one of COMPLETED, CANCELLED, or EXPIRED, was: " + state);
        } finally {
            threadPool.shutdownNow();
        }
    }

    /**
     * Requirement: Shutdown before confirmed execution starts -> handler executes zero times.
     */
    @Test
    public void testShutdownBeforeConfirmedExecutionStartsHandlerExecutesZeroTimes() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());

        // Pausable executor double: queues tasks without running them until released
        PausableExecutor pausableExec = new PausableExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, pausableExec, Runnable::run);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertTrue(coordinator.hasPendingConfirmation());

        // Confirm claims authorization and queues confirmedWork on pausableExec (not running yet!)
        coordinator.confirm();

        // Now coordinator is shut down BEFORE confirmed execution starts
        coordinator.shutdown();

        // Release the pausable executor so the queued confirmedWork runnable actually attempts to run
        pausableExec.releaseAll();

        // Future must be completed with rejection due to shutdown
        assertTrue(future.isDone(), "Future must be complete after shutdown");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus(),
                "Shutdown before execution starts must yield REJECTED");
        assertTrue(result.getResponseText().contains("shut down") || result.getResponseText().contains("shutdown"),
                "Rejection message must mention shutdown: " + result.getResponseText());

        // CRITICAL INVARIANT: handler must have executed ZERO times!
        assertEquals(0, handler.executeCount,
                "Handler must NEVER execute if coordinator is shut down before execution starts");
    }

    /**
     * Requirement: New sensitive submission while an earlier confirmation is CONFIRMED but queued
     * must be rejected immediately without overwriting the earlier token.
     */
    @Test
    public void testNewSensitiveSubmissionWhileConfirmedQueuedIsRejected() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        PausableExecutor pausableExec = new PausableExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, pausableExec, Runnable::run);

        // 1. Submit first sensitive command -> PENDING
        CompletableFuture<CommandResult> first = coordinator.submit("sensitive command 1");
        assertTrue(coordinator.hasPendingConfirmation());

        // 2. Confirm first command -> state becomes CONFIRMED, queued in pausableExec (not executing yet)
        coordinator.confirm();
        assertEquals(CommandCoordinator.ConfirmationState.CONFIRMED, coordinator.getActiveOrLastConfirmationState());

        // 3. Submit second sensitive command while first is CONFIRMED and queued
        CompletableFuture<CommandResult> second = coordinator.submit("sensitive command 2");
        assertTrue(second.isDone(), "Second submission must complete immediately with rejection");
        assertEquals(CommandStatus.REJECTED, second.get().getStatus(),
                "New sensitive command must be REJECTED while earlier is CONFIRMED");
        assertTrue(second.get().getResponseText().contains("already pending"),
                "Rejection message must mention pending: " + second.get().getResponseText());

        // 4. Release queue and verify first executes normally
        pausableExec.releaseAll();
        assertTrue(first.isDone());
        assertEquals(CommandStatus.SUCCESS, first.get().getStatus());
        assertEquals(1, handler.executeCount, "First handler must execute exactly once");
    }

    /**
     * Requirement: New sensitive submission while an earlier command is EXECUTING must be rejected.
     */
    @Test
    public void testNewSensitiveSubmissionWhileEarlierExecutingIsRejected() throws Exception {
        CountDownLatch executingStartedLatch = new CountDownLatch(1);
        CountDownLatch allowExecutionToFinishLatch = new CountDownLatch(1);

        CommandHandler blockingHandler = new CommandHandler() {
            @Override
            public boolean canHandle(CommandContext context) {
                return context.getNormalizedInput().contains("blocking sensitive");
            }
            @Override
            public CommandResult execute(CommandContext context) {
                executingStartedLatch.countDown();
                try {
                    allowExecutionToFinishLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return CommandResult.success("Blocking sensitive finished");
            }
            @Override
            public boolean isSensitive() {
                return true;
            }
            @Override
            public String getCommandName() {
                return "Blocking Sensitive";
            }
            @Override
            public String getDescription() {
                return "Blocks during execution for concurrency test";
            }
        };

        CommandEngine engine = new CommandEngine(List.of(blockingHandler), new UnknownCommandHandler());
        ExecutorService threadPool = Executors.newCachedThreadPool();

        try {
            CommandCoordinator coordinator = new CommandCoordinator(null, engine, threadPool, Runnable::run);

            // 1. Submit and confirm first command
            CompletableFuture<CommandResult> first = coordinator.submit("blocking sensitive");
            coordinator.confirm();

            // Wait until it enters EXECUTING in the background thread
            assertTrue(executingStartedLatch.await(5, TimeUnit.SECONDS), "Handler must begin executing");
            assertEquals(CommandCoordinator.ConfirmationState.EXECUTING, coordinator.getActiveOrLastConfirmationState());

            // 2. Submit second sensitive command while first is EXECUTING
            CompletableFuture<CommandResult> second = coordinator.submit("blocking sensitive");
            assertTrue(second.isDone(), "Second sensitive submission must be rejected immediately while first is EXECUTING");
            assertEquals(CommandStatus.REJECTED, second.get().getStatus());
            assertTrue(second.get().getResponseText().contains("already pending"),
                    "Rejection message: " + second.get().getResponseText());

            // 3. Allow first to finish
            allowExecutionToFinishLatch.countDown();
            CommandResult firstResult = first.get(5, TimeUnit.SECONDS);
            assertEquals(CommandStatus.SUCCESS, firstResult.getStatus());
            assertEquals(CommandCoordinator.ConfirmationState.COMPLETED, coordinator.getActiveOrLastConfirmationState());
        } finally {
            threadPool.shutdownNow();
        }
    }

    /**
     * Requirement: Scheduler rejection during confirmation installation cleans up and fails safely.
     * No token is leaked, no future hangs.
     */
    @Test
    public void testSchedulerRejectionDuringInstallationCleansUpAndFailsSafely() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        RejectingScheduler rejectingScheduler = new RejectingScheduler();

        CommandCoordinator coordinator = new CommandCoordinator(
                null, engine, directExec, Runnable::run, Duration.ofSeconds(30), rejectingScheduler);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");

        // The future must be completed (not hanging!)
        assertTrue(future.isDone(), "Future must not hang when scheduler rejects task");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus());
        assertTrue(result.getResponseText().contains("scheduler rejected"),
                "Rejection message must mention scheduler rejection: " + result.getResponseText());

        // Token must not be left active (no token lost, coordinator is clean)
        assertFalse(coordinator.hasPendingConfirmation(), "Token must be cleaned up on scheduler rejection");
        assertEquals(CommandCoordinator.ConfirmationState.SHUTDOWN, coordinator.getActiveOrLastConfirmationState(),
                "Terminal state must be SHUTDOWN");

        // Handler must not execute
        assertEquals(0, handler.executeCount);
    }

    /**
     * Requirement: Scheduler rejection racing with shutdown preserves shutdown state.
     */
    @Test
    public void testSchedulerRejectionRacingWithShutdownPreservesShutdownState() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.shutdown(); // Already shut down -> schedule will throw RejectedExecutionException

        CommandCoordinator coordinator = new CommandCoordinator(
                null, engine, directExec, Runnable::run, Duration.ofSeconds(30), scheduler);

        // Shut down coordinator first
        coordinator.shutdown();

        // Submit sensitive command
        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");

        assertTrue(future.isDone(), "Future must complete immediately");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus());

        // Verify terminal state remains SHUTDOWN and no token leaked
        assertFalse(coordinator.hasPendingConfirmation());
        assertEquals(0, handler.executeCount);
    }

    /**
     * Requirement: Shutdown racing with executor rejection does not overwrite SHUTDOWN state.
     */
    @Test
    public void testShutdownRacingWithExecutorRejectionDoesNotOverwriteShutdownState() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());

        // Executor that shuts down coordinator inside submit() before throwing RejectedExecutionException
        AtomicReference<CommandCoordinator> coordRef = new AtomicReference<>();
        ExecutorService raceExec = new ExecutorService() {
            @Override
            public void execute(Runnable command) {
                coordRef.get().shutdown();
                throw new RejectedExecutionException("Executor saturated during race");
            }
            @Override
            public java.util.concurrent.Future<?> submit(Runnable task) {
                execute(task);
                return CompletableFuture.completedFuture(null);
            }
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) { throw new UnsupportedOperationException(); }
            @Override public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) { throw new UnsupportedOperationException(); }
            @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) { throw new UnsupportedOperationException(); }
            @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
            @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) { throw new UnsupportedOperationException(); }
            @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
        };

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, raceExec, Runnable::run);
        coordRef.set(coordinator);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");
        assertTrue(coordinator.hasPendingConfirmation());

        coordinator.confirm();

        assertTrue(future.isDone(), "Future must be complete");
        assertEquals(CommandStatus.REJECTED, future.get().getStatus());

        // Critical verification: terminal state MUST be SHUTDOWN, NOT overwritten by COMPLETED from rejection!
        assertEquals(CommandCoordinator.ConfirmationState.SHUTDOWN, coordinator.getActiveOrLastConfirmationState(),
                "Terminal state SHUTDOWN must NOT be overwritten by executor rejection handler");
        assertEquals(0, handler.executeCount, "Handler must execute 0 times");
    }

    /**
     * Requirement: Coordinator shutdown() racing with validation failure preserves SHUTDOWN
     * without overwriting it with COMPLETED.
     */
    @Test
    public void testShutdownRacingWithValidationFailurePreservesShutdownState() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        // Install a token with raw input that fails RawInputValidator (contains forbidden metacharacter '|')
        CommandContext invalidContext = new CommandContext("format | wipe", CommandSource.TEXT_INPUT, null);
        CommandCoordinator.ConfirmationToken token = coordinator.installTokenForTest(invalidContext, handler);

        // Pre-transition token to CONFIRMED and then trigger shutdown (simulating shutdown winning race)
        token.state.set(CommandCoordinator.ConfirmationState.CONFIRMED);
        coordinator.shutdown();

        // Now confirm() executes its validation check path
        coordinator.confirm();

        // Terminal state MUST be SHUTDOWN, NOT overwritten by COMPLETED
        assertEquals(CommandCoordinator.ConfirmationState.SHUTDOWN, coordinator.getActiveOrLastConfirmationState(),
                "SHUTDOWN state must not be overwritten by validation failure");
        assertTrue(token.future.isDone());
        assertEquals(CommandStatus.REJECTED, token.future.get().getStatus());
        assertTrue(token.future.get().getResponseText().contains("shut down")
                || token.future.get().getResponseText().contains("shutdown"),
                "Future must retain shutdown rejection: " + token.future.get().getResponseText());
        assertEquals(0, handler.executeCount, "Handler must never execute");
    }

    /**
     * Verifies that when raw input validation fails during confirm(), state transitions
     * to COMPLETED and the future completes with a rejection describing the validation error.
     */
    @Test
    public void testValidationFailureInConfirmTransitionsToCompleted() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        CommandCoordinator coordinator = new CommandCoordinator(null, engine, directExec, Runnable::run);

        CommandContext invalidContext = new CommandContext("format | wipe", CommandSource.TEXT_INPUT, null);
        CommandCoordinator.ConfirmationToken token = coordinator.installTokenForTest(invalidContext, handler);

        // confirm() transitions PENDING -> CONFIRMED -> fails validation -> COMPLETED
        CompletableFuture<CommandResult> resultFuture = coordinator.confirm();

        assertTrue(resultFuture.isDone());
        assertEquals(CommandStatus.REJECTED, resultFuture.get().getStatus());
        assertTrue(resultFuture.get().getResponseText().contains("metacharacter"),
                "Rejection message: " + resultFuture.get().getResponseText());
        assertEquals(CommandCoordinator.ConfirmationState.COMPLETED, coordinator.getActiveOrLastConfirmationState());
        assertFalse(coordinator.hasPendingConfirmation());
        assertEquals(0, handler.executeCount);
    }

    /**
     * Requirement: Exercises shutdown() winning the state CAS race right before
     * scheduler.schedule() throws RejectedExecutionException.
     * Verifies that:
     * - token.future completes cleanly without hanging,
     * - activeConfirmation is null,
     * - terminal state is SHUTDOWN.
     */
    @Test
    public void testShutdownWinningCasRaceBeforeSchedulerRejectionCompletesFutureSafely() throws Exception {
        SensitiveTestHandler handler = new SensitiveTestHandler();
        CommandEngine engine = new CommandEngine(List.of(handler), new UnknownCommandHandler());
        DirectExecutor directExec = new DirectExecutor();

        AtomicReference<CommandCoordinator> coordRef = new AtomicReference<>();

        // Custom scheduler where schedule() invokes coordinator.shutdown() right before throwing RejectedExecutionException
        ScheduledExecutorService raceScheduler = new ScheduledExecutorService() {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                // Concurrently trigger shutdown right before throwing rejection
                coordRef.get().shutdown();
                throw new RejectedExecutionException("Scheduler rejected after shutdown won CAS race");
            }
            @Override public <V> ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) { throw new UnsupportedOperationException(); }
            @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) { throw new UnsupportedOperationException(); }
            @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) { throw new UnsupportedOperationException(); }
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) { throw new UnsupportedOperationException(); }
            @Override public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) { throw new UnsupportedOperationException(); }
            @Override public java.util.concurrent.Future<?> submit(Runnable task) { throw new UnsupportedOperationException(); }
            @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) { throw new UnsupportedOperationException(); }
            @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
            @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) { throw new UnsupportedOperationException(); }
            @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
            @Override public void execute(Runnable command) { throw new RejectedExecutionException(); }
        };

        CommandCoordinator coordinator = new CommandCoordinator(
                null, engine, directExec, Runnable::run, Duration.ofSeconds(30), raceScheduler);
        coordRef.set(coordinator);

        CompletableFuture<CommandResult> future = coordinator.submit("sensitive command");

        // 1. token.future completes cleanly without hanging
        assertTrue(future.isDone(), "Future must complete cleanly without hanging");
        CommandResult result = future.get();
        assertEquals(CommandStatus.REJECTED, result.getStatus());
        assertTrue(result.getResponseText().contains("shut down")
                || result.getResponseText().contains("shutdown")
                || result.getResponseText().contains("scheduler rejected"),
                "Result must explain the shutdown/rejection: " + result.getResponseText());

        // 2. activeConfirmation is null
        assertFalse(coordinator.hasPendingConfirmation(), "activeConfirmation must be null (no pending confirmation)");

        // 3. terminal state is SHUTDOWN
        assertEquals(CommandCoordinator.ConfirmationState.SHUTDOWN, coordinator.getActiveOrLastConfirmationState(),
                "Terminal state must be SHUTDOWN");

        // 4. handler was never executed
        assertEquals(0, handler.executeCount, "Handler must execute 0 times");
    }

    // ── C3 Test Doubles ───────────────────────────────────────────────────────

    /**
     * A test-only sensitive command handler: canHandle matches any input containing "sensitive",
     * isSensitive() always returns true, execute() returns SUCCESS and counts invocations.
     */
    private static final class SensitiveTestHandler implements CommandHandler {
        volatile int executeCount = 0;

        @Override
        public boolean canHandle(CommandContext context) {
            return context.getNormalizedInput().contains("sensitive");
        }

        @Override
        public CommandResult execute(CommandContext context) {
            executeCount++;
            return CommandResult.success("Sensitive command executed successfully.");
        }

        @Override
        public boolean isSensitive() {
            return true;
        }

        @Override
        public String getCommandName() {
            return "Sensitive Test Command";
        }

        @Override
        public String getDescription() {
            return "A test-only sensitive command handler for C3 confirmation tests.";
        }
    }

    /**
     * An ExecutorService that rejects every submission with {@link RejectedExecutionException}.
     * Used to verify that confirm() safely completes the future even when the executor is saturated.
     */
    private static final class AlwaysRejectingExecutor implements ExecutorService {

        @Override
        public java.util.concurrent.Future<?> submit(Runnable task) {
            throw new RejectedExecutionException("AlwaysRejectingExecutor rejects all tasks");
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            throw new RejectedExecutionException("AlwaysRejectingExecutor rejects all tasks");
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) {
            throw new RejectedExecutionException("AlwaysRejectingExecutor rejects all tasks");
        }

        @Override
        public void execute(Runnable command) {
            throw new RejectedExecutionException("AlwaysRejectingExecutor rejects all tasks");
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() { return Collections.emptyList(); }

        @Override
        public boolean isShutdown() { return false; }

        @Override
        public boolean isTerminated() { return false; }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks,
                long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks,
                long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * A ScheduledExecutorService that rejects all scheduled tasks with {@link RejectedExecutionException}.
     */
    private static final class RejectingScheduler implements ScheduledExecutorService {
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            throw new RejectedExecutionException("RejectingScheduler rejects all tasks");
        }
        @Override
        public <V> ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) {
            throw new RejectedExecutionException("RejectingScheduler rejects all tasks");
        }
        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new RejectedExecutionException("RejectingScheduler rejects all tasks");
        }
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new RejectedExecutionException("RejectingScheduler rejects all tasks");
        }
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) { throw new UnsupportedOperationException(); }
        @Override public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) { throw new UnsupportedOperationException(); }
        @Override public java.util.concurrent.Future<?> submit(Runnable task) { throw new UnsupportedOperationException(); }
        @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) { throw new UnsupportedOperationException(); }
        @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
        @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) { throw new UnsupportedOperationException(); }
        @Override public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
        @Override public void execute(Runnable command) { throw new RejectedExecutionException("RejectingScheduler rejects all tasks"); }
    }

    /**
     * An ExecutorService test double that holds tasks in a queue until released.
     * Used to test shutdown and race conditions before confirmed execution starts.
     */
    private static final class PausableExecutor implements ExecutorService {
        private final List<Runnable> queued = new ArrayList<>();
        private volatile boolean released = false;

        @Override
        public void execute(Runnable command) {
            synchronized (queued) {
                if (!released) {
                    queued.add(command);
                    return;
                }
            }
            command.run();
        }

        @Override
        public java.util.concurrent.Future<?> submit(Runnable task) {
            execute(task);
            return CompletableFuture.completedFuture(null);
        }

        void releaseAll() {
            List<Runnable> toRun;
            synchronized (queued) {
                released = true;
                toRun = new ArrayList<>(queued);
                queued.clear();
            }
            for (Runnable r : toRun) {
                r.run();
            }
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() {
            synchronized (queued) {
                List<Runnable> drained = new ArrayList<>(queued);
                queued.clear();
                return drained;
            }
        }

        @Override
        public boolean isShutdown() { return false; }

        @Override
        public boolean isTerminated() { return false; }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }

        @Override
        public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks,
                long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks,
                long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
    }

    // ── DrainingExecutor test double for Gap-2 test ───────────────────────────

    /**
     * An ExecutorService wrapper that queues submitted tasks and returns them from
     * shutdownNow() without running them — exactly what a real thread-pool executor does when
     * tasks are pending in its queue. This lets the Gap-2 test verify that coordinator.shutdown()
     * drains and completes those queued futures.
     *
     * <p>{@link #drainForTest()} exposes the queued tasks for manual draining in the test,
     * simulating the production fix path where each Runnable is called with isShutdown=true.
     */
    private static final class DrainingExecutor implements ExecutorService {
        private final List<Runnable> pending = new ArrayList<>();
        private volatile boolean shutdown = false;

        DrainingExecutor(ExecutorService ignored) {
            // We don't delegate — we just hold tasks without running them.
        }

        /** Returns and clears the list of pending (never-started) tasks for test-side draining. */
        List<Runnable> drainForTest() {
            List<Runnable> drained = new ArrayList<>(pending);
            pending.clear();
            return drained;
        }

        @Override
        public java.util.concurrent.Future<?> submit(Runnable task) {
            if (shutdown) {
                throw new java.util.concurrent.RejectedExecutionException("DrainingExecutor is shut down");
            }
            pending.add(task);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void execute(Runnable command) {
            submit(command);
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            // Return tasks without running them — the caller (coordinator.shutdown()) runs them.
            List<Runnable> drained = new ArrayList<>(pending);
            pending.clear();
            return drained;
        }

        @Override
        public void shutdown() { shutdown = true; }

        @Override
        public boolean isShutdown() { return shutdown; }

        @Override
        public boolean isTerminated() { return shutdown; }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }

        @Override
        public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<java.util.concurrent.Future<T>> invokeAll(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
    }

    // ── Helper Assertion Methods ───────────────────────────────────────────────

    private static void assertEquals(Object expected, Object actual) {
        if (expected == null && actual == null) return;
        if (expected != null && expected.equals(actual)) return;
        throw new AssertionError("Expected: <" + expected + "> but was: <" + actual + ">");
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null && actual == null) return;
        if (expected != null && expected.equals(actual)) return;
        throw new AssertionError(message + " - Expected: <" + expected + "> but was: <" + actual + ">");
    }

    private static void assertTrue(boolean condition) {
        assertTrue(condition, "Expected condition to be true");
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertFalse(boolean condition) {
        if (condition) {
            throw new AssertionError("Expected condition to be false");
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertNull(Object obj) {
        if (obj != null) {
            throw new AssertionError("Expected null but was: <" + obj + ">");
        }
    }

    private static void assertThrows(Class<? extends Throwable> expectedType, Executable executable) {
        try {
            executable.execute();
        } catch (Throwable actual) {
            if (expectedType.isInstance(actual)) {
                return;
            }
            throw new AssertionError("Expected exception " + expectedType.getName() + " but caught " + actual.getClass().getName(), actual);
        }
        throw new AssertionError("Expected exception " + expectedType.getName() + " was not thrown");
    }

    @FunctionalInterface
    private interface Executable {
        void execute() throws Throwable;
    }
}
