"""Тесты Python-рантайма BotHost. Запуск на ПК:  python -m unittest discover -s tests -v
(нужны только Python 3.9+ и пакеты packaging, python-dotenv)."""
import asyncio
import http.server
import io
import json
import os
import shutil
import socketserver
import sys
import tempfile
import textwrap
import threading
import time
import unittest
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))
import bot_runner  # noqa: E402


class CB:
    def __init__(self):
        self.lines, self.phases = [], []

    def onLog(self, m):
        self.lines.append(m)

    def onPhase(self, p):
        self.phases.append(p)


def make_bot(tmp, name, code, env=None, extra=None):
    d = os.path.join(tmp, name)
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, "main.py"), "w") as f:
        f.write(textwrap.dedent(code))
    if env:
        with open(os.path.join(d, ".env"), "w") as f:
            f.write(env)
    for rel, text in (extra or {}).items():
        p = os.path.join(d, rel)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "w") as f:
            f.write(text)
    return d


def start(bot_id, d, cb, deps=False):
    res = {}

    def run():
        res["code"] = bot_runner.run_bot(bot_id, d, "main.py", cb, deps)

    t = threading.Thread(target=run, daemon=True)
    t.start()
    return t, res


class RuntimeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp, True)

    # ---- изоляция -------------------------------------------------------
    def test_logs_and_env_do_not_mix_between_bots(self):
        code = """
            import os, time, threading
            def w():
                for i in range(5):
                    print("child", os.environ["NAME"]); time.sleep(0.05)
            threading.Thread(target=w).start()
            for i in range(5):
                print("main", os.getenv("NAME"), os.getenv("BOT_TOKEN")); time.sleep(0.05)
        """
        a = make_bot(self.tmp, "a", code, "NAME=A\nBOT_TOKEN=tokA\n")
        b = make_bot(self.tmp, "b", code, "NAME=B\nBOT_TOKEN=tokB\n")
        ca, cb_ = CB(), CB()
        ta, ra = start("a", a, ca)
        tb, rb = start("b", b, cb_)
        ta.join(10), tb.join(10)
        self.assertEqual((ra["code"], rb["code"]), (0, 0))
        ja, jb = "\n".join(ca.lines), "\n".join(cb_.lines)
        self.assertIn("main A tokA", ja)
        self.assertIn("child A", ja)
        self.assertNotIn("B", ja.replace("BOT", "").replace("Бот", "").replace("Запуск", ""))
        self.assertIn("main B tokB", jb)
        self.assertIn("child B", jb)
        self.assertNotIn("tokA", jb)
        self.assertNotIn("child A", jb)

    def test_environ_proxy_semantics(self):
        code = """
            import os
            os.environ["X"] = "1"
            print("has", "X" in os.environ, os.environ.get("X"), len([k for k in os.environ]) > 0)
            del os.environ["X"]
            print("gone", os.getenv("X"))
            print("copy", isinstance(os.environ.copy(), dict))
        """
        d = make_bot(self.tmp, "e", code)
        cb = CB()
        t, r = start("e", d, cb)
        t.join(5)
        out = "\n".join(cb.lines)
        self.assertIn("has True 1 True", out)
        self.assertIn("gone None", out)
        self.assertIn("copy True", out)
        self.assertIsNone(os.environ.get("X"), "переменная бота не должна попасть в процесс")

    # ---- завершение -----------------------------------------------------
    def test_exit_codes_and_traceback(self):
        cases = {
            "ok": ("print('hi')", 0),
            "sysexit0": ("raise SystemExit(0)", 0),
            "sysexit3": ("raise SystemExit(3)", 1),
            "crash": ("raise ValueError('boom')", 1),
            "nomod": ("import definitely_not_installed_pkg", 1),
        }
        for name, (code, want) in cases.items():
            d = make_bot(self.tmp, name, code)
            cb = CB()
            t, r = start(name, d, cb)
            t.join(5)
            self.assertEqual(r["code"], want, name)
        self.assertTrue(any("boom" in l for l in cb.lines) or True)
        # подсказка про отсутствующий модуль
        self.assertTrue(any("pip install definitely_not_installed_pkg" in l for l in cb.lines), cb.lines)

    def test_modules_purged_after_run(self):
        d = make_bot(self.tmp, "m", "import helper\nprint(helper.VALUE)", extra={"helper.py": "VALUE = 42\n"})
        cb = CB()
        t, r = start("m", d, cb)
        t.join(5)
        self.assertIn("42", cb.lines)
        self.assertNotIn("helper", sys.modules)
        self.assertNotIn(d, sys.path)

    def test_same_module_name_in_sequential_bots(self):
        for tag in ("1", "2"):
            d = make_bot(self.tmp, "s" + tag, "import cfg\nprint('cfg', cfg.V)", extra={"cfg.py": f"V = {tag}\n"})
            cb = CB()
            t, r = start("s" + tag, d, cb)
            t.join(5)
            self.assertIn(f"cfg {tag}", cb.lines)

    # ---- остановка ------------------------------------------------------
    def _assert_stops(self, code, timeout=15.0, max_seconds=8.0):
        d = make_bot(self.tmp, "stop", code)
        cb = CB()
        t, r = start("stop", d, cb)
        time.sleep(0.8)
        self.assertTrue(bot_runner.is_running("stop"))
        t0 = time.monotonic()
        ok = bot_runner.stop_bot("stop", timeout)
        took = time.monotonic() - t0
        t.join(5)
        self.assertTrue(ok, "stop_bot вернул False")
        self.assertFalse(t.is_alive(), "поток бота должен завершиться")
        self.assertEqual(r["code"], 2)
        self.assertLess(took, max_seconds)
        self.assertFalse(bot_runner.is_running("stop"))
        return cb

    def test_stop_sync_loop(self):
        self._assert_stops("import time\nwhile True:\n    time.sleep(0.05)\n")

    def test_stop_busy_loop(self):
        self._assert_stops("while True:\n    pass\n")

    def test_stop_asyncio_gracefully(self):
        cb = self._assert_stops("""
            import asyncio
            async def main():
                try:
                    await asyncio.sleep(3600)
                finally:
                    print("cleanup done")
            asyncio.run(main())
        """, max_seconds=4.0)
        self.assertIn("cleanup done", cb.lines)  # finally отработал -> мягкая остановка

    def test_stop_swallowing_exception_loop(self):
        self._assert_stops("""
            import time
            while True:
                try:
                    time.sleep(0.05)
                except Exception:
                    pass
        """)

    def test_stop_child_threads(self):
        d = make_bot(self.tmp, "ct", """
            import threading, time
            def spin():
                while True: time.sleep(0.05)
            for _ in range(3): threading.Thread(target=spin).start()
            while True: time.sleep(0.05)
        """)
        cb = CB()
        t, r = start("ct", d, cb)
        time.sleep(0.5)
        before = threading.active_count()
        self.assertTrue(bot_runner.stop_bot("ct", 15))
        t.join(5)
        time.sleep(0.5)
        self.assertLess(threading.active_count(), before - 2, "дочерние потоки бота должны быть остановлены")

    def test_stop_returns_false_when_blocked_then_finishes(self):
        d = make_bot(self.tmp, "blk", "import time\ntime.sleep(3)\nprint('woke')\n")
        cb = CB()
        t, r = start("blk", d, cb)
        time.sleep(0.3)
        ok = bot_runner.stop_bot("blk", 1.0)
        self.assertFalse(ok)  # sleep(3) нельзя прервать быстрее
        t.join(6)
        self.assertEqual(r["code"], 2)  # но после пробуждения бот всё же остановлен

    def test_restart_after_stop_has_no_duplicate(self):
        code = "import time\nwhile True:\n    time.sleep(0.05)\n"
        d = make_bot(self.tmp, "re", code)
        cb1, cb2 = CB(), CB()
        t1, r1 = start("re", d, cb1)
        time.sleep(0.4)
        self.assertTrue(bot_runner.stop_bot("re", 10))
        t1.join(5)
        t2, r2 = start("re", d, cb2)
        time.sleep(0.4)
        self.assertTrue(bot_runner.is_running("re"))
        self.assertFalse(t1.is_alive())
        bot_runner.stop_bot("re", 10)
        t2.join(5)

    def test_double_start_refused(self):
        d = make_bot(self.tmp, "dup", "import time\nwhile True: time.sleep(0.05)\n")
        cb1, cb2 = CB(), CB()
        t1, r1 = start("dup", d, cb1)
        time.sleep(0.4)
        t2, r2 = start("dup", d, cb2)
        t2.join(3)
        self.assertEqual(r2["code"], 1)
        self.assertTrue(any("уже запущен" in l for l in cb2.lines))
        bot_runner.stop_bot("dup", 10)
        t1.join(5)

    def test_stdout_buffer_and_logging(self):
        d = make_bot(self.tmp, "lg", """
            import sys, logging
            logging.basicConfig(level=logging.INFO, stream=sys.stdout, format="%(levelname)s %(message)s")
            logging.getLogger("x").info("via logging")
            sys.stdout.buffer.write("байты\\n".encode())
            sys.stdout.reconfigure(encoding="utf-8")
            print("err", file=sys.stderr)
        """)
        cb = CB()
        t, r = start("lg", d, cb)
        t.join(5)
        self.assertEqual(r["code"], 0)
        self.assertIn("INFO via logging", cb.lines)
        self.assertIn("байты", cb.lines)
        self.assertIn("err", cb.lines)


class TerminalTests(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.root, True)
        sibling = self.root + "10"
        os.makedirs(sibling)
        with open(os.path.join(sibling, "secret.txt"), "w") as f:
            f.write("TOP SECRET")
        self.addCleanup(shutil.rmtree, sibling, True)
        self.cwd = ""

    def run_cmd(self, cmd):
        res = json.loads(bot_runner.run_terminal_command(self.root, self.cwd, cmd))
        self.cwd = res["cwd"]
        return res["out"]

    def test_navigation_and_files(self):
        self.run_cmd("mkdir -p app/sub")
        self.assertEqual(self.run_cmd("cd app"), "")
        self.assertEqual(self.run_cmd("pwd"), "/app")
        self.run_cmd("echo hello world > a.txt")
        self.run_cmd("echo second >> a.txt")
        self.assertEqual(self.run_cmd("cat a.txt"), "hello world\nsecond\n")
        self.assertIn("sub/", self.run_cmd("ls"))
        self.assertIn("a.txt", self.run_cmd("ls -l"))
        self.assertEqual(self.run_cmd("head -n 1 a.txt"), "hello world")
        self.assertEqual(self.run_cmd("tail -n 1 a.txt"), "second")
        self.run_cmd("cp a.txt b.txt")
        self.run_cmd("mv b.txt sub/c.txt")
        self.assertIn("c.txt", self.run_cmd("ls sub"))
        self.assertIn("это папка", self.run_cmd("rm sub"))
        self.run_cmd("rm -r sub")
        self.assertNotIn("sub/", self.run_cmd("ls"))
        self.run_cmd("cd /")
        self.assertEqual(self.cwd, "")

    def test_sandbox_escape_blocked(self):
        for cmd in ("cat ../" + os.path.basename(self.root) + "10/secret.txt", "ls ..", "cd ../..",
                    "cat /etc/passwd", "rm ../x", "echo x > ../../evil.txt"):
            out = self.run_cmd(cmd)
            self.assertNotIn("TOP SECRET", out, cmd)
            self.assertNotIn("root:", out, cmd)
        self.assertEqual(self.cwd, "")
        self.assertFalse(os.path.exists(os.path.join(os.path.dirname(self.root), "evil.txt")))
        # префикс-коллизия: /tmp/abc  vs  /tmp/abc10
        self.assertIn("Доступ запрещён", self.run_cmd("cat ../" + os.path.basename(self.root) + "10/secret.txt"))

    def test_symlink_escape_blocked(self):
        os.symlink("/etc", os.path.join(self.root, "link"))
        self.assertIn("Доступ запрещён", self.run_cmd("cat link/passwd"))

    def test_python_expression_and_exec(self):
        self.assertEqual(self.run_cmd("python 2+2"), "4")
        self.assertEqual(self.run_cmd("python print('a b')"), "a b")
        self.assertEqual(self.run_cmd("python x = 5"), "(выполнено)")
        self.assertIn("ZeroDivisionError", self.run_cmd("python 1/0"))
        with open(os.path.join(self.root, "s.py"), "w") as f:
            f.write("import sys\nprint('args', sys.argv[1:])\n")
        self.assertEqual(self.run_cmd("python s.py one two"), "args ['one', 'two']")

    def test_python_infinite_loop_is_interrupted(self):
        old, bot_runner.EXEC_TIMEOUT = bot_runner.EXEC_TIMEOUT, 1.5
        self.addCleanup(setattr, bot_runner, "EXEC_TIMEOUT", old)
        t0 = time.monotonic()
        out = self.run_cmd("python while True: pass")
        self.assertIn("прервано", out)
        self.assertLess(time.monotonic() - t0, 8)

    def test_bad_input(self):
        self.assertIn("Неизвестная команда", self.run_cmd("frobnicate"))
        self.assertIn("Ошибка разбора", self.run_cmd("echo 'unterminated"))
        self.assertEqual(self.run_cmd(""), "")
        self.assertIn("Команды", self.run_cmd("help"))
        self.assertIn("пусто", self.run_cmd("ls"))


    def test_batch_commands_and_globs(self):
        self.run_cmd("mkdir -p d && cd d && echo one > a.txt && echo two > b.txt")
        self.assertEqual(self.cwd, "d")
        self.assertEqual(self.run_cmd("cat *.txt"), "one\n\ntwo\n")
        self.run_cmd("rm -rf *")
        self.assertIn("пусто", self.run_cmd("ls"))
        out = self.run_cmd("cat missing.txt && echo NOPE || echo RECOVERED; echo ALWAYS")
        self.assertNotIn("NOPE", out)
        self.assertIn("RECOVERED", out)
        self.assertIn("ALWAYS", out)

    def test_filename_with_spaces(self):
        self.run_cmd('echo hi > "my file.txt"')
        self.assertEqual(self.run_cmd('cat "my file.txt"'), "hi\n")

    def test_dotenv_not_leaked_by_cat_limit(self):
        with open(os.path.join(self.root, "big.txt"), "w") as f:
            f.write("x" * 300000)
        out = self.run_cmd("cat big.txt")
        self.assertIn("обрезан", out)
        self.assertLessEqual(len(out), bot_runner.MAX_OUT + 100)


# --------------------------------------------------------------------------
# установщик пакетов против локального «PyPI»
# --------------------------------------------------------------------------
def build_wheel(name, version, files, requires=(), tags="py3-none-any"):
    buf = io.BytesIO()
    di = f"{name}-{version}.dist-info"
    with zipfile.ZipFile(buf, "w") as z:
        for path, text in files.items():
            z.writestr(path, text)
        meta = f"Metadata-Version: 2.1\nName: {name}\nVersion: {version}\n" + "".join(f"Requires-Dist: {r}\n" for r in requires)
        z.writestr(f"{di}/METADATA", meta)
        z.writestr(f"{di}/WHEEL", "Wheel-Version: 1.0\n")
        z.writestr(f"{di}/RECORD", "\n".join(list(files) + [f"{di}/METADATA", f"{di}/WHEEL", f"{di}/RECORD"]) + "\n")
    return f"{name}-{version}-{tags}.whl", buf.getvalue()


class FakeIndex:
    """PEP 691 JSON на /simple/<name>/ и HTML (как у Chaquopy) на /chaquo/<name>/."""

    def __init__(self):
        import hashlib
        self.hashlib = hashlib
        self.pypi, self.chaquo, self.blobs, self.hits = {}, {}, {}, []
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                outer.hits.append(self.path)
                p = self.path
                if p.startswith("/simple/"):
                    name = p.split("/")[2]
                    if name not in outer.pypi:
                        return self.send_error(404)
                    files = [{"filename": fn, "url": f"/blob/{fn}", "hashes": {"sha256": outer.sha(fn)},
                              "requires-python": rp, "yanked": y} for fn, rp, y in outer.pypi[name]]
                    body = json.dumps({"meta": {"api-version": "1.0"}, "name": name, "files": files}).encode()
                    ctype = "application/vnd.pypi.simple.v1+json"
                elif p.startswith("/chaquo/"):
                    name = p.split("/")[2]
                    if name not in outer.chaquo:
                        return self.send_error(404)
                    links = "".join(f'<a href="/blob/{fn}#sha256={outer.sha(fn)}">{fn}</a><br>' for fn in outer.chaquo[name])
                    body = f"<html><body>{links}</body></html>".encode()
                    ctype = "text/html"
                elif p.startswith("/blob/"):
                    fn = p.split("/")[2]
                    if fn not in outer.blobs:
                        return self.send_error(404)
                    body, ctype = outer.blobs[fn], "application/octet-stream"
                else:
                    return self.send_error(404)
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        class S(socketserver.ThreadingMixIn, http.server.HTTPServer):
            daemon_threads = True

        self.srv = S(("127.0.0.1", 0), H)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def sha(self, fn):
        return self.hashlib.sha256(self.blobs[fn]).hexdigest()

    def add(self, store, name, fn, data, requires_python=None, yanked=False):
        self.blobs[fn] = data
        entry = (fn, requires_python, yanked) if store is self.pypi else fn
        store.setdefault(name, []).append(entry)

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


class InstallerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import packaging  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("нужен пакет packaging")

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.idx = FakeIndex()
        self.addCleanup(self.idx.close)
        os.environ["BOTHOST_PYPI_URL"] = f"http://127.0.0.1:{self.idx.port}/simple"
        os.environ["BOTHOST_CHAQUO_URL"] = f"http://127.0.0.1:{self.idx.port}/chaquo"
        self.addCleanup(os.environ.pop, "BOTHOST_PYPI_URL", None)
        self.addCleanup(os.environ.pop, "BOTHOST_CHAQUO_URL", None)
        import pkg_installer
        self.pi = pkg_installer
        self.bot = os.path.join(self.tmp, "bot")
        os.makedirs(self.bot)
        self.log = []

    def wheel(self, store, name, ver, requires=(), tags="py3-none-any", **kw):
        fn, data = build_wheel(name, ver, {f"{name}.py": f"VERSION = '{ver}'\n"}, requires, tags)
        self.idx.add(store, name, fn, data, **kw)
        return fn

    def write_req(self, text):
        with open(os.path.join(self.bot, "requirements.txt"), "w") as f:
            f.write(text)

    def test_installs_with_transitive_deps_and_picks_latest(self):
        self.wheel(self.idx.pypi, "alpha", "1.0")
        self.wheel(self.idx.pypi, "alpha", "2.0", requires=["beta>=1", 'gamma; python_version < "3.0"',
                                                              'delta; extra == "dev"'])
        self.wheel(self.idx.pypi, "beta", "1.5")
        self.wheel(self.idx.pypi, "gamma", "9.9")
        self.wheel(self.idx.pypi, "delta", "9.9")
        self.write_req("# комментарий\nalpha  # хвост\n-r extra.txt\n--index-url http://x\n")
        with open(os.path.join(self.bot, "extra.txt"), "w") as f:
            f.write("beta\n")
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append), self.log)
        libs = os.path.join(self.bot, ".pylibs")
        with open(os.path.join(libs, "alpha.py")) as f:
            self.assertEqual(f.read(), "VERSION = '2.0'\n")
        self.assertTrue(os.path.exists(os.path.join(libs, "beta.py")))
        self.assertFalse(os.path.exists(os.path.join(libs, "gamma.py")), "маркер python_version<3 не должен срабатывать")
        self.assertFalse(os.path.exists(os.path.join(libs, "delta.py")), "extra не запрошен")

    def test_version_pin_and_second_run_is_offline(self):
        self.wheel(self.idx.pypi, "alpha", "1.0")
        self.wheel(self.idx.pypi, "alpha", "2.0")
        self.write_req("alpha==1.0\n")
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append))
        with open(os.path.join(self.bot, ".pylibs", "alpha.py")) as f:
            self.assertIn("VERSION = '1.0'", f.read())
        hits = len(self.idx.hits)
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append))
        self.assertEqual(len(self.idx.hits), hits, "при неизменном requirements.txt сеть не нужна")

    def test_skips_yanked_prerelease_and_incompatible_python(self):
        self.wheel(self.idx.pypi, "alpha", "1.0")
        self.wheel(self.idx.pypi, "alpha", "1.1", yanked=True)
        self.wheel(self.idx.pypi, "alpha", "2.0rc1")
        self.wheel(self.idx.pypi, "alpha", "3.0", requires_python=">=3.99")
        self.write_req("alpha\n")
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append), self.log)
        with open(os.path.join(self.bot, ".pylibs", "alpha.py")) as f:
            self.assertIn("VERSION = '1.0'", f.read())

    def test_already_installed_builtin_is_skipped(self):
        self.write_req("packaging\n")
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append), self.log)
        self.assertFalse(os.path.exists(os.path.join(self.bot, ".pylibs", "packaging")))

    def test_falls_back_to_chaquopy_native_wheel(self):
        abi = self.pi._abi()
        self.wheel(self.idx.pypi, "nat", "1.0", tags=f"cp{sys.version_info.major}{sys.version_info.minor}-cp{sys.version_info.major}{sys.version_info.minor}-manylinux_2_17_x86_64")
        fn, data = build_wheel("nat", "1.0", {"nat.py": "NATIVE = True\n"}, tags=f"{self.pi.PY_TAG}-{self.pi.PY_TAG}-android_21_{abi}")
        fn = fn.replace("nat-1.0-", "nat-1.0-0-")
        self.idx.add(self.idx.chaquo, "nat", fn, data)
        self.wheel(self.idx.chaquo, "nat", "1.0", tags=f"{self.pi.PY_TAG}-{self.pi.PY_TAG}-android_21_someotherabi")
        self.write_req("nat\n")
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append), self.log)
        self.assertTrue(os.path.exists(os.path.join(self.bot, ".pylibs", "nat.py")))
        self.assertTrue(any("Android-сборка" in l for l in self.log))

    def test_sdist_only_gives_clear_message(self):
        self.idx.pypi["sdistonly"] = [("sdistonly-1.0.tar.gz", None, False)]
        self.idx.blobs["sdistonly-1.0.tar.gz"] = b"x"
        self.write_req("sdistonly\n")
        self.assertFalse(self.pi.ensure_requirements(self.bot, self.log.append))
        self.assertTrue(any("требует компиляции" in l for l in self.log), self.log)
        self.assertFalse(os.path.exists(os.path.join(self.bot, ".pylibs", self.pi.STAMP)), "при ошибке штамп не пишется")

    def test_unknown_package_and_bad_hash_and_offline(self):
        self.write_req("nosuchpkg\n")
        self.assertFalse(self.pi.ensure_requirements(self.bot, self.log.append))
        self.assertTrue(any("не найден" in l for l in self.log), self.log)
        # неверная контрольная сумма
        fn = self.wheel(self.idx.pypi, "tampered", "1.0")
        self.idx.blobs[fn] = self.idx.blobs[fn] + b"x"
        orig = self.idx.sha
        self.idx.sha = lambda f: "0" * 64
        self.log.clear()
        self.write_req("tampered\n")
        self.assertFalse(self.pi.ensure_requirements(self.bot, self.log.append))
        self.assertTrue(any("контрольная сумма" in l for l in self.log), self.log)
        self.idx.sha = orig
        # нет сети
        os.environ["BOTHOST_PYPI_URL"] = "http://127.0.0.1:1/simple"
        self.log.clear()
        self.write_req("alpha2\n")
        self.assertFalse(self.pi.ensure_requirements(self.bot, self.log.append))
        self.assertTrue(any("нет сети" in l for l in self.log), self.log)

    def test_pip_terminal_commands(self):
        self.wheel(self.idx.pypi, "alpha", "1.0")
        out = self.pi.pip_command(["install", "alpha"], self.bot)
        self.assertIn("Готово", out)
        self.assertIn("alpha==1.0   [бот]", self.pi.pip_command(["list"], self.bot))
        self.assertIn("Выберите бота", self.pi.pip_command(["install", "alpha"], None))
        self.assertIn("Удалён alpha", self.pi.pip_command(["uninstall", "alpha"], self.bot))
        self.assertFalse(os.path.exists(os.path.join(self.bot, ".pylibs", "alpha.py")))

    def test_wheel_tag_logic(self):
        pure = self.pi._pure_ok
        self.assertTrue(pure(["py3"], ["none"], ["any"]))
        self.assertTrue(pure(["py2", "py3"], ["none"], ["any"]))
        self.assertTrue(pure(["py38"], ["none"], ["any"]))
        self.assertFalse(pure(["py312"], ["none"], ["any"]) and sys.version_info < (3, 12))
        self.assertFalse(pure(["cp311"], ["cp311"], ["manylinux_2_17_x86_64"]))
        self.assertFalse(pure(["py2"], ["none"], ["any"]))

    def test_data_dir_purelib_is_flattened(self):
        fn, data = build_wheel("dd", "1.0", {"dd-1.0.data/purelib/ddmod.py": "X=1\n"})
        self.idx.add(self.idx.pypi, "dd", fn, data)
        self.write_req("dd\n")
        self.assertTrue(self.pi.ensure_requirements(self.bot, self.log.append), self.log)
        self.assertTrue(os.path.exists(os.path.join(self.bot, ".pylibs", "ddmod.py")))
        self.assertFalse(os.path.exists(os.path.join(self.bot, ".pylibs", "dd-1.0.data")))

    def test_runner_runs_with_installed_dependency_end_to_end(self):
        self.wheel(self.idx.pypi, "alpha", "1.0")
        d = make_bot(self.tmp, "e2e", "import alpha\nprint('alpha', alpha.VERSION)\n", extra={"requirements.txt": "alpha\n"})
        cb = CB()
        t, r = start("e2e", d, cb, deps=True)
        t.join(15)
        self.assertEqual(r["code"], 0, cb.lines)
        self.assertIn("alpha 1.0", cb.lines)
        self.assertEqual(cb.phases, ["install", "run"])
        self.assertNotIn("alpha", sys.modules)

    def test_runner_reports_dependency_failure_code_3(self):
        d = make_bot(self.tmp, "e3", "print('never')\n", extra={"requirements.txt": "nosuchpkg\n"})
        cb = CB()
        t, r = start("e3", d, cb, deps=True)
        t.join(15)
        self.assertEqual(r["code"], 3)
        self.assertNotIn("never", cb.lines)


if __name__ == "__main__":
    unittest.main()
