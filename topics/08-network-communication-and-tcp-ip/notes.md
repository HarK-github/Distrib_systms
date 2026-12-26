# Topic 08: Network Communication & The TCP/IP 4-Layer Model

> **Source Context:** Notes synthesized from Lecture 10 (*Network Communication & The TCP/IP 4-Layer Model*), explaining how nodes in a distributed system exchange messages across networks—and why our ZooKeeper Service Registry (Topic 07) publishes endpoints in the form `http://27.15.97.15:8081`.

---

## Table of Contents
1. [Multithreading vs. Distributed Systems](#1-multithreading-vs-distributed-systems)
2. [Connecting Back to the Service Registry](#2-connecting-back-to-the-service-registry)
3. [The TCP/IP 4-Layer Model & Postal Service Analogy](#3-the-tcpip-4-layer-model--postal-service-analogy)
4. [Layer-by-Layer Breakdown](#4-layer-by-layer-breakdown)
   - [Layer 1: Data Link](#layer-1-data-link)
   - [Layer 2: Internet](#layer-2-internet)
   - [Layer 3: Transport (UDP vs. TCP)](#layer-3-transport-udp-vs-tcp)
   - [Layer 4: Application](#layer-4-application)
5. [End-to-End Packet Journey (Client → Router → Server)](#5-end-to-end-packet-journey-client--router--server)
6. [Ports vs. Sockets & High-Concurrency Multiplexing](#6-ports-vs-sockets--high-concurrency-multiplexing)
7. [Extra Real-World Context](#7-extra-real-world-context)
8. [Grouped Lecture Screenshots Reference](#8-grouped-lecture-screenshots-reference)

---

## 1. Multithreading vs. Distributed Systems

In a **single-machine multithreaded application**, threads live inside the same process and share a single virtual address space. They communicate directly through **shared memory**, using coordination primitives like **locks (mutexes)**, **semaphores**, and **condition variables** to synchronize reads and writes.

In a **distributed system**, processes run on completely separate physical or virtual machines:
- **No shared memory:** One node cannot read a pointer or variable in another node's RAM.
- **Independent failure & clocks:** Each machine has its own CPU, memory, OS kernel, and network interface.
- **Network communication is the only efficient path:** To coordinate, share state, or distribute tasks, nodes must serialize data into bytes and transmit messages over a physical network using agreed-upon protocols.

---

## 2. Connecting Back to the Service Registry

In Topic 07, workers registered addresses such as `http://27.15.97.15:8081` into `/service_registry`. That single string is not arbitrary—each segment maps directly to a layer of the **TCP/IP Network Model**:

```mermaid
flowchart LR
    subgraph Stack["TCP/IP 4-Layer Stack"]
        App["Application"]
        Trans["Transport"]
        Net["Internet"]
        Link["Data Link"]
        App --> Trans --> Net --> Link
    end

    subgraph Endpoint["Service Registry Address: http://27.15.97.15:8081"]
        Proto["http (Application Protocol)"]
        IP["27.15.97.15 (Internet IP Address)"]
        Port["8081 (Transport Port)"]
    end

    App --> Proto
    Net --> IP
    Trans --> Port
```

- **`http`** specifies the **Application-layer** protocol (and implicitly tells the client to use **TCP** at the Transport layer).
- **`27.15.97.15`** specifies the **Internet-layer** IP address identifying the target machine on the network.
- **`8081`** specifies the **Transport-layer** port identifying which process on that machine should receive the traffic.

---

## 3. The TCP/IP 4-Layer Model & Postal Service Analogy

Rather than forcing every application developer to worry about electrical signals, router hops, packet loss, and byte ordering all at once, network communication is split into **four stacked abstractions**. Each layer handles one job and exposes a clean interface to the layer directly above it.

```mermaid
flowchart LR
    subgraph Sender["Sender Host"]
        S_App["Application"] --> S_Trans["Transport"] --> S_Net["Internet"] --> S_Link["Data Link"]
    end

    subgraph Receiver["Receiver Host"]
        R_App["Application"] --> R_Trans["Transport"] --> R_Net["Internet"] --> R_Link["Data Link"]
    end

    S_Link -- "Physical Link / Wire / Wireless" --> R_Link
    S_App -. "Logical Application Messages" .-> R_App
    S_Trans -. "Logical Process-to-Process" .-> R_Trans
    S_Net -. "Logical Host-to-Host" .-> R_Net
```

A helpful way to build intuition for these four layers is the **Postal Service Analogy**:

| Layer | Name | Primary Responsibility | Addressing / Identifier | Key Protocols | Postal Service Analogy |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Layer 4** | **Application** | Message semantics, data format, and message boundaries | URLs, hostnames, protocol headers | HTTP, DNS, SMTP, FTP | The **letter inside the envelope** (written in an agreed language and structure) |
| **Layer 3** | **Transport** | Process-to-process delivery, multiplexing, reliability (TCP) or speed (UDP) | **16-bit Port** (`0–65535`, e.g., `8081`, `3456`) | TCP, UDP | **Apartment number + recipient name** (which person inside the building gets the mail) |
| **Layer 2** | **Internet** | Host-to-host routing across interconnected networks | **IP Address** (e.g., `23.241.168.123`) | IP (IPv4 / IPv6) | **Building street address** (city, street, building number across the country) |
| **Layer 1** | **Data Link** | Physical delivery of frames over a **single link** | **MAC Address** (hardware NIC address) | Ethernet, Wi-Fi (802.11) | **Postal trucks, planes, schedules, and sorting offices** moving bags from one hub to the next |

---

## 4. Layer-by-Layer Breakdown

### Layer 1: Data Link

The **Data Link Layer** handles the **physical delivery of data over a single link** (for example, between your computer and your local router over an Ethernet cable or Wi-Fi channel).

```mermaid
flowchart LR
    PC1["Host A"] <-- "Link 1 (MAC Frame)" --> Router["Router"]
    Router <-- "Link 2 (MAC Frame)" --> PC2["Host B"]
```

As shown on the lecture slides, Layer 1 is in charge of:
1. **Encapsulation of the data:** Wrapping the Internet-layer packet into a link-level **frame** containing source and destination **MAC addresses**.
2. **Flow control:** Preventing a fast sender from overwhelming a slower receiver on the same link.
3. **Error detection:** Attaching checksums (such as CRC in Ethernet) to detect corrupted bits caused by physical interference.
4. **Error correction:** Recovering from or discarding/retransmitting corrupted frames on the link.

**Postal analogy:** Just as mail carriers use trucks, airplanes, delivery schedules, and local post offices to move mailbags between adjacent sorting facilities, the Data Link layer only knows how to get a frame across *one physical hop* at a time.

---

### Layer 2: Internet

Local networks are isolated islands. Your laptop knows how to talk to your Wi-Fi router over Link 1, and your router connects to an ISP router over Link 2, which connects to data-center routers across the globe. The **Internet Layer** stitches these separate local networks together so a **Source** host can reach a **Destination** host anywhere on the network.

```mermaid
flowchart LR
    subgraph NetA["Source Network"]
        Src["Source Host (IP: 23.241.168.123)"] --> R1["Router 1"]
        N1A["Peer A1"] <-- "Link" --> R1
    end

    subgraph NetB["Intermediate Network"]
        N2A["Peer B1"] <-- "Link" --> R2["Router 2"]
        R2 <-- "Link" --> N2B["Peer B2"]
    end

    subgraph NetC["Destination Network"]
        R3["Router 3"] --> Dst["Destination Host (IP: 24.289.158.147)"]
        N3A["Peer C1"] <-- "Link" --> R3
    end

    R1 -- "Hop via Routing Table" --> R2 -- "Hop via Routing Table" --> R3
```

- **Protocol:** **IP (Internet Protocol)**—an unreliable, best-effort, packet-switching protocol.
- **Addressing:** Every machine on the network is assigned an **IP address** (analogous to a building's street address).
  - Lecture example: Source `IP: 23.241.168.123` sending a packet to Destination `IP: 24.289.158.147` *(note: `24.289.158.147` is an illustrative slide example; real IPv4 octets range from `0` to `255`)*.
- **Logical illusion:** At Layer 2, the Source simply addresses the packet to the Destination's IP, and intermediate **routers** forward it hop-by-hop across multiple Data Link segments until it reaches the destination machine.

---

### Layer 3: Transport (UDP vs. TCP)

Once an IP packet arrives at the destination machine, the OS kernel faces a new problem: **which running application should receive it?** A single server often runs dozens of processes simultaneously (`Process 1`, `Process 2`, `Process 3`, `Process 4`, etc.).

The **Transport Layer** enables **process-to-process communication** using **16-bit port numbers** (`0` to `65535`):

```mermaid
flowchart LR
    subgraph SourceHost["Source Host"]
        direction TB
        S_P5["Process 5"]
        S_P6["Process 6"]
        S_P7["Process 7"]
        S_P8["Process 8"]
        S_Port["Port: 3456 (Generated at Sending Time)"]
        S_P5 --- S_Port
    end

    subgraph DestHost["Destination Host"]
        direction TB
        D_P1["Process 1"]
        D_P2["Process 2"]
        D_P3["Process 3"]
        D_P4["Process 4"]
        D_Port["Port: 8081 (Chosen ahead of time)"]
        D_Port --- D_P1
    end

    S_Port -- "Transport Segment / Datagram" --> D_Port
```

- **Destination Port (`8081` — Chosen ahead of time):** A server binds to a known listening port ahead of time (and publishes it via config, DNS, or a **Service Registry**) so clients know which "apartment number" to knock on.
- **Source Port (`3456` — Generated at Sending Time):** When a client process initiates an outbound request, its OS automatically allocates a temporary **ephemeral port** so the server knows where to send the reply back on the client machine.

The Transport layer offers two primary protocols with sharply different trade-offs:

#### 1. User Datagram Protocol (UDP)
**Core Rule:** *UDP is preferred when speed and simplicity are more important than reliability.*

- **Connectionless:** No handshake or connection state is established before sending.
- **Best effort — Unreliable:** The protocol sends self-contained **datagrams** (each limited in maximum size) and provides no acknowledgments, retries, or ordering guarantees.
- **Messages can be:**
  - **Lost** (dropped in transit by a congested router or noisy link)
  - **Duplicated** (delivered more than once)
  - **Reordered** (packet #2 arrives before packet #1)
- **Broadcasting & Low Latency:** Because there is no handshake overhead or retransmission stalls, UDP supports one-to-many broadcasting/multicasting and ultra-low-latency streaming.

**Distributed Systems Use Case — Distributed Logging Service:**
Multiple service instances emit high-volume `Debug Messages` to a central `Distributed Logging Service` over UDP. Losing an occasional debug line (`Lost Message`) is completely acceptable—and far better than stalling production request threads waiting for TCP retries!

```mermaid
flowchart LR
    S1["Service Node 1"] -- "Debug Messages (Delivered)" --> DLS["Distributed Logging Service"]
    S2["Service Node 2"] -- "Debug Messages (Lost Message)" --> X1["Dropped in Transit"]
    S3["Service Node 3"] -- "Debug Messages (Lost Message)" --> X2["Dropped in Transit"]
    S4["Service Node 4"] -- "Debug Messages (Delivered)" --> DLS
```

Other classic UDP workloads include **live audio/video conferencing**, **online multiplayer gaming**, **metrics/telemetry**, and **DNS queries**.

#### 2. Transmission Control Protocol (TCP)
**Core Rule:** TCP provides a **connection-oriented, reliable, ordered byte stream** with zero data loss or duplication.

- **How multiple clients share one listening port (`8081`):** A server does not confuse requests from different clients because the OS identifies each TCP connection by a unique **4-tuple**:
  $$(\text{Source IP},\ \text{Source Port},\ \text{Destination IP},\ \text{Destination Port})$$
  Even if two clients talk to the same `(Dst IP, 8081)`, their `(Src IP, Src Port)` pairs differ (or two tabs on the same client machine get different ephemeral source ports like `12345` vs. `12346`), completely isolating each connection's byte stream.
- **The Raw Byte-Stream Caveat:** TCP has **no concept of "messages"**—it only guarantees that the exact sequence of bytes written by the client arrives in order at the server:

```mermaid
flowchart LR
    Client["Client"] -- "Bytes | Bytes | Bytes | Bytes | Bytes | Bytes | Bytes" --> Server["Server"]
```

Because TCP delivers a continuous stream of raw bytes, the server cannot tell from TCP alone where Request #1 ends and Request #2 begins (or whether only half of a request has arrived so far). **Defining message boundaries (framing) is the job of the Application Layer.**

---

### Layer 4: Application

The **Application Layer** defines the structure, encoding, semantics, and **message boundaries** of the data exchanged between processes. Common Application-layer protocols covered in the lecture:

| Protocol | Full Name | Purpose |
| :--- | :--- | :--- |
| **FTP** | File Transfer Protocol | Transferring files through the web |
| **SMTP** | Simple Mail Transfer Protocol | Sending and receiving emails |
| **DNS** | Domain Name System | Translating host names into IP addresses |
| **HTTP** | Hypertext Transfer Protocol | Transmitting hypermedia documents, video, sound, images *(primary focus for web/microservices)* |

**How HTTP solves TCP byte-stream framing:** HTTP explicitly marks header endings with a blank line (`\r\n\r\n`) and uses headers such as `Content-Length: 20` (or `Transfer-Encoding: chunked`) so the receiving server knows the exact byte offset where one HTTP message finishes and the next begins.

---

## 5. End-to-End Packet Journey (Client → Router → Server)

Consider a concrete client (`23.241.168.123`) sending an HTTP `GET` request to a server (`24.28.18.17`) listening on port `8080`. Watch how headers are **wrapped (encapsulated)** on the way down the client stack, **forwarded** by the router, and **peeled off like an onion** on the server:

```mermaid
flowchart TD
    subgraph ClientSide["1. Client (23.241.168.123) Encapsulates Down Stack"]
        C_App["Application: GET HTTP/1.1 | Host: 24.28.18.17:8080 | Content-Length: 20"]
        C_Trans["+ Transport Header: Src Port: 12345 | Dest Port: 8080"]
        C_Net["+ Internet Header: Src IP: 23.241.168.123 | Dest IP: 24.28.18.17"]
        C_Link["+ Data Link Header: Client MAC -> Router MAC"]
        C_App --> C_Trans --> C_Net --> C_Link
    end

    subgraph RouterHop["2. Router Forwards Across Links"]
        R_Step["Peels Link 1 Frame -> Checks Dest IP 24.28.18.17 in Routing Table -> Wraps Link 2 Frame (Router MAC -> Server MAC)"]
    end

    subgraph ServerSide["3. Server (24.28.18.17) Peels Headers Like an Onion"]
        S_Link["Data Link verifies Server MAC and strips Frame"]
        S_Net["Internet verifies Dest IP 24.28.18.17 and saves Src IP 23.241.168.123"]
        S_Trans["Transport routes to Port 8080 and saves Src Port 12345"]
        S_App["Application reads GET HTTP/1.1 + 20-byte body and builds reply"]
        S_Link --> S_Net --> S_Trans --> S_App
    end

    C_Link -- "Link 1 Frame" --> R_Step -- "Link 2 Frame" --> S_Link
```

### Step-by-Step Walkthrough
1. **Application Layer (Client):** Builds the HTTP payload:
   - `GET HTTP/1.1`
   - `Host: 24.28.18.17:8080`
   - `Content-Length: 20` (plus body bytes)
2. **Transport Layer (Client):** Prepends the TCP header with `Dest Port: 8080` and an ephemeral `Src Port: 12345`.
3. **Internet Layer (Client):** Prepends the IP header with `Dest IP: 24.28.18.17` and `Src IP: 23.241.168.123`.
4. **Data Link Layer (Client):** Wraps the IP packet in an Ethernet/Wi-Fi frame addressed from the **Client's MAC** to the **Router's MAC**, and transmits bits onto Link 1.
5. **At the Router:**
   - Strips the Link 1 Data Link header.
   - Inspects `Dest IP: 24.28.18.17` against its **routing table** to choose the next hop toward the destination network.
   - **Never alters** the IP or Transport headers (except decrementing IP TTL); wraps the packet in a **new Data Link frame** (`Router MAC -> Server MAC`) for Link 2.
6. **At the Server (`24.28.18.17`):**
   - **Data Link** validates the checksum and destination MAC, strips the frame.
   - **Internet** verifies `Dest IP: 24.28.18.17`, remembers `Src IP: 23.241.168.123` for the reply, strips the IP header.
   - **Transport** delivers the bytes to the process listening on `8080` and associates the socket with `(23.241.168.123, 12345, 24.28.18.17, 8080)` so the server's HTTP response automatically routes back to `(23.241.168.123:12345)`.
   - **Application** parses the HTTP request using `Content-Length: 20` and executes the business logic.

---

## 6. Ports vs. Sockets & High-Concurrency Multiplexing

A common point of confusion when moving from TCP theory to real servers is: **"If `Process 1` binds to a single port like `8081`, how can thousands of clients send requests to port `8081` at the same time without colliding?"** The answer lies in the distinction between a **port** and a **socket**.

### Port vs. Socket Side-by-Side

Think of a machine as an office building: **IP address** = building street address, **Port** = door/extension number, and **Socket** = the active phone line or plug-in handle your app actually reads and writes on.

| Aspect | Port | Socket |
| :--- | :--- | :--- |
| **What it is** | Logical 16-bit number (`0–65535`) | OS/kernel communication endpoint (exposed to user space as a file descriptor `fd`) |
| **Main job** | Labels which service/process traffic is meant for | Establishes, buffers, and transfers bytes for a specific communication channel |
| **Composition** | Just a number (scoped per IP & protocol) | Typically `(IP + Port + Protocol)` or a full 4-tuple; non-network UNIX domain sockets (e.g., `/var/run/database.sock`) need no ports at all |
| **State & lifecycle** | Stateless identifier; static or ephemeral | Stateful (`LISTEN`, `ESTABLISHED`, `TIME_WAIT`, etc.); lives for the duration of the handle/session |
| **Resource cost** | Virtually none on its own | Consumes kernel memory (send/receive buffers, `struct sock`) and a process file descriptor |

### Two Types of Sockets & 4-Tuple Demultiplexing

When `Process 1` starts on `24.289.158.147:8081`, the OS creates two fundamentally different kinds of sockets:
1. **One Listening Socket:** Created via `socket()`, `bind(8081)`, and `listen()`. It transfers no application data—it simply acts as a receptionist waiting for incoming TCP handshakes.
2. **Many Connection Sockets (`Socket 1`, `Socket 2`, ...):** Every time a client completes the 3-way handshake, `Process 1` calls `accept()` and receives a brand-new file descriptor dedicated to that client's unique **4-tuple**: `(Src IP, Src Port, Dst IP, Dst Port)`.

```mermaid
flowchart LR
    C1["Source 1 (23.241.168.123:3456)"] -- "Dst 24.289.158.147:8081" --> K["OS Kernel 4-Tuple Hash Table"]
    C2["Source 2 (23.241.168.124:1234)"] -- "Dst 24.289.158.147:8081" --> K

    subgraph P1["Destination Process 1 (Listening on Port 8081)"]
        L["Listening Socket (Port 8081)"]
        S1["Socket 1 (fd=4): 23.241.168.123:3456 to 24.289.158.147:8081"]
        S2["Socket 2 (fd=5): 23.241.168.124:1234 to 24.289.158.147:8081"]
    end

    K -- "4-Tuple Match 1" --> S1
    K -- "4-Tuple Match 2" --> S2
```

- Because `(23.241.168.123, 3456, 24.289.158.147, 8081)` and `(23.241.168.124, 1234, 24.289.158.147, 8081)` are distinct 4-tuples, the kernel routes their packets into **two completely isolated socket receive/send buffers** inside `Process 1`. Data from different clients never mixes.
- In user space (`read(fd)` / `write(fd)`), the application treats each socket file descriptor like a bidirectional byte pipe; in kernel space, `struct sock` tracks its 4-tuple, buffers, sequence numbers, and congestion window.

#### Connecting This to the "Web Server on Port 80" Diagram
The follow-up lecture slide (*Layer 3 - TCP Server - Client*) shows the **exact same mechanism** scaled up to four clients talking to a Web Server (`IP: 23.241.168.123`, `Port: 80`):

```mermaid
flowchart TB
    C1["Client 1 (IP1, Port1)"] -- "Stream 1" --> S1["Cyan Socket"]
    C2["Client 2 (IP2, Port2)"] -- "Stream 2" --> S2["Yellow Socket"]
    C3["Client 3 (IP3, Port3)"] -- "Stream 3" --> S3["Red Socket"]
    C4["Client 4 (IP4, Port4)"] -- "Stream 4 (slide typo: Stream 3)" --> S4["Green Socket"]

    subgraph WebServer["Web Server (IP: 23.241.168.123, Port: 80)"]
        S1
        S2
        S3
        S4
    end
```

- The four unlabeled colored squares (cyan, yellow, red, green) on top of the Web Server are **four separate connection sockets**, all bound behind the single listening address `23.241.168.123:80`.
- Each client's `(IP_i, Port_i)` gives it its own independent TCP byte stream (`Stream 1`–`Stream 4`). *(Note: the lecture slide has a copy-paste typo labeling the 4th green arrow `Stream 3` instead of `Stream 4`—Client 4 still gets its own isolated green socket, completely separate from Client 3's red socket.)*

### Who Splits Concurrent Requests: Kernel (Layer 4) vs. Application (Layer 7)

| Concurrency Scenario | Who Handles Demultiplexing | Layer | Mechanism |
| :--- | :--- | :--- | :--- |
| **1,000 clients open 1,000 TCP connections to port `8081`** | **OS Kernel** | **Transport (Layer 4)** | Kernel hashes the 4-tuple to route packets into 1,000 isolated socket buffers; `SO_REUSEPORT` + `epoll`/`kqueue` scale across CPU cores. |
| **1 client sends 1,000 concurrent requests over 1 TCP connection** | **Application / Framework** | **Application (Layer 7)** | TCP only sees one continuous byte stream on that socket. HTTP/2 or gRPC chops requests into binary frames tagged with a **Stream ID** so the server can reassemble and dispatch each request concurrently. |

### Where High Concurrency Actually Breaks

A server is **not** capped at 65,535 total incoming connections on port `8081` (because different clients have different Source IPs, producing vastly more than 65k unique 4-tuples). Real bottlenecks appear elsewhere:
1. **Ephemeral Port Exhaustion (Client / Proxy Side):** A single client or reverse-proxy IP talking to one fixed `(Dst IP, Dst Port)` *is* bounded by its local ephemeral port range (~28k–60k ports). Proxies mitigate this via HTTP/2 multiplexing, connection pools, or multiple source IPs.
2. **`TIME_WAIT` Accumulation:** Rapidly opening and closing short-lived TCP connections leaves 4-tuples stuck in `TIME_WAIT` (typically 60s), exhausting ephemeral ports until you enable HTTP `Keep-Alive` / connection pooling.
3. **OS & Kernel Limits:** File descriptor caps (`ulimit -n`), kernel socket buffer memory, SYN/Accept queue overflows (`net.core.somaxconn`), and TLS/CPU saturation fail long before the 16-bit TCP port field runs out.

---

## 7. Extra Real-World Context

### 1. TCP 3-Way Handshake & Head-of-Line (HoL) Blocking
Before any application bytes flow over TCP, client and server exchange three control segments (**3-Way Handshake**) to synchronize initial sequence numbers and allocate kernel buffers:

```mermaid
stateDiagram-v2
    [*] --> SYN_SENT: "Client sends SYN (seq=x)"
    SYN_SENT --> ESTABLISHED: "Server replies SYN-ACK (seq=y, ack=x+1) -> Client sends ACK (ack=y+1)"
    ESTABLISHED --> [*]: "Bidirectional reliable byte stream ready"
```

- **Cost:** Adds **1 full Round-Trip Time (RTT)** of latency before the first HTTP byte is sent (plus 1–2 more RTTs for a TLS handshake in HTTPS).
- **Head-of-Line (HoL) Blocking:** Because TCP enforces strict in-order byte delivery, if a single packet containing byte #100 is lost, the receiving OS kernel holds bytes #101–#500 in its receive buffer and stalls delivery to the application until byte #100 is retransmitted—even if unrelated multiplexed requests occupy bytes #101–#500.

### 2. Port Number Ranges
Ports are 16-bit unsigned integers (`0–65535`) partitioned by IANA into three ranges:
- **Well-Known Ports (`0–1023`):** Reserved for standard system protocols (`22` SSH, `53` DNS, `80` HTTP, `443` HTTPS). Typically require root/admin privileges to bind.
- **Registered Ports (`1024–49151`):** Assigned to common user-space services and databases (`2181` ZooKeeper, `5432` PostgreSQL, `8080`/`8081` custom HTTP servers).
- **Ephemeral / Dynamic Ports (`49152–65535` per IANA; `32768–60999` on many Linux kernels):** Dynamically assigned by the OS as the temporary `Src Port` for outbound client connections.

### 3. HTTP Evolution: HTTP/1.1 vs. HTTP/2 vs. HTTP/3 (QUIC)
- **HTTP/1.1:** Plain-text protocol over TCP. Supports persistent connections (`Keep-Alive`), but processes only **one active request/response at a time** per TCP connection cleanly (pipelining failed in practice due to application-level HoL blocking), forcing browsers to open ~6 parallel TCP connections per origin.
- **HTTP/2:** Binary framing over **a single TCP connection**, allowing many concurrent request/response streams to interleave. Fixes HTTP-level HoL blocking, **but still suffers from TCP-level HoL blocking** when a single packet drops.
- **HTTP/3 (QUIC over UDP):** Replaces TCP with **QUIC**, built directly on top of **UDP**. QUIC implements per-stream reliability, congestion control, and built-in TLS 1.3 encryption in user space—achieving **1-RTT (or 0-RTT)** connection setup and ensuring a lost packet only stalls the affected stream rather than every concurrent stream.

---

## 8. Grouped Lecture Screenshots Reference

All 15 screenshots from Lecture 10 have been organized chronologically in `./screenshots/`:

1. [sDdxpFTzjZ.png](./screenshots/sDdxpFTzjZ.png) — *Service Registry*: Maps `http://27.15.97.15:8081` directly to the Application (`http`), Internet (`27.15.97.15`), and Transport (`8081`) layers of the 4-layer stack.
2. [wdlYClx7lP.png](./screenshots/wdlYClx7lP.png) — *TCP/ IP Network Model*: Symmetric 4-layer sender and receiver stacks (`Application`, `Transport`, `Internet`, `Data Link`) with downward/upward flow arrows.
3. [ZqjsXj9wHt.png](./screenshots/ZqjsXj9wHt.png) — *Layer 1 - Data Link*: Single-link physical delivery across `Link 1` and `Link 2` via a `Router`, responsible for encapsulation, flow control, error detection, and error correction.
4. [1y7sDfYSl1.png](./screenshots/1y7sDfYSl1.png) — *Layer 1 - Data Link Protocols*: Postal logistics analogy (delivery trucks, schedules/calendars, post offices) paired with `Link 1` / `Link 2` topology.
5. [TXPG5QPH8z.png](./screenshots/TXPG5QPH8z.png) — *Layer 2 - Internet*: Three separate local networks interconnected via routers to route packets from `Source` network to `Destination` network.
6. [JsNOTP8YCU.png](./screenshots/JsNOTP8YCU.png) — *Layer 2 - Internet*: Host-to-host IP addressing from Source (`IP: 23.241.168.123`) to Destination (`IP: 24.289.158.147`).
7. [EaTEee2c8W.png](./screenshots/EaTEee2c8W.png) — *Layer 3 - Transport*: Process-to-process port multiplexing showing `Port: 3456` (`Generated at Sending Time`) on Source (`Process 5–8`) and `Port: 8081` (`Chosen ahead of time`) on Destination (`Process 1–4`).
8. [FdiKu7qSBu.png](./screenshots/FdiKu7qSBu.png) — *UDP in Distributed Systems*: Core rule stating UDP is preferred when speed and simplicity matter more than reliability.
9. [5quXACvGhH.png](./screenshots/5quXACvGhH.png) — *User Datagram Protocol (UDP)*: Key properties—connectionless, best effort/unreliable, messages can be lost, duplicated, or reordered.
10. [GUIRdAXvtF.png](./screenshots/GUIRdAXvtF.png) — *UDP Use Cases in Distributed Systems*: Four service nodes streaming `Debug Messages` to a central `Distributed Logging Service`.
11. [i7u4OpbIJg.png](./screenshots/i7u4OpbIJg.png) — *UDP Use Cases in Distributed Systems*: Demonstrates two `Lost Message` failures among the four `Debug Messages` streams in transit.
12. [ovEz23xIMp.png](./screenshots/ovEz23xIMp.png) — *Layer 3 - TCP Server - Client*: Continuous stream of raw `Bytes` blocks flowing from `Client` to `Server`, motivating Application-layer framing.
13. [frGi7H6zQi.png](./screenshots/frGi7H6zQi.png) — *Application Layer Protocols*: Comparison table of `FTP`, `SMTP`, `DNS`, and `HTTP` (highlighted).
14. [ONjs3KBRUk.png](./screenshots/ONjs3KBRUk.png) — *Client Server Request Example*: Transport + Application packet build (`Dest Port : 8080`, `Src Port : 12345`, `GET HTTP/1.1`, `Host: 24.28.18.17:8080`, `Content-Length: 20`) leaving `Client` toward `Router`.
15. [gz0yJl0vAp.png](./screenshots/gz0yJl0vAp.png) — *Client Server Request Example*: Full Internet + Transport + Application packet (`Dest IP : 24.28.18.17`, `Src IP : 23.241.168.123`, ports `8080`/`12345`, HTTP payload) routed through `Router` to `Server`.
