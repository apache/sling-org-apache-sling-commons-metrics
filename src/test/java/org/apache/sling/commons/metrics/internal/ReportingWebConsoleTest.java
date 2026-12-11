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
import java.util.Hashtable;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.codahale.metrics.MetricRegistry;
import org.apache.felix.inventory.Format;
import org.apache.felix.utils.json.JSONParser;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.testing.mock.osgi.MockOsgi;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceRegistration;

/** Tests reporting services in {@link MetricWebConsolePlugin}. */
public class ReportingWebConsoleTest {
    private final BundleContext context = MockOsgi.newBundleContext();
    private final MetricWebConsolePlugin plugin = new MetricWebConsolePlugin(context);

    @After
    public void tearDown() {
        MockOsgi.deactivate(plugin, context, Map.of());
        MockOsgi.shutdown(context);
    }

    @Test
    public void reportsMixedSourcesAndRemovesOnlyTheUnregisteredSource() {
        register("sling", 3, 10);
        register("oak", 3, 20);
        ServiceRegistration<MetricSource> oak = register("oak", 4, 30);
        ServiceRegistration<MetricSource> other = register("other", 4, 40);

        Assert.assertEquals(
                30,
                plugin.getConsolidatedRegistry().getCounters().get("oak:count").getCount());
        Assert.assertTrue(print(Format.TEXT).contains("other:count"));
        Assert.assertEquals(
                3, ((Map<?, ?>) new JSONParser(print(Format.JSON)).getParsed().get("counters")).size());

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
    public void preservesUnnamedNativeMetricNamesWithoutDuplicates() {
        MetricRegistry registry = new MetricRegistry();
        registry.counter("native").inc(11);
        var nativeRegistration = context.registerService(MetricRegistry.class, registry, null);
        Object id = nativeRegistration.getReference().getProperty(Constants.SERVICE_ID);
        context.registerService(
                MetricSource.class,
                sink -> sink.counter("native", "Counter", 11),
                new Hashtable<>(Map.of(MetricSource.NAME, "registry-" + id, MetricSource.ORIGINAL_SERVICE_ID, id)));

        Assert.assertEquals(1, plugin.getConsolidatedRegistry().getCounters().size());
        Assert.assertTrue(print(Format.JSON).contains("\"native\""));
        Assert.assertFalse(print(Format.JSON).contains("registry-" + id));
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
                            new TestDistribution(exact, exact, OptionalLong.of(exact), quantileReads));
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
        Assert.assertTrue(text.contains("min = 0.25"));
        Assert.assertTrue(text.contains("max = 0.75"));
        Assert.assertTrue(text.contains(Long.toString(exact)));
    }

    @Test
    public void interruptsTimedOutGaugeAndStillReadsOtherGauges() throws InterruptedException {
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
            Assert.assertNull(gauges.get("test:slow").getValue());
            Assert.assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            Assert.assertEquals(9, gauges.get("test:ready").getValue());
        } finally {
            release.countDown();
        }
    }

    @Test
    public void doesNotRetryGaugeWhileItsPreviousReadIgnoresCancellation() throws InterruptedException {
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
                    sink.gauge("ready", "Gauge", () -> 9);
                },
                new Hashtable<>(Map.of(MetricSource.NAME, "test")));
        try {
            Assert.assertNull(plugin.getConsolidatedRegistry()
                    .getGauges()
                    .get("test:stuck")
                    .getValue());
            Assert.assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 4; i++) {
                var gauges = plugin.getConsolidatedRegistry().getGauges();
                Assert.assertNull(gauges.get("test:stuck").getValue());
                Assert.assertEquals(9, gauges.get("test:ready").getValue());
            }
            Assert.assertEquals(1, reads.get());
        } finally {
            release.countDown();
        }
    }

    private ServiceRegistration<MetricSource> register(String name, int ranking, long count) {
        return context.registerService(
                MetricSource.class,
                sink -> sink.counter("count", "Counter", count),
                new Hashtable<>(Map.of(MetricSource.NAME, name, Constants.SERVICE_RANKING, ranking)));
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
}
