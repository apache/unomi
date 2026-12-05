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
package org.apache.unomi.itests.graphql;

import io.reactivex.BackpressureStrategy;
import io.reactivex.Flowable;
import io.reactivex.Observable;
import io.reactivex.ObservableEmitter;
import io.reactivex.subscribers.DefaultSubscriber;
import org.apache.unomi.api.Event;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.services.EventService;
import org.eclipse.jetty.websocket.api.RemoteEndpoint;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.UpgradeException;
import org.eclipse.jetty.websocket.api.WebSocketAdapter;
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.junit.Assert;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * End-to-end coverage of the GraphQL WebSocket handshake, authentication and subscriptions:
 * <ul>
 *   <li>Upgrade with no credentials, or with a public API key only → 101; the socket cannot start an
 *       operation until connection_init authenticates it</li>
 *   <li>Upgrade with wrong Basic password → HTTP 401</li>
 *   <li>Upgrade with malformed Basic → HTTP 401</li>
 *   <li>Upgrade with valid JAAS / private key → 101, then connection_init / start work</li>
 *   <li>A subscription receives the events of the tenant it was opened under</li>
 * </ul>
 * A socket that has not authenticated never reaches {@code GQL_START}.
 */
public class GraphQLWebSocketIT extends BaseGraphQLIT {

    private final static Logger LOGGER = LoggerFactory.getLogger(GraphQLWebSocketIT.class);

    @Test
    public void testWebSocketConnectionSegment() throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            LOGGER.info("Starting web socket client...");
            client.start();

            URI echoUri = new URI("ws://localhost:" + getHttpPort() + "/graphql");
            ClientUpgradeRequest request = new ClientUpgradeRequest();
            request.setHeader("Authorization", basicAuthHeader(BASIC_AUTH_USER_NAME, BASIC_AUTH_PASSWORD));

            Future<Session> onConnected = client.connect(socket, echoUri, request);
            RemoteEndpoint remote = onConnected.get(10, TimeUnit.SECONDS).getRemote();

            LOGGER.info("Connected, initializing... ");

            String initMsg = resourceAsString("graphql/socket/out/init.json");
            remote.sendString(initMsg);

            LOGGER.info("Initialized, acknowledging...  ");

            String ackMsg = resourceAsString("graphql/socket/in/ack.json");
            String initResp = socket.waitMessage().get(10, TimeUnit.SECONDS);
            Assert.assertEquals(ackMsg, initResp);

            LOGGER.info("Sending terminate message...");

            String termMsg = resourceAsString("graphql/socket/out/term.json");
            remote.sendString(termMsg);

            LOGGER.info("Waiting for socket to close...");

            socket.waitClose().get(10, TimeUnit.SECONDS);

        } finally {
            client.stop();
            LOGGER.info("Web socket client stopped.");
        }
    }

    /**
     * A handshake carrying no credential is upgraded rather than refused, because a browser cannot set
     * request headers on a WebSocket handshake. The security property moved rather than weakened: the
     * socket that results can do nothing at all until it authenticates through connection_init, which
     * is what the following tests pin down.
     */
    @Test
    public void testWebSocketUpgrade_withoutAuth_upgradesButCannotOperate() throws Exception {
        assertStartIsRefusedBeforeAuthentication(null, null);
    }

    /** A public API key is not a subscription credential, on the handshake or anywhere else. */
    @Test
    public void testWebSocketUpgrade_withPublicApiKeyOnly_cannotOperate() throws Exception {
        assertStartIsRefusedBeforeAuthentication("X-Unomi-Api-Key", testPublicKeyValue);
    }

    /** connection_init carrying a valid credential is how a browser client authenticates. */
    @Test
    public void testWebSocketConnectionInit_withValidCredentials_authenticatesSocket() throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            client.start();
            Future<Session> onConnected = client.connect(socket, graphqlWebSocketUri(), new ClientUpgradeRequest());
            RemoteEndpoint remote = onConnected.get(10, TimeUnit.SECONDS).getRemote();

            remote.sendString(initWithCredentials(basicAuthHeader(TEST_TENANT_ID, testPrivateKeyValue)));
            String initResp = socket.waitMessage().get(10, TimeUnit.SECONDS);
            Assert.assertEquals(resourceAsString("graphql/socket/in/ack.json"), initResp);

            remote.sendString(resourceAsString("graphql/socket/out/term.json"));
            socket.waitClose().get(10, TimeUnit.SECONDS);
        } finally {
            client.stop();
        }
    }

    /** A wrong credential in connection_init must not authenticate the socket. */
    @Test
    public void testWebSocketConnectionInit_withBadCredentials_isRefused() throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            client.start();
            Future<Session> onConnected = client.connect(socket, graphqlWebSocketUri(), new ClientUpgradeRequest());
            RemoteEndpoint remote = onConnected.get(10, TimeUnit.SECONDS).getRemote();

            // Subscribe for the server's connection_error before triggering it: the client harness
            // blocks in onWebSocketText until a listener exists, which would otherwise stall the close.
            Future<String> refusal = socket.waitMessage();
            remote.sendString(resourceAsString("graphql/socket/out/init-bad-credentials.json"));

            // Refused: the client is told, then the socket is closed rather than acknowledged.
            refusal.get(10, TimeUnit.SECONDS);
            socket.waitClose().get(10, TimeUnit.SECONDS);
        } finally {
            client.stop();
        }
    }

    /**
     * The core property of the unauthenticated-upgrade path: an operation sent before authenticating is
     * refused and the socket is closed. Without this, opening the handshake would be a regression.
     */
    /**
     * Jetty's websocket-client types are kept out of method signatures on purpose: JUnit resolves
     * signature types when it scans the class, before {@code @Before} has waited for the container,
     * and that bundle is not necessarily wired yet at that point.
     */
    private void assertStartIsRefusedBeforeAuthentication(String headerName, String headerValue) throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            client.start();
            ClientUpgradeRequest request = new ClientUpgradeRequest();
            if (headerName != null) {
                request.setHeader(headerName, headerValue);
            }
            Future<Session> onConnected = client.connect(socket, graphqlWebSocketUri(), request);
            RemoteEndpoint remote = onConnected.get(10, TimeUnit.SECONDS).getRemote();

            // Subscribe for the server's refusal message before triggering it: the client harness
            // blocks in onWebSocketText until a listener exists, which would otherwise stall the close.
            Future<String> refusal = socket.waitMessage();
            remote.sendString(resourceAsString("graphql/socket/out/start.json"));

            refusal.get(10, TimeUnit.SECONDS);
            socket.waitClose().get(10, TimeUnit.SECONDS);
        } finally {
            client.stop();
        }
    }

    private URI graphqlWebSocketUri() throws Exception {
        return new URI("ws://localhost:" + getHttpPort() + "/graphql");
    }

    private String initWithCredentials(final String authorizationValue) {
        return resourceAsString("graphql/socket/out/init-with-credentials.json")
                .replace("__AUTHORIZATION__", authorizationValue);
    }

    @Test
    public void testWebSocketUpgrade_withWrongJaasPassword_returns401() throws Exception {
        assertWebSocketUpgradeRejected(basicAuthHeader(BASIC_AUTH_USER_NAME, "definitely-not-the-password"));
    }

    @Test
    public void testWebSocketUpgrade_withMalformedBasic_returns401() throws Exception {
        assertWebSocketUpgradeRejected("Basic !!!");
    }

    @Test
    public void testWebSocketUpgrade_withPrivateKey_succeeds() throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            client.start();
            URI echoUri = new URI("ws://localhost:" + getHttpPort() + "/graphql");
            ClientUpgradeRequest request = new ClientUpgradeRequest();
            request.setHeader("Authorization", basicAuthHeader(TEST_TENANT_ID, testPrivateKeyValue));

            Future<Session> onConnected = client.connect(socket, echoUri, request);
            RemoteEndpoint remote = onConnected.get(10, TimeUnit.SECONDS).getRemote();

            remote.sendString(resourceAsString("graphql/socket/out/init.json"));
            String initResp = socket.waitMessage().get(10, TimeUnit.SECONDS);
            Assert.assertEquals(resourceAsString("graphql/socket/in/ack.json"), initResp);

            remote.sendString(resourceAsString("graphql/socket/out/term.json"));
            socket.waitClose().get(10, TimeUnit.SECONDS);
        } finally {
            client.stop();
        }
    }

    /**
     * Exercises GQL_START with the subject/context captured at upgrade time. A successful
     * subscription setup leaves the socket open (no error close); stop + terminate then clean up.
     */
    @Test
    public void testWebSocketSubscriptionStart_withPrivateKey_acceptsStart() throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            client.start();
            URI echoUri = new URI("ws://localhost:" + getHttpPort() + "/graphql");
            ClientUpgradeRequest request = new ClientUpgradeRequest();
            request.setHeader("Authorization", basicAuthHeader(TEST_TENANT_ID, testPrivateKeyValue));

            Future<Session> onConnected = client.connect(socket, echoUri, request);
            RemoteEndpoint remote = onConnected.get(10, TimeUnit.SECONDS).getRemote();
            Future<CloseStatus> closeFuture = socket.waitClose();

            remote.sendString(resourceAsString("graphql/socket/out/init.json"));
            Assert.assertEquals(resourceAsString("graphql/socket/in/ack.json"),
                    socket.waitMessage().get(10, TimeUnit.SECONDS));

            remote.sendString(resourceAsString("graphql/socket/out/start.json"));
            // Successful subscribe() registers a publisher and does not emit until events arrive.
            // Give the server a moment; an auth/context failure would close the socket with an error.
            Thread.sleep(500);
            Assert.assertFalse("Subscription start should not close the socket", closeFuture.isDone());

            remote.sendString(resourceAsString("graphql/socket/out/stop.json"));
            remote.sendString(resourceAsString("graphql/socket/out/term.json"));
            closeFuture.get(10, TimeUnit.SECONDS);
        } finally {
            client.stop();
        }
    }

    /**
     * A subscription follows the tenant it was opened under: it receives the events of that tenant,
     * and only those.
     */
    @Test
    public void testWebSocketSubscription_receivesOnlyEventsOfItsOwnTenant() throws Exception {
        final String otherTenantId = "graphql-ws-other-tenant";
        if (tenantService.getTenant(otherTenantId) == null) {
            tenantService.createTenant(otherTenantId, Collections.emptyMap());
        }
        WebSocketClient client = new WebSocketClient();
        CollectingSocket socket = new CollectingSocket();
        RemoteEndpoint remote = null;
        try {
            client.start();
            ClientUpgradeRequest request = new ClientUpgradeRequest();
            request.setHeader("Authorization", basicAuthHeader(TEST_TENANT_ID, testPrivateKeyValue));
            remote = client.connect(socket, graphqlWebSocketUri(), request).get(10, TimeUnit.SECONDS).getRemote();

            remote.sendString(resourceAsString("graphql/socket/out/init.json"));
            Assert.assertEquals(resourceAsString("graphql/socket/in/ack.json"), socket.messages.poll(10, TimeUnit.SECONDS));
            remote.sendString(resourceAsString("graphql/socket/out/start.json"));

            // The start is handled asynchronously. Send events of the subscription's tenant until one
            // comes back, which shows the subscription is in place.
            String firstDelivery = null;
            for (int i = 0; i < 20 && firstDelivery == null; i++) {
                sendEventAs(TEST_TENANT_ID);
                firstDelivery = socket.messages.poll(500, TimeUnit.MILLISECONDS);
            }
            Assert.assertNotNull("The subscription should receive the events of its own tenant", firstDelivery);

            // Deliveries keep the order the events were sent in, so a delivery for the event sent
            // under the other tenant would arrive before the last event below.
            String otherTenantEventId = sendEventAs(otherTenantId);
            String lastEventId = sendEventAs(TEST_TENANT_ID);

            List<String> deliveries = new ArrayList<>();
            deliveries.add(firstDelivery);
            String delivery;
            do {
                delivery = socket.messages.poll(10, TimeUnit.SECONDS);
                Assert.assertNotNull("The last event of the subscription's tenant was not delivered", delivery);
                deliveries.add(delivery);
            } while (!delivery.contains(lastEventId));

            for (String delivered : deliveries) {
                Assert.assertFalse("Unexpected delivery in the subscription: " + delivered,
                        delivered.contains(otherTenantEventId));
            }
        } finally {
            try {
                // Stop the subscription even when an assertion failed, so it does not outlive the test.
                if (remote != null) {
                    remote.sendString(resourceAsString("graphql/socket/out/stop.json"));
                    remote.sendString(resourceAsString("graphql/socket/out/term.json"));
                    socket.closed.await(10, TimeUnit.SECONDS);
                }
                client.stop();
            } finally {
                tenantService.deleteTenant(otherTenantId);
            }
        }
    }

    /**
     * Sends a persistent event under the given tenant and returns its identifier. The event is
     * delivered to the subscription on this thread; the subject and execution context of the thread
     * must be the same afterwards.
     */
    private String sendEventAs(final String tenantId) {
        final Event event = new Event("graphqlSubscriptionTenantEvent", null, new Profile("graphql-ws-profile-" + tenantId),
                "graphql-ws-scope", null, null, new Date());
        final Object subjectBefore = securityService.getCurrentSubject();
        executionContextManager.executeAsTenant(tenantId, () -> {
            final Object contextBefore = executionContextManager.getCurrentContext();
            Assert.assertNotEquals(EventService.ERROR, eventService.send(event));
            Assert.assertSame("Sending an event changed the execution context of the sending thread",
                    contextBefore, executionContextManager.getCurrentContext());
        });
        Assert.assertSame("Sending an event changed the subject of the sending thread",
                subjectBefore, securityService.getCurrentSubject());
        return event.getItemId();
    }

    private void assertWebSocketUpgradeRejected(String authorization) throws Exception {
        WebSocketClient client = new WebSocketClient();
        Socket socket = new Socket();
        try {
            client.start();
            URI echoUri = new URI("ws://localhost:" + getHttpPort() + "/graphql");
            ClientUpgradeRequest request = new ClientUpgradeRequest();
            request.setHeader("Authorization", authorization);
            Future<Session> onConnected = client.connect(socket, echoUri, request);
            try {
                onConnected.get(10, TimeUnit.SECONDS);
                Assert.fail("Unauthenticated GraphQL WebSocket upgrade should be rejected");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                Assert.assertTrue("Expected UpgradeException, got: " + cause, cause instanceof UpgradeException);
                Assert.assertEquals(401, ((UpgradeException) cause).getResponseStatusCode());
            }
        } finally {
            client.stop();
        }
    }

    private static String basicAuthHeader(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private class Socket extends WebSocketAdapter {

        private Flowable<String> publisher;

        private CompletableFuture<ObservableEmitter<String>> emitterFuture;

        private CompletableFuture<CloseStatus> closeStatus = new CompletableFuture<>();

        private List<Future<String>> messageListeners = new ArrayList<>();

        public Socket() {
            // web socket message may come faster than observable callback is executed
            emitterFuture = new CompletableFuture<>();

            publisher = Observable
                    .create((ObservableEmitter<String> emitter) -> this.emitterFuture.complete(emitter))
                    .toFlowable(BackpressureStrategy.BUFFER);
        }

        @Override
        public void onWebSocketConnect(Session sess) {
            super.onWebSocketConnect(sess);
        }

        @Override
        public void onWebSocketText(String message) {
            try {
                this.emitterFuture.get(10, TimeUnit.SECONDS).onNext(message);
            } catch (Exception e) {
                throw new RuntimeException("Could not get emitter", e);
            }
        }

        public Future<String> waitMessage() {
            CompletableFuture<String> future = new CompletableFuture<>();
            publisher.subscribe(new DefaultSubscriber<String>() {

                @Override
                public void onNext(String s) {
                    future.complete(s);
                    cancel();
                }

                @Override
                public void onError(Throwable throwable) {
                    future.completeExceptionally(throwable);
                    cancel();
                }

                @Override
                public void onComplete() {
                    future.cancel(false);
                    cancel();
                    messageListeners.remove(future);
                }
            });
            messageListeners.add(future);
            return future;
        }

        public Future<CloseStatus> waitClose() {
            return closeStatus;
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason) {
            LOGGER.info("Web socket close, code: " + statusCode + ", reason: " + reason);
            super.onWebSocketClose(statusCode, reason);
            closeStatus.complete(new CloseStatus(statusCode, reason));
            cancelListeners();
        }

        private void cancelListeners() {
            this.messageListeners.forEach(future -> future.cancel(false));
        }
    }

    /** Keeps every text message the server sends, in the order received. */
    private static class CollectingSocket extends WebSocketAdapter {

        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        private final CountDownLatch closed = new CountDownLatch(1);

        @Override
        public void onWebSocketText(String message) {
            messages.add(message);
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason) {
            super.onWebSocketClose(statusCode, reason);
            closed.countDown();
        }
    }

    private class CloseStatus {
        final Integer status;
        final String reason;

        public CloseStatus(Integer status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        public Integer getStatus() {
            return status;
        }

        public String getReason() {
            return reason;
        }
    }
}
