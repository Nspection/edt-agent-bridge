# Правила проверок EDT через MCP

Откройте контракт операции `edt_check` через `edt.help`. Все действия принимают имя открытого проекта EDT в поле `project`. Определения правил хранятся в рабочей области EDT (`<workspace>/.metadata/.plugins/com.codepilot1c.core/dynamic-checks.json`), параметры, уровень и флаг включения принадлежат активному профилю настроек конкретного проекта (`<project>/.settings/<profile>.cset`).

Правило — это данные, а не код Agent Bridge. Добавление новой логики проверки не требует правки исходников Bridge, пересборки и нового релиза: достаточно передать исходник через MCP и перезапустить EDT.

## Виды правил

| `kind` | Что задаёт | Компиляция |
|---|---|---|
| `java_source` | `target` и `source`; логика выполняется в EDT | при старте EDT и при каждом изменении |
| `metadata_name_prefix` | `object_type` (12 верхнеуровневых типов) и `value`; имя объекта начинается с `value` | встроенная, без компиляции |
| `bsl_method_call` | `value`; имя вызванного метода совпадает без учёта регистра | встроенная, без компиляции |

Два встроенных вида сохранены без изменений: определения, созданные предыдущими версиями Bridge, читаются и работают так же. Поле `severity` (`BLOCKER`, `CRITICAL`, `MAJOR`, `MINOR`, `TRIVIAL`, по умолчанию `MINOR`) и `issue_type` (по умолчанию `CODE_STYLE`) задают объявленные значения по умолчанию; проект переопределяет их через `rule_settings`.

## Универсальное правило

```json
{"action":"rule_create","project":"Demo","code":"custom.labels","description":"Необъявленные метки BSL","message":"Метка не объявлена в модуле","kind":"java_source","target":"bsl:Module","severity":"MAJOR","source":"package bridge.dynamic.checks;\n...полный исходник..."}
```

`target` выбирает объекты EDT, которые посещает проверка:

* `bsl:<EClass>` — узлы BSL-модели; `bsl:Module` вызывается для каждого модуля, `bsl:Invocation` — для каждого вызова, `bsl:Method`, `bsl:Label`, `bsl:Statement` и другие EClass пакета `com._1c.g5.v8.dt.bsl.model`;
* `metadata:<EClass>` — верхнеуровневые объекты метаданных; `metadata:Catalog`, `metadata:DataProcessor`, `metadata:Document`, `metadata:CommonModule` и другие EClass пакета `com._1c.g5.v8.dt.metadata.mdclass`.

Неизвестный EClass в `target` — ошибка правила с понятным текстом, остальные правила продолжают работать.

### Контракт SPI (версия 1)

Исходник компилируется против пакета `com.codepilot1c.core.edt.development.dynamic.spi`:

* `CheckLogic` — `spiVersion()`, `parameters()`, `evaluate(CheckContext, ResultSink)`;
* `CheckContext` — `ruleCode()`, `object()` (текущий объект EDT как `org.eclipse.emf.ecore.EObject`), `parameters()`, `parameter(name)`, `isCancelled()`, `types(expression)` (вычисленные типы BSL через `TypesComputer`, пустой список при недоступности);
* `ResultSink` — `addIssue(message)` и `addIssue(message, anchor)`; замечание попадает в панель проблем EDT как обычная проверка;
* `CheckParameter(name, description, defaultValue)` — строковый параметр, который появляется в настройках проверки EDT.

Обязательные соглашения об исходнике: ровно один пакет `bridge.dynamic.checks`, публичный класс `Logic`, публичный конструктор без аргументов. Проверки версии SPI: если класс заявляет другую версию, правило получает статус `error` с объяснением, а не `AbstractMethodError` в рантайме.

Доступ к модели EDT полный: исходник компилируется против тех же бандлов, что загружает сама EDT, поэтому разрешены любые публичные API из `bundles.info` — AST BSL (`com._1c.g5.v8.dt.bsl.model`), вычисленные типы (`bsl.resource.TypesComputer`), модель запросов (`com._1c.g5.v8.dt.ql.model`), метаданные (`metadata.mdclass`), EMF (`org.eclipse.emf.ecore`), а также собственный SPI Bridge.

Пример (сокращённо): перебор меток модуля и замечание для `Перейти` без объявленной метки.

```java
package bridge.dynamic.checks;

import java.util.*;
import org.eclipse.emf.ecore.*;
import org.eclipse.emf.ecore.util.EcoreUtil;
import com._1c.g5.v8.dt.bsl.model.*;
import com.codepilot1c.core.edt.development.dynamic.spi.*;

public final class Logic implements CheckLogic {
    public void evaluate(CheckContext context, ResultSink sink) {
        if (!(context.object() instanceof Module module)) return;
        Set<String> declared = new HashSet<>();
        for (var it = EcoreUtil.getAllContents(module, true); it.hasNext();) {
            if (it.next() instanceof LabeledStatement labeled)
                for (Label label : labeled.getLabels()) declared.add(label.getName());
        }
        for (var it = EcoreUtil.getAllContents(module, true); it.hasNext();) {
            EObject node = it.next();
            if (node instanceof GotoStatement goTo) {
                Label target = goTo.getLabel();
                String name = target == null || target.eIsProxy() ? null : target.getName();
                if (name == null || !declared.contains(name)) sink.addIssue("Метка не объявлена: " + name, goTo);
            }
        }
    }
}
```

### Компиляция и хранение

* Исходник хранится в определении правила в рабочей области EDT, рядом с ним — `code`, `description`, `message`, `severity`, `target`; в проект ничего не пишется.
* Компиляция: системный `javax.tools.JavaCompiler` (`jdk.compiler`), режим `--release 17`, результат — в памяти. Классы EDT не входят в `java.class.path`, поэтому путь классов берётся из установки EDT (`configuration/org.eclipse.equinox.simpleconfigurator/bundles.info`) плюс сам бандл Bridge. Если `jdk.compiler` отсутствует, используется batch-компилятор ECJ из поставки EDT; выбор можно зафиксировать диагностическим свойством `-Dcodepilot.dynamic.checks.compiler=javac|ecj`, фактический компилятор виден в `rule_status.compiler`.
* Относительные записи `bundles.info` разрешаются от каталога **установки** EDT, как это делает Equinox, а не от каталога `configuration`: установки 1C содержат только относительные location вида `../../../../../../../.p2/pool/plugins/bcpg_1.77.0.jar`. Поддерживаются относительные пути, `reference:file:...`, относительные `file:...`, абсолютные `file:` URI и абсолютные пути.
* Каталог установки определяется по первому источнику, который реально разрешает записи дескриптора: framework-свойство `osgi.install.area`, затем `Platform.getInstallLocation()`, затем расположение launcher-jar (`<install>/plugins/org.eclipse.equinox.launcher_*.jar`), затем родитель каталога `configuration`. Победивший каталог, его источник, число записей и число неразрешённых записей видны в `rule_status.classpath` (`install`, `install_source`, `entries`, `unresolved`). Поле `problem` появляется при наличии диагностики classpath. При полностью разрешённом дескрипторе (`unresolved=0`) оно отсутствует. Если ни один источник не разрешает записи, компиляция правила отклоняется с этой диагностикой. Частично неразрешённый дескриптор (на штатной установке 8 записей из 1328) не блокирует компиляцию: он виден как `problem`/`unresolved`, потому что такие записи относятся к необязательным бандлам и запрет сломал бы рабочие установки.
* Каждое правило загружается в отдельном `ClassLoader` с родителем — загрузчиком плагина Bridge, поэтому статическое состояние правил не смешивается, а классы SPI общие.
* Компиляция одного правила занимает несколько секунд (широкий classpath EDT); при старте EDT правила компилируются по одному, ошибка одного не мешает остальным.

## Изоляция ошибок

Разбор файла, компиляция, конструирование, регистрация и исполнение каждого правила обёрнуты в отдельный `try/catch`:

* несовместимое или сломанное определение получает `rule_status.status=error` с текстом компилятора (`reason`), при этом само определение остаётся в файле и не теряется;
* остальные правила остаются `applied`, каталог и действия `rule_*` продолжают работать;
* ошибка времени исполнения (`evaluate`) логируется один раз на правило, замечания этого правила прекращаются, EDT и другие проверки не затрагиваются.

Это поведение отличается от прежнего: раньше одно несовместимое определение отключало все динамические проверки и все действия управления.

## Управление

| Действие | Обязательные поля | Результат |
|---|---|---|
| `rule_create` | `project`, `code`, `description`, `message`, `kind` и поля вида | `restart_required` или ошибка. Исходник компилируется до сохранения |
| `rule_update` | `project`, `code`, `contributor_id` и изменяемые поля | компилирует и сохраняет изменённое правило, возвращает `restart_required` |
| `rule_delete` | `project`, `code`, `contributor_id` | удаляет определение вместе с исходником и возвращает `restart_required`: исполняющие проверки проекта перестают использовать удалённую проверку после перезапуска EDT |
| `rule_status` | `project`, `code`, `contributor_id` | определение без исходника, `status`, `reason`, `registered`, `project_applicable`, `source_sha256`, `source_chars`, `compiler`, `spi_version`, `load_problems` при проблемах чтения файла; `include_source=true` дополнительно возвращает исходник |
| `rule_settings` | `project`, `code`, `contributor_id`, `enabled`/`severity`/`parameters` | применяет настройки проекта и возвращает прочитанные значения |
| `catalog` | `project`, `offset`, `limit` | зарегистрированные проверки EDT, включая динамические |

Исходник не попадает в ответ `rule_status` без `include_source=true`: в `definition` остаются только метаданные правила, а для идентификации версии логики служит `source_sha256`.

Если файл определений не удалось прочитать полностью, Bridge один раз за сеанс сохраняет его копию `dynamic-checks.json.corrupt-<время>` перед следующей записью, возвращает путь в `state_backup` **только в ответе `rule_create`, `rule_update` или `rule_delete`, если эта операция создала копию**, и очищает `load_problems`/`state_backup` после успешной записи. Копии предыдущих сеансов удаляются при старте EDT; нечитаемое определение попадает одной записью в лог EDT с кодом и причиной.

Статусы: `applied` — определение сохранено, проверка зарегистрирована и применима к проекту; `restart_required` — определение сохранено, EDT применит его к проекту после перезапуска; `error` — определение сохранено, но не компилируется или не регистрируется (см. `reason`); `absent` — определения нет.

```json
{"action":"rule_settings","project":"Demo","code":"custom.callparams","contributor_id":"com.codepilot1c.core","severity":"MAJOR","parameters":{"maxExtra":"1"}}
```

До перезапуска EDT может выполнять предыдущую версию правила. Последовательные `rule_update` проверяют и сохраняют последнюю версию. После `rule_delete` сочетание `status=absent` и `registered=true` означает, что определение и исходник удалены, а проверка ещё выполняется до перезапуска. Если создать правило с тем же кодом, Bridge сохранит новое определение и вернёт `restart_required`. Новое правило может сразу появиться в каталоге и настройках второго проекта. Даже при `registered=true` и `project_applicable=true` дождитесь перезапуска EDT и проверьте `rule_status` перед проверкой исполнения.

## Обновление EDT и Bridge

* Определения и настройки лежат вне бандла Bridge, поэтому обновление Bridge их не затрагивает.
* При обновлении EDT, которое ломает API, затронутое правило получает `error` с диагностикой компилятора, а его исходник сохраняется — правило можно исправить через `rule_update`.
* Старый Bridge, который не знает `kind=java_source`, видит неизвестное правило и (после исправления изоляции в этой версии) не теряет файл; возврат на предыдущую версию Bridge не удаляет определения, но такие правила не исполняются до обновления Bridge или удаления правила.

## Ограничения

* Логика исполняется в JVM EDT с правами пользователя: изоляция ошибок не является песочницей безопасности. Создавать правила должен только доверенный пользователь.
* Параметры проверки — строки (`String`), типы и значения разбирает сама проверка.
* SPI версии 1 даёт объект проверки, параметры, вычисленные типы и полный доступ к публичным API EDT; отдельных фасадов для ссылок и параметров конфигурации пока нет — они доступны напрямую через API EDT.
* Компиляция выполняется синхронно при регистрации правила (несколько секунд на правило, замеры: 9–10 с на `rule_create`, +16 с к старту EDT с двумя правилами). Кэш рабочей области хранит байткод скомпилированных классов и индексирует его по `source_sha256`, версии SPI и компилятору, поэтому повторный старт берёт готовые классы (`rule_status.compile.cache=hit`) и не платит за компиляцию снова.
* Фоновая компиляция с состоянием `compiling` не реализована: регистрация проверки EDT требует готового `CheckInfo`, поэтому асинхронная подмена потребовала бы перерегистрации проверки после компиляции. Каждое обновление правила создаёт новый загрузчик классов (`rule_status.compile.loaders_created`), а прежние экземпляры проверок удерживаются исполняющими механизмами EDT до перезапуска — частое обновление правил в одном сеансе увеличивает metaspace, поэтому пачку правок лучше завершать перезапуском.
* Если правило становится недоступным (например, перестало компилироваться), EDT удаляет его настройки из активного профиля проекта: после восстановления логики `severity` и `parameters` нужно применить повторно через `rule_settings`.
* Общий адаптер Bridge ProjectMarkers читает замечания из рантайм-хранилища EDT через IMarkerManager (`IMarkerManager.markers(MarkerFilter.createProjectFilter(project))`), поэтому `edt_check action=changes|baseline|details`, `edt_get_problem_summary`, `edt_change_set` и MCP-ресурс диагностики видят те же замечания, что и `get_diagnostics`; `findMarkers` используется только как резервный путь вне OSGi. Уровень отображается одинаково с UI-коллектором, исходный уровень DT отдаётся в `native_severity`, источник строки — в `source` (`marker_manager` или `find_markers`).
* Bridge не запускает исполнение проверок: маркеры появляются в обычном цикле сборки/валидации проекта. На стенде EDT 2026.1.2 динамические проверки Bridge (`java_source` и встроенные виды) не дали собственных маркеров, хотя штатные проверки EDT на том же модуле дали (`SU18`, `SU247`, `SU278`); на стенде EDT 2026.1.3 в `edt_check changes/details` зафиксированы маркеры `SU208`, `SU210` и `SU212` для `java_source`, а в предыдущем прогоне на этой версии — `SU209` для встроенного правила. Исполнение динамических проверок требует приёмки на конкретной сборке EDT.
* `rule_settings` применяет весь профиль настроек проекта: настройки правила, которое в этот момент недоступно (например, перестало компилироваться), могут быть сброшены EDT к значениям по умолчанию. После восстановления логики примените `severity`/`parameters` повторно.

## Точный диапазон в модуле BSL

Для проверки всего модуля укажите ''`bsl:Module`function raw() { [native code] }''.

## Замечания на точном диапазоне BSL

Для проверки `AB-trailing-whitespace` используйте [исходник Logic.java](examples/AB-trailing-whitespace/Logic.java) целиком как `source` в `edt_check` с `action=rule_create`, `kind=java_source`, `target=bsl:Module`, `severity=MINOR`, `issue_type=CODE_STYLE`, кодом, описанием и сообщением. Проверьте `rule_status` и профиль в свойствах проекта → V8 → Валидация → EDT Agent Bridge. Категория использует поставщика CP, сами проверки сохраняют поставщика com.codepilot1c.core.

`context.sourceText()` читает текст текущего разбора с комментариями, пробелами и исходными переносами. В `sink.addIssue(message, offset, length)` передайте абсолютную позицию с нуля и положительную длину в единицах UTF-16, как у Java String. Не нормализуйте CRLF перед вычислением позиций. Указывайте диапазон внутри модуля. Прежние варианты с объектом или одним сообщением остаются доступны.

Пример отмечает только конечные пробелы и табуляцию в коде и комментариях. Он пропускает пустые строки и пробелы в многострочных литералах.
