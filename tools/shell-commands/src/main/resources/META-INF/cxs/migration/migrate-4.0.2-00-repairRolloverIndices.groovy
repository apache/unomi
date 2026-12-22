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
 *
 * Before the reindex, the step writes a marker in the "_meta" of the mapping of the index. The clone that the reindex
 * makes has the same marker, so a later run recognizes the clone of an interrupted repair, even without the history file.
 */

final String REPAIR_MARKER = "unomiRolloverRepair"
final String CLONE_SUFFIX = "-cloned"

MigrationContext context = migrationContext
String esAddress = context.getConfigString("esAddress")
String indexPrefix = context.getConfigString("indexPrefix")
String rolloverPolicyName = indexPrefix + "-unomi-rollover-policy"
def httpClient = context.getHttpClient()

// Only the 2.2.0 migration, which needs Elasticsearch, creates these indices. OpenSearch has other mappings and no such policy.
if (MigrationUtils.getSearchEngine(httpClient, esAddress) != "elasticsearch") {
    context.printMessage("The search engine is not Elasticsearch, nothing to check")
    return
}

def getIndexMapping = { String index ->
    new JSONObject(HttpUtils.executeGetRequest(httpClient, esAddress + "/" + index + "/_mapping", null))
            .getJSONObject(index).getJSONObject("mappings")
}

["event", "session"].each { itemType ->
    String rolloverAlias = indexPrefix + "-" + itemType
    String expectedMapping = MigrationUtils.extractMappingFromBundles(bundleContext, itemType + ".json")

    // The policy must not roll the index over during the reindex, so the lifecycle settings are added after it.
    def buildIndexRequest = { boolean writeIndex ->
        String baseRequest = MigrationUtils.resourceAsString(bundleContext, "requestBody/2.2.0/base_index_withRollover_request.json")
        JSONObject request = new JSONObject(MigrationUtils.buildIndexCreationRequestWithRollover(baseRequest, expectedMapping, context, rolloverPolicyName, rolloverAlias))
        JSONObject settings = request.getJSONObject("settings").getJSONObject("index")
        settings.remove("lifecycle.name")
        settings.remove("lifecycle.rollover_alias")
        request.getJSONObject("aliases").getJSONObject(rolloverAlias).put("is_write_index", writeIndex)
        return request.toString()
    }

    // Finish the repairs that a previous run started: the clone has all the documents, the index can miss some of them.
    MigrationUtils.getIndexesPrefixedBy(httpClient, esAddress, rolloverAlias + "-").findAll { it.endsWith(CLONE_SUFFIX) }.sort().each { clone ->
        JSONObject meta = getIndexMapping(clone).optJSONObject("_meta")
        JSONObject marker = meta == null ? null : meta.optJSONObject(REPAIR_MARKER)
        if (marker == null) {
            return
        }
        String index = clone.substring(0, clone.length() - CLONE_SUFFIX.length())
        if (!MigrationUtils.indexExists(httpClient, esAddress, index)) {
            HttpUtils.executePutRequest(httpClient, esAddress + "/" + index, buildIndexRequest(marker.getBoolean("writeIndex")), null)
        } else if (!MigrationUtils.findMappingDifferences(getIndexMapping(index).toString(), expectedMapping).isEmpty()) {
            // The previous run stopped before it deleted the original index, which still has all its documents.
            return
        }
        context.printMessage("Index " + index + " has an unfinished repair, copying the missing documents from " + clone)
        JSONObject reindexRequest = new JSONObject()
                .put("conflicts", "proceed")
                .put("source", new JSONObject().put("index", clone).put("size", 5000))
                .put("dest", new JSONObject().put("index", index).put("op_type", "create"))
        JSONObject task = new JSONObject(HttpUtils.executePostRequest(httpClient, esAddress + "/_reindex?wait_for_completion=false", reindexRequest.toString(), null))
        MigrationUtils.waitForTaskToFinish(httpClient, esAddress, task.getString("task"), context, "Resumed reindex operation for " + index)
        HttpUtils.executePostRequest(httpClient, esAddress + "/" + index + "/_refresh", null, null)
        MigrationUtils.deleteIndex(httpClient, esAddress, clone)
    }

    if (!MigrationUtils.indexExists(httpClient, esAddress, rolloverAlias)) {
        context.printMessage("No alias " + rolloverAlias + ", nothing to check")
        return
    }
    JSONObject aliasResponse = new JSONObject(HttpUtils.executeGetRequest(httpClient, esAddress + "/_alias/" + rolloverAlias, null))
    List<String> indices = new ArrayList<>(aliasResponse.keySet())
    Collections.sort(indices)

    indices.each { index ->
        JSONObject aliasDefinition = aliasResponse.getJSONObject(index).getJSONObject("aliases").getJSONObject(rolloverAlias)
        boolean writeIndex = indices.size() == 1 || aliasDefinition.optBoolean("is_write_index", false)

        List<String> differences = MigrationUtils.findMappingDifferences(getIndexMapping(index).toString(), expectedMapping)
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
            JSONObject marker = new JSONObject().put("_meta", new JSONObject().put(REPAIR_MARKER, new JSONObject().put("writeIndex", writeIndex)))
            HttpUtils.executePutRequest(httpClient, esAddress + "/" + index + "/_mapping", marker.toString(), null)
            MigrationUtils.reIndex(httpClient, bundleContext, esAddress, index, buildIndexRequest(writeIndex), null, context, "4.0.2-repair-rollover-index-" + index)
        }

        // An index that is no longer the write index is marked as complete, so that the policy does not try to roll it over.
        JSONObject settings = new JSONObject()
                .put("index.lifecycle.name", rolloverPolicyName)
                .put("index.lifecycle.rollover_alias", rolloverAlias)
        if (!writeIndex) {
            settings.put("index.lifecycle.indexing_complete", true)
        }
        HttpUtils.executePutRequest(httpClient, esAddress + "/" + index + "/_settings", settings.toString(), null)
        context.printMessage("Index " + index + " is attached to the policy " + rolloverPolicyName)
    }
}
