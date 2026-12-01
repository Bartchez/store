# Bartchez Store — Sklep APK na radio samochodowe

Aplikacja na radio z Androidem (Android 8.0+), która automatycznie skanuje wszystkie repozytoria na koncie **GitHub (`Bartchez`)**, wyszukuje wydania (GitHub Releases) z plikami `.apk` i pozwala je pobierać, instalować, aktualizować oraz uruchamiać jednym kliknięciem — bez noszenia pendrive'a.

## Jak to działa?

1. Po uruchomieniu aplikacja pobiera listę wszystkich repozytoriów z `https://github.com/Bartchez`.
2. Dla każdego repozytorium sprawdza najnowsze wydanie w zakładce **Releases** i szuka pliku `.apk`.
3. **Każde nowe repozytorium**, które utworzysz na GitHubie i w którym opublikujesz Release z plikiem `.apk` (np. przez GitHub Actions), pojawi się w aplikacji automatycznie po kliknięciu **Odśwież**.
4. Aplikacja rozpoznaje, które apki są już zainstalowane na radiu, wykrywa nowsze wersje (zarówno tagi `v1.0.1`, jak i nadpisywane wydania `latest`) i pozwala aktualizować nawet samą siebie.

## Pierwsza instalacja na radiu

1. Wypchnij ten projekt jako nowe repozytorium na swoje konto GitHub (np. `Bartchez/Bartchez_Store`).
2. GitHub Actions automatycznie zbuduje plik `Bartchez-Store-*.apk` i opublikuje go w zakładce **Releases**.
3. Pobierz plik `.apk` i zainstaluj go **jeden ostatni raz** na radiu z pendrive'a (lub przez przeglądarkę na radiu).
4. Przy pierwszej instalacji aplikacji ze sklepu Android poprosi o jednorazową zgodę **„Zezwalaj z tego źródła”** dla *Bartchez Store*.

## Ustawienia w aplikacji

- **Konto GitHub** — domyślnie `Bartchez`, można zmienić w dowolnym momencie.
- **GitHub Token (opcjonalnie)** — bez tokena GitHub pozwala na 60 zapytań API na godzinę dla publicznych repozytoriów. Jeśli dodasz *Personal Access Token*, limit wzrasta do 5000/godz. i sklep widzi również prywatne repozytoria.
- **Pokaż też repozytoria bez pliku .apk** — opcjonalny podgląd pozostałych repozytoriów na koncie.
