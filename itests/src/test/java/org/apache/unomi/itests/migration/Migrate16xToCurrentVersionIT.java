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
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.unomi.api.*;
import org.apache.unomi.api.actions.ActionType;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.tenants.Tenant;
import org.apache.unomi.geonames.services.GeonameEntry;
import org.apache.unomi.itests.BaseIT;
import org.apache.unomi.itests.persistence.SearchBackendIT;
import org.apache.unomi.persistence.spi.aggregate.TermsAggregate;
import org.apache.unomi.shell.migration.utils.HttpUtils;
import org.apache.unomi.shell.migration.utils.MigrationUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

@Category(SearchBackendIT.class)
public class Migrate16xToCurrentVersionIT extends BaseIT {

    private final static Logger LOGGER = LoggerFactory.getLogger(Migrate16xToCurrentVersionIT.class);

    private int eventCount = 0;
    private int sessionCount = 0;
    private final Set<String[]> initialScopes = new HashSet<>();

    private static final String SCOPE_NOT_EXIST = "SCOPE_NOT_EXIST";
    private static final List<String> oldSystemItemsIndices = Arrays.asList("context-actiontype", "context-campaign", "context-campaignevent", "context-goal",
            "context-userlist", "context-propertytype", "context-scope", "context-conditiontype", "context-rule", "context-scoring", "context-segment", "context-groovyaction", "context-topic",
            "context-patch", "context-jsonschema", "context-importconfig", "context-exportconfig", "context-rulestats");

    // Elasticsearch connection constants
    private static String getEsBaseUrl() {
        return getSearchEngineBaseUrl();
    }
    private static String getEsSnapshotRepo() {
        return getEsBaseUrl() + "/_snapshot/snapshots_repository/";
    }
    private static String getEsSnapshotStatus() {
        return getEsBaseUrl() + "/_snapshot/_status";
    }
    private static final String ES_SNAPSHOT_3 = "snapshot_3";
    private static String getEsSnapshotRestoreUrl() {
        return getEsSnapshotRepo() + ES_SNAPSHOT_3 + "/_restore?wait_for_completion=true";
    }

    // Index prefix constants
    private static final String INDEX_PREFIX_CONTEXT = "context-";
    private static final String INDEX_EVENT = INDEX_PREFIX_CONTEXT + "event-";
    private static final String INDEX_SESSION = INDEX_PREFIX_CONTEXT + "session-";
    private static final String INDEX_SYSTEMITEMS = INDEX_PREFIX_CONTEXT + "systemitems";
    private static final String INDEX_PROFILE = INDEX_PREFIX_CONTEXT + "profile";

    // Resource path constants
    private static final String RESOURCE_MIGRATION = "migration/";
    private static final String RESOURCE_CREATE_SNAPSHOTS_REPO = RESOURCE_MIGRATION + "create_snapshots_repository.json";
    private static final String RESOURCE_MUST_NOT_MATCH_EVENTTYPE = RESOURCE_MIGRATION + "must_not_match_some_eventype_body.json";
    private static final String RESOURCE_MATCH_ALL_LOGIN_EVENT = RESOURCE_MIGRATION + "match_all_login_event_request.json";

    // Scope constants
    private static final String SCOPE_SYSTEMSITE = "systemsite";
    private static final String SCOPE_DIGITALL = "digitall";

    // Event type constants
    private static final String EVENT_TYPE_FORM = "form";
    private static final String EVENT_TYPE_VIEW = "view";
    private static final String EVENT_TYPE_UPDATE_PROPERTIES = "updateProperties";
    private static final String EVENT_TYPE_SESSION_CREATED = "sessionCreated";

    // Profile constants
    private static final String PROFILE_FIRST_NAME = "firstName";
    private static final String PROFILE_INTERESTS = "interests";
    private static final String PROFILE_PAST_EVENTS = "pastEvents";

    // System item types
    private static final List<String> SYSTEM_ITEM_TYPES = Arrays.asList("segment", "rule", "scope");

    // Migration command
    private static final String MIGRATION_COMMAND = "unomi:migrate 1.6.0 true";
    private static final long MIGRATION_TIMEOUT = 900000L;
    private static final String REPAIR_MIGRATION_COMMAND = "unomi:migrate 4.0.1 true";
    private static final String REPAIR_EVENT_ID = "unomi-1095-repaired-event";

    private static String unmanagedEventWriteIndex;

    @Override
    @Before
    public void waitForStartup() throws InterruptedException {
        // Check search engine and apply any necessary fixes (e.g., default_template deletion)
        // This is called from BaseIT and will run before any migration setup
        checkSearchEngine();

        if (!persistenceCapabilities().snapshotRestoreMigration()) {
            System.out.println("snapshotRestoreMigration not supported for provider "
                    + getPersistenceBackend().providerId() + " — starting Unomi without legacy snapshot restore");
            super.waitForStartup();
            return;
        }

        System.out.println("Restoring snapshot into search engine...");
        LOGGER.info("Restoring snapshot into search engine...");

        // Restore snapshot from 1.6.x
        try (CloseableHttpClient httpClient = createSearchEngineHttpClient()) {
            // A prior migration IT (e.g. Migrate30) may have left open context-* indices.
            // Snapshot restore refuses to overwrite open indices, so clear them first.
            for (String index : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_PREFIX_CONTEXT)) {
                LOGGER.info("Deleting existing index before 1.6 snapshot restore: {}", index);
                MigrationUtils.deleteIndex(httpClient, getEsBaseUrl(), index);
            }
            // Its completed history would make this migration skip every 4.0.0 step.
            Files.deleteIfExists(Paths.get(karafData(), "migration", "history.json"));

            // Create snapshot repo
            HttpUtils.executePutRequest(httpClient, getEsSnapshotRepo(), resourceAsString(RESOURCE_CREATE_SNAPSHOTS_REPO), null);
            // Get snapshot, insure it exists
            String snapshot = HttpUtils.executeGetRequest(httpClient, getEsSnapshotRepo() + ES_SNAPSHOT_3, null);
            if (snapshot == null || !snapshot.contains(ES_SNAPSHOT_3)) {
                throw new RuntimeException("Unable to retrieve 1.6.x snapshot for ES restore");
            }
            // Restore the snapshot
            HttpUtils.executePostRequest(httpClient, getEsSnapshotRestoreUrl(), "{}", null);

            String snapshotStatus = HttpUtils.executeGetRequest(httpClient, getEsSnapshotStatus(), null);
            System.out.println("Snapshot status: " + snapshotStatus);
            LOGGER.info("Snapshot status: {}", snapshotStatus);

            fixRestoredIndexReplicas();

            // Get initial counts of items to compare after migration
            initCounts(httpClient);
        } catch (Throwable t) {
            throw new RuntimeException("Error during snapshot restore", t);
        }

        System.out.println("Launching migration from 1.6.0...");
        LOGGER.info("Launching migration from 1.6.0...");

        // Do migrate the data set
        String commandResults = null;
        try {
            commandResults = executeCommand(MIGRATION_COMMAND, MIGRATION_TIMEOUT, false);
        } catch (Throwable t) {
            LOGGER.error("Error during migration", t);
            System.err.println("Error during migration");
            t.printStackTrace();
            throw new RuntimeException("Error during migration", t);
        } finally {
            if (commandResults != null) {
                // Print the resulted output in the karaf shell directly
                System.out.println("Migration command output results:");
                System.out.println(commandResults);
            }
        }

        try (CloseableHttpClient repairHttpClient = createSearchEngineHttpClient()) {
            checkRepairOfRolloverIndex(repairHttpClient);
            // Unomi must roll this index over when it starts, see checkUnmanagedWriteIndexRolledOver
            unmanagedEventWriteIndex = rollOverWithoutTemplate(repairHttpClient, INDEX_PREFIX_CONTEXT + "event");
        } catch (Throwable t) {
            throw new RuntimeException("Error during the repair of a rollover index", t);
        }

        prepareSearchEngineAfterMigration();

        // Call super for starting Unomi and wait for the complete startup
        super.waitForStartup();
    }

    @After
    public void cleanup() throws InterruptedException {
        try {
            if (definitionsService != null && persistenceService != null) {
                removeItems(Profile.class);
                removeItems(ProfileAlias.class);
                removeItems(Session.class);
                removeItems(Event.class);
                removeItems(Scope.class);
                removeItems(GeonameEntry.class);
            }
        } catch (Throwable t) {
            LOGGER.error("Error during cleanup", t);
            System.err.println("Error during cleanup");
            t.printStackTrace();
        }
    }

    /**
     * Test that validates migrated data from 1.6.x snapshot.
     *
     * Note: ParserHelper warnings about missing action types (setRemoteHostInfoAction,
     * requestHeaderToProfilePropertyAction) and circular references in condition types are expected
     * for migrated data. These occur because:
     * 1. Some action types are from plugins that may not be fully loaded during rule validation
     * 2. Migrated rules may have malformed condition structures from the 1.6.x data
     * The system handles these gracefully by marking affected rules as invalid, which is acceptable
     * for migrated legacy data.
     */
    @Test
    public void checkMigratedData() throws Exception {
        Assume.assumeTrue(
                "snapshotRestoreMigration not supported for provider "
                        + getPersistenceBackend().providerId(),
                persistenceCapabilities().snapshotRestoreMigration());
        checkMergedProfilesAliases();
        checkProfileInterests();
        checkProfileTotalNbOfVisits();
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
        // 4.0.0 migration validations
        checkTenantIdsApplied();
        checkDefaultTenantCreated();
        checkDefinitionsServiceObjectsAccessible();
        checkLegacyQueryBuilderMigration();
        checkRolloverAfterMigration("event", "\"flattenedProperties\":{\"type\":\"flattened\"}");
        checkRolloverAfterMigration("session", "\"duration\":{\"type\":\"long\"}");
    }

    /**
     * Checks if at least the new index for events and sessions exists.
     * Also checks:
     * - duplicated sessions are correctly removed (-3 sessions in final count)
     * - persona sessions are now merged in session index due to index reduction in 2_2_0 (+2 sessions in final count)
     */
    private void checkEventSessionRollover2_2_0() throws IOException {
        Assert.assertTrue(MigrationUtils.indexExists(httpClient, getEsBaseUrl(), INDEX_EVENT + "000001"));
        Assert.assertTrue(MigrationUtils.indexExists(httpClient, getEsBaseUrl(), INDEX_SESSION + "000001"));

        int newEventcount = 0;
        for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_EVENT + "0")) {
            newEventcount += countItems(httpClient, eventIndex, null);
        }

        int newSessioncount = 0;
        for (String sessionIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_SESSION + "0")) {
            newSessioncount += countItems(httpClient, sessionIndex, null);
        }
        Assert.assertEquals(eventCount, newEventcount);
        Assert.assertEquals(sessionCount, newSessioncount);
    }

    private void checkIndexReductions2_2_0() throws IOException {
        // new index for system items:
        Assert.assertTrue(MigrationUtils.indexExists(httpClient, getEsBaseUrl(), INDEX_SYSTEMITEMS));

        // old indices should be removed:
        for (String oldSystemItemsIndex : oldSystemItemsIndices) {
            Assert.assertFalse(MigrationUtils.indexExists(httpClient, getEsBaseUrl(), oldSystemItemsIndex));
        }
    }

    /**
     * Multiple index mappings have been update, check a simple check that after migration those mappings contains the latest modifications.
     */
    private void checkForMappingUpdates() throws IOException {
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"match\":\"*\",\"match_mapping_type\":\"string\",\"mapping\":{\"analyzer\":\"folding\""));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"condition\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"entryCondition\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"parentCondition\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"startEvent\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"data\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_mapping", null).contains("\"parameterValues\":{\"type\":\"object\",\"enabled\":false}"));
        Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_PROFILE + "/_mapping", null).contains("\"interests\":{\"type\":\"nested\""));
        for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_EVENT)) {
            Assert.assertTrue(HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + eventIndex + "/_mapping", null).contains("\"flattenedProperties\":{\"type\":\"flattened\"}"));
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
        List<Event> events = persistenceService.query("eventType", EVENT_TYPE_FORM, null, Event.class);
        for (Event formEvent : events) {
            Assert.assertEquals(0, formEvent.getProperties().size());
            Map<String, Object> fields = (Map<String, Object>) formEvent.getFlattenedProperties().get("fields");
            Assert.assertFalse(fields.isEmpty());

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
        List<Event> events = persistenceService.query("eventType", EVENT_TYPE_VIEW, null, Event.class);
        List<String> digitallLoginEvent = Arrays.asList("4054a3e0-35ef-4256-999b-b9c05c1209f1", "f3f71ff8-2d6d-4b6c-8bdc-cb39905cddfe", "ff24ae6f-5a98-421e-aeb0-e86855b462ff");
        for (Event loginEvent : events) {
            if (loginEvent.getItemId().equals("5c4ac1df-f42b-4117-9432-12fdf9ecdf98")) {
                Assert.assertEquals("systemsite", loginEvent.getScope());
                Assert.assertEquals("systemsite", loginEvent.getTarget().getScope());
                Assert.assertEquals("systemsite", loginEvent.getSource().getScope());
            }
            if (digitallLoginEvent.contains(loginEvent.getItemId())) {
                Assert.assertEquals("digitall", loginEvent.getScope());
                Assert.assertEquals("digitall", loginEvent.getTarget().getScope());
                Assert.assertEquals("digitall", loginEvent.getSource().getScope());
            }
        }
    }

    /**
     * Data set contains a view event (id: a4aa836b-c437-48ef-be02-6fbbcba3a1de) with two interests: football:50 and basketball:30
     * Data set contains a view event (id: 34d53399-f173-451f-8d48-f34f5d9618a9) with two URL Parameters: paramerter_test:value, multiple_paramerter_test:[value1, value2]
     */
    private void checkViewEventRestructured() {
        List<Event> events = persistenceService.query("eventType", EVENT_TYPE_VIEW, null, Event.class);
        for (Event viewEvent : events) {
            // check interests
            if (Objects.equals(viewEvent.getItemId(), "a4aa836b-c437-48ef-be02-6fbbcba3a1de")) {
                CustomItem target = (CustomItem) viewEvent.getTarget();
                Assert.assertNull(target.getProperties().get(PROFILE_INTERESTS));
                Map<String, Object> interests = (Map<String, Object>) viewEvent.getFlattenedProperties().get(PROFILE_INTERESTS);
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
        Assert.assertEquals(0, persistenceService.query("eventType", EVENT_TYPE_UPDATE_PROPERTIES, null, Event.class).size());
        Assert.assertEquals(0, persistenceService.query("eventType", EVENT_TYPE_SESSION_CREATED, null, Event.class).size());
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
            if (SCOPE_DIGITALL.equals(loginEvent[1])) {
                Assert.assertEquals(event.getScope(), SCOPE_DIGITALL);
            } else {
                Assert.assertEquals(event.getScope(), SCOPE_SYSTEMSITE);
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
        Assert.assertEquals("test_profile", profile.getProperty(PROFILE_FIRST_NAME));

        List<Map<String, Object>> interests = (List<Map<String, Object>>) profile.getProperty(PROFILE_INTERESTS);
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
     * Data set contains a profile (id: 468ca2bf-7d24-41ea-9ef4-5b96f78207e4) with a property named totalNbOfVisits set to 3
     * --> Because that profile has only one session, the nbOfVisits should be set to 1 after migration 4.0.0-00
     * All other profiles that had an existing nbOfVisits should now have the totalNbOfVisits property set.
     */
    private void checkProfileTotalNbOfVisits() {
        // check that totalNbOfVisits have been set for a specific profile
        Profile profile = persistenceService.load("468ca2bf-7d24-41ea-9ef4-5b96f78207e4", Profile.class);
        Assert.assertEquals("Bill", profile.getProperty("firstName"));
        Assert.assertNotNull("Profile " + profile.getItemId() + " is missing totalNbOfVisits property", profile.getProperty("totalNbOfVisits"));
        Assert.assertEquals("Profile " + profile.getItemId() + " has not the expected value for totalNbOfVisits", 3, profile.getProperty("totalNbOfVisits"));
        Assert.assertNotNull("Profile " + profile.getItemId() + " is missing nbOfVisits property", profile.getProperty("nbOfVisits"));
        Assert.assertEquals("Profile " + profile.getItemId() + " has not the expected value for nbOfVisits",3, profile.getProperty("nbOfVisits"));

        // check that nbOfVisits have been corrected set for a specific profile
        profile = persistenceService.load("ad6dc96a-964e-4f6a-b3dc-2395b6e8a069", Profile.class);
        Assert.assertEquals("Leonard", profile.getProperty("firstName"));
        Assert.assertNotNull("Profile " + profile.getItemId() + " is missing totalNbOfVisits property", profile.getProperty("totalNbOfVisits"));
        Assert.assertEquals("Profile " + profile.getItemId() + " has not the expected value for totalNbOfVisits", 15, profile.getProperty("totalNbOfVisits"));
        Assert.assertNotNull("Profile " + profile.getItemId() + " is missing nbOfVisits property", profile.getProperty("nbOfVisits"));
        Assert.assertEquals("Profile " + profile.getItemId() + " has not the expected value for nbOfVisits",1, profile.getProperty("nbOfVisits"));

        // check that the totalNbOfVisits property has been set for all profiles
        List<Profile> allProfiles = persistenceService.getAllItems(Profile.class);
        Assert.assertFalse("No profiles found in the data set", allProfiles.isEmpty());
        for (Profile p : allProfiles) {
            if (p.getProperties().containsKey("nbOfVisits")) {
                Assert.assertNotNull("Profile " + p.getItemId() + " is missing totalNbOfVisits property", p.getProperty("totalNbOfVisits"));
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
            Assert.assertEquals(masterProfile, alias.getProfileID());

            // control the merged profile do not exist anymore
            Assert.assertNull(persistenceService.load(mergedProfile, Profile.class));
        }

        // Check master profile still exists a no alias have been created for him
        Assert.assertNotNull(persistenceService.load(masterProfile, Profile.class));
        Assert.assertNull(persistenceService.load(masterProfile, ProfileAlias.class));
    }

    private void initCounts(CloseableHttpClient httpClient) {
        try {
            for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_EVENT + "date")) {
                getScopeFromEvents(httpClient, eventIndex);
                eventCount += countItems(httpClient, eventIndex, resourceAsString(RESOURCE_MUST_NOT_MATCH_EVENTTYPE));
            }

            for (String sessionIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_SESSION + "date")) {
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
        String alias = INDEX_PREFIX_CONTEXT + itemType;
        JsonNode rollover = getObjectMapper().readTree(HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + alias + "/_rollover", "{}", null));
        String newIndex = rollover.path("new_index").asText();
        Assert.assertTrue("The rollover of " + alias + " must create a new index", rollover.path("rolled_over").asBoolean());

        String mapping = HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + newIndex + "/_mapping", null);
        Assert.assertTrue("The index " + newIndex + " must have the Unomi mapping of " + itemType, mapping.contains(expectedMapping));
        String settings = HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + newIndex + "/_settings", null);
        Assert.assertTrue("The index " + newIndex + " must have the rollover alias " + alias, settings.contains("\"rollover_alias\":\"" + alias + "\""));
    }

    /**
     * A rollover without the rollover template creates an index with the default mapping of the search engine and
     * without lifecycle settings. The 4.0.2 migration step must reindex that index with the mapping of Unomi, attach
     * it to the rollover policy and keep it as the write index of the alias.
     */
    private void checkRepairOfRolloverIndex(CloseableHttpClient client) throws Exception {
        String alias = INDEX_PREFIX_CONTEXT + "event";
        String brokenIndex = rollOverWithoutTemplate(client, alias);
        HttpUtils.executePutRequest(client, getEsBaseUrl() + "/" + brokenIndex + "/_doc/" + REPAIR_EVENT_ID + "?refresh=true",
                "{\"itemId\":\"" + REPAIR_EVENT_ID + "\",\"itemType\":\"event\",\"eventType\":\"unomi-1095\",\"scope\":\"Site-\\u00C9\","
                        + "\"flattenedProperties\":{\"pageInfo\":\"value\"}}", null);
        Assert.assertEquals("Before the repair, a term query on the scope must not find the event of " + brokenIndex,
                0, countScope(client, brokenIndex, "site-e"));

        String commandResults = executeCommand(REPAIR_MIGRATION_COMMAND, MIGRATION_TIMEOUT, false);
        System.out.println("Repair migration command output results:");
        System.out.println(commandResults);

        String mapping = HttpUtils.executeGetRequest(client, getEsBaseUrl() + "/" + brokenIndex + "/_mapping", null);
        Assert.assertTrue("The repaired index " + brokenIndex + " must have the Unomi mapping of event",
                mapping.contains("\"flattenedProperties\":{\"type\":\"flattened\"}"));
        String settings = HttpUtils.executeGetRequest(client, getEsBaseUrl() + "/" + brokenIndex + "/_settings", null);
        Assert.assertTrue("The repaired index " + brokenIndex + " must have the rollover alias " + alias,
                settings.contains("\"rollover_alias\":\"" + alias + "\""));
        Assert.assertEquals("The repaired index must stay the write index of " + alias, brokenIndex, getWriteIndex(client, alias));
        Assert.assertEquals("After the repair, a term query on the scope must find the event of " + brokenIndex,
                1, countScope(client, brokenIndex, "site-e"));

        checkRepairResumedAfterInterruption(client, alias, brokenIndex, false);
        checkRepairResumedAfterInterruption(client, alias, brokenIndex, true);

        HttpUtils.executeDeleteRequest(client, getEsBaseUrl() + "/" + brokenIndex + "/_doc/" + REPAIR_EVENT_ID + "?refresh=true", null);
    }

    /**
     * A repair can stop after it deleted the original index, or after it created the new index and before the end of
     * the copy. The documents are then only in the clone. The next run must copy them, and keep the write index.
     */
    private void checkRepairResumedAfterInterruption(CloseableHttpClient client, String alias, String index, boolean indexDeleted) throws Exception {
        String indexUrl = getEsBaseUrl() + "/" + index;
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

        System.out.println(executeCommand(REPAIR_MIGRATION_COMMAND, MIGRATION_TIMEOUT, false));

        Assert.assertEquals("The resumed repair must copy the event of " + clone, 1, countScope(client, index, "site-e"));
        Assert.assertFalse("The resumed repair must delete " + clone, MigrationUtils.indexExists(client, getEsBaseUrl(), clone));
        Assert.assertEquals("The resumed repair must keep the write index of " + alias, index, getWriteIndex(client, alias));
        Assert.assertTrue("The index " + index + " must have the rollover alias " + alias,
                HttpUtils.executeGetRequest(client, indexUrl + "/_settings", null).contains("\"rollover_alias\":\"" + alias + "\""));
    }

    /**
     * Unomi must roll an alias over when it starts, if the write index of the alias has no lifecycle settings.
     */
    private void checkUnmanagedWriteIndexRolledOver() throws IOException {
        String alias = INDEX_PREFIX_CONTEXT + "event";
        String writeIndex = getWriteIndex(httpClient, alias);
        Assert.assertNotEquals("Unomi must roll " + alias + " over when its write index has no lifecycle settings",
                unmanagedEventWriteIndex, writeIndex);
        String settings = HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + writeIndex + "/_settings", null);
        Assert.assertTrue("The index " + writeIndex + " must have the rollover alias " + alias,
                settings.contains("\"rollover_alias\":\"" + alias + "\""));

        // The index without the Unomi mapping received no event after the rollover: remove it for the mapping checks
        Assert.assertEquals(0, countItems(httpClient, unmanagedEventWriteIndex, "{\"query\":{\"match_all\":{}}}"));
        HttpUtils.executeDeleteRequest(httpClient, getEsBaseUrl() + "/" + unmanagedEventWriteIndex, null);
    }

    private String rollOverWithoutTemplate(CloseableHttpClient client, String alias) throws IOException {
        String templateName = alias + "-rollover-template";
        if (HttpUtils.executeGetRequest(client, getEsBaseUrl() + "/_index_template", null).contains("\"name\":\"" + templateName + "\"")) {
            HttpUtils.executeDeleteRequest(client, getEsBaseUrl() + "/_index_template/" + templateName, null);
        }
        JsonNode rollover = getObjectMapper().readTree(HttpUtils.executePostRequest(client, getEsBaseUrl() + "/" + alias + "/_rollover", "{}", null));
        Assert.assertTrue("The rollover of " + alias + " must create a new index", rollover.path("rolled_over").asBoolean());
        return rollover.path("new_index").asText();
    }

    private String getWriteIndex(CloseableHttpClient client, String alias) throws IOException {
        JsonNode indices = getObjectMapper().readTree(HttpUtils.executeGetRequest(client, getEsBaseUrl() + "/_alias/" + alias, null));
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
        JsonNode count = getObjectMapper().readTree(HttpUtils.executePostRequest(client, getEsBaseUrl() + "/" + index + "/_count",
                "{\"query\":{\"term\":{\"scope\":\"" + scope + "\"}}}", null));
        return count.get("count").asInt();
    }

    private void countNumberOfSessionIndices() {
        try {
           Set<String> sessionIndices = MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), "context-session");
            Assert.assertEquals(2, sessionIndices.size());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
    private void getScopeFromEvents(CloseableHttpClient httpClient, String eventIndex) throws IOException {
        String requestBody = resourceAsString(RESOURCE_MATCH_ALL_LOGIN_EVENT);
        JsonNode jsonNode = getObjectMapper().readTree(HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + eventIndex + "/_search", requestBody, null));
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

    private int countItems(CloseableHttpClient httpClient, String index, String requestBody) throws IOException {
        if (requestBody == null) {
            requestBody = resourceAsString(RESOURCE_MUST_NOT_MATCH_EVENTTYPE);
        }
        JsonNode jsonNode = getObjectMapper().readTree(HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + index + "/_count", requestBody, null));
        return jsonNode.get("count").asInt();
    }

    /**
     * Data set contains 2 events that had a value in properties.path:
     * The properties.path should have been moved to properties.pageInfo.pagePath
     */
    private void checkPagePathForEventView() {
        Assert.assertEquals(2, persistenceService.query("target.properties.pageInfo.pagePath", "/path/to/migrate/to/pageInfo", null, Event.class).size());
        Assert.assertEquals(0, persistenceService.query("properties.path", "/path/to/migrate/to/pageInfo", null, Event.class).size());
    }

    /**
     * Data set contains a profile (id: 164adad8-6885-45b6-8e9d-512bf4a7d10d) with a system property pastEvents that contains 5 events with key eventTriggeredabcdefgh
     * This test ensures that the pastEvents have been migrated to the new data structure
     */
    private void checkPastEvents() {
        Profile profile = persistenceService.load("164adad8-6885-45b6-8e9d-512bf4a7d10d", Profile.class);
        List<Map<String, Object>> pastEvents = ((List<Map<String, Object>>) profile.getSystemProperties().get(PROFILE_PAST_EVENTS));
        Assert.assertEquals(1, pastEvents.size());
        Assert.assertEquals("eventTriggeredabcdefgh", pastEvents.get(0).get("key"));
        Assert.assertEquals(5, (int) pastEvents.get(0).get("count"));
    }

    /**
     * Check that tenant IDs have been properly applied to documents and audit metadata is initialized
     */
    private void checkTenantIdsApplied() throws IOException {
        // Check profile IDs have tenant prefix and audit metadata
        checkDocumentsInIndex(INDEX_PROFILE, TEST_TENANT_ID, false);

        // Check event IDs have tenant prefix and audit metadata
        for (String eventIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_EVENT)) {
            checkDocumentsInIndex(eventIndex, TEST_TENANT_ID, false);
        }

        // Check session IDs have tenant prefix and audit metadata
        for (String sessionIndex : MigrationUtils.getIndexesPrefixedBy(httpClient, getEsBaseUrl(), INDEX_SESSION)) {
            checkDocumentsInIndex(sessionIndex, TEST_TENANT_ID, false);
        }

        // Check system items have either system or test tenant prefix and audit metadata
        // Check all system items in the systemitems index (no need to iterate by type)
        checkDocumentsInIndex(INDEX_SYSTEMITEMS, null, true);
    }

    /**
     * Helper method to check tenant IDs and audit metadata for documents in an index
     * @param indexName The name of the index to check
     * @param expectedTenantId The expected tenant ID for non-system items
     * @param isSystemIndex Whether this is a system index that can have both system and test tenant IDs
     */
    private void checkDocumentsInIndex(String indexName, String expectedTenantId, boolean isSystemIndex) throws IOException {
        String query = HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + indexName + "/_search?size=10", null);
        JsonNode jsonNode = getObjectMapper().readTree(query);
        if (jsonNode.has("hits") && jsonNode.get("hits").has("hits") && !jsonNode.get("hits").get("hits").isEmpty()) {
            for (JsonNode hit : jsonNode.get("hits").get("hits")) {
                JsonNode source = hit.get("_source");
                String itemId = hit.get("_id").asText();

                // Check document ID prefix
                if (isSystemIndex) {
                    boolean hasValidPrefix = itemId.startsWith("system_") || itemId.startsWith(TEST_TENANT_ID + "_");
                    Assert.assertTrue("System item ID should have either system or test tenant prefix: " + itemId, hasValidPrefix);
                } else {
                    Assert.assertTrue("Document ID should have tenant prefix: " + itemId, itemId.startsWith(expectedTenantId + "_"));
                }

                // Check tenant ID in source
                Assert.assertNotNull("Tenant ID should be set in source", source.get("tenantId"));
                String actualTenantId = source.get("tenantId").asText();
                if (isSystemIndex) {
                    String systemExpectedTenantId = itemId.startsWith("system_") ? "system" : TEST_TENANT_ID;
                    Assert.assertEquals("Tenant ID in source should match prefix", systemExpectedTenantId, actualTenantId);
                } else {
                    Assert.assertEquals("Tenant ID in source should match prefix", expectedTenantId, actualTenantId);
                }

                // Check audit metadata
                checkAuditMetadata(source, itemId);
            }
        }
    }

    /**
     * Helper method to check audit metadata fields
     * @param source The document source containing the metadata
     * @param itemId Document id included in assertion messages
     */
    private void checkAuditMetadata(JsonNode source, String itemId) {
        Assert.assertNotNull("Created by should be set for " + itemId, source.get("createdBy"));
        String createdBy = source.get("createdBy").asText();
        // After migration, documents may be refreshed by bundles during startup,
        // which changes createdBy from system-migration-4.0.0 to system-bundle
        // Both are valid - migration sets it, bundles may refresh it
        boolean isValidCreatedBy = "system-migration-4.0.0".equals(createdBy) || "system-bundle".equals(createdBy);
        Assert.assertTrue("Created by should be system-migration-4.0.0 or system-bundle for " + itemId + ", but was: " + createdBy, isValidCreatedBy);
        Assert.assertNotNull("Creation date should be set for " + itemId, source.get("creationDate"));
        Assert.assertNotNull("Last modified by should be set for " + itemId, source.get("lastModifiedBy"));
        String lastModifiedBy = source.get("lastModifiedBy").asText();
        // Similarly, lastModifiedBy may be updated by bundles after migration
        boolean isValidLastModifiedBy = "system-migration-4.0.0".equals(lastModifiedBy) || "system-bundle".equals(lastModifiedBy);
        Assert.assertTrue("Last modified by should be system-migration-4.0.0 or system-bundle for " + itemId + ", but was: " + lastModifiedBy, isValidLastModifiedBy);
        Assert.assertNotNull("Last modification date should be set for " + itemId, source.get("lastModificationDate"));
    }

    /**
     * Helper method to check audit metadata fields for definitions service objects.
     * These can be either migrated (system-migration-4.0.0) or bundle-deployed (system-bundle).
     * @param source The document source containing the metadata
     */
    private void checkAuditMetadataForDefinitions(JsonNode source) {
        Assert.assertNotNull("Created by should be set", source.get("createdBy"));
        String createdBy = source.get("createdBy").asText();
        boolean isValidCreatedBy = "system-migration-4.0.0".equals(createdBy) || "system-bundle".equals(createdBy);
        Assert.assertTrue("Created by should be system-migration-4.0.0 or system-bundle, but was: " + createdBy, isValidCreatedBy);
        Assert.assertNotNull("Creation date should be set", source.get("creationDate"));
        Assert.assertNotNull("Last modified by should be set", source.get("lastModifiedBy"));
        String lastModifiedBy = source.get("lastModifiedBy").asText();
        boolean isValidLastModifiedBy = "system-migration-4.0.0".equals(lastModifiedBy) || "system-bundle".equals(lastModifiedBy);
        Assert.assertTrue("Last modified by should be system-migration-4.0.0 or system-bundle, but was: " + lastModifiedBy, isValidLastModifiedBy);
        Assert.assertNotNull("Last modification date should be set", source.get("lastModificationDate"));
    }

    /**
     * Test that the default tenant was created during migration (migrate-4.0.0-10-tenantInitialization)
     */
    private void checkDefaultTenantCreated() throws Exception {
        Assume.assumeTrue(
                "snapshotRestoreMigration not supported for provider "
                        + getPersistenceBackend().providerId(),
                persistenceCapabilities().snapshotRestoreMigration());

        // Check that the default tenant index exists
        Assert.assertTrue("Default tenant index should exist", MigrationUtils.indexExists(httpClient, getEsBaseUrl(), INDEX_PREFIX_CONTEXT + "tenant"));

        // Check that the default tenant was created with correct structure
        String tenantId = "itTestTenant"; // This should match the tenant ID from migration config
        Tenant defaultTenant = tenantService.getTenant(tenantId);

        // If the default tenant doesn't exist, check if it was created during migration
        // The migration creates a tenant with the ID from the migration config
        if (defaultTenant == null) {
            // Check if tenant exists in Elasticsearch directly
            String query = HttpUtils.executeGetRequest(httpClient, getEsBaseUrl() + "/" + INDEX_PREFIX_CONTEXT + "tenant/_search?q=itemId:" + tenantId, null);
            JsonNode jsonNode = getObjectMapper().readTree(query);
            if (jsonNode.has("hits") && jsonNode.get("hits").has("hits") && !jsonNode.get("hits").get("hits").isEmpty()) {
                JsonNode tenantDoc = jsonNode.get("hits").get("hits").get(0).get("_source");
                Assert.assertEquals("Default tenant should have correct itemId", tenantId, tenantDoc.get("itemId").asText());
                Assert.assertEquals("Default tenant should have correct tenantId", "system", tenantDoc.get("tenantId").asText());
                Assert.assertEquals("Default tenant should have correct createdBy", "system-migration-4.0.0", tenantDoc.get("createdBy").asText());
            }
        } else {
            Assert.assertEquals("Default tenant should have correct itemId", tenantId, defaultTenant.getItemId());
            Assert.assertNotNull("Default tenant should have API keys", defaultTenant.getPublicApiKey());
            Assert.assertNotNull("Default tenant should have private API key", defaultTenant.getPrivateApiKey());
        }
    }

    /**
     * Test that all objects managed by the definitions service (condition types, action types)
     * have been properly migrated and are accessible by the current tenant.
     * This ensures that all condition types and action types stored in the systemitems index
     * have proper tenant information, audit metadata, and are accessible via definitionsService.
     */
    private void checkDefinitionsServiceObjectsAccessible() throws Exception {
        Assume.assumeTrue(
                "snapshotRestoreMigration not supported for provider "
                        + getPersistenceBackend().providerId(),
                persistenceCapabilities().snapshotRestoreMigration());

        // Refresh the definitions service cache to ensure migrated items are loaded
        // This is necessary because items might be in persistence but not yet in cache
        definitionsService.refresh();

        // Wait a bit for the refresh to complete (refresh is asynchronous in some cases)
        Thread.sleep(1000);

        // Check condition types
        checkDefinitionsServiceObjects("conditionType", "condition types");

        // Check action types
        checkDefinitionsServiceObjects("actionType", "action types");
    }

    /**
     * Helper method to check definitions service objects (condition types or action types)
     * @param itemType The item type to check ("conditionType" or "actionType")
     * @param itemTypeDescription Human-readable description for error messages
     */
    private void checkDefinitionsServiceObjects(String itemType, String itemTypeDescription) throws IOException {
        // Query systemitems index for all items of this type
        ObjectNode query = JsonNodeFactory.instance.objectNode();
        ObjectNode termQuery = JsonNodeFactory.instance.objectNode();
        termQuery.put("itemType.keyword", itemType);
        ObjectNode queryWrapper = JsonNodeFactory.instance.objectNode();
        queryWrapper.set("term", termQuery);
        query.set("query", queryWrapper);
        query.put("size", 1000);

        String response = HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_search", getObjectMapper().writeValueAsString(query), null);
        JsonNode jsonNode = getObjectMapper().readTree(response);

        Set<String> itemIds = new HashSet<>();
        if (jsonNode.has("hits") && jsonNode.get("hits").has("hits")) {
            for (JsonNode hit : jsonNode.get("hits").get("hits")) {
                JsonNode source = hit.get("_source");
                String itemId = hit.get("_id").asText();

                // Verify tenant ID is set (should be test tenant after migration, except for some exceptions)
                Assert.assertNotNull("Tenant ID should be set for " + itemTypeDescription + ": " + itemId, source.get("tenantId"));
                String tenantId = source.get("tenantId").asText();

                // Verify document ID has appropriate tenant prefix
                // Most definitions service objects should be migrated to test tenant, but some may remain as system
                boolean hasValidPrefix = itemId.startsWith(TEST_TENANT_ID + "_") || itemId.startsWith("system_");
                Assert.assertTrue("Document ID should have test tenant or system prefix for " + itemTypeDescription + ": " + itemId, hasValidPrefix);

                // Verify tenant ID matches the prefix (most should be test tenant)
                String expectedTenantId = itemId.startsWith(TEST_TENANT_ID + "_") ? TEST_TENANT_ID : "system";
                Assert.assertEquals("Tenant ID should match prefix for " + itemTypeDescription + ": " + itemId, expectedTenantId, tenantId);

                // Definitions that exist in persistent storage are either:
                // 1. Legacy definitions that were migrated (should have migration audit metadata)
                // 2. Bundle-deployed definitions that were persisted (should also have audit metadata)
                // In both cases, they should have proper audit metadata
                checkAuditMetadataForDefinitions(source);

                // Extract itemId from source (may be different from document _id if migrated)
                // For system items, the actual itemId should not include the itemType suffix
                // (e.g., "anonymizeProfileEventCondition" not "anonymizeProfileEventCondition_conditiontype")
                String extractedItemId;
                if (source.has("itemId")) {
                    extractedItemId = source.get("itemId").asText();
                } else {
                    // Fallback to document ID without prefix
                    // For system items, document ID format is: tenantId_itemId_itemType
                    // So we need to strip both the tenant prefix and the itemType suffix
                    String strippedId = itemId;
                    if (itemId.startsWith(TEST_TENANT_ID + "_")) {
                        strippedId = itemId.substring((TEST_TENANT_ID + "_").length());
                    } else if (itemId.startsWith("system_")) {
                        strippedId = itemId.substring("system_".length());
                    }
                    extractedItemId = strippedId;
                }

                // Strip itemType suffix if present (e.g., "_conditiontype" or "_actiontype")
                // The itemType suffix matches the itemType being checked
                // This handles cases where the source.itemId or document _id includes the suffix
                String itemTypeSuffix = "_" + itemType.toLowerCase();
                if (extractedItemId.endsWith(itemTypeSuffix)) {
                    extractedItemId = extractedItemId.substring(0, extractedItemId.length() - itemTypeSuffix.length());
                }

                itemIds.add(extractedItemId);
            }
        }

        // Verify all items are accessible via definitionsService
        Set<String> inaccessibleItems = new HashSet<>();
        for (String itemId : itemIds) {
            if ("conditionType".equals(itemType)) {
                ConditionType conditionType = definitionsService.getConditionType(itemId);
                if (conditionType == null) {
                    inaccessibleItems.add(itemId);
                }
            } else if ("actionType".equals(itemType)) {
                ActionType actionType = definitionsService.getActionType(itemId);
                if (actionType == null) {
                    inaccessibleItems.add(itemId);
                }
            }
        }

        Assert.assertTrue("All " + itemTypeDescription + " should be accessible via definitionsService. Missing: " + inaccessibleItems,
                inaccessibleItems.isEmpty());
    }

    /**
     * Test that condition types with legacy queryBuilder IDs have been migrated to use new queryBuilder IDs.
     * This verifies that the migrate-4.0.0-15-updateLegacyQueryBuilder migration script correctly updates
     * all condition types that use legacy *ESQueryBuilder syntax to use the new generic QueryBuilder syntax.
     */
    private void checkLegacyQueryBuilderMigration() throws Exception {
        Assume.assumeTrue(
                "snapshotRestoreMigration not supported for provider "
                        + getPersistenceBackend().providerId(),
                persistenceCapabilities().snapshotRestoreMigration());

        // Refresh the definitions service cache to ensure migrated items are loaded
        definitionsService.refresh();
        Thread.sleep(1000);

        // Legacy to new queryBuilder ID mappings
        // Based on ConditionQueryBuilderDispatcher.LEGACY_TO_NEW_QUERY_BUILDER_IDS
        String[][] legacyMappings = {
            {"idsConditionESQueryBuilder", "idsConditionQueryBuilder"},
            {"geoLocationByPointSessionConditionESQueryBuilder", "geoLocationByPointSessionConditionQueryBuilder"},
            {"pastEventConditionESQueryBuilder", "pastEventConditionQueryBuilder"},
            {"booleanConditionESQueryBuilder", "booleanConditionQueryBuilder"},
            {"notConditionESQueryBuilder", "notConditionQueryBuilder"},
            {"matchAllConditionESQueryBuilder", "matchAllConditionQueryBuilder"},
            {"propertyConditionESQueryBuilder", "propertyConditionQueryBuilder"},
            {"sourceEventPropertyConditionESQueryBuilder", "sourceEventPropertyConditionQueryBuilder"},
            {"nestedConditionESQueryBuilder", "nestedConditionQueryBuilder"}
        };

        // Query systemitems index for condition types
        ObjectNode query = JsonNodeFactory.instance.objectNode();
        ObjectNode termQuery = JsonNodeFactory.instance.objectNode();
        termQuery.put("itemType.keyword", "conditiontype");
        ObjectNode queryWrapper = JsonNodeFactory.instance.objectNode();
        queryWrapper.set("term", termQuery);
        query.set("query", queryWrapper);
        query.put("size", 1000);

        String response = HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + INDEX_SYSTEMITEMS + "/_search", getObjectMapper().writeValueAsString(query), null);
        JsonNode jsonNode = getObjectMapper().readTree(response);

        int conditionTypesChecked = 0;
        int conditionTypesWithLegacyIds = 0;
        int conditionTypesWithNewIds = 0;

        if (jsonNode.has("hits") && jsonNode.get("hits").has("hits")) {
            for (JsonNode hit : jsonNode.get("hits").get("hits")) {
                JsonNode source = hit.get("_source");

                // Only check condition types that have a queryBuilder field
                if (source.has("queryBuilder")) {
                    String queryBuilder = source.get("queryBuilder").asText();
                    conditionTypesChecked++;

                    // Check if this is a legacy ID
                    boolean isLegacyId = false;
                    for (String[] mapping : legacyMappings) {
                        if (mapping[0].equals(queryBuilder)) {
                            isLegacyId = true;
                            conditionTypesWithLegacyIds++;
                            String expectedNewId = mapping[1];
                            Assert.fail("Condition type " + source.get("itemId") + " still has legacy queryBuilder ID: " + queryBuilder +
                                      ". Expected: " + expectedNewId);
                            break;
                        }
                    }

                    // Check if this is a new ID (verify migration worked)
                    if (!isLegacyId) {
                        for (String[] mapping : legacyMappings) {
                            if (mapping[1].equals(queryBuilder)) {
                                conditionTypesWithNewIds++;
                                break;
                            }
                        }
                    }
                }
            }
        }

        // Verify that no condition types have legacy IDs
        Assert.assertEquals("All condition types with legacy queryBuilder IDs should have been migrated. Found " +
                          conditionTypesWithLegacyIds + " condition types still using legacy IDs",
                          0, conditionTypesWithLegacyIds);

        LOGGER.info("Checked {} condition types for legacy queryBuilder IDs. Found {} with new IDs.",
                   conditionTypesChecked, conditionTypesWithNewIds);

        // Verify that rules and segments don't have embedded condition types with legacy queryBuilder IDs
        // Rules and segments only store conditionTypeId references, not full ConditionType objects,
        // but we should verify this to be safe
        checkRulesAndSegmentsForEmbeddedConditionTypes();
    }

    /**
     * Verifies that rules and segments don't have embedded ConditionType objects with legacy queryBuilder IDs.
     * Rules and segments should only store conditionTypeId references, not full ConditionType objects.
     * This test ensures that even if there were any embedded condition types in the past, they don't exist now.
     */
    private void checkRulesAndSegmentsForEmbeddedConditionTypes() throws Exception {
        String[][] legacyMappings = {
            {"idsConditionESQueryBuilder", "idsConditionQueryBuilder"},
            {"geoLocationByPointSessionConditionESQueryBuilder", "geoLocationByPointSessionConditionQueryBuilder"},
            {"pastEventConditionESQueryBuilder", "pastEventConditionQueryBuilder"},
            {"booleanConditionESQueryBuilder", "booleanConditionQueryBuilder"},
            {"notConditionESQueryBuilder", "notConditionQueryBuilder"},
            {"matchAllConditionESQueryBuilder", "matchAllConditionQueryBuilder"},
            {"propertyConditionESQueryBuilder", "propertyConditionQueryBuilder"},
            {"sourceEventPropertyConditionESQueryBuilder", "sourceEventPropertyConditionQueryBuilder"},
            {"nestedConditionESQueryBuilder", "nestedConditionQueryBuilder"}
        };

        // Check rules index (rules are stored in systemitems index with itemType="rule")
        // We need to query systemitems for rules, not a separate rules index
        String rulesIndex = INDEX_SYSTEMITEMS;
        if (MigrationUtils.indexExists(httpClient, getEsBaseUrl(), rulesIndex)) {
            // Query for rules (itemType="rule") with condition field
            ObjectNode query = JsonNodeFactory.instance.objectNode();
            ObjectNode boolQuery = JsonNodeFactory.instance.objectNode();
            ObjectNode termItemType = JsonNodeFactory.instance.objectNode();
            termItemType.put("itemType.keyword", "rule");
            boolQuery.set("must", JsonNodeFactory.instance.arrayNode().add(JsonNodeFactory.instance.objectNode().set("term", termItemType)));
            query.set("query", JsonNodeFactory.instance.objectNode().set("bool", boolQuery));
            query.put("size", 100);
            query.put("_source", "condition");

            String response = HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + rulesIndex + "/_search",
                getObjectMapper().writeValueAsString(query), null);
            JsonNode jsonNode = getObjectMapper().readTree(response);

            int rulesChecked = 0;
            int rulesWithEmbeddedConditionTypes = 0;

            if (jsonNode.has("hits") && jsonNode.get("hits").has("hits")) {
                for (JsonNode hit : jsonNode.get("hits").get("hits")) {
                    JsonNode source = hit.get("_source");
                    if (source.has("condition")) {
                        rulesChecked++;
                        // Check if condition has embedded conditionType with queryBuilder
                        JsonNode condition = source.get("condition");
                        if (condition.has("conditionType") && condition.get("conditionType").has("queryBuilder")) {
                            rulesWithEmbeddedConditionTypes++;
                            String queryBuilder = condition.get("conditionType").get("queryBuilder").asText();
                            // Check if it's a legacy ID
                            for (String[] mapping : legacyMappings) {
                                if (mapping[0].equals(queryBuilder)) {
                                    Assert.fail("Rule " + hit.get("_id").asText() + " has embedded ConditionType with legacy queryBuilder ID: " +
                                              queryBuilder + ". Rules should only store conditionTypeId references, not full ConditionType objects.");
                                }
                            }
                        }
                    }
                }
            }

            LOGGER.info("Checked {} rules for embedded ConditionType objects. Found {} with embedded types (should be 0).",
                       rulesChecked, rulesWithEmbeddedConditionTypes);
            Assert.assertEquals("Rules should not have embedded ConditionType objects. Found " + rulesWithEmbeddedConditionTypes +
                              " rules with embedded types.", 0, rulesWithEmbeddedConditionTypes);
        }

        // Check segments index (segments are stored in systemitems index with itemType="segment")
        // We need to query systemitems for segments, not a separate segments index
        String segmentsIndex = INDEX_SYSTEMITEMS;
        if (MigrationUtils.indexExists(httpClient, getEsBaseUrl(), segmentsIndex)) {
            // Query for segments (itemType="segment") with condition field
            ObjectNode query = JsonNodeFactory.instance.objectNode();
            ObjectNode boolQuery = JsonNodeFactory.instance.objectNode();
            ObjectNode termItemType = JsonNodeFactory.instance.objectNode();
            termItemType.put("itemType.keyword", "segment");
            boolQuery.set("must", JsonNodeFactory.instance.arrayNode().add(JsonNodeFactory.instance.objectNode().set("term", termItemType)));
            query.set("query", JsonNodeFactory.instance.objectNode().set("bool", boolQuery));
            query.put("size", 100);
            query.put("_source", "condition");

            String response = HttpUtils.executePostRequest(httpClient, getEsBaseUrl() + "/" + segmentsIndex + "/_search",
                getObjectMapper().writeValueAsString(query), null);
            JsonNode jsonNode = getObjectMapper().readTree(response);

            int segmentsChecked = 0;
            int segmentsWithEmbeddedConditionTypes = 0;

            if (jsonNode.has("hits") && jsonNode.get("hits").has("hits")) {
                for (JsonNode hit : jsonNode.get("hits").get("hits")) {
                    JsonNode source = hit.get("_source");
                    if (source.has("condition")) {
                        segmentsChecked++;
                        // Check if condition has embedded conditionType with queryBuilder
                        JsonNode condition = source.get("condition");
                        if (condition.has("conditionType") && condition.get("conditionType").has("queryBuilder")) {
                            segmentsWithEmbeddedConditionTypes++;
                            String queryBuilder = condition.get("conditionType").get("queryBuilder").asText();
                            // Check if it's a legacy ID
                            for (String[] mapping : legacyMappings) {
                                if (mapping[0].equals(queryBuilder)) {
                                    Assert.fail("Segment " + hit.get("_id").asText() + " has embedded ConditionType with legacy queryBuilder ID: " +
                                              queryBuilder + ". Segments should only store conditionTypeId references, not full ConditionType objects.");
                                }
                            }
                        }
                    }
                }
            }

            LOGGER.info("Checked {} segments for embedded ConditionType objects. Found {} with embedded types (should be 0).",
                       segmentsChecked, segmentsWithEmbeddedConditionTypes);
            Assert.assertEquals("Segments should not have embedded ConditionType objects. Found " + segmentsWithEmbeddedConditionTypes +
                              " segments with embedded types.", 0, segmentsWithEmbeddedConditionTypes);
        }
    }

}

