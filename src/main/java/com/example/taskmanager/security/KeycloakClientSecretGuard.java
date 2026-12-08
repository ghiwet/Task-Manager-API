package com.example.taskmanager.security;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Fails startup when the Keycloak client secret is missing. It's never in the jar (threat #18), and Boot's
 * binder leaves an unresolvable placeholder as literal text, so without this a missing
 * KEYCLOAK_CLIENT_SECRET would start the app with the secret "${KEYCLOAK_CLIENT_SECRET}" and browser login
 * would fail later with invalid_client and no clear cause.
 */
@Component
public class KeycloakClientSecretGuard implements InitializingBean {

    static final String PROPERTY = "spring.security.oauth2.client.registration.keycloak.client-secret";

    private final Environment environment;

    public KeycloakClientSecretGuard(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        check(environment);
    }

    static void check(Environment environment) {
        String secret;
        try {
            secret = environment.getProperty(PROPERTY);
        } catch (IllegalArgumentException unresolved) {
            secret = null;
        }
        if (secret == null || secret.isBlank() || secret.contains("${")) {
            throw new IllegalStateException(PROPERTY + " is not set: supply KEYCLOAK_CLIENT_SECRET (dev: "
                    + "config/application.properties; Helm: secrets.keycloakClientSecret)");
        }
    }
}
