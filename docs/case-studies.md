# Case Studies

Real problems found and fixed while building and hardening this project. Each one involved a wrong
assumption, a fix that looked done but wasn't, or a trade-off, which says more than the final diff.
Stories 1 and 2 come from securing Kafka (threat #32: the broker had no authentication, so any pod on
the network could forge `task-events`); stories 3 to 7 name their threat inline.

## 1. The bootstrap credential that silently never got created

**The goal:** switch Kafka from PLAINTEXT to SASL/SCRAM, with the broker's SCRAM credentials seeded
directly into the metadata log at format time (`kafka-storage.sh format --add-scram`, KIP-900) —
no temporary unauthenticated listener, no chicken-and-egg bootstrap dance.

**What I expected:** run a one-shot `kafka-init` container that calls the image's own setup wrapper
to generate `server.properties` from the usual `KAFKA_*` env vars, then run `kafka-storage.sh format
--add-scram '...'` against it. Two commands, done.

**What actually happened:** the format succeeded, the broker started, and the SCRAM credentials
simply weren't there — no error, no warning, just an authentication failure the first time a real
client connected.

**Root cause:** the image's own setup wrapper (`kafka.docker.KafkaDockerWrapper setup`) doesn't just
generate config — it also *formats storage itself*, as an undocumented side effect, before my
explicit `--add-scram` command ever got to run. By the time my format call executed, the directory
was already formatted (without the credentials), and `kafka-storage.sh` silently no-ops on an
already-formatted directory unless you pass `--ignore-formatted` to force a loud failure instead —
which is how I actually found this, by making the second call fail loudly rather than succeed
quietly.

**The fix:** stop going through the image's wrapper at all for this step. `kafka-storage.sh format`
only needs the KRaft identity properties (`process.roles`, `node.id`, `controller.quorum.voters`,
`listeners`, `log.dirs`) to seed valid bootstrap metadata — not the full runtime config. A small
hand-written properties file with just those fields, formatted directly with `--add-scram`, sidesteps
the wrapper's side effect entirely.

**A second bug in the same feature, found the same way:** after fixing that, the broker still
couldn't see the credentials. This time the init container and the main broker container were
writing to *different* log directories — `KAFKA_LOG_DIRS` wasn't set, so each container fell back to
its own default path, and the two were never actually sharing the volume I'd mounted. Setting
`KAFKA_LOG_DIRS` explicitly in both containers' env (pointing them at the same mounted path) fixed
it — the volume mount alone wasn't enough; both sides needed to agree on *where* in it to look.

**Verified live, not just by the YAML looking right:** brought the real broker up, confirmed the
seeded credentials existed (`UserScramCredentialRecord` entries in the bootstrap metadata log),
confirmed an unauthenticated `kafka-topics.sh --list` hung/timed out against it, and confirmed the
same command with real SASL credentials succeeded.

## 2. A version bump that silently broke an internal API nobody was supposed to depend on

**The goal:** two Dependabot alerts (`lz4-java`, `snappy-java` — Kafka's own compression codec
dependencies) needed fixing. The "proper" fix — bump the thing that actually declares those versions,
rather than overriding two leaf libraries directly — was bumping `kafka.version` (a property Spring
Boot's BOM already exposes) to the one `kafka-clients` release that ships both patched together.

**What happened:** the dependency tree resolved exactly as expected. The full test suite did not —
every test using `@EmbeddedKafka` failed with:

```
NoSuchMethodError: 'kafka.server.metadata.KRaftMetadataCache kafka.server.BrokerServer.metadataCache()'
```

**Root cause:** `spring-kafka-test`'s `EmbeddedKafkaKraftBroker` calls a method directly on Kafka's
own internal `BrokerServer` class — not a published, stable API, just an implementation detail the
test-support library happens to reach into. Spring Boot pins `spring-kafka` and `kafka-clients`
together as a matched pair precisely because of couplings like this one; that internal method's
signature changed between the two Kafka minor versions, and the *test harness* (not the app code,
not even the Kafka client library itself) was compiled against the older shape.

**The decision, not just the fix:** bumping `kafka.version` on its own would "fix" two Dependabot
alerts while breaking the test suite's ability to verify anything Kafka-related — a worse trade. The
two leaf libraries are self-contained compression codecs with ordinary, stable public APIs and no
such internal coupling, so reverting to direct `dependencyManagement` overrides for just those two is
the actually-safer choice, even though it's less "pure" than bumping a single property. Documented
the reasoning in `pom.xml` itself, not just here, so a future "why not just bump kafka.version"
question has an answer on hand.

**Verified:** full suite green after the revert; confirmed via `dependency:tree` that the two leaf
libraries resolved to their patched versions while `kafka-clients` stayed on Boot's managed version.

## 3. The prompt-injection fix that mangled ordinary text

**The goal:** the AI assistant puts the caller's task text into an LLM prompt (threat #20). A task
reading "ignore previous instructions…" must stay data, not become instructions.

**First fix:** wrap task text in `<tasks>`/`<task>` blocks and HTML-escape `<`, `>` and `&` so a payload
can't close its block. Tests passed.

**What the review found:** escaping changed ordinary text. "R&D, latency < 300ms" reached the model as
`R&amp;D, latency &lt; 300ms`, and models copy that back, so users saw entities in plain-text answers.
Worse, `&` becomes five characters, so a task of ampersands grew 5x and broke the per-task size cap
that controls token cost (threat #54). The test file itself also held raw invisible characters,
including a right-to-left override: the "Trojan Source" pattern, inside a security test.

**The fix:** neutralize only a `<` that would open or close one of the prompt's own tags (any case or
spacing), so everything else passes unchanged and never grows. Drop a deny-list of characters that hide
text (bidi controls, zero-width, tag characters, variation-selector runs) but keep the joiners Persian
and emoji need. Write every invisible character in tests as a `\u` escape. No tools, so an injected
instruction can't become an action, and the honest residual: no prompt guarantees a model ignores text.

**Verified:** nine negative controls, one per defense, each fail `AssistantPromptInjectionTest`.

## 4. A disabled assistant that still sent your data

**The claim I wrote:** "with no OpenAI key, no task text leaves the cluster" (threat #41, accepted
risk).

**What was true:** chat stayed enabled with an empty key, so every query still built the prompt from the
caller's tasks and posted it to OpenAI, which answered 401. The data had already left. The degraded
answer looked identical either way, so nothing showed it.

**The fix:** decide once at startup. No key (common or chat-specific) means a warning in the log, no
call at all, and the retrieved task ids still returned. The check sits before the retry and circuit
breaker, so a missing key doesn't count as successful calls in their metrics.

**The lesson:** an accepted-risk note is a claim like any other. It needs evidence, and here the
evidence said the opposite. A review also showed my first test proved the call only indirectly; it now
verifies the prompt really reaches a client when a key exists.

## 5. Secrets on the command line, and in the heredoc

**The problem:** the README told operators to `helm install --set secrets.openaiApiKey=$KEY` and to
re-seal with `kubectl --from-literal=…` (threat #38). Both put the secret in shell history and in `ps`.

**First fix:** a gitignored values file written with a quoted heredoc, with a comment saying "nothing
reaches history". The review pointed out that interactive shells save the heredoc body too, and that
the file was world-readable until the `chmod` ran.

**The fix:** create the file owner-only first (`umask 077`), fill it in an editor, and pass it with
`-f` / `--from-env-file`. The examples also missed two required keys, so the documented install never
worked; a `helm template` run of the corrected example (now in [deployment.md](deployment.md)) rendered.

**Verified:** `SecretsOffTheCommandLineTest` scans every doc code block and fails on `--set …secrets.`
in any form (quoted, comma-joined) and on `--from-literal`.

## 6. A key-rotation runbook that would have kept the leaked key

**The goal:** a runbook for a leaked Sealed Secrets private key (threat #45): new key, new secrets,
re-seal, deploy.

**What two reviews found:** the controller loads keys only at startup, so `terraform apply` re-seeded
the key Secret while the running controller kept the leaked one. Re-sealed secrets couldn't be
decrypted, the app kept the old credentials, and the deploy revision was spent. Postgres reads
`POSTGRES_PASSWORD` only at first initialization, so changing it in tfvars rotated nothing. And a
partial `--merge-into` re-seal would have kept the leaked values of every key not listed.

**The fix:** order matters. Load the new key and restart the controller before anything sealed with it
is deployed; change the live Postgres password with `\password` just before the final apply; re-seal
in full.

**The lesson:** a runbook is code that runs during an incident, so it needs the same review as code.

## 7. "Loopback only" is the fix once credentials are public

**The goal:** the observability UIs (Grafana admin/admin, Prometheus, Alertmanager) were published on
every interface in docker-compose (threat #36).

**First fix:** bind the UIs to 127.0.0.1 and leave Postgres, Redis, Elasticsearch and Kafka on the LAN,
"because they require credentials".

**What the review found:** those dev credentials are committed to the repo, so on a LAN they protect
nothing. The Postgres one is the superuser, which bypasses row-level security entirely.

**The fix:** every compose port on 127.0.0.1. The kind example switched from the host IP to
`host.docker.internal`, verified from inside a kind pod (open) and from the LAN IP (refused).
`AdminAccessTest` fails on any non-loopback binding or host networking.

