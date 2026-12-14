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
# Apache Unomi release script: the steps before the PMC vote.
#
# It checks that everything a release needs is in place before anything is
# published, builds and stages the release, and can undo a cancelled release
# candidate so the same version can be released again. Promotion to Maven
# Central and the move to dist/release stay manual, after the vote passes.
#
# Each step's output goes to its own log file. Step durations are kept per
# machine, and later runs use them to estimate progress and finishing time.
#
# Run "./release.sh help" for commands and options.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SCRIPT_NAME="./$(basename "$0")"

GITBOX_URL="https://gitbox.apache.org/repos/asf/unomi.git"
GITHUB_REPO="apache/unomi"
NEXUS_URL="https://repository.apache.org"
NEXUS_RELEASES_ID="apache.releases.https"
NEXUS_SNAPSHOTS_ID="apache.snapshots.https"
NEXUS_PLUGIN="org.sonatype.plugins:nexus-staging-maven-plugin:1.7.0"
STAGING_PREFIX="orgapacheunomi-"
DIST_DEV_URL="https://dist.apache.org/repos/dist/dev/unomi"
DIST_RELEASE_URL="https://dist.apache.org/repos/dist/release/unomi"
KEYS_URL="https://downloads.apache.org/unomi/KEYS"
CENTRAL_URL="https://repo1.maven.org/maven2"
JIRA_URL="https://issues.apache.org/jira"
MIN_FREE_GB=30
# gpg-agent forgets the passphrase after these many seconds. The build signs at
# several points hours apart, so short values make it ask again mid-release.
MIN_GPG_CACHE_TTL=10800
MIN_GPG_MAX_CACHE_TTL=21600
STATS_FILE="${UNOMI_RELEASE_STATS:-${XDG_STATE_HOME:-${HOME}/.local/state}/unomi-release/step-times.tsv}"
# Runs of a step kept for its estimate.
STATS_WINDOW=5

ALL_CHECKS="tools java docker disk version branch snapshots tag git-push published staged staging vote maven-settings gpg keys svn-auth jira ci workdir"
LISTS_API="https://lists.apache.org/api/stats.lua?list=dev&domain=unomi.apache.org"
LISTS_THREAD_URL="https://lists.apache.org/thread"

usage() {
  cat <<EOF
Usage: ${SCRIPT_NAME} COMMAND --version VERSION [options]

Commands
  check      Check tools, credentials and release conditions. Changes nothing.
  run        check, then stage-1, close and stage-2: the whole pre-vote process.
  stage-1    check, build, verify the source release, tag and deploy to Nexus.
  close      Close the open Unomi staging repository so its files can be downloaded.
  stage-2    Copy the closed staging files to dist/dev for the vote.
  rollback   Undo a candidate that never went to a vote (a run that failed or was stopped).
  cancel     Undo a candidate whose vote was cancelled or failed, keeping its tag as TAG-rcN.
  stats      Show the step durations recorded on this machine. No --version needed.
  help       Show this help.

Options
  --version VERSION       Version to release, for example 4.0.2. Required.
  --branch BRANCH         Branch to release from. Default: master.
  --next-version VERSION  Next development version. Default: patch + 1, with -SNAPSHOT.
  --repo-id ID            Nexus staging repository, for example ${STAGING_PREFIX}1033.
  --gpg-key KEY           Key to sign with. Default: gpg's default key.
  --svn-username USER     dist.apache.org user. The password is read from SVN_PASSWORD.
  --work-dir DIR          Default: target/release/VERSION next to this script.
  --skip-check NAMES      Comma-separated checks to skip. Use with care.
  --resume                Continue a run that stopped. Finished steps are skipped.
  --fresh                 Archive a previous run that never reached release:prepare, and start again.
  --yes                   Answer yes to the confirmation.
  --non-interactive       Never prompt. Fail instead when an answer or a credential is missing.
  --verbose               Stream every command's output instead of a progress line.
  --dry-run               rollback and cancel: print what would be done, change nothing.
  --delete-tag            cancel: delete the tag instead of renaming it to TAG-rcN.
  --keep-tag              rollback: rename the tag to TAG-rcN instead of deleting it.
  --git-revert            rollback and cancel: revert the release commits with git instead of
                          mvn release:rollback, for example when poms changed since.

Checks
  ${ALL_CHECKS}

Rollback and cancel undo, in order: the Nexus staging repository (dropped), the
dist/dev directory (removed), the release tag, and the two maven-release-plugin
commits on the branch (reverted in one commit). They refuse to run once the
version is on dist/release or Maven Central. Afterwards, run the release again.

The branch and the tag are restored with mvn release:rollback, using the state
release:prepare left (kept in the work directory after release:prepare). When
that state is gone, it is regenerated with release:prepare -DdryRun on the commit
before the release commits, and checked against the poms of that commit. Poms
changed on the branch since the release would be overwritten, so the script then
stops; --git-revert reverts the release commits with git instead.

They differ in what the vote needs. Rollback is for a candidate nobody voted on:
it deletes the tag, and refuses while a vote for the version is open on dev@.
Cancel is for a candidate that went to a vote: it keeps the tag as TAG-rcN, as
was done for 4.0.0-rc1, because the vote thread refers to it. It needs a [VOTE]
thread on dev@, and prints a draft [CANCEL] email when the archive has no
[CANCEL] or [RESULT] for it yet. The script never sends email.

Progress estimates use the median of the last ${STATS_WINDOW} complete runs of each step on
the same hardware, recorded in ${STATS_FILE}
(set UNOMI_RELEASE_STATS to use another file).

Unattended example (the passphrase must already be cached by gpg-agent):
  SVN_PASSWORD=... ${SCRIPT_NAME} run --version 4.0.2 --branch master \\
      --gpg-key KEY_ID --svn-username ASF_ID --yes --non-interactive
EOF
}

# ---------------------------------------------------------------------------
# Arguments

COMMAND="${1:-help}"
if [ $# -gt 0 ]; then shift; fi
RELEASE_VERSION=""
BRANCH=""
NEXT_VERSION=""
REPO_ID=""
GPG_KEY=""
SVN_USERNAME="${SVN_USERNAME:-}"
WORK_DIR=""
SKIP_CHECKS=""
RESUME=false
FRESH=false
ASSUME_YES=false
NON_INTERACTIVE=false
VERBOSE=false
DRY_RUN=false
TAG_POLICY=""
GIT_REVERT=false

need_value() {
  if [ $# -lt 2 ] || [ -z "$2" ]; then
    echo "Option $1 needs a value." >&2
    exit 2
  fi
}

while [ $# -gt 0 ]; do
  case "$1" in
    --version) need_value "$@"; RELEASE_VERSION="$2"; shift 2 ;;
    --branch) need_value "$@"; BRANCH="$2"; shift 2 ;;
    --next-version) need_value "$@"; NEXT_VERSION="$2"; shift 2 ;;
    --repo-id) need_value "$@"; REPO_ID="$2"; shift 2 ;;
    --gpg-key) need_value "$@"; GPG_KEY="$2"; shift 2 ;;
    --svn-username) need_value "$@"; SVN_USERNAME="$2"; shift 2 ;;
    --work-dir) need_value "$@"; WORK_DIR="$2"; shift 2 ;;
    --skip-check) need_value "$@"; SKIP_CHECKS="${SKIP_CHECKS:+${SKIP_CHECKS},}$2"; shift 2 ;;
    --resume) RESUME=true; shift ;;
    --fresh) FRESH=true; shift ;;
    --yes) ASSUME_YES=true; shift ;;
    --non-interactive) NON_INTERACTIVE=true; shift ;;
    --verbose) VERBOSE=true; shift ;;
    --dry-run) DRY_RUN=true; shift ;;
    --delete-tag) TAG_POLICY=delete; shift ;;
    --keep-tag) TAG_POLICY=keep; shift ;;
    --git-revert) GIT_REVERT=true; shift ;;
    -h|--help) COMMAND=help; shift ;;
    *) echo "Unknown option: $1. Run ${SCRIPT_NAME} help." >&2; exit 2 ;;
  esac
done

case "${COMMAND}" in
  check|run|stage-1|close|stage-2|rollback|cancel|stats) ;;
  help|-h|--help) usage; exit 0 ;;
  *) echo "Unknown command: ${COMMAND}. Run ${SCRIPT_NAME} help." >&2; exit 2 ;;
esac

if [ "${COMMAND}" != stats ]; then
  if [ -z "${RELEASE_VERSION}" ]; then
    echo "--version is required. Run ${SCRIPT_NAME} help." >&2
    exit 2
  fi
  if ! [[ "${RELEASE_VERSION}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "--version must be MAJOR.MINOR.PATCH, for example 4.0.2." >&2
    exit 2
  fi
fi
for name in ${SKIP_CHECKS//,/ }; do
  case " ${ALL_CHECKS} " in
    *" ${name} "*) ;;
    *) echo "Unknown check in --skip-check: ${name}" >&2; exit 2 ;;
  esac
done
if [ "${RESUME}" = true ] && [ "${FRESH}" = true ]; then
  echo "--resume and --fresh cannot be used together." >&2
  exit 2
fi

TAG="unomi-root-${RELEASE_VERSION}"
WORK_DIR="${WORK_DIR:-${SCRIPT_DIR}/target/release/${RELEASE_VERSION:-none}}"
case "${WORK_DIR}" in /*) ;; *) WORK_DIR="$(pwd)/${WORK_DIR}" ;; esac
CHECKOUT="${WORK_DIR}/unomi-${RELEASE_VERSION}"
STATE_FILE="${WORK_DIR}/release.state"
PARAMS_FILE="${WORK_DIR}/release.params"

# ---------------------------------------------------------------------------
# Shared libraries

LIB_DIR="${SCRIPT_DIR}/scripts/lib"
# shellcheck source=scripts/lib/ui.sh
source "${LIB_DIR}/ui.sh"
# shellcheck source=scripts/lib/steps.sh
source "${LIB_DIR}/steps.sh"
# shellcheck source=scripts/lib/sys.sh
source "${LIB_DIR}/sys.sh"

STEPS_STATS_FILE="${STATS_FILE}"
STEPS_WINDOW="${STATS_WINDOW}"
STEPS_STATE_FILE="${STATE_FILE}"
STEPS_VERBOSE="${VERBOSE}"
STEPS_LABEL="${RELEASE_VERSION}"
# Without a terminal, print a progress line this often (seconds).
STEPS_HEARTBEAT=300
RUN_LOG_DIR=""

# ---------------------------------------------------------------------------
# Errors and clean-up

TMP_DIRS=()
ERR_LEVEL=0

cleanup() {
  local dir
  show_cursor
  for dir in ${TMP_DIRS[@]+"${TMP_DIRS[@]}"}; do
    rm -rf "${dir}"
  done
}
trap cleanup EXIT

resume_hint() {
  err "  ${C_DIM}Fix the cause, then continue:${C_RESET} ${SCRIPT_NAME} ${COMMAND} --version ${RELEASE_VERSION} --resume"
  err "  ${C_DIM}Or abandon this candidate:${C_RESET}     ${SCRIPT_NAME} rollback --version ${RELEASE_VERSION}"
}

on_error() {
  local code=$1 line=$2 command=$3
  # $(...) and subshells inherit this trap. Steps run in a subshell whose log
  # already shows the failing command, so only the main shell reports here.
  if [ "${BASH_SUBSHELL}" -gt 0 ] || [ "${ERR_LEVEL}" -gt 0 ]; then
    return
  fi
  clear_line
  err "${C_RED}${S_FAIL} Failed${C_RESET} (exit ${code}) at line ${line}: ${command}"
}
trap 'on_error $? $LINENO "$BASH_COMMAND"' ERR

on_interrupt() {
  trap - INT TERM
  clear_line
  show_cursor
  steps_kill_running
  err ""
  if [ -n "${CURRENT_STEP}" ]; then
    err "${C_YELLOW}${S_WARN} Interrupted${C_RESET} during ${C_BOLD}${CURRENT_STEP}${C_RESET} after $(fmt_dur $((SECONDS - CURRENT_STEP_START)))."
    resume_hint
  else
    err "${C_YELLOW}${S_WARN} Interrupted.${C_RESET}"
  fi
  exit 130
}
trap on_interrupt INT TERM

die() {
  clear_line
  err "${C_RED}${S_FAIL}${C_RESET} $*"
  exit 1
}

make_tmp_dir() {
  local dir
  dir="$(mktemp -d "${TMPDIR:-/tmp}/unomi-release.XXXXXX")"
  TMP_DIRS+=("${dir}")
  echo "${dir}"
}

run_in() {
  local dir="$1"
  shift
  local status=0
  echo "+ (in ${dir}) $*"
  pushd "${dir}" >/dev/null
  "$@" || status=$?
  popd >/dev/null
  if [ "${status}" -ne 0 ]; then
    echo "Command exited with status ${status}."
    return "${status}"
  fi
}

confirm() {
  local answer
  if [ "${ASSUME_YES}" = true ]; then
    out "${C_CYAN}?${C_RESET} $1 ${C_DIM}yes (--yes)${C_RESET}"
    return 0
  fi
  if [ "${NON_INTERACTIVE}" = true ]; then
    die "Confirmation needed: $1 Pass --yes to answer yes."
  fi
  printf '%s' "${C_CYAN}?${C_RESET} $1 ${C_BOLD}Type yes to continue:${C_RESET} "
  read -r answer
  if [ -n "${RUN_LOG}" ]; then printf '? %s %s\n' "$1" "${answer}" >> "${RUN_LOG}"; fi
  [ "${answer}" = "yes" ] || die "Stopped. Nothing more was done."
}

# ---------------------------------------------------------------------------
# State and parameters

save_params() {
  cat > "${PARAMS_FILE}" <<EOF
BRANCH=${BRANCH}
NEXT_VERSION=${NEXT_VERSION}
GPG_KEY=${GPG_KEY}
REPO_ID=${REPO_ID}
EOF
}

saved_param() {
  if [ -f "${PARAMS_FILE}" ]; then
    sed -n "s/^$1=//p" "${PARAMS_FILE}" | tail -n 1
  fi
}

# Options given now win, except that a release that already pushed its tag
# must finish with the branch and versions it started with.
load_params() {
  local saved_branch saved_next saved_key saved_repo
  saved_branch="$(saved_param BRANCH)"
  saved_next="$(saved_param NEXT_VERSION)"
  saved_key="$(saved_param GPG_KEY)"
  saved_repo="$(saved_param REPO_ID)"
  if is_done prepare-started; then
    if [ -n "${BRANCH}" ] && [ -n "${saved_branch}" ] && [ "${BRANCH}" != "${saved_branch}" ]; then
      die "This release started on branch ${saved_branch}, not ${BRANCH}."
    fi
    if [ -n "${NEXT_VERSION}" ] && [ -n "${saved_next}" ] && [ "${NEXT_VERSION}" != "${saved_next}" ]; then
      die "This release started with next version ${saved_next}, not ${NEXT_VERSION}."
    fi
  fi
  BRANCH="${BRANCH:-${saved_branch}}"
  NEXT_VERSION="${NEXT_VERSION:-${saved_next}}"
  GPG_KEY="${GPG_KEY:-${saved_key}}"
  REPO_ID="${REPO_ID:-${saved_repo}}"
}

default_next_version() {
  local major minor patch
  IFS=. read -r major minor patch <<< "${RELEASE_VERSION}"
  echo "${major}.${minor}.$((patch + 1))-SNAPSHOT"
}

# ---------------------------------------------------------------------------
# Step timings

steps_default_estimate() {
  case "$1" in
    checks) echo 30 ;;
    clone) echo 60 ;;
    build) echo 7200 ;;
    verify-source) echo 2400 ;;
    dry-run) echo 1200 ;;
    snapshot-deploy) echo 1500 ;;
    prepare) echo 1500 ;;
    perform) echo 2400 ;;
    close) echo 300 ;;
    dist) echo 180 ;;
    *) echo 600 ;;
  esac
}

RELEASE_STEPS="clone build verify-source dry-run snapshot-deploy prepare perform close dist"

# ---------------------------------------------------------------------------
# How steps run

# Steps that may ask for a password run attached to the terminal, without the
# progress line, so the prompt stays readable.
GIT_MAY_PROMPT=true
SVN_MAY_PROMPT=true
GPG_MAY_PROMPT=true

steps_foreground() {
  if [ "${NON_INTERACTIVE}" = true ]; then return 1; fi
  case "$1" in
    prepare) [ "${GIT_MAY_PROMPT}" = true ] || [ "${GPG_MAY_PROMPT}" = true ] ;;
    build|verify-source|perform) [ "${GPG_MAY_PROMPT}" = true ] ;;
    dist) [ "${SVN_MAY_PROMPT}" = true ] ;;
    *) return 1 ;;
  esac
}

steps_before_step() {
  if [ "$1" = perform ] && is_done perform-started; then
    note "release:perform ran before and stopped: Nexus may hold a partial staging repository."
    note "The close step lists the open repositories and stops if there is more than one."
  fi
}

# Steps run in a subshell: read back what they saved.
steps_after_step() {
  REPO_ID="${REPO_ID:-$(saved_param REPO_ID)}"
}

steps_on_failure() {
  resume_hint
}

# ---------------------------------------------------------------------------
# Helpers for external services

# Maven without a project, for the Nexus staging goals. NEXUS_DIR is an empty
# directory made by the main shell, because this also runs inside $(...).
NEXUS_DIR=""
nexus() {
  run_in "${NEXUS_DIR}" mvn -B -N "${NEXUS_PLUGIN}:$1" -DnexusUrl="${NEXUS_URL}" -DserverId="${NEXUS_RELEASES_ID}" "${@:2}"
}

# Prints "ID STATE" for each Unomi staging repository that is not released.
list_staging_repos() {
  local output
  output="$(nexus rc-list)" || return 1
  printf '%s\n' "${output}" | sed -n "s/.*\(${STAGING_PREFIX}[0-9][0-9]*\)[[:space:]][[:space:]]*\([A-Z][A-Z]*\).*/\1 \2/p"
}

staging_url() {
  echo "${NEXUS_URL}/content/repositories/$1/org/apache/unomi"
}

url_exists() {
  local code
  code="$(curl -sS -o /dev/null -w '%{http_code}' -I "$1" 2>/dev/null || true)"
  [ "${code}" = "200" ]
}

svn_path_exists() {
  svn ls --non-interactive "$1" >/dev/null 2>&1
}

remote_tag_exists() {
  [ -n "$(git ls-remote --tags "${GITBOX_URL}" "refs/tags/$1")" ]
}

# Succeeds when svn can authenticate to dist.apache.org without asking anything:
# a password from SVN_PASSWORD, or one svn keeps in its own files. A password in
# the macOS keychain or another desktop store may need the store unlocked, so it
# does not count: svn then runs attached to the terminal.
svn_has_credentials() {
  local cached
  if [ -n "${SVN_USERNAME}" ] && [ -n "${SVN_PASSWORD:-}" ]; then return 0; fi
  cached="$(svn auth dist.apache.org 2>/dev/null || true)"
  printf '%s\n' "${cached}" | grep 'Username:' >/dev/null \
    && ! printf '%s\n' "${cached}" | grep -E 'Password cache: (keychain|gnome-keyring|kwallet|gpg-agent)' >/dev/null
}

svn_store_credentials() {
  svn auth dist.apache.org 2>/dev/null | grep -E 'Password cache: (keychain|gnome-keyring|kwallet|gpg-agent)' >/dev/null
}

# Writes with svn. Credentials come from --svn-username and SVN_PASSWORD.
# svn commands that need credentials. --non-interactive would also stop svn from
# reading a password kept in the macOS keychain, so without a terminal it runs
# with its input closed instead: it then cannot prompt either.
svn_write() {
  local args=()
  if [ -n "${SVN_USERNAME}" ]; then args+=(--username "${SVN_USERNAME}"); fi
  if [ -n "${SVN_PASSWORD:-}" ]; then
    printf '%s' "${SVN_PASSWORD}" | svn "$@" ${args[@]+"${args[@]}"} --password-from-stdin --non-interactive
  elif [ "${NON_INTERACTIVE}" = true ]; then
    svn "$@" ${args[@]+"${args[@]}"} < /dev/null
  else
    svn "$@" ${args[@]+"${args[@]}"}
  fi
}

project_version() {
  awk '/<artifactId>unomi-root<\/artifactId>/ { found = 1; next }
       found && /<version>/ { sub(/.*<version>/, ""); sub(/<\/version>.*/, ""); print; exit }' "$1"
}

gpg_fingerprint() {
  if [ -n "${GPG_KEY}" ]; then
    gpg --batch --list-secret-keys --with-colons "${GPG_KEY}" 2>/dev/null | awk -F: '/^fpr:/ && !seen { print $10; seen = 1 }'
  else
    local default_key
    default_key="$(gpgconf --list-options gpg 2>/dev/null | awk -F: '$1 == "default-key" { gsub(/"/, "", $10); print $10 }')"
    gpg --batch --list-secret-keys --with-colons ${default_key:+"${default_key}"} 2>/dev/null | awk -F: '/^fpr:/ && !seen { print $10; seen = 1 }'
  fi
}

# Common Maven options for the release build.
MVN=(mvn -B)
RELEASE_ARGUMENTS="-Papache-release,integration-tests,!run-tests -DskipITs=true -DskipTests=true"
RELEASE_VERSIONS=()
# The profiles release:prepare runs with. release:rollback must use the same
# ones, so it sees the same modules and finds a backup of each pom.
RELEASE_PROFILES='apache-release,integration-tests,docker,!run-tests'
# release:prepare leaves release.properties and pom.xml.releaseBackup files,
# which release:rollback needs. release:perform deletes them, so a copy is kept here.
RELEASE_STATE_DIR_NAME="release-plugin-state"

setup_maven() {
  if [ -n "${GPG_KEY}" ]; then
    MVN+=("-Dgpg.keyname=${GPG_KEY}")
    RELEASE_ARGUMENTS="${RELEASE_ARGUMENTS} -Dgpg.keyname=${GPG_KEY}"
  fi
  RELEASE_VERSIONS=(
    "-DreleaseVersion=${RELEASE_VERSION}"
    "-DdevelopmentVersion=${NEXT_VERSION}"
    "-Dtag=${TAG}"
    -DskipITs=true -DskipTests=true
    "-Drelease.arguments=${RELEASE_ARGUMENTS}"
  )
}

# ---------------------------------------------------------------------------
# Checks

FAILURES=0
WARNINGS=0
PASSED=0
SKIPPED=0
PROBE=""

check_line() {
  clear_line
  out "  $1 $(printf '%-15s' "$2") $3"
}
ok() { check_line "${C_GREEN}${S_OK}${C_RESET}" "$1" "$2"; PASSED=$((PASSED + 1)); }
warn() { check_line "${C_YELLOW}${S_WARN}${C_RESET}" "$1" "${C_YELLOW}$2${C_RESET}"; WARNINGS=$((WARNINGS + 1)); }
fail() { check_line "${C_RED}${S_FAIL}${C_RESET}" "$1" "${C_RED}$2${C_RESET}"; FAILURES=$((FAILURES + 1)); }

skipped() {
  case ",${SKIP_CHECKS}," in *",$1,"*) return 0 ;; esac
  return 1
}

# A missing credential is only fatal when nobody can answer the prompt.
fail_or_warn() {
  if [ "${NON_INTERACTIVE}" = true ]; then fail "$1" "$2"; else warn "$1" "$2"; fi
}

check_tools() {
  local tool missing=""
  for tool in git mvn java gpg gpgconf svn curl shasum unzip docker awk sed pgrep; do
    command -v "${tool}" >/dev/null 2>&1 || missing="${missing} ${tool}"
  done
  if [ -n "${missing}" ]; then
    fail tools "missing:${missing}"
  else
    ok tools "git, mvn, java, gpg, svn, curl, shasum, unzip and docker found"
  fi
}

check_version() {
  if ! [[ "${NEXT_VERSION}" =~ ^[0-9]+\.[0-9]+\.[0-9]+-SNAPSHOT$ ]]; then
    fail version "next version ${NEXT_VERSION} is not MAJOR.MINOR.PATCH-SNAPSHOT"
  elif [ "${NEXT_VERSION}" = "${RELEASE_VERSION}-SNAPSHOT" ]; then
    fail version "next version must come after ${RELEASE_VERSION}"
  else
    ok version "${RELEASE_VERSION} ${S_ARROW} tag ${TAG}, then ${NEXT_VERSION}"
  fi
}

check_branch() {
  local version
  if [ -z "$(git ls-remote --heads "${GITBOX_URL}" "refs/heads/${BRANCH}")" ]; then
    fail branch "${BRANCH} does not exist on gitbox"
    return
  fi
  PROBE="$(make_tmp_dir)/unomi"
  if ! git clone --quiet --depth 1 --branch "${BRANCH}" "${GITBOX_URL}" "${PROBE}" 2>/dev/null; then
    PROBE=""
    fail branch "could not clone ${BRANCH} from gitbox"
    return
  fi
  version="$(project_version "${PROBE}/pom.xml")"
  if [ "${version}" = "${RELEASE_VERSION}-SNAPSHOT" ]; then
    ok branch "${BRANCH} is at ${version} ($(git -C "${PROBE}" rev-parse --short HEAD))"
  else
    fail branch "${BRANCH} is at ${version}, expected ${RELEASE_VERSION}-SNAPSHOT"
  fi
}

check_java() {
  local required actual
  if [ -z "${PROBE}" ]; then warn java "branch not read, Java version not checked"; return; fi
  required="$(pom_java_version "${PROBE}/pom.xml")"
  actual="$(java_major_version)"
  if [ -z "${required}" ] || [ -z "${actual}" ]; then
    warn java "could not compare Java versions (required '${required}', found '${actual}')"
  elif [ "${actual}" -lt "${required}" ]; then
    fail java "Java ${actual} found, the build needs ${required}"
  elif [ "${actual}" -gt "${required}" ]; then
    warn java "Java ${actual} found; ${required} is what the build targets"
  else
    ok java "Java ${actual}"
  fi
}

check_snapshots() {
  local found
  if [ -z "${PROBE}" ]; then warn snapshots "branch not read, not checked"; return; fi
  found="$(grep -rn --include=pom.xml -- '-SNAPSHOT' "${PROBE}" | grep -v -F "<version>${RELEASE_VERSION}-SNAPSHOT</version>" || true)"
  if [ -n "${found}" ]; then
    fail snapshots "SNAPSHOT references other than the project version:"
    printf '%s\n' "${found}" | sed "s:${PROBE}/::" | sed -n 1,10p | while IFS= read -r line; do
      note "    ${line}"
    done
  else
    ok snapshots "no SNAPSHOT dependencies or plugins"
  fi
}

check_docker() {
  if docker info >/dev/null 2>&1; then
    ok docker "daemon reachable"
  else
    fail docker "the Docker daemon is not reachable; the docker profile and the integration tests need it"
  fi
}

check_disk() {
  local free_gb
  free_gb=$(( $(free_disk_mb "${WORK_DIR}") / 1024 ))
  if [ "${free_gb}" -lt "${MIN_FREE_GB}" ]; then
    fail disk "${free_gb} GB free for $(pretty_path "${WORK_DIR}"), need ${MIN_FREE_GB} GB"
  else
    ok disk "${free_gb} GB free"
  fi
}

check_tag() {
  if remote_tag_exists "${TAG}"; then
    fail tag "${TAG} already exists on gitbox; undo the earlier candidate first (cancel, or rollback if it never went to a vote)"
  else
    ok tag "${TAG} is free"
  fi
}

check_git_push() {
  if [ -z "${PROBE}" ]; then warn git-push "branch not read, push access not checked"; return; fi
  if GIT_TERMINAL_PROMPT=0 git -C "${PROBE}" push --dry-run --quiet origin "HEAD:refs/heads/${BRANCH}" >/dev/null 2>&1; then
    GIT_MAY_PROMPT=false
    ok git-push "can push to ${BRANCH} on gitbox without a prompt"
  else
    fail_or_warn git-push "pushing to gitbox needs credentials; release:prepare will ask, or set up a git credential helper"
  fi
}

check_published() {
  if ! svn_path_exists "${DIST_RELEASE_URL}"; then
    fail published "cannot read ${DIST_RELEASE_URL}"
  elif svn_path_exists "${DIST_RELEASE_URL}/${RELEASE_VERSION}"; then
    fail published "${RELEASE_VERSION} is already on dist/release"
  elif url_exists "${CENTRAL_URL}/org/apache/unomi/unomi-root/${RELEASE_VERSION}/unomi-root-${RELEASE_VERSION}.pom"; then
    fail published "${RELEASE_VERSION} is already on Maven Central"
  else
    ok published "${RELEASE_VERSION} is not released yet"
  fi
}

# The dev@ threads about this version, oldest first, one per line:
# KIND<TAB>THREAD_ID<TAB>SUBJECT, where KIND is vote, cancel or result.
# Replies are left out. Fails when the archive cannot be read.
vote_threads() {
  command -v python3 >/dev/null 2>&1 || return 1
  curl -fsS --max-time 30 "${LISTS_API}&d=lte=365d&q=%22Unomi%20${RELEASE_VERSION}%22" 2>/dev/null \
    | python3 -I -c '
import json, re, sys
version = re.escape(sys.argv[1])
data = json.load(sys.stdin)
for e in sorted(data.get("emails", []), key=lambda e: e.get("epoch", 0)):
    subject = " ".join(e.get("subject", "").split())
    if re.match(r"(re|fwd?|aw)\s*:", subject, re.I):
        continue
    if not re.search(r"\bUnomi " + version + r"(?![0-9.])", subject) or re.search(r"tracker", subject, re.I):
        continue
    upper = subject.upper()
    kind = "cancel" if "[CANCEL]" in upper else "result" if "[RESULT]" in upper else "vote" if "[VOTE]" in upper else ""
    if kind:
        print(kind + "\t" + e.get("mid", "") + "\t" + subject)
' "${RELEASE_VERSION}"
}

# Prints "votes closed" counts after reading the archive, or fails.
vote_counts() {
  local threads votes closed
  threads="$(vote_threads)" || return 1
  votes="$(printf '%s\n' "${threads}" | grep -c '^vote' || true)"
  closed="$(printf '%s\n' "${threads}" | grep -c -e '^cancel' -e '^result' || true)"
  echo "${votes} ${closed}"
}

check_vote() {
  local counts
  if ! counts="$(vote_counts)"; then
    warn vote "could not read the dev@ archive (needs curl and python3)"
  elif [ "${counts% *}" -gt "${counts#* }" ]; then
    fail vote "a vote for ${RELEASE_VERSION} is open on dev@; cancel it first (${SCRIPT_NAME} cancel --version ${RELEASE_VERSION})"
  elif [ "${counts% *}" -gt 0 ]; then
    ok vote "${counts% *} earlier vote(s) for ${RELEASE_VERSION} on dev@, all closed"
  else
    ok vote "no vote for ${RELEASE_VERSION} on dev@ yet"
  fi
}

check_staged() {
  if ! svn_path_exists "${DIST_DEV_URL}"; then
    fail staged "cannot read ${DIST_DEV_URL}"
  elif svn_path_exists "${DIST_DEV_URL}/${RELEASE_VERSION}"; then
    fail staged "${DIST_DEV_URL}/${RELEASE_VERSION} exists; undo the earlier candidate first (cancel, or rollback if it never went to a vote)"
  else
    ok staged "nothing for ${RELEASE_VERSION} on dist/dev"
  fi
}

check_staging() {
  local repos open closed
  if ! repos="$(list_staging_repos 2>/dev/null)"; then
    fail staging "could not list Nexus staging repositories; check the ${NEXUS_RELEASES_ID} credentials"
    return
  fi
  open="$(printf '%s\n' "${repos}" | awk '$2 == "OPEN" { printf " %s", $1 }')"
  closed="$(printf '%s\n' "${repos}" | awk '$2 == "CLOSED" { printf " %s", $1 }')"
  if [ -n "${open}" ]; then
    fail staging "open Unomi staging repositories:${open}. Drop them, or the new one cannot be told apart"
  elif [ -n "${closed}" ]; then
    warn staging "closed Unomi staging repositories still exist:${closed}"
  else
    ok staging "no Unomi staging repository in progress; Nexus credentials work"
  fi
}

check_maven_settings() {
  local dir id missing=""
  dir="$(make_tmp_dir)"
  if ! run_in "${dir}" mvn -B -q help:effective-settings -Doutput="${dir}/settings.xml" >/dev/null 2>&1; then
    fail maven-settings "could not read Maven settings"
    return
  fi
  for id in "${NEXUS_RELEASES_ID}" "${NEXUS_SNAPSHOTS_ID}"; do
    grep -q "<id>${id}</id>" "${dir}/settings.xml" || missing="${missing} ${id}"
  done
  if [ -n "${missing}" ]; then
    fail maven-settings "no <server> entry for:${missing}"
  else
    ok maven-settings "servers ${NEXUS_RELEASES_ID} and ${NEXUS_SNAPSHOTS_ID} configured"
  fi
}

check_gpg() {
  local fpr validity count ttl max_ttl
  fpr="$(gpg_fingerprint)"
  if [ -z "${fpr}" ]; then
    fail gpg "no secret key${GPG_KEY:+ matching ${GPG_KEY}}"
    return
  fi
  GPG_FINGERPRINT="${fpr}"
  validity="$(gpg --batch --list-secret-keys --with-colons "${fpr}" 2>/dev/null | awk -F: '/^sec:/ && !seen { print $2; seen = 1 }')"
  case "${validity}" in
    e) fail gpg "key ${fpr} has expired"; return ;;
    r) fail gpg "key ${fpr} is revoked"; return ;;
  esac
  count="$(gpg --batch --list-secret-keys --with-colons 2>/dev/null | grep -c '^sec:' || true)"
  if [ -z "${GPG_KEY}" ] && [ "${count}" -gt 1 ]; then
    warn gpg "${count} secret keys and no --gpg-key; Maven will sign with gpg's default (${fpr})"
  fi
  if [ "${NON_INTERACTIVE}" = true ]; then
    if ! printf 'unomi' | gpg --batch --yes --pinentry-mode error --local-user "${fpr}" --output /dev/null --sign 2>/dev/null; then
      fail gpg "cannot sign without a prompt; unlock the key in gpg-agent first"
      return
    fi
  else
    clear_line
    if ! printf 'unomi' | gpg --yes --local-user "${fpr}" --output /dev/null --sign 2>/dev/null; then
      fail gpg "signing with ${fpr} failed"
      return
    fi
  fi
  ttl="$(gpgconf --list-options gpg-agent 2>/dev/null | awk -F: '$1 == "default-cache-ttl" { print ($10 != "" ? $10 : $8) }')"
  max_ttl="$(gpgconf --list-options gpg-agent 2>/dev/null | awk -F: '$1 == "max-cache-ttl" { print ($10 != "" ? $10 : $8) }')"
  if [ "${ttl:-0}" -lt "${MIN_GPG_CACHE_TTL}" ] || [ "${max_ttl:-0}" -lt "${MIN_GPG_MAX_CACHE_TTL}" ]; then
    fail_or_warn gpg "gpg-agent keeps the passphrase ${ttl:-?}s (max ${max_ttl:-?}s), so it will ask again mid-build. Set default-cache-ttl ${MIN_GPG_CACHE_TTL} and max-cache-ttl ${MIN_GPG_MAX_CACHE_TTL} in ~/.gnupg/gpg-agent.conf, then run gpgconf --reload gpg-agent"
  else
    GPG_MAY_PROMPT=false
    ok gpg "signs with ${fpr}"
  fi
}

check_keys() {
  local keys
  [ -n "${GPG_FINGERPRINT:-}" ] || GPG_FINGERPRINT="$(gpg_fingerprint)"
  if [ -z "${GPG_FINGERPRINT}" ]; then
    fail keys "no signing key to look for"
    return
  fi
  if ! keys="$(curl -fsSL "${KEYS_URL}" | gpg --batch --show-keys --with-colons 2>/dev/null)"; then
    fail keys "could not read ${KEYS_URL}"
    return
  fi
  if printf '%s\n' "${keys}" | awk -F: '/^fpr:/ { print $10 }' | grep -x "${GPG_FINGERPRINT}" >/dev/null; then
    ok keys "signing key is in the published KEYS file"
  else
    fail keys "${GPG_FINGERPRINT} is not in ${KEYS_URL}; voters cannot verify the signatures"
  fi
}

check_svn_auth() {
  if [ -n "${SVN_USERNAME}" ] && [ -n "${SVN_PASSWORD:-}" ]; then
    SVN_MAY_PROMPT=false
    ok svn-auth "credentials for ${SVN_USERNAME} from SVN_PASSWORD"
  elif svn_has_credentials; then
    SVN_MAY_PROMPT=false
    ok svn-auth "cached credentials for dist.apache.org"
  elif svn_store_credentials; then
    fail_or_warn svn-auth "the dist.apache.org password is in a desktop keychain, which svn may not read without a terminal; set SVN_PASSWORD for unattended runs"
  else
    fail_or_warn svn-auth "no svn credentials for dist.apache.org; pass --svn-username and set SVN_PASSWORD"
  fi
}

check_jira() {
  local response code total keys
  response="$(curl -sS -w '\n%{http_code}' -G "${JIRA_URL}/rest/api/2/search" \
      --data-urlencode "jql=project = UNOMI AND fixVersion = \"unomi-${RELEASE_VERSION}\" AND resolution = Unresolved" \
      --data-urlencode "fields=key" --data-urlencode "maxResults=20" 2>/dev/null || true)"
  code="$(printf '%s\n' "${response}" | sed -n '$p')"
  if [ "${code}" = "400" ] && printf '%s' "${response}" | grep 'does not exist' >/dev/null; then
    warn jira "JIRA has no version unomi-${RELEASE_VERSION}; create it so issues and release notes can use it"
    return
  elif [ "${code}" != "200" ]; then
    warn jira "could not query JIRA (HTTP ${code:-none})"
    return
  fi
  total="$(printf '%s' "${response}" | sed -n 's/.*"total":\([0-9]*\).*/\1/p')"
  if [ "${total:-0}" -gt 0 ]; then
    keys="$(printf '%s' "${response}" | grep -o '"key":"UNOMI-[0-9]*"' | sed 's/"key":"\(.*\)"/\1/' | tr '\n' ' ')"
    fail jira "${total} unresolved issue(s) with Fix Version unomi-${RELEASE_VERSION}: ${keys}"
  else
    ok jira "no unresolved issue with Fix Version unomi-${RELEASE_VERSION}"
  fi
}

check_ci() {
  local sha runs bad pending
  if ! command -v gh >/dev/null 2>&1; then
    warn ci "gh is not installed, CI not checked"
    return
  fi
  sha="$(git ls-remote --heads "${GITBOX_URL}" "refs/heads/${BRANCH}" | awk '{ print $1 }')"
  if ! runs="$(gh api "repos/${GITHUB_REPO}/commits/${sha}/check-runs?per_page=100" \
      --jq '.check_runs[] | "\(.name)|\(.status)|\(.conclusion)"' 2>/dev/null)"; then
    warn ci "GitHub has no checks for ${sha:0:9} yet (mirror lag, or gh not logged in)"
    return
  fi
  bad="$(printf '%s\n' "${runs}" | awk -F'|' '$2 == "completed" && $3 != "success" && $3 != "skipped" && $3 != "neutral" { printf " %s(%s)", $1, $3 }')"
  pending="$(printf '%s\n' "${runs}" | awk -F'|' '$1 != "" && $2 != "completed" { printf " %s,", $1 }')"
  if [ -z "${runs}" ]; then
    warn ci "no CI runs for ${sha:0:9}"
  elif [ -n "${bad}" ]; then
    fail ci "CI is not green on ${sha:0:9}:${bad}"
  elif [ -n "${pending}" ]; then
    warn ci "CI still running on ${sha:0:9}:${pending%,}"
  else
    ok ci "CI green on ${sha:0:9}"
  fi
}

check_workdir() {
  if [ -s "${STATE_FILE}" ] && [ "${RESUME}" != true ]; then
    fail workdir "a previous run is in $(pretty_path "${WORK_DIR}") (done: $(grep -v -e '-started$' -e '-failed$' "${STATE_FILE}" | tr '\n' ' ')). Use --resume, --fresh, or rollback"
  elif [ "${RESUME}" = true ] && [ ! -s "${STATE_FILE}" ]; then
    warn workdir "nothing to resume in $(pretty_path "${WORK_DIR}"); starting from the beginning"
  else
    ok workdir "$(pretty_path "${WORK_DIR}")"
  fi
}

run_check() {
  local name="$1"
  if skipped "${name}"; then
    check_line "${C_DIM}${S_SKIP}${C_RESET}" "${name}" "${C_DIM}skipped (--skip-check)${C_RESET}"
    SKIPPED=$((SKIPPED + 1))
    return
  fi
  if [ "${IS_TTY}" = true ]; then
    printf '  %s %s' "${C_DIM}${SPINNER[0]}" "checking ${name}...${C_RESET}"
  fi
  "check_${name//-/_}"
}

run_checks() {
  local name names start=${SECONDS}
  section "Pre-release checks"
  run_check tools
  [ "${FAILURES}" -eq 0 ] || die "Install the missing tools first."
  if is_done prepare-started; then
    # The tag, the branch version and the staging repository change once
    # release:prepare has run, so only the environment is checked again.
    if [ -f "${CHECKOUT}/pom.xml" ]; then PROBE="${CHECKOUT}"; fi
    names="version java docker disk git-push maven-settings gpg keys svn-auth published workdir"
  else
    names="version branch java snapshots docker disk tag git-push published staged staging vote maven-settings gpg keys svn-auth jira ci workdir"
  fi
  for name in ${names}; do
    run_check "${name}"
  done
  out ""
  local summary="${C_GREEN}${PASSED} passed${C_RESET}"
  if [ "${WARNINGS}" -gt 0 ]; then summary="${summary} ${S_DOT} ${C_YELLOW}${WARNINGS} warning(s)${C_RESET}"; fi
  if [ "${SKIPPED}" -gt 0 ]; then summary="${summary} ${S_DOT} ${C_DIM}${SKIPPED} skipped${C_RESET}"; fi
  if [ "${FAILURES}" -gt 0 ]; then summary="${summary} ${S_DOT} ${C_RED}${FAILURES} failed${C_RESET}"; fi
  out "  ${summary} ${C_DIM}${S_DOT} $(fmt_dur $((SECONDS - start)))${C_RESET}"
  if [ -n "${MACHINE_ID}" ] && [ -d "${WORK_DIR}" ]; then
    record_time checks $((SECONDS - start))
  fi
  if [ "${FAILURES}" -gt 0 ]; then
    die "Fix the failed check(s) above. Nothing was changed."
  fi
}

# ---------------------------------------------------------------------------
# Release steps. Each runs in a subshell with its output in the step log.

do_clone() {
  # Only a clone that never finished can be here, so it is safe to start over.
  rm -rf "${CHECKOUT}"
  git clone "${GITBOX_URL}" "${CHECKOUT}"
  git -C "${CHECKOUT}" checkout "${BRANCH}"
}

do_build() {
  run_in "${CHECKOUT}" "${MVN[@]}" clean install -P 'apache-release,integration-tests,docker'
  check_package_artifacts
}

# The package module must publish the distribution archives, and not the empty
# buildcache jar it once had (UNOMI-1011). Deploys it to a local directory to see.
check_package_artifacts() {
  local stage="${WORK_DIR}/package-deploy-check"
  rm -rf "${stage}"
  run_in "${CHECKOUT}" "${MVN[@]}" -pl package deploy -DskipTests "-DaltDeploymentRepository=local::default::file://${stage}"
  if find "${stage}" -name '*buildcache*' | grep .; then
    echo "The package module deploys a buildcache artifact (listed above); it must not (UNOMI-1011)."
    return 1
  fi
  if ! find "${stage}" \( -name 'unomi-*.zip' -o -name 'unomi-*.tar.gz' \) | grep .; then
    echo "The package module deploys no distribution archive; it must deploy unomi-*.zip and unomi-*.tar.gz."
    return 1
  fi
  echo "The package module deploys the distribution archives and no buildcache artifact."
}

do_verify_source() {
  local zip_name="unomi-root-${RELEASE_VERSION}-SNAPSHOT-source-release.zip"
  local zip="${CHECKOUT}/target/${zip_name}"
  local expected actual source_dir="${WORK_DIR}/source-check"
  run_in "${CHECKOUT}" "${MVN[@]}" clean install -DskipITs=true -DskipTests=true -P 'integration-tests,rat,apache-release,docker,!run-tests'
  gpg --verify "${zip}.asc" "${zip}"
  expected="$(awk '{ print $1; exit }' "${zip}.sha512")"
  actual="$(shasum -a 512 "${zip}" | awk '{ print $1 }')"
  [ "${expected}" = "${actual}" ] || die "${zip_name}.sha512 does not match the archive"
  echo "Signature and SHA-512 of ${zip_name} verified."
  rm -rf "${source_dir}"
  mkdir -p "${source_dir}"
  unzip -q "${zip}" -d "${source_dir}"
  run_in "${source_dir}/unomi-root-${RELEASE_VERSION}-SNAPSHOT" mvn -B clean install
}

do_dry_run() {
  run_in "${CHECKOUT}" "${MVN[@]}" release:prepare -DdryRun=true "${RELEASE_VERSIONS[@]}" -P "${RELEASE_PROFILES}"
  # Removes release.properties and the dry-run poms, so the real prepare starts clean.
  run_in "${CHECKOUT}" "${MVN[@]}" release:clean
}

do_snapshot_deploy() {
  run_in "${CHECKOUT}" "${MVN[@]}" deploy -DskipITs=true -DskipTests=true -P '!run-tests'
}

do_prepare() {
  local local_head remote_head
  if is_done prepare-started && [ -f "${CHECKOUT}/release.properties" ]; then
    echo "Continuing the interrupted release:prepare from release.properties."
  else
    # release:prepare pushes on top of the commit that was built. If the branch
    # moved since, that push is refused; stop now with a clear reason instead.
    local_head="$(git -C "${CHECKOUT}" rev-parse HEAD)"
    remote_head="$(git ls-remote --heads "${GITBOX_URL}" "refs/heads/${BRANCH}" | awk '{ print $1 }')"
    if [ "${local_head}" != "${remote_head}" ]; then
      die "${BRANCH} moved on gitbox since the build (${local_head:0:9} -> ${remote_head:0:9}). Start again with --fresh to release the new commits."
    fi
    rm -f "${CHECKOUT}/release.properties"
    mark_done prepare-started
  fi
  run_in "${CHECKOUT}" "${MVN[@]}" release:prepare "${RELEASE_VERSIONS[@]}" -P "${RELEASE_PROFILES}"
  remote_tag_exists "${TAG}" || die "release:prepare finished but ${TAG} is not on gitbox"
  save_release_state "${CHECKOUT}" "${WORK_DIR}/${RELEASE_STATE_DIR_NAME}"
}

# Copies release.properties and the pom.xml.releaseBackup files of a checkout.
save_release_state() {
  local from="$1" to="$2" file
  rm -rf "${to}"
  mkdir -p "${to}"
  cp "${from}/release.properties" "${to}/"
  (cd "${from}" && find . -name pom.xml.releaseBackup -not -path '*/target/*') | while IFS= read -r file; do
    mkdir -p "${to}/$(dirname "${file}")"
    cp "${from}/${file}" "${to}/${file}"
  done
  echo "Kept the release:prepare state for release:rollback in ${to}."
}

restore_release_state() {
  local from="$1" to="$2" file
  (cd "${from}" && find . -type f) | while IFS= read -r file; do
    mkdir -p "${to}/$(dirname "${file}")"
    cp "${from}/${file}" "${to}/${file}"
  done
}

do_perform() {
  if ! is_done perform-started; then mark_done perform-started; fi
  run_in "${CHECKOUT}" "${MVN[@]}" release:perform -DskipITs=true -DskipTests=true \
    "-Drelease.arguments=${RELEASE_ARGUMENTS}" -P 'integration-tests,docker,!run-tests'
}

do_close() {
  local repos open count code ready=false source_zip_url
  if [ -z "${REPO_ID}" ]; then
    echo "Looking for the open Unomi staging repository..."
    repos="$(list_staging_repos)"
    printf '%s\n' "${repos}" | sed 's/^/  /'
    open="$(printf '%s\n' "${repos}" | awk '$2 == "OPEN" { print $1 }')"
    count="$(printf '%s' "${open}" | grep -c . || true)"
    if [ "${count}" -eq 0 ]; then
      die "No open Unomi staging repository. Either release:perform deployed nothing, or the repository is already closed; then pass it with --repo-id."
    elif [ "${count}" -ne 1 ]; then
      die "Expected one open Unomi staging repository, found ${count}. Drop the wrong one in Nexus, or pass --repo-id, then continue with --resume."
    fi
    REPO_ID="${open}"
    save_params
  fi
  echo "Closing staging repository ${REPO_ID}. This does not publish it."
  nexus rc-close -DstagingRepositoryId="${REPO_ID}" \
    -DstagingDescription="Apache Unomi ${RELEASE_VERSION}" -DstagingProgressTimeoutMinutes=30

  source_zip_url="$(staging_url "${REPO_ID}")/unomi-root/${RELEASE_VERSION}/unomi-root-${RELEASE_VERSION}-source-release.zip"
  echo "Waiting until the closed repository can be downloaded..."
  for _ in $(seq 1 60); do
    code="$(curl -sS -o /dev/null -w '%{http_code}' -I "${source_zip_url}" 2>/dev/null || true)"
    if [ "${code}" = "200" ]; then
      ready=true
      break
    fi
    echo "Not readable yet (HTTP ${code}), waiting..."
    sleep 5
  done
  [ "${ready}" = true ] || die "${REPO_ID} is closed, but ${source_zip_url} did not return 200. When it does, continue with --resume."
}

do_dist() {
  local base dist_dir file built
  [ -n "${REPO_ID}" ] || die "No staging repository id. Pass --repo-id."
  if svn_path_exists "${DIST_DEV_URL}/${RELEASE_VERSION}"; then
    die "${DIST_DEV_URL}/${RELEASE_VERSION} already exists. If a previous run committed it, the vote files are in place; otherwise remove it with rollback."
  fi
  base="$(staging_url "${REPO_ID}")"
  dist_dir="${WORK_DIR}/dist-dev"
  rm -rf "${dist_dir}"
  # An empty checkout: dist/dev holds other release candidates we do not need to download.
  svn checkout --non-interactive --depth empty "${DIST_DEV_URL}" "${dist_dir}"
  mkdir "${dist_dir}/${RELEASE_VERSION}"
  pushd "${dist_dir}/${RELEASE_VERSION}" >/dev/null
  for file in "unomi-root/${RELEASE_VERSION}/unomi-root-${RELEASE_VERSION}-source-release.zip" \
              "unomi/${RELEASE_VERSION}/unomi-${RELEASE_VERSION}.tar.gz" \
              "unomi/${RELEASE_VERSION}/unomi-${RELEASE_VERSION}.zip"; do
    curl -fsSL --retry 3 -O "${base}/${file}"
    curl -fsSL --retry 3 -O "${base}/${file}.asc"
    gpg --verify "$(basename "${file}").asc" "$(basename "${file}")"
  done
  built="${CHECKOUT}/target/checkout/target/unomi-root-${RELEASE_VERSION}-source-release.zip"
  if [ -f "${built}" ] && [ "$(shasum -a 512 < "${built}" | awk '{ print $1 }')" != \
       "$(shasum -a 512 < "unomi-root-${RELEASE_VERSION}-source-release.zip" | awk '{ print $1 }')" ]; then
    die "The staged source release differs from the one release:perform built in ${built}"
  fi

  mv "unomi-root-${RELEASE_VERSION}-source-release.zip" "unomi-${RELEASE_VERSION}-src.zip"
  mv "unomi-root-${RELEASE_VERSION}-source-release.zip.asc" "unomi-${RELEASE_VERSION}-src.zip.asc"
  mv "unomi-${RELEASE_VERSION}.zip" "unomi-${RELEASE_VERSION}-bin.zip"
  mv "unomi-${RELEASE_VERSION}.zip.asc" "unomi-${RELEASE_VERSION}-bin.zip.asc"
  mv "unomi-${RELEASE_VERSION}.tar.gz" "unomi-${RELEASE_VERSION}-bin.tar.gz"
  mv "unomi-${RELEASE_VERSION}.tar.gz.asc" "unomi-${RELEASE_VERSION}-bin.tar.gz.asc"
  for file in "unomi-${RELEASE_VERSION}-src.zip" "unomi-${RELEASE_VERSION}-bin.zip" "unomi-${RELEASE_VERSION}-bin.tar.gz"; do
    shasum -a 512 "${file}" > "${file}.sha512"
  done
  popd >/dev/null

  svn add --non-interactive "${dist_dir}/${RELEASE_VERSION}"
  svn_write commit "${dist_dir}" -m "Apache Unomi ${RELEASE_VERSION} release candidate (for PMC voting)"
}

# ---------------------------------------------------------------------------
# Run set-up and summaries

prepare_work_dir() {
  if [ "${FRESH}" = true ] && [ -d "${WORK_DIR}" ]; then
    if is_done prepare-started; then
      die "The previous run already ran release:prepare, so its tag and commits are on gitbox. Use rollback instead of --fresh."
    fi
    local archived
    archived="${WORK_DIR}.old-$(date +%Y%m%d-%H%M%S)"
    mv "${WORK_DIR}" "${archived}"
    FRESH_ARCHIVED="${archived}"
  fi
  mkdir -p "${WORK_DIR}/logs"
}

start_run_log() {
  RUN_LOG_DIR="${WORK_DIR}/logs/$(date +%Y%m%d-%H%M%S)-${COMMAND}"
  mkdir -p "${RUN_LOG_DIR}"
  RUN_LOG="${RUN_LOG_DIR}/run.log"
  STEPS_LOG_DIR="${RUN_LOG_DIR}"
  : > "${RUN_LOG}"
}

banner() {
  out ""
  out "${C_BOLD}Apache Unomi ${RELEASE_VERSION}${C_RESET} ${C_DIM}${S_DOT} ${COMMAND}${C_RESET}"
  out "  ${C_DIM}branch${C_RESET}  ${BRANCH}   ${C_DIM}tag${C_RESET}  ${TAG}   ${C_DIM}next${C_RESET}  ${NEXT_VERSION}"
  out "  ${C_DIM}work${C_RESET}    $(pretty_path "${WORK_DIR}")"
  if [ -n "${RUN_LOG_DIR}" ]; then
    out "  ${C_DIM}logs${C_RESET}    $(pretty_path "${RUN_LOG_DIR}")"
  fi
  if [ -n "${MACHINE_ID}" ]; then
    out "  ${C_DIM}machine${C_RESET} ${MACHINE_DESC} ${C_DIM}(${MACHINE_ID})${C_RESET}"
  fi
  if [ -n "${FRESH_ARCHIVED:-}" ]; then
    out "  ${C_DIM}previous run moved to $(pretty_path "${FRESH_ARCHIVED}")${C_RESET}"
  fi
}

print_summary() {
  out ""
  out "${C_GREEN}${S_OK}${C_RESET} ${C_BOLD}Apache Unomi ${RELEASE_VERSION} is staged for the vote${C_RESET}"
  out "  ${C_DIM}tag${C_RESET}          ${TAG} on ${BRANCH}"
  out "  ${C_DIM}staging${C_RESET}      ${NEXUS_URL}/content/repositories/${REPO_ID}/ ${C_DIM}(closed, not released)${C_RESET}"
  out "  ${C_DIM}vote files${C_RESET}   ${DIST_DEV_URL}/${RELEASE_VERSION}/"
  out "  ${C_DIM}if the vote fails${C_RESET}  ${SCRIPT_NAME} cancel --version ${RELEASE_VERSION}"
}

# ---------------------------------------------------------------------------
# Rollback

ROLLBACK_PREPARE=""
ROLLBACK_NEXT=""

# Rollback actions go through here, so --dry-run prints them instead. Commands
# that may prompt for a password stay attached to the terminal.
act() {
  local description="$1" mode="$2" status
  shift 2
  if [ "${DRY_RUN}" = true ]; then
    out "  ${C_DIM}${S_DOT} would ${description}${C_RESET}"
    out "    ${C_DIM}$*${C_RESET}"
    return 0
  fi
  printf '+ %s\n' "$*" >> "${RUN_LOG_DIR}/actions.log"
  if [ "${mode}" = terminal ] && [ "${NON_INTERACTIVE}" != true ]; then
    out "  ${C_CYAN}${S_RUN}${C_RESET} ${description}"
    if "$@"; then status=0; else status=$?; fi
  else
    if ( plain_mode; ERR_LEVEL=${BASH_SUBSHELL}; "$@" ) >> "${RUN_LOG_DIR}/actions.log" 2>&1 < /dev/null; then status=0; else status=$?; fi
  fi
  if [ "${status}" -eq 0 ]; then
    out "  ${C_GREEN}${S_OK}${C_RESET} ${description}"
    return 0
  fi
  err "  ${C_RED}${S_FAIL} ${description}${C_RESET}"
  tail -n 15 "${RUN_LOG_DIR}/actions.log" | sed 's/^/    /' >&2
  err ""
  err "  ${C_DIM}Full log:${C_RESET} $(pretty_path "${RUN_LOG_DIR}/actions.log")"
  die "Could not ${description}; the steps after it were not run. Fix the cause and run the same command again: it only undoes what is still there."
}

# Finds the two release commits on the branch, if the branch still carries them.
find_release_commits() {
  local clone="$1" version candidate parent subject
  version="$(project_version "${clone}/pom.xml")"
  if [ "${version}" = "${RELEASE_VERSION}-SNAPSHOT" ]; then
    out "  ${C_DIM}${S_DOT}${C_RESET} ${BRANCH} is already at ${version}, nothing to revert"
    return
  fi
  candidate="$(git -C "${clone}" log -n 1 --format=%H --fixed-strings \
    --grep="[maven-release-plugin] prepare release ${TAG}")"
  [ -n "${candidate}" ] || die "${BRANCH} is at ${version}, but no '[maven-release-plugin] prepare release ${TAG}' commit was found. Restore the version by hand."
  if remote_tag_exists "${TAG}"; then
    git -C "${clone}" fetch --quiet origin "refs/tags/${TAG}:refs/tags/${TAG}"
    [ "$(git -C "${clone}" rev-parse "${TAG}^{commit}")" = "${candidate}" ] \
      || die "${TAG} does not point to the latest prepare commit ${candidate}. Check the branch by hand."
  fi
  ROLLBACK_PREPARE="${candidate}"
  # The next-iteration commit is the child of the prepare commit, if prepare got that far.
  while read -r candidate parent; do
    subject="$(git -C "${clone}" log -1 --format=%s "${candidate}")"
    if [ "${parent}" = "${ROLLBACK_PREPARE}" ] && [ "${subject}" = "[maven-release-plugin] prepare for next development iteration" ]; then
      ROLLBACK_NEXT="${candidate}"
    fi
  done < <(git -C "${clone}" rev-list --parents --ancestry-path "${ROLLBACK_PREPARE}..HEAD" | awk '{ print $1, $2 }')
}

# Shows the vote threads and enforces what each command needs: cancel needs a
# vote, rollback refuses an open one. Sets VOTE_SUBJECT and VOTE_CLOSED.
VOTE_SUBJECT=""
VOTE_THREAD=""
VOTE_CLOSED=false

check_vote_state() {
  local threads kind mid subject votes=0 closed=0
  section "Vote on dev@"
  if ! threads="$(vote_threads)"; then
    if [ "${COMMAND}" = cancel ]; then
      die "Could not read the dev@ archive at lists.apache.org (needs curl and python3). Check the vote thread by hand, then use rollback --keep-tag."
    fi
    out "  ${C_YELLOW}${S_WARN}${C_RESET} could not read the dev@ archive; make sure no vote for ${RELEASE_VERSION} is open"
    return
  fi
  while IFS=$'\t' read -r kind mid subject; do
    [ -n "${kind}" ] || continue
    case "${kind}" in
      vote) votes=$((votes + 1)); VOTE_SUBJECT="${subject}"; VOTE_THREAD="${LISTS_THREAD_URL}/${mid}" ;;
      *) closed=$((closed + 1)) ;;
    esac
    out "  ${C_DIM}${S_DOT}${C_RESET} ${subject}  ${C_DIM}${LISTS_THREAD_URL}/${mid}${C_RESET}"
  done <<< "${threads}"
  if [ "${votes}" -eq 0 ]; then
    out "  ${C_DIM}${S_DOT} no [VOTE] thread for ${RELEASE_VERSION}${C_RESET}"
  fi
  if [ "${closed}" -ge "${votes}" ]; then VOTE_CLOSED=true; fi

  if [ "${COMMAND}" = cancel ] && [ "${votes}" -eq 0 ]; then
    die "No [VOTE] thread for ${RELEASE_VERSION} on dev@, so there is no vote to cancel. For a candidate that never went to a vote, use: ${SCRIPT_NAME} rollback --version ${RELEASE_VERSION}"
  fi
  if [ "${COMMAND}" = rollback ] && [ "${VOTE_CLOSED}" != true ]; then
    die "The vote on ${RELEASE_VERSION} is still open on dev@. Use: ${SCRIPT_NAME} cancel --version ${RELEASE_VERSION}"
  fi
}

# The [CANCEL] email to send when the archive has none yet. Printed, never sent.
print_cancel_draft() {
  local tag_note="${1}"
  section "Draft email" "send it to dev@unomi.apache.org; the script never sends email"
  out "  Subject: [CANCEL]${VOTE_SUBJECT}"
  out ""
  out "  The vote for Apache Unomi ${RELEASE_VERSION} is cancelled: <reason>."
  out ""
  out "  The staging repository and the dist/dev files are removed, the release"
  out "  commits are reverted, and ${tag_note}."
  out "  A new release candidate will follow."
  out ""
  out "  Vote thread: ${VOTE_THREAD}"
}

# Recreates what release:prepare left behind, with a dry run on the commit the
# release was prepared from. The dry run builds nothing and pushes nothing.
regenerate_release_state() {
  local clone="$1" prepare="$2" next_version="$3" to="$4" regen
  regen="$(make_tmp_dir)/prepared-from"
  git -C "${clone}" worktree add --quiet --detach "${regen}" "${prepare}^"
  # The pom sets the preparation goals to "clean install", which a -D cannot
  # override; release.arguments reduces that build to the root pom, untested and
  # unsigned. The plugin still reads every module, so every pom gets its backup.
  run_in "${regen}" "${MVN[@]}" release:prepare -DdryRun=true \
    "-Drelease.arguments=-N -DskipTests -DskipITs -Dassembly.skipAssembly=true -Dgpg.skip=true -Drat.skip=true" \
    "-DreleaseVersion=${RELEASE_VERSION}" "-DdevelopmentVersion=${next_version}" "-Dtag=${TAG}" -P "${RELEASE_PROFILES}"
  save_release_state "${regen}" "${to}"
  git -C "${clone}" worktree remove --force "${regen}"
}

# The state must be for this tag, and hold the poms exactly as they were before
# the release commit, for every pom that commit changed.
verify_release_state() {
  local clone="$1" prepare="$2" state="$3" file problems=0
  grep -qx "scm.tag=${TAG}" "${state}/release.properties" \
    || { echo "release.properties in ${state} is not for ${TAG}."; return 1; }
  while IFS= read -r file; do
    [ -n "${file}" ] || continue
    if [ ! -f "${state}/${file}.releaseBackup" ]; then
      echo "No backup of ${file}, which the release commit changed."
      problems=$((problems + 1))
    elif ! git -C "${clone}" show "${prepare}^:${file}" | cmp -s - "${state}/${file}.releaseBackup"; then
      echo "The backup of ${file} differs from ${file} before the release commit."
      problems=$((problems + 1))
    fi
  done < <(git -C "${clone}" diff-tree --no-commit-id --name-only -r "${prepare}" | grep -E '(^|/)pom\.xml$')
  [ "${problems}" -eq 0 ]
}

undo_candidate() {
  local repos repo state candidates="" clone tag_target n=1 renamed_tag="" revert_commits=()
  local dist_exists=false tag_exists=false git_mode=captured svn_mode=captured tag_policy="${TAG_POLICY}"
  local verb=rolled-back done_text="rolled back" method="" state_dir="" state_note="" next_version line changed
  state_dir="${WORK_DIR}/${RELEASE_STATE_DIR_NAME}"
  if [ -z "${tag_policy}" ]; then
    if [ "${COMMAND}" = cancel ]; then tag_policy=keep; else tag_policy=delete; fi
  fi
  if [ "${COMMAND}" = cancel ]; then verb=cancelled; done_text="cancelled"; fi

  if svn_path_exists "${DIST_RELEASE_URL}/${RELEASE_VERSION}" \
     || url_exists "${CENTRAL_URL}/org/apache/unomi/unomi-root/${RELEASE_VERSION}/unomi-root-${RELEASE_VERSION}.pom"; then
    die "${RELEASE_VERSION} is already released. A release cannot be rolled back; release a new version instead."
  fi
  check_vote_state

  section "What exists for ${RELEASE_VERSION}"
  if [ -n "${REPO_ID}" ]; then
    candidates="${REPO_ID//,/ }"
    out "  ${C_YELLOW}${S_WARN}${C_RESET} staging       ${candidates} ${C_DIM}(from --repo-id or the previous run)${C_RESET}"
  else
    repos="$(list_staging_repos)" || die "Could not list Nexus staging repositories."
    while read -r repo state; do
      [ -n "${repo}" ] || continue
      if [ "${state}" = "OPEN" ] || url_exists "$(staging_url "${repo}")/unomi-root/${RELEASE_VERSION}/unomi-root-${RELEASE_VERSION}.pom"; then
        candidates="${candidates} ${repo}"
        out "  ${C_YELLOW}${S_WARN}${C_RESET} staging       ${repo} ${C_DIM}(${state})${C_RESET}"
      fi
    done <<< "${repos}"
    if [ "$(wc -w <<< "${candidates}")" -gt 1 ]; then
      die "Several staging repositories could belong to ${RELEASE_VERSION}. Pass the right ones with --repo-id ID[,ID]."
    fi
    if [ -z "${candidates// /}" ]; then
      out "  ${C_DIM}${S_DOT}${C_RESET} staging       ${C_DIM}no repository for ${RELEASE_VERSION}${C_RESET}"
    fi
  fi

  if svn_path_exists "${DIST_DEV_URL}/${RELEASE_VERSION}"; then
    dist_exists=true
    out "  ${C_YELLOW}${S_WARN}${C_RESET} dist/dev      ${DIST_DEV_URL}/${RELEASE_VERSION}"
  else
    out "  ${C_DIM}${S_DOT}${C_RESET} dist/dev      ${C_DIM}nothing staged${C_RESET}"
  fi

  if remote_tag_exists "${TAG}"; then
    tag_exists=true
    if [ "${tag_policy}" = delete ]; then
      out "  ${C_YELLOW}${S_WARN}${C_RESET} tag           ${TAG} ${S_ARROW} deleted"
    else
      while remote_tag_exists "${TAG}-rc${n}"; do n=$((n + 1)); done
      renamed_tag="${TAG}-rc${n}"
      out "  ${C_YELLOW}${S_WARN}${C_RESET} tag           ${TAG} ${S_ARROW} renamed to ${renamed_tag}"
    fi
  else
    out "  ${C_DIM}${S_DOT}${C_RESET} tag           ${C_DIM}${TAG} does not exist${C_RESET}"
  fi

  clone="$(make_tmp_dir)/unomi"
  git clone --quiet --branch "${BRANCH}" --single-branch "${GITBOX_URL}" "${clone}"
  find_release_commits "${clone}"
  if [ -n "${ROLLBACK_PREPARE}" ]; then
    if [ -n "${ROLLBACK_NEXT}" ]; then revert_commits+=("${ROLLBACK_NEXT}"); fi
    revert_commits+=("${ROLLBACK_PREPARE}")
    if [ "${GIT_REVERT}" = true ]; then
      method=git-revert
      state_note="revert with git (--git-revert)"
    elif [ "${tag_exists}" != true ]; then
      # release:rollback deletes the tag as its last phase, and fails without one.
      method=git-revert
      state_note="revert with git: ${TAG} does not exist, which release:rollback needs"
    else
      method=release-rollback
      changed="$(git -C "${clone}" diff --name-only "${revert_commits[0]}" HEAD | grep -E '(^|/)pom\.xml$' || true)"
      if [ -n "${changed}" ]; then
        out "  ${C_RED}${S_FAIL}${C_RESET} branch        poms changed on ${BRANCH} since the release commits:"
        printf '%s\n' "${changed}" | sed 's/^/                    /'
        die "mvn release:rollback would overwrite these changes with the poms from before the release. Check them, then use --git-revert to revert the release commits with git instead."
      fi
      if [ -f "${state_dir}/release.properties" ]; then
        state_note="mvn release:rollback, with the state release:prepare left"
      else
        state_note="mvn release:rollback, with the state regenerated by a release:prepare dry run"
      fi
    fi
    out "  ${C_YELLOW}${S_WARN}${C_RESET} branch        ${BRANCH}: ${state_note}"
    git -C "${clone}" log --no-walk --format='%h %s' "${revert_commits[@]}" | while IFS= read -r line; do
      note "                ${line}"
    done
  fi

  if [ -z "${candidates// /}" ] && [ "${dist_exists}" != true ] && [ "${tag_exists}" != true ] && [ ${#revert_commits[@]} -eq 0 ]; then
    out ""
    out "${C_GREEN}${S_OK}${C_RESET} Nothing to undo on Nexus, dist.apache.org or gitbox."
    return
  fi

  if [ "${COMMAND}" = cancel ] && [ "${VOTE_CLOSED}" != true ]; then
    if [ -n "${renamed_tag}" ]; then
      print_cancel_draft "the candidate is kept as tag ${renamed_tag}"
    else
      print_cancel_draft "the tag ${TAG} is deleted"
    fi
    if [ "${DRY_RUN}" != true ]; then
      out ""
      confirm "The dev@ archive has no [CANCEL] for this vote yet (new mail can take a few minutes to appear). Undo the candidate anyway?"
    fi
  fi

  if [ "${method}" = release-rollback ]; then
    if [ ! -f "${state_dir}/release.properties" ]; then
      state_dir="$(make_tmp_dir)/${RELEASE_STATE_DIR_NAME}"
      if [ -n "${ROLLBACK_NEXT}" ]; then
        next_version="$(git -C "${clone}" show "${ROLLBACK_NEXT}:pom.xml" | project_version /dev/stdin)"
      fi
      next_version="${next_version:-${NEXT_VERSION}}"
      note "regenerating the release:prepare state (a dry run, builds and pushes nothing)..."
      if ! ( plain_mode; ERR_LEVEL=${BASH_SUBSHELL}; regenerate_release_state "${clone}" "${ROLLBACK_PREPARE}" "${next_version}" "${state_dir}" ) \
          >> "${RUN_LOG_DIR}/actions.log" 2>&1 < /dev/null; then
        tail -n 20 "${RUN_LOG_DIR}/actions.log" | sed 's/^/    /' >&2
        die "Could not regenerate the release:prepare state. Use --git-revert to revert the release commits with git instead."
      fi
    fi
    if ! line="$(verify_release_state "${clone}" "${ROLLBACK_PREPARE}" "${state_dir}")"; then
      printf '%s\n' "${line}" | sed 's/^/    /' >&2
      die "The release:prepare state does not match the release commit. Use --git-revert to revert the release commits with git instead."
    fi
    out "  ${C_GREEN}${S_OK}${C_RESET} state         $(pretty_path "${state_dir}") matches the poms before ${ROLLBACK_PREPARE:0:9}"
  fi

  if ! GIT_TERMINAL_PROMPT=0 git -C "${clone}" push --dry-run --quiet origin "HEAD:refs/heads/${BRANCH}" >/dev/null 2>&1; then
    git_mode=terminal
  fi
  if ! svn_has_credentials; then svn_mode=terminal; fi
  # Without a terminal nothing can ask for a password: stop before changing anything.
  if [ "${NON_INTERACTIVE}" = true ] && [ "${DRY_RUN}" != true ]; then
    if [ "${dist_exists}" = true ] && [ "${svn_mode}" = terminal ]; then
      die "svn may need to ask for the dist.apache.org password, which --non-interactive does not allow. Set SVN_USERNAME and SVN_PASSWORD, or run without --non-interactive. Nothing was changed."
    fi
    if [ "${git_mode}" = terminal ]; then
      die "git cannot push to gitbox without asking for credentials, which --non-interactive does not allow. Nothing was changed."
    fi
  fi

  if [ "${DRY_RUN}" != true ]; then
    out ""
    confirm "Undo what is listed above on Nexus, dist.apache.org and gitbox?"
  fi
  local heading="Rolling back"
  if [ "${COMMAND}" = cancel ]; then heading="Cancelling"; fi
  if [ "${DRY_RUN}" = true ]; then
    section "${heading}" "dry run, nothing is changed"
  else
    section "${heading}"
  fi

  for repo in ${candidates}; do
    act "drop staging repository ${repo}" captured \
      nexus rc-drop -DstagingRepositoryId="${repo}" -DstagingDescription="Apache Unomi ${RELEASE_VERSION} release candidate ${done_text}"
  done
  if [ "${dist_exists}" = true ]; then
    act "remove ${RELEASE_VERSION} from dist/dev" "${svn_mode}" \
      svn_write rm "${DIST_DEV_URL}/${RELEASE_VERSION}" -m "Remove the ${done_text} Apache Unomi ${RELEASE_VERSION} release candidate"
  fi
  if [ "${tag_exists}" = true ]; then
    git -C "${clone}" fetch --quiet origin "refs/tags/${TAG}:refs/tags/${TAG}"
    tag_target="$(git -C "${clone}" rev-parse "${TAG}^{commit}")"
    if [ -n "${renamed_tag}" ]; then
      act "keep the candidate's commit as tag ${renamed_tag}" "${git_mode}" \
        git -C "${clone}" push origin "${tag_target}:refs/tags/${renamed_tag}"
    fi
    # release:rollback deletes the tag itself.
    if [ "${method}" != release-rollback ]; then
      act "delete tag ${TAG}" "${git_mode}" git -C "${clone}" push origin ":refs/tags/${TAG}"
    fi
  fi
  if [ "${method}" = release-rollback ]; then
    restore_release_state "${state_dir}" "${clone}"
    act "restore the poms, commit and push ${BRANCH}, and delete tag ${TAG} with mvn release:rollback" "${git_mode}" \
      run_in "${clone}" "${MVN[@]}" release:rollback -P "${RELEASE_PROFILES}"
    if [ "${DRY_RUN}" != true ]; then
      [ "$(project_version "${clone}/pom.xml")" = "${RELEASE_VERSION}-SNAPSHOT" ] \
        || die "After release:rollback, ${BRANCH} is not at ${RELEASE_VERSION}-SNAPSHOT. Check ${BRANCH} by hand."
      [ "$(git ls-remote --heads "${GITBOX_URL}" "refs/heads/${BRANCH}" | awk '{ print $1 }')" = "$(git -C "${clone}" rev-parse HEAD)" ] \
        || die "release:rollback did not push ${BRANCH} to gitbox. Check ${BRANCH} by hand."
      ! remote_tag_exists "${TAG}" || die "release:rollback left ${TAG} on gitbox. Delete it by hand."
    fi
  elif [ "${method}" = git-revert ]; then
    act "revert the release commits (nothing is pushed if they do not revert cleanly)" captured \
      git -C "${clone}" revert --no-commit "${revert_commits[@]}"
    if [ "${DRY_RUN}" != true ]; then
      [ "$(project_version "${clone}/pom.xml")" = "${RELEASE_VERSION}-SNAPSHOT" ] \
        || die "After the revert, the version is not ${RELEASE_VERSION}-SNAPSHOT. Nothing was pushed to ${BRANCH}; fix it by hand."
    fi
    act "commit the restored ${RELEASE_VERSION}-SNAPSHOT" captured \
      git -C "${clone}" commit --quiet -m "Restore ${RELEASE_VERSION}-SNAPSHOT after the ${done_text} ${RELEASE_VERSION} release candidate"
    act "push ${BRANCH}" "${git_mode}" git -C "${clone}" push origin "HEAD:refs/heads/${BRANCH}"
  fi

  out ""
  if [ "${DRY_RUN}" = true ]; then
    out "${C_DIM}Dry run: nothing was changed.${C_RESET}"
    return
  fi
  local archived=""
  if [ -d "${WORK_DIR}" ]; then
    archived="${WORK_DIR}.${verb}-$(date +%Y%m%d-%H%M%S)"
    mv "${WORK_DIR}" "${archived}"
    # This run's logs moved with it: keep writing to them there.
    RUN_LOG_DIR="${archived}${RUN_LOG_DIR#"${WORK_DIR}"}"
    RUN_LOG="${archived}${RUN_LOG#"${WORK_DIR}"}"
    STEPS_LOG_DIR="${RUN_LOG_DIR}"
  fi
  out "${C_GREEN}${S_OK}${C_RESET} ${C_BOLD}Release candidate ${RELEASE_VERSION} ${done_text}${C_RESET}"
  if [ -n "${archived}" ]; then
    out "  ${C_DIM}work directory${C_RESET}  moved to $(pretty_path "${archived}")"
  fi
  out "  ${C_DIM}local clones${C_RESET}    git fetch --prune --prune-tags  ${C_DIM}(or git tag -d ${TAG})${C_RESET}"
  out "  ${C_DIM}release again${C_RESET}   ${SCRIPT_NAME} run --version ${RELEASE_VERSION} --branch ${BRANCH}"
}

# ---------------------------------------------------------------------------
# Main

if [ "${COMMAND}" = stats ]; then
  # shellcheck disable=SC2086 # a list of step names
  show_stats "Step timings" checks ${RELEASE_STEPS}
  exit 0
fi

if [ "${NON_INTERACTIVE}" = true ]; then export GIT_TERMINAL_PROMPT=0; fi
if [ "${NON_INTERACTIVE}" != true ] && [ -t 0 ]; then
  GPG_TTY="$(tty)"
  export GPG_TTY
fi
NEXUS_DIR="$(make_tmp_dir)"

load_params
BRANCH="${BRANCH:-master}"
NEXT_VERSION="${NEXT_VERSION:-$(default_next_version)}"

case "${COMMAND}" in
  check)
    detect_machine
    banner
    run_checks
    out ""
    out "${C_GREEN}${S_OK}${C_RESET} ${C_BOLD}Ready to release ${RELEASE_VERSION}${C_RESET}"
    ;;
  run|stage-1)
    prepare_work_dir
    start_run_log
    detect_machine
    banner
    run_checks
    save_params
    setup_maven
    if [ "${COMMAND}" = run ]; then
      build_plan clone build verify-source dry-run snapshot-deploy prepare perform close dist
    else
      build_plan clone build verify-source dry-run snapshot-deploy prepare perform
    fi
    show_plan
    if ! is_done prepare-started; then
      out ""
      if [ "${COMMAND}" = run ]; then
        confirm "Build ${RELEASE_VERSION}, push two commits and tag ${TAG} to ${BRANCH} on gitbox, deploy and close a Nexus staging repository, and commit the vote files to dist/dev?"
      else
        confirm "Build ${RELEASE_VERSION}, push two commits and tag ${TAG} to ${BRANCH} on gitbox, and deploy to a Nexus staging repository?"
      fi
    fi
    run_plan "Release steps"
    show_timing_summary
    if [ "${COMMAND}" = run ]; then
      print_summary
    else
      out ""
      out "${C_GREEN}${S_OK}${C_RESET} ${C_BOLD}Stage 1 finished${C_RESET}  ${C_DIM}next:${C_RESET} ${SCRIPT_NAME} close --version ${RELEASE_VERSION}, then stage-2"
    fi
    ;;
  close|stage-2)
    mkdir -p "${WORK_DIR}/logs"
    start_run_log
    detect_machine
    banner
    if [ "${COMMAND}" = close ]; then
      build_plan close
    else
      save_params
      build_plan dist
      if svn_has_credentials; then SVN_MAY_PROMPT=false; fi
    fi
    run_plan "Release steps"
    if [ "${COMMAND}" = close ]; then
      out ""
      out "${C_GREEN}${S_OK}${C_RESET} ${C_BOLD}Closed ${REPO_ID}${C_RESET}  ${C_DIM}next:${C_RESET} ${SCRIPT_NAME} stage-2 --version ${RELEASE_VERSION} --repo-id ${REPO_ID}"
    else
      print_summary
    fi
    ;;
  rollback|cancel)
    mkdir -p "${WORK_DIR}/logs"
    start_run_log
    banner
    undo_candidate
    ;;
esac
