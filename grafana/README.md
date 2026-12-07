# Observability starter kit

Starter Prometheus and Grafana configuration for the matching engine's cluster nodes on one host.

- `prometheus.yml`: scrapes the cluster nodes (`/metrics` on `CLUSTER_PORT_BASE + nodeId x CLUSTER_PORT_STRIDE + 6`; the targets are the single-host layout, base 9000, stride 100).
- `alerts.yml`: starter alert rules (leader, snapshot age, egress drops).
- `openexchange-dashboard.json`: import into Grafana and pick the Prometheus datasource.

Engine metrics are plain long counters and a preallocated histogram written on the cluster thread and read by the scraper thread, so metrics add no allocation or locking to the matching path (see `NodeMetrics`).
