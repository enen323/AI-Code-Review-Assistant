package com.ai.code.review.contract;

/**
 * A single line-level comment to publish on a merge request.
 */
public record LineComment(
    String filePath,
    PositionType positionType,
    int oldLine,
    int newLine,
    String body
) {}
