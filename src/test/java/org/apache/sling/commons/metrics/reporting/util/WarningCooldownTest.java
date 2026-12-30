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

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.Assert;
import org.junit.Test;

/** Tests warning expiry and concurrent reservation in {@link WarningCooldown}. */
public class WarningCooldownTest {
    /** Zero is a valid timestamp, not a marker for an unused cooldown. */
    @Test
    public void suppressesRepeatsUntilTheIntervalExpires() {
        WarningCooldown cooldown = new WarningCooldown();
        long interval = TimeUnit.MINUTES.toNanos(1);
        Assert.assertTrue(cooldown.tryAcquire(0));
        Assert.assertFalse(cooldown.tryAcquire(0));
        Assert.assertFalse(cooldown.tryAcquire(interval - 1));
        Assert.assertTrue(cooldown.tryAcquire(interval));
    }

    /**
     * Concurrent callers can reserve only one warning at expiry.
     * @throws Exception if a competing request fails to complete
     */
    @Test
    public void grantsOnlyOneConcurrentRequestAtExpiry() throws Exception {
        WarningCooldown cooldown = new WarningCooldown();
        long startTime = -10;
        Assert.assertTrue(cooldown.tryAcquire(startTime));
        long expiry = startTime + TimeUnit.MINUTES.toNanos(1);
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService callers = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> first = callers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return cooldown.tryAcquire(expiry);
            });
            start.await(5, TimeUnit.SECONDS);
            boolean second = cooldown.tryAcquire(expiry);
            Assert.assertNotEquals(second, first.get(5, TimeUnit.SECONDS));
        } finally {
            callers.shutdownNow();
        }
    }
}
