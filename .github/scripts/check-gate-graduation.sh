#!/usr/bin/env bash
# Guard: every advisory/planned rule in rules.yaml must carry a
# target_enforce_date, and that date must not have passed while the rule
# is still not enforced (ADR-0144).
#
# WHY THIS EXISTS: an advisory gate with no deadline decays to permanently
# advisory the moment its producing layer ships and nobody remembers to flip
# the switch — exactly what happened to `authz.enforce` on 14 money-path
# services (ADR-0034 Phase 5) and to `new_service_with_outbox` (this ADR's
# own governance sweep found it shippable the same day it was written).
#
# The escape hatch described in ADR-0144 ("the same PR that would otherwise
# fail also moves the date forward with a one-line reason in the commit
# body") needs no special handling here: this script only ever compares the
# date IN THE WORKING TREE against today. A PR that pushes the date forward
# is, by construction, evaluated against its own new (future) date — it
# passes. The "one-line reason in the commit body" is a human-review
# convention (a reviewer can see WHY a deadline moved in the diff/commit),
# not something this script parses.
#
# A rule newly added with enforced: advisory|planned and no
# target_enforce_date at all is a harder failure — ADR-0144: "a rule may
# not be added to rules.yaml without a target_enforce_date."
#
# stdlib-only (awk); no PyYAML/yamllint dependency, matching
# check-app-version-override.sh / check-outbox-dispatch-enabled.sh.
# ENFORCED.
# WARN MODE (--warn-days N, issue #7941). The enforcing comparison above is
# against TODAY, so the first signal a deadline exists is the day it turns every
# PR red regardless of its diff — which is exactly how ADR-0144's own
# ci-runner-governance date reached 2026-08-31 unnoticed and froze a ~80-PR queue
# (#7897/#7919). `--warn-days N` reports every target_enforce_date falling inside
# the next N days and ALWAYS exits 0, including for dates already in the past: it
# is a horizon report, never a second gate. The PR-time behaviour is untouched.
#
# PRE-CLIFF WARNING (enforcing mode). The horizon report above runs on a schedule
# and files an issue; on 2026-10-01 five 2026-09-30 dates lapsed anyway while that
# issue had been open, unassigned, for 24 days — and no PR author ever saw a word
# of it, because the enforcing lane said nothing until the day it went red. So
# the enforcing lane now ALSO annotates every advisory/planned rule whose date
# falls within GATE_GRADUATION_WARN_DAYS (default 14) with a `::warning`. That
# never changes the exit code: a lapsed date fails exactly as before, an
# upcoming one only becomes visible on every PR for two weeks before it does.
#
# DATE CANNOT REDDEN MAIN (ADR-0144 amendment 2026-12-02). The pre-cliff warning
# above did not help either: on 2026-12-02 two 2026-12-01 dates reddened every PR
# after the horizon watch had @-mentioned the owner on eight consecutive days
# (#9020), and #17896 moved the dates by hand afterwards. A date passing is not a
# change anybody made, so it no longer fails anybody's PR by itself:
#   * a rule whose date has PASSED, or falls within GATE_GRADUATION_TOUCH_DAYS
#     (default 7), FAILS only a PR whose diff TOUCHES that rule's block in rules.yaml
#     (--diff-base / $PR_DIFF_BASE). That PR is the one place a decision is cheap.
#   * every other PR, and every push to main, gets a `::warning` for it instead.
#   * the forcing function moves to governance-horizon-watch, which at T-7 opens a
#     NEEDS DECISION pull request moving the date by at most +30 days. That PR is never
#     armed; the owner merges it, or replaces it with the graduation.
# A MISSING or MALFORMED date is not a date bomb — it is content — so it still fails
# everywhere, loudly, in every mode including --warn-days.
#
# FIXED "TODAY". Every comparison takes `--today YYYY-MM-DD` (default: the UTC wall
# clock). The self-tests pin it, so they cannot pass or fail by the calendar.
#
# Usage: check-gate-graduation.sh [--today D] [--diff-base SHA] [rules.yaml]
#        check-gate-graduation.sh --warn-days 30 [--today D] [rules.yaml]
#        check-gate-graduation.sh --findings [--today D] [rules.yaml]   (TSV, for the proposer)
#        check-gate-graduation.sh --self-test
set -euo pipefail

self="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"

# add_days DATE N -> DATE+N (UTC). BSD and GNU date disagree; try both. Empty on failure.
add_days() {
  date -j -u -v+"$2"d -f %Y-%m-%d "$1" +%Y-%m-%d 2>/dev/null \
    || date -u -d "$1 +$2 days" +%Y-%m-%d 2>/dev/null || true
}
# valid_iso DATE -> 0 if DATE is a real calendar date in YYYY-MM-DD form.
valid_iso() {
  [[ "$1" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || return 1
  [ "$(add_days "$1" 0)" = "$1" ]
}

# --- self-test ------------------------------------------------------------------------
# Every case pins --today, so nothing here depends on the day it runs. The date cases
# are the four the 2026-12-02 freeze asked for (due in 3, due in 30, passed, malformed),
# each in both lanes, plus the touch discrimination that keeps a date off main.
if [ "${1:-}" = "--self-test" ]; then
  set +e
  td=$(mktemp -d); trap 'rm -rf "$td"' EXIT
  fails=0; n=0
  T=2026-12-02
  in3=2026-12-05; in30=2027-01-01; past=2026-12-01; in10=2026-12-12; in60=2027-01-31
  rule() { printf 'rules:\n  rule_a:\n    detect: x\n    enforced: %s\n    target_enforce_date: "%s"   # why\n  rule_b:\n    detect: y\n    enforced: advisory\n    target_enforce_date: "2027-06-01"\n' "$1" "$2"; }

  # check LABEL WANT_RC SUBSTR NOT_SUBSTR -- ARGS...   (reads $td/rules.yaml or the repo)
  check() { local label="$1" want="$2" sub="$3" nosub="$4"; shift 5; local out rc
    n=$((n+1))
    out=$("$@" 2>&1); rc=$?
    if [ "$rc" -ne "$want" ]; then echo "::error::self-test: $label — want rc=$want got $rc: $out" >&2; fails=$((fails+1))
    elif [ -n "$sub" ] && [[ "$out" != *"$sub"* ]]; then echo "::error::self-test: $label — no '$sub' in: $out" >&2; fails=$((fails+1))
    elif [ -n "$nosub" ] && [[ "$out" == *"$nosub"* ]]; then echo "::error::self-test: $label — unexpected '$nosub' in: $out" >&2; fails=$((fails+1)); fi; }
  f="$td/rules.yaml"
  # shellcheck disable=SC2329  # invoked indirectly through check()
  G() { bash "$self" --today "$T" "$@"; }

  # --- shape (not date) failures stay hard everywhere --------------------------------
  printf 'rules:\n  rule_a:\n    enforced: advisory\n    gate: x\n    detect: y\n    require: z\n' > "$f"
  check "advisory with NO date FAILS" 1 "no target_enforce_date" "" -- G "$f"
  printf 'rules:\n  rule_a:\n    enforced: planned\n    gate: x\n' > "$f"
  check "planned is treated like advisory" 1 "no target_enforce_date" "" -- G "$f"
  printf 'rules:\n  rule_a:\n    enforced: advisory\n    a: 1\n    b: 2\n    c: 3\n    d: 4\n    target_enforce_date: "%s"\n' "$in60" > "$f"
  check "a date more than 3 lines away is not credited" 1 "no target_enforce_date" "" -- G "$f"
  printf 'rules:\n  rule_a:\n    enforced: enforce\n    target_enforce_date: "%s"\n' "$in3" > "$f"
  check "an enforced rule is out of scope, even with a near date" 0 "0 advisory/planned" "::warning" -- G "$f"
  rule advisory "$in60" > "$f"
  check "a date 60 days out is clean and silent" 0 "2 advisory/planned rule(s) checked" "::warning" -- G "$f"

  # --- MALFORMED: fail loud, in BOTH lanes ---------------------------------------------
  rule advisory "2026-13-45" > "$f"
  check "malformed (impossible) date FAILS the enforcing lane" 1 "MALFORMED" "" -- G "$f"
  check "malformed date FAILS warn mode too (content, not a date bomb)" 1 "MALFORMED" "" -- G --warn-days 7 "$f"
  check "malformed date FAILS --findings (the proposer must not guess)" 1 "MALFORMED" "" -- G --findings "$f"
  printf 'rules:\n  rule_a:\n    enforced: advisory\n    target_enforce_date: "Dec 1 2026"\n' > "$f"
  check "non-ISO date is MALFORMED, not MISSING" 1 "MALFORMED" "no target_enforce_date" -- G "$f"
  rule advisory "$in60" > "$f"
  check "a malformed --today fails loud" 1 "--today" "" -- bash "$self" --today 2026-02-30 "$f"

  # --- the four dates, untouched (main / any other PR): never red --------------------
  rule advisory "$in3" > "$f"
  check "due in 3 days: warn mode REPORTS it" 0 "$in3  due within 7d" "" -- G --warn-days 7 "$f"
  check "due in 3 days, untouched: WARNS, exits 0" 0 "::warning file=$f,line=4::" "::error" -- G "$f"
  rule advisory "$in30" > "$f"
  check "due in 30 days: warn mode does NOT report it" 0 "0 of 2 advisory/planned" "$in30" -- G --warn-days 7 "$f"
  check "due in 30 days: enforcing lane silent" 0 "" "::warning" -- G "$f"
  rule advisory "$past" > "$f"
  check "already passed: warn mode reports it OVERDUE" 0 "$past  ALREADY PASSED" "" -- G --warn-days 7 "$f"
  check "already passed, untouched: WARNS, does NOT fail (no date bomb)" 0 "has passed" "::error" -- G "$f"
  check "already passed, --findings marks it overdue" 0 "overdue" "" -- G --findings "$f"
  rule advisory "$in10" > "$f"
  check "due in 10 days: pre-cliff warning (14d window)" 0 "::warning" "::error" -- G "$f"
  check "GATE_GRADUATION_WARN_DAYS=1 silences a 10-day date" 0 "" "::warning" -- env GATE_GRADUATION_WARN_DAYS=1 bash "$self" --today "$T" "$f"

  # --- touched: the PR that edits the rule must decide ----------------------------------
  # run-gates.py hands every gate a private GIT_INDEX_FILE; the fixture repo must not use it.
  unset GIT_INDEX_FILE GIT_DIR GIT_WORK_TREE
  repo="$td/repo"; mkdir -p "$repo"
  gi() { git -C "$repo" -c user.email=t@t -c user.name=t -c commit.gpgsign=false "$@" >/dev/null 2>&1; }
  touchcase() { local label="$1" date="$2" edit="$3" want="$4" sub="$5" nosub="$6"
    rm -rf "$repo"; mkdir -p "$repo"; gi init -q
    rule advisory "$date" > "$repo/rules.yaml"; gi add rules.yaml; gi commit -qm base
    case "$edit" in
      a) sed -i.bak 's/detect: x/detect: x2/' "$repo/rules.yaml" ;;
      b) sed -i.bak 's/detect: y/detect: y2/' "$repo/rules.yaml" ;;
    esac
    rm -f "$repo/rules.yaml.bak"; gi commit -qam edit
    check "$label" "$want" "$sub" "$nosub" -- bash -c "cd '$repo' && bash '$self' --today $T --diff-base HEAD~1 rules.yaml"; }
  touchcase "passed + PR touches the rule: FAILS" "$past" a 1 "touches rule rule_a" ""
  touchcase "passed + PR touches ANOTHER rule: only warns" "$past" b 0 "has passed" "::error"
  touchcase "due in 3 + PR touches the rule: FAILS" "$in3" a 1 "touches rule rule_a" ""
  touchcase "due in 30 + PR touches the rule: clean" "$in30" a 0 "" "::error"
  check "an unresolvable --diff-base fails loud, never reads as untouched" 1 "cannot diff" "" -- \
    bash -c "cd '$repo' && bash '$self' --today $T --diff-base deadbeefdeadbeef rules.yaml"

  if [ "$fails" -gt 0 ]; then echo "self-test FAILED ($fails of $n case(s))" >&2; exit 1; fi
  echo "self-test ok: gate-graduation guard is falsifiable ($n cases, today pinned to $T)"
  exit 0
fi

# --- arguments ------------------------------------------------------------------------
warn_days=""; rules=""; today=""; diff_base=""; findings=0
while [ $# -gt 0 ]; do
  case "$1" in
    --warn-days)   warn_days="${2:-}"; shift 2 ;;
    --warn-days=*) warn_days="${1#*=}"; shift ;;
    --today)       today="${2:-}"; shift 2 ;;
    --diff-base)   diff_base="${2:-}"; shift 2 ;;
    --findings)    findings=1; shift ;;
    -*)            echo "::error::check-gate-graduation: unknown option $1" >&2; exit 1 ;;
    *)             rules="$1"; shift ;;
  esac
done
rules="${rules:-openbank-libs/governance/rules.yaml}"
[ -f "$rules" ] || { echo "::error::check-gate-graduation: $rules not found" >&2; exit 1; }
if [ -n "$warn_days" ]; then
  case "$warn_days" in ''|*[!0-9]*) echo "::error::check-gate-graduation: --warn-days needs a non-negative integer, got '$warn_days'" >&2; exit 1 ;; esac
fi
today="${today:-$(date -u +%Y-%m-%d)}"
valid_iso "$today" || { echo "::error::check-gate-graduation: --today must be a real YYYY-MM-DD date, got '$today'" >&2; exit 1; }
soon_days="${GATE_GRADUATION_WARN_DAYS:-14}"
touch_days="${GATE_GRADUATION_TOUCH_DAYS:-7}"
for v in "$soon_days" "$touch_days"; do
  case "$v" in ''|*[!0-9]*) echo "::error::check-gate-graduation: GATE_GRADUATION_WARN_DAYS / GATE_GRADUATION_TOUCH_DAYS must be non-negative integers" >&2; exit 1 ;; esac
done
soon_horizon="$(add_days "$today" "$soon_days")"
touch_horizon="$(add_days "$today" "$touch_days")"
[ -n "$warn_days" ] && horizon="$(add_days "$today" "$warn_days")"

# --- parse ----------------------------------------------------------------------------
# One record per advisory/planned rule:
#   enforced_line <TAB> date|MISSING|MALFORMED:<raw> <TAB> date_line <TAB> key_line <TAB> end_line <TAB> name
# key_line is the nearest preceding mapping key indented LESS than `enforced:`; end_line is
# the last line before the next key at or above the key's own indent. The pair is the rule's
# block, which is what "a PR touches this rule" is measured against.
findings_tsv="$(mktemp)"; trap 'rm -f "$findings_tsv"' EXIT
awk '
  function ind(s) { match(s, /^ */); return RLENGTH }
  { line[NR] = $0 }
  /^[[:space:]]*($|#)/ { next }
  {
    cur = ind($0)
    # close any open rule block whose key indent is >= this line indent
    for (i = 1; i <= nrec; i++) if (rec_end[i] == 0 && NR > rec_key[i] && cur <= rec_kind[i]) rec_end[i] = lastnb
    if ($0 ~ /^ *[A-Za-z0-9_.-]+:[[:space:]]*(#.*)?$/) { keyl[cur] = NR; keyn[cur] = $0; for (k in keyl) if (k + 0 > cur) delete keyl[k] }
    lastnb = NR
  }
  /enforced:[[:space:]]*(advisory|planned)([[:space:]]|$|#)/ {
    if (pending) emit("MISSING", 0)
    pending = NR; pind = ind($0)
    best = -1; for (k in keyl) if (k + 0 < pind && k + 0 > best) best = k + 0
    nrec++; rec_key[nrec] = (best >= 0 ? keyl[best] : NR); rec_kind[nrec] = (best >= 0 ? best : pind)
    nm = (best >= 0 ? keyn[best] : "?"); sub(/^ */, "", nm); sub(/:.*/, "", nm); rec_name[nrec] = nm
    rec_enf[nrec] = NR; rec_end[nrec] = 0
    next
  }
  pending && /target_enforce_date:/ {
    v = $0; sub(/.*target_enforce_date:[[:space:]]*/, "", v); sub(/[[:space:]]*#.*/, "", v); gsub(/"|\047/, "", v)
    if (v ~ /^[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]$/) emit(v, NR); else emit("MALFORMED:" v, NR)
    next
  }
  pending && (NR - pending > 3) { emit("MISSING", 0) }
  function emit(d, dl) { rec_date[nrec] = d; rec_dl[nrec] = dl; pending = 0 }
  END {
    if (pending) emit("MISSING", 0)
    for (i = 1; i <= nrec; i++) {
      e = (rec_end[i] ? rec_end[i] : lastnb)
      printf "%d\t%s\t%d\t%d\t%d\t%s\n", rec_enf[i], rec_date[i], rec_dl[i], rec_key[i], e, rec_name[i]
    }
  }
' "$rules" > "$findings_tsv"

# Calendar validation lives in bash (date round-trip); awk only checked the shape.
fail=0; checked=0; due=0; upcoming=0; malformed=0
tsv_out=""
while IFS=$'\t' read -r enf date dl key end name; do
  if [ "${date#MALFORMED:}" = "$date" ] && [ "$date" != "MISSING" ] && ! valid_iso "$date"; then
    date="MALFORMED:$date"
  fi
  case "$date" in MALFORMED:*)
    echo "::error file=$rules,line=${dl}::rule $name: target_enforce_date '${date#MALFORMED:}' is MALFORMED — it must be a real YYYY-MM-DD date (ADR-0144). This is content, not a deadline, so it fails in every lane."
    malformed=$((malformed + 1)); fail=1 ;;
  esac
  tsv_out+="$enf"$'\t'"$date"$'\t'"$dl"$'\t'"$key"$'\t'"$end"$'\t'"$name"$'\n'
done < "$findings_tsv"
printf '%s' "$tsv_out" > "$findings_tsv"

if [ "$findings" -eq 1 ]; then
  # Machine output for propose-governance-date-move.py. Never decides anything itself.
  [ "$malformed" -gt 0 ] && exit 1
  while IFS=$'\t' read -r enf date dl key end name; do
    [ -n "$enf" ] || continue
    state=ok
    if [ "$date" = "MISSING" ]; then state=missing
    elif [[ "$date" < "$today" ]]; then state=overdue
    elif [[ ! "$date" > "$touch_horizon" ]]; then state=due; fi
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$name" "$date" "$dl" "$key" "$end" "$enf" "$state"
  done < "$findings_tsv"
  exit 0
fi

# Lines the PR changed in $rules (new-side line numbers; a pure deletion counts as its
# neighbour). Empty base = no PR context (push to main, local run): nothing is "touched".
touched=""
diff_base="${diff_base:-}"
if [ -n "$diff_base" ]; then
  if ! hunks="$(git diff -U0 "${diff_base}...HEAD" -- "$rules" 2>&1)"; then
    echo "::error::check-gate-graduation: cannot diff $rules against '$diff_base' — not a verdict about any rule: $hunks" >&2
    exit 1
  fi
  touched="$(printf '%s\n' "$hunks" | awk '/^@@/ { s = $3; sub(/^\+/, "", s); split(s, a, ","); st = a[1] + 0; c = (a[2] == "" ? 1 : a[2] + 0); if (c == 0) { print st; print st + 1 } else for (i = 0; i < c; i++) print st + i }')"
fi
is_touched() { local k="$1" e="$2" l
  for l in $touched; do [ "$l" -ge "$k" ] && [ "$l" -le "$e" ] && return 0; done; return 1; }

while IFS=$'\t' read -r enf date dl key end name; do
  [ -n "$enf" ] || continue
  checked=$((checked + 1))
  case "$date" in MALFORMED:*) continue ;; esac
  if [ -n "$warn_days" ]; then
    # WARN MODE: a horizon report. Never fails on a date (malformed already failed above).
    if [ "$date" = "MISSING" ]; then
      echo "  $rules:$enf  (no target_enforce_date — see the enforcing run)"; due=$((due + 1))
    elif [[ "$date" < "$today" ]]; then
      echo "  $rules:$enf  $date  ALREADY PASSED"; due=$((due + 1))
    elif [[ ! "$date" > "$horizon" ]]; then
      echo "  $rules:$enf  $date  due within ${warn_days}d"; due=$((due + 1))
    fi
    continue
  fi
  if [ "$date" = "MISSING" ]; then
    echo "::error file=$rules,line=$enf::advisory/planned rule $name has no target_enforce_date within 3 lines (ADR-0144: a rule may not be added without one)."
    fail=1; continue
  fi
  near=0; [[ ! "$date" > "$touch_horizon" ]] && near=1
  if [ "$near" -eq 1 ] && is_touched "$key" "$end"; then
    if [[ "$date" < "$today" ]]; then what="has passed"; else what="is within ${touch_days} days"; fi
    echo "::error file=$rules,line=$enf::this PR touches rule $name, whose target_enforce_date $date $what while it is still advisory/planned (ADR-0144). Decide in this PR: graduate it to enforce/block, or move the date forward with a one-line reason."
    fail=1
  elif [[ "$date" < "$today" ]]; then
    echo "::warning file=$rules,line=$enf::rule $name: target_enforce_date $date has passed and it is still advisory/planned (ADR-0144). Not failing this run — a date passing is not a change this PR made (amendment 2026-12-02); governance-horizon-watch has proposed a NEEDS DECISION date move. A PR that touches this rule fails until it decides."
    upcoming=$((upcoming + 1))
  elif [[ ! "$date" > "$soon_horizon" ]]; then
    echo "::warning file=$rules,line=$enf::target_enforce_date $date is within ${soon_days} days and rule $name is still advisory/planned. Any PR touching it within ${touch_days} days of the date must decide (ADR-0144). Graduate it, or move the date with a one-line reason."
    upcoming=$((upcoming + 1))
  fi
done < "$findings_tsv"

if [ -n "$warn_days" ]; then
  echo "check-gate-graduation --warn-days $warn_days: $due of $checked advisory/planned rule(s) due on or before $horizon (today $today)."
  exit "$fail"
fi
[ "$upcoming" -gt 0 ] && echo "check-gate-graduation: $upcoming rule(s) passed or due within ${soon_days} days (warnings above)."
echo "check-gate-graduation: $checked advisory/planned rule(s) checked (today $today), $( [ "$fail" -eq 0 ] && echo "all carry a live or undecided-but-untouched target_enforce_date." || echo "VIOLATIONS above." )"
exit "$fail"
