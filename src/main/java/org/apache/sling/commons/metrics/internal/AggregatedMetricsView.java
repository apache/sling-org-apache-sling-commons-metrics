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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import com.codahale.metrics.MetricRegistry;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricsView;
import org.apache.sling.commons.metrics.reporting.util.WarningLimiter;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.util.tracker.ServiceTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component(service = MetricsView.class)
public final class AggregatedMetricsView implements MetricsView {

    private static final Comparator<ServiceReference<MetricSource>> SOURCE_PREFERENCE =
            Comparator.<ServiceReference<MetricSource>>comparingInt(
                            reference -> integerProperty(reference, MetricSource.PRIORITY))
                    .thenComparingInt(reference -> integerProperty(reference, Constants.SERVICE_RANKING))
                    .reversed()
                    .thenComparingLong(AggregatedMetricsView::originalId)
                    .thenComparing(Comparator.reverseOrder());

    private static final Logger LOG = LoggerFactory.getLogger(AggregatedMetricsView.class);
    private final RankedServices<MetricRegistry> registries;
    private final RankedServices<MetricSource> sources;
    private final WarningLimiter<String> collisionWarnings = new WarningLimiter<>();
    private final WarningLimiter<String> sourceFailures = new WarningLimiter<>();
    private final WarningLimiter<String> renderFailures = new WarningLimiter<>();

    /**
     * Tracks native registries and adapter services in the reporting bundle's class space.
     * @param context reporting bundle context
     * @throws IllegalArgumentException if the context is null
     */
    @Activate
    public AggregatedMetricsView(BundleContext context) {
        if (context == null) {
            throw new IllegalArgumentException("Reporting bundle context must not be null");
        }
        registries = new RankedServices<>(context, MetricRegistry.class, Comparator.reverseOrder());
        sources = new RankedServices<>(context, MetricSource.class, AggregatedMetricsView::comparePreference);
        try {
            registries.open();
            sources.open();
        } catch (RuntimeException | LinkageError failure) {
            try {
                deactivate();
            } catch (RuntimeException | LinkageError cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /** {@inheritDoc} */
    @Override
    public void collect(Reader reader) {
        if (reader == null) {
            throw new IllegalArgumentException("Metrics reader must not be null");
        }
        List<Map.Entry<ServiceReference<MetricRegistry>, MetricRegistry>> nativeRegistries =
                reader.includesNativeRegistries() ? registries.snapshot.get() : List.of();
        Map<Long, String> nativeNamesById = new HashMap<>();
        nativeRegistries.forEach(entry -> {
            var reference = entry.getKey();
            nativeNamesById.put(serviceId(reference), registryName(reference));
        });

        Map<RegistryKey, Set<String>> accepted = new HashMap<>();
        for (var entry : sources.snapshot.get()) {
            ServiceReference<MetricSource> reference = entry.getKey();
            String originalName = nativeNamesById.get(reference.getProperty(MetricSource.ORIGINAL_SERVICE_ID));
            String name = originalName != null ? originalName : registryName(reference);
            if (originalName == null && name.isEmpty()) {
                LOG.debug("Ignoring metric source without a logical name: {}", reference);
                continue;
            }
            offer(reader, accepted, name, reference, entry.getValue());
        }
        Map<RegistryKey, Set<String>> acceptedNative = new HashMap<>();
        for (var entry : nativeRegistries) {
            var reference = entry.getKey();
            String name = registryName(reference);
            RegistryKey key = registryKey(name, reference);
            Set<String> claimed = accepted.computeIfAbsent(key, unused -> new HashSet<>());
            Set<String> nativeNames = acceptedNative.computeIfAbsent(key, unused -> new HashSet<>());
            NativeMetricSource.offer(entry.getValue(), reader.needsRates(), (instrument, reading) -> {
                if (nativeNames.contains(instrument)) {
                    warnCollision(name + ":" + instrument);
                } else if (offerReading(reader, claimed, name, reference, instrument, reading)) {
                    nativeNames.add(instrument);
                }
            });
        }
    }

    @Deactivate
    void deactivate() {
        try {
            sources.close();
        } finally {
            registries.close();
        }
    }

    // private helper methods.

    private void warnCollision(String qualified) {
        if (collisionWarnings.tryAcquire(qualified, System.nanoTime()) == WarningLimiter.Decision.WARN) {
            LOG.warn("Duplicate Metric name found {}", qualified);
        } else {
            LOG.debug("Duplicate Metric name found {}", qualified);
        }
    }

    private void offer(
            Reader reader,
            Map<RegistryKey, Set<String>> accepted,
            String registry,
            ServiceReference<?> reference,
            MetricSource source) {
        Set<String> names = accepted.computeIfAbsent(registryKey(registry, reference), unused -> new HashSet<>());
        Batch batch = new Batch(reader.needsRates());
        try {
            source.collect(batch);
        } catch (RuntimeException | LinkageError e) {
            long id = serviceId(reference);
            if (sourceFailures.tryAcquire(Long.toString(id), System.nanoTime()) == WarningLimiter.Decision.WARN) {
                LOG.warn("Unable to collect metric source '{}' (service {})", registry, id, e);
            } else {
                LOG.debug("Unable to collect metric source '{}' (service {})", registry, id, e);
            }
            return;
        }
        // Publish only after the source has completed, so failed sources cannot claim a metric.
        batch.readings.forEach((name, reading) -> offerReading(reader, names, registry, reference, name, reading));
    }

    private boolean offerReading(
            Reader reader,
            Set<String> accepted,
            String registry,
            ServiceReference<?> reference,
            String name,
            MetricSource reading) {
        if (accepted.contains(name)) {
            return false;
        }
        try {
            if (reader.accept(registry, reference, name, reading)) {
                accepted.add(name);
                return true;
            }
        } catch (RuntimeException | LinkageError e) {
            long id = serviceId(reference);
            if (renderFailures.tryAcquire(id + ":" + name, System.nanoTime()) == WarningLimiter.Decision.WARN) {
                LOG.warn("Unable to render metric '{}' from service {}", name, id, e);
            } else {
                LOG.debug("Unable to render metric '{}' from service {}", name, id, e);
            }
        }
        return false;
    }

    private static String registryName(ServiceReference<?> reference) {
        return reference.getProperty(MetricSource.NAME) instanceof String name && !name.isBlank() ? name : "";
    }

    private static long serviceId(ServiceReference<?> reference) {
        return (Long) reference.getProperty(Constants.SERVICE_ID);
    }

    private static int comparePreference(ServiceReference<MetricSource> first, ServiceReference<MetricSource> second) {
        return SOURCE_PREFERENCE.compare(first, second);
    }

    private static int integerProperty(ServiceReference<?> reference, String key) {
        return reference.getProperty(key) instanceof Integer number ? number : 0;
    }

    private static long originalId(ServiceReference<?> reference) {
        return reference.getProperty(MetricSource.ORIGINAL_SERVICE_ID) instanceof Long id ? id : serviceId(reference);
    }

    private record RegistryKey(String name, long unnamedId) {}

    private static RegistryKey registryKey(String registry, ServiceReference<?> reference) {
        return new RegistryKey(registry, registry.isEmpty() ? originalId(reference) : 0L);
    }

    // helper private classes

    /**
     * Tracks OSGi services and atomically publishes immutable snapshots ordered by the supplied preference.
     *
     * @param <T> tracked service type
     */
    private static final class RankedServices<T> extends ServiceTracker<T, T> {
        private final AtomicReference<List<Map.Entry<ServiceReference<T>, T>>> snapshot =
                new AtomicReference<>(List.of());
        private final Comparator<ServiceReference<T>> preference;

        private RankedServices(BundleContext context, Class<T> type, Comparator<ServiceReference<T>> preference) {
            super(context, type, null);
            this.preference = preference;
        }

        @Override
        public T addingService(ServiceReference<T> reference) {
            T service = super.addingService(reference);
            if (service != null) {
                update(reference, previous -> service);
            }
            return service;
        }

        @Override
        public void modifiedService(ServiceReference<T> reference, T service) {
            update(reference, previous -> previous);
        }

        @Override
        public void removedService(ServiceReference<T> reference, T service) {
            update(reference, previous -> null);
            super.removedService(reference, service);
        }

        private void update(ServiceReference<T> reference, UnaryOperator<T> replacement) {
            snapshot.updateAndGet(previous -> {
                var next = new ArrayList<>(previous);
                T current = null;
                for (int i = 0; i < next.size(); i++) {
                    if (next.get(i).getKey().equals(reference)) {
                        current = next.remove(i).getValue();
                        break;
                    }
                }
                T service = replacement.apply(current);
                if (service != null) {
                    next.add(Map.entry(reference, service));
                }
                next.sort(Map.Entry.comparingByKey(preference));
                return List.copyOf(next);
            });
        }
    }

    /**
     * Buffers the first reading for each metric name so failed source collections can be discarded
     * without publishing partial results or claiming metric names.
     */
    private static final class Batch implements MetricSource.Sink {
        private final Map<String, MetricSource> readings = new LinkedHashMap<>();
        private final boolean rates;

        private Batch(boolean rates) {
            this.rates = rates;
        }

        @Override
        public boolean needsRates() {
            return rates;
        }

        @Override
        public void gauge(String name, String type, Callable<?> value) {
            readings.putIfAbsent(name, sink -> sink.gauge(name, type, value));
        }

        @Override
        public void counter(String name, String type, long count) {
            readings.putIfAbsent(name, sink -> sink.counter(name, type, count));
        }

        @Override
        public void meter(String name, String type, long count, Optional<MetricSource.Rates> rates) {
            readings.putIfAbsent(name, sink -> sink.meter(name, type, count, rates));
        }

        @Override
        public void histogram(String name, String type, long count, MetricSource.Distribution distribution) {
            readings.putIfAbsent(name, sink -> sink.histogram(name, type, count, distribution));
        }

        @Override
        public void timer(
                String name,
                String type,
                long count,
                Optional<MetricSource.Rates> rates,
                MetricSource.Distribution distribution,
                TimeUnit unit) {
            readings.putIfAbsent(name, sink -> sink.timer(name, type, count, rates, distribution, unit));
        }
    }
}
