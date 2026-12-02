# ADR-0006: Palantir Java Format through Spotless, with Checkstyle for rules a formatter can't enforce

Status: Accepted · Date: 2026-12-02 · Plan: `docs/plans/code-style/plan.md`

## Context
Nothing checks how the Java code is laid out. The code is written by hand and by coding agents, so its style drifts, and reviews spend time on layout. The sources use tab indentation and lines up to about 130 columns, and their working copies have Windows (CRLF) line endings while the repository stores LF. The build already fails on compiler warnings (`-Xlint:all -Werror`, ADR-0001), and a style check should be just as strict. Requirements: one formatter for all Java sources (NFR-001), a build that fails on unformatted code (NFR-002) and on rule violations (NFR-003), the same result on Windows and Linux (NFR-004), and code written by Claude Code formatted as it's written (NFR-005).

## Decision
Chose Palantir Java Format, run by the Spotless Gradle plugin, over Spring Java Format (keeps tabs, used mainly by Spring's own projects), google-java-format (2-space indentation and 100 columns) and an Eclipse formatter profile (hundreds of settings to maintain). The engineer chose the more common industry default and accepted a one-time reformat from tabs to 4 spaces. Palantir allows 120 columns, which fits the current line lengths, and lays out lambdas and builder chains better than google-java-format.

- Spotless formats every `*.java` file under `src/*/java`. `./gradlew spotlessApply` rewrites the files and `./gradlew spotlessCheck` fails on any unformatted file. Spotless hooks `spotlessCheck` into `check`, so `./gradlew build` fails too.
- Checkstyle (Gradle's built-in `checkstyle` plugin) checks what a formatter can't: star and unused imports, naming, `equals` without `hashCode`, missing braces, fall-through, empty blocks, modifier order and similar rules. The rules are in `config/checkstyle/checkstyle.xml`. Layout checks (indentation, whitespace, line length, wrapping) are left out because the formatter owns layout, and two tools ruling on layout would contradict each other. Any violation fails the build (`maxWarnings = 0`).
- A one-off `@SuppressWarnings("checkstyle:<check>")` on the offending element silences a check there.
- Working copies use LF line endings on every platform (NFR-004), so Spotless gives the same answer on Windows and Linux.

## Consequences
Every Java file changes once, from tabs to spaces. The payment-authorization tasks S05 to S08 haven't started, so no open branch has to be rebased across the reformat. A failed build can now mean "run `spotlessApply`" or "fix a Checkstyle finding", not only a failing test. Both tools parse Java themselves, so a release that can't parse new Java 25 syntax would block the build until it's upgraded. The tool versions are pinned and upgraded deliberately. Kotlin build scripts, Markdown and the Postman JSON files aren't formatted. Revisit if the team moves to an IDE-driven style or needs layout rules that Palantir doesn't support.
