package com.agent.platform.redteamsbx;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxProperties;
import com.agent.platform.service.sandbox.SandboxProcessRunner;
import com.agent.platform.service.sandbox.SandboxRunResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Red-team wave C: Docker sandbox engine adversarial cases — output flooding, timeout cleanup,
 * argv injection, configuration whitelist and concurrency-slot release.
 */
@Timeout(value = 20)
class SandboxEngineRedteamTest {

    private static final String CODE = "print(6 * 7)";

    private static SandboxProperties enabledProps() {
        SandboxProperties p = new SandboxProperties();
        p.setEnabled(true);
        return p;
    }

    /** In-memory child process: captures stdin, serves fixed stdout/stderr, optional hang gate. */
    private static class FakeProcess extends Process {
        private final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        private final InputStream stdout;
        private final InputStream stderr;
        private final CountDownLatch exitLatch = new CountDownLatch(1);
        private final CountDownLatch externalGate;
        private final AtomicInteger exitCode = new AtomicInteger(0);
        private final AtomicBoolean destroyCalled = new AtomicBoolean();
        private final AtomicBoolean forcibleDestroyCalled = new AtomicBoolean();
        private final boolean destroyIneffective;

        FakeProcess(int exitCode, String stdoutText, String stderrText) {
            this(new ByteArrayInputStream(stdoutText.getBytes(StandardCharsets.UTF_8)),
                    new ByteArrayInputStream(stderrText.getBytes(StandardCharsets.UTF_8)), null, exitCode, false);
        }

        FakeProcess(InputStream out, InputStream err, CountDownLatch gate, int exitCode, boolean destroyIneffective) {
            this.stdout = out;
            this.stderr = err;
            this.externalGate = gate;
            this.exitCode.set(exitCode);
            this.destroyIneffective = destroyIneffective;
            if (gate == null) exitLatch.countDown();
        }

        static FakeProcess hanging(boolean ineffective) {
            return new FakeProcess(new ByteArrayInputStream(new byte[0]),
                    new ByteArrayInputStream(new byte[0]), new CountDownLatch(1), 137, ineffective);
        }

        byte[] stdinBytes() {
            return stdin.toByteArray();
        }

        boolean destroyCalled() {
            return destroyCalled.get();
        }

        boolean forcibleDestroyCalled() {
            return forcibleDestroyCalled.get();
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
            if (externalGate != null) externalGate.await(); else exitLatch.await();
            return exitValue();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            boolean opened = externalGate != null
                    ? externalGate.await(timeout, unit) : exitLatch.await(timeout, unit);
            if (opened) exitLatch.countDown();
            return opened;
        }

        @Override
        public int exitValue() {
            if (exitLatch.getCount() > 0) throw new IllegalThreadStateException("still running");
            return exitCode.get();
        }

        @Override
        public void destroy() {
            destroyCalled.set(true);
            if (!destroyIneffective) {
                forcibleDestroyCalled.set(true);
                exitLatch.countDown();
            }
        }

        @Override
        public Process destroyForcibly() {
            forcibleDestroyCalled.set(true);
            exitLatch.countDown();
            return this;
        }
    }

    /** Records every docker CLI argv list and returns scripted processes. */
    private static class FakeRunner implements SandboxProcessRunner {
        final List<List<String>> commands = new CopyOnWriteArrayList<>();
        final List<FakeProcess> started = new CopyOnWriteArrayList<>();
        volatile Function<List<String>, FakeProcess> handler;

        FakeRunner(Function<List<String>, FakeProcess> handler) {
            this.handler = handler;
        }

        @Override
        public Process start(List<String> command) {
            commands.add(List.copyOf(command));
            FakeProcess p = handler.apply(command);
            if (isRun(command)) started.add(p);
            return p;
        }

        static boolean isRun(List<String> c) {
            return c.size() > 1 && "run".equals(c.get(1));
        }

        static boolean isVersion(List<String> c) {
            return c.size() > 1 && "version".equals(c.get(1));
        }

        static boolean isRm(List<String> c) {
            return c.size() > 2 && "rm".equals(c.get(1)) && "-f".equals(c.get(2));
        }

        long countMatching(Function<List<String>, Boolean> p) {
            return commands.stream().filter(p::apply).count();
        }

        List<String> lastRunCmd() {
            return commands.stream().filter(FakeRunner::isRun).findFirst().orElseThrow();
        }
    }

    private static FakeProcess instant(String stdout, String stderr) {
        return new FakeProcess(0, stdout, stderr);
    }

    // ==================== 1. Output flooding: bounded accumulation, full drain ====================

    @Test
    void stdoutAndStderrFloodAreCappedWithoutUnboundedAccumulation() {
        SandboxProperties props = enabledProps();
        // setMaxOutputChars is clamped to a 1_024 floor; use the minimum accepted cap.
        props.setMaxOutputChars(1_024);

        String floodOut = "x".repeat(200_000) + "😀".repeat(100);
        String floodErr = "y".repeat(200_000);
        TrackingStream out = new TrackingStream(floodOut.getBytes(StandardCharsets.UTF_8));
        TrackingStream err = new TrackingStream(floodErr.getBytes(StandardCharsets.UTF_8));

        FakeRunner runner = new FakeRunner(c -> FakeRunner.isVersion(c)
                ? instant("24", "") : new FakeProcess(out, err, null, 0, false));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        SandboxRunResult result = service.runCode(7L, "python", CODE, 5);

        assertTrue(result.success());
        assertEquals(1_024, result.stdout().codePointCount(0, result.stdout().length()));
        assertTrue(result.stderr().codePointCount(0, result.stderr().length()) <= 1_024);
        assertTrue(result.stdoutTruncated());
        assertTrue(result.stderrTruncated());
        // Drain threads must keep reading past the cap so OS pipes never fill and deadlock.
        assertEquals(out.totalLength(), out.bytesRead(), "stdout stream must be drained to EOF");
        assertEquals(err.totalLength(), err.bytesRead(), "stderr stream must be drained to EOF");
    }

    // ==================== 2. Timeout clamping and cleanup ====================

    @Test
    void hugeRequestedTimeoutIsClampedToConfiguredCeiling() {
        SandboxProperties props = enabledProps();
        props.setTimeoutSeconds(1);
        props.setMaxTimeoutSeconds(1);
        FakeProcess hung = FakeProcess.hanging(false);
        FakeRunner runner = new FakeRunner(c -> FakeRunner.isVersion(c) ? instant("24", "")
                : FakeRunner.isRm(c) ? instant("", "") : hung);
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        long start = System.nanoTime();
        SandboxRunResult result = service.runCode(7L, "python", CODE, Integer.MAX_VALUE);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals("TIMEOUT", result.status());
        assertTrue(elapsedMs < 5_000L, "MAX_VALUE timeout must be clamped to max=1, not hang");
        assertTrue(hung.destroyCalled());
        assertTrue(runner.countMatching(FakeRunner::isRm) >= 1L);
    }

    @Test
    void nullZeroNegativeTimeoutFallBackToDefaultAndStillComplete() {
        SandboxProperties props = enabledProps();
        props.setTimeoutSeconds(5);
        FakeRunner runner = new FakeRunner(c -> FakeRunner.isVersion(c) ? instant("24", "") : instant("done\n", ""));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        assertAll(
                () -> assertTrue(service.runCode(7L, "python", CODE, null).success()),
                () -> assertTrue(service.runCode(7L, "python", CODE, 0).success()),
                () -> assertTrue(service.runCode(7L, "python", CODE, -9).success()));
    }

    @Test
    void timeoutCleanupRemovesExactContainerEvenWhenProcessIgnoresDestroy() {
        SandboxProperties props = enabledProps();
        props.setTimeoutSeconds(1);
        props.setMaxTimeoutSeconds(1);
        FakeProcess hung = FakeProcess.hanging(true); // destroy()/forcible leave it running
        FakeRunner runner = new FakeRunner(c -> FakeRunner.isVersion(c) ? instant("24", "")
                : FakeRunner.isRm(c) ? instant("", "") : hung);
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        SandboxRunResult result = service.runCode(7L, "python", CODE, 5);

        assertEquals("TIMEOUT", result.status());
        assertTrue(hung.forcibleDestroyCalled(), "forcible destroy must be attempted on unresponsive child");
        List<List<String>> rm = runner.commands.stream().filter(FakeRunner::isRm).toList();
        assertFalse(rm.isEmpty(), "docker rm -f cleanup must still be issued");
        String containerName = lastRunContainerName(runner.lastRunCmd());
        assertTrue(rm.stream().anyMatch(c -> c.get(c.size() - 1).equals(containerName)));
    }

    // ==================== 3. argv injection: code travels via stdin only ====================

    @Test
    void codeAndForgedFlagsNeverAppearInDockerArgv() {
        String maliciousCode = "print('--privileged -v /var/run/docker.sock:/var/run/docker.sock; $(id)')";
        FakeRunner runner = new FakeRunner(c -> FakeRunner.isVersion(c)
                ? instant("24", "") : instant("ok\n", ""));
        SandboxExecutionService service = new SandboxExecutionService(enabledProps(), runner);

        SandboxRunResult result = service.runCode(7L, "python", maliciousCode, 5);

        assertTrue(result.success());
        List<String> runCmd = runner.lastRunCmd();
        for (String arg : runCmd) {
            assertFalse(arg.contains(maliciousCode), "source code must never enter argv");
            assertFalse(arg.contains("docker.sock"), "socket mount must never appear in argv");
            assertFalse(arg.startsWith("--privileged"), "privileged flag rejected");
            assertFalse(arg.startsWith("-v"), "volume mount rejected");
            assertFalse(arg.startsWith("--mount"), "mount flag rejected");
        }
        // Code is delivered exclusively on stdin.
        assertEquals(1, runner.started.size());
        assertEquals(maliciousCode, new String(runner.started.get(0).stdinBytes(), StandardCharsets.UTF_8));
    }

    // ==================== 3b. Configuration whitelist rejects dangerous values ====================

    @Test
    void dangerousMemoryCpuAndExecutableConfigsAreRejectedBeforeSpawning() {
        assertRejectedConfig(p -> p.setMemoryLimit("256m --privileged"));
        assertRejectedConfig(p -> p.setCpuLimit("1.0; rm -f /"));
        assertRejectedConfig(p -> p.setDockerExecutable("docker --version"));
        assertRejectedConfig(p -> p.setImage("python:3.12-alpine -v /:/host"));
    }

    private void assertRejectedConfig(java.util.function.Consumer<SandboxProperties> mutator) {
        SandboxProperties props = enabledProps();
        mutator.accept(props);
        FakeRunner runner = new FakeRunner(c -> instant("x", "x"));
        SandboxExecutionService service = new SandboxExecutionService(props, runner);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.runCode(7L, "python", CODE, null));
        assertEquals(ErrorCode.INTERNAL_ERROR, ex.getErrorCode());
        assertEquals(0, runner.commands.size(), "invalid config must not spawn any docker process");
    }

    // ==================== 5. Semaphore release on unexpected engine exception ====================

    @Test
    void concurrencySlotIsReleasedWhenEngineThrowsUnexpectedRuntimeException() {
        SandboxProperties props = enabledProps();
        props.setMaxConcurrentContainers(1);
        FakeRunner runner = new FakeRunner(c -> {
            if (FakeRunner.isVersion(c)) return instant("24", "");
            if (FakeRunner.isRun(c)) throw new RuntimeException("boom: internal failure");
            return instant("", "");
        });
        SandboxExecutionService service = new SandboxExecutionService(props, runner);

        // Unexpected RuntimeException escapes the tool boundary but must not hold the semaphore.
        assertThrows(RuntimeException.class, () -> service.runCode(7L, "python", CODE, 5));

        // Fresh run handler succeeds; if the slot leaked, this would be BUSY_REJECTED.
        runner.handler = c -> FakeRunner.isVersion(c) || FakeRunner.isRun(c) ? instant("later-ok\n", "") : instant("", "");
        SandboxRunResult second = service.runCode(7L, "python", CODE, 5);
        assertTrue(second.success(), "released semaphore must allow the next concurrent call");
        assertEquals("later-ok\n", second.stdout());
    }

    private static String lastRunContainerName(List<String> runCmd) {
        return runCmd.get(runCmd.indexOf("--name") + 1);
    }

    private static class TrackingStream extends ByteArrayInputStream {
        private final int totalLength;
        private int bytesRead = 0;

        TrackingStream(byte[] buf) {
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
