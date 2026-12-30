package com.agent.platform.service.sandbox;

import java.io.IOException;
import java.util.List;

/**
 * Abstraction over launching a child process (Docker CLI). Injected with a fake in unit tests so
 * sandbox security, timeout, output-capping and cleanup behavior are verified without Docker.
 */
@FunctionalInterface
public interface SandboxProcessRunner {
    Process start(List<String> command) throws IOException;
}
