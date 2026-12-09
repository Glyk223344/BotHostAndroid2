"""Установка Python-зависимостей ботов прямо на телефоне (без pip).

Для каждого бота пакеты кладутся в <папка бота>/.pylibs (она добавляется в sys.path
только на время работы этого бота).

Источники:
  1. PyPI (PEP 691 / PEP 503 Simple API) - только pure-Python wheel (*-any.whl);
  2. репозиторий Chaquopy (https://chaquo.com/pypi-13.1) - готовые Android-сборки
     пакетов с нативным кодом (cp311, android_*_<abi>).
Пакеты, которых нет ни там, ни там (нужна компиляция), поставить нельзя - тогда
добавьте их в app/build.gradle.kts -> chaquopy.defaultConfig.pip.install(...).
"""
import hashlib
import html
import importlib.metadata as md
import io
import json
import os
import platform
import re
import shutil
import sys
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from email.parser import Parser

try:
    from packaging.requirements import InvalidRequirement, Requirement
    from packaging.specifiers import InvalidSpecifier, SpecifierSet
    from packaging.utils import canonicalize_name
    from packaging.version import InvalidVersion, Version
except ImportError:  # packaging должен быть в APK (см. build.gradle.kts)
    Requirement = None

PY_MAJOR, PY_MINOR = sys.version_info[:2]
PY_TAG = f"cp{PY_MAJOR}{PY_MINOR}"
STAMP = ".requirements.sha256"
UA = "BotHost/2.0 (+android; pure-python installer)"
ACCEPT = "application/vnd.pypi.simple.v1+json, text/html;q=0.1"


def _pypi_url():
    return os.environ.get("BOTHOST_PYPI_URL", "https://pypi.org/simple").rstrip("/")


def _chaquo_url():
    return os.environ.get("BOTHOST_CHAQUO_URL", "https://chaquo.com/pypi-13.1").rstrip("/")


def _abi():
    m = platform.machine().lower()
    return {"aarch64": "arm64_v8a", "arm64": "arm64_v8a", "armv7l": "armeabi_v7a",
            "armv8l": "armeabi_v7a", "x86_64": "x86_64", "i686": "x86", "i386": "x86"}.get(m, m)


class InstallError(Exception):
    pass


# ---------------------------------------------------------------- сеть
def _get(url, accept=None, timeout=30):
    last = None
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": accept or "*/*"})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read(), r.headers.get("Content-Type", "")
        except urllib.error.HTTPError as e:
            if e.code == 404:
                raise
            last = e
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
            last = e
    raise last


def _list_files(index_base, name):
    """Файлы пакета из Simple API. Возвращает список dict."""
    url = f"{index_base}/{canonicalize_name(name)}/"
    data, ctype = _get(url, ACCEPT)
    files = []
    if "json" in ctype:
        doc = json.loads(data.decode("utf-8"))
        for f in doc.get("files", []):
            files.append({
                "filename": f["filename"],
                "url": urllib.parse.urljoin(url, f["url"]),
                "sha256": (f.get("hashes") or {}).get("sha256"),
                "requires_python": f.get("requires-python"),
                "yanked": bool(f.get("yanked")),
            })
        return files
    text = data.decode("utf-8", "replace")
    for m in re.finditer(r"<a\s+([^>]*)>([^<]+)</a>", text, re.I):
        attrs, label = m.group(1), html.unescape(m.group(2)).strip()
        href = re.search(r'href="([^"]+)"', attrs)
        if not href:
            continue
        link = html.unescape(href.group(1))
        sha = re.search(r"#sha256=([0-9a-fA-F]{64})", link)
        rp = re.search(r'data-requires-python="([^"]*)"', attrs)
        files.append({
            "filename": label,
            "url": urllib.parse.urljoin(url, link.split("#")[0]),
            "sha256": sha.group(1) if sha else None,
            "requires_python": html.unescape(rp.group(1)) if rp else None,
            "yanked": "data-yanked" in attrs,
        })
    return files


# ---------------------------------------------------------------- wheel-файлы
def _parse_wheel(filename):
    if not filename.endswith(".whl"):
        return None
    parts = filename[:-4].split("-")
    if len(parts) < 5:
        return None
    try:
        ver = Version(parts[1])
    except InvalidVersion:
        return None
    return ver, parts[-3].split("."), parts[-2].split("."), parts[-1].split(".")


def _pure_ok(py, abi, plat):
    if "any" not in plat:
        return False
    py_ok = False
    for t in py:
        if t in ("py3", PY_TAG):
            py_ok = True
        m = re.fullmatch(r"py3(\d+)", t)
        if m and int(m.group(1)) <= PY_MINOR:
            py_ok = True
    abi_ok = any(a in ("none", "abi3", PY_TAG) for a in abi)
    return py_ok and abi_ok


def _native_ok(py, abi, plat):
    py_ok = (PY_TAG in py) or ("py3" in py) or any(
        re.fullmatch(r"py3(\d+)", t) and int(t[3:]) <= PY_MINOR for t in py
    )
    if not py_ok:
        return False
    if not any(a in (PY_TAG, "abi3", "none") for a in abi):
        return False
    return any(p.startswith("android_") and p.endswith(_abi()) for p in plat)


def _pick(files, req, predicate):
    """Лучший подходящий wheel среди files."""
    spec = req.specifier
    py_ver = Version(f"{PY_MAJOR}.{PY_MINOR}.{sys.version_info[2]}")
    cands = []
    for f in files:
        if f["yanked"]:
            continue
        parsed = _parse_wheel(f["filename"])
        if not parsed or not predicate(*parsed[1:]):
            continue
        rp = f.get("requires_python")
        if rp:
            try:
                if not SpecifierSet(rp).contains(py_ver, prereleases=True):
                    continue
            except InvalidSpecifier:
                pass
        cands.append((parsed[0], f))
    stable = [(v, f) for v, f in cands if not v.is_prerelease and spec.contains(v)]
    pool = stable or [(v, f) for v, f in cands if spec.contains(v, prereleases=True)]
    if not pool:
        return None
    pool.sort(key=lambda x: x[0])
    return pool[-1][1]


def _download(f):
    data, _ = _get(f["url"], timeout=120)
    want = f.get("sha256")
    if want and hashlib.sha256(data).hexdigest().lower() != want.lower():
        raise InstallError(f"контрольная сумма {f['filename']} не совпала")
    return data


def _find_wheel(req):
    """Возвращает (file_info, native: bool).
    Сначала проверяем Chaquopy (готовые Android-сборки, включая нативные C/Rust-пакеты вроде
    pydantic-core, aiohttp, Pillow, cryptography — в том числе когда на PyPI выложена пустышка 0.0.1-py3-none-any),
    затем PyPI pure-Python wheels."""
    errors = []
    chaquo_f = None
    pypi_f = None
    had_pypi = False

    try:
        cfiles = _list_files(_chaquo_url(), req.name)
        chaquo_f = _pick(cfiles, req, _native_ok) or _pick(cfiles, req, _pure_ok)
    except urllib.error.HTTPError as e:
        if e.code != 404:
            errors.append(str(e))
    except (urllib.error.URLError, OSError) as e:
        errors.append(str(e))

    try:
        pypi_f = _pick(_list_files(_pypi_url(), req.name), req, _pure_ok)
        had_pypi = True
    except urllib.error.HTTPError as e:
        if e.code != 404:
            raise
        had_pypi = False

    if chaquo_f and pypi_f:
        cv = _parse_wheel(chaquo_f["filename"])[0]
        pv = _parse_wheel(pypi_f["filename"])[0]
        if cv >= pv or _native_ok(*_parse_wheel(chaquo_f["filename"])[1:]):
            return chaquo_f, True
        return pypi_f, False
    if chaquo_f:
        return chaquo_f, True
    if pypi_f:
        return pypi_f, False

    if not had_pypi and not errors:
        raise InstallError("пакет не найден")
    raise InstallError(
        "нет готовой сборки для Android (пакет требует компиляции). "
        f"Добавьте его в app/build.gradle.kts: pip {{ install(\"{req.name}\") }}")


def _wheel_requires(data):
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for n in z.namelist():
            if n.endswith(".dist-info/METADATA") and n.count("/") == 1:
                meta = Parser().parsestr(z.read(n).decode("utf-8", "replace"))
                return meta.get_all("Requires-Dist") or []
    return []


def _install_wheel(data, libs):
    os.makedirs(libs, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        z.extractall(libs)  # zipfile сам вычищает '..' и абсолютные пути
    for entry in os.listdir(libs):  # <pkg>-<ver>.data/{purelib,platlib}
        if entry.endswith(".data"):
            d = os.path.join(libs, entry)
            for sub in ("purelib", "platlib"):
                sp = os.path.join(d, sub)
                if os.path.isdir(sp):
                    for item in os.listdir(sp):
                        dst = os.path.join(libs, item)
                        if os.path.exists(dst):
                            shutil.rmtree(dst, ignore_errors=True) if os.path.isdir(dst) else os.remove(dst)
                        shutil.move(os.path.join(sp, item), dst)
            shutil.rmtree(d, ignore_errors=True)


def _installed_version(name):
    try:
        return Version(md.version(name))
    except (md.PackageNotFoundError, InvalidVersion):
        return None


def install(requirements, libs, log, force=False):
    """Ставит список строк-требований вместе с зависимостями. Возвращает список ошибок."""
    if Requirement is None:
        return ["не найден модуль packaging (нужен для установки пакетов)"]
    added_path = False
    if os.path.isdir(libs) and libs not in sys.path:
        sys.path.insert(0, libs)
        added_path = True
    errors, seen, queue = [], set(), []
    for line in requirements:
        try:
            queue.append((Requirement(line), ""))
        except InvalidRequirement:
            errors.append(f"{line}: некорректная строка требования")
    try:
        while queue:
            req, _parent = queue.pop(0)
            if req.marker is not None and not req.marker.evaluate({"extra": ""}):
                continue
            key = canonicalize_name(req.name)
            if key in seen:
                continue
            seen.add(key)
            cur = None if force else _installed_version(req.name)
            if cur is not None and (not req.specifier or req.specifier.contains(cur, prereleases=True)):
                continue
            log(f"  → {req.name}{req.specifier or ''}")
            try:
                f, native = _find_wheel(req)
                data = _download(f)
                _install_wheel(data, libs)
                log(f"    ✓ {f['filename']}" + (" (Android-сборка)" if native else ""))
                importlib_invalidate()
                for dep in _wheel_requires(data):
                    try:
                        dreq = Requirement(dep)
                    except InvalidRequirement:
                        continue
                    if dreq.marker is not None:
                        extras = list(req.extras) or [""]
                        if not any(dreq.marker.evaluate({"extra": e}) for e in extras):
                            continue
                    queue.append((dreq, req.name))
            except urllib.error.URLError as e:
                errors.append(f"{req.name}: нет сети или сервер недоступен ({getattr(e, 'reason', e)})")
            except (InstallError, zipfile.BadZipFile, OSError) as e:
                errors.append(f"{req.name}: {e}")
    finally:
        if added_path and libs in sys.path:
            sys.path.remove(libs)
    return errors


def importlib_invalidate():
    import importlib
    importlib.invalidate_caches()


# ---------------------------------------------------------------- requirements.txt
def parse_requirements(path, _seen=None):
    _seen = _seen or set()
    real = os.path.realpath(path)
    if real in _seen or not os.path.isfile(real):
        return []
    _seen.add(real)
    out, buf = [], ""
    with open(real, "r", encoding="utf-8-sig", errors="replace") as f:
        for raw in f:
            line = raw.rstrip("\n")
            if line.rstrip().endswith("\\"):
                buf += line.rstrip()[:-1]
                continue
            line = (buf + line).strip()
            buf = ""
            line = re.sub(r"\s+#.*$", "", line).strip()
            if not line or line.startswith("#"):
                continue
            m = re.match(r"^(-r|--requirement)\s*=?\s*(.+)$", line)
            if m:
                out += parse_requirements(os.path.join(os.path.dirname(real), m.group(2).strip()), _seen)
                continue
            if line.startswith("-"):  # --index-url, -e и прочие опции pip не поддерживаются
                continue
            out.append(line)
    return out


def ensure_requirements(bot_dir, log):
    """True - можно запускать бота."""
    req_path = os.path.join(bot_dir, "requirements.txt")
    if not os.path.isfile(req_path):
        return True
    libs = os.path.join(bot_dir, ".pylibs")
    reqs = parse_requirements(req_path)
    digest = hashlib.sha256(("\n".join(reqs) + PY_TAG).encode()).hexdigest()
    stamp = os.path.join(libs, STAMP)
    try:
        with open(stamp) as f:
            if f.read().strip() == digest and not os.path.isdir(os.path.join(libs, "pydantic_core-0.0.1.dist-info")):
                return True
    except OSError:
        pass
    if not reqs:
        return True
    log(f"Проверка зависимостей (requirements.txt, {len(reqs)} шт.)…")
    errors = install(reqs, libs, log)
    if errors:
        log("Не удалось установить зависимости:")
        for e in errors:
            log(f"  ✗ {e}")
        return False
    os.makedirs(libs, exist_ok=True)
    with open(stamp, "w") as f:
        f.write(digest)
    log("Зависимости установлены.")
    return True


# ---------------------------------------------------------------- pip-команды терминала
def _dist_infos(libs):
    res = {}
    if libs and os.path.isdir(libs):
        for d in md.distributions(path=[libs]):
            res[canonicalize_name(d.metadata["Name"] or "")] = d
    return res


def pip_command(args, bot_dir):
    """bot_dir=None - терминал вне бота (установка недоступна)."""
    libs = os.path.join(bot_dir, ".pylibs") if bot_dir else None
    sub = args[0] if args else "help"
    rest = args[1:]
    if sub in ("list", "freeze"):
        mine = _dist_infos(libs)
        rows = {}
        for d in md.distributions():
            n = d.metadata["Name"]
            if n:
                rows[canonicalize_name(n)] = (n, d.version, False)
        for k, d in mine.items():
            rows[k] = (d.metadata["Name"], d.version, True)
        if sub == "freeze":
            return "\n".join(f"{n}=={v}" for n, v, _ in sorted(rows.values(), key=lambda r: r[0].lower()))
        lines = [f"{n}=={v}" + ("   [бот]" if own else "") for n, v, own in sorted(rows.values(), key=lambda r: r[0].lower())]
        return "\n".join(lines)
    if sub == "show":
        if not rest:
            return "pip show: укажите пакет"
        try:
            d = md.distribution(rest[0])
        except md.PackageNotFoundError:
            return f"Пакет {rest[0]} не найден"
        m = d.metadata
        return "\n".join(f"{k}: {m[k]}" for k in ("Name", "Version", "Summary", "Home-page", "Requires-Python") if m[k])
    if bot_dir is None:
        return "Выберите бота: установка пакетов привязана к боту."
    if sub == "install":
        reqs, it = [], iter(rest)
        force = False
        for a in it:
            if a in ("-r", "--requirement"):
                reqs += parse_requirements(os.path.join(bot_dir, next(it, "requirements.txt")))
            elif a in ("-U", "--upgrade", "--force-reinstall"):
                force = True
            elif a in ("--target", "-t", "--extra-index-url", "--index-url", "-i"):
                next(it, None)
            elif a.startswith(("--target=", "--extra-index-url=", "--index-url=")):
                continue
            elif a.startswith("-"):
                continue
            else:
                reqs.append(a)
        if not reqs:
            return "pip install: укажите пакеты или -r requirements.txt"
        out = []
        errors = install(reqs, libs, out.append, force=force)
        if errors:
            out.append("Ошибки:")
            out += [f"  ✗ {e}" for e in errors]
        else:
            out.append("Готово. Перезапустите бота, чтобы он увидел пакеты.")
        return "\n".join(out)
    if sub == "uninstall":
        if not rest:
            return "pip uninstall: укажите пакет"
        out = []
        mine = _dist_infos(libs)
        for name in [a for a in rest if not a.startswith("-")]:
            d = mine.get(canonicalize_name(name))
            if d is None:
                out.append(f"{name}: не установлен для этого бота (встроенные пакеты удалить нельзя)")
                continue
            for rec in (d.files or []):
                p = os.path.join(libs, str(rec))
                try:
                    if os.path.isfile(p):
                        os.remove(p)
                except OSError:
                    pass
            for dp, dn, fn in os.walk(libs, topdown=False):
                if dp != libs and not os.listdir(dp):
                    os.rmdir(dp)
            out.append(f"Удалён {name}")
        return "\n".join(out)
    return "pip: поддерживается list, freeze, show, install, uninstall"
