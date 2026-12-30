package com.agent.platform.service.sandbox;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 15)
class SandboxExecutionServiceTest {

    private static final String CODE = "print(6 * 7)";

    private static SandboxProperties enabledProps() {
        SandboxProperties p = new SandboxProperties();
        p.setEnabled(true);
        return p;
    }

    /** Minimal in-memory Process supporting stdin capture, timeout and fake external-gate blocking. */
    private static class FakeProcess extends Process {
        private final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        private final InputStream stdout;
        private final InputStream stderr;
        private final CountDownLatch exitLatch = new CountDownLatch(1);
        private final CountDownLatch externalGate;
        private final AtomicInteger exitCode = new AtomicInteger(0);
        private volatile boolean destroyed = false;

        FakeProcess(int exitCode, String stdout, String stderr) {
            this(exitCode, new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayInputStream(stderr.getBytes(StandardCharsets.UTF_8)), null);
            completeExit(exitCode);
        }

        FakeProcess(InputStream stdoutStream, String stderrText) {
            this(0, stdoutStream, new ByteArrayInputStream(stderrText.getBytes(StandardCharsets.UTF_8)), null);
            completeExit(0);
        }

        static FakeProcess hanging() {
            return new FakeProcess(137, new ByteArrayInputStream(new byte[0]),
                    new ByteArrayInputStream(new byte[0]), null);
        }

        static FakeProcess gated(CountDownLatch gate) {
            return new FakeProcess(0, new ByteArrayInputStream("ok\n".getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayInputStream(new byte[0]), gate);
        }

        private FakeProcess(int ignoredExit, InputStream out, InputStream err, CountDownLatch gate) {
            this.stdout = out;
            this.stderr = err;
            this.externalGate = gate;
        }

        private void completeExit(int code) {
            exitCode.set(code);
            exitLatch.countDown();
        }

        byte[] stdinBytes() {
            return stdin.toByteArray();
        }

        boolean isDestroyed() {
            return destroyed;
        }

        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return stderr;
        }

        @Override
        public int waitFor() throws InterruptedException {
            if (externalGate != null) {
                externalGate.await();
                completeExit(0);
            } else {
                exitLatch.await();
            }
            return exitValue();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (externalGate != null) {
                boolean opened = externalGate.await(timeout, unit);
                if (opened) {
                    completeExit(0);
                }
                return opened;
            }
            return exitLatch.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (exitLatch.getCount() > 0) {
                throw new IllegalThreadStateException("process still running");
            }
            return exitCode.get();
        }

        @Override
        public void destroy() {
            destroyed = true;
            completeExit(137);
        }

        @Override
        public Process destroyForcibly() {
            destroy();
            return this;
        }
    }

    /** Scriptable process runner recording every command list it receives. */
    private static class FakeRunner implements SandboxProcessRunner {
        final List<List<String>> commands = new CopyOnWriteArrayList<>();
        final ConcurrentLinkedQueue<FakeProcess> startedRunProcesses = new ConcurrentLinkedQueue<>();
        final CountDownLatch runStartedLatch = new CountDownLatch(1);
        volatile Function<List<String>, FakeProcess> handler;

        FakeRunner(Function<List<String>, FakeProcess> handler) {
            this.handler = handler;
        }

        @Override
        public Process start(List<String> command) throws IOException {
            List<String> copy = List.copyOf(command);
            commands.add(copy);
            if (isRunCommand(copy)) {
                runStartedLatch.countDown();
            }
            FakeProcess p = handler.apply(copy);
            if (isRunCommand(copy)) {
                startedRunProcesses.add(p);
            }
            return p;
        }

        static boolean isRunCommand(List<String> c) {
            return c.size() > 1 && "run".equals(c.get(1));
        }

        static boolean isVersionCommand(List<String> c) {
            return c.size() > 1 && "version".equals(c.get(1));
        }

        static boolean isRmCommand(List<String> c) {
            return c.size() > 2 && "rm".equals(c.get(1)) && "-f".equals(c.get(2));
        }

        long countMatching(Function<List<String>, Boolean> predicate) {
            return commands.stream().filter(predicate::apply).count();
        }
    }

    @Test
    void disabledByDefaultDoesNotStartAnyProcess() {
        FakeRunner runner = new FakeRunner(c -> new FakeProcess(0, "ok", ""));
        SandboxExecutionService service = new SandboxExecutionService(new SandboxProperties(), runner);

        SandboxRunResult result = service.runCode(1L, "python", CODE, null);

        assertFalse(result.success());
        assertEquals("DISABLED", result.status());
        assertEquals(0, runner.commands.size(), "Disabled sandbox must not launch any process");
        assertFalse(service.statusInfo().enabled());
        assertFalse(service.statusInfo().dockerAvailable());
    }

    @Test
    void successfulRunUsesHardenedDockerArgsAndPassesCodeViaStdinOnly() {
        String trickyCode = "print('ok; $(echo hi)'); s = '--privileged -v /:/host'";
        FakeRunner runner = new FakeRunner(c -> isVersion(c)
                ? new FakeProcess(0, "24.0.0", "")
                : new FakeProcess(0, "ok\n", ""));
        SandboxExecutionService service = new SandboxExecutionService(enabledProps(), runner);

        SandboxRunResult result = service.runCode(7L, "python3", trickyCode, 5);

        assertTrue(result.success());
        assertEquals("COMPLETED", result.status());
        assertEquals(0, result.exitCode());
        assertEquals("ok\n", result.stdout());
        assertFalse(result.stdoutTruncated());
        assertTrue(result.durationMs() >= 0L);

        List<String> runCmd = runner.commands.stream().filter(FakeRunner::isRunCommand).findFirst().orElseThrow();
        String joined = String.join(" ", runCmd);
        assertTrue(joined.contains("--network none"));
        assertTrue(joined.contains("--read-only"));
        assertTrue(joined.contains("--cap-drop ALL"));
        assertTrue(joined.contains("no-new-privileges"));
        assertTrue(joined.contains("--user 65532:65532"));
        assertTrue(joined.contains("--memory 256m"));
        assertTrue(joined.contains("--pids-limit 64"));
        assertTrue(joined.contains("--rm"));
        for (String arg : runCmd) {
            assertFalse(arg.contains(trickyCode), "Source code must never be interpolated into command arguments");
            assertFalse(arg.contains("--privileged -v"), "Code must not leak into CLI flags");
        }
        assertEquals(trickyCode, new String(runner.startedRunProcesses.peek().stdinBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void timeoutKillsProcessForceRemovesNamedContainerAndReleasesSemaphore() {
        SandboxProperties props = enabledProps();
        props.setTimeoutSeconds(1);
        props.setMaxTimeoutSeconds(1);
        FakeProcess hung = FakeProcess.hanging();
        AtomicBooleanFlag afterFirst = new AtomicBooleanFlag();

        FakeRunner runner = new FakeRunner(c -> {
            if (isVersion(c)) return new FakeProcess(0, "24.0", "");
            if (FakeRunner.isRunCommand(c)) {
                return afterFirst.get() ? new FakeProcess(0, "after-timeout-ok\n", "") : hung;
            }
            return new FakeProcess(0, "", "");
        });

        SandboxExecutionService service = new SandboxExecutionService(props, runner);
        long start = System.nanoTime();
        SandboxRunResult timeoutResult = service.runCode(7L, "python", CODE, 999);

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals("TIMEOUT", timeoutResult.status());
        assertFalse(timeoutResult.success());
        assertTrue(elapsedMs < 5_000L, "Requested timeout 999 must be clamped to maxTimeoutSeconds=1");
        assertTrue(hung.isDestroyed(), "Timed-out docker client process must be destroyed");
        assertTrue(runner.countMatching(FakeRunner::isRmCommand) >= 1L, "docker rm -f must be invoked for cleanup");

        List<String> runCmd = runner.commands.stream().filter(FakeRunner::isRunCommand).findFirst().orElseThrow();
        String containerName = runCmd.get(runCmd.indexOf("--name") + 1);
        boolean matchedExactRm = runner.commands.stream()
                .filter(FakeRunner::isRmCommand)
                .anyMatch(c -> c.get(c.size() - 1).equals(containerName) && containerName.startsWith("agent-sbx-"));
        assertTrue(matchedExactRm, "Force removal must target the exact named sandbox container");

        // Proves the global concurrency semaphore was released in finally.
        afterFirst.set(true);
        SandboxRunResult second = service.runCode(7L, "python", CODE, 5);
        assertTrue(second.success());
        assertEquals("after-timeout-ok\n", second.stdout());
    }

    @Test
    void largeStdoutIsTruncatedByCodePointAndPipeIsFullyDrained() {
        String huge = "a".repeat(200_000) + "😀".repeat(100);
        TrackingByteArrayInputStream tracked = new TrackingByteArrayInputStream(huge.getBytes(StandardCharsets.UTF_8));
        SandboxProperties props = enabledProps();
        props.setMaxOutputChars(1_024);

        FakeRunner runner = new FakeRunner(c -> isVersion(c)
                ? new FakeProcess(0, "24", "")
                : new FakeProcess(tracked, ""));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        SandboxRunResult result = service.runCode(7L, "python", CODE, 5);

        assertTrue(result.success());
        assertTrue(result.stdoutTruncated());
        assertEquals(1_024, result.stdout().codePointCount(0, result.stdout().length()));
        assertEquals(tracked.totalLength(), tracked.bytesRead(), "Drain thread must read past cap to EOF so pipes never block");
    }

    @Test
    void nonZeroExitReturnsFailedWithStderrPreserved() {
        FakeRunner runner = new FakeRunner(c -> isVersion(c)
                ? new FakeProcess(0, "24", "")
                : new FakeProcess(1, "partial", "Traceback: ValueError: boom\n"));
        SandboxExecutionService service = new SandboxExecutionService(enabledProps(), runner);

        SandboxRunResult result = service.runCode(7L, "python", CODE, null);

        assertFalse(result.success());
        assertEquals("FAILED", result.status());
        assertEquals(1, result.exitCode());
        assertEquals("partial", result.stdout());
        assertTrue(result.stderr().contains("ValueError: boom"));
    }

    @Test
    void invalidLanguageBlankCodeAndOversizedCodeRejectedBeforeAnyProcess() {
        SandboxProperties props = enabledProps();
        FakeRunner runner = new FakeRunner(c -> new FakeProcess(0, "", ""));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        assertEquals(ErrorCode.BAD_REQUEST,
                assertThrows(BusinessException.class, () -> service.runCode(1L, "bash", "echo 1", null)).getErrorCode());
        assertEquals(ErrorCode.BAD_REQUEST,
                assertThrows(BusinessException.class, () -> service.runCode(1L, "python", "   ", null)).getErrorCode());
        assertEquals(ErrorCode.BAD_REQUEST,
                assertThrows(BusinessException.class,
                        () -> service.runCode(1L, "python", "x".repeat(props.getMaxCodeChars() + 1), null)).getErrorCode());
        assertEquals(ErrorCode.UNAUTHORIZED,
                assertThrows(BusinessException.class, () -> service.runCode(null, "python", CODE, null)).getErrorCode());
        assertEquals(0, runner.commands.size());
    }

    @Test
    void perUserRateLimitIsEnforcedByAuthenticatedUserId() {
        SandboxProperties props = enabledProps();
        props.setRateLimitPerMinute(2);
        FakeRunner runner = new FakeRunner(c -> isVersion(c)
                ? new FakeProcess(0, "24", "")
                : new FakeProcess(0, "ok\n", ""));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        service.runCode(100L, "python", CODE, null);
        service.runCode(100L, "python", CODE, null);
        BusinessException limited = assertThrows(BusinessException.class,
                () -> service.runCode(100L, "python", CODE, null));
        assertEquals(ErrorCode.TOO_MANY_REQUESTS, limited.getErrorCode());

        // Another user has an independent quota.
        assertTrue(service.runCode(200L, "python", CODE, null).success());
    }

    @Test
    void globalConcurrencyLimitRejectsWhenFullThenRecovers() throws Exception {
        SandboxProperties props = enabledProps();
        props.setMaxConcurrentContainers(1);
        CountDownLatch gate = new CountDownLatch(1);
        FakeRunner runner = new FakeRunner(c -> {
            if (isVersion(c)) return new FakeProcess(0, "24", "");
            if (FakeRunner.isRunCommand(c)) return FakeProcess.gated(gate);
            return new FakeProcess(0, "", "");
        });
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "sandbox-test-caller");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<SandboxRunResult> first = pool.submit(() -> service.runCode(1L, "python", CODE, 10));
            assertTrue(runner.runStartedLatch.await(3, TimeUnit.SECONDS), "First container run should have started");

            BusinessException busy = assertThrows(BusinessException.class,
                    () -> service.runCode(2L, "python", CODE, 5));
            assertEquals(ErrorCode.TOO_MANY_REQUESTS, busy.getErrorCode());

            gate.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).success());
            assertTrue(service.runCode(2L, "python", CODE, 5).success(), "Slot must become available again");
        } finally {
            gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void dockerUnavailableReturnsExplicitStatusAndDoesNotRunContainer() {
        FakeRunner runner = new FakeRunner(c -> new FakeProcess(1, "", "cannot connect to docker daemon"));
        SandboxExecutionService service = new SandboxExecutionService(enabledProps(), runner);

        SandboxRunResult result = service.runCode(7L, "python", CODE, null);

        assertFalse(result.success());
        assertEquals("DOCKER_UNAVAILABLE", result.status());
        assertEquals(0L, runner.countMatching(FakeRunner::isRunCommand));
    }

    @Test
    void unsafeImageConfigIsRejectedWithoutSpawningProcesses() {
        SandboxProperties props = enabledProps();
        props.setImage("--privileged");
        FakeRunner runner = new FakeRunner(c -> new FakeProcess(0, "ok", ""));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.runCode(7L, "python", CODE, null));
        assertEquals(ErrorCode.INTERNAL_ERROR, ex.getErrorCode());
        assertEquals(0, runner.commands.size());
    }

    @Test
    void dockerProbeResultIsCachedWhileEachExecutionStillRunsFreshContainer() {
        FakeRunner runner = new FakeRunner(c -> isVersion(c)
                ? new FakeProcess(0, "24.0.7", "")
                : new FakeProcess(0, "ok\n", ""));
        SandboxExecutionService service = new SandboxExecutionService(enabledProps(), runner);

        assertTrue(service.runCode(1L, "python", CODE, null).success());
        assertTrue(service.runCode(1L, "python", "print(2)", null).success());

        assertEquals(1L, runner.countMatching(FakeRunner::isVersionCommand), "Probe should be cached");
        assertEquals(2L, runner.countMatching(FakeRunner::isRunCommand), "Each runCode must execute a real fresh container");
    }

    @Test
    void hostSecretEnvironmentVariablesAreScrubbedFromDockerCli() {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", "C:\\Windows\\System32");
        env.put("DOCKER_HOST", "tcp://127.0.0.1:2375");
        env.put("DASHSCOPE_API_KEY", "sk-secret");
        env.put("JWT_SECRET", "jwt-secret");
        env.put("MYSQL_PASSWORD", "db-pass");
        env.put("GITHUB_TOKEN", "gh-token");
        env.put("APP_PRIVATE_KEY", "private-key");

        SandboxExecutionService.scrubEnvironment(env);

        assertEquals("C:\\Windows\\System32", env.get("PATH"));
        assertEquals("tcp://127.0.0.1:2375", env.get("DOCKER_HOST"));
        assertFalse(env.containsKey("DASHSCOPE_API_KEY"));
        assertFalse(env.containsKey("JWT_SECRET"));
        assertFalse(env.containsKey("MYSQL_PASSWORD"));
        assertFalse(env.containsKey("GITHUB_TOKEN"));
        assertFalse(env.containsKey("APP_PRIVATE_KEY"));
    }

    private static boolean isVersion(List<String> c) {
        return FakeRunner.isVersionCommand(c);
    }

    private static final class AtomicBooleanFlag {
        private volatile boolean value;

        boolean get() {
            return value;
        }

        void set(boolean v) {
            this.value = v;
        }
    }

    private static final class TrackingByteArrayInputStream extends ByteArrayInputStream {
        private final int totalLength;
        private int bytesRead = 0;

        TrackingByteArrayInputStream(byte[] buf) {
            super(buf);
            this.totalLength = buf.length;
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            int n = super.read(b, off, len);
            if (n > 0) bytesRead += n;
            return n;
        }

        int totalLength() {
            return totalLength;
        }

        int bytesRead() {
            return bytesRead;
        }
    }
}
