"""Offline unit tests for server_hub incremental dedup, DEAD blacklist, URI parsing, and Telegram status reporting."""
import base64
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from server_hub.collector import (  # noqa: E402
    deduplicate_and_filter_incremental,
    normalize_raw_url,
    raw_to_jsdelivr,
    rebrand_uri,
    sample_uris_from_feed,
)
from server_hub.state_db import StateDB  # noqa: E402
from server_hub.xray_probe import full_identity, parse_uri, probe_throughput_sync, uri_to_xray_outbound  # noqa: E402


class ServerHubTests(unittest.TestCase):
    def test_dedup_incremental_and_dead_blacklist(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                u1 = "vless://11111111-1111-1111-1111-111111111111@198.51.100.10:443?type=tcp&security=reality&pbk=abc&sni=www.google.com#R1"
                u1_dup_remark = "vless://11111111-1111-1111-1111-111111111111@198.51.100.10:443?sni=www.google.com&security=reality&pbk=abc&type=tcp#DifferentRemark"
                u_dead = "vless://22222222-2222-2222-2222-222222222222@198.51.100.11:443?type=tcp&security=tls&sni=cdn.cloudflare.com#Dead"
                u_active = "vless://33333333-3333-3333-3333-333333333333@198.51.100.12:443?type=ws&security=tls&sni=ws.cloudflare.com#Active"
                u_self = "vless://44444444-4444-4444-4444-444444444444@31.56.7.237:443?type=tcp&security=reality&pbk=abc&sni=www.google.com#Self"

                # Mark u_dead as dead and u_active as active from a prior hour
                db.record_outcomes([
                    (full_identity(u_dead), "198.51.100.11", 443, "vless", "198.51.100.0/24", "dead", "tcp_fail", 0, 0, u_dead),
                    (full_identity(u_active), "198.51.100.12", 443, "vless", "198.51.100.0/24", "active", "ok", 1_500_000, 90, u_active),
                ])

                res = deduplicate_and_filter_incremental([u1, u1_dup_remark, u_dead, u_active, u_self], db)
                self.assertEqual(res["dedup_total"], 3)  # u1_dup_remark collapsed + u_self rejected
                self.assertEqual(res["skipped_dead"], 1)
                self.assertEqual(res["skipped_known"], 1)
                self.assertEqual(len(res["new_candidates"]), 1)
                self.assertEqual(res["new_candidates"][0][0], u1)
            finally:
                db.close()

    def test_self_ip_rejected(self):
        self.assertIsNone(parse_uri("vless://uuid@31.56.7.237:443?type=tcp&security=reality&pbk=xyz&sni=www.google.com"))
        self.assertIsNone(parse_uri("vless://uuid@31.56.7.99:443?type=tcp&security=tls&sni=cdn.cloudflare.com"))

    def test_vmess_rebrand_preserves_utf8_flags_and_canonical_identity(self):
        vm1 = "vmess://" + base64.b64encode(json.dumps({"v": "2", "ps": "A", "add": "203.0.113.5", "port": "443", "id": "uid-1", "net": "ws", "tls": "tls", "sni": "cdn.cloudflare.com"}).encode()).decode()
        vm2 = "vmess://" + base64.b64encode(json.dumps({"v": "2", "ps": "B", "add": "203.0.113.5", "port": "443", "id": "uid-1", "net": "ws", "tls": "tls", "sni": "cdn.cloudflare.com"}).encode()).decode()
        self.assertEqual(full_identity(vm1), full_identity(vm2))
        p = parse_uri(vm1)
        self.assertIsNotNone(p)
        out_uri = rebrand_uri(vm1, 1, p, ("🇩🇪", "DE", "Germany"), 1_500_000)
        dec = json.loads(base64.b64decode(out_uri[8:]).decode("utf-8"))
        self.assertIn("🇩🇪", dec["ps"])
        self.assertIn("1464KB/s", dec["ps"])

    def test_removed_protocols_are_rejected_and_vless_conversion_works(self):
        # Hysteria2, WireGuard, AmneziaWG and MASQUE are no longer accepted.
        # Hysteria2 is back in the supported set; only WireGuard/MASQUE/Outline stay removed.
        for removed in (
            "wireguard://key@198.51.100.20:51820?publickey=pub",
            "wg://key@198.51.100.20:51820?publickey=pub",
            "awg://key@198.51.100.20:51820?publickey=pub",
            "masque://key@198.51.100.20:1701?sni=consumer-masque.cloudflareclient.com",
        ):
            self.assertIsNone(parse_uri(removed))
            self.assertIsNone(uri_to_xray_outbound(removed, "out_removed"))

        hy2 = "hysteria2://pass123@198.51.100.20:9444?sni=bing.com&pinSHA256=abcd1234"
        self.assertIsNotNone(parse_uri(hy2))
        out_hy2 = uri_to_xray_outbound(hy2, "out_hy2")
        self.assertIsNotNone(out_hy2)
        self.assertEqual(out_hy2["protocol"], "hysteria")

        vless_tls = "vless://uid@198.51.100.21:443?type=ws&security=tls&sni=cdn.cloudflare.com&path=/ws"
        out_v = uri_to_xray_outbound(vless_tls, "out_1", use_tls_fragment=True)
        self.assertIsNotNone(out_v)
        self.assertIn("finalmask", out_v["streamSettings"])

    def test_dead_endpoint_blocks_future_variants(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                u_a = "vless://aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa@203.0.113.99:443?type=tcp&security=tls&sni=a.cloudflare.com#A"
                u_b = "vless://bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb@203.0.113.99:443?type=tcp&security=tls&sni=b.cloudflare.com#B"
                u_c = "vless://cccccccc-cccc-cccc-cccc-cccccccccccc@203.0.113.99:443?type=tcp&security=tls&sni=c.cloudflare.com#C"
                db.record_outcomes([
                    (full_identity(u_a), "203.0.113.99", 443, "vless", "203.0.113.0/24", "dead", "tcp_fail", 0, 0, u_a),
                    (full_identity(u_b), "203.0.113.99", 443, "vless", "203.0.113.0/24", "dead", "tcp_fail", 0, 0, u_b),
                ])
                res = deduplicate_and_filter_incremental([u_c], db)
                self.assertEqual(res["skipped_dead"], 1)
                self.assertEqual(len(res["new_candidates"]), 0)
            finally:
                db.close()

    def test_probe_throughput_rejects_short_payload(self):
        class FakeResp:
            status = 200
            def getheader(self, k, d=""):
                if k.lower() == "content-type":
                    return "application/octet-stream"
                return d
            def read1(self, n):
                return b""
            def close(self):
                pass
        class FakeConn:
            sock = mock.MagicMock()
            def set_tunnel(self, h, p): pass
            def request(self, m, p, headers=None): pass
            def getresponse(self): return FakeResp()
            def close(self): pass

        with mock.patch("http.client.HTTPSConnection", return_value=FakeConn()):
            self.assertEqual(probe_throughput_sync(24000), 0)

    def test_check_host_verify_tcp_distinguishes_rate_limit_and_caches(self):
        from server_hub.xray_probe import check_host_verify_tcp
        import urllib.error, io

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                err_429 = urllib.error.HTTPError("https://check-host.net/check-tcp", 429, "Too Many Requests", {}, io.BytesIO(b""))
                self.addCleanup(err_429.close)
                with mock.patch("urllib.request.urlopen", side_effect=[err_429, err_429, err_429]), \
                        mock.patch("time.sleep"):
                    self.assertIsNone(check_host_verify_tcp("198.51.100.5", 443, state_db=db))
                    self.assertIsNone(db.get_host_check("tcp:198.51.100.5:443"))

                class FakeResp:
                    def __init__(self, obj):
                        self._b = json.dumps(obj).encode("utf-8")
                    def read(self): return self._b
                    def __enter__(self): return self
                    def __exit__(self, *a): return False

                init_ok = {"ok": 1, "request_id": "r1", "nodes": {"ir1.node.check-host.net": ["ir", "Iran", "Tehran"]}}
                poll_ok = {"ir1.node.check-host.net": [{"time": 0.04, "address": "198.51.100.5"}]}
                with mock.patch("urllib.request.urlopen", side_effect=[FakeResp(init_ok), FakeResp(poll_ok)]) as net, \
                        mock.patch("time.sleep"):
                    self.assertTrue(check_host_verify_tcp("198.51.100.5", 443, state_db=db))
                    self.assertEqual(net.call_count, 2)
                    # Second call hits SQLite cache with zero network calls
                    self.assertTrue(check_host_verify_tcp("198.51.100.5", 443, state_db=db))
                    self.assertEqual(net.call_count, 2)
            finally:
                db.close()

    def test_non_prejudicial_global_ranking(self):
        from server_hub.collector import MOBILE_FEED_LIMIT, interleave_diverse_prefixes
        # Ensure collector does not have any europe_only filter function or geographic penalty
        import server_hub.collector as col
        src_text = Path(col.__file__).read_text(encoding="utf-8")
        self.assertNotIn("europe_only", src_text)
        self.assertGreater(MOBILE_FEED_LIMIT, 0)

        # Even if low-ping local /16 servers arrive first, interleave_diverse_prefixes gives distant regions immediate representation
        eu_fast_ping = [("u_eu1", ("vless", "5.1.10.1", 443), 14), ("u_eu2", ("vless", "5.1.20.2", 443), 12)]
        us_high_ping = [("u_us1", ("vless", "104.20.1.1", 443), 240)]
        ordered = interleave_diverse_prefixes(eu_fast_ping + us_high_ping)
        # Inside /16 bucket 5.1, faster 12ms u_eu2 sorts first; then round-robin immediately picks 104.20 before second 5.1 node
        self.assertEqual([x[0] for x in ordered], ["u_eu2", "u_us1", "u_eu1"])
        ordered_keep = interleave_diverse_prefixes(eu_fast_ping + us_high_ping, keep_order=True)
        self.assertEqual([x[0] for x in ordered_keep], ["u_eu1", "u_us1", "u_eu2"])

    def test_tg_reporter_respects_429_retry_after(self):
        from server_hub.tg_reporter import TelegramStatusReporter
        import urllib.error, io

        with tempfile.TemporaryDirectory() as tmp:
            src_file = Path(tmp) / "tg.json"
            src_file.write_text('{"endpoints/push_status":"export default () => ({})"}', encoding="utf-8")
            rep = TelegramStatusReporter(token="app123:secret", sources_path=src_file, interval_sec=10.0)
            err_429 = urllib.error.HTTPError(
                "https://cloud.telegram.org/app123/manage/run",
                429,
                "Too Many Requests",
                {},
                io.BytesIO(b'{"error":"Too many requests: retry after 2"}'),
            )
            self.addCleanup(err_429.close)

            class OkResp:
                def read(self):
                    return json.dumps({"ok": True, "result": {"ok": True}}).encode("utf-8")
                def __enter__(self): return self
                def __exit__(self, *a): return False

            with mock.patch("urllib.request.urlopen", side_effect=[err_429, OkResp()]) as net, \
                    mock.patch("time.sleep") as slp:
                res = rep.push_sync({"stage": "done"}, retries=2)
                self.assertEqual(res, {"ok": True})
                self.assertEqual(net.call_count, 2)
                self.assertTrue(slp.called)
                self.assertGreater(rep.interval_sec, 10.0)

    def test_recheck_active_pool_runs_tcp_first_and_reranks(self):
        from server_hub.collector import _recheck_active_pool
        from server_hub.tg_reporter import TelegramStatusReporter

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                u_dead_tcp = "vless://11111111-1111-1111-1111-111111111111@198.51.100.51:443?type=tcp&security=tls&sni=a.cloudflare.com#A"
                u_slow = "vless://22222222-2222-2222-2222-222222222222@198.51.100.52:443?type=tcp&security=tls&sni=b.cloudflare.com#B"
                u_fast = "vless://33333333-3333-3333-3333-333333333333@198.51.100.53:443?type=tcp&security=tls&sni=c.cloudflare.com#C"
                active = [
                    (u_dead_tcp, parse_uri(u_dead_tcp), 50, 2_000_000),
                    (u_slow, parse_uri(u_slow), 60, 2_000_000),
                    (u_fast, parse_uri(u_fast), 70, 2_000_000),
                ]
                reporter = TelegramStatusReporter(token="", sources_path=None)

                async def fake_tcp(pairs, **kw):
                    # First item TCP fails; second & third TCP pass
                    return [-1, 45, 30]

                xray_batches = []
                def fake_xray(batch, xray_bin, probe_fn, **kw):
                    xray_batches.append([it[0] for it in batch])
                    if len(xray_batches) == 1:
                        # google_204: only TCP-alive nodes should enter Xray!
                        return [(it, 80) for it in batch]
                    # 1 MiB speed check: u_slow dropped to 400KB/s, u_fast is 3.5MB/s
                    return [(batch[0], 400_000), (batch[1], 3_500_000)]

                with mock.patch("server_hub.collector.check_tcp_async", side_effect=fake_tcp), \
                        mock.patch("server_hub.collector.run_xray_batch_probe", side_effect=fake_xray):
                    surviving, dead_added = _recheck_active_pool(active, "xray", db, reporter)

                # u_dead_tcp must never be sent to Xray!
                self.assertEqual(xray_batches[0], [u_slow, u_fast])
                # Zero-Grace Publishing: failed nodes are NOT published into surviving feed.
                self.assertEqual(dead_added, 1)
                self.assertEqual(len(surviving), 1)
                self.assertEqual(surviving[0][0], u_fast)
                self.assertEqual(surviving[0][3], 3_500_000)
                counts = db.counts()
                self.assertEqual(counts["by_status"].get("dead") or 0, 0)
                self.assertEqual(counts["by_status"].get("slow"), 1)
                self.assertEqual(counts["by_status"].get("active"), 1)
            finally:
                db.close()

    def test_url_normalization_and_balanced_feed_sampling(self):
        self.assertEqual(
            normalize_raw_url("https://github.com/Au1rxx/free-vpn-subscriptions/raw/main/output/v2ray-base64.txt"),
            "https://raw.githubusercontent.com/Au1rxx/free-vpn-subscriptions/main/output/v2ray-base64.txt",
        )
        self.assertEqual(
            normalize_raw_url("https://raw.githubusercontent.com/SoliSpirit/v2ray-configs/refs/heads/main/Protocols/ss.txt"),
            "https://raw.githubusercontent.com/SoliSpirit/v2ray-configs/main/Protocols/ss.txt",
        )
        self.assertEqual(
            raw_to_jsdelivr("https://raw.githubusercontent.com/SoliSpirit/v2ray-configs/refs/heads/main/Protocols/ss.txt"),
            "https://cdn.jsdelivr.net/gh/SoliSpirit/v2ray-configs@main/Protocols/ss.txt",
        )
        self.assertIsNone(raw_to_jsdelivr("https://raw.githubusercontent.com/wiki/gfpcom/free-proxy-list/lists/ss.txt"))

        # Even if 200 unique vmess URIs appear first, stratified feed sampling picks trailing vless and hy2 too.
        lines = [
            f"vmess://{base64.b64encode(json.dumps({'add': f'198.51.100.{i % 250 + 1}', 'port': 443 + i}).encode()).decode()}#{i}"
            for i in range(200)
        ] + [
            "vless://11111111-1111-1111-1111-111111111111@198.51.100.1:443#V1",
            "trojan://pw@198.51.100.2:443?security=tls&sni=bing.com#T1",
            "ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpw@198.51.100.3:8388#S1",
            "hysteria2://pw@198.51.100.4:443?sni=bing.com#H1",
        ]
        sampled = sample_uris_from_feed("\n".join(lines), limit=10)
        self.assertEqual(len(sampled), 10)
        self.assertTrue(any(u.startswith("vless://") for u in sampled))
        self.assertTrue(any(u.startswith("trojan://") for u in sampled))
        self.assertTrue(any(u.startswith("ss://") for u in sampled))
        self.assertTrue(any(u.startswith("hysteria2://") for u in sampled))

    def test_parse_uri_rejects_mislabeled_ss_and_legacy_ciphers(self):
        # Mislabeled VLESS as ss:// with security=reality must be rejected early
        self.assertIsNone(parse_uri("ss://081d669a-c84f-4e4c-b312-bbeac59a85b9@198.51.100.5:443?encryption=none&security=reality&sni=google.com"))
        # Unsupported legacy chacha20-ietf (missing -poly1305)
        legacy = base64.urlsafe_b64encode(b"chacha20-ietf:secret").decode().rstrip("=")
        self.assertIsNone(parse_uri(f"ss://{legacy}@198.51.100.5:8388"))
        # Valid AEAD SS passes cleanly
        good = base64.urlsafe_b64encode(b"chacha20-ietf-poly1305:secret").decode().rstrip("=")
        self.assertIsNotNone(parse_uri(f"ss://{good}@198.51.100.5:8388"))

    def test_traffic_tracker_accumulates_and_handles_reboot_wrap(self):
        from server_hub.traffic import TrafficTracker

        with tempfile.TemporaryDirectory() as tmp:
            tpath = Path(tmp) / "traffic.json"
            readings = iter([("ens3", 10 * 1024 * 1024), ("ens3", 15 * 1024 * 1024), ("ens3", 3 * 1024 * 1024)])
            tracker = TrafficTracker(tpath, reader_fn=lambda _: next(readings))
            s1 = tracker.sample(start_run=True)
            self.assertEqual(s1["runTrafficMb"], 0)
            self.assertEqual(s1["totalTrafficMb"], 10)
            s2 = tracker.sample(start_run=False)
            self.assertEqual(s2["runTrafficMb"], 5)
            self.assertEqual(s2["todayTrafficMb"], 5)
            self.assertEqual(s2["totalTrafficMb"], 15)
            # Simulated NIC reboot counter reset (3 MiB < previous 15 MiB -> add 3 MiB)
            s3 = tracker.sample(start_run=False)
            self.assertEqual(s3["runTrafficMb"], 8)
            self.assertEqual(s3["todayTrafficMb"], 8)
            self.assertEqual(s3["totalTrafficMb"], 18)

    def test_recheck_light_latency_skips_1mib_and_updates_rtt(self):
        from server_hub.collector import _recheck_active_pool
        from server_hub.tg_reporter import TelegramStatusReporter

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                u1 = "vless://11111111-1111-1111-1111-111111111111@198.51.100.61:443?type=tcp&security=tls&sni=a.cloudflare.com#A"
                u2 = "vless://22222222-2222-2222-2222-222222222222@198.51.100.62:443?type=tcp&security=tls&sni=b.cloudflare.com#B"
                active = [
                    (u1, parse_uri(u1), 120, 2_500_000),
                    (u2, parse_uri(u2), 90, 3_000_000),
                ]
                reporter = TelegramStatusReporter(token="", sources_path=None)

                async def fake_tcp(pairs, **kw):
                    return [40, 35]

                def fake_xray(batch, xray_bin, probe_fn, **kw):
                    # Only u1 passes Xray real-ping 204 latency (55ms); u2 fails both initial and retry 204
                    return [(it, 55) for it in batch if it[0] == u1]

                with mock.patch("server_hub.collector.check_tcp_async", side_effect=fake_tcp), \
                        mock.patch("server_hub.collector.run_xray_batch_probe", side_effect=fake_xray), \
                        mock.patch("server_hub.collector.probe_throughput_sync") as tp_mock:
                    surviving, dead_added = _recheck_active_pool(
                        [
                            (u1, parse_uri(u1), 120, 2_500_000, 0, 0, 0),
                            (u2, parse_uri(u2), 90, 3_000_000, 0, 0, 1),  # 2nd consecutive miss -> evicted
                        ],
                        "xray",
                        db,
                        reporter,
                        light_latency_only=True,
                    )

                tp_mock.assert_not_called()
                self.assertEqual(dead_added, 1)
                self.assertEqual(len(surviving), 1)
                self.assertEqual(surviving[0][0], u1)
                self.assertEqual(surviving[0][2], 55)
                self.assertEqual(surviving[0][3], 2_500_000)
            finally:
                db.close()

    def test_command_sync_resets_state_db_when_seq_ahead(self):
        from server_hub.command_sync import poll_and_apply_commands

        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "state.db"
            tg_src = Path(tmp) / "tg.json"
            tg_src.write_text('{"endpoints/push_status":"export default () => ({})"}', encoding="utf-8")
            db = StateDB(db_path)
            u = "vless://11111111-1111-1111-1111-111111111111@198.51.100.70:443?type=tcp&security=tls&sni=a.cloudflare.com#A"
            db.record_outcomes([(full_identity(u), "198.51.100.70", 443, "vless", "198.51.100.0/24", "dead", "tcp_fail", 0, 0, u)])
            db.set_host_check("tcp:198.51.100.70:443", False)
            self.assertEqual(db.counts()["seen_total"], 1)
            db.close()

            with mock.patch("server_hub.command_sync.fetch_bot_state", return_value={"resetDbSeq": 3, "resetDbAckSeq": 2}), \
                    mock.patch("server_hub.command_sync.TelegramStatusReporter.push_sync", return_value={"ok": True}) as push_mock:
                res = poll_and_apply_commands(db_path, tg_src, token="999:tok", pre_run=True, restart_service=False)

            self.assertTrue(res["reset"])
            self.assertEqual(res["resetDbAckSeq"], 3)
            self.assertEqual(push_mock.call_args[0][0]["resetDbAckSeq"], 3)
            db2 = StateDB(db_path)
            self.assertEqual(db2.counts()["seen_total"], 0)
            self.assertIsNone(db2.get_host_check("tcp:198.51.100.70:443"))
            db2.close()

    def test_fetch_bot_state_unwraps_double_nested_manage_run_response(self):
        from server_hub.command_sync import fetch_bot_state
        import io

        payload = {"ok": True, "result": {"result": {"state": {"id": 1, "resetDbSeq": 4, "resetDbAckSeq": 2}}}}

        class FakeResp:
            def read(self):
                return json.dumps(payload).encode("utf-8")
            def __enter__(self): return self
            def __exit__(self, *a): return False

        with mock.patch("urllib.request.urlopen", return_value=FakeResp()):
            st = fetch_bot_state("app123:secret", {"endpoints/get_status": "..."})
        self.assertEqual(st.get("resetDbSeq"), 4)
        self.assertEqual(st.get("resetDbAckSeq"), 2)

    def test_slow_and_dead_ttl_expiry_and_slow_does_not_ban_endpoint(self):
        from server_hub.collector import DEAD_RECHECK_TTL_SEC, SLOW_RECHECK_TTL_SEC

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                base_ts = 1_795_000_000
                u_slow_a = "vless://11111111-1111-1111-1111-111111111111@203.0.113.80:443?type=tcp&security=tls&sni=a.cloudflare.com#S1"
                u_slow_b = "vless://22222222-2222-2222-2222-222222222222@203.0.113.80:443?type=tcp&security=tls&sni=b.cloudflare.com#S2"
                u_new_on_same_host = "vless://33333333-3333-3333-3333-333333333333@203.0.113.80:443?type=tcp&security=tls&sni=c.cloudflare.com#S3"
                u_dead = "vless://44444444-4444-4444-4444-444444444444@203.0.113.81:443?type=tcp&security=tls&sni=d.cloudflare.com#D1"

                db.record_outcomes([
                    (full_identity(u_slow_a), "203.0.113.80", 443, "vless", "203.0.113.0/24", "slow", "slow_screen", 0, 80, u_slow_a),
                    (full_identity(u_slow_b), "203.0.113.80", 443, "vless", "203.0.113.0/24", "slow", "slow_screen", 0, 80, u_slow_b),
                    (full_identity(u_dead), "203.0.113.81", 443, "vless", "203.0.113.0/24", "dead", "tcp_fail", 0, 0, u_dead),
                ], now=base_ts)

                # Within slow TTL: slow_a & dead skipped, BUT brand-new UUID on slow endpoint 203.0.113.80:443 is NOT banned!
                res_1h = deduplicate_and_filter_incremental([u_slow_a, u_new_on_same_host, u_dead], db, now=base_ts + 3600)
                self.assertEqual([c[0] for c in res_1h["new_candidates"]], [u_new_on_same_host])
                self.assertEqual(res_1h["skipped_dead"], 2)

                # After slow TTL (6h) but before dead TTL (48h): slow_a retries, dead still skipped
                res_after_slow = deduplicate_and_filter_incremental([u_slow_a, u_dead], db, now=base_ts + SLOW_RECHECK_TTL_SEC + 60)
                self.assertEqual([c[0] for c in res_after_slow["new_candidates"]], [u_slow_a])
                self.assertEqual(res_after_slow["skipped_dead"], 1)

                # After dead TTL (48h): both slow and dead retry cleanly
                res_after_dead = deduplicate_and_filter_incremental([u_slow_a, u_dead], db, now=base_ts + DEAD_RECHECK_TTL_SEC + 60)
                self.assertEqual([c[0] for c in res_after_dead["new_candidates"]], [u_slow_a, u_dead])
            finally:
                db.close()

    def test_check_host_requires_quorum_no_foreign_fallback_and_ping_for_hy2(self):
        from server_hub.xray_probe import check_host_verify_ping, check_host_verify_tcp

        class FakeResp:
            def __init__(self, obj):
                self._b = json.dumps(obj).encode("utf-8")
            def read(self): return self._b
            def __enter__(self): return self
            def __exit__(self, *a): return False

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                ir_nodes = {f"ir{i}.node.check-host.net": ["ir", "Iran", f"C{i}"] for i in range(1, 9)}
                # Default min_ir_ok=1: keep nodes reachable on >=1 Iranian ISP (ranked lower by score_pct)
                # so the user's device on their exact Iranian ISP can test & pick the best winner.
                poll_one = {f"ir{i}.node.check-host.net": [{"error": "Connection timed out"}] for i in range(1, 9)}
                poll_one["ir6.node.check-host.net"] = [{"time": 0.08, "address": "57.129.76.233"}]
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r_one", "nodes": ir_nodes}), FakeResp(poll_one)],
                ), mock.patch("time.sleep"):
                    self.assertTrue(check_host_verify_tcp("57.129.76.233", 19999, state_db=db))
                    self.assertTrue(db.get_host_check("tcp:57.129.76.233:19999"))

                # Explicit min_ir_ok=3 rejects 1/8 fluke; 0/8 fails under any min_ir_ok
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r_quorum", "nodes": ir_nodes}), FakeResp(poll_one)],
                ), mock.patch("time.sleep"):
                    self.assertFalse(check_host_verify_tcp("57.129.76.234", 19999, state_db=db, min_ir_ok=3))

                # Empty iran_nodes -> must return None even if foreign node passed (no fallback)
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r_us", "nodes": {"us1.node.check-host.net": ["us", "USA", "LA"]}})],
                ):
                    self.assertIsNone(check_host_verify_tcp("198.51.100.9", 443, state_db=db))
                    self.assertIsNone(db.get_host_check("tcp:198.51.100.9:443"))

                # Hysteria2 UDP hosts check via ICMP check-ping across IR probes
                poll_ping = {f"ir{i}.node.check-host.net": [[["OK", 0.04], ["OK", 0.05]]] for i in range(1, 3)}
                for i in range(3, 9):
                    poll_ping[f"ir{i}.node.check-host.net"] = [[["TIMEOUT", 0]]]
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r_hy2", "nodes": ir_nodes}), FakeResp(poll_ping)],
                ) as net, mock.patch("time.sleep"):
                    self.assertTrue(check_host_verify_ping("50.7.38.243", state_db=db))
                    self.assertTrue(db.get_host_check("ping:50.7.38.243"))
                    self.assertEqual(net.call_count, 2)
            finally:
                db.close()

    def test_probe_finalist_early_exit_saves_third_megabyte(self):
        from server_hub.xray_probe import probe_finalist_sync

        calls = []
        def fake_tp(port, payload_bytes=0, target=None, **kw):
            calls.append((target[0], payload_bytes))
            return 2_000_000

        with mock.patch("server_hub.xray_probe.probe_throughput_sync", side_effect=fake_tp), \
                mock.patch("server_hub.xray_probe.probe_youtube_204_sync", return_value=True), \
                mock.patch("server_hub.xray_probe.probe_real_ping_stability_sync", return_value=(12, 12, 140, 20)):
            self.assertEqual(probe_finalist_sync(24000), 2_000_000)
        # Passed cleanly on both Cloudflare & jsDelivr -> skips redundant 3rd 1 MiB download!
        self.assertEqual(len(calls), 2)
        self.assertNotEqual(calls[0][0], calls[1][0])

        calls.clear()
        with mock.patch("server_hub.xray_probe.probe_throughput_sync", return_value=0) as m_tp, \
                mock.patch("server_hub.xray_probe.probe_youtube_204_sync") as m_yt:
            self.assertEqual(probe_finalist_sync(24000), 0)
            self.assertEqual(m_tp.call_count, 2)
            m_yt.assert_not_called()

        # Mixed 1/2 triggers 3rd tie-breaker strictly against whichever distinct CDN host failed
        mixed_targets = []
        mixed_speeds = iter([2_200_000, 0, 1_800_000])
        def fake_mixed(port, payload_bytes=0, target=None, **kw):
            mixed_targets.append(target[0])
            return next(mixed_speeds)

        with mock.patch("server_hub.xray_probe.probe_throughput_sync", side_effect=fake_mixed), \
                mock.patch("server_hub.xray_probe.probe_youtube_204_sync", return_value=True), \
                mock.patch("server_hub.xray_probe.probe_real_ping_stability_sync", return_value=(12, 12, 160, 30)):
            self.assertEqual(probe_finalist_sync(24000), 1_800_000)
        self.assertEqual(mixed_targets, ["speed.cloudflare.com", "cdn.jsdelivr.net", "cdn.jsdelivr.net"])

    def test_bandwidth_saving_ttl_and_gzip_scraping(self):
        import gzip
        from server_hub.collector import (
            ACTIVE_SPEED_TTL_SEC,
            MONITOR_204_TOP,
            MONITOR_204_TTL_SEC,
            _recheck_active_pool,
            http_get_text,
        )
        from server_hub.tg_reporter import TelegramStatusReporter

        payload = gzip.compress(b"vless://uuid@198.51.100.1:443#GzipNode\n")
        class FakeGzResp:
            headers = {"Content-Encoding": "gzip"}
            def read(self, n=-1): return payload
            def __enter__(self): return self
            def __exit__(self, *a): return False
        with mock.patch("urllib.request.urlopen", return_value=FakeGzResp()):
            self.assertIn("GzipNode", http_get_text("https://raw.githubusercontent.com/o/r/main/sub.txt"))

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                now_ts = 1_795_000_000
                u_fresh = "vless://11111111-1111-1111-1111-111111111111@198.51.100.91:443?type=tcp&security=tls&sni=a.cloudflare.com#Fresh"
                u_stale = "vless://22222222-2222-2222-2222-222222222222@198.51.100.92:443?type=tcp&security=tls&sni=b.cloudflare.com#Stale"
                db.record_outcomes([
                    (full_identity(u_fresh), "198.51.100.91", 443, "vless", "198.51.100.0/24", "active", "ok", 3_000_000, 40, u_fresh, True),
                ], now=now_ts - 600)  # speed checked 10m ago (< 3h TTL)
                db.record_outcomes([
                    (full_identity(u_stale), "198.51.100.92", 443, "vless", "198.51.100.0/24", "active", "ok", 2_000_000, 50, u_stale, True),
                ], now=now_ts - ACTIVE_SPEED_TTL_SEC - 60)  # speed checked > 3h ago

                active = db.load_active_items(parse_uri, with_timestamps=True)
                self.assertEqual(len(active), 2)
                reporter = TelegramStatusReporter(token="", sources_path=None)

                speed_batches = []
                def fake_xray(batch, xray_bin, probe_fn, **kw):
                    if kw.get("base_port") == 24010:
                        return [(it, 42) for it in batch]
                    speed_batches.append([it[0] for it in batch])
                    return [(it, 2_500_000) for it in batch]

                with mock.patch("server_hub.collector.check_tcp_async", return_value=[10, 12]), \
                        mock.patch("server_hub.collector.run_xray_batch_probe", side_effect=fake_xray):
                    surv, dead = _recheck_active_pool(active, "xray", db, reporter, light_latency_only=False, now=now_ts)

                self.assertEqual(dead, 0)
                self.assertEqual(len(surv), 2)
                # Only the stale (>3h) node re-tested speed; fresh active node skipped speed download!
                self.assertEqual(speed_batches, [[u_stale]])

                # Verify 10m monitor keeps top N + stale (>25m) Xray 204 and skips fresh tail nodes
                tail_uris = [
                    f"vless://{i:08x}-1111-1111-1111-111111111111@198.51.{101 + (i // 200)}.{(i % 200) + 1}:443?type=tcp&security=tls&sni=t{i}.cloudflare.com#N{i}"
                    for i in range(MONITOR_204_TOP + 6)
                ]
                active_mon = [
                    (u, parse_uri(u), 30, 5_000_000 - idx, now_ts - (MONITOR_204_TTL_SEC + 10 if idx == MONITOR_204_TOP + 5 else 120), now_ts - 120)
                    for idx, u in enumerate(tail_uris)
                ]
                mon_204_batches = []
                with mock.patch("server_hub.collector.check_tcp_async", return_value=[15] * len(active_mon)), \
                        mock.patch("server_hub.collector.run_xray_batch_probe", side_effect=lambda b, *a, **kw: mon_204_batches.append(len(b)) or [(it, 33) for it in b]):
                    surv_m, dead_m = _recheck_active_pool(active_mon, "xray", db, reporter, light_latency_only=True, now=now_ts)
                self.assertEqual(dead_m, 0)
                self.assertEqual(len(surv_m), len(active_mon))
                # Checked MONITOR_204_TOP + the 1 stale tail node (skipped the 5 fresh tail nodes!)
                self.assertEqual(sum(mon_204_batches), MONITOR_204_TOP + 1)
            finally:
                db.close()

    def test_multi_isp_iran_quorum_score_and_sample_stability(self):
        from server_hub.xray_probe import check_host_verify_tcp, compute_sample_stability

        class FakeResp:
            def __init__(self, obj):
                self._b = json.dumps(obj).encode("utf-8")
            def read(self): return self._b
            def __enter__(self): return self
            def __exit__(self, *a): return False

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                ir_nodes = {f"ir{i}.node.check-host.net": ["ir", "Iran", f"C{i}"] for i in range(1, 9)}
                poll_six = {f"ir{i}.node.check-host.net": [{"time": 0.04, "address": "198.51.100.40"}] for i in range(1, 7)}
                for i in (7, 8):
                    poll_six[f"ir{i}.node.check-host.net"] = [{"error": "Connection timed out"}]
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r6", "nodes": ir_nodes}), FakeResp(poll_six)],
                ) as net, mock.patch("time.sleep"):
                    ok, score = check_host_verify_tcp("198.51.100.40", 443, state_db=db, return_score=True)
                self.assertTrue(ok)
                self.assertAlmostEqual(score, 0.75, places=2)
                self.assertTrue(db.get_host_check("tcp:198.51.100.40:443"))
                self.assertAlmostEqual(db.get_host_check_score("tcp:198.51.100.40:443"), 0.75, places=2)
                self.assertEqual(net.call_count, 2)
                # Cached score hits SQLite without any network calls
                ok2, score2 = check_host_verify_tcp("198.51.100.40", 443, state_db=db, return_score=True)
                self.assertTrue(ok2)
                self.assertAlmostEqual(score2, 0.75, places=2)
                self.assertEqual(net.call_count, 2)
            finally:
                db.close()

        steady = compute_sample_stability([("speed.cloudflare.com", 2_000_000), ("cdn.jsdelivr.net", 1_900_000)])
        jittery = compute_sample_stability([("speed.cloudflare.com", 4_000_000), ("cdn.jsdelivr.net", 0), ("cdn.jsdelivr.net", 1_100_000)])
        self.assertGreater(steady, 1.0)
        self.assertLess(jittery, steady)
        self.assertEqual(compute_sample_stability([("speed.cloudflare.com", 2_000_000), ("cdn.jsdelivr.net", 0)]), 0.0)

    def test_state_sync_pack_unpack_roundtrip_and_trigger_command(self):
        from server_hub.command_sync import poll_and_apply_commands
        from server_hub.state_sync import pack_state_bundle, unpack_state_bundle

        with tempfile.TemporaryDirectory() as tmp:
            tpath = Path(tmp)
            db_path = tpath / "state.db"
            traffic_path = tpath / "traffic_persist.json"
            traffic_path.write_text(json.dumps({"total_mb": 42}), encoding="utf-8")

            db = StateDB(db_path)
            u = "vless://11111111-1111-1111-1111-111111111111@198.51.100.77:443?type=tcp&security=tls&sni=a.cloudflare.com#R"
            db.record_outcomes([(full_identity(u), "198.51.100.77", 443, "vless", "198.51.100.0/24", "active", "ok", 2_400_000, 45, u, True)])
            db.set_host_check("tcp:198.51.100.77:443", True, score_pct=88)
            db.close()

            blob = pack_state_bundle(db_path, traffic_path)
            restored_db = tpath / "restored.db"
            restored_tf = tpath / "restored_traffic.json"
            counts = unpack_state_bundle(blob, restored_db, restored_tf)
            self.assertEqual(counts["active_total"], 1)
            self.assertEqual(json.loads(restored_tf.read_text(encoding="utf-8"))["total_mb"], 42)
            db_r = StateDB(restored_db)
            self.assertAlmostEqual(db_r.get_host_check_score("tcp:198.51.100.77:443"), 0.88, places=2)
            db_r.close()

            tg_src = tpath / "tg.json"
            tg_src.write_text('{"endpoints/push_status":"export default () => ({})"}', encoding="utf-8")
            with mock.patch(
                "server_hub.command_sync.fetch_bot_state",
                return_value={"resetDbSeq": 2, "resetDbAckSeq": 2, "triggerSeq": 5, "triggerAckSeq": 4, "requestedMode": "monitor"},
            ), mock.patch("server_hub.command_sync.TelegramStatusReporter.push_sync", return_value={"ok": True}) as p_mock:
                res = poll_and_apply_commands(restored_db, tg_src, token="999:tok", pre_run=True, restart_service=False)
            self.assertFalse(res["reset"])
            self.assertTrue(res["triggered"])
            self.assertEqual(res["triggerAckSeq"], 5)
            self.assertEqual(res["requestedMode"], "monitor")
            self.assertEqual(p_mock.call_args[0][0]["triggerAckSeq"], 5)

    def test_recheck_active_pool_retry_and_grace(self):
        from server_hub.collector import _recheck_active_pool
        from server_hub.tg_reporter import TelegramStatusReporter

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                now_ts = 1_795_000_000
                u_retry_ok = "vless://aaaaaaaa-1111-1111-1111-111111111111@198.51.100.11:443?type=tcp&security=tls&sni=a.cloudflare.com#RetryOk"
                u_grace = "vless://bbbbbbbb-1111-1111-1111-111111111111@198.51.100.12:443?type=tcp&security=tls&sni=b.cloudflare.com#GraceOnce"
                db.record_outcomes([
                    (full_identity(u_retry_ok), "198.51.100.11", 443, "vless", "198.51.100.0/24", "active", "ok", 2_500_000, 40, u_retry_ok, True),
                    (full_identity(u_grace), "198.51.100.12", 443, "vless", "198.51.100.0/24", "active", "ok", 2_000_000, 45, u_grace, True),
                ], now=now_ts - 600)

                reporter = TelegramStatusReporter(token="", sources_path=None)
                active = db.load_active_items(parse_uri, with_timestamps=True)
                self.assertEqual(len(active), 2)

                # Initial 204 fails both; immediate retry recovers u_retry_ok while u_grace still fails once -> gets 1-strike grace
                call_num = [0]
                def fake_xray_204(batch, xray_bin, probe_fn, **kw):
                    call_num[0] += 1
                    if call_num[0] == 1:
                        return []
                    return [(it, 48) for it in batch if it[0] == u_retry_ok]

                with mock.patch("server_hub.collector.check_tcp_async", return_value=[12, 15]), \
                        mock.patch("server_hub.collector.run_xray_batch_probe", side_effect=fake_xray_204):
                    surv1, dead1 = _recheck_active_pool(active, "xray", db, reporter, light_latency_only=True, now=now_ts)

                # Zero-Grace Publishing: u_grace is NOT published in surv1, but keeps fail_count=1 in DB for retry.
                self.assertEqual(dead1, 0)
                self.assertEqual(len(surv1), 1)
                self.assertEqual(surv1[0][0], u_retry_ok)
                active_after_1 = db.load_active_items(parse_uri, with_timestamps=True)
                by_uri_1 = {item[0]: item for item in active_after_1}
                self.assertEqual(by_uri_1[u_retry_ok][6], 0)
                self.assertEqual(by_uri_1[u_grace][6], 1)

                # Second consecutive monitor failure evicts u_grace as 'slow' (6h TTL) instead of immediate 'dead' (48h ban)
                with mock.patch("server_hub.collector.check_tcp_async", return_value=[12, 15]), \
                        mock.patch("server_hub.collector.run_xray_batch_probe", side_effect=lambda b, *a, **kw: [(it, 46) for it in b if it[0] == u_retry_ok]):
                    surv2, dead2 = _recheck_active_pool(active_after_1, "xray", db, reporter, light_latency_only=True, now=now_ts + 600)

                self.assertEqual(dead2, 1)
                self.assertEqual(len(surv2), 1)
                self.assertEqual(surv2[0][0], u_retry_ok)
                states = db.lookup_hash_states([full_identity(u_grace)])
                self.assertEqual(states[full_identity(u_grace)][0], "slow")
            finally:
                db.close()

    def test_blocked_iran_host_keys_prefiltered_in_dedup(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                now_ts = 1_795_000_000
                db.set_host_check("tcp:198.51.100.11:443", False, now=now_ts)
                db.set_host_check("ping:198.51.100.12", False, now=now_ts)
                db.set_host_check("tcp:198.51.100.13:443", True, now=now_ts, score_pct=90)

                keys = db.blocked_iran_host_keys(now=now_ts + 60)
                self.assertEqual(keys, {"tcp:198.51.100.11:443", "ping:198.51.100.12"})

                u_blocked_tcp = "vless://11111111-1111-1111-1111-111111111111@198.51.100.11:443?type=tcp&security=tls&sni=a.cloudflare.com#BlkTcp"
                u_same_ip_vless = "vless://22222222-2222-2222-2222-222222222222@198.51.100.12:443?type=tcp&security=tls&sni=b.cloudflare.com#TcpOk"
                u_clean = "vless://33333333-3333-3333-3333-333333333333@198.51.100.13:443?type=tcp&security=tls&sni=c.cloudflare.com#Clean"

                res = deduplicate_and_filter_incremental(
                    [u_blocked_tcp, u_same_ip_vless, u_clean],
                    db,
                    now=now_ts + 60,
                )
                self.assertEqual(res["skipped_dead"], 1)
                self.assertEqual([c[0] for c in res["new_candidates"]], [u_same_ip_vless, u_clean])
            finally:
                db.close()

    def test_check_host_verify_fast_quorum_and_impossible_quorum(self):
        from server_hub.xray_probe import check_host_verify_tcp

        class FakeResp:
            def __init__(self, obj):
                self._b = json.dumps(obj).encode("utf-8")
            def read(self): return self._b
            def __enter__(self): return self
            def __exit__(self, *a): return False

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                ir_nodes = {f"ir{i}.node.check-host.net": ["ir", "Iran", f"C{i}"] for i in range(1, 9)}
                # Partial first poll already meets needed=1 -> exits immediately in 1 poll without waiting for poll 2!
                partial_ok = {f"ir{i}.node.check-host.net": None for i in range(1, 9)}
                partial_ok["ir1.node.check-host.net"] = [{"time": 0.03, "address": "198.51.100.201"}]
                partial_ok["ir2.node.check-host.net"] = [{"error": "Connection timed out"}]
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r_fast", "nodes": ir_nodes}), FakeResp(partial_ok)],
                ) as net, mock.patch("time.sleep"):
                    ok, score = check_host_verify_tcp("198.51.100.201", 443, state_db=db, min_ir_ok=1, return_score=True)
                self.assertTrue(ok)
                self.assertAlmostEqual(score, 0.5, places=2)
                self.assertEqual(net.call_count, 2)

                # Impossible quorum on first poll (6/8 failed when min_ir_ok=4 -> max possible 2 < 4) exits immediately in 1 poll!
                impossible = {f"ir{i}.node.check-host.net": [{"error": "Connection timed out"}] for i in range(1, 7)}
                impossible["ir7.node.check-host.net"] = None
                impossible["ir8.node.check-host.net"] = None
                with mock.patch(
                    "urllib.request.urlopen",
                    side_effect=[FakeResp({"ok": 1, "request_id": "r_imp", "nodes": ir_nodes}), FakeResp(impossible)],
                ) as net2, mock.patch("time.sleep"):
                    self.assertFalse(check_host_verify_tcp("198.51.100.202", 443, state_db=db, min_ir_ok=4))
                self.assertEqual(net2.call_count, 2)
                self.assertFalse(db.get_host_check("tcp:198.51.100.202:443"))
            finally:
                db.close()

    def test_verify_iran_reachability_batch_skips_bad_sub24_and_early_stops(self):
        from server_hub.collector import verify_iran_reachability_batch

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                u1 = "vless://11111111-1111-1111-1111-111111111111@198.51.100.10:443?type=tcp&security=tls&sni=a.cloudflare.com#B1"
                u2 = "vless://22222222-2222-2222-2222-222222222222@198.51.100.11:443?type=tcp&security=tls&sni=b.cloudflare.com#B2"
                u3 = "vless://33333333-3333-3333-3333-333333333333@198.51.100.12:443?type=tcp&security=tls&sni=c.cloudflare.com#B3"
                u4 = "vless://44444444-4444-4444-4444-444444444444@203.0.113.10:443?type=tcp&security=tls&sni=d.cloudflare.com#OK1"
                probed_hosts = []
                def fake_probe(p, state_db, return_score=True, **_kw):
                    probed_hosts.append(p[1])
                    if p[1].startswith("198.51.100."):
                        return (False, 0.0)
                    return (True, 0.9)

                # Span two chunks (>=13 items): reaching target_pass=10 in chunk 1 stops before chunk 2
                extra_bad = [
                    (f"vless://{i:08x}-1111-1111-1111-111111111111@198.51.100.{20 + i}:443?type=tcp&security=tls&sni=e{i}.cloudflare.com#E{i}")
                    for i in range(12)
                ]
                all_uris = [u1, u2] + [f"vless://{i:08x}-2222-2222-2222-222222222222@203.0.114.{i + 1}:443?type=tcp&security=tls&sni=g{i}.cloudflare.com#G{i}" for i in range(10)] + extra_bad + [u4]
                all_targets = [(u, parse_uri(u), 50, 2_000_000, 2_000_000.0) for u in all_uris]
                probed_hosts.clear()
                with mock.patch("server_hub.collector._probe_iran_with_retry", side_effect=fake_probe):
                    passed, fail_outcomes, dead = verify_iran_reachability_batch(
                        all_targets,
                        db,
                        check_iran=True,
                        target_pass=10,
                        max_workers=1,
                        min_pace_sec=0.0,
                    )
                self.assertEqual(len(passed), 10)
                self.assertEqual(dead, 2)
                # Once target_pass=10 was met in chunk 1, extra_bad + u4 in chunk 2 were never probed
                self.assertEqual(len(probed_hosts), 12)
                # Also directly verify /24 fail-skip across chunk boundary when target_pass is high
                sub24_targets = [
                    (u, parse_uri(u), 50, 2_000_000, 2_000_000.0)
                    for u in ([u1, u2] + [f"vless://{i:08x}-3333-3333-3333-333333333333@192.0.2.{i + 1}:443?type=tcp&security=tls&sni=k{i}.cloudflare.com#K{i}" for i in range(10)] + [u3, u4])
                ]
                probed_hosts.clear()
                with mock.patch("server_hub.collector._probe_iran_with_retry", side_effect=fake_probe):
                    passed2, _, dead2 = verify_iran_reachability_batch(
                        sub24_targets,
                        db,
                        check_iran=True,
                        target_pass=50,
                        max_workers=1,
                        min_pace_sec=0.0,
                    )
                self.assertNotIn("198.51.100.12", probed_hosts)
                self.assertIn("203.0.113.10", probed_hosts)
                self.assertEqual(dead2, 2)
                self.assertEqual(len(passed2), 11)
            finally:
                db.close()

    def test_globalping_and_hybrid_iran_fallback(self):
        import io
        import urllib.error
        import server_hub.xray_probe as xp
        from server_hub.collector import _probe_iran_with_retry

        class FakeResp:
            def __init__(self, obj, headers=None):
                self._b = json.dumps(obj).encode("utf-8")
                self.headers = headers or {}
            def read(self): return self._b
            def __enter__(self): return self
            def __exit__(self, *a): return False

        old_cd = xp._GLOBALPING_COOLDOWN_UNTIL
        try:
            xp._GLOBALPING_COOLDOWN_UNTIL = 0.0
            # Globalping TCP pass from Iranian probes (2/3 passed -> score 0.67)
            poll_ok = {
                "status": "finished",
                "results": [
                    {"result": {"status": "finished", "stats": {"rcv": 1, "loss": 0}, "timings": [{"rtt": 82.5}]}},
                    {"result": {"status": "finished", "stats": {"rcv": 1, "loss": 0}, "timings": [{"rtt": 108.1}]}},
                    {"result": {"status": "finished", "stats": {"rcv": 0, "loss": 100}, "timings": []}},
                ],
            }
            with mock.patch(
                "urllib.request.urlopen",
                side_effect=[FakeResp({"id": "m-ok"}), FakeResp(poll_ok)],
            ), mock.patch("time.sleep"):
                ok, sc = xp.globalping_verify_iran("198.51.100.50", 443, proto="vless", return_score=True)
            self.assertTrue(ok)
            self.assertAlmostEqual(sc, 0.67, places=2)

            # Globalping 429 activates cooldown and returns None cleanly
            err_429 = urllib.error.HTTPError(
                "https://api.globalping.io/v1/measurements",
                429,
                "Too Many Requests",
                {"Retry-After": "120"},
                io.BytesIO(b""),
            )
            self.addCleanup(err_429.close)
            with mock.patch("urllib.request.urlopen", side_effect=err_429):
                self.assertEqual(xp.globalping_verify_iran("198.51.100.52", 443, return_score=True), (None, 0.0))
            self.assertGreater(xp._GLOBALPING_COOLDOWN_UNTIL, 0.0)
            # While cooled down, returns None immediately with zero network calls
            with mock.patch("urllib.request.urlopen", side_effect=AssertionError("should not call HTTP during cooldown")):
                self.assertIsNone(xp.globalping_verify_iran("198.51.100.53", 443))

            # Hybrid fallback: Globalping -> check-host and check-host -> Globalping + SQLite cache
            with tempfile.TemporaryDirectory() as tmp:
                db = StateDB(Path(tmp) / "state.db")
                try:
                    p_tcp = parse_uri("vless://11111111-1111-1111-1111-111111111111@198.51.100.60:443?type=tcp&security=tls&sni=a.cloudflare.com#A")
                    p_tcp2 = parse_uri("trojan://secret@198.51.100.61:8443?security=tls&sni=bing.com#T")
                    with mock.patch("server_hub.collector.globalping_verify_iran", return_value=(None, 0.0)), \
                            mock.patch("server_hub.collector.check_host_verify_tcp", return_value=(True, 0.88)) as m_ch:
                        r1 = _probe_iran_with_retry(p_tcp, db, return_score=True, prefer_globalping=True)
                    self.assertEqual(r1, (True, 0.88))
                    self.assertEqual(m_ch.call_count, 1)

                    with mock.patch("server_hub.collector.check_host_verify_tcp", return_value=(None, 0.0)), \
                            mock.patch("server_hub.collector.globalping_verify_iran", return_value=(True, 0.67)) as m_gp:
                        r2 = _probe_iran_with_retry(p_tcp2, db, return_score=True, prefer_globalping=False)
                    self.assertEqual(r2, (True, 0.67))
                    self.assertEqual(m_gp.call_count, 1)
                    # Cached in SQLite -> zero external probe calls next time
                    self.assertAlmostEqual(db.get_host_check_score("tcp:198.51.100.61:8443"), 0.67, places=2)
                    with mock.patch("server_hub.collector.check_host_verify_tcp", side_effect=AssertionError("should hit SQLite")), \
                            mock.patch("server_hub.collector.globalping_verify_iran", side_effect=AssertionError("should hit SQLite")):
                        r2_cached = _probe_iran_with_retry(p_tcp2, db, return_score=True, prefer_globalping=True)
                    self.assertEqual(r2_cached[0], True)
                finally:
                    db.close()
        finally:
            xp._GLOBALPING_COOLDOWN_UNTIL = old_cd

    def test_probe_throughput_excludes_ttfb_warmup_for_distant_regions(self):
        clock = [100.0]

        class FakeResp:
            status = 200
            def __init__(self):
                self._chunks = 0
            def getheader(self, k, d=""):
                if k.lower() == "content-type":
                    return "application/octet-stream"
                return d
            def read1(self, n):
                self._chunks += 1
                if self._chunks == 1:
                    # Simulate 420ms transatlantic HTTP TTFB + TCP initial window before payload stream flows
                    clock[0] += 0.42
                    return b"x" * 16384
                clock[0] += 0.008  # ~2 MB/s sustained payload stream across subsequent chunks
                return b"y" * min(n, 16384)
            def close(self): pass

        class FakeConn:
            sock = mock.MagicMock()
            def set_tunnel(self, h, p): pass
            def connect(self): pass
            def request(self, m, p, headers=None): pass
            def getresponse(self): return FakeResp()
            def close(self): pass

        with mock.patch("http.client.HTTPSConnection", return_value=FakeConn()), \
                mock.patch("server_hub.xray_probe.time.perf_counter", side_effect=lambda: clock[0]):
            spd = probe_throughput_sync(24000, payload_bytes=262144, target=("speed.cloudflare.com", "/__down"), min_bytes_per_sec=1_000_000)
        # Remaining 245,760 bytes over 15*0.008=0.12s -> ~2.04 MB/s (would fail at ~460 KB/s if 420ms TTFB were counted)
        self.assertGreaterEqual(spd, 1_500_000)

    def test_npv_decoder_and_html_ref_dedup(self):
        import base64
        from server_hub.npv_pkg import decode_npv_payload
        from server_hub.npv_scraper import extract_npv_doc_refs_from_html, select_unseen_npv_refs

        # 1. Test NPVO1 + sentinel decoding and automatic ssh:// rejection
        sent_host = "npvs1:" + base64.b64encode(b"198.51.100.77").decode("ascii")
        npvo_payload = "NPVO1\n" + json.dumps({
            "configs": [
                {
                    "name": "IR-NPV-VLESS",
                    "v2rayProfile": {
                        "configType": 5,
                        "server": sent_host,
                        "serverPort": 443,
                        "password": "11111111-2222-3333-4444-555555555555",
                        "network": "ws",
                        "security": "tls",
                        "sni": "cdn.cloudflare.com",
                        "path": "/ws",
                    },
                },
                {
                    "name": "IgnoreSSH",
                    "sshConfig": {"sshHost": "198.51.100.88", "sshPort": 22, "sshUsername": "u", "sshPassword": "p"},
                },
            ]
        })
        uris = decode_npv_payload(npvo_payload.encode("utf-8"), "test.npvs")
        self.assertEqual(len(uris), 1)
        self.assertTrue(uris[0].startswith("vless://11111111-2222-3333-4444-555555555555@198.51.100.77:443?"))
        self.assertIsNotNone(parse_uri(uris[0]))

        # 2. Test HTML .npvt/.npvs extraction, >256KB filtering, and StateDB unseen interleaving
        sample_html = """
        <a class="tgme_widget_message_document_wrap" href="https://t.me/ChanA/101">
          <div class="tgme_widget_message_document_title">old_cfg.npvt</div>
          <div class="tgme_widget_message_document_extra">3.2 KB</div>
        </a>
        <a class="tgme_widget_message_document_wrap" href="https://t.me/ChanA/102">
          <div class="tgme_widget_message_document_title">huge_app.npvs</div>
          <div class="tgme_widget_message_document_extra">12.5 MB</div>
        </a>
        <a class="tgme_widget_message_document_wrap" href="https://t.me/ChanA/103">
          <div class="tgme_widget_message_document_title">fresh_cfg.npvs</div>
          <div class="tgme_widget_message_document_extra">4.7 KB</div>
        </a>
        <a class="tgme_widget_message_document_wrap" href="https://t.me/ChanA/104">
          <div class="tgme_widget_message_document_title">readme.txt</div>
          <div class="tgme_widget_message_document_extra">1.0 KB</div>
        </a>
        """
        refs = extract_npv_doc_refs_from_html(sample_html)
        self.assertEqual(refs, [("ChanA", 103, "fresh_cfg.npvs"), ("ChanA", 101, "old_cfg.npvt")])

        with tempfile.TemporaryDirectory() as tmp:
            db = StateDB(Path(tmp) / "state.db")
            try:
                db.set_host_check("npvdoc:chana:103", True)
                picked = select_unseen_npv_refs(refs + [("ChanB", 55, "b.npvt")], db, limit=10)
                self.assertEqual(picked, [("ChanA", 101, "old_cfg.npvt"), ("ChanB", 55, "b.npvt")])
            finally:
                db.close()

    def test_removed_protocols_are_rejected_and_classic_ss_is_accepted(self):
        from server_hub.xray_probe import extract_uris

        wg_uri = (
            "wireguard://+D35W8tjdUzLicHdF/QBLZIsPP+gvttwm6fu9TT3SFo=@162.159.195.8:8854"
            "?publickey=bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=&address=172.16.0.2/32&mtu=1280#WG"
        )
        masque_uri = (
            "masque://MIGHAgEA/test+priv=@162.159.198.2:1701"
            "?sni=consumer-masque.cloudflareclient.com&pbk=MFkwEwYHKoZIzj0CAQ==&address=172.16.0.2/32&alpn=h3#MQ"
        )
        hy2_uri = "hy2://pass@198.51.100.20:443?sni=bing.com#HY2"

        for removed in (wg_uri, masque_uri, "ssconf://example/key.json#Outline"):
            self.assertIsNone(parse_uri(removed))
            self.assertIsNone(uri_to_xray_outbound(removed, "out_removed"))

        self.assertIsNotNone(parse_uri(hy2_uri))
        self.assertIsNotNone(uri_to_xray_outbound(hy2_uri, "out_hy2"))

        conf_text = """
        [Interface]
        PrivateKey = aB1+cD2/eF3=
        Address = 10.66.66.2/32
        [Peer]
        PublicKey = xY9+zW8/qR7=
        Endpoint = 198.51.100.44:51820
        """
        self.assertEqual(extract_uris(conf_text), [])

        ss_b64 = base64.urlsafe_b64encode(b"aes-256-gcm:secret").decode().rstrip("=")
        ss_ok = f"ss://{ss_b64}@198.51.100.88:8388#SS-OK"
        p_ss = parse_uri(ss_ok)
        self.assertIsNotNone(p_ss)
        self.assertEqual(p_ss[0], "ss")
        out_ss = uri_to_xray_outbound(ss_ok, "out_ss")
        self.assertIsNotNone(out_ss)
        self.assertEqual(out_ss["protocol"], "shadowsocks")

    def test_diverse_final_feed_quality_caps(self):
        from server_hub.collector import (
            _is_public_feed_worthy,
            _protocol_rank_multiplier,
            select_diverse_final_nodes,
        )

        wg = "wireguard://+D35W8tjdUzLicHdF/QBLZIsPP+gvttwm6fu9TT3SFo=@162.159.195.8:2408?publickey=bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=&address=172.16.0.2/32"
        ss_ok = "ss://Y2hhY2hhMjAtaWV0Zi1wb2x5MTMwNTpzZWNyZXQ=@198.51.100.77:8388#SS"
        vm_ok = "vmess://" + base64.b64encode(json.dumps({"v": "2", "ps": "VM", "add": "198.51.101.78", "port": "443", "id": "uid-vm", "net": "ws", "tls": "tls", "sni": "cdn.cloudflare.com"}).encode()).decode()
        vless_rel = "vless://11111111-1111-1111-1111-111111111111@203.0.113.44:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=abc&sni=www.apple.com#Rel"

        self.assertIsNone(parse_uri(wg))
        self.assertFalse(_is_public_feed_worthy(None))

        p_ss, p_vm, p_rel = parse_uri(ss_ok), parse_uri(vm_ok), parse_uri(vless_rel)
        self.assertIsNotNone(p_ss)
        self.assertIsNotNone(p_vm)
        self.assertIsNotNone(p_rel)
        self.assertTrue(_is_public_feed_worthy(p_ss))
        self.assertTrue(_is_public_feed_worthy(p_vm))
        self.assertTrue(_is_public_feed_worthy(p_rel))

        items = [
            (ss_ok, p_ss, 40, 20_000_000, 20_000_000.0 * _protocol_rank_multiplier(p_ss)),
            (vm_ok, p_vm, 40, 15_000_000, 15_000_000.0 * _protocol_rank_multiplier(p_vm)),
            (vless_rel, p_rel, 80, 4_500_000, 4_500_000.0 * _protocol_rank_multiplier(p_rel)),
        ]
        selected = select_diverse_final_nodes(items, limit=50)
        selected_uris = [x[0] for x in selected]
        self.assertIn(ss_ok, selected_uris)
        self.assertIn(vm_ok, selected_uris)
        self.assertIn(vless_rel, selected_uris)
        self.assertNotIn(wg, selected_uris)
        self.assertEqual(len(selected), 3)

    def test_probe_throughput_dual_window_rejects_burst_tail_collapse(self):
        clock = [100.0]

        class FakeResp:
            status = 200
            def __init__(self):
                self.offset = 0
                self.total = 262144

            def getheader(self, name, default=""):
                if name.lower() == "content-type":
                    return "application/octet-stream"
                if name.lower() == "content-encoding":
                    return "identity"
                return default

            def read1(self, n):
                if self.offset >= self.total:
                    return b""
                chunk_size = min(n, self.total - self.offset)
                # First half bursts at 1ms/16KB (~16 MB/s); second half stalls to 220ms/16KB (~74 KB/s).
                if self.offset < 131072:
                    clock[0] += 0.001
                else:
                    clock[0] += 0.22
                self.offset += chunk_size
                return b"X" * chunk_size

            def close(self):
                pass

        class FakeSock:
            def settimeout(self, _):
                pass

        class FakeConn:
            sock = FakeSock()
            def set_tunnel(self, *_):
                pass
            def connect(self):
                pass
            def request(self, *_args, **_kwargs):
                pass
            def getresponse(self):
                return FakeResp()
            def close(self):
                pass

        with mock.patch("http.client.HTTPSConnection", return_value=FakeConn()), \
                mock.patch("server_hub.xray_probe.time.perf_counter", side_effect=lambda: clock[0]):
            spd = probe_throughput_sync(
                24000,
                payload_bytes=262144,
                target=("speed.cloudflare.com", "/__down"),
                min_bytes_per_sec=100_000,
            )
        self.assertEqual(spd, 0)

    def test_probe_finalist_details_and_identity_dedup(self):
        from server_hub.collector import select_diverse_final_nodes
        from server_hub.xray_probe import probe_finalist_details_sync

        with mock.patch("server_hub.xray_probe.probe_throughput_sync", side_effect=[2_000_000, 1_900_000]), \
                mock.patch("server_hub.xray_probe.probe_youtube_204_sync", return_value=True), \
                mock.patch("server_hub.xray_probe.probe_real_ping_stability_sync", return_value=(12, 12, 140, 20)):
            spd, stab = probe_finalist_details_sync(24000)
        self.assertEqual(spd, 1_900_000)
        self.assertGreater(stab, 0.9)

        u1 = "vless://11111111-1111-1111-1111-111111111111@203.0.113.55:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=abc&sni=www.apple.com#A"
        u1_dup = "vless://11111111-1111-1111-1111-111111111111@203.0.113.55:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=abc&sni=www.apple.com#B"
        p1 = parse_uri(u1)
        p2 = parse_uri(u1_dup)
        selected = select_diverse_final_nodes(
            [(u1, p1, 60, 2_000_000, 2_000_000.0), (u1_dup, p2, 55, 1_900_000, 1_900_000.0)],
            limit=50,
        )
        self.assertEqual(len(selected), 1)

    def test_run_xray_batch_probe_accepts_tuple_finalist_details(self):
        from server_hub.xray_probe import run_xray_batch_probe

        u_ok = "vless://11111111-1111-1111-1111-111111111111@203.0.113.55:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=abc&sni=www.apple.com#Ok"
        u_fail = "vless://22222222-2222-2222-2222-222222222222@203.0.113.56:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=abc&sni=www.apple.com#Fail"
        items = [(u_ok, parse_uri(u_ok), 60), (u_fail, parse_uri(u_fail), 90)]

        fake_proc = mock.MagicMock()
        fake_proc.poll.return_value = None

        def fake_probe(port):
            return (1_850_000, 1.03) if port == 24100 else (0, 0.0)

        with mock.patch("subprocess.Popen", return_value=fake_proc), \
                mock.patch("time.sleep"):
            res = run_xray_batch_probe(items, "xray", fake_probe, max_workers=2, base_port=24100)

        self.assertEqual(len(res), 1)
        self.assertEqual(res[0][0][0], u_ok)
        self.assertEqual(res[0][1], (1_850_000, 1.03))

    def test_cloud_runner_concurrency_is_bounded_for_abuse_safety(self):
        from server_hub import collector

        self.assertLessEqual(collector.FETCH_WORKERS, 12)
        self.assertLessEqual(collector.TCP_SCAN_CONCURRENCY, 160)
        self.assertLessEqual(collector.MAX_NEW_TCP_PROBES_PER_RUN, 4000)
        self.assertLessEqual(collector.XRAY_204_WORKERS, 40)
        self.assertLessEqual(collector.SPEED_SCREEN_WORKERS, 16)
        self.assertLessEqual(collector.FINALIST_WORKERS, 4)

    def test_iran_sni_hygiene_domain_boundaries_and_sources(self):
        from server_hub.xray_probe import extract_sni, is_bad_sni

        # Filtered domains and their subdomains must be rejected
        for bad in ("youtube.com", "www.youtube.com", "api.telegram.org", "x.com", "foo.workers.dev"):
            self.assertTrue(is_bad_sni(bad, "tls"), f"expected bad SNI: {bad}")
        # Legitimate domains containing 'x.com' as a suffix of a larger label must NOT be false-flagged
        for good in ("nginx.com", "netflix.com", "www.microsoft.com", "cdn.cloudflare.com"):
            self.assertFalse(is_bad_sni(good, "tls"), f"expected good SNI: {good}")

        u = "vless://11111111-1111-1111-1111-111111111111@203.0.113.44:443?type=tcp&security=reality&pbk=abc&sni=www.microsoft.com#R"
        self.assertEqual(extract_sni(u), "www.microsoft.com")

        src = json.loads((Path(__file__).resolve().parent.parent / "sources.json").read_text(encoding="utf-8"))
        raw_list = src.get("github_raw", [])
        self.assertIn("https://raw.githubusercontent.com/grisha-seleznev/free-vless-keys-russia/main/sub.txt", raw_list)
        self.assertIn("https://raw.githubusercontent.com/mani-moh/pattn/master/subs/top100.txt", raw_list)
        self.assertIn("https://raw.githubusercontent.com/mani-moh/pattn/master/subs/lite500.txt", raw_list)
        self.assertIn("https://raw.githubusercontent.com/mani-moh/pattn/master/subs/categories/iran-optimized.txt", raw_list)
        self.assertNotIn("https://raw.githubusercontent.com/ndsphonemy/proxy-sub/main/wg.txt", raw_list)
        self.assertNotIn("https://raw.githubusercontent.com/ircfspace/warpsub/main/export/warp", raw_list)

    def test_globalping_https_sni_probe_and_peyvandha_rejection(self):
        import server_hub.xray_probe as xp

        class FakeResp:
            def __init__(self, obj):
                self._b = json.dumps(obj).encode("utf-8")
                self.headers = {}
            def read(self): return self._b
            def __enter__(self): return self
            def __exit__(self, *a): return False

        old_cd = xp._GLOBALPING_COOLDOWN_UNTIL
        try:
            xp._GLOBALPING_COOLDOWN_UNTIL = 0.0
            poll_https_ok = {
                "status": "finished",
                "results": [
                    {"result": {"status": "finished", "statusCode": 403, "resolvedAddress": "198.51.100.50", "rawOutput": "HTTP/2 403"}},
                    {"result": {"status": "finished", "statusCode": 200, "resolvedAddress": "198.51.100.50", "rawOutput": "HTTP/2 200"}},
                    {"result": {"status": "finished", "statusCode": None, "rawOutput": "TLS handshake timeout"}},
                ],
            }
            with mock.patch("urllib.request.urlopen", side_effect=[FakeResp({"id": "m-sni"}), FakeResp(poll_https_ok)]), \
                    mock.patch("time.sleep"):
                ok, sc = xp.globalping_verify_iran("198.51.100.50", 443, proto="vless", sni="www.microsoft.com", return_score=True)
            self.assertTrue(ok)
            self.assertAlmostEqual(sc, 0.67, places=2)

            poll_spoofed = {
                "status": "finished",
                "results": [
                    {"result": {"status": "finished", "statusCode": 302, "resolvedAddress": "10.10.34.35", "rawOutput": "peyvandha.ir"}},
                    {"result": {"status": "finished", "statusCode": 302, "resolvedAddress": "10.10.34.36", "rawOutput": "10.10.34.36"}},
                ],
            }
            with mock.patch("urllib.request.urlopen", side_effect=[FakeResp({"id": "m-sp"}), FakeResp(poll_spoofed)]), \
                    mock.patch("time.sleep"):
                ok2, sc2 = xp.globalping_verify_iran("198.51.100.50", 443, proto="vless", sni="www.microsoft.com", return_score=True)
            self.assertFalse(ok2)
            self.assertEqual(sc2, 0.0)
        finally:
            xp._GLOBALPING_COOLDOWN_UNTIL = old_cd

    def test_real_ping_stability_scoring_and_probe(self):
        import server_hub.xray_probe as xp

        # Stable low-RTT low-jitter node outranks slower jittery node; <80% pass rejected (0.0)
        rock_solid = xp.compute_ping_stability_multiplier(12, 12, avg_ms=140.0, jitter_ms=30.0)
        jittery = xp.compute_ping_stability_multiplier(10, 12, avg_ms=900.0, jitter_ms=700.0)
        unstable = xp.compute_ping_stability_multiplier(9, 12, avg_ms=150.0, jitter_ms=20.0)
        self.assertGreater(rock_solid, jittery)
        self.assertEqual(unstable, 0.0)

        with mock.patch("server_hub.xray_probe.probe_google_204_sync", side_effect=[120, 130, 125, -1, 140, 135]):
            ok_cnt, total_cnt, avg_ms, jitter_ms = xp.probe_real_ping_stability_sync(24000, count=6)
        self.assertEqual((ok_cnt, total_cnt), (5, 6))
        self.assertEqual(avg_ms, 130)
        self.assertEqual(jitter_ms, 20)


if __name__ == "__main__":
    unittest.main(verbosity=2)
