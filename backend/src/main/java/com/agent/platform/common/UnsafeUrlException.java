package com.agent.platform.common;

/**
 * URL/SSRF validation failure whose message is a developer-authored, fixed client-safe phrase
 * (never containing hostnames, IPs, ports, credentials or SQL identifiers).
 *
 * <p>Extends {@link IllegalArgumentException} for backward compatibility with existing callers and
 * unit tests asserting {@code IllegalArgumentException}, while allowing {@link GlobalExceptionHandler}
 * to return the specific safe guidance via a dedicated, higher-priority handler.</p>
 */
public class UnsafeUrlException extends IllegalArgumentException {

    public UnsafeUrlException(String message) {
        super(message);
    }

    public UnsafeUrlException(String message, Throwable cause) {
        super(message, cause);
    }
}
