# Topic 02: Local Development Setup, Apache ZooKeeper Configuration & CLI (`zkCli`)

> **Source Context:** Notes synthesized from Lecture 3 (*Configuring, Starting, and Debugging ZooKeeper with `zkCli`*), expanded from scratch with OS-specific Windows/macOS/Linux instructions, ZooKeeper internals (`Stat` metadata, `dataDir` snapshots/WAL), and modern ZooKeeper 3.5+ CLI differences.

---

## Table of Contents
1. [How Distributed Systems Are Developed Locally](#1-how-distributed-systems-are-developed-locally)
2. [Downloading & Installing Apache ZooKeeper](#2-downloading--installing-apache-zookeeper)
3. [Folder Structure & One-Time Configuration (`zoo.cfg`)](#3-folder-structure--one-time-configuration-zoocfg)
4. [Starting & Stopping the ZooKeeper Server](#4-starting--stopping-the-zookeeper-server)
5. [Debugging & Visualizing ZNodes with `zkCli`](#5-debugging--visualizing-znodes-with-zkcli)
6. [Understanding ZNode Metadata (`Stat` Fields & `cversion`)](#6-understanding-znode-metadata-stat-fields--cversion)
7. [Mental Model Check: Memory vs. Disk (`dataDir`)](#7-mental-model-check-memory-vs-disk-datadir)
8. [Quick Reference Cheat Sheet](#8-quick-reference-cheat-sheet)

---

## 1. How Distributed Systems Are Developed Locally

A common beginner question is: *"If a distributed system requires multiple computers, do I need to rent several cloud VMs just to write and test my code?"*

Fortunately, **no**. Remote development directly across multiple cloud servers is slow, inconvenient, and expensive. Instead, industry teams follow a staged pipeline:

```mermaid
flowchart LR
    Local["1. Local Development (Your Laptop / IDE)"] -->|"Git Push / CI Build"| QA["2. QA / Staging Cluster (Production-like)"]
    QA -->|"Verified & Tested"| Prod["3. Production Cloud Cluster (Multi-Node / Multi-Region)"]
```

1. **Local Development (Our Current Stage):**
   - Run **ZooKeeper in Standalone Mode** (a single local process on `localhost:2181`).
   - Run multiple instances of your Java/application processes locally inside your IDE (or multiple terminal windows) listening on different ports. Each running process still acts as an independent **node** communicating over loopback networking (`127.0.0.1`), letting you test leader election, failovers (by killing one IDE run configuration), and consensus cleanly in seconds.
2. **QA / Staging Cluster:**
   - Deploy onto a realistic multi-machine test cluster (e.g., 3–5 ZooKeeper nodes + worker VMs/containers) to catch real network latency, timeouts, and configuration issues.
3. **Production Cloud Cluster:**
   - Deploy to cloud infrastructure (AWS, GCP, Azure, Kubernetes, etc.) with full redundancy, monitoring, and security.

---

## 2. Downloading & Installing Apache ZooKeeper

1. Open your browser and navigate to **`https://zookeeper.apache.org/releases.html`**.
2. Click **Download** under the Download section and select the recommended mirror site.
3. Pick the **current stable release** binary archive:
   - **Important *(Extra Detail)*:** Look for the **`-bin.tar.gz`** archive (e.g., `apache-zookeeper-3.x.x-bin.tar.gz`), **not** the source-only archive! Since ZooKeeper 3.5+, Apache separates compiled binary releases (`-bin.tar.gz` containing compiled JARs in `lib/`) from uncompiled source releases.
4. Move the downloaded archive to a clean, permanent folder (e.g., `C:\tools\zookeeper\` on Windows or `~/tools/zookeeper/` on macOS/Linux), unpack it, and delete the `.tar.gz` archive to keep things tidy.

---

## 3. Folder Structure & One-Time Configuration (`zoo.cfg`)

Inside the unpacked ZooKeeper folder, you will see binaries, dependencies (`lib/`), docs, and source files. The two directories you work with directly are:

- **`bin/`** — Contains executable scripts to start/stop ZooKeeper and launch the CLI client.
  - `.cmd` scripts → for **Windows** (`zkServer.cmd`, `zkCli.cmd`)
  - `.sh` scripts → for **Linux / macOS** (`zkServer.sh`, `zkCli.sh`)
- **`conf/`** — Contains configuration files (including `zoo_sample.cfg`).

### Step-by-Step One-Time Configuration

```mermaid
flowchart TD
    Root["apache-zookeeper-x.y.z-bin/"]
    Bin["bin/ (zkServer & zkCli scripts)"]
    Conf["conf/"]
    Logs["logs/ (Created by us for dataDir)"]
    Sample["conf/zoo_sample.cfg"]
    Cfg["conf/zoo.cfg (Renamed copy used at runtime)"]

    Root --> Bin
    Root --> Conf
    Root --> Logs
    Conf --> Sample
    Sample -->|"Copy / Rename"| Cfg
    Cfg -->|"dataDir points to"| Logs
```

1. **Create a `logs` folder** inside your ZooKeeper directory (or any writable path) to store ZooKeeper's runtime state and transaction logs.
2. Open the **`conf/`** directory and find **`zoo_sample.cfg`**.
3. Copy or rename **`zoo_sample.cfg` → `zoo.cfg`**.
   - At startup, ZooKeeper specifically looks for `conf/zoo.cfg`.
   - By default, `zoo_sample.cfg` configures ZooKeeper in **Standalone Mode** (running as a single process instead of a multi-server ensemble)—which is exactly what we want for local development.
4. Open `conf/zoo.cfg` and update **`dataDir`** to point to your `logs` folder:
   - **macOS / Linux example:**
     ```ini
     dataDir=/Users/yourname/tools/apache-zookeeper/logs
     ```
   - **Windows gotcha *(Extra Detail)*:** Because `.cfg` uses Java Properties syntax, single backslashes like `C:\tools\...` are treated as escape sequences! Always use **forward slashes** or **escaped double backslashes**:
     ```ini
     dataDir=C:/tools/apache-zookeeper/logs
     ```
5. Check **`clientPort`** in `zoo.cfg`:
   ```ini
   clientPort=2181
   ```
   Keep it as **`2181`**—this is the TCP port where ZooKeeper listens for client apps (both `zkCli` and our upcoming Java code).

### What Do the Other Parameters in `zoo_sample.cfg` Mean? *(Extra Context)*
Even though you don't need to change them right now, it helps to know what is inside `zoo.cfg`:
- **`tickTime=2000`**: Basic time unit in milliseconds (2 seconds) used for heartbeats and calculating session timeouts. Minimum session timeout is typically `2 * tickTime` (4s), and maximum is `20 * tickTime` (40s).
- **`initLimit=10` & `syncLimit=5`**: Only used in multi-node **ensemble** mode to bound how long Followers have to connect and sync with the ZooKeeper Leader.
- **`maxClientCnxns=60`**: Limits concurrent connections from a single client IP address to protect against runaway clients.

> **Prerequisite Note *(Extra Detail)*:** Apache ZooKeeper is written in Java, so make sure a **Java JDK/JRE** (Java 8, 11, 17, or 21) is installed and `java -version` works in your terminal before starting ZooKeeper.

---

## 4. Starting & Stopping the ZooKeeper Server

Open a terminal and navigate into ZooKeeper's **`bin/`** directory:

### On macOS / Linux
- Run `./zkServer.sh` with no arguments to print available commands (`start`, `start-foreground`, `stop`, `restart`, `status`).
- Start ZooKeeper in the background:
  ```bash
  ./zkServer.sh start
  ```
- Check if it's running / stop it later:
  ```bash
  ./zkServer.sh status
  ./zkServer.sh stop
  ```

### On Windows
- Run the Windows batch script:
  ```powershell
  .\zkServer.cmd
  ```
  *(Note: On Windows, `zkServer.cmd` typically runs ZooKeeper directly in the foreground of that terminal window. Keep that terminal open while developing, and press `Ctrl+C` when you want to shut it down.)*

---

## 5. Debugging & Visualizing ZNodes with `zkCli`

Inside the same **`bin/`** directory is **`zkCli`** (`zkCli.sh` on macOS/Linux, `zkCli.cmd` on Windows). It is an interactive command-line client that connects to `localhost:2181` so you can inspect, create, read, and delete ZNodes without writing any Java code.

Launch it (in a new terminal if `zkServer.cmd` is running in foreground):
```bash
# macOS / Linux
./zkCli.sh

# Windows
.\zkCli.cmd
```
*(You can also connect explicitly with `-server 127.0.0.1:2181`.)*

### Hands-On CLI Walkthrough

Let's trace the exact sequence from the lecture and watch how the ZNode tree evolves:

```mermaid
flowchart TD
    S1["1. Initial State: ls / -> [zookeeper]"] --> S2["2. create /parent 'parent data'"]
    S2 --> S3["3. create /parent/child 'child data'"]
    S3 --> S4["4. get /parent -> cversion=1, numChildren=1"]
    S4 --> S5["5. rmr /parent (or deleteall /parent)"]
    S5 --> S6["6. create /election '' (Ready for Leader Election)"]
```

1. **Discover available commands:**
   ```text
   help
   ```
   Prints all supported commands (`ls`, `create`, `get`, `set`, `delete`, `deleteall` / `rmr`, `stat`, `quit`, etc.).

2. **Inspect the Root ZNode:**
   ```text
   ls /
   ```
   Output:
   ```text
   [zookeeper]
   ```
   `zookeeper` is a reserved internal ZNode managed by ZooKeeper itself (holding internal metadata such as quotas and dynamic ensemble configuration).

3. **Create a Parent ZNode with Data:**
   ```text
   create /parent "some parent data"
   ```
   - Syntax: `create [-s] [-e] path data [acl]`
   - **What is ACL?** *Access Control List*—permissions controlling which authenticated clients can Create, Read, Write, Delete, or Admin (`crwda`) a ZNode. By default, it allows open access (`world:anyone`), which we leave alone during local learning.
   - Running `ls /` now shows: `[parent, zookeeper]`.

4. **Create a Child ZNode under `/parent`:**
   ```text
   create /parent/child "some child data"
   ```
   - Running `ls /parent` shows: `[child]`.
   - Just like a directory, `/parent` holds child ZNodes—while *simultaneously* storing its own data (`"some parent data"`), just like a file!

5. **Inspect ZNode Data & Metadata (`get`):**
   - In ZooKeeper 3.4: `get /parent` prints both the data and all `Stat` metadata fields.
   - **Version Note *(Extra Detail for ZooKeeper 3.5+)*:** In newer ZooKeeper releases, `get /parent` prints *only* the data by default. Pass **`-s`** (`get -s /parent`) or run **`stat /parent`** to view the metadata fields!

6. **Delete the Entire Subtree (`rmr` vs. `deleteall`):**
   - Why not `delete /parent`? Because standard `delete` fails if a ZNode still has children (`Node not empty`)!
   - Recursive delete removes `/parent` and `/parent/child` together:
     - **ZooKeeper 3.4:** `rmr /parent`
     - **ZooKeeper 3.5+ *(Important Update)*:** `rmr` was deprecated and removed in newer versions—use **`deleteall /parent`** instead!

7. **Prepare `/election` for Our Leader Election App:**
   Create an empty Persistent ZNode `/election` at the root:
   ```text
   create /election ""
   ```
   *(In ZooKeeper 3.5+, `create /election` without quotes also works and stores `null`/empty data.)*
   Running `ls /` now gives `[election, zookeeper]`.

---

## 6. Understanding ZNode Metadata (`Stat` Fields & `cversion`)

When you run `get /parent` (or `get -s /parent`), ZooKeeper returns a **`Stat` structure** alongside the data. Here is what the key fields mean:

| Field | Meaning | Example Observation from Lecture |
| :--- | :--- | :--- |
| **`cZxid`** | Transaction ID (`zxid`) that **created** this ZNode | Unique monotonic 64-bit hex ID |
| **`ctime`** | Timestamp when this ZNode was created | e.g., `Tue ...` |
| **`mZxid`** | Transaction ID that last modified this ZNode's **data** | Same as `cZxid` until `set` is called |
| **`mtime`** | Timestamp of last data modification | Same as `ctime` until `set` is called |
| **`pZxid`** | Transaction ID of the last change to this ZNode's **children** | Updated when `/parent/child` was added |
| **`dataVersion`** | Increments every time this ZNode's **data** is updated via `set` | `0` when first created |
| **`cversion`** | Increments every time a **child** is added or deleted under this ZNode | **`1`** on `/parent` (because `/parent/child` was added!), **`0`** on `/parent/child` |
| **`aclVersion`** | Increments when permissions (ACLs) change | `0` |
| **`ephemeralOwner`** | Session ID of the owner if Ephemeral; `0x0` if Persistent | `0x0` for `/parent` and `/election` |
| **`dataLength`** | Size in bytes of the data stored in this ZNode | Length of `"some parent data"` |
| **`numChildren`** | Count of direct children under this ZNode | **`1`** for `/parent`, **`0`** for `/parent/child` |

> **Key Lecture Takeaway on `cversion`:**  
> Adding or removing a child under `/parent` counts as a structural modification to `/parent`, so `/parent`'s **`cversion` increments to `1`** and **`numChildren` becomes `1`**. Meanwhile, `/parent/child` itself has had no children added or removed, so its `cversion` stays `0` and `numChildren` is `0`.

---

## 7. Mental Model Check: Memory vs. Disk (`dataDir`)

Even though `ls /parent` and `create /parent/child` look and feel like manipulating folders and files on your hard drive:
- **There are NO `/parent` or `/election` files on your computer's filesystem!**
- The entire ZNode hierarchy lives **in ZooKeeper's RAM (memory)** for ultra-fast reads and coordination.
- **Then what goes inside our `logs/` (`dataDir`) folder? *(Extra Context)*:**
  ZooKeeper writes two durability artifacts into `dataDir` (under `version-2/`) so Persistent ZNodes survive server restarts:
  1. **Append-only Transaction Log (`log.*`):** Records every write (`create`, `set`, `delete`) sequentially on disk *before* acknowledging success to the client (Write-Ahead Log).
  2. **Point-in-Time Snapshots (`snapshot.*`):** Periodic dumps of the in-memory ZNode tree so ZooKeeper can recover quickly on restart without replaying millions of old log entries.

```mermaid
flowchart LR
    Client["Client (zkCli or Java App)"] -->|"create /election (TCP :2181)"| ZK["ZooKeeper Server"]
    ZK -->|"1. Append to WAL"| Disk["logs/version-2/ (Transaction Logs & Snapshots)"]
    ZK -->|"2. Update In-Memory Tree"| RAM["In-Memory ZNode Tree (/election)"]
    ZK -->|"3. Ack Success"| Client
```

---

## 8. Quick Reference Cheat Sheet

| Task | Windows Command | macOS / Linux Command |
| :--- | :--- | :--- |
| **Start ZooKeeper** | `.\zkServer.cmd` | `./zkServer.sh start` |
| **Check Status** | *(Watch foreground console)* | `./zkServer.sh status` |
| **Stop ZooKeeper** | `Ctrl + C` | `./zkServer.sh stop` |
| **Open CLI Client** | `.\zkCli.cmd` | `./zkCli.sh` |
| **List children** | `ls /` | `ls /` |
| **Create Persistent ZNode** | `create /election ""` | `create /election ""` |
| **Create Ephemeral Sequential** *(Preview)* | `create -e -s /election/c_ ""` | `create -e -s /election/c_ ""` |
| **Read data + Stat metadata** | `get -s /parent` *(or `get /parent` in 3.4)* | `get -s /parent` *(or `get /parent` in 3.4)* |
| **Delete ZNode + all children** | `deleteall /parent` *(or `rmr /parent` in 3.4)* | `deleteall /parent` *(or `rmr /parent` in 3.4)* |
