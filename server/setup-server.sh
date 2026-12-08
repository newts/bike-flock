#!/bin/bash
# One-time server setup for bike-flock sync. Run with sudo from your own account, in the repo:
#   sudo bash server/setup-server.sh
# The archive is owned by the user who ran sudo.
# Idempotent: safe to re-run (e.g. to install a new phone key).
set -euo pipefail
cd "$(dirname "$0")"
OWNER=${SUDO_USER:?run this with sudo from the account that should own the archive}

# 1. sftp-only system user, no password, no shell
if ! id platecam &>/dev/null; then
    useradd --system --home-dir /srv/platecam --no-create-home --shell /usr/sbin/nologin platecam
fi
passwd -l platecam >/dev/null

# 2. chroot: root-owned and not writable by anyone else (sshd requires it)
install -d -o root -g root -m 755 /srv/platecam
install -d -o platecam -g platecam -m 755 /srv/platecam/incoming
install -d -o root -g root -m 755 /srv/platecam/incoming/done
install -d -o "$OWNER" -g "$OWNER" -m 750 /srv/platecam/archive

# 3. phone's public key, kept outside the chroot
install -d -o root -g root -m 755 /etc/ssh/authorized_keys
if [[ -f platecam.pub ]]; then
    install -o root -g root -m 644 platecam.pub /etc/ssh/authorized_keys/platecam
    echo "installed key: $(ssh-keygen -lf /etc/ssh/authorized_keys/platecam)"
else
    echo "NOTE: server/platecam.pub not found; pull it from the phone and re-run" >&2
fi

# 4. sshd drop-in, validated before reload
install -o root -g root -m 644 sshd-platecam.conf /etc/ssh/sshd_config.d/50-platecam.conf
sshd -t
systemctl reload ssh

# 5. archiver
install -o root -g root -m 755 platecam-archive /usr/local/sbin/platecam-archive
sed -i "s/PLATECAM_OWNER:-__OWNER__/PLATECAM_OWNER:-$OWNER/" /usr/local/sbin/platecam-archive
install -o root -g root -m 644 platecam-archive.service platecam-archive.path platecam-archive.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now platecam-archive.path platecam-archive.timer

echo "done. firewall: ufw is $(grep -oP 'ENABLED=\K\w+' /etc/ufw/ufw.conf 2>/dev/null || echo unknown)"
echo "check: sudo -u $OWNER ls /srv/platecam/archive ; journalctl -t platecam-archive"
