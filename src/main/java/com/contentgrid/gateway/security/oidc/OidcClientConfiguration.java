package com.contentgrid.gateway.security.oidc;

import com.contentgrid.gateway.security.refresh.AuthenticationRefresher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.oauth2.client.autoconfigure.ConditionalOnOAuth2ClientRegistrationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.web.server.ServerHttpSecurity.OAuth2LoginSpec;
import org.springframework.security.core.authority.mapping.GrantedAuthoritiesMapper;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.ReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;


@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OidcIdTokenProperties.class)
class OidcClientConfiguration {

    /**
     * Picked up by {@code ServerHttpSecurity.oauth2Login()} to verify ID tokens on login, and used by
     * {@link OidcIdTokenAuthenticationRefresher} to verify refreshed ID tokens.
     */
    @Bean
    ReactiveJwtDecoderFactory<ClientRegistration> oidcIdTokenDecoderFactory(OidcIdTokenProperties properties) {
        return new OidcIdTokenDecoderFactory(properties.getJwsAlgorithms());
    }

    @Bean
    AuthenticationRefresher oidcIdTokenAuthenticationRefresher(
            @Autowired(required = false) ServerOAuth2AuthorizedClientRepository authorizedClientRepository,
            ObjectProvider<ReactiveOAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest>> accessTokenResponseClient,
            ObjectProvider<ReactiveOAuth2UserService<OidcUserRequest, OidcUser>> userService,
            ObjectProvider<GrantedAuthoritiesMapper> grantedAuthoritiesMapper,
            ReactiveJwtDecoderFactory<ClientRegistration> oidcIdTokenDecoderFactory
    ) {
        if(authorizedClientRepository == null) {
            return null;
        }
        var tokenRefresher = new OidcIdTokenAuthenticationRefresher(
                authorizedClientRepository,
                accessTokenResponseClient.getIfAvailable(WebClientReactiveRefreshTokenTokenResponseClient::new),
                userService.getIfAvailable(OidcReactiveOAuth2UserService::new)
        );
        tokenRefresher.setJwtDecoderFactory(oidcIdTokenDecoderFactory);
        grantedAuthoritiesMapper.ifAvailable(tokenRefresher::setAuthoritiesMapper);
        return tokenRefresher;
    }

    @Bean
    @ConditionalOnOAuth2ClientRegistrationProperties
    Customizer<OAuth2LoginSpec> staticOAuth2Login() {
        return oAuth2LoginSpec -> {
            // no-op is fine, this will load defaults
        };
    }


}
