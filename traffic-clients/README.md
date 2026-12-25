# Standalone external traffic client

`external-traffic-client.mjs` sends genuine HTTP GET requests through the public gateway path `/gateway/{targetId}/**`. Credentials are supplied exclusively through environment variables; no keys are embedded in source code or printed in logs.

## Server-side provenance

Traffic provenance (`LIVE_EXTERNAL_CLIENT`, `DEMO_CLIENT`, `PROFILE_SIMULATION`, `DATASET_REPLAY`) is resolved **server-side** by `ApiGatewayFilter` from the trusted `gateway.replay.client-sources.<client-id>` mapping. Unmapped clients are classified as `LIVE_EXTERNAL_CLIENT`.

The client must **not** send a trusted provenance header. `GatewayRequestBuilder` strips `X-Gateway-Traffic-Source` from inbound caller headers, and this client sends only `Accept`, `X-Client-Id` and `X-API-Key`. It never writes to telemetry stores or Redis directly.

## Configuration

| Environment variable | Required | Default | Description |
|---|---|---|---|
| `GATEWAY_BASE_URL` | No | `http://127.0.0.1:18087` | Gateway origin; requests go to `${GATEWAY_BASE_URL}/gateway/${TRAFFIC_TARGET_ID}/` |
| `TRAFFIC_CLIENT_ID` | Yes | — | Registered client id sent as `X-Client-Id` |
| `TRAFFIC_API_KEY` | Yes | — | Client key sent as `X-API-Key`; supply from a secret manager/environment, never commit |
| `TRAFFIC_TARGET_ID` | No | `34` | Registered numeric target id in the gateway path |
| `TRAFFIC_PROFILE` | No | `normal` | `normal`, `ramp`, `spike`, `burst` or `recovery` |
| `TRAFFIC_RPS` | No | `2` | Base requests per second, clamped to `0.1`–`40` |
| `TRAFFIC_DURATION_SEC` | No | `30` | Wall-clock deadline in seconds, clamped to `1`–`600` |
| `TRAFFIC_MAX_INFLIGHT` | No | `4` | Maximum concurrent in-flight requests, clamped to `1`–`16` |
| `TRAFFIC_REQUEST_TIMEOUT_MS` | No | `20000` | Per-request timeout in milliseconds, clamped to `1000`–`60000` |

`SIGINT` and `SIGTERM` stop scheduling gracefully and drain in-flight requests before printing a summary (`targetDuration`, `elapsed`, `overshoot`, `stopReason`, `sent`, `ok`, `429`, `errors`, `avgLatency`, `observedRps`).

## Run against a local gateway

Start the backend/gateway and register a target and client key first (see `README.md`, Sections 18.5 and 18.6). The defaults `GATEWAY_BASE_URL=http://127.0.0.1:18087` and `TRAFFIC_TARGET_ID=34` reflect a local verification run; override them to match your clean-clone setup, for example the Compose frontend port in `FRONTEND_PORT`:

```bash
cd traffic-clients
export GATEWAY_BASE_URL="http://127.0.0.1:8080"
export TRAFFIC_CLIENT_ID="<registered-client-id>"
export TRAFFIC_API_KEY="<generated-client-key>"
export TRAFFIC_TARGET_ID="<registered-target-id>"
export TRAFFIC_PROFILE=normal
export TRAFFIC_RPS=2
export TRAFFIC_DURATION_SEC=30
node external-traffic-client.mjs
```

PowerShell:

```powershell
cd traffic-clients
$env:GATEWAY_BASE_URL = "http://127.0.0.1:8080"
$env:TRAFFIC_CLIENT_ID = "<registered-client-id>"
$env:TRAFFIC_API_KEY = "<generated-client-key>"
$env:TRAFFIC_TARGET_ID = "<registered-target-id>"
node external-traffic-client.mjs
```

## Run against a deployed gateway

Register a permitted target first using the control plane with `MANAGEMENT_API_KEY`, then run the client from an independent machine with the public origin and a registered client key, for example:

```powershell
cd traffic-clients
$env:GATEWAY_BASE_URL = "https://ratelimiter.pragyadwivedi.in"
$env:TRAFFIC_CLIENT_ID = "smoke"
$env:TRAFFIC_API_KEY = "<SMOKE_API_KEY from your secret store>"
$env:TRAFFIC_TARGET_ID = "<registered-target-id>"
$env:TRAFFIC_PROFILE = "spike"
$env:TRAFFIC_RPS = 3
$env:TRAFFIC_DURATION_SEC = 60
node external-traffic-client.mjs
```

Only gateway-routed requests are classified as `LIVE_EXTERNAL_CLIENT`; ordinary dashboard visitors do not generate monitored traffic.

## Tests

The standalone scheduler and configuration tests use only Node's built-in test runner (Node.js >= 18; no `npm install` required):

```bash
cd traffic-clients
npm test
```
