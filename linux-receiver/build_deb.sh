#!/usr/bin/env bash
# Builds player-remote_<version>_all.deb. Needs only dpkg-deb (on every Debian/Ubuntu system).
set -euo pipefail
cd "$(dirname "$0")"
umask 022

VERSION=1.1.0
export SOURCE_DATE_EPOCH=${SOURCE_DATE_EPOCH:-$(git log -1 --format=%ct 2>/dev/null || date +%s)}
ROOT=$(mktemp -d)
trap 'rm -rf "$ROOT"' EXIT
chmod 755 "$ROOT"
LIB="$ROOT/usr/lib/player-remote"

install -Dm755 player_remote.py "$LIB/player_remote.py"
install -Dm644 -t "$LIB" player-remote.svg icon.png
install -Dm644 -t "$LIB/web" ../pc-receiver/web/{remote.html,connect.html,qrcode.js}
mkdir -p "$ROOT/usr/bin" "$ROOT/usr/lib/modules-load.d" "$ROOT/DEBIAN"
ln -s ../lib/player-remote/player_remote.py "$ROOT/usr/bin/player-remote"
echo uinput > "$ROOT/usr/lib/modules-load.d/player-remote.conf"
install -Dm644 70-player-remote.rules "$ROOT/usr/lib/udev/rules.d/70-player-remote.rules"
install -Dm644 player-remote.desktop "$ROOT/usr/share/applications/player-remote.desktop"
install -Dm644 player-remote.svg "$ROOT/usr/share/icons/hicolor/scalable/apps/player-remote.svg"
install -Dm644 ufw-profile "$ROOT/etc/ufw/applications.d/player-remote"
install -Dm644 ../LICENSE "$ROOT/usr/share/doc/player-remote/copyright"

echo /etc/ufw/applications.d/player-remote > "$ROOT/DEBIAN/conffiles"
cat > "$ROOT/DEBIAN/control" <<EOF
Package: player-remote
Version: $VERSION
Architecture: all
Section: video
Priority: optional
Maintainer: mahdi76911 <https://github.com/mahdi76911>
Homepage: https://github.com/mahdi76911/player-remote
Depends: python3 (>= 3.9), python3-gi, iproute2, udev, xdg-utils
Recommends: gir1.2-gtk-3.0, gir1.2-ayatanaappindicator3-0.1, bluez
Description: Control VLC on this PC from your phone
 Receiver for the Player Remote Android app and web remote (iPhone or any
 browser), over Wi-Fi or Bluetooth. Works on X11 and Wayland.
EOF
cat > "$ROOT/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -e
if [ "$1" = configure ]; then
    # Give the logged-in user access to the virtual keyboard now, without a restart.
    modprobe uinput 2>/dev/null || true
    udevadm control --reload 2>/dev/null || true
    udevadm trigger --action=change --sysname-match=uinput 2>/dev/null || true
fi
EOF
chmod 755 "$ROOT/DEBIAN/postinst"

dpkg-deb --root-owner-group -Zxz --build "$ROOT" "player-remote_${VERSION}_all.deb"
