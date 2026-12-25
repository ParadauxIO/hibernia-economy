#!/usr/bin/env bash
# Guard for scripts that DROP, truncate or migrate a database named by their
# environment (ADT-290). Source this file and call
#
#   require_disposable_db <host> <database> [<what>]
#
# It returns 0 only when the host is this machine (loopback) and the database
# name is one that a test run owns: it must consist of letters, digits and
# underscores and contain the word `it`, `test`, `upgrade` or `scratch` as a
# whole underscore-separated token (economy_it, economy_test, it_run,
# economy_upgrade). Anything else, including an empty value, is refused with a
# message on stderr, so an unset or mistyped variable fails closed.
#
# Names are matched case-sensitively in lower case on purpose: MariaDB on Linux
# treats names as case-sensitive, and a name such as `ECONOMY_IT` is not one the
# repository's scripts create.

disposable_db_refusal() {
  local host="${1:-}" name="${2:-}"
  if ! [[ "$host" =~ ^(localhost|::1|127(\.[0-9]{1,3}){3})$ ]]; then
    echo "host '$host' is not loopback"
    return 1
  fi
  if ! [[ "$name" =~ ^[a-z0-9_]+$ ]]; then
    echo "database name '$name' is empty or has characters outside [a-z0-9_]"
    return 1
  fi
  if ! [[ "$name" =~ (^|_)(it|test|upgrade|scratch)(_|$) ]]; then
    echo "database name '$name' does not look disposable (needs an it, test, upgrade or scratch word)"
    return 1
  fi
  return 0
}

require_disposable_db() {
  local reason
  if ! reason="$(disposable_db_refusal "${1:-}" "${2:-}")"; then
    echo "Refusing to ${3:-drop and recreate} a database: $reason." >&2
    echo "Point the script at a scratch database on this machine." >&2
    return 1
  fi
}
