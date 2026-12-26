# Topic 04: Implementing Leader Election & Fat-JAR Packaging

> **Source Context:** Notes synthesized from Lecture 5 (*Implementing Leader Election & Fat-JAR Packaging*), built directly on the `LeaderElection` client skeleton from Topic 03, and expanded from scratch with ZooKeeper ACLs, `EPHEMERAL_SEQUENTIAL` ordering guarantees, Maven Fat-JAR packaging (`maven-assembly-plugin`), multi-JVM local cluster testing, and production failure-mode context.

---

## Table of Contents
1. [Algorithm Overview & State Flow](#1-algorithm-overview--state-flow)
2. [Namespace & Node Identity (`ELECTION_NAMESPACE` & `currentZnodeName`)](#2-namespace--node-identity-election_namespace--currentznodename)
3. [Volunteering for Leadership (`volunteerForLeadership()`)](#3-volunteering-for-leadership-volunteerforleadership)
4. [Electing the Leader (`electLeader()`)](#4-electing-the-leader-electleader)
5. [Complete `LeaderElection.java` Walkthrough](#5-complete-leaderelectionjava-walkthrough)
6. [Packaging as a Standalone Fat JAR (`maven-assembly-plugin`)](#6-packaging-as-a-standalone-fat-jar-maven-assembly-plugin)
7. [Running 4 JVM Instances Side-by-Side](#7-running-4-jvm-instances-side-by-side)
8. [Extra Real-World Context & Edge Cases](#8-extra-real-world-context--edge-cases)
9. [Common Questions & Runtime Gotchas](#9-common-questions--runtime-gotchas)
10. [Grouped Lecture Screenshots Reference](#grouped-lecture-screenshots-reference)

---

## 1. Algorithm Overview & State Flow

In Topic 03, our Java application learned how to connect asynchronously to ZooKeeper (`localhost:2181`), wait on `zooKeeper` so `main` stays alive, and shut down cleanly. Now we implement **Part 1 of the Leader Election algorithm**: each node registers its candidacy in ZooKeeper and determines whether it is the **Leader** or a **Follower**.

```mermaid
flowchart TD
    Start["main() Starts JVM Process"] --> Connect["connectToZookeeper()"]
    Connect --> Volunteer["volunteerForLeadership(): Create EPHEMERAL_SEQUENTIAL ZNode"]
    Volunteer --> Elect["electLeader(): getChildren('/election', false) & Sort"]
    Elect --> Check{"smallestChild.equals(currentZnodeName)?"}
    Check -->|"Yes"| Leader["Print: 'I am the leader'"]
    Check -->|"No"| Follower["Print: 'I am not the leader, smallestChild is the leader'"]
    Leader --> Wait["run(): synchronized(zooKeeper) { zooKeeper.wait(); }"]
    Follower --> Wait
    Wait -->|"Disconnected / Closed"| Close["close(): zooKeeper.close() & Exit"]
```

Wait—notice the `<smallestChild>` placeholder above! Remember not to use HTML tags in Mermaid labels—let's make sure every Mermaid diagram uses plain text without `<...>` angle brackets so Mermaid never mistakes anything for an HTML tag. Let's inspect and rewrite that label cleanly before finalizing! Actually, we are writing the file right now—let's use `smallestChild` in plain text without `<` or `>`.

Let's also visualize the per-instance lifecycle as a state diagram:

```mermaid
stateDiagram-v2
    [*] --> Connecting: new ZooKeeper(...)
    Connecting --> Volunteering: SyncConnected / API Call
    Volunteering --> Electing: Created /election/c_000000000X
    Electing --> Leader: smallestChild == currentZnodeName
    Electing --> Follower: smallestChild != currentZnodeName
    Leader --> Waiting: zooKeeper.wait()
    Follower --> Waiting: zooKeeper.wait()
    Waiting --> [*]: zooKeeper.close()
```

---

## 2. Namespace & Node Identity (`ELECTION_NAMESPACE` & `currentZnodeName`)

At the top of `LeaderElection`, we add two new members alongside `ZOOKEEPER_ADDRESS`, `SESSION_TIMEOUT`, and `zooKeeper`:

```java
private static final String ZOOKEEPER_ADDRESS = "localhost:2181";
private static final int SESSION_TIMEOUT = 3000;
private static final String ELECTION_NAMESPACE = "/election";
private ZooKeeper zooKeeper;
private String currentZnodeName;
```

### Why Both `ELECTION_NAMESPACE` and `currentZnodeName` Are Needed
- **`ELECTION_NAMESPACE = "/election"`:** Acts as the shared parent ZNode (analogous to a directory) inside ZooKeeper's hierarchy where every candidate node places its ephemeral sequential child. Grouping candidates under `/election` keeps them isolated from other coordination trees in the same ZooKeeper cluster (such as `/service_registry` or `/locks`).
- **`currentZnodeName` (without the `/election/` prefix):**
  - `zooKeeper.create(...)` returns the **full path**, such as `"/election/c_0000000000"`.
  - `zooKeeper.getChildren(ELECTION_NAMESPACE, false)` returns only the **relative child names**, such as `["c_0000000000", "c_0000000001"]`.
  - Stripping `ELECTION_NAMESPACE + "/"` up front lets `electLeader()` compare `smallestChild.equals(currentZnodeName)` directly without string-building on every check.

---

## 3. Volunteering for Leadership (`volunteerForLeadership()`)

Observed in `3hyiG5JEu9.png` (`LeaderElection.java`, lines 21–27):

```java
public void volunteerForLeadership() throws KeeperException, InterruptedException {
    String znodePrefix = ELECTION_NAMESPACE + "/c_";
    String znodeFullPath = zooKeeper.create(znodePrefix, new byte[]{}, ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.EPHEMERAL_SEQUENTIAL);

    System.out.println("znode name " + znodeFullPath);
    this.currentZnodeName = znodeFullPath.replace(ELECTION_NAMESPACE + "/", "");
}
```

### Breaking Down Every Argument of `zooKeeper.create(...)`

| Parameter | Value Used | What It Does & Why |
| :--- | :--- | :--- |
| **`path`** | `znodePrefix` (`"/election/c_"`) | Base prefix for the child ZNode (`c_` stands for candidate). ZooKeeper appends a unique 10-digit sequence number right after `c_`. |
| **`data`** | `new byte[]{}` | Empty byte array (`0` bytes). In this phase of leader election, a node's **existence and sequence order** are all that matter—no metadata payload (like hostname/port) is stored yet. Passing `new byte[]{}` avoids serializing unused data or passing `null`. |
| **`acl`** | `ZooDefs.Ids.OPEN_ACL_UNSAFE` | Access Control List granting `world:anyone` full permissions (`CREATE`, `READ`, `WRITE`, `DELETE`, `ADMIN`). Ideal for local development and learning; **unsafe in shared/production clusters** where any client could read or delete election ZNodes. |
| **`createMode`** | `CreateMode.EPHEMERAL_SEQUENTIAL` | Combines **Ephemeral** (automatically deleted by ZooKeeper if the client disconnects or its session expires) with **Sequential** (ZooKeeper atomically appends a strictly increasing, 10-digit zero-padded counter, e.g., `0000000000`, `0000000001`). |

### What `EPHEMERAL_SEQUENTIAL` Guarantees
1. **No Split-Brain Ordering Ambiguity:** Even if two nodes call `volunteerForLeadership()` at the exact same millisecond, ZooKeeper's consensus protocol (ZAB) serializes writes through the ZooKeeper leader and assigns strictly distinct, monotonically increasing sequence numbers.
2. **Automatic Cleanup on Crash:** Because the ZNode is `EPHEMERAL`, if the JVM crashes (`kill -9`) or loses network connectivity beyond the negotiated session timeout, ZooKeeper automatically deletes `/election/c_0000000000`—preventing a dead machine from remaining "leader" forever.
3. **Path Normalization:** After printing `"znode name " + znodeFullPath`, calling `znodeFullPath.replace(ELECTION_NAMESPACE + "/", "")` turns `"/election/c_0000000000"` into `"c_0000000000"` and stores it in `this.currentZnodeName`.

### Worker vs. ZNode: Don't Confuse the App With Its Ticket

> [!IMPORTANT]
> - **Worker (Node):** An actual running Java process (JVM) on a machine executing your business logic (`Main` + `LeaderElection`, `SendThread`, `EventThread`).
> - **ZNode (`/election/c_0000000001`):** Just a tiny, passive **entry/badge inside ZooKeeper's RAM** (like a numbered deli ticket or visitor badge). It does **not** run code—it simply represents that worker's candidacy and liveness.
> - **When a Worker Crashes:** Its JVM stops, heartbeats cease, and ZooKeeper automatically deletes its Ephemeral ZNode (removes its ticket from the board).

---

## 4. Electing the Leader (`electLeader()`)

Observed in `XiIKmFgHPv.png` (`LeaderElection.java`, lines 31–43):

```java
public void electLeader() throws KeeperException, InterruptedException {
    List<String> children = zooKeeper.getChildren(ELECTION_NAMESPACE, false);

    Collections.sort(children);
    String smallestChild = children.get(0);

    if(smallestChild.equals(currentZnodeName)) {
        System.out.println("I am the leader");
        return;
    }

    System.out.println("I am not the leader, " + smallestChild + " is the leader");
}
```

### Step-by-Step Mechanics
1. **Fetch Current Candidates (`getChildren`):**
   - `zooKeeper.getChildren(ELECTION_NAMESPACE, false)` asks ZooKeeper for all current child ZNode names under `"/election"`.
   - Passing `watch = false` means **do not register a `NodeChildrenChanged` watcher yet** (automatic re-election when a leader dies is added in the next lecture).
2. **Sort Candidates (`Collections.sort(children)`):**
   - `ZooKeeper.getChildren(...)` does **not** guarantee sorted order in its returned `List<String>`.
   - `Collections.sort(children)` sorts strings **lexicographically** (alphabetical/ASCII order).
   - **Why Lexicographical == Numerical Here:** Because ZooKeeper zero-pads sequential suffixes to **10 digits** (`0000000000`, `0000000001`, ..., `0000000009`, `0000000010`), string sorting produces the **exact same order** as integer sorting (`"c_0000000002" < "c_0000000010"`). Without zero-padding, `"c_10"` would wrongly sort before `"c_2"`.
3. **Pick the Winner (`children.get(0)`):**
   - `smallestChild` is the candidate with the lowest sequence number currently alive under `/election`.
   - If `smallestChild.equals(currentZnodeName)` is `true`, this JVM instance prints `"I am the leader"` and returns.
   - Otherwise, it prints `"I am not the leader, " + smallestChild + " is the leader"` (so every follower agrees on the exact same leader ZNode).

---

## 5. Complete `LeaderElection.java` Walkthrough

In `tYcKdMjnz0.png`, `Collections` and `List` are imported and both `volunteerForLeadership()` and `electLeader()` are wired into `main()` right after `connectToZookeeper()` and before `run()`:

```java
import org.apache.zookeeper.*;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

public class LeaderElection implements Watcher {
    private static final String ZOOKEEPER_ADDRESS = "localhost:2181";
    private static final int SESSION_TIMEOUT = 3000;
    private static final String ELECTION_NAMESPACE = "/election";
    private ZooKeeper zooKeeper;
    private String currentZnodeName;

    public static void main(String [] arg) throws IOException, InterruptedException, KeeperException {
        LeaderElection leaderElection = new LeaderElection();

        leaderElection.connectToZookeeper();
        leaderElection.volunteerForLeadership();
        leaderElection.electLeader();
        leaderElection.run();
        leaderElection.close();
        System.out.println("Disconnected from Zookeeper, exiting application");
    }

    public void volunteerForLeadership() throws KeeperException, InterruptedException {
        String znodePrefix = ELECTION_NAMESPACE + "/c_";
        String znodeFullPath = zooKeeper.create(znodePrefix, new byte[]{}, ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.EPHEMERAL_SEQUENTIAL);

        System.out.println("znode name " + znodeFullPath);
        this.currentZnodeName = znodeFullPath.replace(ELECTION_NAMESPACE + "/", "");
    }

    public void electLeader() throws KeeperException, InterruptedException {
        List<String> children = zooKeeper.getChildren(ELECTION_NAMESPACE, false);

        Collections.sort(children);
        String smallestChild = children.get(0);

        if(smallestChild.equals(currentZnodeName)) {
            System.out.println("I am the leader");
            return;
        }

        System.out.println("I am not the leader, " + smallestChild + " is the leader");
    }

    public void connectToZookeeper() throws IOException {
        this.zooKeeper = new ZooKeeper(ZOOKEEPER_ADDRESS, SESSION_TIMEOUT, this);
    }

    private void run() throws InterruptedException {
        synchronized (zooKeeper) {
            zooKeeper.wait();
        }
    }

    private void close() throws InterruptedException {
        this.zooKeeper.close();
    }
}
```

*(Lines 59+ in `XiIKmFgHPv.png` continue with `@Override public void process(WatchedEvent event)` from Topic 03, handling `EventType.None` and `SyncConnected` / `Disconnected`.)*

### Quick Note on Connection Timing in `main()`
Notice that `new ZooKeeper(...)` returns asynchronously before the TCP handshake finishes, yet `volunteerForLeadership()` calls `zooKeeper.create(...)` right after `connectToZookeeper()`. Under the hood, the ZooKeeper client **queues outbound requests** in `SendThread` and sends them once the session reaches `SyncConnected` (failing only if the connection cannot be established before timeout).

---

## 6. Packaging as a Standalone Fat JAR (`maven-assembly-plugin`)

In `tYcKdMjnz0.png`, after wiring `main()`, the lecture moves to `pom.xml` to configure standalone JAR packaging (summarized in `hSPKzCcocs.png`: *"We learned to package our application as a standalone jar file that can be easily deployed on any computer"*).

### Why a Regular JAR Is Not Enough
A standard `mvn package` builds a **thin JAR** containing only your compiled `LeaderElection.class` and `log4j.properties`:
- It does **not** embed `org.apache.zookeeper:zookeeper` or its transitive libraries (`log4j`, `slf4j`). Running it with `java -jar` throws `NoClassDefFoundError`.
- It does **not** specify which class holds `public static void main`, causing `no main manifest attribute`.

### Fat-JAR Configuration in `pom.xml`
Adding `maven-assembly-plugin` inside `<build><plugins>` bundles your classes, resources, **and** all runtime dependencies into one self-contained executable JAR ("uber JAR" / "fat JAR"):

```xml
<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-assembly-plugin</artifactId>
            <version>3.1.1</version>
            <configuration>
                <archive>
                    <manifest>
                        <mainClass>LeaderElection</mainClass>
                    </manifest>
                </archive>
                <descriptorRefs>
                    <descriptorRef>jar-with-dependencies</descriptorRef>
                </descriptorRefs>
            </configuration>
            <executions>
                <execution>
                    <id>make-assembly</id>
                    <phase>package</phase>
                    <goals>
                        <goal>single</goal>
                    </goals>
                </execution>
            </executions>
        </plugin>
    </plugins>
</build>
```

```mermaid
flowchart LR
    Src["LeaderElection.class + log4j.properties"] --> Assembly["maven-assembly-plugin (jar-with-dependencies, mainClass: LeaderElection)"]
    Deps["ZooKeeper 3.4.12 + Log4j + SLF4J JARs"] --> Assembly
    Cmd["mvn clean package"] --> Assembly
    Assembly --> FatJar["target/leader.election-1.0-SNAPSHOT-jar-with-dependencies.jar"]
```

### Build Command
```bash
mvn clean package
```
- **`clean`**: Deletes the previous `target/` directory so stale classes or old JARs cannot linger.
- **`package`**: Compiles `src/main/java`, copies `src/main/resources`, and runs the `make-assembly` execution to produce `target/leader.election-1.0-SNAPSHOT-jar-with-dependencies.jar`.

---

## 7. Running 4 JVM Instances Side-by-Side

As noted on the `Summary` slide (`hSPKzCcocs.png`: *"Tested our distributed algorithm locally with a group of instances and successfully elected a leader"*), once the standalone fat JAR is built, we simulate a 4-node distributed cluster on a single machine by launching **4 separate terminal windows**—each running its own independent JVM process against the same ZooKeeper server:

```bash
java -jar target/leader.election-1.0-SNAPSHOT-jar-with-dependencies.jar
```

```mermaid
flowchart TD
    subgraph Terminals["4 Separate Terminal Windows (4 Independent JVM Processes)"]
        JVM1["Instance 1 (java -jar ...) -> znode name /election/c_0000000000 -> I am the leader"]
        JVM2["Instance 2 (java -jar ...) -> znode name /election/c_0000000001 -> I am not the leader, c_0000000000 is the leader"]
        JVM3["Instance 3 (java -jar ...) -> znode name /election/c_0000000002 -> I am not the leader, c_0000000000 is the leader"]
        JVM4["Instance 4 (java -jar ...) -> znode name /election/c_0000000003 -> I am not the leader, c_0000000000 is the leader"]
    end

    ZK["ZooKeeper Server (localhost:2181) holding /election/c_0000000000 .. c_0000000003"]

    JVM1 <-->|"Session 1"| ZK
    JVM2 <-->|"Session 2"| ZK
    JVM3 <-->|"Session 3"| ZK
    JVM4 <-->|"Session 4"| ZK
```

### Expected Behavior Across the 4 Instances
1. **Prerequisites:** ZooKeeper is running on `localhost:2181` and the persistent parent ZNode `/election` already exists (`create /election ""` in `zkCli.sh`).
2. **Instance 1 starts:** Creates `/election/c_0000000000`. `getChildren("/election", false)` returns `["c_0000000000"]`. Since `smallestChild` equals `currentZnodeName`, it prints:
   - `znode name /election/c_0000000000`
   - `I am the leader`
3. **Instances 2, 3, and 4 start:** Each gets the next sequential ZNode (`c_0000000001`, `c_0000000002`, `c_0000000003`). When each runs `electLeader()`, `Collections.sort(children)` puts `c_0000000000` at index `0`, so all three print:
   - `I am not the leader, c_0000000000 is the leader`
4. **Why Each Process Stays Alive:** Every JVM blocks inside `run()` (`zooKeeper.wait()`), keeping its ZooKeeper session open and its `EPHEMERAL_SEQUENTIAL` ZNode alive until that instance is terminated.

---

## 8. Extra Real-World Context & Edge Cases

### 1. Which ZNode Java Creates vs. Manual Setup (`KeeperException.NoNodeException`)
ZooKeeper's `create(path, ...)` API is **not recursive** (unlike `mkdir -p`), so responsibilities are split between setup and runtime:
- **What Java creates:** `volunteerForLeadership()` only creates the **candidate** child ZNode (`/election/c_...` with `CreateMode.EPHEMERAL_SEQUENTIAL`).
- **What must already exist:** The parent ZNode `"/election"` must exist beforehand as a **Persistent** ZNode. If it is missing when `volunteerForLeadership()` runs, ZooKeeper throws `org.apache.zookeeper.KeeperException.NoNodeException` (`KeeperErrorCode = NoNode for /election/c_`).
- **Manual vs. Production setup:** For local testing, create `/election` once via `zkCli.sh` (`create /election ""`). In production, automate it idempotently at startup by checking `zooKeeper.exists("/election", false) == null` and creating it with `CreateMode.PERSISTENT`—wrapping that `create(...)` in a `try/catch` for `KeeperException.NodeExistsException` in case two nodes race to initialize `/election` simultaneously.
- Also note: an **Ephemeral** ZNode can **never** have children in ZooKeeper—parent namespace ZNodes like `/election` must always be `PERSISTENT`.

### 2. Why `watch = false` Means Automatic Re-Election Is Not Wired Yet
In `electLeader()`, we called:
```java
List<String> children = zooKeeper.getChildren(ELECTION_NAMESPACE, false);
```
Because `watch` is `false`:
- **Initial election works**, so all nodes agree on `c_0000000000` when they boot.
- **Failover does not happen yet:** If Instance 1 (`c_0000000000`) crashes, ZooKeeper deletes `/election/c_0000000000` after the session timeout, **but Instances 2, 3, and 4 are never notified**—they remain blocked in `zooKeeper.wait()` thinking `c_0000000000` is still the leader.
- **Coming next (and Herd Effect preview):** In the next lecture, we wire ZNode `Watcher`s for automatic re-election—specifically watching **only the immediate predecessor ZNode** (`exists(predecessorPath, this)`) rather than having every follower call `getChildren("/election", true)`, which avoids the **Herd Effect** (waking up hundreds of followers at once when only one node needs to react).

### 3. `KeeperException` vs. `InterruptedException`
Both `volunteerForLeadership()` and `electLeader()` declare `throws KeeperException, InterruptedException`. They represent two completely different failure categories:

| Exception | Package | Meaning & Typical Causes |
| :--- | :--- | :--- |
| **`KeeperException`** | `org.apache.zookeeper` | A **ZooKeeper protocol or server-state error**. Subclasses identify the exact cause: `NoNodeException` (parent `/election` missing), `NodeExistsException`, `ConnectionLossException` (network glitch during request), or `SessionExpiredException` (session timed out). |
| **`InterruptedException`** | `java.lang` | A **local JVM thread-interruption signal**. Thrown when another thread interrupts the current thread while it is blocked waiting for a synchronous ZooKeeper response (`create`, `getChildren`) or blocked inside `zooKeeper.wait()` / `zooKeeper.close()`. |

---

## 9. Common Questions & Runtime Gotchas

### 1. Why a Force-Killed Run #1 Still Appeared as Leader to Run #2 (`minSessionTimeout`)
If you force-kill Run #1 from an IDE (instead of letting it shut down cleanly), the JVM exits abruptly without calling `zooKeeper.close()`:
- Because ZooKeeper never received an explicit session-close packet, it waits for the session timeout to expire before deleting Run #1's `EPHEMERAL_SEQUENTIAL` ZNode.
- Even if your client requests a shorter timeout, ZooKeeper enforces **`minSessionTimeout = 2 * tickTime`** (with the default `tickTime = 2000ms`, that floor is **`4000ms` / 4 seconds**).
- If you restart Run #2 within **1–2 seconds**, Run #1's old `c_...` ZNode is still present in ZooKeeper, so Run #2 sees that stale ZNode as the leader until the 4-second timeout elapses.

### 2. Why Sequence Numbers Never Reset (Retired Numbers)
Even across `zkServer` restarts, new candidates continue incrementing (`c_0000000004`, `c_0000000005`, ...) rather than starting back at `0`:
- **`/election` persists its child counter** in ZooKeeper's on-disk transaction logs/snapshots (`logs/version-2/`), so restarting `zkServer` preserves the counter.
- **Signed 32-bit `int` capacity:** Sequence suffixes use a signed 32-bit integer (max `2,147,483,647`), which lasts **over 40 years** even at **100 crashes/minute**.
- **Why numbers are retired:** Never reusing sequence numbers prevents a stale/reconnecting node from hijacking an older identity and preserves **monotonic fencing tokens** across elections.
- **When it resets:** Only deleting the `/election` ZNode itself or wiping ZooKeeper's `logs/` directory resets the counter to `0`.

### 3. Java 16+ / 25 `javac` Compilation Collision (`org.apache.jute.Record` vs. `java.lang.Record`)
When compiling directly with `javac` on **Java 16+ (including Java 25)** against the `zookeeper-3.4.12.jar` shipped in the binary release archive:
- That archive JAR bundles `.java` source files (`Stat.java`, `ACL.java`, `Id.java`) alongside compiled `.class` files.
- If `javac` scans those bundled `.java` files on the classpath, `org.apache.jute.Record` collides with `java.lang.Record` (introduced in Java 16).
- **Clean fixes:** Compile via Maven (which resolves the clean `.m2` repository artifact) or pass **`javac -implicit:none`** so `javac` does not compile or inspect implicit source files inside dependency JARs.

---

## Grouped Lecture Screenshots Reference

All 4 lecture screenshots originally saved in `2026-12/` have been analyzed and moved into `topics/04-leader-election-implementation-and-packaging/screenshots/` in chronological save order:

1. [3hyiG5JEu9.png](./screenshots/3hyiG5JEu9.png) — *Adding `ELECTION_NAMESPACE`, `currentZnodeName`, and `volunteerForLeadership()` in `LeaderElection.java`* (IntelliJ IDEA `~/Development/leader-election`: `zooKeeper.create(znodePrefix, new byte[]{}, ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.EPHEMERAL_SEQUENTIAL)` and stripping `ELECTION_NAMESPACE + "/"` from `znodeFullPath`)
2. [tYcKdMjnz0.png](./screenshots/tYcKdMjnz0.png) — *Wiring `volunteerForLeadership()` and `electLeader()` in `main()` & Selecting `pom.xml`* (Adds `Collections` and `List` imports, calls `volunteerForLeadership()` and `electLeader()` in `main()`, and hovers `pom.xml` to add Fat-JAR assembly configuration)
3. [XiIKmFgHPv.png](./screenshots/XiIKmFgHPv.png) — *Implementing `electLeader()` in `LeaderElection.java`* (`zooKeeper.getChildren(ELECTION_NAMESPACE, false)`, `Collections.sort(children)`, comparing `smallestChild.equals(currentZnodeName)` to print `"I am the leader"` or `"I am not the leader, " + smallestChild + " is the leader"`)
4. [hSPKzCcocs.png](./screenshots/hSPKzCcocs.png) — *Lecture Summary Slide* (Summarizes implementing Part 1 of Leader Election, packaging as a standalone JAR file, and testing locally with a group of instances to elect a leader)
