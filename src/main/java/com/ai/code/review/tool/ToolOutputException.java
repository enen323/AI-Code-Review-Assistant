package com.ai.code.review.tool;

/**
 * Raised when a static-analysis tool could not produce usable output: missing
 * binary, timeout, or unreadable/malformed XML. Never an empty successful result.
 */
class ToolOutputException extends RuntimeException {

    ToolOutputException(String message) {
        super(message);
    }

    ToolOutputException(String message, Throwable cause) {
        super(message, cause);
    }
}
