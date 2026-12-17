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

import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import com.codahale.metrics.ConsoleReporter;
import com.codahale.metrics.Counter;
import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.Metric;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.Snapshot;
import com.codahale.metrics.Timer;
import jakarta.servlet.Servlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.output.WriterOutputStream;
import org.apache.felix.inventory.Format;
import org.apache.felix.inventory.InventoryPrinter;
import org.apache.sling.commons.metrics.reporting.MetricSource;
import org.apache.sling.commons.metrics.reporting.MetricsView;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component(
        service = {InventoryPrinter.class, Servlet.class},
        property = {
            "felix.webconsole.label=slingmetrics",
            "felix.webconsole.title=Metrics",
            "felix.webconsole.category=Sling",
            InventoryPrinter.FORMAT + "=TEXT",
            InventoryPrinter.FORMAT + "=JSON",
            InventoryPrinter.TITLE + "=Sling Metrics",
            InventoryPrinter.NAME + "=slingmetrics"
        })
public class MetricWebConsolePlugin extends HttpServlet implements InventoryPrinter {
    /**
     * Service property name which stores the MetricRegistry name as a given OSGi
     * ServiceRegistry might have multiple instances of MetricRegistry
     */
    public static final String METRIC_REGISTRY_NAME = "name";

    public static final String DIV_CLASS_TABLE = "<div class='table'>";
    public static final String THEAD = "<thead>";
    public static final String TH_CLASS_HEADER_NAME_TH = "<th class='header'>Name</th>";
    public static final String TH_CLASS_HEADER_COUNT_TH = "<th class='header'>Count</th>";
    public static final String TR = "</tr>";
    public static final String THEAD_CLOSE = "</thead>";
    public static final String TBODY = "<tbody>";
    public static final String TR_CLASS_S_UI_STATE_DEFAULT_N = "<tr class='%s ui-state-default'>%n";
    public static final String TD_D_TD = "<td>%d</td>";
    public static final String TD_F_TD = "<td>%f</td>";
    public static final String TBODY_CLOSE = "</tbody>";
    public static final String TABLE_CLOSE = "</table>";
    public static final String DIV_CLOSE = "</div>";

    private final transient MetricsView metrics;
    private static final String TEXT_CELL = "<td>%s</td>";
    private static final Logger LOG = LoggerFactory.getLogger(MetricWebConsolePlugin.class);
    private final transient CollisionWarnings collisionWarnings = new CollisionWarnings();
    private final transient GaugeReads gaugeReads;
    private final transient MetricTimeUnits timeUnit;

    /**
     * Binds the reporting view used by the servlet and inventory printer.
     * @param metrics aggregated metrics to render
     * @throws IllegalArgumentException if the view is null
     */
    @Activate
    public MetricWebConsolePlugin(@Reference MetricsView metrics) {
        this(metrics, new GaugeReads());
    }

    MetricWebConsolePlugin(MetricsView metrics, GaugeReads gaugeReads) {
        if (metrics == null) {
            throw new IllegalArgumentException("Metrics view must not be null");
        }
        this.metrics = metrics;
        this.gaugeReads = gaugeReads;
        TimeUnit rateUnit = TimeUnit.SECONDS;
        TimeUnit durationUnit = TimeUnit.MILLISECONDS;
        Map<String, TimeUnit> specificDurationUnits = Collections.emptyMap();
        Map<String, TimeUnit> specificRateUnits = Collections.emptyMap();
        this.timeUnit = new MetricTimeUnits(rateUnit, durationUnit, specificRateUnits, specificDurationUnits);
    }

    @Deactivate
    void deactivate() {
        gaugeReads.close();
    }

    // ~--------------------------------------------< InventoryPrinter >

    @Override
    public void print(PrintWriter printWriter, Format format, boolean isZip) {
        if (format == Format.TEXT) {
            MetricRegistry registry = getConsolidatedRegistry();
            SortedMap<String, Histogram> histograms = registry.getHistograms();
            boolean hasFractional = histograms.values().stream().anyMatch(ReportingRegistry::hasFractionalExtrema);
            try (ConsoleReporter reporter = ConsoleReporter.forRegistry(registry)
                    .outputTo(new PrintStream(WriterOutputStream.builder()
                            .setWriter(printWriter)
                            .asSupplier()
                            .get()))
                    .build()) {
                reporter.report(
                        registry.getGauges(),
                        registry.getCounters(),
                        hasFractional ? Collections.emptySortedMap() : histograms,
                        registry.getMeters(),
                        registry.getTimers());
                if (hasFractional) {
                    printHistograms(printWriter, histograms);
                }
            }
        } else if (format == Format.JSON) {
            MetricRegistry registry = getConsolidatedRegistry();
            try (JSONReporter reporter = JSONReporter.forRegistry(registry)
                    .outputTo(new PrintStream(WriterOutputStream.builder()
                            .setWriter(printWriter)
                            .asSupplier()
                            .get()))
                    .build()) {
                reporter.report();
            }
        }
    }

    // ~----------------------------------------------< Servlet >

    @Override
    protected void doGet(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
        final PrintWriter pw = resp.getWriter();
        MetricRegistry registry = getConsolidatedRegistry();

        appendMetricStatus(pw, registry);
        addCounterDetails(pw, registry.getCounters());
        addGaugeDetails(pw, registry.getGauges());
        addMeterDetails(pw, registry.getMeters());
        addTimerDetails(pw, registry.getTimers());
        addHistogramDetails(pw, registry.getHistograms());
    }

    private static void appendMetricStatus(PrintWriter pw, MetricRegistry registry) {
        pw.printf(
                "<p class='statline'>Metrics: %d gauges, %d timers, %d meters, %d counters, %d histograms</p>%n",
                registry.getGauges().size(),
                registry.getTimers().size(),
                registry.getMeters().size(),
                registry.getCounters().size(),
                registry.getHistograms().size());
    }

    private void addMeterDetails(PrintWriter pw, SortedMap<String, Meter> meters) {
        if (meters.isEmpty()) {
            return;
        }
        pw.println("<br>");
        pw.println(DIV_CLASS_TABLE);
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Meters</div>");
        pw.println("<table class='nicetable' id='data-meters'>");
        pw.println(THEAD);
        pw.println("<tr>");
        pw.println(TH_CLASS_HEADER_NAME_TH);
        pw.println(TH_CLASS_HEADER_COUNT_TH);
        pw.println("<th class='header'>Mean Rate</th>");
        pw.println("<th class='header'>OneMinuteRate</th>");
        pw.println("<th class='header'>FiveMinuteRate</th>");
        pw.println("<th class='header'>FifteenMinuteRate</ th>");
        pw.println("<th>RateUnit</th>");
        pw.println(TR);
        pw.println(THEAD_CLOSE);
        pw.println(TBODY);

        String rowClass = "odd";
        for (Map.Entry<String, Meter> e : meters.entrySet()) {
            Meter m = e.getValue();
            String name = e.getKey();

            double rateFactor = timeUnit.rateFor(name).toSeconds(1);
            String rateUnit = "events/" + calculateRateUnit(timeUnit.rateFor(name));
            pw.printf(TR_CLASS_S_UI_STATE_DEFAULT_N, rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf(TD_D_TD, m.getCount());
            pw.printf(TD_F_TD, m.getMeanRate() * rateFactor);
            pw.printf(TD_F_TD, m.getOneMinuteRate() * rateFactor);
            pw.printf(TD_F_TD, m.getFiveMinuteRate() * rateFactor);
            pw.printf(TD_F_TD, m.getFifteenMinuteRate() * rateFactor);
            pw.printf(TEXT_CELL, rateUnit);

            pw.println(TR);
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println(TBODY_CLOSE);
        pw.println(TABLE_CLOSE);
        pw.println(DIV_CLOSE);
    }

    private void addTimerDetails(PrintWriter pw, SortedMap<String, Timer> timers) {
        if (timers.isEmpty()) {
            return;
        }

        pw.println("<br>");
        pw.println(DIV_CLASS_TABLE);
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Timers</div>");
        pw.println("<table class='nicetable' id='data-timers'>");
        pw.println(THEAD);
        pw.println("<tr>");
        pw.println(TH_CLASS_HEADER_NAME_TH);
        pw.println(TH_CLASS_HEADER_COUNT_TH);
        pw.println("<th class='header'>Mean Rate</th>");
        pw.println("<th class='header'>1 min rate</th>");
        pw.println("<th class='header'>5 mins rate</th>");
        pw.println("<th class='header'>15 mins rate</th>");
        pw.println("<th class='header'>50%</th>");
        pw.println("<th class='header'>Min</th>");
        pw.println("<th class='header'>Max</th>");
        pw.println("<th class='header'>Mean</th>");
        pw.println("<th class='header'>StdDev</th>");
        pw.println("<th class='header'>75%</th>");
        pw.println("<th class='header'>95%</th>");
        pw.println("<th class='header'>98%</th>");
        pw.println("<th class='header'>99%</th>");
        pw.println("<th class='header'>999%</th>");
        pw.println("<th>Rate Unit</th>");
        pw.println("<th>Duration Unit</th>");
        pw.println(TR);
        pw.println(THEAD_CLOSE);
        pw.println(TBODY);

        String rowClass = "odd";
        for (Map.Entry<String, Timer> e : timers.entrySet()) {
            Timer t = e.getValue();
            Snapshot s = t.getSnapshot();
            String name = e.getKey();

            double rateFactor = timeUnit.rateFor(name).toSeconds(1);
            String rateUnit = "events/" + calculateRateUnit(timeUnit.rateFor(name));

            double durationFactor = 1.0 / timeUnit.durationFor(name).toNanos(1);
            String durationUnit = timeUnit.durationFor(name).toString().toLowerCase(Locale.US);

            pw.printf(TR_CLASS_S_UI_STATE_DEFAULT_N, rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf(TD_D_TD, t.getCount());
            pw.printf(TD_F_TD, t.getMeanRate() * rateFactor);
            pw.printf(TD_F_TD, t.getOneMinuteRate() * rateFactor);
            pw.printf(TD_F_TD, t.getFiveMinuteRate() * rateFactor);
            pw.printf(TD_F_TD, t.getFifteenMinuteRate() * rateFactor);

            pw.printf(TD_F_TD, s.getMedian() * durationFactor);
            pw.printf(TD_F_TD, ReportingRegistry.minimum(s).doubleValue() * durationFactor);
            pw.printf(TD_F_TD, ReportingRegistry.maximum(s).doubleValue() * durationFactor);
            pw.printf(TD_F_TD, s.getMean() * durationFactor);
            pw.printf(TD_F_TD, s.getStdDev() * durationFactor);

            pw.printf(TD_F_TD, s.get75thPercentile() * durationFactor);
            pw.printf(TD_F_TD, s.get95thPercentile() * durationFactor);
            pw.printf(TD_F_TD, s.get98thPercentile() * durationFactor);
            pw.printf(TD_F_TD, s.get99thPercentile() * durationFactor);
            pw.printf(TD_F_TD, s.get999thPercentile() * durationFactor);

            pw.printf(TEXT_CELL, rateUnit);
            pw.printf(TEXT_CELL, durationUnit);

            pw.println(TR);
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println(TBODY_CLOSE);
        pw.println(TABLE_CLOSE);
        pw.println(DIV_CLOSE);
    }

    private void addHistogramDetails(PrintWriter pw, SortedMap<String, Histogram> histograms) {
        if (histograms.isEmpty()) {
            return;
        }

        pw.println("<br>");
        pw.println(DIV_CLASS_TABLE);
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Histograms</div>");
        pw.println("<table class='nicetable' id='data-histograms'>");
        pw.println(THEAD);
        pw.println("<tr>");
        pw.println(TH_CLASS_HEADER_NAME_TH);
        pw.println(TH_CLASS_HEADER_COUNT_TH);
        pw.println("<th class='header'>50%</th>");
        pw.println("<th class='header'>Min</th>");
        pw.println("<th class='header'>Max</th>");
        pw.println("<th class='header'>Mean</th>");
        pw.println("<th class='header'>StdDev</th>");
        pw.println("<th class='header'>75%</th>");
        pw.println("<th class='header'>95%</th>");
        pw.println("<th class='header'>98%</th>");
        pw.println("<th class='header'>99%</th>");
        pw.println("<th class='header'>999%</th>");
        pw.println(TR);
        pw.println(THEAD_CLOSE);
        pw.println(TBODY);

        String rowClass = "odd";
        for (Map.Entry<String, Histogram> e : histograms.entrySet()) {
            Histogram h = e.getValue();
            Snapshot s = h.getSnapshot();
            String name = e.getKey();

            pw.printf(TR_CLASS_S_UI_STATE_DEFAULT_N, rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf(TD_D_TD, h.getCount());
            pw.printf(TD_F_TD, s.getMedian());
            pw.printf(TEXT_CELL, ReportingRegistry.minimum(s));
            pw.printf(TEXT_CELL, ReportingRegistry.maximum(s));
            pw.printf(TD_F_TD, s.getMean());
            pw.printf(TD_F_TD, s.getStdDev());

            pw.printf(TD_F_TD, s.get75thPercentile());
            pw.printf(TD_F_TD, s.get95thPercentile());
            pw.printf(TD_F_TD, s.get98thPercentile());
            pw.printf(TD_F_TD, s.get99thPercentile());
            pw.printf(TD_F_TD, s.get999thPercentile());

            pw.println(TR);
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println(TBODY_CLOSE);
        pw.println(TABLE_CLOSE);
        pw.println(DIV_CLOSE);
    }

    private void addCounterDetails(PrintWriter pw, SortedMap<String, Counter> counters) {
        if (counters.isEmpty()) {
            return;
        }
        pw.println("<br>");
        pw.println(DIV_CLASS_TABLE);
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Counters</div>");
        pw.println("<table class='nicetable' id='data-counters'>");
        pw.println(THEAD);
        pw.println("<tr>");
        pw.println(TH_CLASS_HEADER_NAME_TH);
        pw.println(TH_CLASS_HEADER_COUNT_TH);
        pw.println(TR);
        pw.println(THEAD_CLOSE);
        pw.println(TBODY);

        String rowClass = "odd";
        for (Map.Entry<String, Counter> e : counters.entrySet()) {
            Counter c = e.getValue();
            String name = e.getKey();

            pw.printf(TR_CLASS_S_UI_STATE_DEFAULT_N, rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf(TD_D_TD, c.getCount());

            pw.println(TR);
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println(TBODY_CLOSE);
        pw.println(TABLE_CLOSE);
        pw.println(DIV_CLOSE);
    }

    private void addGaugeDetails(PrintWriter pw, SortedMap<String, Gauge> gauges) {
        if (gauges.isEmpty()) {
            return;
        }

        pw.println("<br>");
        pw.println(DIV_CLASS_TABLE);
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Gauges</div>");
        pw.println("<table class='nicetable' id='data-gauges'>");
        pw.println(THEAD);
        pw.println("<tr>");
        pw.println(TH_CLASS_HEADER_NAME_TH);
        pw.println("<th class='header'>Value</th>");
        pw.println(TR);
        pw.println(THEAD_CLOSE);
        pw.println(TBODY);

        String rowClass = "odd";
        for (Map.Entry<String, Gauge> e : gauges.entrySet()) {
            Gauge g = e.getValue();
            String name = e.getKey();

            pw.printf(TR_CLASS_S_UI_STATE_DEFAULT_N, rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf(TEXT_CELL, htmlText(String.valueOf(g.getValue())));

            pw.println(TR);
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println(TBODY_CLOSE);
        pw.println(TABLE_CLOSE);
        pw.println(DIV_CLOSE);
    }

    // ~----------------------------------------------< internal >

    MetricRegistry getConsolidatedRegistry() {
        MetricRegistry registry = new MetricRegistry();
        Map<String, Metric> rendered = registry.getMetrics();
        // A failed projection must not trigger an unbounded read of the same native gauge.
        Set<RegistryGauge> projectedGauges = new HashSet<>();
        metrics.collect((source, reference, name, reading) -> {
            boolean nativeRegistry = reading instanceof NativeMetricSource;
            if (source.isEmpty() && !nativeRegistry) {
                return false;
            }
            String prefix = source.isEmpty() ? "" : source + ":";
            if (nativeRegistry && reference.getProperty(METRIC_REGISTRY_NAME) instanceof String raw) {
                prefix = raw + ":";
            }
            String qualified = prefix + name;
            if (rendered.containsKey(qualified)) {
                warnCollision(qualified);
                return false;
            }
            if (reading instanceof NativeMetricSource nativeReading) {
                return registerNativeMetric(
                        registry, qualified, nativeReading.metric(), projectedGauges, reference, name);
            }
            reading.collect(new ReportingRegistry(
                    prefix,
                    registry,
                    (metric, gauge) -> projectedGauge(projectedGauges, reference, name, metric, gauge)));
            return rendered.containsKey(qualified);
        });
        return registry;
    }

    private record RegistryGauge(long serviceId, String name) {}

    private static boolean registerNativeMetric(
            MetricRegistry registry,
            String qualified,
            Metric metric,
            Set<RegistryGauge> projectedGauges,
            ServiceReference<?> reference,
            String name) {
        if (!isRenderableNative(metric)
                || (metric instanceof Gauge<?> && wasProjected(projectedGauges, reference, name))) {
            return false;
        }
        registry.register(qualified, metric);
        return true;
    }

    private static boolean isRenderableNative(Metric metric) {
        return metric instanceof Gauge<?>
                || metric instanceof Counter
                || metric instanceof Meter
                || metric instanceof Histogram
                || metric instanceof Timer;
    }

    private static boolean wasProjected(
            Set<RegistryGauge> projectedGauges, ServiceReference<?> reference, String name) {
        return reference.getProperty(Constants.SERVICE_ID) instanceof Long serviceId
                && projectedGauges.contains(new RegistryGauge(serviceId, name));
    }

    private Gauge<Object> projectedGauge(
            Set<RegistryGauge> projectedGauges,
            ServiceReference<?> reference,
            String name,
            String metric,
            Callable<?> gauge) {
        if (reference.getProperty(MetricSource.ORIGINAL_SERVICE_ID) instanceof Long originalId) {
            projectedGauges.add(new RegistryGauge(originalId, name));
        }
        return gaugeReads.read(reference, metric, gauge);
    }

    private void warnCollision(String name) {
        if (collisionWarnings.shouldWarn(name, System.nanoTime())) {
            LOG.warn("Multiple instruments render as metric '{}'", name);
        } else {
            LOG.debug("Multiple instruments render as metric '{}'", name);
        }
    }

    private static void printHistograms(PrintWriter writer, SortedMap<String, Histogram> histograms) {
        writer.println("-- Histograms ------------------------------------------------------------------");
        for (var entry : histograms.entrySet()) {
            Histogram histogram = entry.getValue();
            Snapshot snapshot = histogram.getSnapshot();
            writer.printf(
                    "%s%n             count = %d%n               min = %s%n               max = %s%n",
                    entry.getKey(),
                    histogram.getCount(),
                    ReportingRegistry.minimum(snapshot),
                    ReportingRegistry.maximum(snapshot));
            writer.printf(
                    "              mean = %2.2f%n            stddev = %2.2f%n            median = %2.2f%n",
                    snapshot.getMean(), snapshot.getStdDev(), snapshot.getMedian());
            writer.printf(
                    "              75%% <= %2.2f%n              95%% <= %2.2f%n              98%% <= %2.2f%n"
                            + "              99%% <= %2.2f%n            99.9%% <= %2.2f%n",
                    snapshot.get75thPercentile(),
                    snapshot.get95thPercentile(),
                    snapshot.get98thPercentile(),
                    snapshot.get99thPercentile(),
                    snapshot.get999thPercentile());
        }
    }

    private static String htmlText(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String calculateRateUnit(TimeUnit unit) {
        final String s = unit.toString().toLowerCase(Locale.US);
        return s.substring(0, s.length() - 1);
    }

    private static class MetricTimeUnits {
        private final TimeUnit defaultRate;
        private final TimeUnit defaultDuration;
        private final Map<String, TimeUnit> rateOverrides;
        private final Map<String, TimeUnit> durationOverrides;

        MetricTimeUnits(
                TimeUnit defaultRate,
                TimeUnit defaultDuration,
                Map<String, TimeUnit> rateOverrides,
                Map<String, TimeUnit> durationOverrides) {
            this.defaultRate = defaultRate;
            this.defaultDuration = defaultDuration;
            this.rateOverrides = rateOverrides;
            this.durationOverrides = durationOverrides;
        }

        public TimeUnit durationFor(String name) {
            return durationOverrides.getOrDefault(name, defaultDuration);
        }

        public TimeUnit rateFor(String name) {
            return rateOverrides.getOrDefault(name, defaultRate);
        }
    }
}
