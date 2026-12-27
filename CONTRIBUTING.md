# Contributing to Agenor

> **Multi-agent coordination for the JVM.** Autonomous agents that negotiate, delegate, and execute — with pluggable LLM reasoning when you need it.

Thank you for your interest in contributing to Agenor. This document provides guidelines for contributors and explains how to propose changes, report issues, and get your work merged.

**Agenor is a learning lab**, not a library looking for production users: a public place to work
out how agent systems, classic and LLM-based, are built and how they behave (see the
[README](README.md)). That shapes what fits. A fix, an example that teaches one concept, a page
that explains what an example does not, or the code an experiment needs are all welcome. A feature
that nothing being built needs yet is not, however useful it may become; open an issue saying
what you are building instead. The version stays `0.x` (ADR-025 §D3), so a change may break a
public type, provided the CHANGELOG marks it. [When new surface opens](#when-new-surface-opens)
says where that rule stops.

## 🌟 Getting Started

### Prerequisites

- A **JDK** 21+ (LTS recommended) — a JRE is not enough, the build runs `javac`.
  Several distributions ship a headless JRE as the default `java`; the build fails
  with `release version 21 not supported` if `JAVA_HOME` points at one.
- Maven 3.9+
- Git
- Your favorite Java IDE (IntelliJ IDEA, Eclipse, VS Code)

### Development Setup

1. **Fork and Clone**
```bash
# Fork the repo on GitHub first (via UI), then:
git clone https://github.com/yourusername/agenor.git
cd agenor
# Add upstream to keep your fork in sync
git remote add upstream https://github.com/mauro-mura/agenor.git
```

2. **Build and Verify**
```bash
mvn clean test
mvn clean install
```

3. **IDE Setup**
- Import as Maven project
- Configure code style (see `.editorconfig`)

## 🎯 How to Contribute

### When new surface opens

A feature waits until something being built needs it: an experiment, an example, an article. The
rule has two edges that are easy to misread, one on each side.

**A workaround is a need.** An experiment or an example that writes, in its own code, something
the framework is about (a loop that executes tool calls, a cache that drops redelivered dialogue
messages, a store shared across processes) has met a need, even though it got by without the
framework. Getting by is how a need stays invisible: the one example that used embeddings once
reimplemented them outside the framework, and the type built for it looked unused. So record the
workaround as an issue that names what was being built and the code written outside the
framework. The second such issue for the same concept opens the surface. The first already does
when that code is what the article's reader would study, so that the article would teach the
workaround instead of the concept.

An example written to justify a feature is not a trigger. It counts only if it teaches a concept
that the learning path in [`agenor-examples/README.md`](agenor-examples/README.md) would carry
anyway.

**The rule bounds public surface, nothing else.** It does not gate:

- a defect fix, including one for a behaviour the documentation currently warns about: the
  warning records the defect, and does not turn its fix into a feature request;
- an internal change that adds no public type or member, such as making time controllable inside
  a class so that a test can drive it;
- tests, and the checks in `tools/`.

### Types of Contributions

1. **Bug Reports** - Help us identify and fix issues
2. **Feature Requests** - Suggest new capabilities
3. **Code Contributions** - Implement features or fix bugs
4. **Documentation** - Improve docs, examples, guides
5. **Testing** - Add tests, improve coverage
6. **Performance** - Optimize existing code

### Before You Start

1. **Check existing issues** - Avoid duplicate work
2. **Create an issue** - Discuss major changes first
3. **Read ADRs** - Understand architectural decisions
4. **Follow patterns** - Study existing code style

## 🔄 Development Workflow

### 1. Create a Branch

```bash
git checkout -b feature/your-feature-name
# or
git checkout -b bugfix/issue-number
# or
git checkout -b docs/improvement-topic
```

### Branch Naming Convention

- `feature/` - New features
- `bugfix/` - Bug fixes
- `docs/` - Documentation changes
- `refactor/` - Code refactoring
- `test/` - Test improvements
- `chore/` - Maintenance tasks

### 2. Make Changes

Follow our coding standards:

```java
// Good: Clear, concise, with proper documentation
@Agent("weather-collector")
public class WeatherCollectorAgent extends BaseAgent {

    private final WeatherService weatherService;

    public WeatherCollectorAgent(WeatherService weatherService) {
        super("weather-collector", "Weather Collector");
        this.weatherService = requireNonNull(weatherService);
    }

    /**
     * Collects weather data every 30 seconds
     */
    @Behavior(type = CYCLIC, interval = "30s")
    public void collectWeatherData() {
        var data = weatherService.getCurrentWeather();

        getMessageDispatcher().publish(Message.builder()
            .topic("weather.data")
            .content(data)
            .build());
    }
}
```

### 3. Write Tests

All new code should include tests:

```java
@Test
void shouldSendWeatherDataPeriodically() {
    // Given
    var mockWeatherService = mock(WeatherService.class);
    var weatherData = new WeatherData("sunny", 25.0);
    when(mockWeatherService.getCurrentWeather()).thenReturn(weatherData);
    
    var dispatcher = mock(MessageDispatcher.class);
    var agent = new WeatherCollectorAgent(mockWeatherService);
    agent.setMessageDispatcher(dispatcher);

    // When
    agent.collectWeatherData();

    // Then
    verify(dispatcher).publish(argThat(message ->
        "weather.data".equals(message.topic()) &&
        weatherData.equals(message.content())
    ));
}
```

### 4. Update Documentation

- Update README if needed
- Add/update JavaDoc for public APIs
- Create/update examples
- Update architectural docs if applicable

### 5. Commit Changes

Follow conventional commit format:

```bash
git commit -m "feat(core): add weather collector agent

- Implements periodic weather data collection
- Adds configurable collection interval
- Includes comprehensive tests

Resolves #123"
```

**Commit Types:**
- `feat`: New feature
- `fix`: Bug fix
- `docs`: Documentation changes
- `style`: Code style changes (formatting, etc.)
- `refactor`: Code refactoring
- `test`: Adding or updating tests
- `build`: The build, CI workflows and the release pipeline — anything under
  `.github/workflows/`, the POMs' plugin configuration, or `tools/`. Listed because three
  commits had already used it before it was written down here
- `chore`: Maintenance tasks — version bumps, ignores, housekeeping

### 6. Submit Pull Request

1. **Push your branch**
```bash
git push origin feature/your-feature-name
```

2. **Create Pull Request**
- Use clear, descriptive title
- Reference related issues
- Describe what changed and why
- Add screenshots if UI-related

3. **PR Template**
```markdown
## Description
Brief description of changes

## Type of Change
- [ ] Bug fix
- [ ] New feature
- [ ] Breaking change
- [ ] Documentation update

## Testing
- [ ] Tests pass locally
- [ ] New tests added
- [ ] Manual testing completed

## Checklist
- [ ] Code follows style guidelines
- [ ] Self-review completed
- [ ] Documentation updated
- [ ] No breaking changes (or marked as such)

Resolves #issue-number
```

## 📋 Code Standards

### Java Style Guide

1. **Formatting**
   - Use 4 spaces for indentation
   - Max line length: 100 characters
   - Follow Google Java Style Guide

2. **Naming Conventions**
   - Classes: `PascalCase`
   - Methods/Variables: `camelCase`
   - Constants: `UPPER_SNAKE_CASE`
   - Packages: `lowercase.separated.by.dots`

3. **Best Practices**
   - Use `var` for local variables when type is obvious
   - Prefer composition over inheritance
   - Use Java 21 features (records, pattern matching, virtual threads)
   - Write defensive code with null checks
   - Use `CompletableFuture` for async operations

### Architecture Principles

1. **Interface-First Design**
   - Define contracts before implementations
   - Keep interfaces stable
   - Use adapter pattern for extensibility

2. **Dependency Injection**
   - Constructor injection preferred
   - Use `@Nullable` annotations when appropriate
   - Avoid static dependencies

3. **Error Handling**
   - Use specific exception types
   - Provide meaningful error messages
   - Log at appropriate levels

4. **Testing**
   - Unit tests for business logic
   - Integration tests for component interaction
   - Mock external dependencies

5. **Optional runtime modules**
   - Before adding an accessor to `AgenorRuntime` for an optional feature, or a sixth core SPI,
     read ADR-027 § Amendment 2026-08-15
   - When adding an annotation whose processor lives in an optional module, add it to
     `AgentRegistrationExtension.OPTIONAL_FEATURE_ANNOTATIONS` and claim it from that module's
     `handledAnnotations()` — otherwise it silently does nothing when the module is absent

## 🧪 Testing Guidelines

### Test Structure

```java
class WeatherCollectorAgentTest {
    
    @Test
    void shouldCollectWeatherData() {
        // Given - setup test data and mocks
        
        // When - execute the code under test
        
        // Then - verify the results
    }
}
```

### Test Categories

1. **Unit Tests** (`*Test.java`)
   - Test individual methods/classes
   - Fast execution (< 1s)
   - No external dependencies

2. **Integration Tests** (`*IT.java`)
   - Test component interactions
   - Can use embedded databases/brokers
   - Slower execution acceptable

3. **Example Tests**
   - Verify examples compile and run
   - Serve as documentation
   - Test end-to-end scenarios

### Verify Against the Other Transport

A behavior verified only against `InMemoryMessageDispatcher` is not verified. Agenor ships more
than one `MessageDispatcher` implementation, and code that only ever ran against the in-memory
one has shipped broken against the others — this defect class has recurred four times. If your
change touches the message path, exercise it against a second transport (e.g. an `*IT.java` test
against the Redis adapter) before calling it verified.

### Test Coverage

- Maintain > 80% line coverage. No build step checks this, so it is on you and on review:
  `mvn verify` writes a JaCoCo report to `target/site/jacoco/index.html` in each module
- Focus on business logic
- Don't test trivial getters/setters
- Test edge cases and error conditions

## 📚 Documentation Standards

### JavaDoc

```java
/**
 * Service for collecting weather data from external APIs.
 * 
 * <p>This service handles rate limiting and error recovery
 * automatically. All methods are thread-safe.
 * 
 * @since 1.0.0
 */
public class WeatherService {
    
    /**
     * Gets current weather for the specified location.
     * 
     * @param location the location to get weather for, not null
     * @return the current weather data
     * @throws WeatherServiceException if weather data cannot be retrieved
     * @throws IllegalArgumentException if location is null or empty
     */
    public WeatherData getCurrentWeather(String location) {
        // implementation
    }
}
```

### README Updates

- Keep examples up-to-date
- Update feature lists
- Maintain accurate installation instructions
- Include migration notes for breaking changes

### CHANGELOG Entries

An entry is a **bold lead sentence and at most one paragraph after it**.
`bash tools/changelog-budget.sh --check` holds that from 0.35.0 on: 120 prose words, two
paragraphs, and every entry whose lead opens with `**BREAKING` carrying a line that starts
`Migration:`. Nested lists and fenced code are exempt — enumerating what was removed and what
replaces each one is the job, and a before/after snippet is the shortest form a migration takes.

The budget exists because the file stopped matching the format it declares. Prose per entry went
from 7-8 words through 0.9.0 to 87-203 from 0.25.0 on, and the last ten of thirty-nine releases
hold 72% of it. What grew is not the number of changes but the *reasoning per change*, and that
has a home: the 0.34.0 entry on the Enterprise tier and the ADR-018 amendment recording the same
decision differ in one preposition. When an entry needs the argument, link the ADR and let the
entry say what changed.

Releases below 0.35.0 are history. `--check` skips them, `--check --all` measures them, and
nothing rewrites them — the same reason `tools/doc-versions.sh` leaves this file alone.

## 🚀 Release Process

### Version Numbering

We follow [Semantic Versioning](https://semver.org/):
- **MAJOR**: Breaking changes
- **MINOR**: New features, backwards compatible
- **PATCH**: Bug fixes, backwards compatible

### The version bump is asymmetric

Cutting a release and reopening `main` afterwards do **not** touch the same files.

- **Release.** The 12 POMs, `CHANGELOG.md`, and every documented coordinate, which one command
  moves: `bash tools/doc-versions.sh --set x.y.z`. Everything names the version being released.
- **Reopen — 12 files.** The POMs only. **Documentation keeps the released version.**

The documented coordinates used to be a hand-kept list of "the five documents", and it went
stale the first time a page gained a coordinate. `tools/doc-versions.sh` finds them by pattern
instead — a `<version>` after `<groupId>dev.agenor</groupId><artifactId>agenor-…`, a Gradle
`dev.agenor:agenor-…:x.y.z`, and `agenor.version` in `tools/central-smoke/pom.xml` — across every
tracked Markdown file except `CHANGELOG.md` and the ADRs, and never touches prose that merely
mentions a version. `--list` shows what it found. `release.yml` runs `--check` before deploying,
so a release whose documentation names another version does not publish.

**Write coordinates as literal versions, never `${agenor.version}`.** That property exists in
Agenor's own build, not in a reader's, so a snippet using it fails for the person who copies it.
Nine did until 0.34.0.

Every Maven coordinate in the documentation is an installation snippet a reader copies into
their own `pom.xml`; none is an internal reference. Sending them to `-SNAPSHOT` means that for
the whole period between two releases, the README rendered on GitHub tells a newcomer to depend
on a version that names nothing — the documentation site is unaffected, because it is built on
`release: published`, when the coordinate is correct. **A reopen that touches 17 files is the
bug, not the fix.**

Two ways the bump goes wrong, both worth verifying rather than trusting:

- `mvn versions:set` silently skips `agenor-bom/pom.xml`, which declares its own `<version>`
  with no parent. Enumerate the POMs directly — `pom.xml */pom.xml` — instead of using the
  plugin.
- **`tools/central-smoke/pom.xml` is a thirteenth POM and is not one of the twelve.** Its own
  `<version>` is never published and never moves; its `agenor.version` property names the
  *released* version under test, so it moves with the documentation — `doc-versions.sh --set`
  handles it — and **stays there** on the way back to `-SNAPSHOT`, because a smoke test pointed
  at a snapshot resolves nothing from Central. The `pom.xml */pom.xml` glob excludes it by
  construction; a recursive `find` would not.
- Never `sed` the bare version across the tree on the way back to `-SNAPSHOT`. The
  just-released number legitimately survives in `@since` and `@deprecated(since = …)` tags and
  in documentation prose. Count before and after: at 0.30.0 that was 33 occurrences in
  `*/src/main/*.java` and 22 in Markdown, and both were unchanged by the reopen.

### Pre-release Checklist

Each item names a command and what it has to say. 0.28.0 shipped with broken Javadoc and no
integration test having run, while a shorter version of this list was satisfied — an item you
cannot check against something is a formality.

- [ ] **Unit tests** — `mvn clean install` reports `BUILD SUCCESS`. Keep the `clean`: an
      incremental build compiles against stale classes and will pass straight over a type you
      deleted.
- [ ] **Integration tests** — `mvn verify -Dintegration.tests.enabled=true` (needs Docker; the
      MCP one runs Node in a container, not on the host), and every `*IT` class reports `Skipped: 0`. They are opt-in, so
      `mvn clean install` alone runs none of them and still says `BUILD SUCCESS`.
- [ ] **CI on the release commit** — both jobs of the `Integration Tests` workflow are green on
      the commit the tag names, **before** the GitHub release is published. The push to `main`
      starts them; if that run is missing, start the workflow by hand (`workflow_dispatch`).
      Read a red job before running it again: an intermittent failure is still a failure to explain.
- [ ] **Javadoc** — `mvn javadoc:javadoc` is clean, run **before** the tag rather than after it.
- [ ] **Removal schedule** — `bash tools/api-census.sh --check` exits 0: no deprecation is past
      its declared release, and none lacks one.
- [ ] **Examples run, not just compile** — start the ones the release touched and read their
      output against what their own Javadoc claims. Both examples changed in 0.30.0 compiled,
      ran, and did something other than what they documented.
- [ ] **Migration notes reach the CHANGELOG before the code goes** — a deprecation names its
      replacement in Javadoc that the removal deletes. Copy it out first, or the guidance leaves
      with the code it explains.
- [ ] **Documentation matches the tree** — every page naming a changed or removed API is
      updated. After a documentation change, re-run `bash tools/api-census.sh` and read which
      verdicts moved: one that improved because a page was deleted has not improved.
      `tools/api-census-diff.sh <before.md> <after.md>` does the comparison per type instead of
      by eye — save the report before the change, rerun, then diff the two.
- [ ] **The site builds** — `bash tools/docs-check.sh` exits 0: `mkdocs build --strict`, which
      `deploy-docs.yml` otherwise runs for the first time after the tag is pushed. It installs
      mkdocs into a cached virtualenv when it is absent, so there is nothing to set up first.
- [ ] **Documented versions** — `bash tools/docs-versions-check.sh` exits 0: every snippet that
      declares Lettuce, OpenTelemetry or a Flyway module names the version the POMs build against.
- [ ] **CHANGELOG** — `## [x.y.z] - <date>` opened under an empty `## [Unreleased]`, breaking
      changes marked, and the two new link rows pointing at `mauro-mura/agenor`.
- [ ] **CHANGELOG budget** — `bash tools/changelog-budget.sh --check` exits 0: no entry over its
      prose budget, and every `BREAKING` entry names its migration on a line a reader can grep.

### Publishing to Maven Central

The release is published by **publishing the GitHub release** — that one event triggers both
`release.yml` (Central) and `deploy-docs.yml` (the site), so the tag, the artifacts and the
documentation cannot drift apart. Nothing is deployed by a local `mvn deploy`, and nothing is
deployed from a branch: `release.yml` refuses a `-SNAPSHOT` version and refuses a tag that does
not name the version it checked out.

What is published: the nine modules the BOM manages, plus the BOM itself. `agenor-examples` is
excluded by the `release` profile's `excludeArtifacts`.

1. **Publish the GitHub release** on the tag. `release.yml` runs `mvn -P release clean deploy`
   with tests, sources, javadoc and GPG signatures.
2. **Press Publish in the portal.** `autoPublish` is `false`, so the deployment stops in the
   Central Portal *validated but unpublished*, at
   <https://central.sonatype.com/publishing/deployments>. **This is the only place the bundle
   contents can be inspected** — `skipPublishing` skips bundling too, so there is no local
   equivalent. Confirm no `agenor-examples` artifact is in it, and that every jar module has
   `.pom`, `.jar`, `-sources.jar`, `-javadoc.jar`, an `.asc` for each, and checksums.
3. **Wait for the sync.** Publishing is not instant: the artifacts appear on
   `central.sonatype.com` first and on `repo.maven.apache.org` (which is what a user's Maven
   resolves) after a delay that is minutes at best and has no SLA. A failing smoke test in the
   first half hour is more likely to be the sync than the release.
4. **Run the smoke test.** The `Central smoke test` workflow, with the published version as its
   `version` input. It resolves the BOM from Central with an empty local repository, compiles
   the README's first agent and runs it, and fails if a logging backend reached the classpath.
   Locally: `mvn -f tools/central-smoke/pom.xml -Dagenor.version=<version>
   -Dmaven.repo.local=/tmp/agenor-smoke-repo test` — the empty local repository is the point,
   since `~/.m2` would otherwise answer every resolution.
5. **Only then update the install instructions**, if this was the first release to Central.

Two rules that exist because the mistake is silent:

- **Root POM metadata must be mirrored in `agenor-bom/pom.xml`.** The BOM has no parent
  (it *is* one), so it inherits nothing: `licenses`, `developers`, `scm`, `issueManagement`,
  `url`, the GPG plugin and the Central plugin are all duplicated there on purpose. A change to
  one that is not made to the other is not caught by any build — Central validates each
  artifact's POM on its own and both still pass.
- **A release is immutable.** Central does not allow overwriting a published version, so
  anything wrong ships as-is and is fixed by a new version. This is why a wire-format or
  identity change belongs *before* a release rather than after it.

## 🤝 Community Guidelines

### Code of Conduct

- Be respectful and inclusive
- Focus on constructive feedback
- Help newcomers learn
- Celebrate contributions of all sizes

### Communication

- **Issues**: Bug reports, feature requests
- **Discussions**: General questions, ideas
- **Email**: Private or sensitive matters, at info@agenor.dev. Security vulnerabilities follow
  [SECURITY.md](SECURITY.md) instead.

### Getting Help

1. **Check Documentation** - README, examples
2. **Search Issues** - Someone might have had the same problem
3. **Ask in Discussions** - Community can help
4. **Create an Issue** - If you found a bug or have a specific request

## 🤖 Development with AI Assistance

This project has been developed in collaboration with Claude AI.
Many features, implementations, and architectural decisions have been
shaped through AI-assisted development, code generation, and design
discussions.

That work leaves two things in the repository, and **neither is required to contribute**:
`CLAUDE.md`, the operating notes an assistant reads, and `.claude/`, which holds hooks and a
release skill. They run only inside an assistant session. Clone the repository, run
`mvn clean install`, open a branch: the build, the tests and CI are identical whether or not you
use one. `.claude/README.md` says what each file does.

One rule governs what may go in there: **no project rule lives only in `.claude/`.** Every check
that matters is a script in `tools/`, run by CI and by `bash tools/preflight.sh`; a hook only
triggers one earlier. A rule enforced in an assistant's configuration and nowhere else would bind
one contributor and silently exempt everyone else.

### Precedence

Where these disagree, the leftmost wins:

**`docs/adr/` > `CONTRIBUTING.md` > `CLAUDE.md`**

An ADR records a decision with its context and consequences, and outranks any summary of it. This
file is binding on contributors. `CLAUDE.md` is operating notes, and where it restates something
from here it is a convenience, not a second source of truth.

## 📧 Contact

- **Project Lead**: Mauro Mura
- **Issues**: [GitHub Issues](https://github.com/mauro-mura/agenor/issues)
- **Discussions**: [GitHub Discussions](https://github.com/mauro-mura/agenor/discussions)
- **Email**: info@agenor.dev

Thank you for helping make Agenor better! 🚀
