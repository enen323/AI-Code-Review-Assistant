package com.ai.code.review.tool;

/**
 * Result of one sandboxed command. Output is bounded so a hostile build cannot
 * exhaust memory; {@code timedOut} means the container was killed by the limit.
 */
public record SandboxResult(int exitCode, String stdout, String stderr, boolean timedOut) {
}
