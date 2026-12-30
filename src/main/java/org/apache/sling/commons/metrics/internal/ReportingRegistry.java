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

import java.io.OutputStream;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.Snapshot;
import com.codahale.metrics.Timer;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricSource.Distribution;
import org.apache.sling.commons.metrics.reporting.MetricSource.Rates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Adapts neutral values to the console's existing renderers; never publishes a registry service. */
final class ReportingRegistry implements MetricSource.Sink {
    private static final Logger LOG = LoggerFactory.getLogger(ReportingRegistry.class);

    private final String prefix;
    private final MetricRegistry output;
    private final BiFunction<String, Callable<?>, Gauge<?>> gaugeReader;

    ReportingRegistry(String prefix, MetricRegistry output, BiFunction<String, Callable<?>, Gauge<?>> gaugeReader) {
        this.prefix = prefix;
        this.output = output;
        this.gaugeReader = gaugeReader;
    }

    /** Registers a gauge only when this reader can use it. */
    @Override
    public void gauge(String name, String type, Callable<?> value) {
        String qualified = prefix + name;
        Gauge<?> gauge = gaugeReader.apply(qualified, value);
        if (gauge != null) {
            output.register(qualified, gauge);
        }
    }

    /** Captures the current count for this rendering. */
    @Override
    public void counter(String name, String type, long count) {
        output.counter(prefix + name).inc(count);
    }

    /** Preserves the observed rates rather than recomputing them at rendering time. */
    @Override
    public void meter(String name, String type, long count, Optional<Rates> rates) {
        if (rates.filter(ReportingRegistry::finiteRates).isEmpty()) {
            LOG.debug("Missing or non-finite rates for {}{}", prefix, name);
            return;
        }
        output.register(prefix + name, capturedMeter(count, rates.get()));
    }

    /** Captures supported snapshot statistics in the instrument's original unit. */
    @Override
    public void histogram(String name, String type, long count, Distribution distribution) {
        Snapshot snapshot = snapshot(name, distribution, 1);
        if (snapshot != null) {
            output.register(prefix + name, new ReportingHistogram(count, snapshot));
        }
    }

    /** Normalizes duration to nanoseconds, as expected by the existing renderers. */
    @Override
    public void timer(
            String name, String type, long count, Optional<Rates> rates, Distribution distribution, TimeUnit unit) {
        Snapshot snapshot = snapshot(name, distribution, (double) unit.toNanos(1));
        if (snapshot == null || rates.filter(ReportingRegistry::finiteRates).isEmpty()) {
            LOG.debug("Incomplete timer statistics for {}{}", prefix, name);
            return;
        }
        Meter meter = capturedMeter(count, rates.get());
        output.register(prefix + name, new Timer(null) {
            @Override
            public long getCount() {
                return meter.getCount();
            }

            @Override
            public double getMeanRate() {
                return meter.getMeanRate();
            }

            @Override
            public double getOneMinuteRate() {
                return meter.getOneMinuteRate();
            }

            @Override
            public double getFiveMinuteRate() {
                return meter.getFiveMinuteRate();
            }

            @Override
            public double getFifteenMinuteRate() {
                return meter.getFifteenMinuteRate();
            }

            @Override
            public Snapshot getSnapshot() {
                return snapshot;
            }
        });
    }

    private static Meter capturedMeter(long count, Rates reading) {
        return new Meter() {
            @Override
            public long getCount() {
                return count;
            }

            @Override
            public double getMeanRate() {
                return reading.mean();
            }

            @Override
            public double getOneMinuteRate() {
                return reading.oneMinute();
            }

            @Override
            public double getFiveMinuteRate() {
                return reading.fiveMinutes();
            }

            @Override
            public double getFifteenMinuteRate() {
                return reading.fifteenMinutes();
            }
        };
    }

    private static boolean finiteRates(Rates rates) {
        return Double.isFinite(rates.mean())
                && Double.isFinite(rates.oneMinute())
                && Double.isFinite(rates.fiveMinutes())
                && Double.isFinite(rates.fifteenMinutes());
    }

    private Snapshot snapshot(String name, Distribution distribution, double factor) {
        double[] values = new double[ReportingSnapshot.FRACTIONS.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = distribution.quantile(ReportingSnapshot.FRACTIONS[i]).orElse(Double.NaN) * factor;
            if (!Double.isFinite(values[i])) {
                LOG.debug("Missing or non-finite snapshot percentile for {}{}", prefix, name);
                return null;
            }
        }
        Number min = extremum(distribution.integralMin(), distribution::min, factor);
        Number max = extremum(distribution.integralMax(), distribution::max, factor);
        double mean = distribution.mean().orElse(Double.NaN) * factor;
        double deviation = distribution.standardDeviation().orElse(Double.NaN) * factor;
        if (min == null || max == null || !Double.isFinite(mean) || !Double.isFinite(deviation)) {
            LOG.debug("Incomplete snapshot for {}{}", prefix, name);
            return null;
        }
        return new ReportingSnapshot(values, min, max, mean, deviation);
    }

    private static Number extremum(OptionalLong integral, Supplier<OptionalDouble> decimal, double factor) {
        if (integral.isPresent()) {
            if (factor == 1) {
                return integral.getAsLong();
            }
            return integral.getAsLong() * factor;
        }
        OptionalDouble reading = decimal.get();
        if (reading.isEmpty()) {
            return null;
        }
        double value = reading.getAsDouble() * factor;
        return Double.isFinite(value) ? value : null;
    }

    /** Retains the captured precision instead of narrowing to a Dropwizard long. */
    static Number minimum(Snapshot snapshot) {
        return snapshot instanceof ReportingSnapshot reporting ? reporting.min : Long.valueOf(snapshot.getMin());
    }

    /** Retains the captured precision instead of narrowing to a Dropwizard long. */
    static Number maximum(Snapshot snapshot) {
        return snapshot instanceof ReportingSnapshot reporting ? reporting.max : Long.valueOf(snapshot.getMax());
    }

    /** Identifies histograms that the native text reporter would round. */
    static boolean hasFractionalExtrema(Histogram histogram) {
        return histogram instanceof ReportingHistogram captured
                && (minimum(captured.snapshot) instanceof Double || maximum(captured.snapshot) instanceof Double);
    }

    /**
     * Exposes a captured count and snapshot to Dropwizard renderers without maintaining a reservoir.
     */
    private static final class ReportingHistogram extends Histogram {
        private final long count;
        private final Snapshot snapshot;

        ReportingHistogram(long count, Snapshot snapshot) {
            super(null);
            this.count = count;
            this.snapshot = snapshot;
        }

        @Override
        public long getCount() {
            return count;
        }

        @Override
        public Snapshot getSnapshot() {
            return snapshot;
        }
    }

    /**
     * Exposes captured percentiles and summary statistics as a Dropwizard snapshot.
     * Preserves integral or fractional extrema internally; raw observations, reservoir size,
     * and uncaptured percentiles are unsupported.
     */
    private static final class ReportingSnapshot extends Snapshot {
        private static final double[] FRACTIONS = {0.5, 0.75, 0.95, 0.98, 0.99, 0.999};
        private final double[] values;
        private final Number min;
        private final Number max;
        private final double mean;
        private final double deviation;

        ReportingSnapshot(double[] values, Number min, Number max, double mean, double deviation) {
            this.values = values;
            this.min = min;
            this.max = max;
            this.mean = mean;
            this.deviation = deviation;
        }

        @Override
        public double getValue(double fraction) {
            for (int i = 0; i < FRACTIONS.length; i++) {
                if (FRACTIONS[i] == fraction) {
                    return values[i];
                }
            }
            throw new IllegalArgumentException("Percentile was not captured: " + fraction);
        }

        @Override
        public long getMax() {
            return max.longValue();
        }

        @Override
        public double getMean() {
            return mean;
        }

        @Override
        public long getMin() {
            return min.longValue();
        }

        @Override
        public double getStdDev() {
            return deviation;
        }

        @Override
        public long[] getValues() {
            throw new UnsupportedOperationException("Reporting snapshots do not expose raw observations");
        }

        @Override
        public int size() {
            throw new UnsupportedOperationException("Reporting snapshots do not expose reservoir size");
        }

        @Override
        public void dump(OutputStream stream) {
            throw new UnsupportedOperationException("Reporting snapshots do not expose raw observations");
        }
    }
}
