# 🤖 AI Task Assistant (RAG)

[← Back to the README](../README.md)

Ask natural-language questions about your tasks. `POST /api/v1/assistant/query` runs retrieval-augmented
generation over the rest of the stack:

```
question
  → embed (local ONNX model, all-MiniLM)
  → similarity search in pgvector, scoped to your tenant (RLS) and your tasks (owner filter)
  → OpenAI answers using only the retrieved tasks
  → { answer, retrievedTaskIds }
```

- **Personal scoping.** Retrieval is limited by tenant (row-level security) *and* owner, so the assistant
  only sees what you can see through the task API, never a colleague's tasks. Proof:
  `AssistantRetrievalIsolationTest`.
- **Prompt injection (threat #20).** Task text can carry instructions, so it reaches the model only inside
  `<tasks>`/`<task id>` blocks (the question in `<question>`). A `<` that would open or close one of those tags
  is replaced by a look-alike, and characters that hide text (bidi controls, zero-width characters and the
  like) are dropped; ordinary text is unchanged. The system prompt says block content is data, the assistant
  has **no tools**, and `retrievedTaskIds` come from retrieval, not the answer. Proof:
  `AssistantPromptInjectionTest`. Residual: no prompt can guarantee a model ignores injected text, so an answer
  about your own tasks can still be skewed.
- **Indexing.** Embeddings are kept in sync from the Kafka task events by their own consumer group, which
  reloads each task from Postgres; no embedding API is used.
- **Cost.** The endpoint has its own stricter rate limit (`rate-limit.assistant-requests-per-minute`, 10).
- **Resilience.** The OpenAI call has a retry on transient errors (never on 4xx), a circuit breaker, a read
  timeout and a fallback, so a failing model returns a degraded `200` with the retrieved task ids instead of a
  `500`.
- **Observability.** One trace covers HTTP → `embedding` → `pg_vector query` → `chat`. Metrics:
  `gen_ai_client_operation_seconds`, `gen_ai_client_token_usage_total` (by `gen_ai_token_type`),
  `resilience4j_circuitbreaker_state` and `resilience4j_retry_calls_total`. Token cost:
  `sum by (gen_ai_token_type) (rate(gen_ai_client_token_usage_total{gen_ai_system="openai"}[5m]))`.

## Configuration

```properties
spring.ai.model.chat=openai
spring.ai.model.embedding=transformers                  # local ONNX; no embedding API
spring.ai.openai.api-key=${OPENAI_API_KEY:}
spring.ai.openai.chat.options.model=gpt-4o-mini
spring.ai.vectorstore.pgvector.initialize-schema=false  # the table and its RLS come from Flyway (V6)
```

Only the final answer needs `OPENAI_API_KEY`. Without it the app **sends nothing to OpenAI**: it logs a warning
at startup and answers with the degraded message, while embedding and retrieval still work (threat #41,
`ChatWithoutApiKeyTest`).

## Key handling (threat #38)

- Use a **project-scoped** OpenAI key with a **monthly budget limit**, so a leaked key costs at most that.
- The key is never in the jar (`CredentialsNotInJarTest`). On Kubernetes it arrives through the SealedSecret,
  or for a plain `helm install` through a private values file, never `--set`.
- It's never logged (the chat fallback logs only the exception class), and actuator doesn't expose `/env`.
- To rotate: revoke it in the OpenAI dashboard, re-seal `OPENAI_API_KEY` (see
  [Secrets](deployment.md#-secrets-sealed-secrets)), bump `secrets.revision` and apply.
