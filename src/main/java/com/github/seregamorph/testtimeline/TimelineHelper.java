package com.github.seregamorph.testtimeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author Sergey Chernov
 */
class TimelineHelper {

    private static final Logger log = LoggerFactory.getLogger(TimelineHelper.class);

    private static class UndefinedTestClass {
    }

    private final AtomicInteger workerThreadCounter = new AtomicInteger();

    private final ThreadLocal<Integer> currentWorkerThreadId =
        ThreadLocal.withInitial(workerThreadCounter::getAndIncrement);

    private final long startNanos;
    private final MetricsCollector metricsCollector;

    /**
     * contextId -> ContextData
     */
    private final Map<String, ContextState> contextStates = new LinkedHashMap<>();

    /**
     * All test class spans in the order of start, guarded by itself
     */
    private final List<TestClassSpan> testClassSpans = new ArrayList<>();
    /**
     * test class name -> currently open span, guarded by {@link #testClassSpans}
     */
    private final Map<String, TestClassSpan> openTestClassSpans = new HashMap<>();

    static class TestClassSpan {

        private final String testClassName;
        private final int threadId;
        private final long startNanos;
        private long endNanos;
        /**
         * Number of not yet finished start callbacks. When TestNG runs via the JUnit Platform {@code testng-engine},
         * both the JUnit Platform and the TestNG listeners report the same class, so they share one span.
         */
        private int openCount = 1;
        private boolean failed;
        /**
         * Distinct names of the failed methods, a doubly reported failure (see {@link #openCount}) is stored once
         */
        private final Set<String> failedMethods = new LinkedHashSet<>();

        TestClassSpan(String testClassName, int threadId, long startNanos) {
            this.testClassName = testClassName;
            this.threadId = threadId;
            this.startNanos = startNanos;
        }
    }

    static class ContextState {

        private final long createdNanos;
        private final int createdThreadId;
        private final String createdTestClassName;

        private final List<Event> events = new ArrayList<>();
        /**
         * All test classes that used this context (in the order of the first usage), the creator goes first
         */
        private final Set<String> testClassNames = new LinkedHashSet<>();

        ContextState(long createdNanos, int createdThreadId, Class<?> createdTestClass) {
            this.createdNanos = createdNanos;
            this.createdThreadId = createdThreadId;
            this.createdTestClassName = createdTestClass.getName();
            if (createdTestClass != UndefinedTestClass.class) {
                testClassNames.add(createdTestClassName);
            }
        }
    }

    static class Event {

        private final long timestampNanos;
        private final int threadId;
        private final Class<?> testClass;
        private final ContextEventType eventType;

        Event(long timestampNanos, int threadId, Class<?> testClass, ContextEventType eventType) {
            this.timestampNanos = timestampNanos;
            this.threadId = threadId;
            this.testClass = testClass;
            this.eventType = eventType;
        }
    }

    TimelineHelper() {
        startNanos = System.nanoTime();
        metricsCollector = new MetricsCollector(startNanos);
    }

    void start() {
        metricsCollector.start();
    }

    /**
     * Called early when {@link org.springframework.test.context.ContextCustomizer}s are executed
     */
    /**
     * Called by the class-level start callback of the test framework, before the class-level setup
     */
    void testClassStarted(Class<?> testClass) {
        long nowNanos = System.nanoTime();
        String testClassName = testClass.getName();
        synchronized (testClassSpans) {
            TestClassSpan span = openTestClassSpans.get(testClassName);
            if (span != null) {
                span.openCount++;
                return;
            }
            span = new TestClassSpan(testClassName, currentWorkerThreadId.get(), nowNanos);
            openTestClassSpans.put(testClassName, span);
            testClassSpans.add(span);
        }
    }

    /**
     * Called when a test method or the class-level setup/teardown has failed. The span may be already closed:
     * TestNG reports {@code @AfterClass} failures after the class-level finish callback.
     */
    void testClassFailed(Class<?> testClass, @Nullable String methodName) {
        synchronized (testClassSpans) {
            TestClassSpan span = findLatestTestClassSpan(testClass.getName());
            if (span == null) {
                return;
            }
            span.failed = true;
            if (methodName != null) {
                span.failedMethods.add(methodName);
            }
        }
    }

    @Nullable
    private TestClassSpan findLatestTestClassSpan(String testClassName) {
        TestClassSpan openSpan = openTestClassSpans.get(testClassName);
        if (openSpan != null) {
            return openSpan;
        }
        for (int i = testClassSpans.size() - 1; i >= 0; i--) {
            TestClassSpan span = testClassSpans.get(i);
            if (span.testClassName.equals(testClassName)) {
                return span;
            }
        }
        return null;
    }

    /**
     * Called by the class-level finish callback of the test framework, after the class-level teardown
     */
    void testClassFinished(Class<?> testClass) {
        long nowNanos = System.nanoTime();
        String testClassName = testClass.getName();
        synchronized (testClassSpans) {
            TestClassSpan span = openTestClassSpans.get(testClassName);
            if (span == null) {
                return;
            }
            // the last finish callback wins, so the span covers both listeners of a doubly reported class
            span.endNanos = nowNanos;
            if (--span.openCount == 0) {
                openTestClassSpans.remove(testClassName);
            }
        }
    }

    void contextInitializing(String contextId) {
        metricsCollector.incActiveContexts();
        Class<?> currentTestClass = getCurrentTestClass();
        synchronized (contextStates) {
            contextStates.computeIfAbsent(contextId,
                $ -> new ContextState(System.nanoTime(), currentWorkerThreadId.get(), currentTestClass));
        }
        log.info("Initializing context for test class {}", currentTestClass.getName());
    }

    /**
     * Called for each test class (possibly several times) that uses the context, either created or reused from the
     * Spring context cache
     */
    void contextUsed(String contextId, String testClassName) {
        synchronized (contextStates) {
            ContextState contextState = contextStates.get(contextId);
            if (contextState == null) {
                log.warn("Missing ContextState for context {}", contextId);
            } else {
                contextState.testClassNames.add(testClassName);
            }
        }
    }

    void addEvent(String contextId, ContextEventType eventType) {
        long nowNanos = System.nanoTime();
        Class<?> currentTestClass = getCurrentTestClass();
        Event event = new Event(nowNanos,
            currentWorkerThreadId.get(),
            currentTestClass,
            eventType);
        synchronized (contextStates) {
            ContextState contextState = contextStates.get(contextId);
            if (contextState == null) {
                log.warn("Missing ContextState for context {}", contextId);
            } else {
                contextState.events.add(event);
            }
        }
        if (eventType == ContextEventType.DESTROYING) {
            metricsCollector.decActiveContexts();
        }
        log.info("{} context for test class {}", eventType.printableName(), currentTestClass.getName());
    }

    @NonNull
    private static Class<?> getCurrentTestClass() {
        Class<?> currentTestClass = CurrentTestContextSupport.getCurrentTestClass();
        if (currentTestClass == null) {
            currentTestClass = UndefinedTestClass.class;
        }
        return currentTestClass;
    }

    private BigDecimal fromStartSec(long timeNanos) {
        long durationNanos = timeNanos - startNanos;
        return TimeFormatUtils.nanosToSeconds(durationNanos);
    }

    TimelineReportData generateReport() {
        long now = System.nanoTime();
        BigDecimal duration = fromStartSec(now);
        List<TimelineReportData.Metric> metrics = metricsCollector.getMetrics();
        synchronized (contextStates) {
            TimelineReportData.Meta meta = new TimelineReportData.Meta(workerThreadCounter.get(),
                duration, contextStates.size());
            List<TimelineReportData.ContextData> contexts = new ArrayList<>();
            contextStates.forEach((contextId, contextState) -> {
                List<TimelineReportData.ContextEvent> contextEvents = new ArrayList<>();
                long prevEventTimestampNanos = contextState.createdNanos;
                boolean keepAlive = false;
                for (Event event : contextState.events) {
                    if (event.eventType == ContextEventType.REFRESHED) {
                        keepAlive = true;
                    } else if (event.eventType == ContextEventType.DESTROYING) {
                        keepAlive = false;
                    }
                    TimelineReportData.ContextEvent contextEvent = new TimelineReportData.ContextEvent(
                            event.eventType.name().toLowerCase(Locale.ROOT), event.threadId,
                            event.testClass.getName(),
                            fromStartSec(prevEventTimestampNanos), fromStartSec(event.timestampNanos));
                    contextEvents.add(contextEvent);
                    prevEventTimestampNanos = event.timestampNanos;
                }
                if (keepAlive) {
                    contextEvents.add(new TimelineReportData.ContextEvent(
                        "keep_alive", contextState.createdThreadId,
                        contextState.createdTestClassName,
                        fromStartSec(prevEventTimestampNanos), fromStartSec(now)));
                }
                TimelineReportData.ContextData contextData = new TimelineReportData.ContextData(contextId,
                    new ArrayList<>(contextState.testClassNames), contextEvents);
                contexts.add(contextData);
            });
            return new TimelineReportData(meta, contexts, generateTestClasses(now), metrics);
        }
    }

    private List<TimelineReportData.TestClassData> generateTestClasses(long now) {
        synchronized (testClassSpans) {
            List<TimelineReportData.TestClassData> testClasses = new ArrayList<>(testClassSpans.size());
            for (TestClassSpan span : testClassSpans) {
                boolean unfinished = span.openCount > 0;
                testClasses.add(new TimelineReportData.TestClassData(span.testClassName, span.threadId,
                    fromStartSec(span.startNanos), fromStartSec(unfinished ? now : span.endNanos), unfinished,
                    span.failed, new ArrayList<>(span.failedMethods)));
            }
            return testClasses;
        }
    }
}
