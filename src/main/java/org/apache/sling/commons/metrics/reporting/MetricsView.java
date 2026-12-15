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
package org.apache.sling.commons.metrics.reporting;

import org.osgi.annotation.versioning.ConsumerType;
import org.osgi.annotation.versioning.ProviderType;
import org.osgi.framework.ServiceReference;

/** OSGi service exposing the metrics available for reporting across producer backends. */
@ProviderType
public interface MetricsView {
    /**
     * Visits each metric in preference order until the reader accepts a reading.
     * A collection does not invoke gauges; their suppliers remain deferred.
     *
     * @param reader consumes the readings synchronously; must not be null
     * @throws IllegalArgumentException if the reader is null
     */
    void collect(Reader reader);

    /** Decides whether a reading has the data needed by a reporting format. */
    @ConsumerType
    interface Reader {
        /** @return whether the reader needs event rates in addition to counts */
        default boolean needsRates() {
            return true;
        }

        /**
         * @return whether to include the built-in native registry fallback; readers with
         *         their own native collection path can request only published adapters
         */
        default boolean includesNativeRegistries() {
            return true;
        }

        /**
         * Offers one reading, which emits exactly one instrument to a sink.
         * Do not retain the reading or publish output if rejecting it.
         *
         * @param registry logical registry name, empty for an unnamed native registry
         * @param source OSGi registration of the native registry or adapter providing the reading
         * @param name original instrument name
         * @param reading the captured instrument, with a deferred supplier for gauges
         * @return true to accept the reading, false to try a lower-ranked source
         */
        boolean accept(String registry, ServiceReference<?> source, String name, MetricSource reading);
    }
}
