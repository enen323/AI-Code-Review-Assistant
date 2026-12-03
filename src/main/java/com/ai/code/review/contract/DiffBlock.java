package com.ai.code.review.contract;

import java.util.List;

public record DiffBlock(
    String filePath,
    int oldStartLine,
    int newStartLine,
    int oldLines,
    int newLines,
    String header,
    List<DiffLine> lines
) {}
