# AI-Driven Adaptive API Rate Limiter Using EWMA Traffic Trend Analysis and Isolation Forest Anomaly Detection

**Pragya Dwivedi, Prachi Verma, Yashika Parihar, Dr. Amit Singhal**  
*Department of Computer Science and Engineering, Raj Kumar Goel Institute of Technology, Ghaziabad, Uttar Pradesh, India*  
`{pragyadwivedi415, prachiverma0044, yashikaparihar002, amit1408}@gmail.com`

---

## Abstract

Static API rate limits force operators into a rigid compromise: tight thresholds drop legitimate traffic during busy periods, whereas generous thresholds let abusive or malfunctioning clients overload backend services. This paper presents an adaptive gateway rate limiter that moves traffic analysis off the critical request path. A Spring Cloud Gateway filter enforces per-client limits stored in Redis, while an asynchronous background loop tracks an exponentially weighted moving average (EWMA) of request rates and queries a Python FastAPI service running an Isolation Forest model. Rather than assuming adaptation is unconditionally beneficial, we test the system across 20 repeated synthetic runs per scenario (seed 2026, 2 s windows, initial limit 5 req/window) against an identical static baseline. In error-heavy traffic, the adaptive limiter detects anomalies within 1.89 s on average (0.85 recall, 0.57 precision, 0.68 F1), cuts anomalous request admissions from 83.9% (static) to 36.9%, and lowers p95 latency from 145.81 ms to 99.64 ms. However, false positives from the unsupervised detector (21.2% overall false-positive rate) trigger unnecessary tightening during normal operation (14.8% vs. 0.0% legitimate rejection) and legitimate bursts (63.4% vs. 44.9%). These measurements quantify both the protective value of asynchronous anomaly-driven throttling and the necessity of multi-window confirmation or error corroboration before reducing limits.

**Index Terms**—Adaptive rate limiting, API gateway, EWMA, Isolation Forest, HTTP 429, Redis, anomaly detection.

---

## I. Introduction

Modern web services depend on API gateways to shield downstream microservices from sudden load, misconfigured clients, and deliberate abuse. The standard first line of defense is a fixed per-client rate limit enforced over a short window, returning HTTP 429 (Too Many Requests) once the quota is exhausted [1]. While simple and predictable, a single static threshold cannot distinguish between healthy demand growth, a brief retry storm, and a sustained flood of failing requests. Setting the quota conservatively hurts real users during normal peaks; setting it high leaves the backend exposed until traffic crosses the ceiling.

Adding machine learning directly into the request path introduces its own problem: per-request model inference adds latency and creates a new failure point on every API call. A practical gateway design therefore needs to decouple fast enforcement from slower behavioral analysis.

In this work, we implement and evaluate a two-path adaptive rate limiter built on Java 17, Spring Cloud Gateway, Redis, and a Python FastAPI Isolation Forest service. Every incoming request only performs a constant-time Redis counter check. Meanwhile, a scheduled background loop aggregates completed windows, updates an EWMA baseline of each client's request rate, scores a four-feature window vector with Isolation Forest, and adjusts the Redis limit within configured safety bounds.

Instead of presenting only an architectural prototype or claiming universal superiority over fixed limits, we evaluate both configurations under identical deterministic traffic traces across four scenarios—`normal`, `legitimate_burst`, `error_heavy`, and `recovery`—with 20 repetitions each. Our main contributions are:
* An asynchronous gateway architecture that keeps ML scoring and EWMA state updates completely off the request-forwarding path while persisting bounded per-client limits in Redis.
* A bounded, proportional limit-adjustment engine with gradual recovery, preventing a single outlier window from collapsing a client's quota to zero.
* A 20-repetition empirical comparison against a static baseline showing the exact trade-off between blocking error-heavy anomalies and falsely rejecting legitimate requests.

---

## II. Related Work

Existing work in API throttling generally follows one of three directions: static architectural patterns, client-side or reinforcement-learning adaptation, or standalone anomaly detection.

Serbout *et al.* [2] catalog common API rate-limiting patterns in practice, while El Malki and Zdun [3] combine fixed rate limits with load balancing and request bundling in microservices. Arman *et al.* [4] propose an analytical toolbox for computing API throttling limits, and Manoharan [5] surveys classic token-bucket, leaky-bucket, and sliding-window schemes for SaaS DDoS mitigation alongside threshold-tuning heuristics. On the adaptive side, Farkiani *et al.* [7] push adaptation to clients via retry pacing without altering server limits, whereas Khan [6] and Lyu *et al.* [8] use cloud-hosted or deep reinforcement learning (DQN–A3C) controllers. Reward-based RL controllers can learn rich policies, but they require extensive training infrastructure and reward shaping compared to lightweight unsupervised detectors.

For traffic monitoring and anomaly scoring, Lucas and Saccucci [9] established the effectiveness of EWMA control charts for detecting small shifts with minimal state—one smoothed scalar per tracked series. Isolation Forest [10], [11] isolates outliers via random feature splits without needing labelled attack datasets, and Hariri *et al.* [12] extend it to reduce axis-parallel split bias. Recent network intrusion studies pair Isolation Forest with clustering or ensemble voting [14]–[16]. However, as Axelsson [17] and Sommer and Paxson [18] point out, even modest false-positive rates severely degrade operational utility when attacks are rare or when alarms trigger automated blocking. Few gateway studies couple an unsupervised detector directly to a bounded rate limiter and report both anomaly containment and collateral legitimate rejections on identical replayed traces.

---

## III. System Architecture

The system separates request enforcement from traffic analysis across two independent execution loops (Fig. 1).

```
[API Client] ---> [Spring Cloud Gateway Filter] ---> [Protected Backend API]
                         |            ^
           check/inc     |            | read current limit
                         v            |
                   [Redis: Counters & Limits]
                                      ^
                                      | write updated limit L_{t+1}
[Window Scheduler] -> [EWMA + Features] -> [FastAPI Isolation Forest] -> [Decision Engine & Advisor]
```
*Fig. 1. Two-path architecture: per-request Redis enforcement (top) and asynchronous window-level scoring and limit adaptation (bottom).*

### A. Request Path (Synchronous Enforcement)
When a request arrives, the gateway filter extracts the client identifier, reads the active limit $L_t$ and window counter from Redis, and compares them. If the counter is below $L_t$, the filter increments it, forwards the request to the backend, and records latency and status outcome metrics. Otherwise, it rejects the request immediately with HTTP 429. Because neither EWMA calculation nor ML inference runs on this path, request latency depends only on local Redis and backend response times.

### B. Background Analysis Loop (Asynchronous Adaptation)
A scheduled background task processes completed observation windows:
1. **Metrics aggregation:** Collects window request count $n_t$, error count $E_t$, and elapsed interval $\Delta$.
2. **EWMA baseline update:** Updates the client's smoothed request-rate baseline $S_t$.
3. **Feature mapping & scoring:** Sends the four-feature window summary to the Python FastAPI service (`scikit-learn` Isolation Forest), receiving an anomaly flag and score.
4. **Decision & update:** Passes the traffic assessment and anomaly assessment through `AdaptiveDecisionEngine` and `AdaptiveLimitAdvisor`, which compute $L_{t+1}$ and store it in Redis for subsequent windows.

### C. Implementation Stack
Table I summarizes the components used in our implementation. Module-level correctness and integration behavior between the Java gateway, Redis state store, Python scoring API, and evaluation harness are verified by automated unit and integration test suites prior to running benchmarks.

| Layer | Technology | Role |
|---|---|---|
| API Gateway | Java 17, Spring Boot, Spring Cloud Gateway | Client identification, Redis limit check, HTTP 429 enforcement |
| Shared State | Redis (Redisson client) | Per-client request counters, active limits, status snapshots |
| Feature & Control Logic | Java (`EwmaCalculator`, `AdaptiveDecisionEngine`) | Window aggregation, EWMA trend, bounded limit rules |
| Anomaly Scoring | Python, FastAPI, `scikit-learn` | Unsupervised Isolation Forest scoring over HTTP/JSON |
| Persistence & UI | MySQL, React | Decision audit logs and read-only monitoring dashboard |

*Table I. Implementation technology stack.*

---

## IV. Traffic Modeling and Adaptation Logic

### A. Window Features and EWMA Trend
For each observation window $t$ of duration $\Delta$ seconds with $n_t$ requests and $E_t$ error responses, the gateway computes:

$$r_t = \frac{n_t}{\Delta}, \qquad e_t = \begin{cases} \frac{E_t}{n_t}, & n_t > 0 \\ 0, & n_t = 0 \end{cases}$$

The smoothed baseline rate $S_t$ is updated via EWMA [9] with smoothing factor $\alpha \in (0, 1]$ (default $\alpha = 0.3$, initialized at $S_0 = r_0$):

$$S_t = \alpha r_t + (1 - \alpha) S_{t-1}$$

A small $\alpha$ preserves long-term rate history so brief spikes stand out against $S_{t-1}$, while sustained growth gradually raises the baseline. The gateway maps each window into four features sent to the scoring service: `request_rate` ($r_t$), `error_rate` ($e_t$), `burst_ratio` ($r_t / S_{t-1}$, clamped to $10.0$ when $S_{t-1} \approx 0$ and $r_t > 0$), and `request_count` ($n_t$).

### B. Isolation Forest Scoring
The Python service trains an unsupervised `IsolationForest` (`n_estimators = 200`, `contamination = 0.05`, `random_state = 42`) on $2{,}000$ synthetic normal-profile samples centered around healthy traffic with low Beta-distributed error rates and 25% quiet/idle windows so low-traffic periods are not misclassified as anomalies. Isolation Forest assigns higher anomaly scores to points with shorter average path lengths across random split trees [10], flagging a window when it falls on the anomalous side of the learned boundary.

### C. Bounded Decision Engine
To avoid abrupt quota collapse from single-window noise, `AdaptiveDecisionEngine` clamps every limit within $[L_{\min}, L_{\max}]$ and restricts each decrease proportionally:

$$\text{step}_t = \max\Bigl(1,\; \min\bigl(\text{decreaseStep},\; \lfloor L_t \cdot f_{\text{dec}} \rfloor\bigr)\Bigr), \qquad L_{t+1} = \max\bigl(L_{\min},\; L_t - \text{step}_t\bigr)$$

where $f_{\text{dec}} = 0.2$ and $\text{decreaseStep} = 10$ in our benchmark configuration. Decreases trigger on confirmed ML anomalies, high error rates ($e_t \ge 0.1$), or sudden rate spikes ($r_t / S_{t-1} \ge 1.5$). Conversely, sustained non-anomalous growth ($r_t / S_{t-1} \ge 1.2$) increases the limit by $\text{increaseStep} = 5$ up to $L_{\max}$, and consecutive normal windows (`recoveryWindows = 2`) when $L_t < L_0$ gradually restore the quota by $\text{recoveryStep} = 1$ back toward $L_0$. If the ML service is unreachable, the engine holds the current limit unless high error rates independently warrant tightening.

---

## V. Experimental Setup and Results

### A. Evaluation Protocol and Scenarios
We evaluated the static and adaptive configurations side by side on identical deterministic open-loop request traces (`seed = 2026`, `20` repetitions per scenario) using an automated Python runner. Both configurations enforce limits over `2 s` windows with `2 s` monitoring intervals and `1 s` adaptive evaluation intervals. Table II lists the exact runtime parameters.

| Parameter | Static Baseline | Adaptive Limiter |
|---|---|---|
| Window & observation interval ($\Delta$) | 2 s | 2 s (1 s eval interval, 0 s cooldown) |
| Initial / static limit ($L_0$) | 5 req/window | 5 req/window |
| Bounds $[L_{\min}, L_{\max}]$ | Fixed (5) | $[1, 50]$ |
| Decrease / increase / recovery steps | — | $f_{\text{dec}}=0.2$, dec 10, inc 5, rec 1 (2 windows) |
| Thresholds (error / spike / growth) | — | $0.1$ / $1.5$ / $1.2$ |
| Isolation Forest model | Disabled | 200 trees, contamination 0.05, 2,000 train samples |

*Table II. Experimental configuration used across all 20-repetition runs.*

Four synthetic scenarios test distinct traffic behaviors:
1. **`normal`:** Steady legitimate requests (20 requests per run).
2. **`legitimate_burst`:** Baseline traffic followed by a high-rate legitimate spike and normal tail (48 requests per run).
3. **`error_heavy`:** Baseline legitimate traffic, an error-heavy anomalous phase targeting a failing endpoint, and a recovery tail (34 requests per run; 320 legitimate and 360 anomalous requests across 20 runs).
4. **`recovery`:** An initial error-heavy anomalous phase followed by an extended normal recovery period (42 requests per run; 480 legitimate and 360 anomalous requests across 20 runs).

We measure **legitimate rejection rate** ($RR_{\text{leg}} = N_{\text{rej,leg}} / N_{\text{leg}} \times 100\%$), **anomalous admission rate** ($AR_{\text{anom}} = N_{\text{adm,anom}} / N_{\text{anom}} \times 100\%$), **p95 request latency**, **detection precision/recall/F1**, and **detection and adaptation delays**, reporting means with two-sided 95% Student's $t$ confidence intervals across the 20 repetitions.

### B. Quantitative Results
Table III summarizes the outcomes across all four scenarios.

| Scenario ($n=20$) | Config | Legit Rej. Rate (95% CI) | Total Rej. / Total Req. | p95 Latency (ms) | Prec. / Rec. / F1 | Det. / Adapt. Delay (s) |
|---|---|---:|---:|---:|---:|---:|
| `normal` | Static | 0.0% ± 0.0% | 0 / 400 | 78.25 ± 28.87 | — | — |
| `normal` | Adaptive | 14.8% ± 2.5% | 59 / 400 | 81.84 ± 26.72 | 0.00 / — / — (26 FP) | — / — |
| `legitimate_burst` | Static | 44.9% ± 0.6% | 431 / 960 | 111.90 ± 51.13 | — | — |
| `legitimate_burst` | Adaptive | 63.4% ± 1.8% | 609 / 960 | 101.42 ± 49.99 | 0.00 / — / — (34 FP) | — / 1.27 ± 0.37 |
| `error_heavy` | Static | 1.6% ± 3.3% | 63 / 680 | 145.81 ± 51.30 | — | — |
| `error_heavy` | Adaptive | 38.8% ± 2.2% | 351 / 680 | 99.64 ± 26.49 | 0.57 / 0.85 / 0.68 | 1.89 ± 0.47 / 0.90 ± 0.31 |
| `recovery` | Static | 0.0% ± 0.0% | 60 / 840 | 128.33 ± 50.09 | — | — |
| `recovery` | Adaptive | 23.8% ± 8.9% | 243 / 840 | 124.07 ± 59.79 | 0.72 / 0.81 / 0.76 | 1.96 ± 0.32 / 4.16 ± 0.95 |

*Table III. Static vs. adaptive evaluation metrics across 20 repetitions per scenario (seed 2026).*

Three clear patterns emerge from the measurements:
1. **Strong anomalous traffic containment in `error_heavy`:** Because the static limiter cannot inspect error rates, it rejected only 58 of the 360 anomalous requests across the 20 runs—admitting **83.9%** of anomalous traffic ($302/360$). The adaptive limiter detected the anomalous phase in `1.89 s` (recall `0.85`, F1 `0.68`) and rejected 227 of 360 anomalous requests, cutting anomalous admissions to **36.9%** ($133/360$) while reducing p95 latency from `145.81 ms` to `99.64 ms`.
2. **Collateral legitimate rejections from false positives:** Across all 80 adaptive runs (671 window evaluations), Isolation Forest achieved `0.83` recall and `0.46` precision (`0.59` F1), but produced `117` false positives (`21.2%` overall false-positive rate), including `26` in `normal` and `34` in `legitimate_burst`. Because each flagged window tightened the quota under single-window sensitivity, legitimate rejection rose from `0.0%` to `14.8%` in `normal`, from `44.9%` to `63.4%` in `legitimate_burst`, and from `1.6%` to `38.8%` during `error_heavy` (driven partly by gradual recovery lagging after the attack ends).
3. **Latency overhead stays off the critical path:** Under steady `normal` load, average/p95 latency differences between static (`78.25 ms` p95) and adaptive (`81.84 ms` p95) stay well within overlapping 95% confidence intervals, confirming that asynchronous scoring does not bottleneck request forwarding.

![Legitimate Rejection Rate Comparison](evaluation/results/phase7-repeated/charts/legitimate_rejection_rate_ci.svg)  
*Fig. 2. Measured legitimate rejection rate (mean ± 95% CI, $n=20$) across all four scenarios.*

![Adaptive Limit Timeline in Error-Heavy Traffic](evaluation/results/phase7-repeated/charts/limit_timeline_error_heavy.svg)  
*Fig. 3. Measured dynamic limit trajectory during the `error_heavy` scenario, showing tightening upon anomaly detection followed by gradual recovery.*

---

## VI. Discussion, Limitations, and Conclusion

### A. Interpreting the Trade-Off
Our experiments reinforce Axelsson's [17] and Sommer and Paxson's [18] classic warning about operational anomaly detection: when an unsupervised detector runs with `contamination = 0.05` and single-window limit drops, a ~20% window-level false-positive rate translates directly into dropped legitimate requests—even under normal traffic. At the same time, the `error_heavy` and `recovery` results show that decoupling EWMA and Isolation Forest from the gateway path works well for fast containment (`1.89–1.96 s` detection delay, `0.81–0.85` recall) without hurting normal throughput (`2.04–4.07 req/s`).

This points to a straightforward architectural fix for production deployments: rather than letting a single Isolation Forest flag reduce the quota immediately, tightening should require **multi-window confirmation** (e.g., two consecutive anomalous windows) or **error-rate corroboration** so benign traffic bursts are not treated like error-heavy attacks.

### B. Threats to Validity and Limitations
Several scope limits apply to this study. First, all benchmarks use synthetic open-loop traces replayed on a single host with a single base seed (`2026`), so throughput reflects the scripted arrival schedule rather than maximum server saturation, and results may differ under real multi-tenant production workloads. Second, ground-truth window labels are assigned from phase timestamps; windows straddling a phase transition can contain mixed traffic. Third, the Isolation Forest model was trained on synthetic normal distributions and evaluated without hyperparameter sweeps or comparison against simpler threshold-only rules in an ablation run. Finally, Redis and multi-gateway failover behavior under fault injection were tested functionally in integration suites rather than benchmarked for tail latency.

### C. Conclusion
We built and empirically evaluated an asynchronous adaptive API rate limiter combining Redis-backed Spring Cloud Gateway enforcement, EWMA rate tracking, and FastAPI Isolation Forest scoring. Across 80 controlled adaptive runs paired against a static baseline, the system cut anomalous admissions in error-heavy traffic from 83.9% to 36.9% and lowered p95 latency from 145.81 ms to 99.64 ms, while exposing the collateral cost of unsupervised false positives on normal (14.8%) and bursty legitimate traffic (63.4% vs. 44.9%). Future work will evaluate multi-window confirmation, error-corroborated spike gating, and multi-seed ablation comparisons against simpler rule-based controllers.

---

## References

[1] M. Nottingham and R. Fielding, "Additional HTTP status codes," IETF, RFC 6585, Apr. 2012, doi: 10.17487/RFC6585.  
[2] S. Serbout, A. El Malki, C. Pautasso, and U. Zdun, "API rate limit adoption – A pattern collection," in *Proc. 28th Eur. Conf. Pattern Languages of Programs (EuroPLoP)*, 2023, pp. 1–20, doi: 10.1145/3628034.3628039.  
[3] A. El Malki and U. Zdun, "Combining API patterns in microservice architectures: Performance and reliability analysis," in *Proc. IEEE Int. Conf. Web Services (ICWS)*, 2023, doi: 10.1109/ICWS60048.2023.00044.  
[4] A. Arman, M. Monticelli, D. Firmani, F. Leotta, and M. Mecella, "An adaptive toolbox for computing throttling limits in Web APIs," *IEEE Trans. Services Comput.*, vol. 19, no. 1, pp. 141–152, Jan./Feb. 2026, doi: 10.1109/TSC.2025.3633389.  
[5] M. Manoharan, "API rate limiting mechanisms in SaaS applications: A systematic analysis of DDoS protection strategies," *Int. J. Sci. Res. Comput. Sci. Eng. Inf. Technol.*, vol. 10, no. 6, pp. 1787–1798, 2024, doi: 10.32628/CSEIT241061223.  
[6] R. S. Khan, "AI-based rate limiting for cloud infrastructure: Implementation guide," *J. Comput. Sci. Technol. Stud.*, vol. 7, no. 3, pp. 370–380, 2025, doi: 10.32996/jcsts.2025.7.3.43.  
[7] B. Farkiani, F. Liu, and P. Crowley, "Rethinking HTTP API rate limiting: A client-side approach," in *Proc. IEEE Consumer Commun. Netw. Conf. (CCNC)*, 2026, pp. 1–7.  
[8] N. Lyu, Y. Wang, Z. Cheng, Q. Zhang, and F. Chen, "Multi-objective adaptive rate limiting in microservices using deep reinforcement learning," arXiv:2511.03279, Nov. 2025.  
[9] J. M. Lucas and M. S. Saccucci, "Exponentially weighted moving average control schemes: Properties and enhancements," *Technometrics*, vol. 32, no. 1, pp. 1–12, 1990, doi: 10.1080/00401706.1990.10484583.  
[10] F. T. Liu, K. M. Ting, and Z.-H. Zhou, "Isolation forest," in *Proc. 8th IEEE Int. Conf. Data Mining (ICDM)*, 2008, pp. 413–422, doi: 10.1109/ICDM.2008.17.  
[11] F. T. Liu, K. M. Ting, and Z.-H. Zhou, "Isolation-based anomaly detection," *ACM Trans. Knowl. Discov. Data*, vol. 6, no. 1, Art. no. 3, 2012, doi: 10.1145/2133360.2133363.  
[12] S. Hariri, M. Carrasco Kind, and R. J. Brunner, "Extended isolation forest," *IEEE Trans. Knowl. Data Eng.*, vol. 33, no. 4, pp. 1479–1489, Apr. 2021, doi: 10.1109/TKDE.2019.2947676.  
[13] V. Chandola, A. Banerjee, and V. Kumar, "Anomaly detection: A survey," *ACM Comput. Surv.*, vol. 41, no. 3, Art. no. 15, Jul. 2009, doi: 10.1145/1541880.1541882.  
[14] Y. Feng, W. Cai, H. Yue, J. Xu, Y. Lin, J. Chen, and Z. Hu, "An improved X-means and isolation forest based methodology for network traffic anomaly detection," *PLOS ONE*, vol. 17, no. 1, Art. no. e0263423, Jan. 2022, doi: 10.1371/journal.pone.0263423.  
[15] P. Schummer, A. del Rio, J. Serrano, D. Jimenez, G. Sánchez, and Á. Llorente, "Machine learning-based network anomaly detection: Design, implementation, and evaluation," *AI*, vol. 5, no. 4, pp. 2967–2983, Dec. 2024, doi: 10.3390/ai5040143.  
[16] R. Pandey, M. Pandey, and A. N. Nazarov, "Enhanced anomaly detection in network security: A comprehensive ensemble approach," *Sci. Tech. J. Inf. Technol., Mech. Opt.*, vol. 24, no. 5, pp. 788–796, 2024, doi: 10.17586/2226-1494-2024-24-5-788-796.  
[17] S. Axelsson, "The base-rate fallacy and the difficulty of intrusion detection," *ACM Trans. Inf. Syst. Secur.*, vol. 3, no. 3, pp. 186–205, Aug. 2000, doi: 10.1145/357830.357849.  
[18] R. Sommer and V. Paxson, "Outside the closed world: On using machine learning for network intrusion detection," in *Proc. IEEE Symp. Security and Privacy*, 2010, pp. 305–316, doi: 10.1109/SP.2010.25.
