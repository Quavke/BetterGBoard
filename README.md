# BetterGBoard

Автообновляемый источник патчей **Morphe Manager** поверх [`jasonwu1994/Gboard-patches`](https://github.com/jasonwu1994/Gboard-patches) с добавленным патчем **Yandex T9 Prediction** — офлайн C++ движком предикта, автозамены, свайп-ввода и `multi_autocc` (RU + EN без переключения раскладки) из Яндекс Клавиатуры + опциональным локальным нейрокорректором пунктуации и грамматики (`neurocorrect` на `llama.cpp` + GGUF 90M).

---

## Офлайн-загрузка на устройстве и `neurocorrect`

В репозитории и в собранном `.mpp` **нет** проприетарных бинарников `.so`, словарей или `.gguf` — всё скачивается один раз прямо на устройстве с зеркала [`huecoder/YuriKeyboard`](https://github.com/huecoder/YuriKeyboard/releases) и дальше работает **100% офлайн**:

