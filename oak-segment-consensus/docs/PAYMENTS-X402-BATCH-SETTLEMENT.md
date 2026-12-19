# Paying for writes with x402 batch-settlement

Status: design decided, no code yet. Written against `trunk` at `f775d48993` on 2026-12-18.

Decided by the owner on 2026-12-18:
- writes are paid from a prepaid channel, not per write on chain;
- the price is in USDC;
- the validators speak x402 v2 and verify payments themselves;
- no smart contract that we deploy, own, upgrade or keep funds in;
- decisions D1 to D11 as recorded in [section 6](#6-decisions).

Earlier x402 memos are background only.

Each claim is marked **[checked]** (read in source, spec or on chain, see [Evidence](#evidence)) or
**[inferred]** (follows from checked facts, not yet tested).

Terms:
- **Channel:** a payer's USDC escrow in the shared contract.
- **Voucher:** the payer's signature on a running total.
- **Watermark:** `chargedCumulativeAmount`, the total we have actually charged on a channel.
- **Corrective 402:** the spec's reply when a client's running total is out of step with ours. It carries
  our state and the client's last voucher, so the client can resynchronize.
- **Self-managed:** the spec's mode in which the resource server, here the cluster, keeps channel state and
  decides when to claim.

## 1. Why change

### 1.1 How a write is paid today

- **Payment:** the client pays `ValidatorPaymentV5` (repo `oak-chain-smart-contracts`) in ETH for one
  proposal. The contract records `msg.sender` as payer and refuses a second payment for the same proposal
  (`usedProposals`). **[checked]**
- **Admission:** the write API only checks the format of `ethereumTxHash` (`WriteProposalHandler.java:410-439`).
  **[checked]**
- **Verification:** a verifier stage on the leader looks the payment up by proposal id and re-queues the
  proposal until the payment exists and is confirmed. It requires `amount > 0` and payer == wallet
  (`ProposalQueueManagerOptimized.java:2089,2105`). On mainnet it waits for the `finalized` tag
  (`EventDrivenEvmBridge.java:430`). **[checked]**
- **Replication:** `ethereumTxHash` and `confirmedBlockNumber` ride in the replicated command. Apply re-checks
  payment mode, admission, term and the envelope signature, but not the payment
  (`MessageDispatcher.java:429-440`). **[checked]**

### 1.2 What Ethereum does today

- **Finality (measured 2026-12-18):**

  | Network | `finalized` behind head | `safe` behind head |
  |---|---|---|
  | Mainnet | 984 s (82 blocks) | 600 s |
  | Sepolia | 1,116 s (88 blocks) | 732 s |

  Slots are 12 s. No published fork shortens finality: Glamsterdam's EIP list has no slot-time change, and
  EIP-7782 (shorter slots) is still a draft. **[checked]**
- **Cost of paying on chain per write:** each write would wait about 16 minutes on mainnet before admission.
  **[inferred]**
- **Admitting earlier is unsafe:** admitting at `safe` or after a few confirmations means a reorg can void
  the payment of a committed, replicated write. **[inferred]**

## 2. Requirements

- **R1:** no contract of ours, as decided above.
- **R2:** after a channel is funded, a paid write is admitted without waiting for the chain.
- **R3:** every member re-checks the charge when it applies the write, with the same result on every member.
- **R4:** standard x402 v2 clients can pay, using the PAYMENT-REQUIRED, PAYMENT-SIGNATURE and PAYMENT-RESPONSE
  headers.
- **R5:** a leader change loses no payment state.
- **R6:** deletes are paid on the same rail as writes.
- **R7:** mock mode runs the same code, and only the chain is simulated.
- **R8:** the trust model stays as today: crash faults, not Byzantine members.

## 3. The rail: `x402BatchSettlement`

x402 v2 defines the `batch-settlement` scheme for exactly this case. Its spec names cases where "block
confirmation time is incompatible with HTTP response latency".

**How the scheme works [checked]:**
- The client deposits USDC into a channel once.
- Each request then carries a voucher: an EIP-712 signature over `(channelId, maxClaimableAmount)`, the
  running total the payer has authorized.
- The server later claims up to the latest voucher on chain, in batches, and `settle` sweeps claimed funds
  to the receiver.

**The contract is hands-off [checked]:**
- `x402BatchSettlement` lives at the canonical address `0x4020074e9dF2ce1deE5A9C1b5c3f541D02a10003` on both
  mainnet and Sepolia.
- It has no owner, proxy, upgrade path or pause. Its constructor only sets the EIP-712 domain, and it
  imports only OpenZeppelin libraries and its own collector interface.
- The EIP-1967 implementation and admin slots are zero on both networks.
- **Mainnet:** Sourcify reports an exact creation and runtime match (verified 2026-10-05).
- **Sepolia:** its runtime bytecode equals mainnet's except for 35 bytes, all inside the compiler's
  immutable slots (chain id and domain separator).
- The verified source equals `main` of `x402-foundation/x402`. The GitHub commits API lists one commit for
  that file (`84ffb6412a`, PR #1950, 2026-05-15), and the Cantina audit of May 2026 links its fixes into
  that PR. I could not extract the audit's severities from the PDF.
- `ERC3009DepositCollector` (`0x4020806089470a89826cB9fB1f4059150b550004`) is byte-identical on mainnet,
  Sepolia and Base. The x402 contracts README lists the Base copy, but no copy is Sourcify-verified.
- That README's deployment table does not list Ethereum mainnet or Sepolia, although the code is there. So
  we rely on the bytecode, not on who deployed it.

**Who may call what [checked]:**
- `deposit()` is permissionless: anyone can submit a payer's EIP-3009 authorization through the collector.
- `settle(receiver, token)` is permissionless and pays only `receiver`.
- `claim` must come from `receiver` or `receiverAuthorizer`. `claimWithSignature` can be relayed by anyone
  holding a `receiverAuthorizer` signature.

**Rules that shape the design [checked]:**
- **Channel id:** the EIP-712 hash of the channel config, under a domain that includes the chain id **and**
  the contract address.
- **Replay protection:** vouchers carry no nonce; the running total protects against replay. A claim row
  that does not raise `totalClaimed` is a silent no-op.
- **One bad row sinks the batch:** a row above the channel balance reverts the whole batch
  (`ClaimExceedsBalance`).
- **No RPC for EOA vouchers:** a channel whose `payerAuthorizer` is an EOA is verified by ECDSA recovery
  alone.
- **Strict signature form:** the contract accepts only 65-byte signatures with low `s` and `v` of 27 or 28
  (Verification Rule 6).
- **Withdrawals:** `withdrawDelay` is 15 minutes to 30 days. A payer who has called `initiateWithdraw` can
  `finalizeWithdraw` after the delay, and any vouchers left unclaimed by then are lost to the server.
- **Zero prices don't work:** every paid request must raise the running total, and a zero-price route
  cannot be satisfied (Rule 10).

**Client SDKs [checked]:**
- TypeScript, Go and Python implement `batch-settlement`. The TypeScript facilitator accepts `eip155:*` and
  ships default USDC entries for `eip155:1` and `eip155:11155111`.
- The x402 Java SDK is v1 only (`X-PAYMENT`, `exact`), so the validators implement the scheme themselves.
- We already compute EIP-712 digests (`OakEnvelope`) and recover signers (`EthereumSignatureVerifier`, web3j),
  which already enforces low `s` (line 155). **[checked]**
- But that verifier turns `v` 0/1 into 27/28 (lines 139-141). Voucher checks must not, or we would admit
  vouchers the contract refuses to claim. **[checked]**

## 4. Proposed design

The cluster is the scheme's self-managed server and verifies payloads itself. Channel state is part of the
replicated repository. Chain facts enter the log only as explicit observations.

### 4.1 Payment terms in the charter

The replicated charter (`federation/Charter.java`) already pins mode and chain id **[checked]**. It would also
pin:
- the `x402BatchSettlement` and collector addresses;
- `receiver`, `receiverAuthorizer` and `token` (USDC);
- `withdrawDelay`;
- for each operation, a price ceiling (the `amount` in PAYMENT-REQUIRED) and the actual charge rule. A flat
  price makes the charge equal the ceiling.

Every price must be above zero (Rule 10). Every member then builds identical requirements and checks charges
against the same terms. **[inferred]**

Every paying cluster commits a charter, standalone clusters included (D11). Today only federated clusters
have one: a standalone cluster reports `charter: null` at `/v1/federation` **[checked]**. Phase 1 therefore
commits a charter on a standalone cluster too, once, after genesis: the static registry, mode and chain id,
plus the terms above. `/v1/blockchain/config` publishes the terms from the charter. Genesis carries no terms;
since 2.4.0 it sends readers to `/v1/blockchain/config` for them, so a change of rail needs no new genesis.

### 4.2 Channel state is replicated content

For each channel, a hidden node (for example `:payments/channels/<channelId>`) holds:
- the channel config;
- the watermark, plus the latest voucher (`signedMaxClaimable`, `signature`);
- the last chain observation: `balance`, `totalClaimed`, `withdrawRequestedAt`, `refundNonce`, block number
  and block hash.

These are the per-channel fields the spec lists for a self-managed server **[checked]**. Stored in the
repository, they survive leader changes and restarts with no extra store (R5). Wallet writes and GC must not
touch the node. **[inferred]**

### 4.3 Replicated commands

**Paid mutation** (write or delete, plus its voucher). Apply checks, purely from the command and replicated
state:
1. The config hashes to the `channelId` under the charter's chain id and contract address.
2. The config matches the charter's `receiver`, `receiverAuthorizer`, `token` and `withdrawDelay`.
3. The channel's payer is the proposal's wallet.
4. The voucher signature recovers to `payerAuthorizer`, in the contract's exact form: 65 bytes, low `s`,
   `v` of 27 or 28.
5. `maxClaimableAmount == watermark + ceiling`. Then `charge ≤ ceiling`, and the new watermark is
   `watermark + charge`.
6. The new watermark is at most the observed `balance`, and the observed `withdrawRequestedAt` is 0.

If all pass, the content change and the new watermark are written in **one** NodeStore commit, which needs a
change to `applyWrite`. Otherwise it is a deterministic rejection that skips the entry on every member, as
`MutationRejectedException` does today (`MessageDispatcher.java:534`). This meets R3 with no RPC in apply.
**[inferred]**

How the voucher is bound to one write:
- The voucher signs only `(channelId, maxClaimableAmount)`. The write is bound by the wallet's proposal
  signature, and both travel in one command.
- A voucher can be spent only once: the next write's voucher must name a higher running total.
- Two writes racing on one channel resolve in log order, and the second is rejected. The spec requires
  per-channel serialization; the log provides it.
- Under R8 this is sufficient. A faulty leader could attach a voucher to a different not-yet-applied
  proposal from the same wallet. That would charge the wallet once, for a write it did sign. **[inferred]**

**Chain observation**, written by the leader. It records a channel's on-chain state with its block number and
hash. The two directions need different depths:
- **Withdrawal requests** are observed near the head (`latest`). A withdrawal request that a reorg later
  undoes only means we stopped charging that channel early, so reading at the head is safe. Reading at
  `finalized` is not: with `withdrawDelay` at its 15-minute minimum, the payer could finalize before we
  noticed.
- **Deposits and balances** count only at `finalized` (D2).

Members verify every observation by quorum attestation (D1). Each member reads the chain through its own
RPC and signs what it saw. The leader appends the observation with a quorum of signatures, and apply checks
them. **[inferred]**

The leader watches for `WithdrawInitiated` events on our channels and also polls every 5 minutes, in case an
event is missed (D9). An observed withdrawal request stops further charges on that channel and triggers a
claim.

### 4.4 Admission over x402 v2

- A write or delete without PAYMENT-SIGNATURE gets 402 with PAYMENT-REQUIRED, built from the charter.
- With a voucher, the leader pre-checks against replicated state, using the apply checks of 4.3. On a
  mismatch it sends the corrective 402. The command is appended only if the pre-check passes.
- After apply, the response carries PAYMENT-RESPONSE: `transaction` is `""`, plus `chargedAmount` and
  `channelState`. **[checked shape]**
- **Each paid write answers after commit and apply (D6).** Clients sign each next voucher from the previous
  response, and the pre-check sees only applied state. So a channel has at most one paid write in flight,
  and a client that wants parallel writes opens more channels. **[inferred]**
- The verifier stage that re-queues proposals until a payment confirms (`ProposalQueueManagerOptimized`,
  pipeline at lines 63–69) is no longer needed for funded channels. **[inferred]**
- A **deposit** payload funds or tops up a channel. We relay it, as x402 clients expect, and also accept a
  deposit the client submitted itself (D3). The first write on a new channel waits until the deposit is
  finalized (D2); later writes do not wait, and a client that tops up before running out never waits.
- **Signers:** we accept vouchers signed by an EOA `payerAuthorizer` only (D5), which needs no RPC. This is
  the standard TypeScript client's default **[checked]**, and a smart-wallet payer can still name an EOA
  session key as `payerAuthorizer`.

### 4.5 Claims, settlement and refunds

**Claims.** The leader runs the claim strategy:
- claim when the unclaimed amount passes a threshold;
- claim at once when a withdrawal request is observed;
- otherwise claim periodically.

It signs `ClaimBatch` with the `receiverAuthorizer` key, simulates the batch, drops rows that would exceed a
channel's balance (the spec's split-and-isolate rule), then submits `claimWithSignature` and `settle`. Every
validator holds that key, and the same EOA pays gas from a small ETH balance (D4).

**What the key can do if stolen [checked]:** claims only update accounting, `settle` pays only the
channel's fixed `receiver`, and refunds pay only the channel's `payer`. So the worst a thief can do is refund
unclaimed balances to payers, or claim up to what payers already signed for, into our own receiver. It
cannot redirect funds. The ETH for gas is the only balance at risk.

**Settlement.** `settle` pays the `receiver`, which can be a cold address that never signs anything in this
flow. **[checked: settle permissionless]**

**After a failover:**
- A new leader re-claims from replicated state. Rows that do not raise `totalClaimed` are no-ops, so this is
  safe.
- If two leaders briefly submit with one key, their transactions collide on nonces and waste gas. No funds
  are lost. **[inferred]**

**Withdrawal window.** We offer a 7-day `withdrawDelay` (D8), so a weekend of broken claiming still leaves
time to claim.

**Refunds.** We support cooperative refunds (D10). A refund payload returns a payer's unclaimed balance at
once, without the 7-day wait. The leader signs `Refund` with the same key and submits `refundWithSignature`,
claiming first as the spec's refund flow requires.

### 4.6 Mock mode

The same voucher, watermark and apply path runs with real signatures. Only observations are simulated: a
deposit is credited at once, and settlement reports `simulated` as it does today.

`PaymentModeBinding` records the payment mode and chain id when a store is created, and refuses to open the
store in another mode. So a mock store never becomes a chain store. **[checked: binding; inferred: fit]**

### 4.7 Existing stores

The new rail applies to new stores only (D7). Stores paid through `ValidatorPaymentV5` keep their history
and are not migrated. Today `PaymentModeBinding` records only mode and chain id, which are the same for a V5
store and an x402 store on Sepolia. So the binding will also record the payment rail, and a V5 store will
refuse to open under x402.

### 4.8 What retires

- `ValidatorPaymentV5`, and its ETH price of 0.001 per write and per delete.
- The proposal-id payment lookup in the EVM bridges.
- `ethereumTxHash` on the write and delete APIs.
- The re-queue loop in the verifier stage.

This supersedes the "writes and deletes stay paid through the ETH contract" decision in
`GC-AND-PAID-DELETES.md`. That note's size-aware pricing (its D4) fits the ceiling-and-charge rule of 4.1.
**[inferred]**

## 5. Liabilities that remain

No contract of ours remains. These remain:
- **A hot `receiverAuthorizer` key on every validator** (D4), needed to claim within the 7-day window. If
  stolen, it cannot redirect funds (4.5).
- **Gas:** a small ETH balance on that key, to pay for relayed deposits, claims, settle and refunds.
- **USDC issuer risk:** Circle can pause the token or blacklist any address, including the receiver.
- **Immutability cuts both ways:** a bug in `x402BatchSettlement` cannot be patched by anyone; moving off it
  means new channels.
- **Trust in RPC** for observations, reduced by quorum attestation (D1). It works best if members use
  different RPC providers.
- **Spec churn:** x402 v2 changes weekly; for example, a new `transaction-proof` payment method merged on
  2026-12-16. We pin the spec revision we implement.

## 6. Decisions

Decided by the owner on 2026-12-18. The alternatives considered are listed after each decision.

| | Decision | Why | Alternatives considered |
|---|---|---|---|
| D1 | Observations count only with a quorum of member attestations, verified on apply | No single RPC is trusted, and apply stays deterministic | Followers audit after commit and can only alarm; leader-only on Sepolia |
| D2 | A deposit counts at `finalized` | No reorg can undo it; the ~16-minute wait comes once per deposit, not per write | `safe`; on inclusion with re-broadcast |
| D3 | We relay deposits, and also accept client-submitted ones | Standard x402 clients expect the relay; the gas wallet exists anyway | Relay only; clients only |
| D4 | The `receiverAuthorizer` key is on every validator and also pays gas | Any leader can claim right after a failover; a stolen key cannot redirect funds | A separate claim service; a multisig (a contract we would administer) |
| D5 | EOA `payerAuthorizer` only | Checked on apply with no RPC; the default of the standard client | Also EIP-1271 smart wallets |
| D6 | Each paid write answers after commit and apply | Simplest; nothing is lost on failover | A leader-side reservation per channel |
| D7 | The new rail applies to new stores only; the binding records the rail | V5 history stays intact, and no in-place migration is needed | A charter amendment |
| D8 | `withdrawDelay` is 7 days | Survives a weekend of broken claiming; refunds give payers a quick exit | 1 day; 30 days |
| D9 | `WithdrawInitiated` event subscription, plus a 5-minute poll | Charges stop within seconds; the poll catches missed events | Poll only |
| D10 | Cooperative refunds are supported | Payers' quick exit; standard clients may send refund payloads | No refunds |
| D11 | Every paying cluster commits a charter, standalone clusters included | One replicated, immutable source of terms for every cluster, published at `/v1/blockchain/config`, where genesis 2.4.0 sends readers | Terms in node configuration on standalone clusters; deciding in phase 1 |

## 7. Phases

1. **Mock:**
   - a charter on every paying cluster, standalone included (D11);
   - charter terms, replicated channel state, the paid-mutation command with its apply checks, and the x402
     headers;
   - quorum-attested observations, with simulated chain reads;
   - the store binding records the payment rail (D7);
   - live charter tests on the mock cluster.
2. **Sepolia:**
   - observations read from the chain: deposits at `finalized`, withdrawal requests by event plus poll;
   - relayed and client-submitted deposits;
   - claims, settle and refunds;
   - the claim key on every validator, funded with Sepolia ETH.
3. **Mainnet:** after Sepolia evidence.
   - Glamsterdam has run on Sepolia since 2026-10-06, and mainnet clients do not schedule it yet.
   - It changes how chain data is verified (light-client headers carry only the execution block hash) and
     what an included transaction means (gas repricing). So observation code must also be exercised on
     whichever fork mainnet runs at the time.

## Evidence

All read on 2026-12-18.

- **Contract source:** `x402-foundation/x402@60254227619f`, `contracts/evm/src/x402BatchSettlement.sol`
  (lines 85 `MIN_WITHDRAW_DELAY`, 200 `deposit`, 270 `claimWithSignature`, 297 `settle`, 442
  `getChannelId`, 515–532 claim processing) and `periphery/*.sol`; `contracts/evm/audits/cantina_x402_may2026.pdf`.
- **File history:** GitHub API
  `repos/x402-foundation/x402/commits?path=contracts/evm/src/x402BatchSettlement.sol` lists only
  `84ffb6412a`.
- **Spec:** `specs/schemes/batch-settlement/scheme_batch_settlement{,_evm}.md`. Sections cited: Authorizer
  roles, Request Processing, Verification Rules 6–14, Claim & Settlement Strategy, Recovery After State
  Loss, Security and Trust.
- **Sourcify:** `https://sourcify.dev/server/v2/contract/1/0x4020074e9dF2ce1deE5A9C1b5c3f541D02a10003`
  returns `match` for creation and runtime. Chain 11155111 returns no record.
- **On chain:** `eth_getCode` and `eth_getStorageAt` (EIP-1967 slots) against
  `ethereum-rpc.publicnode.com`, `ethereum-sepolia-rpc.publicnode.com` and `mainnet.base.org`.
- **Finality:** `eth_getBlockByNumber` for `latest`, `safe` and `finalized` on mainnet and Sepolia.
- **SDKs:** `typescript/packages/mechanisms/evm/src/{batch-settlement/constants.ts,defaultAssets.ts}`,
  `batch-settlement/facilitator/scheme.ts:94` and `java/src/main/java/org/x402/server/PaymentFilter.java`.
- **Network facts:** the fact sheet "Ethereum payment reality, Dec 2026" (Studio artifact
  `a_285d429fc2600905b625`).
- **This repo at `f775d48993`:** the files and lines named inline above.
- **`ValidatorPaymentV5.sol`:** in `somarc/oak-chain-smart-contracts`, not in this repo.
