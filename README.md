# Ekran na tablety

Aplikacja na telefon (Android 10 lub nowszy, pisana pod Samsung A56) z dwiema niezależnymi
funkcjami dla tabletów z kioskami w tej samej sieci Wi-Fi, także w hotspocie telefonu:

1. udostępnia obraz ekranu telefonu; dźwięk zostaje w telefonie, np. na głośniku Bluetooth,
2. jest zastępczym serwerem gier sieciowych, gdy nie ma Home Assistant.

## Obraz

- MediaProjection rysuje wprost na wejście sprzętowego kodera H.264 (profil Baseline, żeby
  odtworzyły go stare tablety). Opis strumienia: `ScreenService.java`.
- Rozgłoszenie UDP co sekundę na port 47800: `{"app": "ekran", "name", "port": 8090, "codec": "h264"}`.
- Tablet (ekran „Odbiór obrazu”, `kiosk/screencast.py` w `ha_kiosk`) nasłuchuje tylko wtedy, gdy
  ten ekran jest otwarty; gdy rozgłoszenie nie dociera, próbuje bramy sieci (w hotspocie bramą
  jest telefon).
- Jakość: niska (960 px, 1,5 Mbit/s), średnia (1280 px, 3 Mbit/s), wysoka (1280 px, 5 Mbit/s).

## Serwer gier

- Ten sam protokół co Kiosk Center (`ha_kiosk_center`), ale tylko gry: UDP 47701 (odnajdywanie),
  TCP 47700 (dobieranie graczy, ruchy). Bez wiadomości głosowych i komunikatów.
- W odpowiedzi na odnajdywanie jest `"backup": true`: tablety wybierają Kiosk Center, gdy
  odpowiada, a z telefonu korzystają tylko bez niego.
- `GameLobby.java` to odpowiednik `center/games.py` - zmiany w jednym trzeba przenieść do drugiego.

## Budowanie

```
./build.sh     # w WSL, wynik: bin/ekran-na-tablety-<wersja>.apk (wersja na początku build.sh)
```

Bez Gradle: aapt2, javac, d8, zipalign i apksigner z Android SDK buildozera, podpis kluczem
kiosków (`~/.android/hakiosk-release.keystore`).

## Instalacja

Plik APK wysłać na telefon i zainstalować (zgoda na instalację z nieznanego źródła), albo
`adb install -r bin/ekran-na-tablety-<wersja>.apk`.
