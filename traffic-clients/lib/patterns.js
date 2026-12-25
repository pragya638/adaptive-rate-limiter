/**
 * Traffic shape helpers. The clients use these to generate recognizable load
 * patterns so the EWMA controller and Isolation Forest have something real to
 * classify. These are pure functions (no I/O).
 */

/**
 * @param {"steady"|"burst"|"ramp"} pattern
 * @param {number} elapsedSeconds seconds since the client started
 * @param {number} baseRps nominal requests per second
 * @param {number} durationSeconds planned run length
 * @returns {number} requests per second for this tick
 */
export function rateForPattern(pattern, elapsedSeconds, baseRps, durationSeconds) {
  const base = Number.isFinite(baseRps) && baseRps > 0 ? baseRps : 1;
  switch (pattern) {
    case "burst": {
      const cycle = elapsedSeconds % 10;
      return cycle < 6 ? base * 0.35 : base * 2.5;
    }
    case "ramp": {
      const progress =
        durationSeconds > 0 ? Math.min(1, elapsedSeconds / durationSeconds) : 0;
      return base * (0.3 + 1.7 * progress);
    }
    case "steady":
    default:
      return base;
  }
}

export function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, Math.max(0, ms)));
}
