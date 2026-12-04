# Grafana dashboard specification

Optional Prometheus scrape: protected `/actuator/prometheus` on Host B using a revocable admin credential from a protected secret store. Do not put credentials in dashboard JSON or labels.

Panels: registered agents (`modsync_agents_registered`), registered devices (`modsync_devices_registered`, not a live connection count), stale inventories (`modsync_inventory_stale`), oldest inventory age (`modsync_inventory_oldest_age_seconds`), Spring HTTP latency/errors, Hikari active/pending connections, JVM RSS/CPU and database health. Display published revisions/agent heartbeat timestamps from authenticated APIs where not yet exported as per-resource gauges.

Publication and resolution meters: `modsync_publication_outcomes_total{outcome}` (reviews are `outcome="REVIEW_REQUIRED"`), `modsync_publication_files_total{result}` (`user_created`, `verified` from the knowledge base, `identified` by Modrinth, `not_found`, `unavailable`), `modsync_publication_resolution_seconds`, `modsync_usercreated_registered` (enabled registrations), `modsync_modrinth_requests_total`, `modsync_modrinth_failures_total` and `modsync_modrinth_cache_total{result}` (`hit`, `miss`, per identified hash). The auto-resolution rate is `verified` plus `identified` over all files. A tagged counter appears after its first event, and counters restart with the server.

Alert when backend readiness fails, inventories become stale or database pool waits rise. Current metrics are a baseline; dedicated Modrinth/download/synchronization outcome counters and measured remote-agent resource metrics remain outstanding. Never add full local paths or bearer tokens as labels.
