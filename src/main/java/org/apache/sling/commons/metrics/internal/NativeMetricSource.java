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
import java.util.Set;
import java.util.concurrent.TimeUnit;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Projects the Metrics 3 registry in this bundle's class space. */
record NativeMetricSource(MetricRegistry registry, Set<String> claimed) implements MetricSource {
    private static final Logger LOG = LoggerFactory.getLogger(NativeMetricSource.class);

    /** {@inheritDoc} */
    @Override
    public void collect(Sink sink) {
        registry.getMetrics().forEach((name, metric) -> {
            if (claimed.contains(name)) {
                return;
            }
            try {
                emit(sink, name, metric);
            } catch (RuntimeException | LinkageError e) {
                LOG.warn("Unable to collect native instrument {}", name, e);
            }
        });
    }

    private static void emit(Sink sink, String name, Metric metric) {
        String type = metric.getClass().getName();
        if (metric instanceof Gauge<?> gauge) {
            sink.gauge(name, type, gauge::getValue);
        } else if (metric instanceof Counter counter) {
            sink.counter(name, type, counter.getCount());
        } else if (metric instanceof Meter meter) {
            sink.meter(name, type, meter.getCount(), rates(sink, meter));
        } else if (metric instanceof Histogram histogram) {
            sink.histogram(name, type, histogram.getCount(), new DistributionSnapshot(histogram.getSnapshot()));
        } else if (metric instanceof Timer timer) {
            sink.timer(
                    name,
                    type,
                    timer.getCount(),
                    rates(sink, timer),
                    new DistributionSnapshot(timer.getSnapshot()),
                    TimeUnit.NANOSECONDS);
        }
    }

    private static Optional<Rates> rates(Sink sink, Metered metric) {
        return sink.needsRates()
                ? Optional.of(new Rates(
                        metric.getMeanRate(),
                        metric.getOneMinuteRate(),
                        metric.getFiveMinuteRate(),
                        metric.getFifteenMinuteRate()))
                : Optional.empty();
    }

    private record DistributionSnapshot(Snapshot snapshot) implements Distribution {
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
            return OptionalDouble.of(snapshot.getMin());
        }

        @Override
        public OptionalDouble max() {
            return OptionalDouble.of(snapshot.getMax());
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
