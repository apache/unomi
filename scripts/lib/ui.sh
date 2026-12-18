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
# Terminal output shared by the build and release scripts: colours and symbols
# that fall back to plain text, lines that are also copied to a log file, and
# duration and clock formatting.
#
# Source it; it sets no shell options and installs no traps. Works with bash 3.2
# (macOS) and under "set -euo pipefail".
#
#   C_RESET C_BOLD C_DIM C_RED C_GREEN C_YELLOW C_BLUE C_CYAN  colours, or empty
#   S_OK S_WARN S_FAIL S_SKIP S_RUN S_INFO S_DOT S_ARROW S_GE  symbols
#   SPINNER                                                     spinner frames
#   IS_TTY                                                      true when stdout is a terminal
#   RUN_LOG              when set, out and err also append a plain copy there

# The variables set here are used by the scripts that source this file.
# shellcheck disable=SC2034
true

if [ -n "${UNOMI_UI_LIB_LOADED:-}" ]; then
  return 0
fi
UNOMI_UI_LIB_LOADED=1

RUN_LOG="${RUN_LOG:-}"

# Sets colours and symbols for the current stdout. Called once when sourced;
# call it again after redirecting stdout.
ui_detect() {
  IS_TTY=false
  if [ -t 1 ]; then IS_TTY=true; fi
  C_RESET="" C_BOLD="" C_DIM="" C_RED="" C_GREEN="" C_YELLOW="" C_BLUE="" C_CYAN=""
  if [ "${IS_TTY}" = true ] && [ -z "${NO_COLOR:-}" ] && [ "${TERM:-dumb}" != dumb ]; then
    C_RESET=$'\033[0m' C_BOLD=$'\033[1m' C_DIM=$'\033[2m' C_RED=$'\033[31m'
    C_GREEN=$'\033[32m' C_YELLOW=$'\033[33m' C_BLUE=$'\033[34m' C_CYAN=$'\033[36m'
  fi
  case "${LC_ALL:-${LC_CTYPE:-${LANG:-}}}" in
    *UTF-8*|*utf-8*|*UTF8*|*utf8*)
      S_OK="✓" S_WARN="!" S_FAIL="✗" S_SKIP="–" S_RUN="▸" S_INFO="i" S_DOT="·" S_ARROW="→" S_GE="≥"
      SPINNER=(⠋ ⠙ ⠹ ⠸ ⠼ ⠴ ⠦ ⠧ ⠇ ⠏) ;;
    *)
      S_OK="ok" S_WARN="!" S_FAIL="x" S_SKIP="-" S_RUN=">" S_INFO="i" S_DOT="-" S_ARROW="->" S_GE=">="
      # shellcheck disable=SC1003 # a backslash spinner frame
      SPINNER=('|' '/' '-' '\') ;;
  esac
}
ui_detect

# Plain text from here on, for output that goes to a log file.
plain_mode() {
  C_RESET="" C_BOLD="" C_DIM="" C_RED="" C_GREEN="" C_YELLOW="" C_BLUE="" C_CYAN=""
  IS_TTY=false
  RUN_LOG=""
}

strip_ansi() {
  LC_ALL=C command sed $'s/\033\\[[0-9;?]*[A-Za-z]//g' || true
}

# Prints a line, and keeps a plain copy in RUN_LOG. Output must never stop a
# script: a closed terminal or a broken pipe is ignored here.
out() {
  printf '%s\n' "$*" 2>/dev/null || true
  if [ -n "${RUN_LOG}" ]; then
    { printf '%s\n' "$*" | strip_ansi >> "${RUN_LOG}"; } 2>/dev/null || true
  fi
  return 0
}

err() {
  printf '%s\n' "$*" >&2 2>/dev/null || true
  if [ -n "${RUN_LOG}" ]; then
    { printf '%s\n' "$*" | strip_ansi >> "${RUN_LOG}"; } 2>/dev/null || true
  fi
  return 0
}

clear_line() {
  if [ "${IS_TTY}" = true ]; then printf '\r\033[K' 2>/dev/null || true; fi
  return 0
}

hide_cursor() {
  if [ "${IS_TTY}" = true ]; then printf '\033[?25l' 2>/dev/null || true; fi
  return 0
}

show_cursor() {
  if [ "${IS_TTY}" = true ]; then printf '\033[?25h' 2>/dev/null || true; fi
  return 0
}

# A heading, with optional dimmed details after it.
section() {
  out ""
  out "${C_BOLD}$1${C_RESET}${2:+  ${C_DIM}$2${C_RESET}}"
}

note() {
  out "  ${C_DIM}$*${C_RESET}"
}

die() {
  clear_line
  err "${C_RED}${S_FAIL}${C_RESET} $*"
  exit 1
}

# Shown in front of paths under the home directory.
TILDE='~'

pretty_path() {
  local path="$1"
  case "${path}" in
    "$(pwd)"/*) path="${path#"$(pwd)"/}" ;;
    "${HOME}"/*) path="${TILDE}/${path#"${HOME}"/}" ;;
  esac
  printf '%s' "${path}"
}

# 45s, 12m05s, 2h03m
fmt_dur() {
  local s="${1:-0}"
  if [ "${s}" -ge 3600 ]; then
    printf '%dh%02dm' $((s / 3600)) $((s % 3600 / 60))
  elif [ "${s}" -ge 60 ]; then
    printf '%dm%02ds' $((s / 60)) $((s % 60))
  else
    printf '%ds' "${s}"
  fi
}

# Estimates are rough: whole minutes are enough.
fmt_est() {
  local s="${1:-0}"
  if [ "${s}" -ge 3600 ]; then
    printf '%dh%02dm' $((s / 3600)) $((s % 3600 / 60))
  elif [ "${s}" -ge 60 ]; then
    printf '%dm' $(((s + 30) / 60))
  else
    printf '%ds' "${s}"
  fi
}

# The local time of an epoch, with the day when it is more than 12 hours away.
fmt_clock() {
  local epoch="$1" format="%H:%M"
  if [ $((epoch - $(date +%s))) -gt 43200 ]; then format="%a %H:%M"; fi
  date -r "${epoch}" "+${format}" 2>/dev/null || date -d "@${epoch}" "+${format}" 2>/dev/null || printf '%s' '--:--'
}
