# Правила проверок EDT через MCP

Откройте контракт операции `edt_check` через `edt.help`. Все действия принимают имя открытого проекта EDT в поле `project`. Определения правил хранятся в рабочей области EDT. Параметры, уровень и флаг включения принадлежат активному профилю конкретного проекта.

Создание правила для справочников:

```json
{"action":"rule_create","project":"Demo","code":"custom.catalog.prefix","description":"Имена тестовых справочников","kind":"metadata_name_prefix","object_type":"Catalog","value":"Тест","message":"Проверьте имя тестового справочника"}
```

Для проверки вызовов в BSL используйте `kind="bsl_method_call"` и `value="Сообщить"`, опустив `object_type`. EDT сравнивает имя вызываемого метода без учёта регистра. Строковые литералы и комментарии не являются вызовами. Для имени объекта метаданных префикс учитывает регистр. Поддерживаются Catalog, Document, DataProcessor, Report, CommonModule, Enum, InformationRegister, AccumulationRegister, AccountingRegister, CalculationRegister, BusinessProcess и Task.

Создание, изменение определения и удаление возвращают `restart_required`. Действие `rule_status` показывает сохранённое определение, необходимость перезапуска и причину ошибки регистрации при конфликте кода. Перезапустите EDT, затем запросите `action="catalog"`; при необходимости переходите по `next_offset`. В каталоге поля `id` и `contributor_id` идентифицируют проверку. Передавайте их как `code` и `contributor_id`. В `rule_update` можно изменить описание, сообщение, вид условия и его значения. `rule_delete` удаляет только сохранённое правило Bridge.

```json
{"action":"rule_settings","project":"Demo","code":"custom.catalog.prefix","contributor_id":"com.codepilot1c.core","enabled":true,"severity":"MAJOR","parameters":{"value":"Черновик"}}
```

Для встроенных и подключённых проверок берите имена и типы параметров из каталога, значения передавайте строками. Ответ `applied` содержит прочитанные обратно настройки. EDT пересчитывает замечания асинхронно. Для просмотра используйте `get_diagnostics` в области проекта.
