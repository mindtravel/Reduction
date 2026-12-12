#!/usr/bin/env bash
# Run as root on the relay. Both key arguments must be public-key files.
set -euo pipefail
[[ $# == 3 && $(id -u) == 0 ]] || { echo 'Usage: install-server.sh PHONE.pub DESKTOP_TUNNEL.pub TOKEN_FILE' >&2; exit 2; }
user=reduction-sync
home=/var/lib/reduction-public-sync
state=/etc/reduction-public-sync
program=/usr/local/libexec/reduction-public-sync
service=sshd
src=$(cd -- "$(dirname -- "$0")" && pwd)
[[ -x /usr/bin/curl && -x /usr/bin/python3 ]]
keydata=()
for file in "$1" "$2"; do
    ssh-keygen -lf "$file" >/dev/null
    read -r kind blob _ < "$file"
    [[ "$kind" =~ ^ssh-(rsa|ed25519)$ && "$blob" =~ ^[A-Za-z0-9+/=]+$ && $(grep -c . "$file") == 1 ]] || exit 2
    keydata+=("$kind $blob")
done
[[ "${keydata[0]}" != "${keydata[1]}" ]]
if getent passwd "$user" >/dev/null; then
    [[ $(getent passwd "$user" | cut -d: -f6) == "$home" ]] || { echo 'Account exists with another purpose' >&2; exit 1; }
else
    useradd --system --create-home --user-group --home-dir "$home" --shell /bin/sh "$user"
fi
install -d -o root -g root -m 755 "$home" "$program" "$state"
token=$(cat -- "$3")
[[ "$token" =~ ^[0-9a-f]{64}$ ]]
tokenconf=$(mktemp "$state/curl.XXXXXX")
printf 'header = "Authorization: Bearer %s"\n' "$token" > "$tokenconf"
chown root:"$user" "$tokenconf"
chmod 640 "$tokenconf"
mv -f -- "$tokenconf" "$state/phone-curl.conf"
install -o root -g root -m 755 "$src/phone-command.py" "$program/phone-command.py"
# The account has no password or interactive login. Only the installed phone key can
# issue fixed sync commands; the separate desktop key can request a single loopback TCP forward.
keys=$(mktemp "$state/keys.XXXXXX")
{
    echo "restrict,command=\"$program/phone-command.py\" ${keydata[0]} phone"
    echo "restrict,port-forwarding,permitlisten=\"127.0.0.1:18782\",command=\"/bin/false\" ${keydata[1]} desktop"
} > "$keys"
chmod 644 "$keys"
conf=/etc/ssh/sshd_config
candidate=$(mktemp /etc/ssh/sshd_config.reduction-sync.XXXXXX)
trap 'rm -f -- "$candidate" "$keys"' EXIT
awk '/^# BEGIN Reduction phone sync$/{skip=1} !skip{print} /^# END Reduction phone sync$/{skip=0}' "$conf" > "$candidate"
cat >> "$candidate" <<'POLICY'
# BEGIN Reduction phone sync
Match User reduction-sync
    AuthorizedKeysFile /etc/reduction-public-sync/authorized_keys
    PasswordAuthentication no
    AuthenticationMethods publickey
    PubkeyAuthentication yes
    AllowAgentForwarding no
    X11Forwarding no
    PermitTTY no
    PermitTunnel no
    GatewayPorts no
    PermitListen 127.0.0.1:18782
    PermitOpen none
    AllowTcpForwarding remote
    AllowStreamLocalForwarding no
# END Reduction phone sync
POLICY
sshd -t -f "$candidate"
if ! cmp -s "$candidate" "$conf"; then
    backup="$state/sshd_config-before-$(date +%s)"
    cp -p "$conf" "$backup"
    install -o root -g root -m 600 "$candidate" "$conf"
    if ! systemctl reload "$service"; then cp -p "$backup" "$conf"; systemctl reload "$service"; exit 1; fi
fi
mv -f -- "$keys" "$state/authorized_keys"
command -v restorecon >/dev/null && restorecon -F "$conf" "$state/authorized_keys" "$program/phone-command.py" || true
echo "Configured restricted $user session; public service uses the existing SSH port."

