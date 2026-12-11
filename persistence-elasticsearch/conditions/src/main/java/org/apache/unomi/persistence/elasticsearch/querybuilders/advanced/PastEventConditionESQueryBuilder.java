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
import org.apache.unomi.api.Event;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.services.DefinitionsService;
import org.apache.unomi.api.services.SegmentService;
import org.apache.unomi.api.utils.ConditionBuilder;
import org.apache.unomi.persistence.elasticsearch.ConditionESQueryBuilder;
import org.apache.unomi.persistence.elasticsearch.ConditionESQueryBuilderDispatcher;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.persistence.spi.PropertyHelper;
import org.apache.unomi.persistence.spi.aggregate.TermsAggregate;
import org.apache.unomi.persistence.spi.conditions.ConditionContextHelper;
import org.apache.unomi.persistence.spi.conditions.PastEventConditionPersistenceQueryBuilder;
import org.apache.unomi.scripting.ScriptExecutor;
import org.joda.time.DateTime;
import org.joda.time.format.DateTimeFormatter;
import org.joda.time.format.ISODateTimeFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public class PastEventConditionESQueryBuilder implements ConditionESQueryBuilder, PastEventConditionPersistenceQueryBuilder {

    private static final Logger LOGGER = LoggerFactory.getLogger(PastEventConditionESQueryBuilder.class);

    private DefinitionsService definitionsService;
    private PersistenceService persistenceService;
    private SegmentService segmentService;
    private ScriptExecutor scriptExecutor;

    private int maximumIdsQueryCount = 5000;
    private int aggregateQueryBucketSize = 5000;
    private boolean pastEventsDisablePartitions = false;

    private final DateTimeFormatter dateTimeFormatter = ISODateTimeFormat.dateTime();

    public void setDefinitionsService(DefinitionsService definitionsService) {
        this.definitionsService = definitionsService;
    }

    public void setPersistenceService(PersistenceService persistenceService) {
        this.persistenceService = persistenceService;
    }

    public void setScriptExecutor(ScriptExecutor scriptExecutor) {
        this.scriptExecutor = scriptExecutor;
    }

    public void setMaximumIdsQueryCount(int maximumIdsQueryCount) {
        this.maximumIdsQueryCount = maximumIdsQueryCount;
    }

    public void setAggregateQueryBucketSize(int aggregateQueryBucketSize) {
        this.aggregateQueryBucketSize = aggregateQueryBucketSize;
    }

    public void setPastEventsDisablePartitions(boolean pastEventsDisablePartitions) {
        this.pastEventsDisablePartitions = pastEventsDisablePartitions;
    }

    public void setSegmentService(SegmentService segmentService) {
        this.segmentService = segmentService;
    }

    @Override
    public Query buildQuery(Condition condition, Map<String, Object> context, ConditionESQueryBuilderDispatcher dispatcher) {
        boolean eventsOccurred = getStrategyFromOperator((String) condition.getParameter("operator"));
        Integer minimumEventCountObj = PropertyHelper.getInteger(condition.getParameter("minimumEventCount"));
        int minimumEventCount = !eventsOccurred || minimumEventCountObj == null ? 1 : minimumEventCountObj;
        Integer maximumEventCountObj = PropertyHelper.getInteger(condition.getParameter("maximumEventCount"));
        int maximumEventCount = !eventsOccurred || maximumEventCountObj == null ? Integer.MAX_VALUE : maximumEventCountObj;
        String generatedPropertyKey = (String) condition.getParameter("generatedPropertyKey");

        if (generatedPropertyKey != null && generatedPropertyKey.equals(segmentService.getGeneratedPropertyKey((Condition) condition.getParameter("eventCondition"), condition))) {
            // A property is already set on profiles matching the past event condition, use it to check the numbers of occurrences
            return dispatcher.buildFilter(getProfileConditionForCounter(generatedPropertyKey, minimumEventCount, maximumEventCount, eventsOccurred), context);
        } else {
            // No property set - tries to build an idsQuery
            // TODO see for deprecation, this should not happen anymore each past event condition should have a generatedPropertyKey
            Condition eventCondition = getEventCondition(condition, context, null, definitionsService, scriptExecutor);
            Set<String> ids = getProfileIdsMatchingEventCount(eventCondition, minimumEventCount, maximumEventCount);
            ConditionBuilder conditionBuilder = definitionsService.getConditionBuilder();
            return dispatcher.buildFilter(conditionBuilder.condition("idsCondition").parameter("ids", ids).parameter("match", eventsOccurred).build(), context);
        }
    }

    @Override
    public long count(Condition condition, Map<String, Object> context, ConditionESQueryBuilderDispatcher dispatcher) {
        boolean eventsOccurred = getStrategyFromOperator((String) condition.getParameter("operator"));
        Integer minimumEventCountObj = PropertyHelper.getInteger(condition.getParameter("minimumEventCount"));
        int minimumEventCount = !eventsOccurred || minimumEventCountObj == null ? 1 : minimumEventCountObj;
        Integer maximumEventCountObj = PropertyHelper.getInteger(condition.getParameter("maximumEventCount"));
        int maximumEventCount = !eventsOccurred || maximumEventCountObj == null ? Integer.MAX_VALUE : maximumEventCountObj;
        String generatedPropertyKey = (String) condition.getParameter("generatedPropertyKey");

        if (generatedPropertyKey != null && generatedPropertyKey.equals(segmentService.getGeneratedPropertyKey((Condition) condition.getParameter("eventCondition"), condition))) {
            // query profiles directly
            return persistenceService.queryCount(getProfileConditionForCounter(generatedPropertyKey, minimumEventCount, maximumEventCount, eventsOccurred), Profile.ITEM_TYPE);
        } else {
            // TODO see for deprecation, this should not happen anymore each past event condition should have a generatedPropertyKey
            Condition eventCondition = getEventCondition(condition, context, null, definitionsService, scriptExecutor);
            if (eventsOccurred && minimumEventCount == 1 && maximumEventCount == Integer.MAX_VALUE) {
                // No count filter - simply get the full number of distinct profiles
                return persistenceService.getSingleValuesMetrics(eventCondition, new String[]{"card"}, "profileId.keyword", Event.ITEM_TYPE).get("_card").longValue();
            }

            if (eventsOccurred) {
                return countProfilesMatchingEventCount(eventCondition, minimumEventCount, maximumEventCount);
            }

            Set<String> profileIds;
            try {
                profileIds = getProfileIdsMatchingEventCount(eventCondition, minimumEventCount, maximumEventCount);
            } catch (UnsupportedOperationException e) {
                LOGGER.warn("Cannot count the profiles of a past event condition without events: more than {} profiles match the event condition, the maximum number of ids query count", maximumIdsQueryCount);
                return -1;
            }
            ConditionBuilder conditionBuilder = definitionsService.getConditionBuilder();
            return persistenceService.queryCount(conditionBuilder.condition("idsCondition").parameter("ids", profileIds).parameter("match", false).build(), Profile.ITEM_TYPE);
        }
    }

    public boolean getStrategyFromOperator(String operator) {
        if (operator != null && !operator.equals("eventsOccurred") && !operator.equals("eventsNotOccurred")) {
            throw new UnsupportedOperationException("Unsupported operator: " + operator + ", please use either 'eventsOccurred' or 'eventsNotOccurred'");
        }
        return operator == null || operator.equals("eventsOccurred");
    }

    private Condition getProfileConditionForCounter(String generatedPropertyKey, Integer minimumEventCount, Integer maximumEventCount, boolean eventsOccurred) {
        if (eventsOccurred) {
            return createEventOccurredCondition(generatedPropertyKey, minimumEventCount, maximumEventCount);
        } else {
            return createEventNotOccurredCondition(generatedPropertyKey);
        }
    }

    private Condition createEventOccurredCondition(String generatedPropertyKey, Integer minimumEventCount, Integer maximumEventCount) {
        ConditionBuilder conditionBuilder = definitionsService.getConditionBuilder();
        ConditionBuilder.ConditionItem subConditionCount = conditionBuilder.profileProperty("systemProperties.pastEvents.count").between(minimumEventCount, maximumEventCount);
        ConditionBuilder.ConditionItem subConditionKey = conditionBuilder.profileProperty("systemProperties.pastEvents.key").equalTo(generatedPropertyKey);
        ConditionBuilder.ConditionItem booleanCondition = conditionBuilder.and(subConditionCount, subConditionKey);
        return conditionBuilder.nested(booleanCondition, "systemProperties.pastEvents").build();
    }

    private Condition createEventNotOccurredCondition(String generatedPropertyKey) {
        ConditionBuilder.ConditionItem counterMissing = createPastEventMustNotExistCondition(generatedPropertyKey);
        ConditionBuilder conditionBuilder = definitionsService.getConditionBuilder();
        ConditionBuilder.ConditionItem counterZero = conditionBuilder.profileProperty("systemProperties.pastEvents.count").equalTo(0);
        ConditionBuilder.ConditionItem keyEquals = conditionBuilder.profileProperty("systemProperties.pastEvents.key").equalTo(generatedPropertyKey);
        ConditionBuilder.ConditionItem keyExistsAndCounterZero = conditionBuilder.and(counterZero, keyEquals);
        ConditionBuilder.ConditionItem nestedKeyExistsAndCounterZero = conditionBuilder.nested(keyExistsAndCounterZero, "systemProperties.pastEvents");
        return conditionBuilder.or(counterMissing, nestedKeyExistsAndCounterZero).build();
    }

    private ConditionBuilder.ConditionItem createPastEventMustNotExistCondition(String generatedPropertyKey) {
        ConditionBuilder conditionBuilder = definitionsService.getConditionBuilder();
        ConditionBuilder.ConditionItem keyEquals = conditionBuilder.profileProperty("systemProperties.pastEvents.key").equalTo(generatedPropertyKey);
        return conditionBuilder.not(keyEquals);
    }

    /**
     * Collects the ids of the profiles whose number of matching events is between the two bounds.
     *
     * @throws UnsupportedOperationException when more than {@code maximumIdsQueryCount} profiles are between the two bounds, and,
     *                                       when the partitions are disabled, when more than {@code maximumIdsQueryCount}
     *                                       profiles match the event condition
     * @throws IllegalStateException         when the persistence service returns no result for an aggregation
     */
    Set<String> getProfileIdsMatchingEventCount(Condition eventCondition, int minimumEventCount, int maximumEventCount) {
        Set<String> result = new HashSet<>();
        boolean complete = forEachProfileIdMatchingEventCount(eventCondition, minimumEventCount, maximumEventCount, profileId -> {
            result.add(profileId);
            if (result.size() > maximumIdsQueryCount) {
                // An ids query refuses a bigger set
                throw tooManyProfiles();
            }
        });
        if (!complete) {
            throw tooManyProfiles();
        }
        return result;
    }

    /**
     * Counts the profiles whose number of matching events is between the two bounds.
     *
     * @return the number of profiles, or {@code -1} when the partitions are disabled and more than
     * {@code maximumIdsQueryCount} profiles match the event condition, because one aggregation does not read them all
     * @throws IllegalStateException when the persistence service returns no result for an aggregation
     */
    long countProfilesMatchingEventCount(Condition eventCondition, int minimumEventCount, int maximumEventCount) {
        AtomicLong count = new AtomicLong();
        boolean complete = forEachProfileIdMatchingEventCount(eventCondition, minimumEventCount, maximumEventCount, profileId -> count.incrementAndGet());
        return complete ? count.get() : -1;
    }

    private UnsupportedOperationException tooManyProfiles() {
        return new UnsupportedOperationException("Too many profiles, exceeding the maximum number of ids query count: " + maximumIdsQueryCount);
    }

    /**
     * Gives the consumer the id of each profile whose number of matching events is between the two bounds.
     *
     * @return {@code false} when the partitions are disabled and more than {@code maximumIdsQueryCount} profiles match
     * the event condition. The consumer then receives no id.
     */
    private boolean forEachProfileIdMatchingEventCount(Condition eventCondition, int minimumEventCount, int maximumEventCount, Consumer<String> profileIdConsumer) {
        if (pastEventsDisablePartitions) {
            // One bucket more than the maximum tells a complete aggregation from a truncated one
            Map<String, Long> eventCountByProfile = persistenceService.aggregateWithOptimizedQuery(eventCondition, new TermsAggregate("profileId"), Event.ITEM_TYPE, maximumIdsQueryCount + 1);
            if (eventCountByProfile == null) {
                // With aggQueryThrowOnMissingDocs, the persistence service returns no result for a truncated aggregation
                if (countDistinctProfiles(eventCondition) > maximumIdsQueryCount) {
                    return false;
                }
                throw new IllegalStateException("The aggregation of the past events by profile returned no result");
            }
            long profiles = eventCountByProfile.keySet().stream().filter(PastEventConditionESQueryBuilder::isProfileId).count();
            if (profiles > maximumIdsQueryCount) {
                return false;
            }
            acceptProfileIdsMatchingEventCount(eventCountByProfile, minimumEventCount, maximumEventCount, profileIdConsumer);
            return true;
        }

        // Get full cardinality to partition the terms aggregation
        long card = countDistinctProfiles(eventCondition);

        int numParts = (int) (card / aggregateQueryBucketSize) + 2;
        for (int i = 0; i < numParts; i++) {
            Map<String, Long> eventCountByProfile = persistenceService.aggregateWithOptimizedQuery(eventCondition, new TermsAggregate("profileId", i, numParts), Event.ITEM_TYPE);
            if (eventCountByProfile == null) {
                throw new IllegalStateException("The aggregation of the past events by profile returned no result for partition " + i + " of " + numParts);
            }
            acceptProfileIdsMatchingEventCount(eventCountByProfile, minimumEventCount, maximumEventCount, profileIdConsumer);
        }
        return true;
    }

    private long countDistinctProfiles(Condition eventCondition) {
        Map<String, Double> metrics = persistenceService.getSingleValuesMetrics(eventCondition, new String[]{"card"}, "profileId.keyword", Event.ITEM_TYPE);
        if (metrics == null || metrics.get("_card") == null) {
            throw new IllegalStateException("The cardinality of the past events by profile returned no result");
        }
        return metrics.get("_card").longValue();
    }

    /**
     * Tells a profile id from the keys that the persistence service adds to the buckets of an aggregation:
     * {@code _filtered}, the number of matching events, and {@code _missing}, the number of matching events without a
     * profile id. A partitioned aggregation returns {@code _missing} in each partition.
     */
    private static boolean isProfileId(String key) {
        return !"_filtered".equals(key) && !"_missing".equals(key);
    }

    private void acceptProfileIdsMatchingEventCount(Map<String, Long> eventCountByProfile, int minimumEventCount, int maximumEventCount, Consumer<String> profileIdConsumer) {
        for (Map.Entry<String, Long> entry : eventCountByProfile.entrySet()) {
            if (isProfileId(entry.getKey()) && entry.getValue() >= minimumEventCount && entry.getValue() <= maximumEventCount) {
                profileIdConsumer.accept(entry.getKey());
            }
        }
    }

    public Condition getEventCondition(Condition condition, Map<String, Object> context, String profileId,
                                                 DefinitionsService definitionsService, ScriptExecutor scriptExecutor) {
        Condition eventCondition;
        try {
            eventCondition = (Condition) condition.getParameter("eventCondition");
        } catch (ClassCastException e) {
            throw new IllegalArgumentException("Empty eventCondition");
        }
        if (eventCondition == null) {
            throw new IllegalArgumentException("No eventCondition");
        }
        List<Condition> l = new ArrayList<Condition>();
        Condition andCondition = new Condition();
        andCondition.setConditionType(definitionsService.getConditionType("booleanCondition"));
        andCondition.setParameter("operator", "and");
        andCondition.setParameter("subConditions", l);

        Condition contextualEventCondition = ConditionContextHelper.getContextualCondition(eventCondition, context, scriptExecutor);
        if (contextualEventCondition == null) {
            throw new IllegalArgumentException("Could not resolve event condition context for past event query");
        }
        l.add(contextualEventCondition);

        if (profileId != null) {
            Condition profileCondition = new Condition();
            profileCondition.setConditionType(definitionsService.getConditionType("sessionPropertyCondition"));
            profileCondition.setParameter("propertyName", "profileId");
            profileCondition.setParameter("comparisonOperator", "equals");
            profileCondition.setParameter("propertyValue", profileId);
            l.add(profileCondition);
        }

        Integer numberOfDays = PropertyHelper.getInteger(condition.getParameter("numberOfDays"));
        Object fromDateValue = condition.getParameter("fromDate");
        String fromDate = null;
        if (fromDateValue != null) {
            if (fromDateValue instanceof Date) {
                fromDate = dateTimeFormatter.print(new DateTime(fromDateValue));
            } else {
                fromDate = (String) fromDateValue;
            }
        }
        Object toDateValue = condition.getParameter("toDate");
        String toDate = null;
        if (toDateValue != null) {
            if (toDateValue instanceof Date) {
                toDate = dateTimeFormatter.print(new DateTime(toDateValue));
            } else {
                toDate = (String) toDateValue;
            }
        }

        if (numberOfDays != null) {
            l.add(getTimeStampCondition("greaterThan", "propertyValueDateExpr", "now-" + numberOfDays + "d", definitionsService));
        }
        if (fromDate != null)  {
            l.add(getTimeStampCondition("greaterThanOrEqualTo", "propertyValueDate", fromDate, definitionsService));
        }
        if (toDate != null)  {
            l.add(getTimeStampCondition("lessThanOrEqualTo", "propertyValueDate", toDate, definitionsService));
        }
        return andCondition;
    }

    private static Condition getTimeStampCondition(String operator, String propertyValueParameter, Object propertyValue, DefinitionsService definitionsService) {
        Condition endDateCondition = new Condition();
        endDateCondition.setConditionType(definitionsService.getConditionType("sessionPropertyCondition"));
        endDateCondition.setParameter("propertyName", "timeStamp");
        endDateCondition.setParameter("comparisonOperator", operator);
        endDateCondition.setParameter(propertyValueParameter, propertyValue);
        return endDateCondition;
    }
}
