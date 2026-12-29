# NeroOps на VPS с HTTPS по IPv4

Телефон открывает `https://<IPv4>:8443/` через обычное подключение к интернету.
Для личного дневника Nginx проверяет отдельный логин и пароль на каждом
запросе. Все вошедшие получают полный доступ к дневнику. Доступные в офлайне
записи остаются в локальном хранилище телефона. Вход на VPS и в приложение
требует разных паролей.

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
