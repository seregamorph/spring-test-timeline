# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A test-scoped library (`com.github.seregamorph:spring-test-timeline`) that, once on a project's test classpath, records
the lifecycle of every Spring test `ApplicationContext` (creation, refresh, close, destroy) plus JVM metrics, and writes
a timeline report when the test JVM finishes. It needs no user configuration: everything is wired through
`ServiceLoader`/`spring.factories` registrations in `src/main/resources/META-INF`.

## Build

Maven, via the wrapper:

```
./mvnw clean install          # compile, javadoc, sources jar, install locally
./mvnw -q compile             # quick compile check
```

- The bytecode target is **Java 8** (`maven.compiler.source/target=1.8`), so don't use newer language features or APIs,
  even though the dependencies (Spring 6.1) are newer.
- Spring, JUnit Platform/Jupiter, the TestNG engine and Testcontainers are all `provided`: the code must still work when
  only some of them are on the user's classpath (see how `TestcontainersMetricsCollector.isAvailable()` and the
  reflective `ContextPausedEvent`/`ContextRestartedEvent` lookup in `SpringContextEventTrackerListener` handle this).
- There are no tests in this repo (no `src/test`). To check a change, install it locally and run the integration tests
  of a project that depends on it.
- Releases use `maven-release-plugin` plus the `performRelease` profile (GPG signing) and
  `central-publishing-maven-plugin`.

## Architecture

Three cooperating pieces, all static/thread-local state shared within one test JVM:

1. **Suite lifecycle → `EventTrackerSupport`** starts and stops the single `TimelineHelper`.
   - JUnit Platform: `junit.SuiteSessionListener` (`LauncherSessionListener`, once per JVM fork).
   - TestNG: `testng.SuiteExecutionListener` (`IExecutionListener`).
   - When TestNG runs through the JUnit Platform `testng-engine`, both fire. A depth counter in `EventTrackerSupport`
     makes only the outermost start/finish pair count. TestNG callbacks also skip `RuntimeBehavior.isDryRun()` (the
     discovery phase under testng-engine).
   - On finish it writes `spring-test-timeline.html` (with the report JSON inlined) to the directory given by the
     `-DspringTestTimelineReportDir` system property, or else to `target/` for Maven (`pom.xml` in the `basedir`
     property or the working directory) or `build/` for Gradle (`org.gradle.test.worker` property or
     `build.gradle[.kts]` in the working directory). If neither build is recognized, the report is skipped and an
     INFO message is logged. If HTML rendering fails, a warning is logged and the test run is not failed.

2. **Current test class → `CurrentTestContextSupport`** keeps a thread-local stack of the test class currently running,
   so each context event can be attributed to the test class that triggered it.
   - `junit.CurrentTestExecutionListener` and `testng.CurrentTestListener` push and pop on class-level callbacks, which
     fire before `@BeforeAll`/`@BeforeClass` so the class is known while the context bootstraps. Method-level callbacks
     are a fallback for parallel execution where the class callbacks ran on another thread.
   - It is a stack so that nested classes and nested engines work.
   - The same class-level callbacks (never the method-level fallback) also record the execution span of every test
     class, Spring or not (`testClassExecutionStarted`/`Finished` → `TimelineHelper.testClassStarted`/`Finished`).
     JUnit only counts `ClassSource` containers, so `@Nested` classes get their own spans. Spans are keyed by class
     name with an open counter, so the JUnit and TestNG listeners firing for the same class under `testng-engine`
     share one span. These spans show class-level setup outside Spring (e.g. Testcontainers `@Container` startup in
     `beforeAll`) that would otherwise look like empty space between contexts.
   - Failures (`testClassExecutionFailed` → `TimelineHelper.testClassFailed`) mark the latest span of the class, which
     may be already closed: TestNG reports `@AfterClass` failures after `onAfterClass`. For TestNG they include
     configuration methods (`IConfigurationListener`), which is how a Spring context startup failure is reported.

3. **Spring context hooks**: `SpringContextEventTrackerListenerCustomizerFactory` is registered in `spring.factories` as
   a `ContextCustomizerFactory`. For each new context it:
   - assigns a sequential context id;
   - adds a `SpringContextEventTrackerListener`, whose constructor emits "initializing" and which then maps
     `ApplicationContextEvent` subtypes to `ContextEventType`. The check order matters, because Paused extends Stopped
     and Restarted extends Started;
   - registers a `SpringLifecycleTrackingBean` infrastructure bean before the application beans. Its
     `afterPropertiesSet` and `destroy` mark CREATING and DESTROYING, and because it is destroyed last, DESTROYING marks
     the moment the context is fully torn down.
     Its definition has an instance supplier, which Spring's AOT code generation rejects, so
     `SpringLifecycleTrackingBeanExcludeFilter` (`META-INF/spring/aot.factories`, only read by Spring 6+) excludes it
     from AOT processing. Spring applies the context customizers at AOT runtime too, so the bean is registered there.
   - adds a `SpringContextUsageBeanPostProcessor` (via a `BeanFactoryPostProcessor`), which records every test class
     that uses the context, including those that reuse it from the cache. Spring's
     `DependencyInjectionTestExecutionListener` initializes each test instance as a bean named
     `<test class>.ORIGINAL`, and the post processor reacts to that name. It walks up the parent contexts for
     `@ContextHierarchy` and finds their ids through the tracking bean (`getContextId`). This is deliberately not a
     `TestExecutionListener` in `spring.factories`: Spring ignores those defaults when the root-most
     `@TestExecutionListeners` in the test class hierarchy doesn't use `MERGE_WITH_DEFAULTS`.
   - The `ContextCustomizerImpl.equals`/`hashCode` make every instance equal. **This is required**: otherwise each test
     class would get a distinct `MergedContextConfiguration` and Spring's context cache would break.

`TimelineHelper` collects per-context events (with a worker-thread index and test class) and turns them into
`TimelineReportData`. Each event's span runs from the previous event to this one, and a synthetic `keep_alive` segment
is appended for contexts that were refreshed but never destroyed. Test class spans go to `testClasses[]` (a span
still open when the report is written ends at the report time with `unfinished = true`). `MetricsCollector` samples
heap, CPU, threads, GC, active-context count and (optionally) the Testcontainers container count every 250 ms on a
background thread.
Metric sampling must never fail the test run: scrape failures are logged and skipped. Testcontainers counting must
never initialize Testcontainers itself (that connects to Docker and starts Ryuk in every test JVM with Testcontainers on
the classpath): it reads the package-private `DockerClientFactory.client` field reflectively and reports
`containersCount = null` until the tests have made Testcontainers connect. It turns itself off for the rest of the JVM
after the first Docker `RuntimeException` (INFO log, no further Testcontainers calls). Its samples then have
`containersCount = null`.

## HTML report

`TimelineHtmlReport` loads `src/main/resources/com/github/seregamorph/testtimeline/timeline-report.html` and replaces
the `__SPRING_TEST_TIMELINE_JSON__` placeholder inside `<script id="timelineData">` with the JSON, escaping `</`. The
template is a standalone D3 (loaded from a CDN) page that reads the JSON shape of `TimelineReportData` (`meta`,
`contexts[].events[]`, `testClasses[]`, `metrics[]`). The "Test classes" panel has one lane per worker thread, with
nested classes one row lower; it is hidden for reports without `testClasses`. Classes with
`failed = true` are red, and their tooltip lists `failedMethods`. The context lanes also show hatched "before"/"after"
zones (computed in the template, `engineGaps()`): the parts of the spans of the classes that used the context which fall
outside its lifetime, bounded by the neighbouring contexts of the same class. If you rename or add fields in
`TimelineReportData`, update the template's JS too.
Event `type` values are the lowercase `ContextEventType` names plus `keep_alive`.
