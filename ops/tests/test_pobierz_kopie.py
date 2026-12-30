"""Testy pobierania kopii z VPS: prawdziwy skrypt, a `ssh` i `sudo` podstawione lokalnie."""

from __future__ import annotations

import os
import sqlite3
import subprocess
import tempfile
import unittest
from datetime import datetime, timedelta
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "vps" / "pobierz-kopie-z-vps.sh"

# Ostatni argument ssh to polecenie; wykonujemy je lokalnie z katalogiem domowym "VPS".
FAKE_SSH = """#!/usr/bin/env bash
echo x >> "$FAKE_VPS_HOME/ssh-wywolania"
[[ -e "$FAKE_VPS_HOME/brak-sieci" ]] && exit 255
HOME="$FAKE_VPS_HOME" exec bash -c "${@: -1}"
"""
FAKE_SUDO = '#!/usr/bin/env bash\nexec "$@"\n'


def stamp(days_ago: int) -> str:
    return (datetime.now() - timedelta(days=days_ago)).strftime("%Y-%m-%d_143000")


class PobierzKopieTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.vps = root / "vps"
        self.backups = self.vps / "cg-data" / "backups"
        self.backups.mkdir(parents=True)
        self.target = root / "kopie"
        self.target.mkdir()
        fake_bin = root / "bin"
        fake_bin.mkdir()
        for name, body in (("ssh", FAKE_SSH), ("sudo", FAKE_SUDO)):
            (fake_bin / name).write_text(body)
            (fake_bin / name).chmod(0o755)
        key = root / "klucz"
        key.touch()
        self.env = os.environ | {
            "PATH": f"{fake_bin}:{os.environ['PATH']}",
            "FAKE_VPS_HOME": str(self.vps),
            "CG_VPS_KEY": str(key),
        }

    def vps_copy(self, name: str, content: bytes | None = None) -> None:
        folder = self.backups / name
        folder.mkdir()
        db = folder / "cg.sqlite"
        if content is not None:
            db.write_bytes(content)
            return
        con = sqlite3.connect(db)
        con.execute("PRAGMA journal_mode=WAL")  # tak jak baza serwera
        con.execute("CREATE TABLE activities (id INTEGER PRIMARY KEY)")
        con.execute("INSERT INTO activities VALUES (1)")
        con.commit()
        con.close()

    def local_copy(self, name: str) -> None:
        (self.target / name).mkdir()
        (self.target / name / "cg.sqlite").write_bytes(b"stara")

    def run_script(self, *options: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["bash", str(SCRIPT), *options, "opc@192.0.2.1", str(self.target)],
            env=self.env, capture_output=True, text=True, timeout=60,
        )

    def copies(self) -> list[str]:
        return sorted(p.name for p in self.target.iterdir() if p.is_dir())

    def test_pobiera_najnowsza_kopie_i_zostawia_trzy(self) -> None:
        for days in (28, 21, 14, 7):
            self.local_copy(stamp(days))
        self.vps_copy(stamp(1))
        self.vps_copy(stamp(0))
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.copies(), [stamp(14), stamp(7), stamp(0)])
        con = sqlite3.connect(self.target / stamp(0) / "cg.sqlite")
        self.addCleanup(con.close)
        self.assertEqual(con.execute("SELECT count(*) FROM activities").fetchone(), (1,))

    def test_uszkodzona_kopia_nie_wypiera_dobrych(self) -> None:
        for days in (21, 14, 7):
            self.local_copy(stamp(days))
        self.vps_copy(stamp(0), content=b"to nie jest baza" * 100)
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.copies(), [stamp(21), stamp(14), stamp(7)])

    def test_kopia_bez_bazy_jest_odrzucana(self) -> None:
        (self.backups / stamp(0)).mkdir()
        self.assertNotEqual(self.run_script().returncode, 0)
        self.assertEqual(self.copies(), [])

    def test_co_dni_nie_laczy_sie_gdy_kopia_jest_swieza(self) -> None:
        self.local_copy(stamp(6))
        self.vps_copy(stamp(0))
        result = self.run_script("--co-dni", "7")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.copies(), [stamp(6)])
        self.assertFalse((self.vps / "ssh-wywolania").exists())

    def test_co_dni_pobiera_gdy_minal_termin_i_zapisuje_dziennik(self) -> None:
        self.local_copy(stamp(7))
        self.vps_copy(stamp(0))
        result = self.run_script("--co-dni", "7")
        log = (self.target / "pobieranie.log").read_text()
        self.assertEqual(result.returncode, 0, log)
        self.assertEqual(self.copies(), [stamp(7), stamp(0)])
        self.assertIn(stamp(0), log)

    def test_co_dni_blad_sieci_trafia_do_dziennika(self) -> None:
        self.local_copy(stamp(9))
        (self.vps / "brak-sieci").touch()
        self.assertNotEqual(self.run_script("--co-dni", "7").returncode, 0)
        self.assertEqual(self.copies(), [stamp(9)])
        self.assertIn("BŁĄD", (self.target / "pobieranie.log").read_text())

    def test_ostrzega_gdy_serwer_przestal_robic_kopie(self) -> None:
        self.vps_copy(stamp(5))
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("UWAGA", result.stderr)


if __name__ == "__main__":
    unittest.main()
