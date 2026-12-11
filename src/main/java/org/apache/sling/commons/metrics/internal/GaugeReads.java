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

import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.osgi.framework.ServiceReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bounds console gauge reads without queuing work behind blocked providers. */
final class GaugeReads implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GaugeReads.class);

    private final AtomicLong lastTimeout = new AtomicLong();
    private final AtomicLong lastSaturation = new AtomicLong();
    private final Set<GaugeKey> active = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor executor =
            new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "sling-metrics-console-gauge");
                thread.setDaemon(true);
                return thread;
            });

    /** Returns null if this gauge cannot provide a reading within the caller's wait. */
    Object read(ServiceReference<MetricSource> source, String name, Callable<?> gauge) {
        GaugeKey key = new GaugeKey(source, name);
        if (!active.add(key)) {
            return null;
        }
        FutureTask<Object> value = new FutureTask<>(gauge::call) {
            @Override
            public void run() {
                try {
                    super.run();
                } finally {
                    // Cancellation can finish the future before the provider stops.
                    active.remove(key);
                }
            }
        };
        try {
            executor.execute(value);
        } catch (RejectedExecutionException e) {
            active.remove(key);
            warn(lastSaturation, "No worker available to read metrics console gauge {}", name);
            return null;
        }
        try {
            return value.get(100, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            value.cancel(true);
            warn(lastTimeout, "Timed out reading metrics console gauge {}", name);
        } catch (InterruptedException e) {
            value.cancel(true);
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            LOG.warn("Unable to read metrics console gauge {}", name, e.getCause());
        }
        return null;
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

    private record GaugeKey(ServiceReference<MetricSource> source, String name) {}
}
