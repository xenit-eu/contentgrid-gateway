package com.contentgrid.gateway.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockOAuth2Login;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import com.contentgrid.gateway.GatewayApplication;
import com.contentgrid.gateway.runtime.session.PartitionedWebSessionManagerTest.TestController;
import static com.contentgrid.gateway.test.util.SessionCookieAssertions.SESSION_COOKIE_NAME;
import static com.contentgrid.gateway.test.util.SessionCookieAssertions.assertOnlyHardenedSessionCookie;

import com.contentgrid.gateway.test.util.LoggingExchangeFilterFunction;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpCookie;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.WebSession;

@Slf4j
@SpringBootTest(
        classes = GatewayApplication.class,
        properties = {
                "contentgrid.gateway.runtime-platform.enabled=true"
        })
@Import(TestController.class)
class PartitionedWebSessionManagerTest {


    @Controller
    static class TestController {

        @GetMapping("/test")
        @ResponseBody
        Map<String, String> test(WebSession session, @RequestHeader("WebTestClient-Request-Id") String requestId) {

            var previousRequestId = Objects.toString(session.getAttribute("requestId"));

            // store current requestId in the session
            session.getAttributes().put("requestId", requestId);

            return Map.of("previous-request-id", previousRequestId);
        }
    }

    @Autowired
    ApplicationContext context;

    private WebTestClient client;

    @BeforeEach
    public void setup() {
        this.client = WebTestClient
                .bindToApplicationContext(this.context)
                .apply(springSecurity())
                .configureClient()
                .filter(new LoggingExchangeFilterFunction(log::info))
                .responseTimeout(Duration.ofHours(1))
                .build();
    }

    @Test
    void sessionCookie_attributes() {
        var cookies = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://app.userapps.contentgrid.cloud/test")
                .exchange()
                .expectStatus().isOk()
                .returnResult(Void.class).getResponseCookies();

        // __Host-Http- prefix, Secure, HttpOnly, Path=/, no Domain, SameSite=Lax, no Max-Age; and no other cookies
        assertOnlyHardenedSessionCookie(cookies);
    }

    @Test
    void sessionCookie_attributes_plainHttp() {
        // Secure must not depend on the scheme the gateway sees (e.g. missing X-Forwarded-Proto behind a proxy)
        var cookies = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("http://app.userapps.contentgrid.cloud/test")
                .exchange()
                .expectStatus().isOk()
                .returnResult(Void.class).getResponseCookies();

        assertOnlyHardenedSessionCookie(cookies);
    }

    @Test
    void logout_invalidatesSession_andDeletesSessionCookie() {
        var sessionCookie = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://app.userapps.contentgrid.cloud/test")
                .exchange()
                .expectStatus().isOk()
                .returnResult(Void.class).getResponseCookies().getFirst(SESSION_COOKIE_NAME);
        assertThat(sessionCookie).isNotNull();

        // A logout overwrites the session cookie
        var logoutCookies = client
                .mutateWith(mockOAuth2Login())
                .post()
                .uri("https://app.userapps.contentgrid.cloud/logout")
                .cookie(SESSION_COOKIE_NAME, sessionCookie.getValue())
                .exchange()
                .expectStatus().is3xxRedirection()
                .returnResult(Void.class).getResponseCookies();

        var logoutSessionCookie = assertOnlyHardenedSessionCookie(logoutCookies);
        assertThat(logoutSessionCookie.getValue()).isNotEqualTo(sessionCookie.getValue());

        // the server-side session is gone: re-using the old session id yields a new, empty session
        var newSessionCookie = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://app.userapps.contentgrid.cloud/test")
                .cookie(SESSION_COOKIE_NAME, sessionCookie.getValue())
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.previous-request-id").isEqualTo("null")
                .returnResult().getResponseCookies().getFirst(SESSION_COOKIE_NAME);
        assertThat(newSessionCookie)
                .isNotNull()
                .extracting(HttpCookie::getValue).isNotEqualTo(sessionCookie.getValue());
    }

    @Test
    void sessionCookie_resumingSession() {

        var sessionCookie = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://app.userapps.contentgrid.cloud/test")
                .exchange()
                .expectStatus().isOk()
                .expectCookie().exists(SESSION_COOKIE_NAME)
                .expectBody().jsonPath("$.previous-request-id").isEqualTo("null")
                .returnResult().getResponseCookies().getFirst(SESSION_COOKIE_NAME);

        assertThat(sessionCookie).isNotNull();

        // request including the session cookie to the same domain
        // should NOT rotate session id
        client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://app.userapps.contentgrid.cloud/test")
                .cookie(SESSION_COOKIE_NAME, sessionCookie.getValue())
                .exchange()
                .expectStatus().isOk()
                .expectHeader().doesNotExist("Set-Cookie")
                .expectBody().jsonPath("$.previous-request-id").isEqualTo("1");
    }


    @Test
    void sessionCookie_differentDomains() {
        var sessionCookie = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://app.userapps.contentgrid.cloud/test")
                .exchange()
                .expectStatus().isOk()
                .expectCookie().exists(SESSION_COOKIE_NAME)
                .returnResult(Void.class).getResponseCookies().getFirst(SESSION_COOKIE_NAME);

        assertThat(sessionCookie).isNotNull();

        // trying to re-use the session cookie for a different hostname
        var otherSessionCookie = client
                .mutateWith(mockOAuth2Login())
                .get()
                .uri("https://other.userapps.contentgrid.cloud/test")
                .cookie(SESSION_COOKIE_NAME, sessionCookie.getValue())
                .exchange()
                .expectStatus().isOk()
                .expectCookie().exists(SESSION_COOKIE_NAME)
                .expectBody().jsonPath("$.previous-request-id").isEqualTo("null")
                .returnResult()
                .getResponseCookies().getFirst(SESSION_COOKIE_NAME);

        // assert we got a new session id
        assertThat(otherSessionCookie)
                .isNotNull()
                .extracting(HttpCookie::getValue).isNotEqualTo(sessionCookie.getValue());
    }
}