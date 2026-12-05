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
package org.apache.unomi.graphql.fetchers.event;

import graphql.Scalars;
import graphql.schema.DataFetchingEnvironment;
import graphql.schema.GraphQLFieldDefinition;
import graphql.schema.GraphQLInputObjectField;
import graphql.schema.GraphQLInputObjectType;
import graphql.schema.GraphQLObjectType;
import graphql.schema.GraphQLSchema;
import io.reactivex.Flowable;
import io.reactivex.disposables.Disposable;
import org.apache.unomi.api.Event;
import org.apache.unomi.api.ExecutionContext;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.security.SecurityService;
import org.apache.unomi.api.services.DefinitionsService;
import org.apache.unomi.api.services.ExecutionContextManager;
import org.apache.unomi.graphql.schema.CDPEventInterfaceRegister;
import org.apache.unomi.graphql.services.ServiceManager;
import org.apache.unomi.graphql.types.output.CDPEventInterface;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Publisher;

import javax.security.auth.Subject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * A subscription is opened under one tenant. Events are produced later, on a thread whose
 * execution context belongs to whichever tenant produced the event. Delivery must follow the
 * tenant the subscription was opened with.
 *
 * <p>The subscription receives that tenant's persistent events. It does not receive another
 * tenant's events or an event that has no tenant. A subscription with no tenant is refused.
 * A caller-supplied filter does not widen this. A filter can still reject an event for the
 * subscription's own tenant. Cancelling the subscription stops delivery.
 */
@ExtendWith(MockitoExtension.class)
class EventSubscriptionTenantScopeTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    /** Stands in for the producer thread, which is not the subscriber's tenant. */
    private static final String PRODUCER = "tenant-producer";

    @Mock
    private PersistenceService persistenceService;
    @Mock
    private DataFetchingEnvironment environment;
    @Mock
    private ServiceManager serviceManager;
    @Mock
    private SecurityService securityService;
    @Mock
    private DefinitionsService definitionsService;

    private final MutableContext contexts = new MutableContext();
    private UnomiEventPublisher eventPublisher;
    private EventListenerSubscriptionFetcher fetcher;

    @BeforeEach
    void setUp() {
        eventPublisher = new UnomiEventPublisher();
        eventPublisher.setPersistenceService(persistenceService);
        eventPublisher.setEventInterfaceRegister(new CDPEventInterfaceRegister());
        fetcher = new EventListenerSubscriptionFetcher(eventPublisher);

        lenient().when(environment.getContext()).thenReturn(serviceManager);
        lenient().when(serviceManager.getService(ExecutionContextManager.class)).thenReturn(contexts);
        lenient().when(serviceManager.getService(SecurityService.class)).thenReturn(securityService);
        lenient().when(serviceManager.getService(DefinitionsService.class)).thenReturn(definitionsService);
        lenient().when(securityService.getCurrentSubject()).thenReturn(new Subject());
        lenient().when(definitionsService.getConditionType(anyString())).thenReturn(new ConditionType());
        lenient().when(environment.getGraphQLSchema()).thenReturn(filterSchema());
        // The filter matches every event, so only the tenant decides what is delivered.
        lenient().when(persistenceService.testMatch(any(), any())).thenReturn(true);
        lenient().when(environment.getArgument("filter")).thenReturn(null);
    }

    @Test
    void receivesPersistentEventForTheTenantItWasOpenedUnder() throws Exception {
        Subscription subscription = open(TENANT_A, null);

        deliver(event(TENANT_A, "profile-a"));

        assertEquals(List.of(TENANT_A + "/profile-a"), delivered(subscription));
    }

    @Test
    void doesNotReceiveEventForAnotherTenant() throws Exception {
        Subscription subscription = open(TENANT_A, null);

        deliver(event(TENANT_A, "profile-a"));
        deliver(event(TENANT_B, "profile-b"));

        assertEquals(List.of(TENANT_A + "/profile-a"), delivered(subscription));
    }

    @Test
    void eachSubscriptionReceivesOnlyItsOwnTenant() throws Exception {
        Subscription tenantA = open(TENANT_A, null);
        Subscription tenantB = open(TENANT_B, null);

        deliver(event(TENANT_A, "profile-a"));
        deliver(event(TENANT_B, "profile-b"));

        assertEquals(List.of(TENANT_A + "/profile-a"), delivered(tenantA));
        assertEquals(List.of(TENANT_B + "/profile-b"), delivered(tenantB));
    }

    @Test
    void filterDoesNotChangeTenantScope() throws Exception {
        Subscription subscription = open(TENANT_A, Collections.singletonMap("id_equals", "event-1"));

        deliver(event(TENANT_A, "profile-a"));
        deliver(event(TENANT_B, "profile-b"));

        assertEquals(List.of(TENANT_A + "/profile-a"), delivered(subscription));
    }

    @Test
    void filterCanStillRejectAnEventForTheSameTenant() throws Exception {
        when(persistenceService.testMatch(any(), any())).thenReturn(false);
        Subscription subscription = open(TENANT_A, Collections.singletonMap("id_equals", "event-1"));

        deliver(event(TENANT_A, "profile-a"));

        assertEquals(List.of(), delivered(subscription));
    }

    @Test
    void doesNotReceiveNonPersistentEvent() throws Exception {
        Subscription subscription = open(TENANT_A, null);
        Event transientEvent = event(TENANT_A, "profile-a");
        transientEvent.setPersistent(false);

        deliver(transientEvent);

        assertEquals(List.of(), delivered(subscription));
    }

    @Test
    void cancelledSubscriptionReceivesNoFurtherEvents() throws Exception {
        Subscription subscription = open(TENANT_A, null);
        deliver(event(TENANT_A, "profile-a"));

        subscription.disposable.dispose();
        deliver(event(TENANT_A, "profile-a-later"));

        assertEquals(List.of(TENANT_A + "/profile-a"), delivered(subscription));
    }

    @Test
    void doesNotReceiveEventWithNoTenant() throws Exception {
        Subscription subscription = open(TENANT_A, null);

        deliver(event(null, "profile-without-tenant"));

        assertEquals(List.of(), delivered(subscription));
    }

    @Test
    void subscriptionOpenedWithNoTenantIsRefused() {
        assertThrows(IllegalStateException.class, () -> open(null, null));
    }

    @Test
    void publisherCreatedWithNoTenantEmitsNothing() {
        Subscription subscription = new Subscription();
        subscription.disposable = Flowable.fromPublisher(eventPublisher.createPublisher(null, null))
                .subscribe(subscription.received::add);

        deliver(event(TENANT_A, "profile-a"));
        deliver(event(TENANT_B, "profile-b"));
        deliver(event(null, "profile-without-tenant"));

        assertEquals(List.of(), delivered(subscription));
    }

    private Subscription open(String tenantId, Map<String, Object> filter) throws Exception {
        contexts.setCurrentContext(tenantId == null ? null : new ExecutionContext(tenantId, null, null));
        when(environment.getArgument("filter")).thenReturn(filter);

        Publisher<CDPEventInterface> publisher = fetcher.get(environment);
        Subscription subscription = new Subscription();
        subscription.disposable = Flowable.fromPublisher(publisher).subscribe(subscription.received::add);
        return subscription;
    }

    /**
     * Production delivery runs on the thread that produced the event. That thread carries the
     * producer's execution context, not the subscriber's. Set that context before every event
     * so a check against the live thread context cannot pass in place of the tenant recorded
     * when the subscription was opened.
     */
    private void deliver(Event event) {
        contexts.setCurrentContext(new ExecutionContext(PRODUCER, null, null));
        eventPublisher.onEvent(event);
    }

    private static Event event(String tenantId, String profileId) {
        Event event = new Event("view", null, new Profile(profileId), "digital", null, null, new Date());
        event.setTenantId(tenantId);
        return event;
    }

    private static List<String> delivered(Subscription subscription) {
        return subscription.received.stream()
                .map(item -> item.getEvent().getTenantId() + "/" + item.getEvent().getProfileId())
                .collect(Collectors.toList());
    }

    private static GraphQLSchema filterSchema() {
        GraphQLInputObjectType filterType = GraphQLInputObjectType.newInputObject()
                .name("CDP_EventFilterInput")
                .field(GraphQLInputObjectField.newInputObjectField().name("id_equals").type(Scalars.GraphQLString).build())
                .build();
        GraphQLObjectType query = GraphQLObjectType.newObject()
                .name("Query")
                .field(GraphQLFieldDefinition.newFieldDefinition().name("ping").type(Scalars.GraphQLString).build())
                .build();
        return GraphQLSchema.newSchema().query(query).additionalType(filterType).build();
    }

    private static final class Subscription {
        private final List<CDPEventInterface> received = new ArrayList<>();
        private Disposable disposable;
    }

    private static final class MutableContext implements ExecutionContextManager {
        private ExecutionContext current;

        @Override
        public ExecutionContext getCurrentContext() {
            return current;
        }

        @Override
        public void setCurrentContext(ExecutionContext context) {
            this.current = context;
        }

        @Override
        public <T> T executeAsSystem(Supplier<T> operation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void executeAsSystem(Runnable operation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T executeAsTenant(String tenantId, Supplier<T> operation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void executeAsTenant(String tenantId, Runnable operation) {
            // As the real one: put back exactly what the thread had, including nothing.
            final ExecutionContext previous = current;
            current = createContext(tenantId);
            try {
                operation.run();
            } finally {
                current = previous;
            }
        }

        @Override
        public ExecutionContext createContext(String tenantId) {
            return new ExecutionContext(tenantId, null, null);
        }
    }
}
