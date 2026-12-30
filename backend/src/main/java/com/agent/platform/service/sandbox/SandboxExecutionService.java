package com.agent.platform.service.sandbox;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Docker-isolated Python sandbox engine.
 *
 * Security design:
 * - Disabled by default; never executes Python directly on the host JVM OS user.
 * - Executes code via container stdin (`python -B -`), never interpolated into shell args.
 * - Container hardening: --network none, --read-only, non-exec tmpfs, --cap-drop ALL,
 *   no-new-privileges, non-root uid/gid, pids/memory/CPU limits, --rm + named cleanup.
 * - Output is drained concurrently on two threads with hard byte/character caps so a flooding
 *   script can neither OOM the JVM nor deadlock on full OS pipes.
 * - Rate limited per authenticated userId and bounded globally by a container concurrency semaphore.
 */
@Service
public class SandboxExecutionService {

    private static final Logger log = LoggerFactory.getLogger(SandboxExecutionService.class);
    private static final long PROBE_TIMEOUT_SECONDS = 3L;
    private static final long REMOVE_TIMEOUT_SECONDS = 5L;
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_RATE_BUCKETS = 10_000;

    private static final Pattern IMAGE_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._/:-]*$");
    private static final Pattern MEMORY_PATTERN =
            Pattern.compile("^[0-9]{1,8}([kKmMgG]([bB])?)?$");
    private static final Pattern CPU_PATTERN =
            Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,2})?$");

    private final SandboxProperties properties;
    private final SandboxProcessRunner processRunner;
    private final MeterRegistry meterRegistry;
    private final LongSupplier clock;
    private final Semaphore concurrencySemaphore;
    private final Map<Long, long[]> userWindows = new ConcurrentHashMap<>();

    private final Object probeLock = new Object();
    private volatile boolean cachedDockerAvailable = false;
    private volatile long lastProbeAtMs = 0L;

    @Autowired
    public SandboxExecutionService(SandboxProperties properties,
                                   @Autowired(required = false) MeterRegistry meterRegistry) {
        this(properties, defaultProcessRunner(),
                meterRegistry != null ? meterRegistry : new SimpleMeterRegistry(), System::currentTimeMillis);
    }

    public SandboxExecutionService(SandboxProperties properties, SandboxProcessRunner processRunner) {
        this(properties, processRunner, new SimpleMeterRegistry(), System::currentTimeMillis);
    }

    public SandboxExecutionService(SandboxProperties properties,
                                   SandboxProcessRunner processRunner,
                                   MeterRegistry meterRegistry,
                                   LongSupplier clock) {
        this.properties = properties;
        this.processRunner = processRunner;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.concurrencySemaphore = new Semaphore(properties.getMaxConcurrentContainers());
    }

    public SandboxStatusView statusInfo() {
        return new SandboxStatusView(
                properties.isEnabled(),
                isDockerAvailable(),
                "python",
                properties.getMaxCodeChars(),
                properties.getMaxTimeoutSeconds(),
                properties.getMaxConcurrentContainers(),
                properties.getRateLimitPerMinute()
        );
    }

    public SandboxRunResult runCode(Long userId, String language, String code, Integer requestedTimeoutSeconds) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        String normalizedLang = (language == null || language.isBlank())
                ? "python" : language.trim().toLowerCase(Locale.ROOT);
        if (!"python".equals(normalizedLang) && !"python3".equals(normalizedLang)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "代码沙箱当前仅支持 Python（language=python）");
        }
        if (code == null || code.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "代码内容不能为空");
        }
        int maxCodeChars = properties.getMaxCodeChars();
        if (code.length() > maxCodeChars) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "代码长度超出上限（最大 " + maxCodeChars + " 字符）");
        }

        if (!properties.isEnabled()) {
            recordMetric("DISABLED", 0L);
            return new SandboxRunResult(false, "DISABLED", -1, "", "", false, false, 0L,
                    "代码沙箱默认安全关闭（app.sandbox.enabled=false）。请确认 Docker 可用后由管理员显式开启。");
        }

        validateRuntimeConfig();
        checkUserRateLimit(userId);

        if (!concurrencySemaphore.tryAcquire()) {
            recordMetric("BUSY_REJECTED", 0L);
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "当前沙箱并发运行槽已满，请稍后重试");
        }

        long startMs = clock.getAsLong();
        try {
            if (!isDockerAvailable()) {
                long dur = Math.max(0L, clock.getAsLong() - startMs);
                recordMetric("DOCKER_UNAVAILABLE", dur);
                return new SandboxRunResult(false, "DOCKER_UNAVAILABLE", -1, "", "", false, false, dur,
                        "Docker 守护进程不可用或无法连接，请检查 Docker 服务状态");
            }

            int effectiveTimeout = resolveTimeout(requestedTimeoutSeconds);
            String containerName = "agent-sbx-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            List<String> cmd = buildDockerRunCommand(containerName, properties.getImage());

            Process process;
            try {
                process = processRunner.start(cmd);
            } catch (IOException e) {
                invalidateProbeCache();
                long dur = Math.max(0L, clock.getAsLong() - startMs);
                log.warn("Sandbox docker run failed to start for user {}: {}", userId, e.getMessage());
                recordMetric("DOCKER_UNAVAILABLE", dur);
                return new SandboxRunResult(false, "DOCKER_UNAVAILABLE", -1, "", "", false, false, dur,
                        "无法启动 Docker 沙箱进程，请检查 Docker 安装与权限");
            }

            CapturedOutput[] outHolder = new CapturedOutput[1];
            CapturedOutput[] errHolder = new CapturedOutput[1];
            int maxOutChars = properties.getMaxOutputChars();
            Thread outThread = startDrainThread(process.getInputStream(), maxOutChars, "stdout", outHolder);
            Thread errThread = startDrainThread(process.getErrorStream(), maxOutChars, "stderr", errHolder);

            // Feed code exclusively via container stdin so shell metacharacters in code are just Python text.
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(code.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            } catch (IOException ioEx) {
                // Process may already have exited with non-zero status; still collect its stderr below.
                log.debug("Sandbox stdin write ended early for container {}: {}", containerName, ioEx.getMessage());
            }

            boolean finished;
            try {
                finished = process.waitFor(effectiveTimeout, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                cleanupProcessAndContainer(process, containerName);
                joinQuietly(outThread, 2_000L);
                joinQuietly(errThread, 2_000L);
                long dur = Math.max(0L, clock.getAsLong() - startMs);
                recordMetric("INTERRUPTED", dur);
                return new SandboxRunResult(false, "TIMEOUT", -1, safeText(outHolder), safeText(errHolder),
                        safeTruncated(outHolder), safeTruncated(errHolder), dur, "代码执行被中断，沙箱已清理");
            }

            if (!finished) {
                cleanupProcessAndContainer(process, containerName);
                joinQuietly(outThread, 3_000L);
                joinQuietly(errThread, 3_000L);
                long dur = Math.max(0L, clock.getAsLong() - startMs);
                log.info("Sandbox execution timed out: user={}, container={}, timeout={}s",
                        userId, containerName, effectiveTimeout);
                recordMetric("TIMEOUT", dur);
                return new SandboxRunResult(false, "TIMEOUT", -1, safeText(outHolder), safeText(errHolder),
                        safeTruncated(outHolder), safeTruncated(errHolder), dur,
                        "代码执行超时（上限 " + effectiveTimeout + " 秒），沙箱容器已强制终止清理");
            }

            joinQuietly(outThread, 5_000L);
            joinQuietly(errThread, 5_000L);
            if (outThread.isAlive() || errThread.isAlive()) {
                forceRemoveContainer(containerName);
            }

            int exitCode = safeExitCode(process);
            String stdout = safeText(outHolder);
            String stderr = safeText(errHolder);
            boolean success = exitCode == 0;
            String status = success ? "COMPLETED" : "FAILED";
            long dur = Math.max(0L, clock.getAsLong() - startMs);
            log.info("Sandbox execution finished: user={}, status={}, exitCode={}, durationMs={}, codeChars={}",
                    userId, status, exitCode, dur, code.length());
            recordMetric(status, dur);
            return new SandboxRunResult(success, status, exitCode, stdout, stderr,
                    safeTruncated(outHolder), safeTruncated(errHolder), dur,
                    success ? "执行完成" : "代码执行失败（退出码 " + exitCode + "）");
        } finally {
            concurrencySemaphore.release();
        }
    }

    public boolean isDockerAvailable() {
        if (!properties.isEnabled()) {
            return false;
        }
        long now = clock.getAsLong();
        long cacheMs = properties.getProbeCacheSeconds() * 1_000L;
        if (lastProbeAtMs > 0L && now - lastProbeAtMs < cacheMs) {
            return cachedDockerAvailable;
        }
        synchronized (probeLock) {
            now = clock.getAsLong();
            if (lastProbeAtMs > 0L && now - lastProbeAtMs < cacheMs) {
                return cachedDockerAvailable;
            }
            boolean available = probeDockerNow();
            cachedDockerAvailable = available;
            lastProbeAtMs = clock.getAsLong();
            return available;
        }
    }

    private boolean probeDockerNow() {
        List<String> cmd = List.of(properties.getDockerExecutable(), "version", "--format", "{{.Server.Version}}");
        Process p = null;
        try {
            p = processRunner.start(cmd);
            try (OutputStream stdin = p.getOutputStream()) {
                // close stdin immediately so docker CLI never waits for input
            } catch (IOException ignored) {
                // ignore broken pipe on probe
            }
            CapturedOutput[] out = new CapturedOutput[1];
            CapturedOutput[] err = new CapturedOutput[1];
            Thread t1 = startDrainThread(p.getInputStream(), 2_048, "probe-out", out);
            Thread t2 = startDrainThread(p.getErrorStream(), 2_048, "probe-err", err);
            boolean finished = p.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            joinQuietly(t1, 1_000L);
            joinQuietly(t2, 1_000L);
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private List<String> buildDockerRunCommand(String containerName, String image) {
        List<String> cmd = new ArrayList<>();
        cmd.add(properties.getDockerExecutable());
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("-i");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("--network");
        cmd.add("none");
        cmd.add("--read-only");
        cmd.add("--tmpfs");
        cmd.add("/tmp:rw,nosuid,nodev,noexec,size=32m");
        cmd.add("--cap-drop");
        cmd.add("ALL");
        cmd.add("--security-opt");
        cmd.add("no-new-privileges");
        cmd.add("--pids-limit");
        cmd.add(String.valueOf(properties.getPidsLimit()));
        cmd.add("--memory");
        cmd.add(properties.getMemoryLimit());
        cmd.add("--cpus");
        cmd.add(properties.getCpuLimit());
        cmd.add("--user");
        cmd.add("65532:65532");
        cmd.add(image);
        cmd.add("python");
        cmd.add("-B");
        cmd.add("-");
        return List.copyOf(cmd);
    }

    private void cleanupProcessAndContainer(Process process, String containerName) {
        try {
            process.destroy();
        } catch (Exception ignored) {
        }
        forceRemoveContainer(containerName);
        try {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        } catch (Exception ignored) {
        }
    }

    private void forceRemoveContainer(String containerName) {
        Process p = null;
        try {
            p = processRunner.start(List.of(properties.getDockerExecutable(), "rm", "-f", containerName));
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
            }
            // Drain outputs so a verbose daemon error cannot block removal pipe buffers.
            startDrainThread(p.getInputStream(), 4_096, "rm-out", new CapturedOutput[1]);
            startDrainThread(p.getErrorStream(), 4_096, "rm-err", new CapturedOutput[1]);
            if (!p.waitFor(REMOVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (IOException e) {
            log.warn("Failed to launch docker rm -f for sandbox container {}: {}", containerName, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) {
                p.destroyForcibly();
            }
        } catch (Exception e) {
            if (p != null) {
                try {
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private int resolveTimeout(Integer requested) {
        int configuredDefault = properties.getTimeoutSeconds();
        int max = properties.getMaxTimeoutSeconds();
        int desired = (requested == null || requested <= 0) ? configuredDefault : requested;
        return Math.max(1, Math.min(max, desired));
    }

    private void validateRuntimeConfig() {
        String image = properties.getImage();
        if (image == null || image.length() > 255 || !IMAGE_PATTERN.matcher(image).matches()) {
            log.error("Invalid app.sandbox.image configuration rejected before execution");
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "沙箱镜像配置不合法，请联系管理员检查 app.sandbox 配置");
        }
        String mem = properties.getMemoryLimit();
        String cpu = properties.getCpuLimit();
        if (mem == null || !MEMORY_PATTERN.matcher(mem).matches()
                || cpu == null || !CPU_PATTERN.matcher(cpu).matches() || Double.parseDouble(cpu) <= 0d) {
            log.error("Invalid app.sandbox memory/cpu configuration rejected before execution");
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "沙箱资源配置不合法，请联系管理员检查 app.sandbox 配置");
        }
        String exe = properties.getDockerExecutable();
        boolean exeUnsafe = exe == null || exe.isBlank()
                || exe.chars().anyMatch(Character::isISOControl)
                || exe.contains(" ") || exe.contains("\t")
                || exe.startsWith("-");
        if (exeUnsafe) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "Docker 可执行文件配置不合法");
        }
    }

    private void checkUserRateLimit(Long userId) {
        int limit = properties.getRateLimitPerMinute();
        long now = clock.getAsLong();
        AtomicBoolean allowed = new AtomicBoolean(false);
        userWindows.compute(userId, (k, old) -> {
            if (old == null || now - old[0] >= WINDOW_MS || now < old[0]) {
                allowed.set(true);
                return new long[]{now, 1L};
            }
            if (old[1] < limit) {
                old[1]++;
                allowed.set(true);
            } else {
                allowed.set(false);
            }
            return old;
        });
        if (userWindows.size() > MAX_RATE_BUCKETS) {
            userWindows.entrySet().removeIf(e -> now - e.getValue()[0] >= WINDOW_MS);
        }
        if (!allowed.get()) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                    "代码沙箱调用过于频繁（每用户每分钟上限 " + limit + " 次），请稍后再试");
        }
    }

    private void invalidateProbeCache() {
        lastProbeAtMs = 0L;
        cachedDockerAvailable = false;
    }

    private static Thread startDrainThread(InputStream in, int maxChars, String name, CapturedOutput[] target) {
        Thread t = new Thread(() -> {
            try {
                target[0] = drainBounded(in, maxChars);
            } catch (Exception e) {
                target[0] = new CapturedOutput("", false, 0L);
            }
        }, "sandbox-drain-" + name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static CapturedOutput drainBounded(InputStream in, int maxChars) throws IOException {
        int byteCap = Math.max(4_096, maxChars * 4 + 8);
        ByteArrayOutputStream buf = new ByteArrayOutputStream(Math.min(byteCap, 32_768));
        long total = 0L;
        byte[] chunk = new byte[4_096];
        int n;
        try {
            while ((n = in.read(chunk)) != -1) {
                total += n;
                if (buf.size() < byteCap) {
                    int remaining = byteCap - buf.size();
                    buf.write(chunk, 0, Math.min(n, remaining));
                }
                // Always keep reading even after cap is reached so OS pipes never fill and deadlock.
            }
        } catch (IOException e) {
            // On forceful process/container termination the pipe breaks; return what was already captured.
        }
        byte[] bytes = buf.toByteArray();
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        boolean truncated = total > bytes.length || decoded.codePointCount(0, decoded.length()) > maxChars;
        if (decoded.codePointCount(0, decoded.length()) > maxChars) {
            int end = decoded.offsetByCodePoints(0, maxChars);
            decoded = decoded.substring(0, end);
        }
        return new CapturedOutput(decoded, truncated, total);
    }

    private static int safeExitCode(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException e) {
            try {
                process.destroyForcibly();
            } catch (Exception ignored) {
            }
            return -1;
        }
    }

    private static String safeText(CapturedOutput[] holder) {
        return holder[0] == null ? "" : holder[0].text();
    }

    private static boolean safeTruncated(CapturedOutput[] holder) {
        return holder[0] != null && holder[0].truncated();
    }

    private static void joinQuietly(Thread t, long timeoutMs) {
        try {
            t.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void recordMetric(String status, long durationMs) {
        try {
            meterRegistry.counter("agent.sandbox.executions", "status", status).increment();
            meterRegistry.timer("agent.sandbox.duration", "status", status).record(durationMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    private static SandboxProcessRunner defaultProcessRunner() {
        return command -> {
            ProcessBuilder pb = new ProcessBuilder(command);
            scrubEnvironment(pb.environment());
            pb.redirectErrorStream(false);
            return pb.start();
        };
    }

    /**
     * Defense in depth: strip host secrets from the Docker CLI's environment as well (containers only
     * get explicit env flags, but avoiding secret inheritance in child CLI processes limits blast radius).
     */
    static void scrubEnvironment(Map<String, String> env) {
        List<String> toRemove = new ArrayList<>();
        for (String key : env.keySet()) {
            String up = key.toUpperCase(Locale.ROOT);
            if (up.contains("API_KEY") || up.contains("SECRET") || up.contains("PASSWORD")
                    || up.contains("PRIVATE_KEY") || up.contains("ACCESS_KEY") || up.startsWith("JWT_")
                    || up.endsWith("TOKEN") || up.contains("_TOKEN_")) {
                toRemove.add(key);
            }
        }
        for (String k : toRemove) {
            env.remove(k);
        }
    }

    private record CapturedOutput(String text, boolean truncated, long totalBytes) {
    }
}
