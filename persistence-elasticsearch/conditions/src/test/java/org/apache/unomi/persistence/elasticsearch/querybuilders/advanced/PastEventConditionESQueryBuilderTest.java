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
package org.apache.unomi.persistence.elasticsearch.querybuilders.advanced;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import org.apache.unomi.api.Metadata;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.services.DefinitionsService;
import org.apache.unomi.api.utils.ConditionBuilder;
import org.apache.unomi.persistence.elasticsearch.ConditionESQueryBuilderDispatcher;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.persistence.spi.aggregate.TermsAggregate;
import org.apache.unomi.scripting.ScriptExecutor;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntToLongFunction;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PastEventConditionESQueryBuilderTest {

    private static final int BUCKET_SIZE = 10;
    private static final int MAXIMUM_IDS = 25;

    private static final long PROFILES_OF_QUERY_COUNT = 42;

    private final AtomicInteger aggregations = new AtomicInteger();
    private final AtomicReference<Condition> lastProfileCondition = new AtomicReference<>();
    /**
     * The aggregations from this one on, counted from 1, return no result.
     */
    private int failingAggregation = Integer.MAX_VALUE;
    /**
     * The number of matching events without a profile id, which each aggregation returns as {@code _missing}.
     */
    private long eventsWithoutProfile;
    /**
     * When set, an aggregation that does not read every profile returns no result, as with
     * {@code aggQueryThrowOnMissingDocs}.
     */
    private boolean truncatedAggregationsFail;

    @Test
    public void collectsEveryProfileIdUnderTheMaximum() {
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS, profile -> 1, false);

        Set<String> ids = builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);

        assertEquals(MAXIMUM_IDS, ids.size());
    }

    @Test
    public void stopsCollectingProfileIdsAboveTheMaximum() {
        PastEventConditionESQueryBuilder builder = builder(1000, profile -> 1, false);

        assertTooManyProfiles(builder);

        int partitionsToPassTheMaximum = MAXIMUM_IDS / BUCKET_SIZE + 1;
        assertEquals(partitionsToPassTheMaximum, aggregations.get());
    }

    @Test
    public void collectsOnlyProfileIdsInsideTheEventCountBounds() {
        // Each partition holds profiles with 1 to 5 events, so the bounds 2 and 4 each match some profiles
        IntToLongFunction eventsOfProfile = profile -> profile % 5 + 1;
        Set<String> expected = new HashSet<>();
        for (int profile = 0; profile < MAXIMUM_IDS; profile++) {
            long events = eventsOfProfile.applyAsLong(profile);
            if (events >= 2 && events <= 4) {
                expected.add("profile-" + profile);
            }
        }
        assertEquals(15, expected.size());

        assertEquals(expected, builder(MAXIMUM_IDS, eventsOfProfile, false).getProfileIdsMatchingEventCount(new Condition(), 2, 4));
        assertEquals(expected, builder(MAXIMUM_IDS, eventsOfProfile, true).getProfileIdsMatchingEventCount(new Condition(), 2, 4));
        assertEquals(expected.size(), builder(MAXIMUM_IDS, eventsOfProfile, false).countProfilesMatchingEventCount(new Condition(), 2, 4));
        assertTrue(builder(MAXIMUM_IDS, eventsOfProfile, false).getProfileIdsMatchingEventCount(new Condition(), 6, Integer.MAX_VALUE).isEmpty());
    }

    @Test
    public void countsProfilesAboveTheMaximum() {
        int profiles = 1000;
        PastEventConditionESQueryBuilder builder = builder(profiles, profile -> 2, false);

        assertEquals(profiles, builder.countProfilesMatchingEventCount(new Condition(), 2, Integer.MAX_VALUE));
        assertEquals(0, builder.countProfilesMatchingEventCount(new Condition(), 3, Integer.MAX_VALUE));
    }

    @Test
    public void readsOneAggregationWhenPartitionsAreDisabled() {
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS, profile -> 1, true);

        assertEquals(MAXIMUM_IDS, builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE).size());
        assertEquals(MAXIMUM_IDS, builder.countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE));
        assertEquals(2, aggregations.get());
    }

    @Test
    public void refusesATruncatedAggregationWhenPartitionsAreDisabled() {
        // One profile more than the maximum matches the event condition, so one aggregation does not read them all
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS + 1, profile -> 1, true);

        assertTooManyProfiles(builder);
        assertEquals(-1, builder.countProfilesMatchingEventCount(new Condition(), 2, Integer.MAX_VALUE));
        assertEquals(2, aggregations.get());
    }

    @Test
    public void failsWhenAnAggregationReturnsNoResult() {
        failingAggregation = 1;

        for (boolean disablePartitions : new boolean[]{false, true}) {
            PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS, profile -> 1, disablePartitions);
            try {
                builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);
                fail("Expected the collection to fail without an aggregation result");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("returned no result"));
            }
            try {
                builder.countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);
                fail("Expected the count to fail without an aggregation result");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("returned no result"));
            }
        }
    }

    @Test
    public void countOfAnOccurredConditionReadsEveryPartition() {
        int profiles = 1000;
        PastEventConditionESQueryBuilder builder = builder(profiles, profile -> 2, false);
        Condition condition = pastEventCondition("eventsOccurred");
        condition.setParameter("minimumEventCount", 2);

        assertEquals(profiles, builder.count(condition, Collections.emptyMap(), null));
    }

    @Test
    public void countOfANotOccurredConditionIsUnknownAboveTheMaximum() {
        PastEventConditionESQueryBuilder builder = builder(1000, profile -> 1, false);

        assertEquals(-1, builder.count(pastEventCondition("eventsNotOccurred"), Collections.emptyMap(), null));
    }

    @Test
    public void failsWhenALaterPartitionReturnsNoResult() {
        failingAggregation = 2;
        PastEventConditionESQueryBuilder builder = builder(1000, profile -> 1, false);

        try {
            builder.countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);
            fail("Expected the count to fail without the result of the second partition");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("returned no result for partition 1 of"));
        }
    }

    @Test
    public void refusesATruncatedAggregationThatReturnsNoResult() {
        truncatedAggregationsFail = true;
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS + 1, profile -> 1, true);

        assertTooManyProfiles(builder);
        assertEquals(-1, builder.countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE));
    }

    @Test
    public void ignoresTheEventsWithoutAProfileId() {
        // The events without a profile id are inside the event count bounds, so only their key tells them apart
        eventsWithoutProfile = 1;

        for (boolean disablePartitions : new boolean[]{false, true}) {
            Set<String> ids = builder(MAXIMUM_IDS, profile -> 1, disablePartitions).getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);
            assertEquals(MAXIMUM_IDS, ids.size());
            assertFalse(ids.contains("_missing"));
            assertEquals(MAXIMUM_IDS, builder(MAXIMUM_IDS, profile -> 1, disablePartitions).countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE));
        }
        // Each partition returns the events without a profile id
        assertEquals(1000, builder(1000, profile -> 1, false).countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE));
    }

    @Test
    public void countOfANotOccurredConditionCountsTheOtherProfiles() {
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS, profile -> 1, false);

        assertEquals(PROFILES_OF_QUERY_COUNT, builder.count(pastEventCondition("eventsNotOccurred"), Collections.emptyMap(), null));
        assertIdsCondition(lastProfileCondition.get(), MAXIMUM_IDS, false);
    }

    @Test
    public void queryMatchesTheCollectedProfileIds() {
        for (String operator : new String[]{"eventsOccurred", "eventsNotOccurred"}) {
            AtomicReference<Condition> filter = new AtomicReference<>();

            builder(MAXIMUM_IDS, profile -> 1, false).buildQuery(pastEventCondition(operator), Collections.emptyMap(), dispatcher(filter));

            assertIdsCondition(filter.get(), MAXIMUM_IDS, "eventsOccurred".equals(operator));
        }
    }

    @Test
    public void queryRefusesTooManyProfiles() {
        PastEventConditionESQueryBuilder builder = builder(1000, profile -> 1, false);

        try {
            builder.buildQuery(pastEventCondition("eventsOccurred"), Collections.emptyMap(), dispatcher(new AtomicReference<>()));
            fail("Expected the query to stop above the maximum number of ids");
        } catch (UnsupportedOperationException e) {
            assertTrue(e.getMessage().startsWith("Too many profiles"));
        }
    }

    private void assertIdsCondition(Condition condition, int ids, boolean match) {
        assertEquals("idsCondition", condition.getConditionTypeId());
        assertEquals(ids, ((Set<?>) condition.getParameter("ids")).size());
        assertEquals(match, condition.getParameter("match"));
    }

    /**
     * A dispatcher that keeps the condition it receives and builds no query.
     */
    private ConditionESQueryBuilderDispatcher dispatcher(AtomicReference<Condition> filter) {
        return new ConditionESQueryBuilderDispatcher() {
            @Override
            public Query buildFilter(Condition condition, Map<String, Object> context) {
                filter.set(condition);
                return null;
            }
        };
    }

    private void assertTooManyProfiles(PastEventConditionESQueryBuilder builder) {
        try {
            builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);
            fail("Expected the collection to stop above the maximum number of ids");
        } catch (UnsupportedOperationException e) {
            assertTrue(e.getMessage().startsWith("Too many profiles"));
        }
    }

    private Condition pastEventCondition(String operator) {
        Condition condition = new Condition();
        condition.setParameter("operator", operator);
        condition.setParameter("eventCondition", new Condition());
        return condition;
    }

    private PastEventConditionESQueryBuilder builder(int profiles, IntToLongFunction eventsOfProfile, boolean disablePartitions) {
        PastEventConditionESQueryBuilder builder = new PastEventConditionESQueryBuilder();
        builder.setPersistenceService(persistenceService(profiles, eventsOfProfile));
        builder.setDefinitionsService(definitionsService());
        builder.setScriptExecutor(stub(ScriptExecutor.class));
        builder.setAggregateQueryBucketSize(BUCKET_SIZE);
        builder.setMaximumIdsQueryCount(MAXIMUM_IDS);
        builder.setPastEventsDisablePartitions(disablePartitions);
        return builder;
    }

    /**
     * A definitions service that knows every condition type and builds conditions.
     */
    private DefinitionsService definitionsService() {
        return (DefinitionsService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DefinitionsService.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getConditionType":
                    return new ConditionType(new Metadata((String) args[0]));
                case "getConditionBuilder":
                    return new ConditionBuilder((DefinitionsService) proxy);
                default:
                    return null;
            }
        });
    }

    /**
     * A service whose methods all return {@code null}.
     */
    private <T> T stub(Class<T> service) {
        return service.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{service}, (proxy, method, args) -> null));
    }

    /**
     * A persistence service that holds {@code profiles} profiles, and {@code eventsOfProfile} gives the number of
     * matching events of each profile.
     */
    private PersistenceService persistenceService(int profiles, IntToLongFunction eventsOfProfile) {
        return (PersistenceService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PersistenceService.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getSingleValuesMetrics":
                    return Collections.singletonMap("_card", (double) profiles);
                case "aggregateWithOptimizedQuery":
                    if (aggregations.incrementAndGet() >= failingAggregation) {
                        return null;
                    }
                    TermsAggregate aggregate = (TermsAggregate) args[1];
                    if (args.length == 4) {
                        int size = (Integer) args[3];
                        if (truncatedAggregationsFail && profiles > size) {
                            return null;
                        }
                        return buckets(0, Math.min(profiles, size), eventsOfProfile);
                    }
                    int first = aggregate.getPartition() * BUCKET_SIZE;
                    return buckets(first, Math.min(profiles, first + BUCKET_SIZE), eventsOfProfile);
                case "queryCount":
                    assertEquals(Profile.ITEM_TYPE, args[1]);
                    lastProfileCondition.set((Condition) args[0]);
                    return PROFILES_OF_QUERY_COUNT;
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
    }

    private Map<String, Long> buckets(int first, int last, IntToLongFunction eventsOfProfile) {
        Map<String, Long> buckets = new LinkedHashMap<>();
        buckets.put("_filtered", (long) Math.max(0, last - first));
        for (int i = first; i < last; i++) {
            buckets.put("profile-" + i, eventsOfProfile.applyAsLong(i));
        }
        if (eventsWithoutProfile > 0) {
            buckets.put("_missing", eventsWithoutProfile);
        }
        return buckets;
    }
}
