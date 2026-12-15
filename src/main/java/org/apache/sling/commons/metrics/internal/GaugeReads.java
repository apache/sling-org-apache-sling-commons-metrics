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
import java.util.concurrent.atomic.AtomicLong;

import org.osgi.framework.ServiceReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bounds console gauge reads without queuing work behind blocked providers. */
final class GaugeReads implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GaugeReads.class);

    private final AtomicLong lastTimeout = new AtomicLong();
    private final AtomicLong lastSaturation = new AtomicLong();
    private final ConcurrentMap<GaugeKey, FutureTask<Object>> active = new ConcurrentHashMap<>();
    private final long waitMillis;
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
        this.waitMillis = waitMillis;
    }

    /** Returns null if this gauge cannot provide a reading within the caller's wait. */
    Object read(ServiceReference<?> source, String name, Callable<?> gauge) {
        GaugeKey key = new GaugeKey(source, name);
        FutureTask<Object> candidate = new FutureTask<>(gauge::call) {
            @Override
            public void run() {
                try {
                    super.run();
                } finally {
                    // Cancellation can finish the future before the provider stops.
                    active.remove(key, this);
                }
            }
        };
        FutureTask<Object> existing = active.putIfAbsent(key, candidate);
        FutureTask<Object> value = existing == null ? candidate : existing;
        if (existing == null && !submit(key, candidate)) {
            return null;
        }
        try {
            return value.get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (existing == null) {
                value.cancel(true);
                warn(lastTimeout, "Timed out reading metrics console gauge {}", name);
            }
        } catch (InterruptedException e) {
            if (existing == null) {
                value.cancel(true);
            }
            Thread.currentThread().interrupt();
        } catch (CancellationException e) {
            return null;
        } catch (ExecutionException e) {
            if (existing == null) {
                LOG.warn("Unable to read metrics console gauge {}", name, e.getCause());
            }
        }
        return null;
    }

    private boolean submit(GaugeKey key, FutureTask<Object> candidate) {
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
