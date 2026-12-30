# Вход на VPS по ключу с Mac

Для администрирования нужен собственный ключ Ed25519. Ключ команд
`vps-control.sh` остаётся ограниченным тремя действиями. Скрипты ниже
не меняют `authorized_keys` и пароль для консоли провайдера.

## До переключения

1. Проверьте, что можете войти в консоль провайдера и получить права root.
   Оставьте открытым текущий сеанс root до конца проверки. Подготовьте
   резервный способ восстановления доступа при потере Мака.
2. Убедитесь, что на Ubuntu запущен единственный SSH-сервер, работает
   `ssh.service`, используется порт 22 и штатный конфиг OpenSSH. Сверьте
   `systemctl cat ssh.service`, `/etc/default/ssh`, `ss -ltnp` и процесс sshd.
   Если есть параметры `-f` или `-o`, нестандартный путь настроек, другой
   слушатель или правила `Match`, сначала разберите их отдельно.
   Нужны Python 3.8+, systemd, временный каталог `/run` в памяти и
   `Include /etc/ssh/sshd_config.d/*.conf` в `/etc/ssh/sshd_config`.
3. Проверьте, какие ключи уже разрешены и кому они принадлежат.
   Сверьте `sshd -T` по полям `authorizedkeysfile`, `authorizedkeyscommand`,
   `trustedusercakeys`. Правило `AuthenticationMethods publickey` сохраняет
   доступ для всех доверенных ключей. Проверьте остальные учётные записи.
   Заранее согласуйте удаление лишних ключей отдельно.

## Ключ на Mac

На Mac подставьте адрес сервера. Храните файлы вне проекта, с включённым
FileVault. Установите длинную уникальную парольную фразу для нового ключа.
При наличии ключа пропустите генерацию. Сохраните резервную копию с шифрованием
в безопасном месте отдельно от Мака.

~~~sh
umask 077
ip=192.0.2.28
dir="$HOME/.config/neroops/vps-admin"
mkdir -p "$dir"
chmod 700 "$dir"
key="$dir/admin_ed25519"
hosts="$dir/known_hosts"
test -e "$key" || ssh-keygen -t ed25519 -a 100 -f "$key" -C neroops-admin
chmod 600 "$key"
ssh-add -t 1h "$key"
ssh-keygen -lf "$key.pub"
~~~

На настроенном Маке административный ключ лежит в
`~/.config/neroops/vps-admin/admin_ed25519`. Для проверки существующего
профиля `neroops-admin` и отдельного входа используйте локальный конфиг.

~~~sh
ssh -F "$dir/ssh_config" -G neroops-admin
ssh -F "$dir/ssh_config" -o ControlPath=none -o BatchMode=yes \
    -o PreferredAuthentications=publickey -o IdentitiesOnly=yes \
    -o StrictHostKeyChecking=yes neroops-admin id
~~~

Сверьте `hostname`, `identityfile` и `userknownhostsfile` с переменными
`ip`, `key` и `hosts`. Скрипт переключения получает эти значения явно.

Для `$hosts` используйте доверенную запись сервера с этим IP.
При первой настройке через проверенную консоль сервера получите
`cat /etc/ssh/ssh_host_ed25519_key.pub` и отпечаток
`ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`. Создайте на Mac файл
`$hosts` с одной строкой формата `IP ssh-ed25519 BASE64` и сверьте отпечаток
командой `ssh-keygen -lf "$hosts"`. Остановитесь при расхождении.

## Установка

Через уже проверенное соединение от root передайте с Mac исключительно
`$key.pub` и [серверную утилиту](neroops-ssh) в закрытый каталог
`/root/neroops-setup`. Сверьте отпечаток ключа с Маком и контрольную сумму
утилиты. Следующие команды на сервере рассчитаны на новый ключ.
Если этот публичный ключ уже есть, проверьте его опции и пропустите добавление.
Никогда не добавляйте ключ управления повторно с правами администратора.

~~~sh
cd /root/neroops-setup
ssh-keygen -lf admin_ed25519.pub
install -m 0700 -o root -g root neroops-ssh /usr/local/sbin/neroops-ssh
install -d -m 0700 /root/.ssh
auth=/root/.ssh/authorized_keys
touch "$auth"
chmod 600 "$auth"
pub=$(cat admin_ed25519.pub)
blob=$(awk 'NR==1 {print $2}' admin_ed25519.pub)
if [ -n "$blob" ] && ! grep -Fq -- "$blob" "$auth"; then
    printf '\n%s\n' "$pub" >> "$auth"
fi
~~~

## Переключение

На Mac из корня проекта выполните каждую команду отдельно. Убедитесь, что
первый сеанс даёт права root. Новый вход требует только указанный ключ
и проверенный ключ хоста. Клиент запрещает повторное использование соединения.

~~~sh
ssh -F /dev/null -i "$key" -o IdentitiesOnly=yes -o BatchMode=yes \
    -o ControlPath=none -o PreferredAuthentications=publickey \
    -o StrictHostKeyChecking=yes -o GlobalKnownHostsFile=/dev/null \
    -o "UserKnownHostsFile=$hosts" "root@$ip" id
./scripts/vps-ssh.sh "$ip" "$key" "$hosts" apply
./scripts/vps-control.sh status
~~~

После `apply` проверьте в исходном сеансе `systemctl list-timers 'neroops-ssh-*'`
и `sshd -T`. Ожидаются `authenticationmethods publickey`, `pubkeyauthentication yes`,
`passwordauthentication no`, `kbdinteractiveauthentication no`. На подтверждение
есть пять минут с запуска таймера. При ошибке дождитесь отката или вызовите
`/usr/local/sbin/neroops-ssh rollback` из старого сеанса. При успешной проверке
откройте с Мака **новое соединение** для подтверждения.

~~~sh
./scripts/vps-ssh.sh "$ip" "$key" "$hosts" confirm
~~~

Повторите обе проверки доступа с Мака (`id` и `status`) и проверку
`sshd -T` перед закрытием исходного сеанса. Убедитесь, что команда
`ssh-add -d "$key"` удаляет административный ключ из агента после работы.

## Как устроен откат

До изменения sshd создаётся независимый таймер systemd. Утилита проверяет
`sshd -t`, глобальный `sshd -T` и `sshd -T -C` для текущего подключения.
Временное правило в `/etc/ssh/sshd_config.d/00-neroops.conf` подключает
`/run/neroops-ssh/*.conf`. При перезагрузке до подтверждения файлы в
`/run` исчезнут. Перед повторным запуском проверьте и удалите оставшийся
пустой Include. До подтверждения не меняйте конфигурацию и саму утилиту.

Для подтверждения sshd передаёт через `ExposeAuthInfo` сведения о методе входа
и публичном ключе. После успешного перечитывания конфигурации `apply`
сохраняет время завершения. При `confirm` сервер проверяет смену подключения,
ключ и идентификатор попытки, который временная настройка `SetEnv` передала
новому сеансу. Время записи файла `SSH_USER_AUTH` должно быть строго позже
этой отметки и не позже текущего времени сервера. Старый сеанс или сомнительная
временная отметка оставляют таймер отката активным. Повторите `confirm`
через новое соединение до истечения пяти минут. При успешной проверке сервер
заменяет временное правило на постоянное и перечитывает конфигурацию.
Уже подтверждённую политику таймер и команда `rollback` не отменяют.

При потере ключа войдите через консоль провайдера, добавьте новый проверенный
публичный ключ, подтвердите новый SSH-сеанс и отзовите утерянный ключ.
Для аварийной отмены правила перенесите только `00-neroops.conf` в закрытый
каталог вне `sshd_config.d`, выполните `sshd -t && systemctl reload ssh.service`.
Если ssh.service остановлен, после проверки синтаксиса запустите его.
После восстановления проверьте действующие методы входа.

Справка по [настройкам OpenSSH](https://man.openbsd.org/sshd_config),
[проверкам sshd](https://man.openbsd.org/sshd) и
[таймерам systemd-run](https://www.freedesktop.org/software/systemd/man/latest/systemd-run.html).
