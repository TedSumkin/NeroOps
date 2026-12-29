# Вступление
То, что в планах негенерил кодекс, логически несвязно между собой.
Поэтому здесь будет минимальная схема того, что должно быть в health_analytics и связанных файлах.
Файл существенно основывается на CONTRACTS.md



# Health Analytics

```python
def count_symptom_free_days(
    entry_list: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> int:
    ...
```


Недельная частота

```python
def symptom_frequency(
    entries: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> dict[str, float]:
    ...
```

Частота использует подсчёт эпизодов и нормализацию на семь дней:
```python
def symptom_count(
  entries: Sequence[Entry], 
  from_date: date, 
  to_date: date,
  local_tz: timezone | ZoneInfo | str = "Europe/Moscow") -> dict[str, int]:
  ...

def _symptom_count_to_frequencies(symptom_counts: dict[str, int], num_days: int) -> dict[str, float]:
    ...
```

`symptom_frequency` вызывает обе функции. Тесты отдельно проверяют абсолютные
числа, нормализацию по длительности периода и точность дробных значений.

`count_state_statistics` рассчитывает среднее, стандартное отклонение, минимум
и максимум по оценкам из дневника.

```python
def count_state_statistics(
  entries: Sequence[Entry],
  from_date: date,
  to_date: date,
  local_tz: timezone | ZoneInfo | str = "Europe/Moscow"
) -> dict[str, dict[str, float | None]]:
  ...
```

`count_state_statistics` должна:
0. Быть детерминированы
1. Не выполнять I/O 
2. Не изменять аргументы 
3. Возвращать новые объекты 
4. Не округлять внутренние вычисления без прямого указания на это.


1. Column1. Игнорировать всё, что не является `EntryType.walk`, `EntryType.feeding`, `EntryType.wellbeing`, `EntryType.training`.
2. Игнорить entries вне диапазона [from_date, to_date] (включительно).
3. корректно обрабатывать несколько entries in a day.
4. Не округлять статистики.
5. Корректно обрабатывать datetimes с учетом часовых поясов (сделать один спорный datetime)

## Метрики и отчёты

`build_health_period_metrics` строит метрики периода по HA-003.
`compare_health_periods` рассчитывает изменения по HA-004, а
`find_food_symptom_associations` ищет ассоциации по HA-005. FastAPI передаёт
результаты в PWA через `/api/v1/reports/health`. Порядок интеграции и формат
ответа описаны в [CONTRACTS.md](CONTRACTS.md).
