import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import unittest


REPO_ROOT = Path(__file__).resolve().parents[2]
MODULE_DIR = REPO_ROOT / "zygisk-module"
WEBROOT_DIR = MODULE_DIR / "webroot"
WEBUI_SH = MODULE_DIR / "webui.sh"
CUSTOMIZE_SH = MODULE_DIR / "customize.sh"
ACTION_SH = MODULE_DIR / "action.sh"
UPDATE_BINARY = MODULE_DIR / "META-INF" / "com" / "google" / "android" / "update-binary"
GRADLE_KTS = REPO_ROOT / "app" / "build.gradle.kts"


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(0o755)


class WebUiStaticAssetsTest(unittest.TestCase):
    def test_shell_scripts_pass_sh_syntax_check(self) -> None:
        for script in (WEBUI_SH, CUSTOMIZE_SH, ACTION_SH, UPDATE_BINARY):
            self.assertTrue(script.is_file(), f"Missing shell script: {script}")
            proc = subprocess.run(
                ["sh", "-n", str(script)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(
                0,
                proc.returncode,
                f"sh -n failed for {script}:\n{proc.stderr}",
            )

    def test_js_assets_pass_node_check_when_available(self) -> None:
        node = shutil.which("node")
        if not node:
            self.skipTest("node not available in PATH")
        js_files = sorted(WEBROOT_DIR.glob("*.js"))
        self.assertTrue(js_files, "Expected at least one JS file in webroot/")
        for js_file in js_files:
            proc = subprocess.run(
                [node, "--check", str(js_file)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(
                0,
                proc.returncode,
                f"node --check failed for {js_file}:\n{proc.stderr}",
            )

    def test_webroot_html_css_js_structure_and_offline_contract(self) -> None:
        index_html = (WEBROOT_DIR / "index.html").read_text(encoding="utf-8")
        style_css = (WEBROOT_DIR / "style.css").read_text(encoding="utf-8")
        app_js = (WEBROOT_DIR / "app.js").read_text(encoding="utf-8")

        # The manager loads a classic script from a file or custom scheme.
        self.assertEqual({"index.html", "style.css", "app.js"}, {p.name for p in WEBROOT_DIR.iterdir()})
        self.assertIn('name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, viewport-fit=cover"', index_html)
        self.assertIn('name="color-scheme" content="light dark"', index_html)
        self.assertEqual(["/internal/colors.css", "/internal/insets.css", "./style.css"],
                         re.findall(r'<link rel="stylesheet" href="([^"]+)">', index_html))
        self.assertEqual(['<script defer src="./app.js">'], re.findall(r'<script\b[^>]*>', index_html, re.I))
        self.assertNotRegex(index_html + style_css, r'(?i)https?://|@import|(?:src|href)=["\x27]//')
        # Vue uses W3C namespace identifiers to create SVG and MathML elements.
        self.assertNotRegex(app_js, r'https?://(?!www\.w3\.org/(?:2000/svg|1999/xlink|1998/Math/MathML))')
        self.assertNotRegex(app_js, r'\b(?:import|fetch)\s*\(|\bXMLHttpRequest\b')
        self.assertRegex(app_js, r'^\(function\(\)\s*\{')
        self.assertIn('id="app"', index_html)

        # Inspect the compiled target list. Logs belong to overview, outside the bar.
        targets = re.findall(r'\{id:"([^"]+)",label:"([^"]+)"\}', app_js)
        self.assertEqual([("status", "概览"), ("scope", "作用域"), ("captures", "捕获"), ("tools", "工具")], targets)
        self.assertIn("data-tab-target", app_js)
        for label in ('["运行","日志"]', '["应用","配置文件"]', "运行诊断", "Logcat", "加载演示数据"):
            self.assertIn(label, app_js)
        # Native controls and local Vue components remain in the offline bundle.
        for control in ('role:"switch"', 'role:"tablist"', 'role:"dialog"', 'type:"search"',
                        "aria-modal", "aria-checked", "aria-selected", "aria-expanded",
                        "app-icon", "app-context", "badge positive", "badge method", "badge status-code",
                        "badge protocol count", "已同步", "同步中",
                        "复制 JSON", "同步去重", "复制命令", "全部展开", "全部折叠"):
            self.assertIn(control, app_js)
        # The host supplies window insets, while COUI controls keep their own color pairs.
        for token in ("--accent", "--accent-text", "--card", ".segments", ".switch", ".badge",
                      ".positive", ".info", ".warning", ".negative", ".protocol", ".neutral",
                      "--window-inset-top", "--window-inset-bottom", "env(safe-area-inset-top",
                      "env(safe-area-inset-bottom", ".app-icon", "prefers-color-scheme:dark",
                      "prefers-reduced-motion:reduce", "@keyframes shimmer", "grid-template-rows:0fr",
                      "grid-template-rows:1fr", ".forward-enter-from", ".back-enter-from"):
            self.assertIn(token, style_css)
        for name, colors in {"accent": ["#0080ff", "#1a8cff"], "accent-text": ["#0080ff", "#5c9dff"],
                             "canvas": ["#f0f1f2", "#000"], "card": ["#fff", "#1a1a1a"]}.items():
            self.assertEqual(colors, re.findall(rf'--{name}:\s*([^;}}]+)', style_css))
        self.assertNotRegex(style_css, r'(?i)#087f62|#6ce1bf|var\(--primary\b')
        self.assertRegex(style_css, r'--end:\s*calc\(var\(--inset-bottom\) \+ 124px\)')

        def declarations(selector: str) -> str:
            match = re.search(re.escape(selector) + r'\{([^}]+)\}', style_css)
            self.assertIsNotNone(match, f"Missing CSS for {selector}")
            return match.group(1)

        bar = declarations(".floating-bar")
        for rule in ("position:fixed", "left:20px", "right:20px", "max-width:400px", "height:64px",
                     "bottom:calc(var(--inset-bottom) + 26px)", "padding:4px", "border-radius:9999px",
                     "touch-action:none", "box-shadow:inset", "var(--nudge"):
            self.assertIn(rule, bar)
        # The blurred base, moving refraction layer and text render separately.
        glass = declarations(".floating-bar:before")
        for rule in ("backdrop-filter:blur(", "-webkit-backdrop-filter:blur(", "saturate(190%)",
                     "var(--glass-tint)", "radial-gradient", "var(--shine", "var(--rim)", "var(--reflection)"):
            self.assertIn(rule, glass)
        self.assertIn("grid-template-columns:repeat(4,", declarations(".bar-track"))
        self.assertIn("pointer-events:none", declarations(".bar-scrim"))
        self.assertIn("height:calc(104px + var(--inset-bottom))", declarations(".bar-scrim"))
        lens = declarations(".liquid-lens")
        for rule in ("width:25%", "height:56px", "border-radius:9999px", "translate3d",
                     "scale(var(--sx", "var(--sy", "pointer-events:none"):
            self.assertIn(rule, lens)
        self.assertIn("url(#glass-optics)", declarations(".refract.pressed .liquid-lens"))
        self.assertIn("feDisplacementMap", app_js)
        for event in ("onPointerdown", "onPointermove", "onPointerup", "onPointercancel",
                      "onLostpointercapture", "setPointerCapture", "requestAnimationFrame"):
            self.assertIn(event, app_js)

        # Check both bridge call signatures without depending on minified local variable names.
        self.assertRegex(app_js, r'([\w$]+)\.exec\(([\w$]+)\).{0,100}\1\.exec\(\2,"\{\}",[\w$]+\)')
        for marker in ("window.ksu", "window.kernelsu", ".toast(", "ksu://icon/", "getPackagesInfo",
                       "listPackages", "AHA_B64", "atob(", "btoa(", "data-toggle-tool-app",
                       "/data/adb/modules/aha_zygisk/webui.sh"):
            self.assertIn(marker, app_js)
        for command in ("status", "scope-get", "scope-set", "packages", "restart", "captures",
                        "capture-mode", "capture-tail", "capture-export", "capture-clear", "tools",
                        "tool-delete", "sync-settled", "logs", "full", "auth_only", "errors_only"):
            self.assertIn(f'"{command}"', app_js)

        # action.sh must not use the grep -c ... || echo 0 double-zero pattern
        action_text = ACTION_SH.read_text(encoding="utf-8")
        self.assertNotIn("grep -c \"aha_zygisk\" \"/proc/$PID/maps\" 2>/dev/null || echo 0", action_text)

    def test_gradle_and_customize_packaging_and_hotsync_consistency(self) -> None:
        gradle_text = GRADLE_KTS.read_text(encoding="utf-8")
        customize_text = CUSTOMIZE_SH.read_text(encoding="utf-8")

        # Gradle packaging & doFirst validation gate
        self.assertIn('"webui.sh"', gradle_text)
        self.assertIn('"webroot/**"', gradle_text)
        self.assertIn('zygiskTemplateDir.resolve("webui.sh")', gradle_text)
        self.assertIn('zygiskTemplateDir.resolve("webroot/index.html")', gradle_text)
        self.assertIn('permissions { unix("rwxr-xr-x") }', gradle_text)
        self.assertIn('permissions { unix("rw-r--r--") }', gradle_text)

        # customize.sh manifest check, permission, and rebootless hot-sync
        self.assertIn("webui.sh", customize_text)
        self.assertIn("webroot/index.html", customize_text)
        self.assertIn('set_perm "$MODPATH/webui.sh" 0 0 0755', customize_text)
        self.assertIn("aha_publish webui.sh 0755", customize_text)
        self.assertIn("aha_publish_webroot", customize_text)


class WebUiBackendScriptTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.modules_root = self.root / "modules"
        self.active_dir = self.modules_root / "aha_zygisk"
        self.update_dir = self.root / "modules_update" / "aha_zygisk"
        self.sdcard_root = self.root / "sdcard"
        self.data_root = self.root / "data_data"
        self.proc1_data_root = self.root / "proc1_data_user_0"
        self.proc_root = self.root / "proc"
        self.tools_dir = self.active_dir / "tools"
        self.sdcard_tools_dir = self.sdcard_root / "Download" / "AhaTools"
        self.fake_bin = self.root / "bin"
        self.am_log = self.root / "am_calls.log"

        for d in (
            self.active_dir / "dex",
            self.modules_root / "zygisksu",
            self.sdcard_root,
            self.data_root,
            self.proc1_data_root,
            self.proc_root,
            self.tools_dir,
            self.sdcard_tools_dir,
            self.fake_bin,
        ):
            d.mkdir(parents=True, exist_ok=True)

        # Module metadata & DEX fixture
        (self.active_dir / "module.prop").write_text(
            "id=aha_zygisk\nname=AHA Runtime\nversion=v0.2.0\nversionCode=2\n",
            encoding="utf-8",
        )
        self.dex_bytes = b"dex\n039\x00" + b"AHA_MOCK_DEX" * 16
        (self.active_dir / "dex" / "classes.dex").write_bytes(self.dex_bytes)
        (self.active_dir / "scope.conf").write_text(
            "# Initial scope\ncom.example.shop\ncom.example.shop:worker\ncom.demo.idle\n",
            encoding="utf-8",
        )
        (self.active_dir / "scope.conf").chmod(0o600)

        # Fake Zygisk Next module
        (self.modules_root / "zygisksu" / "module.prop").write_text(
            "id=zygisksu\nname=Zygisk Next\nversion=v1.2.8\n",
            encoding="utf-8",
        )

        # Fake action.sh inside active_dir
        _write_executable(
            self.active_dir / "action.sh",
            "#!/bin/sh\necho 'AHA Runtime'\necho 'Active version  v0.2.0'\n",
        )

        # Fake /proc/<pid>/maps fixtures
        (self.proc_root / "1001").mkdir()
        (self.proc_root / "1001" / "maps").write_text(
            "70000000-70010000 r-xp 00000000 00:00 0 /system/lib64/libc.so\n",
            encoding="utf-8",
        )
        (self.proc_root / "1002").mkdir()
        (self.proc_root / "1002" / "maps").write_text(
            "71000000-71020000 r-xp 00000000 00:00 0 /data/adb/modules/aha_zygisk/zygisk/arm64-v8a.so\n",
            encoding="utf-8",
        )

        # Fake Android CLI commands in fake_bin
        _write_executable(
            self.fake_bin / "pidof",
            """#!/bin/sh
case "$1" in
  com.example.shop) echo "1001" ;;
  com.example.shop:worker) echo "1002" ;;
  *) exit 1 ;;
esac
""",
        )
        _write_executable(
            self.fake_bin / "ps",
            """#!/bin/sh
echo "PID ARGS"
echo "1001 com.example.shop"
echo "1002 com.example.shop:worker"
echo "2001 com.android.settings"
""",
        )
        _write_executable(
            self.fake_bin / "pm",
            """#!/bin/sh
if [ "$1" = "list" ] && [ "$2" = "packages" ] && [ "$3" = "-3" ]; then
  echo "package:com.example.shop"
  echo "package:com.demo.idle"
  echo "package:com.demo.extra"
elif [ "$1" = "list" ] && [ "$2" = "packages" ]; then
  echo "package:com.example.shop"
  echo "package:com.demo.idle"
  echo "package:com.demo.extra"
  echo "package:com.android.settings"
else
  exit 1
fi
""",
        )
        _write_executable(
            self.fake_bin / "am",
            f"""#!/bin/sh
echo "$*" >> "{self.am_log}"
exit 0
""",
        )
        _write_executable(
            self.fake_bin / "logcat",
            """#!/bin/sh
echo '12-13 16:40:01.102 I/AhaRuntime(1001): Java runtime handed off for "com.example.shop"'
echo '12-13 16:40:02.200 W/AhaRuntime(1001): Slow probe rescan \\ retry=1'
""",
        )

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _run_webui(self, *args: str) -> tuple[int, dict]:
        env = os.environ.copy()
        env["PATH"] = f"{self.fake_bin}:{env.get('PATH', '')}"
        env["AHA_MODULES_ROOT"] = str(self.modules_root)
        env["AHA_ACTIVE_DIR"] = str(self.active_dir)
        env["AHA_UPDATE_DIR"] = str(self.update_dir)
        env["AHA_SDCARD_ROOT"] = str(self.sdcard_root)
        env["AHA_DATA_ROOT"] = str(self.data_root)
        env["AHA_PROC1_DATA_ROOT"] = str(self.proc1_data_root)
        env["AHA_PROC_ROOT"] = str(self.proc_root)
        env["AHA_TOOLS_DIR"] = str(self.tools_dir)
        env["AHA_SDCARD_TOOLS_DIR"] = str(self.sdcard_tools_dir)

        proc = subprocess.run(
            ["sh", str(WEBUI_SH), *args],
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )
        raw_out = proc.stdout.strip()
        # Must strictly be a single non-empty Base64 line
        self.assertTrue(raw_out, f"Empty stdout for {args}; stderr={proc.stderr}")
        self.assertNotIn("\n", raw_out, f"Response must be single-line Base64 for {args}")
        decoded = base64.b64decode(raw_out).decode("utf-8")
        return proc.returncode, json.loads(decoded)

    def test_status_reports_runtime_zygisk_dex_and_maps(self) -> None:
        rc, data = self._run_webui("status")
        self.assertEqual(0, rc)
        self.assertTrue(data["ok"])
        self.assertEqual("v0.2.0", data["module"]["version"])
        self.assertTrue(data["module"]["enabled"])
        self.assertEqual("Zygisk Next", data["zygisk"]["implementation"])
        self.assertEqual("v1.2.8", data["zygisk"]["version"])
        expected_sha12 = hashlib.sha256(self.dex_bytes).hexdigest()[:12]
        self.assertEqual(len(self.dex_bytes), data["dex"]["bytes"])
        self.assertEqual(expected_sha12, data["dex"]["sha256_12"])
        self.assertTrue(data["scope"]["valid"])
        self.assertEqual(3, data["scope"]["count"])
        self.assertEqual(2, data["scope"]["running_count"])

        procs = {p["process"]: p for p in data["processes"]}
        self.assertEqual(1001, procs["com.example.shop"]["pid"])
        self.assertEqual(0, procs["com.example.shop"]["resident_so_maps"])
        self.assertEqual(1002, procs["com.example.shop:worker"]["pid"])
        self.assertEqual(1, procs["com.example.shop:worker"]["resident_so_maps"])
        self.assertFalse(procs["com.demo.idle"]["running"])

    def test_packages_user_and_all_and_filter_validation(self) -> None:
        rc, user_data = self._run_webui("packages", "user")
        self.assertEqual(0, rc)
        by_pkg = {p["package"]: p for p in user_data["packages"]}
        self.assertEqual({"com.example.shop", "com.demo.idle", "com.demo.extra"}, set(by_pkg.keys()))
        self.assertTrue(by_pkg["com.example.shop"]["in_scope"])
        self.assertTrue(by_pkg["com.example.shop"]["has_subprocesses"])
        self.assertTrue(by_pkg["com.example.shop"]["running"])
        self.assertEqual(1001, by_pkg["com.example.shop"]["pid"])
        self.assertFalse(by_pkg["com.demo.extra"]["in_scope"])

        rc, all_data = self._run_webui("packages", "all")
        self.assertEqual(0, rc)
        all_pkgs = {p["package"] for p in all_data["packages"]}
        self.assertIn("com.android.settings", all_pkgs)

        rc, bad = self._run_webui("packages", "user;id")
        self.assertNotEqual(0, rc)
        self.assertFalse(bad["ok"])

    def test_scope_get_and_atomic_scope_set_with_strict_boundaries(self) -> None:
        rc, got = self._run_webui("scope-get")
        self.assertEqual(0, rc)
        self.assertTrue(got["valid"])
        self.assertEqual(["com.example.shop", "com.example.shop:worker", "com.demo.idle"], got["entries"])

        # Valid update including inline comments, CRLF, and exact 255-byte entry
        exact_255 = "a." + ("b" * 253)
        self.assertEqual(255, len(exact_255))
        valid_text = f" # comment\r\n\tcom.example.demo  # inline\ncom.example.demo:worker_2\n{exact_255}\n"
        b64_valid = base64.b64encode(valid_text.encode("utf-8")).decode("ascii")
        rc, saved = self._run_webui("scope-set", b64_valid)
        self.assertEqual(0, rc)
        self.assertTrue(saved["saved"])
        self.assertEqual(3, saved["count"])
        self.assertEqual(0o600, stat.S_IMODE((self.active_dir / "scope.conf").stat().st_mode))
        self.assertEqual([], list(self.active_dir.glob(".scope.conf.tmp.*")))

        # Boundary rejections must fail closed and NOT overwrite scope.conf
        original_content = (self.active_dir / "scope.conf").read_bytes()
        invalid_payloads = [
            b"com.example.demo\x00hidden\n",  # embedded NUL
            b"a\n",  # missing dot
            b"a.b:\n",  # empty suffix
            b"a.b:.\n",  # suffix starts with dot
            b"a.b::x\n",  # double colon
            b"a.b:/x\n",  # invalid char in suffix
            b"a..b\n",  # empty segment
            b".a.b\n",  # leading dot
            b"com.example.*\n",  # wildcard
            b"a.b c.d\n",  # space separated
            ("a." + ("b" * 254) + "\n").encode("utf-8"),  # 256 bytes > 255
            ("a.b\n" * 257).encode("utf-8"),  # 257 entries > 256
            b"#" + (b"x" * 65536),  # > 64 KiB
        ]
        for payload in invalid_payloads:
            b64_bad = base64.b64encode(payload).decode("ascii")
            rc, res = self._run_webui("scope-set", b64_bad)
            self.assertNotEqual(0, rc, f"Expected failure for payload: {payload[:40]!r}")
            self.assertFalse(res["ok"])
            self.assertEqual(original_content, (self.active_dir / "scope.conf").read_bytes())

        # Invalid Base64 characters rejected
        rc, res = self._run_webui("scope-set", "YWJj;id")
        self.assertNotEqual(0, rc)
        self.assertFalse(res["ok"])

        # Exact 256 entries accepted
        max_256 = "".join(f"com.app.p{i}\n" for i in range(256))
        rc, res = self._run_webui("scope-set", base64.b64encode(max_256.encode("utf-8")).decode("ascii"))
        self.assertEqual(0, rc)
        self.assertEqual(256, res["count"])

        # Explicitly empty scope.conf accepted
        rc, res = self._run_webui("scope-set", "")
        self.assertEqual(0, rc)
        self.assertEqual(0, res["count"])
        self.assertEqual(0, res["bytes"])

    def test_restart_validation_and_execution(self) -> None:
        rc, res = self._run_webui("restart", "com.example.shop")
        self.assertEqual(0, rc)
        self.assertTrue(res["stopped"])
        self.assertEqual("force-stop com.example.shop", self.am_log.read_text(encoding="utf-8").strip())

        for bad_pkg in ("com.example.shop:worker", "com.example.shop;id", "../etc/passwd", "single"):
            rc, err = self._run_webui("restart", bad_pkg)
            self.assertNotEqual(0, rc)
            self.assertFalse(err["ok"])

    def test_captures_scan_tail_export_and_clear(self) -> None:
        ext_dir = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "aha_captures"
        int_dir = self.data_root / "com.example.shop" / "files" / "aha_captures"
        ext_dir.mkdir(parents=True, exist_ok=True)
        int_dir.mkdir(parents=True, exist_ok=True)

        shard1 = ext_dir / "capture-1700000000000-0001.jsonl"
        shard2 = ext_dir / "capture-1700000001000-0002.jsonl"
        int_shard = int_dir / "capture-1700000000000-0001.jsonl"
        idx_file = ext_dir / "captured_endpoints.idx"
        idx_tmp = ext_dir / ".captured_endpoints.idx.tmp.123"
        unrelated = ext_dir / "keep-me.txt"

        rec1 = json.dumps({"method": "GET", "status_code": 200, "normalized_path": "/v1/feed"})
        rec2 = json.dumps({"method": "POST", "status_code": 429, "normalized_path": "/v1/order", "response_body": "{\"err\":\"limit\"}"})
        shard1.write_text(rec1 + "\n", encoding="utf-8")
        shard2.write_text(rec1 + "\n" + rec2 + "\n{incomplete tail\n", encoding="utf-8")
        int_shard.write_text(rec1 + "\n", encoding="utf-8")
        idx_file.write_text(
            "# aha.captured_index.v1\n"
            "# app_version_code=100\n"
            "GET api.example.com/v1/feed\t1\t1\t1700000000000\tfp1\n"
            "POST api.example.com/v1/order\t0\t0\t1700000000500\t\n"
            "GET api.example.com/v1/detail\t1\t1\t1700000001000\tfp2\n",
            encoding="utf-8",
        )
        idx_tmp.write_text("stale tmp\n", encoding="utf-8")
        unrelated.write_text("do not delete\n", encoding="utf-8")

        os.utime(shard1, (1700000000, 1700000000))
        os.utime(int_shard, (1700000000, 1700000000))
        os.utime(shard2, (1700000500, 1700000500))

        rc, caps = self._run_webui("captures")
        self.assertEqual(0, rc)
        apps = {a["package"]: a for a in caps["apps"]}
        self.assertEqual(3, apps["com.example.shop"]["shards"])
        self.assertEqual(2, apps["com.example.shop"]["external_shards"])
        self.assertEqual(1, apps["com.example.shop"]["internal_shards"])
        self.assertEqual(1700000500, apps["com.example.shop"]["latest_mtime"])
        self.assertEqual(2, apps["com.example.shop"]["captured_unique_endpoints"])
        self.assertEqual(0, apps["com.demo.idle"]["shards"])
        self.assertEqual(0, apps["com.demo.idle"]["captured_unique_endpoints"])

        rc, tail_res = self._run_webui("capture-tail", "com.example.shop", "2")
        self.assertEqual(0, rc)
        self.assertEqual("capture-1700000001000-0002.jsonl", tail_res["shard_name"])
        self.assertEqual(2, len(tail_res["lines"]))
        self.assertEqual(rec2, tail_res["lines"][0])
        self.assertEqual("{incomplete tail", tail_res["lines"][1])

        # Limit above 50 is safely clamped to 50
        rc, clamped = self._run_webui("capture-tail", "com.example.shop", "999")
        self.assertEqual(0, rc)
        self.assertEqual(50, clamped["limit"])

        # Large shard (>160 KiB) streams through stdin without ARG_MAX or slow char-by-char awk loops
        large_shard = ext_dir / "capture-1700000002000-0003.jsonl"
        big_body = ("A" * 12000) + "\t\"\\line\x01end"
        big_lines = [
            json.dumps({"method": "GET", "status_code": 200, "idx": i, "response_body": big_body})
            for i in range(16)
        ]
        large_shard.write_text("\n".join(big_lines) + "\n", encoding="utf-8")
        os.utime(large_shard, (1700000600, 1700000600))
        rc, large_tail = self._run_webui("capture-tail", "com.example.shop", "20")
        self.assertEqual(0, rc)
        self.assertEqual("capture-1700000002000-0003.jsonl", large_tail["shard_name"])
        self.assertEqual(16, len(large_tail["lines"]))
        self.assertEqual(big_body, json.loads(large_tail["lines"][-1])["response_body"])
        large_shard.unlink()

        # Export preserves both external and colliding internal shard names
        rc, exp = self._run_webui("capture-export", "com.example.shop")
        self.assertEqual(0, rc)
        self.assertEqual(3, exp["exported_files"])
        export_dir = Path(exp["export_dir"])
        self.assertTrue((export_dir / "capture-1700000000000-0001.jsonl").is_file())
        self.assertTrue((export_dir / "capture-1700000001000-0002.jsonl").is_file())
        self.assertTrue((export_dir / "internal-capture-1700000000000-0001.jsonl").is_file())

        # Clear removes capture-*.jsonl shards + captured_endpoints.idx and preserves unrelated files
        rc, clr = self._run_webui("capture-clear", "com.example.shop")
        self.assertEqual(0, rc)
        self.assertEqual(3, clr["deleted_files"])
        self.assertTrue(clr["index_cleared"])
        self.assertFalse(shard1.exists())
        self.assertFalse(shard2.exists())
        self.assertFalse(int_shard.exists())
        self.assertFalse(idx_file.exists())
        self.assertFalse(idx_tmp.exists())
        self.assertTrue(unrelated.is_file())

    def test_logs_and_unsupported_command(self) -> None:
        rc, logs = self._run_webui("logs", "80")
        self.assertEqual(0, rc)
        self.assertEqual(80, logs["lines_requested"])
        self.assertIn('Java runtime handed off for "com.example.shop"', logs["logcat"])
        self.assertIn("AHA Runtime", logs["diagnostics"])

        rc, bad = self._run_webui("unknown-cmd")
        self.assertNotEqual(0, rc)
        self.assertFalse(bad["ok"])

    def test_captures_fallback_to_proc1_namespace_dir(self) -> None:
        # Simulate Android 14+ mount namespace where /data/data/<pkg> is missing but
        # /proc/1/root/data/user/0/<pkg>/files/aha_captures is visible.
        ns_dir = self.proc1_data_root / "com.demo.idle" / "files" / "aha_captures"
        ns_dir.mkdir(parents=True, exist_ok=True)
        ns_shard = ns_dir / "capture-1700000009000-0001.jsonl"
        rec = json.dumps({"method": "GET", "status_code": 200, "normalized_path": "/v1/ns"})
        ns_shard.write_text(rec + "\n", encoding="utf-8")

        rc, caps = self._run_webui("captures")
        self.assertEqual(0, rc)
        apps = {a["package"]: a for a in caps["apps"]}
        self.assertEqual(1, apps["com.demo.idle"]["shards"])
        self.assertEqual(1, apps["com.demo.idle"]["internal_shards"])
        self.assertEqual(str(ns_dir), apps["com.demo.idle"]["path"])

        rc, tail = self._run_webui("capture-tail", "com.demo.idle", "10")
        self.assertEqual(0, rc)
        self.assertEqual([rec], tail["lines"])

        rc, exp = self._run_webui("capture-export", "com.demo.idle")
        self.assertEqual(0, rc)
        self.assertEqual(1, exp["exported_files"])

        rc, clr = self._run_webui("capture-clear", "com.demo.idle")
        self.assertEqual(0, rc)
        self.assertEqual(1, clr["deleted_files"])
        self.assertFalse(ns_shard.exists())

    def test_tools_registry_scan_and_safe_delete(self) -> None:
        draft_v1 = {
            "schema_version": "aha.contract.draft.v1",
            "apps": [
                {
                    "package_name": "com.example.shop",
                    "draft_tools": [{"name": "shop_get_feed", "method": "GET"}],
                }
            ],
        }
        simple_doc = {
            "package": "com.demo.idle",
            "tools": [{"name": "idle_ping", "method": "GET"}],
        }
        (self.tools_dir / "com.example.shop.json").write_text(json.dumps(draft_v1), encoding="utf-8")
        (self.sdcard_tools_dir / "com.demo.idle.json").write_text(json.dumps(simple_doc), encoding="utf-8")
        # Oversized file (> 512 KiB) and symlink must be skipped safely
        (self.tools_dir / "huge.json").write_bytes(b"{" + b" " * 530000 + b"}")
        (self.tools_dir / "link.json").symlink_to(self.tools_dir / "com.example.shop.json")

        rc, res = self._run_webui("tools")
        self.assertEqual(0, rc)
        self.assertTrue(res["ok"])
        self.assertEqual([str(self.tools_dir), str(self.sdcard_tools_dir)], res["storage_dirs"])
        self.assertIn("webui.sh tools", res["agent_command"])

        files_by_name = {f["name"]: f for f in res["files"]}
        self.assertEqual({"com.example.shop.json", "com.demo.idle.json"}, set(files_by_name.keys()))
        self.assertEqual("module", files_by_name["com.example.shop.json"]["source"])
        self.assertEqual("adb", files_by_name["com.demo.idle.json"]["source"])
        decoded_shop = json.loads(base64.b64decode(files_by_name["com.example.shop.json"]["content_b64"]).decode("utf-8"))
        self.assertEqual("aha.contract.draft.v1", decoded_shop["schema_version"])

        # Reject invalid source, path traversal, dotfiles, non-json
        for src, name in (
            ("other", "com.demo.idle.json"),
            ("module", "../scope.conf"),
            ("module", ".hidden.json"),
            ("module", "bad.txt"),
            ("module", "link.json"),
        ):
            rc, bad = self._run_webui("tool-delete", src, name)
            self.assertNotEqual(0, rc, f"Expected rejection for ({src}, {name})")
            self.assertFalse(bad["ok"])

        # Valid deletion succeeds (both canonical "adb" and backwards-compat alias "download")
        rc, deleted = self._run_webui("tool-delete", "adb", "com.demo.idle.json")
        self.assertEqual(0, rc)
        self.assertTrue(deleted["deleted"])
        self.assertFalse((self.sdcard_tools_dir / "com.demo.idle.json").exists())

    def test_scope_add_remove_sync_settled_and_bridge_info(self) -> None:
        # 1. scope-add & idempotent re-add & scope-remove
        rc, added = self._run_webui("scope-add", "com.demo.brandnew")
        self.assertEqual(0, rc)
        self.assertTrue(added["ok"])
        self.assertTrue(added["added"])
        self.assertEqual(4, added["count"])

        rc, dup = self._run_webui("scope-add", "com.demo.brandnew")
        self.assertEqual(0, rc)
        self.assertFalse(dup["added"])
        self.assertTrue(dup["already_present"])

        rc, removed = self._run_webui("scope-remove", "com.demo.brandnew")
        self.assertEqual(0, rc)
        self.assertTrue(removed["removed"])
        self.assertEqual(3, removed["count"])

        # 2. sync-settled extracts endpoint_key & noise_endpoints_excluded into settled_endpoints.txt
        contract = {
            "package_name": "com.example.shop",
            "tools": [
                {"name": "shop_feed", "endpoint_key": "GET api.shop.example/v1/feed"},
                {"name": "shop_detail", "endpoint_key": "POST api.shop.example/v1/detail"},
            ],
            "noise_endpoints_excluded": ["GET api.shop.example/v1/banner"],
        }
        (self.sdcard_tools_dir / "com.example.shop.json").write_text(
            json.dumps(contract, indent=2), encoding="utf-8"
        )
        rc, synced = self._run_webui("sync-settled")
        self.assertEqual(0, rc)
        self.assertTrue(synced["ok"])
        self.assertEqual(1, len(synced["synced"]))
        self.assertEqual("com.example.shop", synced["synced"][0]["package"])
        self.assertEqual(3, synced["synced"][0]["rules"])

        manifest = Path(synced["synced"][0]["path"])
        self.assertTrue(manifest.is_file())
        lines = manifest.read_text(encoding="utf-8").splitlines()
        self.assertIn("GET api.shop.example/v1/feed", lines)
        self.assertIn("POST api.shop.example/v1/detail", lines)
        self.assertIn("GET api.shop.example/v1/banner", lines)

        # 3. bridge-info reports live .bridge_endpoint without exposing token
        cap_dir = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "aha_captures"
        (cap_dir / ".bridge_endpoint").write_text(
            json.dumps({"port": 45123, "token": "secret1234", "pid": 1001}),
            encoding="utf-8",
        )
        rc, binfo = self._run_webui("bridge-info", "com.example.shop")
        self.assertEqual(0, rc)
        self.assertTrue(binfo["ok"])
        self.assertEqual(1, len(binfo["bridges"]))
        b0 = binfo["bridges"][0]
        self.assertTrue(b0["has_endpoint"])
        self.assertTrue(b0["alive"])
        self.assertEqual(45123, b0["port"])
        self.assertEqual(1001, b0["pid"])
        self.assertNotIn("token", b0)

    def test_wake_headless_stop_headless_and_sync_settled_perms(self) -> None:
        # Mock dumpsys, content, cmd, chcon, and extend pidof/am for headless wakeup testing
        wake_log = self.root / "wake.log"
        cap_dir = self.sdcard_root / "Android" / "data" / "com.demo.idle" / "files" / "aha_captures"
        cap_dir.mkdir(parents=True, exist_ok=True)
        (self.proc_root / "2020").mkdir(parents=True, exist_ok=True)

        _write_executable(
            self.fake_bin / "cmd",
            f"""#!/bin/sh
echo "cmd $*" >> "{wake_log}"
exit 0
""",
        )
        _write_executable(
            self.fake_bin / "dumpsys",
            """#!/bin/sh
if [ "$1" = "package" ] && [ "$2" = "com.demo.idle" ]; then
  cat <<'EOF'
  ContentProvider Authorities:
    [com.demo.idle.fileprovider]:
      Provider{111 com.demo.idle/androidx.core.content.FileProvider}
    [com.demo.idle.push.provider]:
      Provider{222 com.demo.idle/com.demo.idle.PushProvider}
        processName=com.demo.idle:push
    [com.demo.idle.androidx-startup]:
      Provider{333 com.demo.idle/androidx.startup.InitializationProvider}
        applicationInfo=ApplicationInfo{444 com.demo.idle}
  Key Set Manager:
EOF
fi
""",
        )
        _write_executable(
            self.fake_bin / "content",
            f"""#!/bin/sh
echo "content $*" >> "{wake_log}"
cat > "{cap_dir}/.bridge_endpoint" <<'EOF'
{{"port":49111,"token":"supersecrettoken","pid":2020,"package":"com.demo.idle"}}
EOF
exit 0
""",
        )

        # 1. wake-headless discovers androidx-startup authority (ignoring FileProvider & :push),
        #    whitelists app, queries provider, polls .bridge_endpoint, and hides token.
        rc, woken = self._run_webui("wake-headless", "com.demo.idle", "3")
        self.assertEqual(0, rc)
        self.assertTrue(woken["ok"])
        self.assertTrue(woken["woken"])
        self.assertEqual("provider", woken["method"])
        self.assertEqual("com.demo.idle.androidx-startup", woken["authority"])
        self.assertEqual(2020, woken["pid"])
        self.assertEqual(49111, woken["port"])
        self.assertTrue(woken["bridge_ready"])
        self.assertNotIn("token", woken)
        log_text = wake_log.read_text(encoding="utf-8")
        self.assertIn("cmd deviceidle tempwhitelist -d 30000 com.demo.idle", log_text)
        self.assertIn("content query --uri content://com.demo.idle.androidx-startup/", log_text)

        # 2. stop-headless invokes am force-stop and removes stale .bridge_endpoint
        rc, stopped = self._run_webui("stop-headless", "com.demo.idle")
        self.assertEqual(0, rc)
        self.assertTrue(stopped["ok"])
        self.assertTrue(stopped["stopped"])
        self.assertFalse((cap_dir / ".bridge_endpoint").exists())
        self.assertIn("force-stop com.demo.idle", self.am_log.read_text(encoding="utf-8"))

        # 3. Broadcast fallback when dumpsys has no ContentProvider authorities
        rc, bc = self._run_webui("wake-headless", "com.demo.extra", "1")
        self.assertEqual(0, rc)
        self.assertTrue(bc["ok"])
        self.assertEqual("broadcast", bc["method"])
        self.assertEqual("", bc["authority"])
        self.assertIn("broadcast -p com.demo.extra -a com.aha.zygisk.HEADLESS_WAKE", self.am_log.read_text(encoding="utf-8"))

        # 4. Already running package with live bridge returns method=already_running without waking
        shop_cap = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "aha_captures"
        shop_cap.mkdir(parents=True, exist_ok=True)
        (shop_cap / ".bridge_endpoint").write_text(
            json.dumps({"port": 45123, "token": "secret1234", "pid": 1001}),
            encoding="utf-8",
        )
        rc, already = self._run_webui("wake-headless", "com.example.shop", "2")
        self.assertEqual(0, rc)
        self.assertTrue(already["ok"])
        self.assertFalse(already["woken"])
        self.assertEqual("already_running", already["method"])
        self.assertTrue(already["bridge_ready"])

        # 5. sync-settled produces world-readable settled_endpoints.txt (0644 in non-media dir)
        contract = {
            "package_name": "com.demo.idle",
            "tools": [{"name": "idle_feed", "endpoint_key": "GET api.idle.test/v1/feed"}],
        }
        (self.sdcard_tools_dir / "com.demo.idle.json").write_text(json.dumps(contract), encoding="utf-8")
        rc, synced = self._run_webui("sync-settled", "com.demo.idle")
        self.assertEqual(0, rc)
        self.assertTrue(synced["ok"])
        manifest = Path(synced["synced"][0]["path"])
        self.assertEqual(0o644, stat.S_IMODE(manifest.stat().st_mode))

        # 6. capture-mode toggles full / auth_only / errors_only, sync-settled preserves auth_only,
        #    and captures reports capture_mode per app.
        rc, gm0 = self._run_webui("capture-mode", "com.demo.idle", "get")
        self.assertEqual(0, rc)
        self.assertEqual("full", gm0["mode"])
        self.assertEqual(1, gm0["rules"])

        rc, sm1 = self._run_webui("capture-mode", "com.demo.idle", "auth_only")
        self.assertEqual(0, rc)
        self.assertEqual("auth_only", sm1["mode"])
        self.assertEqual("auth_only", sm1["raw_mode"])
        self.assertEqual(1, sm1["rules"])
        self.assertIn("# mode=auth_only", manifest.read_text(encoding="utf-8"))
        self.assertIn("GET api.idle.test/v1/feed", manifest.read_text(encoding="utf-8"))

        # Re-running sync-settled MUST preserve # mode=auth_only!
        rc, synced_again = self._run_webui("sync-settled", "com.demo.idle")
        self.assertEqual(0, rc)
        self.assertEqual("auth_only", synced_again["synced"][0]["mode"])
        self.assertIn("# mode=auth_only", manifest.read_text(encoding="utf-8"))

        # captures command reports capture_mode="auth_only" for com.demo.idle
        rc, caps_res = self._run_webui("captures")
        self.assertEqual(0, rc)
        by_app = {a["package"]: a for a in caps_res["apps"]}
        self.assertEqual("auth_only", by_app["com.demo.idle"]["capture_mode"])

    def test_capture_policy_and_capture_index_subcommands(self) -> None:
        pkg = "com.example.shop"
        cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
        cap_dir.mkdir(parents=True, exist_ok=True)

        # 1. Default capture-policy show
        rc, p0 = self._run_webui("capture-policy", pkg, "show")
        self.assertEqual(0, rc)
        self.assertTrue(p0["ok"])
        self.assertEqual("once_complete", p0["dedup_mode"])
        self.assertTrue(p0["upgrade_on_new_params"])
        self.assertEqual([], p0["include"])
        self.assertEqual([], p0["exclude"])

        # 2. Set dedup_mode=off, upgrade_on_new_params=false, add include/exclude rules
        rc, p1 = self._run_webui("capture-policy", pkg, "set", "off", "false")
        self.assertEqual(0, rc)
        self.assertEqual("off", p1["dedup_mode"])
        self.assertFalse(p1["upgrade_on_new_params"])

        rc, p2 = self._run_webui("capture-policy", pkg, "include", "api.shop.test/v1/*")
        self.assertEqual(0, rc)
        self.assertEqual(["api.shop.test/v1/*"], p2["include"])

        rc, p3 = self._run_webui("capture-policy", pkg, "exclude", "log.shop.test/*")
        self.assertEqual(0, rc)
        self.assertEqual(["log.shop.test/*"], p3["exclude"])

        # Idempotent re-add + remove-rule + clear-rules preserving dedup_mode
        rc, p3b = self._run_webui("capture-policy", pkg, "exclude", "log.shop.test/*")
        self.assertEqual(0, rc)
        self.assertEqual(1, len(p3b["exclude"]))

        rc, p4 = self._run_webui("capture-policy", pkg, "remove-rule", "log.shop.test/*")
        self.assertEqual(0, rc)
        self.assertEqual([], p4["exclude"])
        self.assertEqual(["api.shop.test/v1/*"], p4["include"])

        rc, p5 = self._run_webui("capture-policy", pkg, "clear-rules")
        self.assertEqual(0, rc)
        self.assertEqual([], p5["include"])
        self.assertEqual("off", p5["dedup_mode"])

        # 3. capture-index list (v2 with COMPLETE + PARTIAL), lock, targeted reset, full reset
        idx_file = cap_dir / "captured_endpoints.idx"
        idx_file.write_text(
            "# aha.captured_index.v2\n"
            "# app_version_code=200\n"
            "GET api.shop.test/v1/feed\t2\t640\t2\t1797250000000\tfp1\tlastItem,page\t0\n"
            "GET api.shop.test/v1/search\t1\t140\t1\t1797250001000\t-\tq\t0\n",
            encoding="utf-8",
        )

        rc, caps = self._run_webui("captures")
        self.assertEqual(0, rc)
        app_info = {a["package"]: a for a in caps["apps"]}[pkg]
        self.assertEqual(1, app_info["captured_unique_endpoints"])
        self.assertEqual(1, app_info["captured_partial_endpoints"])
        self.assertEqual("off", app_info["dedup_mode"])

        rc, lst = self._run_webui("capture-index", pkg, "list")
        self.assertEqual(0, rc)
        self.assertEqual(1, lst["complete"])
        self.assertEqual(1, lst["partial"])
        by_key = {e["endpoint_key"]: e for e in lst["entries"]}
        self.assertEqual("COMPLETE", by_key["GET api.shop.test/v1/feed"]["status"])
        self.assertEqual(["lastItem", "page"], by_key["GET api.shop.test/v1/feed"]["param_keys"])
        self.assertEqual("PARTIAL", by_key["GET api.shop.test/v1/search"]["status"])

        rc, lck = self._run_webui("capture-index", pkg, "lock", "POST api.shop.test/v1/manual")
        self.assertEqual(0, rc)
        self.assertTrue(lck["locked"])

        rc, lst2 = self._run_webui("capture-index", pkg, "list")
        self.assertEqual(2, lst2["complete"])
        by_key2 = {e["endpoint_key"]: e for e in lst2["entries"]}
        self.assertTrue(by_key2["POST api.shop.test/v1/manual"]["manual_locked"])

        rc, rst_one = self._run_webui("capture-index", pkg, "reset", "GET api.shop.test/v1/search")
        self.assertEqual(0, rc)
        self.assertFalse(rst_one["reset_all"])
        self.assertEqual(1, rst_one["removed"])

        rc, lst3 = self._run_webui("capture-index", pkg, "list")
        self.assertEqual(2, lst3["complete"])
        self.assertEqual(0, lst3["partial"])

        rc, rst_all = self._run_webui("capture-index", pkg, "reset")
        self.assertEqual(0, rc)
        self.assertTrue(rst_all["reset_all"])
        self.assertEqual(2, rst_all["removed"])
        self.assertFalse(idx_file.exists())

        rc, sm2 = self._run_webui("capture-mode", "com.demo.idle", "errors_only")
        self.assertEqual(0, rc)
        self.assertEqual("errors_only", sm2["mode"])

        rc, sm3 = self._run_webui("capture-mode", "com.demo.idle", "full")
        self.assertEqual(0, rc)
        self.assertEqual("full", sm3["mode"])
        self.assertEqual("drop", sm3["raw_mode"])

        rc, bad_m = self._run_webui("capture-mode", "com.demo.idle", "invalid_mode")
        self.assertNotEqual(0, rc)
        self.assertFalse(bad_m["ok"])

    def test_discover_main_provider_authority_posix_awk_and_unfreeze_ping(self) -> None:
        # Static regression guard: discover_main_provider_authority must use POSIX bracket
        # expressions compatible with BusyBox awk, one-true-awk, mawk, and gawk.
        webui_text = WEBUI_SH.read_text(encoding="utf-8")
        fn_start = webui_text.index("discover_main_provider_authority()")
        fn_end = webui_text.index("probe_live_bridge_endpoint()")
        fn_body = webui_text[fn_start:fn_end]
        self.assertIn("/\\[[^][]+\\]:/", fn_body)
        self.assertIn("/^  [^ \\t[]/", fn_body)
        self.assertNotIn("[^\\[\\]]", fn_body)
        self.assertNotIn("[^ \\t\\[]", fn_body)

        # Verify against real dumpsys-shaped output (with 2-space & 4-space indented [authority]:)
        # across every awk implementation available in the test environment (gawk, mawk, busybox awk).
        pkg = "tv.danmaku.bili"
        dumpsys_fixture = (
            "Activity Resolver Table:\n"
            "  ContentProvider Authorities:\n"
            "  [tv.danmaku.bili.provider.modimage]:\n"
            "    Provider{101 tv.danmaku.bili/com.bilibili.modimage.ModImageProvider}\n"
            "      applicationInfo=ApplicationInfo{901 tv.danmaku.bili}\n"
            "  [tv.danmaku.bili.fileprovider]:\n"
            "    Provider{102 tv.danmaku.bili/androidx.core.content.FileProvider}\n"
            "      applicationInfo=ApplicationInfo{901 tv.danmaku.bili}\n"
            "  [tv.danmaku.bili.push.provider]:\n"
            "    Provider{103 tv.danmaku.bili/com.bilibili.push.PushProvider}\n"
            "      processName=tv.danmaku.bili:push\n"
            "      applicationInfo=ApplicationInfo{901 tv.danmaku.bili}\n"
            "  [tv.danmaku.bili.androidx-startup]:\n"
            "    Provider{104 tv.danmaku.bili/androidx.startup.InitializationProvider}\n"
            "      processName=tv.danmaku.bili\n"
            "      applicationInfo=ApplicationInfo{901 tv.danmaku.bili}\n"
            "  Key Set Manager:\n"
            "    [tv.danmaku.bili.after.section]:\n"
            "      Provider{105 tv.danmaku.bili/androidx.startup.ShouldBeIgnored}\n"
        )

        # Extract the awk program inside discover_main_provider_authority() and execute it directly
        # under each available awk binary.
        m_awk = re.search(r"awk -v pkg=\"\$_pkg\" '([\s\S]+?)\n  '", fn_body)
        self.assertIsNotNone(m_awk, "Unable to locate awk script inside discover_main_provider_authority")
        awk_prog = m_awk.group(1)

        awk_cmds: list[list[str]] = []
        for name in ("gawk", "mawk", "awk"):
            resolved = shutil.which(name)
            if resolved:
                awk_cmds.append([resolved])
        bb = shutil.which("busybox")
        if bb:
            awk_cmds.append([bb, "awk"])
        self.assertTrue(awk_cmds, "Expected at least one awk binary in PATH")

        for cmd_prefix in awk_cmds:
            proc = subprocess.run(
                [*cmd_prefix, "-v", f"pkg={pkg}", awk_prog],
                input=dumpsys_fixture,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, proc.returncode, f"{cmd_prefix} failed: {proc.stderr}")
            self.assertEqual(
                "tv.danmaku.bili.androidx-startup",
                proc.stdout.strip(),
                f"Unexpected authority extracted by {cmd_prefix}",
            )

        # End-to-end wake-headless when tv.danmaku.bili is already running: verifies
        # discover_main_provider_authority returns tv.danmaku.bili.androidx-startup and triggers
        # `content call --uri content://tv.danmaku.bili.androidx-startup/ --method ping`.
        unfreeze_log = self.root / "bili_unfreeze.log"
        cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
        cap_dir.mkdir(parents=True, exist_ok=True)
        (self.proc_root / "3030").mkdir(parents=True, exist_ok=True)
        (cap_dir / ".bridge_endpoint").write_text(
            json.dumps({"port": 49303, "token": "bilitok", "pid": 3030, "package": pkg}),
            encoding="utf-8",
        )

        _write_executable(
            self.fake_bin / "pidof",
            """#!/bin/sh
if [ "$1" = "tv.danmaku.bili" ]; then
  echo "3030"
  exit 0
fi
exit 1
""",
        )
        _write_executable(
            self.fake_bin / "dumpsys",
            f"""#!/bin/sh
if [ "$1" = "package" ] && [ "$2" = "tv.danmaku.bili" ]; then
  cat <<'EOF'
{dumpsys_fixture}EOF
fi
""",
        )
        _write_executable(
            self.fake_bin / "content",
            f"""#!/bin/sh
echo "content $*" >> "{unfreeze_log}"
exit 0
""",
        )

        rc, woken = self._run_webui("wake-headless", pkg, "2")
        self.assertEqual(0, rc)
        self.assertTrue(woken["ok"])
        self.assertFalse(woken["woken"])
        self.assertEqual("already_running", woken["method"])
        self.assertEqual("tv.danmaku.bili.androidx-startup", woken["authority"])
        self.assertTrue(woken["bridge_ready"])
        self.assertIn(
            "content call --uri content://tv.danmaku.bili.androidx-startup/ --method ping",
            unfreeze_log.read_text(encoding="utf-8"),
        )

    def test_scope_wildcards_multiprocess_bridge_info_and_binary_policy(self) -> None:
        # 1. Trailing suffix wildcards allowed; package-level or mid-suffix wildcards rejected
        rc_add1, add1 = self._run_webui("scope-add", "com.tencent.mm:appbrand*")
        self.assertEqual(0, rc_add1)
        self.assertTrue(add1["ok"])

        rc_add2, add2 = self._run_webui("scope-add", "com.tencent.mm:*")
        self.assertEqual(0, rc_add2)
        self.assertTrue(add2["ok"])

        for bad in ("com.tencent.*", "com.tencent.mm:*brand", "com.tencent.mm:app*brand", "com.tencent.mm:**"):
            rc_bad, err_bad = self._run_webui("scope-add", bad)
            self.assertNotEqual(0, rc_bad, f"Expected wildcard {bad} to be rejected")
            self.assertFalse(err_bad["ok"])

        rc_get, got = self._run_webui("scope-get")
        self.assertEqual(0, rc_get)
        self.assertIn("com.tencent.mm:appbrand*", got["entries"])
        self.assertIn("com.tencent.mm:*", got["entries"])

        rc_rm, rm_res = self._run_webui("scope-remove", "com.tencent.mm:appbrand*")
        self.assertEqual(0, rc_rm)
        self.assertTrue(rm_res["removed"])

        # 2. Multi-process .bridge_endpoints/*.json discovery via bridge-info
        cap_dir = self.sdcard_root / "Android" / "data" / "com.tencent.mm" / "files" / "aha_captures"
        ep_dir = cap_dir / ".bridge_endpoints"
        ep_dir.mkdir(parents=True, exist_ok=True)
        (self.proc_root / "4001").mkdir(parents=True, exist_ok=True)
        (self.proc_root / "4002").mkdir(parents=True, exist_ok=True)
        (ep_dir / "com.tencent.mm.json").write_text(
            json.dumps({"port": 49401, "token": "tok_main", "pid": 4001, "package": "com.tencent.mm", "process": "com.tencent.mm", "sub_app_ids": []}),
            encoding="utf-8",
        )
        (ep_dir / "com.tencent.mm__appbrand1.json").write_text(
            json.dumps({"port": 49402, "token": "tok_ab1", "pid": 4002, "package": "com.tencent.mm", "process": "com.tencent.mm:appbrand1", "sub_app_ids": ["wx1234567890abcdef"]}),
            encoding="utf-8",
        )

        rc_bi, bi = self._run_webui("bridge-info", "com.tencent.mm")
        self.assertEqual(0, rc_bi)
        self.assertTrue(bi["ok"])
        self.assertEqual(1, len(bi["bridges"]))
        b0 = bi["bridges"][0]
        self.assertTrue(b0["has_endpoint"])
        self.assertTrue(b0["alive"])
        self.assertEqual(2, len(b0["processes"]))
        procs_by_name = {p["process"]: p for p in b0["processes"]}
        self.assertEqual(49402, procs_by_name["com.tencent.mm:appbrand1"]["port"])
        self.assertEqual(["wx1234567890abcdef"], procs_by_name["com.tencent.mm:appbrand1"]["sub_app_ids"])

        # 3. capture-policy allow_protobuf toggle and allow-binary pattern rules
        rc_p1, p1 = self._run_webui("capture-policy", "com.tencent.mm", "set", "-", "-", "true")
        self.assertEqual(0, rc_p1)
        self.assertTrue(p1["allow_protobuf"])

        rc_p2, p2 = self._run_webui("capture-policy", "com.tencent.mm", "allow-binary", "POST grpc.test/bapis/*")
        self.assertEqual(0, rc_p2)
        self.assertIn("POST grpc.test/bapis/*", p2["allow_binary_pattern"])

        rc_p3, p3 = self._run_webui("capture-policy", "com.tencent.mm", "remove-rule", "POST grpc.test/bapis/*")
        self.assertEqual(0, rc_p3)
        self.assertEqual([], p3["allow_binary_pattern"])


if __name__ == "__main__":
    unittest.main()
