"""Writes infra/grafana/dashboards/payments.json, the dashboard Grafana loads at startup.

Why a script and not hand-written JSON: a Grafana dashboard is ~1000 lines in which every panel repeats the
same data source, colours, legend and tooltip settings. Here each panel is written once, as a title, a
description (shown in Grafana's (i) tooltip: why the panel exists) and its PromQL queries; the helpers add
the rest the same way every time. Standard library only, any Python 3.

    python infra/grafana/make_dashboard.py      (writes the JSON next to this script)
    docker compose restart grafana              (Grafana reads dashboard files at startup)

Edit this script, not the JSON: both are committed, and MetricsContractIT reads the JSON to check that the
service publishes every metric the panels query.
"""
import json, pathlib, sys

DS = {"type": "prometheus", "uid": "prometheus"}
P = 'job="payments"'
POST = 'job="payments", method="POST", uri="/payments"'
RI = "$__rate_interval"
panels, next_id = [], [1]

def nid():
    next_id[0] += 1
    return next_id[0] - 1

def grid(x, y, w, h):
    return {"x": x, "y": y, "w": w, "h": h}

def targets(items):
    return [{"refId": chr(65 + i), "datasource": DS, "expr": e, "legendFormat": l, "range": True}
            for i, (e, l) in enumerate(items)]

def row(title, y):
    panels.append({"id": nid(), "type": "row", "title": title, "collapsed": False, "panels": [],
                   "gridPos": grid(0, y, 24, 1)})

def timeseries(title, desc, g, items, unit, red_line=None, decimals=None):
    defaults = {"unit": unit, "min": 0, "color": {"mode": "palette-classic"},
                "custom": {"drawStyle": "line", "lineWidth": 2, "fillOpacity": 10, "showPoints": "never",
                           "spanNulls": False, "thresholdsStyle": {"mode": "off"}},
                "thresholds": {"mode": "absolute", "steps": [{"color": "green", "value": None}]}}
    if decimals is not None:
        defaults["decimals"] = decimals
    if red_line is not None:  # the alert threshold, drawn as a dashed red line
        defaults["custom"]["thresholdsStyle"] = {"mode": "dashed"}
        defaults["thresholds"]["steps"].append({"color": "red", "value": red_line})
    panels.append({"id": nid(), "type": "timeseries", "title": title, "description": desc, "datasource": DS,
                   "gridPos": g, "targets": targets(items),
                   "fieldConfig": {"defaults": defaults, "overrides": []},
                   "options": {"legend": {"displayMode": "list", "placement": "bottom", "showLegend": True},
                               "tooltip": {"mode": "multi", "sort": "desc"}}})

def stat(title, desc, g, expr, unit, steps, decimals=None, no_value=None, color_mode="background"):
    defaults = {"unit": unit, "color": {"mode": "thresholds"},
                "thresholds": {"mode": "absolute", "steps": steps}}
    if decimals is not None:
        defaults["decimals"] = decimals
    if no_value:
        defaults["noValue"] = no_value
    panels.append({"id": nid(), "type": "stat", "title": title, "description": desc, "datasource": DS,
                   "gridPos": g, "targets": targets([(expr, "")]),
                   "fieldConfig": {"defaults": defaults, "overrides": []},
                   "options": {"reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False},
                               "colorMode": color_mode, "graphMode": "area", "justifyMode": "center",
                               "textMode": "value", "orientation": "auto"}})

GREEN = {"color": "green", "value": None}

# --- Customers: can they pay? ------------------------------------------------------------------------
row("Can customers pay?", 0)
stat("Submissions failing or slow",
     "Share of POST /payments in the last 5 minutes answered with a 5xx or after more than 1 s: exactly what "
     "the PaymentSubmissionsFailing alert watches (it pages above 5 % held for 5 minutes, with at least 3 bad "
     "answers). 4xx answers count as good: the request was wrong, not the service.",
     grid(0, 1, 5, 7), "payments:submissions_bad:rate5m / payments:submissions:rate5m", "percentunit",
     [GREEN, {"color": "orange", "value": 0.01}, {"color": "red", "value": 0.05}], decimals=1,
     no_value="no traffic")
stat("Alerts firing",
     "Rules of infra/prometheus/alerts.yml that are firing now. Details and pending alerts: "
     "http://localhost:9090/alerts",
     grid(5, 1, 4, 7), 'count(ALERTS{alertstate="firing"}) or vector(0)', "none",
     [GREEN, {"color": "red", "value": 1}], decimals=0)
timeseries("POST /payments per second, by HTTP status",
           "201 booked; 202 accepted but waiting (core banking gave no answer, the catch-up job finishes it); "
           "400/409/422 refused (invalid, key reused, rejected by core banking); 5xx our failure.",
           grid(9, 1, 15, 7),
           [(f"sum by (status) (rate(http_server_requests_seconds_count{{{POST}}}[{RI}]))", "{{status}}")],
           "reqps")
timeseries("POST /payments latency",
           "Estimated from the service's latency buckets (5 ms to 10 s), so a value lies somewhere inside its "
           "bucket. Measured server-side: time waiting for a free request thread is not included; k6 measures "
           "what callers see.",
           grid(0, 8, 12, 8),
           [(f"histogram_quantile({q}, sum by (le) (rate(http_server_requests_seconds_bucket{{{POST}}}[{RI}])))",
             f"p{int(q * 100)}") for q in (0.5, 0.95, 0.99)], "s")
timeseries("Request threads busy",
           "Tomcat request threads in use, out of the maximum (40). When all are busy, new requests queue and "
           "time out: the cascading failure reproduced by scripts/breaker-experiment.ps1.",
           grid(12, 8, 12, 8),
           [(f"max(tomcat_threads_busy_threads{{{P}}})", "busy"),
            (f"max(tomcat_threads_config_max_threads{{{P}}})", "maximum")], "none")

# --- Money: is it moving? ----------------------------------------------------------------------------
row("Is the money moving?", 16)
stat("Payments waiting",
     "Payments not booked or rejected yet although they should be: RECEIVED (core banking has not answered) "
     "or VALIDATED and due. Normally 0 or a handful. Read from the database every 10 s (BacklogMetrics).",
     grid(0, 17, 5, 7), f"max(payments_waiting{{{P}}})", "none", [{"color": "text", "value": None}],
     decimals=0, color_mode="value")
timeseries("Oldest waiting payment",
           "How long ago the oldest waiting payment was received. Normally under a minute. The PaymentsStuck "
           "alert pages when it stays above 10 minutes (red line) for 2 minutes.",
           grid(5, 17, 10, 7), [(f"max(payments_waiting_oldest_age_seconds{{{P}}})", "oldest")], "s",
           red_line=600)
timeseries("Booking conflicts per second",
           "Optimistic locking: another payment changed the same account first, so the booking was retried "
           "(up to 8 tries). Gave up: left VALIDATED for the catch-up job.",
           grid(15, 17, 9, 7),
           [(f"sum(rate(payments_booking_conflicts_total{{{P}}}[{RI}]))", "conflict, retried"),
            (f"sum(rate(payments_booking_gave_up_total{{{P}}}[{RI}]))", "gave up")], "ops")

# --- Core banking --------------------------------------------------------------------------------------
row("Core banking", 24)
panels.append({
    "id": nid(), "type": "state-timeline", "title": "Circuit breaker",
    "description": "Closed: calls go to core banking. Open: calls are refused at once for 10 s and payments "
                   "wait as RECEIVED. Half-open: a few trial calls decide whether to close again.",
    "datasource": DS, "gridPos": grid(0, 25, 8, 7),
    "targets": targets([(f'max(resilience4j_circuitbreaker_state{{{P}, name="coreBanking", state="open"}}) * 2 '
                         f'+ max(resilience4j_circuitbreaker_state{{{P}, name="coreBanking", state="half_open"}})',
                         "coreBanking")]),
    # Fixed colour, not "thresholds": in thresholds mode a state timeline labels each stretch with its
    # threshold range ("-inf+") instead of the value mappings below.
    "fieldConfig": {"defaults": {
        "color": {"mode": "fixed", "fixedColor": "green"},
        "mappings": [{"type": "value", "options": {
            "0": {"text": "closed", "color": "green", "index": 0},
            "1": {"text": "half-open", "color": "orange", "index": 1},
            "2": {"text": "open", "color": "red", "index": 2}}}],
        "custom": {"fillOpacity": 80, "lineWidth": 0}}, "overrides": []},
    "options": {"mergeValues": True, "showValue": "auto", "alignValue": "center", "rowHeight": 0.8,
                "legend": {"showLegend": False}, "tooltip": {"mode": "single"}}})
timeseries("Calls to core banking per second",
           "Each attempt, by outcome (a retry is a second call). Refused: the open breaker answered for core "
           "banking, without a call.",
           grid(8, 25, 8, 7),
           [(f"sum by (outcome) (rate(payments_corebanking_requests_seconds_count{{{P}}}[{RI}]))", "{{outcome}}"),
            (f"sum(rate(resilience4j_circuitbreaker_not_permitted_calls_total{{{P}}}[{RI}]))", "refused by the breaker")],
           "ops")
timeseries("Core banking latency (p95)",
           "95th percentile of one call, as this service sees it. Calls give up after 2 s (read timeout).",
           grid(16, 25, 8, 7),
           [(f"histogram_quantile(0.95, sum by (le) (rate(payments_corebanking_requests_seconds_bucket{{{P}}}[{RI}])))",
             "p95")], "s")

# --- Events --------------------------------------------------------------------------------------------
row("Events: outbox, Kafka, reporting", 32)
timeseries("Outbox: events not on Kafka yet",
           "PaymentCreated events written with their payment but not yet acknowledged by Kafka. The relay runs "
           "every 500 ms, so this stays near 0 unless Kafka is down.",
           grid(0, 33, 8, 7), [(f"max(payments_outbox_pending{{{P}}})", "pending")], "none", decimals=0)
timeseries("Outbox: oldest unpublished event",
           "How long the oldest unpublished event has waited. Reports are that late; no money is affected, "
           "so this is not a 3 a.m. alert.",
           grid(8, 33, 8, 7), [(f"max(payments_outbox_oldest_age_seconds{{{P}}})", "oldest")], "s")
timeseries("Events per second",
           "Published: acknowledged by Kafka. Send failures: retried on the next run. Consumed: counted by the "
           "reporting consumer, or skipped as a duplicate (same event id seen before).",
           grid(16, 33, 8, 7),
           [(f"sum(rate(payments_outbox_published_total{{{P}}}[{RI}]))", "published"),
            (f"sum(rate(payments_outbox_publish_failures_total{{{P}}}[{RI}]))", "send failures"),
            (f"sum by (result) (rate(payments_events_consumed_total{{{P}}}[{RI}]))", "consumed: {{result}}")],
           "ops")

dashboard = {
    "uid": "payments", "title": "Payments service", "tags": ["payments", "p02"],
    "description": "On-call view of the payments service. Generated by infra/grafana/make_dashboard.py: edit that.",
    "timezone": "browser", "schemaVersion": 41, "version": 1, "editable": False, "graphTooltip": 1,
    "refresh": "10s", "time": {"from": "now-30m", "to": "now"},
    "links": [{"title": "Prometheus alerts", "type": "link", "url": "http://localhost:9090/alerts",
               "targetBlank": True, "icon": "bolt"}],
    "annotations": {"list": [{"builtIn": 1, "datasource": {"type": "grafana", "uid": "-- Grafana --"},
                              "enable": True, "hide": True, "iconColor": "rgba(0, 211, 255, 1)",
                              "name": "Annotations & Alerts", "type": "dashboard"}]},
    "templating": {"list": []}, "panels": panels,
}
out = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else pathlib.Path(__file__).parent / "dashboards" / "payments.json"
# Bytes, not write_text: on Windows text mode turns every newline into CR LF, and the file would differ by OS.
out.write_bytes((json.dumps(dashboard, indent=2, ensure_ascii=True) + "\n").encode("utf-8"))
print(f"wrote {out}: {sum(1 for p in panels if p['type'] != 'row')} panels in "
      f"{sum(1 for p in panels if p['type'] == 'row')} rows")
