#!/bin/sh
# An example notice hook (op-02): a one way push of each notice to a phone through ntfy (https://ntfy.sh). Loop ships
# it as documentation: copy it into your own repository or home and run it from `hooks.on_human_needed`, for example
#
#   hooks:
#     on_human_needed: sh /path/to/ntfy-push.sh https://ntfy.sh/your-topic https://github.com/you/repo/issues
#
# The first argument is the ntfy topic URL. The second, optional, is the issues URL of a GitHub tracker: when the
# notice has no URL (LOOP_NOTICE_URL) and its issue is a GitHub issue, the push links to that URL and the issue's
# number, so a tap opens the issue, where you reply with a `loop:` comment. The issue is a GitHub issue when its id
# (LOOP_NOTICE_ISSUE_ID, a `<tracker>:` prefix dropped) is a number that ends the identifier, as `259` for `Loop-259`
# or `gh:259` for `gh:Loop-259`. An issue of a files tracker, `bl-47` or `default:bl-47`, never gets such a link. The
# push has the identifier and the event as its title, the reason and the next command as its body.
#
# The token never sits in this script, in WORKFLOW.md or in an argument. It comes from NTFY_TOKEN, which reaches the
# hook only when `hooks.env_allow` lists it and WORKFLOW.md never writes it as $NTFY_TOKEN, else from the item
# loop-ntfy of the login Keychain:
#
#   security add-generic-password -a "$USER" -s loop-ntfy -w
#
# With neither, the push goes out with no token, which a public topic accepts. A Keychain that is locked or refuses
# the item fails the hook rather than send the push with no token. curl reads the token from its standard input as a
# config line, so `ps` never shows it. A failed push exits non zero, and Loop records `hook_failed` and goes on.

topic=${1:?usage: ntfy-push.sh <topic URL> [issues URL]}
issues=${2:-}

token=${NTFY_TOKEN:-}
if [ -z "$token" ] && command -v security >/dev/null 2>&1; then
  found=0
  token=$(security find-generic-password -s loop-ntfy -w 2>/dev/null) || found=$?
  case $found in
    0) ;;
    44) token= ;; # errSecItemNotFound: no item, so no token.
    *)
      echo "ntfy-push.sh: cannot read the Keychain item loop-ntfy (security exited $found): unlock the login Keychain or allow access to the item" >&2
      exit 1
      ;;
  esac
fi
# One config line: a line break could start a new curl directive, and a quote or a backslash could end the value.
token=$(printf '%s' "$token" | tr -d '\r\n' | sed 's/[\\"]/\\&/g')

# The GitHub issue number of the notice, empty when its issue is not a GitHub issue.
number=
identifier=${LOOP_NOTICE_IDENTIFIER:-}
if [ -n "${LOOP_NOTICE_ISSUE_ID+set}" ]; then
  native=${LOOP_NOTICE_ISSUE_ID#*:}
  case $native in
    '' | *[!0-9]*) ;;
    *) case $identifier in *-"$native") number=$native ;; esac ;;
  esac
else
  case $identifier in
    *:*) ;;
    *)
      native=${identifier##*-}
      case $native in
        '' | *[!0-9]*) ;;
        *) [ "$native" != "$identifier" ] && number=$native ;;
      esac
      ;;
  esac
fi

link=${LOOP_NOTICE_URL:-}
if [ -z "$link" ] && [ -n "$issues" ] && [ -n "$number" ]; then
  link="${issues%/}/$number"
fi
link=$(printf '%s' "$link" | tr -d '\r\n')

title="Loop: $identifier ${LOOP_NOTICE_EVENT:-}"
body=${LOOP_NOTICE_REASON:-}
if [ -n "${LOOP_NOTICE_COMMAND:-}" ]; then
  if [ -n "$body" ]; then
    body="$body
"
  fi
  body="${body}Next: $LOOP_NOTICE_COMMAND"
fi

set -- -fsS --max-time 20 --config - -H "Title: $(printf '%s' "$title" | tr -d '\r\n')"
if [ -n "$link" ]; then
  set -- "$@" -H "Click: $link"
fi

# --data-raw sends the body as written: with --data or --data-binary, a reason that starts with @ names a file to send.
if [ -n "$token" ]; then
  printf 'header = "Authorization: Bearer %s"\n' "$token"
fi | curl "$@" --data-raw "$body" -- "$topic" >/dev/null
