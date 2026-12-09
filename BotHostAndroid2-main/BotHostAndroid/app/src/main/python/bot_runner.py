"""BotHost runtime.

Все боты работают в потоках ОДНОГО интерпретатора Python (Chaquopy), поэтому
этот модуль изолирует их друг от друга настолько, насколько это возможно:

* stdout/stderr маршрутизируются по потокам -> логи ботов не перемешиваются;
* os.environ -> прозрачный прокси с отдельным слоем переменных на каждого бота
  (.env одного бота не попадает в другой);
* потоки, созданные ботом (threading, ThreadPoolExecutor, telebot...), наследуют
  принадлежность боту;
* остановка: сначала мягкая (отмена asyncio-задач), затем принудительная
  (BotStopRequested через PyThreadState_SetAsyncExc);
* модули бота выгружаются из sys.modules после остановки.

Ограничения (принципиальные для одного процесса): текущая папка (os.chdir)
и sys.modules общие. Два одновременно работающих бота с одинаковыми именами
модулей верхнего уровня (например, оба имеют config.py) могут конфликтовать.
"""
import asyncio
import ctypes
import glob
import importlib
import io
import json
import os
import re
import runpy
import shlex
import shutil
import sys
import threading
import time
import traceback
import weakref
from collections.abc import MutableMapping


class BotStopRequested(BaseException):
    """Бросается внутрь потоков бота при остановке. Наследует BaseException,
    чтобы случайный `except Exception` в коде бота её не проглотил."""


_lock = threading.RLock()
_IDENT_BOT = {}       # ident потока -> bot_id
_STREAMS = {}         # bot_id -> _LogStream
_CAPTURE = {}         # ident потока -> StringIO (вывод терминала)
_BOT_MAIN = {}        # bot_id -> ident главного потока бота
_DONE = {}            # bot_id -> threading.Event (бот завершился)
_STOP_REQ = {}        # bot_id -> True, если запрошена остановка
_LOOPS = {}           # bot_id -> WeakSet(asyncio loop)
_ENV_OVERLAYS = {}    # bot_id -> dict (None-подобный маркер удаления: _EnvProxy.DEL)
_installed = False

EXIT_OK, EXIT_CRASH, EXIT_STOPPED, EXIT_DEPS = 0, 1, 2, 3


def _current_bot_id():
    return _IDENT_BOT.get(threading.get_ident())


# --------------------------------------------------------------------------
# stdout / stderr
# --------------------------------------------------------------------------
class _LogStream:
    MAX_LINE = 4000

    def __init__(self, callback):
        self.cb = callback
        self._buf = ""
        self._lk = threading.Lock()

    def write(self, s):
        lines = []
        with self._lk:
            self._buf += s
            if "\n" in self._buf:
                parts = self._buf.split("\n")
                self._buf = parts.pop()
                lines = parts
            elif len(self._buf) > 20000:
                lines = [self._buf]
                self._buf = ""
        for ln in lines:
            self._emit(ln)

    def flush(self):
        with self._lk:
            rest, self._buf = self._buf, ""
        if rest.strip():
            self._emit(rest)

    def _emit(self, line):
        line = line.rstrip("\r")
        if not line.strip():
            return
        if len(line) > self.MAX_LINE:
            line = line[: self.MAX_LINE] + " …"
        try:
            self.cb.onLog(line)
        except Exception:
            pass


class _Buffer:
    def __init__(self, router):
        self._r = router

    def write(self, b):
        if isinstance(b, (bytes, bytearray, memoryview)):
            s = bytes(b).decode("utf-8", "replace")
        else:
            s = str(b)
        self._r.write(s)
        return len(b)

    def flush(self):
        self._r.flush()


class _Router(io.TextIOBase):
    """Заменяет sys.stdout/sys.stderr один раз и навсегда; решает по потоку,
    куда писать: в лог бота, в буфер терминала или в исходный поток."""

    encoding = "utf-8"
    errors = "replace"

    def __init__(self, fallback):
        super().__init__()
        self._fallback = fallback
        self.buffer = _Buffer(self)

    def _target(self):
        ident = threading.get_ident()
        cap = _CAPTURE.get(ident)
        if cap is not None:
            return cap
        return _STREAMS.get(_IDENT_BOT.get(ident))

    def write(self, s):
        if not isinstance(s, str):
            s = str(s)
        if not s:
            return 0
        t = self._target()
        if t is not None:
            t.write(s)
            return len(s)
        try:
            self._fallback.write(s)
        except Exception:
            pass
        return len(s)

    def flush(self):
        t = self._target()
        try:
            (t if t is not None else self._fallback).flush()
        except Exception:
            pass

    def isatty(self):
        return False

    def writable(self):
        return True

    def readable(self):
        return False

    def fileno(self):
        raise io.UnsupportedOperation("fileno")

    def reconfigure(self, **kwargs):
        pass


# --------------------------------------------------------------------------
# os.environ с отдельным слоем на каждого бота
# --------------------------------------------------------------------------
class _EnvProxy(MutableMapping):
    DEL = object()
    # Эти переменные читаются из C (tzset, OpenSSL) - пишем и в настоящее окружение.
    WRITE_THROUGH = {"TZ", "SSL_CERT_FILE", "SSL_CERT_DIR", "LANG", "LC_ALL"}

    def __init__(self, base):
        self._base = base

    def _ov(self):
        bid = _IDENT_BOT.get(threading.get_ident())
        return _ENV_OVERLAYS.get(bid) if bid else None

    def _snapshot(self):
        d = dict(self._base)
        ov = self._ov()
        if ov:
            for k, v in list(ov.items()):
                if v is self.DEL:
                    d.pop(k, None)
                else:
                    d[k] = v
        return d

    def __getitem__(self, key):
        ov = self._ov()
        if ov is not None and key in ov:
            v = ov[key]
            if v is self.DEL:
                raise KeyError(key)
            return v
        return self._base[key]

    def __setitem__(self, key, value):
        ov = self._ov()
        if ov is None:
            self._base[key] = value
            return
        ov[key] = str(value)
        if key in self.WRITE_THROUGH:
            try:
                self._base[key] = str(value)
            except Exception:
                pass

    def __delitem__(self, key):
        ov = self._ov()
        if ov is None:
            del self._base[key]
            return
        if key not in ov and key not in self._base:
            raise KeyError(key)
        ov[key] = self.DEL

    def __iter__(self):
        return iter(self._snapshot())

    def __len__(self):
        return len(self._snapshot())

    def copy(self):
        return self._snapshot()

    def __repr__(self):
        return "environ(%r)" % (self._snapshot(),)


# --------------------------------------------------------------------------
# патчи потоков / asyncio / excepthook
# --------------------------------------------------------------------------
def _patch_threads():
    orig_init = threading.Thread.__init__

    def init(self, *a, **kw):
        orig_init(self, *a, **kw)
        bid = _current_bot_id()
        if bid:
            orig_run = self.run

            def run():
                ident = threading.get_ident()
                _IDENT_BOT[ident] = bid
                try:
                    orig_run()
                finally:
                    _IDENT_BOT.pop(ident, None)

            self.run = run

    threading.Thread.__init__ = init

    orig_hook = threading.excepthook

    def hook(args):
        if args.exc_type is not None and issubclass(args.exc_type, BotStopRequested):
            return
        orig_hook(args)

    threading.excepthook = hook


def _patch_asyncio():
    from asyncio import base_events

    orig = base_events.BaseEventLoop.run_forever

    def run_forever(self):
        bid = _current_bot_id()
        if bid:
            with _lock:
                _LOOPS.setdefault(bid, weakref.WeakSet()).add(self)
        return orig(self)

    base_events.BaseEventLoop.run_forever = run_forever


def _install():
    global _installed
    with _lock:
        if not _installed:
            _patch_threads()
            _patch_asyncio()
            os.environ = _EnvProxy(os.environ)
            _installed = True
        if not isinstance(sys.stdout, _Router):
            sys.stdout = _Router(sys.stdout)
        if not isinstance(sys.stderr, _Router):
            sys.stderr = _Router(sys.stderr)


# --------------------------------------------------------------------------
# вспомогательное
# --------------------------------------------------------------------------
def _raise_in(ident, exc=BotStopRequested):
    try:
        n = ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_ulong(ident), ctypes.py_object(exc))
        if n > 1:
            ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_ulong(ident), None)
            return False
        return n == 1
    except Exception:
        return False


def _cancel_tasks(loop):
    try:
        for t in asyncio.all_tasks(loop):
            t.cancel()
    except Exception:
        pass


def _read_dotenv(path):
    values = {}
    try:
        from dotenv import dotenv_values
        for k, v in dotenv_values(path).items():
            if v is not None:
                values[k] = v
        return values
    except ImportError:
        pass
    with open(path, "r", encoding="utf-8-sig", errors="replace") as f:
        for raw in f:
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            if line.startswith("export "):
                line = line[7:]
            k, v = line.split("=", 1)
            v = v.strip()
            if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
                v = v[1:-1]
            values[k.strip()] = v
    return values


def _purge_modules(bot_dir):
    prefix = os.path.abspath(bot_dir) + os.sep
    for name, mod in list(sys.modules.items()):
        try:
            f = getattr(mod, "__file__", None)
            paths = list(getattr(mod, "__path__", []) or [])
        except Exception:
            continue
        candidates = ([f] if f else []) + paths
        if any(isinstance(p, str) and os.path.abspath(p).startswith(prefix) for p in candidates):
            sys.modules.pop(name, None)
    importlib.invalidate_caches()


def _hint(tb):
    hints = []
    if "only works in main thread" in tb or "add_signal_handler" in tb:
        hints.append("Подсказка: бот ждёт сигналы ОС, а он запущен не в главном потоке. "
                     "Для python-telegram-bot используйте application.run_polling(stop_signals=None).")
    m = re.search(r"No module named '([\w\.\-]+)'", tb)
    if m:
        pkg = m.group(1).split(".")[0]
        hints.append(f"Подсказка: нет модуля «{pkg}». Добавьте его в requirements.txt бота "
                     f"или выполните в терминале: pip install {pkg}")
    if "terminated by other getUpdates request" in tb:
        hints.append("Подсказка: этот токен уже опрашивает другой экземпляр бота "
                     "(другой телефон/сервер/второй запуск). Остановите лишний.")
    if "Unauthorized" in tb or "token is invalid" in tb.lower() or "InvalidToken" in tb:
        hints.append("Подсказка: Telegram не принял токен - проверьте BOT_TOKEN в файле .env.")
    return hints


# --------------------------------------------------------------------------
# запуск и остановка ботов
# --------------------------------------------------------------------------
def run_bot(bot_id, bot_dir, entry_file, callback, install_deps=False):
    """Блокирует вызывающий поток, пока бот работает.
    Возвращает: 0 - завершился штатно, 1 - упал, 2 - остановлен, 3 - не поставились зависимости."""
    _install()
    ident = threading.get_ident()
    done = threading.Event()
    stream = _LogStream(callback)
    with _lock:
        if bot_id in _BOT_MAIN and not _DONE[bot_id].is_set():
            try:
                callback.onLog("Бот уже запущен.")
            except Exception:
                pass
            return EXIT_CRASH
        _BOT_MAIN[bot_id] = ident
        _DONE[bot_id] = done
        _STREAMS[bot_id] = stream
        _IDENT_BOT[ident] = bot_id
        _ENV_OVERLAYS[bot_id] = {}
        _STOP_REQ[bot_id] = False
        _LOOPS.pop(bot_id, None)
    code = EXIT_CRASH
    try:
        code = _run_bot_inner(bot_id, bot_dir, entry_file, callback, install_deps, stream)
    except BotStopRequested:
        code = EXIT_STOPPED
    except BaseException:
        code = EXIT_STOPPED if _STOP_REQ.get(bot_id) else EXIT_CRASH
    finally:
        for _ in range(3):  # на случай запоздавшей инъекции исключения во время очистки
            try:
                with _lock:
                    _BOT_MAIN.pop(bot_id, None)
                try:
                    stream.flush()
                except BaseException:
                    pass
                _purge_modules(bot_dir)
                with _lock:
                    _STREAMS.pop(bot_id, None)
                    _ENV_OVERLAYS.pop(bot_id, None)
                    _LOOPS.pop(bot_id, None)
                    _IDENT_BOT.pop(ident, None)
                break
            except BaseException:
                continue
        done.set()
    if _STOP_REQ.get(bot_id):
        code = EXIT_STOPPED
    return code


def _run_bot_inner(bot_id, bot_dir, entry_file, callback, install_deps, stream):
    bot_dir = os.path.abspath(bot_dir)
    libs = os.path.join(bot_dir, ".pylibs")
    target = os.path.join(bot_dir, entry_file)
    overlay = _ENV_OVERLAYS[bot_id]
    overlay["BOT_DIR"] = bot_dir
    overlay["PYTHONUNBUFFERED"] = "1"

    env_path = os.path.join(bot_dir, ".env")
    if os.path.isfile(env_path):
        try:
            vals = _read_dotenv(env_path)
            overlay.update(vals)
            callback.onLog(f".env загружен ({len(vals)} перем.)")
        except Exception as e:
            callback.onLog(f"Не удалось прочитать .env: {e}")

    if install_deps:
        callback.onPhase("install")
        ok = True
        try:
            import pkg_installer
            ok = pkg_installer.ensure_requirements(bot_dir, callback.onLog)
        except BotStopRequested:
            raise
        except Exception as e:
            callback.onLog(f"Ошибка установки зависимостей: {e}")
            ok = False
        if not ok:
            return EXIT_DEPS
        if _STOP_REQ.get(bot_id):
            return EXIT_STOPPED

    callback.onPhase("run")
    os.chdir(bot_dir)
    for p in (bot_dir, libs):
        if os.path.isdir(p) and p not in sys.path:
            sys.path.insert(0, p)
    importlib.invalidate_caches()
    _purge_modules(bot_dir)
    sys.argv = [target]
    callback.onLog(f"Запуск {entry_file}…")
    try:
        runpy.run_path(target, run_name="__main__")
        callback.onLog("Бот завершил работу (код 0).")
        return EXIT_OK
    except SystemExit as e:
        if e.code in (None, 0):
            callback.onLog("Бот завершил работу (код 0).")
            return EXIT_OK
        callback.onLog(f"Бот завершился с кодом: {e.code}")
        return EXIT_CRASH
    except BotStopRequested:
        return EXIT_STOPPED
    except BaseException as e:  # включая CancelledError / KeyboardInterrupt
        if _STOP_REQ.get(bot_id):
            return EXIT_STOPPED
        tb = traceback.format_exc()
        sys.stderr.write(tb + "\n")
        for h in _hint(tb):
            callback.onLog(h)
        return EXIT_CRASH
    finally:
        for p in (bot_dir, libs):
            while p in sys.path:
                sys.path.remove(p)


def _inject(bot_id):
    me = threading.get_ident()
    with _lock:
        main = _BOT_MAIN.get(bot_id)
        idents = [i for i, b in _IDENT_BOT.items() if b == bot_id and i != me]
    if main in idents:
        idents.remove(main)
        idents.insert(0, main)
    for i in idents:
        _raise_in(i)


def stop_bot(bot_id, timeout=15.0):
    """Останавливает бота. True - остановлен, False - не успел за timeout секунд."""
    with _lock:
        done = _DONE.get(bot_id)
        if done is None or done.is_set():
            return True
        _STOP_REQ[bot_id] = True
        loops = list(_LOOPS.get(bot_id, ()))
    for loop in loops:  # мягко: отменяем задачи asyncio, они сами закроют сессии
        try:
            loop.call_soon_threadsafe(_cancel_tasks, loop)
        except Exception:
            pass
    if done.wait(min(3.0, timeout)):
        return True
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:  # жёстко: исключение в каждый поток бота
        _inject(bot_id)
        if done.wait(1.0):
            return True
    return done.is_set()


def is_running(bot_id):
    d = _DONE.get(bot_id)
    return d is not None and not d.is_set()


# --------------------------------------------------------------------------
# терминал
# --------------------------------------------------------------------------
HELP = """Команды:
  help                      эта справка
  pwd, cd [папка]           текущая папка / перейти
  ls [-l] [-a] [путь]       список файлов
  cat файл…                 показать файл
  head|tail [-n N] файл     начало / конец файла
  echo текст [> файл]       вывести или записать (>> - дописать)
  mkdir [-p] папка…         создать папку
  touch файл…               создать пустой файл
  rm [-r] путь…             удалить
  mv откуда куда            переместить / переименовать
  cp [-r] откуда куда       копировать
  du [путь]                 размер
  pip list|install|uninstall|show|freeze   пакеты (install -r requirements.txt)
  python <код>              выполнить код (выражения печатаются как в REPL)
  python файл.py [арг…]     запустить скрипт
  clear                     очистить экран
Работа ограничена папкой выбранного бота."""

MAX_OUT = 100_000
EXEC_TIMEOUT = 30.0  # секунд на python-команду в терминале
MAX_CAT = 200_000
HIDDEN = {".pylibs", "__pycache__"}


class _Deny(Exception):
    pass


def _resolve(root, cwd, p):
    root_real = os.path.realpath(root)
    if p.startswith("/"):
        base, p = root_real, p.lstrip("/")
    else:
        base = os.path.realpath(os.path.join(root_real, cwd)) if cwd else root_real
    target = os.path.realpath(os.path.join(base, p)) if p else base
    if target != root_real and not target.startswith(root_real + os.sep):
        raise _Deny("Доступ запрещён: путь вне папки бота")
    return target


def _rel(root, path):
    r = os.path.relpath(path, os.path.realpath(root))
    return "" if r == "." else r


def _human(n):
    for unit in ("Б", "КБ", "МБ", "ГБ"):
        if n < 1024 or unit == "ГБ":
            return f"{n:.0f} {unit}" if unit == "Б" else f"{n:.1f} {unit}"
        n /= 1024


def _is_binary(path):
    with open(path, "rb") as f:
        return b"\0" in f.read(4096)


def _read_text(path, limit=MAX_CAT):
    if _is_binary(path):
        return "(бинарный файл)"
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        data = f.read(limit + 1)
    if len(data) > limit:
        data = data[:limit] + f"\n… (обрезано, файл больше {limit // 1000} КБ)"
    return data


def _dir_size(path):
    total = 0
    for dp, _dn, fn in os.walk(path):
        for f in fn:
            try:
                total += os.path.getsize(os.path.join(dp, f))
            except OSError:
                pass
    return total


def _split_flags(args):
    flags, rest = set(), []
    for a in args:
        if len(a) > 1 and a.startswith("-") and not a[1:].isdigit():
            flags.update(a[1:])
        else:
            rest.append(a)
    return flags, rest


def _py_exec(code, workdir, root, args=None):
    """Выполняет код в отдельном потоке с перехватом вывода и таймаутом."""
    box = {"out": io.StringIO(), "timeout": False}

    def target():
        ident = threading.get_ident()
        _CAPTURE[ident] = box["out"]
        try:
            if code.endswith(".py") and " " not in code.strip():
                path = _resolve(root, _rel(root, workdir), code)
                old = sys.argv
                sys.argv = [path] + (args or [])
                try:
                    runpy.run_path(path, run_name="__main__")
                finally:
                    sys.argv = old
            else:
                g = {"__name__": "__main__", "BOT_DIR": root, "CWD": workdir}
                try:
                    compiled = compile(code, "<terminal>", "eval")
                except SyntaxError:
                    exec(compile(code, "<terminal>", "exec"), g)
                else:
                    res = eval(compiled, g)
                    if res is not None:
                        print(repr(res))
        except BotStopRequested:
            box["timeout"] = True
        except SystemExit:
            pass
        except BaseException as e:
            tb = e.__traceback__.tb_next if e.__traceback__ is not None else None
            box["out"].write("".join(traceback.format_exception(type(e), e, tb)))
        finally:
            _CAPTURE.pop(ident, None)

    t = threading.Thread(target=target, daemon=True)
    t.start()
    t.join(EXEC_TIMEOUT)
    if t.is_alive():
        _raise_in(t.ident)
        t.join(3.0)
        box["timeout"] = True
    text = box["out"].getvalue()
    if box["timeout"]:
        text += f"\n[прервано: превышено время выполнения {EXEC_TIMEOUT:.0f} с]"
    return text.rstrip("\n") or "(выполнено)"


def _expand_globs(root, cwd, items):
    out = []
    for a in items:
        if any(ch in a for ch in "*?[") and not a.startswith("-"):
            base_dir = os.path.realpath(root) if a.startswith("/") else _resolve(root, cwd, "")
            pat = os.path.join(base_dir, a.lstrip("/")) if a.startswith("/") else os.path.join(base_dir, a)
            matches = sorted(glob.glob(pat))
            safe_matches = []
            for m in matches:
                try:
                    _resolve(root, cwd, os.path.relpath(m, base_dir) if not a.startswith("/") else "/" + os.path.relpath(m, base_dir))
                    safe_matches.append(os.path.relpath(m, _resolve(root, cwd, "")))
                except _Deny:
                    pass
            out.extend(safe_matches if safe_matches else [a])
        else:
            out.append(a)
    return out


def _cmd(root, cwd, tokens, bot_scope):
    """Возвращает (текст, новая_cwd)."""
    cmd, args = tokens[0], tokens[1:]
    work = _resolve(root, cwd, "")

    if cmd == "help":
        return HELP, cwd
    if cmd == "pwd":
        return "/" + cwd, cwd
    if cmd == "cd":
        target = _resolve(root, cwd, args[0] if args else "/")
        if not os.path.isdir(target):
            return f"cd: нет такой папки: {args[0]}", cwd
        return "", _rel(root, target)
    if cmd == "ls":
        flags, rest = _split_flags(args)
        rest = _expand_globs(root, cwd, rest)
        target = _resolve(root, cwd, rest[0] if rest else "")
        if os.path.isfile(target):
            return os.path.basename(target), cwd
        names = sorted(os.listdir(target), key=lambda n: (not os.path.isdir(os.path.join(target, n)), n.lower()))
        if "a" not in flags:
            names = [n for n in names if n not in HIDDEN]
        if not names:
            return "(пусто)", cwd
        lines = []
        for n in names:
            full = os.path.join(target, n)
            is_dir = os.path.isdir(full)
            label = n + ("/" if is_dir else "")
            if "l" in flags:
                size = "-" if is_dir else _human(os.path.getsize(full))
                lines.append(f"{size:>10}  {label}")
            else:
                lines.append(label)
        return "\n".join(lines), cwd
    if cmd == "cat":
        args = _expand_globs(root, cwd, args)
        if not args:
            return "cat: укажите файл", cwd
        out = []
        for a in args:
            p = _resolve(root, cwd, a)
            out.append(_read_text(p) if os.path.isfile(p) else f"cat: {a}: нет такого файла")
        return "\n".join(out), cwd
    if cmd in ("head", "tail"):
        n, files, it = 10, [], iter(args)
        for a in it:
            if a == "-n":
                n = int(next(it, "10"))
            elif a.startswith("-n"):
                n = int(a[2:])
            else:
                files.append(a)
        if not files:
            return f"{cmd}: укажите файл", cwd
        p = _resolve(root, cwd, files[0])
        if not os.path.isfile(p):
            return f"{cmd}: нет такого файла", cwd
        lines = _read_text(p).splitlines()
        return "\n".join(lines[:n] if cmd == "head" else lines[-n:]), cwd
    if cmd == "echo":
        for op in (">>", ">"):
            if op in args:
                i = args.index(op)
                text = " ".join(args[:i])
                if i + 1 >= len(args):
                    return "echo: после " + op + " нужен файл", cwd
                p = _resolve(root, cwd, args[i + 1])
                os.makedirs(os.path.dirname(p), exist_ok=True)
                with open(p, "a" if op == ">>" else "w", encoding="utf-8") as f:
                    f.write(text + "\n")
                return "", cwd
        return " ".join(args), cwd
    if cmd == "mkdir":
        flags, rest = _split_flags(args)
        if not rest:
            return "mkdir: укажите папку", cwd
        for a in rest:
            os.makedirs(_resolve(root, cwd, a), exist_ok="p" in flags)
        return "", cwd
    if cmd == "touch":
        if not args:
            return "touch: укажите файл", cwd
        for a in args:
            p = _resolve(root, cwd, a)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            open(p, "a").close()
        return "", cwd
    if cmd == "rm":
        flags, rest = _split_flags(args)
        rest = _expand_globs(root, cwd, rest)
        if not rest:
            return "rm: укажите путь", cwd
        out = []
        for a in rest:
            p = _resolve(root, cwd, a)
            if p == os.path.realpath(root):
                out.append("rm: нельзя удалить корневую папку бота")
            elif os.path.isdir(p) and not os.path.islink(p):
                if "r" in flags or "R" in flags:
                    shutil.rmtree(p)
                else:
                    out.append(f"rm: {a}: это папка (используйте rm -r)")
            elif os.path.lexists(p):
                os.remove(p)
            elif "f" not in flags:
                out.append(f"rm: {a}: нет такого файла")
        return "\n".join(out), cwd
    if cmd in ("mv", "cp"):
        flags, rest = _split_flags(args)
        rest = _expand_globs(root, cwd, rest)
        if len(rest) != 2:
            return f"{cmd}: нужно два аргумента: откуда куда", cwd
        src, dst = _resolve(root, cwd, rest[0]), _resolve(root, cwd, rest[1])
        if not os.path.exists(src):
            return f"{cmd}: {rest[0]}: нет такого файла", cwd
        if os.path.isdir(dst):
            dst = os.path.join(dst, os.path.basename(src))
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        if cmd == "mv":
            shutil.move(src, dst)
        elif os.path.isdir(src):
            if "r" not in flags and "R" not in flags:
                return "cp: это папка (используйте cp -r)", cwd
            shutil.copytree(src, dst)
        else:
            shutil.copy2(src, dst)
        return "", cwd
    if cmd == "du":
        p = _resolve(root, cwd, args[0] if args else "")
        size = _dir_size(p) if os.path.isdir(p) else os.path.getsize(p)
        return f"{_human(size)}\t{args[0] if args else '.'}", cwd
    if cmd == "pip":
        import pkg_installer
        return pkg_installer.pip_command(args, os.path.realpath(root) if bot_scope else None), cwd
    if cmd == "python":
        if not args:
            return "python: укажите код или файл, например: python 2+2", cwd
        if args[0].endswith(".py") and len(args) >= 1 and os.path.isfile(_resolve(root, cwd, args[0])):
            return _py_exec(args[0], work, os.path.realpath(root), args[1:]), cwd
        return _py_exec(" ".join(args), work, os.path.realpath(root)), cwd
    return f"Неизвестная команда: {cmd}. Введите help.", cwd


def _split_batch(command):
    """Разбивает строку команд по &&, ||, ; и переводам строк с учётом кавычек.
    Возвращает список кортежей (cmd_str, next_op), где next_op in ('&&', '||', ';', None)."""
    parts, buf, quote, i, n = [], [], None, 0, len(command)
    while i < n:
        ch = command[i]
        if quote:
            buf.append(ch)
            if ch == "\\" and quote == '"' and i + 1 < n:
                i += 1
                buf.append(command[i])
            elif ch == quote:
                quote = None
            i += 1
            continue
        if ch in ("'", '"'):
            quote = ch
            buf.append(ch)
            i += 1
            continue
        if ch == "\n" or ch == ";":
            seg = "".join(buf).strip()
            if seg:
                parts.append((seg, ";"))
            buf = []
            i += 1
            continue
        if command[i:i+2] in ("&&", "||"):
            op = command[i:i+2]
            seg = "".join(buf).strip()
            if seg:
                parts.append((seg, op))
            buf = []
            i += 2
            continue
        buf.append(ch)
        i += 1
    if quote is not None:
        raise ValueError("No closing quotation")
    seg = "".join(buf).strip()
    if seg:
        parts.append((seg, None))
    return parts


def _looks_failed(out):
    if not out:
        return False
    low = out.lower()
    return (
        low.startswith(("ошибка", "доступ запрещён", "неизвестная команда", "traceback", "cd: ", "rm: ", "mv: ", "cp: ", "cat: "))
        or "\nошибки:\n" in low
        or "\ntraceback (most recent call last):" in low
    )


def run_terminal_command(root, cwd, command, bot_scope=True):
    """Возвращает JSON: {"out": "...", "cwd": "относительная/папка"}."""
    _install()
    root = os.path.abspath(root)
    os.makedirs(root, exist_ok=True)
    command = command.strip()
    if not command:
        return json.dumps({"out": "", "cwd": cwd}, ensure_ascii=False)
    outputs = []
    cur_cwd = cwd
    try:
        steps = _split_batch(command)
        prev_op, last_ok = None, True
        for seg, next_op in steps:
            if (prev_op == "&&" and not last_ok) or (prev_op == "||" and last_ok):
                prev_op = next_op
                continue
            head, _, tail = seg.partition(" ")
            tail = tail.strip()
            if head == "python" and tail and not tail.split()[0].endswith(".py"):
                tokens = ["python", tail]  # код передаём как есть, без shlex
            else:
                tokens = shlex.split(seg)
            if tokens:
                step_out, cur_cwd = _cmd(root, cur_cwd, tokens, bot_scope)
                if step_out:
                    outputs.append(step_out)
                last_ok = not _looks_failed(step_out)
            prev_op = next_op
        out, new_cwd = "\n".join(outputs), cur_cwd
    except _Deny as e:
        out, new_cwd = str(e), cur_cwd
    except ValueError as e:
        out, new_cwd = f"Ошибка разбора команды: {e}", cur_cwd
    except Exception as e:
        out, new_cwd = f"{type(e).__name__}: {e}", cur_cwd
    if len(out) > MAX_OUT:
        out = out[:MAX_OUT] + "\n… (вывод обрезан)"
    return json.dumps({"out": out, "cwd": new_cwd}, ensure_ascii=False)
