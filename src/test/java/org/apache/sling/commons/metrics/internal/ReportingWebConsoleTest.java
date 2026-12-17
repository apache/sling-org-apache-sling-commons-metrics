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
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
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
import org.apache.sling.testing.mock.osgi.MockOsgi;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceListener;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;

/** Tests reporting services in {@link MetricWebConsolePlugin}. */
public class ReportingWebConsoleTest {
    private BundleContext context;
    private AggregatedMetricsView view;
    private MetricWebConsolePlugin plugin;

    @Before
    public void setUp() {
        context = MockOsgi.newBundleContext();
        view = new AggregatedMetricsView(context);
        plugin = new MetricWebConsolePlugin(view, new GaugeReads(5000));
    }

    @After
    public void tearDown() {
        plugin.deactivate();
        view.deactivate();
        MockOsgi.shutdown(context);
    }

    @Test
    public void closesNativeTrackerIfOpeningSourceTrackerFails() throws Exception {
        BundleContext failingContext = Mockito.mock(BundleContext.class, AdditionalAnswers.delegatesTo(context));
        IllegalStateException failure = new IllegalStateException("test tracker setup failure");
        Mockito.doThrow(failure)
                .when(failingContext)
                .addServiceListener(Mockito.any(ServiceListener.class), Mockito.contains(MetricSource.class.getName()));

        Assert.assertSame(
                failure,
                Assert.assertThrows(IllegalStateException.class, () -> new AggregatedMetricsView(failingContext)));
        Mockito.verify(failingContext).removeServiceListener(Mockito.any(ServiceListener.class));
    }

    @Test
    public void reportsMixedSourcesAndRemovesOnlyTheUnregisteredSource() {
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

        Assert.assertEquals(
                30,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
        Assert.assertTrue(print(Format.TEXT).contains("other:count"));
        Assert.assertEquals(
                5, ((Map<?, ?>) new JSONParser(print(Format.JSON)).getParsed().get("counters")).size());
        Assert.assertEquals(9, count("oak:onlyLegacy"));
        Assert.assertTrue(print(Format.TEXT).contains("sling:nativeOnly"));

        other.unregister();
        Assert.assertFalse(print(Format.JSON).contains("other:count"));
        Assert.assertTrue(print(Format.TEXT).contains("sling:count"));
        oak.unregister();
        Assert.assertEquals(
                20,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
    }

    @Test
    public void keepsNativeMetricsWhenReportingSourcesAreUnrelatedOrFail() {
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

        Assert.assertEquals(
                11,
                plugin.getConsolidatedRegistry()
                        .getCounters()
                        .get("sling:native")
                        .getCount());
        Assert.assertEquals(
                21,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
        Assert.assertFalse(print(Format.JSON).contains("oak:partial"));
        Assert.assertTrue(print(Format.TEXT).contains("sling:native"));
    }

    @Test
    public void keepsNativeMetersMissingFromASameNamedSource() {
        MetricRegistry nativeRegistry = new MetricRegistry();
        nativeRegistry.meter("events").mark(11);
        nativeRegistry.counter("count").inc(11);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "sling")));

        Assert.assertTrue(plugin.getConsolidatedRegistry().getMeters().containsKey("sling:events"));
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.meter("events", "Meter", 11, Optional.empty());
                    sink.counter("count", "Counter", 17);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "sling")));

        Assert.assertTrue(plugin.getConsolidatedRegistry().getMeters().containsKey("sling:events"));
        Assert.assertEquals(17, count("sling:count"));
        Assert.assertTrue(print(Format.JSON).contains("sling:events"));
        Assert.assertTrue(print(Format.TEXT).contains("sling:events"));
    }

    @Test
    public void keepsMetricsUniqueToAnotherNativeRegistryWithTheSameName() {
        MetricRegistry first = new MetricRegistry();
        first.counter("count").inc(11);
        var firstRegistration =
                context.registerService(MetricRegistry.class, first, new Hashtable<>(Map.of("name", "shared")));
        MetricRegistry second = new MetricRegistry();
        second.counter("unique").inc(21);
        context.registerService(MetricRegistry.class, second, new Hashtable<>(Map.of("name", "shared")));

        Assert.assertEquals(21, count("shared:unique"));
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("count", "Counter", 11),
                new Hashtable<>(Map.of(
                        MetricSource.NAME,
                        "shared",
                        MetricSource.ORIGINAL_SERVICE_ID,
                        firstRegistration.getReference().getProperty(Constants.SERVICE_ID))));

        Assert.assertTrue(plugin.getConsolidatedRegistry().getCounters().containsKey("shared:unique"));
        Assert.assertEquals(21, count("shared:unique"));
    }

    @Test
    public void reordersSourcesAfterPriorityAndRankingChanges() {
        ServiceRegistration<MetricSource> first = register("shared", 4, 10);
        ServiceRegistration<MetricSource> second = register("shared", 4, 20);
        Assert.assertEquals(10, count("shared:count"));

        second.setProperties(new Hashtable<>(Map.of(
                MetricSource.NAME, "shared", Constants.SERVICE_RANKING, 5, MetricSource.ORIGINAL_SERVICE_ID, 100L)));
        Assert.assertEquals(20, count("shared:count"));

        first.setProperties(new Hashtable<>(
                Map.of(MetricSource.NAME, "shared", MetricSource.PRIORITY, 1, MetricSource.ORIGINAL_SERVICE_ID, 100L)));
        Assert.assertEquals(10, count("shared:count"));

        second.setProperties(new Hashtable<>(
                Map.of(MetricSource.NAME, "shared", MetricSource.PRIORITY, 1, MetricSource.ORIGINAL_SERVICE_ID, 100L)));
        Assert.assertEquals(10, count("shared:count"));

        second.setProperties(new Hashtable<>(
                Map.of(MetricSource.NAME, "shared", MetricSource.PRIORITY, 1, MetricSource.ORIGINAL_SERVICE_ID, 99L)));
        Assert.assertEquals(20, count("shared:count"));
    }

    @Test
    public void ignoresInvalidNamesAndKeepsFirstMetricOnQualifiedNameCollision() {
        register("  ", 0, 9);
        context.registerService(MetricSource.class, sink -> Assert.fail("Unnamed source was collected"), null);
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("nested:count", "Counter", 16),
                new Hashtable<>(Map.of(MetricSource.NAME, "test", Constants.SERVICE_RANKING, 1)));
        register("test:nested", 0, 27);

        Assert.assertEquals(16, count("test:nested:count"));
        Assert.assertEquals(1, plugin.getConsolidatedRegistry().getCounters().size());
    }

    @Test
    public void preservesSnapshotPrecisionAndTimerUnitsWithoutRereadingStatistics() {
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
        Assert.assertEquals(18, quantileReads.get());
        Assert.assertTrue(json.contains(Long.toString(exact)));
        Assert.assertTrue(json.contains("0.25"));
        Map<?, ?> timers = (Map<?, ?>) new JSONParser(json).getParsed().get("timers");
        Map<?, ?> timer = (Map<?, ?>) timers.get("test:timer");
        Assert.assertEquals(500.0, ((Number) timer.get("max")).doubleValue(), 0.000001);
        Assert.assertEquals("milliseconds", timer.get("duration_units"));
        Assert.assertEquals(7, ((Number) timer.get("count")).intValue());
        Assert.assertEquals(2.0, ((Number) timer.get("m1_rate")).doubleValue(), 0);
        Assert.assertEquals(3.0, ((Number) timer.get("m5_rate")).doubleValue(), 0);
        Assert.assertEquals(4.0, ((Number) timer.get("m15_rate")).doubleValue(), 0);
        String text = print(Format.TEXT);
        Assert.assertEquals(
                1,
                text.lines().filter(line -> line.startsWith("-- Histograms ")).count());
        Assert.assertTrue(text.contains("min = 0.25"));
        Assert.assertTrue(text.contains("max = 0.75"));
        Assert.assertTrue(text.contains(Long.toString(exact)));
    }

    @Test
    public void escapesMetricNamesAndGaugeValuesInHtml() throws Exception {
        MetricRegistry registry = new MetricRegistry();
        registry.register("name<&>", (Gauge<String>) () -> "value<&>");
        context.registerService(MetricRegistry.class, registry, null);
        StringWriter body = new StringWriter();
        HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
        Mockito.when(response.getWriter()).thenReturn(new PrintWriter(body));

        plugin.doGet(null, response);

        Assert.assertTrue(body.toString().contains("<td>name&lt;&amp;&gt;</td>"));
        Assert.assertTrue(body.toString().contains("<td>value&lt;&amp;&gt;</td>"));
    }

    @Test
    public void reportsRatesAndOmitsInstrumentsWithIncompleteStatistics() {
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
        Assert.assertEquals(1, registry.getMeters().size());
        Assert.assertEquals(5, meter.getCount());
        Assert.assertEquals(1, meter.getMeanRate(), 0);
        Assert.assertEquals(2, meter.getOneMinuteRate(), 0);
        Assert.assertEquals(3, meter.getFiveMinuteRate(), 0);
        Assert.assertEquals(4, meter.getFifteenMinuteRate(), 0);
        Assert.assertTrue(registry.getHistograms().isEmpty());
        Assert.assertEquals(1, registry.getTimers().size());
        Assert.assertEquals(
                1_000_000, registry.getTimers().get("test:timed").getSnapshot().getMin());
    }

    @Test
    public void capturesRawBucketsIndependentlyOfTheSourceList() {
        MetricSource.Bucket first = new MetricSource.Bucket(0.25, 4);
        List<MetricSource.Bucket> source = new ArrayList<>(List.of(first));
        MetricSource.Buckets histogram = new MetricSource.Buckets(source, 0.75);
        MetricSource.Buckets timer = new MetricSource.Buckets(source, 0.75, TimeUnit.SECONDS);
        source.add(new MetricSource.Bucket(Double.POSITIVE_INFINITY, 8));

        Assert.assertEquals(List.of(first), histogram.values());
        Assert.assertTrue(histogram.unit().isEmpty());
        Assert.assertEquals(Optional.of(TimeUnit.SECONDS), timer.unit());
        Assert.assertEquals(0.75, timer.sum(), 0);
        Assert.assertEquals(0.25, timer.values().get(0).upperBound(), 0);
        Assert.assertEquals(4, timer.values().get(0).count());
        List<MetricSource.Bucket> captured = timer.values();
        Assert.assertThrows(UnsupportedOperationException.class, captured::clear);
    }

    @Test
    public void failedGaugeDoesNotHideHealthyReadings() {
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
        Assert.assertFalse(gauges.containsKey("test:failing"));
        Assert.assertEquals(9, gauges.get("test:ready").getValue());
    }

    @Test
    public void usesNativeGaugeWhenPreferredGaugeFails() {
        MetricRegistry nativeRegistry = new MetricRegistry();
        nativeRegistry.register("depth", (Gauge<Integer>) () -> 42);
        context.registerService(MetricRegistry.class, nativeRegistry, new Hashtable<>(Map.of("name", "sling")));
        context.registerService(
                MetricSource.class,
                sink -> sink.gauge("depth", "Gauge", () -> {
                    throw new IllegalStateException("test gauge failed");
                }),
                new Hashtable<>(Map.of(MetricSource.NAME, "sling")));

        Assert.assertEquals(
                42,
                plugin.getConsolidatedRegistry().getGauges().get("sling:depth").getValue());
    }

    @Test
    public void doesNotReadFailedProjectionAgainThroughItsOriginalRegistry() {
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
        Assert.assertTrue(rendered.getGauges().isEmpty());
        Assert.assertEquals(1, rendered.getCounters().size());
        Assert.assertEquals(9, rendered.getCounters().get("sling:count").getCount());
        Assert.assertEquals(1, reads.get());
    }

    @Test
    public void doesNotReadShadowedNativeSnapshots() {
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

        Assert.assertEquals(17, count("sling:count"));
        Assert.assertEquals(0, snapshots.get());
        projected.unregister();
        Assert.assertSame(timer, plugin.getConsolidatedRegistry().getTimers().get("sling:count"));
        Assert.assertEquals(0, snapshots.get());
        Assert.assertTrue(print(Format.TEXT).contains("sling:count"));
        Assert.assertEquals(1, snapshots.get());
    }

    @Test
    public void preservesSuccessfulNullWithoutReadingTheNativeGaugeAgain() {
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
        Assert.assertNotNull(depth);
        Assert.assertTrue(depth.containsKey("value"));
        Assert.assertNull(depth.get("value"));
        Assert.assertEquals(1, reads.get());
    }

    @Test
    public void rejectsNonFiniteProjectedStatisticsWithoutLosingHealthyReadings() {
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
        Assert.assertFalse(json.contains("test:bad"));
        Assert.assertFalse(json.contains("NaN"));
        Assert.assertFalse(json.contains("Infinity"));
        var parsed = new JSONParser(json).getParsed();
        var counters = (Map<?, ?>) parsed.get("counters");
        var histograms = (Map<?, ?>) parsed.get("histograms");
        Assert.assertEquals(7, ((Number) ((Map<?, ?>) counters.get("test:healthy")).get("count")).intValue());
        Assert.assertEquals(9, ((Number) ((Map<?, ?>) histograms.get("test:fallback")).get("count")).intValue());
    }

    @Test
    public void honorsAdapterOnlyAndCountOnlyReaders() {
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
                    Assert.assertFalse(sink.needsRates());
                    sink.counter("projected", "Counter", 1);
                },
                new Hashtable<>(Map.of(
                        MetricSource.NAME,
                        "alias",
                        MetricSource.ORIGINAL_SERVICE_ID,
                        nativeService.getReference().getProperty(Constants.SERVICE_ID))));

        Assert.assertEquals(List.of("alias:projected"), countOnlyReadings(false));
        Assert.assertEquals(List.of("native:projected", "native:events"), countOnlyReadings(true));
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
    public void limitsCollisionWarningsIndependentlyAndExpiresOldNames() {
        CollisionWarnings warnings = new CollisionWarnings();
        Assert.assertTrue(warnings.shouldWarn("first", 0));
        Assert.assertTrue(warnings.shouldWarn("second", 0));
        Assert.assertFalse(warnings.shouldWarn("first", 1));
        Assert.assertFalse(warnings.shouldWarn("second", 1));
        for (int i = 0; i < 254; i++) {
            Assert.assertTrue(warnings.shouldWarn("name" + i, 1));
        }
        Assert.assertFalse(warnings.shouldWarn("overflow", 1));
        Assert.assertTrue(warnings.shouldWarn("overflow", TimeUnit.MINUTES.toNanos(1)));
    }

    @Test
    public void preservesBlankAndMissingNativeRegistryNames() {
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
        Assert.assertEquals(2, counters.size());
        Assert.assertEquals(3, counters.get(":requests").getCount());
        Assert.assertEquals(7, counters.get("requests").getCount());
    }

    @Test
    public void preservesOverlappingNativeGaugeReads() throws Exception {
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
            Assert.assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            var second = callers.submit(() -> plugin.getConsolidatedRegistry()
                    .getGauges()
                    .get("native:ready")
                    .getValue());
            Assert.assertEquals(9, second.get(5, TimeUnit.SECONDS));
            release.release();
            Assert.assertEquals(9, first.get(5, TimeUnit.SECONDS));
        } finally {
            release.release();
            callers.shutdownNow();
        }
    }

    @Test
    public void doesNotQueueGaugeReadsWhenAllWorkersAreBlocked() throws InterruptedException {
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
                Assert.assertFalse(gauges.containsKey("test:blocked-" + i));
            }
            Assert.assertTrue(started.await(5, TimeUnit.SECONDS));
            Assert.assertFalse(gauges.containsKey("test:overflow"));
            Assert.assertEquals(0, rejectedReads.get());
            Assert.assertEquals(9, gauges.get("native:ready").getValue());
        } finally {
            release.release(4);
        }
    }

    @Test
    public void keepsSharedGaugeReadWhenTheFirstCallerIsInterrupted() throws Exception {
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
                Assert.assertTrue(Thread.currentThread().isInterrupted());
                return result;
            });
            FutureTask<Gauge<?>> second = new FutureTask<>(() -> reads.read(source, "gauge", () -> 9));
            Thread owner = new Thread(first);
            Thread waiter = new Thread(second);
            owner.start();
            try {
                Assert.assertTrue(started.await(5, TimeUnit.SECONDS));
                waiter.start();
                Assert.assertTrue(joining.await(5, TimeUnit.SECONDS));
                owner.interrupt();
                Assert.assertNull(first.get(5, TimeUnit.SECONDS));
                release.release();
                Assert.assertEquals(7, second.get(5, TimeUnit.SECONDS).getValue());
            } finally {
                release.release();
                owner.join(5000);
                waiter.join(5000);
            }
        }
    }

    @Test
    public void preservesInterruptionWhileWaitingForGauge() {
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
            Assert.assertFalse(plugin.getConsolidatedRegistry().getGauges().containsKey("test:waiting"));
            Assert.assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            release.countDown();
        }
    }

    @Test
    public void interruptsTimedOutGaugeAndStillReadsOtherGauges() throws InterruptedException {
        useProductionGaugeDeadline();
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.gauge("slow", "Gauge", () -> {
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            interrupted.countDown();
                        }
                        return 1;
                    });
                    sink.gauge("ready", "Gauge", () -> 9);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        try {
            var gauges = plugin.getConsolidatedRegistry().getGauges();
            Assert.assertFalse(gauges.containsKey("test:slow"));
            Assert.assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            Assert.assertEquals(9, gauges.get("test:ready").getValue());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void doesNotRetryGaugeWhileItsPreviousReadIgnoresCancellation() throws InterruptedException {
        useProductionGaugeDeadline();
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        context.registerService(
                MetricSource.class,
                sink -> {
                    sink.gauge("stuck", "Gauge", () -> {
                        reads.incrementAndGet();
                        while (release.getCount() > 0) {
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                interrupted.countDown();
                            }
                        }
                        return 1;
                    });
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        try {
            Assert.assertFalse(plugin.getConsolidatedRegistry().getGauges().containsKey("test:stuck"));
            Assert.assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 4; i++) {
                var gauges = plugin.getConsolidatedRegistry().getGauges();
                Assert.assertFalse(gauges.containsKey("test:stuck"));
            }
            Assert.assertEquals(1, reads.get());
        } finally {
            release.countDown();
        }
    }

    private void useProductionGaugeDeadline() {
        plugin.deactivate();
        plugin = new MetricWebConsolePlugin(view);
    }

    @Test
    public void preservesNativeDistributionStatisticsAndTimerUnits() {
        MetricRegistry registry = new MetricRegistry();
        Histogram histogram = registry.register("sizes", new Histogram(new UniformReservoir()));
        histogram.update(3);
        histogram.update(9);
        registry.timer("latency").update(5, TimeUnit.MILLISECONDS);
        context.registerService(MetricRegistry.class, registry, new Hashtable<>(Map.of("name", "sling")));

        var parsed = new JSONParser(print(Format.JSON)).getParsed();
        Map<?, ?> histograms = (Map<?, ?>) parsed.get("histograms");
        Map<?, ?> sizes = (Map<?, ?>) histograms.get("sling:sizes");
        Assert.assertEquals(2, ((Number) sizes.get("count")).intValue());
        Assert.assertEquals(3, ((Number) sizes.get("min")).intValue());
        Assert.assertEquals(9, ((Number) sizes.get("max")).intValue());
        Assert.assertEquals(6, ((Number) sizes.get("p50")).doubleValue(), 0);
        Map<?, ?> timers = (Map<?, ?>) parsed.get("timers");
        Map<?, ?> latency = (Map<?, ?>) timers.get("sling:latency");
        Assert.assertEquals(5, ((Number) latency.get("p50")).doubleValue(), 0);
        Assert.assertEquals("milliseconds", latency.get("duration_units"));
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
