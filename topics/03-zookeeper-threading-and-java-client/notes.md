# Topic 03: ZooKeeper Client Threading Model & Java API Connection

> **Source Context:** Notes synthesized from Lecture 4 (*ZooKeeper Threading Model & Java API Connection*), expanded from scratch with Java `wait()`/`notifyAll()` concurrency details, session timeout negotiation math (`tickTime`), `WatchedEvent.KeeperState` lifecycle semantics, and production Apache Curator context.

---

## Table of Contents
1. [ZooKeeper Client Library Threading Model](#1-zookeeper-client-library-threading-model)
2. [Maven Project Setup (`pom.xml`)](#2-maven-project-setup-pomxml)
3. [Event-Driven `Watcher`s & Connecting to ZooKeeper (`LeaderElection`)](#3-event-driven-watchers--connecting-to-zookeeper-leaderelection)
4. [Configuring Logging (`log4j.properties`)](#4-configuring-logging-log4jproperties)
5. [Why `main` Exits Immediately & Thread Synchronization (`wait` / `notifyAll`)](#5-why-main-exits-immediately--thread-synchronization-wait--notifyall)
6. [Debugger Observations: `EventThread` & Negotiated `4000ms` Timeout](#6-debugger-observations-eventthread--negotiated-4000ms-timeout)
7. [Extra Real-World Context](#7-extra-real-world-context)
8. [External Classes & Libraries Used](#8-external-classes--libraries-used)
9. [Grouped Lecture Screenshots Reference](#grouped-lecture-screenshots-reference)

---

## 1. ZooKeeper Client Library Threading Model

### From-Scratch Intuition: Process vs. Thread
Before diving into ZooKeeper's client internals, it helps to separate two core OS/JVM concepts:
- **Process (Isolated Memory Box):** When you run a Java application (`java LeaderElection`), the operating system starts a **JVM process** with its own isolated memory space (heap, file descriptors, network sockets). Two separate processes cannot directly read each other's variables.
- **Thread (Independent Worker Inside the Same Process):** Inside that single JVM process, you can run multiple **threads**—independent execution lines working concurrently while **sharing the same process memory** (such as your `ZooKeeper` client instance and shared application state).

### The Restaurant Kitchen Analogy
When a Java application instantiates `new ZooKeeper(connectString, sessionTimeout, watcher)`, the constructor returns **immediately**—before a TCP connection to ZooKeeper is even established. Rather than blocking your application thread on network I/O, the ZooKeeper Java client library operates using **three distinct threads** inside your JVM process. You can picture the process as a **restaurant kitchen**:
- **`main` Thread — The Head Chef:** Runs your `public static void main(...)` entry point and application logic, creates the `ZooKeeper` handle, and issues API calls (`create`, `getChildren`, `close`).
- **IO Thread (`SendThread`) — The Courier:** Handles all network socket trips to the ZooKeeper server (`localhost:2181`)—sending requests, reading responses, and dispatching periodic **heartbeat pings** to keep the session alive.
- **Event Thread (`EventThread`) — The Order Bell:** Picks up incoming notifications queued by the Courier and delivers your `Watcher.process(WatchedEvent)` callbacks **one by one in exact arrival order**.

```mermaid
flowchart LR
    subgraph AppJVM["Java Application JVM Process"]
        Main["main Thread (Application Logic)"]
        Send["IO Thread / SendThread (Network TCP, Requests, Pings)"]
        Event["Event Thread / EventThread (Watcher Callbacks in FIFO Order)"]
        Queue["Event Queue (FIFO Ordered Notifications)"]

        Main -->|"new ZooKeeper(...) / API Calls"| Send
        Send -->|"Enqueue Connection & ZNode Events"| Queue
        Queue -->|"Dispatch One-by-One"| Event
        Event -->|"process(WatchedEvent)"| Main
    end

    ZKServer["ZooKeeper Server (localhost:2181)"]
    Send <-->|"TCP Connection, Requests/Responses, Heartbeat Pings"| ZKServer
```

### Responsibilities of Each Thread
1. **`main` Thread (Application Thread):**
   - Runs your `public static void main(...)` entry point and business logic.
   - Creates the `ZooKeeper` client object and invokes API methods (such as `create`, `getChildren`, `close`).
   - Because ZooKeeper's connection setup is **asynchronous and event-driven**, `main` would finish and terminate the entire JVM if you do not explicitly coordinate it to stay alive while waiting for events.
2. **IO Thread (`SendThread`):**
   - Opens and maintains the underlying **TCP socket connection** to the ZooKeeper server (`localhost:2181`).
   - Serializes and sends client **requests** (create ZNode, read ZNode, etc.) and reads **responses**.
   - Sends periodic **heartbeat pings** to keep the client session alive and detects **session timeouts** or connection drops.
   - Never runs user watcher callbacks directly (so slow user code cannot stall heartbeats and accidentally expire the session).
3. **Event Thread (`EventThread`):**
   - Pulls events from an internal FIFO queue populated by `SendThread` and invokes your `Watcher.process(WatchedEvent event)` callback.
   - Delivers **connection/disconnection state changes** (such as `SyncConnected`, `Disconnected`, `Expired`) and **ZNode watcher notifications** (e.g., node created, deleted, children changed).
   - **Strict Ordering Guarantee:** All watcher callbacks execute **serially on `EventThread` in the exact order of arrival**, ensuring your watcher sees state transitions consistently without concurrent callback races.

### Why `SendThread` and `EventThread` Must Be Separate
Why not use a single background thread for both network I/O and watcher callbacks?  
`Watcher.process(WatchedEvent)` executes **your application's code** (coordination logic, logging, database calls, or blocking synchronization). If one background thread ran both network pings and user `process(event)` callbacks, a slow or blocked callback would freeze the thread—halting outbound **heartbeat pings** and causing the ZooKeeper server to **falsely time out the session** and delete its Ephemeral ZNodes. Separating `SendThread` (network I/O + heartbeats) from `EventThread` (callback delivery) isolates session health from slow user code.

### Daemon Threads & Why `main` Exits Without `wait()`
In Java, threads are either **non-daemon** (user) threads or **daemon** (background service) threads:
- The JVM terminates **immediately** as soon as all **non-daemon** threads finish—even if daemon threads are still running.
- `main` is a **non-daemon** thread, whereas ZooKeeper's `SendThread` and `EventThread` are created as **daemon threads**.
- Because `new ZooKeeper(...)` returns asynchronously before the TCP handshake completes, if `main` finishes without pausing via `wait()` (or another synchronization mechanism), the JVM shuts down immediately and kills `SendThread` and `EventThread` before `SyncConnected` ever arrives.

---

## 2. Maven Project Setup (`pom.xml`)

In IntelliJ IDEA (`leader-election` at `~/Development/leader-election`), the project is initialized as a standard Apache Maven project (`pom.xml`).

### Initial Project Coordinates (Observed in `E1qq1Bqupz.png`)
```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>distributed.systems</groupId>
    <artifactId>leader.election</artifactId>
    <version>1.0-SNAPSHOT</version>

</project>
```

### Full Dependencies & Build Plugins (`pom.xml`)
To compile with Java 8, pull in the ZooKeeper Java client library, and package a runnable fat JAR for multi-instance testing later, the project configures:

| Element | Value | Purpose |
| :--- | :--- | :--- |
| **`<groupId>`** | `distributed.systems` | Maven namespace for the project |
| **`<artifactId>`** | `leader.election` | Project artifact name |
| **`<version>`** | `1.0-SNAPSHOT` | Active development version |
| **`org.apache.zookeeper:zookeeper`** | `3.4.12` | Official Apache ZooKeeper Java client library (and transitive Log4j/SLF4J dependencies) |
| **`maven-compiler-plugin`** | `3.8.0` (`source` / `target`: `1.8`) | Enforces Java 8 (JDK `1.8`) compilation |
| **`maven-assembly-plugin`** | `jar-with-dependencies` (`mainClass`: `LeaderElection`) | Packages `LeaderElection` and all dependencies into a single executable JAR (`mvn package`) |

```mermaid
flowchart TD
    Root["leader-election/"]
    Pom["pom.xml (ZooKeeper 3.4.12 + Java 1.8)"]
    Src["src/main/"]
    Java["java/LeaderElection.java"]
    Res["resources/log4j.properties"]
    Target["target/ (Compiled Classes & Fat JAR)"]

    Root --> Pom
    Root --> Src
    Src --> Java
    Src --> Res
    Root --> Target
```

---

## 3. Event-Driven `Watcher`s & Connecting to ZooKeeper (`LeaderElection`)

### From Scratch: Polling vs. Event-Driven Callbacks
When a client needs to know about state changes in a distributed system (such as *"Did the connection succeed?"* or *"Did the leader ZNode get deleted?"*), there are two patterns:
- **Polling (Pull Model):** The client repeatedly asks the server *"Has anything changed yet?"* in a loop. Polling slowly reacts late; polling aggressively **wastes client CPU, saturates network bandwidth, and overloads the ZooKeeper server** with redundant read requests.
- **Event-Driven Callbacks (Push Model — ZooKeeper `Watcher`):** You register a callback once and let your application sleep or do other work. The instant the state changes, ZooKeeper notifies the client and triggers your callback—using **zero polling CPU or wasted network traffic**.

### What `Watcher` and `WatchedEvent` Are
`org.apache.zookeeper.Watcher` is a Java interface with a single method:
```java
public interface Watcher {
    void process(WatchedEvent event);
}
```
When an event fires, `EventThread` calls `process(WatchedEvent event)` and passes a **`WatchedEvent`** object containing **three fields**:

| Field / Getter | Type | What It Represents |
| :--- | :--- | :--- |
| **`KeeperState`** (`event.getState()`) | `Event.KeeperState` | Current client-server session state (e.g., `SyncConnected`, `Disconnected`, `Expired`). |
| **`EventType`** (`event.getType()`) | `Event.EventType` | What happened: `None` (connection lifecycle event) or a ZNode mutation (`NodeCreated`, `NodeDeleted`, `NodeDataChanged`, `NodeChildrenChanged`). |
| **`path`** (`event.getPath()`) | `String` | The affected ZNode path (e.g., `"/election/c_0000000001"`), or **`null`** for connection lifecycle events. |

### Two Categories of `WatchedEvent`
1. **Connection Lifecycle Events (`EventType.None`, `path = null`):**
   - Report transitions in the client's ZooKeeper session rather than a specific ZNode.
   - Common `KeeperState` values: `SyncConnected` (connected/reconnected), `Disconnected` (TCP drop while session may still be alive), and `Expired` (session timed out on the server).
2. **ZNode Watch Events (`path != null`):**
   - Report mutations to a specific ZNode or its children subscribed to via `exists()`, `getData()`, or `getChildren()`.
   - Common `EventType` values: `NodeCreated`, `NodeDeleted`, `NodeDataChanged`, and `NodeChildrenChanged`.

### One-Time Trigger Rule vs. Default Connection `Watcher`
- **ZNode Watches (One-Time Trigger Rule):** Any watch registered on a ZNode (`exists`, `getData`, `getChildren`) fires **only once** and is then removed by ZooKeeper. To keep receiving notifications for subsequent changes on that ZNode, your code **must re-register the watch** (and re-read the current ZNode state in case changes occurred before re-registration).
- **Default Connection `Watcher` (Object Lifetime):** The `Watcher` passed into `new ZooKeeper(connectString, sessionTimeout, watcher)` is the **default connection watcher**. Unlike ZNode watches, it **keeps firing for the entire lifetime** of that `ZooKeeper` object across connection state changes (`SyncConnected`, `Disconnected`, `Expired`) until `zooKeeper.close()`.

### Async `new ZooKeeper(...)` & `watcher.process(event)` Flow
The sequence below shows how `Main Thread`, `IO Thread (SendThread)`, `Event Thread (EventThread)`, and `ZooKeeper Server` interact when creating a `ZooKeeper` client and receiving watcher callbacks:

```mermaid
sequenceDiagram
    participant Main as "Main Thread"
    participant IO as "IO Thread (SendThread)"
    participant Event as "Event Thread (EventThread)"
    participant ZK as "ZooKeeper Server"

    Main->>IO: new ZooKeeper(connectString, sessionTimeout, watcher)
    Note over IO,Event: Spawns daemon SendThread and EventThread
    IO-->>Main: Returns ZooKeeper handle immediately (non-blocking)

    IO->>ZK: TCP Connect + Session Handshake
    ZK-->>IO: Session Established (SyncConnected)
    IO->>Event: Enqueue WatchedEvent(SyncConnected, None, null)
    Event->>Main: watcher.process(event)

    Note over Main,ZK: Default watcher stays active for lifetime; ZNode watches fire once
    Main->>IO: getChildren(path, watcher) [ZNode watch]
    IO->>ZK: Register one-time ZNode watch
    ZK-->>IO: ZNode Watch Triggered (NodeChildrenChanged, path)
    IO->>Event: Enqueue WatchedEvent(SyncConnected, NodeChildrenChanged, path)
    Event->>Main: watcher.process(event) [re-register to watch again]
```

### Class Architecture: How `LeaderElection` Is Structured

At a high level, `LeaderElection` splits its work across **two concurrent halves** inside the same JVM process, bridged by a single shared object lock:

1. **Main Thread Lifecycle (`main`):**
   - `main()` → `connectToZookeeper()` (instantiates `new ZooKeeper(...)`, spawning the background daemon `SendThread` and `EventThread`) → `run()` (blocks on `zooKeeper.wait()` so the non-daemon `main` thread does not exit prematurely) → `close()` (calls `zooKeeper.close()` to shut down `SendThread`/`EventThread` cleanly and exits).
2. **EventThread Callback (`Watcher.process`):**
   - Executes asynchronously on `EventThread` whenever ZooKeeper delivers a `WatchedEvent`.
   - Handles connection lifecycle events (`EventType.None`): `SyncConnected` logs a successful connection, whereas `Disconnected` acquires the monitor and calls `zooKeeper.notifyAll()` to wake `main`. Later in the full Leader Election algorithm, `process(...)` will also handle ZNode events such as `NodeDeleted` to trigger re-election.

#### Why `synchronized (zooKeeper)` Is the Shared Waiting-Room Monitor
In Java, a thread can only call `obj.wait()` or `obj.notifyAll()` while holding `obj`'s intrinsic monitor lock (otherwise the JVM throws `IllegalMonitorStateException`). Because both `main` and `EventThread` already hold references to the same `zooKeeper` instance, `synchronized (zooKeeper)` turns that object into a **shared waiting room** between the two threads:
- **`main` enters the waiting room:** In `run()`, `main` acquires `synchronized (zooKeeper)` and calls `zooKeeper.wait()`, which **atomically releases the lock** and puts `main` to sleep with zero CPU usage.
- **`EventThread` rings the bell:** On disconnect, `EventThread` acquires `synchronized (zooKeeper)` inside `process(...)` and calls `zooKeeper.notifyAll()`, waking `main` so it can reacquire the lock, exit `run()`, and run `close()`.

```mermaid
flowchart TD
    subgraph MainHalf["Main Thread Lifecycle"]
        M1["main()"]
        M2["connectToZookeeper()"]
        M3["run(): zooKeeper.wait()"]
        M4["close(): Stop SendThread/EventThread and Exit"]
        M1 --> M2 --> M3
        M3 -.->|"Resumes After Wakeup"| M4
    end

    Monitor["Shared Waiting-Room Monitor: synchronized (zooKeeper)"]

    subgraph EventHalf["EventThread Callback (Watcher.process)"]
        E1["WatchedEvent Arrives"]
        E2{"EventType / KeeperState"}
        E3["None / SyncConnected: Log Connected"]
        E4["None / Disconnected: zooKeeper.notifyAll()"]
        E5["Future (NodeDeleted): Trigger Re-election"]
        E1 --> E2
        E2 -->|"Connected"| E3
        E2 -->|"Disconnected"| E4
        E2 -.->|"Later in Leader Election"| E5
    end

    M3 -->|"Acquires Lock, Calls wait(), Releases Lock"| Monitor
    E4 -->|"Acquires Lock, Calls notifyAll()"| Monitor
    Monitor -->|"Wakes main Thread"| M4
```

### Connecting in `LeaderElection.java`
In `src/main/java/LeaderElection.java`, the class implements ZooKeeper's `org.apache.zookeeper.Watcher` interface so it can receive lifecycle and ZNode events asynchronously.

#### Key Fields & Methods
1. **Configuration Constants:**
   - `private static final String ZOOKEEPER_ADDRESS = "localhost:2181";` — Host and TCP `clientPort` where ZooKeeper listens. (In a multi-node production ensemble, this string is a comma-separated list like `"zk1:2181,zk2:2181,zk3:2181"`.)
   - `private static final int SESSION_TIMEOUT = 3000;` — Requested client session timeout in milliseconds (`3` seconds). If ZooKeeper does not hear from this client within the negotiated timeout, it considers the client dead and deletes its Ephemeral ZNodes.
   - `private ZooKeeper zooKeeper;` — Handle to the ZooKeeper client instance.
2. **`connectToZookeeper()`:**
   ```java
   public void connectToZookeeper() throws IOException {
       this.zooKeeper = new ZooKeeper(ZOOKEEPER_ADDRESS, SESSION_TIMEOUT, this);
   }
   ```
   Passing `this` registers the `LeaderElection` instance as the **default `Watcher`** for connection-level events.
3. **`Watcher.process(WatchedEvent event)`:**
   Called on `EventThread` whenever a watched event fires. Connection lifecycle events have `event.getType() == Event.EventType.None`:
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
       }
   }
   ```

#### Why Both `implements Watcher` and `private ZooKeeper zooKeeper`?
Having `LeaderElection implements Watcher` while also holding `private ZooKeeper zooKeeper` is not redundant—the two represent complementary OOP roles:

- **`ZooKeeper` is a Class, `Watcher` is an Interface:** `ZooKeeper` is the concrete **client connection class** (not a method)—the handle you instantiate to talk to the server. `Watcher` is an **event-listener interface** providing the callback capability to react when ZooKeeper pushes an event back.
- **The Phone Analogy:**
  - **`LeaderElection`** = **You** (the application node).
  - **`private ZooKeeper zooKeeper` (HAS-A)** = **Your Phone**, used to call the server (`create()`, `getChildren()`, `close()`).
  - **`implements Watcher` (IS-A)** = **Your ability to answer when the phone rings** (`process()`). Passing `this` to `new ZooKeeper(..., this)` tells the phone *who* to ring.
- **Why combine them in one class?** You *could* place `Watcher` in a separate class, but inside `process()` you immediately need direct access to `this.zooKeeper` (e.g., for `zooKeeper.notifyAll()`, `getChildren()`, and `exists()`). Combining **HAS-A `ZooKeeper`** and **IS-A `Watcher`** in `LeaderElection` avoids passing object references back and forth between two classes.

---

## 4. Configuring Logging (`log4j.properties`)

When running the ZooKeeper `3.4.12` client for the first time without a logging configuration, Log4j prints a warning to stderr (`log4j:WARN No appenders could be found for logger (org.apache.zookeeper.ZooKeeper)`). Placing `log4j.properties` inside **`src/main/resources/`** puts it directly on the Maven classpath and eliminates the warning.

```properties
log4j.rootLogger=WARN, zookeeper
# Direct log messages to stdout
log4j.appender.zookeeper=org.apache.log4j.ConsoleAppender
log4j.appender.zookeeper.Target=System.out
log4j.appender.zookeeper.layout=org.apache.log4j.PatternLayout
log4j.appender.zookeeper.layout.ConversionPattern=%d{HH:mm:ss} %-5p %c{1}:%L - %m%n
```

### `DEBUG` vs. `WARN`
- **`DEBUG` level:** Prints every internal ZooKeeper client action—including every periodic **heartbeat ping** sent by `SendThread` to the server. That makes console output very noisy and drowns out your own `System.out.println` logs.
- **`WARN` level:** Suppresses routine `INFO`/`DEBUG` heartbeat chatter while still surfacing warnings and errors cleanly via `ConsoleAppender` (`System.out`) formatted with `PatternLayout` (`HH:mm:ss LEVEL Class:Line - Message`).

---

## 5. Why `main` Exits Immediately & Thread Synchronization (`wait` / `notifyAll`)

### The Problem: Asynchronous Connection Handshake
If `main` simply calls `leaderElection.connectToZookeeper()` and returns, the program prints nothing and exits with code `0`:
1. `main` calls `new ZooKeeper(...)`, which spawns `SendThread` and `EventThread` (daemon threads) and returns immediately.
2. `main` reaches the end of `main()` and exits before `SendThread` finishes the TCP handshake and before `EventThread` invokes `process(WatchedEvent)` with `SyncConnected`.
3. The JVM shuts down immediately because no non-daemon threads remain.

### The Solution: Coordinating `main` and `EventThread` via `zooKeeper`'s Monitor Lock
To keep the application alive while connected and exit cleanly upon disconnection:
1. **`run()` puts `main` to sleep** using `zooKeeper.wait()` inside a `synchronized (zooKeeper)` block.
2. **Only non-`SyncConnected` events wake `main`:** On `SyncConnected`, `process(WatchedEvent)` only prints and intentionally does *not* call `notifyAll()`, keeping `main` parked so the application stays alive while connected. On other connection events (such as `Disconnected` or `Expired`—not yet distinguished separately in this starter code), `EventThread` enters `synchronized (zooKeeper)` and calls **`zooKeeper.notifyAll()`** to wake `main`.
3. **`close()` cleanly tears down client resources** by calling `this.zooKeeper.close()`, closing the TCP connection and terminating `SendThread` and `EventThread` gracefully, followed by printing `"Disconnected from Zookeeper, exiting application"`.

#### How `synchronized (zooKeeper)`, `.wait()`, and `.notifyAll()` Work Together

```java
// In run() on main thread:
synchronized (zooKeeper) {
    zooKeeper.wait();
}

// In process() on EventThread (on disconnect):
synchronized (zooKeeper) {
    System.out.println("Disconnected from Zookeeper event");
    zooKeeper.notifyAll();
}
```

- **Why `wait()`, `notify()`, and `notifyAll()` exist on `java.lang.Object` (and what `synchronized (obj)` means):** Every Java class implicitly extends `Object`, so every object instance inherits an intrinsic **monitor lock** (an invisible padlock) along with `.wait()`, `.notify()`, and `.notifyAll()`. Wrapping code in `synchronized (obj) { ... }` acquires that monitor to define a **critical section** that only **one thread** can hold at a time; any other thread reaching `synchronized (obj)` waits at `{` until the holder exits `}` (or calls `.wait()`).
  - **Practical detail:** `zooKeeper` must be non-null before `synchronized (zooKeeper)` executes (otherwise Java throws `NullPointerException`). Because every object carries a monitor, any shared object can serve as the lock—`LeaderElection` simply reuses the existing `zooKeeper` handle instead of allocating a separate `new Object()`.
- **The Meeting Room Key + Waiting Bench Analogy (`IllegalMonitorStateException`):** Picture `synchronized (zooKeeper)` as holding the **only key to a meeting room**, `.wait()` as sitting on the **waiting bench** inside, and `.notifyAll()` as **ringing the wakeup bell**.
  - Java **requires** you to hold the room's key (`synchronized (zooKeeper)`) before calling `.wait()` or `.notifyAll()`—otherwise the JVM throws `IllegalMonitorStateException`.
  - **Why?** It prevents **missed wakeups** (a race condition where `EventThread` calls `notifyAll()` right before `main` starts waiting, leaving `main` asleep forever). Sharing the lock guarantees waiting and notifying cannot race past each other.
- **Lock Handoff Step-by-Step:**
  1. `main` acquires `zooKeeper`'s lock upon entering `synchronized (zooKeeper)` in `run()`.
  2. `zooKeeper.wait()` **atomically releases the lock and puts `main` to sleep** (zero CPU), handing the key back so `EventThread` is not blocked.
  3. On disconnect, `EventThread` acquires `zooKeeper`'s lock inside `process(...)`.
  4. `EventThread` calls `zooKeeper.notifyAll()`, signaling `main` to wake up (though `main` must still wait for the key).
  5. `EventThread` exits `}` and releases the lock → `main` **re-acquires the lock**, exits `synchronized` in `run()`, and proceeds to `close()`.
- **Why `wait()` Needs `synchronized` Even Without `count++`:**
  - Even though there is no shared mutation like `count++`, `main` and `EventThread` still coordinate across a critical check-and-sleep boundary.
  - **The Lost Wakeup Problem:** Without a lock protecting the check-and-sleep step, `EventThread` could call `notifyAll()` in the nanosecond right *before* `main` actually goes to sleep—causing `notifyAll()` to vanish into an empty room and `main` to sleep forever.
  - **Atomic Sleep Entry (`IllegalMonitorStateException`):** Wrapping both `wait()` and `notifyAll()` in `synchronized (zooKeeper)` makes releasing the lock and entering sleep **atomic**, which is why Java enforces it at the JVM level (`IllegalMonitorStateException` if omitted).
  - **Production Guard:** In production code, wrapping `wait()` in a `while (!disconnected)` loop handles early disconnects and spurious wakeups cleanly.

```mermaid
sequenceDiagram
    participant Main as "main Thread"
    participant Send as "SendThread (IO)"
    participant ZK as "ZooKeeper Server (:2181)"
    participant Event as "EventThread"

    Main->>Send: new ZooKeeper("localhost:2181", 3000, this)
    Main->>Main: run() -> synchronized(zooKeeper) { zooKeeper.wait() }
    Note over Main: main thread sleeps (zero CPU)

    Send->>ZK: TCP Connect + Session Request (3000ms)
    ZK-->>Send: Session Established (Negotiated = 4000ms)
    Send->>Event: Enqueue Watcher Event (Type=None, State=SyncConnected)
    Event->>Event: process(event) -> "Successfully connected to Zookeeper"

    loop Heartbeats while alive
        Send->>ZK: Ping
        ZK-->>Send: Pong
    end

    Note over ZK: Server stopped (zkServer.sh stop / Ctrl+C)
    Send--xZK: TCP Connection Lost
    Send->>Event: Enqueue Watcher Event (Type=None, State=Disconnected)
    Event->>Event: process(event) -> synchronized(zooKeeper) { zooKeeper.notifyAll() }
    Event-->>Main: Wakes up main thread

    Main->>Send: close() -> zooKeeper.close()
    Main->>Main: Print "Disconnected from Zookeeper, exiting application" & exit
```

- **Java Threading & `synchronized` Quick Reference:**
  - **`thread.start()` vs. `thread.run()`:** When launching Java `Thread`s (such as ZooKeeper's internal `SendThread` and `EventThread`), calling `thread.start()` allocates a new execution thread scheduled by the OS/JVM; calling `thread.run()` directly just executes the method synchronously on the current thread. (Note: `LeaderElection.run()` in our class is just an ordinary helper method, not a `Thread`.)
  - **Two Guarantees of `synchronized`:**
    1. **Mutual Exclusion:** Only one thread can execute inside blocks/methods guarded by the same monitor lock at a time.
    2. **Memory Visibility (`happens-before`):** Exiting a `synchronized` block flushes writes to main memory so the next thread acquiring that same lock sees up-to-date values rather than stale CPU-cached state.
  - **Three Forms of `synchronized`:**
    1. **Synchronized Instance Method** (`synchronized void m()`): Locks on **`this`**.
    2. **Synchronized Block** (`synchronized (lock) { ... }`): Locks on an explicit object reference—**this is what `LeaderElection` uses on `zooKeeper`**, narrowing the critical section and sharing the ZooKeeper handle as the monitor.
    3. **Static Synchronized Method** (`static synchronized void m()`): Locks on **`ClassName.class`** across all instances.
  - **`synchronized` vs. `volatile` & Key Caveats:**
    - **`synchronized` vs. `volatile`:** `volatile` provides **memory visibility only**, not mutual exclusion or atomicity (e.g., compound `count++` remains unsafe); `synchronized` provides both and is required for `.wait()`/`.notifyAll()`.
    - **Deadlock Risk:** Acquiring multiple locks in **opposite orders** across threads (e.g., Thread A holds `lock1` waiting for `lock2`, while Thread B holds `lock2` waiting for `lock1`) freezes both threads—always lock in a consistent order.
    - **Modern `java.util.concurrent` Alternatives:** Prefer higher-level utilities when appropriate: `ReentrantLock` (interruptible/timed locks), `AtomicInteger` (lock-free atomic updates), `CountDownLatch` (clean one-shot waiting instead of raw `wait()`/`notifyAll()`), and `ConcurrentHashMap` (high-concurrency maps).

### Observed Output (`B1Bc4nUaWL.png`)
When `LeaderElection` runs in IntelliJ (`jdk1.8.0_161`) while ZooKeeper is running, `EventThread` prints:
```text
Successfully connected to Zookeeper
```
And `main` stays paused inside `run()` (`zooKeeper.wait()`) until the ZooKeeper server is stopped in the terminal (`1. bash`), at which point `EventThread` receives `Disconnected`, calls `zooKeeper.notifyAll()`, and `main` calls `leaderElection.close()` and prints `"Disconnected from Zookeeper, exiting application"`.

---

## 6. Debugger Observations: `EventThread` & Negotiated `4000ms` Timeout

During the lecture's IntelliJ debugger walkthrough (putting a breakpoint inside `process(WatchedEvent event)`):

1. **Which thread executes `process(...)`?**
   - Inspecting the debugger stack frame shows **`EventThread`** (not `main` and not `SendThread`) executing `LeaderElection.process(WatchedEvent)` when `Disconnected` fires.
2. **Why is the negotiated session timeout `4000` ms when we passed `SESSION_TIMEOUT = 3000` ms?**
   - Inspecting the `ZooKeeper` / `ClientCnxn` object in the debugger reveals `negotiatedSessionTimeout = 4000`, even though our constant was `3000`.
   - **Why?** The ZooKeeper **server** (not the client) enforces minimum and maximum bounds on session timeouts based on **`tickTime`** from `zoo.cfg` (default `tickTime = 2000` ms):

$$\text{minSessionTimeout} = 2 \times \text{tickTime} = 2 \times 2000\text{ ms} = 4000\text{ ms}$$

$$\text{maxSessionTimeout} = 20 \times \text{tickTime} = 20 \times 2000\text{ ms} = 40000\text{ ms}$$

   - Because our requested `3000` ms is below the server's `minSessionTimeout` of `4000` ms, the server silently **clamps** the negotiated timeout up to **`4000` ms** during the session handshake.

---

## 7. Extra Real-World Context

### 1. Spurious Wakeups: `while` Loop vs. Single `wait()`
In the introductory lecture code, `run()` uses a single `zooKeeper.wait()` call. In production Java concurrency, **`Object.wait()` can occasionally experience spurious wakeups** (waking up without an explicit `notify()`/`notifyAll()` from your application, or waking up due to a condition that hasn't actually completed).
- **Best Practice:** Always guard `wait()` inside a **`while` loop** checking a boolean/volatile condition flag (e.g., `while (!shouldExit) { zooKeeper.wait(); }`) rather than a bare `if` or unguarded `wait()`, and set `shouldExit = true` before calling `zooKeeper.notifyAll()`.

### 2. Key `WatchedEvent.KeeperState` States
When `event.getType() == Event.EventType.None`, `event.getState()` tells you the current session/connection state:

| `KeeperState` | Meaning | What Should Your App Do? |
| :--- | :--- | :--- |
| **`SyncConnected`** | Client is connected (or reconnected) to a ZooKeeper server and the session is valid. | Proceed with coordination logic / register watches. |
| **`Disconnected`** | TCP connection to the current ZooKeeper server dropped (e.g., network blip or server restart), **but the session has NOT expired yet**. ZooKeeper client will automatically try to reconnect. | Pause leader/worker assumptions; do **not** assume another node hasn't taken over if the outage lasts longer than the session timeout. *(Note: in this simple demo, `else` exits immediately on `Disconnected`.)* |
| **`Expired`** | The client stayed disconnected longer than `negotiatedSessionTimeout` (`4000ms`), so the ZooKeeper server **destroyed the session and deleted all its Ephemeral ZNodes**. | **Critical:** The client cannot recover an expired session. You must create a **brand-new `ZooKeeper` instance** (or exit and let a supervisor restart the process) and re-run leader election from scratch. |

### 3. Apache Curator in Production Java Systems
Using the raw `org.apache.zookeeper.ZooKeeper` API directly is ideal for learning how distributed coordination works under the hood, but raw ZooKeeper has sharp edges in production (handling `KeeperState.Expired`, connection loss retries, watch re-registration, and leader-election boilerplate).
- In production Java systems, teams almost always use **[Apache Curator](https://curator.apache.org/)** (originally built at Netflix):
  - Wraps raw `ZooKeeper` with automatic connection management, exponential-backoff retries, and clean session-expiration handling.
  - Provides battle-tested recipes out of the box—such as `LeaderLatch`, `LeaderSelector`, distributed locks (`InterProcessMutex`), and distributed barriers—built atop the exact same ZNode and Watcher primitives we are writing manually.

---

## 8. External Classes & Libraries Used

Quick reference for the third-party APIs, transitive dependencies, and JDK types introduced in Topic 03 (`org.apache.zookeeper:zookeeper:3.4.12` via `pom.xml`).

### 1. `org.apache.zookeeper.ZooKeeper` (`zookeeper:3.4.12`)
Main client handle and gateway to a ZooKeeper server or ensemble.

- **Constructor:** `ZooKeeper(String connectString, int sessionTimeout, Watcher watcher) throws IOException`
  - `connectString`: `"localhost:2181"` for single-node local development, or a comma-separated `host:port` ensemble string in production (e.g., `"zk1:2181,zk2:2181,zk3:2181"`) so the client can fail over across servers.
  - `sessionTimeout`: Client-requested timeout (ms), clamped by the server during handshake to $[\text{minSessionTimeout}, \text{maxSessionTimeout}]$ where $\text{minSessionTimeout} = 2 \times \text{tickTime}$ and $\text{maxSessionTimeout} = 20 \times \text{tickTime}$ (see [Section 6](#6-debugger-observations-eventthread--negotiated-4000ms-timeout)).
  - `watcher`: Default connection-lifetime `Watcher` for session state transitions.
  - **Threading:** Returns immediately (non-blocking) after spawning the daemon `SendThread` (network I/O + heartbeat pings) and `EventThread` (ordered `process()` dispatch).
- **Core Lifecycle & ZNode Operations:**
  | Method | Purpose |
  | :--- | :--- |
  | `create(path, data, acl, createMode)` | Creates a ZNode (Persistent, Ephemeral, and/or Sequential). |
  | `getChildren(path, watch)` | Returns child ZNode names; optionally registers a one-time `NodeChildrenChanged` watch. |
  | `exists(path, watch)` | Checks if a ZNode exists (`Stat` or `null`); optionally registers a one-time watch. |
  | `getData(path, watch, stat)` | Reads a ZNode's byte payload; optionally registers a one-time watch. |
  | `close()` | Closes the session, tears down the TCP socket, and stops `SendThread` and `EventThread`. |

### 2. `org.apache.zookeeper.Watcher`
Callback interface (`void process(WatchedEvent event)`) with two nested enums under `Watcher.Event`:

- **`Watcher.Event.EventType`:**
  - `None` — Connection/session lifecycle event (`path` is `null`).
  - `NodeCreated` — Watched ZNode created (triggered via `exists`).
  - `NodeDeleted` — Watched ZNode deleted (triggered via `exists` or `getData`).
  - `NodeDataChanged` — Watched ZNode's data updated (triggered via `exists` or `getData`).
  - `NodeChildrenChanged` — Direct child added to or removed from watched ZNode (triggered via `getChildren`).
- **`Watcher.Event.KeeperState`:**
  - `SyncConnected` — Session connected/reconnected and valid.
  - `Disconnected` — TCP connection dropped; client attempts automatic reconnect while session remains within timeout.
  - `Expired` — Session timed out on the server and its Ephemeral ZNodes were deleted (requires creating a new `ZooKeeper` instance).
  - `AuthFailed` — Client authentication with ZooKeeper failed.

### 3. `org.apache.zookeeper.WatchedEvent`
Immutable event wrapper delivered serially to `Watcher.process(WatchedEvent)` on `EventThread`:
- `getState()` → `Watcher.Event.KeeperState` (session state at event time).
- `getType()` → `Watcher.Event.EventType` (`None` or ZNode mutation type).
- `getPath()` → `String` (affected ZNode path, or `null` for `EventType.None`).

### 4. Java Standard Library vs. Third-Party Note (`java.io.IOException`)
- `java.io.IOException` is built into the **JDK standard library** (`java.io`), not an external dependency.
- `new ZooKeeper(...)` declares `throws IOException` for immediate socket initialization or host-resolution errors (e.g., invalid `connectString` or local socket setup failures), whereas later network/server errors arrive asynchronously via `KeeperState` events or `KeeperException`.

### 5. Log4j Classes (`log4j.properties`, transitive dependency of `zookeeper:3.4.12`)
Configured in `src/main/resources/log4j.properties` (see [Section 4](#4-configuring-logging-log4jproperties)):
- **`org.apache.log4j.ConsoleAppender`:** Appender writing log events to the console; `Target=System.out` directs logs to `stdout` instead of `stderr`.
- **`org.apache.log4j.PatternLayout`:** Formats log records using `ConversionPattern` (`%d{HH:mm:ss} %-5p %c{1}:%L - %m%n`):
  | Token | Meaning |
  | :--- | :--- |
  | `%d` | Event timestamp (`%d{HH:mm:ss}` formats hours:minutes:seconds). |
  | `%p` | Log level/priority (`WARN`, `INFO`, `DEBUG`, `ERROR`; `%-5p` pads to 5 chars). |
  | `%c` | Logger category/class (`%c{1}` prints the short class name without package). |
  | `%L` | Source line number of the log statement. |
  | `%m` | Log message body. |
  | `%n` | Platform-appropriate line separator. |

---

## Grouped Lecture Screenshots Reference

All 3 lecture screenshots originally saved in `2026-12/` have been analyzed and moved into `topics/03-zookeeper-threading-and-java-client/screenshots/` in chronological order:

1. [E1qq1Bqupz.png](./screenshots/E1qq1Bqupz.png) — *Initial Maven `pom.xml` Setup* (`groupId`: `distributed.systems`, `artifactId`: `leader.election`, `version`: `1.0-SNAPSHOT` in IntelliJ IDEA `~/Development/leader-election`)
2. [rmYjLUhXTl.png](./screenshots/rmYjLUhXTl.png) — *`LeaderElection.java` & `src/main/resources/log4j.properties` Structure* (`ZOOKEEPER_ADDRESS = "localhost:2181"`, `SESSION_TIMEOUT = 3000`, `connectToZookeeper()`, `run()`, `close()`, `process(WatchedEvent)`)
3. [B1Bc4nUaWL.png](./screenshots/B1Bc4nUaWL.png) — *Running `LeaderElection` Connected to ZooKeeper* (`main` calling `connectToZookeeper()`, `run()`, `close()`, and console printing `Successfully connected to Zookeeper` on `jdk1.8.0_161`, about to switch to terminal `1. bash` to stop ZooKeeper)
