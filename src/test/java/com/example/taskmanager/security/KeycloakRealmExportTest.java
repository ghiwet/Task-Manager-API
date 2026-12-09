package com.example.taskmanager.security;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Guards the committed Keycloak realm (imported by compose and Terraform).
 * <ul>
 *   <li>Threat #37: the realm has no identity providers today; if one is added, it must not trust the
 *       provider's email and no login flow may link a federated identity to an existing account
 *       automatically.</li>
 *   <li>Threat #7: every redirect, post-logout redirect and web origin is exact. Keycloak treats a
 *       trailing {@code *} as a prefix match, so {@code http://localhost:5173/*} would deliver codes to
 *       any page on that origin (an open redirect or injected page there could take them), and a web
 *       origin {@code *} lets any site read token responses. Public clients must use the code flow with
 *       PKCE S256 only: no implicit flow, password grant or service account.</li>
 *   <li>Threat #6: the API trusts the token's {@code tenant_id} and {@code preferred_username}, so a user who
 *       could edit either in the account console could hop tenants or take over another user's tasks. Only
 *       admins may edit {@code tenant_id}, unmanaged attributes can't be user-edited, and usernames can't be
 *       changed.</li>
 *   <li>Threat #4: the SPA keeps tokens in memory; access tokens live 5 minutes at most and each refresh
 *       token works once (rotation), so a token lifted from the page is short-lived and a replayed refresh
 *       token is refused.</li>
 * </ul>
 */
class KeycloakRealmExportTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final JsonNode REALM = JSON
            .readTree(Path.of("keycloak/realm-export.json").toFile())
            .get(0);

    @Test
    void usersCannotEditTheirTenantOrUsername() {
        JsonNode profile = userProfile();
        JsonNode tenant = attribute(profile, "tenant_id");
        assertThat(tenant).as("tenant_id is a managed user-profile attribute").isNotNull();
        assertThat(values(tenant.path("permissions").path("edit"))).as("who may edit tenant_id").containsExactly("admin");
        assertThat(values(tenant.path("permissions").path("view"))).as("who may view tenant_id").containsExactly("admin");
        // ENABLED would let users edit any attribute the profile doesn't declare (ADMIN_EDIT/ADMIN_VIEW don't).
        assertThat(profile.path("unmanagedAttributePolicy").asString("")).as("unmanaged attribute policy").isNotEqualTo("ENABLED");
        // preferred_username identifies a task's owner: users may not rename themselves, register (choosing a
        // name a deleted user had), or turn their editable email into their username.
        assertThat(REALM.path("editUsernameAllowed").asBoolean(false)).as("users may rename themselves").isFalse();
        assertThat(REALM.path("registrationAllowed").asBoolean(false)).as("self-registration").isFalse();
        assertThat(REALM.path("registrationEmailAsUsername").asBoolean(false)).as("email as username").isFalse();
    }

    // Threat #18: the realm is in git and imported by compose and kind, so it holds no client secret or
    // password, only ${ENV} placeholders the import fills in (compose: dev values; kind: tfvars).
    @Test
    void realmHoldsNoClientSecretsOrPasswords() {
        List<String> values = new ArrayList<>();
        for (JsonNode client : REALM.path("clients")) {
            if (client.has("secret")) {
                values.add(client.path("clientId").asString() + " secret=" + client.path("secret").asString());
            }
        }
        for (JsonNode user : REALM.path("users")) {
            for (JsonNode credential : user.path("credentials")) {
                values.add(user.path("username").asString() + " " + credential.path("type").asString() + "="
                        + credential.path("value").asString());
            }
        }
        assertThat(values).as("client secrets and credentials").isNotEmpty()
                .allMatch(v -> v.matches(".*=\\$\\{[A-Z0-9_]+}"), "an ${ENV} placeholder with no default");
    }

    // An unset variable would import the literal "${...}" as the secret, so both deployments supply every one.
    @Test
    @SuppressWarnings("unchecked")
    void composeAndKindSupplyEveryRealmPlaceholder() throws Exception {
        Set<String> placeholders = new HashSet<>();
        Matcher m = Pattern.compile("\\$\\{([A-Z0-9_]+)}").matcher(Files.readString(Path.of("keycloak/realm-export.json")));
        while (m.find()) {
            placeholders.add(m.group(1));
        }
        assertThat(placeholders).as("realm placeholders").contains("REALM_SPRINGBOOT_APP_SECRET")
                .as("not Keycloak's own KC_* config namespace").noneMatch(p -> p.startsWith("KC_"));

        Map<String, Object> compose = new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
        Map<String, Object> keycloak = (Map<String, Object>) ((Map<String, Object>) compose.get("services")).get("keycloak");
        assertThat(((Map<String, Object>) keycloak.get("environment")).keySet()).as("compose keycloak env").containsAll(placeholders);

        // kind: the keycloak-admin Secret supplies each (its keys become Keycloak's env; AdminAccessTest).
        String tf = Files.readString(Path.of("terraform/modules/backing-services/main.tf"));
        for (String placeholder : placeholders) {
            assertThat(tf).as("kind keycloak Secret data").containsPattern("(?m)^\\s*" + placeholder + "\\s*=\\s*var\\.");
        }
    }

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

    @Test
    void redirectUrisAndWebOriginsAreExact() {
        List<String> checked = new ArrayList<>();
        for (JsonNode client : REALM.path("clients")) {
            String id = client.path("clientId").asString();
            Set<String> webOrigins = new HashSet<>();
            for (JsonNode origin : client.path("webOrigins")) {
                // Same rule as the API's CORS origins; "+" (derive from redirect URIs) and "*" fail it.
                assertThatCode(() -> WebSecurityConfig.requireExactOrigin(origin.asString()))
                        .as("%s web origin", id).doesNotThrowAnyException();
                webOrigins.add(origin.asString());
            }
            for (String uri : redirectUris(client)) {
                checked.add(uri);
                assertThat(uri).as("%s redirect URI", id).doesNotContain("*").doesNotContain("#");
                URI parsed = URI.create(uri);
                assertThat(parsed.getRawQuery()).as("%s redirect URI %s", id, uri).isNull();
                assertThat(parsed.normalize().toString()).as("%s redirect URI %s has dot segments", id, uri).isEqualTo(uri);
                // Codes travel over TLS, or plain http only to a loopback host.
                String origin = parsed.getScheme() + "://" + parsed.getRawAuthority();
                assertThatCode(() -> WebSecurityConfig.requireExactOrigin(origin))
                        .as("%s redirect URI %s origin", id, uri).doesNotThrowAnyException();
                if (!webOrigins.isEmpty()) {
                    // A browser client's codes go back only to its own origin.
                    assertThat(webOrigins).as("%s redirect URI %s origin", id, uri).contains(origin);
                }
            }
        }
        assertThat(checked).as("the realm's clients were read").contains("http://localhost:5173/");
    }

    @Test
    void spaRedirectsOnlyToItsRoot() {
        // The SPA handles the callback at "/" (oidcConfig.ts); any other page there must not receive codes.
        JsonNode spa = client("taskmanager-spa");
        assertThat(redirectUris(spa)).allSatisfy(uri -> assertThat(URI.create(uri).getRawPath()).isEqualTo("/"));
    }

    @Test
    void publicClientsUseCodeFlowWithPkceOnly() {
        List<String> publicClients = new ArrayList<>();
        for (JsonNode client : REALM.path("clients")) {
            if (!client.path("publicClient").asBoolean(false)) {
                continue;
            }
            String id = client.path("clientId").asString();
            publicClients.add(id);
            assertThat(client.path("standardFlowEnabled").asBoolean(false)).as("%s code flow", id).isTrue();
            assertThat(client.path("attributes").path("pkce.code.challenge.method").asString(""))
                    .as("%s PKCE method", id).isEqualTo("S256");
            // Keycloak's defaults are false; spelled out so the export can't silently drift.
            assertThat(client.path("implicitFlowEnabled").asBoolean(true)).as("%s implicit flow", id).isFalse();
            assertThat(client.path("directAccessGrantsEnabled").asBoolean(true)).as("%s password grant", id).isFalse();
            assertThat(client.path("serviceAccountsEnabled").asBoolean(true)).as("%s service account", id).isFalse();
        }
        assertThat(publicClients).contains("taskmanager-spa");
    }

    @Test
    void bruteForceDetectionLocksAccountsTemporarily() {
        // Threat #1, the values docs/security-hardening.md states: temporary lockout (a permanent one lets anyone
        // lock a user out; a missing key is Keycloak's default, off), a failure count kept 12h so slow spraying
        // still adds up, and a wait for logins scripted faster than one a second.
        assertThat(REALM.path("bruteForceProtected").asBoolean(false)).as("brute-force detection").isTrue();
        assertThat(REALM.path("permanentLockout").asBoolean(false)).as("permanent lockout").isFalse();
        assertThat(REALM.path("failureFactor").asInt()).as("failures before lockout").isEqualTo(5);
        assertThat(REALM.path("waitIncrementSeconds").asInt()).as("first lockout seconds").isEqualTo(60);
        assertThat(REALM.path("maxFailureWaitSeconds").asInt()).as("longest lockout seconds").isEqualTo(900);
        assertThat(REALM.path("maxDeltaTimeSeconds").asInt()).as("failure count kept, seconds").isEqualTo(43_200);
        assertThat(REALM.path("quickLoginCheckMilliSeconds").asInt()).as("quick-login window ms").isEqualTo(1000);
        assertThat(REALM.path("minimumQuickLoginWaitSeconds").asInt()).as("quick-login wait seconds").isEqualTo(60);
    }

    @Test
    void tokensAreShortLivedAndRefreshTokensRotate() {
        assertThat(REALM.path("accessTokenLifespan").asInt(Integer.MAX_VALUE)).as("access token seconds").isBetween(1, 300);
        assertThat(REALM.path("revokeRefreshToken").asBoolean(false)).as("refresh token rotation").isTrue();
        assertThat(REALM.path("refreshTokenMaxReuse").asInt(-1)).as("refresh token reuse").isZero();
    }

    // The declarative user profile (Keycloak stores it as a JSON string in a component's config).
    private static JsonNode userProfile() {
        JsonNode components = REALM.path("components").path("org.keycloak.userprofile.UserProfileProvider");
        assertThat(components.size()).as("user profile component").isEqualTo(1);
        JsonNode config = components.get(0).path("config").path("kc.user.profile.config");
        assertThat(config.isArray() && !config.isEmpty()).as("kc.user.profile.config in the user profile component").isTrue();
        return JSON.readTree(config.get(0).asString());
    }

    private static JsonNode attribute(JsonNode profile, String name) {
        for (JsonNode attribute : profile.path("attributes")) {
            if (name.equals(attribute.path("name").asString())) {
                return attribute;
            }
        }
        return null;
    }

    private static List<String> values(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(v -> values.add(v.asString()));
        return values;
    }

    private static JsonNode client(String clientId) {
        for (JsonNode client : REALM.path("clients")) {
            if (clientId.equals(client.path("clientId").asString())) {
                return client;
            }
        }
        throw new AssertionError("no client " + clientId);
    }

    private static List<String> redirectUris(JsonNode client) {
        List<String> uris = new ArrayList<>();
        client.path("redirectUris").forEach(uri -> uris.add(uri.asString()));
        // Keycloak stores post-logout redirect URIs as one "##"-separated attribute.
        String postLogout = client.path("attributes").path("post.logout.redirect.uris").asString("");
        Arrays.stream(postLogout.split("##")).filter(uri -> !uri.isBlank()).forEach(uris::add);
        return uris;
    }
}
