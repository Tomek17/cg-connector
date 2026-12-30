#!/usr/bin/env bash
# Włącza automatyczne pobieranie kopii bazy z VPS na dysk laptopa. Uruchomić RAZ na
# LAPTOPIE (WSL); ponowne uruchomienie nadpisuje ustawienia:
#
#   ~/cg-connector/ops/vps/wlacz-automatyczne-kopie.sh opc@92.5.126.13 [co_ile_dni]
#
# Harmonogram zadań Windows sprawdza po zalogowaniu i codziennie o 18:00 (albo zaraz po
# włączeniu laptopa, gdy był wtedy wyłączony), czy ostatnia kopia ma już 7 dni. Jeśli tak,
# pobiera nową; po nieudanej próbie następna jest przy kolejnym sprawdzeniu.
# Wyłączenie:  schtasks.exe /Delete /F /TN "CG-connector kopia z VPS"
set -euo pipefail
VPS="${1:-}"
DAYS="${2:-7}"
# shellcheck source=ops/vps/wspolne.sh
. "$(dirname "${BASH_SOURCE[0]}")/wspolne.sh"

[[ "${DAYS}" =~ ^[1-9][0-9]{0,2}$ ]] || fail "liczba dni musi być liczbą całkowitą >= 1"
[[ -n "${WSL_DISTRO_NAME:-}" ]] || fail "uruchom ten skrypt w WSL na laptopie"
check_vps_arg

step "Pierwsza kopia (od razu widać, czy wszystko działa)"
"${SCRIPT_DIR}/pobierz-kopie-z-vps.sh" "${VPS}"

step "Zadanie w Harmonogramie zadań Windows"
run_windows_script install-kopie-vps.ps1 -Distro "${WSL_DISTRO_NAME}" -RepoPath "${REPO_DIR}" \
  -Vps "${VPS}" -Days "${DAYS}" || fail "nie udało się utworzyć zadania w Windows"
