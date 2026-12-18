#!/usr/bin/env bash
################################################################################
#
#    Licensed to the Apache Software Foundation (ASF) under one or more
#    contributor license agreements.  See the NOTICE file distributed with
#    this work for additional information regarding copyright ownership.
#    The ASF licenses this file to You under the Apache License, Version 2.0
#    (the "License"); you may not use this file except in compliance with
#    the License.  You may obtain a copy of the License at
#
#       http://www.apache.org/licenses/LICENSE-2.0
#
#    Unless required by applicable law or agreed to in writing, software
#    distributed under the License is distributed on an "AS IS" BASIS,
#    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#    See the License for the specific language governing permissions and
#    limitations under the License.
#
################################################################################
#
# Timed steps with progress and ETAs learned from earlier runs.
#
# Each step's duration is appended to a TSV file, keyed by a hash of the
# machine's hardware. Estimates use the median of the last complete runs of the
# same step on the same machine, then on other machines, then a default.
#
# Requires ui.sh and sys.sh. Configure before use:
#
#   STEPS_STATS_FILE   where durations are recorded (required to record or estimate)
#   STEPS_LABEL        free text stored with each record (a version, a build mode)
#   STEPS_STATE_FILE   optional: steps listed there are done; enables resume
#   STEPS_LOG_DIR      where step logs go (required by step)
#   STEPS_FN_PREFIX    step "foo-bar" runs function ${STEPS_FN_PREFIX}foo_bar (default do_)
#   STEPS_VERBOSE      true: stream step output instead of showing a progress line
#   STEPS_WINDOW       how many recent runs the median uses (default 5)
#   STEPS_HEARTBEAT    seconds between progress lines when not on a terminal (default 300)
#
# Hooks, which the caller may redefine after sourcing:
#
#   steps_default_estimate NAME   seconds to assume without history (default 600)
#   steps_foreground NAME         succeed to run the step attached to the terminal
#   steps_before_step NAME        runs before each step that is not done yet
#   steps_after_step NAME         runs after each successful step
#   steps_on_failure NAME         runs after a failed step, before exiting

# The variables set here are used by the scripts that source this file.
# shellcheck disable=SC2034
true

if [ -n "${UNOMI_STEPS_LIB_LOADED:-}" ]; then
  return 0
fi
UNOMI_STEPS_LIB_LOADED=1

STEPS_STATS_FILE="${STEPS_STATS_FILE:-}"
STEPS_LABEL="${STEPS_LABEL:-}"
STEPS_STATE_FILE="${STEPS_STATE_FILE:-}"
STEPS_LOG_DIR="${STEPS_LOG_DIR:-}"
STEPS_FN_PREFIX="${STEPS_FN_PREFIX:-do_}"
STEPS_VERBOSE="${STEPS_VERBOSE:-false}"
STEPS_WINDOW="${STEPS_WINDOW:-5}"
STEPS_HEARTBEAT="${STEPS_HEARTBEAT:-300}"

steps_default_estimate() { echo 600; }
steps_foreground() { return 1; }
steps_before_step() { :; }
steps_after_step() { :; }
steps_on_failure() { :; }

# The default stats file for a tool: $XDG_STATE_HOME/<tool>/step-times.tsv
steps_stats_path() {
  printf '%s/%s/step-times.tsv' "${XDG_STATE_HOME:-${HOME}/.local/state}" "$1"
}

# ---------------------------------------------------------------------------
# State

is_done() {
  [ -n "${STEPS_STATE_FILE}" ] && [ -f "${STEPS_STATE_FILE}" ] && grep -qx "$1" "${STEPS_STATE_FILE}"
}

mark_done() {
  if [ -n "${STEPS_STATE_FILE}" ]; then echo "$1" >> "${STEPS_STATE_FILE}"; fi
}

# ---------------------------------------------------------------------------
# Timings

MACHINE_ID=""
MACHINE_DESC=""

detect_machine() {
  local cpu cores memory
  case "$(uname -s)" in
    Darwin)
      cpu="$(sysctl -n machdep.cpu.brand_string 2>/dev/null || echo unknown)"
      cores="$(sysctl -n hw.ncpu 2>/dev/null || echo 0)"
      ;;
    *)
      cpu="$(sed -n 's/^model name[[:space:]]*:[[:space:]]*//p' /proc/cpuinfo 2>/dev/null | sed -n 1p)"
      cores="$(nproc 2>/dev/null || echo 0)"
      ;;
  esac
  memory=$(( $(total_memory_mb || echo 0) / 1024 ))
  MACHINE_DESC="${cpu:-unknown CPU}, ${cores} cores, ${memory} GB, $(uname -m)"
  if command -v shasum >/dev/null 2>&1; then
    MACHINE_ID="$(printf '%s' "${MACHINE_DESC}" | shasum | cut -c1-12)"
  else
    MACHINE_ID="$(printf '%s' "${MACHINE_DESC}" | sha1sum | cut -c1-12)"
  fi
}

# Only "full" times feed the estimates. Steps finished after an earlier failed
# attempt are recorded as "resumed": they only did part of the work. Steps that
# ran attached to the terminal because they may ask for a password are recorded
# as "prompted": their time includes waiting for the answer. Never fails the caller.
record_time() {
  local name="$1" seconds="$2" kind="${3:-full}"
  [ -n "${STEPS_STATS_FILE}" ] || return 0
  if is_done "${name}-failed"; then kind=resumed; fi
  if [ -z "${MACHINE_ID}" ]; then detect_machine; fi
  mkdir -p "$(dirname "${STEPS_STATS_FILE}")" 2>/dev/null || return 0
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$(date +%Y-%m-%dT%H:%M:%S)" "${MACHINE_ID}" "${STEPS_LABEL}" \
    "${name}" "${seconds}" "${kind}" >> "${STEPS_STATS_FILE}" 2>/dev/null || true
}

median() {
  sort -n | awk '{ v[NR] = $1 } END { if (NR == 0) exit; print (NR % 2) ? v[(NR + 1) / 2] : int((v[NR / 2] + v[NR / 2 + 1]) / 2) }'
}

# Complete-run durations of a step: "here" for this machine, "elsewhere" for others.
steps_history() {
  local name="$1" where="$2"
  [ -f "${STEPS_STATS_FILE}" ] || return 0
  awk -F'\t' -v m="${MACHINE_ID}" -v s="${name}" -v w="${where}" \
    '$4 == s && $6 == "full" && ((w == "here") == ($2 == m)) { print $5 }' "${STEPS_STATS_FILE}"
}

# Prints "SECONDS<TAB>where the estimate comes from".
estimate() {
  local name="$1" values count
  if [ -z "${MACHINE_ID}" ]; then detect_machine; fi
  values="$(steps_history "${name}" here | tail -n "${STEPS_WINDOW}")"
  if [ -n "${values}" ]; then
    count="$(printf '%s\n' "${values}" | grep -c .)"
    printf '%s\t%s\n' "$(printf '%s\n' "${values}" | median)" "median of ${count} run(s) here"
    return
  fi
  values="$(steps_history "${name}" elsewhere | tail -n "${STEPS_WINDOW}")"
  if [ -n "${values}" ]; then
    count="$(printf '%s\n' "${values}" | grep -c .)"
    printf '%s\t%s\n' "$(printf '%s\n' "${values}" | median)" "median of ${count} run(s) on other machines"
    return
  fi
  printf '%s\t%s\n' "$(steps_default_estimate "${name}")" "rough default, no history yet"
}

# A table of recorded durations for the given steps on this machine.
show_stats() {
  local title="$1" name values count line
  shift
  detect_machine
  section "${title}" "machine ${MACHINE_ID}: ${MACHINE_DESC}"
  if [ ! -s "${STEPS_STATS_FILE}" ]; then
    note "No timings recorded yet in $(pretty_path "${STEPS_STATS_FILE}")."
    return
  fi
  out "  ${C_DIM}$(printf '%-24s %5s  %-9s %-9s %-9s %-9s' step runs median fastest slowest last)${C_RESET}"
  for name in "$@"; do
    values="$(steps_history "${name}" here)"
    [ -n "${values}" ] || continue
    count="$(printf '%s\n' "${values}" | grep -c .)"
    line="$(printf '%-24s %5s  %-9s %-9s %-9s %-9s' "${name}" "${count}" \
      "$(fmt_dur "$(printf '%s\n' "${values}" | tail -n "${STEPS_WINDOW}" | median)")" \
      "$(fmt_dur "$(printf '%s\n' "${values}" | sort -n | sed -n 1p)")" \
      "$(fmt_dur "$(printf '%s\n' "${values}" | sort -n | tail -n 1)")" \
      "$(fmt_dur "$(printf '%s\n' "${values}" | tail -n 1)")")"
    out "  ${line}"
  done
  count="$(awk -F'\t' -v m="${MACHINE_ID}" '$2 != m' "${STEPS_STATS_FILE}" | grep -c . || true)"
  note "Medians use the last ${STEPS_WINDOW} complete runs. ${count} record(s) from other machines."
  note "File: $(pretty_path "${STEPS_STATS_FILE}")"
}

# ---------------------------------------------------------------------------
# Plan and progress

PLAN_NAMES=()
PLAN_SECS=()
PLAN_NOTES=()
PLAN_DONE=()
RUN_START_EPOCH="$(date +%s)"
RUN_START_SECONDS=${SECONDS}
CURRENT_STEP=""
CURRENT_STEP_START=0
STEP_PID=""
STEP_REPORTED=false
STEP_LOG=""
SUMMARY=()

build_plan() {
  local name line
  PLAN_NAMES=() PLAN_SECS=() PLAN_NOTES=() PLAN_DONE=()
  for name in "$@"; do
    line="$(estimate "${name}")"
    PLAN_NAMES+=("${name}")
    PLAN_SECS+=("${line%%$'\t'*}")
    PLAN_NOTES+=("${line#*$'\t'}")
    if is_done "${name}"; then PLAN_DONE+=(1); else PLAN_DONE+=(0); fi
  done
}

plan_index() {
  local i
  for i in "${!PLAN_NAMES[@]}"; do
    if [ "${PLAN_NAMES[$i]}" = "$1" ]; then echo "${i}"; return; fi
  done
  echo -1
}

plan_remaining() {
  local i total=0
  for i in "${!PLAN_NAMES[@]}"; do
    if [ "${PLAN_DONE[$i]}" -eq 0 ]; then total=$((total + PLAN_SECS[i])); fi
  done
  echo "${total}"
}

show_plan() {
  local i remaining state
  remaining="$(plan_remaining)"
  section "Plan" "${#PLAN_NAMES[@]} steps ${S_DOT} about $(fmt_est "${remaining}") ${S_DOT} done around $(fmt_clock $(($(date +%s) + remaining)))"
  for i in "${!PLAN_NAMES[@]}"; do
    if [ "${PLAN_DONE[$i]}" -eq 1 ]; then
      state="${C_DIM}done in an earlier run${C_RESET}"
    else
      state="$(printf '~%-7s' "$(fmt_est "${PLAN_SECS[$i]}")") ${C_DIM}${PLAN_NOTES[$i]}${C_RESET}"
    fi
    out "  $(printf '%2d  %-16s' $((i + 1)) "${PLAN_NAMES[$i]}") ${state}"
  done
}

# "1h12m / ~2h00m · 58% · ETA 14:12" for the running step.
progress_text() {
  local index="$1" elapsed="$2" i est total=0 done_work=0 remaining=0 percent eta over=""
  est="${PLAN_SECS[$index]}"
  for i in "${!PLAN_NAMES[@]}"; do
    total=$((total + PLAN_SECS[i]))
    if [ "${PLAN_DONE[$i]}" -eq 1 ]; then
      done_work=$((done_work + PLAN_SECS[i]))
    elif [ "${i}" -ne "${index}" ]; then
      remaining=$((remaining + PLAN_SECS[i]))
    fi
  done
  if [ "${elapsed}" -lt "${est}" ]; then
    done_work=$((done_work + elapsed))
    remaining=$((remaining + est - elapsed))
  else
    done_work=$((done_work + est))
    over="${S_GE}"
  fi
  percent=$((total > 0 ? done_work * 100 / total : 0))
  if [ "${percent}" -gt 99 ]; then percent=99; fi
  eta="$(fmt_clock $((RUN_START_EPOCH + SECONDS - RUN_START_SECONDS + remaining)))"
  printf '%s / ~%s %s %d%% %s ETA %s%s' "$(fmt_dur "${elapsed}")" "$(fmt_est "${est}")" "${S_DOT}" "${percent}" "${S_DOT}" "${over}" "${eta}"
}

# What the step is doing now, from the end of its log: the Maven module being
# built when there is one, otherwise the last line written.
step_detail() {
  local log="$1" line=""
  [ -s "${log}" ] || return 0
  # Logs hold arbitrary bytes: under a UTF-8 locale BSD tr and sed stop with
  # "Illegal byte sequence", so they run in the C locale. This only feeds the
  # progress line, so it must never fail the caller.
  line="$(tail -c 65536 "${log}" 2>/dev/null | LC_ALL=C tr -d '\r' \
    | LC_ALL=C sed -n -E 's/.*Building (.+[^ ]) +\[([0-9]+\/[0-9]+)\].*/\2 \1/p' | tail -n 1 \
    | LC_ALL=C sed -E 's/ [0-9][0-9.]*(-SNAPSHOT)?$//; s/Apache Unomi :: //g')" || line=""
  if [ -n "${line}" ]; then
    printf '%s [%s]' "${line#* }" "${line%% *}"
  else
    # shellcheck disable=SC2016 # $ is sed's last-line address
    tail -c 4096 "${log}" 2>/dev/null | LC_ALL=C tr -d '\r' | LC_ALL=C sed -n '/[^[:space:]]/h; ${x;p;}' \
      | LC_ALL=C sed -E 's/^\[(INFO|WARNING)\] //; s/^\+ \(in [^)]*\) //' || true
  fi
  return 0
}

draw_progress() {
  local num="$1" name="$2" text="$3" detail="$4" frame="$5" width line
  width="$(tput cols 2>/dev/null || echo 100)"
  case "${width}" in ''|*[!0-9]*) width=100 ;; esac
  if [ "${width}" -lt 20 ]; then width=100; fi
  line="$(printf '[%d/%d] %-16s %s' "${num}" "${#PLAN_NAMES[@]}" "${name}" "${text}")"
  if [ -n "${detail}" ]; then line="${line} ${S_DOT} ${detail}"; fi
  line="${line:0:$((width - 5))}"
  printf '\r\033[K  %s %s' "${C_CYAN}${SPINNER[$((frame % ${#SPINNER[@]}))]}${C_RESET}" "${line}"
}

watch_step() {
  local num="$1" name="$2" index="$3" frame=0 detail="" text="" elapsed beat=${SECONDS}
  hide_cursor
  while kill -0 "${STEP_PID}" 2>/dev/null; do
    elapsed=$((SECONDS - CURRENT_STEP_START))
    if [ "${IS_TTY}" = true ]; then
      # The progress line is cosmetic: nothing in it may stop the release.
      if [ $((frame % 5)) -eq 0 ]; then text="$(progress_text "${index}" "${elapsed}")" || text=""; fi
      if [ $((frame % 10)) -eq 0 ]; then detail="$(step_detail "${STEP_LOG}")" || detail=""; fi
      draw_progress "${num}" "${name}" "${text}" "${detail}" "${frame}" || true
      frame=$((frame + 1))
      sleep 0.2
    else
      if [ $((SECONDS - beat)) -ge "${STEPS_HEARTBEAT}" ]; then
        beat=${SECONDS}
        out "    ${S_DOT} ${name} $(progress_text "${index}" "${elapsed}" || true) ${S_DOT} $(step_detail "${STEP_LOG}" || true)" || true
      fi
      sleep 1
    fi
  done
  clear_line
  show_cursor
}

# Background jobs ignore Ctrl-C, so an interrupt handler has to stop them and
# everything they started.
kill_tree() {
  local child
  for child in $(pgrep -P "$1" 2>/dev/null || true); do
    kill_tree "${child}"
  done
  kill -TERM "$1" 2>/dev/null || true
}

# Stops the running step and everything it started, and waits for it, so no
# build keeps running after the script is gone. Safe to call more than once.
steps_kill_running() {
  local pid="${STEP_PID:-}" tries=0
  [ -n "${pid}" ] || return 0
  kill_tree "${pid}"
  while kill -0 "${pid}" 2>/dev/null && [ "${tries}" -lt 30 ]; do
    sleep 0.5
    tries=$((tries + 1))
  done
  if kill -0 "${pid}" 2>/dev/null; then
    kill_tree_hard "${pid}"
  fi
  wait "${pid}" 2>/dev/null || true
  STEP_PID=""
  return 0
}

kill_tree_hard() {
  local child
  for child in $(pgrep -P "$1" 2>/dev/null || true); do
    kill_tree_hard "${child}"
  done
  kill -KILL "$1" 2>/dev/null || true
}

# For an exit that did not go through step's own failure report (an error in
# the main shell, a signal): stops the step and records it as failed.
# Succeeds when there was such a step, so the caller can report it.
steps_abort() {
  steps_kill_running
  if [ -n "${CURRENT_STEP:-}" ] && [ "${STEP_REPORTED}" != true ]; then
    mark_done "${CURRENT_STEP}-failed" || true
    STEP_REPORTED=true
    return 0
  fi
  return 1
}

# Bash turns set -e off for everything run under an if, a while, ! or before
# && or ||, even in subshells that set it again. A step started from there
# would ignore its own failures, so refuse to run it.
steps_require_errexit() {
  if [ "$(set -e; false; echo ignored)" = ignored ]; then
    err "Internal error: $1 was started where set -e does not apply (under an if or ||)."
    exit 70
  fi
}

# Runs one planned step: quietly with a progress line, or in the foreground
# when steps_foreground says so or STEPS_VERBOSE is true. Exits on failure.
step() {
  local name="$1" index num est status took fn kind
  index="$(plan_index "${name}")"
  num=$((index + 1))
  if is_done "${name}"; then
    out "  ${C_DIM}${S_OK} [${num}/${#PLAN_NAMES[@]}] $(printf '%-16s' "${name}") done in an earlier run${C_RESET}"
    return 0
  fi
  steps_before_step "${name}"
  fn="${STEPS_FN_PREFIX}${name//-/_}"
  est="${PLAN_SECS[$index]}"
  STEP_LOG="${STEPS_LOG_DIR}/$(printf '%02d' "${num}")-${name}.log"
  steps_require_errexit "${name}"
  CURRENT_STEP="${name}"
  CURRENT_STEP_START=${SECONDS}
  STEP_REPORTED=false
  kind=full
  if steps_foreground "${name}"; then kind=prompted; fi
  if [ "${STEPS_VERBOSE}" = true ] || [ "${kind}" = prompted ]; then
    out "  ${C_CYAN}${S_RUN}${C_RESET} $(printf '[%d/%d] %-16s' "${num}" "${#PLAN_NAMES[@]}" "${name}") ${C_DIM}$(progress_text "${index}" 0)${C_RESET}"
    # Neither in an if nor before || : there set -e is off inside the step,
    # and a failed command in the middle of it would go unnoticed.
    set +e
    ( ( set -e; plain_mode; ERR_LEVEL=${BASH_SUBSHELL}; "${fn}" ); echo $? > "${STEP_LOG}.status" ) 2>&1 | tee -a "${STEP_LOG}"
    set -e
    status="$(cat "${STEP_LOG}.status" 2>/dev/null || echo 1)"
    rm -f "${STEP_LOG}.status"
  else
    ( set -e; plain_mode; ERR_LEVEL=${BASH_SUBSHELL}; "${fn}" ) >> "${STEP_LOG}" 2>&1 < /dev/null &
    STEP_PID=$!
    watch_step "${num}" "${name}" "${index}"
    if wait "${STEP_PID}"; then status=0; else status=$?; fi
    STEP_PID=""
  fi
  took=$((SECONDS - CURRENT_STEP_START))

  if [ "${status}" -ne 0 ]; then
    STEP_REPORTED=true
    mark_done "${name}-failed"
    err "  ${C_RED}${S_FAIL} [${num}/${#PLAN_NAMES[@]}] $(printf '%-16s' "${name}") failed after $(fmt_dur "${took}")${C_RESET}"
    if [ "${STEPS_VERBOSE}" != true ]; then
      err ""
      tail -n 25 "${STEP_LOG}" | LC_ALL=C command sed 's/^/    /' >&2 || true
    fi
    err ""
    err "  ${C_DIM}Full log:${C_RESET} $(pretty_path "${STEP_LOG}")"
    steps_on_failure "${name}"
    exit "${status}"
  fi

  # Recorded first: whatever happens next, a resumed run must not repeat it.
  mark_done "${name}"
  CURRENT_STEP=""
  record_time "${name}" "${took}" "${kind}" || true
  PLAN_DONE[index]=1
  SUMMARY+=("${name}|${took}|${est}")
  steps_after_step "${name}"
  out "  ${C_GREEN}${S_OK}${C_RESET} $(printf '[%d/%d] %-16s' "${num}" "${#PLAN_NAMES[@]}" "${name}") $(printf '%-8s' "$(fmt_dur "${took}")") ${C_DIM}estimate $(fmt_est "${est}")${C_RESET}"
}

run_plan() {
  local name
  section "${1:-Steps}"
  for name in "${PLAN_NAMES[@]}"; do
    step "${name}"
  done
}

show_timing_summary() {
  local entry name took est total_took=0 total_est=0
  [ ${#SUMMARY[@]} -gt 0 ] || return 0
  section "Timings" "machine ${MACHINE_ID}"
  out "  ${C_DIM}$(printf '%-16s %-9s %-9s' step took estimate)${C_RESET}"
  for entry in "${SUMMARY[@]}"; do
    IFS='|' read -r name took est <<< "${entry}"
    total_took=$((total_took + took))
    total_est=$((total_est + est))
    out "  $(printf '%-16s %-9s %-9s' "${name}" "$(fmt_dur "${took}")" "$(fmt_est "${est}")")"
  done
  out "  ${C_BOLD}$(printf '%-16s %-9s %-9s' total "$(fmt_dur "${total_took}")" "$(fmt_est "${total_est}")")${C_RESET}"
  note "Recorded in $(pretty_path "${STEPS_STATS_FILE}"). The next runs on this machine estimate from it."
}
