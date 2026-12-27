# AISafe Flight Management System — Failure Experiments with Sagas in Progress

WP3, [issue #62](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/62). Two experiments on the Kubernetes deployment: one participant of the SFO Saga fails (experiment 1) and RabbitMQ restarts with at least 10 Sagas in progress (experiment 2, group variant **F1**). The integration tests of the same mechanisms are in [sfo-resilience-validation.md](sfo-resilience-validation.md), and the results feed the [quality evaluation](quality-evaluation-iso25010.md).

---

## 1. Summary

15 runs on 27/12/2026 (times in UTC). **Every accepted Saga reached a final state, with no duplicated flight, slot or aircraft booking.** Two problems of the system showed up: slots that stay booked after a long broker outage, and requests lost when the gateway scales down (section 6).

| Fault | Runs | Sagas | Back to normal | All checks passed |
| :--- | :---: | :--- | :--- | :--- |
| 1a. One `aircraft-service` pod killed | 5 | 440 of 440 `COMPLETED` | second pod Ready after 21 to 27 s; the other pod kept answering | 4 of 5 |
| 1b. All `aircraft-service` pods stopped for 40 s | 4 | 211 of 211 `COMPLETED` | every request answered again 87 s after the fault | 2 of 4 (the 2 failures come from the first version of the script) |
| 2a. RabbitMQ `rollout restart` | 2 | 90 of 90 `COMPLETED` | last Saga after 40 and 41 s | 2 of 2 |
| 2b. RabbitMQ pod killed | 2 | 90 of 90 `COMPLETED` | last Saga after 39 and 41 s | 2 of 2 |
| 2c. RabbitMQ stopped for 100 s | 2 | 44 `COMPLETED`, 46 `REJECTED` of 90 | last Saga after 141 and 142 s | 1 of 2 |

## 2. How to run

The cluster must be running ([deployment guide](../deploy/docs/deployment.md)). The scripts create aircraft and flights in the databases; [`reset-data.sh`](../deploy/helm/sidis/tests/reset-data.sh) restores the initial data.

```bash
cd deploy/helm/sidis/tests
./test-failure-participant.sh one      # 1a
./test-failure-participant.sh all      # 1b
./test-failure-rabbitmq.sh restart     # 2a
./test-failure-rabbitmq.sh kill        # 2b
./test-failure-rabbitmq.sh outage      # 2c
./run-all.sh --failures                # smoke tests, then 1a and 2a
```

Each run waits for the steady state, injects the fault, follows the Sagas in the database until all of them end, and prints `OK` or `FALHA` per check. The exit code is not zero when a check fails. The log goes to `target/failure-experiments/` (`OUT_DIR`).

**What is checked in every run:**

* Every accepted Saga (`202`) is `COMPLETED` or `REJECTED`, and its flight is `SCHEDULED` or `REJECTED` accordingly.
* One flight per Saga; no duplicated slot or aircraft booking; a `COMPLETED` Saga has both, a `REJECTED` one has none.
* The 8 Saga queues are durable and the 11 dead-letter queues are empty.
* Experiment 1: requests fail and recover within the limits of section 4. Experiment 2: at least 10 Sagas were in progress, and the Prometheus Saga counters match the requests sent.

## 3. Environment

* k3d on one machine, Helm chart with the full environment: 2 replicas of `aircraft-service`, `flight-service` with its canary, one RabbitMQ pod.
* **One local change to the chart:** the RabbitMQ readiness probe has `--address 127.0.0.1`. Without it RabbitMQ never becomes Ready ([known limitation](observability-metrics-and-alerts.md#8-known-limitations-and-pending-work)).
* Values of group 6 in use: 2 attempts, circuit breaker at 45 % over 16 calls, timeout of 900 ms ([how they are calculated](sfo-resilience-validation.md#group-6-parameters)).
* Saga recovery: a step without a reply for 30 s is sent again; after 5 attempts the Saga is rejected.

**Steady state (both experiments):** the circuit breakers of `flight-service` are closed. In experiment 1 there is also traffic (5 `GET` per second on an aircraft and 1 flight request per second) and no request fails before the fault. Then 40 flight requests are sent together, so that the fault catches Sagas in the middle.

## 4. Experiment 1: a participant fails

### 4.1. One of the two instances (`one`)

| | |
| :--- | :--- |
| **Hypothesis** | The other instance answers. No Saga is lost and at most 1 % of the requests fail. |
| **Fault** | `kubectl delete pod <aircraft-service pod> --grace-period=0 --force` |

| Fault at | In progress | Sagas | Failed requests | Pod Ready after | Log |
| :--- | :---: | :--- | :--- | :--- | :--- |
| 21:21:45 | 6 | 91 `COMPLETED` | 0 of 345 | 26.8 s | [log](observability/failures/runs/participant-one-20261227T212052Z.txt) |
| 21:31:21 | 10 | 85 `COMPLETED` | 0 of 309 | 21.1 s | [log](observability/failures/runs/participant-one-20261227T213028Z.txt) |
| 21:41:22 | 15 | 84 `COMPLETED` | 0 of 305 | 20.7 s | [log](observability/failures/runs/participant-one-20261227T214049Z.txt) |
| 21:45:13 | 11 | 90 `COMPLETED` | **5 of 340 (1.5 %)** | 26.6 s | [log](observability/failures/runs/participant-one-20261227T214441Z.txt) |
| 21:48:25 | 8 | 90 `COMPLETED` | 0 of 341 | 26.4 s | [log](observability/failures/runs/participant-one-20261227T214812Z.txt) |

**Observed:** the hypothesis held in 4 of 5 runs. The Sagas did not notice the fault: the median duration was 0.12 to 0.33 s in the last three runs. A command that the dying pod had already received went back to the queue, and the other pod handled it. Saga `1179ef8d-d4c7-4f69-a562-ce7b64470926`, trace `ac3bbdcd4b0fbeb1b5a099cf5dab0979`:

```
21:41:22.231Z flight-service    command sent RESERVE_AIRCRAFT
21:41:22.349Z aircraft-service  Rejecting received message(s) because the listener container has been stopped
21:41:22.946Z flight-service    AIRCRAFT_RESERVED -> COMPLETED
```

**The run that failed the 1 % check was not caused by the injected fault.** At 21:45:19, 5 s after it, the autoscaler removed two gateway pods (4 to 2 replicas). In the next second Traefik logged exactly [5 `connection refused` errors](observability/failures/runs/participant-one-20261227T214441Z-traefik.txt) to those two pods. The 5 requests never reached `aircraft-service`. See section 6.

### 4.2. All instances (`all`)

| | |
| :--- | :--- |
| **Hypothesis** | Accepted Sagas wait for the service and then finish. New requests are refused quickly by the retry limit and the circuit breaker. Every request is answered again at most 120 s after the pods are Ready. |
| **Fault** | `kubectl scale deploy/aircraft-service --replicas=0`, back to 2 replicas after 40 s |

| Fault at | In progress | Sagas | Pods Ready after | All requests answered after | Retries exhausted | Cut by the breaker | Log |
| :--- | :---: | :--- | :--- | :--- | :---: | :---: | :--- |
| 21:19:03 | 11 | 49 `COMPLETED` | 61.8 s | not measured | 59 | 17 | [log](observability/failures/runs/participant-all-20261227T211851Z.txt) |
| 21:28:35 | 9 | 49 `COMPLETED` | 66.7 s | not measured | 59 | 22 | [log](observability/failures/runs/participant-all-20261227T212823Z.txt) |
| 21:38:46 | 6 | 59 `COMPLETED` | 66.8 s | **87.4 s** | 62 | 18 | [log](observability/failures/runs/participant-all-20261227T213834Z.txt) |
| 21:42:41 | 11 | 54 `COMPLETED` | 61.2 s | **86.5 s** | 60 | 23 | [log](observability/failures/runs/participant-all-20261227T214228Z.txt) |

The first two runs failed a check of the first version of the script, which stopped the traffic 15 s after the pods were Ready. The system was still answering `503` then, so the script now measures the time until every request is answered.

**Observed:** the hypothesis held for the Sagas. For the requests:

* **Flight requests** were refused with `503` and started no Saga. The median answer took about 1 s: one call, one retry, then the fallback.
* **Reads through the gateway** got `500` or `503`. Between 21 and 60 per run got no answer in the 15 s limit of the test client, because the gateway has no timeout of its own.
* **After the pods were Ready**, the system still answered `503` for 20.6 and 25.3 s. The likely causes are the Eureka cache of the gateway and the open circuit breakers.

Saga `7161e799-140f-4409-ae40-f2f40d5c4f89`, trace `346be11b5e9d5bc5d470df613a304e3b`, waited 63 s for the aircraft and finished 1.8 s after the pods were Ready. The second reply, caused by the resend, was ignored:

```
21:42:41.629Z flight-service    command sent RESERVE_AIRCRAFT
21:42:41.865Z aircraft-service  Rejecting received message(s) because the listener container has been stopped
21:43:16.290Z flight-service    resending command of state AWAITING_AIRCRAFT (attempt 2)
21:43:44.471Z flight-service    AIRCRAFT_RESERVED -> COMPLETED
21:43:45.661Z flight-service    SFO reply ignored (duplicate, invalid or stale)
```

![Jaeger: the Saga waited about a minute for aircraft-service](observability/failures/exp1-all-jaeger-saga.png)

The circuit breakers of the 5 `flight-service` pods opened, tried again (half-open) and were all closed at 21:45:00:

![Grafana: circuit breaker states during the fourth run](observability/failures/exp1-all-grafana-circuit-breaker.png)

The Sagas dashboard shows no compensation in the fourth run. The compensations on the left of the graphs belong to an earlier experiment:

![Grafana: Sagas during the fourth run](observability/failures/exp1-all-grafana-sagas.png)

## 5. Experiment 2 (F1): RabbitMQ restarts with at least 10 Sagas in progress

| | |
| :--- | :--- |
| **Hypothesis** | Flight requests are still accepted while the broker is down. Every Saga ends `SCHEDULED` or compensated, without duplicates and without bookings left behind. |
| **Fault** | `restart`: `kubectl rollout restart deploy/rabbitmq`. `kill`: `kubectl delete pod --grace-period=0 --force`. `outage`: 0 replicas for 100 s, longer than the Sagas wait. |
| **Load** | 40 flight requests sent together, with the fault as soon as 10 are accepted, and 5 more while the broker is down |

| Mode | Fault at | In progress | `COMPLETED` | `REJECTED` | Broker Ready after | Last Saga after | Log |
| :--- | :--- | :---: | :---: | :---: | :--- | :--- | :--- |
| `restart` | 21:23:04 | 41 | 45 | 0 | 19.7 s | 39.6 s | [log](observability/failures/runs/rabbitmq-restart-20261227T212258Z.txt) |
| `restart` | 21:32:33 | 41 | 45 | 0 | 19.2 s | 40.8 s | [log](observability/failures/runs/rabbitmq-restart-20261227T213229Z.txt) |
| `kill` | 21:24:18 | 38 | 45 | 0 | 13.1 s | 39.0 s | [log](observability/failures/runs/rabbitmq-kill-20261227T212414Z.txt) |
| `kill` | 21:33:47 | 34 | 45 | 0 | 12.8 s | 41.4 s | [log](observability/failures/runs/rabbitmq-kill-20261227T213343Z.txt) |
| `outage` | 21:25:32 | 42 | 17 | 28 | 113.9 s | 141.3 s | [log](observability/failures/runs/rabbitmq-outage-20261227T212528Z.txt) |
| `outage` | 21:35:08 | 38 | 27 | 18 | 112.8 s | 141.6 s | [log](observability/failures/runs/rabbitmq-outage-20261227T213504Z.txt) |

### 5.1. Restart and kill

**The hypothesis held in the 4 runs.** All 45 requests of each run got `202`, also with the broker down. No compensation was needed.

The Sagas recover because `flight-service` keeps their state in PostgreSQL and sends the command again after 30 s. That wait, and not the broker, sets the recovery time of about 40 s. Saga `101f3e8d-e12f-43da-83b8-f3b1dee61c84`:

```
21:32:33.465Z  trace cbaa794bb06a085d67eb758c7ff49ca3  command not sent VALIDATE_ROUTE: Connection refused
21:33:07.253Z                                          resending command of state AWAITING_ROUTE_VALIDATION (attempt 2)
21:33:07.306Z  trace 7318e3b8b9b0b952ebda40f65e75f505  ROUTE_VALIDATED -> AWAITING_SLOT
21:33:07.900Z  trace 7318e3b8b9b0b952ebda40f65e75f505  AIRCRAFT_RESERVED -> COMPLETED
```

The resend starts a new trace, so the Saga is split in two traces. To see all of it, search for its `sagaId` in Loki.

![Jaeger: the request was accepted, but no command reached the broker](observability/failures/exp2-restart-jaeger-command-not-sent.png)

![Jaeger: the same Saga resumes after the resend and finishes](observability/failures/exp2-restart-jaeger-resumed.png)

The dashboard for the second `restart` and `kill` runs shows no compensation. Its totals (98) are Prometheus estimates; the real number is 90:

![Grafana: Sagas during restart and kill](observability/failures/exp2-restart-kill-grafana-sagas.png)

### 5.2. Outage longer than the Sagas wait

**The hypothesis held in the first run and failed in the second.** In both, all Sagas ended and there were no duplicates. The rejections have the reasons `TIMEOUT_ROUTE_VALIDATION` (24 and 13) and `TIMEOUT_SLOT_RESERVATION` (4 and 5).

In the second run, **3 rejected Sagas left their slot booked**. Saga `b2a90518-0414-4c56-ba50-8211349c45d3` shows why: it gave up while the broker was still down, so the command that releases the slot was lost, and nothing sends it again.

```
21:35:08.375Z  command sent RESERVE_SLOT
21:36:13.856Z  resending command of state AWAITING_SLOT (attempt 6)
21:36:44.346Z  saga rejected, reason=TIMEOUT_SLOT_RESERVATION
21:36:44.350Z  command not sent RELEASE_SLOT: Connection refused
```

The other two are `e1182d23-47ed-40c7-bdaa-3d78c7aef592` and `e2ccc98c-05a8-4640-9cf3-2644622368e2`. Because it depends on timing, this check can pass in one run and fail in the next.

![Grafana: the compensation rate goes above the 5 % alert threshold](observability/failures/exp2-outage-grafana-sagas.png)

## 6. Problems found

None of them is fixed yet.

| Problem | Effect measured | Possible fix |
| :--- | :--- | :--- |
| A Saga that gives up sends the slot release only once | 3 slots booked for rejected flights in one of the two long outages | Move to `COMPENSATING_SLOT`, which is already resent until it gets a reply |
| Every `flight-service` replica resends the same Saga, so the 5 attempts run out early | Saga `b2a90518…` used attempts 2 to 6 in 26 s; 28 and 18 of 45 Sagas rejected in a 100 s outage | Let one replica handle each Saga (for example `FOR UPDATE SKIP LOCKED`) |
| The gateway closes its port at once when it is scaled down, while Traefik still sends it requests | 5 requests lost when going from 4 to 2 replicas | A `preStop` wait of a few seconds in the gateway pods |
| The gateway has no timeout | 21 to 60 reads per run without an answer in 15 s while the whole service was down | Set the connect and response timeouts of the gateway HTTP client |
| `503` after the service is back | 21 and 25 s after the pods were Ready | Shorter Eureka intervals, or accept it as a limitation |

## 7. Limits of these results

* **One machine, one RabbitMQ pod.** A broker cluster and the failure of a whole PC were not tested.
* **The RabbitMQ pod has no persistent volume.** Queues are durable, but a new pod starts empty. The Sagas recovered because of the resend, not because the broker kept the messages.
* **Only `aircraft-service` was stopped** as the participant. The script also accepts `airport-service` and `route-service` in mode `one` (`PARTICIPANT`), but those runs were not made.
* **The 900 ms timeout** was not isolated here: the calls to a stopped service fail in other ways too. It is covered by `RestTimeoutTest`.
