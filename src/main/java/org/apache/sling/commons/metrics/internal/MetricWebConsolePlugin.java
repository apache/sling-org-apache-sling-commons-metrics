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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.codahale.metrics.ConsoleReporter;
import com.codahale.metrics.Counter;
import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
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
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;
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
public class MetricWebConsolePlugin extends HttpServlet
        implements InventoryPrinter, ServiceTrackerCustomizer<MetricRegistry, MetricRegistry> {
    /**
     * Service property name which stores the MetricRegistry name as a given OSGi
     * ServiceRegistry might have multiple instances of MetricRegistry
     */
    public static final String METRIC_REGISTRY_NAME = "name";

    private final transient Logger log = LoggerFactory.getLogger(getClass());
    private final transient BundleContext context;
    private final transient ServiceTracker<MetricRegistry, MetricRegistry> tracker;
    private final transient ServiceTracker<MetricSource, MetricSource> reportingTracker;
    private static final String TEXT_CELL = "<td>%s</td>";
    private final transient AtomicReference<List<Map.Entry<ServiceReference<MetricSource>, MetricSource>>>
            orderedSources = new AtomicReference<>(List.of());
    private final transient GaugeReads gaugeReads = new GaugeReads();
    private final transient ConcurrentMap<ServiceReference<MetricRegistry>, MetricRegistry> registries =
            new ConcurrentHashMap<>();

    private final transient TimeUnit rateUnit = TimeUnit.SECONDS;
    private final transient TimeUnit durationUnit = TimeUnit.MILLISECONDS;
    private final transient Map<String, TimeUnit> specificDurationUnits = Collections.emptyMap();
    private final transient Map<String, TimeUnit> specificRateUnits = Collections.emptyMap();
    private final transient MetricTimeUnits timeUnit;

    @Activate
    public MetricWebConsolePlugin(BundleContext context) {
        this.context = context;
        this.timeUnit = new MetricTimeUnits(rateUnit, durationUnit, specificRateUnits, specificDurationUnits);
        tracker = new ServiceTracker<>(context, MetricRegistry.class, this);
        reportingTracker = new ServiceTracker<>(context, MetricSource.class, null) {
            @Override
            public MetricSource addingService(ServiceReference<MetricSource> reference) {
                MetricSource source = super.addingService(reference);
                if (source != null) {
                    updateReportingSources(reference, source);
                }
                return source;
            }

            @Override
            public void modifiedService(ServiceReference<MetricSource> reference, MetricSource source) {
                updateReportingSources(reference, source);
            }

            @Override
            public void removedService(ServiceReference<MetricSource> reference, MetricSource source) {
                updateReportingSources(reference, null);
                super.removedService(reference, source);
            }
        };
        tracker.open();
        reportingTracker.open();
    }

    @Deactivate
    private void deactivate(BundleContext context) {
        reportingTracker.close();
        tracker.close();
        gaugeReads.close();
    }

    // ~--------------------------------------------< InventoryPrinter >

    @Override
    public void print(PrintWriter printWriter, Format format, boolean isZip) {
        if (format == Format.TEXT) {
            MetricRegistry registry = getConsolidatedRegistry();
            ConsoleReporter reporter = ConsoleReporter.forRegistry(registry)
                    .outputTo(new PrintStream(new WriterOutputStream(printWriter)))
                    .filter((name, metric) -> !(metric instanceof Histogram histogram)
                            || !ReportingRegistry.hasFractionalExtrema(histogram))
                    .build();
            try {
                reporter.report();
                printFractionalHistograms(printWriter, registry.getHistograms());
            } finally {
                reporter.close();
            }
        } else if (format == Format.JSON) {
            MetricRegistry registry = getConsolidatedRegistry();
            JSONReporter reporter = JSONReporter.forRegistry(registry)
                    .outputTo(new PrintStream(new WriterOutputStream(printWriter)))
                    .build();
            reporter.report();
            reporter.close();
        }
    }

    // ~---------------------------------------------< ServiceTracker >

    @Override
    public MetricRegistry addingService(ServiceReference<MetricRegistry> serviceReference) {
        MetricRegistry registry = context.getService(serviceReference);
        if (registry != null) {
            registries.put(serviceReference, registry);
        }
        return registry;
    }

    @Override
    public void modifiedService(ServiceReference<MetricRegistry> serviceReference, MetricRegistry registry) {
        registries.put(serviceReference, registry);
    }

    @Override
    public void removedService(ServiceReference<MetricRegistry> serviceReference, MetricRegistry registry) {
        registries.remove(serviceReference);
        context.ungetService(serviceReference);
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
        pw.println("<div class='table'>");
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Meters</div>");
        pw.println("<table class='nicetable' id='data-meters'>");
        pw.println("<thead>");
        pw.println("<tr>");
        pw.println("<th class='header'>Name</th>");
        pw.println("<th class='header'>Count</th>");
        pw.println("<th class='header'>Mean Rate</th>");
        pw.println("<th class='header'>OneMinuteRate</th>");
        pw.println("<th class='header'>FiveMinuteRate</th>");
        pw.println("<th class='header'>FifteenMinuteRate</ th>");
        pw.println("<th>RateUnit</th>");
        pw.println("</tr>");
        pw.println("</thead>");
        pw.println("<tbody>");

        String rowClass = "odd";
        for (Map.Entry<String, Meter> e : meters.entrySet()) {
            Meter m = e.getValue();
            String name = e.getKey();

            double rateFactor = timeUnit.rateFor(name).toSeconds(1);
            String rateUnit = "events/" + calculateRateUnit(timeUnit.rateFor(name));
            pw.printf("<tr class='%s ui-state-default'>%n", rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf("<td>%d</td>", m.getCount());
            pw.printf("<td>%f</td>", m.getMeanRate() * rateFactor);
            pw.printf("<td>%f</td>", m.getOneMinuteRate() * rateFactor);
            pw.printf("<td>%f</td>", m.getFiveMinuteRate() * rateFactor);
            pw.printf("<td>%f</td>", m.getFifteenMinuteRate() * rateFactor);
            pw.printf(TEXT_CELL, rateUnit);

            pw.println("</tr>");
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println("</tbody>");
        pw.println("</table>");
        pw.println("</div>");
    }

    private void addTimerDetails(PrintWriter pw, SortedMap<String, Timer> timers) {
        if (timers.isEmpty()) {
            return;
        }

        pw.println("<br>");
        pw.println("<div class='table'>");
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Timers</div>");
        pw.println("<table class='nicetable' id='data-timers'>");
        pw.println("<thead>");
        pw.println("<tr>");
        pw.println("<th class='header'>Name</th>");
        pw.println("<th class='header'>Count</th>");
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
        pw.println("</tr>");
        pw.println("</thead>");
        pw.println("<tbody>");

        String rowClass = "odd";
        for (Map.Entry<String, Timer> e : timers.entrySet()) {
            Timer t = e.getValue();
            Snapshot s = t.getSnapshot();
            String name = e.getKey();

            double rateFactor = timeUnit.rateFor(name).toSeconds(1);
            String rateUnit = "events/" + calculateRateUnit(timeUnit.rateFor(name));

            double durationFactor = 1.0 / timeUnit.durationFor(name).toNanos(1);
            String durationUnit = timeUnit.durationFor(name).toString().toLowerCase(Locale.US);

            pw.printf("<tr class='%s ui-state-default'>%n", rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf("<td>%d</td>", t.getCount());
            pw.printf("<td>%f</td>", t.getMeanRate() * rateFactor);
            pw.printf("<td>%f</td>", t.getOneMinuteRate() * rateFactor);
            pw.printf("<td>%f</td>", t.getFiveMinuteRate() * rateFactor);
            pw.printf("<td>%f</td>", t.getFifteenMinuteRate() * rateFactor);

            pw.printf("<td>%f</td>", s.getMedian() * durationFactor);
            pw.printf("<td>%f</td>", ReportingRegistry.minimum(s).doubleValue() * durationFactor);
            pw.printf("<td>%f</td>", ReportingRegistry.maximum(s).doubleValue() * durationFactor);
            pw.printf("<td>%f</td>", s.getMean() * durationFactor);
            pw.printf("<td>%f</td>", s.getStdDev() * durationFactor);

            pw.printf("<td>%f</td>", s.get75thPercentile() * durationFactor);
            pw.printf("<td>%f</td>", s.get95thPercentile() * durationFactor);
            pw.printf("<td>%f</td>", s.get98thPercentile() * durationFactor);
            pw.printf("<td>%f</td>", s.get99thPercentile() * durationFactor);
            pw.printf("<td>%f</td>", s.get999thPercentile() * durationFactor);

            pw.printf(TEXT_CELL, rateUnit);
            pw.printf(TEXT_CELL, durationUnit);

            pw.println("</tr>");
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println("</tbody>");
        pw.println("</table>");
        pw.println("</div>");
    }

    private void addHistogramDetails(PrintWriter pw, SortedMap<String, Histogram> histograms) {
        if (histograms.isEmpty()) {
            return;
        }

        pw.println("<br>");
        pw.println("<div class='table'>");
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Histograms</div>");
        pw.println("<table class='nicetable' id='data-histograms'>");
        pw.println("<thead>");
        pw.println("<tr>");
        pw.println("<th class='header'>Name</th>");
        pw.println("<th class='header'>Count</th>");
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
        pw.println("</tr>");
        pw.println("</thead>");
        pw.println("<tbody>");

        String rowClass = "odd";
        for (Map.Entry<String, Histogram> e : histograms.entrySet()) {
            Histogram h = e.getValue();
            Snapshot s = h.getSnapshot();
            String name = e.getKey();

            pw.printf("<tr class='%s ui-state-default'>%n", rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf("<td>%d</td>", h.getCount());
            pw.printf("<td>%f</td>", s.getMedian());
            pw.printf(TEXT_CELL, ReportingRegistry.minimum(s));
            pw.printf(TEXT_CELL, ReportingRegistry.maximum(s));
            pw.printf("<td>%f</td>", s.getMean());
            pw.printf("<td>%f</td>", s.getStdDev());

            pw.printf("<td>%f</td>", s.get75thPercentile());
            pw.printf("<td>%f</td>", s.get95thPercentile());
            pw.printf("<td>%f</td>", s.get98thPercentile());
            pw.printf("<td>%f</td>", s.get99thPercentile());
            pw.printf("<td>%f</td>", s.get999thPercentile());

            pw.println("</tr>");
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println("</tbody>");
        pw.println("</table>");
        pw.println("</div>");
    }

    private void addCounterDetails(PrintWriter pw, SortedMap<String, Counter> counters) {
        if (counters.isEmpty()) {
            return;
        }
        pw.println("<br>");
        pw.println("<div class='table'>");
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Counters</div>");
        pw.println("<table class='nicetable' id='data-counters'>");
        pw.println("<thead>");
        pw.println("<tr>");
        pw.println("<th class='header'>Name</th>");
        pw.println("<th class='header'>Count</th>");
        pw.println("</tr>");
        pw.println("</thead>");
        pw.println("<tbody>");

        String rowClass = "odd";
        for (Map.Entry<String, Counter> e : counters.entrySet()) {
            Counter c = e.getValue();
            String name = e.getKey();

            pw.printf("<tr class='%s ui-state-default'>%n", rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf("<td>%d</td>", c.getCount());

            pw.println("</tr>");
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println("</tbody>");
        pw.println("</table>");
        pw.println("</div>");
    }

    private void addGaugeDetails(PrintWriter pw, SortedMap<String, Gauge> gauges) {
        if (gauges.isEmpty()) {
            return;
        }

        pw.println("<br>");
        pw.println("<div class='table'>");
        pw.println("<div class='ui-widget-header ui-corner-top buttonGroup'>Gauges</div>");
        pw.println("<table class='nicetable' id='data-gauges'>");
        pw.println("<thead>");
        pw.println("<tr>");
        pw.println("<th class='header'>Name</th>");
        pw.println("<th class='header'>Value</th>");
        pw.println("</tr>");
        pw.println("</thead>");
        pw.println("<tbody>");

        String rowClass = "odd";
        for (Map.Entry<String, Gauge> e : gauges.entrySet()) {
            Gauge g = e.getValue();
            String name = e.getKey();

            pw.printf("<tr class='%s ui-state-default'>%n", rowClass);

            pw.printf(TEXT_CELL, htmlText(name));
            pw.printf(TEXT_CELL, htmlText(String.valueOf(g.getValue())));

            pw.println("</tr>");
            rowClass = "odd".equals(rowClass) ? "even" : "odd";
        }

        pw.println("</tbody>");
        pw.println("</table>");
        pw.println("</div>");
    }

    // ~----------------------------------------------< internal >

    MetricRegistry getConsolidatedRegistry() {
        MetricRegistry registry = new MetricRegistry();
        collectReportingSources(orderedSources.get(), registry);
        Set<String> projectedNames = Set.copyOf(registry.getNames());
        registries.forEach((reference, nativeRegistry) -> {
            Object name = reference.getProperty(METRIC_REGISTRY_NAME);
            String prefix = name instanceof String logicalName ? logicalName + ":" : "";
            mergeMetrics(registry, nativeRegistry, prefix, projectedNames);
        });
        return registry;
    }

    private void mergeMetrics(
            MetricRegistry registry, MetricRegistry source, String prefix, Set<String> projectedNames) {
        source.getMetrics().forEach((name, metric) -> {
            String qualifiedName = prefix + name;
            if (projectedNames.contains(qualifiedName)) {
                return;
            }
            try {
                registry.register(qualifiedName, metric);
            } catch (IllegalArgumentException ex) {
                log.warn("Duplicate metric name found {}", qualifiedName, ex);
            }
        });
    }

    /** Publishes one immutable, ranked view per tracker update. */
    private void updateReportingSources(ServiceReference<MetricSource> reference, MetricSource source) {
        orderedSources.updateAndGet(previous -> {
            var ordered = new ArrayList<>(previous);
            ordered.removeIf(entry -> entry.getKey().equals(reference));
            if (source != null) {
                ordered.add(Map.entry(reference, source));
            }
            ordered.sort(Map.Entry.comparingByKey(MetricSource::comparePreference));
            return List.copyOf(ordered);
        });
    }

    /** Keeps unnamed native registries unprefixed instead of collecting their projections again. */
    private Set<Long> unnamedNativeIds() {
        Set<Long> ids = new HashSet<>();
        for (var reference : registries.keySet()) {
            if ((!(reference.getProperty(METRIC_REGISTRY_NAME) instanceof String name) || name.isBlank())
                    && reference.getProperty(Constants.SERVICE_ID) instanceof Long id) {
                ids.add(id);
            }
        }
        return ids;
    }

    private void collectReportingSources(
            List<Map.Entry<ServiceReference<MetricSource>, MetricSource>> sources, MetricRegistry registry) {
        if (sources.isEmpty()) {
            return;
        }
        Set<Long> unnamedNative = unnamedNativeIds();
        Set<String> names = new HashSet<>();
        for (var entry : sources) {
            var reference = entry.getKey();
            if (unnamedNative.contains(reference.getProperty(MetricSource.ORIGINAL_SERVICE_ID))) {
                continue;
            }
            if (!(reference.getProperty(MetricSource.NAME) instanceof String name) || name.isBlank()) {
                log.warn("Ignoring metric source without a logical name: {}", reference);
            } else if (names.contains(name)) {
                log.debug("Ignoring lower-ranked metric source named {}", name);
            } else if (collectSource(registry, name, reference, entry.getValue())) {
                names.add(name);
            }
        }
    }

    /** Buffers a source so a failed collection cannot publish partial results. */
    private boolean collectSource(
            MetricRegistry registry, String name, ServiceReference<MetricSource> reference, MetricSource source) {
        MetricRegistry staged = new MetricRegistry();
        try {
            source.collect(
                    new ReportingRegistry(name, staged, (metric, gauge) -> gaugeReads.read(reference, metric, gauge)));
        } catch (RuntimeException | LinkageError e) {
            log.warn("Unable to collect metric source {}", name, e);
            return false;
        }
        mergeMetrics(registry, staged, "", Set.of());
        return true;
    }

    private static void printFractionalHistograms(PrintWriter writer, SortedMap<String, Histogram> histograms) {
        boolean header = false;
        for (var entry : histograms.entrySet()) {
            Histogram histogram = entry.getValue();
            if (!ReportingRegistry.hasFractionalExtrema(histogram)) {
                continue;
            }
            if (!header) {
                writer.println("-- Histograms ------------------------------------------------------------------");
                header = true;
            }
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
            return durationOverrides.containsKey(name) ? durationOverrides.get(name) : defaultDuration;
        }

        public TimeUnit rateFor(String name) {
            return rateOverrides.containsKey(name) ? rateOverrides.get(name) : defaultRate;
        }
    }
}
