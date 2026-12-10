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

import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.persistence.spi.aggregate.TermsAggregate;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PastEventConditionESQueryBuilderTest {

    private static final int BUCKET_SIZE = 10;
    private static final int MAXIMUM_IDS = 25;

    private final AtomicInteger aggregations = new AtomicInteger();

    @Test
    public void collectsEveryProfileIdUnderTheMaximum() {
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS, 1, false);

        Set<String> ids = builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);

        assertEquals(MAXIMUM_IDS, ids.size());
    }

    @Test
    public void stopsCollectingProfileIdsAboveTheMaximum() {
        int profiles = 1000;
        PastEventConditionESQueryBuilder builder = builder(profiles, 1, false);

        try {
            builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE);
            fail("Expected the collection to stop above the maximum number of ids");
        } catch (UnsupportedOperationException e) {
            assertTrue(e.getMessage().startsWith("Too many profiles"));
        }

        int partitionsToPassTheMaximum = MAXIMUM_IDS / BUCKET_SIZE + 1;
        assertEquals(partitionsToPassTheMaximum, aggregations.get());
    }

    @Test
    public void collectsOnlyProfileIdsInsideTheEventCountBounds() {
        PastEventConditionESQueryBuilder builder = builder(MAXIMUM_IDS, 3, false);

        assertEquals(MAXIMUM_IDS, builder.getProfileIdsMatchingEventCount(new Condition(), 2, 3).size());
        assertTrue(builder.getProfileIdsMatchingEventCount(new Condition(), 4, Integer.MAX_VALUE).isEmpty());
        assertTrue(builder.getProfileIdsMatchingEventCount(new Condition(), 1, 2).isEmpty());
    }

    @Test
    public void countsProfilesAboveTheMaximum() {
        int profiles = 1000;
        PastEventConditionESQueryBuilder builder = builder(profiles, 2, false);

        assertEquals(profiles, builder.countProfilesMatchingEventCount(new Condition(), 2, Integer.MAX_VALUE));
        assertEquals(0, builder.countProfilesMatchingEventCount(new Condition(), 3, Integer.MAX_VALUE));
    }

    @Test
    public void readsOneAggregationWhenPartitionsAreDisabled() {
        PastEventConditionESQueryBuilder builder = builder(1000, 1, true);

        assertEquals(MAXIMUM_IDS, builder.getProfileIdsMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE).size());
        assertEquals(MAXIMUM_IDS, builder.countProfilesMatchingEventCount(new Condition(), 1, Integer.MAX_VALUE));
        assertEquals(2, aggregations.get());
    }

    private PastEventConditionESQueryBuilder builder(int profiles, long eventsPerProfile, boolean disablePartitions) {
        PastEventConditionESQueryBuilder builder = new PastEventConditionESQueryBuilder();
        builder.setPersistenceService(persistenceService(profiles, eventsPerProfile));
        builder.setAggregateQueryBucketSize(BUCKET_SIZE);
        builder.setMaximumIdsQueryCount(MAXIMUM_IDS);
        builder.setPastEventsDisablePartitions(disablePartitions);
        return builder;
    }

    /**
     * A persistence service that holds {@code profiles} profiles, each with {@code eventsPerProfile} matching events.
     */
    private PersistenceService persistenceService(int profiles, long eventsPerProfile) {
        return (PersistenceService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PersistenceService.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getSingleValuesMetrics":
                    return Collections.singletonMap("_card", (double) profiles);
                case "aggregateWithOptimizedQuery":
                    aggregations.incrementAndGet();
                    TermsAggregate aggregate = (TermsAggregate) args[1];
                    if (args.length == 4) {
                        return buckets(0, Math.min(profiles, (Integer) args[3]), eventsPerProfile);
                    }
                    int first = aggregate.getPartition() * BUCKET_SIZE;
                    return buckets(first, Math.min(profiles, first + BUCKET_SIZE), eventsPerProfile);
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
    }

    private Map<String, Long> buckets(int first, int last, long eventsPerProfile) {
        Map<String, Long> buckets = new LinkedHashMap<>();
        buckets.put("_filtered", (long) Math.max(0, last - first));
        for (int i = first; i < last; i++) {
            buckets.put("profile-" + i, eventsPerProfile);
        }
        return buckets;
    }
}
