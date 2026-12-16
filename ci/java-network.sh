#!/usr/bin/env bash
# Sourced inside the disposable CI container, never on the developer's host.
# Dagger injects the engine's additional trust roots into the system certificate
# directory. Java's separate trust store and proxy settings need the same setup.
while IFS= read -r -d '' certificate; do
    certificate_alias="ci-$(sha256sum "$certificate" | cut -d ' ' -f1)"
    if ! keytool -list -keystore "$JAVA_HOME/lib/security/cacerts" -storepass changeit -alias "$certificate_alias" >/dev/null 2>&1; then
        keytool -importcert -noprompt -trustcacerts -keystore "$JAVA_HOME/lib/security/cacerts" \
            -storepass changeit -alias "$certificate_alias" -file "$certificate" >/dev/null
    fi
done < <(find /usr/local/share/ca-certificates -type f -name '*.crt' -print0)
ci_proxy_options="$(python3 - <<'PY'
import os
from urllib.parse import urlparse
for scheme in ('http', 'https'):
    value = os.environ.get(f'{scheme.upper()}_PROXY') or os.environ.get(f'{scheme}_proxy')
    if value:
        proxy = urlparse(value)
        if proxy.username or proxy.password:
            raise SystemExit('Authenticated Java proxies require a separately configured authenticator.')
        if proxy.hostname:
            print(f'-D{scheme}.proxyHost={proxy.hostname} -D{scheme}.proxyPort={proxy.port or 80}', end=' ')
print('-Dhttp.nonProxyHosts=localhost|127.*|[::1]', end='')
PY
)"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} $ci_proxy_options"
