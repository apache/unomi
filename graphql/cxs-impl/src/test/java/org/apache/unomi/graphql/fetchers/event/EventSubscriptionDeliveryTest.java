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

import graphql.schema.DataFetchingEnvironment;
import org.apache.unomi.api.Event;
import org.apache.unomi.api.ExecutionContext;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.security.SecurityService;
import org.apache.unomi.api.services.EventService;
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
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import javax.security.auth.Subject;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * An event is delivered to its subscriptions on the thread that sent it, in the middle of that
 * thread's own processing of the event. The sender must not be affected by it: it keeps its
 * identity, and a subscription that fails does not fail the sender or the other subscriptions.
 */
@ExtendWith(MockitoExtension.class)
class EventSubscriptionDeliveryTest {

    private static final String TENANT = "tenant-a";

    @Mock
    private PersistenceService persistenceService;
    @Mock
    private DataFetchingEnvironment environment;
    @Mock
    private ServiceManager serviceManager;
    @Mock
    private SecurityService securityService;

    /** Stands in for the request-subject slot of the security service. */
    private final AtomicReference<Subject> requestSubject = new AtomicReference<>();
    private final ThreadContext contexts = new ThreadContext();

    private final Subject subscriberSubject = new Subject();
    private final Subject senderSubject = new Subject();
    private final ExecutionContext senderContext = new ExecutionContext(TENANT, null, null);

    private UnomiEventPublisher eventPublisher;
    private EventListenerSubscriptionFetcher fetcher;

    @BeforeEach
    void setUp() {
        eventPublisher = new UnomiEventPublisher();
        eventPublisher.setPersistenceService(persistenceService);
        eventPublisher.setEventInterfaceRegister(new CDPEventInterfaceRegister());
        fetcher = new EventListenerSubscriptionFetcher(eventPublisher);

        lenient().when(environment.getContext()).thenReturn(serviceManager);
        lenient().when(environment.getArgument("filter")).thenReturn(null);
        lenient().when(serviceManager.getService(ExecutionContextManager.class)).thenReturn(contexts);
        lenient().when(serviceManager.getService(SecurityService.class)).thenReturn(securityService);

        lenient().when(securityService.getCurrentSubject()).thenAnswer(invocation -> requestSubject.get());
        lenient().when(securityService.getRequestSubject()).thenAnswer(invocation -> requestSubject.get());
        lenient().doAnswer(invocation -> {
            requestSubject.set(invocation.getArgument(0));
            return null;
        }).when(securityService).setCurrentSubject(any());
        lenient().doAnswer(invocation -> {
            requestSubject.set(null);
            return null;
        }).when(securityService).clearRequestSubject();
        lenient().doAnswer(invocation -> {
            requestSubject.set(null);
            return null;
        }).when(securityService).clearCurrentSubject();
    }

    @Test
    void senderKeepsItsIdentityAfterADelivery() throws Exception {
        final RecordingSubscriber subscriber = open(new RecordingSubscriber());

        send(event());

        assertEquals(1, subscriber.received.size());
        assertSame(senderSubject, requestSubject.get(), "the sender's subject");
        assertSame(senderContext, contexts.current, "the sender's execution context");
    }

    /** A sending thread that has no identity yet is not handed one by the delivery. */
    @Test
    void senderWithNoIdentityIsLeftWithNone() throws Exception {
        final RecordingSubscriber subscriber = open(new RecordingSubscriber());

        requestSubject.set(null);
        contexts.current = null;
        eventPublisher.onEvent(event());

        assertEquals(1, subscriber.received.size());
        assertNull(requestSubject.get(), "the sender's subject");
        assertNull(contexts.current, "the sender's execution context");
    }

    @Test
    void selectionSetRunsUnderTheSubscribersIdentity() throws Exception {
        final RecordingSubscriber subscriber = open(new RecordingSubscriber());

        send(event());

        // Two empty subjects are equal, so this is checked by identity.
        assertEquals(1, subscriber.subjectsSeen.size());
        assertSame(subscriberSubject, subscriber.subjectsSeen.get(0));
        assertEquals(List.of(TENANT + "-subscriber"), subscriber.contextsSeen);
    }

    @Test
    void failingSubscriptionDoesNotFailTheSender() throws Exception {
        open(new FailingSubscriber());

        assertEquals(EventService.NO_CHANGE, send(event()));

        assertSame(senderSubject, requestSubject.get(), "the sender's subject");
        assertSame(senderContext, contexts.current, "the sender's execution context");
    }

    @Test
    void failingSubscriptionDoesNotStopTheOthers() throws Exception {
        open(new FailingSubscriber());
        final RecordingSubscriber healthy = open(new RecordingSubscriber());

        send(event());
        send(event());

        assertEquals(2, healthy.received.size());
    }

    /** A subscription whose delivery failed is ended: it is told once, and gets no further events. */
    @Test
    void subscriptionWhoseDeliveryFailedIsEnded() throws Exception {
        final FailingSubscriber failing = open(new FailingSubscriber());

        send(event());
        send(event());

        assertEquals(1, failing.deliveries);
        assertEquals(1, failing.errors);
    }

    /** The same holds for a stream that is not wrapped by the fetcher and throws straight back. */
    @Test
    void streamThatThrowsBackIsDetachedWithoutFailingTheSender() {
        final FailingSubscriber failing = new FailingSubscriber();
        subscribeDirectly(null, failing);
        final RecordingSubscriber healthy = new RecordingSubscriber();
        subscribeDirectly(null, healthy);

        assertEquals(EventService.NO_CHANGE, send(event()));
        assertEquals(EventService.NO_CHANGE, send(event()));

        assertEquals(1, failing.deliveries);
        assertEquals(2, healthy.received.size());
    }

    /** A filter that cannot be evaluated for one event skips that event only. */
    @Test
    void subscriptionWhoseFilterFailedOnceStillReceivesLaterEvents() throws Exception {
        final Condition filter = new Condition();
        when(persistenceService.testMatch(any(), any()))
                .thenThrow(new IllegalStateException("filter cannot be evaluated"))
                .thenReturn(true);
        final RecordingSubscriber subscriber = new RecordingSubscriber();
        subscribeDirectly(filter, subscriber);

        send(event());
        send(event());

        assertEquals(1, subscriber.received.size());
    }

    @Test
    void failingFilterDoesNotFailTheSenderOrStopTheOthers() throws Exception {
        final Condition failingFilter = new Condition();
        final Condition matchingFilter = new Condition();
        when(persistenceService.testMatch(any(), any())).thenAnswer(invocation -> {
            if (invocation.getArgument(0) == failingFilter) {
                throw new IllegalStateException("filter cannot be evaluated");
            }
            return true;
        });
        final RecordingSubscriber failing = new RecordingSubscriber();
        subscribeDirectly(failingFilter, failing);
        final RecordingSubscriber healthy = new RecordingSubscriber();
        subscribeDirectly(matchingFilter, healthy);

        assertEquals(EventService.NO_CHANGE, send(event()));

        assertEquals(0, failing.received.size());
        assertEquals(1, healthy.received.size());
    }

    /** Opens a subscription the way the fetcher does, under the subscriber's identity. */
    private <S extends Subscriber<CDPEventInterface>> S open(final S subscriber) throws Exception {
        requestSubject.set(subscriberSubject);
        contexts.current = new ExecutionContext(TENANT, null, null);
        subscriberContext = contexts.current;

        final Publisher<CDPEventInterface> publisher = fetcher.get(environment);
        publisher.subscribe(subscriber);
        return subscriber;
    }

    private void subscribeDirectly(final Condition filter, final Subscriber<CDPEventInterface> subscriber) {
        eventPublisher.createPublisher(filter, TENANT).subscribe(subscriber);
    }

    private ExecutionContext subscriberContext;

    /** Sends an event the way the event service does: on a thread that carries the sender's identity. */
    private int send(final Event event) {
        requestSubject.set(senderSubject);
        contexts.current = senderContext;
        return eventPublisher.onEvent(event);
    }

    private static Event event() {
        final Event event = new Event("view", null, new Profile("profile"), "digital", null, null, new Date());
        event.setTenantId(TENANT);
        return event;
    }

    private class RecordingSubscriber implements Subscriber<CDPEventInterface> {
        private final List<CDPEventInterface> received = new ArrayList<>();
        private final List<Subject> subjectsSeen = new ArrayList<>();
        private final List<String> contextsSeen = new ArrayList<>();

        @Override
        public void onSubscribe(final Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final CDPEventInterface item) {
            received.add(item);
            subjectsSeen.add(requestSubject.get());
            contextsSeen.add(contexts.current == subscriberContext ? TENANT + "-subscriber" : "other");
        }

        @Override
        public void onError(final Throwable throwable) {
        }

        @Override
        public void onComplete() {
        }
    }

    /** A subscription whose delivery fails, as a broken connection to its client would. */
    private static class FailingSubscriber implements Subscriber<CDPEventInterface> {
        private int deliveries;
        private int errors;

        @Override
        public void onSubscribe(final Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final CDPEventInterface item) {
            deliveries++;
            throw new IllegalStateException("delivery failed");
        }

        @Override
        public void onError(final Throwable throwable) {
            errors++;
        }

        @Override
        public void onComplete() {
        }
    }

    private static final class ThreadContext implements ExecutionContextManager {
        private ExecutionContext current;

        @Override
        public ExecutionContext getCurrentContext() {
            return current;
        }

        @Override
        public void setCurrentContext(final ExecutionContext context) {
            this.current = context;
        }

        @Override
        public <T> T executeAsSystem(final Supplier<T> operation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void executeAsSystem(final Runnable operation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T executeAsTenant(final String tenantId, final Supplier<T> operation) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void executeAsTenant(final String tenantId, final Runnable operation) {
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
        public ExecutionContext createContext(final String tenantId) {
            return new ExecutionContext(tenantId, null, null);
        }
    }
}
