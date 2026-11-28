# AutoKuźnia 1.2 (CreatorS) – Fabric 1.21.4

Kliknij przedmiot do kucia u kowala, a bot przejmie kontrolę.

Jak celuje:
1. Czeka na jeden pełny przelot wskaźnika (krawędź → krawędź) i z niego liczy dokładną prędkość.
2. W następnym przelocie wylicza moment przejścia przez środek z wielu próbek.
3. Wysyła spację z dokładnością do ~1 ms (nie co tick gry).
4. Po każdej rundzie sprawdza, gdzie wskaźnik stanął, i sam poprawia wyprzedzenie.
   Wynik kalibracji zapisuje się w config/autokuznia.properties.

- **K**: włącz/wyłącz
- `/kuznia hud`: podgląd (stan, odchylenie ostatniej rundy, wyprzedzenie)
- `/kuznia start`: ręcznie aktywuje bota na 60 s
- `/kuznia przelot false`: strzela już w pierwszym przelocie (szybciej, mniej celnie)
- `/kuznia kalibracja false`: wyłącza autokalibrację
- `/kuznia lead <ms>`: ręczne ustawienie kalibracji wyprzedzenia
