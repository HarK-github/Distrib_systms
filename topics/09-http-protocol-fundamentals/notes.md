# Topic 09: HTTP Protocol Fundamentals (Requests, Responses, Versions & Headers)

> **Source Context:** Notes synthesized from Lecture 11 (*HTTP Protocol Fundamentals*), covering how distributed compute nodes use HTTP as an application-layer messaging abstraction—including request/response structure, `GET` vs. `POST` semantics, routing paths and query strings, `HTTP/1.1` vs. `HTTP/2` connection management, standard/custom headers, instrumentation, and status codes.

---

## Table of Contents
1. [Why HTTP for Node-to-Node Communication](#1-why-http-for-node-to-node-communication)
2. [HTTP Request Structure (The 5 Parts)](#2-http-request-structure-the-5-parts)
3. [HTTP Methods: `GET` vs. `POST` Semantics](#3-http-methods-get-vs-post-semantics)
4. [Relative Paths & Query Strings](#4-relative-paths--query-strings)
5. [Protocol Versions: `HTTP/1.1` vs. `HTTP/2`](#5-protocol-versions-http11-vs-http2)
6. [HTTP Headers & Cluster-Wide Instrumentation](#6-http-headers--cluster-wide-instrumentation)
7. [Message Body & HTTP Response Structure](#7-message-body--http-response-structure)
8. [Extra Real-World Context](#8-extra-real-world-context)
9. [Grouped Lecture Screenshots Reference](#9-grouped-lecture-screenshots-reference)

---

## 1. Why HTTP for Node-to-Node Communication

HTTP was originally designed to serve hypermedia documents from web servers to user browsers, but in distributed systems it is one of the most convenient, popular, and flexible protocols for **compute-node-to-compute-node communication**:

- **Layer Abstraction:** HTTP sits at the **Application Layer** (Layer 4 of TCP/IP), allowing us to largely ignore Data Link frames, IP routing, and raw TCP byte-stream framing and focus on application logic.
- **Strict Two-Part Transaction:** Every HTTP transaction consists of:
  1. **HTTP Request** sent from Client → Server.
  2. **HTTP Response** sent from Server → Client.
  - Even when the client needs no return payload, the transaction is **never complete** until the client receives at least an empty response carrying a **status code** confirming the outcome.

---

## 2. HTTP Request Structure (The 5 Parts)

Every HTTP request is composed of five parts (two required on the start line, plus protocol version, optional headers, and optional body):

```mermaid
flowchart TB
    subgraph Request["HTTP Request Message"]
        direction TB
        subgraph StartLine["Start Line (Request Line)"]
            direction LR
            M["Method: post"] --- P["Relative Path: /path"] --- V["Protocol Version: HTTP/1.1"]
        end
        subgraph Headers["HTTP Headers (Optional Key-Value Pairs)"]
            H1["Content-Length: 34 | Content-Type: application/json | Connection: keep-alive ..."]
        end
        subgraph Body["Message Body (Optional Payload)"]
            B1["Message Body (any agreed format or size)"]
        end
        StartLine --> Headers --> Body
    end
```

1. **Method:** Hints to the server what action to take (e.g., `GET`, `POST`).
2. **Relative Path:** Routes the request to the matching handler method in server code (e.g., `/path`, `/status`, `/users`).
3. **Protocol Version:** Governs connection reuse, multiplexing, and header encoding (`HTTP/1.1` or `HTTP/2`).
4. **HTTP Headers (Optional):** Key-value metadata about the payload or connection.
5. **Message Body (Optional):** Raw payload in any agreed format (JSON, Protobuf, binary, text).

---

## 3. HTTP Methods: `GET` vs. `POST` Semantics

Standard HTTP methods listed on the lecture slide:
> **`Get`**, `Head`, **`Post`**, `Put`, `Delete`, `Trace`, `Connect`, `Options`, `Patch`

Following exact method semantics is critical—especially when communicating with services or APIs outside your own cluster. Distributed systems rely most heavily on **`GET`** and **`POST`**:

### `GET` Method
1. **Safe:** Performs retrieval only with **no side effects** on server state (just like a `getter` method in Java).
2. **Idempotent:** Performing the underlying operation *N* times produces the same result and system state as performing it once.
3. **Does NOT contain a message body.**

**Distributed Systems Use Cases for `GET`:**
- **Cluster Health Checks:** A health-check monitor periodically sends `GET` requests to each node; if a node stops responding, the monitor restarts the faulty instance.
- **Distributed Data Retrieval Across Microservices:** Instead of forcing a `User Facing Service` to speak multiple vendor-specific database protocols directly, each microservice hides its own database behind a clean HTTP `GET` API:

```mermaid
flowchart LR
    User["User Browser"] <-- "User Request: GET /orders?user=123&month=March" --> UFS["User Facing Service"]
    UFS -- "GET /users?userId=123" --> UsersSvc["Users Micro-service"]
    UsersSvc <--> UsersDB["Users Database"]
    UFS -- "GET /purchases?month=03" --> PurchSvc["Purchases Micro-service"]
    PurchSvc <--> PurchDB["Purchases Database"]
```

The `User Facing Service` aggregates responses from both microservices, builds the visual representation, and returns it to the browser.

### `POST` Method
Almost the inverse of `GET` for node-to-node messaging:
- **Contains a message body (payload).**
- **May have side effects** (mutating state, creating jobs, writing records) and typically asks the server to execute a **complex computation** and return a result.
- Because `POST` carries structured request bodies of arbitrary complexity, it is the workhorse for passing work units and messages between cluster nodes.

---

## 4. Relative Paths & Query Strings

The **relative path** is the portion of the URL immediately after `http://<host>:<port>`. Servers inspect it to route each request to the right handler function:

```mermaid
flowchart LR
    URL1["http://123.85.46.96:8080/status"] -- "Relative Path: /status" --> FnA["methodA()"]
    URL2["http://123.85.46.96:8080/users"] -- "Relative Path: /users" --> FnB["methodB()"]
```

To pass lightweight filter parameters without a message body, append a **query string** (`?key1=val1&key2=val2`):
- Example: `http://123.85.46.96:8080/users?userId=123&month=03`
  - Host & Port: `123.85.46.96:8080`
  - Relative Path: `/users`
  - Query String: `?userId=123&month=03`
- Used in microservice fan-out:
  - Client → `User Facing Service`: `GET /orders?user=123&month=March`
  - `User Facing Service` → `Users Micro-service`: `GET /users?userId=123`
  - `User Facing Service` → `Purchases Micro-service`: `GET /purchases?month=03`

---

## 5. Protocol Versions: `HTTP/1.1` vs. `HTTP/2`

The HTTP version determines how TCP connections carry requests and responses between peers.

### `HTTP/1.1` (One Active Request per Connection)
1. Client establishes a TCP connection (paying 3-way handshake overhead).
2. Client sends `Request 1`. While waiting for `Response 1`, **the client cannot send `Request 2` on that same connection**—`Request 2` must wait or open a second TCP connection.
3. Once `Response 1` arrives, the connection can be reused (`Connection: keep-alive`) to avoid new handshake overhead.

```mermaid
flowchart LR
    Client["Client"] -- "Connection (Busy until Response 1 arrives)" --> Server["Server"]
    Wait["Request 2 (Blocked on Client until Response 1 returns)"] -. "Cannot share pipe yet" .-> Client
```

**Disadvantages of `HTTP/1.1` under high concurrency:**
- Creating a new TCP connection for every concurrent request is **expensive** (handshake latency + CPU/TLS cost).
- Total outgoing connections a single client host can maintain is capped by **the number of available ephemeral ports** and **OS limits** (file descriptors, memory)—exhausting them can crash the application. *(One upside: if one TCP connection breaks, other parallel connections remain unaffected.)*

### `HTTP/2` (Multiplexed Streams on One Connection)
Instead of opening separate TCP connections for parallel requests, **`HTTP/2` interleaves multiple concurrent requests and responses over a single TCP connection** by splitting it into logical internal **streams**:

```mermaid
flowchart LR
    Client["Client"] -- "stream6: Req 6 | stream5: Req 5 | stream1: Resp 1 | stream4: Req 4 | stream2: Resp 2 | stream3: Req 3" --> Server["Server"]
```

- Completely transparent to application handlers.
- Eliminates connection-per-request port exhaustion and repeated TCP handshakes.
- **Debugging trade-off:** `HTTP/1.1` sends headers in **plain text** (easily inspected with tools like **Wireshark**), whereas `HTTP/2` **compresses headers** (`HPACK`), saving bandwidth at the cost of making raw packet inspection harder.

---

## 6. HTTP Headers & Cluster-Wide Instrumentation

Headers are `Header-Name : Value` (or semicolon-delimited `Header-Name : Value1; Value2; Value3`) pairs sent **before** the message body. Because headers arrive first, servers and proxies can act before reading the body:
- **Memory Allocation:** Pre-allocate exact buffer sizes before streaming the payload.
- **Skipping / Forwarding (Proxying):** Inspect routing or auth headers and forward or reject the request without parsing the body at all.

### Standard Body-Metadata Headers
| Header | Purpose |
| :--- | :--- |
| **`Content-Length`** | Indicates the exact size of the message body in bytes (e.g., `34`) |
| **`Content-Type`** | Indicates the media format of the message (e.g., `application/json`) |
| **`Content-Encoding`** | Indicates the compression algorithm to decompress the body (e.g., `gzip`) |

### Custom Headers for Operations & Testing
| Custom Header | Purpose |
| :--- | :--- |
| **`X-Debug`** | Instructs the server to log/return extra debug information while handling the request |
| **`X-Experiment`** | Enables experimental code paths for per-request A/B testing in production |
| **`X-Test`** | Routes the operation onto synthetic test data instead of real customer data |

### Cluster-Wide Transaction Instrumentation
By attaching and forwarding **timestamp headers** across hops (`Node 1 → Node 2 → Node 3`), a distributed system can separate **per-node compute time** from **inter-node network latency**:

```mermaid
flowchart LR
    N1["Node 1 (TS 1 to TS 2: Time in Node 1)"] -- "Network latency 1-2 (TS 2 to TS 3)" --> N2["Node 2 (TS 3 to TS 4: Time in Node 2)"]
    N2 -- "Network latency 2-3 (TS 4 to TS 5)" --> N3["Node 3 (TS 5 to TS 6: Time in Node 3)"]
```

---

## 7. Message Body & HTTP Response Structure

### Message Body
- Holds arbitrary payloads—JSON, XML, Protocol Buffers, binary blobs—provided both sender and receiver agree on the serialization format (`Content-Type`).

### HTTP Response Structure
Mirrors the HTTP Request, except the start line replaces `(Method, Path)` with `(Status Code, Status Message)`:

```mermaid
flowchart TB
    subgraph Response["HTTP Response Message"]
        direction TB
        subgraph StatusLine["Status Line"]
            direction LR
            RV["Protocol Version: HTTP/1.1"] --- SC["Status Code: 200"] --- SM["Status Message: OK"]
        end
        subgraph RHeaders["HTTP Headers"]
            RH["Content-Length: 34 | Content-Type: application/json | Content-Encoding: gzip ..."]
        end
        subgraph RBody["Message Body"]
            RB["Message Body"]
        end
        StatusLine --> RHeaders --> RBody
    end
```

### Status Code Groups
HTTP status codes fall into five classes (`1xx`–`5xx`). The three essential classes in distributed systems are:

| Code Group | Example | Meaning |
| :--- | :--- | :--- |
| **`2xx` (Success)** | `200 OK` | Request succeeded and was processed as intended |
| **`4xx` (Client Error)** | `400 Bad Request`, `404 Not Found` | The client's request was malformed, unauthorized, or invalid |
| **`5xx` (Server Error)** | `500 Internal Server Error`, `503 Service Unavailable` | An error occurred on the server side while processing a valid request |

*(Less common in internal node-to-node RPCs: `1xx` Informational provisional responses and `3xx` Redirection.)*

---

## 8. Extra Real-World Context

### 1. Full HTTP Method Safety & Idempotency Matrix
When designing retry policies in a distributed system, knowing which methods are **safe** (read-only) and **idempotent** (safe to retry on network timeout) prevents accidental data corruption:

| Method | Safe? | Idempotent? | Request Body? | Typical Role |
| :--- | :---: | :---: | :---: | :--- |
| `GET` | Yes | Yes | No | Read resource / health check |
| `HEAD` | Yes | Yes | No | Fetch response headers only (no response body) |
| `OPTIONS` | Yes | Yes | Optional | Query supported methods / CORS preflight |
| `PUT` | No | Yes | Yes | Create or fully replace a resource at a known URI |
| `DELETE` | No | Yes | Optional | Delete a resource (deleting twice leaves it deleted) |
| `POST` | No | **No** | Yes | Trigger computation / append / non-idempotent action |
| `PATCH` | No | Usually No | Yes | Partial resource update |

> **Distributed Retries Warning:** Because `POST` is **not idempotent**, blindly retrying a timed-out `POST /charge` request when the server actually executed it (and only the `200 OK` response was dropped) causes duplicate side effects. Production systems attach an **`Idempotency-Key`** header so servers deduplicate retries safely.

### 2. Evolution of Custom Headers & Distributed Tracing
- **RFC 6648:** Deprecated the `X-` prefix convention for *new standardized* headers, though internal custom headers like `X-Request-ID`, `X-Debug`, or `X-Test` remain widespread in microservices.
- **Modern Cluster Instrumentation:** Today's distributed tracing stacks (OpenTelemetry, Jaeger, Zipkin) standardize on **W3C Trace Context** (`traceparent`, `tracestate`) headers rather than manual timestamp lists, automatically propagating a global `trace-id` and `span-id` across every HTTP hop to render flamegraphs across hundreds of nodes.

### 3. Java `HttpClient` Connection Pooling
In modern Java (`java.net.http.HttpClient`, Java 11+), a single shared `HttpClient` instance automatically maintains a **connection pool** for `HTTP/1.1` (`Keep-Alive`) and **stream multiplexing** for `HTTP/2`—avoiding the mistake of instantiating a new client per request and exhausting ephemeral ports.

---

## 9. Grouped Lecture Screenshots Reference

All 19 screenshots from Lecture 11 have been organized chronologically in `./screenshots/`:

1. [wL2gCeiI4b.png](./screenshots/wL2gCeiI4b.png) — *HTTP - Request Structure*: Five-part layout (`post`, `/path`, `HTTP/1.1`, `Content-Length: 34` / `Content-Type: application/json` / `Connection: keep-alive`, `Message Body`).
2. [FCNAYCtJ9t.png](./screenshots/FCNAYCtJ9t.png) — *HTTP - Request Method*: List of standard HTTP methods with `Get` and `Post` highlighted.
3. [K3C8RvEBiD.png](./screenshots/K3C8RvEBiD.png) — *HTTP - Request Get Method*: `Safe` (no side effects, like Java getter), `Idempotent` (*N* calls = 1 call), and `Does not contain a message body`.
4. [gcRylDT6PV.png](./screenshots/gcRylDT6PV.png) — *Get Use Cases - Distributed Data Retrieval*: `User Request` arriving at `User Facing Service` backed by `Users Micro-service` (`Users Database`) and `Purchases Micro-service` (`Purchases Database`).
5. [OIVAIgx7zE.png](./screenshots/OIVAIgx7zE.png) — *Get Use Cases - Distributed Data Retrieval*: `User Facing Service` building the aggregated visual UI response and returning it to the user.
6. [gx9DmsCdTO.png](./screenshots/gx9DmsCdTO.png) — *HTTP - Request Post Method*: Payload-carrying method that may have side effects and trigger complex operations for node-to-node communication.
7. [HPo35t0HrE.png](./screenshots/HPo35t0HrE.png) — *HTTP - Request Path*: Routing `http://123.85.46.96:8080/status` → `methodA()` and `http://123.85.46.96:8080/users` → `methodB()` via relative paths.
8. [E4SGkgXNO6.png](./screenshots/E4SGkgXNO6.png) — *HTTP - Request Path*: Query string syntax highlighted on `http://123.85.46.96:8080/users?userId=123&month=03`.
9. [nMwBitDlc9.png](./screenshots/nMwBitDlc9.png) — *Get Use Cases - Distributed Data Retrieval*: Concrete `GET` paths & query strings (`Get /orders?user=123&month=March` → `Get /users?userId=123` & `Get /purchases?month=03`).
10. [uQoifqHly4.png](./screenshots/uQoifqHly4.png) — *HTTP Versions - HTTP/1.1*: `Request 2` waiting on `Client` until `Response 1` finishes returning over the single `Connection`.
11. [ps7nQ056sj.png](./screenshots/ps7nQ056sj.png) — *HTTP/1.1 - Disadvantages*: Connection-per-request cost and outgoing connection limits imposed by ports and the Operating System.
12. [EFq0XGS7nE.png](./screenshots/EFq0XGS7nE.png) — *HTTP Versions - HTTP/2*: Interleaved multiplexed `stream1`–`stream6` frames (`Request 6`, `Request 5`, `Response 1`, `Request 4`, `Response 2`, `Request 3`) on one connection.
13. [vVKnS9Ixe0.png](./screenshots/vVKnS9Ixe0.png) — *HTTP Headers - Usage*: Multi-value header syntax (`Header-Name : Value1; Value2; Value3`).
14. [Wi20Au5puY.png](./screenshots/Wi20Au5puY.png) — *HTTP Headers - Usage*: Request/response/shared headers enabling pre-body `Memory Allocation` and `Skipping / Forwarding (Proxying)`.
15. [VCHVHSKReV.png](./screenshots/VCHVHSKReV.png) — *HTTP Headers - Message Body Information*: `Content-Length`, `Content-Type`, and `Content-Encoding`.
16. [IZCe31w8AS.png](./screenshots/IZCe31w8AS.png) — *HTTP Headers - Custom Headers*: `X-Debug`, `X-Experiment` (A/B testing), and `X-Test` (test data routing).
17. [20nwzosYhv.png](./screenshots/20nwzosYhv.png) — *Cluster-wide Transaction Instrumentation*: Tracking `TS 1`–`TS 6` across `Node 1`, `Node 2`, and `Node 3` to measure node processing time vs. network latency (`1-2`, `2-3`).
18. [16m7UAYfnr.png](./screenshots/16m7UAYfnr.png) — *HTTP - Response Structure*: `HTTP/1.1` `200` `OK`, response headers (`Content-Length: 34`, `Content-Type: application/json`, `Content-Encoding: gzip`), and `Message Body`.
19. [lBnhNsGHqF.png](./screenshots/lBnhNsGHqF.png) — *Summary*: Lecture recap covering HTTP request/response components, `Get` vs. `Post`, `HTTP/1.1` vs. `HTTP/2`, and standard/custom headers.
