# Topic 10: Message Delivery Semantics & Idempotency

> **Source Context:** Notes synthesized from Lecture 12 (*Message Delivery Semantics in Distributed Systems*), covering why client–server transactions fail ambiguously over a network, the trade-offs between **At-Most-Once**, **At-Least-Once**, and **Exactly-Once** delivery semantics, **idempotent vs. non-idempotent** operations, how to make non-idempotent operations artificially idempotent with client sequence keys, and worked answers to **Question 2**.

---

## Table of Contents
1. [Why Distributed Request–Response Fails Ambiguously](#1-why-distributed-requestresponse-fails-ambiguously)
2. [The Billing Dilemma & Need for Delivery Contracts](#2-the-billing-dilemma--need-for-delivery-contracts)
3. [At-Most-Once Semantics](#3-at-most-once-semantics)
4. [At-Least-Once Semantics & Idempotency](#4-at-least-once-semantics--idempotency)
5. [Making Non-Idempotent Operations Artificially Idempotent](#5-making-non-idempotent-operations-artificially-idempotent)
6. [Lecture Exercise: Question 2 Walkthrough](#6-lecture-exercise-question-2-walkthrough)
7. [Extra Real-World Context](#7-extra-real-world-context)
8. [Grouped Lecture Screenshots Reference](#8-grouped-lecture-screenshots-reference)

---

## 1. Why Distributed Request–Response Fails Ambiguously

Unlike a local method call inside a single JVM process, once a client sends an HTTP computation request across a network, **many failure points lie completely outside the client's control**. A server may talk to downstream microservices or write to a database before acknowledging the client.

```mermaid
flowchart LR
    Client["Client (Send -> ?)"] -- "Request" --> Server["Server (Receive -> Execute -> Respond)"]
    Server -. "Response lost on network (or crashed before responding)" .-> X["Broken Reply"]
```

When a client times out waiting for a response, **four distinct server/network failure scenarios all look identical to the client**:

```mermaid
flowchart TB
    F1["Client Failure 1: Server crashes BEFORE receiving request (0 executions)"]
    F2["Client Failure 2: Server receives request, then crashes BEFORE executing (0 executions)"]
    F3["Client Failure 3: Server receives and executes request, then crashes BEFORE responding (1 execution)"]
    F4["Client Failure 4: Server receives, executes, and responds, but network drops reply (1 execution)"]
```

From the client's perspective, there is **no built-in way to distinguish** whether the action ran `0` times or `1` time.

---

## 2. The Billing Dilemma & Need for Delivery Contracts

Imagine an online store where the **Orders Service** calls the **Billing Service** to withdraw money from a user's bank account, and receives no response:
- **Option 1 — Resend the request:** Might withdraw money **twice** (if the first attempt actually succeeded and only the reply was lost).
- **Option 2 — Do not resend the request:** Might **never bill the user at all** and lose money (if the first request or server crashed before executing).

To eliminate this dilemma, client and server must agree **ahead of time** on a **message delivery contract**:
- **Exactly-Once Semantics (The Ideal):** Every request takes effect once and only once. In practice across independent distributed nodes, true *Exactly-Once* delivery is **extremely complex and sometimes mathematically impossible** (see the Two Generals' Problem in Section 7), so real systems choose between **At-Most-Once** and **At-Least-Once** (often simulating *Effectively-Once* via idempotency).

---

## 3. At-Most-Once Semantics

**Contract:** The client sends the request **only once** and **never retries** on timeout or failure.

- **Worst case:** The action is performed **0 times** (message lost or server crashed before execution).
- **Best case:** The action is **never performed more than once** (zero duplicates).

### Appropriate Use Cases
1. **Logging or Monitoring Metrics:** Losing an occasional debug log line or performance metric is acceptable and not worth retry overhead or duplicate noise.
2. **Promotional Emails / Marketing Notifications:** If a user misses a promotional ad, no harm is done; if they receive the same promotion multiple times due to retries, they get frustrated and unsubscribe.

---

## 4. At-Least-Once Semantics & Idempotency

**Contract:** If the client does not receive a response, it **keeps resending the request** until it gets an acknowledgment.

- **Worst case:** If the server executed the action on attempt #1 and failed only while replying, retries cause the operation to execute **multiple times**.
- **Rule:** *At-Least-Once semantics works safely **only** for **idempotent** operations.*

### What Is an Idempotent Operation?
> **Definition:** An operation that can be performed multiple times (*N* times) and produces the **exact same result and system effect** as performing it **only once**.

| Operation Type | Lecture Examples | Safe with At-Least-Once? | Why? |
| :--- | :--- | :---: | :--- |
| **Idempotent** | 1. Reading the first line of a file<br>2. Updating a user's status to `"active"`<br>3. Deleting a record by ID | **Yes** | Repeating the read, setting `"active"` again, or deleting an already-deleted ID leaves the state unchanged. |
| **Non-Idempotent** | 1. Appending a line to a file<br>2. Incrementing a metric in a database<br>3. Withdrawing money from a user's account | **No (Unsafe)** | Repeating the operation appends duplicate lines, over-counts metrics, or drains the user's bank account multiple times. |

---

## 5. Making Non-Idempotent Operations Artificially Idempotent

When an operation is **inherently non-idempotent** (like billing a customer) **and** losing the message under *At-Most-Once* is unacceptable, we must make the operation **artificially idempotent**.

### Sequence-Key Pattern (`Orders Service` → `Billing Service` → `Account DB`)
1. The **Orders Service** attaches a monotonically increasing **`sequence_key`** to each new billing request, plus an **`is_retry`** boolean (`false` on the initial request, `true` on retries).
2. The **Billing Service** stores the latest processed `sequence_key` in the **same atomic database transaction** as the account balance update (preventing race conditions).
3. On a retry (`is_retry = true`), the **Billing Service** reads the last stored `seq_key` from `Account DB` and handles two cases:

```mermaid
flowchart TD
    Req["Orders Service sends Request (sequence_key = 2, is_retry = true)"] --> Check["Billing Service reads last seq_key from Account DB"]
    Check -- "DB seq_key = 1 (Mismatch: Original failed before DB commit)" --> DoWork["Scenario 1 - Retry and Perform: Update balance + store seq_key = 2 in ONE DB transaction"]
    Check -- "DB seq_key = 2 (Match: Original already succeeded, reply was lost)" --> Skip["Scenario 2 - Retry and Ignore: Skip balance update"]
    DoWork --> Ack["Respond 200 OK to Orders Service"]
    Skip --> Ack
```

- **Initial Request (`Bill User request 1`):** `sequence_key = 1`, `is_retry = false`.
- **Scenario 1 — Retry and Perform:** Retry arrives with `sequence_key = 2, is_retry = true`, while `Account DB` still holds `seq_key = 1`. The Billing Service knows attempt #1 never completed, so it deducts the balance and updates `seq_key = 2` atomically in a single transaction, then responds.
- **Scenario 2 — Retry and Ignore:** Retry arrives with `sequence_key = 2, is_retry = true`, and `Account DB` already holds `seq_key = 2`. The original deduction already succeeded and only the HTTP response was lost—so the Billing Service skips the deduction and simply returns the acknowledgment.

> **Important Caveat:** Making some non-idempotent operations idempotent is very hard—and in some cases **impossible** (e.g., irreversible physical side effects)—forcing a broader system redesign. This added complexity is an inevitable cost of building loosely coupled, scalable distributed systems.

---

## 6. Lecture Exercise: Question 2 Walkthrough

**Question:** Choose the right delivery semantics (*At-Most-Once* vs. *At-Least-Once*) for each use case:

1. **A Product Reviews Service sending HTTP `POST` requests containing log messages for debugging purposes to a Logging Service:**
   - **Answer:** **At-Most-Once**
   - **Reasoning:** Losing an occasional debug log message is harmless, and retrying non-critical logs wastes resources and creates duplicate log noise.

2. **A Purchase Service sending HTTP `GET` requests to the Users Account Service, requesting the account balance for a particular user:**
   - **Answer:** **At-Least-Once**
   - **Reasoning:** Reading an account balance via `GET` is safe and naturally idempotent (no side effects). Retrying on timeout is completely safe and ensures the Purchase Service obtains the balance it needs.

3. **A Notification Service sending HTTP `POST` requests to an Emails Service with an advertisement about a new line of shoes:**
   - **Answer:** **At-Most-Once**
   - **Reasoning:** Missing a promotional ad causes no harm, whereas retrying and spamming the customer with duplicate shoe ads risks frustration and unsubscribes.

4. **A Notification Service sending an HTTP `POST` request to the Emails Service to notify the user about a very important change in the user's upcoming flight status:**
   - **Answer:** **At-Least-Once** *(ideally paired with an idempotency/deduplication key so the Emails Service does not send duplicate urgent alerts if only the `200 OK` response was lost)*
   - **Reasoning:** Missing a critical flight-status change causes severe user impact, so *At-Most-Once* is unacceptable. The client must retry until acknowledged (*At-Least-Once*), and the Emails Service can track a unique `notification_id` / `sequence_key` to prevent duplicate emails.

---

## 7. Extra Real-World Context

### 1. Why True "Exactly-Once" Is Often Impossible (Two Generals' Problem)
Over an unreliable network, two nodes can never achieve 100% certainty that *both* know the other received the final acknowledgment—any `ACK` itself can be dropped, requiring an infinite chain of `ACK-of-ACK`s. Therefore, distributed systems instead deliver **Effectively-Once Processing** by combining:
$$\text{At-Least-Once Delivery (Client Retries)} + \text{Idempotent Consumer (Server Deduplication)}$$

### 2. Why Monotonic `sequence_key` Only Works Per Single-Writer Stream—Use UUIDs for Multi-Client APIs
- In the lecture's `Orders Service → Billing Service` example, storing a single `last_seq_key` works cleanly if **one** Orders Service instance sends sequential keys (`1, 2, 3...`) strictly in order.
- In horizontally scaled microservices with **multiple concurrent Orders Service replicas**, two instances would generate colliding `sequence_key = 2` values or arrive out of order! Production systems solve this using:
  - **Opaque Unique Idempotency Keys (UUID v4 / ULID):** e.g., `Idempotency-Key: 9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d` stored in a `processed_requests(idempotency_key PRIMARY KEY, response_payload, created_at)` table (used by **Stripe**, **PayPal**, and **AWS**).
  - **TTL Cleanup:** Processed idempotency keys are pruned after a retention window (e.g., 24–72 hours) so the deduplication table does not grow unboundedly.

### 3. Retry Storms & Exponential Backoff + Jitter
When using *At-Least-Once* retries against an overloaded server, immediate tight-loop retries amplify traffic and trigger cascading outages (**retry storm**). Production clients pair *At-Least-Once* with:
- **Exponential Backoff + Random Jitter** (e.g., `100ms`, `200ms`, `400ms` ± random noise)
- **Max Retry Budget / Circuit Breakers** so clients stop hammering a dead downstream node.

---

## 8. Grouped Lecture Screenshots Reference

All 17 screenshots from Lecture 12 have been organized chronologically in `./screenshots/`:

1. [Rm9ePdMSNI.png](./screenshots/Rm9ePdMSNI.png) — *1. Network Failure*: Server receives, executes, and responds, but the reply breaks on the network, leaving the Client unsure (`?`).
2. [B8sjKAlgsq.png](./screenshots/B8sjKAlgsq.png) — *Server Failure Scenarios*: Client sending a `Computation Request` to a Server backed by downstream services and a database.
3. [xIZb5vsOOK.png](./screenshots/xIZb5vsOOK.png) — *Single App vs a Distributed System*: Unlike a single-machine method invocation, outcomes after sending a network request lie outside the client's control.
4. [qzMXRydfT2.png](./screenshots/qzMXRydfT2.png) — *Server Failure Scenarios*: Four indistinguishable failures (`Client Failure 4` through `Client Failure 1`) spanning crash before receiving, crash before executing, crash after executing, and lost response.
5. [btuRflJaJf.png](./screenshots/btuRflJaJf.png) — *What Should we do?*: Billing Service dilemma—resend and risk double-billing vs. do not resend and risk losing revenue.
6. [Ltl3Tb8Ywc.png](./screenshots/Ltl3Tb8Ywc.png) — *What Should we do?*: Need to agree on delivery semantics ahead of time; *Exactly Once* is ideal yet hard or impossible.
7. [Qy5KSQeHxq.png](./screenshots/Qy5KSQeHxq.png) — *At Most Once - Use Cases*: Logging/monitoring metrics and promotional emails/notifications where duplicate annoyance outweighs occasional loss.
8. [0FGgpblqEO.png](./screenshots/0FGgpblqEO.png) — *At Least Once Semantics*: Client resends on missing response, causing multiple executions if the reply failed—safe only for *idempotent* operations.
9. [8mvK4Q9FQP.png](./screenshots/8mvK4Q9FQP.png) — *Idempotent Operation definition*: Operation executable multiple times with the same result/effect as executing once.
10. [XnSqwKdWGB.png](./screenshots/XnSqwKdWGB.png) — *Idempotent vs non-idempotent Examples*: Safe *At Least Once* examples (`Read first line`, `Update user status to "active"`, `Delete record by ID`).
11. [kMQXEUN9nN.png](./screenshots/kMQXEUN9nN.png) — *Idempotent vs non-idempotent Examples*: Unsafe *At Least Once* examples (`Appending a line`, `Incrementing a metric`, `Withdrawing money`).
12. [cOI7AWxuHB.png](./screenshots/cOI7AWxuHB.png) — *Idempotent vs non-idempotent Examples*: Emphasizes adverse and undesired system effects when non-idempotent operations run multiple times.
13. [00UkIdtaq9.png](./screenshots/00UkIdtaq9.png) — *User Purchase Transaction*: `Orders Service` sending `Bill User request 1` (`sequence_key: 1`, `is_retry: false`) to `Billing Service` / `Account DB`.
14. [IDUKHkbBzA.png](./screenshots/IDUKHkbBzA.png) — *Scenario 1 - Retry and Perform*: `Retry request 2` (`sequence_key: 2`, `is_retry: true`) finds `seq_key = 1` in `Account DB`, so Billing Service executes the deduction and updates `seq_key = 2`.
15. [rGHn9vrVmv.png](./screenshots/rGHn9vrVmv.png) — *Scenario 2 - Retry and Ignore*: `Retry request 2` (`sequence_key: 2`, `is_retry: true`) finds `seq_key = 2` already in `Account DB`, confirming the original operation succeeded and skipping re-execution.
16. [nNcHi7gpaa.png](./screenshots/nNcHi7gpaa.png) — *Note on non-idempotent operations*: Making some operations idempotent is hard or impossible—an unavoidable trade-off of scalable, loosely coupled distributed systems.
17. [k3DK44OMzd.png](./screenshots/k3DK44OMzd.png) — *Summary*: Recap of failure scenarios, *At Most Once*, *At Least Once*, idempotency, and augmenting non-idempotent operations with sequence keys.
