import base64
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import aha_cli  # noqa: E402
import aha_mcp  # noqa: E402
import capture_importer  # noqa: E402


class CaptureImporterTest(unittest.TestCase):
    def test_imports_har_updates_auth_snapshot_and_distills(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sdcard = root / "sdcard"
            active_dir = root / "mod"
            active_dir.mkdir(parents=True, exist_ok=True)
            cfg = {
                "active_dir": str(active_dir),
                "modules_root": str(root),
                "webui_sh": str(active_dir / "webui.sh"),
                "sdcard_root": str(sdcard),
                "data_root": str(root / "data"),
                "proc1_data_root": str(root / "proc1_data"),
                "tools_dir": str(active_dir / "tools"),
                "adb_tools_dir": str(root / "adb_tools"),
                "sdcard_tools_dir": str(root / "adb_tools"),
                "samples_dir": str(root / "samples"),
            }

            har_payload = {
                "log": {
                    "version": "1.2",
                    "entries": [
                        {
                            "startedDateTime": "2026-12-15T10:00:00.000Z",
                            "time": 125.4,
                            "request": {
                                "method": "GET",
                                "url": "https://mp.weixin.qq.com/mp/getappmsgext?__biz=MzA1&mid=12345&appmsg_token=amt_har_01&pass_ticket=pt_har_01&exportkey=ek_har_01&wxtoken=wxt_har_01&uin=u123&key=k456",
                                "headers": [
                                    {"name": "Cookie", "value": "wap_sid2=sid_har_val; wxuin=999"},
                                    {"name": "User-Agent", "value": "MicroMessenger/8.0.79"},
                                    {"name": "X-WeChat-Uin", "value": "999"},
                                    {"name": "X-WeChat-Key", "value": "wk_har_01"},
                                    {"name": "X-WeChat-AcctMode", "value": "1"},
                                    {"name": "exportkey", "value": "ek_hdr_01"},
                                ],
                            },
                            "response": {
                                "status": 200,
                                "headers": [
                                    {"name": "Content-Type", "value": "application/json"},
                                    {"name": "Set-Cookie", "value": "rewardsn=rw_01; Path=/; HttpOnly"},
                                ],
                                "content": {
                                    "mimeType": "application/json",
                                    "encoding": "base64",
                                    "text": base64.b64encode(
                                        json.dumps({"appmsgstat": {"read_num": 5000, "like_num": 120}}).encode("utf-8")
                                    ).decode("ascii"),
                                },
                            },
                        }
                    ],
                }
            }
            har_file = root / "wechat_mp.har"
            har_file.write_text(json.dumps(har_payload), encoding="utf-8")
            distill_out = root / "out" / "mp_draft.json"

            res = aha_cli.import_capture_file(
                str(har_file),
                "com.tencent.mm",
                fmt="auto",
                update_auth_snapshot=True,
                distill_out=str(distill_out),
                cfg=cfg,
            )
            self.assertTrue(res["ok"])
            self.assertEqual("har", res["format"])
            self.assertEqual(1, res["records_imported"])
            self.assertTrue(res["auth_snapshot_updated"])
            self.assertEqual(["mp.weixin.qq.com"], res["auth_hosts_updated"])
            self.assertTrue(Path(res["output_shard"]).is_file())
            self.assertTrue(distill_out.is_file())

            # Verify auth_snapshot.json holds headers, cookies, Set-Cookie, and pass_ticket/uin/key
            snap_path, snap = aha_cli.load_auth_snapshot("com.tencent.mm", cfg)
            self.assertIsNotNone(snap_path)
            mp_host = snap["hosts"]["mp.weixin.qq.com"]
            self.assertEqual("MicroMessenger/8.0.79", mp_host["headers"]["User-Agent"])
            self.assertEqual("999", mp_host["headers"]["X-WeChat-Uin"])
            self.assertEqual("wk_har_01", mp_host["headers"]["X-WeChat-Key"])
            self.assertEqual("1", mp_host["headers"]["X-WeChat-AcctMode"])
            self.assertEqual("ek_hdr_01", mp_host["headers"]["exportkey"])
            self.assertEqual("sid_har_val", mp_host["cookies"]["wap_sid2"])
            self.assertEqual("rw_01", mp_host["cookies"]["rewardsn"])
            self.assertEqual("amt_har_01", mp_host["query_params"]["appmsg_token"])
            self.assertEqual("pt_har_01", mp_host["query_params"]["pass_ticket"])
            self.assertEqual("ek_har_01", mp_host["query_params"]["exportkey"])
            self.assertEqual("wxt_har_01", mp_host["query_params"]["wxtoken"])
            self.assertEqual("u123", mp_host["query_params"]["uin"])
            self.assertEqual("k456", mp_host["query_params"]["key"])

            # Verify distilled draft parsed the base64-decoded JSON response
            draft = json.loads(distill_out.read_text(encoding="utf-8"))
            self.assertEqual(1, draft["total_records_processed"])
            ep = draft["apps"][0]["endpoints"][0]
            self.assertIn("appmsgstat", ep["response_schema"]["properties"])

    def test_imports_mitm_jsonl_with_sub_app_isolation_cli_and_mcp(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sdcard = root / "sdcard"
            active_dir = root / "mod"
            active_dir.mkdir(parents=True, exist_ok=True)
            cfg = {
                "active_dir": str(active_dir),
                "modules_root": str(root),
                "webui_sh": str(active_dir / "webui.sh"),
                "sdcard_root": str(sdcard),
                "data_root": str(root / "data"),
                "proc1_data_root": str(root / "proc1_data"),
                "tools_dir": str(active_dir / "tools"),
                "adb_tools_dir": str(root / "adb_tools"),
                "sdcard_tools_dir": str(root / "adb_tools"),
                "samples_dir": str(root / "samples"),
            }

            mitm_file = root / "mitm_flows.jsonl"
            mitm_file.write_text(
                "\n".join([
                    json.dumps({
                        "timestamp": 1797200100.5,
                        "request": {
                            "method": "POST",
                            "url": "https://api.mini.test/v1/orders",
                            "headers": {
                                "Authorization": "Bearer sub-a-token",
                                "Content-Type": "application/json",
                            },
                            "body": {"page": 1},
                        },
                        "response": {
                            "status_code": 200,
                            "headers": {"Content-Type": "application/json"},
                            "body": {"orders": [{"id": 10}]},
                        },
                    }),
                ]) + "\n",
                encoding="utf-8",
            )

            # Test via CLI subprocess
            env = {
                "PATH": "/usr/bin:/bin",
                "AHA_ACTIVE_DIR": cfg["active_dir"],
                "AHA_SDCARD_ROOT": cfg["sdcard_root"],
                "AHA_DATA_ROOT": cfg["data_root"],
                "AHA_PROC1_DATA_ROOT": cfg["proc1_data_root"],
                "AHA_ADB_TOOLS_DIR": cfg["adb_tools_dir"],
                "AHA_SAMPLES_DIR": cfg["samples_dir"],
                "AHA_DISABLE_NSENTER": "1",
            }
            proc = subprocess.run(
                [
                    sys.executable,
                    str(TOOLS_DIR / "aha_cli.py"),
                    "import-capture",
                    str(mitm_file),
                    "--package", "com.tencent.mm",
                    "--sub-app", "wxaaaaaaaaaaaaaaaa",
                    "--sub-app-name", "OrderMini",
                    "--format", "mitm-jsonl",
                    "--update-auth-snapshot",
                    "--json",
                ],
                env=env,
                capture_output=True,
                text=True,
                check=True,
            )
            cli_out = json.loads(proc.stdout)
            self.assertTrue(cli_out["ok"])
            self.assertEqual("mitm-jsonl", cli_out["format"])
            self.assertEqual("wxaaaaaaaaaaaaaaaa", cli_out["sub_app_id"])

            # Verify sub_app_id isolation inside auth_snapshot.json
            _, snap = aha_cli.load_auth_snapshot("com.tencent.mm", cfg)
            hdrs_a, matched_a = aha_cli._select_snapshot_headers(snap, "api.mini.test", sub_app_id="wxaaaaaaaaaaaaaaaa")
            self.assertEqual("Bearer sub-a-token", hdrs_a["Authorization"])
            self.assertEqual("wxaaaaaaaaaaaaaaaa@api.mini.test", matched_a)

            # Test via MCP aha_import_capture for a second sub-app on the SAME host
            mitm_b = root / "mitm_b.jsonl"
            mitm_b.write_text(
                json.dumps({
                    "method": "GET",
                    "url": "https://api.mini.test/v1/profile",
                    "req_headers": {"Authorization": "Bearer sub-b-token"},
                    "status": 200,
                    "resp_headers": {"Content-Type": "application/json"},
                    "resp_body": "{\"user\":\"bob\"}",
                }) + "\n",
                encoding="utf-8",
            )
            srv = aha_mcp.AhaMcpServer(cfg=cfg)
            self.assertIn("aha_import_capture", [t["name"] for t in srv.build_tools_list()])
            ok_mcp, payload_mcp = srv.call_tool(
                "aha_import_capture",
                {
                    "input_path": str(mitm_b),
                    "package": "com.tencent.mm",
                    "sub_app_id": "wxbbbbbbbbbbbbbbbb",
                    "sub_app_name": "ProfileMini",
                    "update_auth_snapshot": True,
                },
            )
            self.assertTrue(ok_mcp)
            self.assertEqual(1, payload_mcp["records_imported"])

            # Both sub-apps stay cleanly isolated on the same host
            _, snap2 = aha_cli.load_auth_snapshot("com.tencent.mm", cfg)
            hdrs_a2, _ = aha_cli._select_snapshot_headers(snap2, "api.mini.test", sub_app_id="wxaaaaaaaaaaaaaaaa")
            hdrs_b2, _ = aha_cli._select_snapshot_headers(snap2, "api.mini.test", sub_app_id="wxbbbbbbbbbbbbbbbb")
            self.assertEqual("Bearer sub-a-token", hdrs_a2["Authorization"])
            self.assertEqual("Bearer sub-b-token", hdrs_b2["Authorization"])


if __name__ == "__main__":
    unittest.main()
