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

import org.apache.unomi.api.ExecutionContext;
import org.apache.unomi.api.security.SecurityService;
import org.apache.unomi.api.services.ExecutionContextManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import javax.security.auth.Subject;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A subscription's selection set is executed on the thread that produced the event, not on the thread
 * that registered the subscription. These tests pin the property that makes that safe: the subscriber's
 * own identity is bound for the duration of each delivery, and afterwards the thread is given back the
 * identity it had before, so the subscriber's is not inherited by the work that follows on that thread
 * and the sender's is not lost.
 */
@ExtendWith(MockitoExtension.class)
class ContextBoundPublisherTest {

    @Mock
    private SecurityService securityService;
    @Mock
    private ExecutionContextManager executionContextManager;

    private final Subject subject = new Subject();
    private final ExecutionContext executionContext = new ExecutionContext("tenant-a", null, null);

    /** The context manager runs the delivery it is given, as the real one does. */
    @BeforeEach
    void runDeliveries() {
        lenient().doAnswer(invocation -> {
            invocation.<Runnable>getArgument(1).run();
            return null;
        }).when(executionContextManager).executeAsTenant(any(), any(Runnable.class));
    }

    @Test
    void delivery_bindsSubscriberIdentityThenUnbinds() {
        final List<String> observed = new ArrayList<>();

        deliverTo(recordingSubscriber(observed));

        assertEquals(1, observed.size());
        final InOrder order = inOrder(securityService, executionContextManager);
        // Bound before the delivery reached the downstream subscriber...
        order.verify(securityService).setCurrentSubject(subject);
        order.verify(executionContextManager).executeAsTenant(eq("tenant-a"), any(Runnable.class));
        order.verify(executionContextManager).setCurrentContext(executionContext);
        // ...and unbound afterwards. The sending thread had no subject, so none is left on it.
        order.verify(securityService).clearRequestSubject();
    }

    @Test
    void delivery_unbindsEvenWhenDownstreamThrows() {
        deliverTo(throwingSubscriber());

        // A stale identity left on a pooled producer thread would be worse than the failure itself.
        // Unbound twice: after the failed delivery, and after telling the subscriber about it.
        verify(securityService, times(2)).clearRequestSubject();
    }

    /**
     * The delivery runs on the thread that sent the event. That thread goes on working for the
     * sender afterwards, so it must get back the subject it had before the delivery.
     */
    @Test
    void delivery_givesTheSendingThreadItsOwnSubjectBack() {
        // Two empty subjects are equal, so the checks below compare by identity.
        final Subject senderSubject = new Subject();
        when(securityService.getRequestSubject()).thenReturn(senderSubject);

        deliverTo(recordingSubscriber(new ArrayList<>()));

        final InOrder order = inOrder(securityService);
        order.verify(securityService).getRequestSubject();
        order.verify(securityService).setCurrentSubject(same(subject));
        order.verify(securityService).setCurrentSubject(same(senderSubject));
    }

    @Test
    void delivery_givesTheSendingThreadItsOwnSubjectBackWhenDownstreamThrows() {
        final Subject senderSubject = new Subject();
        when(securityService.getRequestSubject()).thenReturn(senderSubject);

        deliverTo(throwingSubscriber());

        final InOrder order = inOrder(securityService);
        order.verify(securityService).setCurrentSubject(same(subject));
        order.verify(securityService).setCurrentSubject(same(senderSubject));
    }

    /**
     * The sender's context is put back by the context manager itself, which knows whether the thread
     * had one. It is never read here, as reading it creates one, nor unset, and the sender's other
     * subject slots are left alone.
     */
    @Test
    void delivery_leavesTheSendersContextToTheContextManager() {
        deliverTo(recordingSubscriber(new ArrayList<>()));

        verify(executionContextManager, never()).getCurrentContext();
        verify(executionContextManager, never()).setCurrentContext(null);
        verify(securityService, never()).clearCurrentSubject();
    }

    /**
     * A delivery that fails is not thrown back at the source, which is the thread that sent the
     * event. The subscription is cancelled and its subscriber is told.
     */
    @Test
    void failedDelivery_cancelsTheSubscriptionAndTellsTheSubscriber() {
        final Subscription upstream = mock(Subscription.class);
        final List<Throwable> errors = new ArrayList<>();
        final Publisher<String> source = downstream -> {
            downstream.onSubscribe(upstream);
            downstream.onNext("event");
        };

        new ContextBoundPublisher<>(source, subject, executionContext, securityService, executionContextManager)
                .subscribe(new BaseSubscriber() {
                    @Override
                    public void onNext(String item) {
                        throw new IllegalStateException("downstream failure");
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        errors.add(throwable);
                    }
                });

        verify(upstream).cancel();
        assertEquals(1, errors.size());
    }

    private void deliverTo(final Subscriber<String> subscriber) {
        final Publisher<String> source = downstream -> {
            downstream.onSubscribe(noopSubscription());
            try {
                downstream.onNext("event");
            } catch (RuntimeException expected) {
                // a downstream failure is not what these tests assert on
            }
        };
        new ContextBoundPublisher<>(source, subject, executionContext, securityService, executionContextManager)
                .subscribe(subscriber);
    }

    private Subscription noopSubscription() {
        return new Subscription() {
            @Override
            public void request(long n) {
            }

            @Override
            public void cancel() {
            }
        };
    }

    private Subscriber<String> recordingSubscriber(final List<String> sink) {
        return new BaseSubscriber() {
            @Override
            public void onNext(String item) {
                sink.add(item);
            }
        };
    }

    private Subscriber<String> throwingSubscriber() {
        return new BaseSubscriber() {
            @Override
            public void onNext(String item) {
                throw new IllegalStateException("downstream failure");
            }
        };
    }

    private abstract static class BaseSubscriber implements Subscriber<String> {
        @Override
        public void onSubscribe(Subscription subscription) {
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onComplete() {
        }
    }
}
