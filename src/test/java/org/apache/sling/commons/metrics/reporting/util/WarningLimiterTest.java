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

import org.apache.sling.commons.metrics.reporting.util.WarningLimiter.Decision;
import org.junit.Assert;
import org.junit.Test;

/** Tests admission, expiry, and concurrency in {@link WarningLimiter}. */
public class WarningLimiterTest {
    /** Independent keys retain their own windows, even when the history is full. */
    @Test
    public void distinguishesRepeatFromCapacityAndExpiresOldKeys() {
        WarningLimiter<String> limiter = new WarningLimiter<>();
        long start = -10;
        long expiry = start + TimeUnit.MINUTES.toNanos(1);
        Assert.assertEquals(Decision.WARN, limiter.tryAcquire("first", start));
        for (int i = 0; i < 255; i++) {
            Assert.assertEquals(Decision.WARN, limiter.tryAcquire("metric" + i, start + 1));
        }
        Assert.assertEquals(Decision.REPEAT, limiter.tryAcquire("first", expiry - 1));
        Assert.assertEquals(Decision.AT_CAPACITY, limiter.tryAcquire("overflow", expiry - 1));
        Assert.assertEquals(Decision.WARN, limiter.tryAcquire("overflow", expiry));
        Assert.assertEquals(Decision.REPEAT, limiter.tryAcquire("metric0", expiry));
    }

    /**
     * Concurrent requests at expiry produce one fresh warning for the key.
     * @throws Exception if a competing request fails to complete
     */
    @Test
    public void allowsOnlyOneConcurrentWarningWhenAKeyExpires() throws Exception {
        WarningLimiter<String> limiter = new WarningLimiter<>();
        Assert.assertEquals(Decision.WARN, limiter.tryAcquire("shared", 0));
        long expiry = TimeUnit.MINUTES.toNanos(1);
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<Decision> first = callers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return limiter.tryAcquire("shared", expiry);
            });
            start.await(5, TimeUnit.SECONDS);
            Decision second = limiter.tryAcquire("shared", expiry);
            Assert.assertNotEquals(second, first.get(5, TimeUnit.SECONDS));
        } finally {
            callers.shutdownNow();
        }
    }

    /** Reports an invalid key without adding an entry. */
    @Test(expected = IllegalArgumentException.class)
    public void rejectsNullKeys() {
        new WarningLimiter<String>().tryAcquire(null, 0);
    }
}
