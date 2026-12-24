# API CG-connector

Obowiązujący kontrakt REST dla aplikacji Android to [`openapi.json`](openapi.json), generowany przez
FastAPI. Nie edytuj go ręcznie. Po każdej zmianie API wygeneruj go ponownie:

```bash
cd server
CG_ENV=test uv run cg-server export-openapi ../docs/api/openapi.json
```

CI (`ci-server.yml`) i test `tests/test_openapi.py` sprawdzają, czy plik jest aktualny.

## REST `/api/v1` (aplikacja Android)

- Nagłówek `Authorization: Bearer <token aplikacji>` (`cg-server app-token --user <nazwa>`).
  Użytkownika wyznacza **wyłącznie** token. Brak albo zły token daje `401`.
- JSON w `snake_case`. Pola bez wartości mają `null`; klient powinien ignorować nieznane pola.
- Jednostki SI: m, s, bpm, W, kroki/min, kg. Pola wygodne: `pace_min_per_km` (minuty dziesiętnie,
  `5.5` = 5:30 min/km, tylko bieg).
- Czas to ISO-8601 z offsetem strefy **Europe/Warsaw** (`2026-11-17T07:30:00+01:00`). Daty
  (`from`, `to`, `date`) to dni kalendarzowe w Europe/Warsaw, oba końce włącznie.
- Zakres dat: każda data między 2000-01-01 a dziś + 1 rok, zakres najwyżej 2 lata; inaczej `422`.
- Błędy: `401` (token), `404` (brak aktywności, także cudzej), `422` (złe parametry, np. `from` > `to`).
  Treść błędu to `{"detail": ...}` bez szczegółów technicznych.

| Endpoint | Opis | Domyślnie |
|---|---|---|
| `GET /me` | użytkownik, status Garmina, ostatni udany sync | |
| `GET /activities?from&to&type&limit` | podsumowania aktywności, od najnowszej | ostatnie 365 dni, `limit` 2000 (maks.); maks. 2 lata |
| `GET /activities/{id}` | szczegóły: okrążenia, czas w strefach HR, serie siłowe | |
| `GET /vo2max?from&to` | punkty VO2max (wszystkie sporty, pole `sport`) | ostatnie 365 dni; maks. 2 lata |
| `GET /summary?period=week\|month&from&to` | sumy per okres i typ | 12 ostatnich okresów; maks. 2 lata |
| `POST /workouts` | zapis treningu (szkic), idempotentnie po `client_id` | |
| `POST /workouts/{id}/schedule` | zaplanowanie na dzień w kalendarzu Garmin (outbox) | |
| `GET /scheduled?from&to` | zaplanowane treningi CG-connector ze statusem | od dziś, 30 dni; maks. 366 dni |
| `DELETE /scheduled/{id}` | usunięcie zaplanowanego treningu (tylko własnego) | |

### `GET /me`

`name`, `display_name`, `garmin_status` (`ok` / `needs_login` / `rate_limited` / `null`),
`last_sync_at` (ostatnia **udana** synchronizacja), `last_sync_attempt_at` i `last_sync_status`
(ostatnia próba, także nieudana), `latest_activity_date`.

### `GET /activities`

`{"items": [...], "has_more": false}`. Element: `id` (ID aktywności w Garmin Connect, stabilny klucz
upsertu), `type` (`running` / `strength` / `climbing` / `other`), `type_key` (surowy typ Garmina),
`name`, `start_time`, `duration_sec`, `moving_duration_sec`, `distance_m`, `avg_hr`, `max_hr`,
`elevation_gain_m`, `avg_power_w`, `avg_cadence_spm`, `avg_speed_mps`, `pace_min_per_km`,
`aerobic_training_effect`, `anaerobic_training_effect`, `training_load`.

`has_more: true` oznacza, że w przedziale jest więcej aktywności niż `limit`. Klient pobiera wtedy
resztę, ustawiając `to` na dzień najstarszej otrzymanej aktywności (duplikaty z tego dnia rozwiązuje
upsert po `id`).

### `GET /activities/{id}`

Pola z listy oraz `details_available`, `laps[]` (`index`, `distance_m`, `duration_sec`, `avg_hr`,
`max_hr`, `avg_speed_mps`, `pace_min_per_km`, `elevation_gain_m`, `avg_power_w`, `avg_cadence_spm`),
`hr_zones[]` (`zone`, `seconds`, `low_bpm`), `exercise_sets[]` (`set_type` `ACTIVE`/`REST`,
`category`, `exercise`, `reps`, `weight_kg`, `duration_sec`). Gdy szczegółów nie udało się pobrać z
Garmina, `details_available` = `false`, a listy są puste.

### `GET /summary`

`{"period": "week", "from": "...", "to": "...", "items": [...]}`. Element: `period_start`,
`period_end` (tydzień od poniedziałku do niedzieli albo miesiąc kalendarzowy), `type`, `count`,
`distance_m`, `duration_sec`, `elevation_gain_m`, `avg_pace_min_per_km` (bieg: łączny czas / łączny
dystans). Sumowane są tylko aktywności z dni `[from, to]`, więc pierwszy i ostatni okres mogą być
niepełne. Okresy bez aktywności są pomijane.

### Treningi (`POST /workouts`, outbox)

Body: `{"client_id": "<UUID z aplikacji>", "definition": {...}}`. Ten sam `client_id` drugi raz
zwraca istniejący trening (`200` zamiast `201`), więc kolejka w aplikacji może bezpiecznie
ponawiać. Definicja (wersja 1, `version` domyślnie `1`), schemat w `openapi.json`:

- bieg: `{"sport": "running", "name": "5x1km", "steps": [...]}`; krok: `type` `warmup` /
  `interval` / `recovery` / `cooldown` / `rest`, koniec dokładnie jednym z `seconds`,
  `distance_km`, `lap_button: true`, opcjonalny `target`: `{"type": "pace", "from": "4:30",
  "to": "4:15"}` (min/km), `{"type": "hr_zone", "zone": 1-5}`, `{"type": "hr_range", "from": 140,
  "to": 155}`; powtórzenie `{"type": "repeat", "times": 5, "steps": [...]}` (bez zagnieżdżania);
  maks. 50 kroków;
- siła: `{"sport": "strength", "name": "...", "exercises": [{"exercise": "Barbell Back Squat",
  "sets": 3, "reps": 5, "weight_kg": 80, "rest_seconds": 120}]}`; `reps` albo `seconds`; nazwy z
  katalogu Garmina (`garminconnect.exercises`), nieznana nazwa daje `422` z podpowiedziami;
  maks. 30 ćwiczeń.

Odpowiedź: `id`, `client_id`, `name`, `sport`, `created_by` (`app`/`mcp`), `created_at`,
`preview` (tekst), `definition`. Na użytkownika najwyżej 200 treningów; przy limicie znikają
najstarsze niezaplanowane szkice.

`POST /workouts/{id}/schedule` z `{"date": "YYYY-MM-DD"}` (dziś … +365 dni): jeden wpis na trening
i dzień (powtórzenie zwraca ten sam, `200`). Wysyłka do Garmin Connect zaczyna się od razu w tle,
potem co 15 min. `GET /scheduled` zwraca `{"items": [...]}`, element: `id`, `workout_id`, `name`,
`sport`, `date`, `status`, `last_error`, `definition`, `completion`. Statusy: `pending` (w kolejce), `sent` (w kalendarzu
Garmina, zegarek pobierze przy synchronizacji), `failed` (nie wysłano, patrz `last_error`; ponowne
zaplanowanie ponawia), `deleting` (usuwanie z kalendarza Garmina w toku), `deleted` (pomijane na
liście). `last_error` to `<kod>: <opis po angielsku>`, kody: `send_failed`, `delete_failed`,
`rate_limited` (HTTP 429, pauza 24 h), `garmin_login_needed`, `date_passed`.

Pole `completion` (plan kontra wykonanie) mają wpisy zrobione i minione; serwer liczy je przy
każdym odczycie z aktywności z Garmina, niczego nie zapisuje:

- `status`: `done`, `changed` (czas poniżej 80% albo powyżej 125% planu, w siłowni mniej niż 80%
  serii), `moved` (niezrobiony, ten sam trening zaplanowano ponownie do 3 dni później), `missed`,
  `waiting` (nie było jeszcze udanej synchronizacji po tym dniu).
- Dopasowanie po kolei: nazwa „CG …” tego samego dnia, ta sama nazwa do 3 dni obok, ten sam sport
  tego samego dnia, ten sam sport następnego dnia przy podobnym czasie.
- `activity_id`, `activity_date` (dzień wykonania), `duration_s`/`planned_duration_s`, `distance_m`,
  `pace_s_per_km`, `avg_hr`, `sets_done`/`sets_planned`.
- `targets`: etapy z tym samym celem: `kind` (`pace` w s/km, `hr` w bpm), `from`, `to`, `actual`,
  `verdict` (`ok`, `faster`, `slower`, `higher`, `lower`; tolerancja 3 s/km i 2 bpm),
  `steps_done`/`steps_planned`, a przy tętnie też `pace_s_per_km`. Cel nie zmienia `status`.

`DELETE /scheduled/{id}` zwraca wpis ze statusem `deleting` albo `deleted` (`404` dla cudzego).
Po usunięciu ostatniego wpisu danego treningu serwer usuwa też trening „CG …” z biblioteki Garmina
(tylko obiekty utworzone przez CG-connector).

### Strefy tętna (`/hr-zones`)

Strefy żyją w Garmin Connect (stamtąd bierze je zegarek). Serwer trzyma kopię (`hr_zones`), odświeżaną przy każdym syncu i po każdej zmianie.

| Endpoint | Co robi |
|---|---|
| `GET /hr-zones` | kopia z ostatniego syncu/zmiany, bez zapytania do Garmina |
| `POST /hr-zones/refresh` | pobiera strefy z Garmina teraz (gdy kopia ma < 1 min, zwraca kopię) |
| `PUT /hr-zones/{sport}` `{floors: [5 × bpm], max_hr}` | zmienia strefy jednego sportu w Garmin Connect; 422 przy złych wartościach |

Odpowiedź (zawsze HTTP 200 poza 401/422): `zones` = lista `{sport, method, max_hr, resting_hr, lthr, floors}` (`DEFAULT` = wszystkie sporty, potem np. `RUNNING`, `CYCLING`; `floors` = dolne granice stref 1–5, strefa 5 kończy się na `max_hr`), `fetched_at`, `done`, `reason` (`no_garmin`, `needs_login`, `rate_limited` + `retry_at`, `busy` = trwa sync, `unknown_sport`, `failed`) i `mismatch` (Garmin zapisał inne wartości niż wysłane; `zones` pokazuje stan z Garmina).

Zmiana trwa kilka sekund: pod blokadą syncu serwer wznawia sesję Garmina, czyta strefy, podmienia w obiekcie danego sportu `zone1Floor`…`zone5Floor` i `maxHeartRateUsed` (reszta pól, np. `trainingMethod`, bez zmian), wysyła `PUT /biometric-service/heartRateZones/` i czyta strefy ponownie. Wartości: liczby całkowite 30–250 bpm, rosnące, `max_hr` powyżej dolnej granicy strefy 5.

### Konfiguracja z aplikacji (zaproszenie, Garmin, Claude)

Osoba konfiguruje wszystko sama w aplikacji; Tomek tylko wysyła kod zaproszenia (`cg-server invite --name <nazwa>`).

| Endpoint | Auth | Co robi |
|---|---|---|
| `POST /invite/redeem` `{code}` | brak | jednorazowy kod `cgi_…` (ważny 7 dni) → `{user, app_token, login_key}`; 404 = zły/zużyty/wygasły |
| `GET /garmin/login-key` | token | klucz publiczny RSA (`RSA-OAEP-256`, MGF1 SHA-256, Base64 DER SPKI) + `fingerprint` |
| `POST /garmin/login` `{email, password_encrypted}` | token | hasło zaszyfrowane kluczem z `login_key`; odpowiedź `status` |
| `POST /garmin/mfa` `{code}` | token | drugi krok, gdy `status = needs_mfa` (stan ważny 10 min, jedna próba) |
| `POST /claude-code` | token | nowy kod CG `cgc_…`; unieważnia stary i rozłącza dotychczasowe połączenia Claude |

`status` (zawsze HTTP 200): `ok` (tokeny zapisane, `sync_started` = pierwsze pobranie ruszyło), `needs_mfa`, `bad_credentials`, `mfa_expired`, `rate_limited` (Garmin 429, pauza 24 h, `retry_at`), `too_many_attempts` (2 nieudane próby na godzinę, `retry_at`), `key_changed` (pobierz klucz ponownie). Hasło nie jest zapisywane ani logowane; klucz prywatny leży w `data/app-login-key.pem`, zaszyfrowany `CG_ENCRYPTION_KEY`. Szyfrowanie hasła w aplikacji chroni je przed tunelem (ngrok widzi ruch w jawnej postaci).

## Rozbieżności z propozycją z `android/README.md`

| Propozycja aplikacji | Stan w API | Powód / co zrobić w aplikacji |
|---|---|---|
| `/me`: `user_id` | brak | wewnętrzny identyfikator nie jest potrzebny aplikacji; użytkownika wyznacza token |
| `/me`: `watch_model` | brak | serwer nie pobiera listy urządzeń z Garmina (dane urządzeń są celowo odrzucane przy syncu) |
| `/me`: `display_name` | jest, równe `name` | nazwa użytkownika z `cg-server user-add` |
| `/me`: tylko `last_sync_at` | dodatkowo `garmin_status`, `last_sync_attempt_at`, `last_sync_status`, `latest_activity_date` | ekran Status może pokazać przyczynę braku danych |
| `/activities`: `from` i `to` wymagane | opcjonalne | domyślnie ostatnie 365 dni do dziś |
| `/activities`: filtr typu po stronie klienta | dodatkowo `?type=` i `?limit=` | |
| Pytanie 1: paginacja przy 365 dniach | `limit` (domyślnie i maks. 2000) + `has_more` | rok to typowo kilkaset aktywności, więc w praktyce jedno zapytanie |
| Pytanie 2: aktywności usunięte w Garmin Connect | nieobsługiwane w v1.0 | sync nie usuwa aktywności; ewentualne `deleted_ids` / `updated_since` później (issue `api-change`) |
| Pytanie 3: `GET /activities/{id}` | jest już teraz | |
| `start_time` w czasie lokalnym zegarka | w strefie Europe/Warsaw | czas przeliczony z UTC; dla aktywności z innej strefy godzina różni się od tej na zegarku |
| `duration_sec` wymagane | zawsze liczba całkowita | `0`, jeśli Garmin nie podał czasu |
| `avg_hr`, `max_hr`, `avg_power_w`, `avg_cadence_spm` int | int (zaokrąglone) | zgodnie z propozycją |
| dodatkowe pola | `type_key`, `moving_duration_sec`, `avg_speed_mps`, `pace_min_per_km`, efekty treningowe, `training_load` | klient może je ignorować |

## Narzędzia MCP (`/mcp`, claude.ai)

Użytkownik zawsze z tokenu OAuth, nigdy z argumentu. Odpowiedzi to zwięzły JSON (bez `null`, tylko jako tekst, bez dublującego `structuredContent`),
jednostki km, min/km (`"5:00"`), bpm, czasy lokalne Europe/Warsaw (`"2026-11-17 07:30"`). Gdy brak
danych w zakresie, sync jest starszy niż 24 h, nigdy się nie odbył albo trzeba ponownie zalogować
Garmina, odpowiedź ma krótkie pole `note`.

| Narzędzie | Argumenty | Domyślnie |
|---|---|---|
| `get_profile` | | |
| `list_activities` | `from_date?`, `to_date?`, `type?`, `limit?` (1–50) | ostatnie 30 dni, 20 aktywności (`more: true`, gdy jest więcej); maks. 2 lata |
| `get_activity` | `activity_id` (ID z `list_activities`) | do 30 okrążeń, minuty w strefach HR, serie siłowe jako `"5x80kg"` |
| `get_vo2max_trend` | `from_date?`, `to_date?` | ostatnie 180 dni, bieg; tylko zmiany wartości, przy >60 punktach tygodniowo/miesięcznie; maks. 2 lata |
| `get_training_summary` | `period` (`week`/`month`), `from_date?`, `to_date?` | 8 tygodni / 6 miesięcy; pełne okresy; maks. 26 tygodni / 24 miesiące |
| `create_workout` | `definition` (jak w REST, przykład w opisie narzędzia) | zwraca `id` i `preview`; nic nie idzie jeszcze do Garmina |
| `schedule_workout` | `workout_id`, `date` | próba wysyłki od razu; zwraca `status`, `error?`, `note` |
| `list_scheduled_workouts` | `from_date?`, `to_date?` | od dziś, 30 dni; maks. 366 dni |
| `delete_scheduled_workout` | `scheduled_id` | tylko treningi CG-connector, na wyraźne polecenie |
| `get_hr_zones` | | kopia stref z ostatniego syncu: `sport`, `method`, `max`, `rest`, `lthr`, `floors` |
| `set_hr_zones` | `sport`, `floors` (5 × bpm), `max_hr` | zmienia strefy w Garmin Connect; `destructive_hint`, więc Claude najpierw potwierdza |

Daty jak w REST: 2000-01-01 … dziś + 1 rok, inaczej czytelny błąd narzędzia.
Argumenty nazywają się `from_date`/`to_date`, bo `from` jest słowem kluczowym Pythona.
Cztery narzędzia treningowe razem opisują się w < 2 kB (test `test_workout_tools_fit_in_2_kb`).
Lista 20 aktywności mieści się w ok. 3–4 kB JSON (test `test_list_of_20_activities_is_small`).
