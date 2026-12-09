package com.contentgrid.gateway.security.oidc;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.NonNull;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.oidc.authentication.ReactiveOidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.converter.ClaimTypeConverter;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * Creates OIDC ID token decoders that accept a configurable allowlist of asymmetric JWS algorithms.
 * <p>
 * Spring Security's {@link ReactiveOidcIdTokenDecoderFactory} only supports a single algorithm per client registration
 * (default {@code RS256}), which makes it impossible to migrate an IdP from {@code RS256} to {@code PS256} without
 * downtime. This factory mirrors its behavior (keys from the provider's JWK Set URI, default JWT validators plus
 * {@link OidcIdTokenValidator}, default OIDC claim type conversion), but verifies the signature with any algorithm in
 * the allowlist. MAC algorithms (signing with the client secret) are intentionally not supported.
 */
public class OidcIdTokenDecoderFactory implements ReactiveJwtDecoderFactory<ClientRegistration> {

    private static final String MISSING_SIGNATURE_VERIFIER_ERROR_CODE = "missing_signature_verifier";

    private static final ClaimTypeConverter DEFAULT_CLAIM_TYPE_CONVERTER = new ClaimTypeConverter(
            ReactiveOidcIdTokenDecoderFactory.createDefaultClaimTypeConverters());

    private final Set<SignatureAlgorithm> jwsAlgorithms;

    private final Map<String, ReactiveJwtDecoder> jwtDecoders = new ConcurrentHashMap<>();

    public OidcIdTokenDecoderFactory(@NonNull Set<SignatureAlgorithm> jwsAlgorithms) {
        Assert.notEmpty(jwsAlgorithms, "jwsAlgorithms cannot be empty");
        this.jwsAlgorithms = Set.copyOf(jwsAlgorithms);
    }

    @Override
    public ReactiveJwtDecoder createDecoder(@NonNull ClientRegistration clientRegistration) {
        return this.jwtDecoders.computeIfAbsent(clientRegistration.getRegistrationId(),
                registrationId -> buildDecoder(clientRegistration));
    }

    private ReactiveJwtDecoder buildDecoder(ClientRegistration clientRegistration) {
        var jwkSetUri = clientRegistration.getProviderDetails().getJwkSetUri();
        if (!StringUtils.hasText(jwkSetUri)) {
            var error = new OAuth2Error(MISSING_SIGNATURE_VERIFIER_ERROR_CODE,
                    "Failed to find a Signature Verifier for Client Registration: '"
                            + clientRegistration.getRegistrationId()
                            + "'. Check to ensure you have configured the JwkSet URI.",
                    null);
            throw new OAuth2AuthenticationException(error, error.toString());
        }

        var decoder = NimbusReactiveJwtDecoder.withJwkSetUri(jwkSetUri)
                .jwsAlgorithms(algorithms -> algorithms.addAll(this.jwsAlgorithms))
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(
                List.of(new OidcIdTokenValidator(clientRegistration))));
        decoder.setClaimSetConverter(DEFAULT_CLAIM_TYPE_CONVERTER);
        return decoder;
    }
}
