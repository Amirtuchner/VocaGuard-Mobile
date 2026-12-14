#!/bin/sh
# Copy the renewed api.vocaguard.com cert where Asterisk (user asterisk) can read it,
# then reload PJSIP so the SIP-TLS transport on 5061 picks it up.
set -e
L=/etc/letsencrypt/live/api.vocaguard.com
# Only the api cert is Asterisk's (dashboard.vocaguard.com renewals must not restart it).
[ -z "$RENEWED_LINEAGE" ] || [ "$RENEWED_LINEAGE" = "$L" ] || exit 0
install -m 640 -o root -g asterisk "$L/fullchain.pem" /etc/asterisk/keys/api.vocaguard.com.crt
install -m 640 -o root -g asterisk "$L/privkey.pem"   /etc/asterisk/keys/api.vocaguard.com.key
# Transports load only at startup (no allow_reload), so restart once no call is active.
asterisk -rx "core restart when convenient" >/dev/null 2>&1 || true
