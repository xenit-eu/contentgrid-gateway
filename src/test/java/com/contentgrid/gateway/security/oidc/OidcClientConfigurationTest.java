package com.contentgrid.gateway.security.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.when;

import com.contentgrid.configuration.api.fragments.ComposedConfigurationRepository;
import com.contentgrid.configuration.api.fragments.ConfigurationFragment;
import com.contentgrid.configuration.applications.ApplicationConfiguration;
import com.contentgrid.configuration.applications.ApplicationId;
import com.contentgrid.gateway.test.assertj.MonoAssert;
import lombok.NonNull;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.ResolvableType;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

class OidcClientConfigurationTest {

    @Nested
    @SpringBootTest(properties = "contentgrid.gateway.runtime-platform.enabled=true")
    class RuntimePlatformOAuth2ClientConfiguration {

        @Autowired
        ComposedConfigurationRepository<String, ApplicationId, ApplicationConfiguration> appConfigRepository;

        @Autowired
        ReactiveClientRegistrationRepository clientRegistrationRepository;

        @Autowired
        ReactiveClientRegistrationIdResolver clientIdResolver;

        @MockitoBean
        ReactiveClientRegistrationResolver clientResolver;


        @Test
        void testClientRegistrationCycle() {
            var appId = ApplicationId.random();
            var clientId = clientIdResolver.resolveRegistrationId(appId);

            // when asked to build a client-registration given app-config, return a stubbed client-registration
            when(clientResolver.buildClientRegistration(argThat(config -> config.getCompositionKey().equals(appId))))
                    .thenReturn(clientId.map(OidcClientConfigurationTest::createClientRegistration));

            // lookup client-registration by registration-id, expect empty result
            var clientNotFound = clientId.flatMap(clientRegistrationRepository::findByRegistrationId);
            MonoAssert.assertThat(clientNotFound).isEmptyMono();

            // update the config-repo, subscribed client-registration-service should get reactor update-events
            appConfigRepository.register(new ConfigurationFragment<>(
                    "config",
                    appId,
                    ApplicationConfiguration.builder()
                            .routingDomain("my.domain.Test")
                            .build()
            ));

            // now the config-repo has sent update-event to subscribers, client-registration-repo should return client
            var clientFound = clientId.flatMap(clientRegistrationRepository::findByRegistrationId);
            MonoAssert.assertThat(clientFound).hasValue();

            // remove the config, triggering a remove-event to the client-registration subscriber
            appConfigRepository.revoke("config");
            var clientGone = clientId.flatMap(clientRegistrationRepository::findByRegistrationId);
            MonoAssert.assertThat(clientGone).isEmptyMono();
        }

    }

    @NonNull
    private static ClientRegistration createClientRegistration(String registrationId) {
        return ClientRegistration.withRegistrationId(registrationId)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .clientId("client-id")
                .redirectUri("{baseUrl}/{action}/oauth2/code/{registrationId}")
                .authorizationUri("https://auth.contentgrid.com/realms/name/protocol/openid-connect/auth")
                .tokenUri("https://auth.contentgrid.com/realms/name/protocol/openid-connect/token")
                .build();
    }

    @Nested
    class JwsAlgorithms {

        private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
                .withUserConfiguration(OidcClientConfiguration.class);

        private static final ResolvableType FACTORY_TYPE = ResolvableType.forClassWithGenerics(
                ReactiveJwtDecoderFactory.class, ClientRegistration.class);

        @Test
        void defaultAllowsPs256AndRs256() {
            contextRunner.run(context -> {
                assertThat(context.getBeanProvider(FACTORY_TYPE).getIfAvailable())
                        .isInstanceOf(OidcIdTokenDecoderFactory.class);
                assertThat(context.getBean(OidcIdTokenProperties.class).getJwsAlgorithms())
                        .containsExactly(SignatureAlgorithm.PS256, SignatureAlgorithm.RS256);
            });
        }

        @Test
        void allowlistIsConfigurable() {
            contextRunner.withPropertyValues("contentgrid.gateway.oidc.id-token.jws-algorithms=PS256")
                    .run(context -> assertThat(context.getBean(OidcIdTokenProperties.class).getJwsAlgorithms())
                            .containsExactly(SignatureAlgorithm.PS256));
        }

        @Test
        void unknownAlgorithm_failsStartup() {
            contextRunner.withPropertyValues("contentgrid.gateway.oidc.id-token.jws-algorithms=none")
                    .run(context -> assertThat(context).hasFailed());
        }
    }
}