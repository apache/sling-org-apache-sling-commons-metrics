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

import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import com.codahale.metrics.Counter;
import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.Metered;
import com.codahale.metrics.Metric;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.Snapshot;
import com.codahale.metrics.Timer;
import org.apache.sling.commons.metrics.reporting.MetricSource;

/** Projects the Metrics 3 registry in this bundle's class space. */
record NativeMetricSource(String name, Metric metric, boolean needsRates) implements MetricSource {
    static void offer(MetricRegistry registry, boolean needsRates, BiConsumer<String, MetricSource> accept) {
        registry.getMetrics()
                .forEach((name, metric) -> accept.accept(name, new NativeMetricSource(name, metric, needsRates)));
    }

    /** {@inheritDoc} */
    @Override
    public void collect(MetricSource.Sink sink) {
        String type = metric.getClass().getName();
        if (metric instanceof Gauge<?> gauge) {
            sink.gauge(name, type, gauge::getValue);
        } else if (metric instanceof Counter counter) {
            sink.counter(name, type, counter.getCount());
        } else if (metric instanceof Meter meter) {
            sink.meter(name, type, meter.getCount(), rates(needsRates, meter));
        } else if (metric instanceof Histogram histogram) {
            sink.histogram(name, type, histogram.getCount(), new DistributionSnapshot(histogram.getSnapshot()));
        } else if (metric instanceof Timer timer) {
            sink.timer(
                    name,
                    type,
                    timer.getCount(),
                    rates(needsRates, timer),
                    new DistributionSnapshot(timer.getSnapshot()),
                    TimeUnit.NANOSECONDS);
        }
    }

    private static Optional<MetricSource.Rates> rates(boolean needsRates, Metered metric) {
        return needsRates
                ? Optional.of(new MetricSource.Rates(
                        metric.getMeanRate(),
                        metric.getOneMinuteRate(),
                        metric.getFiveMinuteRate(),
                        metric.getFifteenMinuteRate()))
                : Optional.empty();
    }

    private record DistributionSnapshot(Snapshot snapshot) implements MetricSource.Distribution {
        @Override
        public OptionalDouble quantile(double fraction) {
            return OptionalDouble.of(snapshot.getValue(fraction));
        }

        @Override
        public OptionalLong integralMin() {
            return OptionalLong.of(snapshot.getMin());
        }

        @Override
        public OptionalLong integralMax() {
            return OptionalLong.of(snapshot.getMax());
        }

        @Override
        public OptionalDouble min() {
            return OptionalDouble.of((double) snapshot.getMin());
        }

        @Override
        public OptionalDouble max() {
            return OptionalDouble.of((double) snapshot.getMax());
        }

        @Override
        public OptionalDouble mean() {
            return OptionalDouble.of(snapshot.getMean());
        }

        @Override
        public OptionalDouble standardDeviation() {
            return OptionalDouble.of(snapshot.getStdDev());
        }
    }
}
