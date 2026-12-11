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
package org.apache.sling.commons.metrics.reporting;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import org.osgi.annotation.versioning.ConsumerType;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;

/**
 * Read-only view of one metric source. Register each source as an OSGi service
 * with its logical registry name as the {@value #NAME} property.
 */
@ConsumerType
public interface MetricSource {

    /** Logical registry name shared across reporting backends. */
    String NAME = "name";
    /** Optional priority compared before OSGi service ranking. */
    String PRIORITY = "metric.source.priority";
    /** ID of the native service represented by an adapter. */
    String ORIGINAL_SERVICE_ID = "metric.source.original.service.id";

    /**
     * Orders reporting services by source priority, then by native OSGi service precedence.
     * @param first first reporting registration
     * @param second second reporting registration
     * @return negative if the first service is preferred, positive if the second is preferred
     */
    static int comparePreference(ServiceReference<MetricSource> first, ServiceReference<MetricSource> second) {
        int priority = Integer.compare(integerProperty(second, PRIORITY), integerProperty(first, PRIORITY));
        if (priority != 0) {
            return priority;
        }
        int rank = Integer.compare(
                integerProperty(second, Constants.SERVICE_RANKING), integerProperty(first, Constants.SERVICE_RANKING));
        if (rank != 0) {
            return rank;
        }
        int id = Long.compare(originalId(first), originalId(second));
        return id == 0 ? second.compareTo(first) : id;
    }

    private static int integerProperty(ServiceReference<MetricSource> reference, String key) {
        Object value = reference.getProperty(key);
        return value instanceof Integer number ? number : 0;
    }

    private static long originalId(ServiceReference<MetricSource> reference) {
        Object value = reference.getProperty(ORIGINAL_SERVICE_ID);
        return value instanceof Long id ? id : (Long) reference.getProperty(Constants.SERVICE_ID);
    }

    /**
     * Enumerates metrics using their original names, without a registry prefix.
     * @param sink receiver for this collection; must not be retained
     */
    void collect(Sink sink);

    /**
     * A backend-neutral recipient of metric measurements.
     */
    @ConsumerType
    interface Sink {
        /** @return whether the reader needs event rates in addition to counts */
        default boolean needsRates() {
            return true;
        }

        /**
         * Receives a gauge. The reader decides when and how long to wait for the value.
         * @param name original metric name
         * @param type diagnostic description of the source instrument
         * @param value deferred scalar read; use bounded work and handle interruption safely
         */
        void gauge(String name, String type, Callable<?> value);

        /**
         * Receives the current value of a counter.
         * @param name original metric name
         * @param type diagnostic description of the source instrument
         * @param count current value
         */
        void counter(String name, String type, long count);

        /**
         * Receives an event count and any available event rates.
         * @param name original metric name
         * @param type diagnostic description of the source instrument
         * @param count total number of events
         * @param rates available rates in events per second
         */
        void meter(String name, String type, long count, Optional<Rates> rates);

        /**
         * Receives a distribution of non-time measurements.
         * @param name original metric name
         * @param type diagnostic description of the source instrument
         * @param count total number of observations
         * @param distribution available bucket and snapshot statistics
         */
        void histogram(String name, String type, long count, Distribution distribution);

        /**
         * Receives a timed distribution and any available event rates.
         * @param name original metric name
         * @param type diagnostic description of the source instrument
         * @param count total number of observations
         * @param rates available rates in events per second
         * @param distribution available bucket and snapshot statistics
         * @param unit unit of the duration measurements
         */
        void timer(
                String name, String type, long count, Optional<Rates> rates, Distribution distribution, TimeUnit unit);
    }

    /** Mean rate and moving averages, expressed as events per second. */
    final class Rates {
        private final double mean;
        private final double oneMinute;
        private final double fiveMinutes;
        private final double fifteenMinutes;

        /** Captures the overall mean and the 1-, 5-, and 15-minute rates in events per second. */
        public Rates(double mean, double oneMinute, double fiveMinutes, double fifteenMinutes) {
            this.mean = mean;
            this.oneMinute = oneMinute;
            this.fiveMinutes = fiveMinutes;
            this.fifteenMinutes = fifteenMinutes;
        }

        /** @return overall mean rate */
        public double mean() {
            return mean;
        }

        /** @return one-minute moving average */
        public double oneMinute() {
            return oneMinute;
        }

        /** @return five-minute moving average */
        public double fiveMinutes() {
            return fiveMinutes;
        }

        /** @return fifteen-minute moving average */
        public double fifteenMinutes() {
            return fifteenMinutes;
        }
    }

    /** Cumulative count for measurements at or below an upper bound. */
    final class Bucket {
        private final double upperBound;
        private final long count;

        /** Captures one cumulative histogram bucket, including the upper bound. */
        public Bucket(double upperBound, long count) {
            this.upperBound = upperBound;
            this.count = count;
        }

        /** @return the inclusive upper bound */
        public double upperBound() {
            return upperBound;
        }

        /** @return the number of observations at or below the bound */
        public long count() {
            return count;
        }
    }

    /** Cumulative buckets and sum from the instrument, not estimates from a snapshot. */
    final class Buckets {
        private final List<Bucket> values;
        private final double sum;
        private final TimeUnit unit;

        /**
         * Captures buckets in the distribution's own unit.
         * @param values ordered cumulative buckets; copied on construction
         * @param sum total of all observations
         */
        public Buckets(List<Bucket> values, double sum) {
            this(values, sum, null);
        }

        /**
         * Captures buckets with an optional duration unit override.
         * @param values ordered cumulative buckets
         * @param sum total of all observed durations
         * @param unit the unit of the bucket bounds and sum, or null to use the snapshot's unit
         */
        public Buckets(List<Bucket> values, double sum, TimeUnit unit) {
            this.values = List.copyOf(values);
            this.sum = sum;
            this.unit = unit;
        }

        /** @return cumulative buckets ordered by their upper bound */
        public List<Bucket> values() {
            return values;
        }

        /** @return sum of all observations in the same unit as the bucket bounds */
        public double sum() {
            return sum;
        }

        /** @return an explicit unit for the bucket bounds and sum, if different from the snapshot */
        public Optional<TimeUnit> unit() {
            return Optional.ofNullable(unit);
        }
    }

    /** Optional statistics from a single captured distribution. */
    @ConsumerType
    interface Distribution {
        /** @return instrument-supplied buckets and sum, if available */
        default Optional<Buckets> buckets() {
            return Optional.empty();
        }

        /**
         * Reads a percentile from the captured observations.
         * @param fraction percentile expressed as a fraction in [0, 1]
         * @return the percentile, if available
         */
        OptionalDouble quantile(double fraction);

        /** @return the smallest observation, if available */
        OptionalDouble min();

        /** @return the largest observation, if available */
        OptionalDouble max();

        /** @return the exact integral minimum when the instrument records integers */
        default OptionalLong integralMin() {
            return OptionalLong.empty();
        }

        /** @return the exact integral maximum when the instrument records integers */
        default OptionalLong integralMax() {
            return OptionalLong.empty();
        }

        /** @return the mean, if available */
        OptionalDouble mean();

        /** @return the standard deviation, if available */
        OptionalDouble standardDeviation();
    }
}
