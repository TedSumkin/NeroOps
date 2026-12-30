# NeroOps на VPS с HTTPS по IPv4

Телефон открывает `https://<IPv4>:8443/` через обычное подключение к интернету.
Для личного дневника Nginx проверяет отдельный логин и пароль на каждом
запросе. Все вошедшие получают полный доступ к дневнику. Доступные в офлайне
записи остаются в локальном хранилище телефона. Для входа на VPS с Mac настройте
[SSH по отдельному ключу с автоматическим откатом](SSH.md).

## Защита хранилища

Команды ниже описывают исходный режим владельца до переноса.
Для зашифрованного тома используйте [отдельную инструкцию](STORAGE.md).
После переключения запуск и обновления выполняйте через `neroops-vault.service`
с двумя файлами Compose. При перезагрузке закройте доступ к дневнику до
выполнения `python3 scripts/vps-vault.py unlock` на Маке. Команды управления
контейнером не передают ключ тома.

## Подготовка

1. Сверить доступ к консоли провайдера и SSH, проверить `ss -lntu`, `free -m`
   и `df -h /`. Для этой схемы нужен прямой публичный IPv4 сетевого интерфейса.
   Подготовить Nginx, htpasswd, Certbot версии 5.4 или новее, Docker Engine
   версии 28 или новее с Compose. Проверить совместимость с уже установленными
   службами. Оставить 443 свободным для Amnezia. Проверить сетевой фильтр
   провайдера и хоста, включая IPv6. Для веб-сервиса нужны входящие TCP 80
   и 8443. Порты 8000 и 18000 должны быть закрыты извне.
2. Собрать образ на машине сборки из чистого коммита. Пример для Mac с
   Docker Buildx и VPS x86-64, из корня проекта.

   ~~~sh
   export NEROOPS_IMAGE="neroops:$(git rev-parse --short HEAD)"
   docker buildx build --platform linux/amd64 --load -t "$NEROOPS_IMAGE" .
   docker save -o /tmp/neroops-image.tar "$NEROOPS_IMAGE"
   ~~~

3. Передать по SSH архив образа, [compose.vps.yaml](../compose.vps.yaml),
   оба файла из [nginx](nginx) и [backup.py](../scripts/backup.py).
   На VPS загрузить архив через `docker load -i neroops-image.tar`.
   В каталоге с Compose создать файл `.env` со строкой
   `NEROOPS_IMAGE=neroops:<тег загруженного образа>`.
4. Подготовить каталоги с правом записи для UID 10001. Восстановить архив
   в пустой каталог данных по [плану переноса](../docs/VPS_ANDROID_PLAN.md).
   Проверить владельца базы и всех вложений после распаковки. Отдельный
   каталог scratch нужен для временных файлов, включая ZIP размером со все
   фотографии. Проверить запас места перед экспортом.

   ~~~sh
   sudo install -d -m 0700 -o 10001 -g 10001 /srv/neroops/{data,scratch}
   docker compose -f compose.vps.yaml config --quiet
   docker compose -f compose.vps.yaml up -d --wait --wait-timeout 120
   docker compose -f compose.vps.yaml ps
   curl -fsS http://127.0.0.1:18000/api/v1/health
   ~~~

   Сначала выполнить на тестовых данных. Запуск с пустым томом создаёт новый
   профиль. При переносе рабочей базы остановить тестовый контейнер и
   подключить восстановленный том с исходным UUID питомца.

## Запуск и остановка с Mac

Если настроен отдельный ключ управления VPS, из корня проекта доступны
следующие команды.

~~~sh
./scripts/vps-control.sh status
./scripts/vps-control.sh start
./scripts/vps-control.sh stop
~~~

Команды используют локальный SSH-конфиг
`~/.config/neroops/vps-control/ssh_config`. Он указывает на защищённый
локальный ключ и файл с известным ключом сервера. На VPS этот ключ
разрешает только проверку состояния, запуск и остановку контейнера NeroOps.
Файлы SSH-конфигурации и ключ остаются вне репозитория. Скрипты
`start-neroops.command` и `stop-neroops.command` управляют экземпляром на Mac.

На VPS [обработчик команд](neroops-control) установлен как
`/usr/local/sbin/neroops-control` с владельцем `root:root` и правами
`0755`. Для отдельного публичного ключа в `authorized_keys` используются
опции `restrict,command="/usr/local/sbin/neroops-control"`. Сервер сверяет
метки контейнера Compose и выполняет команду по ID проверенного контейнера.

## Сертификат и вход

Пример рассчитан на выделенные для NeroOps HTTP-порты и Nginx с
пользователем `www-data`. Команды выполняются из каталога с файлами конфигурации.
Заменить тестовый адрес ниже на публичный IPv4 сервера.

1. Проверить активные сайты через `sudo nginx -T`. Согласовать единственный
   `default_server` на TCP 80, учитывая стандартный сайт дистрибутива.
   При наличии других сайтов добавить маршрут проверки сертификата в
   действующий сервер для IP. Остальной HTTP-трафик NeroOps получает 404.

   ~~~sh
   export VPS_IP=192.0.2.1
   sudo install -d -m 0755 /var/www/neroops-acme/.well-known/acme-challenge
   sudo install -m 0644 acme.conf /etc/nginx/conf.d/neroops-acme.conf
   sudo nginx -t && sudo systemctl reload nginx
   sudo certbot certonly --dry-run --webroot -w /var/www/neroops-acme \
       --preferred-profile shortlived --ip-address "$VPS_IP" --cert-name neroops
   ~~~

2. После успешной проверки выпустить сертификат. Создать отдельный длинный
   случайный пароль в менеджере паролей. Ввести его в интерактивном запросе
   htpasswd. Параметр `-c` использовать только при создании нового файла.

   ~~~sh
   sudo certbot certonly --webroot -w /var/www/neroops-acme \
       --preferred-profile shortlived --ip-address "$VPS_IP" --cert-name neroops \
       --deploy-hook 'nginx -t && systemctl reload nginx'
   sudo htpasswd -B -C 10 -c /etc/nginx/neroops.htpasswd owner
   sudo chown root:www-data /etc/nginx/neroops.htpasswd
   sudo chmod 0640 /etc/nginx/neroops.htpasswd
   sudo install -m 0644 neroops.conf /etc/nginx/conf.d/neroops.conf
   sudo nginx -t && sudo systemctl reload nginx
   ~~~

3. Проверить расписание установленного Certbot. Обеспечить запуск
   `certbot renew` минимум дважды в сутки и проверку срока **сертификата,
   который отдаёт Nginx**. Настроить оповещение при остатке менее 48 часов.
   Certbot должен сохранять deploy-hook для перезагрузки Nginx после продления.

   ~~~sh
   systemctl list-timers --all | grep certbot
   sudo certbot renew --cert-name neroops --dry-run --run-deploy-hooks
   openssl s_client -connect "$VPS_IP:8443" -verify_ip "$VPS_IP" -verify_return_error </dev/null |
       openssl x509 -noout -dates -checkend 172800
   ~~~

## Обновление для Android

1. Сохраните предыдущий тег образа. Приостановите ввод на всех устройствах.
   Проверьте очереди прежней PWA до миграции. Если исход отправки неизвестен,
   сначала сравните запись с сервером. Удаления, сделанные до миграции,
   невозможно восстановить по журналу новых версий.
2. Остановите только приложение NeroOps, сохраните базу вместе с вложениями
   и проверьте восстановление в отдельном каталоге по [плану переноса](../docs/VPS_ANDROID_PLAN.md#3-перенести-дневник-с-mac).
   Перед
   переносом на защищённый том укажите `--data-dir /srv/neroops/data` и
   `--recipient /etc/neroops/recipient.txt` при запуске
   [backup.py](../scripts/backup.py) с установленной библиотекой pyrage.
   На защищённом томе используйте `systemctl start neroops-backup.service`. Обычная команда `make backup` читает
   локальный каталог проекта. ZIP из интерфейса приложения для отката
   базы не подходит.
3. Обновите образ сервера с PWA и файл `compose.vps.yaml`. В файле
   `.env` рядом с Compose задайте новый тег `NEROOPS_IMAGE` и оставьте
   `NEROOPS_REQUIRE_IF_MATCH=false`. Запустите команду `up` из раздела
   подготовки. При старте Alembic применит [миграцию 0002](../migrations/versions/0002_diary_sync.py).
   Она добавляет версии, ревизию и журнал повторов. Проверка переданного
   `If-Match` уже действует, старые клиенты пока могут отправлять запросы без него.
4. Откройте обновлённую PWA на каждом устройстве по прежнему адресу.
   Перезагрузите все открытые вкладки. Проверьте очередь в «Истории».
   Для старых неподтверждённых отправок нажмите «Сверить» и сравните варианты
   перед выбором. Не удаляйте приложение и данные сайта до проверки записей
   и вложений. При необходимости повторите резервное копирование.
5. После обновления всех клиентов и сверки очередей задайте в том же
   `.env` значение `NEROOPS_REQUIRE_IF_MATCH=true`. Примените конфигурацию
   и проверьте сервер с внешнего устройства. Подставьте логин дневника
   вместо `owner`. Пароль запрашивает curl. Команда с Python выводит
   только часовой пояс и признаки протокола.

   ~~~sh
   docker compose -f compose.vps.yaml config --quiet
   docker compose -f compose.vps.yaml up -d --wait --wait-timeout 120
   curl -fsS -u owner "https://$VPS_IP:8443/api/v1/bootstrap" |
     python3 -c 'import json,sys
   b=json.load(sys.stdin)
   c=b["capabilities"]
   print(b["timezone"], c)
   if not (c["safe_retries"] and c["require_if_match"] and b["pet"]["version"] > 0 and b["revision"] >= 0):
       sys.exit("Android write access is not ready")'
   ~~~

   Для записи в Android нужны оба признака со значением `true`. В строгом
   режиме сервер отвечает 428 при отсутствии версии и 412 при её
   несовпадении. При открытии карточки в двух клиентах сверяйте правки.
   Для вложения указывают версию родительской записи. После каждого
   принятого файла версия меняется.

Если после включения строгого режима остался старый клиент, сначала
сохраните его ввод и обновите приложение. Не стирайте хранилище устройства.
При откате базы приостановите синхронизацию и сохраните новые данные для
последующей сверки. Архив, созданный перед миграцией, не содержит новых
изменений. Инструкция на телефоне находится в [ANDROID.md](../docs/ANDROID.md).

## Приёмка

С внешнего устройства проверить отказ 401 на `/`, `/api/v1/bootstrap`,
`/api/v1/export` и ссылке на вложение без авторизации. С учётными данными
проверить JSON, установку PWA, сохранение заметки без сети и отправку после
возврата связи. Повторить проверку с работающим VPN и без него. На чистом
устройстве убедиться, что прямой доступ к порту FastAPI закрыт.
Для проверки с запросом пароля в терминале выполните команду ниже.

~~~sh
curl -fsS -u owner "https://$VPS_IP:8443/api/v1/health"
~~~

До переноса сверить внешнюю резервную копию и отрепетировать откат.
При обновлении сохранить прежний тег и копию данных до автоматических
миграций. Для отката к несовместимой схеме восстановить согласованную
копию по плану переноса.

Справка — [бесплатные сертификаты Let’s Encrypt](https://letsencrypt.org/),
[профиль для IP и автоматическое продление](https://letsencrypt.org/2026/03/11/shorter-certs-certbot),
[авторизация Nginx](https://nginx.org/en/docs/http/ngx_http_auth_basic_module.html),
[публикация портов Docker](https://docs.docker.com/engine/network/port-publishing/).
