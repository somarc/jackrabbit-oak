# Oak Segment Consensus

[![Oak Segment Consensus](https://github.com/somarc/jackrabbit-oak/actions/workflows/build.yml/badge.svg?branch=trunk)](https://github.com/somarc/jackrabbit-oak/actions/workflows/build.yml)

The validator runtime for [Oak Chain](https://oakchain.net/). A
group of validators replicates one Apache Jackrabbit Oak content repository:
[Aeron Cluster](https://aeron.io/) orders every write, and each validator applies
the ordered writes to its own Oak Segment (TAR) store. Large binaries are stored
in cloud object storage (Amazon S3, Cloudflare R2 or Azure Blob) through Oak's own
data stores.

It ships as a standalone executable JAR, built with Somarc's downstream
[Oak distribution](../README.md).

> **Status:** pre-production. A local three-validator cluster in mock payment mode
> is tested, including bounded convergence campaigns. Chain-backed payments,
> crash recovery, and production deployment are not yet validated; see
> [Maturity](#maturity).

## How it works

```mermaid
flowchart LR
  C["Client"] -->|"POST /v1/propose-write"| L["Leader validator"]
  L -->|"ordered command"| A["Aeron Cluster log"]
  A --> S0["Validator 0<br/>Oak Segment store"]
  A --> S1["Validator 1<br/>Oak Segment store"]
  A --> S2["Validator 2<br/>Oak Segment store"]
  L -.->|"binaries"| B["Blob store<br/>S3 / R2 / Azure"]
```

- **Ordering, not copying.** Validators replicate commands, not storage files. Every
  validator applies the same commands in the same order to its own store.
- **Convergence is logical.** After the same commands, validators hold the same
  nodes, property types and values. Their physical RecordIds, journal heads and
  TAR files may differ. Matching health responses or Aeron message order alone
  do not prove convergence.
- **Acceptance is not commitment.** `202 Accepted` means queued. A write is
  `COMMITTED` only after a majority of validators have applied it and flushed it
  to disk. Each accepted write is designed to end as `COMMITTED`, `FAILED` or
  `TIMED_OUT`, never silently.
- **One effect per proposal ID.** Each applied write or delete records its
  `proposalId` in a hidden, replicated index (`/:consensus/proposals`) in the
  same Oak commit as its change. A resend with the same `proposalId`, whatever
  path, content type or organization it carries, changes nothing: the leader
  answers `409` `duplicate_proposal` with the stored path, and replicated apply
  ignores any resend that reaches the log anyway.
- **Genesis is verified.** The first replicated command creates a reserved,
  digest-sealed genesis subtree, and writes are refused until every member has
  verified it.
- **Binaries are stored before they are ordered.** The leader stores an uploaded
  binary synchronously in the cluster's blob store and replicates only its blob
  ID. If the binary cannot be stored, the write is rejected with `503`
  `binary_upload_failed` rather than queued without it. All validators of a
  cluster share one bucket or container, so each resolves the binary by its blob
  ID; each keeps its own local cache under its store directory. Applying the
  write also records the blob ID in a hidden, replicated index
  (`/:oak-chain-binaries`) that [binary GC](#binary-garbage-collection) works
  from. Changing what apply writes requires every validator to run the same build.

Details: [operation lifecycle](docs/OPERATION-LIFECYCLE.md) and the
[genesis and write-safety contract](docs/GENESIS-AND-WRITE-SAFETY.md).

## Quick start

### Prerequisites

- JDK 25 (the current LTS, which CI tests) and Maven 3.6.1+; the jar is compiled for Java 17
- A bucket for binaries: Amazon S3, Cloudflare R2 (or another S3-compatible
  store), or an Azure Blob container. The validator does not start without one;
  see [Binary storage](#binary-storage).
- Node.js 20+ to build signed test transactions with
  [`oak-chain-infra`](https://github.com/somarc/oak-chain-infra)

### 1. Build

From the repository root:

```sh
mvn -B -ntp -pl oak-segment-consensus -am package -DskipTests
```

The executable JAR is `oak-segment-consensus/target/oak-segment-consensus.jar`.

### 2. Run a single validator

The validator reads its settings from OSGi configuration files, one
`<PID>.cfg.json` per configuration, in `<store>/config` (see
[Configuration](#configuration)). Credentials stay in your shell and are referenced
as `$[env:NAME]`. This example stores binaries in Cloudflare R2; see
[Binary storage](#binary-storage) for Amazon S3, Azure and a local directory.

```sh
export OAK_VALIDATOR_AUTH_TOKEN=$(openssl rand -hex 32)
export OAK_BLOB_AWS_ACCESS_KEY_ID=...        # an R2 API token's key pair
export OAK_BLOB_AWS_SECRET_ACCESS_KEY=...

PID=org.apache.jackrabbit.oak.segment
CONFIG=run/validator-0/config
mkdir -p "$CONFIG"
echo '{"enabled": true}' > "$CONFIG/$PID.consensus.aeron.AeronClusterConfig.cfg.json"
echo '{"http.bind.host": "127.0.0.1"}' > "$CONFIG/$PID.consensus.config.NodeRuntimeTuningConfig.cfg.json"
echo '{"auth.token": "$[env:OAK_VALIDATOR_AUTH_TOKEN]"}' > "$CONFIG/$PID.consensus.config.TokenAuthTuningConfig.cfg.json"
echo '{"mode": "mock"}' > "$CONFIG/$PID.consensus.config.BlockchainConfigTuningConfig.cfg.json"
cat > "$CONFIG/$PID.consensus.config.StorageBackendTuningConfig.cfg.json" <<'EOF'
{
  "blob.backend": "aws",
  "blob.aws.bucket": "oak-dev-blobs",
  "blob.aws.region": "auto",
  "blob.aws.endpoint": "https://<account-id>.r2.cloudflarestorage.com",
  "blob.aws.access.key.id": "$[env:OAK_BLOB_AWS_ACCESS_KEY_ID]",
  "blob.aws.secret.access.key": "$[env:OAK_BLOB_AWS_SECRET_ACCESS_KEY]"
}
EOF

java --add-opens=java.base/jdk.internal.misc=ALL-UNNAMED \
  -Daeron.dir="$PWD/run/aeron" \
  -jar oak-segment-consensus/target/oak-segment-consensus.jar \
  --port 8090 --store "$PWD/run/validator-0"
```

With no member list, the validator forms a one-member cluster, elects itself
leader, and writes genesis within a few seconds. Logs go to `run/logs/validator.log`.

```sh
curl -s localhost:8090/health            # "status":"UP", "clusterHealthy":true
curl -s -H "Authorization: $OAK_VALIDATOR_AUTH_TOKEN" localhost:8090/v1/consensus/status
curl -s -H "Authorization: $OAK_VALIDATOR_AUTH_TOKEN" localhost:8090/v1/config   # every setting and its source
```

### 3. Write and read back

Writes must be signed. The `oak-chain` CLI builds valid test transactions with
public, deterministic test keys:

```sh
git clone https://github.com/somarc/oak-chain-infra.git
(cd oak-chain-infra && npm ci)

BODY=$(node oak-chain-infra/bin/oak-chain.mjs tx write --message 'hello, Oak Chain' --format form)
ID=$(printf '%s' "$BODY" | tr '&' '\n' | sed -n 's/^proposalId=//p')

AUTH="Authorization: $OAK_VALIDATOR_AUTH_TOKEN"
curl -s -X POST -H "$AUTH" -H 'Content-Type: application/x-www-form-urlencoded' \
  --data-binary "$BODY" localhost:8090/v1/propose-write   # 202, "state":"PENDING"
curl -s -H "$AUTH" localhost:8090/v1/ops/operations/$ID   # "state":"COMMITTED" within seconds
```

The `202` response includes the `wallet` address; read the content back with
`GET /v1/wallets/content?wallet=<wallet>`.

### 4. Run a three-validator cluster

[`oak-chain-infra`](https://github.com/somarc/oak-chain-infra) owns multi-validator
launch, lifecycle, fault injection and test campaigns. Clone it next to this
repository (the scripts expect `jackrabbit-oak/` and `oak-chain-infra/` to be
siblings), then:

```sh
cd oak-chain-infra && npm ci && npm link
export CLUSTER_RUNTIME_ROOT=/tmp/oak-chain
oak-chain mock up -- --fresh --build    # build, then start three validators
oak-chain mock console                  # status, start/stop, fault injection
```

The cluster uses HTTP ports 8090, 8092 and 8094, so stop a single validator first.
The validators run the JAR straight from `oak-segment-consensus/target`; stop the
cluster before rebuilding this checkout. `--fresh` wipes the runtime root it is
given, and the scripts refuse destructive actions on the default root `~/oak-chain`
unless `OAK_ALLOW_LIVE_ROOT=1` is set. See
[mock validators](https://github.com/somarc/oak-chain-infra/blob/main/modes/mock/validators/README.md)
and [troubleshooting](https://github.com/somarc/oak-chain-infra/blob/main/modes/mock/validators/TROUBLESHOOTING.md).

## Configuration

Every setting is a property of an OSGi configuration, read once at startup from
`<PID>.cfg.json` files: the format of the Apache Felix and Sling configurators,
one JSON object per PID. Changes apply on restart. The PID of a configuration is the
fully qualified name of its configuration interface (for example
`org.apache.jackrabbit.oak.segment.consensus.aeron.AeronClusterConfig`), and each
interface declares every property with its type, default and description. A
property that no file sets keeps its default.

| Option | Default | |
|---|---|---|
| `--port` | `8090` | HTTP port. |
| `--store` | `/var/oak-chain/segmentstore-composite-mount-oak-chain` | Segment store directory. Logs go to `<parent>/logs` (`-Doak.log.dir` overrides). |
| `--config` | `<store>/config` | Directory of `<PID>.cfg.json` files. A missing default directory means every default; a missing `--config` directory fails startup. |
| `--secrets` | none | Directory whose files `$[secret:name]` values read. |
| `--help` | | Print usage. |

```json
{
  "enabled": true,
  "nodeId": 1,
  "hostnames": ["validator-0.example", "validator-1.example", "validator-2.example"],
  "peerUrls": ["http://validator-0.example:8090", "http://validator-2.example:8090"],
  "selfUrl": "http://validator-1.example:8090"
}
```

- **Names.** A property is named after its interface method: `tail_interval_ms()`
  is `tail.interval.ms`, `nodeId()` is `nodeId` (the OSGi Declarative Services
  mapping). A Felix type hint in a key (`"nodeId:Integer"`) is accepted and ignored.
- **Values** are JSON: booleans, numbers, strings, and arrays for list properties.
  Numbers and booleans may also be strings. A value of the wrong type, an unknown
  PID or property, or malformed JSON fails startup with every problem listed.
- **Credentials** never go into a file: write `$[env:NAME]` for an environment
  variable or `$[secret:name]` for the file `name` of the `--secrets` directory, as
  the Felix interpolation plugin does. `;default=value` applies when the variable or
  file is missing; without it, a missing one fails startup. Placeholders may sit
  inside text (`"http://$[env:HOST]:8090"`).
- **No `-D` options.** The validator reads none of its settings from system
  properties or its own environment. A validator started with one of the removed
  `-D` options refuses to start and names them. JVM-level settings stay JVM
  options: Aeron and Agrona's own properties (`aeron.dir`,
  `aeron.rcv.initial.window.length`), the logging bootstrap (`oak.log.dir`,
  `oak.log.file`, `oak.log.console.enabled`, `logback.configurationFile`), Oak's own
  (`oak.gc.backoff`, `oak.blob.fileCache.*`, `oak.segment.{aws,azure}.lock.*`),
  `java.io.tmpdir`, heap and `--add-opens`.
- **What is in effect.** `GET /v1/config` lists every PID and, per property, its type,
  default, value, source (`default`, `file`, `env` or `secret`) and whether it
  differs from the default, then the JVM settings. Credentials report only whether
  they are set. `/console/configMgr` shows the same, read-only.

The main settings, by PID (`…` is `org.apache.jackrabbit.oak.segment.`):

| PID | Property | Default | |
|---|---|---|---|
| `…consensus.aeron.AeronClusterConfig` | `enabled` | `false` | Must be `true` to accept writes. When `false`, Aeron does not start and writes return `503`. |
| | `nodeId`, `hostnames` | `0`, `[]` (this member alone) | This validator's index in `hostnames`, one host per member; the count sets the cluster size on a fresh start. |
| | `basePort` | `9000` | Aeron uses UDP ports `basePort + 100 × nodeId + 1…7`. |
| | `selfUrl`, `peerUrls` | `http://localhost:<port>`, `[]` | This validator's HTTP URL and its peers'. Every member must be configured with the same URL set; genesis records it. |
| | `ingressAuth` | `off` | `ml-dsa-65` admits an Aeron ingress session only from a trusted member that proves its ML-DSA-65 key; see [Security](#security). Use the same value on every validator; anything but `off` or `ml-dsa-65` fails startup. `local` and `sepolia` require `ml-dsa-65`: a chain-backed validator with `off` fails startup before it writes any file or loads a key. |
| | `ingressAuthIdentity`, `ingressAuthTrustedKeys` | `<store>/pq-identity.properties`, `<store>/../pq-trusted-keys.txt` | This member's ML-DSA-65 identity, sealed like the wallet keystore, and one `<label> <base64 public key>` line per member, the same file on every member. |
| | `socketSendBufferBytes`, `socketReceiveBufferBytes` | `16384`, `0` (the initial window) | Media driver socket buffers. The receive buffer must be at least `aeron.rcv.initial.window.length`, or Aeron refuses to start. |
| | `mediaDriverTimeoutMs` | `60000` | Media driver liveness timeout (`driverTimeoutMs`). It also bounds how long a restart waits for a killed driver's directory; see [Restarting after a crash](#restarting-after-a-crash). |
| | `sessionTimeoutSeconds`, `maxConcurrentSessions` | `30`, `10` | Aeron client sessions. |
| | `snapshotIntervalMs`, `snapshotEntryInterval` | `600000`, `10000` | The leader requests an Aeron snapshot after this long or this many applied entries; `0` disables either. |
| `…consensus.config.NodeRuntimeTuningConfig` | `http.bind.host` | all interfaces | Bind address for every HTTP connector. |
| | `wallet.keystore.path`, `wallet.passphrase` | `<store>/validator-keystore.properties`, none | Node wallet keystore and the passphrase that seals it (`$[env:VALIDATOR_WALLET_PASSPHRASE]`). |
| | `verify.signatures.on.apply` | `true` | Every member checks, when it applies a write or delete, that the wallet signed it (the envelope digest, or a legacy write's `message` and delete's path), in every blockchain mode. Use the same value on every validator. See [Security](#security). |
| | `consensus.safety.enabled` | `true` | `false` stops the validator from starting; genesis v2 requires the safety invariants on every member. |
| `…consensus.config.TokenAuthTuningConfig` | `auth.token` | required | API token; every validator of a cluster needs the same one. Set it as `$[env:OAK_VALIDATOR_AUTH_TOKEN]`. See [Security](#security). |
| | `auth.required` | `true` | Without a token the validator refuses to start. `false` runs it without authentication. |
| | `auth.browserSession.enabled` | `true` | Browsers sign in at `/login` with the token and get a signed session cookie; `false` accepts the `Authorization` header only. See [Security](#security). |
| | `auth.browserSession.ttlSeconds` | `28800` | Lifetime of a browser session (8 hours). |
| `…consensus.config.HttpTlsTuningConfig` | `enabled` | `false` | With TLS, `--port` serves HTTPS. Also `keystore.path`, `keystore.password`, `keystore.type` (`PKCS12`), `truststore.*`, `client.auth` (`none`/`want`/`need`), `protocols`, `ciphers`; `http.port` of the node runtime adds a plain-HTTP connector. PEM files are not loaded; convert them to a PKCS12 keystore. |
| `…consensus.config.StorageBackendTuningConfig` | `blob.backend` | required | `file` (validators on one host), `aws` (Amazon S3, Cloudflare R2, other S3-compatible stores) or `azure`. The validator does not start without it; see [Binary storage](#binary-storage). |
| | `segment.backend` | `local` | `local`, `azure` or `aws`; the cloud backends take `segment.azure.*` or `segment.aws.*`. |
| `…http.server.binary.BlobUrlTuningConfig` | `keys` | none (off) | Keyring `current;id:base64Key;...` (32-byte keys) for signed, expiring blob download URLs; see [Security](#security). Every validator needs the same keyring. Set it as `$[env:OAK_BLOB_URL_KEYS]`; it is never reported. |
| | `ttl.seconds`, `max.ttl.seconds`, `clock.skew.seconds` | `300`, `3600`, `60` | Default and maximum lifetime of a signed URL, and the clock skew tolerated between validators; a URL stays usable for its lifetime plus the skew. Use the same values on every validator. |
| | `required` | `false` | With `true`, `/api/blob/{id}` serves signed URLs only (`403 blob_url_required` otherwise), and startup fails without `keys`. |
| `…consensus.binarygc.BinaryGcTuningConfig` | `enabled` | `true` | Whether this validator runs [binary GC](#binary-garbage-collection): as leader it marks and proposes releases, and it deletes the records it releases. Every validator applies replicated releases regardless. |
| | `interval.ms`, `grace.ms` | `86400000`, `86400000` | Time between marks (the first runs at most ten minutes after start), and how long ago a binary must last have been referenced, and its record last modified, before it is released. Keep the grace above the longest a write may wait between upload and commit. |
| | `delete.delay.ms` | `600000` | How long a validator waits after applying a release before deleting the records; a record whose binary was referenced again in the meantime is kept. |
| `…consensus.gc.RevisionGcTuningConfig` | `enabled` | `true` | Member-local segment GC; see [Garbage collection](#garbage-collection). `false` schedules nothing and pauses Oak's compaction. |
| | `tail.interval.ms`, `full.interval.ms` | `86400000` (1 day), `604800000` (7 days) | How often tail and full GC run. At least `60000`; smaller values are raised. The full interval is rounded to a whole number of tail intervals. |
| | `retained.generations` | `2` | GC generations cleanup keeps. At least `2`. Sets how long remote readers can read an old head. |
| | `force.timeout.seconds` | `0` (no forced compaction) | How long Oak may block writers to finish a compaction that cannot catch up with concurrent commits. Keep it at `0` or a few seconds: replicated writes apply on Aeron's service thread and wait for the store. |
| | `estimation.size.delta.bytes`, `memory.threshold.percent` | `1073741824`, `15` | Oak's guards: a run compacts only when the store grew by more than the delta since the last full GC (`0` always compacts), and stops when free heap drops below the threshold (`0` turns the check off). |
| `…consensus.config.BlockchainConfigTuningConfig` | `mode` | none: must be set | `mock` simulates payments; every other check is the same as in the chain-backed modes. `local` (chain id 31337, epochs from the local clock) and `sepolia` (chain id 11155111) verify payments on chain and need the RPC URL and contract address. `mainnet` (chain id 1) is rejected in this version. Any other value, or none, fails startup. The first start records the mode and chain id in `<store>/payment-mode.properties`; a later start in another mode fails. `local` and `sepolia` also need `ingressAuth` `ml-dsa-65`, and refuse a store that holds content but no binding (see [Security](#security)). Checked before the store, keystore, HTTP or Aeron start. |
| | `rpc.url` | none | Absolute `http(s)`/`ws(s)` URL with a host. At bridge start `eth_chainId` must equal the mode's chain id; a mismatch or an unreachable endpoint fails startup. Reported only as set or unset: provider URLs carry API keys. |
| | `contract.address` | example address | Deployed Oak payment contract. The zero and example addresses are rejected; the address must hold code. Only logs emitted by this address are accepted. Ignored in `mock`, whose simulated payments name the zero address; every payment response and `/v1/blockchain/config` carry `"settlement": "simulated"` in mock and `"chain"` otherwise. |
| | `contract.codehash` | none | keccak256 of the contract's deployed code (`eth_getCode`). A mismatch fails startup. Optional for `local` and `sepolia` (a warning prints the observed hash); required for `mainnet`. |
| `…consensus.queue.ProposalQueueTuningConfig` | `admission.envelope` | `both` | `both` admits writes and deletes with a [signed envelope](#signed-admission-envelope) or the legacy signed message; `required` admits only envelopes and makes this member stop on a replicated entry admitted without one. Any other value is treated as `required`. The chain-backed modes always require the envelope. Use the same value on every validator. |
| | `required.confirmations` | `0` (mode default) | Payment confirmations, counted against the latest block. `0` uses the mode default: `local` 1, `sepolia` 3; `mainnet` counts only blocks at or below the `finalized` tag. |

The other PIDs are `…http.server.RateLimiterTuningConfig`,
`…consensus.config.RuntimeUiTuningConfig`, `…consensus.config.FileStoreFlushTuningConfig`,
`…consensus.sharding.ShardingTuningConfig` and `…consensus.federation.FederationTuningConfig`
(see [API](#api)), and the rest of the proposal queue's tuning.

### Binary storage

All validators of one cluster use the same directory, bucket or container: a
validator applies a replicated write by referencing the blob ID that the accepting
validator stored, so every member must be able to read it. The settings are
properties of `…consensus.config.StorageBackendTuningConfig`; give keys and
connection strings as `$[env:NAME]` or `$[secret:name]`. They are never logged or
reported.

| Store | Properties |
|---|---|
| Local file | `"blob.backend": "file"`, `blob.file.path` (an absolute path; every validator of the cluster uses the same one). For validators on one host, such as mock mode. Validators on different hosts need a bucket. |
| Amazon S3 | `"blob.backend": "aws"`, `blob.aws.bucket`, `blob.aws.region` (default `us-east-1`). Credentials: `blob.aws.access.key.id` with `blob.aws.secret.access.key`, or, when both are empty, the AWS SDK default chain (`AWS_ACCESS_KEY_ID`, `AWS_PROFILE`, an instance role). |
| Cloudflare R2 | As Amazon S3, with `"blob.aws.endpoint": "https://<account-id>.r2.cloudflarestorage.com"`, `"blob.aws.region": "auto"` and an R2 API token's key pair. |
| Other S3-compatible | As Cloudflare R2, with the store's endpoint. A custom endpoint uses path-style requests. |
| Azure Blob | `"blob.backend": "azure"`, `blob.azure.connection.string`, `blob.azure.container`. A missing container is created. |

Create an S3 or R2 bucket beforehand: a missing bucket is created only when the
credentials may create buckets, which a token scoped to one bucket may not. With
S3, R2 or Azure, each validator caches binaries under `<store>/repository/datastore`;
a missing file directory is created. Give every cluster its own directory, bucket
or container, including clusters that are not running at the same time:
[binary GC](#binary-garbage-collection) deletes by content hash, so a cluster
could delete bytes that another cluster sharing the store still references.

### Restarting after a crash

A validator that was killed (SIGKILL, OOM, power loss) leaves its Aeron media
driver directory (`cnc.dat`) and its archive and cluster mark files
(`archive-mark.dat`, `cluster-mark*.dat`) behind. Each still looks owned until its
last heartbeat is older than the component's liveness timeout: `driverTimeoutMs`
(default 60 s) for the driver directory, and 10 s for the mark files, which Aeron
fixes. A validator restarted within that window waits instead of exiting. It logs one
WARN naming the file and the bound, retries the launch every second for at most the
timeout plus 5 s, and logs `started after waiting N ms` once the old heartbeat has
gone stale. Nothing is deleted. If the file is still active after the bound, another
process owns it: startup is refused with the same message as before, plus how long it
waited, and the process exits. Stop that process instead of deleting the file.

## Security

- **Every validator requires a token.** Without `auth.token` the
  validator refuses to start, unless `auth.required` set to `false` turns
  authentication off. Clients send the token as the `Authorization` header, either
  the token itself or `Bearer <token>`. Every route except `/health`,
  `/health/local` and browser sign-in (`/login`, `/logout`) requires it, including
  `/metrics` and `/v1/index`; `/v1/config` reports whether a token is configured and
  required, never the token.
- **Browsers sign in once.** A browser cannot send the header, so opening a page
  without a session redirects to `/login`, where the token is entered once. The
  validator answers with a session cookie holding an expiry and a nonce, signed with
  HMAC-SHA256 under a key derived from the token; it never contains the token.
  Every validator that shares the token accepts it, a restart keeps it, and
  changing the token ends every session; sign-out clears it in that browser only.
  The cookie is `HttpOnly` and `SameSite=Strict`, and over TLS also `Secure` with
  the `__Host-` prefix (TLS terminated in front of the validator gets the plain
  cookie). A session is used only by the validator's own pages: reads from its
  origin, typed URLs and top-level navigations; writes (and sign-in or sign-out)
  only from its origin, by Fetch Metadata or, without it, `Origin`. Anything else
  is refused with 403 `cross_origin_refused`. Sign-in is rate limited like the
  API; a wrong token is logged with the caller's address, never the attempt. The
  pages load no script from elsewhere. `auth.browserSession.enabled` set to
  `false` turns sign-in off.
- **Validators send the token to each other.** Calls between members of one
  cluster (leader discovery, `/v1/aeron/cluster-state`) carry the configured
  token, in the bare form members without `Bearer` support also accept, so every
  member needs the same one. Calls to other clusters (mounts, federation identity)
  never carry it. Run on a three-member mock cluster with a token: one leader, no
  peer 401s.
- **Every member verifies write signatures.** A replicated write or delete applies
  only if its wallet signed it: the EIP-712 envelope, whose digest covers the
  proposal id, the write path and the binary, or, for a legacy entry, an EIP-191
  signature over a write's `message` or a delete's path, which covers neither the
  proposal id, the path nor a binary. A bad signature is rejected the same way on
  every member and the operation ends `FAILED`; a member that cannot verify
  signatures stops rather than skip what the others apply.
- **Cluster ingress requires post-quantum member authentication in chain-backed
  modes.** With `ingressAuth` set to `ml-dsa-65` the consensus module admits an Aeron
  ingress session only from a member listed in the trusted keys file, after it
  signs a fresh 32-byte challenge with its ML-DSA-65 (FIPS 204) key; anything else
  is rejected before it can append to the log. Members apply the log without
  verifying payment again, so `local` and `sepolia` refuse to start with `off`;
  only `mock` may run without it. Create each member's identity, then
  list every printed line in the trusted keys file:
  `java -cp oak-segment-consensus.jar org.apache.jackrabbit.oak.segment.consensus.security.ValidatorPqIdentity <store>/pq-identity.properties validator-0 | tail -n 1 >> pq-trusted-keys.txt`.
  A validator whose own key is not listed refuses to start. The member-to-member
  consensus, log and archive channels are not authenticated or encrypted (Aeron
  offers no transport security); keep the Aeron ports on a private network.
- **Validator key files** (wallet keystore, ML-DSA identity) are written
  atomically and owner-only. With `VALIDATOR_WALLET_PASSPHRASE` they are sealed
  with AES-256-GCM under PBKDF2-HMAC-SHA256: 600,000 iterations for new files,
  while each file's stored count is honoured, so older 310,000-iteration
  keystores still open.
- **Signed blob URLs** work like S3 presigned URLs. With `keys` of the signed URL configuration
  set, `GET /v1/binary/download-url/{blobId}?ttl=300` (a guarded route) returns
  `/api/blob/{blobId}?exp=…&kid=…&sig=…`, an HMAC-SHA256 signature over the
  path, expiry and key id that any validator with the same keyring accepts
  until it expires. A valid signature stands in for the token on that
  download only; an invalid or expired one is refused with `403` even when a
  token is sent. Signed downloads are served `Cache-Control: private`, with
  `Referrer-Policy: no-referrer`; signatures cover GET only. Signing restricts
  access only together with a token (who may ask for URLs) and
  `required` (no unsigned downloads). To rotate keys, add the new
  key to every validator, then make it `current`, and remove the old one after
  `max.ttl.seconds` plus the skew. Download errors name no storage paths or hosts;
  details are logged.
- **Bind to loopback for local work** with `"http.bind.host": "127.0.0.1"`. Do not
  expose a validator without a token to an untrusted network.
- **Mock mode is not payment verification.** Only the payment is simulated, and the
  legacy signed-message form stays admitted unless `admission.envelope` is
  `required`. Everything else is checked as in the chain-backed modes: the wallet
  must be registered, the `proposalId` must be 32-byte hex (the envelope digest for
  an envelope), and the signature is verified at entry, in the queue and when
  members apply it. Production use needs a reviewed security boundary, not just a
  different payment `mode`.
- **A store keeps the payment mode it was created in.** The mode must be configured
  explicitly; an unset mode is refused rather than read as `mock`. The first start
  writes `<store>/payment-mode.properties` (mode and chain id), and a start in any other
  mode fails before the store opens, so content admitted with simulated payments cannot
  become the state of a chain-backed validator. Deleting that file rebinds the store, except
  that a chain-backed mode refuses an unbound store that holds content (below); it guards
  against mistakes, not against the operator. The leader stamps every replicated
  command that changes the store (writes, deletes, charter, directory update, binary
  release) with its `paymentMode`, and writes and deletes also with their `admission`;
  a member in another mode stops instead of applying it. Entries without the stamps,
  written by older versions, still apply in `mock`. A chain-backed member stops on
  them as on another mode's stamp: every member of this version stamps what it appends,
  so skipping such an entry would let a member that replays it diverge from members
  that applied it. Entries below a member's applied watermark are not replayed, so a
  restart of a store that already applied them is unaffected.
- **Upgrading a chain-backed cluster from before payment stamps.** `local` and
  `sepolia` stores and Aeron logs written before payment stamps (versions before
  2026-12-17) hold unstamped entries: recreate the store and log of every member
  instead of upgrading them, and do not roll such a cluster member by member. A
  chain-backed start refuses a store that holds content (`journal.log` or an
  `aeron-cluster-node-*` directory) but no `payment-mode.properties`; a store created in
  the short window after the binding and before the stamps opens, and stops at its first
  unstamped entry above its applied watermark.
- **The log trusts its members.** Ingress authentication keeps out hosts that are not
  members, not a member that misbehaves. A trusted member, or anyone holding its
  ML-DSA-65 key, can still append an entry stamped for another payment mode, stamped
  `legacy` where envelopes are required, or unstamped in a chain-backed mode. Every
  member in the cluster's mode stops on it, and because the entry stays above each
  member's applied watermark, stops again on every restart until the stores and log are
  recreated: safety is kept, liveness is not. Genesis and durability reports
  (`SEGMENT_PERSISTED`) carry no stamp by design: genesis is authored from the canonical
  content and the configured member set, and a durability report changes no content.

See the repository [security policy](../SECURITY.md).

## API

| Route | |
|---|---|
| `GET /v1/index` | Live list of every route this validator serves. |
| `GET /health`, `/health/local` | The only routes served without a token: cluster verdict for load balancers, and local liveness for the validators' peer probe. |
| `GET /v1/ops/snapshots/{health,runtime,storage,cluster,replication,queue}` | Cached operator snapshots (health with quorum and sharding, runtime, storage, cluster, replication lag, queue); runtime also reports the enforced `rateLimit` and the `beacon` epoch source. |
| `GET /v1/consensus/status`, `/v1/consensus/leader`, `/v1/aeron/cluster-state` | Role, leader and Aeron cluster state with quorum and recent leadership changes; `termSource` is `aeron-log` once a term event is applied, `unknown` before. |
| `POST /v1/propose-write`, `/v1/propose-delete` | Submit signed operations, preferably with a [signed admission envelope](#signed-admission-envelope); returns `202`, a `307` redirect to the leader, or `409` `duplicate_proposal` for a `proposalId` already applied or in flight. |
| `GET /v1/blockchain/config` | Payment mode, chain id, pricing and, once genesis exists, `envelopeDomain` (`name`, `version`, `chainId` except in mock, `salt`). |
| `GET /v1/ops/operations/{id}` | Operation state through to `COMMITTED`, `FAILED` or `TIMED_OUT`; an applied proposal is reported `COMMITTED` from replicated state by any validator. |
| `GET /v1/wallets/content?wallet=…`, `/v1/explorer/*` | Read and browse repository content. |
| `GET /api/blob/{blobId}`, `/v1/binary/download-url/{blobId}` | Download a binary, and issue a signed, expiring URL for it (an inline `0x…` id is answered with a `data:` URL of its bytes). |
| `GET /v1/config` | Every configuration property: type, default, value, source and whether it changed; then the JVM settings. |
| `GET /v1/gc/status` | This member's segment GC state; see [Garbage collection](#garbage-collection). |
| `GET /metrics` | Prometheus metrics. |

Every refusal is JSON: `success` `false`, `error`, `code`, `status` and
`timestamp`. That includes requests Jetty refuses before routing, such as an
ambiguous or malformed URI (`400 bad_request`). A form, multipart body or query
string that cannot be parsed is answered `400 malformed_request`, or
`413 request_too_large` over the size limit, never `500`. A download-URL id
that is not `[A-Za-z0-9._-]{1,256}` is answered `400 invalid_blob_id` before the
signing configuration is checked.

### Signed admission envelope

A write or delete can be admitted with an EIP-712 envelope that the wallet signs
with `eth_signTypedData_v4`. Its digest is the `proposalId`, so a captured
signature cannot be resubmitted under another id, with another binary or at
another path.

```
EIP712Domain(string name, string version, uint256 chainId, bytes32 salt)   // local, sepolia, mainnet
EIP712Domain(string name, string version, bytes32 salt)                    // mock: no chainId
OakWrite(address wallet, string namespace, string organization, string contentType, bytes32 messageHash,
         bytes32 binarySha256, uint64 binarySize, string mimeType, uint64 createdAt, uint64 deadline, bytes32 salt)
OakDelete(address wallet, string namespace, string contentPath, uint64 deadline, bytes32 salt)
```

The domain is `name` `"Oak Chain"`, `version` `"1"`, the payment mode's chain id
(omitted in mock) and the cluster's genesis `integrityDigest` as `salt`; read it
from `envelopeDomain` in `GET /v1/blockchain/config`. Before genesis, envelope
requests answer `503 genesis_pending`.

A request sends `envelopeVersion=1`, `walletAddress`, `signature`,
`ethereumTxHash` and the signed fields as form or multipart fields: for a write
`namespace` (empty for the wallet's own), `organization`, `contentType`
(`[a-zA-Z0-9_-]{1,64}`), `mimeType` (required with a binary, empty without one),
`createdAt` (ms), `deadline` (seconds), `salt` and `message`, with the binary as
the multipart file or `binaryData`; for a delete `namespace`, `contentPath`,
`deadline` and `salt`. The validator computes `messageHash` as keccak256 of the
UTF-8 `message` and `binarySha256`/`binarySize` from the bytes it receives,
before it stores them. A `proposalId`, if sent, must equal the digest
(`400 proposal_id_mismatch`). Other refusals: `400 envelope_expired` once
`deadline` has passed (checked at admission only), `400 invalid_envelope`,
`400 unsupported_envelope_version`, and `401 signature_invalid`. A write is
stored at `<namespace content root>/<contentType>-<createdAt>-<proposalId[2..10]>`,
derived from signed fields; the response reports `"proposalIdSource":"envelope"`.

The queue's verifier checks the envelope again. Each replicated write and delete
carries `envelope` (`v`, `namespace`, `organization`, `createdAt`, `deadline`,
`salt`, `binarySha256`, `binarySize`), a top-level `proposalId`, and an
`admission` stamp, `envelope-v1` or `legacy`, next to `paymentMode`. Every member
recomputes the digest from the replicated fields and the message, checks the
binary against the `blobId` (`<sha256>#<length>`, or the inlined bytes of a small
binary) without reading it, the path against the derived one, and the
`proposalId` against the digest, all without a clock; `verify.signatures.on.apply`
turns off only the signature recovery. A member that requires envelopes stops on
an entry stamped `legacy`, as on a payment-mode mismatch. Entries without the
stamp, written by older versions, still apply with the legacy check in `mock`; a
chain-backed member stops on a write or delete without it, so the legacy signature,
which binds neither the chain nor the path, never applies there.

The legacy form (a `personal_sign` over the write's `message` or the delete's
`contentPath`, and a client-chosen `proposalId`) is admitted only while
`admission.envelope` is `both`, and only in mock; otherwise it is refused with
`400 envelope_required`. A legacy write's `contentType` (default `page`) must
match `[a-zA-Z0-9_-]{1,64}` like an envelope's (`400 invalid_content_type`), and
any delete's `contentPath` must not contain a `.` or `..` segment
(`400 invalid_content_path`).

Writes and deletes are paid through the payment contract; garbage collection is not
paid and cannot be triggered over HTTP. A delete removes the content node, and Oak's
own revision GC reclaims the space; see [Garbage collection](#garbage-collection).

The governed read routes are published as an
[OpenAPI contract](docs/openapi-validator-source.yaml).
The built-in dashboard (`/`), `/explorer`, `/api-browser` and `/console/configMgr`
are local diagnostic pages; integrations should use the API rather than dashboard
badges.

Health endpoints are observations, not correctness proofs. Validators also serve
their segment files (`/segments/`, `/journal.log`, `/manifest`) for read-only
mounts; replication itself happens only through the Aeron log.

With sharding enabled, wallet prefixes owned by another cluster are read through
a read-only mount of one of its validators. While that mount is unavailable,
wallet and explorer reads under its prefixes answer `503 mount_unavailable`
rather than "not found", and the all-wallets listing is marked `partial`.
A read that fails part-way because the mount could not supply a segment also
answers 503 with `Retry-After: 1`, never a 500. The code is `mount_unavailable`
when the endpoint could not be reached; the failure counts against its circuit
breaker, so a federated mount fails over to the next member. The code is
`mount_stale` when the owner no longer holds the segment, for example after two
compactions; the mount refreshes to the owner's current head at once, so a
retry reads current content.
`/health` reports each mount under `sharding.remoteMounts` (connected,
available, circuit, revision, last refresh, last error) together with
`sharding.configDigest`, which is identical on validators configured alike.

An enterprise cluster commits its charter and federation directory through
consensus. Set `enterprise.id` of `…consensus.federation.FederationTuningConfig` (a
0x-prefixed 32-byte id) on every member; the leader then proposes the charter
once after genesis, and every member reports in `/health` and the public
`GET /v1/federation` whether its configuration still matches the committed one.
A member whose settings differ refuses writes (`503 charter_mismatch`). The
charter's mode and chain id are the payment mode's: a member configured with
another fails before its store opens, and a member stops rather than commit a
replicated charter of another mode.

| Property | Meaning |
|---|---|
| `mode` | the payment mode (`mock`, `local`, `sepolia` or `mainnet`); empty means it |
| `chain.id` | the payment mode's chain id; `-1` means it: 0, 31337, 11155111, 1 |
| `registry` | the EnterpriseRegistry address, or `static` (mock and local only) |
| `rpc.url` | RPC endpoint for the registry; empty means the payment `rpc.url`. Reported only as set or unset |
| `registry.codehash` | keccak256 of the registry's runtime code; required on mainnet |
| `directory.file` | static directory JSON (`directoryEpoch`, `entries`) for a `static` registry |
| `poll.ms` | how often the directory is checked (default 10000) |

The leader reads a registry at the finalized block (the latest on a `local`
chain), after checking that the RPC reports the charter's chain and the address
holds the expected code, and proposes each newer `directoryEpoch` chained after
the committed snapshot. Once a directory is committed, writes are decided from
it at ingress and again at replicated apply: a namespace may be written by its
own wallet or by its enterprise's listed writers (`namespace` request parameter),
only on the cluster of the enterprise that owns it, and only while that
enterprise is `ACTIVE`; other clusters' namespaces answer `307 wrong_cluster`.

Once a federation directory is committed, it replaces those static routes: each
namespace of every `ACTIVE` enterprise other than the local charter's is mounted
read-only at its address root (`/oak-chain/XX/YY/ZZ/0x<address>`); local and
unclaimed paths stay on the local store. Reads use the first of the enterprise's
listed endpoints whose `GET /v1/federation` reports the entry's `enterpriseId`
(and `clusterId`, when the entry pins one), whose breaker is closed and that is
connected, and fall over in order; an endpoint is checked again after its breaker
resets. The validator polls the committed directory every `poll.ms`,
rebuilds the read view when it changes and swaps it in place. `/health` then
reports `sharding.mountSource: directory`, the `directoryEpoch`, and per mount
the `enterpriseId`, `namespaces`, `endpoints`, `activeEndpoint` and `verified`.

Each remote enterprise is one Oak mount listing all of its namespace roots.
Oak's `SimpleMountInfoProvider` resolves a path by scanning every mount, and a
composite root reads every mount's root, so both costs grow with the number of
remote enterprises; within one mount the lookup is a sorted-set search over its
namespace roots. Listing the children of a node above a mounted namespace (`/`,
`/oak-chain` or a shard level) still scans every mounted namespace root once
(`MountInfo.isDirectlyUnder`), linear in the total number of remote namespaces.

## Garbage collection

Each validator runs Oak's online revision GC on its own segment store. GC is
member-local and has nothing to do with payments or Ethereum: there is no vote,
no replicated decision and no HTTP trigger. Members' stores already differ
physically (segment ids are random), and GC does not change the content, so
there is nothing to agree on.

- **What runs.** Oak's `FileStore.tailGC()` and `fullGC()`: estimation,
  compaction, then cleanup of segments older than `retainedGenerations`. Tail GC
  runs every tail interval (daily) and full GC every full interval (weekly), on
  a dedicated daemon thread, one run at a time. A slot that falls due for both
  runs full GC only. Oak's guards stay on: a run is skipped when estimation finds
  too little growth, when memory is low, or within `oak.gc.backoff` (10 hours)
  of the last successful run.
- **Staggered.** Runs happen in wall-clock slots. Member *i* of *n* (its
  `aeron.cluster.nodeId` and the configured Aeron membership; 0 of 1 without
  Aeron) runs at an offset of *i* × interval / *n*, so with the defaults three
  members run at 00:00, 08:00 and 16:00 UTC and at most one compacts at a time.
  Slots are anchored to the clock, not to start-up, so restarts keep the stagger;
  the first run is the first slot at least 15 minutes after start-up. A run
  waits until genesis is committed (it is recorded as skipped until then).
- **Writers are not stalled.** Replicated writes apply on Aeron's service thread
  and need the store's head. Oak's last compaction phase can force its way in by
  blocking all writers for up to `forceTimeout` seconds (Oak's default is 60).
  The validator sets it to 0, which Oak treats as "never force": a compaction
  that cannot catch up with concurrent commits after its retries gives up,
  cleanup still runs, and the next slot tries again. Merges keep landing during
  compaction.
- **Remote readers.** Every compaction, tail or full, starts a new generation,
  and cleanup removes non-compacted segments `retainedGenerations` generations
  old. A head that another cluster has mounted therefore stays readable for
  about `readerWindowMs` = shorter interval × (`retainedGenerations` − 1), one
  day with the defaults. `GET /v1/federation` publishes it in its `gc` block
  (`retainedGenerations`, `tailIntervalMs`, `fullIntervalMs`, `readerWindowMs`).
  A mount refreshes far more often (federation `poll.ms`), and a read that
  still hits a removed segment answers `503 mount_stale` and refreshes.
- **Status.** `GET /v1/gc/status` returns `{"segment": …, "binary": …}`. `segment` holds
  the settings, the member index, count and offset, the head's GC generation
  (`full`, `generation`, `compacted`), Oak's current phase (`oakStatus`), the run
  in progress, the last tail and full run (start and finish times, `completed`,
  `skipped`, `failed` or `cancelled`, reclaimed bytes, store size before and
  after, and the reason or error) and the next tail and full run. `binary` is
  `null` until binary GC reports.

Shutdown cancels a run in progress through Oak's own cancellation before the
store closes. Oak records each cleanup in `gc.log` in the store directory.

## Binary garbage collection

Binary GC reclaims blob-store space for binaries that no content references any more. It
runs without payment, votes or an HTTP trigger, and is on by default.

1. **Reference stamps.** Every replicated write that stores a binary records it in
   the replicated binary index (`/:oak-chain-binaries/<aa>/<bb>/<sha-256>`) and
   stamps the entry with the write's log position (`refPosition`) and cluster time
   (`refTime`). Binaries small enough to be inlined in their blob ID are not
   indexed.
2. **Mark (leader).** Every `interval.ms` of the binary GC configuration, the leader reads its
   applied watermark and the index from one root, flushes and collects the blob
   references of its segment store (every generation it still retains), and
   proposes `BINARY_RELEASE` entries (template 118, at most 1000 ids each) for index
   entries that nothing references, last referenced before the watermark entry and
   longer ago than `grace.ms`.
3. **Release (every member).** Applying the release removes each listed entry that
   still exists and was last referenced before the mark, in one merge with the
   applied watermark; entries referenced since are skipped. Replay below the
   watermark skips the release, like every other store command.
4. **Delete (every member, local).** After `delete.delay.ms`, on its
   own thread, each validator deletes its DataStore record of every released
   binary, unless the binary was referenced again, its record was modified after
   the mark's grace bound (an upload of the same bytes on its way to the log), or
   the validator does not hold it. Validators that share a bucket find most records
   already deleted by another member and count them as `absent`. Failures are
   logged and counted, never retried and never affect replicated state.

Bytes leave a deleted binary only after Oak's segment GC has dropped the
generations that still reference it: typically two full compactions with cleanup.

`GET /v1/gc/status` reports it under `binary` (null when disabled): settings, `nextMarkAt`, `lastMark` (`at`, `markedAtPosition`,
`references`, `candidates`, `proposed`, `error`), `lastRelease` (`at`, `position`,
`markedAtPosition`, `released`, `skipped`) and `deletes` (`ok`, `failed`,
`pending`, `skippedRecent`, `skippedReferenced`, `absent`).

## Build and test

```sh
mvn -B -ntp -pl oak-segment-consensus -am verify -DskipITs
```

This runs the module and dependency unit tests, packaging, license (RAT) and
bundle baseline checks; CI runs it on JDK 25. It does not exercise a live
cluster. A fresh build needs at least the `package` phase, because
`oak-shaded-guava` produces its relocated artifact there.

For a build whose JAR you will cite as evidence, start from a clean checkout and
stamp the source revision into the manifest:

```sh
test -z "$(git status --porcelain)"
mvn -B -ntp -pl oak-segment-consensus -am verify -DskipITs \
  -Doak.source.revision="$(git rev-parse HEAD)" -Doak.source.dirty=false
```

The manifest then records the Somarc version, the pinned Apache revision, the
source revision and dirty state; unstamped builds say `unrecorded` and `unknown`.
Keep the JAR's SHA-256 with the test record.

The module version is `2.9.0-somarc-SNAPSHOT`, on the Oak `2.9-SNAPSHOT` baseline.
It is a development build, not an Apache artifact or a published Somarc release.
The module is also packaged as an OSGi bundle, but that bundle depends on this
fork's Segment Tar exports and is not a drop-in for stock Apache Oak or AEM.

## Maturity

**Demonstrated:** unit and package gates on JDK 25; a bounded three-validator
mock-mode campaign (39 assertions) in which writes reached `COMMITTED` and the typed
repository state converged on every validator. The
[promotion record](../docs/PRODUCT-PROMOTION.md#validation-record) lists the
evidence and its limits.

The consensus charter's `rebaseline` suite (oak-chain-infra, 13 campaigns, 125
required assertions) passed on one host in mock mode against three validators, with the
strict typed state digest of `/` compared across validators after every fault:
single-follower SIGTERM and SIGKILL with writes committed by the remaining majority;
leader SIGTERM, and leader SIGKILL with six writes in flight (each resolved on every
survivor or none, status answered by the new leader, same-ID retries refused);
quorum loss below a majority (no commit) and recovery; full graceful and SIGKILL
restarts that kept every write and delete and left the digest unchanged; and one effect
per `proposalId` for resends after and during commit. A member SIGKILLed and restarted at
once waits for its Aeron files to go stale and starts on the first attempt.

**Not yet validated:** network partitions, compound or repeated faults, crash windows
inside a single proposal's lifecycle, snapshot bootstrap of an empty member, overload
and long soaks, chain-backed payments and signed-intent binding, cloud storage
storage backends against live buckets, dynamic membership, cross-cluster deployments,
and garbage collection. Status records for proposals still in flight live only on the
validator that accepted them; applied proposals are answered from replicated state.

Each kind of evidence stands on its own: unit tests, bounded multi-validator
convergence, fault and recovery runs, and chain-backed or production evidence. A
pass in one does not establish another. Live-cluster tests follow the
[consensus test charter](https://github.com/somarc/oak-chain-infra/blob/main/modes/mock/validators/tests/CONSENSUS-TEST-CHARTER.md).

## Contributing

See [CONTRIBUTING.md](../CONTRIBUTING.md). Product authority and scope are defined
in the [fork contract](../docs/FORK-MAIN-CONTRACT.md), and upstream Apache changes
arrive through the [sync runbook](../docs/FORK-UPSTREAM-SYNC-RUNBOOK.md).
`oak-auth-web3` and `oak-segment-agentic` are deferred and not part of this product.

## License

[Apache License 2.0](../LICENSE.txt). Keep [NOTICE.txt](../NOTICE.txt) when
redistributing. This is Somarc's downstream distribution, not an official Apache
release.
