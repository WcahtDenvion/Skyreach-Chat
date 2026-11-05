# Skyreach 16-shard batching fabric

Skyreach uses **16 fixed batching shards**. This is a message-routing layer, independent of
WCAHT validator membership. Adding validators does not change a seal's shard and must never
change `BATCH_SHARD_COUNT`; doing so would make historical proofs hard to locate.

## Deterministic route

1. Read the first 64 bits of the random 32-byte `seal_id` as big-endian.
2. `shard = prefix mod 16`.
3. The shard listens on `9400 + shard` on every configured batcher host.
4. Canonical ownership rotates by `shard mod host_count`; the remaining hosts are ordered
   standbys. A sender stops after the first healthy batcher accepts the leaf.

With N5, N6, N7 in that order, shard 0 is canonical on N5, shard 1 on N6, shard 2 on N7,
shard 3 on N5, and so on. All gateways query every host for the seal's one shard. Legacy
`:9300` proof sources remain last in the route during migration.

The batcher enforces its `WCAHT_BATCH_SHARD` value and returns HTTP 409 for a misrouted leaf.
This makes a client/server routing disagreement visible instead of anchoring the wrong shard.

## Capacity

At the current `WCAHT_BATCH_MAX=10000` and one-second interval, 16 fully active shards provide
a theoretical ceiling of 160,000 messages/second (13.824 billion/day). Ten billion/day is
115,741 messages/second, about 72% of that ceiling. Real capacity must still be load-tested
with representative ciphertext, proofs, network latency, and finality.

## Adding a batcher host or validator

A validator is not automatically a batcher. On a selected host:

1. Install the sharded batcher binary, runner, and `skyreach-batcher-shard@.service` template.
2. Provide `/home/ubuntu/skyreach/batcher.env` with the RPC and funded sponsor configuration.
3. Open TCP 9400–9415 and enable all 16 instances.
4. Append the host to `WCAHT_BATCHER_SHARD_HOSTS` on every gateway.
5. Publish the same host order to clients. Add hosts at the end; never renumber shards.
6. Canary one new seal and require one proof source, one confirmed anchor, and 3/3 gateway
   releases before directing production traffic to the host.

## Production work still required for ten billion/day

The current queue and proof map are process memory. Sixteen lanes increase throughput but do
not make that state durable. Before production-scale traffic, replace them with a replicated
queue plus a persistent seal-to-batch index and durable Merkle-batch storage. Relay inboxes and
media blobs also need partitioning, retention/garbage collection, quotas, and load testing.
Until that storage layer is deployed, this is a sharded devnet fabric—not a claim that the
whole chat system can durably retain ten billion messages per day.
