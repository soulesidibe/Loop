#!/bin/sh
# An example notice hook (op-02): a one way push of each notice to a phone through ntfy (https://ntfy.sh). Loop ships
# it as documentation: copy it into your own repository or home and run it from `hooks.on_human_needed`, for example
#
#   hooks:
#     on_human_needed: sh /path/to/ntfy-push.sh https://ntfy.sh/your-topic https://github.com/you/repo/issues
#
# The first argument is the ntfy topic URL. The second, optional, is the issues URL of a GitHub tracker: when the
# notice has no URL (LOOP_NOTICE_URL), the push links to that URL and the number that ends the identifier, so a tap
# opens the issue, where you reply with a `loop:` comment. The push has the identifier and the event as its title,
# the reason and the next command as its body.
#
# The token never sits in this script, in WORKFLOW.md or in an argument. It comes from NTFY_TOKEN, which reaches the
# hook only when `hooks.env_allow` lists it and WORKFLOW.md never writes it as $NTFY_TOKEN, else from the item
# loop-ntfy of the login Keychain:
#
#   security add-generic-password -a "$USER" -s loop-ntfy -w
#
# With neither, the push goes out with no token, which a public topic accepts. curl reads the token from its standard
# input as a config line, so `ps` never shows it. A failed push exits non zero, and Loop records `hook_failed` and
# goes on.

topic=${1:?usage: ntfy-push.sh <topic URL> [issues URL]}
issues=${2:-}

token=${NTFY_TOKEN:-}
if [ -z "$token" ] && command -v security >/dev/null 2>&1; then
  token=$(security find-generic-password -s loop-ntfy -w 2>/dev/null) || token=
fi

link=$(printf '%s' "${LOOP_NOTICE_URL:-}" | tr -d '\r\n')
number=${LOOP_NOTICE_IDENTIFIER##*-}
if [ -z "$link" ] && [ -n "$issues" ]; then
  case $number in
    '' | *[!0-9]*) ;;
    *) link="${issues%/}/$number" ;;
  esac
fi

title="Loop: $LOOP_NOTICE_IDENTIFIER $LOOP_NOTICE_EVENT"
body=${LOOP_NOTICE_REASON:-}
if [ -n "${LOOP_NOTICE_COMMAND:-}" ]; then
  body="$body
Next: $LOOP_NOTICE_COMMAND"
fi

set -- -fsS --max-time 20 --config - -H "Title: $(printf '%s' "$title" | tr -d '\r\n')"
if [ -n "$link" ]; then
  set -- "$@" -H "Click: $link"
fi

if [ -n "$token" ]; then
  printf 'header = "Authorization: Bearer %s"\n' "$token"
fi | curl "$@" --data-binary "$body" "$topic" >/dev/null
