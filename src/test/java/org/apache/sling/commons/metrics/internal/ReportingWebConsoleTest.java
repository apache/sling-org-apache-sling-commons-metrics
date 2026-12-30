/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.sling.commons.metrics.internal;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.Snapshot;
import com.codahale.metrics.Timer;
import com.codahale.metrics.UniformReservoir;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.felix.inventory.Format;
import org.apache.felix.utils.json.JSONParser;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricsView;
import org.apache.sling.testing.mock.osgi.junit5.OsgiContext;
import org.apache.sling.testing.mock.osgi.junit5.OsgiContextExtension;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceListener;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;

/** Tests reporting services in {@link MetricWebConsolePlugin}. */
@ExtendWith(OsgiContextExtension.class)
class ReportingWebConsoleTest {
    private final OsgiContext osgi = new OsgiContext();
    private BundleContext context;
    private AggregatedMetricsView view;
    private MetricWebConsolePlugin plugin;

    @BeforeEach
    void setUp() {
        context = osgi.bundleContext();
        view = new AggregatedMetricsView(context);
        plugin = new MetricWebConsolePlugin(view, new GaugeReads(5000));
    }

    @AfterEach
    void tearDown() {
        plugin.deactivate();
        view.deactivate();
    }

    @Test
    void closesNativeTrackerIfOpeningSourceTrackerFails() throws Exception {
        BundleContext failingContext = Mockito.mock(BundleContext.class, AdditionalAnswers.delegatesTo(context));
        IllegalStateException failure = new IllegalStateException("test tracker setup failure");
        Mockito.doThrow(failure)
                .when(failingContext)
                .addServiceListener(Mockito.any(ServiceListener.class), Mockito.contains(MetricSource.class.getName()));

        Assertions.assertSame(
                failure,
                Assertions.assertThrows(IllegalStateException.class, () -> new AggregatedMetricsView(failingContext)));
        Mockito.verify(failingContext).removeServiceListener(Mockito.any(ServiceListener.class));
    }

    @Test
    void reportsMixedSourcesAndRemovesOnlyTheUnregisteredSource() {
        register("sling", 3, 10);
        MetricRegistry nativeSling = new MetricRegistry();
        nativeSling.counter("nativeOnly").inc();
        context.registerService(MetricRegistry.class, nativeSling, new Hashtable<>(Map.of("name", "sling")));
        register("oak", 3, 20);
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("onlyLegacy", "Counter", 9),
                new Hashtable<>(Map.of("name", "oak", MetricSource.PRIORITY, 3)));
        ServiceRegistration<MetricSource> oak = register("oak", 4, 30);
        ServiceRegistration<MetricSource> other = register("other", 4, 40);

        Assertions.assertEquals(
                30,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
        Assertions.assertTrue(print(Format.TEXT).contains("other:count"));
        Assertions.assertEquals(
                5, ((Map<?, ?>) new JSONParser(print(Format.JSON)).getParsed().get("counters")).size());
        Assertions.assertEquals(9, count("oak:onlyLegacy"));
        Assertions.assertTrue(print(Format.TEXT).contains("sling:nativeOnly"));

        other.unregister();
        Assertions.assertFalse(print(Format.JSON).contains("other:count"));
        Assertions.assertTrue(print(Format.TEXT).contains("sling:count"));
        oak.unregister();
        Assertions.assertEquals(
                20,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
    }

    @Test
    void keepsNativeMetricsWhenReportingSourcesAreUnrelatedOrFail() {
        MetricRegistry nativeRegistry = new MetricRegistry();
        nativeRegistry.counter("native").inc(11);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "sling")));
        register("oak", 3, 21);
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.counter("partial", "Counter", 99);
                    throw new IllegalStateException("test provider failed");
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "oak", Constants.SERVICE_RANKING, 4)));
        context.registerService(
                MetricSource.class,
                sink -> {
                    throw new IllegalStateException("test provider failed");
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "sling", Constants.SERVICE_RANKING, 4)));

        Assertions.assertEquals(
                11,
                plugin.getConsolidatedRegistry()
                        .getCounters()
                        .get("sling:native")
                        .getCount());
        Assertions.assertEquals(
                21,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
        Assertions.assertFalse(print(Format.JSON).contains("oak:partial"));
        Assertions.assertTrue(print(Format.TEXT).contains("sling:native"));
    }

    @Test
    void keepsNativeMetersMissingFromASameNamedSource() {
        MetricRegistry nativeRegistry = new MetricRegistry();
        nativeRegistry.meter("events").mark(11);
        nativeRegistry.counter("count").inc(11);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "sling")));

        Assertions.assertTrue(plugin.getConsolidatedRegistry().getMeters().containsKey("sling:events"));
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.meter("events", "Meter", 11, Optional.empty());
                    sink.counter("count", "Counter", 17);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "sling")));

        Assertions.assertTrue(plugin.getConsolidatedRegistry().getMeters().containsKey("sling:events"));
        Assertions.assertEquals(17, count("sling:count"));
        Assertions.assertTrue(print(Format.JSON).contains("sling:events"));
        Assertions.assertTrue(print(Format.TEXT).contains("sling:events"));
    }

    @Test
    void keepsMetricsUniqueToAnotherNativeRegistryWithTheSameName() {
        MetricRegistry first = new MetricRegistry();
        first.counter("count").inc(11);
        var firstRegistration =
                context.registerService(MetricRegistry.class, first, new Hashtable<>(Map.of("name", "shared")));
        MetricRegistry second = new MetricRegistry();
        second.counter("unique").inc(21);
        context.registerService(MetricRegistry.class, second, new Hashtable<>(Map.of("name", "shared")));

        Assertions.assertEquals(21, count("shared:unique"));
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("count", "Counter", 11),
                new Hashtable<>(Map.of(
                        MetricSource.NAME,
                        "shared",
                        MetricSource.ORIGINAL_SERVICE_ID,
                        firstRegistration.getReference().getProperty(Constants.SERVICE_ID))));

        Assertions.assertTrue(plugin.getConsolidatedRegistry().getCounters().containsKey("shared:unique"));
        Assertions.assertEquals(21, count("shared:unique"));
    }

    @Test
    void reordersSourcesAfterPriorityAndRankingChanges() {
        ServiceRegistration<MetricSource> first = register("shared", 4, 10);
        ServiceRegistration<MetricSource> second = register("shared", 4, 20);
        Assertions.assertEquals(10, count("shared:count"));

        second.setProperties(new Hashtable<>(Map.of(
                MetricSource.NAME, "shared", Constants.SERVICE_RANKING, 5, MetricSource.ORIGINAL_SERVICE_ID, 100L)));
        Assertions.assertEquals(20, count("shared:count"));

        first.setProperties(new Hashtable<>(
                Map.of(MetricSource.NAME, "shared", MetricSource.PRIORITY, 1, MetricSource.ORIGINAL_SERVICE_ID, 100L)));
        Assertions.assertEquals(10, count("shared:count"));

        second.setProperties(new Hashtable<>(
                Map.of(MetricSource.NAME, "shared", MetricSource.PRIORITY, 1, MetricSource.ORIGINAL_SERVICE_ID, 100L)));
        Assertions.assertEquals(10, count("shared:count"));

        second.setProperties(new Hashtable<>(
                Map.of(MetricSource.NAME, "shared", MetricSource.PRIORITY, 1, MetricSource.ORIGINAL_SERVICE_ID, 99L)));
        Assertions.assertEquals(20, count("shared:count"));
    }

    @Test
    void ignoresInvalidNamesAndKeepsFirstMetricOnQualifiedNameCollision() {
        register("  ", 0, 9);
        context.registerService(MetricSource.class, sink -> Assertions.fail("Unnamed source was collected"), null);
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("nested:count", "Counter", 16),
                new Hashtable<>(Map.of(MetricSource.NAME, "test", Constants.SERVICE_RANKING, 1)));
        register("test:nested", 0, 27);

        Assertions.assertEquals(16, count("test:nested:count"));
        Assertions.assertEquals(
                1, plugin.getConsolidatedRegistry().getCounters().size());
    }

    @Test
    void preservesSnapshotPrecisionAndTimerUnitsWithoutRereadingStatistics() {
        long exact = (1L << 53) + 1;
        AtomicInteger quantileReads = new AtomicInteger();
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.histogram(
                            "fractional",
                            "Histogram",
                            12,
                            new TestDistribution(0.25, 0.75, OptionalLong.empty(), quantileReads));
                    sink.histogram(
                            "integral",
                            "Histogram",
                            1,
                            new TestDistribution(
                                    (double) exact, (double) exact, OptionalLong.of(exact), quantileReads));
                    sink.timer(
                            "timer",
                            "Timer",
                            7,
                            Optional.of(new MetricSource.Rates(1, 2, 3, 4)),
                            new TestDistribution(250, 500, OptionalLong.empty(), quantileReads),
                            TimeUnit.MILLISECONDS);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));

        String json = print(Format.JSON);
        Assertions.assertEquals(18, quantileReads.get());
        Assertions.assertTrue(json.contains(Long.toString(exact)));
        Assertions.assertTrue(json.contains("0.25"));
        Map<?, ?> timers = (Map<?, ?>) new JSONParser(json).getParsed().get("timers");
        Map<?, ?> timer = (Map<?, ?>) timers.get("test:timer");
        Assertions.assertEquals(500.0, ((Number) timer.get("max")).doubleValue(), 0.000001);
        Assertions.assertEquals("milliseconds", timer.get("duration_units"));
        Assertions.assertEquals(7, ((Number) timer.get("count")).intValue());
        Assertions.assertEquals(2.0, ((Number) timer.get("m1_rate")).doubleValue(), 0);
        Assertions.assertEquals(3.0, ((Number) timer.get("m5_rate")).doubleValue(), 0);
        Assertions.assertEquals(4.0, ((Number) timer.get("m15_rate")).doubleValue(), 0);
        String text = print(Format.TEXT);
        Assertions.assertEquals(
                1,
                text.lines().filter(line -> line.startsWith("-- Histograms ")).count());
        Assertions.assertTrue(text.contains("min = 0.25"));
        Assertions.assertTrue(text.contains("max = 0.75"));
        Assertions.assertTrue(text.contains(Long.toString(exact)));
    }

    @Test
    void escapesMetricNamesAndGaugeValuesInHtml() throws Exception {
        MetricRegistry registry = new MetricRegistry();
        registry.register("name<&>", (Gauge<String>) () -> "value<&>");
        context.registerService(MetricRegistry.class, registry, null);
        StringWriter body = new StringWriter();
        HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
        Mockito.when(response.getWriter()).thenReturn(new PrintWriter(body));

        plugin.doGet(null, response);

        Assertions.assertTrue(body.toString().contains("<td>name&lt;&amp;&gt;</td>"));
        Assertions.assertTrue(body.toString().contains("<td>value&lt;&amp;&gt;</td>"));
    }

    @Test
    void reportsRatesAndOmitsInstrumentsWithIncompleteStatistics() {
        var readings = new MetricSource.Rates(1, 2, 3, 4);
        var distribution = new TestDistribution(1, 2, OptionalLong.of(1), new AtomicInteger());
        context.registerService(
                MetricSource.class,
                sink -> {
                    if (sink.needsRates()) {
                        sink.meter("events", "Meter", 5, Optional.of(readings));
                    }
                    sink.meter("missingRates", "Meter", 6, Optional.empty());
                    sink.histogram("missingQuantile", "Histogram", 7, new MissingStatistic("quantile"));
                    sink.histogram("missingMin", "Histogram", 7, new MissingStatistic("min"));
                    sink.histogram("missingMax", "Histogram", 7, new MissingStatistic("max"));
                    sink.histogram("missingMean", "Histogram", 7, new MissingStatistic("mean"));
                    sink.histogram("missingDeviation", "Histogram", 7, new MissingStatistic("deviation"));
                    sink.histogram(
                            "nonFiniteMaximum",
                            "Histogram",
                            7,
                            new TestDistribution(
                                    1, Double.POSITIVE_INFINITY, OptionalLong.empty(), new AtomicInteger()));
                    sink.timer("missingTimerRates", "Timer", 8, Optional.empty(), distribution, TimeUnit.MILLISECONDS);
                    sink.timer(
                            "missingTimerSnapshot",
                            "Timer",
                            8,
                            Optional.of(readings),
                            new MissingStatistic("quantile"),
                            TimeUnit.MILLISECONDS);
                    sink.timer("timed", "Timer", 9, Optional.of(readings), distribution, TimeUnit.MILLISECONDS);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));

        var registry = plugin.getConsolidatedRegistry();
        var meter = registry.getMeters().get("test:events");
        Assertions.assertEquals(1, registry.getMeters().size());
        Assertions.assertEquals(5, meter.getCount());
        Assertions.assertEquals(1, meter.getMeanRate(), 0);
        Assertions.assertEquals(2, meter.getOneMinuteRate(), 0);
        Assertions.assertEquals(3, meter.getFiveMinuteRate(), 0);
        Assertions.assertEquals(4, meter.getFifteenMinuteRate(), 0);
        Assertions.assertTrue(registry.getHistograms().isEmpty());
        Assertions.assertEquals(1, registry.getTimers().size());
        Assertions.assertEquals(
                1_000_000, registry.getTimers().get("test:timed").getSnapshot().getMin());
    }

    @Test
    void capturesRawBucketsIndependentlyOfTheSourceList() {
        MetricSource.Bucket first = new MetricSource.Bucket(0.25, 4);
        List<MetricSource.Bucket> source = new ArrayList<>(List.of(first));
        MetricSource.Buckets histogram = new MetricSource.Buckets(source, 0.75);
        MetricSource.Buckets timer = new MetricSource.Buckets(source, 0.75, TimeUnit.SECONDS);
        source.add(new MetricSource.Bucket(Double.POSITIVE_INFINITY, 8));

        Assertions.assertEquals(List.of(first), histogram.values());
        Assertions.assertTrue(histogram.unit().isEmpty());
        Assertions.assertEquals(Optional.of(TimeUnit.SECONDS), timer.unit());
        Assertions.assertEquals(0.75, timer.sum(), 0);
        Assertions.assertEquals(0.25, timer.values().get(0).upperBound(), 0);
        Assertions.assertEquals(4, timer.values().get(0).count());
        List<MetricSource.Bucket> captured = timer.values();
        Assertions.assertThrows(UnsupportedOperationException.class, captured::clear);
    }

    @Test
    void failedGaugeDoesNotHideHealthyReadings() {
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.gauge("failing", "Gauge", () -> {
                        throw new IllegalStateException("test gauge failed");
                    });
                    sink.gauge("ready", "Gauge", () -> 9);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        var gauges = plugin.getConsolidatedRegistry().getGauges();
        Assertions.assertFalse(gauges.containsKey("test:failing"));
        Assertions.assertEquals(9, gauges.get("test:ready").getValue());
    }

    @Test
    void usesNativeGaugeWhenPreferredGaugeFails() {
        MetricRegistry nativeRegistry = new MetricRegistry();
        nativeRegistry.register("depth", (Gauge<Integer>) () -> 42);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "sling")));
        context.registerService(
                MetricSource.class,
                sink -> sink.gauge("depth", "Gauge", () -> {
                    throw new IllegalStateException("test gauge failed");
                }),
                new Hashtable<>(Map.of(MetricSource.NAME, "sling")));

        Assertions.assertEquals(
                42,
                plugin.getConsolidatedRegistry().getGauges().get("sling:depth").getValue());
    }

    @Test
    void doesNotReadFailedProjectionAgainThroughItsOriginalRegistry() {
        AtomicInteger reads = new AtomicInteger();
        Gauge<Integer> gauge = () -> {
            reads.incrementAndGet();
            throw new IllegalStateException("test gauge failed");
        };
        MetricRegistry registry = new MetricRegistry();
        registry.register("depth", gauge);
        registry.counter("count").inc(7);
        ServiceRegistration<MetricRegistry> nativeService =
                context.registerService(MetricRegistry.class, registry, new Hashtable<>(Map.of("name", "sling")));
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.gauge("depth", "Gauge", gauge::getValue);
                    sink.counter("count", "Counter", 9);
                },
                new Hashtable<>(Map.of(
                        MetricSource.NAME,
                        "adapterAlias",
                        MetricSource.ORIGINAL_SERVICE_ID,
                        nativeService.getReference().getProperty(Constants.SERVICE_ID))));

        var rendered = plugin.getConsolidatedRegistry();
        Assertions.assertTrue(rendered.getGauges().isEmpty());
        Assertions.assertEquals(1, rendered.getCounters().size());
        Assertions.assertEquals(9, rendered.getCounters().get("sling:count").getCount());
        Assertions.assertEquals(1, reads.get());
    }

    @Test
    void doesNotReadShadowedNativeSnapshots() {
        AtomicInteger snapshots = new AtomicInteger();
        MetricRegistry nativeRegistry = new MetricRegistry();
        Timer timer = nativeRegistry.register("count", new Timer(new UniformReservoir()) {
            @Override
            public Snapshot getSnapshot() {
                snapshots.incrementAndGet();
                return super.getSnapshot();
            }
        });
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "sling")));
        ServiceRegistration<MetricSource> projected = register("sling", 4, 17);

        Assertions.assertEquals(17, count("sling:count"));
        Assertions.assertEquals(0, snapshots.get());
        projected.unregister();
        Assertions.assertSame(
                timer, plugin.getConsolidatedRegistry().getTimers().get("sling:count"));
        Assertions.assertEquals(0, snapshots.get());
        Assertions.assertTrue(print(Format.TEXT).contains("sling:count"));
        Assertions.assertEquals(1, snapshots.get());
    }

    @Test
    void preservesSuccessfulNullWithoutReadingTheNativeGaugeAgain() {
        AtomicInteger reads = new AtomicInteger();
        MetricRegistry registry = new MetricRegistry();
        Gauge<String> gauge = registry.register("depth", (Gauge<String>) () -> {
            reads.incrementAndGet();
            return null;
        });
        var nativeService = context.registerService(
                MetricRegistry.class, registry, new Hashtable<>(Map.of(MetricSource.NAME, "sling")));
        context.registerService(
                MetricSource.class,
                sink -> sink.gauge("depth", "Gauge", gauge::getValue),
                new Hashtable<>(Map.of(
                        MetricSource.NAME,
                        "sling",
                        MetricSource.ORIGINAL_SERVICE_ID,
                        nativeService.getReference().getProperty(Constants.SERVICE_ID))));

        Map<?, ?> gauges =
                (Map<?, ?>) new JSONParser(print(Format.JSON)).getParsed().get("gauges");
        Map<?, ?> depth = (Map<?, ?>) gauges.get("sling:depth");
        Assertions.assertNotNull(depth);
        Assertions.assertTrue(depth.containsKey("value"));
        Assertions.assertNull(depth.get("value"));
        Assertions.assertEquals(1, reads.get());
    }

    @Test
    void rejectsNonFiniteProjectedStatisticsWithoutLosingHealthyReadings() {
        var validRates = Optional.of(new MetricSource.Rates(1, 2, 3, 4));
        var invalidRates = Optional.of(new MetricSource.Rates(1, 2, Double.POSITIVE_INFINITY, 4));
        var distribution = new MissingStatistic("unused");
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.histogram("badQuantile", "Histogram", 1, new MissingStatistic("quantile", Double.NaN));
                    sink.histogram("badMean", "Histogram", 1, new MissingStatistic("mean", Double.NaN));
                    sink.histogram(
                            "badDeviation",
                            "Histogram",
                            1,
                            new MissingStatistic("deviation", Double.POSITIVE_INFINITY));
                    sink.meter("badMeter", "Meter", 1, invalidRates);
                    sink.timer("badRate", "Timer", 1, invalidRates, distribution, TimeUnit.NANOSECONDS);
                    sink.timer(
                            "badConversion",
                            "Timer",
                            1,
                            validRates,
                            new MissingStatistic("mean", Double.MAX_VALUE),
                            TimeUnit.SECONDS);
                    sink.histogram("fallback", "Histogram", 1, new MissingStatistic("mean", Double.NaN));
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test", MetricSource.PRIORITY, 4)));
        context.registerService(
                MetricSource.class,
                sink -> sink.histogram("fallback", "Histogram", 9, distribution),
                new Hashtable<>(Map.of(MetricSource.NAME, "test", MetricSource.PRIORITY, 3)));
        MetricRegistry registry = new MetricRegistry();
        registry.counter("healthy").inc(7);
        context.registerService(MetricRegistry.class, registry, new Hashtable<>(Map.of(MetricSource.NAME, "test")));

        String json = print(Format.JSON);
        Assertions.assertFalse(json.contains("test:bad"));
        Assertions.assertFalse(json.contains("NaN"));
        Assertions.assertFalse(json.contains("Infinity"));
        var parsed = new JSONParser(json).getParsed();
        var counters = (Map<?, ?>) parsed.get("counters");
        var histograms = (Map<?, ?>) parsed.get("histograms");
        Assertions.assertEquals(7, ((Number) ((Map<?, ?>) counters.get("test:healthy")).get("count")).intValue());
        Assertions.assertEquals(9, ((Number) ((Map<?, ?>) histograms.get("test:fallback")).get("count")).intValue());
    }

    @Test
    void honorsAdapterOnlyAndCountOnlyReaders() {
        MetricRegistry registry = new MetricRegistry();
        Meter meter = registry.register("events", new Meter() {
            @Override
            public double getMeanRate() {
                throw new AssertionError("Count-only readers must not sample rates");
            }
        });
        meter.mark(7);
        var nativeService = context.registerService(
                MetricRegistry.class, registry, new Hashtable<>(Map.of(MetricSource.NAME, "native")));
        context.registerService(
                MetricSource.class,
                sink -> {
                    Assertions.assertFalse(sink.needsRates());
                    sink.counter("projected", "Counter", 1);
                },
                new Hashtable<>(Map.of(
                        MetricSource.NAME,
                        "alias",
                        MetricSource.ORIGINAL_SERVICE_ID,
                        nativeService.getReference().getProperty(Constants.SERVICE_ID))));

        Assertions.assertEquals(List.of("alias:projected"), countOnlyReadings(false));
        Assertions.assertEquals(List.of("native:projected", "native:events"), countOnlyReadings(true));
    }

    private List<String> countOnlyReadings(boolean includeNative) {
        List<String> readings = new ArrayList<>();
        view.collect(new MetricsView.Reader() {
            @Override
            public boolean includesNativeRegistries() {
                return includeNative;
            }

            @Override
            public boolean needsRates() {
                return false;
            }

            @Override
            public boolean accept(String registry, ServiceReference<?> source, String name, MetricSource reading) {
                readings.add(registry + ":" + name);
                if (name.equals("events")) {
                    MetricSource.Sink sink = Mockito.mock(MetricSource.Sink.class);
                    reading.collect(sink);
                    Mockito.verify(sink)
                            .meter(Mockito.eq(name), Mockito.anyString(), Mockito.eq(7L), Mockito.eq(Optional.empty()));
                }
                return true;
            }
        });
        return readings;
    }

    @Test
    void preservesBlankAndMissingNativeRegistryNames() {
        MetricRegistry blank = new MetricRegistry();
        blank.counter("requests").inc(3);
        context.registerService(MetricRegistry.class, blank, new Hashtable<>(Map.of("name", "")));
        MetricRegistry unnamed = new MetricRegistry();
        unnamed.counter("requests").inc(7);
        var registration = context.registerService(MetricRegistry.class, unnamed, null);
        Object id = registration.getReference().getProperty(Constants.SERVICE_ID);
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("requests", "Counter", 11),
                new Hashtable<>(Map.of(MetricSource.NAME, "registry-" + id, MetricSource.ORIGINAL_SERVICE_ID, id)));

        var counters = plugin.getConsolidatedRegistry().getCounters();
        Assertions.assertEquals(2, counters.size());
        Assertions.assertEquals(3, counters.get(":requests").getCount());
        Assertions.assertEquals(7, counters.get("requests").getCount());
    }

    @Test
    void preservesOverlappingNativeGaugeReads() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        AtomicInteger calls = new AtomicInteger();
        MetricRegistry nativeRegistry = new MetricRegistry();
        Gauge<Integer> gauge = () -> {
            if (calls.incrementAndGet() == 1) {
                firstStarted.countDown();
                release.acquireUninterruptibly();
            }
            return 9;
        };
        nativeRegistry.register("ready", gauge);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "native")));
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            var first = callers.submit(() -> plugin.getConsolidatedRegistry()
                    .getGauges()
                    .get("native:ready")
                    .getValue());
            Assertions.assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            var second = callers.submit(() -> plugin.getConsolidatedRegistry()
                    .getGauges()
                    .get("native:ready")
                    .getValue());
            Assertions.assertEquals(9, second.get(5, TimeUnit.SECONDS));
            release.release();
            Assertions.assertEquals(9, first.get(5, TimeUnit.SECONDS));
        } finally {
            release.release();
            callers.shutdownNow();
        }
    }

    @Test
    void doesNotQueueGaugeReadsWhenAllWorkersAreBlocked() throws InterruptedException {
        useProductionGaugeDeadline();
        CountDownLatch started = new CountDownLatch(4);
        Semaphore release = new Semaphore(0);
        AtomicInteger rejectedReads = new AtomicInteger();
        context.registerService(
                MetricSource.class,
                sink -> {
                    for (int i = 0; i < 4; i++) {
                        sink.gauge("blocked-" + i, "Gauge", () -> {
                            started.countDown();
                            release.acquireUninterruptibly();
                            return 1;
                        });
                    }
                    sink.gauge("overflow", "Gauge", rejectedReads::incrementAndGet);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        MetricRegistry nativeRegistry = new MetricRegistry();
        Gauge<Integer> ready = () -> 9;
        nativeRegistry.register("ready", ready);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "native")));
        try {
            var gauges = plugin.getConsolidatedRegistry().getGauges();
            for (int i = 0; i < 4; i++) {
                Assertions.assertFalse(gauges.containsKey("test:blocked-" + i));
            }
            Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
            Assertions.assertFalse(gauges.containsKey("test:overflow"));
            Assertions.assertEquals(0, rejectedReads.get());
            Assertions.assertEquals(9, gauges.get("native:ready").getValue());
        } finally {
            release.release(4);
        }
    }

    @Test
    void keepsSharedGaugeReadWhenTheFirstCallerIsInterrupted() throws Exception {
        Semaphore release = new Semaphore(0);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch joining = new CountDownLatch(1);
        var source = register("shared", 0, 1).getReference();
        try (GaugeReads reads = new GaugeReads(5000, joining::countDown)) {
            FutureTask<Gauge<?>> first = new FutureTask<>(() -> {
                Gauge<?> result = reads.read(source, "gauge", () -> {
                    started.countDown();
                    release.acquire();
                    return 7;
                });
                Assertions.assertTrue(Thread.currentThread().isInterrupted());
                return result;
            });
            FutureTask<Gauge<?>> second = new FutureTask<>(() -> reads.read(source, "gauge", () -> 9));
            Thread owner = new Thread(first);
            Thread waiter = new Thread(second);
            owner.start();
            try {
                Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
                waiter.start();
                Assertions.assertTrue(joining.await(5, TimeUnit.SECONDS));
                owner.interrupt();
                Assertions.assertNull(first.get(5, TimeUnit.SECONDS));
                release.release();
                Assertions.assertEquals(7, second.get(5, TimeUnit.SECONDS).getValue());
            } finally {
                release.release();
                owner.join(5000);
                waiter.join(5000);
            }
        }
    }

    @Test
    void preservesInterruptionWhileWaitingForGauge() {
        CountDownLatch release = new CountDownLatch(1);
        context.registerService(
                MetricSource.class,
                sink -> sink.gauge("waiting", "Gauge", () -> {
                    release.await();
                    return 1;
                }),
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        Thread.currentThread().interrupt();
        try {
            Assertions.assertFalse(plugin.getConsolidatedRegistry().getGauges().containsKey("test:waiting"));
            Assertions.assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            release.countDown();
        }
    }

    @Test
    void consoleTimeoutAndShutdownDoNotInterruptGauge() throws Exception {
        useProductionGaugeDeadline();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        AtomicInteger lateReads = new AtomicInteger();
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.gauge("slow", "Gauge", () -> {
                        started.countDown();
                        try {
                            release.await();
                            interrupted.complete(Thread.currentThread().isInterrupted());
                        } catch (InterruptedException e) {
                            interrupted.complete(true);
                            throw e;
                        }
                        return 1;
                    });
                    sink.gauge("ready", "Gauge", () -> 9);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        try {
            var gauges = plugin.getConsolidatedRegistry().getGauges();
            Assertions.assertFalse(gauges.containsKey("test:slow"));
            Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
            Assertions.assertEquals(9, gauges.get("test:ready").getValue());
            plugin.deactivate();
            context.registerService(
                    MetricSource.class,
                    sink -> sink.gauge("new", "Gauge", lateReads::incrementAndGet),
                    new Hashtable<>(Map.of(MetricSource.NAME, "late")));
            Assertions.assertFalse(plugin.getConsolidatedRegistry().getGauges().containsKey("late:new"));
            Assertions.assertEquals(0, lateReads.get());
            release.countDown();
            Assertions.assertFalse(interrupted.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    @Test
    void doesNotRetryGaugeWhileItsPreviousReadIsStillRunning() throws InterruptedException {
        useProductionGaugeDeadline();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.gauge("stuck", "Gauge", () -> {
                        int invocation = reads.incrementAndGet();
                        started.countDown();
                        release.await();
                        return invocation == 1 ? 1 : 2;
                    });
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        try {
            Assertions.assertFalse(plugin.getConsolidatedRegistry().getGauges().containsKey("test:stuck"));
            Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 4; i++) {
                var gauges = plugin.getConsolidatedRegistry().getGauges();
                Assertions.assertFalse(gauges.containsKey("test:stuck"));
            }
            Assertions.assertEquals(1, reads.get());
            release.countDown();
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                Gauge<?> recovered =
                        plugin.getConsolidatedRegistry().getGauges().get("test:stuck");
                Assertions.assertNotNull(recovered);
                Assertions.assertEquals(2, recovered.getValue());
            });
        } finally {
            release.countDown();
        }
    }

    private void useProductionGaugeDeadline() {
        plugin.deactivate();
        plugin = new MetricWebConsolePlugin(view);
    }

    @Test
    void preservesNativeDistributionStatisticsAndTimerUnits() {
        MetricRegistry registry = new MetricRegistry();
        Histogram histogram = registry.register("sizes", new Histogram(new UniformReservoir()));
        histogram.update(3);
        histogram.update(9);
        registry.timer("latency").update(5, TimeUnit.MILLISECONDS);
        context.registerService(MetricRegistry.class, registry, new Hashtable<>(Map.of("name", "sling")));

        var parsed = new JSONParser(print(Format.JSON)).getParsed();
        Map<?, ?> histograms = (Map<?, ?>) parsed.get("histograms");
        Map<?, ?> sizes = (Map<?, ?>) histograms.get("sling:sizes");
        Assertions.assertEquals(2, ((Number) sizes.get("count")).intValue());
        Assertions.assertEquals(3, ((Number) sizes.get("min")).intValue());
        Assertions.assertEquals(9, ((Number) sizes.get("max")).intValue());
        Assertions.assertEquals(6, ((Number) sizes.get("p50")).doubleValue(), 0);
        Map<?, ?> timers = (Map<?, ?>) parsed.get("timers");
        Map<?, ?> latency = (Map<?, ?>) timers.get("sling:latency");
        Assertions.assertEquals(5, ((Number) latency.get("p50")).doubleValue(), 0);
        Assertions.assertEquals("milliseconds", latency.get("duration_units"));
    }

    private ServiceRegistration<MetricSource> register(String name, int ranking, long count) {
        return context.registerService(
                MetricSource.class,
                sink -> sink.counter("count", "Counter", count),
                new Hashtable<>(Map.of(MetricSource.NAME, name, Constants.SERVICE_RANKING, ranking)));
    }

    private long count(String name) {
        return plugin.getConsolidatedRegistry().getCounters().get(name).getCount();
    }

    private String print(Format format) {
        StringWriter writer = new StringWriter();
        plugin.print(new PrintWriter(writer), format, false);
        return writer.toString();
    }

    private record TestDistribution(double minimum, double maximum, OptionalLong integral, AtomicInteger quantileReads)
            implements MetricSource.Distribution {
        @Override
        public OptionalDouble quantile(double fraction) {
            quantileReads.incrementAndGet();
            return OptionalDouble.of(minimum);
        }

        @Override
        public OptionalDouble min() {
            return OptionalDouble.of(minimum);
        }

        @Override
        public OptionalDouble max() {
            return OptionalDouble.of(maximum);
        }

        @Override
        public OptionalLong integralMin() {
            return integral;
        }

        @Override
        public OptionalLong integralMax() {
            return integral;
        }

        @Override
        public OptionalDouble mean() {
            return OptionalDouble.of(minimum);
        }

        @Override
        public OptionalDouble standardDeviation() {
            return OptionalDouble.of(0);
        }
    }

    private record MissingStatistic(String name, OptionalDouble replacement) implements MetricSource.Distribution {
        private MissingStatistic(String name) {
            this(name, OptionalDouble.empty());
        }

        private MissingStatistic(String name, double value) {
            this(name, OptionalDouble.of(value));
        }

        private OptionalDouble value(String statistic) {
            return name.equals(statistic) ? replacement : OptionalDouble.of(1);
        }

        @Override
        public OptionalDouble quantile(double fraction) {
            return value("quantile");
        }

        @Override
        public OptionalDouble min() {
            return value("min");
        }

        @Override
        public OptionalDouble max() {
            return value("max");
        }

        @Override
        public OptionalDouble mean() {
            return value("mean");
        }

        @Override
        public OptionalDouble standardDeviation() {
            return value("deviation");
        }
    }
}
