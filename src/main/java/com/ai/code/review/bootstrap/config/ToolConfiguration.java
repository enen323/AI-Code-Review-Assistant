package com.ai.code.review.bootstrap.config;

import com.ai.code.review.contract.StaticAnalysisTool;
import com.ai.code.review.tool.DockerSandbox;
import com.ai.code.review.tool.MavenStaticAnalysisRunner;
import com.ai.code.review.tool.StaticAnalysisService;
import com.ai.code.review.tool.ToolLimits;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the {@code tool} module: maps {@code review.tool.*} properties to
 * {@link ToolLimits} and constructs the sandboxed static-analysis stack.
 */
@Configuration
public class ToolConfiguration {

    @Bean
    public ToolLimits toolLimits(ReviewProperties properties) {
        ReviewProperties.Tool tool = properties.tool() != null
                ? properties.tool()
                : new ReviewProperties.Tool(null, null, null, null, null, null, null);
        return new ToolLimits(
                tool.timeout(),
                tool.compileTimeout(),
                tool.image(),
                tool.mavenRepositoryUrl(),
                tool.memoryBytes(),
                tool.cpus(),
                tool.pidsLimit());
    }

    @Bean
    public DockerSandbox dockerSandbox(ToolLimits limits) {
        return new DockerSandbox(limits);
    }

    @Bean
    public MavenStaticAnalysisRunner mavenStaticAnalysisRunner(DockerSandbox sandbox, ToolLimits limits) {
        return new MavenStaticAnalysisRunner(sandbox, limits);
    }

    @Bean
    public StaticAnalysisTool staticAnalysisTool(DockerSandbox sandbox, MavenStaticAnalysisRunner runner) {
        return new StaticAnalysisService(sandbox, runner);
    }
}
