package com.contentgrid.gateway.security.oidc;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;

@Data
@ConfigurationProperties("contentgrid.gateway.oidc.id-token")
public class OidcIdTokenProperties {

    /**
     * JWS algorithms accepted for the signature of OIDC ID tokens.
     * <p>
     * PS256 is preferred. RS256 is only allowed for compatibility with IdPs (realms) that still sign with RS256, and
     * while migrating an IdP from RS256 to PS256. Remove RS256 once all IdPs sign with PS256.
     */
    private Set<SignatureAlgorithm> jwsAlgorithms = new LinkedHashSet<>(
            List.of(SignatureAlgorithm.PS256, SignatureAlgorithm.RS256));
}
