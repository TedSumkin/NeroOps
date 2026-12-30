#!/bin/sh
set -eu

usage() {
    echo "Usage: $0 IPv4 admin_key known_hosts {apply|confirm|rollback}" >&2
    exit 2
}
[ "$#" -eq 4 ] || usage
host=$1 key=$2 known=$3 action=$4
case "$host" in ''|*[!0-9.]*) usage ;; esac
case "$action" in apply|confirm|rollback) ;; *) usage ;; esac
[ -s "$key" ] && [ -s "$key.pub" ] && [ -s "$known" ] || usage

exec ssh -F /dev/null -i "$key" \
    -o BatchMode=yes -o IdentitiesOnly=yes -o PreferredAuthentications=publickey \
    -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no \
    -o ControlPath=none -o StrictHostKeyChecking=yes \
    -o GlobalKnownHostsFile=/dev/null -o "UserKnownHostsFile=$known" \
    -o ConnectTimeout=15 "root@$host" "/usr/local/sbin/neroops-ssh $action" < "$key.pub"
