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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Limits duplicate-metric warnings to once per name per minute using a bounded, thread-safe history.
 * Suppresses warnings for new names when the history is full and no expired entries can be removed.
 */
final class CollisionWarnings {
    private static final int MAX_NAMES = 256;
    private static final long INTERVAL = TimeUnit.MINUTES.toNanos(1);
    private final Map<String, Long> lastWarnings = new HashMap<>();

    synchronized boolean shouldWarn(String name, long now) {
        Long previous = lastWarnings.get(name);
        if (previous != null && now - previous < INTERVAL) {
            return false;
        }
        if (previous == null && lastWarnings.size() >= MAX_NAMES) {
            lastWarnings.values().removeIf(timestamp -> now - timestamp >= INTERVAL);
            if (lastWarnings.size() >= MAX_NAMES) {
                return false;
            }
        }
        lastWarnings.put(name, now);
        return true;
    }
}
