# 02 — Short and long polling

Run `java TrackingServer.java` on port 8082. In another terminal run the following experiments separately:

```bash
java PollingClient.java short 500
java PollingClient.java short 2000
java PollingClient.java short 5000
java PollingClient.java long
```

The client prints the measured request count, wasted requests, notice latency and missed steps. Long polling uses a condition and virtual threads, returning 204 on timeout. Results vary with simulated kitchen timing. See `../ANSWERS.md`.

## Driver / verification

Keep the server(s) running in separate terminal(s), then open another terminal in this folder:

```bash
java Check.java
```

This is the instructor's original `Check.java`, restored unchanged. Run `PollingClient.java` separately for the short/long polling experiment. 

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
