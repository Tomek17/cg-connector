"""Kopie zapasowe baz SQLite CG-connector (tylko biblioteka standardowa Pythona).

Dwa polecenia:

  snapshot  spójna kopia "online" każdej bazy z folderu danych (API backup SQLite,
            to samo co `sqlite3 baza ".backup plik"`), sprawdzenie integralności kopii
            i usunięcie kopii starszych niż --keep-days. Uruchamiane w kontenerze cg-server
            (ten sam użytkownik co serwer), patrz backup.sh.
  mirror    skopiowanie jednej kopii (katalogu z datą) do drugiego miejsca, np. na dysk
            Windows (/mnt/c/...), i rotacja kopii w tym miejscu. Uruchamiane w WSL.
            --verify najpierw sprawdza integralność baz w kopii źródłowej,
            --keep-last N zostawia N najnowszych kopii zamiast liczyć dni.

Rotacja dotyczy wyłącznie katalogów o nazwie RRRR-MM-DD_GGMMSS (tworzonych przez ten
skrypt); wiek liczony jest z nazwy, nie z daty modyfikacji (dysk Windows jej nie
zachowuje wiarygodnie). Najnowsza kopia nie jest usuwana nigdy.
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import sqlite3
import sys
from datetime import datetime, timedelta
from pathlib import Path

STAMP_FORMAT = "%Y-%m-%d_%H%M%S"
STAMP_RE = re.compile(r"^\d{4}-\d{2}-\d{2}_\d{6}$")
DB_SUFFIXES = {".sqlite", ".sqlite3", ".db"}
PARTIAL_SUFFIX = ".czesciowa"


def parse_stamp(name: str) -> datetime | None:
    if not STAMP_RE.fullmatch(name):
        return None
    try:
        return datetime.strptime(name, STAMP_FORMAT)
    except ValueError:
        return None


def snapshot(data_dir: Path, stamp: str) -> list[Path]:
    """Kopiuje bazy z data_dir do data_dir/backups/<stamp>/. Zwraca utworzone pliki."""
    dbs = sorted(p for p in data_dir.iterdir() if p.is_file() and p.suffix in DB_SUFFIXES)
    if not dbs:
        return []
    target = data_dir / "backups" / stamp
    target.mkdir(parents=True, exist_ok=False)
    copies = []
    try:
        for db in dbs:
            dst_path = target / db.name
            src = sqlite3.connect(db)
            dst = sqlite3.connect(dst_path)
            try:
                src.backup(dst)
                (result,) = dst.execute("PRAGMA integrity_check").fetchone()
            finally:
                dst.close()
                src.close()
            if result != "ok":
                raise RuntimeError(f"kopia {db.name} nie przeszła integrity_check: {result}")
            copies.append(dst_path)
    except BaseException:
        # Nieudana kopia nie może zostać jako "najnowsza" (rotacja zawsze ją zostawia).
        shutil.rmtree(target, ignore_errors=True)
        raise
    return copies


def verify(copy: Path) -> None:
    """Sprawdza, że kopia zawiera bazy i każda przechodzi integrity_check."""
    dbs = sorted(p for p in copy.iterdir() if p.is_file() and p.suffix in DB_SUFFIXES)
    if not dbs:
        raise RuntimeError(f"w kopii {copy.name} nie ma żadnej bazy")
    for db in dbs:
        # immutable: baza w trybie WAL otwiera się bez tworzenia plików -wal/-shm.
        con = sqlite3.connect(f"{db.resolve().as_uri()}?immutable=1", uri=True)
        try:
            (result,) = con.execute("PRAGMA integrity_check").fetchone()
        except sqlite3.DatabaseError as exc:
            result = str(exc)
        finally:
            con.close()
        if result != "ok":
            raise RuntimeError(f"kopia {db.name} nie przeszła integrity_check: {result}")


def dated_copies(root: Path) -> list[tuple[datetime, Path]]:
    """Katalogi kopii w root, od najstarszego."""
    return sorted(
        (ts, p)
        for p in root.iterdir()
        if (ts := parse_stamp(p.name)) is not None and p.is_dir() and not p.is_symlink()
    )


def prune_to(root: Path, keep_last: int) -> list[str]:
    """Usuwa z root wszystkie katalogi kopii poza keep_last najnowszymi."""
    removed = []
    for _, path in dated_copies(root)[:-keep_last]:
        shutil.rmtree(path)
        removed.append(path.name)
    return removed


def prune(root: Path, keep_days: int, now: datetime) -> list[str]:
    """Usuwa z root katalogi kopii starsze niż keep_days (poza najnowszym)."""
    if not root.is_dir():
        return []
    dated = dated_copies(root)
    cutoff = now - timedelta(days=keep_days)
    removed = []
    for ts, path in dated[:-1]:
        if ts < cutoff:
            shutil.rmtree(path)
            removed.append(path.name)
    return removed


def mirror(src_root: Path, dest_root: Path, stamp: str) -> Path:
    """Kopiuje src_root/<stamp> do dest_root/<stamp> (przez katalog tymczasowy)."""
    src = src_root / stamp
    if not src.is_dir():
        raise FileNotFoundError(f"brak kopii {src}")
    dest_root.mkdir(parents=True, exist_ok=True)
    final = dest_root / stamp
    # Resztki przerwanych kopii (np. laptop wyłączony w trakcie) usuwamy.
    for leftover in dest_root.glob(f".*{PARTIAL_SUFFIX}"):
        shutil.rmtree(leftover, ignore_errors=True)
    tmp = dest_root / f".{stamp}{PARTIAL_SUFFIX}"
    try:
        shutil.copytree(src, tmp)
        tmp.rename(final)
    except BaseException:
        shutil.rmtree(tmp, ignore_errors=True)
        raise
    return final


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_snap = sub.add_parser("snapshot")
    p_snap.add_argument("--data", type=Path, required=True)
    p_mirror = sub.add_parser("mirror")
    p_mirror.add_argument("--src", type=Path, required=True)
    p_mirror.add_argument("--dest", type=Path, required=True)
    p_mirror.add_argument("--verify", action="store_true")
    p_mirror.add_argument("--keep-last", type=int)
    for p in (p_snap, p_mirror):
        p.add_argument("--stamp", required=True)
        p.add_argument("--keep-days", type=int, default=14)
    args = parser.parse_args(argv)

    if parse_stamp(args.stamp) is None:
        parser.error(f"nieprawidłowy znacznik kopii: {args.stamp!r}")
    if args.keep_days < 1:
        parser.error("--keep-days musi być >= 1")
    if args.cmd == "mirror" and args.keep_last is not None and args.keep_last < 1:
        parser.error("--keep-last musi być >= 1")
    # Kopie (katalogi i pliki) dostępne tylko dla właściciela.
    os.umask(0o077)
    now = datetime.now()

    if args.cmd == "snapshot":
        copies = snapshot(args.data, args.stamp)
        if not copies:
            print("Brak baz SQLite w folderze danych - nic do skopiowania.")
        for c in copies:
            print(f"OK: {c.name} -> backups/{args.stamp}/{c.name} (integrity_check: ok)")
        root = args.data / "backups"
    else:
        if args.verify:
            verify(args.src / args.stamp)
        final = mirror(args.src, args.dest, args.stamp)
        print(f"OK: kopia {args.stamp} -> {final}")
        root = args.dest

    if args.cmd == "mirror" and args.keep_last is not None:
        removed = prune_to(root, args.keep_last)
    else:
        removed = prune(root, args.keep_days, now)
    for name in removed:
        print(f"Usunięto starą kopię: {root / name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
