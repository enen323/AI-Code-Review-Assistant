# P0 Acceptance Record

P0 is the GitLab-only core review chain: webhook → context → static analysis →
multi-agent review → aggregation → summary comment + line comments, with
idempotent publishing.

This file records **only what is actually proven by the code in this repository**
and names exactly what is **not** verified here, together with the command that
must prove it. Nothing in this file is a pass mark that was not produced by a
test run. It lives at the repository root because `.gitignore` excludes `docs/`
(local planning documents only).

## Reproduce locally

```bash
mvn -o test      # unit + Spring context tests
mvn -o verify    # adds the *IT integration tests (Failsafe)
```

CI (`.github/workflows/ci.yml`) additionally requires real Docker:

```bash
docker info
docker build -t ai-code-review/sandbox:maven-jdk21 sandbox/
mvn -B clean verify
test -f target/static-analysis-sandbox.ok    # a skipped sandbox IT is not acceptance
```

## Checklist (spec §8.3)

| §8.3 requirement | Evidence in this repository | Status here |
|---|---|---|
| Module dependency graph is acyclic and ArchUnit passes | `src/test/java/com/ai/code/review/architecture/ArchitectureTest.java` — `modulesFollowAllowedDependencyTable`, `moduleGraphHasNoCycles`, `contractHasNoProjectDependencies`, `coreModulesDoNotDependOnBootstrap` | Verified (`mvn -o test`) |
| GitLab MR webhook → summary comment → line comment chain is runnable | Contract level: `scm/gitlab/GitLabScmClientTest`, `report/ScmCommentPublisherTest`, `bootstrap/WebhookRouteRemovalTest`, `AiCodeReviewIntegrationTest` (full pipeline with mocked SCM/LLM). Real round-trip: `src/test/java/com/ai/code/review/GitLabLiveIT.java` | **Not verified here** (no GitLab instance/token) — see below |
| Repeated GitLab events do not duplicate comments; stale `sourceSha` events are ignored | `application/ReviewApplicationServiceTest` (`claimRejectedShortCircuits…`, `staleHeadMarksStaleAndNeverPublishes`), `report/ScmCommentPublisherTest` (per-SHA publication keys and in-place summary update), `scm/gitlab/ReviewEventStateRepositoryTest` (duplicate event, stale head, abandoned `IN_PROGRESS` claim retried after `review.claim.max-in-progress`, `SUCCEEDED` never re-claimed), `application/ReviewTaskEventListenerTest` (a fatal `Error` releases the claim), `scm/gitlab/CommentPublicationRepositoryTest` | Verified (`mvn -o test`) |
| GitHub is not on the P0 path: no `github-api`, no GitHub webhook endpoints | `bootstrap/WebhookRouteRemovalTest` (`/webhook/pr` and `/webhook/push` absent, only `/webhook/gitlab/mr` mapped); `grep -n "github-api" pom.xml` returns nothing | Verified (`mvn -o test` + grep) |
| F-04 produces real sources, surrounding code, related files, dependency graph | `context/ContextBuilderTest`, `context/ContextWindowBuilderTest`, `context/RelatedFileResolverTest`, `context/JavaAstAnalyzerTest`, `context/SourceWorkspaceServiceTest`, `context/ArchiveExtractorTest`; `agent/PromptContextTest` and the four agent prompt tests prove the context reaches the prompts, bounded by `review.agent.max-context-chars` | Verified (`mvn -o test`) |
| F-07 runs real SpotBugs and Checkstyle and injects the findings into agents | `StaticAnalysisAcceptanceTest` (fixtures in the real tools' XML output shape → production parsers → normalized `ToolFinding` → agent prompts → published markdown/line comments); `tool/StaticAnalysisServiceTest`, `tool/SpotBugsXmlParserTest`, `tool/CheckstyleXmlParserTest`; the **real report bytes** only come from the container run in `tool/StaticAnalysisSandboxIT` | Chain after the tool output verified without Docker; the **real container run is not verified here** — see below |
| Agent hallucinated paths, out-of-range lines and missing severities are rejected | `agent/ReviewResultValidatorTest`, `agent/security/SecurityAgentTest`, `agent/logic/LogicAgentTest`, `agent/codestyle/CodeStyleAgentTest`, `agent/architecture/ArchitectureAgentTest`, `orchestration/OrchestratorAgentTest` | Verified (`mvn -o test`) |
| `mvn test` and `mvn verify` pass | Both run green in this environment; reproduce with the two commands under "Reproduce locally" above | Verified |
| The Spring context test no longer skips for a missing database | `AiCodeReviewAssistantApplicationTests` boots the real context with `DataSourceAutoConfiguration`, `DataSourceTransactionManagerAutoConfiguration`, `HibernateJpaAutoConfiguration`, and `FlywayAutoConfiguration` excluded and `JdbcTemplate`/`ReviewEventStore`/`CommentPublicationStore` mocked; no `@Disabled` anywhere in the suite | Verified (`mvn -o test`) |
| P0 scope and architecture are documented | This file, `README.md`, and `docs/ai-code-review-assistant-plan.md` ("P0 status") | Verified |

## Not verified in this environment

These two items are gaps in this machine, not in the code. Each names the exact
command that CI or an operator must run to prove it.

### 1. Real SpotBugs/Checkstyle container run

The Docker CLI and daemon are present, but this machine has no registry access:
`docker build sandbox/` fails to resolve `maven:3.9.9-eclipse-temurin-21` and no
local images exist. `StaticAnalysisSandboxIT` therefore skips with a diagnostic
instead of pretending the tools ran.

Prove it with:

```bash
docker info
docker build -t ai-code-review/sandbox:maven-jdk21 sandbox/
mvn -B clean verify
cat target/static-analysis-sandbox.ok    # written only when the container run succeeded
```

`StaticAnalysisSandboxIT` writes `target/static-analysis-sandbox.ok` only after
the real SpotBugs and Checkstyle reports were produced and parsed; CI fails the
job when that marker is missing.

### 2. Live GitLab round-trip (webhook → summary comment → line comment)

No GitLab instance or token is available here, so `GitLabLiveIT` skips unless
`GITLAB_LIVE_TEST=true`. The test needs a running instance of this application
(database and AI key configured) plus:

| Variable | Meaning |
|---|---|
| `GITLAB_LIVE_TEST` | must be `true`; otherwise the test skips and writes nothing |
| `GITLAB_BASE_URL` | GitLab base URL |
| `GITLAB_TOKEN` | token with `api` scope on the test project |
| `GITLAB_WEBHOOK_SECRET` | the same secret the application under test uses |
| `GITLAB_LIVE_PROJECT` | project id or path with the open merge request |
| `GITLAB_LIVE_MERGE_REQUEST_IID` | merge-request IID to review |
| `GITLAB_LIVE_APP_URL` | running application, default `http://localhost:8080` |
| `GITLAB_LIVE_TIMEOUT_SECONDS` | wait for the async review, default `900`; a malformed value falls back to the default |

The target merge request must contain **at least one real defect the agents report**.
Publishing is per finding, so with no finding there is no line comment to wait for and
the test legitimately times out.

Prove it with (application already running):

```bash
GITLAB_LIVE_TEST=true \
GITLAB_BASE_URL=https://gitlab.example.com \
GITLAB_TOKEN=... \
GITLAB_WEBHOOK_SECRET=... \
GITLAB_LIVE_PROJECT=group/project \
GITLAB_LIVE_MERGE_REQUEST_IID=1 \
GITLAB_LIVE_APP_URL=http://localhost:8080 \
mvn -o verify -Dit.test=GitLabLiveIT -DfailIfNoTests=false
```

On success the test writes the evidence record (project path, MR IID, source SHA,
summary comment URL, line comment URL, summary comment `updated_at`) to
`target/gitlab-live-evidence.txt`. It writes nothing else — no source-tree edit — so
paste that record into this file when keeping it with the checklist. A run only
passes when the summary comment was updated at or after the run started, or when at
least one of the matched comments is new; two pre-existing comments fail the test.
When it skips, nothing is written.

## Post-P0 blockers

Known gaps that are deliberately **not** solved in P0. Each one is a merge blocker
for the next milestone, not a pass mark for this one.

1. **Sandbox egress allowlist / proxy.** The P0 contract is `docker run
   --network none`: the container has no network at all and can only resolve
   dependencies warmed into `/opt/m2repo` in the image. Setting
   `review.tool.maven-repository-url` switches the container to the default
   bridge network, which grants **full outbound reachability**, not just the
   configured repository host. Until a filtering egress proxy exists, that knob
   is an explicit, discouraged opt-in for deployments that accept the risk (see
   `README.md`).
2. **Real multi-module container behaviour.** `StaticAnalysisSandboxIT` builds one
   module; the aggregated per-module report path is covered by unit tests only, so
   a real multi-module Maven build inside the sandbox is still unproven.

## Rendering note

Tool rule ids are rendered in the per-finding comment body and in the aggregated
result title; the summary table shows file, line, severity, category and
description only (rendering unchanged in P0). `StaticAnalysisAcceptanceTest`
asserts exactly that, so the F-07 acceptance claim is not overstated.
