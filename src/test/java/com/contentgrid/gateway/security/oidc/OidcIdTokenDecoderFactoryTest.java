package com.contentgrid.gateway.security.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Set;
import java.util.function.UnaryOperator;
import lombok.SneakyThrows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtException;

class OidcIdTokenDecoderFactoryTest {

    private static final WireMockServer wireMockServer = new WireMockServer(new WireMockConfiguration().dynamicPort());

    private static final String CLIENT_ID = "my-client";

    private static RSAKey idpKey;
    private static RSAKey attackerKey;

    @BeforeAll
    @SneakyThrows
    static void setup() {
        // Key without a pinned 'alg', so the decoder's algorithm allowlist is what decides which algorithms are accepted
        idpKey = new RSAKeyGenerator(2048).keyID("idp-key").generate();
        attackerKey = new RSAKeyGenerator(2048).keyID("idp-key").generate();

        wireMockServer.start();
        wireMockServer.stubFor(WireMock.get("/realm/certs")
                .willReturn(WireMock.okJson(new JWKSet(idpKey.toPublicJWK()).toString())));
    }

    @AfterAll
    static void shutdown() {
        wireMockServer.stop();
    }

    private static String issuer() {
        return wireMockServer.url("realm");
    }

    private static ClientRegistration clientRegistration(String registrationId) {
        return ClientRegistration.withRegistrationId(registrationId)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .clientId(CLIENT_ID)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri(issuer() + "/auth")
                .tokenUri(issuer() + "/token")
                .issuerUri(issuer())
                .jwkSetUri(issuer() + "/certs")
                .build();
    }

    private static JWTClaimsSet validClaims() {
        var now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(issuer())
                .subject("user-123")
                .audience(CLIENT_ID)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(5, ChronoUnit.MINUTES)))
                .build();
    }

    @SneakyThrows
    private static String sign(JWSAlgorithm algorithm, RSAKey key, JWTClaimsSet claims) {
        var jwt = new SignedJWT(new JWSHeader.Builder(algorithm).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build(),
                claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private static String sign(JWSAlgorithm algorithm) {
        return sign(algorithm, idpKey, validClaims());
    }

    private static String signWithClaims(UnaryOperator<JWTClaimsSet.Builder> customizer) {
        return sign(JWSAlgorithm.PS256, idpKey, customizer.apply(new JWTClaimsSet.Builder(validClaims())).build());
    }

    @Nested
    class DefaultAllowlist {

        private final OidcIdTokenDecoderFactory factory = new OidcIdTokenDecoderFactory(
                new OidcIdTokenProperties().getJwsAlgorithms());

        private void assertAccepted(String token) {
            var jwt = factory.createDecoder(clientRegistration("default")).decode(token).block();
            assertThat(jwt).isNotNull();
            assertThat(jwt.getSubject()).isEqualTo("user-123");
            // OIDC claim type conversion is applied (iss as URL string, aud as list, exp as Instant)
            assertThat(jwt.getAudience()).containsExactly(CLIENT_ID);
            assertThat(jwt.getExpiresAt()).isNotNull();
        }

        private void assertRejected(String token) {
            var decoder = factory.createDecoder(clientRegistration("default"));
            assertThatThrownBy(() -> decoder.decode(token).block()).isInstanceOf(JwtException.class);
        }

        @Test
        void ps256_accepted() {
            assertAccepted(sign(JWSAlgorithm.PS256));
        }

        @Test
        void rs256_accepted() {
            assertAccepted(sign(JWSAlgorithm.RS256));
        }

        @Test
        void algorithmNotOnAllowlist_rejected() {
            assertRejected(sign(JWSAlgorithm.RS512));
            assertRejected(sign(JWSAlgorithm.PS512));
        }

        @Test
        void algNone_rejected() {
            assertRejected(new PlainJWT(validClaims()).serialize());
        }

        @Test
        @SneakyThrows
        void hmacWithPublicKeyAsSecret_rejected() {
            var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(idpKey.getKeyID()).build(),
                    validClaims());
            jwt.sign(new MACSigner(idpKey.toPublicKey().getEncoded()));
            assertRejected(jwt.serialize());
        }

        @Test
        void signedByAttackerKeyWithSameKid_rejected() {
            assertRejected(sign(JWSAlgorithm.PS256, attackerKey, validClaims()));
        }

        @Test
        void tamperedPayload_rejected() {
            var parts = sign(JWSAlgorithm.PS256).split("\\.");
            var otherPayload = signWithClaims(builder -> builder.subject("admin")).split("\\.")[1];
            assertRejected(parts[0] + "." + otherPayload + "." + parts[2]);
        }

        @Test
        void strippedSignature_rejected() {
            var parts = sign(JWSAlgorithm.PS256).split("\\.");
            assertRejected(parts[0] + "." + parts[1] + ".");
        }

        @Test
        void wrongIssuer_rejected() {
            assertRejected(signWithClaims(builder -> builder.issuer("https://evil.example")));
        }

        @Test
        void wrongAudience_rejected() {
            assertRejected(signWithClaims(builder -> builder.audience("other-client")));
        }

        @Test
        void expired_rejected() {
            var past = Instant.now().minus(1, ChronoUnit.HOURS);
            assertRejected(signWithClaims(builder -> builder
                    .issueTime(Date.from(past.minus(5, ChronoUnit.MINUTES)))
                    .expirationTime(Date.from(past))));
        }

        @Test
        void missingExpiration_rejected() {
            assertRejected(signWithClaims(builder -> builder.expirationTime(null)));
        }

        @Test
        void malformed_rejected() {
            assertRejected("not-a-jwt");
            assertRejected("a.b.c.d");
        }
    }

    @Nested
    class Ps256Only {

        private final OidcIdTokenDecoderFactory factory = new OidcIdTokenDecoderFactory(Set.of(SignatureAlgorithm.PS256));

        @Test
        void ps256_accepted() {
            var decoder = factory.createDecoder(clientRegistration("ps256"));
            assertThat(decoder.decode(sign(JWSAlgorithm.PS256)).block()).isNotNull();
        }

        @Test
        void rs256_rejected() {
            var decoder = factory.createDecoder(clientRegistration("ps256"));
            var token = sign(JWSAlgorithm.RS256);
            assertThatThrownBy(() -> decoder.decode(token).block()).isInstanceOf(JwtException.class);
        }
    }

    @Test
    void emptyAllowlist_notAllowed() {
        assertThatThrownBy(() -> new OidcIdTokenDecoderFactory(Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingJwkSetUri_throws() {
        var registration = ClientRegistration.withClientRegistration(clientRegistration("no-jwks"))
                .jwkSetUri(null)
                .build();
        var factory = new OidcIdTokenDecoderFactory(Set.of(SignatureAlgorithm.PS256));

        assertThatThrownBy(() -> factory.createDecoder(registration))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .hasMessageContaining("missing_signature_verifier");
    }

    @Test
    void decoderIsCachedPerRegistration() {
        var factory = new OidcIdTokenDecoderFactory(Set.of(SignatureAlgorithm.PS256));
        assertThat(factory.createDecoder(clientRegistration("a")))
                .isSameAs(factory.createDecoder(clientRegistration("a")))
                .isNotSameAs(factory.createDecoder(clientRegistration("b")));
    }
}
