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
package org.apache.sling.commons.metrics.reporting.util;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Limits warnings to once per key per minute using a bounded, thread-safe history.
 * Reports when the history is full and no expired entries can be removed, so callers
 * can choose how to report additional failures.
 *
 * @param <K> key type with stable equality and hash code while tracked
 */
public final class WarningLimiter<K> {
    private static final int MAX_KEYS = 256;
    private static final long INTERVAL = TimeUnit.MINUTES.toNanos(1);
    private final ConcurrentMap<K, Long> lastWarnings = new ConcurrentHashMap<>();

    /**
     * Reserves the next warning for an instrument or other diagnostic key.
     *
     * @param key identifier scoped to this limiter
     * @param now monotonic time in nanoseconds from {@link System#nanoTime()} or an equivalent clock
     * @return whether the warning was reserved, suppressed as a repeat, or blocked by the 256-key limit
     * @throws IllegalArgumentException if the key is null
     */
    public Decision tryAcquire(K key, long now) {
        if (key == null) {
            throw new IllegalArgumentException("Warning key must not be null");
        }
        if (isRecent(lastWarnings.get(key), now)) {
            return Decision.REPEAT;
        }
        synchronized (lastWarnings) {
            Long previous = lastWarnings.get(key);
            if (isRecent(previous, now)) {
                return Decision.REPEAT;
            }
            if (previous == null && lastWarnings.size() >= MAX_KEYS) {
                lastWarnings.values().removeIf(timestamp -> !isRecent(timestamp, now));
                if (lastWarnings.size() >= MAX_KEYS) {
                    return Decision.AT_CAPACITY;
                }
            }
            lastWarnings.put(key, now);
            return Decision.WARN;
        }
    }

    private static boolean isRecent(Long previous, long now) {
        return previous != null && now - previous < INTERVAL;
    }

    /** Result of attempting to reserve a warning. */
    public enum Decision {
        /** The caller can log a warning for the key. */
        WARN,
        /** A warning for the key was already reserved in the interval. */
        REPEAT,
        /** The key is not tracked because the history is full. */
        AT_CAPACITY
    }
}
