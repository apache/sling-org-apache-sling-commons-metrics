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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Allows at most one warning reservation per minute for a single diagnostic category. */
public final class WarningCooldown {
    private static final long INTERVAL = TimeUnit.MINUTES.toNanos(1);

    private final AtomicReference<Long> lastWarning = new AtomicReference<>();

    /**
     * Reserves the next warning without blocking concurrent callers.
     *
     * @param now monotonic time in nanoseconds from {@link System#nanoTime()} or an equivalent clock
     * @return whether the warning was reserved
     */
    public boolean tryAcquire(long now) {
        Long previous = lastWarning.get();
        return (previous == null || now - previous >= INTERVAL) && lastWarning.compareAndSet(previous, now);
    }
}
