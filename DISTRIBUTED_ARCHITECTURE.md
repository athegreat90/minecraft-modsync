# Distributed architecture

```mermaid
flowchart LR
  A["Host A: scanner + read-only Crafty storage"] -->|"outbound HTTPS / agent identity"| B["Host B: ModSync API"]
  C["Host C: CLI + local Minecraft instance"] -->|"HTTPS / user and device identity"| B
  B --> D[("Private MariaDB")]
  B -->|"HTTPS metadata"| M[Modrinth]
  B -.->|"HTTPS metadata, optional"| CF[CurseForge]
  C -->|"HTTPS verified artifacts"| CDN[Official Modrinth CDN]
```

A and C never connect to each other. Only B talks to MariaDB. A runs no listener. All network endpoints are explicit configuration; stable application identities are UUIDs, never addresses or paths.

Hosts, agents and logical Minecraft servers are separate records. An administrator assigns a server to an agent and a local mapping alias. Transfer increments ownership generation and resets that generation's submission sequence. Prior committed snapshots and manifest revisions remain. Similar file inventories never merge server identities.

An inventory has a scan UUID, generation, sequence, timestamp, digest and expected entry count. B stages idempotent indexed batches, rejects conflicting retries and commits only a complete unique filename set with the expected digest. A keeps pending state until it receives the committed acknowledgement. Stale submissions cannot replace newer accepted state. Identical successful rescans refresh inventory freshness through authenticated confirmations without resending entries.

A lost enrollment acknowledgement can be retried using the same still-valid token and same agent UUID; this replaces that enrollment's undelivered credential. The token cannot enroll a different UUID. Routine reconnection uses the agent credential; it never requires the enrollment token.

Client devices belong to users. Profiles belong to users, not devices. New clients register separate UUIDs and retrieve existing profiles. Endpoint updates preserve local identities; a different control-plane UUID requires explicit trust and clears old endpoint credentials.

The deterministic integration harness uses separate A-B and C-B networks and separate filesystems. It provides a trusted fixture CA, synthetic Modrinth API/CDN, independent MariaDB restore target and replacement backend. The harness is implemented but has not executed in the current sandbox.

## Update jobs

Jobs flow server to agent by polling only: the agent claims (`POST /api/v1/agent/update-jobs/claim`, every 30 s when updates are enabled locally) and reports (`POST /api/v1/agent/update-jobs/{id}/reports`). Each claim gets a new fence; reports with an old fence or assignment generation are refused. One job per server can be unfinished, a job never moves to another agent, and neither side holds a database transaction across downloads. The resulting inventory goes through the normal snapshot commit, so publication and client sync need nothing new.

## Inventory feedback loop

Host A uploads server snapshots; Host B can publish a new manifest automatically under the server's policy; Host C polls the published revision, installs approved changes into the registered instance and uploads its own verified inventory (`POST /api/v1/client/inventory`); Host B computes coverage from that stored state only. A and C still never talk to each other, and neither touches MariaDB. The integration harness ends with this loop: an approved client-required mod appears on Host A, is published automatically, is installed by the Host C client into its instance and shows as `UP_TO_DATE` in the Host B coverage matrix.
