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
package org.apache.unomi.services.impl.segments;

import org.apache.unomi.api.Event;
import org.apache.unomi.api.Metadata;
import org.apache.unomi.api.PartialList;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.actions.Action;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.exceptions.BadSegmentConditionException;
import org.apache.unomi.api.query.Query;
import org.apache.unomi.api.rules.Rule;
import org.apache.unomi.api.segments.DependentMetadata;
import org.apache.unomi.api.segments.Scoring;
import org.apache.unomi.api.segments.ScoringElement;
import org.apache.unomi.api.segments.Segment;
import org.apache.unomi.api.segments.SegmentsAndScores;
import org.apache.unomi.api.services.EventService;
import org.apache.unomi.api.services.SchedulerService;
import org.apache.unomi.api.services.cache.CacheableTypeConfig;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.persistence.spi.conditions.evaluator.ConditionEvaluatorDispatcher;
import org.apache.unomi.services.TestHelper;
import org.apache.unomi.services.common.security.ExecutionContextManagerImpl;
import org.apache.unomi.services.common.security.KarafSecurityService;
import org.apache.unomi.services.impl.InMemoryPersistenceServiceImpl;
import org.apache.unomi.services.impl.TestConditionEvaluators;
import org.apache.unomi.services.impl.TestEventAdmin;
import org.apache.unomi.services.impl.TestRequestTracer;
import org.apache.unomi.services.impl.TestTenantService;
import org.apache.unomi.services.impl.cache.MultiTypeCacheServiceImpl;
import org.apache.unomi.services.impl.definitions.DefinitionsServiceImpl;
import org.apache.unomi.services.impl.events.EventServiceImpl;
import org.apache.unomi.services.impl.rules.RulesServiceImpl;
import org.apache.unomi.services.impl.rules.TestActionExecutorDispatcher;
import org.apache.unomi.services.impl.rules.TestEvaluateProfileSegmentsAction;
import org.apache.unomi.services.impl.rules.TestSetEventOccurrenceCountAction;
import org.apache.unomi.tracing.api.RequestTracer;
import org.apache.unomi.tracing.api.TracerService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.osgi.framework.BundleContext;

import java.io.IOException;
import java.io.Serializable;
import java.net.URL;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class SegmentServiceImplTest {

    private ReloadHoldingSegmentService segmentService;
    private EventServiceImpl eventService;
    private TestTenantService tenantService;
    private PersistenceService persistenceService;
    private DefinitionsServiceImpl definitionsService;
    private MultiTypeCacheServiceImpl multiTypeCacheService;
    private ExecutionContextManagerImpl executionContextManager;
    private KarafSecurityService securityService;
    private RulesServiceImpl rulesService;
    private TestActionExecutorDispatcher actionExecutorDispatcher;

    private BundleContext bundleContext;
    private TracerService tracerService;
    private RequestTracer requestTracer;

    private SchedulerService schedulerService;

    private static final String TENANT_1 = "tenant1";
    private static final String TENANT_2 = "tenant2";
    private static final String SYSTEM_TENANT = "system";

    @BeforeEach
    public void setUp() throws IOException {

        tenantService = new TestTenantService();
        securityService = TestHelper.createSecurityService();
        executionContextManager = TestHelper.createExecutionContextManager(securityService);
        tracerService = TestHelper.createTracerService();
        requestTracer = new TestRequestTracer(true);

        // Create tenants using TestHelper
        TestHelper.setupCommonTestData(tenantService);

        ConditionEvaluatorDispatcher conditionEvaluatorDispatcher = TestConditionEvaluators.createDispatcher();

        // Set up bundle context using TestHelper
        bundleContext = TestHelper.createMockBundleContext();

        persistenceService = new InMemoryPersistenceServiceImpl(executionContextManager, conditionEvaluatorDispatcher);

        // Create scheduler service using TestHelper
        schedulerService = TestHelper.createSchedulerService("segment-service-scheduler-node", persistenceService, executionContextManager, bundleContext, null, -1, true, true);

        multiTypeCacheService = new MultiTypeCacheServiceImpl();

        // Create definitions service with EventAdmin
        java.util.Map.Entry<DefinitionsServiceImpl, TestEventAdmin> servicePair =
            TestHelper.createDefinitionServiceWithEventAdmin(persistenceService, bundleContext, schedulerService,
                multiTypeCacheService, executionContextManager, tenantService);
        definitionsService = servicePair.getKey();
        TestEventAdmin testEventAdmin = servicePair.getValue();

        // Inject definitionsService into the dispatcher
        TestHelper.injectDefinitionsServiceIntoDispatcher(conditionEvaluatorDispatcher, definitionsService);

        TestConditionEvaluators.getConditionTypes().forEach((key, value) -> definitionsService.setConditionType(value));

        // Set up event service using TestHelper
        eventService = TestHelper.createEventService(persistenceService, bundleContext, definitionsService, tenantService, tracerService);
        TestConditionEvaluators.setEventService(eventService);

        // Set up action executor dispatcher
        actionExecutorDispatcher = new TestActionExecutorDispatcher(definitionsService, persistenceService);
        actionExecutorDispatcher.setDefaultReturnValue(EventService.PROFILE_UPDATED);
        actionExecutorDispatcher.setTracer(requestTracer);

        // Set up rules service using TestHelper with EventAdmin
        rulesService = TestHelper.createRulesService(persistenceService, bundleContext, schedulerService, definitionsService, eventService, executionContextManager, tenantService, multiTypeCacheService, actionExecutorDispatcher, testEventAdmin);
        rulesService.setTracerService(tracerService);

        // Set up segment service
        segmentService = new ReloadHoldingSegmentService();
        segmentService.setBundleContext(bundleContext);
        segmentService.setPersistenceService(persistenceService);
        segmentService.setDefinitionsService(definitionsService);
        segmentService.setRulesService(rulesService);
        segmentService.setEventService(eventService);
        segmentService.setContextManager(executionContextManager);
        segmentService.setSchedulerService(schedulerService);
        segmentService.setCacheService(multiTypeCacheService);
        segmentService.setTenantService(tenantService);
        segmentService.setTracerService(tracerService);

        actionExecutorDispatcher.addExecutor("setEventOccurenceCountAction",
                new TestSetEventOccurrenceCountAction(definitionsService, persistenceService));
        actionExecutorDispatcher.addExecutor("evaluateProfileSegments",
                new TestEvaluateProfileSegmentsAction(segmentService));

        // Set up action types
        TestHelper.setupSegmentActionTypes(definitionsService);

        // Initialize services
        segmentService.postConstruct();

        // Create and deploy the system rule for segment evaluation
        executionContextManager.executeAsSystem(() -> {
            Rule segmentEvaluationRule = new Rule();
            segmentEvaluationRule.setItemId("evaluateProfileSegments");
            segmentEvaluationRule.setTenantId(SYSTEM_TENANT);

            Metadata metadata = new Metadata();
            metadata.setId("evaluateProfileSegments");
            metadata.setName("Evaluate segments");
            metadata.setDescription("Evaluate segments when a profile is modified");
            metadata.setReadOnly(true);
            segmentEvaluationRule.setMetadata(metadata);

            // Create profile updated condition
            Condition condition = new Condition();
            condition.setConditionTypeId("profileUpdatedEventCondition");
            segmentEvaluationRule.setCondition(condition);

            // Create evaluate segments action
            Action action = new Action();
            action.setActionType(definitionsService.getActionType("evaluateProfileSegmentsAction"));
            action.setActionTypeId("evaluateProfileSegmentsAction");
            segmentEvaluationRule.setActions(Collections.singletonList(action));

            rulesService.setRule(segmentEvaluationRule);
            return null;
        });
    }

    @AfterEach
    public void tearDown() throws Exception {
        TestConditionEvaluators.setEventService(null);

        // Use the common tearDown method from TestHelper
        TestHelper.tearDown(
            schedulerService,
            multiTypeCacheService,
            persistenceService,
            tenantService,
            TENANT_1, TENANT_2, SYSTEM_TENANT
        );

        // Clean up references using the helper method
        TestHelper.cleanupReferences(
            tenantService, securityService, executionContextManager, segmentService,
            eventService, persistenceService, definitionsService, schedulerService,
            multiTypeCacheService, bundleContext,
            rulesService, actionExecutorDispatcher, tracerService, requestTracer
        );
    }

    private Segment createTestSegment(String segmentId, String name) {
        Segment segment = new Segment();
        segment.setItemId(segmentId);
        segment.setTenantId(executionContextManager.getCurrentContext().getTenantId());

        Metadata metadata = new Metadata();
        metadata.setId(segmentId);
        metadata.setName(name);
        metadata.setScope("systemscope");
        metadata.setEnabled(true);
        segment.setMetadata(metadata);

        // Create a simple condition
        Condition condition = new Condition();
        condition.setConditionType(definitionsService.getConditionType("profilePropertyCondition"));
        condition.setConditionTypeId("profilePropertyCondition");
        condition.setParameter("propertyName", "properties.testProperty");
        condition.setParameter("comparisonOperator", "equals");
        condition.setParameter("propertyValue", "testValue");
        segment.setCondition(condition);

        return segment;
    }

    private Scoring createTestScoring(String scoringId, String name) {
        Scoring scoring = new Scoring();
        scoring.setItemId(scoringId);
        scoring.setTenantId(executionContextManager.getCurrentContext().getTenantId());

        Metadata metadata = new Metadata();
        metadata.setId(scoringId);
        metadata.setName(name);
        metadata.setScope("systemscope");
        metadata.setEnabled(false);
        scoring.setMetadata(metadata);
        scoring.setElements(Collections.emptyList());
        return scoring;
    }

    private Date daysAgo(int days) {
        return new Date(System.currentTimeMillis() - days * 24L * 60L * 60L * 1000L);
    }

    private List<String> metadataIds(PartialList<Metadata> page) {
        List<String> ids = new ArrayList<>();
        for (Metadata metadata : page.getList()) {
            ids.add(metadata.getId());
        }
        return ids;
    }

    private Segment createPastEventSegment(String segmentId, String name, String eventType, int numberOfDays) {
        Segment segment = new Segment();
        segment.setItemId(segmentId);
        segment.setTenantId(executionContextManager.getCurrentContext().getTenantId());

        Metadata metadata = new Metadata();
        metadata.setId(segmentId);
        metadata.setName(name);
        metadata.setScope("systemscope");
        metadata.setEnabled(true);
        segment.setMetadata(metadata);

        // Create event condition
        Condition eventCondition = new Condition();
        eventCondition.setConditionType(definitionsService.getConditionType("eventTypeCondition"));
        eventCondition.setConditionTypeId("eventTypeCondition");
        eventCondition.setParameter("eventTypeId", eventType);

        // Create past event condition
        Condition pastEventCondition = new Condition();
        pastEventCondition.setConditionType(definitionsService.getConditionType("pastEventCondition"));
        pastEventCondition.setConditionTypeId("pastEventCondition");
        pastEventCondition.setParameter("eventCondition", eventCondition);
        if (numberOfDays > 0) {
            pastEventCondition.setParameter("numberOfDays", numberOfDays);
        }
        pastEventCondition.setParameter("operator", "eventsOccurred");
        segment.setCondition(pastEventCondition);

        return segment;
    }

    private Profile createTestProfile() {
        String currentTenant = executionContextManager.getCurrentContext().getTenantId();
        Profile profile = new Profile(currentTenant);
        profile.setProperty("testProperty", "testValue");
        return profile;
    }

    private Event createTestEvent(Profile profile, String eventType) {
        Event event = new Event();
        event.setEventType(eventType);
        event.setProfile(profile);
        event.setProfileId(profile.getItemId());
        event.setTenantId(profile.getTenantId());
        event.setTimeStamp(new Date());
        event.setActionPostExecutors(new ArrayList<>());
        event.setAttributes(Collections.<String, Object>emptyMap());
        event.setPersistent(true);
        return event;
    }

    private void addEventToProfile(Profile profile, Event event) {
        Map<String, Object> systemProperties = profile.getSystemProperties();
        @SuppressWarnings("unchecked")
        List<Event> pastEvents = (List<Event>) systemProperties.get("pastEvents");
        if (pastEvents == null) {
            pastEvents = new ArrayList<>();
            systemProperties.put("pastEvents", pastEvents);
        }
        pastEvents.add(event);
        persistenceService.save(profile);
    }

    @Test
    public void testSetAndGetSegmentDefinition() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create and set segment
            Segment segment = createTestSegment("test-segment", "Test Segment");
            segmentService.setSegmentDefinition(segment);

            // Get and verify
            Segment retrieved = segmentService.getSegmentDefinition("test-segment");
            assertNotNull(retrieved, "Should retrieve segment");
            assertEquals("test-segment", retrieved.getItemId(), "Should have correct ID");
            assertEquals("Test Segment", retrieved.getMetadata().getName(), "Should have correct name");
            assertEquals(TENANT_1, retrieved.getTenantId(), "Should have correct tenant");
            return null;
        });
    }

    @Test
    public void testIsProfileInSegment() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create and set segment
            Segment segment = createTestSegment("test-segment", "Test Segment");
            segmentService.setSegmentDefinition(segment);

            // Create matching profile
            Profile profile = createTestProfile();

            // Test matching
            Boolean isInSegment = segmentService.isProfileInSegment(profile, "test-segment");
            assertTrue(isInSegment, "Profile should match segment");

            // Test non-matching
            profile.setProperty("testProperty", "differentValue");
            isInSegment = segmentService.isProfileInSegment(profile, "test-segment");
            assertFalse(isInSegment, "Profile should not match segment");
            return null;
        });
    }

    @Test
    public void testGetSegmentsAndScoresForProfile() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create and set multiple segments
            Segment segment1 = createTestSegment("segment1", "Segment 1");
            Segment segment2 = createTestSegment("segment2", "Segment 2");
            segmentService.setSegmentDefinition(segment1);
            segmentService.setSegmentDefinition(segment2);

            // Force a reload and an update of the caches
            CacheableTypeConfig<Segment> segmentConfig = CacheableTypeConfig.<Segment>builder(
                Segment.class,
                Segment.ITEM_TYPE,
                "segments")
                .withInheritFromSystemTenant(true)
                .withRequiresRefresh(true)
                .withRefreshInterval(1000L)
                .withIdExtractor(s -> s.getMetadata().getId())
                .build();
            multiTypeCacheService.refreshTypeCache(segmentConfig);

            // Create profile that matches both segments
            Profile profile = createTestProfile();

            // Get segments and verify
            SegmentsAndScores segmentsAndScores = segmentService.getSegmentsAndScoresForProfile(profile);
            assertNotNull(segmentsAndScores, "Should return segments and scores");
            assertTrue(segmentsAndScores.getSegments().contains("segment1"), "Should contain segment1");
            assertTrue(segmentsAndScores.getSegments().contains("segment2"), "Should contain segment2");
            return null;
        });
    }

    @Test
    public void testGetSegmentsAndScoresForProfileTenantInheritance() {
        // Create segments in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment = createTestSegment("system-segment", "System Segment");
            segmentService.setSegmentDefinition(systemSegment);
            return null;
        });

        // Create segments in tenant1
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create tenant segment
            Segment tenantSegment = createTestSegment("tenant-segment", "Tenant Segment");
            segmentService.setSegmentDefinition(tenantSegment);

            // Create profile that matches both segments
            Profile profile = createTestProfile();

            // Get segments and verify
            SegmentsAndScores segmentsAndScores = segmentService.getSegmentsAndScoresForProfile(profile);
            assertNotNull(segmentsAndScores, "Should return segments and scores");
            assertTrue(segmentsAndScores.getSegments().contains("system-segment"), "Should contain system segment");
            assertTrue(segmentsAndScores.getSegments().contains("tenant-segment"), "Should contain tenant segment");

            // Create tenant segment with same ID as system segment to test override
            Segment overrideSegment = createTestSegment("system-segment", "Override Segment");
            // Change condition to match the profile but with a different value
            overrideSegment.getCondition().setParameter("propertyValue", "testValue");
            segmentService.setSegmentDefinition(overrideSegment);

            // Update profile to match only tenant segment condition
            profile.setProperty("testProperty", "testValue");

            // Verify tenant segment overrides system segment
            segmentsAndScores = segmentService.getSegmentsAndScoresForProfile(profile);
            assertTrue(segmentsAndScores.getSegments().contains("system-segment"), "Should contain tenant segment");
            assertEquals(1,
                segmentsAndScores.getSegments().stream().filter(s -> s.equals("system-segment")).count(),
                "Should only contain one instance of the segment");

            return null;
        });

        // Verify tenant2 only sees system segment
        executionContextManager.executeAsTenant(TENANT_2, () -> {
            Profile profile = createTestProfile();
            SegmentsAndScores segmentsAndScores = segmentService.getSegmentsAndScoresForProfile(profile);
            assertTrue(segmentsAndScores.getSegments().contains("system-segment"), "Should contain system segment");
            assertFalse(segmentsAndScores.getSegments().contains("tenant-segment"), "Should not contain tenant1 segment");
            return null;
        });
    }

    @Test
    public void testSegmentInheritanceFromSystemTenant() {
        // Create a segment in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment = createTestSegment("system-segment", "System Segment");
            segmentService.setSegmentDefinition(systemSegment);
            return null;
        });

        // Create a segment in tenant1
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment tenantSegment = createTestSegment("tenant-segment", "Tenant Segment");
            segmentService.setSegmentDefinition(tenantSegment);

            // Test that tenant1 can see both segments
            Profile profile = createTestProfile();
            SegmentsAndScores segmentsAndScores = segmentService.getSegmentsAndScoresForProfile(profile);
            assertTrue(segmentsAndScores.getSegments().contains("system-segment"), "Should contain system segment");
            assertTrue(segmentsAndScores.getSegments().contains("tenant-segment"), "Should contain tenant segment");
            return null;
        });

        // Test that tenant2 can only see system segment
        executionContextManager.executeAsTenant(TENANT_2, () -> {
            Profile profile = createTestProfile();
            SegmentsAndScores segmentsAndScores = segmentService.getSegmentsAndScoresForProfile(profile);
            assertTrue(segmentsAndScores.getSegments().contains("system-segment"), "Should contain system segment");
            assertFalse(segmentsAndScores.getSegments().contains("tenant-segment"), "Should not contain tenant1 segment");
            return null;
        });
    }

    @Test
    public void testRemoveSegmentDefinition_RefusesAnIdentifierThatIsNotAPlainValue() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            assertThrows(IllegalArgumentException.class, () -> segmentService.removeSegmentDefinition("parameter::unset", false));
            return null;
        });
    }

    @Test
    public void testRemoveSegmentDefinition() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create and set segment
            Segment segment = createTestSegment("test-segment", "Test Segment");
            segmentService.setSegmentDefinition(segment);

            // Remove segment
            segmentService.removeSegmentDefinition("test-segment", true);

            // Verify removal
            Segment removed = segmentService.getSegmentDefinition("test-segment");
            assertNull(removed, "Segment should be removed");

            // Verify profile is no longer in segment
            Profile profile = createTestProfile();
            Boolean isInSegment = segmentService.isProfileInSegment(profile, "test-segment");
            assertFalse(isInSegment, "Profile should not be in removed segment");
            return null;
        });
    }

    @Test
    public void testPastEventSegment() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create profile
            Profile profile = createTestProfile();
            persistenceService.save(profile);

            // Create past event segment (last 30 days)
            Segment segment = createPastEventSegment("past-event-segment", "Past Event Segment", "test-event", 30);
            segmentService.setSegmentDefinition(segment);

            // Create and save some events
            Event event1 = createTestEvent(profile, "test-event");
            Event event2 = createTestEvent(profile, "test-event");
            eventService.send(event1);
            eventService.send(event2);

            // Refresh persistence to ensure events are available for aggregation (handles refresh delay)
            persistenceService.refresh();

            // Force recalculation of past event conditions
            segmentService.recalculatePastEventConditions();

            // Verify profile is in segment - retry until segment is updated (handles refresh delay)
            TestHelper.retryUntil(
                () -> profile.getSegments().contains("past-event-segment"),
                r -> r == true
            );
            assertTrue(profile.getSegments().contains("past-event-segment"), "Profile should be in past event segment");

            return null;
        });
    }

    @Test
    public void testPastEventSegmentWithDateRange() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create profile
            Profile profile = createTestProfile();
            persistenceService.save(profile);

            // Create past event segment with date range
            Segment segment = createPastEventSegment("date-range-segment", "Date Range Segment", "test-event", 0);
            Condition condition = segment.getCondition();
            condition.setParameter("fromDate", "2024-01-01T00:00:00Z");
            condition.setParameter("toDate", "2024-12-31T23:59:59Z");
            condition.setParameter("operator", "eventsOccurred");
            segmentService.setSegmentDefinition(segment);

            // Create and save event within date range
            Event event = createTestEvent(profile, "test-event");
            Calendar cal = Calendar.getInstance();
            cal.set(2024, Calendar.JUNE, 1);
            event.setTimeStamp(cal.getTime());
            eventService.send(event);

            // Refresh persistence to ensure events are available for aggregation (handles refresh delay)
            persistenceService.refresh();

            // Force recalculation of past event conditions
            segmentService.recalculatePastEventConditions();

            // Retry until segment is updated (handles refresh delay)
            TestHelper.retryUntil(
                () -> profile.getSegments().contains("date-range-segment"),
                r -> r == true
            );
            assertTrue(profile.getSegments().contains("date-range-segment"), "Profile should be in date range segment");

            return null;
        });
    }

    @Test
    public void testPastEventSegmentOutsideDateRange() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create profile
            Profile profile = createTestProfile();
            persistenceService.save(profile);

            // Create past event segment with date range
            Segment segment = createPastEventSegment("date-range-segment", "Date Range Segment", "test-event", 0);
            Condition condition = segment.getCondition();
            condition.setParameter("fromDate", "2024-01-01T00:00:00Z");
            condition.setParameter("toDate", "2024-12-31T23:59:59Z");
            segmentService.setSegmentDefinition(segment);

            // Create and save event outside date range
            Event event = createTestEvent(profile, "test-event");
            Calendar cal = Calendar.getInstance();
            cal.set(2023, Calendar.DECEMBER, 31); // Event before date range
            event.setTimeStamp(cal.getTime());
            eventService.send(event);

            assertFalse(profile.getSegments().contains("date-range-segment"), "Profile should not be in date range segment");

            return null;
        });
    }

    @Test
    public void testPastEventSegmentWithDifferentEventType() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create profile
            Profile profile = createTestProfile();
            persistenceService.save(profile);

            // Create past event segment for specific event type
            Segment segment = createPastEventSegment("past-event-segment", "Past Event Segment", "target-event", 30);
            segmentService.setSegmentDefinition(segment);

            // Create and save event with different type
            Event event = createTestEvent(profile, "different-event");
            eventService.send(event);

            // Verify profile is not in segment
            Boolean isInSegment = segmentService.isProfileInSegment(profile, "past-event-segment");
            assertFalse(isInSegment, "Profile should not be in segment due to different event type");

            return null;
        });
    }

    @Test
    public void testSystemTenantInheritance() {
        // Create a segment in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment = createTestSegment("system-segment", "System Segment");
            segmentService.setSegmentDefinition(systemSegment);
            return null;
        });

        // Test that tenant1 can see the system segment
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment segment = segmentService.getSegmentDefinition("system-segment");
            assertNotNull(segment, "Tenant should see system segment");
            assertEquals("system-segment", segment.getItemId(), "Should have correct ID");
            assertEquals("System Segment", segment.getMetadata().getName(), "Should have correct name");
            return null;
        });

        // Test that tenant2 can also see the system segment
        executionContextManager.executeAsTenant(TENANT_2, () -> {
            Segment segment = segmentService.getSegmentDefinition("system-segment");
            assertNotNull(segment, "Tenant should see system segment");
            assertEquals("system-segment", segment.getItemId(), "Should have correct ID");
            assertEquals("System Segment", segment.getMetadata().getName(), "Should have correct name");
            return null;
        });
    }

    @Test
    public void testTenantIsolation() {
        // Create a segment in tenant1
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment tenant1Segment = createTestSegment("tenant1-segment", "Tenant 1 Segment");
            segmentService.setSegmentDefinition(tenant1Segment);
            return null;
        });

        // Test that tenant2 cannot see tenant1's segment
        executionContextManager.executeAsTenant(TENANT_2, () -> {
            Segment segment = segmentService.getSegmentDefinition("tenant1-segment");
            assertNull(segment, "Tenant2 should not see tenant1's segment");
            return null;
        });
    }

    @Test
    public void testCacheRefresh() {
        // Create a segment in tenant1
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment segment = createTestSegment("test-segment", "Test Segment");
            segmentService.setSegmentDefinition(segment);

            // Verify it's in the cache
            Map<String, Segment> cache = multiTypeCacheService.getTenantCache(TENANT_1, Segment.class);
            assertNotNull(cache, "Cache should exist");
            assertNotNull(cache.get("test-segment"), "Segment should be in cache");

            // Update segment directly in persistence
            segment.getMetadata().setName("Updated Name");
            persistenceService.save(segment);

            // Force cache refresh
            segmentService.postConstruct();

            // Verify cache was updated
            cache = multiTypeCacheService.getTenantCache(TENANT_1, Segment.class);
            assertEquals("Updated Name",
                cache.get("test-segment").getMetadata().getName(),
                "Cache should have updated name");

            return null;
        });
    }

    @Test
    public void testPredefinedSegmentLoading() {
        // Mock bundle entries
        URL mockUrl = getClass().getResource("/test-segments/test-segment.json");
        when(bundleContext.getBundle().findEntries(eq("META-INF/cxs/segments"), eq("*.json"), eq(true)))
            .thenReturn(Collections.enumeration(Collections.singletonList(mockUrl)));

        // Initialize service
        segmentService.postConstruct();

        // Verify predefined segment was loaded
        executionContextManager.executeAsSystem(() -> {
            Segment segment = segmentService.getSegmentDefinition("test-segment");
            assertNotNull(segment, "Predefined segment should be loaded");
            assertEquals("Test Segment", segment.getMetadata().getName(), "Should have correct name");
            return null;
        });
    }

    @Test
    public void testGetSegmentMetadatasTenantInheritance() {
        // Create segments in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment1 = createTestSegment("system-segment-1", "System Segment 1");
            Segment systemSegment2 = createTestSegment("system-segment-2", "System Segment 2");
            segmentService.setSegmentDefinition(systemSegment1);
            segmentService.setSegmentDefinition(systemSegment2);
            return null;
        });

        // Create segments in tenant1
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment tenant1Segment = createTestSegment("tenant1-segment", "Tenant 1 Segment");
            segmentService.setSegmentDefinition(tenant1Segment);

            // Refresh persistence to ensure segments are available for querying (handles refresh delay)
            persistenceService.refresh();

            // Verify tenant1 can see both system and tenant1 segments - retry until segments are available
            PartialList<Metadata> metadatas = TestHelper.retryQueryUntilAvailable(
                () -> segmentService.getSegmentMetadatas(0, 10, null),
                3
            );
            assertEquals(3, metadatas.getList().size(), "Should see all segments");
            assertTrue(
                metadatas.getList().stream().anyMatch(m -> m.getId().equals("system-segment-1")),
                "Should contain system segment 1");
            assertTrue(
                metadatas.getList().stream().anyMatch(m -> m.getId().equals("system-segment-2")),
                "Should contain system segment 2");
            assertTrue(
                metadatas.getList().stream().anyMatch(m -> m.getId().equals("tenant1-segment")),
                "Should contain tenant segment");
            return null;
        });

        // Verify tenant2 only sees system segments
        executionContextManager.executeAsTenant(TENANT_2, () -> {
            PartialList<Metadata> metadatas = segmentService.getSegmentMetadatas(0, 10, null);
            assertEquals(2, metadatas.getList().size(), "Should only see system segments");
            assertTrue(
                metadatas.getList().stream().anyMatch(m -> m.getId().equals("system-segment-1")),
                "Should contain system segment 1");
            assertTrue(
                metadatas.getList().stream().anyMatch(m -> m.getId().equals("system-segment-2")),
                "Should contain system segment 2");
            assertFalse(
                metadatas.getList().stream().anyMatch(m -> m.getId().equals("tenant1-segment")),
                "Should not contain tenant1 segment");
            return null;
        });
    }

    @Test
    public void testSegmentUpdateAcrossTenants() {
        // Create segment in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment = createTestSegment("system-segment", "System Segment");
            segmentService.setSegmentDefinition(systemSegment);
            return null;
        });

        // Verify tenant1 sees original name
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment segment = segmentService.getSegmentDefinition("system-segment");
            assertEquals("System Segment", segment.getMetadata().getName(), "Should see original name");
            return null;
        });

        // Update segment in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment = segmentService.getSegmentDefinition("system-segment");
            systemSegment.getMetadata().setName("Updated System Segment");
            segmentService.setSegmentDefinition(systemSegment);
            return null;
        });

        // Verify tenant1 sees updated name
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment segment = segmentService.getSegmentDefinition("system-segment");
            assertEquals("Updated System Segment", segment.getMetadata().getName(), "Should see updated name");
            return null;
        });
    }

    @Test
    public void testSegmentDeletionAcrossTenants() {
        // Create segment in system tenant
        executionContextManager.executeAsSystem(() -> {
            Segment systemSegment = createTestSegment("system-segment", "System Segment");
            segmentService.setSegmentDefinition(systemSegment);
            return null;
        });

        // Create profile in tenant1 that matches the segment
        final String[] profileId = new String[1];
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Profile profile = createTestProfile();
            persistenceService.save(profile);
            profileId[0] = profile.getItemId();
            assertTrue(
                segmentService.isProfileInSegment(profile, "system-segment"),
                "Profile should be in system segment");
            return null;
        });

        // Delete segment in system tenant
        executionContextManager.executeAsSystem(() -> {
            segmentService.removeSegmentDefinition("system-segment", true);
            return null;
        });

        // Verify segment is removed from tenant1 and profile
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            assertNull(
                segmentService.getSegmentDefinition("system-segment"),
                "Segment should be removed");
            Profile profile = persistenceService.load(profileId[0], Profile.class);
            assertFalse(
                profile.getSegments().contains("system-segment"),
                "Profile should not be in removed segment");
            return null;
        });
    }

    @Test
    public void testCustomEventConditionTypeWithBooleanParent() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create profile
            Profile profile = createTestProfile();
            persistenceService.save(profile);

            // Register custom condition type with boolean parent condition
            ConditionType customEventConditionType = new ConditionType();
            customEventConditionType.setItemId("customEventCondition");
            // No direct evaluator or queryBuilder - will use parent condition's evaluator (booleanConditionEvaluator)
            customEventConditionType.setConditionEvaluator(null);
            customEventConditionType.setQueryBuilder(null);

            // Create simple boolean parent condition
            Condition booleanParent = new Condition(definitionsService.getConditionType("booleanCondition"));
            booleanParent.setParameter("operator", "and");

            // Add two simple event conditions
            Condition eventTypeCondition = new Condition(definitionsService.getConditionType("eventTypeCondition"));
            eventTypeCondition.setParameter("eventTypeId", "view");

            Condition propertyCondition = new Condition(definitionsService.getConditionType("eventPropertyCondition"));
            propertyCondition.setParameter("propertyName", "testProperty");
            propertyCondition.setParameter("comparisonOperator", "equals");
            propertyCondition.setParameter("propertyValue", "parameter::value");

            booleanParent.setParameter("subConditions", Arrays.asList(eventTypeCondition, propertyCondition));
            customEventConditionType.setParentCondition(booleanParent);

            // Set metadata with eventCondition tag
            customEventConditionType.setMetadata(new Metadata(null, "customEventCondition", "Custom Event Condition", ""));
            customEventConditionType.getMetadata().setSystemTags(new HashSet<>(Arrays.asList("eventCondition")));
            customEventConditionType.getMetadata().setEnabled(true);

            definitionsService.setConditionType(customEventConditionType);

            // Create segment
            Segment segment = createTestSegment("test-segment", "Test Segment");

            // Create past event condition using the custom condition
            Condition pastEventCondition = new Condition(definitionsService.getConditionType("pastEventCondition"));
            Condition customCondition = new Condition(customEventConditionType);
            // Add "value" parameter to make it available in context for parameter::value reference
            customCondition.setParameter("value", "test");

            pastEventCondition.setParameter("eventCondition", customCondition);
            pastEventCondition.setParameter("numberOfDays", 30);
            pastEventCondition.setParameter("operator", "eventsOccurred");
            segment.setCondition(pastEventCondition);

            segmentService.setSegmentDefinition(segment);

            // Send matching event
            Event event = createTestEvent(profile, "view");
            event.setProperty("testProperty", "test");
            eventService.send(event);
            persistenceService.refresh(); // handles refresh delay, see sibling tests in this file

            // Force recalculation
            segmentService.recalculatePastEventConditions();

            // Verify profile is in segment
            profile = persistenceService.load(profile.getItemId(), Profile.class);
            assertTrue(profile.getSegments().contains("test-segment"), "Profile should be in segment");

            return null;
        });
    }

    @Test
    public void testMultiplePastEventConditionsWithBoolean() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create profile
            Profile profile = createTestProfile();
            persistenceService.save(profile);

            // Create segment with boolean condition combining two past event conditions
            Segment segment = new Segment();
            segment.setItemId("test-segment");
            segment.setTenantId(executionContextManager.getCurrentContext().getTenantId());

            Metadata metadata = new Metadata();
            metadata.setId("test-segment");
            metadata.setName("Test Segment");
            metadata.setScope("systemscope");
            metadata.setEnabled(true);
            segment.setMetadata(metadata);

            // Create first past event condition (view events)
            Condition eventCondition1 = new Condition(definitionsService.getConditionType("eventTypeCondition"));
            eventCondition1.setParameter("eventTypeId", "view");
            // Ensure event condition type is properly tagged
            eventCondition1.getConditionType().getMetadata().setSystemTags(Collections.singleton("eventCondition"));

            Condition pastEventCondition1 = new Condition(definitionsService.getConditionType("pastEventCondition"));
            pastEventCondition1.setParameter("eventCondition", eventCondition1);
            pastEventCondition1.setParameter("numberOfDays", 30);
            pastEventCondition1.setParameter("minimumEventCount", 1);
            pastEventCondition1.setParameter("operator", "eventsOccurred");

            // Create second past event condition (login events)
            Condition eventCondition2 = new Condition(definitionsService.getConditionType("eventTypeCondition"));
            eventCondition2.setParameter("eventTypeId", "login");
            // Ensure event condition type is properly tagged
            eventCondition2.getConditionType().getMetadata().setSystemTags(Collections.singleton("eventCondition"));

            Condition pastEventCondition2 = new Condition(definitionsService.getConditionType("pastEventCondition"));
            pastEventCondition2.setParameter("eventCondition", eventCondition2);
            pastEventCondition2.setParameter("numberOfDays", 30);
            pastEventCondition2.setParameter("minimumEventCount", 1);
            pastEventCondition2.setParameter("operator", "eventsOccurred");

            // Combine with boolean condition
            Condition booleanCondition = new Condition(definitionsService.getConditionType("booleanCondition"));
            booleanCondition.setParameter("operator", "and");
            booleanCondition.setParameter("subConditions", Arrays.asList(pastEventCondition1, pastEventCondition2));

            segment.setCondition(booleanCondition);
            segmentService.setSegmentDefinition(segment);

            // Send first matching event (view)
            Event viewEvent = createTestEvent(profile, "view");
            viewEvent.setPersistent(true);
            eventService.send(viewEvent);
            persistenceService.save(viewEvent);

            // Force event indexing and recalculation
            persistenceService.refresh();
            segmentService.recalculatePastEventConditions();

            // Reload profile and verify intermediate state
            profile = persistenceService.load(profile.getItemId(), Profile.class);
            assertFalse(profile.getSegments().contains("test-segment"), "Profile should not be in segment yet");

            // Send second matching event (login)
            Event loginEvent = createTestEvent(profile, "login");
            loginEvent.setPersistent(true);
            eventService.send(loginEvent);
            persistenceService.save(loginEvent);

            // Force event indexing and recalculation
            persistenceService.refresh();
            segmentService.recalculatePastEventConditions();

            // Reload profile and verify final state
            profile = persistenceService.load(profile.getItemId(), Profile.class);
            assertTrue(profile.getSegments().contains("test-segment"), "Profile should be in segment");

            return null;
        });
    }

    @Test
    public void testSetSegmentWithInvalidCondition() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create a segment with invalid condition
            Segment segment = new Segment();
            segment.setItemId("testSegment");
            segment.setMetadata(new Metadata());
            segment.getMetadata().setId("testSegment");
            segment.getMetadata().setEnabled(true);

            // Create an invalid condition (missing required parameters)
            Condition condition = new Condition();
            condition.setConditionTypeId("profilePropertyCondition");

            // Get the condition type from definitions service
            ConditionType conditionType = definitionsService.getConditionType("profilePropertyCondition");
            assertNotNull(conditionType, "Condition type should exist");
            condition.setConditionType(conditionType);

            // Don't set required parameters
            segment.setCondition(condition);

            // Should throw BadSegmentConditionException since condition is missing required parameters
            org.junit.jupiter.api.Assertions.assertThrows(
                BadSegmentConditionException.class,
                () -> segmentService.setSegmentDefinition(segment),
                "Setting segment with missing required parameters should fail (segmentId=testSegment)"
            );
            return null;
        });
    }

    @Test
    public void testSetSegmentWithValidCondition() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create a segment with valid condition
            Segment segment = new Segment();
            Metadata metadata = new Metadata();
            metadata.setId("testSegment");
            metadata.setEnabled(true);
            segment.setMetadata(metadata);

            // Create a valid condition
            Condition condition = new Condition();
            condition.setConditionTypeId("profilePropertyCondition");

            // Get the condition type from definitions service
            ConditionType conditionType = definitionsService.getConditionType("profilePropertyCondition");
            assertNotNull(conditionType, "Condition type should exist");
            condition.setConditionType(conditionType);

            // Set all required parameters
            condition.setParameter("propertyName", "properties.testProperty");
            condition.setParameter("comparisonOperator", "equals");
            condition.setParameter("propertyValue", "testValue");
            segment.setCondition(condition);

            // Should not throw any exceptions
            segmentService.setSegmentDefinition(segment);

            // Verify segment was saved
            Segment savedSegment = segmentService.getSegmentDefinition("testSegment");
            assertNotNull(savedSegment, "Segment should be saved (segmentId=testSegment)");
            assertEquals(
                "profilePropertyCondition",
                savedSegment.getCondition().getConditionTypeId(),
                "Saved segment should reference profilePropertyCondition type (segmentId=testSegment)"
            );
            return null;
        });
    }

    @Test
    public void testSetSegmentWithNestedConditions() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create a segment with nested conditions
            Segment segment = new Segment();
            // We have to create the metadata before setting it because the metadata id will be used to set the itemId of the segment
            Metadata metadata = new Metadata();
            metadata.setId("testSegment");
            metadata.setEnabled(true);
            segment.setMetadata(metadata);

            // Create parent condition
            Condition parentCondition = new Condition();
            parentCondition.setConditionTypeId("booleanCondition");

            // Get the condition type from definitions service
            ConditionType booleanConditionType = definitionsService.getConditionType("booleanCondition");
            assertNotNull(booleanConditionType, "Boolean condition type should exist");
            parentCondition.setConditionType(booleanConditionType);
            parentCondition.setParameter("operator", "and");

            // Create child condition
            Condition childCondition = new Condition();
            childCondition.setConditionTypeId("profilePropertyCondition");

            // Get the condition type from definitions service
            ConditionType profilePropertyConditionType = definitionsService.getConditionType("profilePropertyCondition");
            assertNotNull(profilePropertyConditionType, "Profile property condition type should exist");
            childCondition.setConditionType(profilePropertyConditionType);

            childCondition.setParameter("propertyName", "properties.testProperty");
            childCondition.setParameter("comparisonOperator", "equals");
            childCondition.setParameter("propertyValue", "testValue");

            // Set up nested structure
            List<Condition> subConditions = new ArrayList<>();
            subConditions.add(childCondition);
            parentCondition.setParameter("subConditions", subConditions);

            segment.setCondition(parentCondition);

            // Should not throw any exceptions
            segmentService.setSegmentDefinition(segment);

            // Verify segment was saved with nested conditions
            Segment savedSegment = segmentService.getSegmentDefinition("testSegment");
            assertNotNull(savedSegment, "Segment should be saved");
            assertEquals(
                "booleanCondition",
                savedSegment.getCondition().getConditionTypeId(),
                "Saved segment should use boolean parent condition (segmentId=testSegment)"
            );
            List<Condition> savedSubConditions = (List<Condition>) savedSegment.getCondition().getParameter("subConditions");
            assertNotNull(savedSubConditions, "Saved segment should include sub conditions (segmentId=testSegment)");
            assertEquals(1, savedSubConditions.size(), "Saved segment should have one sub condition (segmentId=testSegment)");
            assertEquals(
                "profilePropertyCondition",
                savedSubConditions.get(0).getConditionTypeId(),
                "Child condition should be profilePropertyCondition (segmentId=testSegment)"
            );
            return null;
        });
    }

    @Test
    public void testSetSegmentWithInvalidNestedCondition() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Create a segment with nested conditions where child is invalid
            Segment segment = new Segment();
            segment.setItemId("testSegment");
            segment.setMetadata(new Metadata());
            segment.getMetadata().setId("testSegment");
            segment.getMetadata().setEnabled(true);

            // Create parent condition
            Condition parentCondition = new Condition();
            parentCondition.setConditionTypeId("booleanCondition");

            // Get the condition type from definitions service
            ConditionType booleanConditionType = definitionsService.getConditionType("booleanCondition");
            assertNotNull(booleanConditionType, "Boolean condition type should exist");
            parentCondition.setConditionType(booleanConditionType);
            parentCondition.setParameter("operator", "and");

            // Create invalid child condition (missing required parameters)
            Condition childCondition = new Condition();
            childCondition.setConditionTypeId("profilePropertyCondition");

            // Get the condition type from definitions service
            ConditionType profilePropertyConditionType = definitionsService.getConditionType("profilePropertyCondition");
            assertNotNull(profilePropertyConditionType, "Profile property condition type should exist");
            childCondition.setConditionType(profilePropertyConditionType);

            // Don't set required parameters

            // Set up nested structure
            List<Condition> subConditions = new ArrayList<>();
            subConditions.add(childCondition);
            parentCondition.setParameter("subConditions", subConditions);

            segment.setCondition(parentCondition);

            // Should throw BadSegmentConditionException since child condition is missing required parameters
            org.junit.jupiter.api.Assertions.assertThrows(
                BadSegmentConditionException.class,
                () -> segmentService.setSegmentDefinition(segment),
                "Setting segment with invalid nested child condition should fail (segmentId=testSegment)"
            );
            return null;
        });
    }

    @Test
    public void testMergedSegmentListSortByNameAndDate() {
        executionContextManager.executeAsSystem(() -> {
            Segment zebra = createTestSegment("sys-zebra", "Zebra");
            zebra.setCreationDate(daysAgo(5));
            Segment middle = createTestSegment("sys-middle", "Middle");
            middle.setCreationDate(daysAgo(3));
            segmentService.setSegmentDefinition(zebra);
            segmentService.setSegmentDefinition(middle);
            return null;
        });

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Segment alpha = createTestSegment("tenant-alpha", "Alpha");
            alpha.setCreationDate(daysAgo(1));
            segmentService.setSegmentDefinition(alpha);
            persistenceService.refresh();

            PartialList<Metadata> byNameAsc = TestHelper.retryQueryUntilAvailable(
                () -> segmentService.getSegmentMetadatas(0, 10, "name:asc"),
                3
            );
            assertEquals(Arrays.asList("tenant-alpha", "sys-middle", "sys-zebra"), metadataIds(byNameAsc));

            PartialList<Metadata> byNameDesc = segmentService.getSegmentMetadatas(0, 10, "name:desc");
            assertEquals(Arrays.asList("sys-zebra", "sys-middle", "tenant-alpha"), metadataIds(byNameDesc));

            PartialList<Metadata> byDateAsc = segmentService.getSegmentMetadatas(0, 10, "creationDate:asc");
            assertEquals(Arrays.asList("sys-zebra", "sys-middle", "tenant-alpha"), metadataIds(byDateAsc));

            PartialList<Metadata> byDateDesc = segmentService.getSegmentMetadatas(0, 10, "creationDate:desc");
            assertEquals(Arrays.asList("tenant-alpha", "sys-middle", "sys-zebra"), metadataIds(byDateDesc));
            return null;
        });
    }

    @Test
    public void testMergedSegmentListPagingAndQueryLimits() {
        executionContextManager.executeAsSystem(() -> {
            segmentService.setSegmentDefinition(createTestSegment("sys-a", "A-System"));
            segmentService.setSegmentDefinition(createTestSegment("sys-b", "B-System"));
            return null;
        });

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            segmentService.setSegmentDefinition(createTestSegment("ten-c", "C-Tenant"));
            segmentService.setSegmentDefinition(createTestSegment("ten-d", "D-Tenant"));
            segmentService.setSegmentDefinition(createTestSegment("ten-e", "E-Tenant"));
            persistenceService.refresh();

            TestHelper.retryQueryUntilAvailable(() -> segmentService.getSegmentMetadatas(0, 10, "name:asc"), 5);

            PartialList<Metadata> page1 = segmentService.getSegmentMetadatas(0, 2, "name:asc");
            PartialList<Metadata> page2 = segmentService.getSegmentMetadatas(2, 2, "name:asc");
            PartialList<Metadata> page3 = segmentService.getSegmentMetadatas(4, 2, "name:asc");
            List<String> allPages = new ArrayList<>();
            allPages.addAll(metadataIds(page1));
            allPages.addAll(metadataIds(page2));
            allPages.addAll(metadataIds(page3));
            assertEquals(Arrays.asList("sys-a", "sys-b", "ten-c", "ten-d", "ten-e"), allPages);
            assertEquals(5, page1.getTotalSize());

            Query noLimit = new Query();
            PartialList<Metadata> noLimitResult = segmentService.getSegmentMetadatas(noLimit);
            assertEquals(5, noLimitResult.getList().size());
            assertEquals(5, noLimitResult.getTotalSize());

            Query limitMinusOne = new Query();
            limitMinusOne.setLimit(-1);
            assertEquals(5, segmentService.getSegmentMetadatas(limitMinusOne).getList().size());

            Query limitZero = new Query();
            limitZero.setLimit(0);
            assertEquals(0, segmentService.getSegmentMetadatas(limitZero).getList().size());

            Query largerThanTotal = new Query();
            largerThanTotal.setLimit(100);
            largerThanTotal.setSortby("name:asc");
            assertEquals(5, segmentService.getSegmentMetadatas(largerThanTotal).getList().size());

            Query pastEnd = new Query();
            pastEnd.setOffset(20);
            pastEnd.setLimit(5);
            assertEquals(0, segmentService.getSegmentMetadatas(pastEnd).getList().size());
            assertEquals(5, segmentService.getSegmentMetadatas(pastEnd).getTotalSize());

            // Like the persistence services, unknown sort fields are ignored rather than rejected
            PartialList<Metadata> unknownSort = segmentService.getSegmentMetadatas(0, 10, "notARealField:asc");
            assertEquals(5, unknownSort.getList().size());
            assertEquals(5, unknownSort.getTotalSize());
            return null;
        });
    }

    @Test
    public void testMergedListsUseConfiguredDefaultQueryLimit() {
        ((InMemoryPersistenceServiceImpl) persistenceService).setDefaultQueryLimit(2);

        executionContextManager.executeAsSystem(() -> {
            segmentService.setSegmentDefinition(createTestSegment("sys-a", "A-System"));
            segmentService.setScoringDefinition(createTestScoring("sys-score-a", "A-Score"));
            return null;
        });

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            segmentService.setSegmentDefinition(createTestSegment("ten-b", "B-Tenant"));
            segmentService.setSegmentDefinition(createTestSegment("ten-c", "C-Tenant"));
            segmentService.setSegmentDefinition(createTestSegment("ten-d", "D-Tenant"));
            segmentService.setScoringDefinition(createTestScoring("ten-score-b", "B-Score"));
            segmentService.setScoringDefinition(createTestScoring("ten-score-c", "C-Score"));
            segmentService.setScoringDefinition(createTestScoring("ten-score-d", "D-Score"));
            persistenceService.refresh();

            // More items per tenant than the limit: the limit must only apply to the merged page
            Query all = new Query();
            all.setLimit(-1);
            TestHelper.retryQueryUntilAvailable(() -> segmentService.getSegmentMetadatas(all), 4);
            TestHelper.retryQueryUntilAvailable(() -> segmentService.getScoringMetadatas(all), 4);

            Query noLimit = new Query();
            noLimit.setSortby("metadata.name:asc");
            PartialList<Metadata> segments = segmentService.getSegmentMetadatas(noLimit);
            assertEquals(Arrays.asList("sys-a", "ten-b"), metadataIds(segments));
            assertEquals(4, segments.getTotalSize());

            PartialList<Metadata> scorings = segmentService.getScoringMetadatas(noLimit);
            assertEquals(Arrays.asList("sys-score-a", "ten-score-b"), metadataIds(scorings));
            assertEquals(4, scorings.getTotalSize());

            assertEquals(2, segmentService.getSegmentMetadatas(0, Integer.MIN_VALUE, "name:asc").getList().size());
            assertEquals(4, segmentService.getSegmentMetadatas(all).getList().size());
            return null;
        });
    }

    @Test
    public void testMergedSegmentListTenantOverridesSystemItem() {
        executionContextManager.executeAsSystem(() -> {
            segmentService.setSegmentDefinition(createTestSegment("shared", "System Version"));
            segmentService.setSegmentDefinition(createTestSegment("sys-only", "System Only"));
            return null;
        });

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            segmentService.setSegmentDefinition(createTestSegment("shared", "Tenant Version"));
            persistenceService.refresh();

            PartialList<Metadata> result = TestHelper.retryQueryUntilAvailable(
                () -> segmentService.getSegmentMetadatas(0, 10, "name:asc"),
                2
            );
            assertEquals(Arrays.asList("sys-only", "shared"), metadataIds(result));
            assertEquals(2, result.getTotalSize());
            assertEquals("Tenant Version", result.getList().get(1).getName());
            return null;
        });
    }

    @Test
    public void testMergedScoringListSortPagingAndQueryLimits() {
        executionContextManager.executeAsSystem(() -> {
            Scoring late = createTestScoring("sys-late", "Late");
            late.setCreationDate(daysAgo(4));
            Scoring early = createTestScoring("sys-early", "Early");
            early.setCreationDate(daysAgo(1));
            segmentService.setScoringDefinition(late);
            segmentService.setScoringDefinition(early);
            return null;
        });

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            Scoring mid = createTestScoring("ten-mid", "Mid");
            mid.setCreationDate(daysAgo(2));
            segmentService.setScoringDefinition(mid);
            persistenceService.refresh();

            PartialList<Metadata> byNameAsc = TestHelper.retryQueryUntilAvailable(
                () -> segmentService.getScoringMetadatas(0, 10, "name:asc"),
                3
            );
            assertEquals(Arrays.asList("sys-early", "sys-late", "ten-mid"), metadataIds(byNameAsc));

            PartialList<Metadata> byDateDesc = segmentService.getScoringMetadatas(0, 10, "creationDate:desc");
            assertEquals(Arrays.asList("sys-early", "ten-mid", "sys-late"), metadataIds(byDateDesc));

            PartialList<Metadata> page1 = segmentService.getScoringMetadatas(0, 2, "name:asc");
            PartialList<Metadata> page2 = segmentService.getScoringMetadatas(2, 2, "name:asc");
            List<String> allPages = new ArrayList<>();
            allPages.addAll(metadataIds(page1));
            allPages.addAll(metadataIds(page2));
            assertEquals(Arrays.asList("sys-early", "sys-late", "ten-mid"), allPages);

            Query noLimit = new Query();
            assertEquals(3, segmentService.getScoringMetadatas(noLimit).getList().size());

            Query limitMinusOne = new Query();
            limitMinusOne.setLimit(-1);
            assertEquals(3, segmentService.getScoringMetadatas(limitMinusOne).getList().size());

            Query limitZero = new Query();
            limitZero.setLimit(0);
            assertEquals(0, segmentService.getScoringMetadatas(limitZero).getList().size());

            Query pastEnd = new Query();
            pastEnd.setOffset(50);
            pastEnd.setLimit(10);
            assertEquals(0, segmentService.getScoringMetadatas(pastEnd).getList().size());

            assertEquals(3, segmentService.getScoringMetadatas(0, 10, "properties.score:asc").getList().size());
            return null;
        });
    }

    /**
     * UNOMI-1065: scorings with an empty or null element list must not break
     * dependent-metadata walks that previously assumed elements.get(0) always exists.
     */
    @Test
    public void testDependentMetadataToleratesScoringWithNoElements() {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            // Form-style create uses an empty list (not null).
            Scoring emptyElements = createTestScoring("empty-elements-score", "Empty Elements");
            emptyElements.setElements(Collections.emptyList());
            segmentService.setScoringDefinition(emptyElements);

            Scoring withElements = createTestScoring("with-elements-score", "With Elements");
            ScoringElement element = new ScoringElement();
            element.setCondition(new Condition(definitionsService.getConditionType("matchAllCondition")));
            element.setValue(1);
            withElements.setElements(Collections.singletonList(element));
            segmentService.setScoringDefinition(withElements);
            persistenceService.refresh();

            // Walks all scorings, including the empty-elements one.
            DependentMetadata forScoring = segmentService.getScoringDependentMetadata("with-elements-score");
            assertNotNull(forScoring);
            assertTrue(forScoring.getSegments().isEmpty());
            assertTrue(forScoring.getScorings().isEmpty());

            DependentMetadata forEmpty = segmentService.getScoringDependentMetadata("empty-elements-score");
            assertNotNull(forEmpty);

            DependentMetadata forSegment = segmentService.getSegmentDependentMetadata("does-not-exist");
            assertNotNull(forSegment);
            assertTrue(forSegment.getSegments().isEmpty());
            assertTrue(forSegment.getScorings().isEmpty());

            // Null elements on a live cached scoring (same walk path).
            Scoring cachedEmpty = segmentService.getScoringDefinition("empty-elements-score");
            cachedEmpty.setElements(null);
            DependentMetadata afterNull = segmentService.getScoringDependentMetadata("with-elements-score");
            assertNotNull(afterNull);
            DependentMetadata afterNullSegment = segmentService.getSegmentDependentMetadata("does-not-exist");
            assertNotNull(afterNullSegment);
            return null;
        });
    }

    @Test
    public void testScoringSavedDuringCacheReloadIsKept() throws Exception {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            segmentService.setScoringDefinition(createTestScoring("reload-scoring", "Before"));
            return null;
        });

        writeDuringCacheReload(Scoring.ITEM_TYPE,
                () -> segmentService.setScoringDefinition(createTestScoring("reload-scoring", "After")));

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            assertEquals("After", segmentService.getScoringDefinition("reload-scoring").getMetadata().getName(),
                    "The cache reload must not put back the scoring it read before the save");
            return null;
        });
    }

    @Test
    public void testSegmentSavedDuringCacheReloadIsKept() throws Exception {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            segmentService.setSegmentDefinition(createTestSegment("reload-segment", "Before"));
            return null;
        });

        writeDuringCacheReload(Segment.ITEM_TYPE,
                () -> segmentService.setSegmentDefinition(createTestSegment("reload-segment", "After")));

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            assertEquals("After", segmentService.getSegmentDefinition("reload-segment").getMetadata().getName(),
                    "The cache reload must not put back the segment it read before the save");
            return null;
        });
    }

    @Test
    public void testSegmentRemovedDuringCacheReloadStaysRemoved() throws Exception {
        executionContextManager.executeAsTenant(TENANT_1, () -> {
            segmentService.setSegmentDefinition(createTestSegment("reload-segment", "Before"));
            return null;
        });

        writeDuringCacheReload(Segment.ITEM_TYPE, () -> segmentService.removeSegmentDefinition("reload-segment", false));

        executionContextManager.executeAsTenant(TENANT_1, () -> {
            assertNull(segmentService.getSegmentDefinition("reload-segment"),
                    "The cache reload must not put back the segment it read before the removal");
            return null;
        });
    }

    /**
     * Runs a write for {@link #TENANT_1} while a cache reload of the same item type is in progress.
     * <p>
     * The reload is held right after it has read the stored items. A write that did not wait for the
     * reload would be undone when the reload continues with what it has read, so the write has to wait.
     */
    private void writeDuringCacheReload(String itemType, Runnable write) throws Exception {
        CountDownLatch reloadHasRead = new CountDownLatch(1);
        CountDownLatch resumeReload = new CountDownLatch(1);
        segmentService.holdNextReload(new ReloadHold(itemType, TENANT_1, reloadHasRead, resumeReload));
        try {
            CompletableFuture<Void> reload = CompletableFuture.runAsync(() -> executionContextManager.executeAsSystem(() -> {
                segmentService.reload(itemType);
                return null;
            }));
            assertTrue(reloadHasRead.await(5, TimeUnit.SECONDS), "The reload should read the stored items");

            CompletableFuture<Void> writing = CompletableFuture.runAsync(() -> executionContextManager.executeAsTenant(TENANT_1, () -> {
                write.run();
                return null;
            }));
            assertThrows(TimeoutException.class, () -> writing.get(500, TimeUnit.MILLISECONDS),
                    "The write should wait for the reload in progress");

            resumeReload.countDown();
            reload.get(5, TimeUnit.SECONDS);
            writing.get(5, TimeUnit.SECONDS);
        } finally {
            resumeReload.countDown();
        }
    }

    /** Where to hold a cache reload, and the signals used to follow and resume it. */
    private record ReloadHold(String itemType, String tenantId, CountDownLatch hasRead, CountDownLatch resume) {
    }

    /** A segment service whose cache reload can be held right after it has read the stored items. */
    private static class ReloadHoldingSegmentService extends SegmentServiceImpl {
        private final AtomicReference<ReloadHold> nextHold = new AtomicReference<>();

        void holdNextReload(ReloadHold hold) {
            nextHold.set(hold);
        }

        void reload(String itemType) {
            for (CacheableTypeConfig<?> config : getTypeConfigs()) {
                if (config.getItemType().equals(itemType)) {
                    refreshTypeCache(config);
                }
            }
        }

        @Override
        protected <T extends Serializable> List<T> loadItemsForTenant(String tenantId, CacheableTypeConfig<T> config) {
            List<T> items = super.loadItemsForTenant(tenantId, config);
            ReloadHold hold = nextHold.get();
            if (hold != null && hold.itemType().equals(config.getItemType()) && hold.tenantId().equals(tenantId)
                    && nextHold.compareAndSet(hold, null)) {
                hold.hasRead().countDown();
                try {
                    hold.resume().await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return items;
        }
    }
}

