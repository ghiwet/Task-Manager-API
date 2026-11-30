package com.example.taskmanager.security;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the committed Keycloak realm against account takeover by identity linking (threat #37). The
 * realm has no identity providers today; if one is added, it must not trust the provider's email
 * and no login flow may link a federated identity to an existing account automatically.
 */
class KeycloakRealmExportTest {

    private static final JsonNode REALM = new JsonMapper()
            .readTree(Path.of("keycloak/realm-export.json").toFile())
            .get(0);

    @Test
    void identityProvidersDoNotTrustUnverifiedEmail() {
        for (JsonNode idp : REALM.path("identityProviders")) {
            assertThat(idp.path("trustEmail").asBoolean(false))
                    .as("identity provider '%s' must not trust its email", idp.path("alias").asString())
                    .isFalse();
        }
    }

    @Test
    void noFlowAutoLinksFederatedIdentities() {
        for (JsonNode flow : REALM.path("authenticationFlows")) {
            for (JsonNode execution : flow.path("authenticationExecutions")) {
                assertThat(execution.path("authenticator").asString(""))
                        .as("flow '%s' must not auto-link accounts", flow.path("alias").asString())
                        .isNotEqualTo("idp-auto-link");
            }
        }
    }
}
