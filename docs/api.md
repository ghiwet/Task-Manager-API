# 🔗 API Endpoints

[← Back to the README](../README.md)

Least privilege, deny by default: a valid token without a role gets 403 on every `/api/**` call. `ROLE_USER`
reaches the personal endpoints (own tasks, search, `/users/me`, the assistant); `ROLE_ADMIN` reaches the admin
endpoints (`/tasks/all`, `/tasks/search/all`, listing and deleting users, the audit log), enforced at the URL and
again by `@PreAuthorize`; deleting a task, registering and updating a user accept either. A Keycloak user needs
the `USER` realm role to use the API (`ApiRoleRequiredTest`, `AuthorizationMatrixTest`). Passwords are 8 to 72
characters and at most 72 bytes in UTF-8: BCrypt's input limit, enforced at validation so a longer one is a 400
rather than an encoder error.

Paged endpoints default to 20 items and cap `?size=` at 100 (larger values are clamped;
`spring.data.web.pageable.max-page-size`). A page deeper than 10,000 rows (`page * size + size`, Elasticsearch's
result window) is a 400 (`Pages.bounded`), as is an unknown `?sort=` property (`PageSizeLimitTest`).

## 🔨 Task Endpoints
```
GET    /api/v1/tasks           — list own tasks (paginated: ?page=0&size=20)

POST   /api/v1/tasks           — create task (assigned to authenticated user)

GET    /api/v1/tasks/{id}      — get own task by ID

PUT    /api/v1/tasks/{id}      — update own task

DELETE /api/v1/tasks/{id}      — delete own task (ROLE_USER) or any task in the tenant (ROLE_ADMIN)

GET    /api/v1/tasks/search    — full-text search own tasks (?q=, prefix-matched, highlighted)

GET    /api/v1/tasks/all       — list every task in the tenant (ROLE_ADMIN)

GET    /api/v1/tasks/search/all — search every task in the tenant (ROLE_ADMIN)
```

## 👤 User Endpoints
```
POST   /api/v1/users/register    — register yourself (tenant from your token; admins may register others, threat #11)

GET    /api/v1/users/me          — current user info (secured)

GET    /api/v1/users             — list users (ROLE_ADMIN)

PUT    /api/v1/users/{username}  — update password (own: needs currentPassword, max 5 attempts per 15 min → 429, misses audited, threat #12; any as ROLE_ADMIN)

DELETE /api/v1/users/{username}  — delete user (ROLE_ADMIN)
```

## 🤖 Assistant Endpoint
```
POST /api/v1/assistant/query — ask about your tasks (ROLE_USER); body {"question": "..."}
                            returns {"answer": "...", "retrievedTaskIds": [..]}
```

## 📜 Audit Endpoint
```
GET /api/v1/audit — admin actions in the caller's tenant, newest first (ROLE_ADMIN; paged: ?page=0&size=20)
```
