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
# Kept for the old usage. ./release.sh runs this stage plus the checks before it,
# and can also close the staging repository, stage the vote files, and roll back.
if [ $# -lt 2 ]; then
  echo "Please use arguments RELEASE_VERSION RELEASE_BRANCH [release.sh options]. Ex: ./release-stage-1.sh 2.1.0 master"
  exit 1
fi
version="$1"
branch="$2"
shift 2
exec "$(dirname "$0")/release.sh" stage-1 --version "${version}" --branch "${branch}" "$@"
