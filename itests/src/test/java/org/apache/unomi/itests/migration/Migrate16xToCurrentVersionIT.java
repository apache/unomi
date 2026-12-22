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
 * limitations under the License
 */
package org.apache.unomi.itests.migration;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.unomi.api.*;
import org.apache.unomi.itests.BaseIT;
import org.apache.unomi.persistence.spi.aggregate.TermsAggregate;
import org.apache.unomi.shell.migration.utils.HttpUtils;
import org.apache.unomi.shell.migration.utils.MigrationUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.util.*;

public class Migrate16xToCurrentVersionIT extends BaseIT {

    private int eventCount = 0;
    private int sessionCount = 0;
    private Set<String[]> initialScopes = new HashSet<>();

    private static final String SCOPE_NOT_EXIST = "SCOPE_NOT_EXIST";
    private static final String ES_URL = "http://localhost:9400";
    private static final String REPAIR_MIGRATION_COMMAND = "unomi:migrate 3.1.1 true";
    private static final String REPAIR_EVENT_ID = "unomi-1095-repaired-event";

    private static String unmanagedEventWriteIndex;
    private static final List<String> oldSystemItemsIndices = Arrays.asList("context-actiontype", "context-campaign", "context-campaignevent", "context-goal",
            "context-userlist", "context-propertytype", "context-scope", "context-conditiontype", "context-rule", "context-scoring", "context-segment", "context-groovyaction", "context-topic",
            "context-patch", "context-jsonschema", "context-importconfig", "context-exportconfig", "context-rulestats");

    @Override
    @Before
    public void waitForStartup() throws InterruptedException {
        removePluginDefaultTemplate();

        // Restore snapshot from 1.6.x
        try (CloseableHttpClient httpClient = HttpUtils.initHttpClient(true, null)) {
            // Create snapshot repo
            HttpUtils.executePutRequest(httpClient, "http://localhost:9400/_snapshot/snapshots_repository/", resourceAsString("migration/create_snapshots_repository.json"), null);
            // Get snapshot, insure it exists
            String snapshot = HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/_snapshot/snapshots_repository/snapshot_2", null);
            if (snapshot == null || !snapshot.contains("snapshot_2")) {
                throw new RuntimeException("Unable to retrieve 1.6.x snapshot for ES restore");
            }
            // Restore the snapshot
            HttpUtils.executePostRequest(httpClient, "http://localhost:9400/_snapshot/snapshots_repository/snapshot_2/_restore?wait_for_completion=true", "{}", null);

            // Get initial counts of items to compare after migration
            initCounts(httpClient);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        // Do migrate the data set
        String commandResults = executeCommand("unomi:migrate 1.6.0 true", 900000L, true);

        // Prin the resulted output in the karaf shell directly
        System.out.println("Migration command output results:");
        System.out.println(commandResults);

        try (CloseableHttpClient repairHttpClient = HttpUtils.initHttpClient(true, null)) {
            checkRepairOfRolloverIndex(repairHttpClient);
            // Unomi must roll this index over when it starts, see checkUnmanagedWriteIndexRolledOver
            unmanagedEventWriteIndex = rollOverWithoutTemplate(repairHttpClient, "context-event");
        } catch (Exception e) {
            throw new RuntimeException("Error during the repair of a rollover index", e);
        }

        // Call super for starting Unomi and wait for the complete startup
        super.waitForStartup();
    }

    @After
    public void cleanup() throws InterruptedException {
        removeItems(Profile.class);
        removeItems(ProfileAlias.class);
        removeItems(Session.class);
        removeItems(Event.class);
        removeItems(Scope.class);
    }

    @Test
    public void checkMigratedData() throws Exception {
        checkMergedProfilesAliases();
        checkProfileInterests();
        checkScopeHaveBeenCreated();
        checkLoginEventWithScope();
        checkFormEventRestructured();
        checkViewEventRestructured();
        checkEventTypesNotPersistedAnymore();
        checkUnmanagedWriteIndexRolledOver();
        checkForMappingUpdates();
        checkEventSessionRollover2_2_0();
        checkIndexReductions2_2_0();
        checkPagePathForEventView();
        checkPastEvents();
        checkScopeEventHaveBeenUpdated();
        countNumberOfSessionIndices();
        checkRolloverAfterMigration("event", "\"flattenedProperties\":{\"type\":\"flattened\"}");
        checkRolloverAfterMigration("session", "\"duration\":{\"type\":\"long\"}");
    }

    /**
     * Checks if at least the new index for events and sessions exists.
     * Also checks:
     * - persona sessions are now merged in session index due to index reduction in 2_2_0 (+2 sessions in final count)
     */
    private void checkEventSessionRollover2_2_0() throws IOException {
        Assert.assertTrue(MigrationUtils.indexExists(httpClient, "http://localhost:9400", "context-event-000001"));
        Assert.assertTrue(MigrationUtils.indexExists(httpClient, "http://localhost:9400", "context-session-000001"));

        int newEventcount = 0;
        for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, "http://localhost:9400", "context-event-0")) {
            newEventcount += countItems(httpClient, eventIndex, null);
        }

        int newSessioncount = 0;
        for (String sessionIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, "http://localhost:9400", "context-session-0")) {
            newSessioncount += countItems(httpClient, sessionIndex, null);
        }
        Assert.assertEquals(eventCount, newEventcount);
        Assert.assertEquals(sessionCount, newSessioncount);
    }

    private void checkIndexReductions2_2_0() throws IOException {
        // new index for system items:
        Assert.assertTrue(MigrationUtils.indexExists(httpClient, "http://localhost:9400", "context-systemitems"));

        // old indices should be removed:
        for (String oldSystemItemsIndex : oldSystemItemsIndices) {
            Assert.assertFalse(MigrationUtils.indexExists(httpClient, "http://localhost:9400", oldSystemItemsIndex));
        }
    }

    /**
     * Multiple index mappings have been update, check a simple check that after migration those mappings contains the latest modifications.
     */
    private void checkForMappingUpdates() throws IOException {
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"match\":\"*\",\"match_mapping_type\":\"string\",\"mapping\":{\"analyzer\":\"folding\""));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"condition\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"entryCondition\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"parentCondition\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"startEvent\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"data\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-systemitems/_mapping", null).contains("\"parameterValues\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/context-profile/_mapping", null).contains("\"interests\":{\"type\":\"nested\""));
        for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, "http://localhost:9400", "context-event-")) {
            Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/" + eventIndex + "/_mapping", null).contains("\"flattenedProperties\":{\"type\":\"flattened\"}"));
        }
    }

    /**
     * Data set contains a form event (id: 7b55b4fd-5ff0-4a85-9dc4-ffde322a1de6) with this data:
     * {
     *   "properties": {
     *     "pets": "cat",
     *     "firstname": "foo",
     *     "sports": [
     *       "football",
     *       "tennis"
     *     ],
     *     "city": "Berlin",
     *     "age": "15",
     *     "email": "foo@bar.fr",
     *     "drone": "dewey",
     *     "lastname": "bar",
     *     "contactMethod": [
     *       "postalMethod",
     *       "phoneMethod"
     *     ]
     *   }
     * }
     */
    private void checkFormEventRestructured() {
        List<Event> events = persistenceService.query("eventType", "form", null, Event.class);
        for (Event formEvent : events) {
            Assert.assertEquals(0, formEvent.getProperties().size());
            Map<String, Object> fields = (Map<String, Object>) formEvent.getFlattenedProperties().get("fields");
            Assert.assertTrue(fields.size() > 0);

            if (Objects.equals(formEvent.getItemId(), "7b55b4fd-5ff0-4a85-9dc4-ffde322a1de6")) {
                // check singled valued
                Assert.assertEquals("cat", fields.get("pets"));
                // check multi-valued
                List<String> sports = (List<String>) fields.get("sports");
                Assert.assertEquals(2, sports.size());
                Assert.assertTrue(sports.contains("football"));
                Assert.assertTrue(sports.contains("tennis"));
            }
        }
    }

    private void checkLoginEventWithScope() {
        List<Event> events = persistenceService.query("eventType", "view", null, Event.class);
        List<String> digitallLoginEvent = Arrays.asList("4054a3e0-35ef-4256-999b-b9c05c1209f1", "f3f71ff8-2d6d-4b6c-8bdc-cb39905cddfe", "ff24ae6f-5a98-421e-aeb0-e86855b462ff");
        for (Event loginEvent : events) {
            if (loginEvent.getItemId().equals("5c4ac1df-f42b-4117-9432-12fdf9ecdf98")) {
                Assert.assertEquals(loginEvent.getScope(), "systemsite");
                Assert.assertEquals(loginEvent.getTarget().getScope(), "systemsite");
                Assert.assertEquals(loginEvent.getSource().getScope(), "systemsite");
            }
            if (digitallLoginEvent.contains(loginEvent.getItemId())) {
                Assert.assertEquals(loginEvent.getScope(), "digitall");
                Assert.assertEquals(loginEvent.getTarget().getScope(), "digitall");
                Assert.assertEquals(loginEvent.getSource().getScope(), "digitall");
            }
        }
    }

    /**
     * Data set contains a view event (id: a4aa836b-c437-48ef-be02-6fbbcba3a1de) with two interests: football:50 and basketball:30
     * Data set contains a view event (id: 34d53399-f173-451f-8d48-f34f5d9618a9) with two URL Parameters: paramerter_test:value, multiple_paramerter_test:[value1, value2]
     */
    private void checkViewEventRestructured() {
        List<Event> events = persistenceService.query("eventType", "view", null, Event.class);
        for (Event viewEvent : events) {

            // check interests
            if (Objects.equals(viewEvent.getItemId(), "a4aa836b-c437-48ef-be02-6fbbcba3a1de")) {
                CustomItem target = (CustomItem) viewEvent.getTarget();
                Assert.assertNull(target.getProperties().get("interests"));
                Map<String, Object> interests = (Map<String, Object>) viewEvent.getFlattenedProperties().get("interests");
                Assert.assertEquals(30, interests.get("basketball"));
                Assert.assertEquals(50, interests.get("football"));
            }

            // check URL parameters
            if (Objects.equals(viewEvent.getItemId(), "34d53399-f173-451f-8d48-f34f5d9618a9")) {
                CustomItem target = (CustomItem) viewEvent.getTarget();
                Map<String, Object> pageInfo = (Map<String, Object>) target.getProperties().get("pageInfo");
                Assert.assertNull(pageInfo.get("parameters"));
                Map<String, Object> parameters = (Map<String, Object>) viewEvent.getFlattenedProperties().get("URLParameters");
                Assert.assertEquals("value", parameters.get("paramerter_test"));
                List<String> multipleParameterTest = (List<String>) parameters.get("multiple_paramerter_test");
                Assert.assertEquals(2, multipleParameterTest.size());
                Assert.assertTrue(multipleParameterTest.contains("value1"));
                Assert.assertTrue(multipleParameterTest.contains("value2"));
            }
        }
    }


    /**
     * Data set contains 2 events that are not persisted anymore:
     * One updateProperties event
     * One sessionCreated event
     * This test ensures that both have been removed.
     */
    private void checkEventTypesNotPersistedAnymore() {
        Assert.assertEquals(0, persistenceService.query("eventType", "updateProperties", null, Event.class).size());
        Assert.assertEquals(0, persistenceService.query("eventType", "sessionCreated", null, Event.class).size());
    }

    /**
     * Data set contains multiple events, this test is generic enough to ensure all existing events have the scope created correctly
     * So the data set can contain multiple different scope it's not a problem.
     */
    private void checkScopeHaveBeenCreated() {
        // check that the scope mySite have been created based on the previous existings events
        Map<String, Long> existingScopesFromEvents = persistenceService.aggregateWithOptimizedQuery(null, new TermsAggregate("scope"), Event.ITEM_TYPE);
        for (String scopeFromEvents : existingScopesFromEvents.keySet()) {
            if (!Objects.equals(scopeFromEvents, "_filtered") && !Objects.equals(scopeFromEvents, "_missing")) {
                Scope scope = scopeService.getScope(scopeFromEvents);
                Assert.assertNotNull(String.format("Unable to find registered scope %s", scopeFromEvents), scope);
            }
        }
    }

    private void checkScopeEventHaveBeenUpdated() {
        for (String[] loginEvent : initialScopes) {
            Event event = eventService.getEvent(loginEvent[0]);
            if ("digitall".equals(loginEvent[1])) {
                Assert.assertEquals(event.getScope(), "digitall");
            } else {
                Assert.assertEquals(event.getScope(), "systemsite");
            }
        }
    }

    /**
     * Data set contains a profile (id: e67ecc69-a7b3-47f1-b91f-5d6e7b90276e) with two interests: football:50 and basketball:30
     * Also it's first name is test_profile
     */
    private void checkProfileInterests() {
        // check that the test_profile interests have been migrated to new data structure
        Profile profile = persistenceService.load("e67ecc69-a7b3-47f1-b91f-5d6e7b90276e", Profile.class);
        Assert.assertEquals("test_profile", profile.getProperty("firstName"));

        List<Map<String, Object>> interests = (List<Map<String, Object>>) profile.getProperty("interests");
        Assert.assertEquals(2, interests.size());
        for (Map<String, Object> interest : interests) {
            if ("basketball".equals(interest.get("key"))) {
                Assert.assertEquals(30, interest.get("value"));
            }
            if ("football".equals(interest.get("key"))) {
                Assert.assertEquals(50, interest.get("value"));
            }
        }
    }

    /**
     * Data set contains a master profile: 468ca2bf-7d24-41ea-9ef4-5b96f78207e4
     * And two profiles that have been merged with this master profile: c33dec90-ffc9-4484-9e61-e42c323f268f and ac5b6b0f-afce-4c4f-9391-4ff0b891b254
     */
    private void checkMergedProfilesAliases() {
        // Check that both profiles aliases have been created and the merged profiles are now deleted.
        List<String> mergedProfiles = Arrays.asList("c33dec90-ffc9-4484-9e61-e42c323f268f", "ac5b6b0f-afce-4c4f-9391-4ff0b891b254");
        String masterProfile = "468ca2bf-7d24-41ea-9ef4-5b96f78207e4";
        for (String mergedProfile : mergedProfiles) {
            // control the created alias
            ProfileAlias alias = persistenceService.load(mergedProfile, ProfileAlias.class);
            Assert.assertNotNull(alias);
            Assert.assertEquals(alias.getProfileID(), masterProfile);

            // control the merged profile do not exist anymore
            Assert.assertNull(persistenceService.load(mergedProfile, Profile.class));
        }

        // Check master profile still exists a no alias have been created for him
        Assert.assertNotNull(persistenceService.load(masterProfile, Profile.class));
        Assert.assertNull(persistenceService.load(masterProfile, ProfileAlias.class));
    }

    private void initCounts(CloseableHttpClient httpClient) {
        try {
            for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, "http://localhost:9400", "context-event-date")) {
                getScopeFromEvents(httpClient, eventIndex);
                eventCount += countItems(httpClient, eventIndex, resourceAsString("migration/must_not_match_some_eventype_body.json"));
            }

            for (String sessionIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, "http://localhost:9400", "context-session-date")) {
                sessionCount += countItems(httpClient, sessionIndex, null);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The migration creates the first rollover index of an item type without its index template. Unomi must
     * create that template when it starts, because the indices that a rollover creates take their mappings
     * and their settings from it.
     */
    private void checkRolloverAfterMigration(String itemType, String expectedMapping) throws IOException {
        String alias = "context-" + itemType;
        JsonNode rollover = objectMapper.readTree(HttpUtils.executePostRequest(httpClient, "http://localhost:9400/" + alias + "/_rollover", "{}", null));
        String newIndex = rollover.path("new_index").asText();
        Assert.assertTrue("The rollover of " + alias + " must create a new index", rollover.path("rolled_over").asBoolean());

        String mapping = HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/" + newIndex + "/_mapping", null);
        Assert.assertTrue("The index " + newIndex + " must have the Unomi mapping of " + itemType, mapping.contains(expectedMapping));
        String settings = HttpUtils.executeGetRequest(httpClient, "http://localhost:9400/" + newIndex + "/_settings", null);
        Assert.assertTrue("The index " + newIndex + " must have the rollover alias " + alias, settings.contains("\"rollover_alias\":\"" + alias + "\""));
    }

    /**
     * A rollover without the rollover template creates an index with the default mapping of the search engine and
     * without lifecycle settings. The 3.1.2 migration step must reindex that index with the mapping of Unomi, attach
     * it to the rollover policy and keep it as the write index of the alias.
     */
    private void checkRepairOfRolloverIndex(CloseableHttpClient client) throws IOException {
        String alias = "context-event";
        String brokenIndex = rollOverWithoutTemplate(client, alias);
        HttpUtils.executePutRequest(client, ES_URL + "/" + brokenIndex + "/_doc/" + REPAIR_EVENT_ID + "?refresh=true",
                "{\"itemId\":\"" + REPAIR_EVENT_ID + "\",\"itemType\":\"event\",\"eventType\":\"unomi-1095\",\"scope\":\"Site-\\u00C9\","
                        + "\"flattenedProperties\":{\"pageInfo\":\"value\"}}", null);
        Assert.assertEquals("Before the repair, a term query on the scope must not find the event of " + brokenIndex,
                0, countScope(client, brokenIndex, "site-e"));

        String commandResults = executeCommand(REPAIR_MIGRATION_COMMAND, 900000L, true);
        System.out.println("Repair migration command output results:");
        System.out.println(commandResults);

        String mapping = HttpUtils.executeGetRequest(client, ES_URL + "/" + brokenIndex + "/_mapping", null);
        Assert.assertTrue("The repaired index " + brokenIndex + " must have the Unomi mapping of event",
                mapping.contains("\"flattenedProperties\":{\"type\":\"flattened\"}"));
        String settings = HttpUtils.executeGetRequest(client, ES_URL + "/" + brokenIndex + "/_settings", null);
        Assert.assertTrue("The repaired index " + brokenIndex + " must have the rollover alias " + alias,
                settings.contains("\"rollover_alias\":\"" + alias + "\""));
        Assert.assertEquals("The repaired index must stay the write index of " + alias, brokenIndex, getWriteIndex(client, alias));
        Assert.assertEquals("After the repair, a term query on the scope must find the event of " + brokenIndex,
                1, countScope(client, brokenIndex, "site-e"));

        checkRepairResumedAfterInterruption(client, alias, brokenIndex, false);
        checkRepairResumedAfterInterruption(client, alias, brokenIndex, true);

        HttpUtils.executeDeleteRequest(client, ES_URL + "/" + brokenIndex + "/_doc/" + REPAIR_EVENT_ID + "?refresh=true", null);
    }

    /**
     * A repair can stop after it deleted the original index, or after it created the new index and before the end of
     * the copy. The documents are then only in the clone. The next run must copy them, and keep the write index.
     */
    private void checkRepairResumedAfterInterruption(CloseableHttpClient client, String alias, String index, boolean indexDeleted) throws IOException {
        String indexUrl = ES_URL + "/" + index;
        String clone = index + "-cloned";
        HttpUtils.executePutRequest(client, indexUrl + "/_mapping", "{\"_meta\":{\"unomiRolloverRepair\":{\"writeIndex\":true}}}", null);
        HttpUtils.executePutRequest(client, indexUrl + "/_settings", "{\"index.blocks.write\":true}", null);
        HttpUtils.executePostRequest(client, indexUrl + "/_clone/" + clone, "{}", null);
        if (indexDeleted) {
            HttpUtils.executeDeleteRequest(client, indexUrl, null);
        } else {
            HttpUtils.executePutRequest(client, indexUrl + "/_settings", "{\"index.blocks.write\":null}", null);
            HttpUtils.executeDeleteRequest(client, indexUrl + "/_doc/" + REPAIR_EVENT_ID + "?refresh=true", null);
        }

        System.out.println(executeCommand(REPAIR_MIGRATION_COMMAND, 900000L, true));

        Assert.assertEquals("The resumed repair must copy the event of " + clone, 1, countScope(client, index, "site-e"));
        Assert.assertFalse("The resumed repair must delete " + clone, MigrationUtils.indexExists(client, ES_URL, clone));
        Assert.assertEquals("The resumed repair must keep the write index of " + alias, index, getWriteIndex(client, alias));
        Assert.assertTrue("The index " + index + " must have the rollover alias " + alias,
                HttpUtils.executeGetRequest(client, indexUrl + "/_settings", null).contains("\"rollover_alias\":\"" + alias + "\""));
    }

    /**
     * Unomi must roll an alias over when it starts, if the write index of the alias has no lifecycle settings.
     */
    private void checkUnmanagedWriteIndexRolledOver() throws IOException {
        String alias = "context-event";
        String writeIndex = getWriteIndex(httpClient, alias);
        Assert.assertNotEquals("Unomi must roll " + alias + " over when its write index has no lifecycle settings",
                unmanagedEventWriteIndex, writeIndex);
        String settings = HttpUtils.executeGetRequest(httpClient, ES_URL + "/" + writeIndex + "/_settings", null);
        Assert.assertTrue("The index " + writeIndex + " must have the rollover alias " + alias,
                settings.contains("\"rollover_alias\":\"" + alias + "\""));

        // The index without the Unomi mapping received no event after the rollover: remove it for the mapping checks
        Assert.assertEquals(0, countItems(httpClient, unmanagedEventWriteIndex, "{\"query\":{\"match_all\":{}}}"));
        HttpUtils.executeDeleteRequest(httpClient, ES_URL + "/" + unmanagedEventWriteIndex, null);
    }

    private String rollOverWithoutTemplate(CloseableHttpClient client, String alias) throws IOException {
        String templateName = alias + "-rollover-template";
        if (HttpUtils.executeGetRequest(client, ES_URL + "/_index_template", null).contains("\"name\":\"" + templateName + "\"")) {
            HttpUtils.executeDeleteRequest(client, ES_URL + "/_index_template/" + templateName, null);
        }
        JsonNode rollover = objectMapper.readTree(HttpUtils.executePostRequest(client, ES_URL + "/" + alias + "/_rollover", "{}", null));
        Assert.assertTrue("The rollover of " + alias + " must create a new index", rollover.path("rolled_over").asBoolean());
        String newIndex = rollover.path("new_index").asText();
        // The test cluster has one node: without replicas the cluster stays green, which Unomi waits for at startup
        HttpUtils.executePutRequest(client, ES_URL + "/" + newIndex + "/_settings", "{\"index\":{\"number_of_replicas\":0}}", null);
        return newIndex;
    }

    private String getWriteIndex(CloseableHttpClient client, String alias) throws IOException {
        JsonNode indices = objectMapper.readTree(HttpUtils.executeGetRequest(client, ES_URL + "/_alias/" + alias, null));
        Iterator<Map.Entry<String, JsonNode>> fields = indices.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> index = fields.next();
            if (indices.size() == 1 || index.getValue().path("aliases").path(alias).path("is_write_index").asBoolean()) {
                return index.getKey();
            }
        }
        return null;
    }

    private int countScope(CloseableHttpClient client, String index, String scope) throws IOException {
        JsonNode count = objectMapper.readTree(HttpUtils.executePostRequest(client, ES_URL + "/" + index + "/_count",
                "{\"query\":{\"term\":{\"scope\":\"" + scope + "\"}}}", null));
        return count.get("count").asInt();
    }

    private void countNumberOfSessionIndices() {
        try {
           Set<String> sessionIndices = MigrationUtils.getIndexesPrefixedBy(httpClient, "http://localhost:9400", "context-session");
            Assert.assertEquals(2, sessionIndices.size());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
    private void getScopeFromEvents(CloseableHttpClient httpClient, String eventIndex) throws IOException {
        String requestBody = resourceAsString("migration/match_all_login_event_request.json");
        JsonNode jsonNode = objectMapper.readTree(HttpUtils.executePostRequest(httpClient, "http://localhost:9400" + "/" + eventIndex + "/_search", requestBody, null));
        if (jsonNode.has("hits") && jsonNode.get("hits").has("hits") && !jsonNode.get("hits").get("hits").isEmpty()) {
            jsonNode.get("hits").get("hits").forEach(doc -> {
                JsonNode event = doc.get("_source");
                if (event.has("scope")) {
                    if (event.get("scope") == null) {
                        String[] initialScope = {event.get("itemId").asText(), null};
                        initialScopes.add(initialScope);
                    } else {
                        String[] initialScope = {event.get("itemId").asText(), event.get("scope").asText()};
                        initialScopes.add(initialScope);
                    }
                } else {
                    String[] initialScope = {event.get("itemId").asText(), SCOPE_NOT_EXIST};
                    initialScopes.add(initialScope);
                }
            });
        }
    }

        private int countItems (CloseableHttpClient httpClient, String index, String requestBody) throws IOException {
            if (requestBody == null) {
                requestBody = resourceAsString("migration/must_not_match_some_eventype_body.json");
            }
            JsonNode jsonNode = objectMapper.readTree(HttpUtils.executePostRequest(httpClient, "http://localhost:9400" + "/" + index + "/_count", requestBody, null));
            return jsonNode.get("count").asInt();
        }

        /**
         * Data set contains 2 events that had a value in properties.path:
         * The properties.path should have been moved to properties.pageInfo.pagePath
         */
        private void checkPagePathForEventView () {
            Assert.assertEquals(2, persistenceService.query("target.properties.pageInfo.pagePath", "/path/to/migrate/to/pageInfo", null, Event.class).size());
            Assert.assertEquals(0, persistenceService.query("properties.path", "/path/to/migrate/to/pageInfo", null, Event.class).size());
        }


        /**
         * Data set contains a profile (id: 164adad8-6885-45b6-8e9d-512bf4a7d10d) with a system property pastEvents that contains 5 events with key eventTriggeredabcdefgh
         * This test ensures that the pastEvents have been migrated to the new data structure
         */
        private void checkPastEvents () {
            Profile profile = persistenceService.load("164adad8-6885-45b6-8e9d-512bf4a7d10d", Profile.class);
            List<Map<String, Object>> pastEvents = ((List<Map<String, Object>>) profile.getSystemProperties().get("pastEvents"));
            Assert.assertEquals(1, pastEvents.size());
            Assert.assertEquals("eventTriggeredabcdefgh", pastEvents.get(0).get("key"));
            Assert.assertEquals(5, (int) pastEvents.get(0).get("count"));
        }
    }
