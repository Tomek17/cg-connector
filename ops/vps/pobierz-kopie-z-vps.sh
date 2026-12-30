#!/usr/bin/env bash
# Pobiera najnowszą kopię zapasową bazy z VPS na laptopa (druga kopia poza chmurą)
# i zostawia trzy najnowsze pobrane kopie. Uruchamiać na LAPTOPIE (WSL):
#
#   ~/cg-connector/ops/vps/pobierz-kopie-z-vps.sh [--co-dni N] opc@92.5.126.13 [folder]
#
# Domyślny folder: C:\Users\<nazwa>\CG-kopie\vps (ten sam profil Windows co kopie z laptopa).
# --co-dni N  tryb automatyczny (włącza go wlacz-automatyczne-kopie.sh): nic nie robi, gdy
#             najnowsza pobrana kopia ma mniej niż N dni; wynik zapisuje do pobieranie.log.
# Starsze kopie są usuwane dopiero wtedy, gdy nowa jest pobrana w całości i przeszła
# integrity_check. Rotacja (zostają CG_KOPIE_ILE, domyślnie 3): ops/wsl/cg_backup.py.
# Kopia zawiera zaszyfrowane tokeny Garmina; do ich odczytu potrzebny jest klucz z .env.
set -euo pipefail
umask 077
# shellcheck source=ops/vps/wspolne.sh
. "$(dirname "${BASH_SOURCE[0]}")/wspolne.sh"

EVERY_DAYS=""
if [[ "${1:-}" == --co-dni ]]; then
  EVERY_DAYS="${2:-}"
  [[ "${EVERY_DAYS}" =~ ^[1-9][0-9]{0,2}$ ]] || fail "--co-dni wymaga liczby dni, np. --co-dni 7"
  shift 2
fi
VPS="${1:-}"
TARGET="${2:-}"
KEEP="${CG_KOPIE_ILE:-3}"
[[ "${KEEP}" =~ ^[1-9][0-9]{0,2}$ ]] || fail "CG_KOPIE_ILE musi być liczbą całkowitą >= 1"
STAMP_RE='^[0-9]{4}-[0-9]{2}-[0-9]{2}_[0-9]{6}$'

# days_old <kopia>: ile dni kalendarzowych temu powstała (data jest w nazwie).
days_old() {
  echo $(( ($(date -u -d "$(date +%F)" +%s) - $(date -u -d "${1%%_*}" +%s)) / 86400 ))
}

if [[ -z "${TARGET}" ]]; then
  profile="$(cd /mnt/c && /mnt/c/Windows/System32/cmd.exe /c 'echo %USERPROFILE%' 2>/dev/null | tr -d '\r')" || true
  [[ "${profile}" == [A-Za-z]:\\* ]] || fail "nie znam folderu Windows; podaj folder jako drugi argument"
  TARGET="$(wslpath -u "${profile}")/CG-kopie/vps"
fi
mkdir -p "${TARGET}"

if [[ -n "${EVERY_DAYS}" ]]; then
  # shellcheck disable=SC2010  # nazwy i tak filtruje STAMP_RE
  newest="$(ls -1 "${TARGET}" | grep -E "${STAMP_RE}" | sort | tail -n1 || true)"
  if [[ -n "${newest}" ]] && (( $(days_old "${newest}") < EVERY_DAYS )); then
    exit 0
  fi
  exec >> "${TARGET}/pobieranie.log" 2>&1
  echo "$(date '+%F %T') start pobierania"
fi

check_vps_arg
LATEST="$(vps_ssh 'sudo ls -1 ~/cg-data/backups' | { grep -E "${STAMP_RE}" || true; } | sort | tail -n1)"
[[ -n "${LATEST}" ]] || fail "na VPS nie ma jeszcze żadnej kopii (powstaje codziennie o 14:30)"
if (( $(days_old "${LATEST}") > 2 )); then
  echo "UWAGA: najnowsza kopia na VPS jest z ${LATEST%%_*}; codzienna kopia na serwerze chyba nie działa" >&2
fi
if [[ -e "${TARGET}/${LATEST}" ]]; then
  echo "Najnowsza kopia ${LATEST} jest już pobrana: ${TARGET}/${LATEST}"
  exit 0
fi

# Najpierw do folderu tymczasowego: przerwane pobieranie nie zostawia połowy kopii w TARGET.
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP}"' EXIT
vps_ssh "sudo tar czf - -C ~/cg-data/backups '${LATEST}'" | tar xzf - --no-same-owner -C "${TMP}"
python3 "${REPO_DIR}/ops/wsl/cg_backup.py" mirror --src "${TMP}" --dest "${TARGET}" \
  --stamp "${LATEST}" --verify --keep-last "${KEEP}"
