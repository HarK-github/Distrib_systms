# Topic 05: Watchers, Triggers, Failure Detection & Avoiding the Herd Effect

> **Source Context:** Notes synthesized from Lecture 6 (*Watchers, Triggers, Failure Detection & Avoiding the Herd Effect*), expanding from scratch on ZooKeeper's three watch-registering APIs, the `WatchersDemo` event loop, live `zkCli` trace, ephemeral failure detection, the Thundering Herd problem, and the $O(1)$ Predecessor Chain solution.

---

## Table of Contents
1. [Watchers & Triggers: The 3 Methods That Register Watches](#1-watchers--triggers-the-3-methods-that-register-watches)
2. [Default Connection Watcher vs. ZNode Watches](#2-default-connection-watcher-vs-znode-watches)
3. [`WatchersDemo` Walkthrough & Live `zkCli` Event Sequence](#3-watchersdemo-walkthrough--live-zkcli-event-sequence)
4. [Failure Detection & The Herd Effect (Thundering Herd)](#4-failure-detection--the-herd-effect-thundering-herd)
5. [Extra Real-World Context](#5-extra-real-world-context)

---

## 1. Watchers & Triggers: The 3 Methods That Register Watches

In ZooKeeper, clients do not poll ZNodes in a `while (true)` loop to detect changes. Instead, ZooKeeper uses **Watches**—lightweight, event-driven notifications sent from the ZooKeeper server to the client's `EventThread` (`process(WatchedEvent)`).

Only **three read-style methods** on `ZooKeeper` can register a ZNode watch:

| Method | Return Value | Behavior if ZNode Is Missing | Event Types It Can Fire |
| :--- | :--- | :--- | :--- |
| **`zooKeeper.exists(path, watcher)`** | `Stat` (metadata) or **`null`** | Returns `null` (no exception) and **still registers the watch** | `NodeCreated`, `NodeDeleted`, `NodeDataChanged` |
| **`zooKeeper.getData(path, watcher, stat)`** | `byte[]` (ZNode payload) | Throws `KeeperException.NoNodeException` | `NodeDataChanged`, `NodeDeleted` |
| **`zooKeeper.getChildren(path, watcher)`** | `List<String>` (direct child names) | Throws `KeeperException.NoNodeException` | `NodeChildrenChanged`, `NodeDeleted` (if parent vanishes) |

### Key Details of Each Method
1. **`exists(path, watcher)`**
   - Returns a `Stat` object (version numbers, `czxid`, `mzxid`, `dataLength`, `numChildren`) if the ZNode exists, or `null` if it does not.
   - Because it does not throw `NoNodeException` when the ZNode is absent, `exists()` is the **only** method that can watch for a ZNode to be **created** (`NodeCreated`).
   - Also fires `NodeDeleted` if an existing ZNode is removed, and `NodeDataChanged` if its data is modified.
2. **`getData(path, watcher, stat)`**
   - Returns the raw `byte[]` stored in the ZNode and populates the provided `Stat` object (pass `null` if metadata is not needed).
   - Fires `NodeDataChanged` when `setData` updates the payload (or bumps the data version) and `NodeDeleted` if the ZNode is removed.
3. **`getChildren(path, watcher)`**
   - Returns a `List<String>` of **immediate** child names (for example `["child"]`, not `"/target_znode/child"`).
   - Fires `NodeChildrenChanged` when an immediate child is created or deleted (changes to grandchildren do **not** fire a watch on the grandparent).
   - Also fires `NodeDeleted` if the parent ZNode itself is deleted.

> [!NOTE]
> Each of these methods also has a `boolean watch` overload—for example, `exists(path, true)`—which registers the **default watcher** passed into `new ZooKeeper(address, timeout, defaultWatcher)`. Passing `this` explicitly is equivalent when the current class is that watcher, and allows passing different `Watcher` callbacks per ZNode if desired.

---

## 2. Default Connection Watcher vs. ZNode Watches

Although both implement `org.apache.zookeeper.Watcher` (`void process(WatchedEvent event)`), their lifecycles are completely different:

| Dimension | Default Connection Watcher | ZNode Watches (`exists`, `getData`, `getChildren`) |
| :--- | :--- | :--- |
| **How it is registered** | Passed once to `new ZooKeeper(connectString, sessionTimeout, watcher)` | Passed per read call (`exists`, `getData`, `getChildren`) |
| **What it monitors** | Client-server **session & connection state** (`EventType.None`) | **Specific ZNode state** (`NodeCreated`, `NodeDeleted`, `NodeDataChanged`, `NodeChildrenChanged`) |
| **Trigger persistence** | **Persistent** for the lifetime of the `ZooKeeper` client | **One-time trigger** (fires at most once per registration) |
| **Re-registration needed?** | **No** — keeps receiving `SyncConnected`, `Disconnected`, `Expired` automatically | **Yes** — must be explicitly re-registered after every notification if you want future updates |

```mermaid
stateDiagram-v2
    [*] --> Unwatched: "Client starts"
    Unwatched --> Registered: "Call exists / getData / getChildren with watcher"
    Registered --> Triggered: "ZNode mutates (fires once, server removes watch)"
    Triggered --> ProcessEvent: "EventThread invokes process(WatchedEvent)"
    ProcessEvent --> ReRegister: "Call watchTargetZnode() to read state and re-arm"
    ReRegister --> Registered: "New one-time watch active on server"
```

---

## 3. `WatchersDemo` Walkthrough & Live `zkCli` Event Sequence

To observe all four ZNode event types in action, `WatchersDemo` implements `Watcher` and monitors a single path:

```java
private static final String TARGET_ZNODE = "/target_znode";
```

### Why `watchTargetZnode()` Checks `exists(...)` First

```java
public void watchTargetZnode() throws KeeperException, InterruptedException {
    Stat stat = zooKeeper.exists(TARGET_ZNODE, this);
    if (stat == null) {
        return;
    }

    byte[] data = zooKeeper.getData(TARGET_ZNODE, this, stat);
    List<String> children = zooKeeper.getChildren(TARGET_ZNODE, this);

    System.out.println("Data : " + new String(data) + " children : " + children);
}
```

Step-by-step logic from scratch — notice that **every ZooKeeper call inside `watchTargetZnode()` does two jobs at once**: it **reads the current state** (or checks existence) **and arms a one-time doorbell (`this`)** so `process(...)` gets notified on the next change:

1. **When `/target_znode` does NOT exist yet (`stat == null`):**
   - `zooKeeper.exists(TARGET_ZNODE, this)` returns `null` (it does not throw) **and** arms a one-time `NodeCreated` watch on `/target_znode`.
   - `if (stat == null) return;` exits early so `getData()` and `getChildren()` are never called on a missing node (which would throw `KeeperException.NoNodeException`).
2. **When `/target_znode` DOES exist (`stat != null`):**
   - `exists(TARGET_ZNODE, this)` returns the node's `Stat` metadata (and arms `NodeDeleted` / `NodeDataChanged`).
   - `zooKeeper.getData(TARGET_ZNODE, this, stat)` reads the current `byte[]` payload **and** arms a one-time `NodeDataChanged` (and `NodeDeleted`) watch.
   - `zooKeeper.getChildren(TARGET_ZNODE, this)` reads the direct child names **and** arms a one-time `NodeChildrenChanged` watch.
   - Finally, it prints both the current data and children list.

```mermaid
flowchart TD
    Start(["Call watchTargetZnode()"]) --> Exists["1. exists(/target_znode, this): check existence + arm watch"]
    Exists --> Check{"stat == null?"}
    Check -->|"Yes (ZNode missing)"| Return["Return early: NodeCreated doorbell armed (avoids NoNodeException)"]
    Check -->|"No (ZNode exists)"| GetData["2. getData(/target_znode, this, stat): read data + arm NodeDataChanged"]
    GetData --> GetChildren["3. getChildren(/target_znode, this): read children + arm NodeChildrenChanged"]
    GetChildren --> Print["4. Print current data and children"]
```

### Handling Events & Re-Registering in `process(WatchedEvent event)`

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
            System.out.println(TARGET_ZNODE + " was deleted");
            break;
        case NodeCreated:
            System.out.println(TARGET_ZNODE + " was created");
            break;
        case NodeDataChanged:
            System.out.println(TARGET_ZNODE + " data changed");
            break;
        case NodeChildrenChanged:
            System.out.println(TARGET_ZNODE + " children changed");
            break;
    }

    try {
        watchTargetZnode();
    } catch (KeeperException | InterruptedException e) {
        e.printStackTrace();
    }
}
```

Notice why `watchTargetZnode()` is called at the end of `process(...)`:
1. **Prints the fresh state:** Every time `/target_znode` is created, modified, or gains/loses a child, `watchTargetZnode()` immediately prints the updated data and children list.
2. **Re-registers one-time watches:** Because ZooKeeper clears each ZNode watch as soon as it fires, calling `watchTargetZnode()` re-arms all relevant watches (`exists` if deleted, or `exists` + `getData` + `getChildren` if present) for the next event.

> [!TIP]
> On `None` / `Disconnected` (or `Expired`), calling `watchTargetZnode()` while disconnected may throw `KeeperException.ConnectionLossException`; in production code, only re-register ZNode watches when `event.getType() != Event.EventType.None` (or after checking session state).

### Tracing the Live `zkCli` Demo Sequence

Suppose `WatchersDemo` is running and connected while you run commands in `zkCli`:

| Step | `zkCli` Command | Event Fired (`WatchedEvent`) | What `WatchersDemo` Prints & Re-Registers |
| :--- | :--- | :--- | :--- |
| **0 (Init)** | *(App starts before ZNode exists)* | `None` (`SyncConnected`) | Prints connected; `watchTargetZnode()` sees `stat == null`, arms `exists` watch (`NodeCreated`), and returns. |
| **1** | `create /target_znode "hello"` | **`NodeCreated`** | Prints `"/target_znode was created"`; `watchTargetZnode()` reads data `"hello"`, children `[]`, and arms `exists` + `getData` + `getChildren`. |
| **2** | `set /target_znode "world"` | **`NodeDataChanged`** | Prints `"/target_znode data changed"`; `watchTargetZnode()` reads data `"world"`, children `[]`, and re-arms watches. |
| **3** | `create /target_znode/child "c1"` | **`NodeChildrenChanged`** | Prints `"/target_znode children changed"`; `watchTargetZnode()` reads data `"world"`, children `"[child]"`, and re-arms watches. |
| **4a** | `rmr /target_znode` *(deletes child first)* | **`NodeChildrenChanged`** | Recursive delete removes `/target_znode/child` first, firing `NodeChildrenChanged`. `watchTargetZnode()` sees children `[]` and re-arms watches. |
| **4b** | *(then deletes `/target_znode`)* | **`NodeDeleted`** | Removing `/target_znode` fires `NodeDeleted`. `watchTargetZnode()` gets `stat == null` from `exists()`, re-arms `NodeCreated`, and returns early. |

*(Note: In ZooKeeper 3.5+, `deleteall /target_znode` replaces the older `rmr /target_znode` command and produces the same bottom-up child-then-parent deletion sequence.)*

---

## 4. Failure Detection & The Herd Effect (Thundering Herd)

### Mutual Node Failure Detection with Ephemeral ZNodes + `exists()`
In distributed systems, nodes monitor each other's health without direct point-to-point heartbeats between every pair of workers:
1. Each worker creates an **Ephemeral ZNode** under a shared namespace (for example `/election/c_0000000000`).
2. As long as the worker is alive, ZooKeeper keeps that Ephemeral ZNode alive via the client's session heartbeats.
3. Any node interested in a peer's liveness calls `zooKeeper.exists(peerPath, watcher)`.
4. If the peer crashes or loses connectivity past `SESSION_TIMEOUT`, ZooKeeper automatically deletes its Ephemeral ZNode and fires `NodeDeleted` to the watcher—triggering instant failure recovery.

### Why All $N - 1$ Followers Watching the Leader Causes the Herd Effect
Consider a cluster of $N$ nodes using `EPHEMERAL_SEQUENTIAL` ZNodes (`c_0` = Leader, `c_1 ... c_{N-1}` = Followers).

**Naive Design (All-Watch-Leader):** Every Follower calls `exists("/election/c_0", this)` (or `getChildren("/election", true)`). When the Leader `c_0` crashes:
1. **Burst of $O(N)$ Notifications:** ZooKeeper simultaneously sends `NodeDeleted` (or `NodeChildrenChanged`) to all $N - 1$ Followers.
2. **Burst of $O(N)$ `getChildren` Reads:** All $N - 1$ Followers wake up at once and hammer ZooKeeper with `getChildren("/election", false)` to find the new smallest ZNode.
3. **Only 1 Node Wins, $N - 2$ Re-Watch:** Only `c_1` becomes the new Leader. The other $N - 2$ Followers wasted CPU and network bandwidth only to remain Followers and fire another $N - 2$ `exists("/election/c_1", this)` watch registrations!

At large scale (hundreds or thousands of nodes, or many simultaneous leader-election groups), this **Thundering Herd** saturates ZooKeeper's CPU, network buffers, and request queues—potentially delaying heartbeats and causing healthy sessions to time out in a cascading failure.

### Optimal Predecessor Chain (`i - 1` Watch)
Instead of watching the Leader or the parent `/election` node, each candidate sorts the list of children `[c_0, c_1, ..., c_{N-1}]` and watches **only its immediate predecessor**:
- **Index `0` (`smallestChild == currentZnodeName`):** I am the **Leader**. No predecessor to watch.
- **Index `k > 0`:** Call `zooKeeper.exists(ELECTION_NAMESPACE + "/" + children.get(k - 1), this)` to watch only `c_{k-1}`.

```mermaid
flowchart LR
    subgraph Naive["Naive: All Watch Leader (Herd Effect)"]
        direction LR
        L1["c_0 Leader Crashes"] -.->|"NodeDeleted x (N-1)"| F1["c_1"]
        L1 -.->|"NodeDeleted"| F2["c_2"]
        L1 -.->|"NodeDeleted"| F3["c_3"]
        L1 -.->|"NodeDeleted"| FN["c_(N-1)"]
        F1 -->|"getChildren()"| ZK1["ZooKeeper Spike: O(N) Reads + O(N) Re-watches"]
        F2 -->|"getChildren()"| ZK1
        F3 -->|"getChildren()"| ZK1
        FN -->|"getChildren()"| ZK1
    end

    subgraph Optimal["Optimal: Predecessor Chain (i - 1 Watch)"]
        direction LR
        C0["c_0 Leader Crashes"] -.->|"NodeDeleted (1 wakeup)"| C1["c_1"]
        C1 -->|"watches c_0, calls O(1) getChildren()"| C1Win["c_1 Becomes Leader"]
        C1 -->|"watched by"| C2["c_2 (stays asleep)"]
        C2 -->|"watched by"| C3["c_3 (stays asleep)"]
        C3 -->|"watched by"| CN["c_(N-1) (stays asleep)"]
    end
```

### What Happens on Any Crash in the Predecessor Chain
1. **Leader (`c_0`) crashes:**
   - **Only `c_1`** receives `NodeDeleted` (**$O(1)$ wakeups**; `c_2 ... c_{N-1}` stay completely asleep).
   - `c_1` calls `getChildren(ELECTION_NAMESPACE, false)`, sees it is now index `0`, and becomes the **new Leader**.
2. **An intermediate Follower (`c_{k-1}`) crashes:**
   - **Only `c_k`** receives `NodeDeleted` (**$O(1)$ wakeups**).
   - `c_k` calls `getChildren(ELECTION_NAMESPACE, false)` to verify its new position in the sorted list.
   - Because `c_0` is still alive, `c_k` is **not** index `0`; it locates its new immediate predecessor (`c_{k-2}`) and calls `exists` on `c_{k-2}`—seamlessly repairing the chain!

> [!IMPORTANT]
> **Why `c_k` must still call `getChildren()` after `NodeDeleted`:** A `NodeDeleted` notification on your predecessor does **not** prove you are now the Leader—your predecessor might have been an intermediate Follower (`c_2`), not `c_0`. Re-reading `getChildren()` both confirms whether you are the smallest ZNode and tells you which ZNode is your new `i - 1` predecessor if you are still a Follower.

---

## 5. Extra Real-World Context

### 1. The One-Time Watch Race Window (and Why Re-Reading Recovers State)
Because ZooKeeper ZNode watches are **one-time triggers**, there is a tiny race window between:
1. Event `E1` firing on the ZooKeeper server (which deletes the watch), and
2. The client receiving `E1`, running `process()`, and sending a new `getData`/`getChildren`/`exists` call to re-arm the watch.

If another client writes `E2` during that millisecond gap, **no notification fires for `E2`**.
- **Why ZooKeeper's pattern still works:** Because re-registration happens **inside the same RPC that reads the latest state** (`getData`, `getChildren`, `exists`), the client immediately observes the state produced by `E2` when it re-arms the watch.
- **Limitation:** You are guaranteed to see the **latest** state, not every intermediate state transition (for example, rapid `A -> B -> A` updates during the gap look like `A`). Never treat ZooKeeper watches as a lossless message queue or audit log.

### 2. ZooKeeper 3.6+ Persistent & Persistent Recursive Watches
In ZooKeeper `3.6.0+`, `zooKeeper.addWatch(path, watcher, mode)` introduced two modern watch modes that remove the manual re-registration loop:
- **`AddWatchMode.PERSISTENT`:** Stays registered after firing `NodeCreated`, `NodeDeleted`, `NodeDataChanged`, or `NodeChildrenChanged` on `path`, eliminating the one-time race window.
- **`AddWatchMode.PERSISTENT_RECURSIVE`:** Persistently watches `path` **and its entire descendant subtree** (no need to register separate watches per child).

### 3. Apache Curator Caches (`PathChildrenCache` / `CuratorCache`)
In production Java services, teams rarely manage raw `Watcher` loops, `ConnectionLossException` retries, or manual re-registration by hand. Instead, **Apache Curator** provides higher-level recipes:
- Historically: `NodeCache`, `PathChildrenCache`, and `TreeCache`.
- Modern Curator (5.x): **`CuratorCache`**, which uses persistent/recursive watches (when available) or managed re-registration under the hood to maintain a synchronized local cache of ZNodes and emit clean lifecycle callbacks (`NODE_CREATED`, `NODE_CHANGED`, `NODE_DELETED`) across reconnects.
