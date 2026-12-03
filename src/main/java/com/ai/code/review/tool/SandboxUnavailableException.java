package com.ai.code.review.tool;

/**
 * Raised when the sandbox cannot be used at all, e.g. Docker is missing or the
 * workspace cannot be handed to a non-root container user. Callers translate it
 * to {@code ToolExecutionStatus.SANDBOX_UNAVAILABLE}; host execution is never a
 * fallback.
 */
class SandboxUnavailableException extends RuntimeException {

    SandboxUnavailableException(String message) {
        super(message);
    }
}
