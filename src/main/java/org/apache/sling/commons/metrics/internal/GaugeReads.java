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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.codahale.metrics.Gauge;
import org.osgi.framework.ServiceReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs console gauge reads on a bounded worker pool without queuing behind blocked providers.
 * Shares in-flight reads for the same source and name, limits each caller's wait, and cancels
 * reads when no callers remain. Failed, timed-out, or rejected reads yield no gauge.
 */
final class GaugeReads implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GaugeReads.class);

    private final AtomicLong lastTimeout = new AtomicLong();
    private final AtomicLong lastSaturation = new AtomicLong();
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
        Reading value = active.compute(key, (unused, existing) -> {
            if (existing == null) {
                return candidate;
            }
            existing.waiters++;
            return existing;
        });
        boolean owner = value == candidate;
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
            warn(lastTimeout, "Timed out reading metrics console gauge {}", name);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (CancellationException e) {
            return null;
        } catch (ExecutionException e) {
            if (value.failureLogged.compareAndSet(false, true)) {
                LOG.warn("Unable to read metrics console gauge {}", name, e.getCause());
            }
        } finally {
            active.computeIfPresent(key, (unused, current) -> {
                if (current == value && --current.waiters == 0) {
                    current.cancel(true);
                }
                return current;
            });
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
            warn(lastSaturation, "No worker available to read metrics console gauge {}", key.name());
            return false;
        } finally {
            if (!submitted) {
                candidate.cancel(false);
                active.remove(key, candidate);
            }
        }
    }

    /**
     * Tracks waiters and failure logging for a shared gauge evaluation.
     * Keeps the read active until execution exits, even if cancellation completes the future earlier.
     */
    private final class Reading extends FutureTask<Object> {
        private final GaugeKey key;
        private final AtomicBoolean failureLogged = new AtomicBoolean();
        private int waiters = 1;

        private Reading(GaugeKey key, Callable<?> gauge) {
            super(gauge::call);
            this.key = key;
        }

        @Override
        public void run() {
            try {
                super.run();
            } finally {
                // Cancellation can finish the future before the provider stops.
                active.remove(key, this);
            }
        }
    }

    /** Interrupts any reads still running when the console stops. */
    @Override
    public void close() {
        executor.shutdownNow();
    }

    private static void warn(AtomicLong lastWarning, String message, String name) {
        long now = System.nanoTime();
        long last = lastWarning.get();
        if ((last == 0 || now - last >= TimeUnit.MINUTES.toNanos(1)) && lastWarning.compareAndSet(last, now)) {
            LOG.warn(message, name);
        }
    }

    private record GaugeKey(ServiceReference<?> source, String name) {}
}
