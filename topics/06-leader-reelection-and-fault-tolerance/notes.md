# Topic 06: Fault-Tolerant Leader Re-election & Chain Healing

> **Source Context:** Notes synthesized from Lecture 7 (*Fault-Tolerant Leader Re-election & Chain Healing*), extending `LeaderElection` from single-shot initial election (Topic 04) and Herd-Effect avoidance (Topic 05) into a self-healing `reElectLeader()` algorithm with failure-injection verification and production edge-case context.

---

## Table of Contents
1. [Why Fault-Tolerant Leader Re-election Matters](#1-why-fault-tolerant-leader-re-election-matters)
2. [The Virtual Chain & Predecessor Watch Algorithm (`reElectLeader()`)](#2-the-virtual-chain--predecessor-watch-algorithm-reelectleader)
3. [Resilience & Horizontal Scalability Proof (4-Node Failure Injection Walkthrough)](#3-resilience--horizontal-scalability-proof-4-node-failure-injection-walkthrough)
4. [Extra Real-World Context](#4-extra-real-world-context)
5. [Common Questions & Design Notes](#5-common-questions--design-notes)

---

## 1. Why Fault-Tolerant Leader Re-election Matters

Electing a Leader once at startup is not enough. In real distributed clusters, machines crash, disks fill up, processes get killed by OOM/OS schedulers, and networks partition. Without automatic **fault-tolerant re-election**, a single Leader crash paralyzes the entire cluster until an operator intervenes manually.

Two concrete system examples show why fast, automatic failover is essential:

1. **Compute Cluster (Master–Worker Architecture):**
   - The Leader (**Master**) splits a large batch or streaming job into smaller subtasks, assigns them to parallel **Workers**, tracks task progress, and aggregates partial outputs into the final result.
   - **If the Master crashes mid-job:** Workers have nowhere to report progress or fetch the next task, and any in-flight coordination state stalls. A standby worker must immediately be promoted to Leader so the cluster can reassign unfinished subtasks and recover instead of losing the entire run.
2. **Distributed Database (Sharded Storage Cluster):**
   - Data records are partitioned (**sharded**) across multiple storage nodes. The Leader acts as the cluster coordinator that tracks **shard routing** (which node owns which partition) and manages metadata or replication state.
   - **If the Leader becomes unavailable:** Even a brief outage blocks client reads and writes—either clients cannot discover which shard owns a key, or write coordination halts across the cluster. Automatic re-election shrinks unavailability down to the session-timeout + election window.

---

## 2. The Virtual Chain & Predecessor Watch Algorithm (`reElectLeader()`)

Instead of every Follower watching `/election` or watching the Leader directly (which triggers the **Thundering Herd** problem), candidates form a **virtual singly linked chain** ordered by their `EPHEMERAL_SEQUENTIAL` ZNode names.

### Step 1: Locate Your Immediate Predecessor in Sorted `children`

Inside `reElectLeader()`, the node fetches all live candidate ZNodes under `ELECTION_NAMESPACE` (`"/election"`) and sorts them lexicographically:

```java
List<String> children = zooKeeper.getChildren(ELECTION_NAMESPACE, false);
Collections.sort(children);
String smallestChild = children.get(0);
```

- **Leader case (`smallestChild.equals(currentZnodeName)`):** This node holds the lowest sequence number, so it declares itself Leader and returns (`predecessorStat` is never needed).
- **Follower case (`!smallestChild.equals(currentZnodeName)`):** It must find the candidate immediately ahead of it in the sorted list:

```java
int predecessorIndex = Collections.binarySearch(children, currentZnodeName) - 1;
String predecessorZnodeName = children.get(predecessorIndex);
```

**Why `predecessorIndex >= 0` is guaranteed:**
1. `children` is sorted in ascending lexicographical order via `Collections.sort(children)`.
2. Because this node already created its own `EPHEMERAL_SEQUENTIAL` ZNode in `volunteerForLeadership()` (and its session is alive), `currentZnodeName` is present in `children` at some index $k \ge 0$.
3. Because we already passed the `if (smallestChild.equals(currentZnodeName))` check—where `smallestChild` is `children.get(0)`—we know $k \ne 0$, which strictly implies $k \ge 1$.
4. Therefore, `predecessorIndex = k - 1 >= 0` is always a valid index in `children`.

### Step 2: Watch the Predecessor with `exists(...)`

Once the Follower identifies `predecessorZnodeName`, it registers a one-time `Watcher` on that **single** ZNode:

```java
predecessorStat = zooKeeper.exists(ELECTION_NAMESPACE + "/" + predecessorZnodeName, this);
```

- If the predecessor is alive, `zooKeeper.exists(...)` returns a non-null `Stat` object and arms a `NodeDeleted` watch on `predecessorZnodeName`.
- Only that one immediate successor sleeps on that watch—every other node in the cluster stays completely undisturbed.

### Step 3: The Critical Race Condition & `while (predecessorStat == null)` Loop

Why isn't a single `getChildren(...)` + `exists(...)` call safe?

Consider the **microsecond race window** between those two RPCs:
1. Node `c_19` calls `getChildren("/election", false)` and sees `["c_18", "c_19"]`.
2. `c_19` picks `predecessorZnodeName = "c_18"`.
3. **Before `c_19` executes `exists("/election/c_18", this)`**, node `c_18` crashes (or its ZooKeeper session expires), and ZooKeeper deletes `/election/c_18`.
4. `c_19` now calls `zooKeeper.exists("/election/c_18", this)`:
   - `exists(...)` returns **`null`**.
   - Even worse, the `Watcher` registered by `exists` on a missing ZNode only fires on **`NodeCreated`**—never `NodeDeleted`! Because `EPHEMERAL_SEQUENTIAL` ZNode names are strictly monotonic, `c_18` will **never** be created again, so `c_19` would hang forever as a Follower with no Leader!

Wrapping the election logic in `while (predecessorStat == null)` eliminates this race completely:

```java
public void reElectLeader() throws KeeperException, InterruptedException {
    Stat predecessorStat = null;
    String predecessorZnodeName = "";

    while (predecessorStat == null) {
        List<String> children = zooKeeper.getChildren(ELECTION_NAMESPACE, false);

        Collections.sort(children);
        String smallestChild = children.get(0);

        if (smallestChild.equals(currentZnodeName)) {
            System.out.println("I am the leader");
            return;
        } else {
            System.out.println("I am not the leader");
            int predecessorIndex = Collections.binarySearch(children, currentZnodeName) - 1;
            predecessorZnodeName = children.get(predecessorIndex);
            predecessorStat = zooKeeper.exists(ELECTION_NAMESPACE + "/" + predecessorZnodeName, this);
        }
    }

    System.out.println("Watching znode " + predecessorZnodeName);
    System.out.println();
}
```

If `predecessorStat` comes back `null`, the loop immediately retries `getChildren(...)` + sort + check:
- Either the node discovers it is now `smallestChild` (becomes Leader and `return`s out of the loop), **or**
- It finds the next living predecessor further up the chain and successfully attaches a watch (`predecessorStat != null`).

### Step 4: Handling `NodeDeleted` in `process(WatchedEvent event)`

When a watched predecessor crashes or disconnects, ZooKeeper deletes its ephemeral ZNode and delivers `Event.EventType.NodeDeleted` to the watcher's `process(WatchedEvent event)` method:

```java
@Override
public void process(WatchedEvent event) {
    switch (event.getType()) {
        case None:
            if (event.getState() == Event.KeeperState.SyncConnected) {
                System.out.println("Successfully connected to Zookeeper");
            } else {
                synchronized (zooKeeper) {
                    System.out.println("Disconnected from Zookeeper event");
                    zooKeeper.notifyAll();
                }
            }
            break;
        case NodeDeleted:
            try {
                reElectLeader();
            } catch (InterruptedException | KeeperException e) {
                e.printStackTrace();
            }
            break;
    }
}
```

Because `NodeDeleted` could mean *either* "the Leader died" **or** "an intermediate Follower ahead of me died", `process(...)` always delegates back to `reElectLeader()` to inspect the fresh sorted `children` list.

### Diagram 1: `reElectLeader()` Control Flow (`while (predecessorStat == null)`)

```mermaid
flowchart TD
    Start(["Enter reElectLeader()"]) --> Init["predecessorStat = null"]
    Init --> Loop{"predecessorStat == null?"}
    Loop -->|"No (watch latched)"| PrintWatch["Print: Watching znode predecessorZnodeName"]
    PrintWatch --> Done(["Exit reElectLeader()"])
    Loop -->|"Yes"| GetChildren["children = getChildren('/election', false)"]
    GetChildren --> Sort["Collections.sort(children)"]
    Sort --> CheckSmallest{"smallestChild.equals(currentZnodeName)?"}
    CheckSmallest -->|"Yes"| BecomeLeader["Print: I am the leader"]
    BecomeLeader --> Return(["return (no watch needed)"])
    CheckSmallest -->|"No"| FindPred["predecessorIndex = binarySearch(children, currentZnodeName) - 1"]
    FindPred --> Exists["predecessorStat = exists('/election/' + predecessorZnodeName, this)"]
    Exists -->|"null (predecessor died mid-race)"| Loop
    Exists -->|"non-null Stat (watch armed)"| Loop
```

### Diagram 2: Leader Failover & Middle-Node Chain Healing

```mermaid
flowchart LR
    subgraph Initial["1. Initial Healthy Chain (4 Nodes)"]
        direction LR
        A18["c_18 (Leader)"]
        A19["c_19 (Follower)"] -->|"watches"| A18
        A20["c_20 (Follower)"] -->|"watches"| A19
        A21["c_21 (Follower)"] -->|"watches"| A20
    end

    subgraph LeaderCrash["2. Leader Failover: c_18 Crashes"]
        direction LR
        B18["c_18 (Dead)"] -.->|"NodeDeleted (O(1) to c_19 only)"| B19["c_19 (Promoted to Leader)"]
        B20["c_20 (Follower, asleep)"] -->|"watches"| B19
        B21["c_21 (Follower, asleep)"] -->|"watches"| B20
    end

    subgraph MiddleCrash["3. Middle-Node Chain Healing: c_19 Crashes (while c_18 is Leader)"]
        direction LR
        C18["c_18 (Leader, undisturbed)"]
        C19["c_19 (Dead)"] -.->|"NodeDeleted (O(1) to c_20 only)"| C20["c_20 (Calls reElectLeader)"]
        C20 -->|"Heals chain: new watch on c_18"| C18
        C21["c_21 (Follower, asleep)"] -->|"watches"| C20
    end
```

### Diagram 3: Per-Node Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> Volunteering: "volunteerForLeadership()"
    Volunteering --> ReElecting: "Created EPHEMERAL_SEQUENTIAL ZNode"
    ReElecting --> Leader: "smallestChild == currentZnodeName"
    ReElecting --> WatchingPredecessor: "predecessorStat != null"
    ReElecting --> ReElecting: "predecessorStat == null (race retry)"
    WatchingPredecessor --> ReElecting: "NodeDeleted on predecessor"
    Leader --> [*]: "Crash / Session Expired / close()"
    WatchingPredecessor --> [*]: "Crash / Session Expired / close()"
```

---

## 3. Resilience & Horizontal Scalability Proof (4-Node Failure Injection Walkthrough)

Imagine packaging `LeaderElection` as a Fat JAR and launching **4 separate JVM instances** concurrently. ZooKeeper assigns them sequential ephemeral ZNodes: `c_18`, `c_19`, `c_20`, and `c_21`.

| Step | Event / Action | Sorted `/election` Children | What Happens Across the Cluster | Scalability / Cost |
| :--- | :--- | :--- | :--- | :--- |
| **1. Startup** | All 4 JVMs volunteer and run `reElectLeader()` | `[c_18, c_19, c_20, c_21]` | `c_18` becomes **Leader**. `c_19` watches `c_18`; `c_20` watches `c_19`; `c_21` watches `c_20`. | Each node watches at most **1** ZNode. |
| **2. Leader Crash** | Kill `c_18` (ZooKeeper expires its ephemeral ZNode) | `[c_19, c_20, c_21]` | **Only `c_19`** receives `NodeDeleted`, runs `reElectLeader()`, sees `smallestChild == c_19`, and prints `"I am the leader"`. `c_20` and `c_21` never wake up. | **$O(1)$ notifications** and **$O(1)$ `getChildren`** calls—independent of cluster size $N$. |
| **3. Cascading Crashes** | Kill `c_19`, then kill `c_20` | `[c_20, c_21]` -> `[c_21]` | Killing `c_19` wakes only `c_20` -> promoted to Leader. Killing `c_20` wakes only `c_21` -> promoted to Leader (1 surviving node continues operating). | Cluster survives up to $N - 1$ node failures cleanly. |
| **4. Old Leader Recovery** | Restart the killed `c_18` JVM | `[c_21, c_22]` | `volunteerForLeadership()` assigns a brand-new higher sequence number (`c_22`). It joins **at the tail of the chain** as a Follower watching `c_21`—never stealing leadership from the active Leader. | Zero split-brain or leadership flapping on restart. |
| **5. Middle Follower Crash** | Reset to `[c_18, c_19, c_20, c_21]`, then kill `c_19` | `[c_18, c_20, c_21]` | **Only `c_20`** receives `NodeDeleted`. `c_20` calls `reElectLeader()`, sees `c_18` is still `smallestChild`, computes `predecessorIndex = 1 - 1 = 0`, and switches its watch from dead `c_19` to `c_18` (**chain healing**). | **Leader (`c_18`) and `c_21` are completely undisturbed.** |

This proves both **fault tolerance** (the cluster heals around any failure—head or middle—down to the last survivor) and **horizontal scalability** (every failure generates exactly **1** watch notification and **1** re-election check, regardless of whether the cluster has 4 nodes or 4,000).

---

## 4. Extra Real-World Context

### 1. Keep `process(WatchedEvent)` Fast on `EventThread`
ZooKeeper invokes `process(WatchedEvent)` on its single **`EventThread`**, which delivers all session events and ZNode watches sequentially in FIFO order:
- Calling `reElectLeader()` inside `process()` is fine for lightweight coordination (`getChildren` + `exists` + logging), **as long as you catch `KeeperException` and `InterruptedException` cleanly** so an unhandled exception does not disrupt event handling.
- **Never** run long-running or blocking Leader business logic (e.g., starting a web server, loading gigabytes of shard state, or running `while (true)` work loops) directly inside `process()` on `EventThread`! Doing so freezes `EventThread` and prevents all future ZooKeeper watch events from being delivered to your client. Dispatch heavy Leader initialization onto a dedicated worker/executor thread instead.

### 2. Why `while (predecessorStat == null)` Does Not Busy-Wait CPU
At first glance, `while (predecessorStat == null)` can look like a dangerous busy-wait loop. In practice, it is **not** a CPU spin loop because:
- `zooKeeper.getChildren(...)` and `zooKeeper.exists(...)` are **blocking synchronous network RPCs** to the ZooKeeper server.
- In the normal case, the predecessor is alive, so `exists(...)` returns a non-null `Stat` on the **very first iteration** and the loop terminates immediately.
- The loop only executes a second iteration if the predecessor happened to die in the narrow window between `getChildren(...)` and `exists(...)`—making progress deterministically on each step as the remaining list shrinks toward leadership.

### 3. Beware Zombie Leaders After GC Pauses: Use Fencing Tokens
ZooKeeper's ephemeral ZNode mechanism relies on heartbeats within `SESSION_TIMEOUT` (for example, `3000 ms`). Suppose the current Leader (`c_18`) experiences a **5-second Stop-the-World JVM Garbage Collection (GC) pause**:
1. Because `c_18` stops sending heartbeats, ZooKeeper expires its session, deletes `/election/c_18`, and promotes `c_19` as the new Leader.
2. When `c_18`'s GC pause finishes, `c_18` has not yet processed its `Expired` / `Disconnected` event—so for a brief moment, **both `c_18` and `c_19` believe they are the Leader** and may try to write to a shared database or storage service.

**Production defense — Fencing Tokens:**
- Attach a monotonically increasing **fencing token** to every write sent by the Leader to downstream storage (for example, the ZNode's ZooKeeper creation transaction ID `czxid`, or the parsed `EPHEMERAL_SEQUENTIAL` suffix number).
- Downstream storage persists the highest fencing token it has seen so far and **rejects any request carrying a lower token**—neutralizing stale writes from a waking zombie Leader.

---

## 5. Common Questions & Design Notes

### 1. Why `reelectLeader()` Prints `"I am the leader"` (No Separate `Leader.java` / `Worker.java`)
- Every cluster node runs the exact same `Main` + `LeaderElection` codebase and determines its role **dynamically at runtime** (`if` branch → Leader role; `else` branch → Follower watching `i - 1`).
- There is no static `Leader.java` or `Worker.java` binary split because any Follower may need to promote itself when the Leader fails, and a restarted old Leader must rejoin as a Follower.
- In `reelectLeader()`, the `System.out.println(...)` calls are temporary placeholders—later in the course, they are replaced by `onElectedToBeLeader()` and `onWorker()` callbacks to trigger actual Leader vs. Worker behavior.

### 2. Why `Collections.binarySearch` Instead of `indexOf`
- Because `Collections.sort(children)` has already sorted `children` lexicographically on the preceding line, `Collections.binarySearch(children, currentZnodeName)` locates `currentZnodeName` in **$O(\log N)$** time instead of the **$O(N)$** linear scan of `children.indexOf(currentZnodeName)`.
- While `Collections.sort(children)` itself is $O(N \log N)$, using `binarySearch` is idiomatic on a sorted `List` and keeps the lookup step fast.

### 3. `LeaderElection.java` vs. `WatchersDemo.java`
- `WatchersDemo.java` (from Topic 05) is an **isolated practice sandbox** for experimenting with ZooKeeper watches on `/target_znode`.
- It is completely separate from the leader election implementation and is **neither imported nor called** by `LeaderElection.java`.
