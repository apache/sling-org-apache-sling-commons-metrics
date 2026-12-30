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

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.codahale.metrics.Gauge;
import org.apache.sling.commons.metrics.reporting.util.WarningCooldown;
import org.apache.sling.commons.metrics.reporting.util.WarningLimiter;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs console gauge reads on a bounded worker pool without queuing behind blocked providers.
 * Shares in-flight reads for the same source and name and limits each caller's wait
 * without interrupting the provider. Failed, timed-out, or rejected reads yield no gauge.
 */
final class GaugeReads implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GaugeReads.class);

    private final WarningCooldown timeoutWarnings = new WarningCooldown();
    private final WarningCooldown saturationWarnings = new WarningCooldown();
    private final WarningLimiter<String> failures = new WarningLimiter<>();
    private final ConcurrentMap<GaugeKey, Reading> active = new ConcurrentHashMap<>();
    private final long waitMillis;
    private final Runnable onJoin;
    private final ThreadPoolExecutor executor =
            new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "sling-metrics-console-gauge");
                thread.setDaemon(true);
                thread.setContextClassLoader(GaugeReads.class.getClassLoader());
                return thread;
            });

    GaugeReads() {
        this(100);
    }

    GaugeReads(long waitMillis) {
        this(waitMillis, () -> {});
    }

    GaugeReads(long waitMillis, Runnable onJoin) {
        this.waitMillis = waitMillis;
        this.onJoin = onJoin;
    }

    /** Captures the result, including a successful null, or returns no gauge if the read failed. */
    Gauge<Object> read(ServiceReference<?> source, String name, Callable<?> gauge) {
        GaugeKey key = new GaugeKey(source, name);
        Reading candidate = new Reading(key, gauge);
        Reading existing = active.putIfAbsent(key, candidate);
        boolean owner = existing == null;
        Reading value = owner ? candidate : existing;
        if (owner && !submit(key, candidate)) {
            return null;
        }
        try {
            if (!owner) {
                onJoin.run();
            }
            Object result = value.get(waitMillis, TimeUnit.MILLISECONDS);
            return () -> result;
        } catch (TimeoutException e) {
            warn(timeoutWarnings, "Timed out reading metrics console gauge {}", name);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (CancellationException e) {
            return null;
        } catch (ExecutionException e) {
            Object id = source.getProperty(Constants.SERVICE_ID);
            if (failures.tryAcquire(id + ":" + name, System.nanoTime()) == WarningLimiter.Decision.WARN) {
                LOG.warn("Unable to read metrics console gauge '{}' from service {}", name, id, e.getCause());
            } else {
                LOG.debug("Unable to read metrics console gauge '{}' from service {}", name, id, e.getCause());
            }
        }
        return null;
    }

    private boolean submit(GaugeKey key, Reading candidate) {
        boolean submitted = false;
        try {
            executor.execute(candidate);
            submitted = true;
            return true;
        } catch (RejectedExecutionException e) {
            warn(saturationWarnings, "No worker available to read metrics console gauge {}", key.name());
            return false;
        } finally {
            if (!submitted) {
                candidate.cancel(false);
                active.remove(key, candidate);
            }
        }
    }

    private final class Reading extends FutureTask<Object> {
        private final GaugeKey key;

        private Reading(GaugeKey key, Callable<?> gauge) {
            super(gauge::call);
            this.key = key;
        }

        @Override
        public void run() {
            try {
                super.run();
            } finally {
                active.remove(key, this);
            }
        }
    }

    /** Stops accepting gauge work without interrupting running providers. */
    @Override
    public void close() {
        executor.shutdown();
    }

    private static void warn(WarningCooldown cooldown, String message, String name) {
        if (cooldown.tryAcquire(System.nanoTime())) {
            LOG.warn(message, name);
        }
    }

    private record GaugeKey(ServiceReference<?> source, String name) {}
}
