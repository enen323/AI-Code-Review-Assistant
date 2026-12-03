package com.ai.code.review.bootstrap.config;

import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.context.ContextBuilder;
import com.ai.code.review.context.ContextWindowBuilder;
import com.ai.code.review.context.GitDiffParser;
import com.ai.code.review.context.JavaAstAnalyzer;
import com.ai.code.review.context.RelatedFileResolver;
import com.ai.code.review.context.ReviewLimits;
import com.ai.code.review.context.SourceWorkspaceService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the {@code context} module: maps bound {@code review.*} properties to
 * {@link ReviewLimits} and constructs the source workspace, AST, window, and
 * related-file collaborators plus the {@link ContextBuilder}.
 */
@Configuration
public class ContextConfiguration {

    @Bean
    public ReviewLimits reviewLimits(ReviewProperties properties) {
        return new ReviewLimits(
                orDefault(properties.maxArchiveBytes(), ReviewLimits.DEFAULT_MAX_ARCHIVE_BYTES),
                orDefault(properties.maxArchiveEntries(), ReviewLimits.DEFAULT_MAX_ARCHIVE_ENTRIES),
                orDefault(properties.maxFileBytes(), ReviewLimits.DEFAULT_MAX_FILE_BYTES),
                orDefault(properties.contextLinesBefore(), ReviewLimits.DEFAULT_CONTEXT_LINES_BEFORE),
                orDefault(properties.contextLinesAfter(), ReviewLimits.DEFAULT_CONTEXT_LINES_AFTER),
                orDefault(properties.maxRelatedFiles(), ReviewLimits.DEFAULT_MAX_RELATED_FILES),
                orDefault(properties.maxGraphNodes(), ReviewLimits.DEFAULT_MAX_GRAPH_NODES),
                orDefault(properties.maxGraphEdges(), ReviewLimits.DEFAULT_MAX_GRAPH_EDGES),
                properties.toolTimeout() != null
                        ? properties.toolTimeout() : ReviewLimits.DEFAULT_TOOL_TIMEOUT,
                orDefault(properties.maxConcurrency(), ReviewLimits.DEFAULT_MAX_CONCURRENCY));
    }

    @Bean
    public SourceWorkspaceService sourceWorkspaceService(ScmClient scmClient, ReviewLimits limits) {
        return new SourceWorkspaceService(scmClient, limits);
    }

    @Bean
    public JavaAstAnalyzer javaAstAnalyzer() {
        return new JavaAstAnalyzer();
    }

    @Bean
    public ContextWindowBuilder contextWindowBuilder(GitDiffParser diffParser, ReviewLimits limits) {
        return new ContextWindowBuilder(diffParser, limits);
    }

    @Bean
    public RelatedFileResolver relatedFileResolver(JavaAstAnalyzer astAnalyzer, ReviewLimits limits) {
        return new RelatedFileResolver(astAnalyzer, limits);
    }

    @Bean
    public ContextBuilder contextBuilder(GitDiffParser diffParser, ScmClient scmClient,
                                         SourceWorkspaceService workspaceService, ReviewLimits limits,
                                         ContextWindowBuilder windowBuilder, JavaAstAnalyzer astAnalyzer,
                                         RelatedFileResolver relatedFileResolver) {
        return new ContextBuilder(diffParser, scmClient, workspaceService, limits,
                windowBuilder, astAnalyzer, relatedFileResolver);
    }

    private static long orDefault(Long value, long fallback) {
        return value != null ? value : fallback;
    }

    private static int orDefault(Integer value, int fallback) {
        return value != null ? value : fallback;
    }
}
