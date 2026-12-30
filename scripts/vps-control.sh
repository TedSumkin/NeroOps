#!/bin/sh
set -eu

case "${1-}" in
    start|stop|status) ;;
    *) echo "Usage: $0 {start|stop|status}" >&2; exit 2 ;;
esac
if [ "$#" -ne 1 ]; then
    echo "Usage: $0 {start|stop|status}" >&2
    exit 2
fi

config=${NEROOPS_VPS_SSH_CONFIG:-"$HOME/.config/neroops/vps-control/ssh_config"}
if [ ! -r "$config" ]; then
    echo "NeroOps VPS SSH configuration is missing. See deploy/README.md." >&2
    exit 1
fi

exec ssh -F "$config" -o BatchMode=yes neroops-vps "$1"
