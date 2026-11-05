# Dynamic WCAHT validator discovery

Skyreach treats configured RPC URLs as **bootstrap roots**, not a permanent validator list.
The mobile clients and server-side RPC pool query:

```text
GET <reachable-rpc>/api/cluster/validators
```

That endpoint is backed by WCAHT's live validator set plus gossip-advertised HTTP endpoints.
Every discovered endpoint must then pass its own `/health` check with:

- `status == "ok"`
- `consensus_clock.evm_chain_id == 7789`
- `node.is_voting_validator == true`
- a non-zero `finalized_slot`

Membership is refreshed every 30 seconds. Online validators are added automatically; validators
that leave the advertised set, stop voting, switch chains, or fail health checks are removed from
the active RPC snapshot. The last healthy snapshot is cached so one bootstrap outage does not
erase everything the client already learned. A manually pinned development host bypasses discovery.

## Role boundary

Permissionless validator membership changes **chain/RPC routing only**. It must not automatically
grant a validator a Skyreach role:

- Relays receive ciphertext.
- Batchers spend treasury funds and publish roots.
- Gateways hold one key share and authorize release.
- Directories publish signed contact cards.

In particular, automatically selecting arbitrary validators as gateways would let Sybil validators
collect enough shares to defeat the threshold design. Dynamic Skyreach service membership therefore
requires an authenticated, staked service registry. Until that registry is implemented, the existing
replicated service set remains deliberately separate from permissionless WCAHT discovery.

## Operational rollout

The Android client starts discovery when the app starts. iOS refreshes lazily before a chain read.
Batchers and gateways use `WcahtRpcPool`; `WCAHT_RPC_URLS` supplies bootstrap URLs and `WCAHT_RPC`
remains a single-URL fallback. A service refresh is safe, but deploying a new gateway/batcher binary
still requires a drain or durable state because their held shares and proof maps are currently memory
resident.
