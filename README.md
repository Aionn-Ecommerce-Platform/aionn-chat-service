# Aionn Chat Service

Buyer/merchant/support chat microservice for the Aionn platform, built with Java 21 and Spring Boot 4.1.2. It owns chat conversations, messages, read receipts, typing presence, user blocks, and merchant auto-reply settings; it also delivers realtime updates over STOMP/WebSocket and publishes offline-recipient message events for notifications. It does not own user profiles, merchant profiles, or notification delivery.

## Architecture

The service exposes REST APIs under `/api/v1/chat/**` and `/api/v1/presence/**` on port `8090`, a STOMP/WebSocket endpoint at `/ws/chat`, and internal contract RPC endpoints under `/internal/rpc/chat/**`. State lives in PostgreSQL (`aionn_chat`), Redis (presence), and a Kafka outbox topic; Cloudinary provides signed chat-image upload parameters.

```mermaid
flowchart LR
    Client["Clients via gateway · WebSocket"] --> API["aionn-chat-service :8090"]
    Other["Other services"] -->|"/internal/rpc/chat/**"| API

    API --> App["Conversation · message · realtime services"]

    App --> PG[("PostgreSQL · aionn_chat")]
    App --> Redis[("Redis · presence")]
    App --> Kafka["Kafka · aionn.chat.chat-events.v1"]
    App --> Broker["STOMP simple broker<br/>/topic · /queue · /user/queue"]
    App --> Cloudinary["Cloudinary"]
    App --> Identity["aionn-identity-service"]
    App --> Catalog["aionn-catalog-service"]
```

Service map:

- `aionn-chat-service` (`SERVER_PORT`, default `8090`): REST API, STOMP WebSocket, realtime broadcaster, and internal contract RPC.
- PostgreSQL database `aionn_chat` (Flyway `V10.0`): chat_conversations, chat_messages, chat_user_blocks, chat_merchant_auto_replies.
- Redis: presence tracker (`CHAT_PRESENCE_PROVIDER=redis`, TTL default 300s, refreshed every 60s); an in-memory tracker is available as an alternative provider.
- Kafka topic `aionn.chat.chat-events.v1`: `MessageSentIntegrationEvent` published through the transactional outbox for offline recipients (consumed by notification service).
- STOMP/WebSocket (`com.aionn.chat.infrastructure.config.WebSocketStompConfig`): endpoint `/ws/chat` with SockJS, simple broker `/topic` and `/queue`, application prefix `/app`, user destination prefix `/user`. STOMP `CONNECT` requires a bearer access token resolved through identity `AccessTokenVerifierPort`; `SUBSCRIBE` to `/topic/conversations/{id}` is ACL-checked against conversation participants. Heartbeats use configured client/server intervals.
- Inbound contract port exposed through internal RPC: `MerchantChatStatsPort`.
- Outbound contract calls: identity (`AccessTokenVerifierPort`, `SupportAgentQueryPort`, `UserProfileLookupPort`), catalog (`MerchantQueryPort` to map merchant IDs to owner user IDs).
- External provider: Cloudinary signed upload parameters for chat images (`CHAT_MEDIA_PROVIDER=cloudinary`).

## What it does

- **Conversations:** start or get a buyer↔merchant conversation, start or get a support conversation (with active support agents joined via identity), list my conversations, unread counts per conversation, admin list of all conversations, get conversation (participant-checked), mark read, archive/unarchive, and support agents joining conversations.
- **Messages:** send text/image/file/product-card/order-ref messages, list messages with pagination and before-cursor, mark delivered/read, recall own message within the recall window (default 120s), and set typing state. Message statuses: `SENT`, `DELIVERED`, `READ`, `RECALLED`; message max length default 4000.
- **Realtime delivery:** broadcasts new messages to recipients' `/user/queue/messages`, read receipts and typing changes to `/topic/conversations/{conversationId}`, and recall events; STOMP `@MessageMapping` handlers accept typing/delivered/read frames under `/app/chat/**`. Realtime orchestration records delivered/read state and broadcasts through `StompRealtimeBroadcaster` (no-op broadcaster available for non-realtime profiles).
- **Offline notifications:** when a message is sent, `MessageSentListener` resolves recipient user IDs (mapping merchant IDs to owners) and publishes `MessageSentIntegrationEvent` only for recipients not currently online; notification service then dispatches the push/inbox notification.
- **Presence:** Redis-backed online/last-seen state with TTL and scheduled refresh; public `GET /api/v1/presence/users/{userId}` returns online flag and last-seen time.
- **Merchant auto-reply:** per-merchant auto-reply config (enabled flag, greeting, away message, working-hour start/end, working days); messages outside working hours/timezone use the away flow.
- **Blocks and media:** block/unblock users and list my blocks; authenticated request for a chat-image upload signature that returns signed Cloudinary parameters plus `maxFileSize` and allowed formats as metadata. The endpoint accepts no file or size and does not enforce the size limit server-side; clients and Cloudinary upload settings must apply those limits.

## API surface

All REST responses use the shared `ApiResponse<T>` envelope. Protected endpoints require a valid `Authorization: Bearer <access token>`; admin/support endpoints enforce role authorities.

| Route group | Purpose |
| --- | --- |
| `/api/v1/chat/conversations` | Start buyer↔merchant conversation, `/support` start/get support conversation, list mine, unread counts, admin list, get, mark read, archive/unarchive, join support. |
| `/api/v1/chat/conversations/{conversationId}/messages`, `/api/v1/chat/messages/{messageId}/**` | Send/list messages, mark delivered/read, recall. |
| `/api/v1/chat/conversations/{conversationId}/typing` | Set typing state (`POST`). |
| `/api/v1/chat/merchants/{merchantId}/auto-reply` | Get/update merchant auto-reply config (authenticated owner). |
| `/api/v1/chat/blocks` | Block/unblock users and list my blocks (authenticated). |
| `/api/v1/chat/media/upload-signatures/image` | Signed Cloudinary upload parameters for chat images (authenticated). |
| `/api/v1/presence/users/{userId}` | Public online/last-seen presence. |
| `/ws/chat` | STOMP over WebSocket/SockJS endpoint; destinations `/app/chat/**`, `/user/queue/messages`, `/topic/conversations/{id}`. |
| `/internal/rpc/chat/**` | Internal contract RPC; blocked from outside by the gateway. |

## Data and messaging

Flyway `V10.0__init_chat_schema.sql` creates `chat_conversations`, `chat_messages`, `chat_user_blocks`, and `chat_merchant_auto_replies`.

Outbound integration event: `MessageSentIntegrationEvent` (per offline recipient, includes conversation/message/sender/recipient/display-name/preview). No integration events are consumed; realtime state is broadcast in-process and message notifications are delegated to the notification service. Support replies are branded as "Aionn Support" in notifications instead of exposing the individual agent name.

## Background jobs

| Job | Schedule | Purpose |
| --- | --- | --- |
| Presence refresh | Fixed delay, default `60000ms` | Refresh Redis presence TTL for active sessions (`ChatPresenceProperties` TTL default 300s). Not ShedLock-protected because it is per-instance presence maintenance. |

## Configuration

Secrets are supplied through environment variables (local `envs/chat.env`; Kubernetes `aionn-runtime` plus `aionn-db-chat`). Never commit real values.

| Variable | Default | Purpose |
| --- | --- | --- |
| `SERVER_PORT` | `8090` | HTTP port. |
| `POSTGRES_HOST`, `POSTGRES_LOCAL_PORT`, `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | `localhost`, `5432`, `aionn_chat`, `postgres`, `postgres` | Chat database connection. |
| `DB_POOL_MAX_SIZE`, `DB_POOL_MIN_IDLE` | `10`, `2` | Hikari pool bounds. |
| `REDIS_HOST`, `REDIS_LOCAL_PORT`, `REDIS_PASSWORD` | `localhost`, `6379`, empty | Redis connection for presence. |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | unset | Kafka bootstrap servers; enables outbox publishing when set. |
| `EUREKA_CLIENT_ENABLED`, `EUREKA_URL` | `true`, `http://localhost:8761/eureka/` | Eureka discovery in local Compose; Kubernetes disables it and uses Service DNS. |
| `CHAT_REALTIME_PROVIDER` | `stomp` | Realtime broadcaster (`stomp`; no-op alternative for tests/profiles). |
| `CHAT_PRESENCE_PROVIDER`, `CHAT_PRESENCE_TTL_SECONDS`, `CHAT_PRESENCE_REFRESH_MS` | `redis`, `300`, `60000` | Presence backend and TTL/refresh. |
| `CHAT_WS_ALLOWED_ORIGINS`, `CHAT_WS_CLIENT_HEARTBEAT_MS`, `CHAT_WS_SERVER_HEARTBEAT_MS` | `http://localhost:3000`, `10000`, `10000` | WebSocket origins and heartbeats. |
| `CHAT_CONVERSATION_LIST_DEFAULT_LIMIT`, `..._MAX_LIMIT`, `..._UNREAD_SCAN_LIMIT` | `50`, `100`, `100` | Conversation pagination limits. |
| `CHAT_MESSAGE_MAX_LENGTH`, `CHAT_MESSAGE_RECALL_WINDOW_SECONDS`, `..._LIST_DEFAULT_LIMIT`, `..._LIST_MAX_LIMIT` | `4000`, `120`, `30`, `100` | Message limits and recall window. |
| `CHAT_AUTO_REPLY_WORKING_HOUR_START`, `..._WORKING_HOUR_END`, `..._WORKING_DAYS`, `..._TIMEZONE` | `08:00`, `22:00`, Mon–Sat, `Asia/Ho_Chi_Minh` | Merchant auto-reply working schedule. |
| `CHAT_MEDIA_PROVIDER`, `CLOUDINARY_CHAT_IMAGE_FOLDER`, `..._FORMATS`, `..._MAX_BYTES` | `cloudinary`, `aionn/chat/images`, `jpg,jpeg,png,webp,gif,mp4,mov,webm`, `26214400` | Chat media rules. |
| `CLOUDINARY_CLOUD_NAME`, `CLOUDINARY_API_KEY`, `CLOUDINARY_API_SECRET` | empty | Cloudinary credentials for signed uploads. |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`, `OTEL_TRACES_SAMPLER_PROBABILITY` | `http://localhost:4318/v1/traces`, `1.0` | OpenTelemetry trace export. |

## Development

Requires Java 21 and a working Docker-compatible container runtime (`ServiceContextSmokeTest` starts PostgreSQL and Redis with Testcontainers). Tests use JUnit 5, Spring slices, Testcontainers for the full Spring context smoke test, and shared test support. The build resolves `com.aionn.platform:shared-*` artifacts from GitHub Packages or `mavenLocal`; set `GITHUB_ACTOR` and `GITHUB_TOKEN` (or Gradle properties `gpr.user`/`gpr.key`) before building a clean checkout, or install the shared artifacts to `mavenLocal`.

```bash
chmod +x ./gradlew
./gradlew test
./gradlew bootRun
./gradlew bootJar
```

Build and run the container image (the Dockerfile copies the already-built boot jar). The example joins the workspace Compose network `aionn_default` (project name `aionn`) so `postgres-chat`, `redis`, `kafka`, `aionn-discovery`, and other service names resolve; start the Compose dependencies first and set the placeholder values locally:

```bash
chmod +x ./gradlew
export POSTGRES_PASSWORD='change-me'
export REDIS_PASSWORD='redis'
./gradlew bootJar
docker build -t aionn-chat-service .
docker run --rm -p 8090:8090 --network aionn_default \
  -e POSTGRES_HOST=postgres-chat \
  -e POSTGRES_USER=aionn_chat_app \
  -e POSTGRES_PASSWORD="$POSTGRES_PASSWORD" \
  -e REDIS_HOST=redis \
  -e REDIS_PASSWORD="$REDIS_PASSWORD" \
  -e EUREKA_URL=http://aionn-discovery:8761/eureka/ \
  -e SPRING_KAFKA_BOOTSTRAP_SERVERS=kafka:9092 \
  aionn-chat-service
```

In the workspace Docker Compose stack, start it with `infra/scripts/start-local.ps1`; the service connects to `postgres-chat`, Redis, Eureka, and Kafka, and reads optional overrides from `envs/chat.env`. Local demo chat data can be seeded with `infra/scripts/seed-demo.ps1`. In Kubernetes, `aionn-infra` runs `aionn-chat-service` as one Deployment with startup/readiness/liveness probes on `/actuator/health*`; the gateway routes `/ws/chat/**` to the service through `AIONN_CHAT_URI`.
