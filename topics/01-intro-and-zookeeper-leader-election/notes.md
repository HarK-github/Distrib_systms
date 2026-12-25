# Topic 01: Introduction to Distributed Systems, Terminology, Apache ZooKeeper & Leader Election

> **Source Context:** Notes synthesized and expanded from Lectures 1 & 2 (*Motivation Behind Distributed Systems* and *Terminology, ZooKeeper & Leader Election*), enriched with foundational distributed systems theory and real-world industry context.

---

## Table of Contents
1. [Part 1: Why Distributed Systems? (Motivation & Centralized Limits)](#part-1-why-distributed-systems-motivation--centralized-limits)
2. [Part 2: Formal Definition & What Makes a System "Distributed"](#part-2-formal-definition--what-makes-a-system-distributed)
3. [Part 3: Core Terminology (Nodes, Clusters & The Coordination Problem)](#part-3-core-terminology-nodes-clusters--the-coordination-problem)
4. [Part 4: Apache ZooKeeper — Architecture & Data Model](#part-4-apache-zookeeper--architecture--data-model)
5. [Part 5: Designing Our First Distributed Algorithm — Leader Election](#part-5-designing-our-first-distributed-algorithm--leader-election)
6. [Part 6: Extra Deep-Dive — Real-World Pitfalls, Herd Effect, Split-Brain & Alternatives](#part-6-extra-deep-dive--real-world-pitfalls-herd-effect-split-brain--alternatives)
7. [Quick Review & Key Takeaways](#quick-review--key-takeaways)

---

## Part 1: Why Distributed Systems? (Motivation & Centralized Limits)

### 1.1 Distributed Systems Are Everywhere
Every time you stream a movie on demand, order food or a rideshare from your phone, buy something online, or run a web search, you are interacting with a **distributed system**. From your perspective as a user, you see one clean web page or mobile app. Behind the scenes, however, companies are running **thousands to hundreds of thousands of machines across the globe**, serving millions of concurrent users and storing petabytes (or exabytes) of data every single day.

Even a tiny static blog or simple personal website hosted in the cloud (AWS, Google Cloud, Azure) runs on a distributed system—because **the cloud itself is a massive distributed system** built to abstract away hardware failures, networking, storage replication, and scaling so developers can focus on application logic.

> **Key Principle — Transparency (The Illusion of a Single Machine):**  
> The hallmark of a well-designed distributed system is that **the user has no idea it is distributed**. It feels like you are talking to one ultra-fast, always-online computer dedicated solely to you, even though your requests may be bouncing across load balancers, microservices, caches, and replicated databases in multiple data centers.

---

### 1.2 The Opposite: A Centralized System (Startup Case Study)
To truly understand *why* distributed systems exist, let's trace what happens when you build a **centralized system**—a system running everything on **one single machine**.

Imagine launching a startup: an online store where users buy PC/video games and share reviews with friends. You build a great web app and mobile app and host the backend + database on a single spare computer in your garage.

At first, with 10–100 users, life is simple. As traffic grows, five major problems inevitably hit you:

#### Problem 1: The Vertical Scaling Ceiling (Compute & Memory Bottleneck)
When one machine gets too slow, the first instinct is **Vertical Scaling (Scaling Up)**: replacing your garage PC with a beefier machine—more CPU cores, more RAM, faster NVMe SSDs, better network cards.
- **Why it fails long-term:** Vertical scaling only **buys you time**. Physics and economics impose hard upper bounds. You cannot buy a single motherboard with 500 Terabytes of RAM or 100,000 CPU cores, and even top-end server hardware becomes exponentially more expensive per unit of performance. Eventually, CPU, memory, or disk I/O hits a wall.

#### Problem 2: Single Point of Failure (SPOF)
If your entire service lives on one machine:
- A power outage, tripped breaker, cut fiber cable, failed hard drive, or even a **routine OS kernel update/reboot** takes your *entire business* offline.
- Every minute of downtime means lost revenue and, worse, **loss of user trust**. If users can't log in or buy games during a Friday evening sale, they leave for competitors.

#### Problem 3: Geographic Latency (Physics Limits Speed)
Suppose your garage server is in New York, and users in Tokyo, London, and Sydney start visiting your store.
- Network packets travel at best near the speed of light in fiber (~200,000 km/s, roughly two-thirds the speed of light in vacuum), plus routing hops, switches, and TCP/TLS handshakes.
- Round-trip time (RTT) from Sydney to New York can easily be 200–300 ms *per network round-trip*. A page needing multiple sequential API/database calls feels sluggish. No CPU upgrade on that single New York box can make light travel faster across the Pacific Ocean.

#### Problem 4: Security & DDoS Vulnerability
Putting one machine directly on the public internet concentrates all risk in one spot:
- A **Distributed Denial of Service (DDoS)** attack (flooding your server with junk traffic from thousands of compromised devices) easily saturates your single network link or CPU, locking out legitimate users.
- With no layered architecture (firewalls, edge proxies, isolated internal subnets, rate limiters across edge PoPs), compromising that one machine compromises everything—user data, payment integrations, and application code.

#### Problem 5: Cost Inefficiency & Lack of Elasticity *(Extra Context)*
Traffic isn't flat: a gaming store might see 10x more traffic on launch day or Black Friday than at 4:00 AM on a Tuesday.
- With a single giant vertically scaled server, you must pay for **peak capacity 24/7**, leaving 80–90% of expensive hardware idle most of the week.
- A distributed system supports **Horizontal Scaling (Scaling Out)**—adding and removing smaller commodity machines elastically on demand, paying only for what you use.

| Feature | Centralized (Vertical Scaling) | Distributed (Horizontal Scaling) |
| :--- | :--- | :--- |
| **How you grow** | Buy a bigger, more expensive machine | Add more commodity machines to the pool |
| **Upper limit** | Hard ceiling of single-machine hardware | Practically unbounded (scales to thousands of nodes) |
| **Failure impact** | Total outage (Single Point of Failure) | Partial degradation; other nodes keep running |
| **Global latency** | High for distant users | Low (place replicas/edges near users worldwide) |
| **Elasticity** | Rigid; costly over-provisioning | Dynamic; scale up during spikes, shrink during quiet hours |
| **Complexity** | Low (simple local memory & single DB) | High (network unreliability, consensus, partial failure) |

```mermaid
flowchart LR
    subgraph Centralized["Centralized System (SPOF)"]
        U1["Users Worldwide"] -->|"High Latency + DDoS Risk"| S1["Single Garage Server (CPU/RAM Ceiling)"]
    end

    subgraph Distributed["Distributed System (Horizontally Scaled)"]
        U2["Users Worldwide"] --> LB["Edge / Load Balancers"]
        LB --> N1["Node 1 (Region A)"]
        LB --> N2["Node 2 (Region B)"]
        LB --> N3["Node 3 (Region C)"]
    end
```

---

## Part 2: Formal Definition & What Makes a System "Distributed"

From Lecture 1, here is our core working definition:

> **Definition:**  
> A **distributed system** is a system of **several processes** running on **different computers**, **communicating with each other through the network**, and **sharing a state or working together to achieve a common goal**.

Let's dissect each of the four pieces from scratch so there is zero ambiguity.

### 2.1 "Several Processes" (OS Refresher)
When you write code (e.g., Java, Go, Python) and compile/package it into an executable binary, `.class` file, or `.jar` file, it sits passively on disk (your file system), just like a `.png` image or `.mp3` song.
- When you **launch** that program, the Operating System (OS) loads it into RAM, allocates virtual memory, file descriptors, and CPU execution state (threads, stack, heap). That living, running instance in memory is a **process**.
- **Process Isolation:** By default, the OS strictly isolates every process from every other process—even two instances of the *exact same* application running on the same laptop cannot directly read each other's memory addresses.
- **Why multiple processes on ONE machine is NOT a distributed system:** Processes on the same computer *can* talk to each other using Inter-Process Communication (IPC) mechanisms like shared memory, Unix domain sockets, named pipes, files, or `localhost` loopback networking. However, they are still trapped inside one physical box, competing for the same CPU, RAM, disk, and power supply. If that machine dies, all of those processes die together.

```mermaid
flowchart TB
    CPU["CPU"]
    subgraph Memory["Memory (RAM) — Isolated Processes"]
        P1["PID 1324 (Instance 1)"]
        P2["PID 5432 (Instance 2)"]
        P3["PID 9875 (Other App)"]
    end
    subgraph Disk["File System (Passive Executables)"]
        J1["application.jar"]
        J2["other-app.jar"]
    end

    J1 -->|"launch"| P1
    J1 -->|"launch"| P2
    J2 -->|"launch"| P3
    CPU --- Memory
```

### 2.2 "Running on Different Computers"
Moving each process onto its own independent machine (physical server, VM, or isolated host) **decouples** them completely:
- They no longer share RAM, CPU, or a single power supply.
- You can scale horizontally simply by spinning up more machines.
- If one machine crashes, loses power, or gets unplugged, the processes on the *other* machines remain alive and can theoretically keep the overall service running.

### 2.3 "Communicating Through the Network"
Once processes live on separate machines, they **cannot share memory** (there is no common RAM). The **network** becomes the *only* communication channel (typically over TCP/IP, HTTP/REST, gRPC, or custom binary protocols).
- **Why this changes everything:** Local function calls inside one process take nanoseconds and almost never "partially fail." Network calls take milliseconds, can be delayed arbitrarily, packets can be dropped, reordered, or duplicated, and worst of all: **if a remote machine doesn't reply, you cannot tell whether it crashed, is just slow, or your network cable dropped the reply.**

### 2.4 "Sharing a State or Working Together Toward a Common Goal"
Having 100 separate computers running web servers that have zero awareness of one another is **not** a distributed system—it is just a pile of independent computers.
To be a distributed system, those processes must **coordinate**—either by:
1. **Maintaining a shared view of the world (shared state)**—e.g., agreeing on account balances, inventory counts, or which node owns which data shard, OR
2. **Coordinating work toward a common goal**—e.g., splitting a massive 10-terabyte log analysis job across 50 machines and combining the partial results into one final answer.

```mermaid
flowchart TD
    subgraph SingleMachine["Not Distributed: Multi-Process on 1 Machine"]
        P1["PID 1324"]
        P2["PID 5432"]
        P3["PID 9875"]
        CPU1["Shared CPU"]
        MEM1["Shared Memory"]
        FS1["Shared File System"]
        P1 --> CPU1 & MEM1 & FS1
        P2 --> CPU1 & MEM1 & FS1
        P3 --> CPU1 & MEM1 & FS1
    end

    subgraph MultiMachine["Distributed: Network Communication & Common Goal"]
        N1["Machine 1: PID 1324"]
        N2["Machine 2: PID 5432"]
        N3["Machine 3: PID 4562"]
        N4["Machine 4: PID 7456"]
        N5["Machine 5: PID 9875"]
        N1 <--> N2
        N1 <--> N3
        N1 <--> N4
        N2 <--> N4
        N2 <--> N5
        N3 <--> N4
        N4 <--> N5
    end
```

---

### 2.5 Extra Context from Distributed Systems Literature: The 8 Fallacies
When developers move from single-machine programming to distributed systems, they often make false assumptions. In 1994, L. Peter Deutsch (and later James Gosling) at Sun Microsystems formulated **The 8 Fallacies of Distributed Computing**—assumptions that are almost always wrong in real networks:

1. **The network is reliable** (Reality: links drop, switches reboot, packets vanish).
2. **Latency is zero** (Reality: network round-trips are orders of magnitude slower than RAM access).
3. **Bandwidth is infinite** (Reality: serializing and shipping gigabytes across nodes creates bottlenecks).
4. **The network is secure** (Reality: traffic must be authenticated and encrypted with TLS/mTLS).
5. **Topology doesn't change** (Reality: servers scale up/down, IPs change, routes shift).
6. **There is one administrator** (Reality: cloud providers, ISPs, and different teams manage different layers).
7. **Transport cost is zero** (Reality: serialization/deserialization like JSON/Protobuf consumes significant CPU, and cloud egress costs real money).
8. **The network is homogeneous** (Reality: different OSes, hardware generations, clock drifts, and software versions coexist).

Understanding these fallacies explains *why* we need coordination tools and careful algorithms rather than naive "just send an HTTP request" code.

---

## Part 3: Core Terminology (Nodes, Clusters & The Coordination Problem)

### 3.1 Node
A **node** is a single running process on its dedicated machine participating in a distributed system.
- **Origin of the term:** It comes from **graph theory** (vertices and edges).
  - Each **node (vertex)** represents a machine/process in our system.
  - An **edge** between two nodes means they can communicate with each other over the network.
- *(Note on modern practice: In cloud/Docker/Kubernetes setups, multiple containers or VMs might technically share physical bare-metal hardware, but logically each node acts as an isolated host with its own OS view, IP address, and resources.)*

### 3.2 Cluster
A **cluster** is a **collection of nodes** connected over a network that work together as a unified system on the same task—typically running the **same application code**.
- Example: 10 servers all running your Java backend service or 20 servers forming a distributed search engine index.

---

### 3.3 The Coordination Problem: How Do Nodes Divide Work?
Suppose we have a huge dataset (e.g., 100 TB of user click logs) or thousands of incoming tasks per second, and we have a cluster of 10 identical nodes. The superpower of a distributed system is **parallelism**—splitting the work so every node processes a slice simultaneously.

How do we decide **which node does which slice of work**? Let's compare three approaches:

#### Approach 1: Manual Assignment (Fails Immediately)
A human operator manually assigns Node 1 to tasks A–E, Node 2 to tasks F–J, etc.
- **Why it fails:** Completely impossible at scale when thousands of tasks arrive every second and nodes join or crash dynamically.

#### Approach 2: Static / Hardcoded Master Node (Still Fragile)
We hardcode one special machine to be the **Leader (Master)** that splits incoming jobs, assigns tasks to **Worker** nodes, and collects/merges the results.
- **Why it fails:** What happens if that hardcoded Master crashes?
  - In a large cluster, hardware failure is **not a question of *if*, it is a question of *when***.
  - If the Master dies, no work gets distributed and no results get collected—the **entire cluster stalls**, turning the Master right back into a Single Point of Failure!

#### Approach 3: Dynamic Leader Election (What We Actually Want)
Instead of hardcoding a permanent leader, **all nodes run the exact same code** and elect a leader **programmatically on demand**:
1. When the cluster boots up, the nodes **elect one node as the Leader**; the rest become **Followers / Workers**.
2. All workers **closely watch the Leader's health**.
3. If the Leader crashes or disconnects, the surviving nodes **automatically detect the failure and elect a new Leader**.
4. If the old Leader later recovers and rejoins the cluster, it must **realize a new leader already exists** and humbly rejoin as a regular Worker—**never** mistakenly acting as a second rogue leader!

### 3.4 Why Is Dynamic Leader Election So Hard to Build From Scratch?
Building this naively hits four classic distributed systems walls:
1. **Symmetry Breaking:** All nodes are identical (running the exact same code). How do identical nodes agree on *which single node* wins without endless ties or conflicting votes?
2. **Service Registry & Discovery:** When a node boots up, it only knows about *itself*. How does it even discover the IP addresses of all the other nodes currently alive in the cluster?
3. **Failure Detection:** How do workers reliably distinguish between "the Leader crashed" vs. "the Leader had a 2-second garbage collection pause or slow network packet"?
4. **Consensus / Agreement:** Even if nodes vote over the network, messages can arrive out of order or drop mid-vote. Implementing rock-solid distributed consensus algorithms like **Paxos** or **Raft** directly inside every application is notoriously error-prone and complex.

This is why engineers use a battle-tested coordination service: **Apache ZooKeeper**.

---

## Part 4: Apache ZooKeeper — Architecture & Data Model

### 4.1 What Is Apache ZooKeeper?
**Apache ZooKeeper** is an open-source, high-performance **distributed coordination service**. Instead of making your application nodes implement raw consensus, failure detection, and group membership directly over a messy peer-to-peer mesh, your nodes connect to ZooKeeper and let ZooKeeper act as the **single source of coordination truth**.

**Who uses it in industry?**
- **Apache Kafka** (historically relied on ZooKeeper for broker coordination, partition leadership, and topic metadata before transitioning to KRaft).
- **Apache HBase** (tracks the active HMaster, RegionServers, and root metadata location).
- **Apache Hadoop (HDFS / YARN)** (handles NameNode High Availability failover).
- **Apache SolrCloud**, **Apache Storm**, **Apache Druid**, and many internal systems at large tech companies.

### 4.2 Why Isn't ZooKeeper Itself a Single Point of Failure?
Wait—if all our nodes talk to ZooKeeper, what happens if the ZooKeeper server crashes?!
Good catch! **ZooKeeper is itself a distributed system.**
- In local development (which we'll do soon), you run 1 ZooKeeper instance.
- In production, you run a **ZooKeeper Ensemble**—typically **3, 5, or 7 nodes** (always an **odd number**).
- **Quorum Math *(Extra Detail)*:** ZooKeeper uses a consensus protocol called **ZAB (ZooKeeper Atomic Broadcast)**, closely related to Paxos. It requires a **majority (quorum)** of nodes to agree on every write:

$$\text{Quorum} = \left\lfloor \frac{N}{2} \right\rfloor + 1$$

  - With **3** ZooKeeper nodes: Quorum is **2**. You can tolerate **1** node failure ($f = 1$).
  - With **5** ZooKeeper nodes: Quorum is **3**. You can tolerate **2** node failures ($f = 2$).
  - Why odd numbers? A 4-node cluster still needs a majority of 3, so it only tolerates 1 failure—the same fault tolerance as 3 nodes, while adding extra write coordination overhead!
- Inside the ensemble, one ZooKeeper server is elected the internal ZooKeeper Leader and handles writes, replicating them to Followers. Your application nodes just connect to *any* live ZooKeeper server in the ensemble and don't have to worry about how ZooKeeper maintains consensus internally.

```mermaid
flowchart TD
    subgraph AppCluster["Application Cluster (Your Nodes)"]
        A1["App Node 1"]
        A2["App Node 2"]
        A3["App Node 3"]
        A4["App Node 4"]
    end

    subgraph ZKEnsemble["ZooKeeper Ensemble (Quorum = 2 of 3)"]
        ZK1["ZK-1 (Internal Leader)"]
        ZK2["ZK-2 (Follower)"]
        ZK3["ZK-3 (Follower)"]
        ZK1 <-->|"ZAB Replication"| ZK2
        ZK1 <-->|"ZAB Replication"| ZK3
        ZK2 <-->|"Heartbeat / Sync"| ZK3
    end

    A1 -->|"Session + Heartbeats"| ZK1
    A2 -->|"Session + Heartbeats"| ZK2
    A3 -->|"Session + Heartbeats"| ZK2
    A4 -->|"Session + Heartbeats"| ZK3
```

---

### 4.3 The Data Model: ZNodes (Virtual File System Tree)
To make coordination intuitive for developers, ZooKeeper exposes a data model that looks just like a **hierarchical tree / UNIX file system**.

Every node in this tree is called a **ZNode** (ZooKeeper Data Node), addressed by slash-separated paths starting at `/`:

```mermaid
flowchart TD
    Root["/ (Root ZNode)"]
    App1["/app1 (Persistent)"]
    App2["/app2 (Persistent)"]
    C1["/app1/c_1"]
    C2["/app1/c_2"]
    C3["/app1/c_3"]
    More["... (Subtree)"]

    Root --> App1
    Root --> App2
    App1 --> C1
    App1 --> C2
    App1 --> C3
    App2 -.-> More
```

#### How a ZNode Differs from a Normal File or Directory
A ZNode is a **hybrid between a file and a directory**:
- Like a **file**, a ZNode can store a payload of bytes inside itself (e.g., a server's IP/port, configuration string, or state).
- Like a **directory**, a ZNode can also have **child ZNodes** underneath it!
- **Important Practical Rule *(Extra Detail)*:** ZooKeeper is **not** a database or blob store! ZNodes are stored **in memory** inside ZooKeeper for ultra-low latency and high throughput. By default, ZooKeeper enforces a strict max data size of **1 MB per ZNode** (and ideally you only store a few bytes or kilobytes of metadata, such as hostnames or small config values).

---

### 4.4 Types of ZNodes (Persistent, Ephemeral & Sequential)
When your application creates a ZNode in ZooKeeper, you choose its lifecycle behavior and naming behavior.

#### 1. Persistent ZNodes
- Once created, a **Persistent ZNode stays alive across client disconnects and restarts**.
- Even if the application that created `/election` shuts down, crashes, or disconnects from ZooKeeper, `/election` (along with its data and children) remains intact until a client explicitly calls `delete()`.
- **Best for:** Parent folder nodes (like `/election` or `/config`), shared cluster configuration, and metadata that must survive node restarts.

#### 2. Ephemeral ZNodes
- An **Ephemeral ZNode exists ONLY as long as the client session that created it stays alive**.
- When an app connects to ZooKeeper, it establishes a **Session** and periodically sends lightweight **heartbeats (pings)** to prove it is alive.
- If the client gracefully disconnects *or* crashes/loses network connectivity for longer than the configured **Session Timeout**, ZooKeeper closes the session and **automatically deletes all Ephemeral ZNodes created by that client**.
- **Restriction *(Extra Detail)*:** Ephemeral ZNodes **cannot have children** (they are always leaf nodes).
- **Best for:** Service registration, cluster membership ("who is currently alive?"), and **Leader Election**—because if a leader crashes, its ephemeral ZNode vanishes automatically!

#### 3. Sequential ZNodes *(Crucial Mechanism for Ordering)*
Although the lecture highlights ZooKeeper's ability to *"name each ZNode according to the order of their addition,"* the exact ZooKeeper flag that makes this happen is the **Sequential** flag (`PERSISTENT_SEQUENTIAL` or `EPHEMERAL_SEQUENTIAL`).
- When you ask ZooKeeper to create a ZNode with prefix `/election/c_` and the Sequential flag enabled, ZooKeeper atomically appends a **monotonically increasing, 10-digit zero-padded sequence number**:
  - First node gets: `/election/c_0000000001`
  - Second node gets: `/election/c_0000000002`
  - Third node gets: `/election/c_0000000003`
- Because ZooKeeper processes all write operations in a **strict global total order** through its internal Leader, **no two nodes can ever get the same sequence number**, even if 1,000 nodes send their creation requests at the exact same microsecond!

#### Summary of the 4 ZNode Modes
| Mode | Survives Disconnect? | Auto-numbered by ZK? | Common Use Case |
| :--- | :---: | :---: | :--- |
| **Persistent** | Yes | No | Root directories (`/election`), static configs |
| **Persistent Sequential** | Yes | Yes | Distributed queues, ordered logs |
| **Ephemeral** | No | No | Simple liveness registration (`/workers/ip-10-0-0-1`) |
| **Ephemeral Sequential** | No | Yes | **Leader Election**, Distributed Locks |

---

## Part 5: Designing Our First Distributed Algorithm — Leader Election

Now let's combine **Ephemeral + Sequential ZNodes** with ZooKeeper's global ordering to build our 3-step Leader Election algorithm!

Assume a Persistent parent ZNode `/election` already exists. Every node in our cluster runs the exact same startup code:

### Step 1: Volunteer for Leadership (Create ZNode)
Every node that connects to ZooKeeper submits its candidacy by creating an **Ephemeral Sequential ZNode** under `/election` (for example, prefix `c_`).
- ZooKeeper assigns a unique, globally ordered sequence number to each node's ZNode.
- Because it is **Ephemeral**, if that node ever crashes, ZooKeeper will automatically delete its ZNode.

### Step 2: Query the Current Candidates (`getChildren`)
Immediately after creating its own ZNode, the node queries ZooKeeper for the list of all current children under `/election`.
- **Why this is mathematically safe:** ZooKeeper guarantees **linearizable writes** and **ordered visibility**. When Node $X$ creates its ZNode (`/election/c_4`) and then reads the children of `/election`, Node $X$ is **guaranteed** to see its own ZNode *plus* every ZNode created **prior** to its own (`/election/c_1`, `/election/c_2`, `/election/c_3`).

```mermaid
flowchart TD
    Root["/"] --> Election["/election"]
    subgraph Prior["Guaranteed Visible to c_4 (Created Earlier)"]
        C1["/election/c_1"]
        C2["/election/c_2"]
        C3["/election/c_3"]
    end
    C4["/election/c_4 (Current Node Querying Children)"]

    Election --> C1
    Election --> C2
    Election --> C3
    Election --> C4
```

### Step 3: Compare & Decide (Smallest Number Wins!)
The node sorts the list of child ZNode names lexicographically (which matches numerical order thanks to zero-padding) and checks the **smallest sequence number**:
- **Case A — My ZNode IS the smallest:**  
  I am the **Leader**! I immediately assume leader responsibilities (distributing work, coordinating state, etc.).
- **Case B — My ZNode is NOT the smallest:**  
  I am a **Follower (Worker)**! I know someone else arrived before me and holds the smaller number, so I stay idle/wait for work from the elected Leader.

---

### Concrete Step-by-Step Trace (Dry Run)
Let's trace 4 identical nodes (**Node A, Node B, Node C, Node D**) starting up, experiencing a crash, and recovering:

1. **Startup:**
   - **Node B** connects slightly first → creates `/election/c_0000000001`.
   - **Node A** connects next → creates `/election/c_0000000002`.
   - **Node D** connects next → creates `/election/c_0000000003`.
   - **Node C** connects last → creates `/election/c_0000000004`.
2. **Query & Decision:**
   - Each node calls `getChildren("/election")`.
   - **Node B** sees `[c_0000000001, ...]`. Since `c_0000000001` is the smallest, **Node B becomes Leader**.
   - **Nodes A, D, C** see `c_0000000001` is smaller than their own IDs → they all agree **Node B is Leader** and act as **Followers**.
   - Notice how **symmetry was broken cleanly** even though all four run identical code!
3. **Failure (Leader Crashes!):**
   - Suppose **Node B** suddenly loses power.
   - After ZooKeeper's session timeout expires without a heartbeat from Node B, ZooKeeper **automatically deletes `/election/c_0000000001`**.
   - When the remaining nodes re-run Step 2/Step 3 (using **Watches**, explained in Part 6!), `/election` now contains `[c_0000000002, c_0000000003, c_0000000004]`.
   - **Node A** (`c_0000000002`) sees it now has the smallest number → **Node A becomes the new Leader**!
4. **Recovery (Old Leader Comes Back):**
   - **Node B** gets power back and restarts.
   - It runs the same startup algorithm: Step 1 creates `/election/c_0000000005`!
   - Step 2 returns `[c_0000000002, c_0000000003, c_0000000004, c_0000000005]`.
   - Step 3: `0000000005` is *not* the smallest (`0000000002` is).
   - **Node B automatically realizes it is no longer the leader** and joins cleanly as a Follower!

```mermaid
sequenceDiagram
    participant B as Node B
    participant A as Node A
    participant ZK as ZooKeeper

    B->>ZK: 1. create(/election/c_, EPHEMERAL_SEQUENTIAL)
    ZK-->>B: Assigned c_0000000001
    A->>ZK: 1. create(/election/c_, EPHEMERAL_SEQUENTIAL)
    ZK-->>A: Assigned c_0000000002

    B->>ZK: 2. getChildren(/election)
    ZK-->>B: [c_0000000001, c_0000000002]
    Note over B: 0000000001 is smallest -> Node B is Leader

    A->>ZK: 2. getChildren(/election)
    ZK-->>A: [c_0000000001, c_0000000002]
    Note over A: 0000000002 is NOT smallest -> Node A is Follower

    Note over B: Node B crashes (heartbeats stop)
    ZK->>ZK: Session timeout -> auto-delete c_0000000001
    ZK-->>A: Watch event: c_0000000001 deleted
    A->>ZK: getChildren(/election)
    ZK-->>A: [c_0000000002]
    Note over A: 0000000002 is now smallest -> Node A is Leader!

    Note over B: Node B recovers and restarts
    B->>ZK: create(/election/c_, EPHEMERAL_SEQUENTIAL)
    ZK-->>B: Assigned c_0000000003
    B->>ZK: getChildren(/election)
    ZK-->>B: [c_0000000002, c_0000000003]
    Note over B: Node B rejoins as Follower
```

---

## Part 6: Extra Deep-Dive — Real-World Pitfalls, Herd Effect, Split-Brain & Alternatives

In upcoming lectures, you'll build this in Java. Here are crucial real-world concepts from distributed systems engineering that directly connect to what you just learned:

### 6.1 How Do Followers Know *When* the Leader Dies? (Polling vs. Watches)
In our trace above, once Node A, D, and C become Followers, how do they notice when `/election/c_0000000001` gets deleted?
- **Bad Way (Polling):** Every follower asks ZooKeeper `getChildren("/election")` in a `while (true)` loop every 100 ms. With 1,000 nodes, that floods ZooKeeper with 10,000 pointless requests per second!
- **The ZooKeeper Way (Watches):** ZooKeeper lets a client register a **one-time Watch (event listener)** on a ZNode or its children. The client goes to sleep doing zero network traffic. The instant a ZNode is deleted or modified, ZooKeeper pushes a lightweight **Watch Notification** to the client, waking it up to re-run the check!

### 6.2 The "Herd Effect" (Thundering Herd) & The Better Watch Pattern
If we aren't careful with Watches, we can accidentally create a **Thundering Herd problem**:
- Suppose **1,000 followers** all put a watch directly on `/election` (or directly on the Leader `c_0000000001`).
- When the Leader crashes, ZooKeeper fires 1,000 notifications at once, and all 1,000 nodes immediately slam ZooKeeper with `getChildren("/election")` simultaneously—even though **999 of them are NOT going to win**!
- **The Optimal Fix (Watch Only Your Immediate Predecessor):**
  Instead of watching the Leader, each node sorts `/election` and watches **only the ZNode immediately smaller than its own ($i - 1$)**:
  - `c_0000000001` → Leader (watches nobody).
  - `c_0000000002` → watches `c_0000000001`.
  - `c_0000000003` → watches `c_0000000002`.
  - `c_0000000004` → watches `c_0000000003`.
  
  **Look at what happens now:**
  - If `c_0000000004` crashes, **only** nobody (or `0000000005` if it exists) gets notified—the Leader isn't even bothered!
  - If the Leader (`c_0000000001`) crashes, **ONLY ONE node (`c_0000000002`)** gets woken up, checks `/election`, and promotes itself to Leader! Zero thundering herd, $O(1)$ wakeups per failure!

```mermaid
flowchart LR
    subgraph Bad["Naive Pattern: Thundering Herd"]
        L1["c_0000000001 (Leader)"]
        F1["c_0000000002"] -->|watches| L1
        F2["c_0000000003"] -->|watches| L1
        F3["c_0000000004"] -->|watches| L1
    end

    subgraph Good["Optimal Pattern: Predecessor Chain (i - 1)"]
        N1["c_0000000001 (Leader)"]
        N2["c_0000000002"] -->|watches| N1
        N3["c_0000000003"] -->|watches| N2
        N4["c_0000000004"] -->|watches| N3
    end
```

### 6.3 The Zombie Leader / Split-Brain Danger (GC Pauses & Fencing Tokens)
Even with ZooKeeper, there is a famous subtle edge case you should know as a distributed systems engineer:
- Suppose **Node B** is the Leader (`c_0000000001`).
- Suddenly, Node B suffers a **30-second JVM Garbage Collection (GC) pause** ("Stop-The-World") or temporary network freeze.
- While Node B is frozen, ZooKeeper's session timeout (say, 10 seconds) expires! ZooKeeper deletes `c_0000000001` and **Node A** becomes the new Leader (`c_0000000002`).
- Now Node B unfreezes from its GC pause. Before its socket event arrives telling it the session expired, Node B **still thinks it is the Leader** and sends a write command to a storage server! We temporarily have **two nodes acting as Leader (Split-Brain)**!
- **How production systems prevent this (Fencing Tokens):**  
  Remember that monotonically increasing sequence number (`0000000001`, `0000000002`, ...)? That sequence number can double as a **Fencing Token**!
  - Every request the Leader sends to a downstream database/worker includes its token (`token = 2`).
  - Once the storage system sees a request with `token = 2`, it **rejects** any late zombie request arriving from Node B carrying the older `token = 1`.

```mermaid
sequenceDiagram
    participant B as Node B (Old Leader, Token 1)
    participant ZK as ZooKeeper
    participant A as Node A (New Leader, Token 2)
    participant DB as Shared Storage

    Note over B: Long GC Pause (30s) - appears dead
    ZK->>ZK: Session expires -> deletes Token 1
    ZK-->>A: Promoted to Leader (Token 2)
    A->>DB: Write(data, fencing_token=2)
    DB-->>A: OK (highest seen token is now 2)

    Note over B: GC Pause ends! B still thinks it is Leader
    B->>DB: Write(stale_data, fencing_token=1)
    DB-->>B: REJECTED! (1 < 2)
```

### 6.4 ZooKeeper vs. Modern Alternatives
While Apache ZooKeeper is a classic and foundational system (and great for learning distributed coordination), in modern infrastructure you will also encounter:
- **etcd:** Used as the backing brain of **Kubernetes**. Similar key-value/lease model, built on **Raft** instead of ZAB, with gRPC + HTTP/JSON APIs instead of custom ZooKeeper protocols.
- **HashiCorp Consul:** Combines service discovery, health checking, and KV coordination (also Raft-based).
- **Embedded Raft (e.g., Kafka KRaft):** Modern systems sometimes embed a Raft quorum directly inside their own brokers instead of requiring an external ZooKeeper cluster, simplifying operations.

Still, **the concepts you learn with ZooKeeper—quorums, ephemeral leases, sequential ordering, watches, herd avoidance, and fencing tokens—apply identically across all of them.**

---

## Quick Review & Key Takeaways

- **Why Distributed Systems?** Single machines hit vertical scaling ceilings, act as Single Points of Failure (SPOFs), suffer high geographic latency, and struggle with DDoS/elasticity.
- **Definition:** Multiple processes on different computers communicating over a network to share state or achieve a common goal.
- **Node & Cluster:** A *node* is a running process on its machine; a *cluster* is a group of connected nodes running the same task/code.
- **Apache ZooKeeper:** A reliable, replicated coordination service (odd-sized ensemble of 3, 5, 7 nodes) presenting a filesystem-like tree of **ZNodes**.
- **Persistent vs. Ephemeral ZNodes:** Persistent ZNodes survive disconnects; Ephemeral ZNodes die automatically when the creator's session times out.
- **3-Step Leader Election:**
  1. Each node creates an **Ephemeral Sequential** ZNode under `/election`.
  2. Each node reads `getChildren("/election")`.
  3. The smallest sequence number is **Leader**; all others are **Followers** (ideally watching only their immediate predecessor $i - 1$ to avoid the Thundering Herd).

---

## Grouped Lecture Screenshots Reference

All 19 lecture slides originally saved in `2026-12/` have been analyzed and moved into topic subfolders under `screenshots/` so they are organized by lecture and never re-scanned redundantly.

### Lecture 1 — Motivation, Centralized Limits & Definition (`screenshots/lecture-01-motivation-and-definition/`)
1. [mKL9jZ2Hqu.png](./screenshots/lecture-01-motivation-and-definition/mKL9jZ2Hqu.png) — *What We Learn in this Lecture* (overview of topics)
2. [5iQDlHg2Dm.png](./screenshots/lecture-01-motivation-and-definition/5iQDlHg2Dm.png) — *Why Distributed Systems?* (millions of users, petabytes of data, consistent user experience)
3. [EStdNtcSPw.png](./screenshots/lecture-01-motivation-and-definition/EStdNtcSPw.png) — *The Cloud and Distributed Systems* (AWS, Azure, GCP as distributed systems)
4. [6wYp9XmBaI.png](./screenshots/lecture-01-motivation-and-definition/6wYp9XmBaI.png) — *The virtues of a Distributed System* (hiding complexity, single-machine illusion)
5. [RdVQ5Mw9TA.png](./screenshots/lecture-01-motivation-and-definition/RdVQ5Mw9TA.png) — *What We Learn in this Lecture* (transition to centralized problems)
6. [pibBQYEPZI.png](./screenshots/lecture-01-motivation-and-definition/pibBQYEPZI.png) — *Problems of a Centralized System* (vertical scaling limit, SPOF, high latency, security/privacy)
7. [aZsoVbuCLO.png](./screenshots/lecture-01-motivation-and-definition/aZsoVbuCLO.png) — *Solution - Distributed System* (how distributed systems solve the four centralized problems)
8. [4jG9kUnU1y.png](./screenshots/lecture-01-motivation-and-definition/4jG9kUnU1y.png) — *Solution - Distributed System* (horizontal scalability: grow and shrink on demand)
9. [Mi7b8WQcnP.png](./screenshots/lecture-01-motivation-and-definition/Mi7b8WQcnP.png) — *Still Not a Distributed System* (PIDs 1324, 5432, 9875 sharing one CPU, Memory, and File System)
10. [DAChZj9e9B.png](./screenshots/lecture-01-motivation-and-definition/DAChZj9e9B.png) — *What is a Process* (`application.jar` → PIDs 1324 & 5432; `other-app.jar` → PID 9875 in RAM)
11. [SAaryrVHy1.png](./screenshots/lecture-01-motivation-and-definition/SAaryrVHy1.png) — *Network Communication* (processes 1324, 5432, 4562, 7456, 9875 decoupled on separate machines)
12. [dgtVP2D8T4.png](./screenshots/lecture-01-motivation-and-definition/dgtVP2D8T4.png) — *Sharing State and working toward a Common Goal*

### Lecture 2 — Terminology, ZooKeeper & Leader Election (`screenshots/lecture-02-zookeeper-and-leader-election/`)
1. [9c3hSV3oF2.png](./screenshots/lecture-02-zookeeper-and-leader-election/9c3hSV3oF2.png) — *Challenges of Master - Workers Architecture* (consensus, service discovery, failure detection)
2. [LkTQcu73Kg.png](./screenshots/lecture-02-zookeeper-and-leader-election/LkTQcu73Kg.png) — *What makes Zookeeper a good Solution?* (high availability and reliability)
3. [thgO6NBY57.png](./screenshots/lecture-02-zookeeper-and-leader-election/thgO6NBY57.png) — *Distributed Systems with Zookeeper* (nodes coordinating via a ZooKeeper cluster)
4. [sJozygyt2o.png](./screenshots/lecture-02-zookeeper-and-leader-election/sJozygyt2o.png) — *Zookeeper' Abstraction and Data Model* (`/`, `/app1/c_1..c_3`, `/app2`)
5. [QthsTWm5JV.png](./screenshots/lecture-02-zookeeper-and-leader-election/QthsTWm5JV.png) — *Znodes Types* (Persistent vs. Ephemeral)
6. [pKoXsqzD8I.png](./screenshots/lecture-02-zookeeper-and-leader-election/pKoXsqzD8I.png) — *Leader Election Algorithm - Step 2* (`/election/c_1..c_4`, guaranteeing visibility of prior ZNodes)
7. [vN80zuDz3O.png](./screenshots/lecture-02-zookeeper-and-leader-election/vN80zuDz3O.png) — *Summary* (Node, Cluster, ZooKeeper ZNodes, 3-step leader election)
