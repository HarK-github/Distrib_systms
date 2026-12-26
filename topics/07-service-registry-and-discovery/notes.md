# Topic 07: Service Registry, Service Discovery & Leader–Workers Integration

> **Source Context:** Notes synthesized from Lectures 8 & 9 (*Service Registry, Service Discovery & Leader–Workers Integration*), extending our ZooKeeper-based cluster from pure Leader Election (Topics 04–06) into a decoupled **Leader–Workers architecture** with dynamic service registration, live address discovery, and distributed race-condition handling.

---

## Table of Contents
1. [Why Service Discovery Matters](#1-why-service-discovery-matters)
2. [ZooKeeper Data Model & Discovery Flow](#2-zookeeper-data-model--discovery-flow)
3. [Peer-to-Peer vs. Leader–Workers Topology](#3-peer-to-peer-vs-leaderworkers-topology)
4. [Clean Architecture & Separation of Concerns](#4-clean-architecture--separation-of-concerns)
5. [`ServiceRegistry` Mechanics & Distributed Race Conditions](#5-serviceregistry-mechanics--distributed-race-conditions)
6. [Extra Real-World Context](#6-extra-real-world-context)
7. [Grouped Lecture Screenshots Reference](#7-grouped-lecture-screenshots-reference)

---

## 1. Why Service Discovery Matters

For nodes in a distributed cluster to communicate over a network, each caller needs the target node's **network address** (`host:port`, such as `http://192.168.1.12:8081`). How clusters obtain those addresses falls into three approaches:

1. **Static Configuration Files:** Hardcoding IP addresses and ports in `.properties`, `.yaml`, or JSON config files deployed alongside each application.
   - **Why it fails:** In modern cloud/container environments, instances scale up and down dynamically, crash and restart on new hosts, or get reassigned IPs. Every membership change breaks stale config files and requires editing, re-deploying, or restarting nodes.
2. **Configuration Management Tools (Chef, Puppet, Ansible):** Centralizing host lists and pushing updated config files across servers.
   - **Why it still falls short:** Even when automated, config management typically relies on periodic pushes or manual inventory updates—it is far too slow and rigid for sub-second container autoscaling or sudden node crashes.
3. **Automated Service Registry & Discovery (ZooKeeper):** Nodes **automatically register** their live addresses upon startup and **automatically disappear** when they crash, while interested peers or Leaders **subscribe to live membership updates**.

> **Bootstrapping Note (The Chicken-and-Egg Boundary):** Dynamic service discovery does not eliminate static configuration entirely. Every node still needs to know **where ZooKeeper itself lives** (e.g., `ZOOKEEPER_ADDRESS = "localhost:2181"` or an ensemble host list) via static config, environment variables, or configuration management. Once connected to ZooKeeper, all worker/service addresses are discovered dynamically.

---

## 2. ZooKeeper Data Model & Discovery Flow

To build a Service Registry on top of ZooKeeper, we map cluster membership directly onto a two-level ZNode hierarchy:

```mermaid
flowchart TD
    Root["/service_registry (PERSISTENT ZNode)"] --> Z1["znode_1 (EPHEMERAL_SEQUENTIAL) - data: address1"]
    Root --> Z2["znode_2 (EPHEMERAL_SEQUENTIAL) - data: address2"]
    Root --> Z3["znode_3 (EPHEMERAL_SEQUENTIAL) - data: address3"]
    Root --> Z4["znode_4 (EPHEMERAL_SEQUENTIAL) - data: address4"]
```

### Why These ZNode Types?
- **Parent `/service_registry` (`CreateMode.PERSISTENT`):** Must outlive individual nodes—even if every worker restarts or crashes, the registry namespace stays intact (or is safely created on first startup). Stores no application address itself.
- **Children `znode_1`, `znode_2`, ... (`CreateMode.EPHEMERAL_SEQUENTIAL`):**
  - **Ephemeral:** Tied to the registering node's ZooKeeper session. If a worker crashes, gets killed, or loses its network connection past `SESSION_TIMEOUT`, ZooKeeper automatically deletes its child ZNode—preventing stale/dead IP addresses from lingering in the registry.
  - **Sequential:** Even though **ordering does not matter** for service discovery (unlike leader election), appending a monotonic sequence number (e.g., `/service_registry/n_0000000001`) **guarantees unique ZNode names** with zero naming collisions when multiple nodes register concurrently.
  - **Payload (`metadata.getBytes()`):** Each child ZNode stores the node's reachable address (e.g., `"http://localhost:8081"` or `"10.0.0.5:8080"`)—or any other per-node metadata/configuration—as a byte array.

### How a Node Discovers Addresses (From the Lecture Slides)

```mermaid
flowchart LR
    N2["Discovering Node"] -->|"1. getChildren()"| SR["/service_registry"]
    SR -->|"returns [znode_1, znode_2, znode_3, znode_4]"| N2
    N2 -->|"2. getData() on each child"| Z1["znode_1 (address1)"]
    N2 -->|"2. getData() on each child"| Z2["znode_2 (address2)"]
    Z1 -->|"3. returns Address 1 bytes"| N2
```

1. **Discover child ZNodes (`getChildren()`):** A node interested in cluster addresses calls `zooKeeper.getChildren("/service_registry", this)`, obtaining the list `[znode_1, znode_2, znode_3, znode_4]` and attaching a watch (`this`) for future `NodeChildrenChanged` events.
2. **Read each ZNode's payload (`getData()`):** It iterates over each child ZNode and calls `zooKeeper.getData(...)` to read the stored address bytes (e.g., `address1`, `address2`, `address3`, `address4`).
3. **React to topology changes (`NodeChildrenChanged`):** Whenever a node joins or crashes, ZooKeeper fires a `NodeChildrenChanged` event to any watching node so it refreshes its cached address list.

---

## 3. Peer-to-Peer vs. Leader–Workers Topology

How nodes use `/service_registry` depends on the cluster communication pattern:

```mermaid
flowchart LR
    subgraph P2P["Peer-to-Peer (All Nodes Discover All)"]
        P_A["Node A (Register + Watch)"] <-->|"discover & talk"| P_B["Node B (Register + Watch)"]
        P_B <-->|"discover & talk"| P_C["Node C (Register + Watch)"]
        P_A <-->|"discover & talk"| P_C
        P_A -.->|"getChildren + watch"| SR1["/service_registry"]
        P_B -.->|"getChildren + watch"| SR1
        P_C -.->|"getChildren + watch"| SR1
    end

    subgraph LW["Leader - Workers (Centralized Coordination)"]
        L["Leader (Watches Only - Unregisters Self)"] -->|"watch NodeChildrenChanged"| SR2["/service_registry"]
        W1["Worker 1 (Registers Address)"] -->|"EPHEMERAL_SEQUENTIAL"| SR2
        W2["Worker 2 (Registers Address)"] -->|"EPHEMERAL_SEQUENTIAL"| SR2
        W3["Worker 3 (Registers Address)"] -->|"EPHEMERAL_SEQUENTIAL"| SR2
        L -->|"distributes work"| W1
        L -->|"distributes work"| W2
        L -->|"distributes work"| W3
    end
```

### Key Rules of the Leader / Workers Architecture (Slide Summary)
As outlined on the *Leader / Workers Architecture* slide:
1. **Workers will register themselves with the cluster:** Each worker creates an `EPHEMERAL_SEQUENTIAL` ZNode under `/service_registry` containing its `host:port` address.
2. **Only the leader will register for notifications:** Workers do **not** need to know about each other or watch `/service_registry`. Only the elected Leader registers for `NodeChildrenChanged` updates—eliminating unnecessary $O(N)$ watch notifications across workers.
3. **Leader will know about the state of the cluster at all times and distribute the work accordingly:** Because the Leader maintains a live, updated list of worker addresses via `NodeChildrenChanged`, it always knows which workers are healthy and can route tasks accurately.
4. **If a leader dies, the new leader will remove itself from the service registry and continue distributing the work:** When a Worker gets promoted to Leader, it **must explicitly unregister itself** (`unregisterFromCluster()`) from `/service_registry` so it does not treat itself as a Worker and send work to itself—then immediately register for cluster updates (`registerForUpdates()`).

---

## 4. Clean Architecture & Separation of Concerns

Rather than stuffing HTTP servers, registry logic, and task routing inside `LeaderElection`, we decouple **Leader Election** from **Application Role Behavior** using a callback interface across clean packages/classes:

```mermaid
flowchart TD
    Main["Application / Main (ZooKeeper connection, port arg, lifecycle)"] --> LE["LeaderElection (election + NodeDeleted watch)"]
    Main --> SR["ServiceRegistry (/service_registry + NodeChildrenChanged watch)"]
    Main --> CB["OnElectionAction (implements OnElectionCallback)"]
    LE -->|"invokes callback"| Int["OnElectionCallback interface"]
    Int -.->|"implemented by"| CB
    CB -->|"onElectedToBeLeader(): unregisterFromCluster() + registerForUpdates()"| SR
    CB -->|"onWorker(): registerToCluster(address)"| SR
```

### Component Responsibilities

| Component | Responsibility | What It Does **Not** Do |
| :--- | :--- | :--- |
| **`Application` / `Main`** | Parses CLI port argument (default e.g. `8080`), opens ZooKeeper connection (`connectToZookeeper()`), instantiates `ServiceRegistry` and `OnElectionAction`, passes callback to `LeaderElection`, runs `watchTargetZnode` / `run()` wait loop, and calls `close()`. | Does not implement election math or service-registry watch logic. |
| **`LeaderElection`** | Volunteers in `/election`, watches predecessor `NodeDeleted`, runs `reElectLeader()`, and delegates role activation via `OnElectionCallback` (`onElectedToBeLeader()` or `onWorker()`). | Does not know anything about `ServiceRegistry`, workers, or HTTP ports. |
| **`OnElectionCallback`** *(interface)* | Defines the two lifecycle hooks: `void onElectedToBeLeader()` and `void onWorker()`. | Contains no ZooKeeper or application state. |
| **`OnElectionAction`** | Implements `OnElectionCallback`, holding references to `ServiceRegistry` and the node's `port` (computing `InetAddress.getLocalHost().getCanonicalHostName()` + port). | Does not participate in `/election` ZNode management. |
| **`ServiceRegistry`** | Manages `/service_registry`, registers/unregisters this node's ZNode, caches live worker addresses, and handles `NodeChildrenChanged` events. | Does not manage `/election` or decide who is Leader. |

### Role Transitions via `OnElectionAction`
- **When `onWorker()` fires:**
  - Builds the node's address string (e.g., `String.format("http://%s:%d", InetAddress.getLocalHost().getCanonicalHostName(), port)`).
  - Calls `serviceRegistry.registerToCluster(currentServerAddress)`.
- **When `onElectedToBeLeader()` fires:**
  - Calls `serviceRegistry.unregisterFromCluster()` (a safe no-op if this node started directly as Leader and never registered as a Worker; deletes `currentZnode` if it was promoted from Worker to Leader).
  - Calls `serviceRegistry.registerForUpdates()` so the Leader populates its address cache and subscribes to future `NodeChildrenChanged` notifications.

---

## 5. `ServiceRegistry` Mechanics & Distributed Race Conditions

Because multiple JVM processes execute concurrently on different machines without a shared local lock, `ServiceRegistry` must handle both **local thread synchronization** and **distributed ZooKeeper race conditions**.

### Core Methods of `ServiceRegistry`

| Method | Signature / Behavior | Purpose |
| :--- | :--- | :--- |
| **`createServiceRegistryZnode()`** | Checks `zooKeeper.exists(REGISTRY_ZNODE, false)`; if `null`, calls `zooKeeper.create(REGISTRY_ZNODE, new byte[]{}, ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.PERSISTENT)` inside a `try/catch (KeeperException \| InterruptedException)`. | Ensures `/service_registry` exists at startup. |
| **`registerToCluster(String metadata)`** | Calls `zooKeeper.create(REGISTRY_ZNODE + "/n_", metadata.getBytes(), ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.EPHEMERAL_SEQUENTIAL)` and stores the returned path in `currentZnode` (guarding against duplicate registration if `currentZnode != null`). | Publishes this worker's `host:port` to ZooKeeper. |
| **`unregisterFromCluster()`** | If `currentZnode != null && zooKeeper.exists(currentZnode, false) != null`, calls `zooKeeper.delete(currentZnode, -1)` (and clears `currentZnode = null`). | Removes a promoted Worker from `/service_registry` so the new Leader never routes tasks to itself. |
| **`registerForUpdates()`** | Calls `updateAddresses()` (synchronously fetches initial children + registers `this` as watcher). | Initializes the Leader's address list and starts listening for cluster changes. |
| **`synchronized getAllServiceAddresses()`** | If `allServiceAddresses == null`, calls `updateAddresses()`; returns `allServiceAddresses`. | Provides thread-safe read access to the cached immutable worker address list. |
| **`synchronized updateAddresses()`** | Fetches children with watch, reads each surviving child's data, and replaces `allServiceAddresses` with an unmodifiable list. | Atomically refreshes the Leader's view of live workers. |
| **`process(WatchedEvent event)`** | Checks `event.getType() == Event.EventType.NodeChildrenChanged` (on `REGISTRY_ZNODE`), and invokes `updateAddresses()` inside `try/catch`. | Re-syncs the address list and re-arms the one-time watch on `/service_registry`. |

---

### Distributed Race Condition #1: Concurrent `createServiceRegistryZnode()`

Suppose 4 nodes boot simultaneously when `/service_registry` does not yet exist:
1. Both Node A and Node B call `zooKeeper.exists("/service_registry", false)` and both observe `null`.
2. Both Node A and Node B call `zooKeeper.create("/service_registry", ..., CreateMode.PERSISTENT)`.

**Why local `synchronized` does NOT help:** Node A and Node B run in separate JVMs on separate machines—a Java mutex only synchronizes threads inside a single JVM.

**How ZooKeeper resolves it:**
- ZooKeeper serializes all writes through its leader/quorum consensus pipeline. Only **one** `PERSISTENT` `create(...)` succeeds.
- The losing node receives a `KeeperException.NodeExistsException` (`KeeperException`).
- By catching `KeeperException` in `createServiceRegistryZnode()`, the losing node treats it gracefully as "someone else already created `/service_registry`" and proceeds safely.

---

### Distributed Race Condition #2: Worker Crash Mid-Loop in `updateAddresses()`

```mermaid
stateDiagram-v2
    [*] --> FetchChildren: "zooKeeper.getChildren(REGISTRY_ZNODE, this)"
    FetchChildren --> NextChild: "iterate workerZnode in workerZnodes"
    NextChild --> CheckExists: "stat = zooKeeper.exists(workerFullPath, false)"
    CheckExists --> NextChild: "stat == null (worker died mid-loop -> continue)"
    CheckExists --> ReadData: "stat != null"
    ReadData --> NextChild: "getData() -> append address to temp list"
    NextChild --> PublishList: "loop finished"
    PublishList --> [*]: "allServiceAddresses = Collections.unmodifiableList(addresses)"
```

Look closely at what happens inside `synchronized updateAddresses()`:
1. `List<String> workerZnodes = zooKeeper.getChildren(REGISTRY_ZNODE, this);` fetches a snapshot of children (`[n_0001, n_0002, n_0003]`) and **re-arms the `NodeChildrenChanged` watch**.
2. Suppose **right after** `getChildren(...)` returns, Worker 2 crashes and ZooKeeper deletes `n_0002` before the loop reaches it.
3. If the Leader blindly called `zooKeeper.getData("/service_registry/n_0002", ...)`, ZooKeeper would throw `KeeperException.NoNodeException` and abort updating the entire address list!
4. **The fix (anticipate and recover):** Inside the loop, call `Stat stat = zooKeeper.exists(workerFullPath, false)` first:
   - If `stat == null`, the worker died between `getChildren` and `getData`. We simply **`continue`** to the next child ZNode! (And because the watch on `REGISTRY_ZNODE` was already armed at step 1, ZooKeeper also queues a `NodeChildrenChanged` event.)
   - If `stat != null`, call `byte[] addressBytes = zooKeeper.getData(workerFullPath, false, stat)` and add `new String(addressBytes)` to the temporary `List<String> addresses`. (For extra hardening, catching `KeeperException.NoNodeException` around `getData` handles a crash occurring between `exists` and `getData` too.)
5. Finally, wrap the completed list:
   ```java
   this.allServiceAddresses = Collections.unmodifiableList(addresses);
   ```

> **Core Distributed Systems Lesson:** Unlike single-JVM concurrency—where a mutex prevents races—**distributed race conditions across independent machines cannot be prevented with local locks**. You must design code to **anticipate** stale reads/disappearing nodes and **recover cleanly** (catching `KeeperException`, checking `stat == null`, and continuing).

---

## 6. Extra Real-World Context

### 1. Why `Collections.unmodifiableList(addresses)` and `synchronized` Matter Together
- **Thread safety across `EventThread` and application threads:** `updateAddresses()` is triggered asynchronously by ZooKeeper's `EventThread` inside `process()`, while worker-dispatching threads (HTTP clients, schedulers) call `getAllServiceAddresses()`.
- Marking both `updateAddresses()` and `getAllServiceAddresses()` as `synchronized` ensures memory visibility and prevents callers from reading a half-populated list.
- Returning `Collections.unmodifiableList(addresses)` guarantees **safe publication & immutability**: once `updateAddresses()` swaps the reference `this.allServiceAddresses`, no caller thread iterating over the returned `List<String>` can accidentally call `.add()`, `.remove()`, or `.clear()` and corrupt shared state or trigger `ConcurrentModificationException` while `EventThread` builds a brand-new list on the next `NodeChildrenChanged` event.

### 2. Industry Service Registry & Discovery Alternatives
While ZooKeeper illustrates the core primitives (`PERSISTENT` namespace + `EPHEMERAL` heartbeats + watches), modern production stacks often use dedicated registries built on similar consensus or gossip models:

| System | Consensus / Protocol | Typical Ecosystem |
| :--- | :--- | :--- |
| **Apache ZooKeeper** | Zab (CP — Strong Consistency) | Kafka (legacy), HBase, Hadoop, custom JVM clusters |
| **etcd** | Raft (CP — Strong Consistency, TTL Leases) | **Kubernetes** control plane (`kube-apiserver` state) |
| **HashiCorp Consul** | Raft + Serf Gossip + Health Checks | Multi-cloud microservices, Nomad, DNS/HTTP discovery |
| **Netflix Eureka** | Peer-to-peer async replication (AP — High Availability) | Legacy Spring Cloud / AWS microservices |
| **Kubernetes CoreDNS / Services** | `Endpoints` / `EndpointSlice` watched by `kube-proxy` & CoreDNS | Containerized workloads (abstracts discovery behind virtual ClusterIPs & DNS) |

### 3. Multi-Instance Local Testing (`8080`–`8083`)
When testing this architecture locally on a single machine using the packaged Fat JAR:
- Start multiple JVM instances with distinct port arguments—for example, ports **`8080`**, **`8081`**, **`8082`**, and **`8083`** (`java -jar cluster-node.jar 8080`, `8081`, etc.).
- Each instance joins `/election` AND (if elected Worker) registers `"http://<host>:<port>"` under `/service_registry`.
- **Verify Leader–Workers behavior:**
  - Observe 1 Leader (prints its live worker list of 3 addresses—excluding its own port!) and 3 Workers (each registered under `/service_registry`).
  - **Kill a Worker (e.g., `8082`):** Within `SESSION_TIMEOUT`, ZooKeeper fires `NodeChildrenChanged`; only the Leader logs the updated 2-worker address list.
  - **Kill the Leader (e.g., `8080`):** The next sequential candidate promotes to Leader, calls `unregisterFromCluster()` to remove its own port from `/service_registry`, calls `registerForUpdates()`, and logs the remaining 2 worker addresses.

---

## 7. Grouped Lecture Screenshots Reference

All screenshots from Lectures 8 & 9 have been organized chronologically in `./screenshots/`:

1. [iejEX4k0GY.png](./screenshots/iejEX4k0GY.png) — *Service Discovery with Zookeeper*: Peer-to-Peer mesh transition into `/service_registry` showing `NodeChildrenChanged` event when a node (`znode_1`) leaves.
2. [jMeRKHijSc.png](./screenshots/jMeRKHijSc.png) — *Service Discovery with Zookeeper*: Node reading `Address 1` stored inside `znode_1` under `/service_registry`.
3. [teMGhK6x9j.png](./screenshots/teMGhK6x9j.png) — *Leader / Workers Architecture*: The 4 architectural rules (workers register, only leader watches, leader distributes work, new leader removes itself from the service registry).
4. [zqlSGPaI3Q.png](./screenshots/zqlSGPaI3Q.png) — *Service Discovery with Zookeeper*: Node calling `getChildren()` on `/service_registry` to retrieve child ZNode names (`znode_1`–`znode_4`).
5. [B6cPNjRI6n.png](./screenshots/B6cPNjRI6n.png) — *Service Discovery with Zookeeper*: Node calling `getData()` on a child ZNode (`znode_2`) to read the stored address/configuration bytes.
