# AI Code Review Assistant

A multi-agent AI code review service for **GitLab merge requests**: a webhook
triggers context construction, sandboxed static analysis, four parallel AI review
agents, aggregation, and idempotent publishing of one summary comment plus line
comments back onto the merge request.

Built with Java 21, Spring Boot 3.4, Spring AI, PostgreSQL 16 + pgvector, and
Docker for the static-analysis sandbox.

## P0 scope

P0 is the GitLab-only core chain (spec F-01 … F-10):

- **Trigger** — `POST /webhook/gitlab/mr` with a shared `X-Gitlab-Token` secret,
  mapped to review tasks for MR `open` / `update` / `reopen`.
- **Context (F-04)** — real diff, surrounding source, related files, Java AST and a
  dependency graph, from the GitLab API and a disposable source workspace.
- **Static analysis (F-07)** — SpotBugs and Checkstyle executed inside a throwaway
  Docker container (read-only root, no secrets, and **no network by default** —
  `docker run --network none`, so only the dependencies warmed into `/opt/m2repo`
  in the image resolve). Results are normalized and injected into the matching
  agent prompt. The one knob that changes this is
  `review.tool.maven-repository-url` (described under Configuration below).
- **Agents (F-05/F-06)** — Security, Logic, CodeStyle, and Architecture agents in
  parallel, every finding validated against the changed files and line ranges.
- **Aggregation + report (F-08/F-10)** — deduplicated, severity-sorted Markdown.
- **Publishing (F-09)** — one summary comment per MR (updated in place) and line
  comments that are published at most once per finding and source SHA.

**GitHub is not part of the P0 runtime.** The GitHub webhook endpoints and the
GitHub SDK were removed; `/webhook/pr` and `/webhook/push` are no longer mapped,
and `pom.xml` has no `github-api` dependency.

P1/P2 features in the original plan (feedback learning, incremental review, web
console, CI quality gate integration) are **not** delivered by P0.

See `P0-ACCEPTANCE.md` for the acceptance checklist, what is proven by which
test, and which two items still need a live environment.

## Prerequisites

- **JDK 21** (Temurin recommended)
- **Maven 3.9+**
- **Docker** — required for F-07. The sandbox image must be built locally
  (it is never pulled during analysis):
  ```bash
  docker build -t ai-code-review/sandbox:maven-jdk21 sandbox/
  ```
  Without Docker, or without that image, static analysis reports
  `SANDBOX_UNAVAILABLE` and never falls back to running tools on the host.
- **PostgreSQL 16 + pgvector** (`pgvector/pgvector:pg17` works)
- A GitLab project, an API token with `api` scope, and a webhook secret
- An AI provider API key (OpenAI-compatible endpoint)

## Configuration

All secrets and endpoints come from environment variables; nothing private is
committed. `application-local.example.yml` is a copy-paste starting point.

| Variable | Required | Description |
|---|---|---|
| `AI_API_KEY` | Yes | AI provider API key |
| `AI_BASE_URL` | No | AI provider base URL override |
| `SPRING_DATASOURCE_URL` | No | JDBC URL (default `jdbc:postgresql://localhost:5432/ai_code_review`) |
| `DB_USERNAME` | Yes | PostgreSQL username |
| `DB_PASSWORD` | Yes | PostgreSQL password |
| `GITLAB_BASE_URL` | Yes | GitLab instance base URL |
| `GITLAB_TOKEN` | Yes | GitLab API token used for diffs, archives, and comments |
| `GITLAB_WEBHOOK_SECRET` | Yes | Shared token validated against `X-Gitlab-Token`; an empty secret rejects every webhook |

Resource limits are code defaults, overridable through `review.*` keys: context and
sandbox limits are in `bootstrap/config/ReviewProperties` (with fallbacks in
`tool/ToolLimits`), and `review.agent.max-static-findings` is in
`agent/StaticFindingSelector`. They are not duplicated in `application.yml`.

| Key | Default | Meaning |
|---|---|---|
| `review.max-archive-bytes` | 64 MiB | Repository archive download cap |
| `review.max-file-bytes` | 2 MiB | Per-file content cap |
| `review.claim.max-in-progress` | 30 min | An `IN_PROGRESS` claim older than this is treated as abandoned and may be retried |
| `review.max-concurrency` | 4 | Worker threads for review tasks |
| `review.agent.max-context-chars` | 20000 | Cap for the surrounding-code and related-file prompt sections |
| `review.agent.max-static-findings` | 50 | Static findings injected per agent prompt |
| `review.tool.maven-repository-url` | unset | Switches the sandbox from `--network none` to bridge networking (see below) |

### Sandbox network and `review.tool.maven-repository-url`

With the key unset (the default), every sandbox container runs with
`docker run --network none`: no inbound or outbound network at all. Only the
dependencies pre-warmed into `/opt/m2repo` inside the image resolve, so a build
that needs anything else fails the analysis rather than reaching the network.

Setting `review.tool.maven-repository-url` switches the container to the default
bridge network. That is **not** an allowlist for that URL: it grants full outbound
reachability to whatever the container resolves. It is an explicit, discouraged
opt-in for deployments that accept that risk; a filtering egress proxy is a
post-P0 blocker (`P0-ACCEPTANCE.md`).

The effective archive limit is the **smaller** of `review.max-archive-bytes` and
the client's built-in 64 MiB cap, because `GitLabScmClient` still enforces its own
byte budget while streaming.

The SCM client also hard-caps a raw file read at **2 MiB** (`getFileContent`), so
raising `review.max-file-bytes` above 2 MiB has no effect on files fetched that
way. A file that exceeds the hard cap is not read at all: the failure is logged as
a warning and that file's content is dropped, so findings that need it are
rejected rather than the whole review failing.

## Run

```bash
mvn clean package -DskipTests
java -jar target/ai-code-review-assistant-0.0.1-SNAPSHOT.jar
```

Register the webhook in GitLab (Settings → Webhooks) as:

- URL: `https://<your-host>/webhook/gitlab/mr`
- Secret token: the value of `GITLAB_WEBHOOK_SECRET`
- Trigger: Merge request events

## Tests

```bash
mvn -o test      # unit + Spring context tests (no database, no Docker, no network)
mvn -o verify    # also runs the *IT integration tests through Failsafe
```

What to expect:

- `mvn test` runs green with no PostgreSQL instance: the context tests exclude the
  datasource/JPA/Flyway auto-configurations and mock the JDBC-backed ports.
  `AiCodeReviewAssistantApplicationTests` is a real, non-disabled `@SpringBootTest`.
- `mvn verify` additionally runs `StaticAnalysisSandboxIT` (real SpotBugs/Checkstyle
  in Docker) and `GitLabLiveIT` (gated behind `GITLAB_LIVE_TEST=true`).
  **On a machine without Docker or without the sandbox image, `StaticAnalysisSandboxIT`
  skips** — that is a local-only gap. Acceptance requires the real run, so CI builds
  the image first and fails the job when `target/static-analysis-sandbox.ok` is
  missing (`P0-ACCEPTANCE.md`).

### Live GitLab acceptance run

`GitLabLiveIT` posts a real merge-request webhook to a running instance and waits for
the summary comment and a line comment. The target merge request **must contain at
least one real defect the agents report** — with no finding, no line comment is ever
published and the test legitimately times out. Required variables and the exact
command are in `P0-ACCEPTANCE.md`; on success the evidence goes to
`target/gitlab-live-evidence.txt`.

## CI

`.github/workflows/ci.yml`:

1. `docker info` — mandatory preflight; the sandbox must be usable.
2. `docker build -t ai-code-review/sandbox:maven-jdk21 sandbox/`.
3. `mvn -B clean verify` with the `ci` profile and a PostgreSQL service container.
4. Require `target/static-analysis-sandbox.ok` — a skipped sandbox IT is **not**
   F-07 acceptance, so the job fails without it.
5. Upload build artifacts and run the quality gate (`ci/quality-gate.sh`) when a
   review report is present.

## Project structure

```
├── .github/workflows/    # CI pipeline
├── ci/                   # quality-gate script
├── P0-ACCEPTANCE.md      # tracked P0 acceptance record
├── docs/                 # local plan and architecture spec (git-ignored)
├── sandbox/              # static-analysis sandbox image (JDK 21 + pinned tools)
├── src/main/java/com/ai/code/review/
│   ├── contract/         # provider-neutral ports and records (no project dependencies)
│   ├── application/      # ReviewApplicationService pipeline + event adapter
│   ├── trigger/          # GitLab merge-request webhook controller
│   ├── scm/gitlab/       # GitLab API client and JDBC adapters
│   ├── context/          # F-04 workspace, diff, AST, related files
│   ├── tool/             # F-07 Docker sandbox, Maven runner, XML parsers
│   ├── agent/            # Security, Logic, CodeStyle, Architecture agents
│   ├── orchestration/    # parallel agent dispatch
│   ├── aggregation/      # dedup + severity ordering
│   ├── report/           # Markdown report + MR comment publisher
│   ├── memory/           # feedback stats and false-positive filtering
│   └── bootstrap/        # composition root: configuration, Spring Boot entry point
└── pom.xml
```

Module dependencies are enforced by ArchUnit
(`src/test/java/com/ai/code/review/architecture/ArchitectureTest.java`): the
import graph is one-way, `contract` depends on nothing in the project, and
`tool`/`context`/`agent` never reach the composition root.

## License

MIT
