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
# Environment probes shared by the build and release scripts. Each prints a
# value, or nothing when it cannot tell; none of them fails.

if [ -n "${UNOMI_SYS_LIB_LOADED:-}" ]; then
  return 0
fi
UNOMI_SYS_LIB_LOADED=1

# Makes this script's own text tools work on bytes. Tool output and logs may
# hold bytes that are not valid UTF-8; under a UTF-8 locale the BSD sed, tr,
# sort and cut of macOS then stop with "Illegal byte sequence", which under
# set -e ends the script. Shell functions shadow those commands for this
# script and its subshells only: the programs it runs (mvn, git, svn) keep the
# user's locale. grep and awk cope with such bytes, and are left alone: grep
# fails by design when nothing matches, and under bash 3.2 a wrapper would
# make each of those expected failures fire the ERR trap.
# shellcheck disable=SC2329 # the functions replace commands used elsewhere
use_byte_safe_text_tools() {
  sed() { LC_ALL=C command sed "$@"; }
  tr() { LC_ALL=C command tr "$@"; }
  sort() { LC_ALL=C command sort "$@"; }
  cut() { LC_ALL=C command cut "$@"; }
}

# The major version of the java on the PATH: 17 for "17.0.2", 8 for "1.8.0_292".
java_major_version() {
  local version
  version="$(java -version 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | sed -n 1p)"
  case "${version}" in 1.*) version="${version#1.}" ;; esac
  printf '%s' "${version%%[!0-9]*}"
}

# The <java.version> property of a pom: the Java release the build targets.
pom_java_version() {
  sed -n 's:.*<java.version>\([0-9]*\)</java.version>.*:\1:p' "$1" 2>/dev/null | sed -n 1p
}

# Free space in MB on the file system that holds DIR, or would hold it.
free_disk_mb() {
  local dir="$1"
  while [ ! -d "${dir}" ]; do dir="$(dirname "${dir}")"; done
  df -Pk "${dir}" 2>/dev/null | awk 'NR == 2 { print int($4 / 1024) }'
}

# Total memory in MB.
total_memory_mb() {
  case "$(uname -s)" in
    Darwin) echo $(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1048576 )) ;;
    *) awk '/^MemTotal:/ { print int($2 / 1024) }' /proc/meminfo 2>/dev/null ;;
  esac
}
