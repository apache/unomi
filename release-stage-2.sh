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
# Kept for the old usage. ./release.sh run finds and closes the staging
# repository itself, then runs this stage.
if [ $# -lt 2 ]; then
  echo "Please use arguments RELEASE_VERSION NEXUS_REPOSITORY_ID [release.sh options]. Ex: ./release-stage-2.sh 2.1.0 orgapacheunomi-1033"
  exit 1
fi
version="$1"
repo_id="$2"
shift 2
exec "$(dirname "$0")/release.sh" stage-2 --version "${version}" --repo-id "${repo_id}" "$@"
