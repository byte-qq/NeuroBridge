# NeuroBridge Agent CLI

Запускай из корня проекта через Node.js 18 или новее. По умолчанию CLI подключается к `127.0.0.1:25566`. Адрес и порт можно задать переменными `NEUROBRIDGE_HOST` и `NEUROBRIDGE_PORT`.

```powershell
node scripts/agent/mcp.cjs health --fields version,inWorld,chat.newCount
node scripts/agent/mcp.cjs list --pretty
node scripts/agent/mcp.cjs call storage action=find item=minecraft:raw_iron
node scripts/agent/mcp.cjs find minecraft:raw_iron minecraft:coal
node scripts/agent/mcp.cjs call procedure/smeltIron --file advance.json
node scripts/agent/mcp.cjs run open_station.js x=10 y=64 z=20
```

`shot` сохраняет кадр локально. В PowerShell используй `node scripts/agent/mcp.cjs shot frame.png maxWidth=480 grid=false` и при необходимости добавь `'lookAt=[10,64,-5]'`. Также работают позиционные параметры `480 false image`, один JSON-объект или `--file args.json`. Допустимы `width` и `height` как сокращения для `maxWidth` и `maxHeight`.

Команды и алиасы совпадают с CLI из `neurobridge-play`. `call` принимает `key=value`, JSON-объект или `--file args.json`. `run` и `run-async` передают аргументы в переменной `ARGS`. Они ищут шаблон по переданному пути, рядом с CLI и в `NEUROBRIDGE_SCRIPT_DIR`. Если переменная не задана, последний поиск идёт в установленном скилле `neurobridge-play`. Свои аргументы с префиксом `--` после команды можно передать после разделителя `--`.

По умолчанию каждое значение печатается как компактная строка JSON. `--pretty` добавляет отступы. `--fields a,b.c` оставляет только указанные разделённые запятыми пути и использует их как ключи результата, например `{"a":1,"b.c":2}`. Отсутствующие пути пропускаются. `--quiet` скрывает успешный результат, включая подтверждение сохранения скриншота. Ошибки сохраняют полные поля и дают код завершения 1.

## Игровые процедуры

Команды `play`, `wait`, `observe` описаны в [руководстве по игровым процедурам](gameplay.md). Используй `play` для одного проверяемого этапа. Таймаут CLI завершает наблюдение, поэтому сначала проверь тот же запуск по `startedAtMs`.

## Краткий вывод

В beta.5 `start` заменяет отдельные health, lib list и начальный список точек. `help topics` выводит разделы, `help route` открывает один раздел, `api refillSlot` выдаёт сигнатуру без подключения. Для памяти используй один источник ответа, например structuredContent.result. Не печатай одновременно content и structuredContent.

Слоты GUI идут как [slot,id,count,extra?]. Сохраняются пустые слоты и индексы. В extra остаются active=false и дополнительные свойства. Для кликов по координатам запрашивай `--full`. Простые записи inventory идут как [id,count]. Позиция округляется до сотых, если это не меняет блок. JSON в lastResult декодируется при отсутствии усечения. Прямой eval и исходники библиотеки сохраняют формат. `list` показывает имена, `list script/watch,inv/craftRecipe` запрашивает у моста только нужные схемы. `list --full` возвращает весь каталог.

По умолчанию CLI сокращает объёмные поля в выводе обычных команд, `--until` и `batch`. Для списков блоков, сущностей и других наблюдений CLI оставляет первые пять записей, для журналов — последние три. Записи со счётчиками и диагностикой сохраняются сверх этого лимита. Длинный текст результата скрипта показывается с начала, а `liveLogs` — с конца. `list --brief` оставляет имена и описания инструментов и убирает схемы аргументов.

Ключ `_brief.omitted` показывает, какие поля сократил CLI и сколько элементов или символов он вывел. Пути начинаются с `/`. Для сокращённого массива или строки верхнего уровня данные возвращаются в `value`. Исходные причины, счётчики, курсоры и серверные признаки усечения сохраняются. Для точной диагностики используй `--full`, а `--fields` выводит выбранные поля целиком.

```powershell
node scripts/agent/mcp.cjs snap --brief
node scripts/agent/mcp.cjs --brief call script/status
node scripts/agent/mcp.cjs call script/status fullResult=true --fields lastResult
'{"tool":"world/snapshot"}' | node scripts/agent/mcp.cjs batch --brief
```

## Ожидание с общим дедлайном

```powershell
node scripts/agent/mcp.cjs --until 90 call script/watch timeoutSeconds=15 --fields event,lastResult,telemetry.warningCursor
node scripts/agent/mcp.cjs --until 90 call player/fish action=watch runId=9b3514c1-8c43-42ce-a54c-3a93d6022f86
node scripts/agent/mcp.cjs --until 180 call procedure/smeltIron action=advance runId=9b3514c1-8c43-42ce-a54c-3a93d6022f86
```

`play` и `run-async --until` ждут результат в одном запуске CLI и возвращают `state` с позицией, здоровьем и дыханием. Если ожидание прервано, CLI запрашивает отмену по подтверждённому `startedAtMs`. Сверь `abortRequested` и фактическую остановку. Отдельный `call script/watch` только наблюдает.

`--until` принимает от 1 до 1800 целых секунд. CLI открывает одно TCP-соединение и печатает итоговый ответ. Каждый вызов ждёт до 15 секунд по умолчанию. Можно задать `timeoutSeconds` для скрипта или `waitSeconds` для рыбалки и плавки. CLI сокращает последний интервал под оставшееся время и завершает ожидание с `reason: "deadline"`, когда времени на ещё один вызов недостаточно. Для рыбалки и плавки нужен запас хотя бы на одну секунду серверного ожидания и получение ответа.

- Скрипт. CLI запоминает `startedAtMs` и передаёт `telemetry.warningCursor` в следующий запрос как `warningAfter`. Чтобы привязаться к заранее известному запуску, передай `--script-started-at <startedAtMs>`. По умолчанию включены компактная телеметрия и остановка ожидания при уроне. Новый запуск, предупреждение, урон, застревание или ошибка завершают ожидание.
- Рыбалка. CLI ждёт только указанный `runId`. Новое ожидание выполняется, пока этот запуск остаётся активным и возвращает `wait_timeout`.
- Плавка. CLI продолжает существующий `runId`, когда сервер возвращает подтверждённый промежуточный прогресс (`ready`) или печь ещё работает (`waiting`). Смена запуска, регресс счётчиков, `blocked`, `needs_check` или ошибка завершают вызов. При обрыве запроса вернётся `unconfirmed_advance`. Сверь состояние этого UUID через `action=status`, а при незавершённом переносе используй `action=reconcile` перед новым `advance`.

Дедлайн и Ctrl+C завершают CLI. Уже начатый скрипт, рыбалка или серверный шаг могут продолжаться, поэтому после прерывания сверь фактическое состояние перед следующим действием.

## Курсоры между запусками

Укажи свою папку через `--cursors`. CLI сохраняет позицию после успешного ответа. У каждого адреса и порта свои файлы, а `status` и `health` делят курсор сводки чата. У `chat/read` отдельный курсор истории, поэтому просмотр сводки не пропускает сообщения в истории.

```powershell
node scripts/agent/mcp.cjs --cursors ./nb-cursors status
node scripts/agent/mcp.cjs --cursors ./nb-cursors call chat/read
node scripts/agent/mcp.cjs --cursors ./nb-cursors call script/status --fields startedAtMs,telemetry.warningCursor
node scripts/agent/mcp.cjs --cursors ./nb-cursors --script-started-at 1785620562000 --until 90 call script/watch
```

Первый `chat/read` без курсора возвращает последние сообщения. Дальше CLI отправляет сохранённый `nextAfterId` и читает новые страницы. Проверяй в ответе `hasMore` и `gap`. Явные аргументы `afterId` или `chatAfterId` имеют приоритет и оставляют сохранённую позицию истории или сводки прежней. Если используешь серверную проекцию `fields=…` для `status`, включи `chat`, чтобы ответ содержал следующий курсор сводки.

Для предупреждений CLI сохраняет `telemetry.warningCursor` отдельно для каждого `startedAtMs`. Передай фактический `startedAtMs` через `--script-started-at`, чтобы следующий `script/status` или `script/watch` подставил курсор этого запуска. Явный `warningAfter` имеет приоритет. Если нужен независимый поток чтения, укажи другую папку курсоров.

## Несколько вызовов в одном соединении

```powershell
@"
{"id":"health","tool":"health"}
{"id":"chat","tool":"chat/read","args":{"limit":5}}
"@ | node scripts/agent/mcp.cjs --cursors ./nb-cursors batch
```

`batch` читает по одному объекту JSON из каждой строки stdin и отправляет вызовы по порядку в одном TCP-соединении. В каждой строке передай `tool`, при необходимости `args` и `id`. Для `script/status` и `script/watch` можно задать `scriptStartedAt` в объекте запроса. CLI печатает по строке JSON с `line`, `id` (если задан), `ok` и `result` или `error`. `--fields` и `--quiet` работают для успешных ответов.

Первая ошибка останавливает пакет. Если соединение оборвалось после отправки запроса, сверь состояние игры перед повтором. Открытый stdin позволяет добавлять запросы по мере работы. Конец входного потока завершает сессию после обработки очереди.

```powershell
node --test scripts/agent/mcp.test.cjs
```
