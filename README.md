# Graphify для PhpStorm

Плагин для PhpStorm 2026.3 проверяет состояние локального индекса Graphify. Окно Graphify показывает последний отчёт, журнал и причину устаревания индекса. Кнопка «Открыть граф» открывает существующую HTML-визуализацию.

Для проверки используется доверенный Git-проект с индексом в `.agents/graphify/`. Текущая сборка запускает системный Python 3 на macOS и читает состояние локально. При изменении состояния устаревшего индекса IDE показывает уведомление.

## Локальная сборка

```sh
export JAVA_HOME=/Applications/PhpStorm.app/Contents/jbr/Contents/Home
./gradlew buildPlugin
./gradlew runIde
python3 -m unittest discover -s engine
```

Путь к SDK можно переопределить через `-PphpStormPath=/path/to/PhpStorm.app`.
