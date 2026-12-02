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
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.auth.Subject;

/**
 * Binds a subscription's own security identity to every delivery made on its stream.
 * <p>
 * A subscription is registered on the caller's thread, where the subject and execution context are
 * bound, but its selection set is executed later — once per emitted event, on whichever thread
 * produced that event (an event-processing thread shared across tenants). Without this wrapper the
 * selection set therefore runs under whatever identity that producer thread happens to carry, which is
 * not the subscriber's and may belong to another tenant.
 * <p>
 * Wrapping the <em>source</em> publisher is what makes this work: the framework maps source events to
 * responses downstream of this point, so binding here covers the selection-set execution and every
 * fetcher it reaches. That producer thread is in the middle of its own work for whoever sent the event,
 * so each delivery ends, in a {@code finally}, by giving the thread back the identity it had before:
 * the subscriber's identity is not left behind on it, and the sender's is not lost.
 */
public class ContextBoundPublisher<T> implements Publisher<T> {

    private static final Logger LOGGER = LoggerFactory.getLogger(ContextBoundPublisher.class);

    private final Publisher<T> delegate;
    private final Subject subject;
    private final ExecutionContext executionContext;
    private final SecurityService securityService;
    private final ExecutionContextManager executionContextManager;

    public ContextBoundPublisher(final Publisher<T> delegate,
                                 final Subject subject,
                                 final ExecutionContext executionContext,
                                 final SecurityService securityService,
                                 final ExecutionContextManager executionContextManager) {
        this.delegate = delegate;
        this.subject = subject;
        this.executionContext = executionContext;
        this.securityService = securityService;
        this.executionContextManager = executionContextManager;
    }

    @Override
    public void subscribe(final Subscriber<? super T> subscriber) {
        delegate.subscribe(new ContextBoundSubscriber(subscriber));
    }

    private final class ContextBoundSubscriber implements Subscriber<T> {

        private final Subscriber<? super T> delegateSubscriber;

        private volatile Subscription subscription;

        private ContextBoundSubscriber(final Subscriber<? super T> delegateSubscriber) {
            this.delegateSubscriber = delegateSubscriber;
        }

        @Override
        public void onSubscribe(final Subscription subscription) {
            this.subscription = subscription;
            delegateSubscriber.onSubscribe(subscription);
        }

        @Override
        public void onNext(final T item) {
            try {
                asSubscriber(() -> delegateSubscriber.onNext(item));
            } catch (RuntimeException e) {
                endAfterFailedDelivery(e);
            }
        }

        /**
         * A delivery that fails must not throw back into the stream: the stream is driven by the
         * thread that sent the event, and would be left unable to deliver anything more. The
         * subscription is cancelled, which unregisters it, and its subscriber is told why.
         */
        private void endAfterFailedDelivery(final RuntimeException failure) {
            LOGGER.warn("Delivery to a subscription failed, ending the subscription", failure);
            final Subscription upstream = subscription;
            if (upstream != null) {
                upstream.cancel();
            }
            try {
                asSubscriber(() -> delegateSubscriber.onError(failure));
            } catch (RuntimeException e) {
                LOGGER.debug("The subscriber could not be told that its subscription ended", e);
            }
        }

        @Override
        public void onError(final Throwable throwable) {
            asSubscriber(() -> delegateSubscriber.onError(throwable));
        }

        @Override
        public void onComplete() {
            asSubscriber(delegateSubscriber::onComplete);
        }

        /**
         * Runs a delivery under the subscriber's identity, then gives the thread back the identity it
         * had before. This removes the subscriber's identity from the thread, and lets the sender
         * carry on with its own: a thread left with no identity at all would go on as the system
         * tenant. What the thread had is held per delivery, as deliveries can nest.
         */
        private void asSubscriber(final Runnable delivery) {
            // Only the request slot is written, so only that slot is read back and restored. The
            // other subject slots are not this class's to clear.
            final Subject senderSubject = securityService != null ? securityService.getRequestSubject() : null;
            if (securityService != null) {
                securityService.setCurrentSubject(subject);
            }
            try {
                if (executionContextManager == null) {
                    delivery.run();
                } else {
                    // executeAsTenant is used for what it does around the operation: it puts back
                    // exactly what the thread had, including "no context yet". Reading the context
                    // here instead would create one for a thread that has none. The context the
                    // subscription was opened with then replaces the one executeAsTenant derived.
                    final String tenantId = executionContext != null ? executionContext.getTenantId() : null;
                    executionContextManager.executeAsTenant(tenantId, () -> {
                        executionContextManager.setCurrentContext(executionContext);
                        delivery.run();
                    });
                }
            } finally {
                if (securityService != null) {
                    if (senderSubject != null) {
                        securityService.setCurrentSubject(senderSubject);
                    } else {
                        securityService.clearRequestSubject();
                    }
                }
            }
        }
    }
}
