# Runs in the sandbox before the agent (its arguments). It gives the Java programs
# the agent's home, its temporary directory and nono's proxy, then runs the agent.
#
# A Java program finds its home in the user database, not in HOME, and its temporary
# directory in the system, not in TMPDIR (on macOS, the sandbox refuses both). nono
# removes JAVA_TOOL_OPTIONS from the environment. Thus the `java` launcher gets the
# options in JDK_JAVA_OPTIONS, from an argument file (`@<file>`): its note on each
# start then shows only the file, not the proxy's password.
#
# scala-cli is a GraalVM native program, which does not read JDK_JAVA_OPTIONS. It gets
# its properties in `java.properties` of a copy of its settings for this session
# (SCALA_CLI_CONFIG). On macOS, its file watcher (swoval) puts its native library into
# `swoval.tmpdir`. Not into the system's temporary directory: the user's own programs
# load the library from there, outside the sandbox.
#
# Java programs do not use HTTPS_PROXY. nono gives each session its own proxy port,
# password and certificate authority (CA). Thus this runs in each session:
# - On Linux, Java connects to the proxy at 127.0.0.1. On macOS, Java connects at ::1
#   (Seatbelt refuses Java's IPv6 socket to 127.0.0.1, and socat outside the sandbox
#   forwards it).
# - The proxy decrypts HTTPS with its CA. A truststore with the CAs of the JDK and
#   nono's CA lets Java trust it. scala-cli gets it in its properties.
# - coursier (in scala-cli and Metals) reads the proxy's user and password from
#   settings.xml in CS_MAVEN_HOME. It then lets the JDK send them to the proxy.
# A failure gives a warning, and the agent starts all the same.

tmp="${TMPDIR:-/tmp}"
is_darwin=0
if [[ $(uname -s) == Darwin ]]; then
  is_darwin=1
fi

base="$tmp/java-network"
dir="$base/$$"

# The directories of old sessions. nono's CA is valid for a day.
if [[ -d $base ]]; then
  find "$base" -mindepth 1 -maxdepth 1 -type d -mtime +2 -exec rm -rf {} + || true
fi
# The files have the proxy's password: only for the user.
umask 077
mkdir -p "$dir"
options="$dir/java-options"
printf '"-Duser.home=%s"\n"-Djava.io.tmpdir=%s"\n' "$HOME" "$tmp" >"$options"
export JDK_JAVA_OPTIONS="@$options"

# scala-cli's properties (`scala_cli_settings`). `proxy` adds the truststore.
scala_cli_properties=()
if (( is_darwin )); then
  scala_cli_properties+=("swoval.tmpdir=$tmp")
fi

warn() {
  printf 'java-network: %s\n' "$1" >&2
}

no_network() {
  warn "$1 Thus the Java programs have no network."
}

# What this does now, only on a terminal, dim without NO_COLOR (as `progress` in
# agent-sandbox).
progress() {
  if [[ ! -t 2 ]]; then
    return 0
  fi
  if [[ -n ${NO_COLOR:-} ]]; then
    printf 'java-network: %s\n' "$1" >&2
  else
    printf '\033[2mjava-network: %s\033[0m\n' "$1" >&2
  fi
}

proxy() {
  if [[ -z ${HTTPS_PROXY:-} || -z ${SSL_CERT_FILE:-} ]]; then
    return 0
  fi
  local keytool
  if ! keytool=$(command -v keytool); then
    no_network "There is no keytool (a JDK) in PATH."
    return 0
  fi

  # HTTPS_PROXY is http://<user>:<password>@127.0.0.1:<port>.
  local address=${HTTPS_PROXY#*://}
  local credentials=${address%@*}
  local port=${address##*:}
  local user=${credentials%%:*}
  local password=${credentials#*:}

  progress "Makes the truststore and the proxy settings for Java."

  # nono's CA: the certificate in the bundle with the subject nono-session-ca. nono
  # adds it after the system's CAs. Thus the search starts at the end, and stops at the
  # first match: one openssl for each certificate takes seconds.
  local certs="$dir/certs"
  mkdir -p "$certs"
  local count
  count=$(awk -v out="$certs/" '/BEGIN CERTIFICATE/ { n++ } n { print > (out n ".pem") } END { print n + 0 }' "$SSL_CERT_FILE") || return 1
  local ca="" i
  for ((i = count; i >= 1; i--)); do
    if openssl x509 -noout -subject -in "$certs/$i.pem" 2>/dev/null | grep -q 'CN *= *nono-session-ca'; then
      ca="$certs/$i.pem"
      break
    fi
  done
  if [[ -z $ca ]]; then
    no_network "$SSL_CERT_FILE has no certificate of nono-session-ca."
    return 0
  fi

  # The JDK's CAs: from the JDK that keytool belongs to. When keytool is a wrapper
  # (for example alternatives on Linux, or the stub on macOS), ask java for java.home.
  local jdk cacerts=""
  jdk=$(dirname "$(dirname "$(realpath "$keytool")")")
  if [[ -f $jdk/lib/security/cacerts ]]; then
    cacerts="$jdk/lib/security/cacerts"
  elif command -v java >/dev/null 2>&1; then
    jdk=$(java -XshowSettings:properties -version 2>&1 | awk '!found && /^[[:space:]]*java\.home = / { sub(/^[[:space:]]*java\.home = /, ""); print; found = 1 }') || jdk=""
    if [[ -n $jdk && -f $jdk/lib/security/cacerts ]]; then
      cacerts="$jdk/lib/security/cacerts"
    fi
  fi
  if [[ -z $cacerts ]]; then
    no_network "Found no cacerts of the JDK."
    return 0
  fi
  local truststore="$dir/truststore.p12"
  cp "$cacerts" "$truststore" || return 1
  chmod 600 "$truststore" || return 1

  # keytool writes "Certificate was added" on stderr: only its error goes to the terminal.
  local out
  if ! out=$(keytool -importcert -noprompt -alias nono-session-ca -file "$ca" \
    -keystore "$truststore" -storepass changeit 2>&1); then
    no_network "keytool failed: $out"
    return 0
  fi
  rm -rf "$certs"

  # A password with the characters of XML would break the file. nono's is hexadecimal.
  if [[ ! $user$password =~ ^[A-Za-z0-9._-]+$ ]]; then
    no_network "The proxy's user or password has characters that settings.xml cannot hold."
    return 0
  fi
  local proxy_host="127.0.0.1"
  if (( is_darwin )); then
    proxy_host="::1"
  fi

  # <protocol>: the protocol of the proxy itself (HTTP). coursier gives the password only
  # for a request of that protocol.
  cat >"$dir/settings.xml" <<EOF || return 1
<settings>
  <proxies>
    <proxy>
      <protocol>http</protocol>
      <host>$proxy_host</host>
      <port>$port</port>
      <username>$user</username>
      <password>$password</password>
    </proxy>
  </proxies>
</settings>
EOF

  # `jdk.http.auth.tunneling.disabledSchemes`: the JDK sends the proxy's password
  # (Basic) for HTTPS only without Basic there.
  cat >>"$options" <<EOF || return 1
-Dhttps.proxyHost=$proxy_host
-Dhttps.proxyPort=$port
-Dhttp.proxyHost=$proxy_host
-Dhttp.proxyPort=$port
-Dhttps.proxyUser=$user
-Dhttps.proxyPassword=$password
-Dhttp.proxyUser=$user
-Dhttp.proxyPassword=$password
-Djdk.http.auth.tunneling.disabledSchemes=
"-Djavax.net.ssl.trustStore=$truststore"
-Djavax.net.ssl.trustStorePassword=changeit
EOF

  export CS_MAVEN_HOME="$dir"
  scala_cli_properties+=("javax.net.ssl.trustStore=$truststore" "javax.net.ssl.trustStorePassword=changeit")
}

# scala-cli: a copy of its settings, with `scala_cli_properties`. scala-cli refuses
# settings that other users can read. Changes to the copy (`scala-cli config`) stay in
# this session.
scala_cli_settings() {
  if (( ${#scala_cli_properties[@]} == 0 )); then
    return 0
  fi
  local source="${SCALA_CLI_CONFIG:-${XDG_CONFIG_HOME:-$HOME/.config}/scala-cli/secrets/config.json}"
  local settings="$dir/scala-cli/config.json"
  local current='{}'
  if [[ -f $source ]]; then
    current=$(cat "$source") || return 1
  fi
  mkdir -p "$dir/scala-cli" || return 1
  jq '.java.properties = ((.java.properties // []) + $ARGS.positional)' \
    --args "${scala_cli_properties[@]}" <<<"$current" >"$settings" || return 1
  export SCALA_CLI_CONFIG="$settings"
}

if ! proxy; then
  no_network "Its setup failed."
fi

if ! scala_cli_settings; then
  warn "The settings of scala-cli for this session failed. Thus scala-cli has no network and no file watcher."
fi

exec "$@"
