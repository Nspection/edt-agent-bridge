# EDT Agent Bridge 1.4.0.20261208zecjfix1

Универсальный механизм динамических проверок EDT через MCP (issue #143): `rule_create` с `kind=java_source` сохраняет исходник Java и селектор `target` (`bsl:<EClass>` / `metadata:<EClass>`); Bridge компилирует его при старте EDT и при изменении, загружает в отдельный загрузчик и регистрирует штатным `ICheckRepository`. SPI v1: `CheckLogic`, `CheckContext`, `ResultSink`, `CheckParameter`. Новая логика проверки больше не требует правки и пересборки Agent Bridge; изменения применяются после перезапуска EDT.

Закрыты дефекты диагностики и состояния: `changes`, `details`, `get_problem_summary` и `change_set` читают замечания EDT 2026.1 через `IMarkerManager` (ранее `findMarkers` давал ложный «чистый» вердикт); `load_problems` и `state_backup` очищаются после успешной записи, копия `.corrupt-*` делается одна на сеанс; `rule_status.classpath` сообщает `unresolved` и `install_source`; выбор компилятора единый; скомпилированные классы кэшируются по `source_sha256`; `rule_delete` возвращает `restart_required`. ECJ-fallback читает исходники правил в UTF-8, поэтому кириллица в правилах больше не искажается.

Проверки: 1810 Java-тестов (7 стадий verification), 47 профильных тестов под Windows-1251, OSGi linkage и p2 verifyOnly. Сборка публикуется как `1.4.0.20261208zecjfix1`; обновление в EDT: https://nspection.github.io/edt-agent-bridge/ . Изменения: PR #146, GitHub Release `v1.4.0.20261208zecjfix1`.

Ограничения: живая проверка на опубликованной сборке и снимок панели Problems остаются открытыми пунктами; CI-гейт для PR — отдельная follow-up-задача; native host переиспользован (`1.4.0.20261125zzopenissues8`). Проверено на EDT 2026.1.3.
