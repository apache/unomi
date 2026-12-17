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
package org.apache.unomi.rest.service.impl;

import org.apache.unomi.api.Persona;
import org.apache.unomi.api.PersonaSession;
import org.apache.unomi.api.PersonaWithSessions;
import org.apache.unomi.api.Profile;
import org.apache.unomi.api.Session;
import org.apache.unomi.api.services.ConfigSharingService;
import org.apache.unomi.api.services.EventService;
import org.apache.unomi.api.services.PrivacyService;
import org.apache.unomi.api.services.ProfileService;
import org.apache.unomi.schema.api.SchemaService;
import org.apache.unomi.utils.EventsRequestContext;
import org.apache.unomi.rest.exception.InvalidRequestException;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for public profileId/sessionId bearer binding on context/eventcollector paths.
 */
@RunWith(MockitoJUnitRunner.Silent.class)
public class RestServiceUtilsImplProfileBindingTest {

    private static final String COOKIE_NAME = "context-profile-id";

    @Mock private ConfigSharingService configSharingService;
    @Mock private PrivacyService privacyService;
    @Mock private EventService eventService;
    @Mock private ProfileService profileService;
    @Mock private SchemaService schemaService;
    @Mock private HttpServletRequest request;
    @Mock private HttpServletResponse response;

    private static final String PEER_KEY = "peer-key";
    private static final String PEER_IP = "10.0.0.1";

    private RestServiceUtilsImpl restServiceUtils;

    /** The request carries the key of a third-party server, from an IP address configured for it. */
    private void trustCallerAsThirdPartyServer() {
        when(request.getHeader("X-Unomi-Peer")).thenReturn(PEER_KEY);
        when(request.getRemoteAddr()).thenReturn(PEER_IP);
        when(eventService.authenticateThirdPartyServer(PEER_KEY, PEER_IP)).thenReturn("provider1");
    }

    @Before
    public void setUp() throws Exception {
        restServiceUtils = new RestServiceUtilsImpl();
        setField(restServiceUtils, "configSharingService", configSharingService);
        setField(restServiceUtils, "privacyService", privacyService);
        setField(restServiceUtils, "eventService", eventService);
        setField(restServiceUtils, "profileService", profileService);
        setField(restServiceUtils, "schemaService", schemaService);

        lenient().when(configSharingService.getProperty("profileIdCookieName")).thenReturn(COOKIE_NAME);
        lenient().when(schemaService.isValid(anyString(), anyString())).thenReturn(true);
        lenient().when(privacyService.isRequireAnonymousBrowsing(org.mockito.ArgumentMatchers.any(Profile.class))).thenReturn(false);
    }

    @Test
    public void initEventsRequest_ignoresMismatchedBodyProfileIdForPublicCaller() {
        Profile cookieProfile = new Profile("cookie-profile");
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, "public-supplied-profile", null,
                false, false, request, response, new Date());

        assertEquals("cookie-profile", ctx.getProfile().getItemId());
        verify(profileService).load("cookie-profile");
        verify(profileService, never()).load("public-supplied-profile");
    }

    @Test
    public void initEventsRequest_ignoresBodyProfileIdWithoutCookieForPublicCaller() {
        when(request.getCookies()).thenReturn(null);

        try {
            restServiceUtils.initEventsRequest(
                    "systemscope", null, "other-profile-id", null,
                    false, false, request, response, new Date());
            throw new AssertionError("Expected InvalidRequestException when public caller has only a body profileId");
        } catch (InvalidRequestException expected) {
            // Body profileId is ignored; with no cookie/session the request cannot bind a profile
        }

        verify(profileService, never()).load("other-profile-id");
    }

    @Test
    public void initEventsRequest_allowsBodyProfileIdWhenItMatchesCookie() {
        Profile profile = new Profile("same-profile");
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "same-profile")});
        when(profileService.load("same-profile")).thenReturn(profile);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, "same-profile", null,
                false, false, request, response, new Date());

        assertEquals("same-profile", ctx.getProfile().getItemId());
    }

    @Test
    public void initEventsRequest_refusesSessionProfileSwitchWithoutMatchingCookie() {
        Profile cookieProfile = new Profile("cookie-profile");
        Profile sessionOwner = new Profile("session-owner");
        Session session = new Session("sess-1", sessionOwner, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("sess-1")).thenReturn(session);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess-1", "cookie-profile", null,
                false, false, request, response, new Date());

        assertEquals("cookie-profile", ctx.getProfile().getItemId());
        // Foreign session must be detached (not rebound to the cookie profile)
        assertEquals(null, ctx.getSession());
        assertEquals("session-owner", session.getProfileId());
        assertTrue(ctx.isSessionRefused(), "the endpoint must not answer with the session id it refused");
        verify(profileService, never()).load("session-owner");
    }

    @Test
    public void initEventsRequest_refusesForeignSessionWithoutCookieForPublicCaller() {
        Profile sessionOwner = new Profile("session-owner");
        Session session = new Session("sess-1", sessionOwner, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(null);
        when(profileService.loadSession("sess-1")).thenReturn(session);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess-1", null, null,
                false, false, request, response, new Date());

        // No cookie names a profile, so the request gets a new one and never the owner of the session
        assertNotNull(ctx.getProfile());
        assertFalse("session-owner".equals(ctx.getProfile().getItemId()));
        assertNull(ctx.getSession());
        assertTrue(ctx.isSessionRefused(), "the endpoint must not answer with the session id it refused");
        assertEquals("session-owner", session.getProfileId());
        verify(profileService, never()).load("session-owner");
    }

    /** A malformed cookie is refused before the body profileId is read, for a public caller. */
    @Test
    public void initEventsRequest_refusesMalformedCookieWithBodyProfileIdForPublicCaller() {
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "not a profile id")});
        when(schemaService.isValid(anyString(), anyString())).thenReturn(false);

        try {
            restServiceUtils.initEventsRequest(
                    "systemscope", null, "other-profile-id", null,
                    false, false, request, response, new Date());
            throw new AssertionError("Expected InvalidRequestException for a malformed cookie");
        } catch (InvalidRequestException expected) {
            // The cookie is read for every request, also when the body carries a profileId. The message tells the
            // cookie refusal from the refusal of a request with no profile, session or persona.
            assertEquals("Invalid profile ID format in cookie", expected.getMessage());
        }

        verify(profileService, never()).load("other-profile-id");
    }

    /** The same refusal reaches a trusted caller, which used to skip the cookie when it sent a body profileId. */
    @Test
    public void initEventsRequest_refusesMalformedCookieWithBodyProfileIdForTrustedCaller() {
        trustCallerAsThirdPartyServer();
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "not a profile id")});
        when(schemaService.isValid(anyString(), anyString())).thenReturn(false);

        try {
            restServiceUtils.initEventsRequest(
                    "systemscope", null, "admin-chosen", null,
                    false, false, request, response, new Date());
            throw new AssertionError("Expected InvalidRequestException for a malformed cookie from a trusted caller");
        } catch (InvalidRequestException expected) {
            // The cookie check runs before the trust check
            assertEquals("Invalid profile ID format in cookie", expected.getMessage());
        }

        verify(profileService, never()).load("admin-chosen");
    }

    /**
     * A public caller with no cookie that invalidates a session it does not own has nothing left to bind once
     * the session is refused, and is answered like any request with no profile, session or persona.
     */
    @Test
    public void initEventsRequest_refusesForeignSessionInvalidationWithoutCookieForPublicCaller() {
        when(request.getCookies()).thenReturn(null);
        Session foreign = new Session("foreign-session", new Profile("session-owner"), new Date(), "systemscope");
        when(profileService.loadSession("foreign-session")).thenReturn(foreign);

        try {
            restServiceUtils.initEventsRequest(
                    "systemscope", "foreign-session", null, null,
                    false, true, request, response, new Date());
            throw new AssertionError("Expected InvalidRequestException once the foreign session is refused");
        } catch (InvalidRequestException expected) {
            // effectiveSessionId is cleared, and no cookie or persona is left to bind
        }

        verify(profileService, never()).saveSession(org.mockito.ArgumentMatchers.any(Session.class));
    }

    @Test
    public void initEventsRequest_trustedAdminMayUseBodyProfileIdOverride() {
        Profile bodyProfile = new Profile("admin-chosen");
        trustCallerAsThirdPartyServer();
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("admin-chosen")).thenReturn(bodyProfile);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, "admin-chosen", null,
                false, false, request, response, new Date());

        assertEquals("admin-chosen", ctx.getProfile().getItemId());
    }

    @Test
    public void initEventsRequest_trustedBodyOverride_notUndoneByMatchingCookieSession() {
        trustCallerAsThirdPartyServer();

        Profile cookieProfile = new Profile("cookie-profile");
        Profile bodyProfile = new Profile("admin-chosen");
        Session session = new Session("sess-1", cookieProfile, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("admin-chosen")).thenReturn(bodyProfile);
        when(profileService.loadSession("sess-1")).thenReturn(session);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess-1", "admin-chosen", null,
                false, false, request, response, new Date());

        assertEquals("admin-chosen", ctx.getProfile().getItemId());
    }

    @Test
    public void initEventsRequest_trustedCaller_maySwitchToSessionProfile() {
        trustCallerAsThirdPartyServer();

        Profile cookieProfile = new Profile("cookie-profile");
        Profile sessionOwner = new Profile("session-owner");
        Session session = new Session("sess-1", sessionOwner, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("sess-1")).thenReturn(session);
        when(profileService.load("session-owner")).thenReturn(sessionOwner);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess-1", "cookie-profile", null,
                false, false, request, response, new Date());

        assertEquals("session-owner", ctx.getProfile().getItemId());
    }

    /**
     * {@code invalidateSession} re-creates the session bound to the supplied id, so it must not
     * be usable to sidestep the ownership rule that the binding path applies: a public caller may
     * only invalidate a session its own cookie already owns.
     */
    @Test
    public void initEventsRequest_publicCallerCannotInvalidateAForeignSession() {
        Profile cookieProfile = new Profile("cookie-profile");
        Profile sessionOwner = new Profile("session-owner");
        Session foreignSession = new Session("foreign-sess", sessionOwner, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("foreign-sess")).thenReturn(foreignSession);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "foreign-sess", null, null,
                false, true, request, response, new Date());

        assertEquals("cookie-profile", ctx.getProfile().getItemId());
        assertTrue(ctx.isSessionRefused(), "the refusal must be visible to the endpoint building the response");
        assertNull(ctx.getSession(), "no session may be created for a refused id");
        // The refused id must not be written back over the real owner's session.
        verify(profileService, never()).saveSession(org.mockito.ArgumentMatchers.any(Session.class));
    }

    /** The same call is legitimate for a trusted caller, which may rebind sessions deliberately. */
    @Test
    public void initEventsRequest_trustedCallerMayInvalidateAForeignSession() {
        trustCallerAsThirdPartyServer();

        Profile cookieProfile = new Profile("cookie-profile");
        Profile sessionOwner = new Profile("session-owner");
        Session foreignSession = new Session("foreign-sess", sessionOwner, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        lenient().when(profileService.loadSession("foreign-sess")).thenReturn(foreignSession);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "foreign-sess", null, null,
                false, true, request, response, new Date());

        assertFalse(ctx.isSessionRefused());
        assertNotNull(ctx.getSession(), "a trusted caller still gets a session for the supplied id");
        assertEquals("foreign-sess", ctx.getSession().getItemId());
    }

    /** A public caller invalidating a session it already owns is normal and must keep working. */
    @Test
    public void initEventsRequest_publicCallerMayInvalidateItsOwnSession() {
        Profile cookieProfile = new Profile("cookie-profile");
        Session ownSession = new Session("own-sess", cookieProfile, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        lenient().when(profileService.loadSession("own-sess")).thenReturn(ownSession);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "own-sess", null, null,
                false, true, request, response, new Date());

        assertFalse(ctx.isSessionRefused());
        assertNotNull(ctx.getSession());
        assertEquals("own-sess", ctx.getSession().getItemId());
    }

    // ---------------------------------------------------------------------------------------
    // Anonymous browsing. All four branches of the anonymity handling in initEventsRequest are
    // pinned here, because the session-ownership check cannot reach an anonymous session: such a
    // session records no owner (getAnonymousProfile returns a profile with no itemId), so there is
    // nothing to match the cookie bearer against. Branch 3 is therefore the one place where caller
    // trust decides the outcome; the other three must stay untouched by that rule so a legitimately
    // anonymous visitor is not detached on every request.
    // ---------------------------------------------------------------------------------------

    /**
     * Branch 1: the visitor wants anonymity and the session already carries an anonymous profile,
     * so nothing changes. This is the steady state of an anonymous visitor and must stay a no-op.
     */
    @Test
    public void anonymousBrowsing_alreadyAnonymousSession_isLeftUntouched() {
        Profile cookieProfile = new Profile("cookie-profile");
        Profile anonymousProfile = anonymous();
        Session session = new Session("anon-sess", anonymousProfile, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("anon-sess")).thenReturn(session);
        when(privacyService.isRequireAnonymousBrowsing(cookieProfile)).thenReturn(true);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "anon-sess", null, null,
                false, false, request, response, new Date());

        assertFalse(ctx.isSessionRefused(), "an anonymous visitor's own session must not be refused");
        assertNotNull(ctx.getSession());
        assertTrue(ctx.getSession().getProfile().isAnonymousProfile(),
                "the session must keep its anonymous profile");
        assertEquals("cookie-profile", ctx.getProfile().getItemId(),
                "the request profile stays the real cookie profile");
    }

    /**
     * Branch 2: the visitor has just asked for anonymity while their session still carries the real
     * profile, so the session is switched to an anonymous profile. This is how anonymity is entered.
     */
    @Test
    public void anonymousBrowsing_entering_replacesSessionProfileWithAnonymous() {
        Profile cookieProfile = new Profile("cookie-profile");
        Session session = new Session("sess", cookieProfile, new Date(), "systemscope");
        Profile anonymousProfile = anonymous();

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("sess")).thenReturn(session);
        when(privacyService.isRequireAnonymousBrowsing(cookieProfile)).thenReturn(true);
        when(privacyService.getAnonymousProfile(cookieProfile)).thenReturn(anonymousProfile);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess", null, null,
                false, false, request, response, new Date());

        assertFalse(ctx.isSessionRefused());
        assertTrue(ctx.getSession().getProfile().isAnonymousProfile(),
                "entering anonymity must swap the session profile for an anonymous one");
        assertTrue((ctx.getChanges() & EventService.SESSION_UPDATED) != 0,
                "the session change must be flagged so it is persisted");
    }

    /**
     * Branch 3, trusted caller: rebinding an anonymous session to a real profile is a write that
     * assigns an ownerless session to a named owner, so it stays available to a caller whose
     * authority to name a profile has been established.
     */
    @Test
    public void anonymousBrowsing_leaving_rebindsSessionToTheRealProfileForTrustedCaller() {
        trustCallerAsThirdPartyServer();
        Profile cookieProfile = new Profile("cookie-profile");
        Session session = new Session("anon-sess", anonymous(), new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("anon-sess")).thenReturn(session);
        when(privacyService.isRequireAnonymousBrowsing(cookieProfile)).thenReturn(false);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "anon-sess", null, null,
                false, false, request, response, new Date());

        assertFalse(ctx.isSessionRefused());
        assertNotNull(ctx.getSession());
        assertEquals("cookie-profile", ctx.getSession().getProfile().getItemId(),
                "leaving anonymity must bind the session back to the visitor's real profile");
        assertTrue((ctx.getChanges() & EventService.SESSION_UPDATED) != 0,
                "the session change must be flagged so it is persisted");
    }

    /**
     * Branch 3, public caller: the same rebinding is refused.
     * <p>
     * This is the anonymous-session takeover. An anonymous session carries no owner, so presenting
     * its id was enough to have it rebound to the presenter's own profile and saved — the ownership
     * rule enforced for named sessions had nothing to bite on. The session must stay anonymous and
     * unchanged, so nothing is persisted and the real visitor keeps it.
     */
    @Test
    public void anonymousBrowsing_leaving_isRefusedForPublicCaller() {
        Profile callerProfile = new Profile("caller-profile");
        Session session = new Session("anon-sess", anonymous(), new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "caller-profile")});
        when(profileService.load("caller-profile")).thenReturn(callerProfile);
        when(profileService.loadSession("anon-sess")).thenReturn(session);
        when(privacyService.isRequireAnonymousBrowsing(callerProfile)).thenReturn(false);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "anon-sess", null, null,
                false, false, request, response, new Date());

        assertNotNull(ctx.getSession());
        assertTrue(ctx.getSession().getProfile().isAnonymousProfile(),
                "a public caller must not take over an anonymous session by presenting its id");
        assertNull(ctx.getSession().getProfileId(),
                "the session must keep no owner rather than being assigned to the caller");
        assertEquals(0, ctx.getChanges() & EventService.SESSION_UPDATED,
                "nothing changed, so the session must not be persisted under the caller's profile");
        assertEquals("caller-profile", ctx.getProfile().getItemId(),
                "the caller still acts as its own cookie profile");
    }

    /**
     * The same takeover attempted through {@code invalidateSession}, which re-creates the session
     * under the supplied id. The ownership guard for that path keys off the session's profileId,
     * which is null for an anonymous session, so it used to wave this through.
     */
    @Test
    public void anonymousBrowsing_invalidateSession_cannotTakeOverAnonymousSessionForPublicCaller() {
        Profile callerProfile = new Profile("caller-profile");
        Session session = new Session("anon-sess", anonymous(), new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "caller-profile")});
        when(profileService.load("caller-profile")).thenReturn(callerProfile);
        when(profileService.loadSession("anon-sess")).thenReturn(session);
        when(privacyService.isRequireAnonymousBrowsing(callerProfile)).thenReturn(false);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "anon-sess", null, null,
                false, true, request, response, new Date());

        assertTrue(ctx.isSessionRefused(),
                "a public caller must not recreate an anonymous session it cannot be shown to own");
        assertNull(ctx.getSession(),
                "the refused session must be detached rather than reissued under the caller's profile");
    }

    /** Branch 4: the ordinary non-anonymous case — the session is bound to the caller's profile. */
    @Test
    public void anonymousBrowsing_notAnonymousAtAll_bindsSessionToCallerProfile() {
        Profile cookieProfile = new Profile("cookie-profile");
        Session session = new Session("sess", cookieProfile, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("sess")).thenReturn(session);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess", null, null,
                false, false, request, response, new Date());

        assertFalse(ctx.isSessionRefused());
        assertEquals("cookie-profile", ctx.getSession().getProfile().getItemId());
    }

    // ---------------------------------------------------------------------------------------
    // Personas. A personaId short-circuits binding entirely: the profile and session both come
    // from the persona, and the cookie/body binding logic below it never runs. Nothing covered
    // this before, so a change to the binding code could have silently broken persona preview.
    // ---------------------------------------------------------------------------------------

    /** A persona overrides the cookie profile outright, and brings its own session with it. */
    @Test
    public void persona_overridesCookieProfileAndSuppliesItsOwnSession() {
        Persona persona = new Persona("persona-1");
        PersonaSession personaSession = new PersonaSession("persona-sess", persona, new Date());
        PersonaWithSessions personaWithSessions =
                new PersonaWithSessions(persona, Collections.singletonList(personaSession));

        lenient().when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.loadPersonaWithSessions("persona-1")).thenReturn(personaWithSessions);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, null, "persona-1",
                false, false, request, response, new Date());

        assertEquals("persona-1", ctx.getProfile().getItemId(), "the persona must win over the cookie");
        assertNotNull(ctx.getSession(), "the persona's own session must be used");
        assertEquals("persona-sess", ctx.getSession().getItemId());
        verify(profileService, never()).load("cookie-profile");
    }

    /** A persona also wins over an explicitly supplied body profileId. */
    @Test
    public void persona_winsOverBodyProfileId() {
        Persona persona = new Persona("persona-1");
        PersonaWithSessions personaWithSessions =
                new PersonaWithSessions(persona, Collections.singletonList(
                        new PersonaSession("persona-sess", persona, new Date())));

        when(profileService.loadPersonaWithSessions("persona-1")).thenReturn(personaWithSessions);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, "some-other-profile", "persona-1",
                false, false, request, response, new Date());

        assertEquals("persona-1", ctx.getProfile().getItemId());
        verify(profileService, never()).load("some-other-profile");
    }

    /**
     * An unknown persona must not blow up the request: the persona is simply not applied and the
     * normal cookie binding takes over, so a stale persona id degrades to ordinary tracking.
     */
    @Test
    public void persona_unknownId_fallsBackToNormalCookieBinding() {
        Profile cookieProfile = new Profile("cookie-profile");
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadPersonaWithSessions("missing-persona")).thenReturn(null);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, null, "missing-persona",
                false, false, request, response, new Date());

        assertEquals("cookie-profile", ctx.getProfile().getItemId());
    }

    // ---------------------------------------------------------------------------------------
    // invalidateProfile. Untested at IT level, and it sits inside the same block the security
    // changes rewrote, so pin it: it must still hand the visitor a brand new profile rather than
    // reusing the cookie one.
    // ---------------------------------------------------------------------------------------

    /** invalidateProfile discards the cookie profile and issues a fresh one. */
    @Test
    public void invalidateProfile_issuesANewProfileInsteadOfTheCookieOne() {
        Profile cookieProfile = new Profile("cookie-profile");
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        lenient().when(profileService.load("cookie-profile")).thenReturn(cookieProfile);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, null, null,
                true, false, request, response, new Date());

        assertNotNull(ctx.getProfile());
        assertFalse("cookie-profile".equals(ctx.getProfile().getItemId()),
                "invalidateProfile must not reuse the cookie profile");
    }

    /** invalidateProfile is honoured for a trusted caller too, not silently swallowed by the trust path. */
    @Test
    public void invalidateProfile_alsoAppliesForTrustedCallers() {
        trustCallerAsThirdPartyServer();
        Profile cookieProfile = new Profile("cookie-profile");
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        lenient().when(profileService.load("cookie-profile")).thenReturn(cookieProfile);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", null, null, null,
                true, false, request, response, new Date());

        assertNotNull(ctx.getProfile());
        assertFalse("cookie-profile".equals(ctx.getProfile().getItemId()));
    }

    /**
     * invalidateProfile together with a session the cookie owns: the session's profile wins and the
     * visitor gets their old profile back, so the invalidation does not take effect.
     * <p>
     * Pre-existing behaviour, pinned rather than changed - the session-adoption branch runs after the
     * new profile is minted and overwrites it. It is also the only route by which an untrusted caller
     * reaches {@code cookieOwnsSession == true}, so without this test that condition looks dead and
     * would be an easy thing to "simplify" away. Callers that mean to start over must invalidate the
     * session too.
     */
    @Test
    public void invalidateProfile_withOwnedSession_isUndoneBySessionAdoption() {
        Profile cookieProfile = new Profile("cookie-profile");
        Session session = new Session("own-sess", cookieProfile, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie(COOKIE_NAME, "cookie-profile")});
        when(profileService.load("cookie-profile")).thenReturn(cookieProfile);
        when(profileService.loadSession("own-sess")).thenReturn(session);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "own-sess", null, null,
                true, false, request, response, new Date());

        assertFalse(ctx.isSessionRefused(), "the caller's own session must not be refused");
        assertEquals("cookie-profile", ctx.getProfile().getItemId(),
                "the session it owns hands the visitor its previous profile back");
    }

    /**
     * A trusted server-side integration has no browser and therefore no profile cookie, so an
     * explicit body profileId is the only way it can name the profile it means. Before the fix the
     * override only counted when a cookie was also present, so this request had its profile silently
     * replaced by the session's owner - the opposite of the documented behaviour for trusted callers.
     */
    @Test
    public void trustedCaller_explicitBodyProfileId_survivesWithoutACookie() {
        trustCallerAsThirdPartyServer();
        Profile intended = new Profile("intended-profile");
        Profile sessionOwner = new Profile("session-owner");
        Session session = new Session("sess-1", sessionOwner, new Date(), "systemscope");

        when(request.getCookies()).thenReturn(null);
        when(profileService.load("intended-profile")).thenReturn(intended);
        when(profileService.loadSession("sess-1")).thenReturn(session);

        EventsRequestContext ctx = restServiceUtils.initEventsRequest(
                "systemscope", "sess-1", "intended-profile", null,
                false, false, request, response, new Date());

        assertEquals("intended-profile", ctx.getProfile().getItemId(),
                "a trusted caller's explicit profileId must not be overridden by the session owner");
        verify(profileService, never()).load("session-owner");
    }

    /** A profile carrying the anonymous marker, as {@code PrivacyService#getAnonymousProfile} builds it. */
    private static Profile anonymous() {
        Profile anonymousProfile = new Profile();
        anonymousProfile.getSystemProperties().put("isAnonymousProfile", true);
        return anonymousProfile;
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    // JUnit 4 takes the message first. These overloads keep the assertions in the order of the
    // master test, with the message last.
    private static void assertEquals(Object expected, Object actual) {
        org.junit.Assert.assertEquals(expected, actual);
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        org.junit.Assert.assertEquals(message, expected, actual);
    }

    private static void assertTrue(boolean condition) {
        org.junit.Assert.assertTrue(condition);
    }

    private static void assertTrue(boolean condition, String message) {
        org.junit.Assert.assertTrue(message, condition);
    }

    private static void assertFalse(boolean condition) {
        org.junit.Assert.assertFalse(condition);
    }

    private static void assertFalse(boolean condition, String message) {
        org.junit.Assert.assertFalse(message, condition);
    }

    private static void assertNull(Object object) {
        org.junit.Assert.assertNull(object);
    }

    private static void assertNull(Object object, String message) {
        org.junit.Assert.assertNull(message, object);
    }

    private static void assertNotNull(Object object) {
        org.junit.Assert.assertNotNull(object);
    }

    private static void assertNotNull(Object object, String message) {
        org.junit.Assert.assertNotNull(message, object);
    }
}
