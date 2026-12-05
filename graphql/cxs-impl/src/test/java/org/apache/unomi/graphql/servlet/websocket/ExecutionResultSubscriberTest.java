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
package org.apache.unomi.graphql.servlet.websocket;

import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import org.eclipse.jetty.websocket.api.RemoteEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Subscription;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The subscriber writes each result of a subscription to its connection. Results can be produced on
 * several threads, and the connection can fail under it.
 */
@ExtendWith(MockitoExtension.class)
class ExecutionResultSubscriberTest {

    @Mock
    private RemoteEndpoint remote;
    @Mock
    private Subscription subscription;

    @Test
    void result_isWrittenAndTheNextOneRequested() throws Exception {
        final ExecutionResultSubscriber subscriber = subscribed();

        subscriber.onNext(result());

        verify(remote).sendString(anyString());
        verify(subscription, never()).cancel();
        verify(subscription).request(1);
    }

    /** The connection takes one blocking write at a time, so every write holds its lock. */
    @Test
    void result_isWrittenUnderTheConnectionLock() throws Exception {
        final AtomicBoolean lockHeld = new AtomicBoolean();
        doAnswer(invocation -> {
            lockHeld.set(Thread.holdsLock(remote));
            return null;
        }).when(remote).sendString(anyString());

        subscribed().onNext(result());

        assertTrue(lockHeld.get());
    }

    @Test
    void failedWrite_endsTheSubscription() throws Exception {
        doThrow(new IOException("connection closed")).when(remote).sendString(anyString());

        subscribed().onNext(result());

        verify(subscription).cancel();
    }

    /** A broken connection can also fail with an unchecked exception, which must not escape. */
    @Test
    void writeFailingWithAnUncheckedException_endsTheSubscription() throws Exception {
        doThrow(new IllegalStateException("connection unusable")).when(remote).sendString(anyString());

        subscribed().onNext(result());

        verify(subscription).cancel();
    }

    /** One result that cannot be serialized is skipped; the connection is fine and the subscription goes on. */
    @Test
    void resultThatCannotBeSerialized_isSkipped() throws Exception {
        final ExecutionResultSubscriber subscriber = subscribed();

        subscriber.onNext(new ExecutionResultImpl(new Unserializable(), Collections.emptyList()));
        subscriber.onNext(result());

        verify(remote, times(1)).sendString(anyString());
        verify(subscription, never()).cancel();
    }

    @Test
    void error_isReportedThenTheSubscriptionEnds() throws Exception {
        subscribed().onError(new IllegalStateException("failed"));

        verify(remote).sendString(anyString());
        verify(subscription).cancel();
    }

    private ExecutionResultSubscriber subscribed() {
        final ExecutionResultSubscriber subscriber = new ExecutionResultSubscriber("1", remote);
        subscriber.onSubscribe(subscription);
        return subscriber;
    }

    private static ExecutionResult result() {
        return new ExecutionResultImpl(Collections.singletonMap("id", "event-1"), Collections.emptyList());
    }

    /** Refers to itself, so it cannot be written as JSON. */
    private static final class Unserializable {
        public Unserializable getSelf() {
            return this;
        }
    }
}
