import org.apache.unomi.shell.migration.service.MigrationContext
import org.apache.unomi.shell.migration.utils.HttpUtils
import org.apache.unomi.shell.migration.utils.MigrationUtils
import org.json.JSONObject

/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * UNOMI-1095: the 2.2.0 migration created the first event and session rollover indices without the rollover
 * template, so the indices that a rollover created later have the default mapping of Elasticsearch and no
 * lifecycle settings. This step checks each index of the two aliases:
 * - an index with the mapping of Unomi and its lifecycle settings is left as it is;
 * - an index with the mapping of Unomi but without lifecycle settings only gets these settings;
 * - an index without the mapping of Unomi is reindexed into an index with that mapping, under the same name.
 */

MigrationContext context = migrationContext
String esAddress = context.getConfigString("esAddress")
String indexPrefix = context.getConfigString("indexPrefix")
String rolloverPolicyName = indexPrefix + "-unomi-rollover-policy"
def httpClient = context.getHttpClient()

["event", "session"].each { itemType ->
    String rolloverAlias = indexPrefix + "-" + itemType
    if (!MigrationUtils.indexExists(httpClient, esAddress, rolloverAlias)) {
        context.printMessage("No alias " + rolloverAlias + ", nothing to check")
        return
    }
    String expectedMapping = MigrationUtils.extractMappingFromBundles(bundleContext, itemType + ".json")
    JSONObject aliasResponse = new JSONObject(HttpUtils.executeGetRequest(httpClient, esAddress + "/_alias/" + rolloverAlias, null))
    List<String> indices = new ArrayList<>(aliasResponse.keySet())
    Collections.sort(indices)

    indices.each { index ->
        JSONObject aliasDefinition = aliasResponse.getJSONObject(index).getJSONObject("aliases").getJSONObject(rolloverAlias)
        boolean writeIndex = indices.size() == 1 || aliasDefinition.optBoolean("is_write_index", false)

        String indexMapping = new JSONObject(HttpUtils.executeGetRequest(httpClient, esAddress + "/" + index + "/_mapping", null))
                .getJSONObject(index).getJSONObject("mappings").toString()
        List<String> differences = MigrationUtils.findMappingDifferences(indexMapping, expectedMapping)
        JSONObject indexSettings = new JSONObject(HttpUtils.executeGetRequest(httpClient, esAddress + "/" + index + "/_settings", null))
                .getJSONObject(index).getJSONObject("settings").getJSONObject("index")
        JSONObject lifecycle = indexSettings.optJSONObject("lifecycle")
        boolean managed = lifecycle != null && lifecycle.has("name") && lifecycle.has("rollover_alias")

        if (differences.isEmpty() && managed) {
            context.printMessage("Index " + index + " has the mapping of Unomi and its lifecycle settings, nothing to do")
            return
        }

        if (!differences.isEmpty()) {
            context.printMessage("Index " + index + " does not have the mapping of Unomi: " + differences.join(", "))
            String baseRequest = MigrationUtils.resourceAsString(bundleContext, "requestBody/2.2.0/base_index_withRollover_request.json")
            String newIndexSettings = MigrationUtils.buildIndexCreationRequestWithRollover(baseRequest, expectedMapping, context, rolloverPolicyName, rolloverAlias)
            MigrationUtils.reIndex(httpClient, bundleContext, esAddress, index, newIndexSettings, null, context, "3.1.2-repair-rollover-index-" + index)
            if (writeIndex) {
                context.performMigrationStep("3.1.2-restore-write-index-" + index, () -> {
                    String configureAliasBody = MigrationUtils.resourceAsString(bundleContext, "requestBody/2.2.0/configure_alias_body.json")
                    MigrationUtils.configureAlias(httpClient, esAddress, rolloverAlias, index, Collections.emptySet(), configureAliasBody, context)
                })
            }
        }

        // An index that is no longer the write index is marked as complete, so that the policy does not try to roll it over.
        context.performMigrationStep("3.1.2-attach-rollover-policy-" + index, () -> {
            JSONObject settings = new JSONObject()
                    .put("index.lifecycle.name", rolloverPolicyName)
                    .put("index.lifecycle.rollover_alias", rolloverAlias)
            if (!writeIndex) {
                settings.put("index.lifecycle.indexing_complete", true)
            }
            HttpUtils.executePutRequest(httpClient, esAddress + "/" + index + "/_settings", settings.toString(), null)
            context.printMessage("Index " + index + " is attached to the policy " + rolloverPolicyName)
        })
    }
}
