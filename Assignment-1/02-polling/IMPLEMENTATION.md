# Polling — Tracking server and client — Implementation explained

## Purpose and file roles

`TrackingServer.java` holds a simulated kitchen and short/long-poll HTTP endpoints. `PollingClient.java` is the runnable client/experiment driver for both polling modes. `Check.java` is the **original instructor driver** for the server's long-poll behavior.

```mermaid
sequenceDiagram
    participant C as PollingClient
    participant S as TrackingServer
    participant K as Kitchen
    C->>S: GET status?sinceVersion=1
    Note over S: awaitNanos releases lock
    K->>S: advance version to 2; signalAll
    S-->>C: 200 latest snapshot v2
    C->>S: GET status?sinceVersion=2
    S-->>C: 204 if timeout without change
```

## Implementation walkthrough

| Method | What it does | Why |
|---|---|---|
| `TrackedOrder` | Stores lifecycle index, version, changedAt, `ReentrantLock` and `Condition`. | Per-order synchronization avoids a global contention point; version distinguishes updates without clock equality assumptions. |
| `advance` | Locks, updates fields, calls `signalAll`, unlocks. | All waiting clients need the same news. `signal` wakes only one. |
| `snapshot` | Builds a status/version/time object while locked. | A snapshot must not combine fields from different transitions. |
| `scheduleNextStep` | Schedules a randomized kitchen delay, then schedules the next state. | Demonstrates asynchronous background work rather than blocking an HTTP request. |
| `shortPoll` | Immediately copies current state, then sends 200. | Straightforward, compatible polling is useful when freshness is not critical. |
| `longPoll` | Parses cursor and timeout; waits on `changed.awaitNanos` while no newer version exists; sends 200 or 204. | The condition releases the lock while waiting, allowing kitchen progress. A while-loop handles spurious wakes, a remaining-time budget avoids indefinite waits, and the response occurs outside the lock. |
| `PollingClient.shortPoll` | Calls GET, compares versions, sleeps, stops at DELIVERED. | Illustrates latency vs unnecessary traffic. |
| `PollingClient.longPoll` | Sends the last version, immediately repeats after 200/204, stops at DELIVERED. | No sleep is necessary; the server already waits. |
| `onUpdate` | Computes version gaps and `now - changedAt`, accumulates scorecard. | Makes missed transitions and detection delay observable rather than theoretical. |

The server defaults to 25 seconds and caps waits at 30 seconds. Virtual threads make blocking waits cheaper; they do not remove socket, memory or connection limits. A client cursor is more scalable than a per-client server-side history of what each client has seen.

## Experiment

Run all four client commands in the README. Record actual measurements, not invented scores. One million customers polling every two seconds generate 500,000 requests/s, excluding retries. Approximate average detection delay from polling alone is interval/2 if updates are uniformly distributed. Long polling may still miss intermediate states because the server stores only the latest snapshot; SSE adds replayable history in Exercise 03.

Practice by temporarily replacing `signalAll` with `signal`, then observe the original checker; restore the correct implementation afterward. The original server checker has 7 cases; run the polling client separately to study both client algorithms.
