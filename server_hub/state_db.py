"""SQLite state store for incremental scraping, deduplication, and DEAD blacklisting."""
import sqlite3
import threading
import time
from pathlib import Path


class StateDB:
    """Thread-safe persistent SQLite store for seen configs, DEAD blacklist, and host checks."""

    def __init__(self, db_path):
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self.conn = sqlite3.connect(str(self.db_path), timeout=30.0, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        self._init_schema()

    def _init_schema(self):
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS seen_configs (
                config_hash TEXT PRIMARY KEY,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                proto TEXT NOT NULL,
                subnet24 TEXT NOT NULL,
                status TEXT NOT NULL,
                reason TEXT NOT NULL DEFAULT '',
                speed_bps INTEGER NOT NULL DEFAULT 0,
                rtt_ms INTEGER NOT NULL DEFAULT 0,
                uri TEXT NOT NULL DEFAULT '',
                first_seen INTEGER NOT NULL,
                last_seen INTEGER NOT NULL,
                fail_count INTEGER NOT NULL DEFAULT 0,
                speed_checked_at INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_seen_status ON seen_configs(status);
            CREATE INDEX IF NOT EXISTS idx_seen_hostport ON seen_configs(host, port, status);

            CREATE TABLE IF NOT EXISTS host_check_cache (
                cache_key TEXT PRIMARY KEY,
                ok INTEGER NOT NULL,
                checked_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS source_stats (
                source_url TEXT PRIMARY KEY,
                fetches INTEGER NOT NULL DEFAULT 0,
                ok_fetches INTEGER NOT NULL DEFAULT 0,
                iran_passed INTEGER NOT NULL DEFAULT 0,
                consecutive_fails INTEGER NOT NULL DEFAULT 0,
                last_fetch_ts INTEGER NOT NULL DEFAULT 0,
                cooldown_until INTEGER NOT NULL DEFAULT 0
            );
            """
        )
        cols = {r["name"] for r in self.conn.execute("PRAGMA table_info(seen_configs)").fetchall()}
        if "speed_checked_at" not in cols:
            self.conn.execute("ALTER TABLE seen_configs ADD COLUMN speed_checked_at INTEGER NOT NULL DEFAULT 0")
        self.conn.commit()

    def close(self):
        self.conn.close()

    def counts(self):
        rows = self.conn.execute(
            "SELECT status, COUNT(*) AS cnt FROM seen_configs GROUP BY status"
        ).fetchall()
        by_status = {r["status"]: r["cnt"] for r in rows}
        dead_total = by_status.get("dead", 0) + by_status.get("slow", 0)
        active_total = by_status.get("active", 0)
        seen_total = sum(by_status.values())
        return {
            "seen_total": seen_total,
            "dead_total": dead_total,
            "active_total": active_total,
            "by_status": by_status,
        }

    def dead_endpoint_set(self, min_fails=2, max_age_sec=None, now=None):
        """Return (host, port) pairs that repeatedly failed with 'dead' status recently and have zero active configs."""
        where_clause = ""
        params = []
        if max_age_sec is not None:
            cutoff = int(now or time.time()) - int(max_age_sec)
            where_clause = "WHERE status = 'active' OR last_seen >= ?"
            params.append(cutoff)
        params.append(min_fails)
        rows = self.conn.execute(
            f"""
            SELECT host, port
            FROM seen_configs
            {where_clause}
            GROUP BY host, port
            HAVING SUM(CASE WHEN status = 'active' THEN 1 ELSE 0 END) = 0
               AND SUM(CASE WHEN status = 'dead' THEN fail_count ELSE 0 END) >= ?
            """,
            params,
        ).fetchall()
        return {(r["host"], r["port"]) for r in rows}

    def lookup_hashes(self, hashes):
        """Return dict config_hash -> status for any hashes already in seen_configs."""
        return {k: st for k, (st, _ts) in self.lookup_hash_states(hashes).items()}

    def lookup_hash_states(self, hashes):
        """Return dict config_hash -> (status, last_seen) for any hashes in seen_configs."""
        found = {}
        hash_list = list(hashes)
        for i in range(0, len(hash_list), 500):
            chunk = hash_list[i : i + 500]
            placeholders = ",".join("?" for _ in chunk)
            rows = self.conn.execute(
                f"SELECT config_hash, status, last_seen FROM seen_configs WHERE config_hash IN ({placeholders})",
                chunk,
            ).fetchall()
            for r in rows:
                found[r["config_hash"]] = (r["status"], int(r["last_seen"] or 0))
        return found

    def load_active_items(self, parser_fn, with_timestamps: bool = False):
        """Load active nodes from previous runs ordered by speed_bps descending."""
        rows = self.conn.execute(
            "SELECT uri, rtt_ms, speed_bps, last_seen, speed_checked_at, fail_count "
            "FROM seen_configs WHERE status = 'active' AND uri != '' ORDER BY speed_bps DESC"
        ).fetchall()
        items = []
        for r in rows:
            p = parser_fn(r["uri"])
            if p:
                rtt = max(1, int(r["rtt_ms"] or 100))
                spd = int(r["speed_bps"] or 0)
                if with_timestamps:
                    items.append((
                        r["uri"],
                        p,
                        rtt,
                        spd,
                        int(r["last_seen"] or 0),
                        int(r["speed_checked_at"] or 0),
                        int(r["fail_count"] or 0),
                    ))
                else:
                    items.append((r["uri"], p, rtt, spd))
        return items

    def record_active_grace(self, config_hash: str, reason: str, now=None):
        """Record a first transient miss while keeping a previously active node in the active pool for 1 grace cycle."""
        ts = int(now or time.time())
        self.conn.execute(
            "UPDATE seen_configs SET last_seen = ?, fail_count = fail_count + 1, reason = ? "
            "WHERE config_hash = ? AND status = 'active'",
            (ts, reason, config_hash),
        )
        self.conn.commit()

    def record_outcomes(self, records, now=None):
        """Upsert outcomes: 10-tuple (..., uri) or 11-tuple (..., uri, speed_measured)."""
        if not records:
            return
        ts = int(now or time.time())
        sql = (
            """
            INSERT INTO seen_configs (
                config_hash, host, port, proto, subnet24, status, reason,
                speed_bps, rtt_ms, uri, first_seen, last_seen, fail_count, speed_checked_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(config_hash) DO UPDATE SET
                status = excluded.status,
                reason = excluded.reason,
                speed_bps = excluded.speed_bps,
                rtt_ms = excluded.rtt_ms,
                uri = CASE WHEN excluded.status = 'active' THEN excluded.uri ELSE '' END,
                last_seen = excluded.last_seen,
                fail_count = CASE
                    WHEN excluded.status = 'active' THEN 0
                    ELSE seen_configs.fail_count + 1
                END,
                speed_checked_at = CASE
                    WHEN excluded.speed_checked_at > 0 THEN excluded.speed_checked_at
                    WHEN excluded.status = 'active' THEN seen_configs.speed_checked_at
                    ELSE 0
                END
            """
        )
        rows = []
        for rec in records:
            if len(rec) >= 11:
                chash, host, port, proto, s24, status, reason, speed_bps, rtt_ms, uri, speed_measured = rec[:11]
            else:
                chash, host, port, proto, s24, status, reason, speed_bps, rtt_ms, uri = rec
                speed_measured = status == "active"
            fail_inc = 0 if status == "active" else 1
            stored_uri = uri if status == "active" else ""
            spd_ts = ts if (status == "active" and speed_measured) else 0
            rows.append((chash, host, int(port), proto, s24, status, reason, int(speed_bps), int(rtt_ms), stored_uri, ts, ts, fail_inc, spd_ts))
        self.conn.executemany(sql, rows)
        self.conn.commit()

    def reset_all(self):
        """Clear discovered configs, DEAD/SLOW blacklist, and Iran host check cache."""
        self.conn.execute("DELETE FROM seen_configs")
        self.conn.execute("DELETE FROM host_check_cache")
        self.conn.commit()
        self.conn.execute("VACUUM")

    def get_host_check(self, cache_key, ok_ttl=10800, fail_ttl=86400, now=None):
        score = self.get_host_check_score(cache_key, ok_ttl=ok_ttl, fail_ttl=fail_ttl, now=now)
        if score is None:
            return None
        return score > 0.0

    def get_host_check_score(self, cache_key, ok_ttl=10800, fail_ttl=86400, now=None):
        ts = int(now or time.time())
        with self._lock:
            row = self.conn.execute(
                "SELECT ok, checked_at FROM host_check_cache WHERE cache_key = ?",
                (cache_key,),
            ).fetchone()
        if not row:
            return None
        age = ts - int(row["checked_at"])
        ttl = ok_ttl if row["ok"] else fail_ttl
        if 0 <= age <= ttl:
            raw_ok = int(row["ok"])
            if raw_ok <= 0:
                return 0.0
            return min(1.0, max(0.01, raw_ok / 100.0))
        return None

    def blocked_iran_host_keys(self, fail_ttl=86400, now=None) -> set[str]:
        """Return cache_keys recently confirmed blocked in Iran (ok <= 0 within fail_ttl)."""
        ts = int(now or time.time())
        cutoff = ts - int(fail_ttl)
        with self._lock:
            rows = self.conn.execute(
                "SELECT cache_key FROM host_check_cache WHERE ok <= 0 AND checked_at >= ? AND checked_at <= ?",
                (cutoff, ts),
            ).fetchall()
        return {str(r["cache_key"]) for r in rows}

    def set_host_check(self, cache_key, ok, now=None, score_pct=None):
        ts = int(now or time.time())
        if not ok:
            stored = 0
        elif score_pct is not None:
            stored = max(1, min(100, int(score_pct)))
        elif isinstance(ok, int) and not isinstance(ok, bool):
            stored = max(1, min(100, int(ok)))
        else:
            stored = 100
        with self._lock:
            self.conn.execute(
                """
                INSERT INTO host_check_cache (cache_key, ok, checked_at)
                VALUES (?, ?, ?)
                ON CONFLICT(cache_key) DO UPDATE SET ok = excluded.ok, checked_at = excluded.checked_at
                """,
                (cache_key, stored, ts),
            )
            self.conn.commit()

    def record_source_result(self, source_url: str, ok: bool, now=None):
        ts = int(now or time.time())
        with self._lock:
            row = self.conn.execute(
                "SELECT consecutive_fails FROM source_stats WHERE source_url = ?",
                (source_url,),
            ).fetchone()
            fails = 0 if ok else (int(row["consecutive_fails"]) + 1 if row else 1)
            cooldown = (ts + 6 * 3600) if fails >= 3 else 0
            self.conn.execute(
                """
                INSERT INTO source_stats (
                    source_url, fetches, ok_fetches, iran_passed, consecutive_fails, last_fetch_ts, cooldown_until
                ) VALUES (?, 1, ?, 0, ?, ?, ?)
                ON CONFLICT(source_url) DO UPDATE SET
                    fetches = source_stats.fetches + 1,
                    ok_fetches = source_stats.ok_fetches + excluded.ok_fetches,
                    consecutive_fails = excluded.consecutive_fails,
                    last_fetch_ts = excluded.last_fetch_ts,
                    cooldown_until = excluded.cooldown_until
                """,
                (source_url, 1 if ok else 0, fails, ts, cooldown),
            )
            self.conn.commit()

    def get_cooled_down_sources(self, now=None) -> set[str]:
        ts = int(now or time.time())
        with self._lock:
            rows = self.conn.execute(
                "SELECT source_url FROM source_stats WHERE cooldown_until > ?",
                (ts,),
            ).fetchall()
        return {str(r["source_url"]) for r in rows}
